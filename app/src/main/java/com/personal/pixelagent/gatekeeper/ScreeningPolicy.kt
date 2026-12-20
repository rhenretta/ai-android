package com.personal.pixelagent.gatekeeper

import android.app.Notification
import com.personal.pixelagent.agent.TriageVerdict
import com.personal.pixelagent.context.CommunicationDossier
import com.personal.pixelagent.data.local.MemoryCategory
import com.personal.pixelagent.data.local.MemoryEntity
import com.personal.pixelagent.data.local.TriageTier
import com.personal.pixelagent.data.memory.RetrievedMemoryContext
import java.text.Normalizer

/** Only deterministic, fully scoped conditions are enforceable without Joan. */
internal object ScreeningPolicy {
    private val exact = Regex("""(alert|hold|block) (?:messages|notifications) from '""", RegexOption.IGNORE_CASE)
    private val anyAppScope = Regex("""^alert messages from .+\bin\s+any\s+app\b""", RegexOption.IGNORE_CASE)
    private val spaces = Regex("""[\p{Zs}\t]+""")
    private val routing = Regex("""(?i)\b(alert|quiet|urgent|block|suppress|spam|hold|summary|notify|notifications?|silence|interrupt|digest|mute|messages?|texts?)\b""")
    private val ignored = setOf("the", "this", "all", "from", "for", "about", "with", "that", "and", "only", "when", "new")
    private val redacted = Regex(
        """(?i)^(?:sensitive (?:notification )?content (?:hidden|redacted)|content hidden|notification content hidden|unlock to (?:see|view|read).+|new message|hidden content)[.!]?$"""
    )

    fun readable(body: String) = body.isNotBlank() && !redacted.matches(body.trim())

    private fun normalizedName(name: String): String =
        Normalizer.normalize(name.trim(), Normalizer.Form.NFC).replace(spaces, " ").lowercase()

    private fun hasSenderAlert(n: CapturedNotificationPayload, rules: List<MemoryEntity>): Boolean {
        // A shortcut alone does not make a notification a message. For older journal
        // entries the sender may identify a direct contact, but never a group author.
        if (n.category != Notification.CATEGORY_MESSAGE && n.isGroupConversation == null &&
            n.messagingThreadLines.isEmpty()) return false
        val author = n.latestIncomingAuthor ?: n.sender.takeUnless { n.isGroupConversation == true }
        if (author.isNullOrBlank()) return false
        val name = normalizedName(author)
        return rules.any { rule ->
            rule.active && rule.category == MemoryCategory.STANDING_DIRECTIVE &&
                SenderAlerts.parse(rule.content)?.any { normalizedName(it) == name } == true
        }
    }

    // Online, resolve only explicit cross-app alerts here. An applicable app/thread/topic
    // rule is more specific. Conflicts between scoped rules keep their usual routing.
    fun exactDecision(
        n: CapturedNotificationPayload,
        rules: List<MemoryEntity>,
        requireSenderAlert: Boolean
    ): TriageVerdict? {
        val alert = hasSenderAlert(n, rules)
        if (requireSenderAlert && !alert) return null
        val scoped = rules.asSequence().filter { it.active }.mapNotNull { matches(it, n) }.toSet()
        if (scoped.isEmpty() && alert) {
            return TriageVerdict("The sender matches your alert rule across apps.", TriageTier.URGENT)
        }
        val tier = scoped.singleOrNull() ?: return null
        return TriageVerdict("Matched an exact rule on this phone.", tier)
    }

