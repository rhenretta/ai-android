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
            description = "Displayed while OpenAI Realtime voice chat is active."
            setSound(null, null)
            enableVibration(false)
        }

        notificationManager.createNotificationChannels(
            listOf(urgentChannel, quietUrgentChannel, digestChannel, voiceChannel)
        )
    }

    fun canPostNotifications(): Boolean = notificationManager.areNotificationsEnabled()

    fun postUrgentBreakthrough(
        recordId: Long,
        appName: String,
        title: String,
        body: String,
        cachedActions: CachedNotificationActions?,
        sourcePostedAt: Long,
        isErrorPassthrough: Boolean = false,
        allowSound: Boolean = true
    ) {
        ensureChannelsCreated()

        val headerPrefix = if (isErrorPassthrough) "$appName (Offline Pass-Through)" else appName
        val extrasBundle = Bundle().apply {
            putLong(EXTRA_PIXEL_RECORD_ID, recordId)
            putLong(EXTRA_PIXEL_SOURCE_POSTED_AT, sourcePostedAt)
        }
        val legacyId = findLegacyUrgentNotificationId(recordId)
        val channel = selectUrgentChannel(
            allowSound = allowSound && legacyId == null,
            interruptionFilter = notificationManager.currentInterruptionFilter
        )
        val builder = Notification.Builder(context, channel)
            .setSmallIcon(R.drawable.ic_agent_shield)
            .setSubText(headerPrefix)
            .setContentTitle(title)
            .setContentText(body)
            .setStyle(Notification.BigTextStyle().bigText(body))
            .setCategory(Notification.CATEGORY_MESSAGE)
            .setAutoCancel(true)
            .setOnlyAlertOnce(true)
            .addExtras(extrasBundle)
            .setUrgentActions(recordId, cachedActions)

        if (channel == CHANNEL_URGENT_SILENT) {
            builder.suppressUrgentAlert(recordId)
        }

        val notification = builder.build()
        if (legacyId != null) {
            notificationManager.notify(legacyId, notification)
        } else {
            notificationManager.notify(urgentNotificationTag(recordId), URGENT_NOTIFICATION_ID, notification)
        }
    }

    fun updateUrgentActions(recordId: Long, cachedActions: CachedNotificationActions?) {
        val tag = urgentNotificationTag(recordId)
        val active = notificationManager.activeNotifications.firstOrNull {
            (it.tag == tag && it.id == URGENT_NOTIFICATION_ID) ||
                (it.tag == null && it.notification.extras?.getLong(EXTRA_PIXEL_RECORD_ID, -1L) == recordId)
        } ?: return

        ensureChannelsCreated()
        val updated = Notification.Builder.recoverBuilder(context, active.notification)
            .setChannelId(CHANNEL_URGENT_SILENT)
            .setOnlyAlertOnce(true)
            .setUrgentActions(recordId, cachedActions)
            .suppressUrgentAlert(recordId)
            .build()
        notificationManager.notify(active.tag, active.id, updated)
    }

    fun cancelUrgentNotification(recordId: Long) {
        notificationManager.cancel(urgentNotificationTag(recordId), URGENT_NOTIFICATION_ID)
        findLegacyUrgentNotificationId(recordId)?.let { notificationManager.cancel(it) }
    }

    private fun urgentNotificationTag(recordId: Long) = "urgent:$recordId"

    private fun Notification.Builder.suppressUrgentAlert(recordId: Long): Notification.Builder =
        setGroup(urgentNotificationTag(recordId)).setGroupAlertBehavior(Notification.GROUP_ALERT_SUMMARY)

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

    private fun findLegacyUrgentNotificationId(recordId: Long): Int? {
        if (legacyUrgentChannel == null) return null
        val legacyId = LEGACY_URGENT_BASE_ID + (recordId % 5000).toInt()
        return notificationManager.activeNotifications.firstOrNull {
            it.tag == null && it.id == legacyId &&
                it.notification.extras?.getLong(EXTRA_PIXEL_RECORD_ID, -1L) == recordId
        }?.id
    }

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

        val clearIntent = Intent(context, NotificationActionReceiver::class.java).apply {
            action = NotificationActionReceiver.ACTION_CLEAR_DIGEST
        }
        val clearPending = PendingIntent.getBroadcast(
            context,
            103,
            clearIntent,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )


        val count = activeDigestItems.size
        val headline = when {
            count > 0 -> if (count == 1) "1 held notification" else "$count held notifications"
            !degradedError.isNullOrBlank() -> "Triage unavailable"
            else -> "All clear"
        }
        val preview = activeDigestItems.take(DIGEST_PREVIEW_LIMIT).map { item ->
            val bullet = item.summaryLine?.takeIf { it.isNotBlank() } ?: item.title
            "${item.appName} · $bullet"
        }
        val contentText = when {
            !degradedError.isNullOrBlank() -> "Triage unavailable. Direct messages are passing through."
            preview.isNotEmpty() -> preview.first()
            else -> "Held notifications will appear here."
        }
        val expandedStyle = Notification.InboxStyle().apply {
            if (!degradedError.isNullOrBlank()) addLine("Triage unavailable")
            preview.forEach { addLine(it) }
            if (preview.isEmpty()) addLine(degradedError ?: contentText)
            if (count > 0) {
                val remaining = count - preview.size
                setSummaryText(if (remaining > 0) "$remaining more · Open full digest" else "Open full digest")
            }
        }

        val builder = Notification.Builder(context, CHANNEL_LIVE_SUMMARY)
            .setSmallIcon(R.drawable.ic_agent_shield)
            .setContentTitle(headline)
            .setContentText(contentText)
            .setStyle(expandedStyle)
            .setOngoing(gatekeeperEnabled)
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
        private const val URGENT_NOTIFICATION_ID = 4102
        private const val LEGACY_URGENT_BASE_ID = 5000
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
