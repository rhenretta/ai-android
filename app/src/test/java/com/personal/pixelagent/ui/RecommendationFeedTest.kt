package com.personal.pixelagent.ui

import com.personal.pixelagent.PrivateModeTest.InMemorySharedPreferences
import com.personal.pixelagent.data.settings.PrivateSessionBounds
import com.personal.pixelagent.data.settings.SecureSettingsStore
import com.personal.pixelagent.network.DeviceLockedException
import com.personal.pixelagent.network.JoanTransport
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal val sampleStory = Pick(
    "news-01234567890123456789", "The new observatory", "The telescope will map nearby stars.",
    "https://www.publisher.org/science/story", "Astronomy", "2026-12-18", true
)

class RecommendationFeedTest {
    private val settings = SecureSettingsStore(InMemorySharedPreferences()).apply { savePairing("host", "one") }
    private var reads = 0
    private val other = sampleStory.copy(id = "news-11111111111111111111", title = "Mars", url = "https://publisher.org/mars")
    private var response = buildJsonObject {
        put("status", "ready")
        put("cards", Json.encodeToJsonElement(listOf(sampleStory, other, other, other.copy(
            id = "news-22222222222222222222", url = "http://local.invalid"
        ))))
    }
    private val pending = CompletableDeferred<Unit>()
    private var waitFor: CompletableDeferred<Unit>? = null
    private var failure: Exception? = null
    private val transport = object : JoanTransport {
        override suspend fun request(op: String, body: JsonObject, id: String, onEvent: (JsonObject) -> Unit): JsonObject {
            assertEquals("recommendations", op)
            assertEquals(buildJsonObject { put("private", false); put("version", 3) }, body)
            reads++
            pending.complete(Unit)
            waitFor?.await()
            failure?.let { throw it }
            return response
        }
    }

    @Test fun bookmarksSurviveOfflineAndHideIsReversible() = runBlocking {
        val feed = RecommendationFeed(settings, transport)
        feed.refresh(true)
        assertEquals(listOf(sampleStory, other), feed.state.value.items)
        feed.refresh(true)
        assertEquals(1, reads)
        feed.toggleSave(sampleStory)
        feed.hide(other)
        assertEquals(listOf(sampleStory), feed.state.value.items)
        val reopened = RecommendationFeed(settings, transport)
        reopened.refresh(false)
        assertEquals(listOf(sampleStory), reopened.state.value.saved)
        assertTrue(reopened.state.value.items.isEmpty())
        assertEquals(1, reads)
        reopened.refresh(true)
        assertEquals(listOf(sampleStory), reopened.state.value.items)
        reopened.unhide(other)
        assertEquals(listOf(sampleStory, other), reopened.state.value.items)
        reopened.toggleSave(sampleStory)
        assertTrue(reopened.state.value.saved.isEmpty())
        response = buildJsonObject { put("status", "paused"); putJsonArray("cards") {} }
        reopened.refresh(true, force = true)
        assertEquals("paused", reopened.state.value.status)
        assertTrue(reopened.state.value.items.isEmpty())
    }

    @Test fun lockRaceKeepsStoriesAndUnlockBypassesFreshCacheOnce() = runBlocking {
        val feed = RecommendationFeed(settings, transport) { 10L }
        feed.refresh(true)
        val previous = feed.state.value
        failure = DeviceLockedException()
        assertTrue(runCatching { feed.refresh(true, force = true) }.exceptionOrNull() is DeviceLockedException)
        assertEquals(previous, feed.state.value)
        failure = null
        response = buildJsonObject {
            put("status", "ready")
            put("cards", Json.encodeToJsonElement(listOf(other)))
        }
        feed.invalidateOnUnlock()
        assertEquals(2, reads)
        feed.refresh(true)
        feed.refresh(true)
        assertEquals(3, reads)
        assertEquals(listOf(other), feed.state.value.items)
        failure = java.io.IOException("offline")
        feed.refresh(true, force = true)
        assertEquals("error", feed.state.value.status)
    }

    @Test fun delayedFeedCannotCrossPairingsOrPrivateMode() = runBlocking {
        val feed = RecommendationFeed(settings, transport)
        waitFor = CompletableDeferred()
        val job = launch { feed.refresh(true) }
        pending.await()
        assertTrue(feed.state.value.loading)
        settings.enterPrivateMode(PrivateSessionBounds(0, 0, 0))
        waitFor!!.complete(Unit)
        job.join()
        assertEquals(PicksState(), feed.state.value)
        feed.refresh(true)
        assertEquals(1, reads)
        settings.exitPrivateModeAndConsumeBounds()
        feed.refresh(true)
        feed.toggleSave(sampleStory)
        assertEquals(1, feed.state.value.saved.size)
        settings.savePairing(null, null)
        settings.savePairing("host", "two")
        feed.refresh(false)
        assertTrue(feed.state.value.saved.isEmpty())
        assertTrue(feed.state.value.items.isEmpty())
    }

    @Test fun rejectsNonPublisherLinks() {
        assertEquals("publisher.org", sampleStory.source)
        assertTrue(sampleStory.valid())
        for (url in listOf("javascript:foo", "https://localhost/test", "https://127.0.0.1/",
            "https://user@site.org/page", "https://foo.lan/private", "https://host.org:5555/article",
            "intent://publisher.org/", "http://publisher.org/article")) {
            assertFalse(sampleStory.copy(url = url).valid())
        }
    }
}
