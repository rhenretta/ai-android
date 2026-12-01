package com.personal.pixelagent.gatekeeper

import android.app.Notification
import android.content.Context
import com.personal.pixelagent.agent.TriageContract
import com.personal.pixelagent.agent.TriageVerdict
import com.personal.pixelagent.context.CommunicationContextEngine
import com.personal.pixelagent.context.SeenMessageTracker
import com.personal.pixelagent.data.local.AgentDao
import com.personal.pixelagent.data.local.NotificationRecordEntity
import com.personal.pixelagent.data.local.TriageTier
import com.personal.pixelagent.data.memory.MemoryRepository
import com.personal.pixelagent.data.memory.RetrievedMemoryContext
import com.personal.pixelagent.data.settings.SecureSettingsStore
import com.personal.pixelagent.network.OpenAiResponsesClient
import com.personal.pixelagent.observability.TraceLogger
import com.personal.pixelagent.widget.AgentVoiceWidgetProvider
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

data class CapturedNotificationPayload(
    val sbnKey: String,
    val shortcutId: String?,
    val packageName: String,
    val appName: String,
    val category: String?,
    val isConversationShortcut: Boolean,
    val sender: String,
    val title: String,
    val body: String,
    val messagingThreadLines: List<String>,
    val postedAt: Long,
    val allowSound: Boolean,
    val isGroupConversation: Boolean? = null
)

internal fun TriageVerdict.applyDirectTextDefault(
    isGroupConversation: Boolean?,
    memories: RetrievedMemoryContext
): TriageVerdict {
    if (isGroupConversation != false || tier != TriageTier.SUMMARY) return this
    val citedRuleExists = matchedHoldRuleId != null &&
        (memories.standingDirectives + memories.relevantMemories).any { it.id == matchedHoldRuleId }
    if (citedRuleExists) return this

    return TriageVerdict(
        rationale = "Direct texts alert by default. No matching user rule was cited to hold this message.",
        tier = TriageTier.URGENT
    )
}

