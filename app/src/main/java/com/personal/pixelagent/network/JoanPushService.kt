package com.personal.pixelagent.network

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import androidx.work.CoroutineWorker
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.OutOfQuotaPolicy
import androidx.work.WorkManager
import androidx.work.WorkerParameters
import androidx.work.workDataOf
import com.google.firebase.messaging.FirebaseMessaging
import com.google.firebase.messaging.FirebaseMessagingService
import com.google.firebase.messaging.RemoteMessage
import com.personal.pixelagent.PixelAgentApp
import com.personal.pixelagent.R
import com.personal.pixelagent.data.settings.SecureSettingsStore
import kotlinx.coroutines.tasks.await
import kotlinx.serialization.json.put

private const val WAKE_CHANNEL = "joan_connection"
private const val WAKE_NOTICE = 9352
private val OPAQUE = Regex("[a-f0-9]{32}")

/** Token retrieval only runs for an authenticated primary. Never retain an extra
 * copy of the token in preferences, work requests, notifications or logs. */
internal class WakeRegistration(
    private val token: String, private val smsPermission: Boolean,
    private val smsReady: Boolean, private val contactsPermission: Boolean
) {
    fun frameFor(id: String, binding: String, nonce: String?) = frame("wake_register", id) {
        put("token", token)
        put("binding", binding)
        put("sms_permission", smsPermission)
        put("sms_ready", smsReady)
        put("contacts_permission", contactsPermission)
        if (nonce != null) put("wake_nonce", nonce)
    }
}

internal suspend fun wakeRegistration(context: Context): WakeRegistration =
    wakeRegistration(context, FirebaseMessaging.getInstance().token.await())

internal fun wakeRegistration(context: Context, token: String): WakeRegistration {
    val sms = smsLine(context)
    return WakeRegistration(token, sms.reason != "sms_permission", sms.available,
        context.checkSelfPermission(Manifest.permission.READ_CONTACTS) == PackageManager.PERMISSION_GRANTED)
}

/** Pushes never contain a destination, credentials or an action to carry out. */
internal class WakeSignal private constructor(val nonce: String, val binding: String, val expires: Long) {
    fun current(settings: SecureSettingsStore, now: Long = System.currentTimeMillis() / 1000): Boolean =
        expires in (now + 1)..(now + 60) && settings.wakeEnabled(binding)

    fun request() = OneTimeWorkRequestBuilder<ReconnectWorker>()
        .setExpedited(OutOfQuotaPolicy.RUN_AS_NON_EXPEDITED_WORK_REQUEST)
        .setInputData(workDataOf("binding" to binding, "nonce" to nonce, "expires" to expires.toString()))
        .build()

    companion object {
        fun parse(data: Map<String, String>): WakeSignal? {
            if (data.size != 4 || data["op"] != "wake") return null
            val nonce = data["nonce"]?.takeIf(OPAQUE::matches) ?: return null
            val binding = data["binding"]?.takeIf(OPAQUE::matches) ?: return null
            val expires = data["expires"]?.toLongOrNull() ?: return null
            return WakeSignal(nonce, binding, expires)
        }

        fun claim(data: Map<String, String>, settings: SecureSettingsStore,
                  now: Long = System.currentTimeMillis() / 1000): WakeSignal? {
            val signal = parse(data) ?: return null
            return signal.takeIf { it.current(settings, now) &&
                settings.claimWake(it.binding, it.nonce, it.expires, now) }
        }
    }
}

internal fun showWakeNotice(context: Context) {
    val manager = context.getSystemService(NotificationManager::class.java)
    if (!manager.areNotificationsEnabled()) return
    manager.createNotificationChannel(NotificationChannel(WAKE_CHANNEL, "Joan connection",
        NotificationManager.IMPORTANCE_LOW))
    manager.notify(WAKE_NOTICE, Notification.Builder(context, WAKE_CHANNEL)
        .setSmallIcon(R.drawable.ic_agent_shield)
        .setContentTitle("Connecting to Joan")
        .setContentText("Joan is reaching this phone for a request at home.")
        .setVisibility(Notification.VISIBILITY_PUBLIC)
        .setCategory(Notification.CATEGORY_STATUS)
        .setOnlyAlertOnce(true)
        .setTimeoutAfter(30_000L)
        .build())
}

class JoanPushService : FirebaseMessagingService() {
    override fun onNewToken(token: String) {
        // Read the current token from Firebase to handle concurrent rotation.
        (application as? PixelAgentApp)?.container?.joan?.refreshWakeRegistration()
    }

    override fun onMessageReceived(message: RemoteMessage) {
        val container = (application as? PixelAgentApp)?.container ?: return
        if (message.notification != null) return
        val signal = runCatching { WakeSignal.claim(message.data, container.settingsStore) }.getOrNull() ?: return
        runCatching { showWakeNotice(this) }
        // Start the existing reconnect path immediately. The expedited worker
        // keeps it alive after this short FCM callback returns.
        container.joan.ensureConnected()
        WorkManager.getInstance(this).enqueueUniqueWork("joan-wake-" + signal.binding,
            ExistingWorkPolicy.KEEP, signal.request())
    }
}

class ReconnectWorker(context: Context, params: WorkerParameters) : CoroutineWorker(context, params) {
    override suspend fun doWork(): Result {
        val signal = WakeSignal.parse(mapOf("op" to "wake",
            "binding" to inputData.getString("binding").orEmpty(),
            "nonce" to inputData.getString("nonce").orEmpty(),
            "expires" to inputData.getString("expires").orEmpty())) ?: return Result.failure()
        val app = applicationContext as? PixelAgentApp ?: return Result.failure()
        if (runAttemptCount == 0 && signal.current(app.container.settingsStore)) {
            app.container.joan.reconnectForWake(signal)
        }
        // No retry. A later request will receive its own wake signal.
        return Result.success()
    }
}
