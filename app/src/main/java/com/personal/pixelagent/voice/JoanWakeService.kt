package com.personal.pixelagent.voice

import android.Manifest
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.media.*
import android.os.IBinder
import android.os.PowerManager
import androidx.core.app.NotificationCompat
import com.personal.pixelagent.R
import com.personal.pixelagent.ui.MainActivity
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first

/** Explicitly started in the foreground. A wake reuses this microphone service
 * so a locked phone never needs to launch an activity or second service. */
class JoanWakeService : Service() {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private var runner: Job? = null
    private var session: VoiceSession? = null
    private var lock: PowerManager.WakeLock? = null
    private val audio by lazy { getSystemService(AudioManager::class.java) }
    private val notifications by lazy { getSystemService(NotificationManager::class.java) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == STOP) {
            stopSelf()
            return START_NOT_STICKY
        }
        if (runner != null) return START_NOT_STICKY
        try {
            notifications.createNotificationChannel(
                NotificationChannel(CHANNEL, "Hey Joan", NotificationManager.IMPORTANCE_LOW)
            )
            check(notifications.areNotificationsEnabled() &&
                notifications.getNotificationChannel(CHANNEL).importance != NotificationManager.IMPORTANCE_NONE)
            check(checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED)
            startForeground(ID, notification(false))
            lock = getSystemService(PowerManager::class.java)
                .newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "Joan:Wake").apply { acquire() }
            failure.value = null
            active.value = true
            runner = scope.launch(Dispatchers.Default) {
                try {
                    JoanWakeDetector(this@JoanWakeService).use { detector ->
                        while (isActive) {
                            LiveVoiceForegroundService.sessionState.first { !it.isActive }
                            if (practicing || audio.mode != AudioManager.MODE_NORMAL) {
                                delay(1000)
                                continue
                            }
                            detector.reset()
                            if (listen(detector)) withContext(Dispatchers.Main) { converse() }
                            delay(750)
                        }
                    }
                } catch (cancel: CancellationException) {
                    throw cancel
                } catch (_: LinkageError) {
                    failure.value = "Wake recognition is unavailable on this phone."
                    stopSelf()
                } catch (_: Exception) {
                    failure.value = "Wake stopped. Check the microphone, then enable it again."
                    stopSelf()
                }
            }
        } catch (_: Exception) {
            failure.value = "Allow microphone access and notifications to use Hey Joan."
            stopSelf()
        }
        return START_NOT_STICKY
    }

    private suspend fun converse() {
        if (practicing || LiveVoiceForegroundService.sessionState.value.isActive || audio.mode != AudioManager.MODE_NORMAL) return
        val done = CompletableDeferred<Unit>()
        notifications.notify(ID, notification(true))
        try {
            session = VoiceSession(this, true) { done.complete(Unit) }
            session!!.start()
            done.await()
        } finally {
            session?.stop()
            session = null
            if (active.value) notifications.notify(ID, notification(false))
        }
    }

    @android.annotation.SuppressLint("MissingPermission")
    private suspend fun listen(detector: JoanWakeDetector): Boolean {
        val frame = ShortArray(JoanWakeDetector.FRAME)
        val min = AudioRecord.getMinBufferSize(16000, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        check(min > 0)
        val recorder = AudioRecord(MediaRecorder.AudioSource.VOICE_RECOGNITION, 16000,
            AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, maxOf(min, frame.size * 8))
        try {
            recorder.startRecording()
            check(recorder.recordingState == AudioRecord.RECORDSTATE_RECORDING)
            var offset = 0
            while (currentCoroutineContext().isActive && !practicing && !LiveVoiceForegroundService.sessionState.value.isActive &&
                audio.mode == AudioManager.MODE_NORMAL) {
                val count = recorder.read(frame, offset, frame.size - offset, AudioRecord.READ_BLOCKING)
                check(count > 0)
                offset += count
                if (offset == frame.size) {
                    if (detector.accept(frame)) return true
                    offset = 0
                }
            }
            return false
        } finally {
            frame.fill(0)
            detector.reset()
            recorder.release()
        }
    }

    internal fun answerWindow(waiting: Boolean) {
        if (active.value) notifications.notify(ID, notification(true, waiting))
    }

    private fun notification(talking: Boolean, waiting: Boolean = false): Notification {
        val flags = PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        val stop = PendingIntent.getService(this, 0, Intent(this, JoanWakeService::class.java).setAction(STOP), flags)
        val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java), flags)
        return NotificationCompat.Builder(this, CHANNEL)
            .setSmallIcon(R.drawable.ic_mic).setContentIntent(open).setOngoing(true).setOnlyAlertOnce(true)
            .setContentTitle(if (talking) "Talking to Joan" else "Listening for “Hey Joan”")
            .setContentText(when {
                waiting -> "Listening for your answer for up to 15 seconds"
                talking -> "Voice is active"
                else -> "Wake detection runs on this phone"
            })
            .addAction(R.drawable.ic_stop, "Stop", stop).build()
    }

    override fun onDestroy() {
        active.value = false
        scope.cancel()
        lock?.let { if (it.isHeld) it.release() }
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }

    companion object {
        @Volatile internal var practicing = false
        private const val CHANNEL = "joan_wake"
        private const val ID = 8464
        private const val STOP = "com.personal.pixelagent.WAKE_STOP"
        private val active = MutableStateFlow(false)
        private val failure = MutableStateFlow<String?>(null)
        val enabled = active.asStateFlow()
        val error = failure.asStateFlow()

        fun setEnabled(context: Context, enabled: Boolean) {
            val intent = Intent(context, JoanWakeService::class.java)
            failure.value = null
            try {
                if (enabled) context.startForegroundService(intent) else context.stopService(intent)
            } catch (_: Exception) {
                failure.value = "Open Joan and grant microphone permission to start wake mode."
            }
        }
    }
}
