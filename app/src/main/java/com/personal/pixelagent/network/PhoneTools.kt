package com.personal.pixelagent.network

import com.personal.pixelagent.agent.AgentToolExecutor
import com.personal.pixelagent.data.local.*
import com.personal.pixelagent.gatekeeper.ActionIntentCache
import com.personal.pixelagent.gatekeeper.SenderAlerts
import android.content.Context
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*
import java.util.UUID

data class ReplyDraft(
    val id: String, val recipient: String, val app: String, val text: String, val isReply: Boolean
)

internal fun toolError(message: String) = buildJsonObject {
    put("ok", false)
    put("error", message)
}

internal const val SENDER_ALERT_TOOL = "alert_message_senders"

internal val senderAlertSchema = buildJsonObject {
    put("type", "function")
    put("name", SENDER_ALERT_TOOL)
    put("description", "Propose one phone rule to alert for incoming messages from any of the named people across all messaging apps, including identifiable group authors. Use exact sender display names supplied by the user. No app name is needed.")
    put("strict", true)
    putJsonObject("parameters") {
        put("type", "object")
        put("additionalProperties", false)
        putJsonObject("properties") {
            putJsonObject("senders") {
                put("type", "array")
                putJsonObject("items") { put("type", "string") }
            }
        }
        putJsonArray("required") { add("senders") }
    }
}

internal fun senderAlertArguments(input: JsonObject): JsonObject {
    val names = input.getValue("senders").jsonArray.map {
        require(it.jsonPrimitive.isString)
        it.jsonPrimitive.content
    }
    return buildJsonObject {
        put("category", MemoryCategory.STANDING_DIRECTIVE.name)
        put("memory_statement", SenderAlerts.format(names))
    }
}

internal fun reviewItems(records: List<NotificationRecordEntity>) = buildJsonArray {
    records.asSequence().filter { !it.clearedFromDigest && it.tier != TriageTier.SPAM }
        .distinctBy { it.sbnKey }.take(20).forEach { r ->
            add(buildJsonObject {
                put("id", r.id)
                put("app", r.appName.take(120))
                put("sender", r.sender.take(160))
                put("title", r.title.take(200))
                put("body", r.body.take(1500))
                put("tier", r.tier.name)
            })
        }
}

