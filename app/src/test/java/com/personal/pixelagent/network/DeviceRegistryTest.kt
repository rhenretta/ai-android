package com.personal.pixelagent.network

import com.personal.pixelagent.PrivateModeTest
import com.personal.pixelagent.data.settings.PrivateSessionBounds
import com.personal.pixelagent.data.settings.SecureSettingsStore
import com.personal.pixelagent.ui.deviceStatus
import kotlinx.coroutines.*
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit

class DeviceRegistryTest {
    private val identity = MobileIdentity("joan.ciclops.io", 443, "ab".repeat(32),
        device = "phone", token = "read-token", interactive = "owner-token")
    private val owner = Json.encodeToString(identity)
    private val phone = JoanDevice("first", "Pixel", "phone")
    private val mac = JoanDevice("second", "Laptop", "mac")
    private val hub = JoanDevice("jetson", "Joan", "jetson")
    private val prefs = PrivateModeTest.InMemorySharedPreferences()
    private val settings = SecureSettingsStore(prefs).also { it.savePairing("phone", owner) }
    private val notice = buildJsonObject {
        put("op", "cleanup"); put("device", "phone"); put("receipt", "receipt-only")
    }

    @Test fun phoneNameFollowsSettingsAtConnectionTimeAndFallsBackToModel() {
        assertEquals("Studio Galaxy", phoneLabel(" Studio Galaxy  ", "SM-test"))
        assertEquals("SM-test", phoneLabel(" \n", "SM-test"))
        assertEquals("Android phone", phoneLabel(null, "  "))
        assertEquals("A".repeat(49), phoneLabel("A".repeat(49) + "🤖", "unused"))
        val pair = MobileIdentity(identity.host, identity.port, identity.pin, code = "invitation").hello("Galaxy")
        assertEquals("Galaxy", pair.string("name"))
        assertEquals("Galaxy", pair.string("android_name"))
        val auth = identity.hello("Office")
        assertEquals("Office", auth.string("android_name"))
        assertEquals("phone", auth.string("device"))
        assertFalse(auth.containsKey("interactive"))
    }

    @Test fun renameTargetsOnlyThisDeviceWithoutChangingItsGrantsOrCredentials() = runBlocking {
        val requests = mutableListOf<JsonObject>()
        val transport = object : JoanTransport {
            override suspend fun request(op: String, body: JsonObject, id: String, onEvent: (JsonObject) -> Unit): JsonObject {
                assertEquals("devices", op)
                requests.add(body)
                return buildJsonObject {
                    put("ok", true)
                    put("devices", Json.encodeToJsonElement(listOf(phone, phone.copy(device = identity.device))))
                }
            }
        }
        settings.phoneRole(owner, true)
        settings.enableWebsites(true)
        settings.setHomeTextHistory(true)
        val grant = checkNotNull(settings.websiteGrant())
        val registry = DeviceRegistry(settings, transport)
        assertEquals(2, registry.rename("Galaxy", "  Studio  ").devices.size)
        registry.rename("Galaxy", null)
        assertEquals("Studio", requests[0].string("nickname"))
        assertEquals(JsonNull, requests[1]["nickname"])
        for (request in requests) {
            assertEquals("rename_phone", request.string("action"))
            assertEquals(identity.device, request.string("target"))
            assertEquals("Galaxy", request.string("android_name"))
            assertEquals(JsonPrimitive(true), request["confirmed"])
        }
        assertEquals(owner, settings.pairing)
        assertEquals(grant, settings.websiteGrant())
        assertTrue(settings.state.value.homeTextHistory)
    }

    @Test fun mutationsHaveAnExactTargetAndProtectedHubHasNoAction() {
        for (op in listOf("remove", "admin", "primary")) {
            assertThrows(IllegalArgumentException::class.java) { DeviceChange(op, hub).body() }
            assertThrows(IllegalArgumentException::class.java) { DeviceChange(op, phone.copy(removed = true)).body() }
            val request = DeviceChange(op, phone).body()
            assertEquals(JsonPrimitive(true), request["confirmed"])
            assertEquals(phone.device, request.string("target"))
        }
        assertFalse(hub.manageable)
        assertThrows(IllegalArgumentException::class.java) { DeviceChange("primary", mac).body() }
        assertThrows(IllegalArgumentException::class.java) { DeviceChange("invite", kind = "jetson").body() }
        assertThrows(IllegalArgumentException::class.java) { DeviceChange("confirm", code = "c", digits = "12345").body() }
        assertEquals("001234", DeviceChange("confirm", code = "c", digits = "001234").body().string("digits"))
        assertEquals(JsonPrimitive(false), DeviceChange("admin", mac.copy(admin = true)).body()["enabled"])
    }

    @Test fun primaryHandoffClearsWebsiteLinksAndPendingRepliesBeforeReconnect() {
        settings.phoneRole(owner, true)
        settings.setHomeTextHistory(true)
        settings.enableWebsites(true)
        val prior = checkNotNull(settings.websiteGrant())
        settings.saveWebsiteData(prior, "old reply")
        settings.phoneRole("old pairing", false)
        assertEquals(prior, settings.websiteGrant())
        settings.phoneRole(owner, false)
        assertNull(settings.websiteGrant())
        assertNull(settings.websiteDisableTicket())
        assertTrue(settings.state.value.homeTextHistory)
        settings.enableWebsites(true)
        assertNull(settings.websiteGrant())
        settings.phoneRole(owner, true)
        settings.enableWebsites(true)
        val next = checkNotNull(settings.websiteGrant())
        assertNotEquals(prior, next)
        assertNull(settings.websiteData(next))
    }

