package com.personal.pixelagent.data.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import com.personal.pixelagent.gatekeeper.CapturedNotificationPayload
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import androidx.security.crypto.MasterKey
import java.util.UUID
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

data class PrivateSessionBounds(
    val startTurnId: Long,
    val startMemoryId: Long,
    val startTraceId: Long
)

data class AgentSettingsSnapshot(
    val isPaired: Boolean,
    val joanEndpoint: String,
    val gatekeeperEnabled: Boolean,
    val privateModeActive: Boolean,
    val triageModel: String,
    val triageThinkingLevel: String,
    val lastDegradedError: String?,
    val homeTextHistory: Boolean = false,
    val websiteRequests: Boolean = false,
    val primaryPhone: Boolean? = null
)

class SecureSettingsStore internal constructor(
    private val prefs: SharedPreferences
) {
    constructor(context: Context) : this(
        EncryptedSharedPreferences.create(
            context.applicationContext,
            "pixel_agent_secure_prefs",
            MasterKey.Builder(context.applicationContext)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build(),
            EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
            EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
        )
    )

    init {
        // Earlier versions saved a single review failure as a permanent connection warning.
        if (prefs.getString(KEY_LAST_DEGRADED_ERROR, null) == "Using local rules. Joan is unavailable.") {
            prefs.edit().remove(KEY_LAST_DEGRADED_ERROR).apply()
        }
    }

    private val _state = MutableStateFlow(readSnapshot())
    val state: StateFlow<AgentSettingsSnapshot> = _state.asStateFlow()

    // Snapshot a grant without decrypting preferences on the notification listener thread.
    @Volatile internal var historyGrant = prefs.getString(KEY_HOME_TEXT_GRANT, null)
        private set

    internal val pairing: String? get() = prefs.getString("joan_pairing", null)
    val isPaired: Boolean get() = prefs.contains("joan_pairing")

    @Synchronized internal fun savePairing(endpoint: String?, credential: String?) {
        check(credential == null || !cleanupRequired()) { "Finishing cleanup. Try pairing again in a moment." }
        check(prefs.edit().putString("joan_endpoint", endpoint)
            .apply {
                // EncryptedSharedPreferences can retain a null value as a present key.
                if (credential == null) remove("joan_pairing") else putString("joan_pairing", credential)
                if (credential != pairing) {
                    remove("joan_picks")
                    remove("joan_pending")
                    remove("joan_removals")
                    remove("joan_primary")
                    remove(WAKE_BINDING)
                    remove(WAKE_NONCES)
                    remove(PERSONAL_GRANTS)
                    remove(PERSONAL_ATTEMPTS)
                    remove("joan_install")
                    remove(KEY_HOME_TEXT_GRANT)
                    remove(KEY_LINKED_ALERTS)
                    remove(WEBSITE_GRANT)
                    remove(WEBSITE_DATA)
                    remove(WEBSITE_DISABLED)
                }
            }
            .remove(KEY_LAST_DEGRADED_ERROR).commit()) { "Failed to save pairing." }
        historyGrant = prefs.getString(KEY_HOME_TEXT_GRANT, null)
        refresh()
    }

    // Revoke the exact authenticated pairing in a single durable write. The only
    // remaining transport data is a scoped receipt which cannot authorize requests.
    @Synchronized internal fun beginRemoval(expected: String, device: String, ticket: String): Boolean {
        if (expected != pairing) return false
        val edit = prefs.edit()
        val remove = setOf(WAKE_BINDING, WAKE_NONCES, PERSONAL_GRANTS, PERSONAL_ATTEMPTS, "joan_primary", "joan_pairing", "joan_endpoint", "joan_picks", "joan_pending", "joan_removals",
            KEY_HOME_TEXT_GRANT, KEY_LINKED_ALERTS, WEBSITE_GRANT, WEBSITE_DATA, WEBSITE_DISABLED,
            KEY_LAST_DEGRADED_ERROR, KEY_PRIVATE_MODE_ACTIVE, KEY_PRIVATE_START_TURN_ID,
            KEY_PRIVATE_START_MEMORY_ID, KEY_PRIVATE_START_TRACE_ID)
        prefs.all.keys.filter { it.startsWith("pending.") || it in remove }.forEach { edit.remove(it) }
        check(edit.putString("cleanup.$device", ticket).putString("cleanup_device", device).commit())
        historyGrant = null
        refresh()
        return true
    }

    @Synchronized internal fun cleanupRequired(): Boolean = prefs.contains("cleanup_device")

    @Synchronized internal fun finishRemoval() {
        check(!isPaired && cleanupRequired())
        check(prefs.edit().remove("cleanup_device").remove("joan_install").commit())
    }

    @Synchronized internal fun cleanupReceipts(): List<String> = prefs.all.mapNotNull { (key, value) ->
        if (key.startsWith("cleanup.")) value as? String else null
    }

    @Synchronized internal fun acknowledgeCleanup(device: String, ticket: String) {
        if (prefs.getString("cleanup.$device", null) == ticket)
            check(prefs.edit().remove("cleanup.$device").commit())
    }

    @Synchronized internal fun pendingRemovals() =
        prefs.getStringSet("joan_removals", emptySet()).orEmpty().toSet()

    @Synchronized internal fun changePendingRemoval(expected: String, target: String, pending: Boolean) {
        if (expected != pairing) return
        val updated = if (pending) pendingRemovals() + target else pendingRemovals() - target
        check(prefs.edit().putStringSet("joan_removals", updated).commit())
    }

    @Synchronized internal fun installTicket() = prefs.getString("joan_install", null)

    @Synchronized internal fun saveInstallTicket(expected: String, value: String?) {
        check(expected == pairing)
        val editor = prefs.edit()
        if (value == null) editor.remove("joan_install") else editor.putString("joan_install", value)
        check(editor.commit())
    }

    // Only a definitive role response from the authenticated hub changes this.
    // On demotion, clear the website outbox before any reconnect workers resume.
    @Synchronized internal fun phoneRole(expected: String, primary: Boolean) {
        if (expected != pairing || state.value.primaryPhone == primary) return
        val edit = prefs.edit().putBoolean("joan_primary", primary)
        if (!primary) {
            edit.remove(WEBSITE_GRANT).remove(WEBSITE_DATA).remove(WEBSITE_DISABLED)
            // Keep send receipts for duplicate suppression, never sending authority.
            edit.remove(PERSONAL_GRANTS).remove(WAKE_BINDING).remove(WAKE_NONCES)
        }
        check(edit.commit())
        refresh()
    }

    // The opaque value sent through FCM is independent of the device ID,
    // WebSocket credentials and FCM token. Demotion and re-pairing rotate it.
    @Synchronized internal fun wakeBinding(expected: String): String? {
        if (pairing != expected || state.value.primaryPhone != true || isPrivateModeActive()) return null
        prefs.getString(WAKE_BINDING, null)?.let { return it }
        val value = UUID.randomUUID().toString().replace("-", "")
        return value.takeIf { prefs.edit().putString(WAKE_BINDING, value).commit() }
    }

    @Synchronized internal fun wakeEnabled(binding: String): Boolean =
        isPaired && state.value.primaryPhone == true && !isPrivateModeActive() &&
            binding == prefs.getString(WAKE_BINDING, null)

    @Synchronized internal fun claimWake(binding: String, nonce: String, expires: Long, now: Long): Boolean {
        if (!wakeEnabled(binding)) return false
        val recent = prefs.getStringSet(WAKE_NONCES, emptySet()).orEmpty()
            .filterTo(mutableSetOf()) { (it.substringAfter('/').toLongOrNull() ?: 0L) > now }
        if (recent.size >= 64 || recent.any { it.substringBefore('/') == nonce }) return false
        recent.add("$nonce/$expires")
        return prefs.edit().putStringSet(WAKE_NONCES, recent).commit()
    }

    @Synchronized internal fun personalTextData(expected: String, grants: Boolean): String? {
        check(expected == pairing)
        return prefs.getString(if (grants) PERSONAL_GRANTS else PERSONAL_ATTEMPTS, null)
    }

    @Synchronized internal fun savePersonalTextData(expected: String, grants: Boolean, value: String) {
        check(expected == pairing && (!grants || state.value.primaryPhone == true))
        check(prefs.edit().putString(if (grants) PERSONAL_GRANTS else PERSONAL_ATTEMPTS, value).commit())
    }

    // These three keys are part of the encrypted, pairing-bound phone journal.
    // A stale worker cannot commit after a disable/re-enable or account change.
    @Synchronized internal fun websiteGrant(): String? = prefs.getString(WEBSITE_GRANT, null)
    @Synchronized internal fun websiteDisableTicket(): String? = prefs.getString(WEBSITE_DISABLED, null)
    @Synchronized internal fun ackWebsiteDisable(ticket: String) {
        if (ticket == websiteDisableTicket()) prefs.edit().remove(WEBSITE_DISABLED).apply()
    }

    @Synchronized internal fun enableWebsites(enabled: Boolean) {
        if (!isPaired || enabled && state.value.primaryPhone == false || enabled == state.value.websiteRequests) return
        val editor = prefs.edit().remove(WEBSITE_DATA)
        if (enabled) editor.putString(WEBSITE_GRANT, UUID.randomUUID().toString())
        else editor.remove(WEBSITE_GRANT).putString(WEBSITE_DISABLED, UUID.randomUUID().toString())
        check(editor.commit())
        refresh()
    }

    @Synchronized internal fun websiteData(grant: String): String? {
        check(grant == websiteGrant())
        return prefs.getString(WEBSITE_DATA, null)
    }

    @Synchronized internal fun saveWebsiteData(grant: String, data: String) {
        check(grant == websiteGrant())
        check(prefs.edit().putString(WEBSITE_DATA, data).commit())
    }

    // A new grant never authorizes a lookup started before revocation, even
    // if the user switches access back on before the provider responds.
    @Synchronized internal fun setHomeTextHistory(enabled: Boolean) {
        if (enabled && pairing == null) return
        if (enabled == (historyGrant != null)) return
        val editor = prefs.edit().remove(KEY_LINKED_ALERTS)
        val grant = if (enabled) UUID.randomUUID().toString() else null
        if (grant != null) editor.putString(KEY_HOME_TEXT_GRANT, grant)
        else editor.remove(KEY_HOME_TEXT_GRANT)
        editor.apply()
        historyGrant = grant
        refresh()
    }

    @Synchronized internal fun linkedAlerts(grant: String): String? =
        if (prefs.getString(KEY_HOME_TEXT_GRANT, null) == grant) prefs.getString(KEY_LINKED_ALERTS, null) else null

    @Synchronized internal fun saveLinkedAlerts(grant: String, data: String) {
        if (prefs.getString(KEY_HOME_TEXT_GRANT, null) == grant) prefs.edit().putString(KEY_LINKED_ALERTS, data).apply()
    }

    @Synchronized internal fun homeTextGrant(identity: String): String? =
        if (identity == pairing) prefs.getString(KEY_HOME_TEXT_GRANT, null) else null

    @Synchronized internal fun pickLibrary(): String? = prefs.getString("joan_picks", null)

    @Synchronized internal fun savePickLibrary(identity: String, data: String): Boolean {
        if (identity != pairing || isPrivateModeActive()) return false
        prefs.edit().putString("joan_picks", data).apply()
        return true
    }

    internal var uncertainRequest: String?
        get() = prefs.getString("joan_pending", null)
        set(value) { check(prefs.edit().putString("joan_pending", value).commit()) }

    fun isGatekeeperEnabled(): Boolean = prefs.getBoolean(KEY_GATEKEEPER_ENABLED, true)

    fun setGatekeeperEnabled(enabled: Boolean) {
        prefs.edit().putBoolean(KEY_GATEKEEPER_ENABLED, enabled).apply()
        refresh()
    }

    fun getZenRuleId(): String? = prefs.getString(KEY_ZEN_RULE_ID, null)

    fun setZenRuleId(ruleId: String?) {
        prefs.edit().apply {
            if (ruleId == null) remove(KEY_ZEN_RULE_ID) else putString(KEY_ZEN_RULE_ID, ruleId)
        }.apply()
    }

    fun getTriageModel(): String = prefs.getString(KEY_TRIAGE_MODEL, DEFAULT_TRIAGE_MODEL) ?: DEFAULT_TRIAGE_MODEL

    fun setTriageModel(model: String) {
        val clean = model.trim()
        require(clean.isNotEmpty()) { "Triage model cannot be blank." }
        prefs.edit().putString(KEY_TRIAGE_MODEL, clean).apply()
        refresh()
    }

    fun getTriageThinkingLevel(): String =
        prefs.getString(KEY_TRIAGE_THINKING_LEVEL, DEFAULT_TRIAGE_THINKING_LEVEL) ?: DEFAULT_TRIAGE_THINKING_LEVEL

    fun setTriageThinkingLevel(level: String) {
        val clean = level.trim().lowercase()
        require(clean in SUPPORTED_THINKING_LEVELS) {
            "Unsupported thinking level '$level'. Supported levels: low, medium, high."
        }
        prefs.edit().putString(KEY_TRIAGE_THINKING_LEVEL, clean).apply()
        refresh()
    }

    fun setLastDegradedError(error: String?) {
        prefs.edit().apply {
            if (error == null) remove(KEY_LAST_DEGRADED_ERROR) else putString(KEY_LAST_DEGRADED_ERROR, error)
        }.apply()
        refresh()
    }

    fun isPrivateModeActive(): Boolean = prefs.getBoolean(KEY_PRIVATE_MODE_ACTIVE, false)

    fun enterPrivateMode(bounds: PrivateSessionBounds) {
        if (isPrivateModeActive()) return
        prefs.edit()
            .putBoolean(KEY_PRIVATE_MODE_ACTIVE, true)
            .putLong(KEY_PRIVATE_START_TURN_ID, bounds.startTurnId)
            .putLong(KEY_PRIVATE_START_MEMORY_ID, bounds.startMemoryId)
            .putLong(KEY_PRIVATE_START_TRACE_ID, bounds.startTraceId)
            .apply()
        refresh()
    }

    fun getPrivateSessionBounds(): PrivateSessionBounds? {
        if (!isPrivateModeActive()) return null
        return PrivateSessionBounds(
            startTurnId = prefs.getLong(KEY_PRIVATE_START_TURN_ID, 0L),
            startMemoryId = prefs.getLong(KEY_PRIVATE_START_MEMORY_ID, 0L),
            startTraceId = prefs.getLong(KEY_PRIVATE_START_TRACE_ID, 0L)
        )
    }

    fun exitPrivateModeAndConsumeBounds(): PrivateSessionBounds? {
        val bounds = getPrivateSessionBounds()
        prefs.edit()
            .putBoolean(KEY_PRIVATE_MODE_ACTIVE, false)
            .remove(KEY_PRIVATE_START_TURN_ID)
            .remove(KEY_PRIVATE_START_MEMORY_ID)
            .remove(KEY_PRIVATE_START_TRACE_ID)
            .apply()
        refresh()
        return bounds
    }

    // Commit before canceling a source notification. A superseded worker may
    // never erase a newer journal entry for the same Android notification key.
    @Synchronized internal fun stage(payload: CapturedNotificationPayload): Boolean {
        val key = "pending." + payload.sbnKey
        return prefs.edit().putString(key, Json.encodeToString(payload)).commit()
    }

    @Synchronized internal fun finished(source: String, through: Long) {
        val key = "pending.$source"
        val pending = prefs.getString(key, null)?.let { Json.decodeFromString<CapturedNotificationPayload>(it) }
        if (pending != null && pending.postedAt <= through) {
            prefs.edit().remove(key).apply()
            if (state.value.lastDegradedError == RECOVERY_WARNING && prefs.all.keys.none { it.startsWith("pending.") }) {
                setLastDegradedError(null)
            }
        }
    }

    @Synchronized internal fun pendingNotifications(): List<CapturedNotificationPayload> =
        prefs.all.mapNotNull { (key, value) ->
            if (key.startsWith("pending.") && value is String)
                runCatching { Json.decodeFromString<CapturedNotificationPayload>(value) }.getOrNull()
            else null
        }

    private fun refresh() {
        _state.value = readSnapshot()
    }

    private fun readSnapshot(): AgentSettingsSnapshot = AgentSettingsSnapshot(
        isPaired = isPaired,
        joanEndpoint = prefs.getString("joan_endpoint", null).orEmpty(),
        gatekeeperEnabled = isGatekeeperEnabled(),
        homeTextHistory = prefs.contains(KEY_HOME_TEXT_GRANT),
        websiteRequests = prefs.contains(WEBSITE_GRANT),
        primaryPhone = if (prefs.contains("joan_primary")) prefs.getBoolean("joan_primary", false) else null,
        privateModeActive = isPrivateModeActive(),
        triageModel = getTriageModel(),
        triageThinkingLevel = getTriageThinkingLevel(),
        lastDegradedError = prefs.getString(KEY_LAST_DEGRADED_ERROR, null)
    )

    companion object {
        internal const val RECOVERY_WARNING = "Notification saved. Waiting for recovery."
        const val DEFAULT_TRIAGE_MODEL = "gpt-6.1-terra"
        const val LIGHT_TRIAGE_MODEL = "gpt-6-luna"
        const val DEFAULT_TRIAGE_THINKING_LEVEL = "low"
        val SUPPORTED_THINKING_LEVELS = setOf("low", "medium", "high")

        private const val KEY_GATEKEEPER_ENABLED = "gatekeeper_enabled"
        private const val WAKE_BINDING = "wake_binding"
        private const val WAKE_NONCES = "wake_nonces"
        private const val PERSONAL_GRANTS = "personal_text_grants"
        private const val PERSONAL_ATTEMPTS = "personal_text_attempts"
        private const val WEBSITE_GRANT = "websites_grant"
        private const val WEBSITE_DISABLED = "websites_disabled"
        private const val WEBSITE_DATA = "websites_data"
        private const val KEY_HOME_TEXT_GRANT = "joan_home_text_grant"
        private const val KEY_LINKED_ALERTS = "joan_linked_text_alerts"
        private const val KEY_ZEN_RULE_ID = "zen_rule_id"
        private const val KEY_TRIAGE_MODEL = "openai_triage_model"
        private const val KEY_TRIAGE_THINKING_LEVEL = "triage_thinking_level"
        private const val KEY_LAST_DEGRADED_ERROR = "last_degraded_error"
        private const val KEY_PRIVATE_MODE_ACTIVE = "private_mode_active"
        private const val KEY_PRIVATE_START_TURN_ID = "private_start_turn_id"
        private const val KEY_PRIVATE_START_MEMORY_ID = "private_start_memory_id"
        private const val KEY_PRIVATE_START_TRACE_ID = "private_start_trace_id"
    }
}
