package com.personal.pixelagent.gatekeeper

import android.app.Notification
import android.app.Notification.MessagingStyle
import android.app.Person
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Parcelable
import android.os.Process
import android.provider.Settings
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import androidx.core.os.BundleCompat
import com.personal.pixelagent.PixelAgentApp
import com.personal.pixelagent.context.CommunicationContextEngine
import com.personal.pixelagent.data.settings.SecureSettingsStore
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.sync.Semaphore
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

class GatekeeperNotificationListener : NotificationListenerService() {

    private val listenerScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    private val versions = ConcurrentHashMap<String, Long>()
    private val admissions = Channel<CapturedNotificationPayload>(128)
    private val imageSlots = Semaphore(3)
    private lateinit var coalescer: BurstCoalescer<CapturedNotificationPayload>

    override fun onCreate() {
        super.onCreate()
        val app = applicationContext as PixelAgentApp
        coalescer = BurstCoalescer(
            scope = listenerScope,
            windowMillis = 150L
        ) { _, latestPayload ->
            val container = app.container
            try {
                if (container.settingsStore.isPaired) container.triageEngine.evaluateAndRoute(latestPayload)
                container.settingsStore.finished(latestPayload.sbnKey, latestPayload.postedAt)
            } catch (cancelled: kotlinx.coroutines.CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                container.settingsStore.setLastDegradedError(SecureSettingsStore.RECOVERY_WARNING)
            }
        }
        // Preserve admission order for the journal. Network decisions run independently.
        listenerScope.launch(Dispatchers.IO) {
            for (item in admissions) {
                val key = item.sbnKey
                if (versions[key] != item.postedAt) continue
                val saved = runCatching {
                    synchronized(app.container.settingsStore) {
                        app.container.settingsStore.isPaired && app.container.settingsStore.stage(item)
                    }
                }.getOrDefault(false)
                if (!saved) {
                    versions.remove(key, item.postedAt)
                    continue // Original is still in the shade.
                }
                val intercepted = withContext(Dispatchers.Main.immediate) {
                    runCatching {
                        if (versions[key] != item.postedAt || !app.container.joan.listenerReady ||
                            !app.container.settingsStore.isPaired ||
                            !app.container.settingsStore.isGatekeeperEnabled() ||
                            !app.container.channelsManager.canPostNotifications() ||
                            getActiveNotifications(arrayOf(key)).orEmpty().none {
                                it.postTime == item.postedAt && !app.container.websites.inbox.keepOriginal(it)
                            }
                        ) false else {
                            cancelNotification(key)
                            coalescer.submit(key, item)
                            true
                        }
                    }.getOrDefault(false)
                }
                versions.remove(key, item.postedAt)
                if (!intercepted) app.container.settingsStore.finished(key, item.postedAt)
            }
        }
    }

