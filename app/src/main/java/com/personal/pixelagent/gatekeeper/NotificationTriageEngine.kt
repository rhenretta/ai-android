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
import com.personal.pixelagent.data.memory.RetrievedMemoryContext
import com.personal.pixelagent.data.settings.SecureSettingsStore
import com.personal.pixelagent.network.JoanTransport
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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

@Serializable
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
    val isGroupConversation: Boolean? = null,
    val latestMessageAt: Long? = null,
    // Null identifies journal entries captured before author and conversation were separated.
    val latestIncomingAuthor: String? = null
)

internal fun NotificationRecordEntity.alertConversationKey(): String? {
    if (category != Notification.CATEGORY_MESSAGE && shortcutId.isNullOrBlank() && threadMessagesJson == "[]") return null
    val participant = sender.ifBlank { title }
    if (participant.isBlank() || (participant == appName && shortcutId.isNullOrBlank())) return null
    val senderKey = CommunicationContextEngine.buildSenderKey(packageName, shortcutId, participant)
    // Android keys start with the user ID. Keep personal and work profile alerts separate.
    return "${sbnKey.substringBefore('|', "")}|$senderKey"
}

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

internal enum class InboxUpdate { APPLIED, STALE, REFRESH_FAILED }

// A picture or action can arrive after the text, even after an incomplete review.
internal fun NotificationRecordEntity.sameDelivery(
    payload: CapturedNotificationPayload, threadJson: String, pictureUpdate: Boolean? = null
): Boolean {
    val sameMessage = payload.latestMessageAt != null && payload.latestMessageAt == latestMessageAt
    val samePost = sameMessage || postedAt == payload.postedAt || (pictureUpdate ?: !clearedFromDigest)
    return sbnKey == payload.sbnKey && samePost &&
        title == payload.title && body == payload.body && sender == payload.sender &&
        (sameMessage || threadMessagesJson == threadJson) && category == payload.category &&
        shortcutId == payload.shortcutId && latestMessageAt == payload.latestMessageAt
}

