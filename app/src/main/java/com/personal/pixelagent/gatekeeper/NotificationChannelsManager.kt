package com.personal.pixelagent.gatekeeper

import android.app.ActivityOptions
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.service.notification.StatusBarNotification
import com.personal.pixelagent.R
import com.personal.pixelagent.data.local.NotificationRecordEntity
import com.personal.pixelagent.ui.MainActivity
import com.personal.pixelagent.ui.VoiceOverlayActivity

class NotificationChannelsManager(private val context: Context) {

    private val notificationManager: NotificationManager by lazy {
        context.getSystemService(NotificationManager::class.java)
    }
    private val legacyUrgentChannel by lazy {
        notificationManager.getNotificationChannel(LEGACY_CHANNEL_URGENT)
    }
    private val legacyDigestChannel by lazy {
        notificationManager.getNotificationChannel(LEGACY_CHANNEL_LIVE_SUMMARY)
    }

    fun ensureChannelsCreated() {
        val previousUrgent = legacyUrgentChannel
        val quietUrgentImportance = (previousUrgent?.importance ?: NotificationManager.IMPORTANCE_LOW)
            .coerceAtMost(NotificationManager.IMPORTANCE_LOW)
        val digestImportance = (legacyDigestChannel?.importance ?: NotificationManager.IMPORTANCE_LOW)
            .coerceAtMost(NotificationManager.IMPORTANCE_LOW)

        val urgentChannel = NotificationChannel(
            CHANNEL_URGENT,
            "Important alerts",
            previousUrgent?.importance ?: NotificationManager.IMPORTANCE_HIGH
        ).apply {
            description = "Important notifications that can alert when Do Not Disturb is off."
            if (previousUrgent != null) {
                setSound(previousUrgent.sound, previousUrgent.audioAttributes)
                vibrationPattern = previousUrgent.vibrationPattern
                lockscreenVisibility = previousUrgent.lockscreenVisibility
                setShowBadge(previousUrgent.canShowBadge())
            }
            enableVibration(previousUrgent?.shouldVibrate() ?: true)
        }

        val quietUrgentChannel = NotificationChannel(
            CHANNEL_URGENT_SILENT,
            "Silent important alerts",
            quietUrgentImportance
        ).apply {
            description = "Important notifications shown silently during Do Not Disturb or when an update needs no alert."
            setSound(null, null)
            enableVibration(false)
            previousUrgent?.let { lockscreenVisibility = it.lockscreenVisibility }
        }

        val digestChannel = NotificationChannel(
            CHANNEL_LIVE_SUMMARY,
            "Live summary digest",
            digestImportance
        ).apply {
            description = "A silent preview of held notifications."
            setSound(null, null)
            enableVibration(false)
            setShowBadge(false)
            legacyDigestChannel?.let { lockscreenVisibility = it.lockscreenVisibility }
        }

        val voiceChannel = NotificationChannel(
            CHANNEL_VOICE_FGS,
            "Active Voice Conversation",
            NotificationManager.IMPORTANCE_LOW
        ).apply {
            description = "Displayed while you talk to Joan."
            setSound(null, null)
            enableVibration(false)
        }

        notificationManager.createNotificationChannels(
            listOf(urgentChannel, quietUrgentChannel, digestChannel, voiceChannel)
        )
    }

    fun canPostNotifications(): Boolean = notificationManager.areNotificationsEnabled() &&
        listOf(CHANNEL_URGENT, CHANNEL_URGENT_SILENT, CHANNEL_LIVE_SUMMARY).all {
            notificationManager.getNotificationChannel(it)?.importance != NotificationManager.IMPORTANCE_NONE
        }

    @Synchronized
    fun postUrgentBreakthrough(
        recordId: Long,
        appName: String,
        title: String,
        body: String,
        cachedActions: CachedNotificationActions?,
        sourcePostedAt: Long,
        isErrorPassthrough: Boolean = false,
        allowSound: Boolean = true,
        conversationKey: String? = null,
        supersededRecordIds: Set<Long> = emptySet()
    ) {
        ensureChannelsCreated()

        val activeNotifications = notificationManager.activeNotifications
        val active = activeNotifications.firstOrNull { it.recordId() == recordId }
        val renderedConversationKey = conversationKey
            ?: active?.notification?.extras?.getString(EXTRA_PIXEL_CONVERSATION_KEY)
        val headerPrefix = if (isErrorPassthrough) "$appName (Offline Pass-Through)" else appName
        val extrasBundle = Bundle().apply {
            putLong(EXTRA_PIXEL_RECORD_ID, recordId)
            putLong(EXTRA_PIXEL_SOURCE_POSTED_AT, sourcePostedAt)
            if (renderedConversationKey != null) {
                putString(EXTRA_PIXEL_CONVERSATION_KEY, renderedConversationKey)
            }
        }
        val recordTag = urgentNotificationTag(recordId)
        val tag = when {
            conversationKey != null -> "urgent:conversation:$conversationKey"
            active != null -> active.tag
            else -> recordTag
        }
        val id = if (conversationKey == null && active != null) active.id else URGENT_NOTIFICATION_ID
        val channel = selectUrgentChannel(
            allowSound = allowSound,
            interruptionFilter = notificationManager.currentInterruptionFilter
        )
        val silent = channel == CHANNEL_URGENT_SILENT
        val builder = Notification.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_agent_shield)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setSubText(headerPrefix)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setOnlyAlertOnce(silent)
            .addExtras(extrasBundle)
            .setUrgentActions(recordId, cachedActions)

