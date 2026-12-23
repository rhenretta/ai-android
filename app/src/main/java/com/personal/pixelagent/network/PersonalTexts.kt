package com.personal.pixelagent.network

import android.Manifest
import android.app.KeyguardManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.SystemClock
import com.personal.pixelagent.data.settings.SecureSettingsStore
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

private val CONTACT_REF = Regex("[0-9a-f]{64}")
private val ATTEMPT_ID = Regex("[a-zA-Z0-9_-]{1,128}")
private const val SIGNATURE = "🤖 Joan "

private data class ReviewedLine(
    val origin: String, val ref: String, val grant: String?, val channel: PersonalChannel,
    val preferredApp: String, val reply: Boolean, val first: Boolean
)

private data class Review(val route: String, val binding: String, val line: ReviewedLine, val expires: Long)

/** One-way bridge from the authenticated Joan transport. The personal authority
 * is independent of contact readouts, Android SMS access and website assignments. */
internal class PersonalTexts(
    private val context: Context,
    private val settings: SecureSettingsStore,
    private val contacts: HomeTextSearch,
    inbox: WebsiteInbox,
    private val dispatch: PersonalDispatch = AndroidPersonalDispatch(context, inbox, contacts),
    private val now: () -> Long = SystemClock::elapsedRealtime
) {
    private val reviews = linkedMapOf<String, Review>()
    private val changes = ConcurrentHashMap<String, String>()
    private val sending = ConcurrentHashMap<String, Mutex>()

    @Synchronized private fun review(line: ReviewedLine): Review {
        val instant = now()
        reviews.entries.removeAll { it.value.expires <= instant }
        reviews.values.firstOrNull { it.line == line }?.let { return it }
        // A typed-to-voice handoff can compare destinations across sessions.
        // This opaque value cannot be used to send. Every actual route still
        // belongs to one authenticated origin and has a short lifetime.
        val binding = reviews.values.firstOrNull {
            it.line.copy(origin = line.origin) == line
        }?.binding ?: UUID.randomUUID().toString()
        if (reviews.size >= 64) reviews.remove(reviews.keys.first())
        val key = UUID.randomUUID().toString()
        return Review(key, binding, line, instant + 180_000).also { reviews[key] = it }
    }

    @Synchronized private fun consume(key: String): Review? =
        reviews.remove(key)?.takeIf { it.expires > now() }

    @Synchronized private fun discard(ref: String) {
        reviews.entries.removeAll { it.value.line.ref == ref }
    }

    private fun blocked(reason: String) = siteStatus("blocked") { put("reason", reason) }

    private fun locked() = context.getSystemService(KeyguardManager::class.java).isDeviceLocked

    private fun JsonObject.field(key: String) =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content.orEmpty()

    private suspend fun directory() = PersonalDirectory(contacts.websiteContacts(), contacts.phoneNumbers())

    suspend fun handle(pairing: String, frame: JsonObject, valid: () -> Boolean): JsonObject {
        val fromPhone = "text_session" in frame
        val session = frame.field("text_session")
        fun current() = valid() && settings.pairing == pairing && settings.state.value.primaryPhone == true &&
            !settings.isPrivateModeActive() && (!fromPhone || session.isNotBlank() && !locked())
        fun paused() = if (fromPhone && locked()) siteStatus("locked") else blocked("session")
        if (!current()) return paused()
        val action = frame.field("action")
        val ledger = PersonalTextLedger(settings, pairing)
        val ref = frame.field("ref")
        val origin = siteDigest(pairing, session)
        try {
            if (action == "receipt_check") {
                if (fromPhone || frame.keys.any { it !in setOf("op", "id", "action") }) return blocked("action")
                val report = receiptDiagnostic(context, ledger)
                return if (current()) report else paused()
            }
            if (action == "status" || action == "send") {
                val id = frame.field("request_id")
                if (!ATTEMPT_ID.matches(id)) return blocked("request_id")
                val key = siteDigest(id)
                if (action == "status") {
                    var receipt = ledger.lookup(key)
                    // Wait briefly for sent callbacks on this exact submission.
                    // Neither a status check nor a callback can invoke send().
                    if (frame["wait_for_sent"] == JsonPrimitive(true)) {
                        for (pause in listOf(60L, 140L, 250L, 350L)) {
                            if (receipt?.awaitingSent != true || !current()) break
                            delay(pause)
                            receipt = ledger.lookup(key)
                        }
                    }
                    return if (current()) siteStatus(receipt?.status ?: "unknown") else paused()
                }
                if (!CONTACT_REF.matches(ref)) return blocked("ref")
                return sending.getOrPut(ref) { Mutex() }.withLock {
                    send(ledger, origin, ref, key, frame, ::current)
                }
            }
            if (action == "resolve") {
                val requested = frame.field("contact_ref")
                if (requested.isNotEmpty() && !CONTACT_REF.matches(requested)) return blocked("contact")
                val result = directory().resolve(frame.field("query"), requested,
                    spoken = frame["spoken"] == JsonPrimitive(true))
                return if (current()) result else paused()
            }
            if (!CONTACT_REF.matches(ref)) return blocked("ref")
            if (action == "revoke" || action == "grant") {
                val id = frame.field("request_id")
                if ("request_id" in frame && !ATTEMPT_ID.matches(id)) return blocked("request_id")
                val change = UUID.randomUUID().toString()
                changes[ref] = change
                if (action == "grant" && directory().byRef(ref) == null) return blocked("contact")
                // Revocation must still work after a permission loss or a changed
                // contact. It invalidates earlier approvals and in-flight lookups.
                synchronized(settings) {
                    if (!current() || change != changes[ref]) return paused()
                    if (!ledger.authorize(ref, action == "grant", id)) return blocked("request_id")
                    discard(ref)
                }
                return siteStatus("ok")
            }
            if (action != "inspect") return blocked("action")
            val target = directory().byRef(ref) ?: return blocked("contact")
            if (!current()) return paused()
            val reply = when (frame["reply"]) {
                null, JsonPrimitive(false) -> false
                JsonPrimitive(true) -> true
                else -> return blocked("reply")
            }
            val app = frame.field("app")
            val channel = dispatch.inspect(target, reply, app)
            val grant = ledger.grant(ref)
            val first = ledger.first(ref)
            val reviewed = review(ReviewedLine(origin, ref, grant, channel, app, reply, first))
            if (!current()) return paused()
            return siteStatus(if (channel.reason == "locked") "locked" else "ok") {
                target.describe(this)
                put("authorized", grant != null)
                put("channel", channel.name)
                put("route", reviewed.route)
                put("binding", reviewed.binding)
                put("first", first)
                put("available", channel.available)
                if (channel.reason.isNotEmpty()) put("reason", channel.reason)
            }
        } catch (_: TimeoutCancellationException) {
            return blocked("contacts")
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SecurityException) {
            return siteStatus("permission") { put("reason", "contacts") }
        } catch (_: Exception) {
            return if (action == "send") siteStatus("unknown") else blocked("unavailable")
        }
    }

    private suspend fun send(
        ledger: PersonalTextLedger, origin: String, ref: String, key: String, frame: JsonObject, current: () -> Boolean
    ): JsonObject {
        val body = frame.field("body")
        val route = frame.field("route")
        val fingerprint = siteDigest(origin, ref, route, body)
        fun prior(): JsonObject? = ledger.lookup(key)?.let {
            if (it.fingerprint != fingerprint) siteStatus("unknown") else siteStatus(it.status)
        }
        prior()?.let { return it }
        if (!current()) return blocked("session")
        if (body.length > 1600 || !body.startsWith(SIGNATURE) ||
            body.removePrefix(SIGNATURE).trim(' ', '·', ':', '-').isBlank() ||
            body.indexOf("🤖 Joan", SIGNATURE.length) >= 0) return blocked("body")
        val review = consume(route) ?: return blocked("route")
        val line = review.line
        val grant = line.grant ?: return blocked("grant")
        if (line.origin != origin || line.ref != ref || !line.channel.available ||
            "reply" in frame && frame["reply"] != JsonPrimitive(line.reply) ||
            "app" in frame && frame.field("app") != line.preferredApp) return blocked("route")
        fun valid() = current() && review.expires > now() && ledger.grant(ref) == grant &&
            context.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED
        if (!valid()) return blocked("grant")
        // Authorize only the number that still belongs exclusively to this exact
        // contact. No switch to a replacement contact, SIM or notification.
        val target = directory().byRef(ref) ?: return blocked("contact")
        currentCoroutineContext().ensureActive()
        if (!valid() || line.first != ledger.first(ref)) return blocked("changed")
        val attempt = PersonalAttempt(ref, fingerprint, createdAt = System.currentTimeMillis())
        try {
            if (!ledger.reserve(key, attempt, grant)) return prior() ?: blocked("grant")
        } catch (_: Exception) {
            // There has been no handoff if the reservation itself failed.
            return siteStatus("storage")
        }
        val result = try {
            dispatch.send(target, line.channel, line.preferredApp, body, key, attempt.nonce, { count ->
                checkNotNull(ledger.update(key, attempt.nonce) { it.copy(parts = count) })
            }, ::valid)
        } catch (_: Exception) {
            "unknown"
        }
        // An unavailable journal after dispatch must never trigger a second send.
        val saved = runCatching { ledger.update(key, attempt.nonce) { it.copy(result = result) } }.getOrNull()
        return siteStatus(saved?.status ?: result) {
            put("channel", line.channel.name)
            if (saved?.awaitingSent == true) put("receipt_pending", true)
        }
    }
}
