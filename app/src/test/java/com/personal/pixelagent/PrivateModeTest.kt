package com.personal.pixelagent

import android.app.Notification
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.sqlite.db.SupportSQLiteQuery
import com.personal.pixelagent.agent.AgentToolExecutor
import com.personal.pixelagent.agent.TextChatOrchestrator
import com.personal.pixelagent.data.local.AgentDao
import com.personal.pixelagent.data.local.ConversationTurnEntity
import com.personal.pixelagent.data.local.MemoryCategory
import com.personal.pixelagent.data.local.MemoryEntity
import com.personal.pixelagent.data.local.NotificationRecordEntity
import com.personal.pixelagent.data.local.SavedTextAlert
import com.personal.pixelagent.data.local.ScreenThreadSnapshotEntity
import com.personal.pixelagent.data.local.SenderEngagementEntity
import com.personal.pixelagent.data.local.TraceLogEntity
import com.personal.pixelagent.data.local.TriageTier
import com.personal.pixelagent.data.local.TurnModality
import com.personal.pixelagent.data.local.TurnRole
import com.personal.pixelagent.data.local.UndoActionType
import com.personal.pixelagent.data.memory.EmbeddingMath
import com.personal.pixelagent.data.memory.MemoryRepository
import com.personal.pixelagent.data.settings.PrivateSessionBounds
import com.personal.pixelagent.data.settings.SecureSettingsStore
import com.personal.pixelagent.gatekeeper.ActionIntentCache
import com.personal.pixelagent.gatekeeper.NotificationChannelsManager
import com.personal.pixelagent.gatekeeper.alertConversationKey
import com.personal.pixelagent.network.EmbeddingProvider
import com.personal.pixelagent.network.JoanTransport
import kotlinx.coroutines.flow.first
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import com.personal.pixelagent.observability.TraceLogger
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test

class PrivateModeTest {

    private lateinit var fakeDao: InMemoryAgentDao
    private lateinit var settingsStore: SecureSettingsStore
    private lateinit var toolExecutor: AgentToolExecutor

    @Before
    fun setUp() {
        fakeDao = InMemoryAgentDao()
        settingsStore = SecureSettingsStore(InMemorySharedPreferences()).apply {
            savePairing("test", "test-pairing")
        }

        val stubContext = ContextWrapper(null)
        val traceLogger = TraceLogger(fakeDao)
        val fakeEmbedder = EmbeddingProvider { FloatArray(8) { 0.25f } }
        val memoryRepo = MemoryRepository(fakeDao, fakeEmbedder, traceLogger)

        toolExecutor = AgentToolExecutor(
            appContext = stubContext,
            dao = fakeDao,
            settingsStore = settingsStore,
            memoryRepository = memoryRepo,
            actionIntentCache = ActionIntentCache(fakeDao),
            channelsManager = NotificationChannelsManager(stubContext),
            traceLogger = traceLogger
        )

    }

    @Test
    fun `notification updates reuse the active record and retire older copies`() = runTest {
        val original = NotificationRecordEntity(
            sbnKey = "source-notification",
            packageName = "com.example",
            appName = "Example",
            sender = "Sender",
            title = "Title",
            body = "Original",
            reasoningRationale = "Routine message",
            tier = TriageTier.SUMMARY,
            postedAt = 100L
        )
        val olderDuplicate = fakeDao.insertNotificationRecord(original)
        val active = fakeDao.insertNotificationRecord(original.copy(postedAt = 200L))

        val saved = checkNotNull(fakeDao.saveNotificationUpdate(
            original.copy(body = "Updated", tier = TriageTier.URGENT, postedAt = 300L)
        ))
        assertEquals(active, saved.recordId)
        assertEquals(listOf(olderDuplicate), saved.superseded.map { it.id })
        assertTrue(fakeDao.getNotificationById(olderDuplicate)!!.clearedFromDigest)
        assertEquals("Updated", fakeDao.getNotificationById(active)?.body)
        assertEquals(null, fakeDao.saveNotificationUpdate(original))

        assertEquals(0, fakeDao.markNotificationVersionSeen(active, 200L))
        assertEquals(1, fakeDao.markNotificationVersionSeen(active, 300L))
        val fresh = checkNotNull(fakeDao.saveNotificationUpdate(original.copy(postedAt = 400L)))
        assertTrue(fresh.recordId != active)
        assertEquals(null, fresh.previous)
    }

