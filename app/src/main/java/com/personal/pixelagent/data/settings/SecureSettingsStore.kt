package com.personal.pixelagent.data.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import com.personal.pixelagent.gatekeeper.CapturedNotificationPayload
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import androidx.security.crypto.MasterKey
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
    val lastDegradedError: String?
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

    private val _state = MutableStateFlow(readSnapshot())
    val state: StateFlow<AgentSettingsSnapshot> = _state.asStateFlow()

    internal val pairing: String? get() = prefs.getString("joan_pairing", null)
    val isPaired: Boolean get() = prefs.contains("joan_pairing")

    @Synchronized internal fun savePairing(endpoint: String?, credential: String?) {
        check(prefs.edit().putString("joan_endpoint", endpoint)
            .putString("joan_pairing", credential)
            .apply { if (credential != pairing) remove("joan_picks") }
            .remove(KEY_LAST_DEGRADED_ERROR).commit()) { "Failed to save pairing." }
        refresh()
    }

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
        if (pending != null && pending.postedAt <= through) prefs.edit().remove(key).apply()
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
        privateModeActive = isPrivateModeActive(),
        triageModel = getTriageModel(),
        triageThinkingLevel = getTriageThinkingLevel(),
        lastDegradedError = prefs.getString(KEY_LAST_DEGRADED_ERROR, null)
    )

    companion object {
        const val DEFAULT_TRIAGE_MODEL = "gpt-6.1-terra"
        const val LIGHT_TRIAGE_MODEL = "gpt-6-luna"
        const val DEFAULT_TRIAGE_THINKING_LEVEL = "low"
        val SUPPORTED_THINKING_LEVELS = setOf("low", "medium", "high")

        private const val KEY_GATEKEEPER_ENABLED = "gatekeeper_enabled"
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
