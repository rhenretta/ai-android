package com.personal.pixelagent.data.memory

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.sqrt

object EmbeddingMath {

    const val TARGET_DIMENSIONS = 768
    private const val OPENAI_EMBEDDING_FORMAT: Byte = 1

    fun normalizeL2(vector: FloatArray): FloatArray {
        var sumSq = 0.0
        for (v in vector) {
            sumSq += (v * v).toDouble()
        }
        val norm = sqrt(sumSq).toFloat()
        if (norm <= 1e-12f) return vector.copyOf()
        return FloatArray(vector.size) { i -> vector[i] / norm }
    }

    fun toBytes(vector: FloatArray): ByteArray {
        val buffer = ByteBuffer.allocate(1 + vector.size * Float.SIZE_BYTES).order(ByteOrder.LITTLE_ENDIAN)
        buffer.put(OPENAI_EMBEDDING_FORMAT)
        for (v in vector) {
            buffer.putFloat(v)
        }
        return buffer.array()
    }

    // Legacy vectors have no format byte and cannot be compared to OpenAI vectors.
    fun hasCurrentFormat(bytes: ByteArray?): Boolean =
        bytes != null && bytes.size > 1 && bytes.size % Float.SIZE_BYTES == 1 &&
            bytes[0] == OPENAI_EMBEDDING_FORMAT

    fun fromBytes(bytes: ByteArray): FloatArray {
        require(hasCurrentFormat(bytes)) { "Unsupported stored embedding format." }
        val count = (bytes.size - 1) / Float.SIZE_BYTES
        val buffer = ByteBuffer.wrap(bytes, 1, bytes.size - 1).order(ByteOrder.LITTLE_ENDIAN)
        return FloatArray(count) { buffer.float }
    }

    fun cosineSimilarityNormalized(a: FloatArray, b: FloatArray): Float {
        if (a.size != b.size || a.isEmpty()) return 0f
        var dot = 0f
        for (i in a.indices) {
            dot += a[i] * b[i]
        }
        return dot
    }
}
