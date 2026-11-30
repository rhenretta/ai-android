package com.personal.pixelagent.network

import com.personal.pixelagent.data.memory.EmbeddingMath
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import okhttp3.HttpUrl
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody

fun interface EmbeddingProvider {
    suspend fun embedText(text: String): FloatArray

    suspend fun embedTexts(texts: List<String>): List<FloatArray> = texts.map { embedText(it) }
}

class OpenAiEmbeddingClient(
    private val httpClient: OkHttpClient,
    private val apiKeyProvider: () -> String,
    private val baseUrl: HttpUrl = "https://api.openai.com".toHttpUrl()
) : EmbeddingProvider {

    private val json = Json { ignoreUnknownKeys = true }

    @Serializable
    private data class EmbedRequest(
        val model: String,
        val input: List<String>,
        val dimensions: Int,
        @SerialName("encoding_format") val encodingFormat: String
    )

    @Serializable
    private data class EmbeddingValues(val index: Int, val embedding: List<Float>)

    @Serializable
    private data class EmbedResponse(val data: List<EmbeddingValues>)

    override suspend fun embedText(text: String): FloatArray = embedTexts(listOf(text)).single()

    override suspend fun embedTexts(texts: List<String>): List<FloatArray> = withContext(Dispatchers.IO) {
        if (texts.isEmpty()) return@withContext emptyList()
        val apiKey = apiKeyProvider()
        val url = baseUrl.newBuilder().addPathSegments("v1/embeddings").build()
        val payload = EmbedRequest(
            model = EMBEDDING_MODEL,
            input = texts,
            dimensions = EmbeddingMath.TARGET_DIMENSIONS,
            encodingFormat = "float"
        )

        val requestBody = json.encodeToString(EmbedRequest.serializer(), payload)
            .toRequestBody(JSON_MEDIA_TYPE)

        val request = Request.Builder()
            .url(url)
            .header("Authorization", "Bearer $apiKey")
            .post(requestBody)
            .build()

        httpClient.newCall(request).execute().use { response ->
            val rawBody = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                throw OpenAiApiException(response.code, url.encodedPath, rawBody)
            }
            val embeddings = json.decodeFromString(EmbedResponse.serializer(), rawBody).data.sortedBy { it.index }
            if (embeddings.map { it.index } != texts.indices.toList() ||
                embeddings.any { it.embedding.size != EmbeddingMath.TARGET_DIMENSIONS }
            ) {
                throw OpenAiApiException(
                    response.code,
                    url.encodedPath,
                    rawBody,
                    "OpenAI returned an incomplete embedding response."
                )
            }
            embeddings.map { EmbeddingMath.normalizeL2(it.embedding.toFloatArray()) }
        }
    }

    companion object {
        const val EMBEDDING_MODEL = "text-embedding-3-small"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
