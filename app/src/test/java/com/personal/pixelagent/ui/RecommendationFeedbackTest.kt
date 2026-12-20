package com.personal.pixelagent.ui

import com.personal.pixelagent.PrivateModeTest.InMemorySharedPreferences
import com.personal.pixelagent.data.settings.PrivateSessionBounds
import com.personal.pixelagent.data.settings.SecureSettingsStore
import com.personal.pixelagent.network.JoanTransport
import com.personal.pixelagent.network.string
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class RecommendationFeedbackTest {
    private val settings = SecureSettingsStore(InMemorySharedPreferences()).apply { savePairing("host", "one") }
    private val other = sampleStory.copy(id = "news-bbbbbbbbbbbbbbbbbbbb", title = "Another article",
        reason = "Based on your conversations", url = "https://publisher.org/discussion")
    private val oldSocial = other.copy(id = "news-cccccccccccccccccccc", title = "Not a personal story")
    private var reads = 0
    private var refreshing = false
    private var cards = listOf(sampleStory, other)
    private val sent = mutableListOf<List<JsonObject>>()
    private fun ack(keys: List<String>) = buildJsonObject {
        put("ok", true)
        put("ack", Json.encodeToJsonElement(keys))
    }
    private var respond: suspend (List<String>) -> JsonObject = { ack(it) }
    private val transport = object : JoanTransport {
        override suspend fun request(op: String, body: JsonObject, id: String, onEvent: (JsonObject) -> Unit): JsonObject {
            assertEquals(JsonPrimitive(false), body["private"])
            if (op == "recommendations") {
                reads++
                assertEquals(JsonPrimitive(3), body["version"])
                return buildJsonObject {
                    put("status", if (cards.isEmpty()) "empty" else "ready")
                    put("cards", Json.encodeToJsonElement(cards))
                    put("refreshing", refreshing)
                    // A legacy/proxied response must never backfill from a public list.
                    put("social_status", "ready")
                    put("social", Json.encodeToJsonElement(listOf(oldSocial)))
                }
            }
            assertEquals("recommendation_feedback", op)
            assertEquals(setOf("events", "private"), body.keys)
            val events = body.getValue("events").jsonArray.map { it.jsonObject }
            assertTrue(events.size in 1..64)
            events.forEach {
                assertEquals(setOf("id", "event", "key"), it.keys)
                assertEquals(it.string("key"), UUID.fromString(it.string("key")).toString())
            }
            sent.add(events)
            return respond(events.map { it.string("key") })
        }
    }
    private fun feed() = RecommendationFeed(settings, transport) { 99L }
    private fun pending() = Json.parseToJsonElement(settings.pickLibrary()!!).jsonObject["pending"]
        ?.jsonArray.orEmpty().map { it.jsonObject }

    @Test fun oldBookmarksAndHidesMigrateOnceAndKeepTheirIdsAcrossUncertainReplies() = runBlocking {
        settings.savePickLibrary("one", buildJsonObject {
            put("saved", Json.encodeToJsonElement(listOf(sampleStory)))
            put("hidden", Json.encodeToJsonElement(listOf(other.id)))
        }.toString())
        val old = feed()
        old.refresh(false)
        assertEquals(listOf(sampleStory), old.state.value.saved)
        val original = pending()
        assertEquals(listOf("save", "hide"), original.map { it.string("event") })
        assertEquals(listOf(sampleStory.id, other.id), original.map { it.string("id") })
        respond = { throw IOException("lost reply") }
        old.flushFeedback()
        val restored = feed()
        restored.refresh(true)
        assertEquals(listOf(sampleStory), restored.state.value.items)
        respond = { ack(listOf("unknown", it.first())) }
        restored.flushFeedback()
        assertEquals(listOf(original, original), sent)
        assertEquals(original.drop(1), pending())
        respond = { ack(it) }
        restored.flushFeedback()
        assertEquals(original.drop(1), sent.last())
        val again = feed()
        again.refresh(true)
        again.flushFeedback()
        assertEquals(3, sent.size)
        assertTrue(pending().isEmpty())
    }

    @Test fun inFlightAcknowledgementCannotEraseANewActionOrReorderIt() = runBlocking {
        val feed = feed()
        feed.refresh(true)
        feed.opened(other)
        val started = CompletableDeferred<Unit>()
        val finish = CompletableDeferred<Unit>()
        respond = { keys ->
            if (sent.size == 1) {
                started.complete(Unit)
                finish.await()
                ack(keys + pending().last().string("key"))
            } else ack(keys)
        }
        val sending = launch { feed.flushFeedback() }
        started.await()
        feed.toggleSave(other)
        feed.hide(other) // saved items cannot be hidden
        feed.toggleSave(other)
        feed.hide(other)
        feed.unhide(other)
        finish.complete(Unit)
        sending.join()
        assertEquals(listOf("open", "save", "unsave", "hide", "unhide"), sent.flatten().map { it.string("event") })
        assertEquals(listOf(1, 4), sent.map { it.size })
        assertEquals(5, sent.flatten().map { it.string("key") }.distinct().size)
        assertTrue(pending().isEmpty())
    }

    @Test fun appWorkerFlushesOnReconnectAndKeepsInvalidAcknowledgementsForRetry() = runBlocking {
        val feed = feed()
        feed.refresh(true)
        repeat(65) { feed.opened(sampleStory) }
        val original = pending()
        respond = { buildJsonObject { put("ok", false); put("ack", Json.encodeToJsonElement(it)) } }
        feed.flushFeedback()
        respond = { ack(listOf("bogus")) }
        feed.flushFeedback()
        assertEquals(original, pending())
        sent.clear()
        val connected = MutableStateFlow("Offline")
        val worker = launch { feed.runSync(connected) }
        val drained = CompletableDeferred<Unit>()
        respond = { if (sent.size == 2) drained.complete(Unit); ack(it) }
        yield()
        assertTrue(sent.isEmpty())
        connected.value = "Connected"
        withTimeout(2_000) { drained.await() }
        assertEquals(listOf(64, 1), sent.map { it.size })
        assertEquals(original, sent.flatten())
        assertTrue(pending().isEmpty())
        worker.cancelAndJoin()
    }

    @Test fun privateModeAndPairingChangesDiscardLateReplies() = runBlocking {
        val feed = feed()
        feed.refresh(true)
        feed.opened(sampleStory)
        val original = pending()
        respond = {
            settings.enterPrivateMode(PrivateSessionBounds(0, 0, 0))
            ack(it)
        }
        feed.flushFeedback()
        feed.opened(sampleStory)
        feed.flushFeedback()
        assertEquals(1, sent.size)
        assertEquals(original, pending())
        settings.exitPrivateModeAndConsumeBounds()
        respond = {
            settings.savePairing("host", "two")
            ack(it)
        }
        feed.flushFeedback()
        feed.flushFeedback()
        assertEquals(2, sent.size)
        assertEquals(original, sent.last())
        assertNull(settings.pickLibrary())
    }

    @Test fun pollingPreservesReadingOrderUntilExplicitRefreshAndIgnoresSocial() = runTest {
        val feed = feed()
        refreshing = true
        feed.refresh(true)
        assertEquals(cards, feed.state.value.items)
        assertFalse(feed.state.value.loading)
        assertTrue(feed.state.value.refreshing)
        feed.pollRefresh()
        assertEquals(5, reads)
        assertFalse(feed.state.value.refreshing)
        feed.refresh(true, force = true)
        refreshing = false
        val fresh = sampleStory.copy(id = "news-44444444444444444444", title = "New story")
        cards = listOf(fresh, other, sampleStory)
        feed.pollRefresh()
        assertEquals(7, reads)
        assertEquals(listOf(sampleStory, other, fresh), feed.state.value.items)
        feed.refresh(true, force = true)
        assertEquals(cards, feed.state.value.items)
        cards = emptyList()
        feed.refresh(true, force = true)
        assertEquals("empty", feed.state.value.status)
        assertTrue(feed.state.value.items.isEmpty())
        feed.opened(oldSocial)
        feed.toggleSave(oldSocial)
        feed.flushFeedback()
        assertTrue(sent.isEmpty())
    }

    @Test fun existingBookmarksStayReadableEvenIfTheyWereOriginallyFromPublicDiscussions() = runBlocking {
        settings.savePickLibrary("one", buildJsonObject {
            put("saved", Json.encodeToJsonElement(listOf(oldSocial)))
            put("migrated", true)
        }.toString())
        val feed = feed()
        feed.refresh(true)
        assertEquals(listOf(oldSocial), feed.state.value.saved)
        assertEquals(cards, feed.state.value.items)
        feed.flushFeedback()
        assertTrue(sent.isEmpty())
    }
}
