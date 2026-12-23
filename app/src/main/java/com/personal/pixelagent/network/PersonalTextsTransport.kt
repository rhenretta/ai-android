package com.personal.pixelagent.network

import android.Manifest
import android.app.Activity
import android.app.AppOpsManager
import android.app.KeyguardManager
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.icu.text.BreakIterator
import android.net.Uri
import android.os.Bundle
import android.os.Process
import android.telephony.SmsManager
import android.telephony.SmsMessage
import android.telephony.SubscriptionManager
import android.telephony.TelephonyManager
import com.personal.pixelagent.PixelAgentApp
import java.util.Locale
import java.util.UUID
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch

internal data class LiveReply(
    val key: String, val posted: Long, val thread: String,
    val token: PendingIntent, val input: String, val requiresUnlock: Boolean
)

internal data class PersonalChannel(
    val name: String = "SMS", val app: LiveReply? = null, val sim: Int? = null, val reason: String = ""
) {
    val available get() = reason.isEmpty() && (app != null || sim != null)
}

internal interface PersonalDispatch {
    fun inspect(target: PersonalTarget, reply: Boolean, preferredApp: String): PersonalChannel
    fun send(target: PersonalTarget, route: PersonalChannel, preferredApp: String, body: String,
             key: String, nonce: String, parts: (Int) -> Unit, valid: () -> Boolean): String
}

internal fun smsLine(context: Context, expectedSim: Int? = null): PersonalChannel {
    if (context.checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED)
        return PersonalChannel(reason = "sms_permission")
    // A device policy can separately deny the operation even with SEND_SMS
    // granted. Check our own UID without noting a send or asking for access.
    val mode = runCatching {
        context.getSystemService(AppOpsManager::class.java)?.unsafeCheckOpNoThrow(
            AppOpsManager.OPSTR_SEND_SMS, Process.myUid(), context.packageName)
    }.getOrNull()
    if (mode == AppOpsManager.MODE_IGNORED || mode == AppOpsManager.MODE_ERRORED)
        return PersonalChannel(reason = "sms_app_op")
    val id = runCatching {
        val subscription = SubscriptionManager.getDefaultSmsSubscriptionId()
        if (!SubscriptionManager.isUsableSubscriptionId(subscription) ||
            !context.packageManager.hasSystemFeature(PackageManager.FEATURE_TELEPHONY_MESSAGING))
            return@runCatching null
        if (expectedSim != null && expectedSim != subscription) return PersonalChannel(reason = "blocked")
        val phone = context.getSystemService(TelephonyManager::class.java)?.createForSubscriptionId(subscription)
        subscription.takeIf { phone?.simState == TelephonyManager.SIM_STATE_READY }
    }.getOrNull() ?: return PersonalChannel(reason = "sim")
    return PersonalChannel(sim = id)
}

private fun smsCallback(context: Context, key: String, nonce: String, index: Int, kind: String): PendingIntent {
    val receipt = Intent(context, PersonalTextsReceiptReceiver::class.java)
        .setAction(context.packageName + ".SMS_RECEIPT")
        .setData(Uri.Builder().scheme("joan").authority("personal-receipt").appendPath(key)
            .appendPath(nonce).appendPath(index.toString()).appendPath(kind).build())
    // Identity is in the explicit component + URI. Only delivery reports
    // require Android to add extras, and can receive intermediate reports.
    val flags = if (kind == "sent") PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_ONE_SHOT
        else PendingIntent.FLAG_MUTABLE
    return PendingIntent.getBroadcast(context, 0, receipt, flags)
}

/** Joan's signature requires Unicode. Keep the carrier's boundaries when
 * lossless and usable. Some phones require privileged carrier metadata even
 * to divide a string. The local alternative only formats text, before any
 * operation that might submit it to the network. */
internal fun smsSegments(
    body: String, divide: (String) -> List<String>, onSplit: (String) -> Unit = {}
): ArrayList<String>? {
    val single = 70 // 140 bytes, UTF-16 code units
    val multipart = 67 // six bytes reserved for the concatenation header
    val maxParts = 64
    if (body.isEmpty() || body.length > maxParts * multipart ||
        !Charsets.UTF_8.newEncoder().canEncode(body)) return null
    val boundaries = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(body) }
    val reason = try {
        val parts = divide(body)
        val limit = if (parts.size == 1) single else multipart
        var offset = 0
        when {
            parts.size !in 1..maxParts -> "invalid"
            parts.joinToString("") != body -> "altered"
            parts.any {
                offset += it.length
                it.length !in 1..limit || !boundaries.isBoundary(offset)
            } -> "invalid"
            else -> {
                onSplit("ok")
                return ArrayList(parts)
            }
        }
    } catch (e: SecurityException) {
        if (e.message?.contains("getGroupIdLevel1") == true) "gid_denied" else "denied"
    } catch (_: Exception) {
        "error"
    }
    onSplit(reason)
    if (body.length <= single) return arrayListOf(body)
    val parts = arrayListOf<String>()
    var start = 0
    while (start < body.length) {
        if (parts.size == maxParts) return null
        val end = if (body.length - start <= multipart) body.length
            else boundaries.preceding(start + multipart + 1)
        if (end <= start) return null // no complete grapheme fits
        parts.add(body.substring(start, end))
        start = end
    }
    return parts
}