    private fun matches(rule: MemoryEntity, n: CapturedNotificationPayload): TriageTier? {
        val sender = n.sender.ifBlank { n.title }
        if (sender.isBlank()) return null
        val content = rule.content.trim()
        // Existing corrections bind the sender to this app AND title.
        if (content == "Treat notifications from '$sender' in ${n.appName} similar to '${n.title}' as URGENT.") {
            return TriageTier.URGENT
        }
        if (content == "Disregard unsolicited or noisy notifications from '$sender' in ${n.appName} similar to '${n.title}' as SPAM.") {
            return TriageTier.SPAM
        }
        val prefix = exact.matchAt(content, 0) ?: return null
        val verb = prefix.groupValues[1]
        val scope = content.removePrefix(prefix.value).removeSuffix(".")
        val app = listOf(n.appName, n.packageName).map { "$sender' in '$it'" }
            .firstOrNull { scope.startsWith(it, ignoreCase = true) } ?: return null
        val condition = scope.drop(app.length)
        if (condition.isNotEmpty()) {
            val topic = Regex(""" containing '([^']+)'""", RegexOption.IGNORE_CASE)
                .matchEntire(condition)?.groupValues?.get(1) ?: return null
            if (!n.body.contains(topic, ignoreCase = true)) return null
        }
        return when (verb.lowercase()) {
            "alert" -> TriageTier.URGENT
            "hold" -> TriageTier.SUMMARY
            else -> TriageTier.SPAM
        }
    }

    fun isNotificationRule(rule: MemoryEntity) = rule.active &&
        rule.category != MemoryCategory.RELATIONSHIP && routing.containsMatchIn(rule.content)

    fun relevant(n: CapturedNotificationPayload, all: List<MemoryEntity>): RetrievedMemoryContext {
        val details = listOf(n.sender, n.title, n.appName, n.packageName, n.body).joinToString(" ").lowercase()
        val words = details.split(Regex("[^\\p{L}\\p{N}]+")).filter {
            it.length >= 3 && it !in ignored && !routing.matches(it)
        }.toSet()
        val selected = all.asSequence().filter(::isNotificationRule)
            .filter { rule ->
                val text = rule.content.trim().lowercase()
                when {
                    exact.matchAt(text, 0) != null || text.startsWith("treat notifications from '") ||
                        text.startsWith("disregard unsolicited or noisy notifications from '") -> matches(rule, n) != null
                    // Keep name lists local. A malformed rule must not become a keyword match.
                    anyAppScope.containsMatchIn(text) -> false
                    text.startsWith("do not disregard messages from '") ->
                        text.startsWith("do not disregard messages from '${n.sender}' in ${n.appName} as spam".lowercase())
                    else -> text.split(Regex("[^\\p{L}\\p{N}]+")).any { it in words } ||
                        text.contains("all notifications") || text.contains("all messages") && n.isMessage()
                }
            }.sortedByDescending { it.updatedAt }.take(20).toList()
        val (standing, others) = selected.partition { it.category == MemoryCategory.STANDING_DIRECTIVE }
        return RetrievedMemoryContext(standing, others)
    }

    fun fallback(n: CapturedNotificationPayload, rules: List<MemoryEntity>): TriageVerdict {
        exactDecision(n, rules, requireSenderAlert = false)?.let { return it }
        val tier = if (n.isMessage()) TriageTier.PASSTHROUGH_ERROR else TriageTier.SUMMARY
        return TriageVerdict("Joan unavailable. Android message type determined delivery.", tier,
            summaryBullet = "[Unreviewed] ${n.title}: ${n.body}")
    }

    private fun CapturedNotificationPayload.isMessage() = category == Notification.CATEGORY_MESSAGE ||
        isConversationShortcut || isGroupConversation != null
}

internal fun CommunicationDossier.screeningSignals() = buildString {
    appendLine("Saved contact: ${contactMatch != null}. Starred: ${contactMatch?.starred == true}.")
    appendLine("Previously replied: ${(smsEngagement?.sentByUserCount ?: 0) > 0}.")
    appendLine("Call in last 15 min: ${callEngagement?.calledWithinLast15Minutes == true}.")
    appendLine("Nearby calendar match: ${upcomingCalendarLines.any { it.endsWith(" [MATCHES SENDER]") }}.")
    appendLine(crossAppEngagementSummary.takeIf { it.matches(Regex("User opened=[0-9]+, quick-replied=[0-9]+, promoted=[0-9]+, markedSpam=[0-9]+")) }.orEmpty())
}