    @Test
    fun `urgent alerts share a conversation identity across Android keys`() {
        val first = NotificationRecordEntity(
            sbnKey = "0|com.example.chat|1",
            packageName = "com.example.chat",
            appName = "Example Chat",
            sender = "Alex",
            title = "Alex",
            body = "Hello",
            category = Notification.CATEGORY_MESSAGE,
            reasoningRationale = "Incoming message",
            tier = TriageTier.URGENT
        )
        val next = first.copy(sbnKey = "0|com.example.chat|2", sender = " alex ")
        val shortcut = first.copy(shortcutId = "alex-123")

        assertNotNull(first.alertConversationKey())
        assertEquals(first.alertConversationKey(), next.alertConversationKey())
        assertFalse(first.alertConversationKey() == next.copy(sender = "Sam").alertConversationKey())
        assertFalse(first.alertConversationKey() == next.copy(packageName = "com.other.chat").alertConversationKey())
        assertFalse(first.alertConversationKey() == next.copy(sbnKey = "10|com.example.chat|2").alertConversationKey())
        assertEquals(shortcut.alertConversationKey(), shortcut.copy(sender = "Alex Rivera").alertConversationKey())
    }

    @Test
    fun `clearing a shown digest preserves newer updates and promoted alerts`() = runTest {
        val held = NotificationRecordEntity(
            sbnKey = "unchanged",
            packageName = "com.example",
            appName = "Example",
            sender = "Sender",
            title = "Title",
            body = "Original",
            reasoningRationale = "Routine message",
            tier = TriageTier.SUMMARY,
            postedAt = 100L
        )
        val unchanged = fakeDao.insertNotificationRecord(held)
        val updated = fakeDao.insertNotificationRecord(held.copy(sbnKey = "updated", postedAt = 200L))
        val promoted = fakeDao.insertNotificationRecord(held.copy(sbnKey = "promoted", tier = TriageTier.URGENT))
        val newlyArrived = fakeDao.insertNotificationRecord(held.copy(sbnKey = "newly-arrived"))

        fakeDao.clearDigestVersions(mapOf(unchanged to 100L, updated to 100L, promoted to 100L))

        assertTrue(fakeDao.getNotificationById(unchanged)!!.clearedFromDigest)
        assertFalse(fakeDao.getNotificationById(updated)!!.clearedFromDigest)
        assertFalse(fakeDao.getNotificationById(promoted)!!.clearedFromDigest)
        assertFalse(fakeDao.getNotificationById(newlyArrived)!!.clearedFromDigest)
    }

    @Test
    fun `semantic lookup reindexes legacy memory once and preserves the stored record`() = runTest {
        val legacyBlob = ByteArray(EmbeddingMath.TARGET_DIMENSIONS * Float.SIZE_BYTES)
        val match = "Expected delivery tomorrow"
        val lookup = "delivery"
        val legacyId = fakeDao.insertMemory(
            MemoryEntity(
                category = MemoryCategory.ACTIVE_EXPECTATION,
                content = match,
                sourceSummary = "Learned from chat",
                embeddingBlob = legacyBlob,
                updatedAt = 5L
            )
        )
        repeat(MemoryRepository.DIRECT_IN_CONTEXT_THRESHOLD) { index ->
            fakeDao.insertMemory(
                MemoryEntity(
                    category = MemoryCategory.PREFERENCE,
                    content = "Other preference $index",
                    sourceSummary = "Learned from chat",
                    embeddingBlob = legacyBlob
                )
            )
        }
        val requests = mutableListOf<String>()
        val repo = MemoryRepository(
            fakeDao,
            EmbeddingProvider { text ->
                requests.add(text)
                FloatArray(EmbeddingMath.TARGET_DIMENSIONS).also {
                    it[if (text == match || text == lookup) 0 else 1] = 1f
                }
            },
            TraceLogger(fakeDao)
        )

        assertEquals(legacyId, repo.retrieveContext(lookup, topK = 1).relevantMemories.single().id)
        val reindexed = checkNotNull(fakeDao.getMemoryById(legacyId))
        assertEquals(5L, reindexed.updatedAt)
        assertEquals(match, reindexed.content)
        assertTrue(EmbeddingMath.hasCurrentFormat(reindexed.embeddingBlob))

        requests.clear()
        assertEquals(legacyId, repo.retrieveContext(lookup, topK = 1).relevantMemories.single().id)
        assertEquals(listOf(lookup), requests)
    }

