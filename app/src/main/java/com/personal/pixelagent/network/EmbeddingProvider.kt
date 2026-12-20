package com.personal.pixelagent.network

fun interface EmbeddingProvider {
    suspend fun embedText(text: String): FloatArray

    suspend fun embedTexts(texts: List<String>): List<FloatArray> = texts.map { embedText(it) }
}
