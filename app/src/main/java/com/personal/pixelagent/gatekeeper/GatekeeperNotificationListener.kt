package com.personal.pixelagent.gatekeeper

import android.app.Notification
import android.app.Notification.MessagingStyle
import android.app.Person
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.os.BundleCompat
import com.personal.pixelagent.PixelAgentApp
import com.personal.pixelagent.context.CommunicationContextEngine
import com.personal.pixelagent.data.local.TriageTier
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

class GatekeeperNotificationListener : NotificationListenerService() {

    private val listenerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private lateinit var coalescer: BurstCoalescer<CapturedNotificationPayload>

    override fun onCreate() {
        super.onCreate()
        val app = applicationContext as PixelAgentApp
        coalescer = BurstCoalescer(
            scope = listenerScope,
            windowMillis = 150L
        ) { _, latestPayload ->
            app.container.triageEngine.evaluateAndRoute(latestPayload)
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        val app = applicationContext as? PixelAgentApp ?: return
        listenerScope.launch {
            app.container.zenModeController.removeLegacyGatekeeperRule()
            val activeDigest = app.container.database.agentDao().getActiveDigestItems()
            app.container.channelsManager.refreshLiveSummaryNotification(
                activeDigestItems = activeDigest,
                gatekeeperEnabled = app.container.settingsStore.isGatekeeperEnabled(),
                degradedError = app.container.settingsStore.state.value.lastDegradedError
            )
        }
    }

    override fun onNotificationPosted(sbn: StatusBarNotification?, rankingMap: RankingMap?) {
        if (sbn == null) return
        val app = applicationContext as? PixelAgentApp ?: return
        if (sbn.packageName == app.packageName) return
        val ranking = Ranking().takeIf { rankingMap?.getRanking(sbn.key, it) == true }
        if (!app.container.settingsStore.isGatekeeperEnabled() || !app.container.settingsStore.hasApiKey() ||
            !app.container.channelsManager.canPostNotifications() ||
            NotificationInterceptionPolicy.shouldLeaveInShade(sbn, ranking, app.packageName)
        ) {
            leaveInShade(app, sbn)
            return
        }

        val notification = sbn.notification
        val extras = notification.extras ?: Bundle.EMPTY

        val conversationTitle = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
        val sourceTitle = extras.getCharSequence(Notification.EXTRA_TITLE)?.toString().orEmpty()
        val text = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
            ?: ""

        val messages = readMessages(extras, Notification.EXTRA_MESSAGES)
        val historic = readMessages(extras, Notification.EXTRA_HISTORIC_MESSAGES)
        val threadLines = (historic + messages).takeLast(10).mapNotNull { message ->
            val messageText = message.text?.toString()?.trim().orEmpty()
            if (messageText.isBlank()) null else "${message.senderPerson?.name ?: "Me/User"}: $messageText"
        }
        if (conversationTitle.isNullOrBlank() && sourceTitle.isBlank() && text.isBlank() && threadLines.isEmpty()) {
            leaveInShade(app, sbn)
            return
        }

        val isMessagingStyle = messages.isNotEmpty() ||
            extras.getString(Notification.EXTRA_TEMPLATE) == MessagingStyle::class.java.name
        val appInfo = runCatching { packageManager.getApplicationInfo(sbn.packageName, 0) }.getOrNull()
        val appName = appInfo?.let { runCatching { packageManager.getApplicationLabel(it).toString() }.getOrNull() }
            ?: sbn.packageName
        val isGroupConversation = if (isMessagingStyle) {
            messagingGroupStatus(
                reportedGroup = extras.getBoolean(Notification.EXTRA_IS_GROUP_CONVERSATION)
                    .takeIf { extras.containsKey(Notification.EXTRA_IS_GROUP_CONVERSATION) },
                targetSdk = appInfo?.targetSdkVersion,
                hasConversationTitle = conversationTitle != null
            )
        } else null
        val groupShortcut = ranking?.conversationShortcutInfo?.takeIf { isGroupConversation == true }
        val title = conversationTitle?.takeIf { it.isNotBlank() }
            ?: (groupShortcut?.longLabel ?: groupShortcut?.shortLabel)?.toString()
            ?: sourceTitle
        val localUser = BundleCompat.getParcelable(extras, Notification.EXTRA_MESSAGING_PERSON, Person::class.java)
        val latestSender = messages.asReversed().firstNotNullOfOrNull { message ->
            message.senderPerson?.takeUnless { it == localUser }?.name?.toString()?.takeIf { it.isNotBlank() }
        }
        val sender = when {
            isGroupConversation == true -> title
            isMessagingStyle -> latestSender ?: title
            else -> extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.takeIf { it.isNotBlank() } ?: title
        }
        val shortcutId = notification.shortcutId
        val senderKey = CommunicationContextEngine.buildSenderKey(
            sbn.packageName,
            shortcutId,
            sender.ifBlank { title }
        )

        // 1. Cache PendingIntent + RemoteInput actions BEFORE canceling the notification
        app.container.actionIntentCache.captureFromNotification(
            sbnKey = sbn.key,
            packageName = sbn.packageName,
            senderKey = senderKey,
            senderDisplay = sender.ifBlank { title },
            notification = notification
        )

        // 2. Dismiss the raw notification so unvetted clutter never piles up in the shade
        cancelNotification(sbn.key)

        // Reuse the source notification's identity and avoid echoing a sound Android already played.
        val payload = CapturedNotificationPayload(
            sbnKey = sbn.key,
            shortcutId = shortcutId,
            packageName = sbn.packageName,
            appName = appName,
            category = notification.category,
            isConversationShortcut = !shortcutId.isNullOrBlank(),
            isGroupConversation = isGroupConversation,
            sender = sender,
            title = title.ifBlank { appName },
            body = text.ifBlank { threadLines.lastOrNull().orEmpty() },
            messagingThreadLines = threadLines,
            postedAt = sbn.postTime,
            allowSound = ranking != null && ranking.matchesInterruptionFilter() &&
                ranking.lastAudiblyAlertedMillis < sbn.postTime &&
                NotificationInterceptionPolicy.canAlert(sbn, ranking)
        )

        coalescer.submit(sbn.key, payload)
    }

    private fun leaveInShade(app: PixelAgentApp, sbn: StatusBarNotification) {
        coalescer.cancel(sbn.key)
        listenerScope.launch {
            app.container.triageEngine.releaseToSource(sbn.key, sbn.postTime)
        }
    }

    override fun onNotificationRemoved(
        sbn: StatusBarNotification?,
        rankingMap: RankingMap?,
        reason: Int
    ) {
        if (sbn == null) return
        if (sbn.packageName == applicationContext.packageName &&
            (reason == REASON_CLICK || reason == REASON_CANCEL || reason == REASON_CANCEL_ALL)
        ) {
            val extras = sbn.notification.extras
            val explicitRecordId = extras?.getLong(NotificationChannelsManager.EXTRA_PIXEL_RECORD_ID, -1L) ?: -1L
            if (explicitRecordId <= 0L) return
            val sourcePostedAt = extras?.getLong(NotificationChannelsManager.EXTRA_PIXEL_SOURCE_POSTED_AT, -1L) ?: -1L
            val subText = extras?.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString().orEmpty()
            val app = applicationContext as? PixelAgentApp ?: return

            listenerScope.launch {
                val dao = app.container.database.agentDao()
                val matched = dao.getNotificationById(explicitRecordId) ?: return@launch
                if (matched.tier != TriageTier.URGENT && matched.tier != TriageTier.PASSTHROUGH_ERROR) return@launch
                if (sourcePostedAt < 0L && matched.postedAt > sbn.postTime) return@launch
                val seenVersion = sourcePostedAt.takeIf { it >= 0L } ?: matched.postedAt
                if (dao.markNotificationVersionSeen(matched.id, seenVersion) == 0) return@launch

                if (reason == REASON_CLICK) {
                    val senderKey = CommunicationContextEngine.buildSenderKey(
                        matched.packageName,
                        matched.shortcutId,
                        matched.sender.ifBlank { matched.title }
                    )
                    app.container.actionIntentCache.recordEngagement(
                        senderKey = senderKey,
                        packageName = matched.packageName,
                        displayName = matched.sender.ifBlank { subText },
                        opened = true
                    )
                }
            }
        }
    }

    private fun readMessages(extras: Bundle, key: String): List<MessagingStyle.Message> {
        val bundles = BundleCompat.getParcelableArray(extras, key, Parcelable::class.java) ?: return emptyList()
        return MessagingStyle.Message.getMessagesFromBundleArray(bundles)
    }

    override fun onDestroy() {
        super.onDestroy()
        listenerScope.cancel()
    }

    companion object {
        fun isEnabled(context: Context): Boolean {
            val cn = ComponentName(context, GatekeeperNotificationListener::class.java)
            val flat = Settings.Secure.getString(context.contentResolver, "enabled_notification_listeners").orEmpty()
            return flat.contains(cn.flattenToString()) || flat.contains(cn.flattenToShortString())
        }
    }
}

internal fun messagingGroupStatus(reportedGroup: Boolean?, targetSdk: Int?, hasConversationTitle: Boolean): Boolean? {
    // Before Android P, MessagingStyle used the presence of a conversation title to signal a group.
    if (targetSdk != null && targetSdk < Build.VERSION_CODES.P) return reportedGroup == true || hasConversationTitle
    return reportedGroup
}