    @Test
    fun `set_private_mode places rationale first in the function tool schema`() {
        val textTool = toolExecutor.buildFunctionToolsJson()
            .map { it.jsonObject }
            .firstOrNull { it["name"]?.jsonPrimitive?.content == "set_private_mode" }
        assertNotNull("Expected set_private_mode in function tools", textTool)
        assertEquals("function", textTool!!["type"]?.jsonPrimitive?.content)

        val propKeys = textTool["parameters"]!!.jsonObject["properties"]!!.jsonObject.keys.toList()
        assertEquals("rationale", propKeys.first())
        assertTrue(propKeys.contains("enabled"))

        val requiredKeys = textTool["parameters"]!!.jsonObject["required"]!!.jsonArray
            .map { it.jsonPrimitive.content }
        assertEquals(listOf("rationale", "enabled"), requiredKeys)

    }

    @Test
    fun privateChatStaysInMemoryAndNeverUploadsOldTurns() = runTest {
        fakeDao.insertConversationTurn(ConversationTurnEntity(sessionId = "old",
            modality = TurnModality.TEXT, role = TurnRole.USER, text = "never upload"))
        val sent = mutableListOf<JsonObject>()
        val fake = object : JoanTransport {
            override suspend fun request(op: String, body: JsonObject, id: String,
                onEvent: (JsonObject) -> Unit): JsonObject {
                sent.add(body)
                return Json.parseToJsonElement("""{"text":"private reply","temporary":true}""").jsonObject
            }
        }
        val chat = TextChatOrchestrator(fakeDao, settingsStore, fake, toolExecutor)
        toolExecutor.onPrivateModeChanged = { _, _ -> chat.resetPrivate() }
        chat.sendUserMessage("Enter private mode")
        chat.sendUserMessage("sandbox phrase")
        assertEquals(1, sent.size)
        assertEquals(JsonPrimitive(true), sent.single()["private"])
        assertFalse(sent.toString().contains("never upload"))
        assertEquals(listOf("sandbox phrase", "private reply"), chat.timeline.first().map { it.text })
        assertFalse(fakeDao.turnsSnapshot().toString().contains("sandbox phrase"))
        assertTrue(chat.sendUserMessage("Exit private mode").exitedPrivateMode)
        assertTrue(chat.timeline.first().isEmpty())
        assertEquals(listOf("never upload"), fakeDao.turnsSnapshot().map { it.text })
    }

