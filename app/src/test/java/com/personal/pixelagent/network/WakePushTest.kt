package com.personal.pixelagent.network

import android.content.ContextWrapper
import com.personal.pixelagent.PrivateModeTest
import com.personal.pixelagent.agent.AgentToolExecutor
import com.personal.pixelagent.data.memory.MemoryRepository
import com.personal.pixelagent.data.settings.PrivateSessionBounds
import com.personal.pixelagent.data.settings.SecureSettingsStore
import com.personal.pixelagent.gatekeeper.ActionIntentCache
import com.personal.pixelagent.gatekeeper.NotificationChannelsManager
import com.personal.pixelagent.observability.TraceLogger
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class WakePushTest {
    private val prefs = PrivateModeTest.InMemorySharedPreferences()
    private val settings = SecureSettingsStore(prefs)
    private val identity = MobileIdentity("joan.ciclops.io", 443, "ab".repeat(32),
        device = "device", token = "pairing", interactive = "interactive")
    private val pairing = Json.encodeToString(identity)
    private val nonce = "b".repeat(32)
    private fun data(binding: String, now: Long = System.currentTimeMillis() / 1000) =
        mapOf("op" to "wake", "nonce" to nonce, "expires" to (now + 30).toString(), "binding" to binding)

    @Test fun acceptsOnlyFreshOpaqueWakeForThePairedPrimaryOnceAcrossRestarts() {
        assertNull(settings.wakeBinding(pairing))
        settings.savePairing("test", pairing)
        assertNull(settings.wakeBinding(pairing))
        settings.phoneRole(pairing, true)
        val binding = checkNotNull(settings.wakeBinding(pairing))
        assertEquals(binding, SecureSettingsStore(prefs).wakeBinding(pairing))
        assertNull(settings.wakeBinding("someone else"))
        val now = 9000L
        val push = data(binding, now)
        for (bad in listOf(push + ("op" to "send"), push + ("body" to "ignored"), push + ("nonce" to "bad"),
            push + ("expires" to "bad"), push + ("binding" to "a".repeat(32)), push - "nonce")) {
            assertNull(WakeSignal.claim(bad, settings, now))
        }
        assertNull(WakeSignal.claim(push, settings, now + 30))
        assertNull(WakeSignal.claim(push, settings, now - 31))
        settings.enterPrivateMode(PrivateSessionBounds(0, 0, 0))
        assertNull(WakeSignal.claim(push, settings, now))
        settings.exitPrivateModeAndConsumeBounds()
        val signal = checkNotNull(WakeSignal.claim(push, settings, now))
        assertTrue(signal.current(settings, now))
        assertFalse(signal.current(settings, now + 30))
        assertNull(WakeSignal.claim(push, SecureSettingsStore(prefs), now + 1))
        val other = push + ("nonce" to "e".repeat(32))
        assertNotNull(WakeSignal.claim(other, settings, now))
        assertNull(WakeSignal.claim(push, settings, now + 2))
        settings.phoneRole(pairing, false)
        assertFalse(signal.current(settings, now))
        settings.phoneRole(pairing, true)
        val next = checkNotNull(settings.wakeBinding(pairing))
        assertNotEquals(binding, next)
        assertNull(WakeSignal.claim(push, settings, now))
        settings.savePairing(null, null)
        assertFalse(settings.wakeEnabled(next))
        settings.savePairing("test", pairing)
        settings.phoneRole(pairing, true)
        val replaced = checkNotNull(settings.wakeBinding(pairing))
        assertNotEquals(next, replaced)
        assertTrue(settings.beginRemoval(pairing, identity.device, "cleanup"))
        assertFalse(settings.wakeEnabled(replaced))
        assertTrue(prefs.all.keys.none { it.startsWith("wake_") })
    }

    private inner class Peer : AutoCloseable {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        val server = MockWebServer()
        val http = OkHttpClient()
        val received = LinkedBlockingQueue<JsonObject>()
        val requested = AtomicInteger()
        @Volatile var token = "first-registration-token"
        @Volatile var ack = true
        @Volatile var primary = true
        @Volatile var supported = true
        @Volatile var peer: WebSocket? = null
        val client = JoanClient(settings, { _, listener ->
            http.newWebSocket(Request.Builder().url(server.url("/mobile")).build(), listener)
        }, scope, { false }, { error("No history lookup") }) {
            val dao = PrivateModeTest.InMemoryAgentDao()
            val logger = TraceLogger(dao)
            val context = ContextWrapper(null)
            val executor = AgentToolExecutor(context, dao, settings, MemoryRepository(dao, null, logger),
                ActionIntentCache(dao), NotificationChannelsManager(context), logger)
            PhoneTools(dao, executor) {}
        }

        init {
            settings.savePairing("test", pairing)
            client.wakeRegistration = {
                requested.incrementAndGet()
                WakeRegistration(token, true, false, true)
            }
            server.start()
            repeat(3) {
                server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                    override fun onMessage(webSocket: WebSocket, text: String) {
                        val msg = Json.parseToJsonElement(text).jsonObject
                        if (msg.string("op") == "auth") {
                            peer = webSocket
                            webSocket.send(buildJsonObject {
                                put("op", "ready")
                                put("primary", primary)
                                if (supported) put("wake_push_v1", 1)
                            }.toString())
                        }
                        if (ack && msg.string("op") == "wake_register") {
                            webSocket.send(frame("wake_registered", msg.string("id")).toString())
                        }
                        received.offer(msg)
                    }
                }))
            }
        }

        fun next(op: String): JsonObject {
            val message = checkNotNull(received.poll(5, TimeUnit.SECONDS)) { "Expected $op" }
            assertEquals(op, message.string("op"))
            return message
        }

        suspend fun connect() {
            client.ensureConnected()
            val hello = next("auth")
            assertEquals(JsonPrimitive(1), hello["wake_push_v1"])
            assertTrue(token !in hello.toString())
            withTimeout(3000) { client.status.first { it == "Connected" } }
        }

        fun signal(binding: String) = checkNotNull(WakeSignal.claim(data(binding), settings))

        override fun close() {
            scope.cancel()
            http.dispatcher.cancelAll()
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
            server.shutdown()
        }
    }

    @Test fun primaryRegistersOverAuthenticatedLinkAndRefreshesOnRotationWhenLocked() = runBlocking {
        Peer().use { phone ->
            phone.connect()
            val first = phone.next("wake_register")
            val binding = checkNotNull(settings.wakeBinding(pairing))
            assertEquals(frame("wake_register", first.string("id")) {
                put("binding", binding)
                put("token", phone.token)
                put("sms_permission", true)
                put("sms_ready", false)
                put("contacts_permission", true)
            }, first)
            assertFalse(prefs.all.toString().contains(phone.token))
            phone.token = "rotated-token"
            phone.client.refreshWakeRegistration()
            val update = phone.next("wake_register")
            assertNotEquals(first.string("id"), update.string("id"))
            assertEquals(phone.token, update.string("token"))
            assertEquals(binding, update.string("binding"))
            assertFalse("wake_nonce" in update)
            val job = phone.scope.launch { phone.client.reconnectForWake(phone.signal(binding)) }
            val confirm = phone.next("wake_register")
            assertEquals(nonce, confirm.string("wake_nonce"))
            assertEquals(binding, confirm.string("binding"))
            assertFalse("interactive" in confirm)
            assertNull(phone.received.poll(250, TimeUnit.MILLISECONDS))
            assertEquals(1, phone.server.requestCount)
            job.cancelAndJoin()
        }
    }

    @Test fun disconnectedLockedPhoneReauthenticatesAndAcknowledgesTheWake() = runBlocking {
        Peer().use { phone ->
            settings.phoneRole(pairing, true)
            val binding = checkNotNull(settings.wakeBinding(pairing))
            val job = phone.scope.launch { phone.client.reconnectForWake(phone.signal(binding)) }
            phone.next("auth")
            val registrations = listOf(phone.next("wake_register"), phone.next("wake_register"))
            assertEquals(1, registrations.count { it.string("wake_nonce") == nonce })
            assertTrue(registrations.all { it.string("binding") == binding && "interactive" !in it })
            assertEquals(1, phone.server.requestCount)
            settings.phoneRole(pairing, false)
            withTimeout(2000) { job.join() }
        }
    }

    @Test fun immediateHomeLookupWaitsForPrimaryRoleButNotFirebase() = runBlocking {
        Peer().use { phone ->
            val allowToken = CompletableDeferred<Unit>()
            phone.client.wakeRegistration = {
                allowToken.await()
                WakeRegistration(phone.token, true, true, true)
            }
            phone.client.personalText = { owner, request, valid ->
                check(owner == pairing && request.string("action") == "resolve" && valid())
                siteStatus("ok")
            }
            // Simulate slow encrypted preferences. The hub can send a lookup
            // immediately after ready, before the phone finishes saving its role.
            synchronized(settings) {
                phone.client.ensureConnected()
                phone.next("auth")
                checkNotNull(phone.peer).send(frame("personal_text", "lookup") {
                    put("action", "resolve")
                }.toString())
                assertNull(phone.received.poll(300, TimeUnit.MILLISECONDS))
            }
            assertEquals("ok", phone.next("personal_text_result").string("status"))
            allowToken.complete(Unit)
            phone.next("wake_register")
            Unit
        }
    }

    @Test fun noRegistrationOnSecondaryLegacyOrPrivateSessions() = runBlocking {
        for (mode in listOf("secondary", "legacy", "private")) {
            Peer().use { phone ->
                phone.primary = mode != "secondary"
                phone.supported = mode != "legacy"
                if (mode == "private") settings.enterPrivateMode(PrivateSessionBounds(0, 0, 0))
                phone.connect()
                phone.client.refreshWakeRegistration()
                assertNull(phone.received.poll(150, TimeUnit.MILLISECONDS))
                assertEquals(0, phone.requested.get())
            }
        }
    }

    @Test fun unacknowledgedStaleLinkRetiresOnlyWhenIdle() = runBlocking {
        for (busy in listOf(false, true)) {
            Peer().use { phone ->
                phone.connect()
                val binding = phone.next("wake_register").string("binding")
                if (busy) assertTrue(phone.client.idle.enter())
                phone.ack = false
                val signal = checkNotNull(WakeSignal.claim(data(binding) +
                    ("nonce" to (if (busy) "a" else "d").repeat(32)), settings))
                val job = phone.scope.launch { phone.client.reconnectForWake(signal) }
                assertEquals(signal.nonce, phone.next("wake_register").string("wake_nonce"))
                phone.ack = true
                if (busy) {
                    assertNull(phone.received.poll(3500, TimeUnit.MILLISECONDS))
                    assertEquals(1, phone.server.requestCount)
                    phone.client.idle.leave()
                } else {
                    phone.next("auth")
                    val registrations = listOf(phone.next("wake_register"), phone.next("wake_register"))
                    assertEquals(1, registrations.count { it.string("wake_nonce") == signal.nonce })
                    assertEquals(2, phone.server.requestCount)
                }
                job.cancelAndJoin()
            }
        }
    }
}
