package com.personal.pixelagent.network

import android.app.Activity
import android.app.PendingIntent
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import com.personal.pixelagent.ui.DevicesActivity
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import android.provider.Settings
import com.personal.pixelagent.BuildConfig
import com.personal.pixelagent.PixelAgentApp
import com.personal.pixelagent.R
import com.personal.pixelagent.data.settings.SecureSettingsStore
import com.personal.pixelagent.voice.LiveVoiceForegroundService
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import java.io.File
import java.io.IOException
import java.util.UUID

internal data class UpdateStatus(
    val message: String = "Joan " + BuildConfig.VERSION_NAME + " · Checks for signed updates while idle.",
    val button: String = "Check for updates", val running: Boolean = false
)

@Serializable
internal data class InstallTicket(
    val session: Int, val nonce: String, val code: Int, val name: String, val state: String
) {
    fun recoveredState(running: Int, version: String, sessionPresent: Boolean = false): String = when {
        state == "approval" && sessionPresent && running < code -> "needs_approval"
        state != "failed" && sessionPresent -> "waiting"
        running > code || running == code && name == version -> "ready"
        state == "installed" && running < code -> "waiting"
        else -> "failed"
    }

    val inFlight get() = state in setOf("committed", "prompt", "installed")
}

private class PhoneBusy : Exception()