    @Test
    fun `voice modality private mode tracks spoken entry turn id and notifies live voice callback`() = runTest {
        val preVoiceTurn = fakeDao.insertConversationTurn(
            ConversationTurnEntity(
                sessionId = "v1",
                modality = TurnModality.VOICE,
                role = TurnRole.USER,
                text = "What is on my summary?"
            )
        )

        val observedCallbacks = mutableListOf<Pair<Boolean, PrivateSessionBounds?>>()
        toolExecutor.onPrivateModeChanged = { enabled, bounds ->
            observedCallbacks.add(enabled to bounds)
        }

        // User speaks entry command -> persisted right before ToolCall in LiveVoiceForegroundService
        val spokenEntryId = fakeDao.insertConversationTurn(
            ConversationTurnEntity(
                sessionId = "v1",
                modality = TurnModality.VOICE,
                role = TurnRole.USER,
                text = "Switch into private mode"
            )
        )

        toolExecutor.executeTool(
            name = "set_private_mode",
            args = buildJsonObject {
                put("rationale", JsonPrimitive("Spoken request to activate private mode."))
                put("enabled", JsonPrimitive(true))
            },
            sessionId = "v1",
            modality = TurnModality.VOICE,
            triggeringTurnId = spokenEntryId
        )

        assertTrue(settingsStore.isPrivateModeActive())
        assertEquals(spokenEntryId, settingsStore.getPrivateSessionBounds()?.startTurnId)

        fakeDao.insertConversationTurn(
            ConversationTurnEntity(
                sessionId = "v1",
                modality = TurnModality.VOICE,
                role = TurnRole.ASSISTANT,
                text = "Private mode is on."
            )
        )
        val spokenExitId = fakeDao.insertConversationTurn(
            ConversationTurnEntity(
                sessionId = "v1",
                modality = TurnModality.VOICE,
                role = TurnRole.USER,
                text = "Leave private mode"
            )
        )

        toolExecutor.executeTool(
            name = "set_private_mode",
            args = buildJsonObject {
                put("rationale", JsonPrimitive("Spoken request to leave private mode."))
                put("enabled", JsonPrimitive(false))
            },
            sessionId = "v1",
            modality = TurnModality.VOICE,
            triggeringTurnId = spokenExitId
        )

        assertFalse(settingsStore.isPrivateModeActive())
        assertEquals(2, observedCallbacks.size)
        assertEquals(true, observedCallbacks[0].first)
        assertEquals(false, observedCallbacks[1].first)
        assertEquals(spokenEntryId, observedCallbacks[1].second?.startTurnId)

        // Only preVoiceTurn survives; spokenEntryId through spokenExitId are permanently deleted
        val remaining = fakeDao.turnsSnapshot()
        assertEquals(1, remaining.size)
        assertEquals(preVoiceTurn, remaining.single().id)
    }

    @Test
    fun `rule management tools support list create update and delete with rationale-first schemas and undo receipts`() = runTest {
        val liveDecls = toolExecutor.buildFunctionToolsJson()
        for (mutatingToolName in listOf("remember_preference_or_fact", "update_memory", "delete_memory")) {
            val decl = liveDecls.map { it.jsonObject }.first { it["name"]?.jsonPrimitive?.content == mutatingToolName }
            assertEquals("function", decl["type"]?.jsonPrimitive?.content)
            val params = decl["parameters"]!!.jsonObject
            val propKeys = params["properties"]!!.jsonObject.keys.toList()
            val reqKeys = params["required"]!!.jsonArray.map { it.jsonPrimitive.content }
            assertEquals("Expected rationale first in $mutatingToolName properties", "rationale", propKeys.first())
            assertEquals("Expected rationale first in $mutatingToolName required", "rationale", reqKeys.first())
        }

        val listDecl = liveDecls.map { it.jsonObject }.first { it["name"]?.jsonPrimitive?.content == "list_memories" }
        assertEquals("function", listDecl["type"]?.jsonPrimitive?.content)

        // 1. Create a scoped rule
        val createRes = toolExecutor.executeTool(
            name = "remember_preference_or_fact",
            args = buildJsonObject {
                put("rationale", JsonPrimitive("User specified a sender-scoped notification rule."))
                put("category", JsonPrimitive("STANDING_DIRECTIVE"))
                put("memory_statement", JsonPrimitive("Suppress automated status updates from Sender Alpha only."))
            },
            sessionId = "s-rules",
            modality = TurnModality.TEXT
        )
        assertEquals("true", createRes["ok"]!!.jsonPrimitive.content)
        val createdId = createRes["memory_id"]!!.jsonPrimitive.content.toLong()

        // 2. List active rules and verify ID + exact statement are returned
        val listRes = toolExecutor.executeTool(
            name = "list_memories",
            args = buildJsonObject {},
            sessionId = "s-rules",
            modality = TurnModality.TEXT
        )
        assertEquals("1", listRes["count"]!!.jsonPrimitive.content)
        val listedRule = listRes["memories"]!!.jsonArray.single().jsonObject
        assertEquals(createdId.toString(), listedRule["id"]!!.jsonPrimitive.content)
        assertTrue(listedRule["statement"]!!.jsonPrimitive.content.contains("Sender Alpha"))

        // 3. Edit the existing rule in place (without creating a conflicting duplicate)
        val updateRes = toolExecutor.executeTool(
            name = "update_memory",
            args = buildJsonObject {
                put("rationale", JsonPrimitive("User refined the existing rule scope rather than adding a second rule."))
                put("memory_id", JsonPrimitive(createdId))
                put("category", JsonPrimitive("STANDING_DIRECTIVE"))
                put("updated_memory_statement", JsonPrimitive("Send automated status updates from Sender Alpha to the quiet summary."))
            },
            sessionId = "s-rules",
            modality = TurnModality.TEXT
        )
        assertEquals("true", updateRes["ok"]!!.jsonPrimitive.content)
        val activeAfterUpdate = fakeDao.getActiveMemories()
        assertEquals(1, activeAfterUpdate.size)
        assertEquals(createdId, activeAfterUpdate.single().id)
        assertEquals(
            "Send automated status updates from Sender Alpha to the quiet summary.",
            activeAfterUpdate.single().content
        )

        val updateReceipt = fakeDao.turnsSnapshot().last { it.role == TurnRole.ACTION_RECEIPT }
        assertEquals(UndoActionType.RESTORE_MEMORY_CONTENT, updateReceipt.undoActionType)
        assertTrue(updateReceipt.undoPayload!!.contains("Suppress automated status updates from Sender Alpha only."))

        // 4. Delete the rule by ID and verify deactivation + undo receipt
        val deleteRes = toolExecutor.executeTool(
            name = "delete_memory",
            args = buildJsonObject {
                put("rationale", JsonPrimitive("User requested removing this standing rule."))
                put("memory_id", JsonPrimitive(createdId))
            },
            sessionId = "s-rules",
            modality = TurnModality.TEXT
        )
        assertEquals("true", deleteRes["ok"]!!.jsonPrimitive.content)
        assertEquals(createdId.toString(), deleteRes["deleted_memory_id"]!!.jsonPrimitive.content)
        assertTrue(fakeDao.getActiveMemories().isEmpty())
        val deactivatedEntity = fakeDao.getMemoryById(createdId)
        assertNotNull(deactivatedEntity)
        assertFalse(deactivatedEntity!!.active)

        val deleteReceipt = fakeDao.turnsSnapshot().last { it.role == TurnRole.ACTION_RECEIPT }
        assertEquals(UndoActionType.REACTIVATE_MEMORY, deleteReceipt.undoActionType)
        assertEquals(createdId.toString(), deleteReceipt.undoPayload)

        // 5. Verify reclassify_or_rescue_notification cannot silently spawn duplicate rules
        val reclassifyDecl = liveDecls.map { it.jsonObject }
            .first { it["name"]?.jsonPrimitive?.content == "reclassify_or_rescue_notification" }
        val reclassifyProps = reclassifyDecl["parameters"]!!.jsonObject["properties"]!!.jsonObject
        assertFalse(reclassifyProps.containsKey("learned_preference_statement"))
    }

