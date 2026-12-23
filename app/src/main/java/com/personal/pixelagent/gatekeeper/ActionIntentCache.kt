package com.personal.pixelagent.gatekeeper

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.util.LruCache
import com.personal.pixelagent.data.local.AgentDao
import com.personal.pixelagent.data.local.NotificationRecordEntity
import com.personal.pixelagent.data.local.SenderEngagementEntity

data class CachedNotificationActions(
    val sbnKey: String,
    val packageName: String,
    val senderKey: String,
    val senderDisplay: String,
    val contentIntent: PendingIntent?,
    val replyAction: Notification.Action?,
    val remoteInputs: Array<RemoteInput>?,
    val postedAt: Long,
    val sourceWhen: Long,
    val hasImage: Boolean,
    val hasPicture: Boolean,
    val buttons: List<Notification.Action>,
    val preview: NotificationPreview? = null
)

/**
 * Retains live `PendingIntent` and `RemoteInput` references in memory after raw notifications
 * are canceled from the status bar, allowing both re-emitted URGENT alerts and conversational
 * quick-replies / digest taps to open or reply directly inside the source app.
 */
class ActionIntentCache(private val dao: AgentDao) {

    private val pending = LruCache<Pair<String, Long>, CachedNotificationActions>(150)
    private val byRecordId = LruCache<Long, CachedNotificationActions>(150)
    // Keep images out of the journal, database and long-lived action entries. Eviction
    // must never invalidate a tap or a reply. Android may reuse a key for another event.
    private val previews = object : LruCache<Pair<String, Long>, NotificationPreview>(12 * 1024 * 1024) {
        override fun sizeOf(key: Pair<String, Long>, value: NotificationPreview) = maxOf(96 * 1024, value.byteCount)
    }

    @Synchronized internal fun clear() {
        pending.evictAll()
        byRecordId.evictAll()
        previews.evictAll()
    }

    fun captureFromNotification(
        sbnKey: String,
        packageName: String,
        senderKey: String,
        senderDisplay: String,
        notification: Notification,
        postedAt: Long
    ): CachedNotificationActions {
        val actions = notification.actions.orEmpty()
        val reply = actions.firstOrNull { it.actionIntent != null && !it.remoteInputs.isNullOrEmpty() }
        // Forward only user-tapped buttons from the posting app. Do not import
        // arbitrary extras, custom views or delete/full-screen intents.
        val buttons = actions.asSequence().mapNotNull { action ->
            val intent = action.actionIntent ?: return@mapNotNull null
            if (action === reply) return@mapNotNull action
            if (intent.creatorPackage != packageName || action.title.isNullOrBlank() ||
                !action.remoteInputs.isNullOrEmpty() || !action.dataOnlyRemoteInputs.isNullOrEmpty() ||
                action.isContextual) return@mapNotNull null
            Notification.Action.Builder(null, action.title.toString(), intent)
                .setAuthenticationRequired(action.isAuthenticationRequired)
                .setSemanticAction(action.semanticAction)
                .build()
        }.take(3).toList()
        val hasPicture = NotificationPreview.hasPicture(notification)
        val entry = CachedNotificationActions(
            sbnKey = sbnKey,
            packageName = packageName,
            senderKey = senderKey,
            senderDisplay = senderDisplay,
            contentIntent = notification.contentIntent,
            replyAction = reply,
            remoteInputs = reply?.remoteInputs,
            postedAt = postedAt,
            sourceWhen = notification.`when`,
            hasImage = hasPicture || NotificationPreview.hasThumbnail(notification),
            hasPicture = hasPicture,
            buttons = if (reply != null && reply !in buttons) buttons.take(2) + reply else buttons
        )
        synchronized(this) {
            val version = sbnKey to postedAt
            previews.remove(version)
            pending.put(version, entry)
        }
        return entry
    }

    @Synchronized
    fun attachPreview(entry: CachedNotificationActions, preview: NotificationPreview) {
        val version = entry.sbnKey to entry.postedAt
        if (pending.get(version) === entry) previews.put(version, preview)
    }

    /** A camera can reuse both its notification key and the exact same words for a later visitor.
     * A stable event time identifies a refresh. Allow a short text-to-image transition too,
     * since an app may build a new notification with a fresh timestamp after downloading a photo.
     */
    @Synchronized
    internal fun pictureUpdate(
        previous: NotificationRecordEntity, payload: CapturedNotificationPayload
    ): Boolean? {
        if (payload.latestMessageAt != null || payload.isGroupConversation != null) return null
        val before = byRecordId.get(previous.id) ?: return null
        val next = pending.get(payload.sbnKey to payload.postedAt) ?: return null
        if (!before.hasPicture && !next.hasPicture) return null
        return (before.sourceWhen > 0 && before.sourceWhen == next.sourceWhen) ||
            (!before.hasPicture && next.hasPicture && payload.postedAt - previous.postedAt in 0L..30_000L)
    }

