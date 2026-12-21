package com.personal.pixelagent

import android.content.ContextWrapper
import com.personal.pixelagent.agent.AgentToolExecutor
import com.personal.pixelagent.context.*
import com.personal.pixelagent.data.local.*
import com.personal.pixelagent.data.memory.MemoryRepository
import com.personal.pixelagent.data.settings.PrivateSessionBounds
import com.personal.pixelagent.data.settings.SecureSettingsStore
import com.personal.pixelagent.gatekeeper.*
import com.personal.pixelagent.network.*
import com.personal.pixelagent.observability.TraceLogger
import com.personal.pixelagent.voice.VoiceSegmenter
import java.io.IOException
import java.util.UUID
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.Assert.*
import org.junit.Test

class JoanIntegrationTest {
    private val item = CapturedNotificationPayload("a", null, "chat.app", "Chat", "msg", false,
        "Maya", "Maya", "Order update", emptyList(), 101, true, false)
    private val rule = MemoryEntity(1, MemoryCategory.PREFERENCE,
        "Hold messages from 'Maya' in 'Chat' containing 'order'", "local rule")
    private val invitation = MobileIdentity("joan.ciclops.io", 443, "ab".repeat(32), "invite")

    @Test fun exactRulesNeverTransferToOtherSendersOrTopics() {
        assertEquals(TriageTier.SUMMARY, ScreeningPolicy.fallback(item, listOf(rule)).tier)
        listOf(item.copy(sender = "Maya Smith"), item.copy(body = "Hello"),
            item.copy(appName = "Other")).forEach { other ->
            assertEquals(TriageTier.PASSTHROUGH_ERROR, ScreeningPolicy.fallback(other, listOf(rule)).tier)
            assertTrue(ScreeningPolicy.relevant(other, listOf(rule)).relevantMemories.isEmpty())
        }
        val named = item.copy(sender = "O'Brien", appName = "Claire's Chat")
        val local = rule.copy(content = "Hold notifications from 'O'Brien' in 'Claire's Chat'.")
        assertEquals(TriageTier.SUMMARY, ScreeningPolicy.fallback(named, listOf(local)).tier)
        assertEquals(TriageTier.PASSTHROUGH_ERROR, ScreeningPolicy.fallback(item, listOf(local)).tier)
        val news = item.copy(category = null, isGroupConversation = null)
        assertTrue(ScreeningPolicy.fallback(news, emptyList()).summaryBullet!!.contains("Unreviewed"))
        assertFalse(ScreeningPolicy.readable("Sensitive notification content hidden"))
        assertFalse(ScreeningPolicy.readable("  "))
        assertTrue(ScreeningPolicy.readable("The package arrived."))
    }

    @Test fun onlySignalsAndActiveUnseenItemsLeavePhone() {
        val dossier = CommunicationDossier(ContactMatchInfo("secret", true, listOf("secret"), "secret"),
            SmsEngagementInfo(3, 2, 1, listOf("secret")), null, listOf("secret [MATCHES SENDER]"),
            "secret", listOf("secret"), listOf("secret"))
        assertFalse("secret" in dossier.screeningSignals())
        assertTrue("Starred: true" in dossier.screeningSignals())
        val base = NotificationRecordEntity(sbnKey = "a", packageName = "p", appName = "Chat",
            sender = "Friend", title = "Hello", body = "Visible", reasoningRationale = "secret",
            tier = TriageTier.SUMMARY)
        val data = reviewItems(listOf(base, base.copy(sbnKey = "b", tier = TriageTier.SPAM, body = "secret"),
            base.copy(sbnKey = "c", clearedFromDigest = true, body = "secret")))
        assertEquals(1, data.size)
        assertFalse("secret" in data.toString())
    }

    @Test fun journalSurvivesRecoveryAndOldReceiptCannotClearUpdate() {
        val prefs = PrivateModeTest.InMemorySharedPreferences()
        val store = SecureSettingsStore(prefs)
        assertTrue(store.stage(item))
        val newer = item.copy(postedAt = 103)
        assertTrue(store.stage(newer))
        store.finished("a", 101)
        val recovered = SecureSettingsStore(prefs)
        assertEquals(listOf(newer), recovered.pendingNotifications())
        recovered.finished("a", 103)
        assertTrue(recovered.pendingNotifications().isEmpty())
    }

