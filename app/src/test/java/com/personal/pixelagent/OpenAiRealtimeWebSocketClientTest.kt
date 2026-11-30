package com.personal.pixelagent

import com.personal.pixelagent.network.LiveServerEvent
import com.personal.pixelagent.network.OpenAiRealtimeWebSocketClient
import com.personal.pixelagent.network.SeedDialogueTurn
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class OpenAiRealtimeWebSocketClientTest {
    @Test
    fun `configures GA Realtime and orders transcripts and tool results`() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val events = LinkedBlockingQueue<LiveServerEvent>()
        val server = MockWebServer()
        val firstSession = MockRealtimeSession()
        val secondSession = MockRealtimeSession()
        server.enqueue(firstSession.response())
        server.enqueue(secondSession.response())
        val client = OpenAiRealtimeWebSocketClient(
            httpClient = OkHttpClient(),
            apiKeyProvider = { "test-key" },
            scope = scope,
            endpoint = server.url("/v1/realtime").toString(),
            onEvent = { events.add(it) }
        )
        try {
            val model = "gpt-realtime-2.1"
            val tool = JsonObject(mapOf("type" to JsonPrimitive("function"), "name" to JsonPrimitive("test_tool")))
            client.connect(model, "marin", "instructions", JsonArray(listOf(tool)),
                listOf(SeedDialogueTurn("assistant", "Private turn")))
            val request = checkNotNull(server.takeRequest(5, TimeUnit.SECONDS))
            assertEquals("/v1/realtime?model=$model", request.path)
            assertEquals("Bearer test-key", request.getHeader("Authorization"))
            val setup = firstSession.takeFrame()
            assertEquals("session.update", setup.string("type"))
            val config = setup.getValue("session").jsonObject
            assertEquals("realtime", config.string("type"))
            assertEquals("audio", config.getValue("output_modalities").jsonArray.single().jsonPrimitive.content)
            assertEquals(tool, config.getValue("tools").jsonArray.first())
            val audio = config.getValue("audio").jsonObject
            val input = audio.getValue("input").jsonObject
            val output = audio.getValue("output").jsonObject
            assertEquals("24000", input.getValue("format").jsonObject.string("rate"))
            assertEquals("gpt-transcribe", input.getValue("transcription").jsonObject.string("model"))
            assertEquals("24000", output.getValue("format").jsonObject.string("rate"))
            assertEquals("marin", output.string("voice"))

            firstSession.send("""{"type":"session.updated"}""")
            val seedItem = firstSession.takeFrame().getValue("item").jsonObject
            assertEquals("assistant", seedItem.string("role"))
            assertEquals("text", seedItem.getValue("content").jsonArray.first().jsonObject.string("type"))
            assertEquals(LiveServerEvent.SetupComplete, events.takeWithTimeout())

            client.sendPcm24kAudioChunk(byteArrayOf(1, 2, 3, 4), 2)
            val audioFrame = firstSession.takeFrame()
            assertEquals("input_audio_buffer.append", audioFrame.string("type"))
            assertEquals("AQI=", audioFrame.string("audio"))

            firstSession.send("""{"type":"input_audio_buffer.committed","item_id":"user_1"}""")
            firstSession.send("""{"type":"response.created","response":{"id":"resp_1"}}""")
            firstSession.send("""{"type":"response.output_audio.delta","item_id":"audio_1","response_id":"resp_1","content_index":0,"delta":"AQI="}""")
            firstSession.send("""{"type":"response.output_audio_transcript.delta","response_id":"resp_1","delta":"Spoken reply"}""")
            firstSession.send("""{"type":"response.done","response":{"id":"resp_1","status":"completed","output":[{"type":"function_call","call_id":"call_1","name":"test_tool","arguments":"{\"reason\":\"test\"}"}]}}""")
            firstSession.send("""{"type":"conversation.item.input_audio_transcription.completed","item_id":"user_1","transcript":"Input first"}""")
            assertEquals(LiveServerEvent.ResponseStarted, events.takeWithTimeout())
            val audioChunk = events.takeWithTimeout() as LiveServerEvent.AudioChunk
            assertEquals("audio_1", audioChunk.itemId)
            assertArrayEquals(byteArrayOf(1, 2), audioChunk.pcm24kBytes)
            assertEquals(LiveServerEvent.InputTranscript("Input first"), events.takeWithTimeout())
            assertEquals(LiveServerEvent.OutputTranscript("Spoken reply"), events.takeWithTimeout())
            val call = events.takeWithTimeout() as LiveServerEvent.ToolCall
            assertEquals("call_1", call.id)
            assertEquals("test_tool", call.name)
            assertEquals("test", call.args.string("reason"))
            client.sendToolResponse(call.id, JsonObject(mapOf("ok" to JsonPrimitive(true))))
            val toolResult = firstSession.takeFrame().getValue("item").jsonObject
            assertEquals("function_call_output", toolResult.string("type"))
            assertEquals("call_1", toolResult.string("call_id"))
            assertEquals("""{"ok":true}""", toolResult.string("output"))
            assertEquals("response.create", firstSession.takeFrame().string("type"))

            firstSession.send("""{"type":"input_audio_buffer.speech_started"}""")
            assertEquals(LiveServerEvent.Interrupted("audio_1", 0), events.takeWithTimeout())
            client.truncateAudio("audio_1", 0, 25)
            val truncate = firstSession.takeFrame()
            assertEquals("conversation.item.truncate", truncate.string("type"))
            assertEquals("audio_1", truncate.string("item_id"))
            assertEquals("25", truncate.string("audio_end_ms"))

            client.reconnectCleanAfterPrivateExit("cedar", "Updated instructions", listOf(SeedDialogueTurn("user", "Public turn")))
            assertEquals("session.update", secondSession.takeFrame().string("type"))
            secondSession.send("""{"type":"session.updated"}""")
            val publicSeed = secondSession.takeFrame().getValue("item").jsonObject
            assertEquals("user", publicSeed.string("role"))
            assertEquals("Public turn", publicSeed.getValue("content").jsonArray.single().jsonObject.string("text"))
            assertEquals(LiveServerEvent.SetupComplete, events.takeWithTimeout())
            assertNotNull(server.takeRequest(5, TimeUnit.SECONDS))
        } finally {
            client.disconnect()
            scope.cancel()
            server.shutdown()
        }
    }

    private class MockRealtimeSession : WebSocketListener() {
        private val sockets = LinkedBlockingQueue<WebSocket>()
        private val frames = LinkedBlockingQueue<String>()
        private val socket by lazy { sockets.takeWithTimeout() }

        fun response(): MockResponse = MockResponse().withWebSocketUpgrade(this)

        override fun onOpen(webSocket: WebSocket, response: Response) {
            sockets.add(webSocket)
        }

        override fun onMessage(webSocket: WebSocket, text: String) {
            frames.add(text)
        }

        override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
            webSocket.close(code, reason)
        }

        fun send(event: String) {
            assertTrue(socket.send(event))
        }

        fun takeFrame(): JsonObject = Json.parseToJsonElement(frames.takeWithTimeout()).jsonObject
    }

    private fun JsonObject.string(key: String) = getValue(key).jsonPrimitive.content

    companion object {
        private fun <T> LinkedBlockingQueue<T>.takeWithTimeout(): T =
            checkNotNull(poll(5, TimeUnit.SECONDS)) { "Timed out waiting for Realtime event" }
    }
}
