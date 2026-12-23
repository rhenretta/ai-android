package com.personal.pixelagent.network

import com.personal.pixelagent.data.settings.SecureSettingsStore
import java.util.UUID
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

private val BEFORE_SUBMISSION = setOf(
    "blocked", "locked", "unavailable", "permission", "sms_permission", "sms_app_op", "sim",
    "sms_setup", "sms_encoding", "storage"
)
private val PART_FAILURES = setOf(
    "sms_no_service", "sms_radio_off", "sms_limit", "sms_rejected", "sms_encoding", "sim", "sms_failed", "sms_permission"
)
private val NOT_SENT = BEFORE_SUBMISSION + PART_FAILURES

/** Keep only opaque contact and attempt references. The text, full number, names,
 * live reply actions, and the carrier's raw status report never enter the journal. */
@Serializable
internal data class PersonalAttempt(
    val ref: String,
    val fingerprint: String,
    val nonce: String = UUID.randomUUID().toString(),
    val result: String = "unknown",
    val parts: Int = 0,
    val sent: Set<Int> = emptySet(),
    val delivered: Set<Int> = emptySet(),
    // Earlier journals recorded only that some callback failed, without its part or cause.
    val failed: Boolean = false,
    val createdAt: Long? = null,
    private val failures: Map<Int, String> = emptyMap(),
    private val uncertain: Set<Int> = emptySet()
) {
    val failedCount: Int? get() = if (failed) null else failures.size
    val handoff: String get() = when (result) {
        "submitted", "sms_submitted", in BEFORE_SUBMISSION -> result
        else -> "unknown"
    }

    // A failure for one part may arrive while the other sent callbacks are
    // still in flight. Never wait on a carrier delivery report.
    val awaitingSent: Boolean get() = !failed && parts in 1..64 &&
        (handoff == "sms_submitted" || handoff == "unknown") &&
        (0 until parts).any { it !in sent && it !in failures && it !in uncertain }

    // A callback can arrive before dispatch returns, after a timeout, or after
    // process restart. Derive the result from the entire set on every read.
    val status: String get() {
        if (failed || parts !in 0..64 || !sent.containsAll(delivered) ||
            sent.any { it !in 0 until parts || it in failures } ||
            failures.any { (index, cause) -> index !in 0 until parts || cause !in PART_FAILURES }) return "unknown"
        if (result in BEFORE_SUBMISSION)
            return if (sent.isEmpty() && failures.isEmpty() && uncertain.isEmpty()) result else "unknown"
        if (parts == 0) return if (result == "submitted") "submitted" else "unknown"
        if (failures.isNotEmpty() && sent.isNotEmpty()) return "sms_partial"
        if (uncertain.any { it !in sent }) return "unknown"
        if (failures.size == parts) return failures.values.toSet().singleOrNull() ?: "sms_failed"
        if (failures.isNotEmpty()) return "unknown"
        if (delivered.size == parts) return "delivered"
        if (sent.size == parts) return "sent"
        return if (result == "sms_submitted") "sms_submitted" else "unknown"
    }

    fun receipt(index: Int, outcome: String): PersonalAttempt {
        if (parts !in 1..64 || index !in 0 until parts) return this
        return when (outcome) {
            "sent" -> copy(sent = sent + index)
            "delivered" -> copy(sent = sent + index, delivered = delivered + index)
            "unknown" -> copy(uncertain = uncertain + index)
            "failed", in PART_FAILURES -> {
                val prior = failures[index]
                val cause = if (outcome == "failed" || prior != null && prior != outcome) "sms_failed" else outcome
                copy(failures = failures + (index to cause))
            }
            else -> this
        }
    }
}

internal class PersonalTextLedger(private val settings: SecureSettingsStore, private val owner: String) {
    private fun grants() = settings.personalTextData(owner, true)?.let {
        Json.decodeFromString<Map<String, String>>(it)
    }.orEmpty()

    private fun attempts() = settings.personalTextData(owner, false)?.let {
        Json.decodeFromString<Map<String, PersonalAttempt>>(it)
    }.orEmpty()

    fun grant(ref: String) = grants()[ref]

    fun authorize(ref: String, enable: Boolean, id: String): Boolean = synchronized(settings) {
        val current = grants()
        // Store the operation and grant in a single commit. A delayed duplicate
        // grant must never reverse a subsequent revocation (or vice versa).
        val operation = "op/" + siteDigest(id)
        val fingerprint = siteDigest(ref, enable.toString())
        if (id.isNotEmpty() && operation in current)
            return@synchronized current[operation] == fingerprint && (ref in current) == enable
        val changed = current.toMutableMap()
        if (enable) changed[ref] = UUID.randomUUID().toString() else changed.remove(ref)
        if (id.isNotEmpty()) changed[operation] = fingerprint
        settings.savePersonalTextData(owner, true, Json.encodeToString(changed))
        true
    }

    fun first(ref: String) = attempts().values.none { it.ref == ref && it.status !in NOT_SENT }

    fun lookup(key: String) = attempts()[key]

    // Updating an older attempt with a late callback preserves insertion order.
    fun latest(): PersonalAttempt? = synchronized(settings) { attempts().values.lastOrNull() }

    /** Unknown is persisted before a call can cross into another process. An
     * interrupted attempt is never eligible for an implicit retry or SMS fallback. */
    fun reserve(key: String, attempt: PersonalAttempt, authority: String): Boolean = synchronized(settings) {
        val journal = attempts()
        if (key in journal || grant(attempt.ref) != authority) return@synchronized false
        settings.savePersonalTextData(owner, false, Json.encodeToString(journal + (key to attempt)))
        true
    }

    fun update(key: String, nonce: String, transform: (PersonalAttempt) -> PersonalAttempt): PersonalAttempt? =
        synchronized(settings) {
            val journal = attempts()
            val prior = journal[key]?.takeIf { it.nonce == nonce } ?: return@synchronized null
            val next = transform(prior)
            if (next != prior)
                settings.savePersonalTextData(owner, false, Json.encodeToString(journal + (key to next)))
            next
        }
}