    @Test
    fun sharedHistoryUsesCursorAndDoesNotPersistRevealingReviews() = runTest {
        val sent = mutableListOf<JsonObject>()
        val fake = object : JoanTransport {
            override suspend fun request(op: String, body: JsonObject, id: String,
                onEvent: (JsonObject) -> Unit): JsonObject {
                sent.add(body)
                return Json.parseToJsonElement(when (op) {
                    "history" -> """{"turns":[{"id":42,"source":"home","role":"user","text":"drive"}],"cursor":42}"""
                    else -> """{"text":"private notification","temporary":true}"""
                }).jsonObject
            }
        }
        val chat = TextChatOrchestrator(fakeDao, settingsStore, fake, toolExecutor)
        chat.refresh()
        chat.refresh()
        assertEquals(JsonPrimitive(42L), sent.last()["after"])
        assertEquals("home", chat.timeline.first().single().sessionId)
        chat.sendUserMessage("What did I miss?")
        assertEquals("private notification", chat.timeline.first().last().text)
        chat.clearTemporary()
        assertEquals("drive", chat.timeline.first().single().text)
        assertTrue(fakeDao.turnsSnapshot().isEmpty())
        assertTrue(fakeDao.tracesSnapshot().isEmpty())
    }

    internal class InMemorySharedPreferences : SharedPreferences {
        private val map = LinkedHashMap<String, Any?>()

