package com.personal.pixelagent.voice

import java.io.ByteArrayOutputStream
import kotlin.math.sqrt

/** 100 ms PCM16 chunks. Idle microphone audio never leaves the phone. */
internal class VoiceSegmenter {
    private val prefix = ArrayDeque<ByteArray>()
    private val audio = ByteArrayOutputStream()
    private var loud = 0
    private var spoken = 0
    private var quiet = 0
    private var noise = 100.0
    private var idle = 0
    private var discardingTail = false
    var lastTruncated = false
        private set

    fun reset() {
        prefix.clear()
        audio.reset()
        idle = 0
        loud = 0
        spoken = 0
        quiet = 0
    }

    fun push(samples: ByteArray, playing: Boolean, onSpeech: () -> Unit, onIdle: () -> Unit): ByteArray? {
        var sum = 0.0
        for (index in 1 until samples.size step 2) {
            val sample = (samples[index].toInt() shl 8) or (samples[index - 1].toInt() and 255)
            sum += sample.toDouble() * sample
        }
        val rms = sqrt(sum / (samples.size / 2).coerceAtLeast(1))
        val speech = rms > maxOf(if (playing) 1350.0 else 350.0, noise * 3.0)
        // A clipped request can continue with words that sound like another
        // command. Wait for a real pause before accepting a new utterance.
        if (discardingTail) {
            quiet = if (speech) 0 else quiet + 1
            if (quiet >= SHORT_END) {
                discardingTail = false
                quiet = 0
            }
            return null
        }
        if (audio.size() == 0) {
            if (prefix.size >= 5) prefix.removeFirst()
            prefix.add(samples)
            if (!speech && !playing) noise = 0.9 * noise + 0.1 * rms
            loud = if (speech) loud + 1 else 0
            if (loud < if (playing) 3 else 2) {
                if (playing) idle = 0 else if (++idle >= 150) onIdle()
                return null
            }
            prefix.forEach { audio.write(it) }
            prefix.clear()
            spoken = loud
            onSpeech()
        } else {
            audio.write(samples)
            if (speech) spoken++
            quiet = if (speech) 0 else quiet + 1
        }

        // Use identical timing in practice and conversation. A short “yes”
        // can finish quickly. Give longer dictation room for a natural pause.
        val endpoint = if (spoken >= 6) DICTATION_END else SHORT_END
        if (quiet < endpoint && audio.size() < 24 * 48_000) return null
        lastTruncated = quiet < endpoint
        discardingTail = lastTruncated
        // Keep interior pauses exactly as spoken. Don't add the extra end wait
        // to the audio sent to the verifier or the speech recognizer.
        val clip = audio.toByteArray()
        val extra = (quiet - SHORT_END).coerceAtLeast(0) * samples.size
        reset()
        return if (extra == 0) clip else clip.copyOf(clip.size - extra)
    }

    private companion object {
        const val SHORT_END = 7
        const val DICTATION_END = 16
    }
}
