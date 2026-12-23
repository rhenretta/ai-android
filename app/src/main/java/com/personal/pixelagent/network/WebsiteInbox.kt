package com.personal.pixelagent.network

import android.Manifest
import android.app.KeyguardManager
import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Bundle
import android.os.Parcelable
import android.os.Process
import android.os.SystemClock
import android.provider.Telephony
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.telephony.SmsManager
import android.telephony.SubscriptionManager
import android.util.LruCache
import androidx.core.os.BundleCompat
import com.personal.pixelagent.gatekeeper.ScreeningPolicy
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.MutableStateFlow

internal data class SiteCandidate(
    val thread: String, val packageName: String, val shortcut: String, val sender: String,
    val address: String, val preview: String, val key: String, val posted: Long
)

internal data class SiteCapture(val grant: String, val route: String, val messages: List<SiteMessage>)

internal class DirectAlert(
    val target: SiteCandidate,
    val messages: List<Notification.MessagingStyle.Message>,
    val me: Person?,
    val action: Notification.Action?
) {
    fun events(route: String): List<SiteMessage> = messages.mapNotNull { message ->
        val body = message.text?.toString()?.takeIf(ScreeningPolicy::readable) ?: return@mapNotNull null
        if (message.timestamp <= 0 || message.timestamp > System.currentTimeMillis() + 60_000) return@mapNotNull null
        val role = if (message.senderPerson == null || message.senderPerson == me) "owner" else "person"
        SiteMessage(route, body, message.timestamp, role)
    }.sortedBy { it.at }
}

private fun directAlert(sbn: StatusBarNotification): DirectAlert? {
    val n = sbn.notification
    if (sbn.user != Process.myUserHandle() || n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
    val shortcut = n.shortcutId?.takeIf { it.isNotBlank() } ?: return null
    if (n.extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION, true)) return null
    val raw = BundleCompat.getParcelableArray(n.extras, Notification.EXTRA_MESSAGES, Parcelable::class.java)
        ?: return null
    val messages = Notification.MessagingStyle.Message.getMessagesFromBundleArray(raw)
    val me = BundleCompat.getParcelable(n.extras, Notification.EXTRA_MESSAGING_PERSON, Person::class.java)
    val peer = messages.mapNotNull { it.senderPerson }.filter { it != me }
        .distinctBy { it.key to (it.uri to it.name?.toString()) }.singleOrNull() ?: return null
    val sender = peer.name?.toString()?.takeIf { it.isNotBlank() } ?: return null
    val address = peer.uri?.let(Uri::parse)?.takeIf { it.scheme == "tel" }?.schemeSpecificPart.orEmpty()
    // Neither a contact display name nor a shared Android notification key identifies a
    // conversation. Link the profile, app UID, conversation shortcut and peer metadata.
    val thread = siteDigest(sbn.packageName, sbn.uid.toString(), shortcut, peer.key.orEmpty(),
        peer.uri.orEmpty(), sender)
    val target = SiteCandidate(thread, sbn.packageName, shortcut, sender, address,
        messages.lastOrNull()?.text?.toString().orEmpty().take(110), sbn.key, sbn.postTime)
    val action = n.actions.orEmpty().singleOrNull {
        it.semanticAction in setOf(Notification.Action.SEMANTIC_ACTION_REPLY, Notification.Action.SEMANTIC_ACTION_NONE) &&
            it.actionIntent?.creatorPackage == sbn.packageName && it.actionIntent.creatorUid == sbn.uid &&
            !it.actionIntent.isImmutable && it.remoteInputs?.singleOrNull()?.allowFreeFormInput == true
    }
    return DirectAlert(target, messages, me, action)
}

/** Observe each post before alert screening/coalescing. The original notification
 * stays in its app for linked conversations and during an explicit pairing window. */
