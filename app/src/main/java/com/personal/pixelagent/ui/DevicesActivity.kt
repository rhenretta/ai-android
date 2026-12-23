package com.personal.pixelagent.ui

import android.graphics.Bitmap
import android.graphics.Color
import android.hardware.biometrics.BiometricManager.Authenticators
import android.hardware.biometrics.BiometricPrompt
import android.os.Bundle
import android.os.CancellationSignal
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.google.zxing.BarcodeFormat
import com.google.zxing.qrcode.QRCodeWriter
import com.personal.pixelagent.PixelAgentApp
import com.personal.pixelagent.network.*
import com.personal.pixelagent.ui.theme.JoanTheme
import kotlinx.coroutines.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import java.text.DateFormat
import java.util.Date

/** Credentials and requests are never accepted from intents or saved instance state. */
class DevicesActivity : ComponentActivity() {
    private val container get() = (application as PixelAgentApp).container
    private val settings get() = container.settingsStore
    private lateinit var registry: DeviceRegistry
    private lateinit var owner: String
    private var directory by mutableStateOf<DeviceDirectory?>(null)
    private var invitation by mutableStateOf<MobileIdentity?>(null)
    private var joining by mutableStateOf("")
    private var digits by mutableStateOf("")
    private var expires = 0L
    private var issued = 0L
    private var applied = 0L
    private var message by mutableStateOf("Checking devices…")
    private var busy by mutableStateOf(emptySet<String>())
    private var removals by mutableStateOf(emptySet<String>())
    private var prompt by mutableStateOf<DeviceChange?>(null)
    private var challenge by mutableStateOf<CancellationSignal?>(null)
    private var refreshing by mutableStateOf(false)

    private fun clearInvitation() {
        invitation = null
        digits = ""
        joining = ""
        if (prompt?.target == null) prompt = null
    }

    private fun applyList(sequence: Long, result: DeviceDirectory) {
        if (sequence < applied || owner != settings.pairing || result.devices.isEmpty()) return
        applied = sequence
        directory = result.copy(invite = null)
        if (!result.administrator) {
            clearInvitation()
            prompt = null
        }
        for (device in result.devices) {
            if (device.removed && device.device in removals) markRemoval(device.device, false)
        }
    }

    private fun markRemoval(target: String, pending: Boolean) {
        removals = if (pending) removals + target else removals - target
        settings.changePendingRemoval(owner, target, pending)
    }

    private suspend fun refresh(show: Boolean) {
        if (refreshing || owner != settings.pairing) return
        refreshing = true
        val sequence = ++issued
        if (show) message = "Checking devices…"
        try {
            val result = registry.list()
            applyList(sequence, result)
            if (message == "Checking devices…" || message.startsWith("Showing last")) message = ""
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            message = if (directory == null) "Joan couldn’t load devices. Check your connection."
                else "Showing last known status. Refresh when Joan reconnects."
        } finally {
            refreshing = false
        }
    }

