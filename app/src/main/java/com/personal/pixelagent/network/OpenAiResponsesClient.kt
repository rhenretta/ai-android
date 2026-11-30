package com.personal.pixelagent.network

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.net.SocketTimeoutException
import java.util.concurrent.TimeUnit

data class OpenAiFunctionCall(
    val id: String,
    val name: String,
    val arguments: JsonObject
)

class OpenAiResponsesClient(
    private val httpClient: OkHttpClient,
    private val apiKeyProvider: () -> String,
    private val baseUrl: HttpUrl = "https://api.openai.com".toHttpUrl()
) {
    private val fastTriageClient = httpClient.newBuilder()
        .connectTimeout(5, TimeUnit.SECONDS)
        .readTimeout(12, TimeUnit.SECONDS)
        .writeTimeout(5, TimeUnit.SECONDS)
        .build()

    suspend fun validateCredentials(model: String) = withContext(Dispatchers.IO) {
        val url = baseUrl.newBuilder().addPathSegments("v1/models").addPathSegment(model).build()
        val request = authorizedRequest(url).get().build()
        httpClient.newCall(request).execute().use { response ->
            if (!response.isSuccessful) {
                throw OpenAiApiException(response.code, url.encodedPath, response.body?.string().orEmpty())
            }
        }
    }

    suspend fun generateStructuredJson(
        model: String,
        systemInstruction: String,
        userPrompt: String,
        jsonSchema: JsonObject,
        thinkingLevel: String = "low"
    ): String {
        val format = buildJsonObject {
            put("type", JsonPrimitive("json_schema"))
            put("name", JsonPrimitive("notification_triage"))
            put("strict", JsonPrimitive(true))
            put("schema", jsonSchema)
        }
        val response = createResponse(
            model = model,
            instructions = systemInstruction,
            input = listOf(buildUserTextStep(userPrompt)),
            reasoningEffort = thinkingLevel,
            textFormat = format,
            client = fastTriageClient
        )
        if (response.refusal.isNotBlank()) {
            throw responseError("OpenAI declined to return a notification triage verdict.")
        }
        if (response.text.isBlank()) {
            throw responseError("OpenAI returned an empty notification triage verdict.")
        }
        return response.text
    }

    suspend fun runToolConversationTurn(
        model: String,
        systemInstruction: String,
        priorDialogueSteps: List<JsonObject>,
        userMessage: String,
        tools: JsonArray,
        toolHandler: suspend (OpenAiFunctionCall) -> JsonObject,
        maxToolRounds: Int = 5
    ): String {
        val history = priorDialogueSteps.toMutableList()
        history.add(buildUserTextStep(userMessage))
        // Keep existing optional tool parameters optional in the Responses API.
        val responseTools = JsonArray(tools.map { tool ->
            JsonObject(tool.jsonObject + ("strict" to JsonPrimitive(false)))
        })

        for (round in 0..maxToolRounds) {
            val response = createResponse(
                model = model,
                instructions = systemInstruction,
                input = history,
                reasoningEffort = "medium",
                tools = responseTools
            )
            if (response.calls.isEmpty()) {
                return response.text.ifBlank { response.refusal }
            }
            check(round < maxToolRounds) {
                "Exceeded maximum tool call rounds ($maxToolRounds) without a final response."
            }

            // Replay output items, including encrypted reasoning, with the corresponding tool results.
            history.addAll(response.output)
            for (call in response.calls) {
                val result = toolHandler(call)
                history.add(buildJsonObject {
                    put("type", JsonPrimitive("function_call_output"))
                    put("call_id", JsonPrimitive(call.id))
                    put("output", JsonPrimitive(result.toString()))
                })
            }
        }
        error("The maximum number of tool call rounds must be non-negative.")
    }

    private suspend fun createResponse(
        model: String,
        instructions: String,
        input: List<JsonObject>,
        reasoningEffort: String,
        textFormat: JsonObject? = null,
        tools: JsonArray = JsonArray(emptyList()),
        client: OkHttpClient = httpClient
    ): ResponseTurn = withContext(Dispatchers.IO) {
        val url = baseUrl.newBuilder().addPathSegments(RESPONSES_PATH).build()
        val body = buildJsonObject {
            put("model", JsonPrimitive(model))
            put("store", JsonPrimitive(false))
            put("instructions", JsonPrimitive(instructions))
            put("input", JsonArray(input))
            put("reasoning", buildJsonObject { put("effort", JsonPrimitive(reasoningEffort)) })
            if (textFormat != null) {
                put("text", buildJsonObject { put("format", textFormat) })
            }
            if (tools.isNotEmpty()) {
                put("tools", tools)
                put("include", JsonArray(listOf(JsonPrimitive("reasoning.encrypted_content"))))
            }
        }
        val request = authorizedRequest(url)
            .post(body.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        fun readResponse(): String = client.newCall(request).execute().use { response ->
            val raw = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw OpenAiApiException(response.code, url.encodedPath, raw)
            }
            raw
        }

        val raw = try {
            readResponse()
        } catch (_: SocketTimeoutException) {
            // Retry once after evicting stale pooled connections on mobile network changes.
            client.connectionPool.evictAll()
            readResponse()
        }
        parseResponse(raw)
    }

    private fun authorizedRequest(url: HttpUrl): Request.Builder = Request.Builder()
        .url(url)
        .header("Authorization", "Bearer ${apiKeyProvider()}")

    private fun parseResponse(raw: String): ResponseTurn {
        val root = Json.parseToJsonElement(raw).jsonObject
        val status = root.string("status")
        if (status != "completed") {
            throw responseError("OpenAI response did not complete (status: ${status ?: "missing"}).")
        }

        val output = (root["output"] as? JsonArray)
            ?.map { it.jsonObject }.orEmpty()
        val text = StringBuilder()
        val refusal = StringBuilder()
        val calls = mutableListOf<OpenAiFunctionCall>()
        for (item in output) {
            when (item.string("type")) {
                "message" -> {
                    val content = item["content"] as? JsonArray ?: continue
                    for (part in content.map { it.jsonObject }) {
                        when (part.string("type")) {
                            "output_text" -> part.string("text")?.let(text::append)
                            "refusal" -> part.string("refusal")?.let(refusal::append)
                        }
                    }
                }
                "function_call" -> {
                    val id = item.string("call_id")
                    val name = item.string("name")
                    val arguments = item.string("arguments")
                    if (id.isNullOrBlank() || name.isNullOrBlank() || arguments == null) {
                        throw responseError("OpenAI returned an incomplete function call.")
                    }
                    calls.add(OpenAiFunctionCall(id, name, Json.parseToJsonElement(arguments).jsonObject))
                }
            }
        }
        return ResponseTurn(output, text.toString(), refusal.toString(), calls)
    }

    private fun JsonObject.string(key: String): String? = (this[key] as? JsonPrimitive)?.contentOrNull

    private fun responseError(message: String) = OpenAiApiException(200, "/$RESPONSES_PATH", "", message)

    private data class ResponseTurn(
        val output: List<JsonObject>,
        val text: String,
        val refusal: String,
        val calls: List<OpenAiFunctionCall>
    )

    companion object {
        private const val RESPONSES_PATH = "v1/responses"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        fun buildUserTextStep(text: String): JsonObject = buildTextMessage("user", text)

        fun buildModelTextStep(text: String): JsonObject = buildTextMessage("assistant", text)

        private fun buildTextMessage(role: String, text: String): JsonObject = buildJsonObject {
            put("role", JsonPrimitive(role))
            put("content", JsonPrimitive(text))
        }
    }
}