    @Test fun invalidPairingTargetsAreRejectedBeforeNetwork() {
        for (host in listOf(
            "127.0.0.1", "192.168.1.2", "ciclops.io", "joan.ciclops.io.example.org",
            "joan.ciclops.io.", "joan.ciclops.io/path", "joan.ciclops.io@other.example",
            "wss://joan.ciclops.io", "joan.ciclops.io:443", "JOAN.CICLOPS.IO"
        )) {
            assertTrue(runCatching { MobileIdentity(host, 443, invitation.pin) }.isFailure)
        }
        for (port in listOf(0, 80, 444, 8443, 65536)) {
            assertTrue(runCatching { MobileIdentity(invitation.host, port, invitation.pin) }.isFailure)
        }
        assertTrue(runCatching { MobileIdentity(invitation.host, 443, "bad") }.isFailure)
        assertFalse("interactive" in invitation.hello())
        assertEquals(JsonPrimitive(1), invitation.hello()["text_search"])
        assertEquals(JsonPrimitive(1), invitation.hello()["text_probe"])
    }

    @Test fun homeHistoryIsOffByDefaultAndCannotMoveToAnotherPairing() {
        val storage = PrivateModeTest.InMemorySharedPreferences()
        val store = SecureSettingsStore(storage)
        store.setHomeTextHistory(true)
        assertFalse(store.state.value.homeTextHistory)
        store.savePairing("test", "one")
        assertFalse(store.state.value.homeTextHistory)
        store.setHomeTextHistory(true)
        val restarted = SecureSettingsStore(storage)
        assertNotNull(restarted.homeTextGrant("one"))
        assertNull(restarted.homeTextGrant("other"))
        restarted.savePairing("test", "two")
        assertFalse(restarted.state.value.homeTextHistory)
        assertNull(restarted.homeTextGrant("one"))
        assertNull(restarted.homeTextGrant("two"))
        restarted.setHomeTextHistory(true)
        restarted.savePairing(null, null)
        assertFalse(restarted.state.value.homeTextHistory)
    }