class NotificationTriageEngine(
    private val context: Context,
    private val dao: AgentDao,
    private val settingsStore: SecureSettingsStore,
    private val contextEngine: CommunicationContextEngine,
    private val seenMessageTracker: SeenMessageTracker,
    private val joan: JoanTransport,
    private val actionIntentCache: ActionIntentCache,
    private val channelsManager: NotificationChannelsManager,
    private val traceLogger: TraceLogger
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val clockFmt: DateTimeFormatter =
        DateTimeFormatter.ofPattern("EEEE, MMM d, yyyy h:mm a z", Locale.US)

    private val routingMutex = Mutex()
    private val reviewer = NotificationReviewer()

    suspend fun evaluateAndRoute(payload: CapturedNotificationPayload, recovering: Boolean = false) {
        val owner = settingsStore.pairing
        if (settingsStore.cleanupRequired()) return
        val startedNanos = System.nanoTime()
        val threadJson = json.encodeToString(payload.messagingThreadLines)
        val latest = dao.getLatestNotificationForKey(payload.sbnKey)
        if (latest != null && latest.postedAt > payload.postedAt) return
        val pictureUpdate = latest?.let { actionIntentCache.pictureUpdate(it, payload) }
        if (latest != null && latest.sameDelivery(payload, threadJson, pictureUpdate)) {
            routingMutex.withLock {
                if (settingsStore.pairing != owner || dao.getNotificationById(latest.id) != latest) return@withLock
                actionIntentCache.bindRecordId(latest.id, payload.sbnKey, payload.postedAt, sameDelivery = true)
                if (!latest.clearedFromDigest && latest.tier.showsUrgentAlert()) {
                    channelsManager.updateUrgentNotification(
                        latest.id,
                        actionIntentCache.getByRecordId(latest.id),
                        sourcePostedAt = latest.postedAt,
                        fullBody = latest.body
                    )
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
        val rules = dao.getActiveMemories()
        val localRule = ScreeningPolicy.exactDecision(payload, rules, requireSenderAlert = true)
        val decision = if (alreadyOpen) {
            Decision(
                TriageTier.URGENT,
                "Conversation thread is already open in the foreground.",
                summaryLine = null
            )
        } else if (localRule != null) {
            Decision(localRule.tier, localRule.rationale, summaryLine = null)
        } else {
            val review = reviewer.review(recovering, { settingsStore.isPaired && settingsStore.isGatekeeperEnabled() }) {
                requestVerdict(payload, triageModel, effort, ScreeningPolicy.relevant(payload, rules))
            }
            val verdict = review.verdict
            if (verdict != null) {
                Decision(verdict.tier, verdict.rationale, verdict.summaryBullet, verdict.alertBody(payload.body))
            } else {
                val issue = checkNotNull(review.issue)
                val local = ScreeningPolicy.fallback(payload, rules)
                Decision(local.tier, "${issue.description} ${local.rationale}", local.summaryBullet, issue = issue)
            }
        }

        routingMutex.withLock {
            currentCoroutineContext().ensureActive()
            if (settingsStore.pairing != owner || settingsStore.cleanupRequired()) return@withLock
            val current = dao.getLatestNotificationForKey(payload.sbnKey)
            // A swipe, seen event, correction or newer version wins over a delayed verdict.
            if (current != latest && (current?.postedAt ?: 0) >= payload.postedAt) return@withLock
            val opened = alreadyOpen || isConversationOpen(payload)
            val record = NotificationRecordEntity(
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
                errorContext = decision.issue?.description,
                latestMessageAt = payload.latestMessageAt
            )
            val conversationKey = record.alertConversationKey().takeIf { decision.tier.showsUrgentAlert() }
            val threadAlerts = if (conversationKey != null) {
                dao.getUrgentNotificationsForPackage(record.packageName, includeClearedAfter = record.postedAt)
                    .filter { it.alertConversationKey() == conversationKey }
            } else emptyList()
            val newerAlert = threadAlerts.firstOrNull { it.postedAt > record.postedAt }
            val saved = dao.saveNotificationUpdate(
                record.copy(clearedFromDigest = opened || newerAlert?.clearedFromDigest == true)
            ) ?: return@withLock
            val recordId = saved.recordId
            val previous = saved.previous
            val showUrgent = !opened && newerAlert == null && decision.tier.showsUrgentAlert() &&
                channelsManager.canPostNotifications()
            saved.superseded.filter { it.tier.showsUrgentAlert() }.forEach {
                channelsManager.cancelUrgentNotification(it.id)
            }
            actionIntentCache.bindRecordId(recordId, payload.sbnKey, payload.postedAt)

            if (showUrgent) {
                channelsManager.postUrgentBreakthrough(
                    recordId = recordId,
                    appName = payload.appName,
                    title = payload.title,
                    body = decision.urgentBody ?: payload.body,
                    fullBody = payload.body,
                    cachedActions = actionIntentCache.getByRecordId(recordId),
                    isErrorPassthrough = decision.tier == TriageTier.PASSTHROUGH_ERROR,
                    sourcePostedAt = payload.postedAt,
                    allowSound = !recovering && payload.allowSound,
                    conversationKey = conversationKey,
                    supersededRecordIds = threadAlerts.filter { !it.clearedFromDigest && it.id != recordId }
                        .map { it.id }.toSet()
                )
            } else if (previous?.tier?.showsUrgentAlert() == true) {
                channelsManager.cancelUrgentNotification(recordId, sourcePostedAt = previous.postedAt)
            }

            // One review cannot establish the health of the paired connection.
            if (previous?.tier == TriageTier.SUMMARY || (!opened && decision.tier == TriageTier.SUMMARY) ||
                saved.superseded.any { it.tier == TriageTier.SUMMARY }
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
            val elapsedMs = (System.nanoTime() - startedNanos) / 1_000_000L
            traceLogger.logDecision(
                subsystem = "TRIAGE",
                eventType = decision.issue?.let { "REVIEW_${it.name}" } ?: "NOTIFICATION_VERDICT",
                reasoningRationale = decision.issue?.description ?: "Notification routed on this phone.",
                decisionPayload = "id=$recordId tier=${decision.tier.name} latency=${elapsedMs}ms"
            )
        }
    }

    suspend fun releaseToSource(key: String, postedAt: Long) = routingMutex.withLock {
        val retired = dao.retireNotificationVersions(key, postedAt)
        retired.filter { it.tier.showsUrgentAlert() }.forEach {
            channelsManager.cancelUrgentNotification(it.id, sourcePostedAt = it.postedAt)
        }
        if (retired.any { it.tier == TriageTier.SUMMARY }) {
            refreshDigest()
            AgentVoiceWidgetProvider.requestRefresh(context)
        }
    }

    suspend fun dismissUrgentAlert(
        recordId: Long,
        sourcePostedAt: Long?,
        mirroredPostedAt: Long,
        conversationKey: String?
    ): List<NotificationRecordEntity> = routingMutex.withLock {
        val dismissed = dao.getNotificationById(recordId) ?: return@withLock emptyList()
        val through = sourcePostedAt ?: dismissed.postedAt.takeIf { it <= mirroredPostedAt }
            ?: return@withLock emptyList()
        val represented = if (conversationKey != null) {
            dao.getUrgentNotificationsForPackage(dismissed.packageName)
                .filter { it.alertConversationKey() == conversationKey }
        } else if (dismissed.tier.showsUrgentAlert()) listOf(dismissed) else emptyList()
        represented.filter {
            val wasShown = it.postedAt < through || (it.postedAt == through && it.id <= recordId)
            wasShown && dao.markNotificationVersionSeen(it.id, it.postedAt) > 0
        }
    }

    suspend fun clearDigestVersions(versions: Map<Long, Long>) = routingMutex.withLock {
        dao.clearDigestVersions(versions)
        refreshDigest()
        AgentVoiceWidgetProvider.requestRefresh(context)
    }

    // A row in Joan represents one item. The Android notification shade can
    // represent a whole conversation, so its dismissal path has different scope.
    internal suspend fun setInboxDismissed(
        shown: NotificationRecordEntity, dismissed: Boolean
    ): InboxUpdate = routingMutex.withLock {
        if (!dao.setInboxDismissed(shown, dismissed)) return@withLock InboxUpdate.STALE
        try {
            if (shown.tier == TriageTier.SUMMARY) {
                refreshDigest()
                AgentVoiceWidgetProvider.requestRefresh(context)
            } else if (dismissed) {
                // Undo restores the inbox item without sending another alert.
                channelsManager.cancelDismissedAlert(shown)
            }
            InboxUpdate.APPLIED
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // The database change already committed. Never repeat it on a refresh failure.
            InboxUpdate.REFRESH_FAILED
        }
    }

    internal suspend fun clearPrivateCache(purge: () -> Unit) = routingMutex.withLock { purge() }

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
        effort: String,
        memories: RetrievedMemoryContext
    ): TriageVerdict = coroutineScope {
        val dossier = async {
            contextEngine.buildDossier(
                packageName = payload.packageName,
                senderRaw = payload.sender,
                titleRaw = payload.title,
                shortcutId = payload.shortcutId
            )
        }
        val userPrompt = TriageContract.buildTriagePrompt(
                localTimeFormatted = clockFmt.format(Instant.ofEpochMilli(payload.postedAt).atZone(ZoneId.systemDefault())),
                appName = payload.appName,
                packageName = payload.packageName,
                category = payload.category,
                sender = payload.sender,
                title = payload.title,
                body = payload.body,
                messagingThreadLines = emptyList(),
                communicationDossierText = dossier.await().screeningSignals(),
                memoryContextText = memories.formatForPrompt(),
                isGroupConversation = payload.isGroupConversation
            )
        val raw = joan.request("triage", buildJsonObject {
            put("payload", buildJsonObject {
                put("model", model)
                put("effort", effort)
                put("prompt", userPrompt)
            })
        })
        val verdict = json.decodeFromString(TriageVerdict.serializer(), raw.toString())
        check(verdict.matchedHoldRuleId == null ||
            (memories.standingDirectives + memories.relevantMemories).any { it.id == verdict.matchedHoldRuleId })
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
        val urgentBody: String? = null,
        val issue: ReviewIssue? = null
    )
}