        override fun getAll(): MutableMap<String, *> = HashMap(map)
        override fun getString(key: String?, defValue: String?): String? = (map[key] as? String) ?: defValue
        @Suppress("UNCHECKED_CAST")
        override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? =
            (map[key] as? MutableSet<String>) ?: defValues
        override fun getInt(key: String?, defValue: Int): Int = (map[key] as? Int) ?: defValue
        override fun getLong(key: String?, defValue: Long): Long = (map[key] as? Long) ?: defValue
        override fun getFloat(key: String?, defValue: Float): Float = (map[key] as? Float) ?: defValue
        override fun getBoolean(key: String?, defValue: Boolean): Boolean = (map[key] as? Boolean) ?: defValue
        override fun contains(key: String?): Boolean = map.containsKey(key)
        override fun edit(): SharedPreferences.Editor = EditorImpl()
        override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
        override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit

        private inner class EditorImpl : SharedPreferences.Editor {
            private val staged = LinkedHashMap<String, Any?>()
            private val removals = HashSet<String>()
            private var clearAll = false

            override fun putString(key: String, value: String?): SharedPreferences.Editor = apply { staged[key] = value }
            override fun putStringSet(key: String, values: MutableSet<String>?): SharedPreferences.Editor = apply { staged[key] = values }
            override fun putInt(key: String, value: Int): SharedPreferences.Editor = apply { staged[key] = value }
            override fun putLong(key: String, value: Long): SharedPreferences.Editor = apply { staged[key] = value }
            override fun putFloat(key: String, value: Float): SharedPreferences.Editor = apply { staged[key] = value }
            override fun putBoolean(key: String, value: Boolean): SharedPreferences.Editor = apply { staged[key] = value }
            override fun remove(key: String): SharedPreferences.Editor = apply { removals.add(key) }
            override fun clear(): SharedPreferences.Editor = apply { clearAll = true }
            override fun commit(): Boolean {
                apply()
                return true
            }
            override fun apply() {
                if (clearAll) map.clear()
                removals.forEach { map.remove(it) }
                staged.forEach { (k, v) ->
                    if (v == null) map.remove(k) else map[k] = v
                }
            }
        }
    }

    internal class InMemoryAgentDao : AgentDao {
        private var nextMemoryId = 1L
        private var nextTurnId = 1L
        private var nextTraceId = 1L
        private var nextNotifId = 1L

        private val memories = ArrayList<MemoryEntity>()
        private val turns = ArrayList<ConversationTurnEntity>()
        private val traces = ArrayList<TraceLogEntity>()
        private val notifications = ArrayList<NotificationRecordEntity>()

        var walCheckpointCount = 0

        fun turnsSnapshot(): List<ConversationTurnEntity> = turns.toList()
        fun tracesSnapshot(): List<TraceLogEntity> = traces.toList()

        override suspend fun insertMemory(memory: MemoryEntity): Long {
            val id = if (memory.id == 0L) nextMemoryId++ else memory.id
            memories.removeAll { it.id == id }
            memories.add(memory.copy(id = id))
            return id
        }

        override fun observeActiveMemories(): Flow<List<MemoryEntity>> =
            MutableStateFlow(memories.filter { it.active })

        override suspend fun getActiveMemories(): List<MemoryEntity> =
            memories.filter { it.active }.sortedByDescending { it.updatedAt }

        override suspend fun getMemoryById(memoryId: Long): MemoryEntity? =
            memories.firstOrNull { it.id == memoryId }

        override suspend fun updateMemoryById(
            memoryId: Long,
            category: MemoryCategory,
            content: String,
            sourceSummary: String,
            embeddingBlob: ByteArray?,
            now: Long
        ) {
            val idx = memories.indexOfFirst { it.id == memoryId }
            if (idx >= 0) {
                memories[idx] = memories[idx].copy(
                    category = category,
                    content = content,
                    sourceSummary = sourceSummary,
                    embeddingBlob = embeddingBlob,
                    updatedAt = now
                )
            }
        }

        override suspend fun deactivateMemory(memoryId: Long, now: Long) {
            val idx = memories.indexOfFirst { it.id == memoryId }
            if (idx >= 0) memories[idx] = memories[idx].copy(active = false, updatedAt = now)
        }

