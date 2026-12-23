package com.personal.pixelagent.ui.components

import android.Manifest
import android.content.Intent
import android.graphics.ImageDecoder
import android.provider.Settings
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.view.CameraController
import androidx.camera.view.LifecycleCameraController
import androidx.camera.view.PreviewView
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.QrCodeScanner
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.personal.pixelagent.ui.SensitiveContent
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.google.zxing.RGBLuminanceSource
import com.personal.pixelagent.ui.MainUiState
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

@Composable
fun OnboardingCard(
    state: MainUiState,
    onRequestNotifications: () -> Unit,
    onPair: (String) -> Unit
) {
    val context = LocalContext.current
    var showCode by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!state.settings.isPaired) {
            Text("Pair your phone", style = MaterialTheme.typography.headlineSmall)
            Text(
                "For your first device, open Settings → Devices → Android phone on the Jetson. " +
                    "Tap Pair with Joan below, then Scan QR code.",
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Button(onClick = { showCode = true }, enabled = !state.isPairing) {
                Icon(Icons.Outlined.QrCodeScanner, null, Modifier.size(20.dp))
                Spacer(Modifier.width(8.dp))
                Text(if (state.isPairing) "Pairing…" else "Pair with Joan")
            }
            if (showCode) {
                PairingDialog(onDismiss = { showCode = false }) { json ->
                    showCode = false
                    onPair(json)
                }
            }
        }
        if (!state.permissions.coreGatekeeperReady) {
            Text("Notification access", style = MaterialTheme.typography.titleMedium)
            Text(
                "Joan needs permission to read alerts and show the ones that matter.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            if (!state.permissions.listenerEnabled) {
                OutlinedButton(onClick = { context.startActivity(Intent(Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)) }) {
                    Text("Allow notification access")
                }
            }
            if (!state.permissions.notificationsGranted) {
                OutlinedButton(onClick = onRequestNotifications) { Text("Allow alerts") }
            }
        }
    }
}

@Composable
private fun PairingDialog(onDismiss: () -> Unit, onPair: (String) -> Unit) {
    SensitiveContent()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    // Never save a pairing secret in a state bundle, to disk or in diagnostics.
    var payload by remember { mutableStateOf("") }
    var scanning by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    val host = remember(payload) { pairingHost(payload) }
    val cameraPermission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        scanning = granted
        if (!granted) error = "Allow camera access to scan, or open a code from a file."
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            reading = true
            scope.launch {
                val contents = withContext(Dispatchers.IO) {
                    runCatching {
                        val resolver = context.contentResolver
                        if (resolver.getType(uri)?.startsWith("image/") == true) {
                            val image = ImageDecoder.decodeBitmap(ImageDecoder.createSource(resolver, uri)) { decoder, info, _ ->
                                val edge = maxOf(info.size.width, info.size.height)
                                decoder.setTargetSampleSize((edge / 1500).coerceAtLeast(1))
                                decoder.allocator = ImageDecoder.ALLOCATOR_SOFTWARE
                            }
                            val pixels = IntArray(image.width * image.height)
                            image.getPixels(pixels, 0, image.width, 0, 0, image.width, image.height)
                            decodeQr(RGBLuminanceSource(image.width, image.height, pixels))
                        } else {
                            resolver.openInputStream(uri)?.use { it.readNBytes(8192).decodeToString() }
                        }
                    }.getOrNull()
                }
                reading = false
                payload = contents.orEmpty()
                if (pairingHost(payload) == null) error = "Open a Joan pairing file or an image of the QR code."
            }
        }
    }
    AlertDialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn),
        title = { Text("Pair with Joan") },
        text = {
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()),
                horizontalAlignment = Alignment.Start,
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                if (scanning) {
                    Text("Fit the entire code in the frame.")
                    PairingCamera(
                        onScanned = {
                            scanning = false
                            payload = it
                            if (pairingHost(it) == null) error = "Scan the QR code from Joan’s invitation."
                        },
                        onFailure = {
                            scanning = false
                            error = "Camera unavailable. Open or paste the full invitation instead."
                        }
                    )
                } else if (host != null) {
                    Text("Check the address below, then tap Pair to see your six confirmation digits.")
                    Text(host, style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = { payload = ""; error = null }) { Text("Use a different code") }
                } else {
                    Text("Scan the QR code on your Jetson or an administrator device.")
                    Button(
                        enabled = !reading,
                        onClick = {
                            error = null
                            cameraPermission.launch(Manifest.permission.CAMERA)
                        }
                    ) { Text("Scan QR code") }
                    OutlinedButton(
                        enabled = !reading,
                        onClick = {
                            error = null
                            picker.launch("*/*")
                        }
                    ) { Text(if (reading) "Reading…" else "Open file or image") }
                    OutlinedTextField(
                        value = payload,
                        onValueChange = { payload = it.take(8192); error = null },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Paste full invitation (optional)") },
                        visualTransformation = PasswordVisualTransformation(),
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        maxLines = 2
                    )
                }
                if (error != null || (!scanning && payload.isNotEmpty() && host == null)) {
                    Text(error ?: "Paste the full invitation here. The six digits come after you tap Pair.", color = MaterialTheme.colorScheme.error)
                }
            }
        },
        confirmButton = {
            if (host != null && !scanning) Button(onClick = { onPair(payload) }) { Text("Pair") }
        },
        dismissButton = {
            TextButton(onClick = { if (scanning) scanning = false else onDismiss() }) {
                Text(if (scanning) "Back" else "Cancel")
            }
        }
    )
}

@Composable
private fun PairingCamera(onScanned: (String) -> Unit, onFailure: () -> Unit) {
    val context = LocalContext.current
    val owner = LocalLifecycleOwner.current
    val camera = remember(context) { LifecycleCameraController(context) }
    val success by rememberUpdatedState(onScanned)
    val error by rememberUpdatedState(onFailure)
    DisposableEffect(camera, owner) {
        val active = AtomicBoolean(true)
        val worker = Executors.newSingleThreadExecutor()
        val main = ContextCompat.getMainExecutor(context)
        runCatching {
            camera.setEnabledUseCases(CameraController.IMAGE_ANALYSIS)
            camera.setImageAnalysisAnalyzer(worker) { frame ->
                try {
                    val plane = frame.planes.first()
                    val code = decodePreview(plane.buffer, frame.width, frame.height, plane.rowStride)
                    if (code != null) main.execute { if (active.getAndSet(false)) success(code) }
                } finally {
                    frame.close()
                }
            }
            camera.bindToLifecycle(owner)
            camera.initializationFuture.addListener({
                runCatching { camera.initializationFuture.get() }.onFailure {
                    if (active.getAndSet(false)) error()
                }
            }, main)
        }.onFailure { if (active.getAndSet(false)) error() }
        onDispose {
            active.set(false)
            camera.clearImageAnalysisAnalyzer()
            camera.unbind()
            worker.shutdown()
        }
    }
    AndroidView(
        factory = { PreviewView(it).also { view ->
            view.implementationMode = PreviewView.ImplementationMode.COMPATIBLE
            view.controller = camera
        } },
        modifier = Modifier.fillMaxWidth().aspectRatio(1f).clip(RoundedCornerShape(18.dp))
    )
}
