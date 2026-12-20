package com.personal.pixelagent.voice

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.content.res.AssetManager
import org.json.JSONObject
import org.vosk.LibVosk
import org.vosk.LogLevel
import org.vosk.Model
import org.vosk.Recognizer
import java.io.File
import java.io.Closeable
import java.nio.FloatBuffer

// openWakeWord's streaming input is unscaled PCM16 at 16 kHz, with 30 ms of overlap.
internal class JoanWakeDetector(context: Context) : Closeable {
    private val environment = OrtEnvironment.getEnvironment()
    private val sessions = mutableListOf<OrtSession>()
    private val pcm = FloatArray(1760)
    private val spectrogram = FloatArray(76 * 32)
    private val embeddings = FloatArray(16 * 96)
    private val gate = WakeGate()
    private val phrase = WakePhraseBuffer()
    private val model: Model

    init {
        val assets = context.assets
        try {
            OrtSession.SessionOptions().use { options ->
                options.setIntraOpNumThreads(1)
                options.setInterOpNumThreads(1)
                for (model in listOf("melspectrogram", "embedding_model", "hey_joan")) {
                    val bytes = assets.open("wake/$model.onnx").use { it.readBytes() }
                    sessions.add(environment.createSession(bytes, options))
                }
            }
            LibVosk.setLogLevel(LogLevel.WARNINGS)
            model = Model(extractModel(context).absolutePath)
        } catch (failure: Throwable) {
            sessions.forEach { it.close() }
            throw failure
        }
    }

    private fun infer(model: Int, input: FloatArray, vararg dimensions: Long): FloatArray {
        val session = sessions[model]
        OnnxTensor.createTensor(environment, FloatBuffer.wrap(input), dimensions).use { tensor ->
            session.run(mapOf(session.inputNames.first() to tensor)).use { output ->
                val buffer = (output[0] as OnnxTensor).floatBuffer
                return FloatArray(buffer.remaining()).also { buffer.get(it) }
            }
        }
    }

    fun accept(frame: ShortArray): Boolean {
        require(frame.size == FRAME)
        phrase.append(frame)
        pcm.copyInto(pcm, 0, FRAME)
        for (i in frame.indices) pcm[480 + i] = frame[i].toFloat()
        val features = infer(0, pcm, 1, 1760)
        check(features.size == 8 * 32)
        spectrogram.copyInto(spectrogram, 0, features.size)
        for (i in features.indices) spectrogram[spectrogram.size - features.size + i] = features[i] / 10f + 2f
        val embedding = infer(1, spectrogram, 1, 76, 32, 1)
        check(embedding.size == 96)
        embeddings.copyInto(embeddings, 0, 96)
        embedding.copyInto(embeddings, embeddings.size - 96)
        if (!gate.accept(infer(2, embeddings, 1, 16, 96).single())) return false

        // Only candidates incur speech recognition. No wake audio enters a voice session.
        val candidate = phrase.withTrailingSilence()
        return try {
            Recognizer(model, 16000f, WakeGate.GRAMMAR).use { recognizer ->
                recognizer.acceptWaveForm(candidate, candidate.size)
                gate.confirm(JSONObject(recognizer.finalResult).optString("text"))
            }
        } finally {
            candidate.fill(0)
            reset()
        }
    }

    fun reset() {
        pcm.fill(0f)
        spectrogram.fill(0f)
        embeddings.fill(0f)
        gate.reset()
        phrase.reset()
    }

    override fun close() {
        reset()
        model.close()
        sessions.forEach { it.close() }
        sessions.clear()
    }

    companion object {
        const val FRAME = 1280
        private const val MODEL = "vosk-model-small-en-us-0.15"

        // Vosk opens its files by path. The marker comes last so interrupted copies
        // are retried on the next explicit start of the wake service.
        @Synchronized
        private fun extractModel(context: Context): File {
            val target = File(context.noBackupFilesDir, MODEL)
            val ready = File(target, ".ready")
            if (!ready.isFile) {
                copyAsset(context.assets, "wake/$MODEL", target)
                check(ready.createNewFile())
            }
            return target
        }

        private fun copyAsset(assets: AssetManager, path: String, target: File) {
            val names = assets.list(path).orEmpty()
            if (names.isEmpty()) {
                assets.open(path).use { input -> target.outputStream().use { input.copyTo(it) } }
            } else {
                check(target.isDirectory || target.mkdirs())
                names.forEach { name -> copyAsset(assets, "$path/$name", File(target, name)) }
            }
        }
    }
}

internal class WakePhraseBuffer {
    private val samples = ShortArray(2 * 16_000)
    private var offset = 0

    fun append(frame: ShortArray) {
        require(frame.size <= samples.size)
        val count = minOf(frame.size, samples.size - offset)
        frame.copyInto(samples, offset, 0, count)
        if (count < frame.size) frame.copyInto(samples, 0, count)
        offset = (offset + frame.size) % samples.size
    }

    fun withTrailingSilence(): ShortArray {
        val result = ShortArray(samples.size + 4_800) // 300 ms at 16 kHz
        samples.copyInto(result, 0, offset)
        samples.copyInto(result, samples.size - offset, 0, offset)
        return result
    }

    fun reset() {
        samples.fill(0)
        offset = 0
    }
}

// Allow a modest detector score, then require the exact phrase from a
// competing grammar. Similar names must not start streaming phone audio.
internal class WakeGate {
    private var warmup = 25
    private var hits = 0
    fun accept(score: Float): Boolean {
        if (warmup > 0) {
            warmup--
            return false
        }
        hits = if (score >= 0.25f) hits + 1 else 0
        return hits == 2
    }
    fun confirm(text: String): Boolean = hits == 2 && text.trim() == "hey joan"

    companion object {
        const val GRAMMAR = """["hey joan","hey john","hey joe","hey jane","hey joy","hey june","hey jones","[unk]"]"""
    }

    fun reset() {
        hits = 0
        warmup = 25
    }
}
