package com.personal.pixelagent.network

import com.personal.pixelagent.data.settings.SecureSettingsStore
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.*
import okio.ByteString.Companion.encodeUtf8

internal fun siteStatus(status: String, fields: JsonObjectBuilder.() -> Unit = {}) =
    buildJsonObject { put("status", status); fields() }

internal fun siteDigest(vararg parts: String) =
    parts.joinToString("") { it.length.toString() + ":" + it }.encodeUtf8().sha256().hex()

internal val SITE_ID = Regex("[a-zA-Z0-9_-]{1,128}")

@Serializable
internal data class WebsiteRoute(
    val thread: String, val app: String, val packageName: String, val shortcut: String,
    val person: String, val contactRef: String, val phone: String, val sender: String,
    val sites: Map<String, Long> = emptyMap()
) {
    val id: String get() = siteDigest(thread, contactRef, phone)

    fun verifies(directory: List<TextContact>): Boolean {
        val people = TextContact.distinctPeople(directory, contactRef)
        val exact = people.singleOrNull { it.ref == contactRef } ?: return false
        return person == exact.name && phone in exact.phones &&
            people.none { it !== exact && phone in it.phones }
    }
}

@Serializable
internal data class SiteQuestion(
    val decision: String, val route: String, val site: String, val summary: String, val question: String,
    val checkThread: Boolean = false, val receipt: String = "", val outcome: String = ""
)

@Serializable
internal data class SiteMessage(val route: String, val text: String, val at: Long, val role: String) {
    val id get() = siteDigest(route, role, text, at.toString())
    fun event() = buildJsonObject {
        put("event", "message"); put("route", route); put("message_id", id)
        put("text", text); put("at", at / 1000.0); put("role", role)
    }
}

// Jetson owns long-term history. The encrypted local journal only holds authorization,
// pending captures, duplicate protection and outstanding decisions. No notification tokens.
@Serializable
internal data class SiteJournal(
    val routes: Map<String, WebsiteRoute> = emptyMap(),
    val questions: Map<String, SiteQuestion> = emptyMap(),
    val outbox: List<SiteMessage> = emptyList(),
    val seen: List<String> = emptyList(),
    val sent: Map<String, String> = emptyMap(),
    val echoes: Map<String, Long> = emptyMap()
) {
    fun capture(messages: List<SiteMessage>): SiteJournal {
        val fresh = messages.distinctBy { it.id }.filter { event ->
            val started = routes[event.route]?.sites?.values?.minOrNull() ?: return@filter false
            if (event.role == "owner") {
                val echoed = echoes[siteDigest(event.route, event.text)]
                if (event.text.startsWith("🤖 Joan") ||
                    echoed != null && kotlin.math.abs(event.at - echoed) < 120_000) return@filter false
            }
            event.at >= started && event.id !in seen && outbox.none { it.id == event.id }
        }
        if (fresh.isEmpty()) return this
        check(outbox.size + fresh.size <= 300)
        return copy(outbox = outbox + fresh, seen = (seen + fresh.map { it.id }).takeLast(1024))
    }

    fun unwatch(route: String, site: String): SiteJournal {
        val link = routes[route] ?: return this
        val rest = link.sites - site
        return copy(
            routes = routes + (route to link.copy(sites = rest)),
            questions = questions.filterValues { it.route != route || it.site != site },
            outbox = if (rest.isEmpty()) outbox.filterNot { it.route == route } else outbox
        )
    }

    fun claim(key: String, route: String, words: String, now: Long): SiteJournal {
        check(key !in sent)
        // Persist uncertainty BEFORE crossing the process boundary. Failure or a crash
        // between send() and our final receipt can never authorize a second send.
        return copy(
            sent = sent + (key to "unknown"),
            echoes = echoes.filterValues { it >= now - 120_000 } + (siteDigest(route, words) to now)
        )
    }
}

internal class SiteStore(private val settings: SecureSettingsStore) {
    val journal = MutableStateFlow(SiteJournal())
    @Volatile var active: String? = null
        private set

    @Synchronized fun load() {
        val (grant, data) = synchronized(settings) {
            val grant = settings.websiteGrant()
            grant to grant?.let(settings::websiteData)
        }
        journal.value = data?.let { Json.decodeFromString<SiteJournal>(it) } ?: SiteJournal()
        active = grant
    }

    fun valid(grant: String) = active == grant && settings.websiteGrant() == grant

    @Synchronized fun edit(grant: String, change: (SiteJournal) -> SiteJournal) {
        check(valid(grant))
        val next = change(journal.value)
        if (next === journal.value) return
        settings.saveWebsiteData(grant, Json.encodeToString(next))
        journal.value = next
    }
}

internal fun eligibleSMS(purpose: String, status: String, verified: Boolean) =
    purpose == "done" && status == "unsent" && verified

internal fun validSiteAnswer(choice: String, text: String, mode: String) =
    choice in setOf("approve", "deny", "revise") && mode in setOf("already", "reply") &&
        text.length <= 900 && (text.isNotBlank() || mode == "already" && choice != "revise")
