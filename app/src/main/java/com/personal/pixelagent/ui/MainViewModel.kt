package com.personal.pixelagent.ui

import android.Manifest
import android.app.Application
import android.app.KeyguardManager
import android.content.pm.PackageManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.personal.pixelagent.PixelAgentApp
import com.personal.pixelagent.agent.ResearchInterrupted
import com.personal.pixelagent.context.ActiveScreenContextService
import com.personal.pixelagent.context.CommunicationContextEngine
import com.personal.pixelagent.data.local.ConversationTurnEntity
import com.personal.pixelagent.data.local.MemoryCategory
import com.personal.pixelagent.data.local.MemoryEntity
import com.personal.pixelagent.data.local.NotificationRecordEntity
import com.personal.pixelagent.data.local.TraceLogEntity
import com.personal.pixelagent.data.local.TriageTier
import com.personal.pixelagent.data.local.TurnModality
import com.personal.pixelagent.data.local.UndoActionType
import com.personal.pixelagent.data.settings.AgentSettingsSnapshot
import com.personal.pixelagent.gatekeeper.GatekeeperNotificationListener
import com.personal.pixelagent.gatekeeper.InboxUpdate
import com.personal.pixelagent.network.DeviceLockedException
import com.personal.pixelagent.voice.LiveVoiceForegroundService
import com.personal.pixelagent.voice.LiveVoiceSessionState
import com.personal.pixelagent.widget.AgentVoiceWidgetProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import java.util.UUID

// Local diagnostics never display counts, names, or arbitrary provider text.
internal fun homeTextAccessSummary(result: JsonObject): String {
    val sources = result["sources"] as? JsonObject ?: return "Couldn’t check access. Try again."
    return listOf("sms" to "SMS", "mms" to "MMS", "notifications" to "Saved notifications", "contacts" to "Contacts")
        .joinToString(" · ") { (key, label) ->
            val state = when ((sources[key] as? JsonPrimitive)?.content) {
                "ok" -> "available"
                "partial" -> "limited"
                "permission" -> "permission needed"
                else -> "unavailable"
            }
            "$label $state"
        }
}

data class PermissionReadinessState(
    val listenerEnabled: Boolean = false,
    val accessibilityEnabled: Boolean = false,
    val micGranted: Boolean = false,
    val notificationsGranted: Boolean = false,
    val contactsGranted: Boolean = false,
    val smsGranted: Boolean = false,
    val sendSmsGranted: Boolean = false,
    val callLogGranted: Boolean = false,
    val calendarGranted: Boolean = false
) {
    val coreGatekeeperReady: Boolean
        get() = listenerEnabled && notificationsGranted
}

private data class TransientUiFlags(
    val isSendingText: Boolean = false,
    val isPairing: Boolean = false,
    val bannerError: String? = null,
    val notice: String? = null
)