/** Prepare the same callbacks and lossless SMS segments for diagnostics
 * and for sending. No contact or destination is passed to the setup code. */
private inline fun prepareSms(
    context: Context, route: PersonalChannel, body: String, key: String, nonce: String,
    noinline onSplit: (String) -> Unit = {},
    ready: (SmsManager, ArrayList<String>, ArrayList<PendingIntent>, ArrayList<PendingIntent>) -> String
): String {
    if (route.sim == null) return route.reason.ifEmpty { "sim" }
    val sms = try {
        context.getSystemService(SmsManager::class.java)?.createForSubscriptionId(route.sim)
    } catch (_: Exception) { null } ?: return "sms_setup"
    val segments = smsSegments(body, sms::divideMessage, onSplit) ?: return "sms_encoding"
    val sent = ArrayList<PendingIntent>(segments.size)
    val delivered = ArrayList<PendingIntent>(segments.size)
    var retain = false
    try {
        try {
            for (index in segments.indices) {
                sent += smsCallback(context, key, nonce, index, "sent")
                delivered += smsCallback(context, key, nonce, index, "delivery")
            }
        } catch (_: Exception) {
            return "sms_setup"
        }
        val result = ready(sms, segments, sent, delivered)
        retain = result == "sms_submitted" || result == "unknown"
        return result
    } finally {
        if (!retain) (sent + delivered).forEach { runCatching { it.cancel() } }
    }
}

/** No recipient, contact access, phone prompt, submission or journal entry.
 * Unique throwaway identifiers keep these callbacks separate from real ones. */
internal fun smsPreflight(context: Context, onSplit: (String) -> Unit = {}): String {
    val route = smsLine(context)
    if (!route.available) return route.reason
    fun check(body: String, count: Int, observe: (String) -> Unit = {}) =
        prepareSms(context, route, body, UUID.randomUUID().toString(), UUID.randomUUID().toString(),
            observe) { _, segments, _, _ ->
            if (segments.size == count && segments.joinToString("") == body) "ready" else "sms_encoding"
        }
    val sample = "🤖 Joan · "
    for (result in listOf(check("🤖".repeat(50), 2, onSplit), check(sample + "Test", 1),
        check(sample.padEnd(66, 'a') + "🚀" + "b".repeat(55), 2))) {
        if (result != "ready") return result
    }
    return "ready"
}

internal class AndroidPersonalDispatch(
    private val context: Context, private val inbox: WebsiteInbox, private val contacts: HomeTextSearch
) : PersonalDispatch {
    private val locked get() = context.getSystemService(KeyguardManager::class.java).isDeviceLocked

    override fun inspect(target: PersonalTarget, reply: Boolean, preferredApp: String): PersonalChannel {
        if (reply) inbox.personalReplies(target, contacts.phoneNumbers(), preferredApp)?.let { return it }
        return smsLine(context)
    }

    override fun send(
        target: PersonalTarget, route: PersonalChannel, preferredApp: String, body: String, key: String,
        nonce: String, parts: (Int) -> Unit, valid: () -> Boolean
    ): String {
        if (!route.available || !valid()) return "blocked"
        val expected = route.app
        if (expected != null) {
            if (expected.requiresUnlock && locked) return "locked"
            val current = inbox.personalReplies(target, contacts.phoneNumbers(), preferredApp, expected)
                ?: return if (valid()) "unavailable" else "blocked"
            if (current.reason == "locked") return "locked"
            if (current != route) return "blocked"
            val fill = Intent().addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
            val input = RemoteInput.Builder(expected.input).build()
            RemoteInput.addResultsToIntent(arrayOf(input), fill, Bundle().apply { putCharSequence(expected.input, body) })
            if (!valid()) return "blocked"
            if (expected.requiresUnlock && locked) return "locked"
            return try {
                expected.token.send(context, 0, fill)
                "submitted"
            } catch (_: PendingIntent.CanceledException) {
                if (expected.requiresUnlock && locked) "locked" else if (valid()) "unavailable" else "blocked"
            } catch (_: Exception) {
                "unknown"
            }
        }
        fun lineChanged() = smsLine(context, route.sim).takeIf { it != route }?.reason?.ifEmpty { "blocked" }
        lineChanged()?.let { return it }
        return prepareSms(context, route, body, key, nonce) { sms, segments, sent, delivered ->
            try {
                parts(segments.size)
            } catch (_: Exception) {
                return@prepareSms "storage"
            }
            lineChanged()?.let { return@prepareSms it }
            if (!valid()) return@prepareSms "blocked"
            try {
                if (segments.size == 1) {
                    sms.sendTextMessage(target.phone, null, segments.single(), sent.single(), delivered.single())
                } else {
                    sms.sendMultipartTextMessage(target.phone, null, segments, sent, delivered)
                }
                "sms_submitted"
            } catch (_: Exception) {
                // Once the handoff has begun, retain callbacks. The modem may
                // already have accepted one or more parts. Never send again.
                "unknown"
            }
        }
    }
}