    @Test fun removalPendingAndCleanupPendingAreDifferentStatuses() {
        assertEquals("Removal pending · Access unconfirmed", deviceStatus(phone, true))
        val removed = phone.copy(removed = true)
        assertEquals("Access revoked · Cleanup pending", deviceStatus(removed, true))
        assertEquals("Access revoked · Cleanup confirmed", deviceStatus(removed.copy(cleanup = "done"), false))
        settings.changePendingRemoval(owner, phone.device, true)
        assertTrue(phone.device in SecureSettingsStore(prefs).pendingRemovals())
        settings.savePairing("other", "new")
        assertTrue(settings.pendingRemovals().isEmpty())
    }

    @Test fun inviteCanOnlyTargetTheAlreadyTrustedServerAndNoOldRegistryCanManageANewPairing() = runBlocking {
        val invitation = MobileIdentity(identity.host, identity.port, identity.pin, code = "one")
        var invite = invitation
        val transport = object : JoanTransport {
            override suspend fun request(op: String, body: JsonObject, id: String, onEvent: (JsonObject) -> Unit): JsonObject {
                assertEquals("devices", op)
                return buildJsonObject {
                    put("admin", true); put("ok", true)
                    put("devices", Json.encodeToJsonElement(listOf(hub, phone, mac)))
                    put("invite", Json.encodeToJsonElement(invite))
                }
            }
        }
        val registry = DeviceRegistry(settings, transport)
        assertNull(registry.list().invite)
        val change = DeviceChange("invite", kind = "mac")
        val result = registry.authorized(change)
        assertEquals("one", result.invite?.code)
        assertEquals(listOf(hub, phone, mac), result.devices)
        invite = MobileIdentity(identity.host, identity.port, "cd".repeat(32), code = "other")
        assertTrue(runCatching { registry.authorized(change) }.isFailure)
        settings.savePairing("new", "other")
        assertTrue(runCatching { registry.list() }.isFailure)
    }

    @Test fun cleanupRequiresAnExactCurrentPairingAndLeavesOnlyScopedReceiptAfterRestart() {
        val removal = DeviceRemoval(settings, { _, _ -> error("no transport") }, CoroutineScope(Dispatchers.IO))
        settings.setHomeTextHistory(true)
        settings.enableWebsites(true)
        settings.savePickLibrary(owner, "bookmark")
        settings.uncertainRequest = "prior"
        settings.enterPrivateMode(PrivateSessionBounds(1, 2, 3))
        prefs.edit().putString("pending.one", "sensitive").apply()
        assertFalse(removal.begin(identity, JsonObject(notice + ("device" to JsonPrimitive("different")))))
        assertFalse(removal.begin(identity, JsonObject(notice - "receipt")))
        assertTrue(settings.isPaired)
        assertTrue(removal.begin(identity, notice))
        val restored = SecureSettingsStore(prefs)
        assertTrue(restored.cleanupRequired())
        assertFalse(restored.isPaired)
        assertFalse(restored.isPrivateModeActive())
        assertNull(restored.websiteGrant())
        assertNull(restored.historyGrant)
        assertNull(restored.uncertainRequest)
        assertNull(restored.pickLibrary())
        assertFalse(prefs.contains("pending.one"))
        val receipt = restored.cleanupReceipts().single()
        assertFalse(receipt.contains("read-token") || receipt.contains("owner-token"))
        assertTrue(receipt.contains("receipt-only"))
        assertThrows(IllegalStateException::class.java) { restored.savePairing("new", "new-identity") }
        restored.finishRemoval()
        restored.savePairing("new", "new-identity")
        assertFalse(removal.begin(identity, notice))
        restored.acknowledgeCleanup("phone", receipt)
        assertTrue(restored.cleanupReceipts().isEmpty())
        assertEquals("new-identity", restored.pairing)
    }

    @Test fun cleanupAcknowledgmentUsesAFreshPinnedReceiptOnlySocketAfterCachePurge() = runBlocking {
        val http = OkHttpClient()
        val server = MockWebServer()
        val received = LinkedBlockingQueue<JsonObject>()
        val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
        val purge = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                received.offer(Json.parseToJsonElement(text).jsonObject)
                webSocket.send("""{"op":"cleaned","ok":true}""")
            }
        }))
        server.start()
        try {
            val removal = DeviceRemoval(settings, { endpoint, listener ->
                assertEquals(identity.pin, endpoint.pin)
                assertTrue(endpoint.token.isEmpty() && endpoint.interactive.isEmpty())
                http.newWebSocket(Request.Builder().url(server.url("/mobile")).build(), listener)
            }, scope)
            removal.purge = { purge.complete(Unit); finish.await() }
            assertTrue(removal.begin(identity, notice))
            removal.resume()
            withTimeout(3000) { purge.await() }
            assertTrue(received.isEmpty())
            finish.complete(Unit)
            val reply = checkNotNull(received.poll(4, TimeUnit.SECONDS))
            assertEquals(setOf("op", "device", "receipt"), reply.keys)
            assertEquals("cleaned", reply.string("op"))
            assertEquals("receipt-only", reply.string("receipt"))
            withTimeout(3000) { while (settings.cleanupReceipts().isNotEmpty()) delay(10) }
            assertFalse(settings.cleanupRequired())
        } finally {
            scope.cancel()
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
            server.shutdown()
        }
    }
}