/** Home review can read a snapshot only. All writes require a live, unlocked phone turn. */
class PhoneTools(
    private val context: Context,
    private val dao: AgentDao,
    private val executor: AgentToolExecutor,
    private val actions: ActionIntentCache,
    private val clearDigest: suspend (Map<Long, Long>) -> Unit
) {
    private val draft = MutableStateFlow<ReplyDraft?>(null)
    val replyDraft = draft.asStateFlow()
    private val confirming = Mutex()
    @Volatile private var decision: CompletableDeferred<Boolean>? = null
    private val allowed = setOf("query_notifications", "list_memories", "update_memory", "delete_memory",
        "remember_preference_or_fact", "reclassify_or_rescue_notification", "clear_digest_summary",
        "send_notification_quick_reply", "configure_gatekeeper_mode")
    val schemas by lazy {
        JsonArray(executor.buildFunctionToolsJson().filter { it.jsonObject.string("name") in allowed } + senderAlertSchema)
    }

    suspend fun review() = reviewItems(dao.getAllUnseenNotifications())

    @Synchronized
    fun confirmReply(id: String, approved: Boolean) {
        if (draft.value?.id == id) decision?.complete(approved)
    }

    fun dismiss() { decision?.complete(false) }

    private suspend fun confirm(proposal: ReplyDraft): Boolean {
        val deferred = CompletableDeferred<Boolean>()
        decision = deferred
        draft.value = proposal
        return try {
            withTimeoutOrNull(35_000L) { deferred.await() } == true
        } finally {
            draft.value = null
            decision = null
        }
    }

    suspend fun handle(message: JsonObject, voice: Boolean, valid: () -> Boolean): JsonObject {
        val senderAlert = message.string("name") == SENDER_ALERT_TOOL
        val name = if (senderAlert) "remember_preference_or_fact" else message.string("name")
        if (name !in allowed || !valid()) return toolError("Request unavailable.")
        val input = message.getValue("arguments").jsonObject
        val args = when {
            senderAlert -> senderAlertArguments(input)
            name in setOf("remember_preference_or_fact", "update_memory") &&
                SenderAlerts.parse(input.string(if (name == "update_memory") "updated_memory_statement" else "memory_statement").trim()) != null ->
                JsonObject(input + ("category" to JsonPrimitive(MemoryCategory.STANDING_DIRECTIVE.name)))
            else -> input
        }
        val id = UUID.randomUUID().toString()
        val modality = if (voice) TurnModality.VOICE else TurnModality.TEXT
        if (name == "query_notifications" || name == "list_memories") {
            return executor.executeTool(name, args, id, modality)
        }
        if (!confirming.tryLock()) return toolError("Another action is awaiting confirmation.")
        try {
            if (senderAlert) {
                val names = SenderAlerts.parse(args.string("memory_statement"))!!.toSet()
                val existing = dao.getActiveMemories().firstOrNull {
                    it.category == MemoryCategory.STANDING_DIRECTIVE &&
                        SenderAlerts.parse(it.content)?.toSet() == names
                }
                if (existing != null) return buildJsonObject {
                    put("ok", true)
                    put("already_saved", true)
                    put("memory_id", existing.id)
                    put("saved_statement", existing.content)
                }
            }
            val record = args.string("notification_id").toLongOrNull()?.let { dao.getNotificationById(it) }
            val memory = args.string("memory_id").toLongOrNull()?.let { dao.getMemoryById(it) }
            val digest = if (name == "clear_digest_summary") dao.getActiveDigestItems() else emptyList()
            val isReply = name == "send_notification_quick_reply"
            val change = when (name) {
                "remember_preference_or_fact" -> "Save rule" to args.string("memory_statement")
                "update_memory" -> "Edit rule" to
                    "${requireNotNull(memory).content}\n→ ${args.string("updated_memory_statement")}"
                "delete_memory" -> "Remove rule" to requireNotNull(memory).content
                "clear_digest_summary" -> "Clear held items" to digest.joinToString("\n") { it.title }
                "configure_gatekeeper_mode" -> "Notification screening" to
                    if (args.string("gatekeeper_enabled") == "true") "Resume" else "Pause"
                "reclassify_or_rescue_notification" -> "Change notification" to
                    "${requireNotNull(record).title} → ${args.string("new_tier")}"
                "send_notification_quick_reply" ->
                    requireNotNull(record).sender.ifBlank { record.title } to args.string("reply_text")
                else -> return toolError("Unavailable action.")
            }
            if (change.second.isBlank()) return toolError("Nothing to confirm.")
            val proposal = if (senderAlert) {
                ReplyDraft(id, "Alert across apps?", "Joan",
                    change.second + "\n\nJoan matches exact sender names, including in group chats that identify the author. People with the same display name will match too.", false)
            } else ReplyDraft(id, change.first, record?.appName ?: "Joan", change.second, isReply)
            if (!valid() || !confirm(proposal) || !valid()) return toolError("Action was not confirmed.")
            if (record != null && dao.getNotificationById(record.id) != record ||
                memory != null && dao.getMemoryById(memory.id) != memory || !valid()
            ) return toolError("This item changed. Review it again.")
            if (isReply) {
                actions.sendQuickReplyOrThrow(context, requireNotNull(record).id, change.second)
                return buildJsonObject { put("ok", true); put("status", "Dispatched. Delivery unconfirmed.") }
            }
            if (name == "clear_digest_summary") {
                clearDigest(digest.associate { it.id to it.postedAt })
                return buildJsonObject { put("ok", true) }
            }
            val confirmed = JsonObject(args + ("rationale" to JsonPrimitive("Confirmed on this phone.")))
            return executor.executeTool(name, confirmed, id, modality)
        } finally {
            confirming.unlock()
        }
    }
}
