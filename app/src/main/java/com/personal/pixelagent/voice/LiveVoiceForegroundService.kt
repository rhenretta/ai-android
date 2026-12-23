package com.personal.pixelagent.voice

import android.app.KeyguardManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.IBinder
import android.os.VibrationEffect
import android.os.VibratorManager
import androidx.core.content.ContextCompat
import com.personal.pixelagent.PixelAgentApp
import com.personal.pixelagent.gatekeeper.NotificationChannelsManager
import com.personal.pixelagent.network.string
import com.personal.pixelagent.widget.AgentVoiceWidgetProvider
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.util.UUID
import java.util.Base64
import kotlinx.serialization.json.*

enum class VoiceSessionPhase {
    IDLE,
    CONNECTING,
    LISTENING,
    THINKING,
    SPEAKING,
    MUTED,
    ERROR
}

data class LiveVoiceSessionState(
    val phase: VoiceSessionPhase = VoiceSessionPhase.IDLE,
    val activeVoiceName: String = "Joan",
    val isPrivateMode: Boolean = false,
    val rollingTranscript: String = "",
    val latestActionReceipt: String? = null,
    val rmsLevel: Float = 0.08f,
    val isMuted: Boolean = false,
    val errorMessage: String? = null,
    val awaitingTextAnswer: Boolean = false,
    val lockedSession: Boolean = false,
    val privateTranscript: Boolean = false
) {
    val requiresSecureScreen: Boolean
        get() = isPrivateMode || lockedSession || awaitingTextAnswer || latestActionReceipt != null ||
            (privateTranscript && rollingTranscript.isNotEmpty())
    val isActive: Boolean
        get() = phase != VoiceSessionPhase.IDLE && phase != VoiceSessionPhase.ERROR
}

