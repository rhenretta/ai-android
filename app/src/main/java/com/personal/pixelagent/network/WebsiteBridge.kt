package com.personal.pixelagent.network

import android.app.KeyguardManager
import android.content.Context
import android.net.Uri
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.Telephony.Sms
import com.personal.pixelagent.data.local.AgentDao
import com.personal.pixelagent.data.local.TriageTier
import com.personal.pixelagent.data.settings.SecureSettingsStore
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.json.*
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap

internal class WebsiteBridge(
    private val context: Context,
    private val settings: SecureSettingsStore,
    private val joan: JoanTransport,
    private val connection: StateFlow<String>,
    private val contacts: HomeTextSearch,
    private val dao: AgentDao,
    private val scope: CoroutineScope
) {
    val store = SiteStore(settings)
    val inbox = WebsiteInbox(context, store, contacts.linkedHistory)
    private val wake = Channel<Unit>(Channel.CONFLATED)
    private val disableLock = Mutex()
    private val pending = ConcurrentHashMap.newKeySet<String>()

    init {
        scope.launch(Dispatchers.IO) {
            settings.state.map { it.websiteRequests }.distinctUntilChanged().collect { enabled ->
                store.load()
                withContext(Dispatchers.Main) {
                    if (enabled) inbox.refresh() else inbox.clear()
                }
                wake.trySend(Unit)
            }
        }
        scope.launch(Dispatchers.IO) {
            store.journal.map { it.questions }.distinctUntilChanged().collect { questions ->
                runCatching { showSiteQuestions(context, questions) }
            }
        }
        scope.launch(Dispatchers.IO) {
            for (capture in inbox.captures) {
                val (grant, _, messages) = capture
                if (!store.valid(grant)) continue
                runCatching {
                    val readable = messages.filter { it.text.length <= 4096 }
                    store.edit(grant) { it.capture(readable) }
                    wake.trySend(Unit)
                    check(readable.size == messages.size)
                }.onFailure {
                    siteAlert(context, "Website message needs review", "Check the original conversation for missing details.")
                }
            }
        }
        scope.launch(Dispatchers.IO) {
            connection.collect { if (it == "Connected") wake.trySend(Unit) }
        }
        scope.launch(Dispatchers.IO) {
            val workers = Semaphore(4)
            val running = ConcurrentHashMap.newKeySet<String>()
            for (ignored in wake) {
                if (connection.value != "Connected") continue
                if (!sendDisable()) { retryLater(); continue }
                val grant = store.active ?: continue
                for (route in store.journal.value.outbox.map { it.route }.distinct()) {
                    if (!running.add(route)) continue
                    launch {
                        try {
                            workers.withPermit { deliver(grant, route) }
                        } catch (cancelled: CancellationException) {
                            throw cancelled
                        } catch (_: Exception) {
                            // Pending messages remain in the encrypted outbox for retry.
                        } finally {
                            running.remove(route)
                            if (store.journal.value.outbox.any { it.route == route }) retryLater()
                        }
                    }
                }
            }
        }
    }

    fun hasPendingWork() = pending.isNotEmpty() || store.journal.value.outbox.isNotEmpty()

    private fun retryLater() = scope.launch { delay(8000); wake.trySend(Unit) }

    private suspend fun deliver(grant: String, route: String) {
        val pairing = settings.pairing ?: return
        while (store.valid(grant)) {
            val journal = store.journal.value
            val message = journal.outbox.firstOrNull { it.route == route } ?: return
            val destination = journal.routes[route] ?: return
            if (destination.sites.isEmpty() || !destination.verifies(contacts.websiteContacts())) {
                // A route whose contact changed must not deliver these messages later.
                store.edit(grant) { it.copy(outbox = it.outbox.filterNot { m -> m.route == route }) }
                siteAlert(context, "Website contact changed", "Check the conversation and set up the contact again with Joan.")
                return
            }
            if (!store.valid(grant) || store.journal.value.routes[route] != destination) return
            val receipt = joan.requestForPairing(pairing, "site_event", message.event())
            when (receipt.string("status")) {
                "ok", "stale" -> store.edit(grant) { it.copy(outbox = it.outbox - message) }
                "invalid" -> {
                    siteAlert(context, "Website message unavailable", "Check the conversation for missing details.")
                    store.edit(grant) { it.copy(outbox = it.outbox - message) }
                }
                else -> return
            }
        }
    }

    suspend fun setEnabled(enabled: Boolean) {
        settings.enableWebsites(enabled)
        store.load()
        if (!enabled) wake.trySend(Unit)
    }

    suspend fun disableForUnpair() {
        if (settings.state.value.websiteRequests) setEnabled(false)
        if (connection.value == "Connected") withTimeoutOrNull(2000) { sendDisable() }
    }

    private suspend fun sendDisable(): Boolean {
        val ticket = settings.websiteDisableTicket() ?: return true
        val pairing = settings.pairing ?: return false
        return disableLock.withLock {
            try {
                if (settings.websiteDisableTicket() == ticket) {
                    val result = joan.requestForPairing(pairing, "site_event", buildJsonObject { put("event", "disable") })
                    if (result.string("status") == "ok") settings.ackWebsiteDisable(ticket)
                }
                settings.websiteDisableTicket() == null
            } catch (_: Exception) {
                false
            }
        }
    }

    suspend fun handle(grant: String, frame: JsonObject, valid: () -> Boolean): JsonObject {
        if (!valid() || !store.valid(grant) || settings.websiteDisableTicket() != null) return siteStatus("disabled")
        val site = frame.string("site").takeIf { it.length in 1..253 } ?: return siteStatus("unavailable")
        val id = frame.string("route")
        val action = frame.string("action")
        if (action == "resolve") return resolve(grant, frame.string("person"))
        if (action == "alert") {
            siteAlert(context, "Website update", frame.string("text").take(500))
            return siteStatus("ok")
        }
        val decision = frame.string("decision")
        if (action == "dismiss") {
            store.edit(grant) { it.copy(questions = it.questions - decision) }
            return siteStatus("ok")
        }
        if (action == "unwatch") {
            store.edit(grant) { it.unwatch(id, site) }
            inbox.endSetup(id)
            return siteStatus("ok")
        }
        val route = store.journal.value.routes[id] ?: return siteStatus("missing")
        if (!route.verifies(contacts.websiteContacts()) || !valid()) return siteStatus("unavailable")
        when (action) {
            "watch" -> {
                store.edit(grant) { data ->
                    val current = data.routes.getValue(id)
                    if (site in current.sites) data else data.copy(routes = data.routes +
                        (id to current.copy(sites = current.sites + (site to System.currentTimeMillis()))))
                }
                inbox.endSetup(id)
                val history = history(route, site)
                if (site !in store.journal.value.routes[id]?.sites.orEmpty()) return siteStatus("unavailable")
                return siteStatus("ok") { put("history", history) }
            }
            "notify" -> {
                val question = SiteQuestion(decision, id, site, frame.string("summary"), frame.string("question"),
                    frame["check_thread"] == JsonPrimitive(true))
                require(SITE_ID.matches(decision) && question.question.isNotBlank() && question.summary.isNotBlank())
                store.edit(grant) {
                    val previous = it.questions[decision]
                    if (previous != null) {
                        require(previous.route == id && previous.site == site &&
                            previous.question == question.question && previous.summary == question.summary)
                        if (question.checkThread && !previous.checkThread)
                            it.copy(questions = it.questions + (decision to question)) else it
                    } else it.copy(questions = it.questions + (decision to question))
                }
                return siteStatus("ok")
            }
            "send" -> {
                val purpose = frame.string("purpose")
                val text = frame.string("text")
                val key = frame.string("send_id")
                require(SITE_ID.matches(key) && text.startsWith("🤖 Joan · ") && text.length <= 910)
                require(purpose in setOf("setup", "approval", "started", "clarify", "done", "update"))
                if (purpose == "setup") inbox.expectSetup(route)
                if (purpose != "setup" && site !in route.sites) return siteStatus("unsent")
                return siteStatus(sendOnce(grant, route, key, purpose, text) {
                    valid() && (purpose == "setup" || site in store.journal.value.routes[id]?.sites.orEmpty())
                })
            }
            else -> return siteStatus("unavailable")
        }
    }

    private fun sendOnce(grant: String, route: WebsiteRoute, key: String, purpose: String, text: String,
                         valid: () -> Boolean): String {
        store.journal.value.sent[key]?.let { return it }
        store.edit(grant) { it.claim(key, route.id, text, System.currentTimeMillis()) }
        fun ready() = store.valid(grant) && valid() && store.journal.value.routes[route.id]?.thread == route.thread
        var result = inbox.reply(route, text, ::ready)
        if (eligibleSMS(purpose, result, ready())) result = inbox.sms(route.phone, text, ::ready)
        store.edit(grant) { it.copy(sent = if (result == "unsent") it.sent - key else it.sent + (key to result)) }
        return result
    }

    private suspend fun resolve(grant: String, person: String): JsonObject {
        require(person.isNotBlank() && person.length <= MAX_NAME)
        val people = TextContact.distinctPeople(contacts.websiteContacts(), "")
        val found = TextQuery(person, "", 0, 0, ZoneId.systemDefault(), false, 0, false, false, true)
            .findContact(people, contacts.phoneNumbers())
        val contact = found.person ?: return siteStatus(if (found.status == "ambiguous") "ambiguous" else "missing")
        if (!store.valid(grant)) return siteStatus("disabled")
        val paired = store.journal.value.routes.values.filter { it.contactRef == contact.ref }
        if (paired.size > 1) return siteStatus("ambiguous")
        val route = paired.singleOrNull() ?: run {
            val numbers = contacts.phoneNumbers()
            val matches = inbox.active.value.values.filter {
                inbox.isDefaultSms(it) && numbers.phone(it.address) in contact.phones
            }
            val candidate = matches.singleOrNull() ?: run {
                inbox.discover()
                return siteStatus(if (matches.isEmpty()) "missing" else "ambiguous")
            }
            link(grant, candidate, contact, checkNotNull(numbers.phone(candidate.address)))
        }
        if (!route.verifies(people)) return siteStatus("ambiguous")
        if (route.sites.isEmpty()) inbox.expectSetup(route)
        return siteStatus("ok") {
            put("route", route.id); put("person", route.person); put("app", route.app)
        }
    }

    suspend fun pairCandidate(grant: String, candidate: SiteCandidate, selected: Uri): WebsiteRoute {
        require(selected.authority == "com.android.contacts")
        val raw = context.contentResolver.query(selected,
            arrayOf(Phone.NUMBER, Phone.NORMALIZED_NUMBER), null, null, null)?.use {
            check(it.moveToFirst())
            it.getString(1) ?: it.getString(0)
        }
        val number = checkNotNull(contacts.phoneNumbers().phone(raw.orEmpty()))
        val directory = TextContact.distinctPeople(contacts.websiteContacts(), "")
        val person = directory.single { number in it.phones }
        if (candidate.address.isNotBlank()) check(contacts.phoneNumbers().phone(candidate.address) == number)
        check(person.name.length <= MAX_NAME && number.matches(Regex("\\+[1-9][0-9]{6,14}")))
        return link(grant, candidate, person, number)
    }

    private fun link(grant: String, candidate: SiteCandidate, contact: TextContact, phone: String): WebsiteRoute {
        check(inbox.active.value[candidate.key] == candidate)
        val app = runCatching {
            val manager = context.packageManager
            manager.getApplicationLabel(manager.getApplicationInfo(candidate.packageName, 0)).toString()
        }.getOrDefault(candidate.packageName)
        val route = WebsiteRoute(candidate.thread, app, candidate.packageName, candidate.shortcut,
            contact.name, contact.ref, phone, candidate.sender)
        store.edit(grant) { data ->
            check(data.routes.values.none { it.id != route.id &&
                (it.thread == route.thread || it.contactRef == contact.ref) })
            if (route.id in data.routes) data else data.copy(routes = data.routes + (route.id to route))
        }
        inbox.endDiscovery()
        inbox.expectSetup(route)
        return route
    }

    fun forgetInactiveLink(grant: String, route: String) {
        store.edit(grant) { data ->
            check(data.routes.getValue(route).sites.isEmpty() && data.questions.values.none { it.route == route })
            data.copy(routes = data.routes - route)
        }
        inbox.endSetup(route)
    }

    private suspend fun history(route: WebsiteRoute, site: String): JsonArray {
        val rows = mutableListOf<SiteMessage>()
        val clues = Regex("""(?i)\b(website|web ?page|homepage|checkout|booking page|online store|site update)\b""")
        fun include(text: String, at: Long, role: String) {
            if (role == "owner" && text.startsWith("🤖 Joan")) return
            if (text.length in 1..4096 && (text.contains(site, true) || clues.containsMatchIn(text)))
                rows.add(SiteMessage(route.id, text, at, role))
        }
        inbox.visibleHistory(route).forEach { include(it.text, it.at, it.role) }
        dao.getRecentThreadNotifications(route.packageName, "", route.shortcut, 2000)
            .filter { it.shortcutId == route.shortcut && it.sender == route.sender &&
                it.tier != TriageTier.SPAM && it.latestMessageAt != null }
            .forEach { include(it.body, it.latestMessageAt!!, "person") }
        if (route.packageName == Sms.getDefaultSmsPackage(context)) runCatching {
            context.contentResolver.query(Sms.CONTENT_URI, arrayOf(Sms.ADDRESS, Sms.BODY, Sms.DATE, Sms.TYPE),
                "type IN (?,?)", arrayOf(Sms.MESSAGE_TYPE_INBOX.toString(), Sms.MESSAGE_TYPE_SENT.toString()),
                "date DESC")?.use { cursor ->
                val numbers = contacts.phoneNumbers()
                while (cursor.moveToNext() && cursor.position < TEXT_SCAN_LIMIT) {
                    if (numbers.phone(cursor.getString(0).orEmpty()) == route.phone)
                        include(cursor.getString(1).orEmpty(), cursor.getLong(2),
                            if (cursor.getInt(3) == Sms.MESSAGE_TYPE_INBOX) "person" else "owner")
                }
            }
        }
        return buildJsonArray {
            rows.distinctBy { it.id }.sortedBy { it.at }.takeLast(120).forEach { m ->
                addJsonObject { put("role", m.role); put("text", m.text); put("at", m.at / 1000.0) }
            }
        }
    }

    /** Starts only from a fresh on-device authentication. The operation survives
     * activity recreation. Both reply paths race for the same single-use decision. */
    fun decide(grant: String, question: SiteQuestion, choice: String, text: String, mode: String) =
        scope.async(Dispatchers.IO) {
            val id = question.decision
            if (!pending.add(id)) return@async "This decision is already in progress."
            try {
                check(validSiteAnswer(choice, text, mode) && (!question.checkThread || mode == "already"))
                val route = store.journal.value.routes.getValue(question.route)
                val pairing = checkNotNull(settings.pairing)
                fun valid() = store.valid(grant) && settings.pairing == pairing &&
                    !context.getSystemService(KeyguardManager::class.java).isDeviceLocked &&
                    id in store.journal.value.questions
                fun update(next: SiteQuestion?) {
                    store.edit(grant) { data ->
                        if (id !in data.questions) data else data.copy(questions =
                            if (next == null) data.questions - id else data.questions + (id to next))
                    }
                }
                check(valid() && store.journal.value.questions[id] == question)
                if (!route.verifies(contacts.websiteContacts())) return@async "Contact changed. Check the linked conversation."
                if (!valid()) return@async "This decision is no longer available."
                val reserve = joan.requestForPairing(pairing, "site_event", buildJsonObject {
                    put("event", "reserve"); put("decision", id); put("route", question.route)
                    put("choice", choice); put("mode", mode); put("text", text)
                })
                when (reserve.string("status")) {
                    "ok" -> Unit
                    "stale" -> return@async "This decision changed or is already in progress. Check Joan’s latest question."
                    else -> return@async "Joan couldn’t reserve that decision. No reply sent."
                }
                val receipt = reserve.string("receipt").also { require(SITE_ID.matches(it)) }
                val held = question.copy(checkThread = true, receipt = receipt, outcome = "unknown")
                update(held)
                if (!valid()) return@async "Decision paused. Check the conversation."
                val outcome = if (mode == "already") "already" else
                    sendOnce(grant, route, "owner-$id", "owner", text, ::valid)
                update(held.copy(outcome = outcome))
                val confirmed = joan.requestForPairing(pairing, "site_event", buildJsonObject {
                    put("event", "confirm"); put("route", question.route); put("decision", id)
                    put("receipt", receipt); put("outcome", outcome)
                })
                if (confirmed.string("status") != "ok") return@async "Unconfirmed. Check the thread before taking further action."
                when (outcome) {
                    "submitted", "already" -> {
                        update(null)
                        if (outcome == "already") "Decision recorded. No duplicate reply sent."
                        else "Decision recorded. Reply submitted, delivery unconfirmed."
                    }
                    else -> {
                        update(question.copy(checkThread = true))
                        if (outcome == "unsent") "No reply sent. Reply in the original app, then choose I already replied."
                        else "Check the conversation. Delivery is uncertain and the change is on hold."
                    }
                }
            } catch (_: Exception) {
                "Joan couldn’t confirm the outcome. Check the thread before replying again."
            } finally {
                pending.remove(id)
            }
        }
}