    @Test fun homeSearchChecksGrantBeforeAndAfterLockedPhoneLookup() = runBlocking {
        val server = MockWebServer()
        val received = LinkedBlockingQueue<JsonObject>()
        val http = OkHttpClient()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        lateinit var peer: WebSocket
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val message = Json.parseToJsonElement(text).jsonObject
                if (message.string("op") == "auth") {
                    peer = webSocket
                    webSocket.send("""{"op":"ready"}""")
                }
                received.offer(message)
            }
        }))
        server.start()
        val identity = MobileIdentity(invitation.host, 443, invitation.pin,
            device = "pixel", token = "screen", interactive = "user")
        val prefs = SecureSettingsStore(PrivateModeTest.InMemorySharedPreferences())
        prefs.savePairing("test", Json.encodeToString(identity))
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val lookups = AtomicInteger()
        val stub = ContextWrapper(null)
        val dao = PrivateModeTest.InMemoryAgentDao()
        val logger = TraceLogger(dao)
        val actions = ActionIntentCache(dao)
        val executor = AgentToolExecutor(stub, dao, prefs, MemoryRepository(dao, null, logger),
            actions, NotificationChannelsManager(stub), logger)
        var unlocked = false
        val client = JoanClient(prefs, { _, listener ->
            http.newWebSocket(Request.Builder().url(server.url("/mobile")).build(), listener)
        }, scope, { unlocked }, { request ->
            lookups.incrementAndGet()
            when (request.string("id")) {
                "slow" -> { started.complete(Unit); release.await() }
                "error" -> throw SecurityException("sensitive details")
            }
            buildJsonObject { put("status", "ok"); put("body", "private excerpt") }
        }) { PhoneTools(stub, dao, executor, actions) {} }
        fun search(id: String) = peer.send(frame("text_search", id) {
            put("sender", "Maya")
            put("contact_ref", "")
            put("day", "today")
            put("offset", 0)
            put("count_only", false)
            put("unread", false)
            put("resolve_only", false)
        }.toString())
        fun next() = checkNotNull(received.poll(4, TimeUnit.SECONDS))
        fun probe(id: String, enabled: Boolean) {
            assertTrue(peer.send(frame("text_probe", id).toString()))
            assertEquals(frame("text_probe_result", id) { put("enabled", enabled) }, next())
        }
        fun checkResponse(id: String, status: String) {
            val response = next()
            assertEquals("text_search_result", response.string("op"))
            assertEquals(id, response.string("id"))
            val result = response.getValue("result").jsonObject
            assertEquals(status, result.string("status"))
            if (status == "ok") assertEquals("private excerpt", result.string("body"))
            else assertEquals(setOf("status"), result.keys)
        }
        try {
            client.ensureConnected()
            val auth = next()
            assertEquals("auth", auth.string("op"))
            assertEquals(JsonPrimitive(1), auth["text_search"])
            assertEquals(JsonPrimitive(1), auth["text_probe"])
            withTimeout(3000) { client.status.first { it == "Connected" } }
            client.setHomeTextHistory(true)
            peer.send(frame("text_probe", "bad id").toString())
            peer.send("""{"op":"text_probe","id":123}""")
            peer.send(frame("text_probe", "extra") { put("sender", "Maya") }.toString())
            probe("off", false)
            search("disabled")
            checkResponse("disabled", "disabled")
            assertEquals(0, lookups.get())
            unlocked = true
            client.setHomeTextHistory(true)
            unlocked = false
            prefs.enterPrivateMode(PrivateSessionBounds(0, 0, 0))
            probe("on", true)
            peer.send(frame("text_search", "wrong_op") { put("name", "send_notification_quick_reply") }.toString())
            checkResponse("wrong_op", "unavailable")
            assertEquals(0, lookups.get())
            search("slow")
            withTimeout(3000) { started.await() }
            probe("busy_probe", true)
            search("busy")
            checkResponse("busy", "unavailable")
            assertEquals(1, lookups.get())
            val screening = async(Dispatchers.IO) { client.request("triage", id = "screen") }
            assertEquals("triage", next().string("op"))
            unlocked = true
            client.setHomeTextHistory(false)
            val revoke = next()
            assertEquals(setOf("op", "id"), revoke.keys)
            assertEquals("text_access_revoked", revoke.string("op"))
            assertEquals(revoke.string("id"), UUID.fromString(revoke.string("id")).toString())
            unlocked = false
            probe("revoked", false)
            unlocked = true
            peer.send(frame("result", "screen") { putJsonObject("result") { put("ok", true) } }.toString())
            assertEquals(JsonPrimitive(true), withTimeout(3000) { screening.await() }["ok"])
            client.setHomeTextHistory(false) // Already off. Never duplicate or replay the event.
            client.setHomeTextHistory(true)
            unlocked = false
            release.complete(Unit)
            checkResponse("slow", "disabled")
            search("error")
            checkResponse("error", "unavailable")
            search("ready")
            checkResponse("ready", "ok")
            assertEquals(3, lookups.get())
            assertTrue(dao.tracesSnapshot().isEmpty())
            assertTrue(dao.turnsSnapshot().isEmpty())
        } finally {
            scope.cancel()
            http.dispatcher.cancelAll()
            server.shutdown()
        }
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun networkRecoveryReauthenticatesWithoutReplayingInterruptedRequests() = runBlocking {
        val server = MockWebServer()
        val http = OkHttpClient()
        val clock = TestCoroutineScheduler()
        val scope = CoroutineScope(SupervisorJob() + StandardTestDispatcher(clock))
        val received = LinkedBlockingQueue<JsonObject>()
        repeat(4) {
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val message = Json.parseToJsonElement(text).jsonObject
                    if (message.string("op") == "auth") webSocket.send("""{"op":"ready"}""")
                    received.offer(message)
                }
            }))
        }
        server.start()
        val identity = MobileIdentity(invitation.host, 443, invitation.pin, device = "d",
            token = "screen", interactive = "user")
        val prefs = SecureSettingsStore(PrivateModeTest.InMemorySharedPreferences())
        val pairing = Json.encodeToString(identity)
        prefs.savePairing("test", pairing)
        prefs.setHomeTextHistory(true)
        val grant = checkNotNull(prefs.homeTextGrant(pairing))
        val stub = ContextWrapper(null)
        val dao = PrivateModeTest.InMemoryAgentDao()
        val logger = TraceLogger(dao)
        val actions = ActionIntentCache(dao)
        val executor = AgentToolExecutor(stub, dao, prefs, MemoryRepository(dao, null, logger),
            actions, NotificationChannelsManager(stub), logger)
        var unlocked = true
        val client = JoanClient(prefs, { _, listener ->
            http.newWebSocket(Request.Builder().url(server.url("/mobile")).build(), listener)
        }, scope, { unlocked }, { error("Unexpected search") }) { PhoneTools(stub, dao, executor, actions) {} }
        fun next() = checkNotNull(received.poll(4, TimeUnit.SECONDS))
        suspend fun expectConnection(number: Int) {
            // No time advance. A live network must bypass the retry timer.
            clock.runCurrent()
            assertEquals(identity.hello(), next())
            withTimeout(3000) { client.status.first { it == "Connected" } }
            assertEquals(number, server.requestCount)
            assertEquals(grant, prefs.homeTextGrant(pairing))
        }
        fun expectOffline(number: Int) {
            client.ensureConnected()
            clock.advanceTimeBy(70_000)
            assertEquals("Offline", client.status.value)
            assertEquals(number, server.requestCount)
        }
        try {
            client.ensureConnected()
            expectConnection(1)
            client.networkAvailable(10)
            client.networkAvailable(10)
            client.networkBlocked(10, false)
            assertEquals("Connected", client.status.value)
            prefs.uncertainRequest = "once"
            val interrupted = async(Dispatchers.IO) {
                runCatching { client.request("chat", id = "once") }.exceptionOrNull()
            }
            assertEquals("once", next().string("id"))
            unlocked = false
            client.networkAvailable(20)
            client.networkLost(10)
            client.networkBlocked(10, true)
            assertTrue(withTimeout(3000) { interrupted.await() } is IOException)
            expectConnection(2)
            client.networkBlocked(20, true)
            client.networkAvailable(20)
            expectOffline(2)
            client.networkBlocked(20, false)
            client.networkBlocked(20, false)
            expectConnection(3)
            client.networkLost(20)
            client.networkBlocked(20, false)
            expectOffline(3)
            client.networkAvailable(30)
            expectConnection(4)
            assertEquals("once", prefs.uncertainRequest)
            assertTrue(received.isEmpty())
        } finally {
            scope.cancel()
            http.dispatcher.cancelAll()
            server.shutdown()
        }
    }

    @Test fun microphoneTurnsAreBoundedAndQuietIdleProducesNoUtterance() {
        val detector = VoiceSegmenter()
        var starts = 0
        var stops = 0
        fun push(block: ByteArray) = detector.push(block, false, { starts++ }, { stops++ })
        val silence = ByteArray(4800)
        val speech = ByteArray(4800) { 24 }
        repeat(150) { assertNull(push(silence)) }
        assertEquals(1, stops)
        repeat(5) { assertNull(push(speech)) }
        repeat(6) { assertNull(push(silence)) }
        assertNotNull(push(silence))
        assertEquals(1, starts)
        assertTrue((1..240).mapNotNull { push(speech) }.single().size <= 24 * 48_000)
    }

    @Test fun uncertainResponseAlwaysChecksStatusBeforeAllowingAnotherSend() = runBlocking {
        val stub = ContextWrapper(null)
        val dao = PrivateModeTest.InMemoryAgentDao()
        val prefs = SecureSettingsStore(PrivateModeTest.InMemorySharedPreferences())
        prefs.savePairing("test", "paired")
        val logger = TraceLogger(dao)
        val executor = AgentToolExecutor(stub, dao, prefs, MemoryRepository(dao, null, logger),
            ActionIntentCache(dao), NotificationChannelsManager(stub), logger)
        val events = mutableListOf<String>()
        val fake = object : JoanTransport {
            override suspend fun request(op: String, body: JsonObject, id: String,
                onEvent: (JsonObject) -> Unit): JsonObject {
                events.add(op)
                if (op == "chat") throw JoanRejected("Check before repeating.")
                assertEquals(prefs.uncertainRequest, body.string("request_id"))
                return buildJsonObject { put("state", "completed") }
            }
        }
        val chat = com.personal.pixelagent.agent.TextChatOrchestrator(dao, prefs, fake, executor)
        repeat(2) {
            assertTrue(runCatching { chat.sendUserMessage("Switch on desk lamp") }.isFailure)
        }
        assertEquals(listOf("chat", "status"), events)
        assertNull(prefs.uncertainRequest)
    }

    @Test fun blockedScreeningDoesNotBlockChatAndOldReplyCannotCompleteNewRequest() = runBlocking {
        val server = MockWebServer()
        val received = LinkedBlockingQueue<JsonObject>()
        val http = OkHttpClient()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        lateinit var peer: WebSocket
        server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
            override fun onMessage(webSocket: WebSocket, text: String) {
                val msg = Json.parseToJsonElement(text).jsonObject
                if (msg.string("op") == "pair") {
                    peer = webSocket
                    webSocket.send("""{"op":"confirm","digits":"001234"}""")
                }
                received.offer(msg)
            }
        }))
        server.start()
        val stub = ContextWrapper(null)
        val dao = PrivateModeTest.InMemoryAgentDao()
        val prefs = SecureSettingsStore(PrivateModeTest.InMemorySharedPreferences())
        val actions = ActionIntentCache(dao)
        val logger = TraceLogger(dao)
        val executor = AgentToolExecutor(stub, dao, prefs, MemoryRepository(dao, null, logger),
            actions, NotificationChannelsManager(stub), logger)
        var unlocked = true
        val client = JoanClient(prefs, { _, listener ->
            http.newWebSocket(Request.Builder().url(server.url("/mobile")).build(), listener)
        }, scope, { unlocked }, { error("Unexpected text search") }) { PhoneTools(stub, dao, executor, actions) {} }
        suspend fun next() = withContext(Dispatchers.IO) { checkNotNull(received.poll(4, TimeUnit.SECONDS)) }
        try {
            val pairing = async { client.pair(Json.encodeToString(invitation)) }
            assertEquals("pair", next().string("op"))
            withTimeout(3000) { client.status.first { it == "Confirm on Jetson · 001234" } }
            assertFalse(prefs.isPaired)
            assertFalse(pairing.isCompleted)
            peer.send("""{"op":"paired","token":"screen","interactive":"user","device":"d"}""")
            withTimeout(3000) { pairing.await() }
            assertEquals("Connected", client.status.value)
            assertFalse(prefs.pairing!!.contains("invite"))
            assertFalse(prefs.pairing!!.contains("001234"))
            val first = async { client.request("triage", id = "first") }
            assertFalse("interactive" in next())
            val nextThread = async { client.request("triage", id = "second") }
            val chat = async { client.request("chat", buildJsonObject { put("private", false) }, "chat") }
            val inflight = listOf(next(), next()).associateBy { it.string("id") }
            assertEquals("user", inflight.getValue("chat").string("interactive"))
            assertFalse("interactive" in inflight.getValue("second"))
            assertFalse(first.isCompleted)
            first.cancelAndJoin()
            assertEquals("cancel", next().string("op"))
            fun respond(id: String) = peer.send(frame("result", id) {
                put("result", buildJsonObject { put("text", id) })
            }.toString())
            respond("first")
            respond("chat")
            assertEquals("chat", withTimeout(3000) { chat.await() }.string("text"))
            assertFalse(nextThread.isCompleted)
            respond("second")
            assertEquals("second", withTimeout(3000) { nextThread.await() }.string("text"))
            val feedback = buildJsonObject {
                put("private", false)
                putJsonArray("events") {}
            }
            val owner = checkNotNull(prefs.pairing)
            suspend fun feedbackDenied(pairing: String) = runCatching {
                client.requestForPairing(pairing, "recommendation_feedback", feedback)
            }.exceptionOrNull() is IllegalStateException
            assertTrue(feedbackDenied("another pairing"))
            prefs.enterPrivateMode(PrivateSessionBounds(0, 0, 0))
            assertTrue(feedbackDenied(owner))
            prefs.exitPrivateModeAndConsumeBounds()
            val sync = async { client.requestForPairing(owner, "recommendation_feedback", feedback) }
            val sent = next()
            assertEquals("recommendation_feedback", sent.string("op"))
            assertEquals("user", sent.string("interactive"))
            assertFalse("tools" in sent || "pairing" in sent)
            respond(sent.string("id"))
            withTimeout(3000) { sync.await() }
            unlocked = false
            assertTrue(feedbackDenied(owner))
            val conversation = com.personal.pixelagent.agent.TextChatOrchestrator(dao, prefs, client, executor)
            assertTrue(runCatching { conversation.refresh() }.exceptionOrNull() is DeviceLockedException)
            assertTrue(runCatching { conversation.sendUserMessage("Turn on the lamp") }
                .exceptionOrNull() is DeviceLockedException)
            assertNull(prefs.uncertainRequest)
            val screening = async { client.request("triage", id = "screen") }
            val screened = next()
            assertEquals("triage", screened.string("op"))
            assertFalse("interactive" in screened)
            respond("screen")
            screening.await()
            val voice = async { client.request("locked_voice", id = "voice") }
            val lockedRequest = next()
            assertFalse("tools" in lockedRequest)
            assertFalse("interactive" in lockedRequest)
            respond("voice")
            assertEquals("voice", voice.await().string("text"))
            unlocked = true
            val read = async { conversation.refresh() }
            val history = next()
            assertEquals("history", history.string("op"))
            assertEquals("user", history.string("interactive"))
            assertFalse("tools" in history)
            respond(history.string("id"))
            read.await()
            assertTrue(received.isEmpty())
            client.unpair()
            assertFalse(prefs.isPaired)
        } finally {
            scope.cancel()
            http.dispatcher.cancelAll()
            server.shutdown()
        }
    }
}