internal class PhoneUpdates(
    private val context: Context, private val settings: SecureSettingsStore, private val client: JoanClient,
    private val scope: CoroutineScope
) {
    val status = MutableStateFlow(UpdateStatus())
    private val serial = Mutex()
    private val installer get() = context.packageManager.packageInstaller
    private val staging get() = File(context.cacheDir, "joan-updates")
    // Never serialize an Android confirmation intent. An interrupted handoff
    // requires checking the existing session before starting a fresh attempt.
    private var confirmation: Intent? = null
    private var monitor: Job? = null

    fun start() {
        if (ticket()?.inFlight == true) client.idle.holdForRecovery()
        scope.launch(Dispatchers.IO) {
            client.status.collectLatest { state ->
                if (state != "Connected") return@collectLatest
                delay(1500)
                while (isActive) {
                    if (serial.tryLock()) {
                        try { checkUpdate(false) } finally { serial.unlock() }
                    }
                    delay(if (status.value.button == "Try when idle") 60_000 else 6 * 60 * 60_000L)
                }
            }
        }
    }

    fun request(activity: Activity) {
        if (status.value.running) return
        if (status.value.button == "Open Android settings" && !context.packageManager.canRequestPackageInstalls()) {
            runCatching {
                activity.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:" + context.packageName)))
            }.onFailure { status.value = UpdateStatus("Android couldn’t open install settings.") }
            return
        }
        scope.launch(Dispatchers.IO) {
            if (!serial.tryLock()) return@launch
            try { checkUpdate(true, activity) } finally { serial.unlock() }
        }
    }

    private fun notifyApproval() {
        runCatching {
            val manager = context.getSystemService(NotificationManager::class.java)
            manager.createNotificationChannel(NotificationChannel("joan_updates", "Joan updates",
                NotificationManager.IMPORTANCE_DEFAULT))
            val open = PendingIntent.getActivity(context, NOTICE, Intent(context, DevicesActivity::class.java),
                PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
            manager.notify(NOTICE, Notification.Builder(context, "joan_updates")
                .setSmallIcon(R.drawable.ic_agent_shield).setContentTitle("Review Joan’s Android update")
                .setContentText("Open Devices to check the update and Android’s confirmation.")
                .setContentIntent(open).setAutoCancel(true).setOnlyAlertOnce(true).build())
        }
    }

    fun resumePendingCheck() {
        if (client.status.value != "Connected") return
        scope.launch(Dispatchers.IO) {
            if (settings.installTicket() == null || !serial.tryLock()) return@launch
            try { checkUpdate(false) } finally { serial.unlock() }
        }
    }

    private fun ticket(): InstallTicket? =
        settings.installTicket()?.let { Json.decodeFromString<InstallTicket>(it) }

    private fun idle(pairing: String) = settings.pairing == pairing && client.status.value == "Connected" &&
        client.phoneIdle() && !LiveVoiceForegroundService.sessionState.value.isActive &&
        settings.pendingNotifications().isEmpty()

    private fun display(text: String) { status.value = UpdateStatus(text, "Working…", true) }

    private suspend fun call(pairing: String, action: String, body: JsonObjectBuilder.() -> Unit = {}): JsonObject {
        val result = client.requestForPairing(pairing, "device_update", buildJsonObject {
            put("action", action)
            body()
        })
        check(settings.pairing == pairing)
        return result
    }

    private suspend fun report(pairing: String, state: String, code: Int, detail: String = ""): Boolean =
        runCatching {
            call(pairing, "report") {
                put("state", state)
                put("version_code", code)
                put("detail", detail.take(200))
            }.string("status") == "ok"
        }.getOrDefault(false)

    private suspend fun checkUpdate(manual: Boolean, activity: Activity? = null) {
        val pairing = settings.pairing ?: return
        var code = BuildConfig.VERSION_CODE
        var paused = false
        var committed = false
        try {
            display("Checking this phone…")
            val previous = ticket()
            if (previous != null) {
                code = previous.code
                val session = if (previous.session >= 0) installer.getSessionInfo(previous.session) else null
                // A process death can happen immediately before commit(). An
                // unsealed, inactive session has no pending install to replay.
                val unsubmitted = session != null && !session.isActive && !session.isSealed && !session.isCommitted
                if (unsubmitted && previous.state == "committed") abandon(previous)
                val recovered = previous.recoveredState(BuildConfig.VERSION_CODE, BuildConfig.VERSION_NAME,
                    session != null && !(unsubmitted && previous.state == "committed"))
                if (recovered == "waiting") {
                    waitForInstaller(previous)
                    return
                }
                if (recovered == "ready") {
                    // Reaching this point requires reauthentication on the pinned
                    // socket and the installed application's actual version.
                    if (!report(pairing, "ready", BuildConfig.VERSION_CODE)) throw IOException()
                    settings.saveInstallTicket(pairing, null)
                    client.idle.resume()
                    clearStaging()
                    status.value = UpdateStatus("Joan " + BuildConfig.VERSION_NAME + " reconnected after the update.")
                    return
                }
                if (previous.state == "preparing") {
                    if (!report(pairing, "failed", code)) throw IOException()
                    settings.saveInstallTicket(pairing, null)
                    status.value = UpdateStatus("Update preparation was interrupted. Your current version is still installed.")
                    return
                }
                val confirm = confirmation
                if (recovered == "needs_approval") {
                    if (!manual || activity == null) {
                        report(pairing, "needs_approval", code)
                        return approvalNeeded()
                    }
                    if (confirm == null) {
                        // The system intent cannot survive process death. Clear
                        // that waiting prompt first, before any explicit retry.
                        if (session?.isActive == true) {
                            status.value = UpdateStatus("Android is still handling this request.", "Review update")
                            return
                        }
                        abandon(previous)
                        if (installer.getSessionInfo(previous.session) != null) {
                            status.value = UpdateStatus("Waiting for Android to close the previous prompt.", "Review update")
                            return
                        }
                        settings.saveInstallTicket(pairing, null)
                        status.value = UpdateStatus("The previous prompt expired.", "Retry update")
                        report(pairing, "failed", code)
                        return
                    }
                    if (!client.idle.pause { idle(pairing) }) throw PhoneBusy()
                    paused = true
                    if (!report(pairing, "updating", code) || !idle(pairing)) throw PhoneBusy()
                    val prompt = previous.copy(state = "prompt")
                    settings.saveInstallTicket(pairing, Json.encodeToString(prompt))
                    try {
                        withContext(Dispatchers.Main) {
                            check(!activity.isFinishing && !activity.isDestroyed && settings.pairing == pairing)
                            activity.startActivity(confirm)
                        }
                    } catch (error: Exception) {
                        settings.saveInstallTicket(pairing, Json.encodeToString(previous))
                        report(pairing, "needs_approval", code)
                        return approvalNeeded()
                    }
                    committed = true
                    waitForInstaller(prompt)
                    return
                }
                // The session has ended without the expected version or an
                // explicit failure arrived. Neither condition authorizes retry.
                client.idle.resume()
                if (!manual || previous.state != "failed") {
                    settings.saveInstallTicket(pairing, Json.encodeToString(previous.copy(state = "failed")))
                    status.value = UpdateStatus("Android did not complete this update.", "Retry update")
                    report(pairing, "failed", code)
                    return
                }
                // This is an explicit retry after a rejected or interrupted install.
                // An outstanding committed session cannot be duplicated.
                abandon(previous)
                settings.saveInstallTicket(pairing, null)
                confirmation = null
            }
            val envelope = call(pairing, "check")
            if (envelope.string("status") == "none") {
                status.value = UpdateStatus("Joan " + BuildConfig.VERSION_NAME + " · No update available.")
                return
            }
            check(envelope.string("status") == "ok")
            val release = AndroidRelease.read(envelope, context.resources.openRawResource(R.raw.joan_release).use { it.readBytes() })
            code = release.version_code
            if (code <= BuildConfig.VERSION_CODE) {
                status.value = UpdateStatus("Joan " + BuildConfig.VERSION_NAME + " is up to date.")
                return
            }
            if (!idle(pairing)) throw PhoneBusy()
            if (!context.packageManager.canRequestPackageInstalls()) {
                status.value = UpdateStatus("Joan " + release.version_name +
                    " is available. Android needs your permission to install updates from Joan.", "Open Android settings")
                report(pairing, "needs_approval", code)
                notifyApproval()
                return
            }
            check(staging.mkdirs() || staging.isDirectory)
            val file = File(staging, release.sha256 + ".apk")
            staging.listFiles()?.filter { it != file && it.isFile }?.forEach { it.delete() }
            if (file.length() > release.size) check(file.delete())
            downloadRelease(release, file, onProgress = { percent ->
                display("Downloading Joan " + release.version_name + " · " + percent + "%")
            }) { offset ->
                if (client.status.value != "Connected" || settings.pairing != pairing ||
                    LiveVoiceForegroundService.sessionState.value.isActive) throw PhoneBusy()
                call(pairing, "chunk") { put("sha256", release.sha256); put("offset", offset) }
            }
            display("Verifying the update…")
            // Keep a verified APK across installer failures. Every retry still verifies
            // the complete file, version and package signer before opening a session.
            try {
                release.verifyPackage(file, context.packageManager)
            } catch (invalid: Exception) {
                file.delete()
                throw invalid
            }
            if (!client.idle.pause { idle(pairing) }) throw PhoneBusy()
            paused = true
            // A loss of power after the hub pauses work must be recoverable
            // even before Android allocates an installer session.
            settings.saveInstallTicket(pairing, Json.encodeToString(
                InstallTicket(-1, UUID.randomUUID().toString(), code, release.version_name, "preparing")))
            if (!report(pairing, "updating", code) || !idle(pairing)) throw PhoneBusy()
            display("Updating Joan…")
            stage(pairing, release, file)
            committed = true
        } catch (_: PhoneBusy) {
            status.value = UpdateStatus("Waiting for this phone to finish its current work.", "Try when idle")
            if (report(pairing, "busy", code) && ticket()?.state == "preparing")
                settings.saveInstallTicket(pairing, null)
        } catch (cancelled: CancellationException) {
            status.value = UpdateStatus("Waiting to reconnect.")
            throw cancelled
        } catch (failure: Exception) {
            val uncertain = ticket()?.takeIf { it.inFlight }
            if (uncertain != null) {
                committed = true
                waitForInstaller(uncertain)
                return
            }
            status.value = UpdateStatus("Update interrupted. Check your connection and the installed version.")
            report(pairing, "failed", code)
        } finally {
            if (paused && !committed) client.idle.resume()
        }
    }

    private fun stage(pairing: String, release: AndroidRelease, file: File) {
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(context.packageName)
            setSize(release.size)
            setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        val token = InstallTicket(id, UUID.randomUUID().toString(), release.version_code, release.version_name, "committed")
        var attempted = false
        try {
            installer.openSession(id).use { session ->
                session.openWrite("base.apk", 0L, release.size).use { out ->
                    file.inputStream().use { it.copyTo(out, 128 * 1024) }
                    session.fsync(out)
                }
                if (!idle(pairing)) throw PhoneBusy()
                val request = Intent(context, PhoneUpdateReceiver::class.java)
                    .setAction(INSTALL).setData(Uri.parse("joan:update/" + token.nonce))
                val receiver = PendingIntent.getBroadcast(context, id, request,
                    PendingIntent.FLAG_MUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                settings.saveInstallTicket(pairing, Json.encodeToString(token))
                check(settings.pairing == pairing)
                attempted = true
                session.commit(receiver.intentSender)
                waitForInstaller(token)
            }
        } finally {
            if (!attempted) abandon(token)
        }
    }

    private fun waitForInstaller(token: InstallTicket) {
        client.idle.holdForRecovery()
        display("Waiting for Android to finish…")
        if (monitor?.isActive == true) return
        monitor = scope.launch(Dispatchers.IO) {
            while (isActive) {
                delay(5_000)
                val done = serial.withLock {
                    val current = ticket()
                    if (current == null || !current.inFlight || current.nonce != token.nonce) return@withLock true
                    // A slow package manager, or someone reading Android’s
                    // confirmation screen, is not a failed installation.
                    if (client.status.value != "Connected") return@withLock false
                    val session = runCatching { installer.getSessionInfo(current.session) }
                        .getOrElse { return@withLock false }
                    if (session != null && (session.isCommitted || session.isSealed || session.isActive))
                        return@withLock false
                    checkUpdate(false)
                    !client.idle.installing
                }
                if (done) break
            }
        }
    }

    private fun approvalNeeded() {
        status.value = UpdateStatus("Android needs your approval to finish installing Joan.", "Review update")
    }

    suspend fun installerResult(intent: Intent) = serial.withLock {
        val pairing = settings.pairing ?: return@withLock
        val token = ticket() ?: return@withLock
        if (intent.action != INSTALL || intent.dataString != "joan:update/" + token.nonce ||
            intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1) != token.session) return@withLock
        monitor?.cancel()
        monitor = null
        when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                client.idle.resume()
                confirmation = intent.getParcelableExtra(Intent.EXTRA_INTENT, Intent::class.java)
                settings.saveInstallTicket(pairing, Json.encodeToString(token.copy(state = "approval")))
                approvalNeeded()
                notifyApproval()
                report(pairing, "needs_approval", token.code)
            }
            PackageInstaller.STATUS_SUCCESS -> {
                val installed = token.copy(state = "installed")
                settings.saveInstallTicket(pairing, Json.encodeToString(installed))
                waitForInstaller(installed)
                // Package replacement restarts the app. Leave the ticket until
                // startup verifies the actual version and reconnects to Joan.
            }
            else -> {
                client.idle.resume()
                confirmation = null
                settings.saveInstallTicket(pairing, Json.encodeToString(token.copy(state = "failed")))
                status.value = UpdateStatus("Android did not complete this update.", "Retry update")
                report(pairing, "failed", token.code)
            }
        }
    }

    private fun abandon(token: InstallTicket) {
        runCatching { installer.abandonSession(token.session) }
    }

    private fun clearStaging() {
        context.getSystemService(NotificationManager::class.java).cancel(NOTICE)
        staging.listFiles()?.filter { it.isFile }?.forEach { it.delete() }
    }

    suspend fun clearPairing() = serial.withLock {
        monitor?.cancel()
        monitor = null
        ticket()?.let { abandon(it) }
        confirmation = null
        client.idle.resume()
        clearStaging()
        status.value = UpdateStatus()
    }

    companion object {
        private const val NOTICE = 8466
        const val INSTALL = "com.personal.pixelagent.UPDATE_RESULT"
    }
}

class PhoneUpdateReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val app = context.applicationContext as PixelAgentApp
        if (intent.action == Intent.ACTION_MY_PACKAGE_REPLACED || intent.action == Intent.ACTION_BOOT_COMPLETED) {
            app.container.joan.ensureConnected()
            return
        }
        if (intent.action != PhoneUpdates.INSTALL) return
        val pending = goAsync()
        app.applicationScope.launch(Dispatchers.IO) {
            try { app.container.updates.installerResult(intent) } finally { pending.finish() }
        }
    }
}