        override suspend fun reindexMemory(
            memoryId: Long,
            content: String,
            oldEmbeddingBlob: ByteArray?,
            embeddingBlob: ByteArray
        ) {
            val index = memories.indexOfFirst {
                it.id == memoryId && it.content == content && it.active &&
                    it.embeddingBlob.contentEquals(oldEmbeddingBlob)
            }
            if (index >= 0) memories[index] = memories[index].copy(embeddingBlob = embeddingBlob)
        }

        override suspend fun reactivateMemory(memoryId: Long, now: Long) {
            val idx = memories.indexOfFirst { it.id == memoryId }
            if (idx >= 0) memories[idx] = memories[idx].copy(active = true, updatedAt = now)
        }

        override suspend fun insertNotificationRecord(record: NotificationRecordEntity): Long {
            val id = if (record.id == 0L) nextNotifId++ else record.id
            notifications.removeAll { it.id == id }
            notifications.add(record.copy(id = id))
            return id
        }

        override suspend fun getNotificationById(id: Long): NotificationRecordEntity? =
            notifications.firstOrNull { it.id == id }

        override fun observeNotification(id: Long) = MutableStateFlow(notifications.filter { it.id == id })

        override fun observeNotificationHistory(before: Long, query: String, limit: Int) =
            MutableStateFlow(notifications.filter { record ->
                record.postedAt < before && record.tier != TriageTier.SPAM &&
                    listOf(record.sender, record.title, record.body, record.appName).any {
                        it.contains(query, ignoreCase = true)
                    }
            }.sortedWith(compareByDescending<NotificationRecordEntity> { it.postedAt }.thenByDescending { it.id })
                .take(limit))

        override suspend fun savedTextAlerts(start: Long, end: Long, limit: Int) =
            notifications.filter {
                it.packageName == "com.google.android.apps.messaging" &&
                    (it.category == Notification.CATEGORY_MESSAGE || it.latestMessageAt != null) &&
                    (it.latestMessageAt ?: it.postedAt) in start until end
            }.sortedByDescending { it.latestMessageAt ?: it.postedAt }.take(limit).map {
                SavedTextAlert(it.sbnKey, it.sender, it.body, it.threadMessagesJson,
                    it.postedAt, it.latestMessageAt, it.tier, it.clearedFromDigest)
            }

        override suspend fun getLatestNotificationForKey(key: String): NotificationRecordEntity? =
            notifications.filter { it.sbnKey == key }
                .maxWithOrNull(compareBy<NotificationRecordEntity> { it.postedAt }.thenBy { it.id })

        override suspend fun getOutstandingNotificationVersions(key: String): List<NotificationRecordEntity> =
            notifications.filter { it.sbnKey == key && !it.clearedFromDigest }

        override suspend fun getUrgentNotificationsForPackage(
            packageName: String,
            includeClearedAfter: Long?
        ): List<NotificationRecordEntity> = notifications.filter {
            it.packageName == packageName && (it.tier == TriageTier.URGENT || it.tier == TriageTier.PASSTHROUGH_ERROR) &&
                (!it.clearedFromDigest || (includeClearedAfter != null && it.postedAt > includeClearedAfter))
        }.sortedWith(compareByDescending<NotificationRecordEntity> { it.postedAt }.thenByDescending { it.id })

        override fun observeActiveAlerts(): Flow<List<NotificationRecordEntity>> = MutableStateFlow(emptyList())

        override fun observeActiveDigestItems(): Flow<List<NotificationRecordEntity>> =
            MutableStateFlow(emptyList())

        override suspend fun getActiveDigestItems(): List<NotificationRecordEntity> =
            notifications.filter {
                it.tier == TriageTier.SUMMARY && !it.clearedFromDigest &&
                    getLatestNotificationForKey(it.sbnKey)?.id == it.id
            }.sortedWith(compareByDescending<NotificationRecordEntity> { it.postedAt }.thenByDescending { it.id })

        override fun observeSpamRecords(): Flow<List<NotificationRecordEntity>> =
            MutableStateFlow(emptyList())

        override fun observeSpamCountSince(sinceMillis: Long): Flow<Int> = MutableStateFlow(0)

        override suspend fun clearActiveDigest() = Unit

