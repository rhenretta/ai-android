package com.personal.pixelagent.network

import android.Manifest
import android.app.Activity
import android.app.AppOpsManager
import android.app.Application
import android.app.KeyguardManager
import android.app.PendingIntent
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Process
import android.telephony.SmsManager
import android.telephony.TelephonyManager
import com.personal.pixelagent.PrivateModeTest
import com.personal.pixelagent.data.settings.SecureSettingsStore
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.Implementation
import org.robolectric.annotation.Implements
import org.robolectric.shadows.ShadowSmsManager
import org.robolectric.shadows.ShadowSubscriptionManager

@Implements(SmsManager::class)
class CarrierLookupDenied : ShadowSmsManager() {
    var submissions = 0
    var failAfterHandoff = false

    @Implementation
    protected fun divideMessage(@Suppress("UNUSED_PARAMETER") body: String): ArrayList<String> =
        throw SecurityException("getGroupIdLevel1")

    @Implementation
    override fun sendMultipartTextMessage(destination: String, service: String?, parts: ArrayList<String>,
        sent: ArrayList<PendingIntent>?, delivered: ArrayList<PendingIntent>?) {
        submissions++
        super.sendMultipartTextMessage(destination, service, parts, sent, delivered)
        if (failAfterHandoff) throw SecurityException("uncertain")
    }
}