data class MainUiState(
    val settings: AgentSettingsSnapshot,
    val permissions: PermissionReadinessState,
    val digestItems: List<NotificationRecordEntity>,
    val spamRecords: List<NotificationRecordEntity>,
    val alerts: List<NotificationRecordEntity>,
    val connection: String,
    val timeline: List<ConversationTurnEntity>,
    val activeMemories: List<MemoryEntity>,
    val recentTraces: List<TraceLogEntity>,
    val voiceSession: LiveVoiceSessionState,
    val isSendingText: Boolean,
    val isPairing: Boolean,
    val bannerError: String?,
    val notice: String?
) {
    val showSetupCard: Boolean
        get() = !settings.isPaired || !permissions.coreGatekeeperReady
    val connected: Boolean
        get() = settings.isPaired && connection == "Connected"
}

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val app: PixelAgentApp = application as PixelAgentApp
    private val container = app.container
    private val dao = container.database.agentDao()
    internal val picks = container.picks

    private val permissionsFlow = MutableStateFlow(readPermissionsSnapshot())
    private val transientFlags = MutableStateFlow(TransientUiFlags())
    private var ephemeralNoticeJob: Job? = null
    private var pairingJob: Job? = null

    private val _draft = MutableStateFlow("")
    val draft: StateFlow<String> = _draft
    fun editDraft(text: String) { _draft.value = text }

    fun notification(id: Long): Flow<List<NotificationRecordEntity>> = dao.observeNotification(id)

    fun history(before: Long, query: String, limit: Int) =
        dao.observeNotificationHistory(before, query.trim(), limit)

    private val _dismissed = MutableSharedFlow<NotificationRecordEntity>()
    val dismissed = _dismissed.asSharedFlow()

    // Removing the row disposes its composition. Finish the update and deliver
    // Undo in the view model even if the originating row is already gone.
    suspend fun dismissNotification(record: NotificationRecordEntity): Boolean =
        viewModelScope.async { setDismissed(record, true) }.await()

    fun undoDismissal(record: NotificationRecordEntity) {
        viewModelScope.launch { setDismissed(record, false) }
    }

    private suspend fun setDismissed(record: NotificationRecordEntity, dismissed: Boolean): Boolean {
        val result = try {
            withContext(Dispatchers.IO) {
                container.triageEngine.setInboxDismissed(record, dismissed)
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            showNotice(if (dismissed) "Couldn’t dismiss this notification." else "Couldn’t restore this notification.")
            return false
        }
        if (result == InboxUpdate.STALE) {
            showNotice("This notification has already changed.")
            return false
        }
        if (result == InboxUpdate.REFRESH_FAILED) {
            showNotice("Updated in Joan. Android’s notification shade may be out of date.")
        }
        if (dismissed) _dismissed.emit(record)
        return true
    }

    init {
        // The voice overlay can exit Private Mode while this activity is stopped.
        viewModelScope.launch {
            container.settingsStore.state.map { it.privateModeActive to it.isPaired }.distinctUntilChanged().drop(1).collect {
                _draft.value = ""
                transientFlags.update { it.copy(bannerError = null) }
            }
        }
    }

    private val coreDataFlow = combine(
        container.settingsStore.state,
        permissionsFlow,
        dao.observeActiveDigestItems(),
        dao.observeSpamRecords(),
        dao.observeActiveAlerts()
    ) { settings, perms, digest, spamList, alerts ->
        CoreSlice(settings, perms, digest, spamList, alerts)
    }

    private val streamDataFlow = combine(
        container.chatOrchestrator.timeline,
        dao.observeActiveMemories(),
        dao.observeRecentTraces(),
        LiveVoiceForegroundService.sessionState,
        transientFlags
    ) { timeline, memories, traces, voice, flags ->
        StreamSlice(timeline, memories, traces, voice, flags)
    }

    val uiState: StateFlow<MainUiState> = combine(
        coreDataFlow,
        streamDataFlow,
        container.joan.status
    ) { core, stream, status ->
        MainUiState(
            settings = core.settings,
            permissions = core.perms,
            digestItems = core.digest,
            spamRecords = core.spamList,
            alerts = core.alerts,
            connection = status,
            timeline = stream.timeline,
            activeMemories = stream.memories,
            recentTraces = stream.traces,
            voiceSession = stream.voice,
            isSendingText = stream.flags.isSendingText,
            isPairing = stream.flags.isPairing,
            bannerError = stream.flags.bannerError ?: core.settings.lastDegradedError,
            notice = stream.flags.notice
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = MainUiState(
            settings = container.settingsStore.state.value,
            permissions = permissionsFlow.value,
            digestItems = emptyList(),
            spamRecords = emptyList(),
            alerts = emptyList(),
            connection = container.joan.status.value,
            timeline = emptyList(),
            activeMemories = emptyList(),
            recentTraces = emptyList(),
            voiceSession = LiveVoiceForegroundService.sessionState.value,
            isSendingText = false,
            isPairing = false,
            bannerError = container.settingsStore.state.value.lastDegradedError,
            notice = null
        )
    )

    fun refreshPermissions() {
        permissionsFlow.value = readPermissionsSnapshot()
        viewModelScope.launch {
            container.zenModeController.removeLegacyGatekeeperRule()
            AgentVoiceWidgetProvider.requestRefresh(app)
        }
    }

    fun dismissBannerError() {
        transientFlags.update { it.copy(bannerError = null) }
        container.settingsStore.setLastDegradedError(null)
        viewModelScope.launch {
            val activeDigest = dao.getActiveDigestItems()
            container.channelsManager.refreshLiveSummaryNotification(
                activeDigestItems = activeDigest,
                gatekeeperEnabled = container.settingsStore.isGatekeeperEnabled(),
                degradedError = null
            )
            AgentVoiceWidgetProvider.requestRefresh(app)
        }
    }

    suspend fun refreshChat() {
        if (!container.settingsStore.isPaired) return
        container.joan.ensureConnected()
        try {
            container.chatOrchestrator.refresh()
        } catch (locked: DeviceLockedException) {
            throw locked
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (container.joan.status.value == "Connected") {
                reportError(e.message ?: "Couldn’t refresh the conversation.")
            }
        }
    }

    fun clearTemporary() {
        container.chatOrchestrator.clearTemporary()
    }

    private fun reportError(message: String) = transientFlags.update { it.copy(bannerError = message) }

    fun pair(payload: String) {
        if (transientFlags.value.isPairing || container.settingsStore.isPaired) return
        transientFlags.update { it.copy(isPairing = true, bannerError = null) }
        pairingJob = viewModelScope.launch {
            try {
                container.joan.pair(payload)
                container.settingsStore.setLastDegradedError(null)
                AgentVoiceWidgetProvider.requestRefresh(app)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                reportError(e.message ?: "Couldn’t pair. Check your internet connection and scan a fresh code.")
            } finally {
                transientFlags.update { it.copy(isPairing = false) }
            }
        }
    }

    fun cancelPairing() {
        pairingJob?.cancel()
    }

    fun unpair() {
        viewModelScope.launch {
            try {
                container.joan.unpair()
                picks.reset()
                _draft.value = ""
                clearTemporary()
                AgentVoiceWidgetProvider.requestRefresh(app)
            } catch (e: Exception) {
                reportError(e.message ?: "Couldn’t disconnect Joan.")
            }
        }
    }

    fun sendDraft(): Boolean {
        val text = draft.value.trim()
        if (text.isEmpty() || transientFlags.value.isSendingText || !uiState.value.connected) return false
        _draft.value = ""
        val wasPrivate = container.settingsStore.isPrivateModeActive()
        transientFlags.update { it.copy(isSendingText = true, bannerError = null) }
        viewModelScope.launch {
            try {
                val result = container.chatOrchestrator.sendUserMessage(text)
                if (result.exitedPrivateMode) showNotice("Private conversation cleared")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e !is ResearchInterrupted && container.settingsStore.isPaired &&
                    wasPrivate == container.settingsStore.isPrivateModeActive())
                    _draft.compareAndSet("", text)
                if (e !is DeviceLockedException) reportError(e.message ?: "Joan hasn’t confirmed this message.")
            } finally {
                transientFlags.update { it.copy(isSendingText = false) }
                if (wasPrivate != container.settingsStore.isPrivateModeActive()) _draft.value = ""
            }
        }
        return true
    }

    fun togglePrivateMode() {
        if (transientFlags.value.isSendingText || LiveVoiceForegroundService.sessionState.value.isActive) {
            reportError("Finish the current conversation turn first.")
            return
        }
        _draft.value = ""
        clearTemporary()
        viewModelScope.launch {
            if (container.settingsStore.isPrivateModeActive()) {
                container.toolExecutor.exitPrivateModeAndPurge()
                showNotice("Private conversation cleared")
            } else {
                ephemeralNoticeJob?.cancel()
                transientFlags.update { it.copy(notice = null) }
                container.toolExecutor.enterPrivateMode(
                    rationale = "User enabled Private Mode from workspace controls.",
                    sessionId = UUID.randomUUID().toString(),
                    modality = TurnModality.TEXT,
                    triggeringTurnId = null
                )
            }
        }
    }

    private fun showNotice(message: String) {
        ephemeralNoticeJob?.cancel()
        ephemeralNoticeJob = viewModelScope.launch {
            transientFlags.update { it.copy(notice = message) }
            delay(4_500L)
            transientFlags.update { it.copy(notice = null) }
        }
    }

    internal fun draftQuestion(pick: Pick): Boolean {
        if (container.settingsStore.isPrivateModeActive() || !container.settingsStore.isPaired) return false
        if (_draft.value.isNotBlank()) {
            showNotice("Finish your current draft before asking about this article.")
            return false
        }
        _draft.value = "What should I take away from this article you recommended? “${pick.title}” (${pick.source})\n${pick.url}"
        return true
    }

    fun setWebsiteRequests(enabled: Boolean) {
        viewModelScope.launch(Dispatchers.IO) { container.websites.setEnabled(enabled) }
    }

    fun setHomeTextHistory(enabled: Boolean) = container.joan.setHomeTextHistory(enabled)

    suspend fun checkHomeTextAccess(): String {
        if (app.getSystemService(KeyguardManager::class.java).isDeviceLocked ||
            !container.settingsStore.state.value.homeTextHistory) return "Unlock and enable home text history first."
        val request = buildJsonObject {
            put("sender", "")
            put("contact_ref", "")
            put("day", "today")
            put("offset", 0)
            put("count_only", true)
            put("unread", false)
            put("resolve_only", false)
        }
        return try {
            withTimeoutOrNull(5_000) {
                homeTextAccessSummary(withContext(Dispatchers.IO) { container.homeTexts.search(request) })
            } ?: "Access check timed out. Try again."
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            "Couldn’t check access. Try again."
        }
    }

    fun toggleGatekeeper() {
        viewModelScope.launch {
            val nextEnabled = !container.settingsStore.isGatekeeperEnabled()
            container.settingsStore.setGatekeeperEnabled(nextEnabled)
            val activeDigest = dao.getActiveDigestItems()
            container.channelsManager.refreshLiveSummaryNotification(
                activeDigestItems = activeDigest,
                gatekeeperEnabled = nextEnabled,
                degradedError = container.settingsStore.state.value.lastDegradedError
            )
            AgentVoiceWidgetProvider.requestRefresh(app)
        }
    }

    fun openNotificationItem(record: NotificationRecordEntity) {
        viewModelScope.launch {
            val senderKey = CommunicationContextEngine.buildSenderKey(
                record.packageName,
                record.shortcutId,
                record.sender.ifBlank { record.title }
            )
            val opened = container.actionIntentCache.openNotificationTarget(
                context = app,
                recordId = record.id,
                fallbackPackageName = record.packageName,
                senderKey = senderKey,
                senderDisplay = record.sender.ifBlank { record.title }
            )
            if (!opened) {
                transientFlags.update {
                    it.copy(bannerError = "Open ${record.appName} directly. This notification has expired.")
                }
            }
        }
    }

    fun canReply(record: NotificationRecordEntity): Boolean {
        val action = container.actionIntentCache.getByRecordId(record.id) ?: return false
        return action.packageName == record.packageName && action.sbnKey == record.sbnKey &&
            action.replyAction?.actionIntent != null && action.remoteInputs.orEmpty().any { it.allowFreeFormInput }
    }

    suspend fun sendConfirmedReply(record: NotificationRecordEntity, text: String) {
        check(text.isNotBlank() && dao.getNotificationById(record.id) == record && canReply(record)) {
            "This alert changed. Open the latest one to reply."
        }
        check(!app.getSystemService(KeyguardManager::class.java).isDeviceLocked) {
            "Unlock your phone to reply."
        }
        container.actionIntentCache.sendQuickReplyOrThrow(app, record.id, text)
        showNotice("Reply handed to ${record.appName}")
    }

    // Switching back to Today must not cancel a confirmed change midway through delivery.
    suspend fun changeNotification(
        record: NotificationRecordEntity, targetTier: TriageTier?, rule: String?, sessionId: String
    ) = viewModelScope.async {
        check(dao.getNotificationById(record.id) == record) { "The notification changed. Open it again." }
        val rationale = "Changed from notification details."
        val result = if (targetTier != null) {
            container.toolExecutor.executeTool(
                name = "reclassify_or_rescue_notification",
                args = buildJsonObject {
                    put("rationale", JsonPrimitive(rationale))
                    put("notification_id", JsonPrimitive(record.id))
                    put("new_tier", JsonPrimitive(targetTier.name))
                },
                sessionId = sessionId,
                modality = TurnModality.TEXT
            )
        } else {
            require(!rule.isNullOrBlank())
            container.toolExecutor.executeTool(
                name = "remember_preference_or_fact",
                args = buildJsonObject {
                    put("rationale", JsonPrimitive(rationale))
                    put("category", JsonPrimitive(MemoryCategory.PREFERENCE.name))
                    put("memory_statement", JsonPrimitive(rule))
                },
                sessionId = sessionId,
                modality = TurnModality.TEXT
            )
        }
        result["error"]?.jsonPrimitive?.content?.let { error(it) }
        Unit
    }.await()

    fun clearDigest(versions: Map<Long, Long>) {
        viewModelScope.launch {
            container.triageEngine.clearDigestVersions(versions)
        }
    }

    fun purgeAllSpam() {
        viewModelScope.launch {
            dao.purgeAllSpam()
            container.traceLogger.logDecision(
                subsystem = "SPAM_VAULT",
                eventType = "PURGE_SPAM",
                reasoningRationale = "User emptied disregarded spam vault.",
                decisionPayload = "purged_all_spam=true"
            )
        }
    }

    fun createMemoryFromUi(category: MemoryCategory, content: String) {
        val clean = content.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch {
            try {
                container.memoryRepository.saveMemory(
                    rationale = "User created rule directly in Rules & Memories sheet.",
                    category = category,
                    content = clean,
                    sourceSummary = "Added manually in Rules & Memories"
                )
            } catch (t: Throwable) {
                transientFlags.update {
                    it.copy(bannerError = "Could not save rule: ${t.message ?: t::class.java.simpleName}")
                }
            }
        }
    }

    fun updateMemoryFromUi(memoryId: Long, category: MemoryCategory, updatedContent: String) {
        val clean = updatedContent.trim()
        if (clean.isEmpty()) return
        viewModelScope.launch {
            try {
                container.memoryRepository.updateMemory(
                    rationale = "User edited rule #$memoryId in Rules & Memories sheet.",
                    memoryId = memoryId,
                    newContent = clean,
                    newCategory = category,
                    sourceSummary = "Edited in Rules & Memories"
                )
            } catch (t: Throwable) {
                transientFlags.update {
                    it.copy(bannerError = "Could not update rule: ${t.message ?: t::class.java.simpleName}")
                }
            }
        }
    }

    fun deactivateMemory(memoryId: Long) {
        viewModelScope.launch {
            try {
                container.memoryRepository.deactivateMemory(
                    rationale = "User deleted rule #$memoryId from Rules & Memories sheet.",
                    memoryId = memoryId
                )
            } catch (t: Throwable) {
                transientFlags.update {
                    it.copy(bannerError = "Could not delete rule: ${t.message ?: t::class.java.simpleName}")
                }
            }
        }
    }

    fun undoActionReceipt(turn: ConversationTurnEntity) {
        if (turn.undone || turn.undoActionType == UndoActionType.NONE) return
        viewModelScope.launch {
            try {
                when (turn.undoActionType) {
                    UndoActionType.DEACTIVATE_MEMORY -> {
                        val memoryId = turn.undoPayload?.toLongOrNull() ?: return@launch
                        container.memoryRepository.deactivateMemory(
                            rationale = "User tapped Undo on inline Action Receipt #${turn.id}.",
                            memoryId = memoryId
                        )
                    }
                    UndoActionType.REACTIVATE_MEMORY -> {
                        val memoryId = turn.undoPayload?.toLongOrNull() ?: return@launch
                        container.memoryRepository.reactivateMemory(
                            rationale = "User tapped Undo on rule deletion receipt #${turn.id}.",
                            memoryId = memoryId
                        )
                    }
                    UndoActionType.RESTORE_MEMORY_CONTENT -> {
                        val payloadJson = turn.undoPayload?.takeIf { it.isNotBlank() } ?: return@launch
                        val obj = Json.parseToJsonElement(payloadJson).jsonObject
                        val memoryId = obj["id"]?.jsonPrimitive?.longOrNull ?: return@launch
                        val prevCategory = obj["category"]?.jsonPrimitive?.content
                            ?.let { runCatching { MemoryCategory.valueOf(it) }.getOrNull() }
                        val prevContent = obj["content"]?.jsonPrimitive?.content ?: return@launch
                        val prevSource = obj["source"]?.jsonPrimitive?.content ?: "Restored via Undo"
                        container.memoryRepository.updateMemory(
                            rationale = "User tapped Undo on rule edit receipt #${turn.id}.",
                            memoryId = memoryId,
                            newContent = prevContent,
                            newCategory = prevCategory,
                            sourceSummary = prevSource
                        )
                    }
                    UndoActionType.RESTORE_VOICE -> return@launch
                    UndoActionType.RESTORE_NOTIFICATION_TIER -> {
                        val parts = turn.undoPayload?.split("|") ?: return@launch
                        if (parts.size == 2) {
                            val recordId = parts[0].toLongOrNull() ?: return@launch
                            val prevTier = runCatching { TriageTier.valueOf(parts[1]) }.getOrNull() ?: return@launch
                            val record = dao.getNotificationById(recordId) ?: return@launch
                            check(record.postedAt <= turn.timestamp && !record.clearedFromDigest) {
                                "That notification has changed. Check it before moving it again."
                            }
                            dao.updateNotificationTier(recordId, prevTier, cleared = false)
                            when (prevTier) {
                                TriageTier.URGENT, TriageTier.PASSTHROUGH_ERROR -> {
                                    container.channelsManager.postUrgentBreakthrough(
                                        recordId = recordId,
                                        appName = record.appName,
                                        title = record.title,
                                        body = record.body,
                                        cachedActions = container.actionIntentCache.getByRecordId(recordId),
                                        sourcePostedAt = record.postedAt,
                                        isErrorPassthrough = prevTier == TriageTier.PASSTHROUGH_ERROR,
                                        allowSound = false
                                    )
                                }
                                TriageTier.SUMMARY, TriageTier.SPAM -> {
                                    container.channelsManager.cancelUrgentNotification(recordId)
                                }
                            }
                            val activeDigest = dao.getActiveDigestItems()
                            container.channelsManager.refreshLiveSummaryNotification(
                                activeDigestItems = activeDigest,
                                gatekeeperEnabled = container.settingsStore.isGatekeeperEnabled(),
                                degradedError = container.settingsStore.state.value.lastDegradedError
                            )
                            AgentVoiceWidgetProvider.requestRefresh(app)
                        }
                    }
                    UndoActionType.NONE -> Unit
                }
                dao.markTurnUndone(turn.id)
            } catch (t: Throwable) {
                transientFlags.update {
                    it.copy(bannerError = "Undo failed: ${t.message ?: t::class.java.simpleName}")
                }
            }
        }
    }

    private fun readPermissionsSnapshot(): PermissionReadinessState {
        fun granted(perm: String): Boolean =
            ContextCompat.checkSelfPermission(app, perm) == PackageManager.PERMISSION_GRANTED

        return PermissionReadinessState(
            listenerEnabled = GatekeeperNotificationListener.isEnabled(app),
            accessibilityEnabled = ActiveScreenContextService.isEnabled(app),
            micGranted = granted(Manifest.permission.RECORD_AUDIO),
            notificationsGranted = granted(Manifest.permission.POST_NOTIFICATIONS),
            contactsGranted = granted(Manifest.permission.READ_CONTACTS),
            smsGranted = granted(Manifest.permission.READ_SMS),
            sendSmsGranted = granted(Manifest.permission.SEND_SMS),
            callLogGranted = granted(Manifest.permission.READ_CALL_LOG),
            calendarGranted = granted(Manifest.permission.READ_CALENDAR)
        )
    }

    private data class CoreSlice(
        val settings: AgentSettingsSnapshot,
        val perms: PermissionReadinessState,
        val digest: List<NotificationRecordEntity>,
        val spamList: List<NotificationRecordEntity>,
        val alerts: List<NotificationRecordEntity>
    )

    private data class StreamSlice(
        val timeline: List<ConversationTurnEntity>,
        val memories: List<MemoryEntity>,
        val traces: List<TraceLogEntity>,
        val voice: LiveVoiceSessionState,
        val flags: TransientUiFlags
    )
}