        if (silent) {
            builder.suppressUrgentAlert(tag ?: recordTag)
        }

        notificationManager.notify(tag, id, builder.build())
        for (previous in activeNotifications) {
            val previousRecordId = previous.recordId()
            if ((previousRecordId == recordId || previousRecordId in supersededRecordIds) &&
                (previous.tag != tag || previous.id != id)
            ) {
                notificationManager.cancel(previous.tag, previous.id)
            }
        }
    }

    @Synchronized
    fun updateUrgentActions(
        recordId: Long,
        cachedActions: CachedNotificationActions?,
        sourcePostedAt: Long? = null
    ) {
        val active = findUrgentNotification(recordId) ?: return
        if (sourcePostedAt != null && active.sourcePostedAt() != sourcePostedAt) return

        val updated = Notification.Builder.recoverBuilder(context, active.notification)
            .setOnlyAlertOnce(true)
            .setUrgentActions(recordId, cachedActions)
            .suppressUrgentAlert(active.tag ?: urgentNotificationTag(recordId))
            .build()
        notificationManager.notify(active.tag, active.id, updated)
    }

    @Synchronized
    fun cancelDismissedAlert(shown: NotificationRecordEntity) {
        // A newer member of the conversation may already occupy the same Android tag.
        val active = findUrgentNotification(shown.id) ?: return
        if (active.sourcePostedAt() == shown.postedAt) notificationManager.cancel(active.tag, active.id)
    }

    @Synchronized
    fun cancelUrgentNotification(recordId: Long, sourcePostedAt: Long? = null) {
        val active = findUrgentNotification(recordId) ?: return
        if (sourcePostedAt != null && active.sourcePostedAt() > sourcePostedAt) return
        notificationManager.cancel(active.tag, active.id)
    }

    private fun urgentNotificationTag(recordId: Long) = "urgent:$recordId"

    private fun Notification.Builder.suppressUrgentAlert(group: String): Notification.Builder =
        setGroup(group).setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)

    private fun Notification.Builder.setUrgentActions(
        recordId: Long,
        cachedActions: CachedNotificationActions?
    ): Notification.Builder {
        val reply = cachedActions?.replyAction
        if (reply == null) setActions() else setActions(reply)
        return setContentIntent(cachedActions?.contentIntent ?: openUrgentInAgent(recordId))
    }

    private fun openUrgentInAgent(recordId: Long): PendingIntent {
        val intent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            data = Uri.parse("pixelagent://urgent/$recordId")
        }
        return PendingIntent.getActivity(
            context,
            recordId.toInt(),
            intent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
    }

    private fun findUrgentNotification(recordId: Long): StatusBarNotification? =
        notificationManager.activeNotifications.firstOrNull { it.recordId() == recordId }

    private fun StatusBarNotification.recordId(): Long =
        notification.extras?.getLong(EXTRA_PIXEL_RECORD_ID, -1L) ?: -1L

    private fun StatusBarNotification.sourcePostedAt(): Long =
        notification.extras?.getLong(EXTRA_PIXEL_SOURCE_POSTED_AT, -1L) ?: -1L

    fun refreshLiveSummaryNotification(
        activeDigestItems: List<NotificationRecordEntity>,
        gatekeeperEnabled: Boolean,
        degradedError: String?
    ) {
        ensureChannelsCreated()

        if (!gatekeeperEnabled && activeDigestItems.isEmpty() && degradedError == null) {
            notificationManager.cancel(LIVE_SUMMARY_NOTIFICATION_ID)
            return
        }

        val openAppIntent = Intent(context, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
            putExtra(MainActivity.EXTRA_OPEN_DIGEST, activeDigestItems.isNotEmpty())
        }
        val openAppPending = PendingIntent.getActivity(
            context,
            101,
            openAppIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val voiceIntent = Intent(context, VoiceOverlayActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val voicePending = createBackgroundAllowedActivityPendingIntent(context, 102, voiceIntent)

        val count = activeDigestItems.size
        val headline = when {
            count > 0 -> if (count == 1) "1 held notification" else "$count held notifications"
            !degradedError.isNullOrBlank() -> "Triage unavailable"
            else -> "All clear"
        }
        val preview = activeDigestItems.take(DIGEST_PREVIEW_LIMIT).map { item ->
            val summary = item.summaryLine?.takeIf { it.isNotBlank() }
            if (count == 1) {
                val body = item.body.takeIf { it.isNotBlank() } ?: summary
                listOfNotNull("${item.appName} · ${item.title}", body).joinToString("\n")
            } else {
                "${item.appName} · ${summary ?: item.body.ifBlank { item.title }}"
            }
        }
        val contentText = when {
            !degradedError.isNullOrBlank() -> "Triage unavailable. Direct messages are passing through."
            preview.isNotEmpty() -> preview.first().lineSequence().first()
            else -> "Held notifications will appear here."
        }
        val expandedText = buildList {
            if (!degradedError.isNullOrBlank()) {
                add(if (preview.isEmpty()) degradedError else "Triage unavailable")
            }
            addAll(preview)
        }.joinToString("\n").ifBlank { contentText }
        val expandedStyle = Notification.BigTextStyle().bigText(expandedText).apply {
            if (count > 0) {
                val remaining = count - preview.size
                setSummaryText(if (remaining > 0) "$remaining more · Open full digest" else "Open full digest")
            }
        }

        val builder = Notification.Builder(context, CHANNEL_LIVE_SUMMARY)
            .setSmallIcon(R.drawable.ic_agent_shield)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setContentTitle(headline)
            .setContentText(contentText)
            .setStyle(expandedStyle)
            .setOngoing(gatekeeperEnabled && activeDigestItems.isEmpty())
            .setOnlyAlertOnce(true)
            .setGroup(CHANNEL_LIVE_SUMMARY)
            .setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)
            .setContentIntent(openAppPending)
            .addAction(
                Notification.Action.Builder(
                    null,
                    "Talk",
                    voicePending
                ).build()
            )

        if (activeDigestItems.isNotEmpty()) {
            val clearPending = PendingIntent.getBroadcast(
                context,
                103,
                NotificationActionReceiver.clearDigestIntent(context, activeDigestItems),
                PendingIntent.FLAG_IMMUTABLE
            )
            builder.setDeleteIntent(clearPending)
            builder.addAction(
                Notification.Action.Builder(
                    null,
                    "Clear",
                    clearPending
                ).build()
            )
        }

        notificationManager.notify(LIVE_SUMMARY_NOTIFICATION_ID, builder.build())
    }

    fun buildVoiceForegroundNotification(
        statusText: String,
        voiceName: String,
        isPrivateMode: Boolean = false
    ): Notification {
        ensureChannelsCreated()
        val stopIntent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = NotificationActionReceiver.ACTION_STOP_VOICE
        }
        val stopPending = PendingIntent.getBroadcast(
            context,
            104,
            stopIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )

        val openSheetIntent = Intent(context, VoiceOverlayActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
        }
        val openSheetPending = createBackgroundAllowedActivityPendingIntent(context, 105, openSheetIntent)

        val title = if (isPrivateMode) "Private Voice · $voiceName" else "Live Voice · $voiceName"
        val builder = Notification.Builder(context, CHANNEL_VOICE_FGS)
            .setSmallIcon(R.drawable.ic_mic)
            .setContentTitle(title)
            .setContentText(statusText)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setContentIntent(openSheetPending)
            .addAction(
                Notification.Action.Builder(null, "End Voice", stopPending).build()
            )
        if (isPrivateMode) {
            builder.setSubText("Private Mode · Erased on exit")
        }
        return builder.build()
    }

    companion object {
        internal const val CHANNEL_URGENT = "important_alerts"
        internal const val CHANNEL_URGENT_SILENT = "silent_important_alerts"
        const val CHANNEL_LIVE_SUMMARY = "live_digest"
        const val CHANNEL_VOICE_FGS = "voice_session_fgs"

        const val LIVE_SUMMARY_NOTIFICATION_ID = 4100
        const val VOICE_FGS_NOTIFICATION_ID = 4101
        const val EXTRA_PIXEL_RECORD_ID = "pixel_agent_record_id"
        const val EXTRA_PIXEL_SOURCE_POSTED_AT = "pixel_agent_source_posted_at"
        const val EXTRA_PIXEL_CONVERSATION_KEY = "pixel_agent_conversation_key"
        private const val URGENT_NOTIFICATION_ID = 4102
        private const val LEGACY_CHANNEL_URGENT = "urgent_breakthrough"
        private const val LEGACY_CHANNEL_LIVE_SUMMARY = "live_summary_digest"
        private const val DIGEST_PREVIEW_LIMIT = 4

        internal fun selectUrgentChannel(allowSound: Boolean, interruptionFilter: Int): String =
            if (allowSound && interruptionFilter == NotificationManager.INTERRUPTION_FILTER_ALL) {
                CHANNEL_URGENT
            } else {
                CHANNEL_URGENT_SILENT
            }

        fun createBackgroundAllowedActivityPendingIntent(
            context: Context,
            requestCode: Int,
            intent: Intent
        ): PendingIntent {
            return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
                val options = ActivityOptions.makeBasic().apply {
                    pendingIntentBackgroundActivityStartMode =
                        ActivityOptions.MODE_BACKGROUND_ACTIVITY_START_ALLOWED
                }
                PendingIntent.getActivity(
                    context,
                    requestCode,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
                    options.toBundle()
                )
            } else {
                PendingIntent.getActivity(
                    context,
                    requestCode,
                    intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
            }
        }
    }
}
