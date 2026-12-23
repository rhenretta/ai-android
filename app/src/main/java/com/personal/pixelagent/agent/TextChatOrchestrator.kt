package com.personal.pixelagent.agent

import com.personal.pixelagent.data.local.*
import com.personal.pixelagent.data.settings.SecureSettingsStore
import com.personal.pixelagent.network.*
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*

data class ChatTurnResult(val replyText: String, val exitedPrivateMode: Boolean)

/** The Jetson already has this question. Never place it back in the composer. */
class ResearchInterrupted : IOException("Joan received your question, but the search ended without an answer.")

/** Only the Jetson chooses what enters shared history. Never upload the old phone timeline. */
class TextChatOrchestrator(
    private val dao: AgentDao,
    private val settings: SecureSettingsStore,
    private val transport: JoanTransport,
    private val executor: AgentToolExecutor
) {
    private val syncing = Mutex()
    private val sending = Mutex()
    private val ids = AtomicLong(-1)
    private val generation = AtomicLong()
    private val shared = MutableStateFlow<List<ConversationTurnEntity>>(emptyList())
    private val transient = MutableStateFlow<List<ConversationTurnEntity>>(emptyList())
    private data class Preview(val input: Long, val output: Long)
    private val previews = java.util.concurrent.ConcurrentHashMap<String, Preview>()
    private var cursor = 0L
    private var identity: String? = null

    val timeline: Flow<List<ConversationTurnEntity>> = combine(
        settings.state, shared, transient, dao.observeConversationTimeline()
    ) { snapshot, history, live, receipts ->
        if (snapshot.privateModeActive) live.filter { it.sessionId == "private" }
        else ((if (snapshot.isPaired) history else emptyList()) +
            receipts.filter { it.role == TurnRole.ACTION_RECEIPT } +
            live.filterNot { it.sessionId == "private" }).sortedBy { it.timestamp }
    }

    internal fun clearPairingCache() {
        resetPrivate()
        shared.value = emptyList()
        cursor = 0L
        identity = null
    }

    fun clearTemporary() {
        generation.incrementAndGet()
        previews.clear()
        transient.update { list -> list.filter { it.sessionId == "private" } }
    }

    fun resetPrivate() {
        generation.incrementAndGet()
        previews.clear()
        transient.value = emptyList()
    }

    private suspend fun lookupStatus(refreshing: Boolean = false) {
        val id = settings.uncertainRequest ?: return
        val result = transport.request("status", buildJsonObject { put("request_id", id) })
        if (result.string("state") == "pending") {
            if (refreshing) return
            throw IOException("Joan is still processing the previous message.")
        }
        withContext(Dispatchers.IO) {
            synchronized(settings) {
                if (settings.uncertainRequest == id) settings.uncertainRequest = null
            }
        }
        // An uncertain send remains a distinct turn. Never send the draft again
        // in the same operation that discovers its outcome, even after restart.
        if (result.string("state") == "completed") {
            if (refreshing) return
            throw IOException("Joan finished the previous request. Review Chat before sending again.")
        }
        previews.remove(id)?.let { old ->
            transient.update { turns -> turns.filterNot { it.id == old.input || it.id == old.output } }
        }
        if (result.string("state") == "interrupted") {
            throw IOException("Joan received your message but didn’t finish replying. Check any actions before trying again.")
        }
        throw IOException("Joan couldn’t verify the last request. Check its outcome before trying again.")
    }

    suspend fun refresh() {
        if (!settings.isPaired || settings.isPrivateModeActive() || !syncing.tryLock()) return
        try {
            if (identity != settings.pairing) {
                shared.value = emptyList()
                cursor = 0L
                identity = settings.pairing
            }
            val check = if (settings.uncertainRequest != null && sending.tryLock()) {
                try { runCatching { lookupStatus(refreshing = true) }.exceptionOrNull() } finally { sending.unlock() }
            } else null
            do {
                val page = transport.request("history", buildJsonObject { put("after", cursor) })
                if (settings.isPrivateModeActive() || identity != settings.pairing) return
                val next = page["cursor"]?.jsonPrimitive?.longOrNull ?: return
                val incoming = page.getValue("turns").jsonArray.mapNotNull { raw ->
                    val turn = raw.jsonObject
                    val id = turn["id"]?.jsonPrimitive?.longOrNull ?: return@mapNotNull null
                    if (id <= 0 || turn["temporary"] == JsonPrimitive(true)) return@mapNotNull null
                    val origin = turn.string("source").takeIf { it == "phone" || it == "home" } ?: "joan"
                    ConversationTurnEntity(
                        id = Long.MIN_VALUE + id, sessionId = origin,
                        modality = if (turn.string("modality") == "voice") TurnModality.VOICE else TurnModality.TEXT,
                        role = when (turn.string("role")) {
                            "assistant" -> TurnRole.ASSISTANT
                            "user" -> TurnRole.USER
                            else -> return@mapNotNull null
                        },
                        text = turn.string("text"),
                        timestamp = turn["timestamp_ms"]?.jsonPrimitive?.longOrNull ?: System.currentTimeMillis()
                    )
                }
                shared.update { (it + incoming).distinctBy { turn -> turn.id }.takeLast(250) }
                page.getValue("turns").jsonArray.forEach { raw ->
                    val turn = raw.jsonObject
                    if (turn.string("role") == "user") {
                        previews[turn.string("request_id")]?.input?.let { input ->
                            transient.update { turns -> turns.filterNot { it.id == input } }
                        }
                    } else if (turn.string("role") == "assistant") {
                        previews.remove(turn.string("request_id"))?.let { replaced ->
                            transient.update { turns -> turns.filterNot { it.id == replaced.input || it.id == replaced.output } }
                        }
                    }
                }
                if (next <= cursor) break
                cursor = next
            } while (page["has_more"] == JsonPrimitive(true))
            if (check != null) throw check
        } finally {
            syncing.unlock()
        }
    }

    private fun turn(private: Boolean, role: TurnRole, text: String) = ConversationTurnEntity(
        id = ids.getAndDecrement(), sessionId = if (private) "private" else "temporary",
        modality = TurnModality.TEXT, role = role, text = text
    )

    suspend fun sendUserMessage(rawMessage: String): ChatTurnResult = sending.withLock {
        val message = rawMessage.trim()
        require(message.isNotEmpty()) { "Message cannot be empty." }
        val private = settings.isPrivateModeActive()
        when (message.lowercase().trimEnd('.', '!').removePrefix("please ").removeSuffix(" now")) {
            "go into private mode", "enter private mode", "start private mode" -> {
                executor.enterPrivateMode("Private Mode selected", "private", TurnModality.TEXT)
                return@withLock ChatTurnResult("Private Mode is on.", false)
            }
            "exit private mode", "end private mode", "leave private mode" -> {
                if (private) executor.exitPrivateModeAndPurge()
                return@withLock ChatTurnResult("Private Mode is off.", true)
            }
        }
        val pairing = checkNotNull(settings.pairing) { "Pair with Joan first." }
        if (!private) lookupStatus()
        val id = UUID.randomUUID().toString()
        val epoch = generation.get()
        val input = turn(private, TurnRole.USER, message)
        val output = turn(private, TurnRole.ASSISTANT, "")
        val stream = StringBuilder()
        var researching = false
        transient.update { it + input }
        if (!private) previews[id] = Preview(input.id, output.id)
        fun removePreview() {
            previews.remove(id)
            transient.update { turns -> turns.filterNot { it.id == input.id || it.id == output.id } }
        }
        fun display(text: String) {
            if (generation.get() != epoch || private != settings.isPrivateModeActive()) return
            transient.update { turns ->
                if (input !in turns && !previews.containsKey(id)) turns
                else turns.filterNot { it.id == output.id } + output.copy(text = text)
            }
        }
        try {
            if (!private) withContext(Dispatchers.IO) {
                synchronized(settings) {
                    check(pairing == settings.pairing)
                    settings.uncertainRequest = id
                }
            }
            val result = transport.request("chat", buildJsonObject {
                put("text", message)
                put("private", private)
            }, id) { event ->
                when (event.string("op")) {
                    "progress" -> {
                        researching = true
                        display(event.string("text"))
                    }
                    "delta" -> display(stream.append(event.string("text")).toString())
                }
            }
            if (!private) withContext(Dispatchers.IO) { settings.uncertainRequest = null }
            val reply = result.string("text")
            display(reply)
            if (!private && result["temporary"] != JsonPrimitive(true)) {
                runCatching { refresh() }
            } else previews.remove(id)
            ChatTurnResult(reply, false)
        } catch (e: Exception) {
            if (researching && !private && e is IOException && e !is JoanRejected &&
                settings.pairing == pairing && !settings.isPrivateModeActive()) {
                // Check status on the next refresh. The original search has
                // already started. Never submit it again on reconnect.
                display("Waiting for Joan’s answer…")
                return@withLock ChatTurnResult("", false)
            }
            removePreview()
            if (researching && e is JoanRejected) throw ResearchInterrupted()
            if (e is DeviceLockedException) {
                // The local lock check rejected this turn before it left the phone.
                if (!private) withContext(Dispatchers.IO) {
                    if (settings.uncertainRequest == id) settings.uncertainRequest = null
                }
                throw e
            }
            if (e is CancellationException || e is JoanRejected || private) throw e
            throw IOException("Reply unconfirmed. Check the conversation before repeating this request.", e)
        }
    }
}