    override fun onListenerConnected() {
        super.onListenerConnected()
        val app = applicationContext as? PixelAgentApp ?: return
        val container = app.container
        container.homeTexts.activePhotos.connect(this)
        container.joan.listenerReady = true
        container.joan.ensureConnected()
        val active = activeNotifications.orEmpty()
        container.websites.inbox.connected(this, active)
        val originals = active.associate { it.key to it.postTime }
        listenerScope.launch(Dispatchers.IO) {
            for (item in container.settingsStore.pendingNotifications()) {
                if (versions.containsKey(item.sbnKey)) continue
                val latest = container.database.agentDao().getLatestNotificationForKey(item.sbnKey)
                if ((originals[item.sbnKey] ?: 0L) < item.postedAt &&
                    (latest?.postedAt ?: 0L) < item.postedAt) {
                    container.triageEngine.evaluateAndRoute(item, recovering = true)
                }
                container.settingsStore.finished(item.sbnKey, item.postedAt)
            }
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
        if (app.container.websites.inbox.posted(this, sbn)) {
            // Retire any older screening decision. Keep the original alert's
            // unique reply action available for the verified conversation.
            leaveInShade(app, sbn)
            return
        }
        val ranking = Ranking().takeIf { rankingMap?.getRanking(sbn.key, it) == true }
        if (!app.container.settingsStore.isGatekeeperEnabled() || !app.container.settingsStore.isPaired ||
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
        val messages = readMessages(extras, Notification.EXTRA_MESSAGES)
        val historic = readMessages(extras, Notification.EXTRA_HISTORIC_MESSAGES)
        val localUser = BundleCompat.getParcelable(extras, Notification.EXTRA_MESSAGING_PERSON, Person::class.java)
        val latestIncoming = messages.lastOrNull { message ->
            val sender = message.senderPerson
            sender != null && sender != localUser
        }
        val text = latestIncoming?.text?.toString()?.takeIf { it.isNotBlank() }
            ?: extras.getCharSequence(Notification.EXTRA_BIG_TEXT)?.toString()?.takeIf { it.isNotBlank() }
            ?: extras.getCharSequence(Notification.EXTRA_TEXT)?.toString().orEmpty()
        val threadLines = (historic + messages).takeLast(10).mapNotNull { message ->
            val messageText = message.text?.toString()?.trim().orEmpty()
            if (messageText.isBlank()) null else "${message.senderPerson?.name ?: "Me/User"}: $messageText"
        }
        if (!ScreeningPolicy.readable(text)) {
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
        val latestSender = latestIncoming?.senderPerson?.name?.toString()?.takeIf { it.isNotBlank() }
        val sender = when {
            isGroupConversation == true -> title
            isMessagingStyle -> latestSender ?: title
            notification.category == Notification.CATEGORY_MESSAGE -> title
            else -> extras.getCharSequence(Notification.EXTRA_SUB_TEXT)?.toString()?.takeIf { it.isNotBlank() } ?: title
        }
        val shortcutId = notification.shortcutId
        val senderKey = CommunicationContextEngine.buildSenderKey(
            sbn.packageName,
            shortcutId,
            sender.ifBlank { title }
        )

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
            latestMessageAt = latestIncoming?.timestamp?.takeIf { it > 0L },
            // Keep the conversation title as sender for existing thread rules and grouping.
            // An absent MessagingStyle author must never turn the title into a person.
            latestIncomingAuthor = latestSender.orEmpty(),
            allowSound = currentInterruptionFilter == INTERRUPTION_FILTER_ALL
        )

        coalescer.cancel(sbn.key) { it.postedAt <= sbn.postTime }
        versions[sbn.key] = sbn.postTime
        val cache = app.container.actionIntentCache
        val entry = cache.captureFromNotification(
            sbn.key, sbn.packageName, senderKey, sender.ifBlank { title }, notification, sbn.postTime
        )
        fun admit() {
            if (versions[sbn.key] == sbn.postTime && !admissions.trySend(payload).isSuccess) leaveInShade(app, sbn)
        }
        if (!entry.hasImage || !imageSlots.tryAcquire()) {
            admit()
            return
        }
        // The grant can expire on cancellation. Bound both concurrent readers and how long
        // this alert waits for its provider. Other alerts can enter the journal immediately.
        val preview = listenerScope.async(Dispatchers.IO) {
            try {
                runCatching {
                    NotificationPreview.capture(app, sbn.packageName, notification, sbn.user == Process.myUserHandle())
                }.getOrNull()
            } finally {
                imageSlots.release()
            }
        }
        listenerScope.launch(Dispatchers.Main.immediate) {
            val image = withTimeoutOrNull(400L) { preview.await() }
            if (versions[sbn.key] != sbn.postTime) return@launch
            if (image != null) cache.attachPreview(entry, image)
            admit()
        }
    }

    private fun leaveInShade(app: PixelAgentApp, sbn: StatusBarNotification) {
        coalescer.cancel(sbn.key) { it.postedAt <= sbn.postTime }
        versions[sbn.key]?.takeIf { it <= sbn.postTime }?.let { versions.remove(sbn.key, it) }
        listenerScope.launch {
            app.container.settingsStore.finished(sbn.key, sbn.postTime)
            app.container.triageEngine.releaseToSource(sbn.key, sbn.postTime)
        }
    }

    override fun onNotificationRemoved(
        sbn: StatusBarNotification?,
        rankingMap: RankingMap?,
        reason: Int
    ) {
        if (sbn == null) return
        val app = applicationContext as? PixelAgentApp ?: return
        val userRemoved = reason == REASON_CLICK || reason == REASON_CANCEL || reason == REASON_CANCEL_ALL
        if (sbn.packageName != app.packageName) {
            app.container.websites.inbox.removed(sbn)
            // Our own interception reports REASON_LISTENER_CANCEL and leaves the routed card active.
            if (userRemoved || reason == REASON_APP_CANCEL || reason == REASON_APP_CANCEL_ALL) {
                leaveInShade(app, sbn)
            }
            return
        }

        if (!userRemoved) return
        val extras = sbn.notification.extras ?: return
        val recordId = extras.getLong(NotificationChannelsManager.EXTRA_PIXEL_RECORD_ID, -1L)
        if (recordId <= 0L) return
        val sourcePostedAt = extras.getLong(NotificationChannelsManager.EXTRA_PIXEL_SOURCE_POSTED_AT, -1L)
            .takeIf { it >= 0L }
        val conversationKey = extras.getString(NotificationChannelsManager.EXTRA_PIXEL_CONVERSATION_KEY)
        listenerScope.launch {
            val cleared = app.container.triageEngine.dismissUrgentAlert(
                recordId,
                sourcePostedAt,
                sbn.postTime,
                conversationKey
            )
            if (cleared.isEmpty()) return@launch

            val sourceVersions = cleared.associate { it.sbnKey to it.postedAt }
            withContext(Dispatchers.Main.immediate) {
                val activeMatches = getActiveNotifications(sourceVersions.keys.toTypedArray()).orEmpty()
                    .filter { active -> sourceVersions[active.key]?.let { active.postTime <= it } == true &&
                        !app.container.websites.inbox.keepOriginal(active) }
                if (activeMatches.isNotEmpty()) {
                    cancelNotifications(activeMatches.map { it.key }.toTypedArray())
                }
            }

            if (reason == REASON_CLICK) {
                val matched = cleared.firstOrNull { it.id == recordId } ?: return@launch
                val senderKey = CommunicationContextEngine.buildSenderKey(
                    matched.packageName,
                    matched.shortcutId,
                    matched.sender.ifBlank { matched.title }
                )
                app.container.actionIntentCache.recordEngagement(
                    senderKey = senderKey,
                    packageName = matched.packageName,
                    displayName = matched.sender.ifBlank { matched.title },
                    opened = true
                )
            }
        }
    }

    private fun readMessages(extras: Bundle, key: String): List<MessagingStyle.Message> {
        val bundles = BundleCompat.getParcelableArray(extras, key, Parcelable::class.java) ?: return emptyList()
        return MessagingStyle.Message.getMessagesFromBundleArray(bundles)
    }

    override fun onListenerDisconnected() {
        (applicationContext as? PixelAgentApp)?.container?.homeTexts?.activePhotos?.disconnect(this)
        (applicationContext as? PixelAgentApp)?.container?.joan?.listenerReady = false
        (applicationContext as? PixelAgentApp)?.container?.websites?.inbox?.disconnected(this)
        super.onListenerDisconnected()
        requestRebind(ComponentName(this, GatekeeperNotificationListener::class.java))
    }

    override fun onDestroy() {
        (applicationContext as? PixelAgentApp)?.container?.homeTexts?.activePhotos?.disconnect(this)
        (applicationContext as? PixelAgentApp)?.container?.joan?.listenerReady = false
        (applicationContext as? PixelAgentApp)?.container?.websites?.inbox?.disconnected(this)
        admissions.close()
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
