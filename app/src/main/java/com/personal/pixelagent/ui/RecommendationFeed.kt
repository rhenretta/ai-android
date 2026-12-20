package com.personal.pixelagent.ui

import android.os.SystemClock
import com.personal.pixelagent.data.settings.SecureSettingsStore
import com.personal.pixelagent.network.DeviceLockedException
import com.personal.pixelagent.network.JoanTransport
import com.personal.pixelagent.network.string
import java.time.LocalDate
import java.util.UUID
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

private val storyId = Regex("news-[0-9a-f]{20}")
private const val MAX_PENDING = 512
private const val BATCH_SIZE = 64

@Serializable
internal data class Pick(
    val id: String, val title: String, val summary: String, val url: String,
    val topic: String, val published: String, val followed: Boolean, val reason: String = ""
) {
    val source: String get() = url.toHttpUrlOrNull()?.host.orEmpty().removePrefix("www.")

    fun valid(): Boolean {
        if (!id.matches(storyId) || title.isBlank() || title.length > 180 || reason.length > 150 ||
            summary.isBlank() || summary.length > 260 || topic.length > 70 ||
            published.length != 10 ||
            runCatching { LocalDate.parse(published) }.isFailure) return false
        if (!url.startsWith("https://") || url.length > 2000 ||
            url.any { it == '\\' || it.isWhitespace() || it.isISOControl() }) return false
        val link = url.toHttpUrlOrNull() ?: return false
        return link.isHttps && link.port == 443 && link.username.isEmpty() && link.password.isEmpty() &&
            link.host.matches(Regex("""(?:[a-z0-9-]+\.)+[a-z]{2,63}""")) &&
            link.host.substringAfterLast('.') !in setOf("local", "lan", "internal", "localhost", "home", "onion")
    }
}

internal data class PicksState(
    val items: List<Pick> = emptyList(), val saved: List<Pick> = emptyList(),
    val loading: Boolean = false, val status: String = "empty",
    val refreshing: Boolean = false
)

@Serializable
private data class Feedback(val id: String, val event: String, val key: String)

@Serializable
private data class Library(
    val saved: List<Pick> = emptyList(),
    val hidden: List<String> = emptyList(),
    val pending: List<Feedback> = emptyList(),
    val migrated: Boolean = false
)