    @Synchronized
    fun bindRecordId(recordId: Long, sbnKey: String, postedAt: Long, sameDelivery: Boolean = false) {
        val version = sbnKey to postedAt
        val previous = byRecordId.get(recordId)
        val entry = pending.remove(version)
        if (entry == null) {
            if (!sameDelivery) byRecordId.remove(recordId)
            return
        }
        if (previous?.sbnKey == sbnKey && previous.postedAt != postedAt) {
            if (previous.postedAt > postedAt) return
            // A later buttons-only refresh of the same delivery can omit the camera image.
            val old = previews.remove(sbnKey to previous.postedAt)
            if (sameDelivery && old != null && !entry.hasImage) {
                previews.put(version, old)
                byRecordId.put(recordId, entry.copy(hasImage = true, hasPicture = old.picture != null))
                return
            }
        }
        byRecordId.put(recordId, entry)
    }

    @Synchronized
    fun getByRecordId(recordId: Long): CachedNotificationActions? {
        val entry = byRecordId.get(recordId) ?: return null
        val preview = previews.get(entry.sbnKey to entry.postedAt) ?: return entry
        return entry.copy(preview = preview)
    }

    suspend fun openNotificationTarget(
        context: Context,
        recordId: Long,
        fallbackPackageName: String,
        senderKey: String,
        senderDisplay: String
    ): Boolean {
        recordEngagement(senderKey, fallbackPackageName, senderDisplay, opened = true)
        val cached = getByRecordId(recordId)
        if (cached?.contentIntent != null) {
            try {
                cached.contentIntent.send()
                return true
            } catch (_: PendingIntent.CanceledException) {
                // Fall through to package launch intent if original PendingIntent expired
            }
        }
        val launchIntent = context.packageManager.getLaunchIntentForPackage(fallbackPackageName)?.apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return if (launchIntent != null) {
            context.startActivity(launchIntent)
            true
        } else {
            false
        }
    }

    suspend fun sendQuickReplyOrThrow(
        context: Context,
        recordId: Long,
        replyText: String
    ) {
        val cached = getByRecordId(recordId)
            ?: throw IllegalStateException("Notification #$recordId is no longer in the active action cache; open the app directly to reply.")
        val action = cached.replyAction
        val inputs = cached.remoteInputs
        if (action == null || inputs.isNullOrEmpty() || action.actionIntent == null) {
            throw IllegalStateException("The source app (${cached.packageName}) did not attach a quick-reply RemoteInput action to notification #$recordId.")
        }

        val bundle = Bundle()
        for (input in inputs) {
            bundle.putCharSequence(input.resultKey, replyText)
        }
        val fillInIntent = Intent().addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
        RemoteInput.addResultsToIntent(inputs, fillInIntent, bundle)

        try {
            action.actionIntent.send(context, 0, fillInIntent)
            recordEngagement(
                senderKey = cached.senderKey,
                packageName = cached.packageName,
                displayName = cached.senderDisplay,
                replied = true
            )
        } catch (e: PendingIntent.CanceledException) {
            throw IllegalStateException("The source app revoked its quick-reply token for notification #$recordId.", e)
        }
    }

    suspend fun recordEngagement(
        senderKey: String,
        packageName: String,
        displayName: String,
        opened: Boolean = false,
        replied: Boolean = false,
        promoted: Boolean = false,
        markedSpam: Boolean = false,
        inboundSeen: Boolean = false
    ) {
        val now = System.currentTimeMillis()
        val existing = dao.getSenderEngagement(senderKey) ?: SenderEngagementEntity(
            senderKey = senderKey,
            packageName = packageName,
            displayName = displayName
        )
        dao.upsertSenderEngagement(
            existing.copy(
                displayName = displayName.ifBlank { existing.displayName },
                userOpenedCount = existing.userOpenedCount + (if (opened) 1 else 0),
                userRepliedCount = existing.userRepliedCount + (if (replied) 1 else 0),
                userPromotedCount = existing.userPromotedCount + (if (promoted) 1 else 0),
                userMarkedSpamCount = existing.userMarkedSpamCount + (if (markedSpam) 1 else 0),
                lastUserEngagedAt = if (opened || replied || promoted) now else existing.lastUserEngagedAt,
                lastInboundAt = if (inboundSeen) now else existing.lastInboundAt
            )
        )
    }
}