/** The owner already holds a microphone foreground service, including during locked wake. */
class VoiceSession(
    private val owner: Service,
    private val wake: Boolean,
    private val onDone: () -> Unit
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val app = owner.applicationContext as PixelAgentApp
    private val keyguard = owner.getSystemService(KeyguardManager::class.java)
    private val segmenter = VoiceSegmenter()
    private var turn: Job? = null
    private var answerTimeout: Job? = null
    private var privateMode = false
    private var locked = false
    private var generation = 0
    private val state get() = LiveVoiceForegroundService.live
    val isActive get() = LiveVoiceForegroundService.current === this
    private val audio = AudioDuplexController(owner, scope, onCaptureError = {
        scope.launch { finish("The microphone is unavailable.") }
    }) { pcm, size ->
        val chunk = pcm.copyOf(size)
        scope.launch {
            if (!isActive || audioMuted()) return@launch
            if (!locked && keyguard.isDeviceLocked) {
                stop()
                return@launch
            }
            segmenter.push(chunk, state.value.phase == VoiceSessionPhase.SPEAKING, ::interrupt) {
                if (wake && turn?.isActive != true) stop()
            }?.let { send(it, segmenter.lastTruncated) }
        }
    }

    private fun audioMuted() = state.value.isMuted

    fun start() {
        if (LiveVoiceForegroundService.current != null || JoanWakeService.practicing) {
            onDone()
            return
        }
        LiveVoiceForegroundService.current = this
        privateMode = app.container.settingsStore.isPrivateModeActive()
        locked = keyguard.isDeviceLocked
        if (locked && (!wake || privateMode)) return finish("Unlock the phone to talk to Joan.")
        if (!app.container.settingsStore.isPaired) return finish("Pair with Joan first.")
        state.value = LiveVoiceSessionState(phase = VoiceSessionPhase.CONNECTING, isPrivateMode = privateMode,
            lockedSession = locked)
        app.container.joan.ensureConnected()
        scope.launch {
            try {
                if (withTimeoutOrNull(8_000L) { app.container.joan.status.first { it == "Connected" } } == null) {
                    return@launch finish("Joan is unavailable. Check your internet connection and the Jetson.")
                }
                // Release the wake recorder before initializing the call recorder.
                delay(150)
                if (!locked && !privateMode) {
                    app.container.joan.textSessions.startVoice()
                }
                audio.start()
                if (wake) runCatching {
                    owner.getSystemService(VibratorManager::class.java).defaultVibrator
                        .vibrate(VibrationEffect.createOneShot(45L, VibrationEffect.DEFAULT_AMPLITUDE))
                }
                state.update { it.copy(phase = VoiceSessionPhase.LISTENING) }
                AgentVoiceWidgetProvider.requestRefresh(owner)
                launch { audio.rmsLevel.collect { level -> state.update { it.copy(rmsLevel = level) } } }
                launch {
                    app.container.joan.status.first { it != "Connected" }
                    finish("Joan disconnected. The microphone stopped.")
                }
                launch {
                    app.container.settingsStore.state.first { it.privateModeActive != privateMode }
                    stop()
                }
                val manager = owner.getSystemService(android.media.AudioManager::class.java)
                while (isActive) {
                    if (manager.mode == android.media.AudioManager.MODE_IN_CALL ||
                        manager.mode == android.media.AudioManager.MODE_RINGTONE) return@launch stop()
                    if (!locked && keyguard.isDeviceLocked) return@launch stop()
                    delay(100)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                finish("Joan couldn’t start the microphone.")
            }
        }
    }

    private fun interrupt() {
        generation++
        answerTimeout?.cancel()
        (owner as? JoanWakeService)?.answerWindow(false)
        turn?.cancel()
        audio.flushPlaybackImmediately()
        state.update { it.copy(phase = VoiceSessionPhase.LISTENING, rollingTranscript = "", awaitingTextAnswer = false) }
    }

    private fun send(pcm: ByteArray, truncated: Boolean) {
        val epoch = generation
        val id = UUID.randomUUID().toString()
        state.update { it.copy(phase = VoiceSessionPhase.THINKING) }
        turn = scope.launch {
            try {
                val payload = withContext(Dispatchers.Default) {
                    buildJsonObject {
                        put("audio", Base64.getEncoder().encodeToString(pcm))
                        put("private", privateMode)
                        put("wake", wake)
                        if (!locked && !privateMode) {
                            put("truncated", truncated)
                            put("conversation_voice_mic", checkNotNull(audio.microphone.value))
                        }
                    }
                }
                val result = app.container.joan.request(if (locked) "locked_voice" else "voice", payload, id) { event ->
                    val chunk = if (event.string("op") == "audio")
                        Base64.getDecoder().decode(event.string("audio")) else null
                    scope.launch {
                        if (epoch != generation || !this@VoiceSession.isActive) return@launch
                        if (!locked && keyguard.isDeviceLocked) return@launch stop()
                        if (chunk != null) {
                            audio.enqueueSpeakerPcm24k(id, chunk)
                            state.update { it.copy(phase = VoiceSessionPhase.SPEAKING) }
                        } else if (!locked && event.string("op") == "transcript") {
                            // Protect the words until the server knows if this is private.
                            state.update { it.copy(rollingTranscript = event.string("text"), privateTranscript = true) }
                        }
                    }
                }
                if (!locked) state.update {
                    it.copy(rollingTranscript = result.string("text"),
                        privateTranscript = result["temporary"] == JsonPrimitive(true))
                }
                delay(100)
                withTimeout(120_000) { while (audio.isPlaying()) delay(50) }
                val followup = !privateMode && !locked && !truncated && !keyguard.isDeviceLocked &&
                    result["text_followup"] == JsonPrimitive(true)
                if (wake && !followup) return@launch stop()
                if (wake) {
                    segmenter.reset()
                    (owner as? JoanWakeService)?.answerWindow(true)
                    answerTimeout = scope.launch {
                        delay(15_000)
                        if (epoch == generation) stop()
                    }
                }
                state.update {
                    it.copy(phase = if (it.isMuted) VoiceSessionPhase.MUTED else VoiceSessionPhase.LISTENING,
                        awaitingTextAnswer = followup,
                        rollingTranscript = if (result["temporary"] == JsonPrimitive(true)) "" else it.rollingTranscript)
                }
            } catch (e: CancellationException) {
                if (e is TimeoutCancellationException) finish("Voice playback timed out.")
                throw e
            } catch (_: Exception) {
                if (epoch == generation) finish("Voice answer unconfirmed. Check Chat before repeating an action.")
            } finally {
                pcm.fill(0)
            }
        }
    }

    fun toggleMute() {
        if (!isActive) return
        if (!locked && keyguard.isDeviceLocked) return stop()
        audio.isMuted = !audio.isMuted
        segmenter.reset()
        if (audio.isMuted) {
            if (!locked && !privateMode) app.container.joan.textSessions.stopVoice()
            interrupt()
        } else if (!locked && !privateMode) {
            app.container.joan.textSessions.startVoice()
        }
        state.update { it.copy(isMuted = audio.isMuted, awaitingTextAnswer = false,
            phase = if (audio.isMuted) VoiceSessionPhase.MUTED else VoiceSessionPhase.LISTENING) }
    }

    fun stop() = finish(null)

    private fun finish(error: String?) {
        if (!isActive) return
        LiveVoiceForegroundService.current = null
        generation++
        if (!locked && !privateMode) app.container.joan.textSessions.stopVoice()
        scope.cancel()
        segmenter.reset()
        audio.stop()
        state.value = if (error == null) LiveVoiceSessionState() else
            LiveVoiceSessionState(phase = VoiceSessionPhase.ERROR, errorMessage = error)
        AgentVoiceWidgetProvider.requestRefresh(owner)
        onDone()
    }
}

class LiveVoiceForegroundService : Service() {
    private var session: VoiceSession? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (session != null) return START_NOT_STICKY
        val container = (applicationContext as PixelAgentApp).container
        try {
            startForeground(NotificationChannelsManager.VOICE_FGS_NOTIFICATION_ID,
                container.channelsManager.buildVoiceForegroundNotification(
                    "Microphone active", "Joan", container.settingsStore.isPrivateModeActive()
                ), ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            session = VoiceSession(this, intent?.getBooleanExtra("wake", false) == true) {
                stopForeground(STOP_FOREGROUND_REMOVE)
                stopSelf()
            }
            session?.start()
        } catch (_: Exception) {
            live.value = LiveVoiceSessionState(VoiceSessionPhase.ERROR, errorMessage = "Microphone unavailable.")
            stopSelf()
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        session?.stop()
        super.onDestroy()
    }

    companion object {
        internal var current: VoiceSession? = null
        internal val live = MutableStateFlow(LiveVoiceSessionState())
        val sessionState = live.asStateFlow()

        fun start(context: Context, wake: Boolean = false) {
            if (current == null) ContextCompat.startForegroundService(context,
                Intent(context, LiveVoiceForegroundService::class.java).putExtra("wake", wake))
        }

        fun stop(context: Context) {
            current?.stop() ?: context.stopService(Intent(context, LiveVoiceForegroundService::class.java))
        }

        @Suppress("UNUSED_PARAMETER")
        fun toggleMute(context: Context) { current?.toggleMute() }

        fun exitPrivateMode(context: Context) {
            val app = context.applicationContext as? PixelAgentApp ?: return
            app.applicationScope.launch {
                app.container.toolExecutor.exitPrivateModeAndPurge()
            }
        }
    }
}