        override suspend fun getUnseenNotificationsForPackage(packageName: String): List<NotificationRecordEntity> =
            notifications.filter { it.packageName == packageName && !it.clearedFromDigest }

        override suspend fun getAllUnseenNotifications(): List<NotificationRecordEntity> =
            notifications.filter { !it.clearedFromDigest }

        override suspend fun markNotificationsSeen(ids: List<Long>) {
            val idSet = ids.toSet()
            for (i in notifications.indices) {
                if (notifications[i].id in idSet) {
                    notifications[i] = notifications[i].copy(clearedFromDigest = true)
                }
            }
        }

        override suspend fun markNotificationVersionSeen(id: Long, postedAt: Long): Int {
            val index = notifications.indexOfFirst {
                it.id == id && it.postedAt == postedAt && !it.clearedFromDigest
            }
            if (index < 0) return 0
            notifications[index] = notifications[index].copy(clearedFromDigest = true)
            return 1
        }

        override suspend fun updateNotificationTier(id: Long, newTier: TriageTier, cleared: Boolean) = Unit

        override suspend fun purgeAllSpam() = Unit

        override suspend fun searchNotifications(
            searchQuery: String,
            tierFilter: TriageTier?,
            limit: Int
        ): List<NotificationRecordEntity> = emptyList()

        override suspend fun getRecentThreadNotifications(
            packageName: String,
            sender: String,
            shortcutId: String?,
            limit: Int
        ): List<NotificationRecordEntity> = emptyList()

        override suspend fun getSenderEngagement(senderKey: String): SenderEngagementEntity? = null

        override suspend fun upsertSenderEngagement(entity: SenderEngagementEntity) = Unit

        override suspend fun upsertScreenThreadSnapshot(snapshot: ScreenThreadSnapshotEntity) = Unit

        override suspend fun getRecentScreenSnapshotsForApp(
            packageName: String,
            limit: Int
        ): List<ScreenThreadSnapshotEntity> = emptyList()

        override suspend fun insertConversationTurn(turn: ConversationTurnEntity): Long {
            val id = if (turn.id == 0L) nextTurnId++ else turn.id
            turns.removeAll { it.id == id }
            turns.add(turn.copy(id = id))
            return id
        }

        override fun observeConversationTimeline(): Flow<List<ConversationTurnEntity>> =
            MutableStateFlow(turns.toList())

        override suspend fun getRecentDialogueTurns(limit: Int): List<ConversationTurnEntity> =
            turns.filter { it.role == TurnRole.USER || it.role == TurnRole.ASSISTANT }
                .sortedByDescending { it.id }
                .take(limit)

        override suspend fun getConversationTurnById(turnId: Long): ConversationTurnEntity? =
            turns.firstOrNull { it.id == turnId }

        override suspend fun markTurnUndone(turnId: Long) {
            val idx = turns.indexOfFirst { it.id == turnId }
            if (idx >= 0) turns[idx] = turns[idx].copy(undone = true)
        }

        override suspend fun insertTraceLog(trace: TraceLogEntity): Long {
            val id = if (trace.id == 0L) nextTraceId++ else trace.id
            traces.add(trace.copy(id = id))
            return id
        }

        override fun observeRecentTraces(): Flow<List<TraceLogEntity>> =
            MutableStateFlow(traces.toList())

        override suspend fun getMaxConversationTurnId(): Long? = turns.maxOfOrNull { it.id }

        override suspend fun getMaxMemoryId(): Long? = memories.maxOfOrNull { it.id }

        override suspend fun getMaxTraceId(): Long? = traces.maxOfOrNull { it.id }

        override suspend fun deleteConversationTurnsFrom(startTurnId: Long) {
            turns.removeAll { it.id >= startTurnId }
        }

        override suspend fun deleteMemoriesAfter(startMemoryId: Long) {
            memories.removeAll { it.id > startMemoryId }
        }

        override suspend fun deleteNonTriageTracesAfter(startTraceId: Long) {
            traces.removeAll { it.id > startTraceId && it.subsystem != "TRIAGE" }
        }

        override suspend fun executePragma(query: SupportSQLiteQuery): Int {
            if (query.sql.contains("wal_checkpoint", ignoreCase = true)) {
                walCheckpointCount += 1
            }
            return 0
        }
    }
}
