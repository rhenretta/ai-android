package com.personal.pixelagent.network

import android.app.Notification
import android.service.notification.StatusBarNotification
import com.personal.pixelagent.data.local.AgentDao
import com.personal.pixelagent.data.local.SavedTextAlert
import com.personal.pixelagent.data.local.TriageTier
import com.personal.pixelagent.data.settings.SecureSettingsStore
import com.personal.pixelagent.gatekeeper.CapturedNotificationPayload
import com.personal.pixelagent.gatekeeper.ScreeningPolicy
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json

/**
 * Google Messages must keep the original reply action for Joan. Writing a
 * normal triage record would also affect the digest and actionable cards.
 * Keep incoming text only, under the independent home-history permission.
 * Photos still require a fresh, exact match against the live notification.
 */
internal class LinkedTextHistory(
    private val settings: SecureSettingsStore, private val dao: AgentDao
) {
    @Serializable
    private data class Entry(
        val key: String, val posted: Long, val at: Long, val sender: String, val text: String,
        val cleared: Boolean = false, val spam: Boolean = false
    ) {
        fun alert() = SavedTextAlert(key, sender, text, Json.encodeToString(listOf("$sender: $text")),
            posted, at, if (spam) TriageTier.SPAM else TriageTier.SUMMARY, cleared)
    }

    private data class Update(
        val grant: String, val key: String, val posted: Long, val entries: List<Entry>? = null,
        val title: String = "", val shortcut: String? = null
    )

    private val updates = Channel<Update>(128)

    fun start(scope: CoroutineScope) {
        scope.launch(Dispatchers.IO) {
            for (update in updates) {
                try {
                    apply(update)
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    // Never let local history errors interrupt the website reply or log the text.
                }
            }
        }
    }

    // Never queue a notification object, URI, bitmap or reply token.
    fun posted(sbn: StatusBarNotification, alert: DirectAlert) {
        runCatching { snapshot(sbn, alert) }.getOrNull()?.let { updates.trySend(it) }
    }

    fun removed(sbn: StatusBarNotification) {
        removal(sbn)?.let { updates.trySend(it) }
    }

    private fun removal(sbn: StatusBarNotification): Update? {
        if (sbn.packageName != MESSAGES) return null
        return Update(settings.historyGrant ?: return null, sbn.key, sbn.postTime)
    }

    private fun snapshot(sbn: StatusBarNotification, alert: DirectAlert): Update? {
        val grant = settings.historyGrant ?: return null
        if (!settings.state.value.websiteRequests || sbn.packageName != MESSAGES || alert.me == null ||
            sbn.notification.extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE) != null) return null
        val sender = alert.target.sender
        val latest = System.currentTimeMillis() + 60_000
        val entries = alert.messages.mapNotNull { message ->
            val author = message.senderPerson ?: return@mapNotNull null
            if (author == alert.me || author.name?.toString() != sender ||
                message.timestamp !in 1L..latest) return@mapNotNull null
            val text = message.text?.toString()?.trim().orEmpty()
            val imageOnly = text.isEmpty() && message.dataMimeType?.startsWith("image/") == true
            if (!imageOnly && (!ScreeningPolicy.readable(text) || text.length > 4096)) return@mapNotNull null
            Entry(sbn.key, sbn.postTime, message.timestamp, sender, text)
        }
        if (entries.isEmpty()) return null
        return Update(grant, sbn.key, sbn.postTime, entries,
            sbn.notification.extras.getCharSequence(Notification.EXTRA_TITLE)?.toString() ?: sender,
            sbn.notification.shortcutId)
    }

    private fun stored(grant: String): List<Entry> =
        settings.linkedAlerts(grant)?.let { Json.decodeFromString<List<Entry>>(it) }.orEmpty()

    // The single channel consumer preserves source order, including removals.
    private suspend fun apply(update: Update) {
        if (settings.historyGrant != update.grant) return
        val prior = stored(update.grant)
        val next = if (update.entries == null) {
            prior.map { if (it.key == update.key && it.posted <= update.posted) it.copy(cleared = true) else it }
        } else {
            val rules = dao.getActiveMemories()
            val incoming = update.entries.map { row ->
                val payload = CapturedNotificationPayload(
                    sbnKey = row.key, shortcutId = update.shortcut, packageName = MESSAGES, appName = "Messages",
                    category = Notification.CATEGORY_MESSAGE, isConversationShortcut = true,
                    sender = row.sender, title = update.title, body = row.text, messagingThreadLines = emptyList(),
                    postedAt = row.posted, allowSound = false, isGroupConversation = false,
                    latestMessageAt = row.at, latestIncomingAuthor = row.sender
                )
                val previous = prior.firstOrNull { it.key == row.key && it.at == row.at && it.text == row.text }
                row.copy(cleared = previous?.cleared == true, spam = previous?.spam == true || rules.any {
                    ScreeningPolicy.exactDecision(payload, listOf(it), requireSenderAlert = false)?.tier == TriageTier.SPAM
                })
            }
            val merged = (prior + incoming).sortedByDescending { it.posted }
                .distinctBy { Triple(it.key, it.at, it.text) }.sortedByDescending { it.at }
            var remaining = 128_000
            merged.take(256).takeWhile {
                remaining -= it.text.length + it.key.length + it.sender.length
                remaining >= 0
            }
        }
        if (prior != next) settings.saveLinkedAlerts(update.grant, Json.encodeToString(next))
    }

    suspend fun alerts(start: Long, end: Long, limit: Int): List<SavedTextAlert> {
        val grant = settings.historyGrant
        val ordinary = dao.savedTextAlerts(start, end, limit)
        if (grant == null || grant != settings.historyGrant) return ordinary
        val extra = stored(grant).filter { it.at in start until end }.map { it.alert() }
        if (extra.isEmpty()) return ordinary
        // A screened spam decision always wins. Otherwise prefer the live
        // snapshot on a repost, so photo checks use the current version.
        return (ordinary + extra).sortedWith(compareByDescending<SavedTextAlert> { it.tier == TriageTier.SPAM }
            .thenByDescending { it.postedAt })
            .distinctBy { Triple(it.sbnKey, it.latestMessageAt ?: it.postedAt, it.body.trim()) }
            .sortedByDescending { it.latestMessageAt ?: it.postedAt }.take(limit)
    }

    private companion object {
        const val MESSAGES = "com.google.android.apps.messaging"
    }
}
