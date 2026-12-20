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
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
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
        }, scope, { unlocked }) { PhoneTools(stub, dao, executor, actions) {} }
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