internal class WebsiteInbox(
    private val context: Context, private val store: SiteStore,
    private val history: LinkedTextHistory? = null
) {
    val captures = Channel<SiteCapture>(128)
    val active = MutableStateFlow<Map<String, SiteCandidate>>(emptyMap())
    @Volatile private var listener: NotificationListenerService? = null
    @Volatile private var discoveringUntil = 0L
    private val sharedActions = LruCache<PendingIntent, String>(512)
    private val setup = LruCache<String, Long>(32)

    fun discover() { discoveringUntil = SystemClock.elapsedRealtime() + 120_000 }
    fun endDiscovery() { discoveringUntil = 0L }
    fun expectSetup(route: WebsiteRoute) {
        setup.put(route.id, SystemClock.elapsedRealtime() + 120_000)
    }
    fun endSetup(route: String) { setup.remove(route) }

    fun clear() {
        endDiscovery()
        active.value = emptyMap()
        sharedActions.evictAll()
        setup.evictAll()
    }

    fun connected(service: NotificationListenerService, originals: Array<out StatusBarNotification>) {
        listener = service
        active.value = emptyMap()
        originals.forEach { posted(service, it) }
    }

    fun disconnected(service: NotificationListenerService) {
        if (listener === service) {
            listener = null
            active.value = emptyMap()
        }
    }

    fun refresh() {
        val source = listener ?: return
        val current = runCatching { source.activeNotifications }.getOrNull().orEmpty()
        connected(source, current)
    }

    fun removed(sbn: StatusBarNotification) {
        if (active.value[sbn.key]?.posted == sbn.postTime) active.value -= sbn.key
        history?.removed(sbn)
    }

    private fun retain(route: WebsiteRoute?, journal: SiteJournal): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (now < discoveringUntil) return true
        return route != null && (route.sites.isNotEmpty() || now < (setup[route.id] ?: 0L) ||
            journal.questions.values.any { it.route == route.id })
    }

    // Setup or a fresh decision may have begun while ordinary screening
    // was waiting on storage. Recheck just before canceling the original.
    fun keepOriginal(sbn: StatusBarNotification): Boolean {
        if (store.active == null) return false
        val target = active.value[sbn.key]?.takeIf { it.posted == sbn.postTime } ?: return false
        val journal = store.journal.value
        if (!retain(journal.routes.values.singleOrNull { it.thread == target.thread }, journal)) return false
        runCatching { directAlert(sbn) }.getOrNull()?.let { history?.posted(sbn, it) }
        return true
    }

    fun posted(source: NotificationListenerService, sbn: StatusBarNotification): Boolean {
        listener = source
        val grant = store.active ?: return false
        val alert = runCatching { directAlert(sbn) }.getOrNull()
        if (alert == null) {
            if (sbn.key in active.value) active.value -= sbn.key
            return false
        }
        val target = alert.target
        active.value += sbn.key to target
        alert.action?.actionIntent?.let { token ->
            val first = sharedActions[token]
            sharedActions.put(token, if (first == null || first == target.thread) target.thread else "")
        }
        val journal = store.journal.value
        val route = journal.routes.values.singleOrNull { it.thread == target.thread }
        // The contact link survives a pause. An inactive link alone must
        // never keep intercepting ordinary messages after the setup window.
        if (!retain(route, journal)) return false
        history?.posted(sbn, alert)
        if (route != null && route.sites.isNotEmpty()) {
            val events = alert.events(route.id)
            if (events.isNotEmpty() && !captures.trySend(SiteCapture(grant, route.id, events)).isSuccess) {
                siteAlert(context, "Website messages need review", "Check the conversation for missed updates.")
            }
        }
        return true
    }

    fun visibleHistory(route: WebsiteRoute): List<SiteMessage> {
        val current = runCatching { listener?.activeNotifications }.getOrNull().orEmpty()
        return current.mapNotNull { runCatching { directAlert(it) }.getOrNull() }
            .filter { it.target.thread == route.thread }.flatMap { it.events(route.id) }
    }

    // Personal texts have their own grant, separate from website work. A
    // verified link can establish which conversation belongs to a number.
    // It never authorizes sending. This uses live originals even if website
    // handling is disabled. Never revive a cached notification or its actions.
    internal fun personalReplies(
        target: PersonalTarget, numbers: TextNumbers, preferredApp: String,
        expected: LiveReply? = null
    ): PersonalChannel? {
        fun conflict() = PersonalChannel(reason = "ambiguous")
        val service = listener ?: return if (expected == null) null else conflict()
        val current = runCatching { service.activeNotifications }.getOrNull() ?: return conflict()
        val matches = mutableListOf<Pair<DirectAlert, String>>()
        for (sbn in current) {
            val alert = runCatching { directAlert(sbn) }.getOrNull() ?: continue
            val candidate = alert.target
            val app = runCatching {
                val packages = context.packageManager
                packages.getApplicationLabel(packages.getApplicationInfo(candidate.packageName, 0)).toString()
            }.getOrDefault(candidate.packageName)
            val google = candidate.packageName == "com.google.android.apps.messaging"
            if (preferredApp.isNotEmpty() && preferredApp != candidate.packageName &&
                !preferredApp.equals(app, true) && !(google && preferredApp.equals("Google Messages", true)))
                continue
            val linked = store.active != null && store.journal.value.routes.values.any {
                it.thread == candidate.thread && it.contactRef == target.contact.ref && it.phone == target.phone
            }
            val peer = alert.messages.mapNotNull { it.senderPerson }.firstOrNull { it != alert.me } ?: continue
            val uri = peer.uri?.let(Uri::parse)
            val path = uri?.pathSegments.orEmpty()
            val byNumber = candidate.address.isNotBlank() && numbers.phone(candidate.address) == target.phone
            val byContact = target.contact.phones.size == 1 && uri?.scheme == "content" &&
                uri.authority == "com.android.contacts" && path.size >= 3 && path[0] == "contacts" &&
                path[1] == "lookup" && target.contact.matchesLookupKey(path[2])
            if (!linked && !(isDefaultSms(candidate) && (byNumber || byContact))) continue
            if (candidate.address.isNotBlank() && !byNumber) return conflict()
            // A malformed, reused or ambiguous reply action is not evidence
            // that the original app is unavailable. Do not redirect to SMS.
            val replies = sbn.notification.actions.orEmpty().filter {
                it.semanticAction == Notification.Action.SEMANTIC_ACTION_REPLY ||
                    it.remoteInputs.orEmpty().any { input -> input.allowFreeFormInput }
            }
            if (replies.isNotEmpty() && (replies.size != 1 || alert.action == null)) return conflict()
            if (alert.me == null || !sbn.notification.extras.getCharSequence(
                    Notification.EXTRA_CONVERSATION_TITLE).isNullOrBlank()) return conflict()
            matches.add(alert to if (google) "Google Messages" else app)
        }
        if (matches.isEmpty()) {
            // An actual replacement is different from a disappeared reply.
            if (expected != null && current.any { it.key == expected.key }) return conflict()
            return null
        }
        val (alert, app) = matches.singleOrNull() ?: return conflict()
        val action = alert.action ?: return if (expected == null) null else conflict()
        val token = action.actionIntent ?: return conflict()
        val input = action.remoteInputs?.singleOrNull() ?: return conflict()
        val first = sharedActions[token]
        if (first != null && first != alert.target.thread ||
            current.any { other -> other.key != alert.target.key &&
                other.notification.actions.orEmpty().any { it.actionIntent == token } }) {
            sharedActions.put(token, "")
            return conflict()
        }
        sharedActions.put(token, alert.target.thread)
        val binding = LiveReply(alert.target.key, alert.target.posted, alert.target.thread,
            token, input.resultKey, action.isAuthenticationRequired)
        if (expected != null && expected != binding) return conflict()
        val locked = binding.requiresUnlock && context.getSystemService(KeyguardManager::class.java).isDeviceLocked
        return PersonalChannel(name = app, app = binding, reason = if (locked) "locked" else "")
    }

    // Never forward using a token copied from the digest. A notification can be
    // replaced, cleared, merged or point a reused action at a different thread.
    fun reply(route: WebsiteRoute, words: String, valid: () -> Boolean): String {
        val current = runCatching { listener?.activeNotifications }.getOrNull() ?: return "unsent"
        val alert = current.mapNotNull { runCatching { directAlert(it) }.getOrNull() }
            .singleOrNull { it.target.thread == route.thread } ?: return "unsent"
        val action = alert.action ?: return "unsent"
        val token = action.actionIntent ?: return "unsent"
        if (sharedActions[token] != route.thread || active.value[alert.target.key] != alert.target ||
            action.isAuthenticationRequired && context.getSystemService(KeyguardManager::class.java).isDeviceLocked ||
            current.any { other -> other.key != alert.target.key &&
                other.notification.actions.orEmpty().any { it.actionIntent == token } }) return "unsent"
        val inputs = action.remoteInputs ?: return "unsent"
        val intent = Intent().addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        RemoteInput.addResultsToIntent(inputs, intent, Bundle().apply { putCharSequence(inputs.single().resultKey, words) })
        if (!valid()) return "unsent"
        return try {
            token.send(context, 0, intent)
            "submitted"
        } catch (_: PendingIntent.CanceledException) {
            "unsent"
        } catch (_: Exception) {
            "unknown"
        }
    }

    fun sms(number: String, text: String, valid: () -> Boolean): String {
        if (context.checkSelfPermission(Manifest.permission.SEND_SMS) != PackageManager.PERMISSION_GRANTED ||
            !number.matches(Regex("\\+[1-9][0-9]{6,14}"))) return "unsent"
        val sim = SubscriptionManager.getDefaultSmsSubscriptionId()
        if (!SubscriptionManager.isValidSubscriptionId(sim)) return "unsent"
        val sms = context.getSystemService(SmsManager::class.java)?.createForSubscriptionId(sim) ?: return "unsent"
        val parts = smsSegments(text, sms::divideMessage) ?: return "unsent"
        if (!valid()) return "unsent"
        return try {
            if (parts.size == 1) sms.sendTextMessage(number, null, parts.single(), null, null)
            else sms.sendMultipartTextMessage(number, null, parts, null, null)
            "sms_submitted"
        } catch (_: Exception) {
            "unknown"
        }
    }

    fun isDefaultSms(candidate: SiteCandidate): Boolean =
        candidate.packageName == Telephony.Sms.getDefaultSmsPackage(context)
}