class NotificationTriageEngine(
    private val context: Context,
    private val dao: AgentDao,
    private val settingsStore: SecureSettingsStore,
    private val contextEngine: CommunicationContextEngine,
    private val seenMessageTracker: SeenMessageTracker,
    private val memoryRepository: MemoryRepository,
    private val interactionsClient: OpenAiResponsesClient,
    private val actionIntentCache: ActionIntentCache,
    private val channelsManager: NotificationChannelsManager,
    private val traceLogger: TraceLogger
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val clockFmt: DateTimeFormatter =
        DateTimeFormatter.ofPattern("EEEE, MMM d, yyyy h:mm a z", Locale.US)

    private val routingMutex = Mutex()

    suspend fun evaluateAndRoute(payload: CapturedNotificationPayload) {
        val startedNanos = System.nanoTime()
        val threadJson = json.encodeToString(payload.messagingThreadLines)
        val latest = dao.getLatestNotificationForKey(payload.sbnKey)
        if (latest != null && latest.postedAt > payload.postedAt) return
        if (latest != null && latest.errorContext == null &&
            (!latest.clearedFromDigest || latest.postedAt == payload.postedAt) &&
            latest.title == payload.title && latest.body == payload.body && latest.sender == payload.sender &&
            latest.threadMessagesJson == threadJson && latest.category == payload.category &&
            latest.shortcutId == payload.shortcutId
        ) {
            actionIntentCache.bindRecordId(latest.id, payload.sbnKey)
            if (!latest.clearedFromDigest && latest.tier.showsUrgentAlert()) {
                routingMutex.withLock {
                    if (dao.getNotificationById(latest.id) == latest) {
                        channelsManager.updateUrgentActions(latest.id, actionIntentCache.getByRecordId(latest.id))
                    }
                }
            }
            return
        }

        val senderKey = CommunicationContextEngine.buildSenderKey(
            payload.packageName,
            payload.shortcutId,
            payload.sender.ifBlank { payload.title }
        )
        val alreadyOpen = isConversationOpen(payload)
        if (!alreadyOpen) {
            actionIntentCache.recordEngagement(
                senderKey = senderKey,
                packageName = payload.packageName,
                displayName = payload.sender.ifBlank { payload.title },
                inboundSeen = true
            )
        }

        val triageModel = settingsStore.getTriageModel()
        val effort = settingsStore.getTriageThinkingLevel()
        val decision = if (alreadyOpen) {
            Decision(
                TriageTier.URGENT,
                "Conversation thread is already open in the foreground.",
                summaryLine = null
            )
        } else {
            try {
                val verdict = requestVerdict(payload, triageModel, effort)
                Decision(verdict.tier, verdict.rationale, verdict.summaryBullet, verdict.urgentTitle, verdict.urgentBody)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val error = failure.message ?: failure::class.java.simpleName
                val isMessage = payload.category == Notification.CATEGORY_MESSAGE ||
                    payload.isConversationShortcut || payload.isGroupConversation != null
                val fallbackTier = if (isMessage) TriageTier.PASSTHROUGH_ERROR else TriageTier.SUMMARY
                Decision(
                    fallbackTier,
                    "Triage unavailable. Used the notification's Android metadata for fallback routing.",
                    summaryLine = "[Untriaged] ${payload.title}: ${payload.body}",
                    error = error,
                    failure = failure
                )
            }
        }

        routingMutex.withLock {
            currentCoroutineContext().ensureActive()
            val opened = alreadyOpen || isConversationOpen(payload)
            val saved = dao.saveNotificationUpdate(
                NotificationRecordEntity(
                    sbnKey = payload.sbnKey,
                    shortcutId = payload.shortcutId,
                    packageName = payload.packageName,
                    appName = payload.appName,
                    sender = payload.sender,
                    title = payload.title,
                    body = payload.body,
                    threadMessagesJson = threadJson,
                    category = payload.category,
                    postedAt = payload.postedAt,
                    reasoningRationale = decision.rationale,
                    tier = decision.tier,
                    summaryLine = decision.summaryLine?.takeIf { it.isNotBlank() } ?: "${payload.title}: ${payload.body}",
                    clearedFromDigest = opened,
                    errorContext = decision.error
                )
            ) ?: return@withLock
            val recordId = saved.recordId
            val previous = saved.previous
            val showUrgent = !opened && decision.tier.showsUrgentAlert()
            saved.superseded.filter { it.tier.showsUrgentAlert() }.forEach {
                channelsManager.cancelUrgentNotification(it.id)
            }
            actionIntentCache.bindRecordId(recordId, payload.sbnKey)

            if (showUrgent) {
                channelsManager.postUrgentBreakthrough(
                    recordId = recordId,
                    appName = payload.appName,
                    title = decision.urgentTitle?.takeIf { it.isNotBlank() } ?: payload.title,
                    body = decision.urgentBody?.takeIf { it.isNotBlank() } ?: payload.body,
                    cachedActions = actionIntentCache.getByRecordId(recordId),
                    isErrorPassthrough = decision.tier == TriageTier.PASSTHROUGH_ERROR,
                    allowSound = payload.allowSound && previous?.tier?.showsUrgentAlert() != true,
                    sourcePostedAt = payload.postedAt
                )
            } else if (previous?.tier?.showsUrgentAlert() == true) {
                channelsManager.cancelUrgentNotification(recordId)
            }

            val oldError = settingsStore.state.value.lastDegradedError
            if (!alreadyOpen && oldError != decision.error) {
                settingsStore.setLastDegradedError(decision.error)
            }
            if (previous?.tier == TriageTier.SUMMARY || (!opened && decision.tier == TriageTier.SUMMARY) ||
                saved.superseded.any { it.tier == TriageTier.SUMMARY } ||
                oldError != settingsStore.state.value.lastDegradedError
            ) {
                refreshDigest()
            }
            AgentVoiceWidgetProvider.requestRefresh(context)

            if (opened) {
                actionIntentCache.recordEngagement(
                    senderKey = senderKey,
                    packageName = payload.packageName,
                    displayName = payload.sender.ifBlank { payload.title },
                    inboundSeen = alreadyOpen,
                    opened = true
                )
            }
            if (decision.failure != null) {
                traceLogger.logError(
                    subsystem = "TRIAGE",
                    eventType = "TRIAGE_FAILURE_FAIL_OPEN",
                    contextMessage = "Failed to triage notification from ${payload.appName} (${payload.title})",
                    throwable = decision.failure
                )
            } else if (!alreadyOpen || !settingsStore.isPrivateModeActive()) {
                val elapsedMs = (System.nanoTime() - startedNanos) / 1_000_000L
                traceLogger.logDecision(
                    subsystem = if (alreadyOpen) "GATEKEEPER" else "TRIAGE",
                    eventType = if (alreadyOpen) "SUPPRESSED_ALREADY_OPEN_THREAD" else "NOTIFICATION_VERDICT",
                    reasoningRationale = decision.rationale,
                    decisionPayload = "id=$recordId tier=${decision.tier.name} latency=${elapsedMs}ms model=$triageModel effort=$effort app=${payload.appName} title=${payload.title}"
                )
            }
        }
    }

    suspend fun releaseToSource(key: String, postedAt: Long) = routingMutex.withLock {
        val retired = dao.retireNotificationVersions(key, postedAt)
        retired.filter { it.tier.showsUrgentAlert() }.forEach { channelsManager.cancelUrgentNotification(it.id) }
        if (retired.any { it.tier == TriageTier.SUMMARY }) {
            refreshDigest()
            AgentVoiceWidgetProvider.requestRefresh(context)
        }
    }

    private suspend fun refreshDigest() {
        channelsManager.refreshLiveSummaryNotification(
            activeDigestItems = dao.getActiveDigestItems(),
            gatekeeperEnabled = settingsStore.isGatekeeperEnabled(),
            degradedError = settingsStore.state.value.lastDegradedError
        )
    }

    private fun isConversationOpen(payload: CapturedNotificationPayload): Boolean =
        seenMessageTracker.isConversationCurrentlyOpenOnScreen(
            packageName = payload.packageName,
            sender = payload.sender,
            title = payload.title,
            appName = payload.appName
        )

    private suspend fun requestVerdict(
        payload: CapturedNotificationPayload,
        model: String,
        effort: String
    ): TriageVerdict = coroutineScope {
        val dossier = async {
            contextEngine.buildDossier(
                packageName = payload.packageName,
                senderRaw = payload.sender,
                titleRaw = payload.title,
                shortcutId = payload.shortcutId
            )
        }
        val query = "${payload.appName} ${payload.sender} ${payload.title} ${payload.body}".trim()
        val memories = memoryRepository.retrieveContext(query, topK = 8)
        val raw = interactionsClient.generateStructuredJson(
            model = model,
            systemInstruction = TriageContract.BASELINE_SYSTEM_INSTRUCTION,
            userPrompt = TriageContract.buildTriagePrompt(
                localTimeFormatted = clockFmt.format(Instant.ofEpochMilli(payload.postedAt).atZone(ZoneId.systemDefault())),
                appName = payload.appName,
                packageName = payload.packageName,
                category = payload.category,
                sender = payload.sender,
                title = payload.title,
                body = payload.body,
                messagingThreadLines = payload.messagingThreadLines,
                communicationDossierText = dossier.await().formatForPrompt(),
                memoryContextText = memories.formatForPrompt(),
                isGroupConversation = payload.isGroupConversation
            ),
            jsonSchema = TriageContract.JSON_SCHEMA,
            thinkingLevel = effort
        )
        val verdict = json.decodeFromString(TriageVerdict.serializer(), raw)
        check(verdict.rationale.isNotBlank() && verdict.tier != TriageTier.PASSTHROUGH_ERROR) {
            "Invalid notification triage verdict."
        }
        verdict.applyDirectTextDefault(payload.isGroupConversation, memories)
    }

    private fun TriageTier.showsUrgentAlert() = this == TriageTier.URGENT || this == TriageTier.PASSTHROUGH_ERROR

    private data class Decision(
        val tier: TriageTier,
        val rationale: String,
        val summaryLine: String?,
        val urgentTitle: String? = null,
        val urgentBody: String? = null,
        val error: String? = null,
        val failure: Exception? = null
    )
}
