package com.personal.pixelagent.voice

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Full-duplex audio pipeline for Joan's Android voice and practice sessions.
 * - 24 kHz mono 16-bit PCM capture with hardware AcousticEchoCanceler & NoiseSuppressor
 * - 24 kHz mono 16-bit PCM streaming playback routed to speakerphone (or connected headset/earbuds)
 * - Instant playback buffer flush on user barge-in interruption
 */
class AudioDuplexController(
    context: Context,
    private val scope: CoroutineScope,
    private val onCaptureError: () -> Unit = {},
    private val onMicPcm24kChunk: (ByteArray, Int) -> Unit
) {
    private val audioManager: AudioManager = context.getSystemService(AudioManager::class.java)

    private var audioRecord: AudioRecord? = null
    private var audioTrack: AudioTrack? = null
    private var echoCanceler: AcousticEchoCanceler? = null
    private var noiseSuppressor: NoiseSuppressor? = null

    private var recordJob: Job? = null
    private var playbackJob: Job? = null
    private data class PlaybackChunk(val bytes: ByteArray, val generation: Int)

    private var playbackChannel = Channel<PlaybackChunk>(capacity = Channel.UNLIMITED)
    private val playbackLock = Any()
    private var playbackGeneration = 0
    private var receivedFrames = 0L
    private var playbackItemId: String? = null
    private var playbackItemStartFrame = 0L

    @Volatile
    var isMuted: Boolean = false

    private val _rmsLevel = MutableStateFlow(0.08f)
    val rmsLevel: StateFlow<Float> = _rmsLevel.asStateFlow()
    private val _microphone = MutableStateFlow<String?>(null)
    internal val microphone = _microphone.asStateFlow()

    @SuppressLint("MissingPermission")
    fun start() {
        stop()

        audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
        routeToHandsFreeSpeakerIfNoHeadset()

        val minInBuf = AudioRecord.getMinBufferSize(
            INPUT_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(3200)

        val record = AudioRecord(
            MediaRecorder.AudioSource.VOICE_COMMUNICATION,
            INPUT_SAMPLE_RATE,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
            minInBuf * 2
        )
        if (record.state != AudioRecord.STATE_INITIALIZED) {
            record.release()
            throw IllegalStateException("Microphone AudioRecord failed to initialize. Verify RECORD_AUDIO permission.")
        }
        audioRecord = record

        if (AcousticEchoCanceler.isAvailable()) {
            echoCanceler = AcousticEchoCanceler.create(record.audioSessionId)?.apply { enabled = true }
        }
        if (NoiseSuppressor.isAvailable()) {
            noiseSuppressor = NoiseSuppressor.create(record.audioSessionId)?.apply { enabled = true }
        }

        val minOutBuf = AudioTrack.getMinBufferSize(
            OUTPUT_SAMPLE_RATE,
            AudioFormat.CHANNEL_OUT_MONO,
            AudioFormat.ENCODING_PCM_16BIT
        ).coerceAtLeast(4800)

        val track = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build()
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(OUTPUT_SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build()
            )
            .setBufferSizeInBytes(minOutBuf * 2)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()

        audioTrack = track
        track.play()
        record.startRecording()

        playbackChannel = Channel(capacity = Channel.UNLIMITED)

        recordJob = scope.launch(Dispatchers.IO) {
            val buffer = ByteArray(INPUT_SAMPLE_RATE * 2 / 10) // 100ms of 16-bit mono PCM
            var inputId: Int? = null
            var waiting = 0
            while (isActive) {
                val read = runCatching {
                    record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING)
                }.getOrDefault(-1)
                if (read != buffer.size) {
                    if (isActive) onCaptureError()
                    break
                }
                // The selected speaker can differ from the active microphone.
                // Pin the actual input once it starts, including during mute.
                val device = runCatching { record.routedDevice }.getOrNull()
                if (device == null && inputId == null && ++waiting < 30) continue
                if (device == null || (inputId != null && inputId != device.id)) {
                    if (isActive) onCaptureError()
                    break
                }
                if (inputId == null) {
                    inputId = device.id
                    _microphone.value = microphoneRoute(device.type, device.id)
                }
                if (!isMuted) {
                    _rmsLevel.value = computeNormalizedRms(buffer, read)
                    onMicPcm24kChunk(buffer, read)
                } else {
                    _rmsLevel.value = 0.05f
                }
            }
            buffer.fill(0)
        }

        playbackJob = scope.launch(Dispatchers.IO) {
            for (chunk in playbackChannel) {
                if (!isActive) break
                val currentTrack = audioTrack ?: continue
                _rmsLevel.value = computeNormalizedRms(chunk.bytes, chunk.bytes.size)
                var offset = 0
                while (isActive && offset < chunk.bytes.size) {
                    val written = synchronized(playbackLock) {
                        if (chunk.generation != playbackGeneration) {
                            -1
                        } else {
                            try {
                                currentTrack.write(
                                    chunk.bytes, offset, chunk.bytes.size - offset, AudioTrack.WRITE_NON_BLOCKING
                                )
                            } catch (_: IllegalStateException) {
                                -1
                            }
                        }
                    }
                    if (written < 0) break
                    if (written == 0) delay(5)
                    offset += written
                }
            }
        }
    }

    fun enqueueSpeakerPcm24k(itemId: String, pcmBytes: ByteArray) {
        synchronized(playbackLock) {
            if (playbackChannel.trySend(PlaybackChunk(pcmBytes, playbackGeneration)).isSuccess) {
                if (playbackItemId != itemId) {
                    playbackItemId = itemId
                    playbackItemStartFrame = receivedFrames
                }
                receivedFrames += pcmBytes.size / 2
            }
        }
    }

    fun isPlaying(): Boolean = synchronized(playbackLock) {
        val track = audioTrack ?: return@synchronized false
        (track.playbackHeadPosition.toLong() and 0xFFFF_FFFFL) < receivedFrames
    }

    fun flushPlaybackImmediately(interruptedItemId: String? = null): Int? {
        return synchronized(playbackLock) {
            playbackGeneration++
            while (playbackChannel.tryReceive().isSuccess) Unit
            val track = audioTrack ?: return@synchronized null
            val playedHead = track.playbackHeadPosition.toLong() and 0xFFFF_FFFFL
            val playedMilliseconds = if (
                interruptedItemId != null && playbackItemId == interruptedItemId && playedHead < receivedFrames
            ) {
                ((playedHead - playbackItemStartFrame).coerceAtLeast(0) * 1000 / OUTPUT_SAMPLE_RATE).toInt()
            } else {
                null
            }
            try {
                track.pause()
                track.flush()
                track.play()
            } catch (_: IllegalStateException) {
                // Track already stopped.
            }
            receivedFrames = 0
            playbackItemId = null
            playedMilliseconds
        }
    }

    fun stop() {
        recordJob?.cancel()
        recordJob = null
        playbackJob?.cancel()
        playbackJob = null
        playbackChannel.close()

        echoCanceler?.release()
        echoCanceler = null
        noiseSuppressor?.release()
        noiseSuppressor = null

        audioRecord?.let { rec ->
            runCatching {
                if (rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) rec.stop()
                rec.release()
            }
        }
        audioRecord = null
        _microphone.value = null

        synchronized(playbackLock) {
            playbackGeneration++
            audioTrack?.let { trk ->
                runCatching {
                    trk.pause()
                    trk.flush()
                    trk.stop()
                    trk.release()
                }
            }
            audioTrack = null
            receivedFrames = 0
            playbackItemId = null
        }

        runCatching {
            audioManager.clearCommunicationDevice()
            audioManager.mode = AudioManager.MODE_NORMAL
        }
        _rmsLevel.value = 0.05f
    }

    private fun routeToHandsFreeSpeakerIfNoHeadset() {
        val devices = audioManager.availableCommunicationDevices
        val externalHeadset = devices.firstOrNull { dev ->
            dev.type == AudioDeviceInfo.TYPE_BLUETOOTH_SCO ||
                dev.type == AudioDeviceInfo.TYPE_BLE_HEADSET ||
                dev.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                dev.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                dev.type == AudioDeviceInfo.TYPE_USB_HEADSET
        }
        if (externalHeadset != null) {
            audioManager.setCommunicationDevice(externalHeadset)
        } else {
            devices.firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }?.let { speaker ->
                audioManager.setCommunicationDevice(speaker)
            }
        }
    }

    private fun computeNormalizedRms(pcm16Le: ByteArray, length: Int): Float {
        val sampleCount = length / 2
        if (sampleCount == 0) return 0.08f
        var sumSq = 0.0
        var i = 0
        while (i + 1 < length) {
            val lo = pcm16Le[i].toInt() and 0xFF
            val hi = pcm16Le[i + 1].toInt()
            val sample = (hi shl 8) or lo
            sumSq += (sample * sample).toDouble()
            i += 2
        }
        val rms = sqrt(sumSq / sampleCount) / 8000.0
        return min(1.0f, rms.toFloat().coerceAtLeast(0.08f))
    }

    companion object {
        const val INPUT_SAMPLE_RATE = 24_000
        const val OUTPUT_SAMPLE_RATE = 24_000

        // The Android audio port ID is local and temporary. Do not transmit a
        // headset address, product name, hardware serial or other identifier.
        internal fun microphoneRoute(type: Int, id: Int) =
            if (type == AudioDeviceInfo.TYPE_BUILTIN_MIC) "builtin" else "external-$type-$id"
    }
}
