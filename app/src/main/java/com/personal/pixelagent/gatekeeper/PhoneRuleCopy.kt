package com.personal.pixelagent.gatekeeper

import androidx.room.withTransaction
import com.personal.pixelagent.data.local.AgentDao
import com.personal.pixelagent.data.local.AppDatabase
import com.personal.pixelagent.data.local.MemoryCategory
import com.personal.pixelagent.data.local.MemoryEntity
import com.personal.pixelagent.data.local.TraceLogEntity
import com.personal.pixelagent.data.local.TriageTier
import java.security.MessageDigest
import java.text.Normalizer
import kotlinx.serialization.json.*

/** A one-time copy of screening rules. Device permissions and private context stay local. */
internal object PhoneRuleCopy {
    private const val MAX_RULES = 1000
    private const val MAX_LENGTH = 4096
    private const val RECEIPT = "PHONE_RULE_COPY"

    suspend fun export(dao: AgentDao): JsonArray {
        val rules = dao.getActiveMemories().filter(ScreeningPolicy::isNotificationRule)
        require(rules.size <= MAX_RULES)
        return buildJsonArray {
            for (rule in rules) {
                require(rule.content.length <= MAX_LENGTH)
                addJsonObject {
                    put("category", rule.category.name)
                    put("content", rule.content)
                }
            }
        }
    }

    private fun decode(value: JsonElement): MemoryEntity {
        require(value is JsonObject && value.keys == setOf("category", "content"))
        val category = MemoryCategory.entries.firstOrNull { value["category"] == JsonPrimitive(it.name) }
        val content = value["content"] as? JsonPrimitive
        require(category != null && content != null && content.isString && content.content.length <= MAX_LENGTH)
        val rule = MemoryEntity(category = category, content = content.content, sourceSummary = "Copied from another phone")
        require(ScreeningPolicy.isNotificationRule(rule))
        return rule
    }

    suspend fun merge(
        db: AppDatabase, rules: JsonArray, transferId: String, valid: () -> Boolean = { true }
    ): JsonObject {
        require(transferId.isNotBlank() && transferId.length <= 256 && rules.size <= MAX_RULES)
        val incoming = rules.map(::decode)
        val receipt = MessageDigest.getInstance("SHA-256").digest(transferId.toByteArray())
            .joinToString("") { "%02x".format(it) }
        return db.withTransaction {
            check(valid())
            // Commit a content-free receipt alongside the rows. If the acknowledgment was
            // lost, replay the counts even if the owner has since edited or deleted a rule.
            db.openHelper.writableDatabase.query(
                "SELECT decisionPayload FROM trace_logs WHERE subsystem = ? AND eventType = ? LIMIT 1",
                arrayOf(RECEIPT, receipt)
            ).use { cursor ->
                if (cursor.moveToFirst()) {
                    check(valid())
                    return@withTransaction Json.parseToJsonElement(cursor.getString(0)).jsonObject
                }
            }
            val dao = db.agentDao()
            val active = dao.getActiveMemories()
            val index = RuleIndex()
            active.filter(ScreeningPolicy::isNotificationRule).forEach(index::remember)
            var added = 0
            var duplicates = 0
            var conflicts = 0
            // DAO reads newest first. Preserve both phones' order and local priority.
            var timestamp = active.lastOrNull()?.updatedAt ?: System.currentTimeMillis()
            for (rule in incoming) {
                when (index.check(rule)) {
                    Decision.DUPLICATE -> duplicates++
                    Decision.CONFLICT -> conflicts++
                    Decision.ADD -> {
                        index.remember(rule)
                        timestamp--
                        dao.insertMemory(rule.copy(createdAt = timestamp, updatedAt = timestamp))
                        added++
                    }
                }
            }
            val result = buildJsonObject {
                put("added", added)
                put("duplicates", duplicates)
                put("conflicts", conflicts)
            }
            dao.insertTraceLog(TraceLogEntity(
                subsystem = RECEIPT, eventType = receipt,
                reasoningRationale = "Copied phone rules without replacing local rules.",
                decisionPayload = result.toString()
            ))
            check(valid())
            result
        }
    }

    private enum class Decision { ADD, DUPLICATE, CONFLICT }

    private class RuleIndex {
        private val statements = mutableSetOf<Pair<MemoryCategory, String>>()
        private val alerted = mutableSetOf<String>()
        private val scopes = mutableMapOf<Pair<String, String>, MutableSet<ScopedRule>>()

        fun remember(rule: MemoryEntity) {
            statements.add(rule.category to rule.content.trim())
            alerted.addAll(senders(rule))
            scoped(rule.content.trim())?.let { scopes.getOrPut(it.key) { mutableSetOf() }.add(it) }
        }

        fun check(rule: MemoryEntity): Decision {
            if ((rule.category to rule.content.trim()) in statements) return Decision.DUPLICATE
            val names = senders(rule)
            if (names.isNotEmpty() && alerted.containsAll(names)) return Decision.DUPLICATE
            val candidate = scoped(rule.content.trim()) ?: return Decision.ADD
            val existing = scopes[candidate.key].orEmpty()
            if (candidate in existing) return Decision.DUPLICATE
            if (existing.any { it.conflicts(candidate) }) return Decision.CONFLICT
            return Decision.ADD
        }
    }

    private val spaces = Regex("""[\p{Zs}\t]+""")
    private fun senders(rule: MemoryEntity): List<String> {
        if (rule.category != MemoryCategory.STANDING_DIRECTIVE) return emptyList()
        return SenderAlerts.parse(rule.content).orEmpty().map {
            Normalizer.normalize(it.trim(), Normalizer.Form.NFC).replace(spaces, " ").lowercase()
        }
    }

    // Mirror the deterministic forms in ScreeningPolicy. Cross-app sender alerts can
    // coexist with scoped exceptions. Never infer an action from free-form prose.
    private data class ScopedRule(
        val key: Pair<String, String>, val tier: TriageTier, val topic: String? = null, val title: String? = null
    ) {
        fun conflicts(other: ScopedRule): Boolean {
            if (tier == other.tier) return false
            if (title != null && other.title != null) return title == other.title
            if (topic != null && other.topic != null) return topic.contains(other.topic) || other.topic.contains(topic)
            return true
        }
    }

    private val action = Regex(
        """(alert|hold|block) (?:messages|notifications) from '(.+?)' in '(.+?)'(?: containing '([^']+)')?\.?""",
        RegexOption.IGNORE_CASE
    )
    private val urgent = Regex("""Treat notifications from '(.+?)' in (.+?) similar to '(.*)' as URGENT\.""")
    private val spam = Regex("""Disregard unsolicited or noisy notifications from '(.+?)' in (.+?) similar to '(.*)' as SPAM\.""")

    private fun scoped(text: String): ScopedRule? {
        action.matchEntire(text)?.let {
            val (verb, sender, app, topic) = it.destructured
            val tier = when (verb.lowercase()) {
                "alert" -> TriageTier.URGENT
                "hold" -> TriageTier.SUMMARY
                else -> TriageTier.SPAM
            }
            return ScopedRule(sender.lowercase() to app.lowercase(), tier, topic.lowercase().ifEmpty { null })
        }
        val correction = urgent.matchEntire(text) ?: spam.matchEntire(text) ?: return null
        val (sender, app, title) = correction.destructured
        val tier = if (text.startsWith("Treat ")) TriageTier.URGENT else TriageTier.SPAM
        return ScopedRule(sender.lowercase() to app.lowercase(), tier, title = title)
    }
}
