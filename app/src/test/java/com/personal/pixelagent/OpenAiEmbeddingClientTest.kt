package com.personal.pixelagent

import com.personal.pixelagent.data.memory.EmbeddingMath
import com.personal.pixelagent.network.OpenAiEmbeddingClient
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Test

class OpenAiEmbeddingClientTest {
    @Test
    fun `requests OpenAI dimensions and restores the batch input order`() = runTest {
        val dimensions = EmbeddingMath.TARGET_DIMENSIONS
        val first = List(dimensions) { if (it == 0) 4 else 0 }.joinToString(",")
        val second = List(dimensions) { if (it == 1) 2 else 0 }.joinToString(",")
        val httpClient = OkHttpClient.Builder().addInterceptor { chain ->
            val request = chain.request()
            assertEquals("https://api.openai.com/v1/embeddings", request.url.toString())
            assertEquals("POST", request.method)
            assertEquals("Bearer fake-openai-key", request.header("Authorization"))
            val requestBody = Buffer().also { checkNotNull(request.body).writeTo(it) }
            val body = Json.parseToJsonElement(requestBody.readUtf8()).jsonObject
            assertEquals("text-embedding-3-small", body.getValue("model").jsonPrimitive.content)
            assertEquals(dimensions, body.getValue("dimensions").jsonPrimitive.int)
            assertEquals("float", body.getValue("encoding_format").jsonPrimitive.content)
            assertEquals(
                listOf("first memory", "second memory"),
                body.getValue("input").jsonArray.map { it.jsonPrimitive.content }
            )

            val response = """{"data":[{"index":1,"embedding":[$second]},{"index":0,"embedding":[$first]}]}"""
            Response.Builder()
                .request(request)
                .protocol(Protocol.HTTP_1_1)
                .code(200)
                .message("OK")
                .body(response.toResponseBody())
                .build()
        }.build()
        val client = OpenAiEmbeddingClient(httpClient, { "fake-openai-key" })

        val result = client.embedTexts(listOf("first memory", "second memory"))

        assertEquals(1f, result[0][0], 1e-6f)
        assertEquals(1f, result[1][1], 1e-6f)
    }
}
