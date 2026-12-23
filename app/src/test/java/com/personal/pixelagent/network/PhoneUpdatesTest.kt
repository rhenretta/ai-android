package com.personal.pixelagent.network

import android.app.Application
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageInstaller
import android.net.Uri
import com.google.zxing.BinaryBitmap
import com.google.zxing.RGBLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.google.zxing.qrcode.QRCodeReader
import com.personal.pixelagent.BuildConfig
import com.personal.pixelagent.PrivateModeTest
import com.personal.pixelagent.R
import com.personal.pixelagent.agent.AgentToolExecutor
import com.personal.pixelagent.data.memory.MemoryRepository
import com.personal.pixelagent.data.settings.SecureSettingsStore
import com.personal.pixelagent.gatekeeper.ActionIntentCache
import com.personal.pixelagent.gatekeeper.NotificationChannelsManager
import com.personal.pixelagent.observability.TraceLogger
import com.personal.pixelagent.ui.qrCode
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.security.KeyFactory
import java.security.spec.X509EncodedKeySpec
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PhoneUpdatesTest {
    private val app get() = RuntimeEnvironment.getApplication()

    @Test fun generatedQrRoundTripsTheCompleteSingleUseInvitationAndContainsNoPairedCredentials() {
        val payload = Json.encodeToString(MobileIdentity("joan.ciclops.io", 443, "ab".repeat(32), "invitation"))
        val bitmap = qrCode(payload)
        val pixels = IntArray(bitmap.width * bitmap.height)
        bitmap.getPixels(pixels, 0, bitmap.width, 0, 0, bitmap.width, bitmap.height)
        val source = RGBLuminanceSource(bitmap.width, bitmap.height, pixels)
        val decoded = QRCodeReader().decode(BinaryBitmap(HybridBinarizer(source))).text
        assertEquals(payload, decoded)
        assertFalse(decoded.contains("interactive"))
        assertFalse(decoded.contains("token"))
        val der = app.resources.openRawResource(R.raw.joan_release).use { it.readBytes() }
        assertEquals("EC", KeyFactory.getInstance("EC").generatePublic(X509EncodedKeySpec(der)).algorithm)
    }

    @Test fun recoveryReportsActualVersionAndRequiresMatchingSessionBeforePrompting() = runBlocking {
        val server = MockWebServer()
        val http = OkHttpClient()
        val reports = LinkedBlockingQueue<JsonObject>()
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val identity = MobileIdentity("joan.ciclops.io", 443, "ab".repeat(32), device = "pixel",
            token = "read", interactive = "owner")
        val settings = SecureSettingsStore(PrivateModeTest.InMemorySharedPreferences())
        val owner = Json.encodeToString(identity)
        settings.savePairing("phone", owner)
        val stub = ContextWrapper(null)
        val dao = PrivateModeTest.InMemoryAgentDao()
        val logger = TraceLogger(dao)
        val actions = ActionIntentCache(dao)
        val executor = AgentToolExecutor(stub, dao, settings, MemoryRepository(dao, null, logger),
            actions, NotificationChannelsManager(stub), logger)
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val msg = Json.parseToJsonElement(text).jsonObject
                if (msg.string("op") == "auth") webSocket.send("""{"op":"ready"}""")
                else if (msg.string("op") == "device_update") {
                    reports.add(msg)
                    webSocket.send(frame("device_update_result", msg.string("id")) { put("status", "ok") }.toString())
                }
            }
        }))
        server.start()
        val client = JoanClient(settings, { _, listener ->
            http.newWebSocket(Request.Builder().url(server.url("/mobile")).build(), listener)
        }, scope, { false }, { error("Text request") }) { PhoneTools(dao, executor) {} }
        val updates = PhoneUpdates(app, settings, client, scope)
        val ticket = InstallTicket(222, "nonce", BuildConfig.VERSION_CODE + 1, "future", "committed")
        fun event(id: Int, code: Int) = Intent(PhoneUpdates.INSTALL, Uri.parse("joan:update/nonce"))
            .putExtra(PackageInstaller.EXTRA_SESSION_ID, id).putExtra(PackageInstaller.EXTRA_STATUS, code)
            .putExtra(Intent.EXTRA_INTENT, Intent("test.confirm"))
        fun next() = checkNotNull(reports.poll(4, TimeUnit.SECONDS))
        try {
            client.ensureConnected()
            withTimeout(4000) { client.status.first { it == "Connected" } }
            settings.saveInstallTicket(owner, Json.encodeToString(ticket))
            updates.installerResult(event(10, PackageInstaller.STATUS_PENDING_USER_ACTION))
            assertTrue(reports.isEmpty())
            updates.installerResult(event(ticket.session, PackageInstaller.STATUS_PENDING_USER_ACTION))
            val approval = next()
            assertEquals("needs_approval", approval.string("state"))
            assertFalse("interactive" in approval)
            assertEquals("Review update", updates.status.value.button)
            updates.installerResult(event(ticket.session, PackageInstaller.STATUS_FAILURE_ABORTED))
            assertEquals("failed", next().string("state"))
            assertEquals("Retry update", updates.status.value.button)
            settings.saveInstallTicket(owner, Json.encodeToString(ticket.copy(
                code = BuildConfig.VERSION_CODE, name = BuildConfig.VERSION_NAME)))
            updates.resumePendingCheck()
            assertEquals("ready", next().string("state"))
            withTimeout(4000) { while (settings.installTicket() != null) delay(5) }
            assertEquals(owner, settings.pairing)
            assertFalse(client.idle.installing)
        } finally {
            scope.cancel()
            client.networkAvailable(1L)
            client.networkLost(1L)
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
            server.shutdown()
        }
    }
}
