package com.personal.pixelagent.gatekeeper

import android.app.Notification
import android.app.Person
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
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

        val title = extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)?.toString()
            ?: extras.getCharSequence(Notification.EXTRA_TITLE)?.toString()
            ?: ""
        val text = extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()
            ?: ""

        val threadLines = extractMessagingStyleLines(extras)
        if (title.isBlank() && text.isBlank() && threadLines.isEmpty()) {
            leaveInShade(app, sbn)
            return
        }

        val sender = extractSenderLabel(extras, title)
        val appName = resolveAppName(sbn.packageName)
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

    private fun extractSenderLabel(extras: Bundle, fallbackTitle: String): String {
        val person: Person? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            extras.getParcelable(Notification.EXTRA_MESSAGING_PERSON, Person::class.java)
        } else {
            @Suppress("DEPRECATION")
            extras.getParcelable(Notification.EXTRA_MESSAGING_PERSON)
        }
        return person?.name?.toString()?.takeIf { it.isNotBlank() }
            ?: extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.takeIf { it.isNotBlank() }
            ?: fallbackTitle
    }

    private fun extractMessagingStyleLines(extras: Bundle): List<String> {
        val result = ArrayList<String>()
        val historic = getParcelableArrayCompat(extras, Notification.EXTRA_HISTORIC_MESSAGES)
        val current = getParcelableArrayCompat(extras, Notification.EXTRA_MESSAGES)

        val allBundles = buildList {
            historic?.forEach { if (it is Bundle) add(it) }
            current?.forEach { if (it is Bundle) add(it) }
        }

        for (b in allBundles.takeLast(10)) {
            val senderPerson: Person? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                b.getParcelable("sender_person", Person::class.java)
            } else {
                @Suppress("DEPRECATION")
                b.getParcelable("sender_person")
            }
            val senderName = senderPerson?.name?.toString()
                ?: b.getCharSequence("sender")?.toString()
                ?: "Me/User"
            val msgText = b.getCharSequence("text")?.toString()?.trim().orEmpty()
            if (msgText.isNotEmpty()) {
                result.add("$senderName: $msgText")
            }
        }
        return result
    }

    private fun getParcelableArrayCompat(extras: Bundle, key: String): Array<out Parcelable>? {
        return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            extras.getParcelableArray(key, Parcelable::class.java)
        } else {
            @Suppress("DEPRECATION")
            extras.getParcelableArray(key)
        }
    }

    private fun resolveAppName(packageName: String): String {
        return try {
            val pm = applicationContext.packageManager
            val info = pm.getApplicationInfo(packageName, 0)
            pm.getApplicationLabel(info).toString()
        } catch (_: Throwable) {
            packageName
        }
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