    private suspend fun poll() {
        val invite = invitation ?: return
        if (SystemClock.elapsedRealtime() >= expires) {
            clearInvitation()
            message = "Invitation expired. Choose Add device for a fresh one."
            return
        }
        if ("invitation" in busy) return
        val sequence = ++issued
        try {
            val result = registry.poll(invite.code)
            if (invite !== invitation) return
            applyList(sequence, result)
            if (invite !== invitation || !result.administrator) return
            if (joining != result.joining) {
                joining = result.joining
                digits = ""
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: JoanRejected) {
            if (invite === invitation && "invitation" !in busy) {
                clearInvitation()
                message = e.message.orEmpty()
            }
        } catch (_: Exception) {
            joining = ""
            digits = ""
            message = "Waiting for Joan to reconnect…"
        }
    }

    private fun relevant(change: DeviceChange): Boolean {
        val current = directory ?: return false
        if (!current.administrator || owner != settings.pairing) return false
        val target = change.target
        if (target != null) return current.devices.any {
            it.device == target.device && it.kind == target.kind && it.name == target.name &&
                it.primary == target.primary && it.admin == target.admin && it.manageable
        }
        return if (change.action == "invite") invitation == null
            else change.code == invitation?.code && SystemClock.elapsedRealtime() < expires &&
                (change.action == "cancel" || joining.isNotBlank() && digits == change.digits)
    }

    private fun authenticate(change: DeviceChange) {
        prompt = null
        if (challenge != null || change.key in busy || !relevant(change)) return
        message = "Waiting for owner confirmation…"
        val signal = CancellationSignal().also { challenge = it }
        val prompt = BiometricPrompt.Builder(this).setTitle(change.label())
            .setSubtitle((change.target?.name ?: joining).ifBlank { "Joan · Devices" })
            .setAllowedAuthenticators(Authenticators.BIOMETRIC_STRONG or Authenticators.DEVICE_CREDENTIAL)
            .setConfirmationRequired(true).build()
        prompt.authenticate(signal, mainExecutor, object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                if (signal !== challenge) return
                challenge = null
                message = errString.toString()
            }

            override fun onAuthenticationSucceeded(result: BiometricPrompt.AuthenticationResult) {
                if (challenge !== signal || isFinishing || isDestroyed) return
                challenge = null
                if (!relevant(change)) {
                    message = "The device or invitation changed. Review it again."
                    return
                }
                submit(change)
            }
        })
    }

    private fun submit(change: DeviceChange) {
        val sequence = ++issued
        val start = SystemClock.elapsedRealtime()
        val target = change.target?.device
        busy += change.key
        message = "Checking with Joan…"
        lifecycleScope.launch {
            try {
                if (change.action == "remove") markRemoval(checkNotNull(target), true)
                val result = registry.authorized(change)
                applyList(sequence, result)
                message = when (change.action) {
                    "invite" -> {
                        if (directory?.administrator == true) invitation = checkNotNull(result.invite)
                        expires = start + 300_000
                        "Invitation ready. It expires in five minutes."
                    }
                    "confirm" -> { clearInvitation(); "Pairing confirmed. Choose this device’s roles separately." }
                    "cancel" -> { clearInvitation(); "Invitation cancelled." }
                    "primary" -> "Primary phone changed. Review readout settings and relink website conversations."
                    "admin" -> "Administrator access updated."
                    else -> {
                        if (result.devices.any { it.device == target && it.removed })
                            "Access revoked. Check cleanup status below."
                        else "Removal pending. Refresh to check whether access was revoked."
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: JoanRejected) {
                if (change.action == "remove") markRemoval(checkNotNull(target), false)
                message = e.message.orEmpty()
            } catch (_: Exception) {
                message = if (change.action == "remove")
                    "Removal pending. Access may still be active. Refresh to check before retrying."
                else "Joan hasn’t confirmed this change. Refresh before trying again."
            } finally {
                busy -= change.key
            }
            refresh(false)
        }
    }

    private fun rename(nickname: String?) {
        val id = registry.localId
        if (id in busy || owner != settings.pairing) return
        busy += id
        message = "Updating this phone’s name…"
        val sequence = ++issued
        lifecycleScope.launch {
            try {
                val name = withContext(Dispatchers.IO) { androidPhoneName(applicationContext) }
                val result = registry.rename(name, nickname)
                applyList(sequence, result)
                message = if (nickname == null) "Using the Android name." else "Phone renamed in Joan."
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                message = "Name change unconfirmed. Refresh to check it."
            } finally {
                busy -= id
            }
            refresh(false)
        }
    }

    override fun onDestroy() {
        challenge?.cancel()
        challenge = null
        super.onDestroy()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        owner = settings.pairing ?: return finish()
        registry = DeviceRegistry(settings, container.joan)
        removals = settings.pendingRemovals()
        lifecycleScope.launch {
            settings.state.collect { if (settings.pairing != owner) finish() }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                launch { while (isActive) { refresh(false); delay(15_000) } }
                launch { while (isActive) { poll(); delay(2_000) } }
            }
        }
        setJoanContent {
            JoanTheme {
                val snapshot by settings.state.collectAsStateWithLifecycle()
                SensitiveContent(snapshot.privateModeActive || invitation != null || prompt != null || challenge != null)
                Surface(Modifier.fillMaxSize()) {
                    Column(Modifier.fillMaxSize().systemBarsPadding().imePadding().verticalScroll(rememberScrollState())
                        .padding(20.dp), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                        Row(Modifier.fillMaxWidth()) {
                            Text("Devices", Modifier.weight(1f), style = MaterialTheme.typography.headlineLarge)
                            TextButton(onClick = { finish() }) { Text("Close") }
                        }
                        val data = directory
                        if (message.isNotBlank()) Text(message,
                            Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                            color = MaterialTheme.colorScheme.primary)
                        if (data?.administrator == false) Text("This phone can see its own status. An administrator can grant access. Set up the first administrator privately on the Jetson.")
                        Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            OutlinedButton(enabled = !refreshing, onClick = { lifecycleScope.launch { refresh(true) } }) {
                                Text(if (refreshing) "Checking…" else "Refresh")
                            }
                            if (data?.administrator == true && invitation == null) AddDevice()
                        }
                        invitation?.let { InvitePanel(it) }
                        data?.devices?.forEach { device ->
                            key(device.device) { DevicePanel(device, data.administrator) }
                        }
                        UpdatePanel()
                    }
                }
                prompt?.let { change ->
                    AlertDialog(
                        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
                        onDismissRequest = { prompt = null },
                        title = { Text(change.label() + "?") },
                        text = { Text(change.description(joining)) },
                        confirmButton = { TextButton(onClick = { authenticate(change) }) { Text("Continue") } },
                        dismissButton = { TextButton(onClick = { prompt = null }) { Text("Cancel") } }
                    )
                }
            }
        }
    }

    @Composable
    private fun AddDevice() {
        var expanded by remember { mutableStateOf(false) }
        Box {
            Button(onClick = { expanded = true }, enabled = "invitation" !in busy) { Text("Add device") }
            DropdownMenu(expanded, onDismissRequest = { expanded = false }) {
                for ((key, label) in listOf("phone" to "Android phone", "mac" to "Mac")) {
                    DropdownMenuItem(text = { Text(label) }, onClick = {
                        expanded = false
                        prompt = DeviceChange("invite", kind = key)
                    })
                }
            }
        }
    }

    @Composable
    private fun InvitePanel(invite: MobileIdentity) {
        val payload = remember(invite) { Json.encodeToString(invite) }
        val bitmap by produceState<Bitmap?>(null, payload) {
            value = withContext(Dispatchers.Default) { runCatching { qrCode(payload) }.getOrNull() }
        }
        val enabled = "invitation" !in busy
        var expanded by remember(invite) { mutableStateOf(false) }
        Text("Scan with the joining device", style = MaterialTheme.typography.titleLarge)
        bitmap?.let { Image(it.asImageBitmap(), "One-time Joan invitation", Modifier.fillMaxWidth().heightIn(max = 320.dp)) }
        TextButton(onClick = { expanded = !expanded }) { Text(if (expanded) "Hide invitation" else "Show invitation text") }
        if (expanded) {
            Text("Enter the full invitation on the new device. Keep it private.")
            SelectionContainer { Text(payload, fontFamily = FontFamily.Monospace, style = MaterialTheme.typography.bodySmall) }
        }
        if (joining.isBlank()) Text("Waiting for a prepared device running Joan…")
        else {
            Text("Confirm " + joining, style = MaterialTheme.typography.titleMedium)
            Text("Check the name and enter the six digits shown on the device joining Joan.")
            OutlinedTextField(digits, { if (it.matches(Regex("[0-9]{0,6}"))) digits = it },
                enabled = enabled, label = { Text("Six digits") }, singleLine = true,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.NumberPassword))
            Button(enabled = enabled && digits.length == 6, onClick = {
                prompt = DeviceChange("confirm", code = invite.code, digits = digits)
            }) { Text("Confirm device") }
        }
        TextButton(enabled = enabled, onClick = { prompt = DeviceChange("cancel", code = invite.code) }) {
            Text("Cancel invitation")
        }
    }

    @Composable
    private fun DevicePanel(device: JoanDevice, admin: Boolean) {
        val local = device.device == registry.localId
        val muted = MaterialTheme.colorScheme.onSurfaceVariant
        val style = MaterialTheme.typography.bodySmall
        val seen = if (device.last_seen > 0) DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT)
            .format(Date((device.last_seen * 1000).toLong())) else "No contact recorded"
        OutlinedCard(Modifier.fillMaxWidth()) {
            Column(Modifier.fillMaxWidth().padding(16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(device.name + if (local) " · This phone" else "", style = MaterialTheme.typography.titleLarge)
                Text(deviceStatus(device, device.device in removals), color = MaterialTheme.colorScheme.primary)
                Text(listOfNotNull(device.kind.replaceFirstChar { it.uppercase() },
                    "Administrator".takeIf { device.admin }, "Primary phone".takeIf { device.primary },
                    device.version.takeIf { it.isNotBlank() }?.let { "Joan $it" }).joinToString(" · "))
                Text("Last contact · $seen", color = muted, style = style)
                Text("ID · " + device.device, color = muted, style = style)
                if (device.kind == "jetson") Text("Protected. The Jetson keeps Joan’s shared memory and queue.")
                if (device.work.isNotBlank()) Text(device.work)
                if (local) {
                    val snapshot by settings.state.collectAsStateWithLifecycle()
                    Text("Home text history " + if (snapshot.homeTextHistory) "enabled" else "off", style = style)
                    Text("Website requests " + if (snapshot.websiteRequests) "enabled" else "off", style = style)
                    var editing by remember { mutableStateOf(false) }
                    TextButton(enabled = device.device !in busy, onClick = { editing = true }) {
                        Text("Rename in Joan")
                    }
                    if (editing) {
                        RenamePhone(device.name, { editing = false }) {
                            editing = false
                            rename(it)
                        }
                    }
                }
                if (device.update.isNotBlank()) Text(when (device.update) {
                    "needs_approval" -> "Update needs approval"
                    "failed" -> "Update failed"
                    "busy" -> "Update waiting for idle"
                    "updating" -> "Updating…"
                    "ready" -> "Ready"
                    else -> device.update
                })
                if (admin && device.manageable) {
                    val enabled = device.device !in busy
                    if (!enabled) LinearProgressIndicator(Modifier.fillMaxWidth())
                    TextButton(enabled = enabled, onClick = { prompt = DeviceChange("admin", device) }) {
                        Text(if (device.admin) "Remove administrator rights" else "Make administrator")
                    }
                    if (!device.primary && device.kind == "phone")
                        TextButton(enabled = enabled, onClick = { prompt = DeviceChange("primary", device) }) {
                            Text("Make primary phone")
                        }
                    TextButton(enabled = enabled, onClick = { prompt = DeviceChange("remove", device) }) {
                        Text("Remove device", color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }

    @Composable
    private fun UpdatePanel() {
        val updater = container.updates
        val status by updater.status.collectAsStateWithLifecycle()
        Text("Updates on this phone", style = MaterialTheme.typography.titleMedium)
        Text(status.message)
        OutlinedButton(enabled = !status.running, onClick = { updater.request(this) }) {
            Text(status.button)
        }
    }
}

@Composable
internal fun RenamePhone(name: String, dismiss: () -> Unit, save: (String?) -> Unit) {
    SensitiveContent()
    var value by remember { mutableStateOf(name) }
    AlertDialog(
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        onDismissRequest = dismiss,
        title = { Text("Rename this phone") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(value, { if (it.length <= 50) value = it },
                    label = { Text("Name in Joan") }, singleLine = true, modifier = Modifier.fillMaxWidth())
                Text("Joan administrators can see this name. Your Android settings stay the same.",
                    style = MaterialTheme.typography.bodySmall)
                TextButton(onClick = { save(null) }) { Text("Use Android name") }
            }
        },
        confirmButton = { Button(enabled = value.isNotBlank(), onClick = { save(value.trim()) }) { Text("Save") } },
        dismissButton = { TextButton(onClick = dismiss) { Text("Cancel") } }
    )
}

internal fun deviceStatus(device: JoanDevice, pending: Boolean): String = when {
    device.removed && device.cleanup == "done" -> "Access revoked · Cleanup confirmed"
    device.removed -> "Access revoked · Cleanup pending"
    pending -> "Removal pending · Access unconfirmed"
    device.online -> "Online"
    else -> "Offline"
}

private fun DeviceChange.label() = when (action) {
    "remove" -> "Remove device"
    "admin" -> if (target?.admin == true) "Remove administrator rights" else "Make administrator"
    "primary" -> "Change primary phone"
    "confirm" -> "Confirm pairing"
    "cancel" -> "Cancel invitation"
    else -> if (kind == "phone") "Invite Android phone" else "Invite Mac"
}

private fun DeviceChange.description(joining: String): String {
    val name = target?.name.orEmpty()
    return when (action) {
        "remove" -> if (target?.kind == "phone")
            "Revoke $name and pause its work. Joan clears her credentials, local cache, phone rules and queued actions on reconnect. Original messages and shared history stay intact."
        else "Revoke $name and stop new work. Check any release already underway. Joan clears her credentials, private cache and queue on reconnect. Projects remain. Review separate SSH, GitHub and Codex access."
        "admin" -> if (target?.admin == true) "$name will lose the ability to manage devices. Keep another administrator or use Jetson owner recovery."
            else "$name will be able to pair and remove devices and manage administrators."
        "primary" -> "Use $name for readouts and website approvals. Check permissions and approve conversation links again."
        "confirm" -> "Pair $joining using the displayed digits $digits. This grants no administrator rights."
        "cancel" -> "The current invitation will stop working."
        else -> "Create a one-time invitation for a device already running Joan. It expires after five minutes."
    }
}

internal fun qrCode(text: String): Bitmap {
    val matrix = QRCodeWriter().encode(text, BarcodeFormat.QR_CODE, 640, 640)
    val pixels = IntArray(matrix.width * matrix.height) { i ->
        if (matrix[i % matrix.width, i / matrix.width]) Color.BLACK else Color.WHITE
    }
    return Bitmap.createBitmap(pixels, matrix.width, matrix.height, Bitmap.Config.ARGB_8888)
}
