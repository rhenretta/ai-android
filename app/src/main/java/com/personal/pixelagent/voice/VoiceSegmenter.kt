package com.personal.pixelagent.voice

import java.io.ByteArrayOutputStream
import kotlin.math.sqrt

/** 100 ms PCM16 chunks. Idle microphone audio never leaves the phone. */
internal class VoiceSegmenter {
    private val prefix = ArrayDeque<ByteArray>()
    private val audio = ByteArrayOutputStream()
    private var loud = 0
    private var quiet = 0
    private var noise = 100.0
    private var idle = 0

    fun reset() {
        prefix.clear()
        audio.reset()
        idle = 0
        loud = 0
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
            onSpeech()
        } else {
            audio.write(samples)
            quiet = if (speech) 0 else quiet + 1
        }
        if (quiet < 7 && audio.size() < 24 * 48_000) return null
        return audio.toByteArray().also { reset() }
    }
}
