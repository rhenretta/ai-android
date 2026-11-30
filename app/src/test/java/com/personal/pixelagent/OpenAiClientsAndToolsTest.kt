package com.personal.pixelagent

import com.personal.pixelagent.agent.TriageContract
import com.personal.pixelagent.agent.TriageVerdict
import com.personal.pixelagent.data.local.TriageTier
import com.personal.pixelagent.data.settings.SecureSettingsStore
import com.personal.pixelagent.network.OpenAiApiException
import com.personal.pixelagent.network.OpenAiResponsesClient
import com.personal.pixelagent.network.OpenAiVoiceCatalog
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test

class OpenAiClientsAndToolsTest {

    private lateinit var server: MockWebServer
    private lateinit var client: OpenAiResponsesClient

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
        client = OpenAiResponsesClient(
            httpClient = OkHttpClient(),
            apiKeyProvider = { "test-api-key" },
            baseUrl = server.url("/")
        )
    }

    @After
    fun tearDown() {
        server.shutdown()
    }

    @Test
    fun `stateless chat replays encrypted reasoning with function calls and outputs`() = runTest {
        server.enqueue(MockResponse().setBody(
            """
            {
              "id": "resp_first",
              "status": "completed",
              "output": [
                {"type": "reasoning", "id": "rs_1", "summary": [], "encrypted_content": "opaque-token"},
                {
                  "type": "function_call",
                  "id": "fc_1",
                  "call_id": "call_1",
                  "name": "search_available_voices",
                  "arguments": "{\"search\":\"warm\"}",
                  "status": "completed"
                }
              ]
            }
            """.trimIndent()
        ))
        server.enqueue(MockResponse().setBody(
            """
            {
              "id": "resp_second",
              "status": "completed",
              "output": [
                {
                  "type": "message",
                  "role": "assistant",
                  "content": [{"type": "output_text", "text": "I found the Marin voice."}]
                }
              ]
            }
            """.trimIndent()
        ))

        val tools = buildJsonArray {
            add(buildJsonObject {
                put("type", JsonPrimitive("function"))
                put("name", JsonPrimitive("search_available_voices"))
            })
        }
        val reply = client.runToolConversationTurn(
            model = SecureSettingsStore.DEFAULT_CHAT_MODEL,
            systemInstruction = "System test instruction",
            priorDialogueSteps = listOf(OpenAiResponsesClient.buildModelTextStep("Hello.")),
            userMessage = "Can you find a warm voice?",
            tools = tools,
            toolHandler = { call ->
                assertEquals("call_1", call.id)
                assertEquals("search_available_voices", call.name)
                assertEquals("warm", call.arguments["search"]!!.jsonPrimitive.content)
                buildJsonObject { put("matched_voice", JsonPrimitive("marin")) }
            }
        )
        assertEquals("I found the Marin voice.", reply)

        val firstRequest = server.takeRequest()
        assertEquals("POST", firstRequest.method)
        assertEquals("/v1/responses", firstRequest.path)
        assertEquals("Bearer test-api-key", firstRequest.getHeader("Authorization"))
        val firstBody = Json.parseToJsonElement(firstRequest.body.readUtf8()).jsonObject
        assertEquals(false, firstBody["store"]!!.jsonPrimitive.boolean)
        assertEquals("gpt-6.1-terra", firstBody["model"]!!.jsonPrimitive.content)
        assertEquals("System test instruction", firstBody["instructions"]!!.jsonPrimitive.content)
        assertEquals("reasoning.encrypted_content", firstBody["include"]!!.jsonArray.single().jsonPrimitive.content)
        assertEquals(false, firstBody["tools"]!!.jsonArray.single().jsonObject["strict"]!!.jsonPrimitive.boolean)
        assertEquals("medium", firstBody["reasoning"]!!.jsonObject["effort"]!!.jsonPrimitive.content)

        val secondBody = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals(false, secondBody["store"]!!.jsonPrimitive.boolean)
        assertFalse(secondBody.containsKey("previous_response_id"))
        val input = secondBody["input"]!!.jsonArray.map { it.jsonObject }
        assertEquals("assistant", input[0]["role"]!!.jsonPrimitive.content)
        assertEquals("user", input[1]["role"]!!.jsonPrimitive.content)
        assertEquals("reasoning", input[2]["type"]!!.jsonPrimitive.content)
        assertEquals("opaque-token", input[2]["encrypted_content"]!!.jsonPrimitive.content)
        assertEquals("function_call", input[3]["type"]!!.jsonPrimitive.content)
        assertEquals("fc_1", input[3]["id"]!!.jsonPrimitive.content)
        assertEquals("function_call_output", input[4]["type"]!!.jsonPrimitive.content)
        assertEquals("call_1", input[4]["call_id"]!!.jsonPrimitive.content)
        assertEquals("{\"matched_voice\":\"marin\"}", input[4]["output"]!!.jsonPrimitive.content)
    }

    @Test
    fun `credential check authenticates against the selected model without exposing API error body`() = runTest {
        server.enqueue(MockResponse().setResponseCode(401).setBody(
            """{"error":{"message":"API key test-api-key is invalid"}}"""
        ))
        try {
            client.validateCredentials("gpt-6-luna")
            fail("Expected OpenAiApiException on HTTP 401")
        } catch (error: OpenAiApiException) {
            assertEquals(401, error.statusCode)
            assertFalse(error.message.orEmpty().contains("test-api-key"))
        }
        val request = server.takeRequest()
        assertEquals("GET", request.method)
        assertEquals("/v1/models/gpt-6-luna", request.path)
        assertEquals("Bearer test-api-key", request.getHeader("Authorization"))
    }

    @Test
    fun `voice catalog validates IDs without a network catalog endpoint`() {
        val catalog = OpenAiVoiceCatalog()
        assertEquals("marin", SecureSettingsStore.DEFAULT_FEMALE_VOICE)
        assertEquals("marin", catalog.validateVoiceExistsOrThrow("MARIN").id)
        try {
            catalog.validateVoiceExistsOrThrow("NonExistentSyntheticVoice99")
            fail("Expected IllegalArgumentException when requesting nonexistent voice")
        } catch (error: IllegalArgumentException) {
            assertTrue(error.message.orEmpty().contains("NonExistentSyntheticVoice99"))
        }
    }

    @Test
    fun `structured triage sends strict schema and selected model reasoning effort`() = runTest {
        val response = """
            {
              "id": "resp_triage",
              "status": "completed",
              "output": [
                {
                  "type": "message",
                  "role": "assistant",
                  "content": [{"type": "output_text", "text": "{\"rationale\":\"Verified sender and topic.\",\"tier\":\"URGENT\",\"urgent_title\":\"Contact A\",\"urgent_body\":\"Checking in\",\"summary_bullet\":null}"}]
                }
              ]
            }
        """.trimIndent()
        repeat(2) { server.enqueue(MockResponse().setBody(response)) }

        assertEquals("gpt-6.1-terra", SecureSettingsStore.DEFAULT_TRIAGE_MODEL)
        assertEquals("low", SecureSettingsStore.DEFAULT_TRIAGE_THINKING_LEVEL)
        val output = client.generateStructuredJson(
            model = SecureSettingsStore.DEFAULT_TRIAGE_MODEL,
            systemInstruction = TriageContract.BASELINE_SYSTEM_INSTRUCTION,
            userPrompt = "Sample prompt",
            jsonSchema = TriageContract.JSON_SCHEMA
        )
        val verdict = Json.decodeFromString(TriageVerdict.serializer(), output)
        assertEquals(TriageTier.URGENT, verdict.tier)
        assertNull(verdict.summaryBullet)

        val body = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals(false, body["store"]!!.jsonPrimitive.boolean)
        assertEquals("gpt-6.1-terra", body["model"]!!.jsonPrimitive.content)
        assertEquals("low", body["reasoning"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
        val format = body["text"]!!.jsonObject["format"]!!.jsonObject
        assertEquals("json_schema", format["type"]!!.jsonPrimitive.content)
        assertEquals(true, format["strict"]!!.jsonPrimitive.boolean)
        assertEquals(TriageContract.JSON_SCHEMA, format["schema"])
        assertFalse(body.containsKey("temperature"))

        client.generateStructuredJson(
            model = "gpt-6-luna",
            systemInstruction = TriageContract.BASELINE_SYSTEM_INSTRUCTION,
            userPrompt = "Sample prompt",
            jsonSchema = TriageContract.JSON_SCHEMA,
            thinkingLevel = "medium"
        )
        val alternateBody = Json.parseToJsonElement(server.takeRequest().body.readUtf8()).jsonObject
        assertEquals("gpt-6-luna", alternateBody["model"]!!.jsonPrimitive.content)
        assertEquals("medium", alternateBody["reasoning"]!!.jsonObject["effort"]!!.jsonPrimitive.content)
    }
}
