package com.personal.pixelagent.ui

import android.Manifest
import android.app.KeyguardManager
import android.content.pm.PackageManager
import android.media.AudioManager
import android.os.Bundle
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.personal.pixelagent.PixelAgentApp
import com.personal.pixelagent.network.string
import com.personal.pixelagent.ui.theme.JoanTheme
import com.personal.pixelagent.voice.AudioDuplexController
import com.personal.pixelagent.voice.JoanWakeService
import com.personal.pixelagent.voice.LiveVoiceForegroundService
import com.personal.pixelagent.voice.VoiceSegmenter
import java.util.Base64
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.filterNotNull
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.*

/** Distinct from a real voice conversation. Only the paired practice endpoint receives audio. */
class VoiceTrialActivity : ComponentActivity() {
    private val app get() = application as PixelAgentApp
    private val client get() = app.container.joan
    private val settings get() = app.container.settingsStore
    private var practice: Job? = null
    private var turnsFinished by mutableStateOf(0)
    private var comparison by mutableStateOf("")
    private var heading by mutableStateOf("Five turns · Phone microphone")
    private var prompt by mutableStateOf(
        "This optional comparison on the Jetson has no effect on texting. " +
            "Use imaginary details and wait for “Listening” each time. " +
            "Practice saves no audio, sends no texts and changes no contact permissions.")
    private var running by mutableStateOf(false)
    private val permission = registerForActivityResult(ActivityResultContracts.RequestPermission()) {
        if (!it) prompt = "Microphone permission is needed to practice."
        else prompt = "Microphone ready. Tap Start practice and wait for each prompt."
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setJoanContent {
            SensitiveContent()
            JoanTheme {
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize().systemBarsPadding().verticalScroll(rememberScrollState())
                        .padding(24.dp), verticalArrangement = Arrangement.spacedBy(20.dp)) {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                            Text("Practice my voice", Modifier.weight(1f), style = MaterialTheme.typography.headlineMedium)
                            TextButton(onClick = { finish() }) { Text(if (running) "Cancel" else "Close") }
                        }
                        Text(heading, color = MaterialTheme.colorScheme.primary, style = MaterialTheme.typography.titleMedium)
                        if (running) LinearProgressIndicator(progress = { turnsFinished / 5f }, modifier = Modifier.fillMaxWidth())
                        Text(prompt, Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            style = MaterialTheme.typography.titleLarge)
                        if (!running) Button(onClick = { begin() }) { Text("Start practice") }
                        if (comparison.isNotEmpty()) Text(comparison, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }

    private fun eligible(pairing: String) = lifecycle.currentState == Lifecycle.State.RESUMED &&
        pairing == settings.pairing && settings.state.value.primaryPhone == true && !settings.isPrivateModeActive() &&
        !getSystemService(KeyguardManager::class.java).isDeviceLocked &&
        getSystemService(AudioManager::class.java).mode !in setOf(AudioManager.MODE_IN_CALL, AudioManager.MODE_RINGTONE)

    private fun begin() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            permission.launch(Manifest.permission.RECORD_AUDIO)
            return
        }
        val pairing = settings.pairing ?: return finish()
        if (!eligible(pairing) || JoanWakeService.practicing || LiveVoiceForegroundService.current != null ||
            !client.idle.enter()) {
            prompt = "Finish any calls or updates and unlock the primary phone first."
            return
        }
        running = true
        turnsFinished = 0
        comparison = ""
        JoanWakeService.practicing = true
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        heading = "Preparing microphone…"
        prompt = "Wait for the first prompt."
        practice = lifecycleScope.launch {
            var connected = false
            val monitor = launch {
                while (isActive) {
                    if (!eligible(pairing) || connected && client.status.value != "Connected") {
                        practice?.cancel()
                        break
                    }
                    delay(100)
                }
            }
            // Keep the same input throughout the comparison. Only frames
            // captured while listening to a prompt reach the shared segmenter.
            val samples = Channel<ByteArray>(1, onUndeliveredElement = { it.fill(0) })
            val gate = VoiceSegmenter()
            lateinit var recorder: AudioDuplexController
            recorder = AudioDuplexController(this@VoiceTrialActivity, this,
                onCaptureError = { cancel("Microphone unavailable or changed") }) { pcm, count ->
                val spoken = gate.push(pcm.copyOf(count), false, {}, {
                    samples.close(IllegalStateException("No speech"))
                })
                if (spoken != null) {
                    recorder.isMuted = true
                    if (gate.lastTruncated) samples.close(IllegalStateException("Please use a shorter answer."))
                    if (!samples.trySend(spoken).isSuccess) spoken.fill(0)
                }
            }
            var microphone: String? = null
            var finished = false
            try {
                // Let the wake detector release the recorder before taking over.
                delay(250)
                recorder.isMuted = true
                recorder.start()
                val route = withTimeout(4000) { recorder.microphone.filterNotNull().first() }
                microphone = route
                var answer = ask(pairing, route, "start")
                connected = true
                while (answer.string("phase") == "listening") {
                    val step = answer.getValue("step").jsonPrimitive.int
                    check(step == turnsFinished + 1 && step in 1..5)
                    heading = "$step of 5 · Listening"
                    prompt = answer.string("prompt")
                    recorder.isMuted = false
                    val audio = try {
                        withTimeout(30000) { samples.receive() }
                    } finally {
                        recorder.isMuted = true
                    }
                    heading = "Checking turn $step…"
                    prompt = "Wait for the next prompt."
                    try {
                        answer = ask(pairing, route, "check", step, audio)
                    } finally { audio.fill(0) }
                    comparison = results(answer)
                    turnsFinished = step
                }
                finished = true
                heading = when (answer.string("phase")) {
                    "passed", "complete" -> "Practice complete"
                    else -> "Practice stopped"
                }
                prompt = answer.string("prompt")
            } catch (_: TimeoutCancellationException) {
                heading = "Practice timed out"
                prompt = "Check your connection and try again when ready."
            } catch (e: CancellationException) {
                heading = "Practice canceled"
                prompt = "Return to this screen when you’re ready to start again."
                throw e
            } catch (_: Exception) {
                heading = "Practice stopped"
                prompt = "Check your microphone and your connection to Joan."
            } finally {
                recorder.stop()
                samples.cancel()
                monitor.cancel()
                val previous = microphone
                if (!finished && previous != null) app.applicationScope.launch {
                    runCatching { withTimeout(3000) { ask(pairing, previous, "cancel") } }
                }
                window.clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                client.idle.leave()
                JoanWakeService.practicing = false
                running = false
            }
        }
    }

    private fun results(response: JsonObject): String {
        fun outcome(item: JsonElement): String {
            val check = item.jsonObject
            val result = if (check.getValue("ok").jsonPrimitive.boolean) "pass" else "miss"
            return "$result ${check.getValue("ms").jsonPrimitive.int} ms"
        }
        return response["results"]?.jsonArray?.mapIndexed { index, row ->
            val before = outcome(row.jsonObject.getValue("current"))
            val after = outcome(row.jsonObject.getValue("candidate"))
            "${index + 1}. Original $before · New $after"
        }?.joinToString("\n").orEmpty()
    }

    private suspend fun ask(pairing: String, microphone: String, action: String,
                            step: Int = 0, pcm: ByteArray? = null): JsonObject {
        val payload = withContext(Dispatchers.Default) {
            buildJsonObject {
                put("action", action)
                put("conversation_voice_mic", microphone)
                if (pcm != null) {
                    put("step", step)
                    put("audio", Base64.getEncoder().encodeToString(pcm))
                }
            }
        }
        return withTimeout(18000) { client.requestForPairing(pairing, "voice_trial", payload) }
    }

    override fun onPause() {
        practice?.cancel()
        super.onPause()
    }
}
