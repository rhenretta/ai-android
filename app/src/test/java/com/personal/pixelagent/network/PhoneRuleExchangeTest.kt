package com.personal.pixelagent.network

import android.app.Application
import androidx.room.Room
import com.personal.pixelagent.PrivateModeTest
import com.personal.pixelagent.agent.AgentToolExecutor
import com.personal.pixelagent.data.local.AppDatabase
import com.personal.pixelagent.data.local.MemoryCategory
import com.personal.pixelagent.data.local.MemoryEntity
import com.personal.pixelagent.data.memory.MemoryRepository
import com.personal.pixelagent.data.settings.PrivateSessionBounds
import com.personal.pixelagent.data.settings.SecureSettingsStore
import com.personal.pixelagent.gatekeeper.ActionIntentCache
import com.personal.pixelagent.gatekeeper.NotificationChannelsManager
import com.personal.pixelagent.observability.TraceLogger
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
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PhoneRuleExchangeTest {
    private class Phone(name: String, private val primary: Boolean) : AutoCloseable {
        private val app = RuntimeEnvironment.getApplication()
        private val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        val dao = db.agentDao()
        val settings = SecureSettingsStore(PrivateModeTest.InMemorySharedPreferences())
        @Volatile var unlocked = false
        private val identity = MobileIdentity("joan.ciclops.io", 443, "ab".repeat(32),
            device = name, token = "connection-$name", interactive = "owner-$name")
        private val server = MockWebServer()
        private val http = OkHttpClient()
        private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        private val received = LinkedBlockingQueue<JsonObject>()
        private lateinit var peer: WebSocket
        private var sequence = 0

        suspend fun connect() {
            settings.savePairing("test", Json.encodeToString(identity))
            server.enqueue(MockResponse().withWebSocketUpgrade(object : WebSocketListener() {
                override fun onMessage(webSocket: WebSocket, text: String) {
                    val message = Json.parseToJsonElement(text).jsonObject
                    if (message.string("op") == "auth") {
                        peer = webSocket
                        webSocket.send("""{"op":"ready","primary":$primary}""")
                    }
                    received.offer(message)
                }
            }))
            server.start()
            val logger = TraceLogger(dao)
            val executor = AgentToolExecutor(app, dao, settings, MemoryRepository(dao, null, logger),
                ActionIntentCache(dao), NotificationChannelsManager(app), logger)
            val client = JoanClient(settings, { _, listener ->
                http.newWebSocket(Request.Builder().url(server.url("/mobile")).build(), listener)
            }, scope, { unlocked }, { error("Unexpected text search") }) { PhoneTools(dao, executor) {} }
            client.ruleDatabase = db
            client.ensureConnected()
            val auth = next()
            assertEquals("auth", auth.string("op"))
            assertEquals(identity.device, auth.string("device"))
            assertEquals(identity.token, auth.string("token"))
            assertEquals(JsonPrimitive(1), auth["phone_rule_copy"])
            assertFalse("interactive" in auth)
            withTimeout(5000) { client.status.first { it == "Connected" } }
            assertEquals(primary, settings.state.value.primaryPhone)
        }

        private fun next() = checkNotNull(received.poll(5, TimeUnit.SECONDS)) { "Missing phone response" }

        fun exchange(action: String, rules: JsonArray? = null, transfer: String = "a".repeat(32),
                     allowed: Boolean = false): JsonObject {
            val id = "request-" + ++sequence
            assertTrue(peer.send(frame("phone_rule_copy", id) {
                put("transfer_id", transfer)
                put("action", action)
                if (rules != null) put("rules", rules)
            }.toString()))
            val reply = next()
            val envelope = frame("phone_rule_copy_result", id) {
                put("transfer_id", transfer)
                put("status", if (allowed) "ok" else "busy")
                if (allowed) put("interactive", identity.interactive)
            }
            if (!allowed) assertEquals(envelope, reply)
            assertEquals(envelope, JsonObject(reply.filterKeys { it in envelope }))
            return JsonObject(reply - envelope.keys)
        }

        override fun close() {
            scope.cancel()
            http.dispatcher.cancelAll()
            http.dispatcher.executorService.shutdown()
            http.connectionPool.evictAll()
            server.shutdown()
            db.close()
        }
    }

    @Test fun onlyAnUnlockedPrimaryExportsAndPreparedSecondaryImports() = runBlocking {
        Phone("source", primary = true).use { source ->
            Phone("target", primary = false).use { target ->
                val rule = MemoryEntity(category = MemoryCategory.STANDING_DIRECTIVE,
                    content = "Alert messages from 'Maya' in any app.", sourceSummary = "Private source")
                source.dao.insertMemory(rule)
                source.dao.insertMemory(rule.copy(category = MemoryCategory.RELATIONSHIP, content = "A private message"))
                source.dao.insertMemory(rule.copy(active = false, content = "Hold muted alerts"))
                source.connect()
                target.connect()
                source.exchange("export") // locked
                target.exchange("prepare") // locked
                source.unlocked = true
                target.unlocked = true
                source.exchange("prepare") // wrong role
                target.exchange("export") // wrong role
                source.settings.enterPrivateMode(PrivateSessionBounds(0, 0, 0))
                source.exchange("export")
                source.settings.exitPrivateModeAndConsumeBounds()

                val exported = source.exchange("export", allowed = true)
                assertEquals(buildJsonObject {
                    putJsonArray("rules") {
                        addJsonObject {
                            put("category", rule.category.name)
                            put("content", rule.content)
                        }
                    }
                }, exported)
                val rules = exported.getValue("rules").jsonArray
                target.exchange("import", rules) // no prepare
                assertTrue(target.exchange("prepare", allowed = true).isEmpty())
                target.exchange("import", rules, transfer = "b".repeat(32))
                target.settings.enterPrivateMode(PrivateSessionBounds(0, 0, 0))
                target.exchange("import", rules)
                target.settings.exitPrivateModeAndConsumeBounds()
                target.unlocked = false
                target.exchange("import", rules)
                assertTrue(target.dao.getActiveMemories().isEmpty())

                target.unlocked = true
                target.exchange("prepare", allowed = true)
                assertEquals(buildJsonObject {
                    put("added", 1)
                    put("duplicates", 0)
                    put("conflicts", 0)
                }, target.exchange("import", rules, allowed = true))
                target.exchange("import", rules) // preparation is single-use
                val copied = target.dao.getActiveMemories().single()
                assertEquals(rule.content, copied.content)
                assertEquals(rule.category, copied.category)
                assertNotEquals(rule.sourceSummary, copied.sourceSummary)
            }
        }
    }
}