/** No device or network access. Exercise the real transport through Android's
 * SMS segmentation, with Robolectric intercepting the modem handoff. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PersonalSmsTransportTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val sim = 7
    private val number = "+12025550113"
    private val target = PersonalTarget(TextContact("test", "Example", mutableSetOf(number)), number)
    private val key = "1".repeat(64)
    private val nonce = "12345678-1234-4123-8123-123456789012"
    private val dispatch by lazy {
        val settings = SecureSettingsStore(PrivateModeTest.InMemorySharedPreferences())
        AndroidPersonalDispatch(context, WebsiteInbox(context, SiteStore(settings)),
            HomeTextSearch(context, PrivateModeTest.InMemoryAgentDao()))
    }
    private val modem by lazy {
        shadowOf(context.getSystemService(SmsManager::class.java).createForSubscriptionId(sim))
    }
    private val tag = "🤖 Joan · "

    @Before fun setup() {
        shadowOf(context).grantPermissions(Manifest.permission.SEND_SMS)
        shadowOf(context.getSystemService(KeyguardManager::class.java)).setIsDeviceLocked(true)
        ShadowSubscriptionManager.setDefaultSmsSubscriptionId(sim)
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_TELEPHONY_MESSAGING, true)
        val phone = context.getSystemService(TelephonyManager::class.java)
        shadowOf(phone).setTelephonyManagerForSubscriptionId(sim, phone)
        shadowOf(phone).setSimState(TelephonyManager.SIM_STATE_READY)
        assertEquals(sim, dispatch.inspect(target, false, "").sim)
    }

    private fun send(body: String, reserve: (Int) -> Unit = {}) =
        dispatch.send(target, PersonalChannel(sim = sim), "", body, key, nonce, reserve) { true }

    private fun noSubmission() {
        assertNull(modem.lastSentTextMessageParams)
        assertNull(modem.lastSentMultipartTextMessageParams)
    }

    private fun appMode(mode: Int) {
        shadowOf(context.getSystemService(AppOpsManager::class.java)).setMode(
            AppOpsManager.OPSTR_SEND_SMS, Process.myUid(), context.packageName, mode)
    }

    private fun reserve(parts: Int): PersonalTextLedger {
        val settings = SecureSettingsStore(PrivateModeTest.InMemorySharedPreferences())
        settings.savePairing("host", "owner")
        settings.phoneRole("owner", true)
        val ledger = PersonalTextLedger(settings, "owner")
        assertTrue(ledger.authorize(target.ref, true, "grant"))
        val attempt = PersonalAttempt(target.ref, "test", nonce, result = "sms_submitted", parts = parts)
        assertTrue(ledger.reserve(key, attempt, checkNotNull(ledger.grant(target.ref))))
        return ledger
    }

    @Test fun lockedSingleSegmentUsesTextMessageWithBothCallbacks() {
        val body = tag.padEnd(70, 'a')
        assertEquals("sms_submitted", send(body) { assertEquals(1, it) })
        assertNull(modem.lastSentMultipartTextMessageParams)
        val request = checkNotNull(modem.lastSentTextMessageParams)
        assertEquals(body, request.text)
        assertEquals(number, request.destinationAddress)
        assertNotEquals(request.sentIntent, request.deliveryIntent)
        assertTrue(request.sentIntent.isImmutable)
        assertTrue(shadowOf(request.sentIntent).flags and PendingIntent.FLAG_ONE_SHOT != 0)
        assertFalse(request.deliveryIntent.isImmutable)
        val callback = shadowOf(request.sentIntent).savedIntent
        assertEquals(PersonalTextsReceiptReceiver::class.java.name, callback.component?.className)
        assertEquals(listOf(key, nonce, "0", "sent"), callback.data!!.pathSegments)
        assertNull(callback.extras)
        val ledger = reserve(1)
        recordSmsReceipt(ledger, shadowOf(request.deliveryIntent).savedIntent, Activity.RESULT_OK)
        assertEquals("sms_submitted", ledger.lookup(key)!!.status)
        val stale = Intent(callback).setData(android.net.Uri.parse(
            callback.dataString!!.replace(nonce, "earlier-attempt")))
        recordSmsReceipt(ledger, stale, Activity.RESULT_OK)
        assertEquals("sms_submitted", ledger.lookup(key)!!.status)
        recordSmsReceipt(ledger, callback, SmsManager.RESULT_ERROR_NO_SERVICE)
        assertEquals("sms_no_service", ledger.lookup(key)!!.status)
    }

    @Test fun multipartJoinsExactlyAcrossAnEmojiAtTheSegmentBoundary() {
        val body = tag.padEnd(66, 'a') + "🤖" + "b".repeat(60)
        assertEquals("sms_submitted", send(body) { assertEquals(2, it) })
        assertNull(modem.lastSentTextMessageParams)
        val request = checkNotNull(modem.lastSentMultipartTextMessageParams)
        assertEquals(body, request.parts.joinToString(""))
        assertEquals(2, request.parts.size)
        assertTrue(request.parts.all { it.length <= 67 && !it.last().isHighSurrogate() })
        assertEquals(2, request.sentIntents.size)
        assertEquals(2, request.deliveryIntents.size)
        assertEquals(4, (request.sentIntents + request.deliveryIntents).distinct().size)
        val ledger = reserve(2)
        val failed = shadowOf(request.sentIntents.last()).savedIntent
        recordSmsReceipt(ledger, failed, SmsManager.RESULT_ERROR_RADIO_OFF)
        assertEquals("unknown", ledger.lookup(key)!!.status)
        recordSmsReceipt(ledger, shadowOf(request.sentIntents.first()).savedIntent, Activity.RESULT_OK)
        assertEquals("sms_partial", ledger.lookup(key)!!.status)
        recordSmsReceipt(ledger, failed, SmsManager.RESULT_ERROR_RADIO_OFF)
        assertEquals(1, ledger.lookup(key)!!.failedCount)
    }

    @Test fun firstMessageIntroductionCrossesSeventyUnitsAndUsesTwoSegments() {
        val body = (tag + "Hi, I’m Joan. I’m passing along this message. ").padEnd(71, 'x')
        assertEquals("sms_submitted", send(body) { assertEquals(2, it) })
        val request = checkNotNull(modem.lastSentMultipartTextMessageParams)
        assertEquals(listOf(67, 4), request.parts.map { it.length })
        assertEquals(body, request.parts.joinToString(""))
        assertNull(modem.lastSentTextMessageParams)
    }

    @Test
    @Config(shadows = [CarrierLookupDenied::class])
    fun lockedPhoneWithRestrictedCarrierInfoHandsOffOneExactMultipartSms() {
        val phone = modem as CarrierLookupDenied
        var reason = ""
        assertEquals("ready", smsPreflight(context) { reason = it })
        assertEquals("gid_denied", reason)
        assertEquals(0, phone.submissions)
        noSubmission()
        val body = tag.padEnd(66, 'x') + "🤖" + "a".repeat(60)
        assertEquals("sms_submitted", send(body) { assertEquals(2, it) })
        assertEquals(1, phone.submissions)
        assertNull(phone.lastSentTextMessageParams)
        val handoff = checkNotNull(phone.lastSentMultipartTextMessageParams)
        assertEquals(body, handoff.parts.joinToString(""))
        assertEquals(2, handoff.sentIntents.size)
        assertEquals(2, handoff.deliveryIntents.size)
    }

    @Test
    @Config(shadows = [CarrierLookupDenied::class])
    fun failureAfterHandoffDoesNotRunTheSplitterOrSubmitAgain() {
        val phone = modem as CarrierLookupDenied
        phone.failAfterHandoff = true
        assertEquals("unknown", send(tag.padEnd(71, 'a')))
        assertEquals(1, phone.submissions)
        assertNull(phone.lastSentTextMessageParams)
        assertTrue(phone.lastSentMultipartTextMessageParams.sentIntents.none { shadowOf(it).isCanceled })
    }

    @Test fun realSetupDiagnosticHasNoRecipientAndCannotSubmitOrCancelAnActualCallback() {
        shadowOf(context).denyPermissions(Manifest.permission.READ_CONTACTS)
        appMode(AppOpsManager.MODE_DEFAULT)
        assertEquals("ready", smsPreflight(context))
        noSubmission()
        assertEquals("sms_submitted", send(tag + "Test"))
        val request = checkNotNull(modem.lastSentTextMessageParams)
        assertEquals("ready", smsPreflight(context))
        assertFalse(shadowOf(request.sentIntent).isCanceled)
        assertFalse(shadowOf(request.deliveryIntent).isCanceled)
        assertSame(request, modem.lastSentTextMessageParams)
        assertNull(modem.lastSentMultipartTextMessageParams)
    }

    @Test fun separateSmsAppOpDenialAndMissingPermissionOrSimStopBeforeHandoff() {
        for (mode in listOf(AppOpsManager.MODE_IGNORED, AppOpsManager.MODE_ERRORED)) {
            appMode(mode)
            assertEquals("sms_app_op", smsPreflight(context))
            assertEquals("sms_app_op", send(tag + "Test"))
        }
        appMode(AppOpsManager.MODE_ALLOWED)
        ShadowSubscriptionManager.setDefaultSmsSubscriptionId(-1)
        assertEquals("sim", smsPreflight(context))
        shadowOf(context).denyPermissions(Manifest.permission.SEND_SMS)
        assertEquals("sms_permission", smsPreflight(context))
        assertEquals("sms_permission", send(tag + "Test"))
        noSubmission()
    }

    @Test fun persistenceFailureOrRevocationDuringPreparationCannotSend() {
        assertEquals("storage", send(tag + "Test") { error("Cannot save part count") })
        assertEquals("sms_app_op", send(tag + "Test") { appMode(AppOpsManager.MODE_IGNORED) })
        appMode(AppOpsManager.MODE_ALLOWED)
        assertEquals("blocked", send(tag + "Test") {
            ShadowSubscriptionManager.setDefaultSmsSubscriptionId(sim + 1)
        })
        noSubmission()
    }

    @Test fun sentCodesDistinguishModemFailureFromAnUncertainOrSuccessfulHandoff() {
        assertEquals("sent", smsSentOutcome(Activity.RESULT_OK))
        assertEquals("sms_limit", smsSentOutcome(SmsManager.RESULT_ERROR_LIMIT_EXCEEDED))
        assertEquals("sms_encoding", smsSentOutcome(SmsManager.RESULT_ENCODING_ERROR))
        assertEquals("sms_rejected", smsSentOutcome(SmsManager.RESULT_NETWORK_REJECT))
        assertEquals("sim", smsSentOutcome(SmsManager.RESULT_RIL_SIM_ABSENT))
        assertEquals("sms_failed", smsSentOutcome(SmsManager.RESULT_ERROR_GENERIC_FAILURE))
        assertEquals("unknown", smsSentOutcome(SmsManager.RESULT_REMOTE_EXCEPTION))
        assertEquals("unknown", smsSentOutcome(Int.MIN_VALUE))
    }
}