/** All state changes run on Main. Reads and the single feedback worker suspend independently. */
internal class RecommendationFeed(
    private val settings: SecureSettingsStore, private val transport: JoanTransport,
    private val clock: () -> Long = SystemClock::elapsedRealtime
) {
    private val current = MutableStateFlow(PicksState())
    val state = current.asStateFlow()
    private var owner: String? = null
    private var library = Library()
    private var loaded = false
    private val loadingLibrary = Mutex()
    private val syncRequests = Channel<Unit>(Channel.CONFLATED)
    private val json = Json { ignoreUnknownKeys = true }
    private var ranked = emptyList<Pick>()
    private var refreshing = false
    private var status = "empty"
    private var refreshedAt: Long? = null
    private var generation = 0L
    private var session = 0L

    fun invalidateOnUnlock() {
        refreshedAt = null
    }

    fun reset() {
        generation++
        session++
        owner = null
        library = Library()
        loaded = false
        ranked = emptyList()
        refreshing = false
        status = "empty"
        refreshedAt = null
        current.value = PicksState()
    }

    private fun publish(loading: Boolean = current.value.loading) {
        val visible = ranked.filterNot { it.id in library.hidden }
        current.value = PicksState(
            visible, library.saved, loading,
            if (status == "ready" && visible.isEmpty()) "hidden" else status,
            refreshing
        )
    }

    private fun identity(): String? {
        val pairing = settings.pairing?.takeUnless { settings.isPrivateModeActive() }
        if (owner != pairing) {
            reset()
            owner = pairing
        }
        return pairing
    }

    private fun active(pairing: String, version: Long) =
        version == session && owner == pairing && settings.pairing == pairing && !settings.isPrivateModeActive()

    private suspend fun load(pairing: String, version: Long): Boolean = loadingLibrary.withLock {
        if (!active(pairing, version)) return@withLock false
        if (!loaded) {
            val stored = withContext(Dispatchers.IO) {
                settings.pickLibrary()?.let { json.decodeFromString<Library>(it) } ?: Library()
            }
            if (!active(pairing, version)) return@withLock false
            library = stored.copy(
                saved = stored.saved.filter(Pick::valid).distinctBy(Pick::id),
                hidden = stored.hidden.filter(storyId::matches).distinct().takeLast(128),
                pending = stored.pending.takeLast(MAX_PENDING)
            )
            loaded = true
        }
        true
    }

    private fun event(id: String, action: String) = Feedback(id, action, UUID.randomUUID().toString())

    // Version 1 stored bookmarks and hidden IDs locally. Record their migration and
    // exact event keys together, so an interrupted upgrade never invents new keys.
    private fun migrateLibrary() {
        if (library.migrated) return
        val previous = library.saved.asReversed().map { event(it.id, "save") } +
            library.hidden.map { event(it, "hide") }
        val next = library.copy(migrated = true, pending = (previous + library.pending).takeLast(MAX_PENDING))
        if (previous.isEmpty()) library = next
        else if (update(next)) requestSync()
    }

    private fun cards(result: JsonObject): List<Pick> =
        (result["cards"] as? JsonArray).orEmpty().take(32).mapNotNull { raw ->
            runCatching { json.decodeFromJsonElement<Pick>(raw) }.getOrNull()?.takeIf(Pick::valid)
        }.distinctBy(Pick::id)

    suspend fun refresh(connected: Boolean, force: Boolean = false, poll: Boolean = false) {
        val pairing = identity() ?: return
        if (!force && !poll && connected && status !in setOf("offline", "error") &&
            refreshedAt?.let { clock() - it < 300_000 } == true) return
        val version = session
        val ticket = ++generation
        fun valid() = ticket == generation && active(pairing, version)
        publish(loading = !poll)
        try {
            if (!load(pairing, version) || !valid()) return
            migrateLibrary()
            if (!connected) {
                status = "offline"
                refreshing = false
                return
            }
            publish(loading = !poll)
            val result = transport.requestForPairing(pairing, "recommendations", buildJsonObject {
                put("private", false)
                put("version", 3)
            })
            if (!valid()) return
            val picks = cards(result)
            status = when (val incoming = result.string("status")) {
                "ready" -> if (picks.isEmpty()) "empty" else "ready"
                "paused", "learning", "researching", "unavailable", "empty" -> incoming
                else -> "error"
            }
            refreshing = result["refreshing"] == JsonPrimitive(true) && status !in setOf("paused", "unavailable", "error")
            ranked = when {
                status != "ready" -> emptyList()
                // While reading, retain the position of surviving stories and add
                // fresh matches below them. An explicit refresh uses Joan's order.
                poll -> {
                    val remaining = picks.associateByTo(linkedMapOf()) { it.id }
                    ranked.mapNotNull { remaining.remove(it.id) } + remaining.values
                }
                else -> picks
            }
            refreshedAt = clock()
        } catch (locked: DeviceLockedException) {
            // Keep the existing stories and let the foreground loop wait for unlock.
            if (valid()) refreshing = false
            throw locked
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            if (valid()) {
                if (!poll || ranked.isEmpty()) status = "error"
                refreshing = false
            }
        } finally {
            if (ticket == generation) {
                if (valid()) publish(loading = false) else reset()
            }
        }
    }

    // Only the resumed For You screen calls this. Cached stories are usable
    // while the Jetson finishes its current research pass.
    suspend fun pollRefresh() {
        for (delayMs in listOf(1_000L, 2_000L, 3_000L, 5_000L)) {
            if (!refreshing) return
            val ticket = generation
            delay(delayMs)
            if (ticket != generation || !refreshing) return
            refresh(connected = true, poll = true)
        }
        if (refreshing) {
            refreshing = false
            if (ranked.isEmpty()) status = "delayed"
            publish()
        }
    }

    private fun update(next: Library): Boolean {
        val pairing = owner ?: return false
        if (!loaded || !active(pairing, session) || !settings.savePickLibrary(pairing, Json.encodeToString(next))) {
            return false
        }
        library = next
        publish()
        return true
    }

    private fun record(pick: Pick, action: String, next: Library = library) {
        val pending = (next.pending + event(pick.id, action)).takeLast(MAX_PENDING)
        if (update(next.copy(pending = pending))) requestSync()
    }

    private fun visible(pick: Pick) = pick in current.value.items

    fun opened(pick: Pick) {
        if (visible(pick) || pick in library.saved) record(pick, "open")
    }

    fun toggleSave(pick: Pick) {
        val saved = library.saved
        if (saved.any { it.id == pick.id }) {
            record(pick, "unsave", library.copy(saved = saved.filterNot { it.id == pick.id }))
        } else if (visible(pick)) {
            record(pick, "save", library.copy(saved = listOf(pick) + saved))
        }
    }

    fun hide(pick: Pick) {
        if (!visible(pick) || library.saved.any { it.id == pick.id }) return
        record(pick, "hide", library.copy(hidden = (library.hidden + pick.id).takeLast(128)))
    }

    fun unhide(pick: Pick) {
        if (pick.id in library.hidden) record(pick, "unhide", library.copy(hidden = library.hidden - pick.id))
    }

    fun requestSync() {
        if (!loaded || library.pending.isNotEmpty()) syncRequests.trySend(Unit)
    }

    // Runs in application scope so the publisher opening over the activity
    // does not cancel an accepted event. The queue contains data, never intents.
    suspend fun runSync(connection: StateFlow<String>) = coroutineScope {
        launch {
            combine(settings.state, connection) { prefs, link ->
                (prefs.isPaired && !prefs.privateModeActive) to (link == "Connected")
            }.distinctUntilChanged().collect { (enabled, connected) ->
                if (!enabled) reset() else if (connected) requestSync()
            }
        }
        for (signal in syncRequests) {
            if (connection.value == "Connected") flushFeedback()
        }
    }

    internal suspend fun flushFeedback() {
        val pairing = identity() ?: return
        val version = session
        try {
            if (!load(pairing, version)) return
            while (active(pairing, version) && library.pending.isNotEmpty()) {
                val batch = library.pending.take(BATCH_SIZE)
                val result = transport.requestForPairing(pairing, "recommendation_feedback", buildJsonObject {
                    put("private", false)
                    put("events", Json.encodeToJsonElement(batch))
                })
                if (!active(pairing, version) || result["ok"] != JsonPrimitive(true)) return
                val ack = (result["ack"] as? JsonArray)?.mapNotNull { (it as? JsonPrimitive)?.contentOrNull }
                    ?.toSet() ?: return
                // Re-read the current queue. A bookmark or undo may have arrived
                // during the request. A reply cannot acknowledge an unsent event.
                val accepted = batch.map { it.key }.filterTo(mutableSetOf()) { it in ack }
                if (accepted.isEmpty()) return
                if (!update(library.copy(pending = library.pending.filterNot { it.key in accepted }))) return
                // Pick up reranking on the next visit without moving a story mid-read.
                refreshedAt = null
                if (accepted.size != batch.size) return
            }
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            // Retry the original event IDs on reconnect, next resume or next action.
        }
    }
}