// Keep the public result code's meaning without retaining the raw carrier data.
// A framework IPC problem or unrecognized result cannot prove non-submission.
internal fun smsSentOutcome(code: Int): String = when (code) {
    Activity.RESULT_OK -> "sent"
    SmsManager.RESULT_ERROR_RADIO_OFF -> "sms_radio_off"
    SmsManager.RESULT_ERROR_NO_SERVICE, SmsManager.RESULT_RADIO_NOT_AVAILABLE,
    SmsManager.RESULT_RIL_RADIO_NOT_AVAILABLE, SmsManager.RESULT_RIL_NETWORK_NOT_READY,
    SmsManager.RESULT_RIL_NO_NETWORK_FOUND -> "sms_no_service"
    SmsManager.RESULT_ERROR_LIMIT_EXCEEDED, SmsManager.RESULT_RIL_REQUEST_RATE_LIMITED -> "sms_limit"
    SmsManager.RESULT_RIL_SIM_ABSENT, SmsManager.RESULT_RIL_INVALID_SIM_STATE,
    SmsManager.RESULT_RIL_NO_SUBSCRIPTION, SmsManager.RESULT_RIL_SUBSCRIPTION_NOT_AVAILABLE -> "sim"
    SmsManager.RESULT_ENCODING_ERROR, SmsManager.RESULT_RIL_ENCODING_ERR,
    SmsManager.RESULT_INVALID_SMS_FORMAT, SmsManager.RESULT_RIL_INVALID_SMS_FORMAT,
    SmsManager.RESULT_ERROR_NULL_PDU -> "sms_encoding"
    SmsManager.RESULT_NETWORK_REJECT, SmsManager.RESULT_RIL_NETWORK_REJECT,
    SmsManager.RESULT_ERROR_FDN_CHECK_FAILURE, SmsManager.RESULT_ERROR_SHORT_CODE_NEVER_ALLOWED,
    SmsManager.RESULT_ERROR_SHORT_CODE_NOT_ALLOWED, SmsManager.RESULT_OPERATION_NOT_ALLOWED,
    SmsManager.RESULT_RIL_OPERATION_NOT_ALLOWED, SmsManager.RESULT_RIL_ACCESS_BARRED,
    SmsManager.RESULT_USER_NOT_ALLOWED, SmsManager.RESULT_SMS_BLOCKED_DURING_EMERGENCY -> "sms_rejected"
    SmsManager.RESULT_ERROR_GENERIC_FAILURE, SmsManager.RESULT_SMS_SEND_RETRY_FAILED,
    SmsManager.RESULT_MODEM_ERROR, SmsManager.RESULT_NETWORK_ERROR, SmsManager.RESULT_RIL_MODEM_ERR,
    SmsManager.RESULT_RIL_NETWORK_ERR, SmsManager.RESULT_RIL_GENERIC_ERROR,
    SmsManager.RESULT_INVALID_SMSC_ADDRESS, SmsManager.RESULT_RIL_INVALID_SMSC_ADDRESS,
    SmsManager.RESULT_INVALID_ARGUMENTS, SmsManager.RESULT_RIL_INVALID_ARGUMENTS -> "sms_failed"
    else -> "unknown"
}

internal fun recordSmsReceipt(ledger: PersonalTextLedger, intent: Intent, result: Int) {
    val uri = intent.data ?: return
    if (uri.scheme != "joan" || uri.authority != "personal-receipt" || uri.pathSegments.size != 4) return
    val (key, nonce, part, kind) = uri.pathSegments
    val index = part.toIntOrNull() ?: return
    val outcome = when (kind) {
        "sent" -> smsSentOutcome(result)
        "delivery" -> {
            val pdu = intent.getByteArrayExtra("pdu") ?: return
            val format = intent.getStringExtra("format") ?: return
            val report = SmsMessage.createFromPdu(pdu, format) ?: return
            if (!report.isStatusReportMessage || report.status != 0) return
            "delivered"
        }
        else -> return
    }
    ledger.update(key, nonce) { it.receipt(index, outcome) }
}

/** The app-private receiver can only advance an existing attempt. No path
 * from a status broadcast can submit a text, grant access, or create a draft. */
class PersonalTextsReceiptReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as? PixelAgentApp ?: return
        val settings = app.container.settingsStore
        val pairing = settings.pairing ?: return
        val result = resultCode
        val work = goAsync()
        app.applicationScope.launch(Dispatchers.IO) {
            try {
                recordSmsReceipt(PersonalTextLedger(settings, pairing), intent, result)
            } catch (_: Exception) {
                // Stale pairing, malformed PDU or unavailable storage. Keep the
                // last verified state and do not log any message or carrier data.
            } finally {
                work.finish()
            }
        }
    }
}
