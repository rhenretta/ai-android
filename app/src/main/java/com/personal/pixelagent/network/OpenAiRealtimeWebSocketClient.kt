package com.personal.pixelagent.network

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonObjectBuilder
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import java.util.Base64
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okio.ByteString

sealed interface LiveServerEvent {
    data object SetupComplete : LiveServerEvent
    data class AudioChunk(val itemId: String, val pcm24kBytes: ByteArray) : LiveServerEvent
    data class InputTranscript(val text: String) : LiveServerEvent
    data class OutputTranscript(val text: String) : LiveServerEvent
    data class Interrupted(val itemId: String?, val contentIndex: Int) : LiveServerEvent
    data object ResponseStarted : LiveServerEvent
    data object TurnComplete : LiveServerEvent
    data class ToolCall(val id: String, val name: String, val args: JsonObject) : LiveServerEvent
    data class Disconnected(val code: Int, val reason: String) : LiveServerEvent
    data class Error(val message: String, val throwable: Throwable) : LiveServerEvent
}

data class SeedDialogueTurn(val role: String, val text: String)

class OpenAiRealtimeWebSocketClient(
    private val httpClient: OkHttpClient,
    private val apiKeyProvider: () -> String,
    private val scope: CoroutineScope,
    private val endpoint: String = "https://api.openai.com/v1/realtime",
    private val onEvent: suspend (LiveServerEvent) -> Unit
) {
    private class Connection {
        @Volatile var socket: WebSocket? = null
        @Volatile var ready = false
        val incoming = Channel<Incoming>(Channel.UNLIMITED)
        val dialogue = ArrayDeque<DialogueEvent>()
        val pendingToolCalls = mutableSetOf<String>()
        var activeResponseId: String? = null
        var interruptedResponseId: String? = null
        var audioItemId: String? = null
        var audioContentIndex = 0
    }

    private sealed interface Incoming {
        data class Frame(val text: String) : Incoming
        data class Terminal(val event: LiveServerEvent) : Incoming
    }

    private sealed interface DialogueEvent {
        class Input(val itemId: String, var transcript: String? = null) : DialogueEvent
        data class Output(val transcript: String) : DialogueEvent
        data class CompletedResponse(val response: JsonObject) : DialogueEvent
    }

    private data class SessionConfig(val model: String, val instructions: String, val tools: JsonArray)

    @Volatile
    private var connection: Connection? = null
    private lateinit var lastSession: SessionConfig

    fun connect(
        model: String,
        voiceName: String,
        systemInstruction: String,
        tools: JsonArray,
        seedTurns: List<SeedDialogueTurn> = emptyList(),
        greetingPrompt: String? = null
    ) {
        disconnect()
        val config = SessionConfig(model, systemInstruction, tools)
        lastSession = config
        val setupFrame = sessionUpdate(voiceName, config).toString()
        val request = Request.Builder()
            .url(endpoint.toHttpUrl().newBuilder().addQueryParameter("model", model).build())
            .header("Authorization", "Bearer ${apiKeyProvider()}")
            .build()
        val newConnection = Connection()
        connection = newConnection

        newConnection.socket = httpClient.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (connection === newConnection) webSocket.send(setupFrame)
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                newConnection.incoming.trySend(Incoming.Frame(text))
            }

            override fun onMessage(webSocket: WebSocket, bytes: ByteString) {
                newConnection.incoming.trySend(Incoming.Frame(bytes.utf8()))
            }

            override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                webSocket.close(code, reason)
                newConnection.incoming.trySend(Incoming.Terminal(LiveServerEvent.Disconnected(code, reason)))
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val detail = response?.let { "OpenAI Realtime connection failed (HTTP ${it.code})." }
                    ?: (t.message ?: "OpenAI Realtime WebSocket failed.")
                newConnection.incoming.trySend(Incoming.Terminal(LiveServerEvent.Error(detail, t)))
            }
        })

        scope.launch {
            for (incoming in newConnection.incoming) {
                if (connection !== newConnection) break
                try {
                    when (incoming) {
                        is Incoming.Frame -> receive(newConnection, incoming.text, seedTurns, greetingPrompt)
                        is Incoming.Terminal -> {
                            newConnection.ready = false
                            onEvent(incoming.event)
                            if (connection === newConnection) disconnect()
                            break
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (connection === newConnection) {
                        onEvent(LiveServerEvent.Error("OpenAI Realtime event failed.", failure))
                        if (connection === newConnection) disconnect()
                    }
                    break
                }
            }
        }
    }

    fun reconnectWithVoice(
        newVoiceName: String,
        recentTurns: List<SeedDialogueTurn>,
        updatedSystemInstruction: String = lastSession.instructions
    ) {
        connect(
            model = lastSession.model,
            voiceName = newVoiceName,
            systemInstruction = updatedSystemInstruction,
            tools = lastSession.tools,
            seedTurns = recentTurns,
            greetingPrompt = "Confirm the switch to the '$newVoiceName' voice in one brief spoken sentence."
        )
    }

    fun reconnectCleanAfterPrivateExit(
        voiceName: String,
        updatedSystemInstruction: String,
        prePrivateTurns: List<SeedDialogueTurn>
    ) {
        connect(lastSession.model, voiceName, updatedSystemInstruction, lastSession.tools, prePrivateTurns)
    }

    fun sendPcm24kAudioChunk(pcmBytes: ByteArray, length: Int = pcmBytes.size) {
        val session = connection ?: return
        if (!session.ready || length <= 0) return
        val slice = if (length == pcmBytes.size) pcmBytes else pcmBytes.copyOf(length)
        session.send("input_audio_buffer.append") {
            put("audio", JsonPrimitive(Base64.getEncoder().encodeToString(slice)))
        }
    }

    fun discardUncommittedInputAudio() {
        connection?.takeIf { it.ready }?.send("input_audio_buffer.clear")
    }

    fun truncateAudio(itemId: String, contentIndex: Int, playedMilliseconds: Int) {
        connection?.takeIf { it.ready }?.send("conversation.item.truncate") {
            put("item_id", JsonPrimitive(itemId))
            put("content_index", JsonPrimitive(contentIndex))
            put("audio_end_ms", JsonPrimitive(playedMilliseconds))
        }
    }

    fun sendToolResponse(callId: String, output: JsonObject) {
        val session = connection ?: return
        if (!session.ready || !session.pendingToolCalls.remove(callId)) return
        session.send("conversation.item.create") {
            put("item", buildJsonObject {
                put("type", JsonPrimitive("function_call_output"))
                put("call_id", JsonPrimitive(callId))
                put("output", JsonPrimitive(output.toString()))
            })
        }
        if (session.pendingToolCalls.isEmpty()) session.send("response.create")
    }

    fun disconnect(immediately: Boolean = false) {
        val previous = connection ?: return
        connection = null
        previous.ready = false
        previous.incoming.cancel()
        if (immediately) previous.socket?.cancel() else previous.socket?.close(1000, "Session ended")
    }

    private suspend fun receive(
        session: Connection,
        frame: String,
        seedTurns: List<SeedDialogueTurn>,
        greetingPrompt: String?
    ) {
        val event = Json.parseToJsonElement(frame).jsonObject
        when (event.string("type")) {
            "session.updated" -> if (!session.ready) {
                seedTurns.forEach { turn ->
                    session.addTextItem(turn.role, turn.text)
                }
                if (!greetingPrompt.isNullOrBlank()) {
                    session.send("response.create") {
                        put("response", buildJsonObject { put("instructions", JsonPrimitive(greetingPrompt)) })
                    }
                }
                session.ready = true
                onEvent(LiveServerEvent.SetupComplete)
            }
            "input_audio_buffer.speech_started" -> {
                val itemId = session.audioItemId
                session.audioItemId = null
                val responseId = session.activeResponseId
                if (itemId != null || responseId != null) {
                    session.interruptedResponseId = responseId
                    onEvent(LiveServerEvent.Interrupted(itemId, session.audioContentIndex))
                }
            }
            "input_audio_buffer.committed" -> event.string("item_id")?.let {
                session.dialogue.addLast(DialogueEvent.Input(it))
            }
            "conversation.item.input_audio_transcription.completed", "conversation.item.input_audio_transcription.failed" -> {
                val itemId = event.string("item_id")
                session.dialogue.filterIsInstance<DialogueEvent.Input>().firstOrNull { it.itemId == itemId }
                    ?.transcript = event.string("transcript").orEmpty()
            }
            "response.created" -> {
                session.activeResponseId = (event["response"] as? JsonObject)?.string("id")
                onEvent(LiveServerEvent.ResponseStarted)
            }
            "response.output_audio.delta" -> {
                if (session.interruptedResponseId?.equals(event.string("response_id")) == true) return
                val itemId = event.string("item_id") ?: return
                val encoded = event.string("delta") ?: return
                session.audioItemId = itemId
                session.audioContentIndex = (event["content_index"] as? JsonPrimitive)?.intOrNull ?: 0
                onEvent(LiveServerEvent.AudioChunk(itemId, Base64.getDecoder().decode(encoded)))
            }
            "response.output_audio_transcript.delta" ->
                if (session.interruptedResponseId?.equals(event.string("response_id")) != true) {
                    event.string("delta")?.let { session.dialogue.addLast(DialogueEvent.Output(it)) }
                }
            "response.done" -> {
                val response = event["response"] as? JsonObject ?: return
                val responseId = response.string("id")
                if (session.activeResponseId == responseId) session.activeResponseId = null
                if (session.interruptedResponseId == responseId) session.interruptedResponseId = null
                session.dialogue.addLast(DialogueEvent.CompletedResponse(response))
            }
            "error" -> {
                reportError((event["error"] as? JsonObject)?.string("message") ?: "OpenAI Realtime returned an error.")
                if (connection === session) disconnect()
                return
            }
        }
        deliverDialogueEvents(session)
    }

    // Input transcription runs separately from audio generation. Preserve conversation order for
    // persistence and tool provenance while allowing audio playback to proceed as soon as it arrives.
    private suspend fun deliverDialogueEvents(session: Connection) {
        while (connection === session) {
            when (val event = session.dialogue.firstOrNull() ?: return) {
                is DialogueEvent.Input -> {
                    val transcript = event.transcript ?: return
                    session.dialogue.removeFirst()
                    if (transcript.isNotBlank()) onEvent(LiveServerEvent.InputTranscript(transcript))
                }
                is DialogueEvent.Output -> {
                    session.dialogue.removeFirst()
                    onEvent(LiveServerEvent.OutputTranscript(event.transcript))
                }
                is DialogueEvent.CompletedResponse -> {
                    session.dialogue.removeFirst()
                    finishResponse(session, event.response)
                }
            }
        }
    }

    private suspend fun finishResponse(session: Connection, response: JsonObject) {
        val status = response.string("status")
        if (status == "failed" || status == "incomplete") {
            val details = response["status_details"] as? JsonObject
            val message = (details?.get("error") as? JsonObject)?.string("message") ?: details?.string("reason")
            reportError(message ?: "OpenAI Realtime response ended with status $status.")
            return
        }
        val calls = if (status == "completed") {
            (response["output"] as? JsonArray).orEmpty().mapNotNull { value ->
                val item = value as? JsonObject ?: return@mapNotNull null
                if (item.string("type") != "function_call") return@mapNotNull null
                val id = item.string("call_id") ?: return@mapNotNull null
                val name = item.string("name") ?: return@mapNotNull null
                val arguments = item.string("arguments").orEmpty()
                val args = if (arguments.isBlank()) JsonObject(emptyMap()) else Json.parseToJsonElement(arguments).jsonObject
                LiveServerEvent.ToolCall(id, name, args)
            }.distinctBy { it.id }
        } else emptyList()
        if (calls.isEmpty()) {
            onEvent(LiveServerEvent.TurnComplete)
            return
        }
        session.pendingToolCalls.addAll(calls.map { it.id })
        for (call in calls) {
            if (connection !== session) return
            onEvent(call)
        }
    }

    private suspend fun reportError(message: String) {
        onEvent(LiveServerEvent.Error(message, IllegalStateException(message)))
    }

    private fun sessionUpdate(voiceName: String, config: SessionConfig): JsonObject = buildJsonObject {
        put("type", JsonPrimitive("session.update"))
        put("session", buildJsonObject {
            put("type", JsonPrimitive("realtime"))
            put("instructions", JsonPrimitive(config.instructions))
            put("output_modalities", buildJsonArray { add(JsonPrimitive("audio")) })
            put("audio", buildJsonObject {
                val pcmFormat = buildJsonObject {
                    put("type", JsonPrimitive("audio/pcm"))
                    put("rate", JsonPrimitive(PCM_SAMPLE_RATE))
                }
                put("input", buildJsonObject {
                    put("format", pcmFormat)
                    put("transcription", buildJsonObject { put("model", JsonPrimitive("gpt-transcribe")) })
                    put("turn_detection", buildJsonObject {
                        put("type", JsonPrimitive("server_vad"))
                        put("create_response", JsonPrimitive(true))
                        put("interrupt_response", JsonPrimitive(true))
                    })
                })
                put("output", buildJsonObject {
                    put("format", pcmFormat)
                    put("voice", JsonPrimitive(voiceName))
                })
            })
            if (config.tools.isNotEmpty()) put("tools", config.tools)
        })
    }

    private fun Connection.addTextItem(role: String, text: String) = send("conversation.item.create") {
        put("item", buildJsonObject {
            put("type", JsonPrimitive("message"))
            put("role", JsonPrimitive(role))
            put("content", buildJsonArray {
                add(buildJsonObject {
                    put("type", JsonPrimitive(if (role == "assistant") "text" else "input_text"))
                    put("text", JsonPrimitive(text))
                })
            })
        })
    }

    private fun Connection.send(type: String, fields: JsonObjectBuilder.() -> Unit = {}) {
        socket?.send(buildJsonObject {
            put("type", JsonPrimitive(type))
            fields()
        }.toString())
    }

    private fun JsonObject.string(key: String): String? = (get(key) as? JsonPrimitive)?.contentOrNull

    companion object {
        const val PCM_SAMPLE_RATE = 24_000
    }
}
