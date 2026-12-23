package com.personal.pixelagent.network

import android.Manifest
import android.app.Application
import android.app.Notification
import android.app.PendingIntent
import android.app.Person
import android.app.RemoteInput
import android.content.ContentProvider
import android.content.ContentValues
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.database.MatrixCursor
import android.net.Uri
import android.os.Process
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.Data
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import com.personal.pixelagent.PrivateModeTest
import com.personal.pixelagent.data.local.MemoryCategory
import com.personal.pixelagent.data.local.MemoryEntity
import com.personal.pixelagent.data.local.NotificationRecordEntity
import com.personal.pixelagent.data.local.TriageTier
import com.personal.pixelagent.data.settings.SecureSettingsStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.json.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class WebsiteBridgeTest {
    private val app get() = RuntimeEnvironment.getApplication()
    private val phone = "+12025550112"
    private val settings = SecureSettingsStore(PrivateModeTest.InMemorySharedPreferences())
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val grant get() = checkNotNull(settings.websiteGrant())
    private val dao = PrivateModeTest.InMemoryAgentDao()
    private val history = LinkedTextHistory(settings, dao)
    private val person = TextContact("key", "Casey Bell", mutableSetOf(phone))
    private val route = WebsiteRoute("thread", "Messages", "chat", "shortcut", person.name, person.ref, phone, person.name)
    private val connection = MutableStateFlow("Offline")
    private val events = CopyOnWriteArrayList<JsonObject>()
    private lateinit var bridge: WebsiteBridge
    private var gate: CompletableDeferred<Unit>? = null
    private val transport = object : JoanTransport {
        override suspend fun request(op: String, body: JsonObject, id: String, onEvent: (JsonObject) -> Unit): JsonObject {
            assertEquals("site_event", op)
            events += body
            gate?.await()
            return siteStatus("ok") { put("receipt", "abc123") }
        }
    }

    private inner class Directory : ContentProvider() {
        override fun onCreate() = true
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri = error("read only")
        override fun delete(uri: Uri, where: String?, args: Array<out String>?): Int = error("read only")
        override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<out String>?): Int = error("read only")
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                           args: Array<out String>?, order: String?) = MatrixCursor(requireNotNull(projection)).apply {
            assertEquals(Data.CONTENT_URI, uri)
            addRow(arrayOf(1, "key", person.name, Phone.CONTENT_ITEM_TYPE, phone, phone))
        }
    }

    @Before fun setup() {
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS)
        ShadowContentResolver.registerProviderInternal(Data.CONTENT_URI.authority, Directory())
        settings.savePairing("phone", "pair")
        settings.enableWebsites(true)
        history.start(scope)
        bridge = WebsiteBridge(app, settings, transport, connection, HomeTextSearch(app, dao, linkedHistory = history), dao, scope)
        bridge.store.load()
        bridge.store.edit(grant) { it.copy(routes = mapOf(route.id to route)) }
    }

    @After fun cleanup() { scope.cancel() }

    private suspend fun action(name: String, extra: JsonObjectBuilder.() -> Unit = {}) =
        bridge.handle(grant, buildJsonObject {
            put("action", name); put("site", "Pottery"); put("route", route.id); extra()
        }) { true }

    private suspend fun notifyOwner(): SiteQuestion {
        val result = action("notify") {
            put("decision", "d1"); put("summary", "Hours"); put("question", "Publish the new hours?")
        }
        assertEquals("ok", result.string("status"))
        return bridge.store.journal.value.questions.getValue("d1")
    }

    @Test fun resolvesLinkedContactAndRechecksAuthorizationBeforeEverySend() = runBlocking {
        val result = action("resolve") { put("person", "Casey") }
        assertEquals("ok", result.string("status"))
        assertEquals(route.id, result.string("route"))
        assertFalse(result.toString().contains(phone))
        assertEquals("missing", action("resolve") { put("person", "Different") }.string("status"))
        assertEquals("ok", action("watch").string("status"))
        assertEquals("ok", action("watch").string("status"))
        assertEquals(1, bridge.store.journal.value.routes[route.id]!!.sites.size)
        assertTrue(runCatching { bridge.forgetInactiveLink(grant, route.id) }.isFailure)
        val unmarked = runCatching {
            action("send") { put("text", "I'm working on it."); put("send_id", "s1"); put("purpose", "started") }
        }
        assertTrue(unmarked.isFailure)
        assertEquals("unsent", action("send") {
            put("text", "🤖 Joan · Working on it."); put("send_id", "s1"); put("purpose", "started")
        }.string("status"))
        assertTrue(bridge.store.journal.value.sent.isEmpty())
        notifyOwner()
        assertEquals("ok", action("unwatch").string("status"))
        assertTrue(bridge.store.journal.value.questions.isEmpty())
        assertTrue(bridge.store.journal.value.routes[route.id]!!.sites.isEmpty())
        bridge.forgetInactiveLink(grant, route.id)
        assertTrue(bridge.store.journal.value.routes.isEmpty())
    }

    @Test fun standardReplyRequiresReservationAndCanRecoverFromMissingOriginalActionWithoutResending() = runBlocking {
        val q = notifyOwner()
        val result = bridge.decide(grant, q, "approve", "Yes, please", "reply").await()
        assertTrue(result, result.startsWith("No reply sent"))
        assertEquals(listOf("reserve", "confirm"), events.map { it.string("event") })
        assertEquals("Yes, please", events[0].string("text"))
        assertEquals("reply", events[0].string("mode"))
        assertEquals("unsent", events[1].string("outcome"))
        val held = bridge.store.journal.value.questions.getValue(q.decision)
        assertTrue(held.checkThread)
        bridge.decide(grant, held, "approve", "Yes", "reply").await()
        assertEquals(2, events.size)
        bridge.decide(grant, held, "approve", "", "already").await()
        assertEquals("already", events.last().string("outcome"))
        assertTrue(bridge.store.journal.value.questions.isEmpty())
    }

    @Test fun competingAnswersCannotRaceTheReservationAndRevocationCancelsTheSend() = runBlocking {
        val q = notifyOwner()
        val wait = CompletableDeferred<Unit>().also { gate = it }
        val first = bridge.decide(grant, q, "approve", "OK", "reply")
        withTimeout(4000) { while (events.isEmpty()) delay(10) }
        val other = bridge.decide(grant, q, "deny", "", "already").await()
        assertTrue(other.contains("in progress"))
        action("dismiss") { put("decision", q.decision) }
        wait.complete(Unit)
        first.await()
        assertEquals(listOf("reserve"), events.map { it.string("event") })
        assertTrue(bridge.store.journal.value.sent.isEmpty())
        assertTrue(bridge.store.journal.value.questions.isEmpty())
    }

    @Test fun confirmedInAppDecisionDoesNotReuseTheSendChannel() = runBlocking {
        val q = notifyOwner()
        bridge.decide(grant, q, "revise", "Until 7pm", "already").await()
        assertEquals(listOf("reserve", "confirm"), events.map { it.string("event") })
        assertEquals("revise", events[0].string("choice"))
        assertEquals("already", events[1].string("outcome"))
        assertEquals("abc123", events[1].string("receipt"))
        assertTrue(bridge.store.journal.value.sent.isEmpty())
        assertTrue(bridge.store.journal.value.questions.isEmpty())
    }

    @Test fun disablingOfflineClearsLocalLinksAndSubmitsThePauseAfterReconnect() = runBlocking {
        notifyOwner()
        bridge.setEnabled(false)
        assertTrue(bridge.store.journal.value.routes.isEmpty())
        assertTrue(bridge.store.journal.value.questions.isEmpty())
        assertNotNull(settings.websiteDisableTicket())
        assertTrue(events.isEmpty())
        connection.value = "Connected"
        withTimeout(4000) { while (settings.websiteDisableTicket() != null) delay(10) }
        assertEquals(listOf("disable"), events.map { it.string("event") })
    }

    private class Listener : NotificationListenerService() {
        var current = emptyArray<StatusBarNotification>()
        override fun getActiveNotifications() = current
        override fun getActiveNotifications(keys: Array<out String>?) =
            current.filter { keys == null || it.key in keys }.toTypedArray()
    }

    private val messages = "com.google.android.apps.messaging"
    private val at = System.currentTimeMillis() - 5000L

    @Suppress("DEPRECATION")
    private fun rcs(
        pkg: String = messages, group: Boolean = false, posted: Long = at + 1000,
        conversation: Notification.MessagingStyle.(Person, Person) -> Unit
    ): StatusBarNotification {
        val me = Person.Builder().setName("Owner").build()
        val peer = Person.Builder().setName(person.name).setUri("tel:$phone").build()
        val style = Notification.MessagingStyle(me).setGroupConversation(group)
        style.conversation(me, peer)
        val token = PendingIntent.getBroadcast(app, 34, Intent("rcs.reply").setPackage(app.packageName),
            PendingIntent.FLAG_MUTABLE)
        shadowOf(token).setCreatorPackage(pkg)
        val action = Notification.Action.Builder(android.R.drawable.ic_menu_send, "Reply", token)
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
            .addRemoteInput(RemoteInput.Builder("words").build()).build()
        val n = Notification.Builder(app, "chat").setShortcutId("casey").setStyle(style)
            .setCategory(Notification.CATEGORY_MESSAGE).addAction(action).build()
        return StatusBarNotification(pkg, pkg, 23, null, token.creatorUid, 0, 0, n, Process.myUserHandle(), posted)
    }

    private fun linkRcs(listener: Listener, alert: StatusBarNotification, watching: Boolean): WebsiteRoute {
        listener.current = arrayOf(alert)
        // A regular unlinked text must remain available to the normal screening path.
        assertFalse(bridge.inbox.posted(listener, alert))
        val target = bridge.inbox.active.value.values.single()
        val linked = route.copy(thread = target.thread, shortcut = target.shortcut, packageName = messages,
            sites = if (watching) mapOf("Pottery" to at - 1) else emptyMap())
        bridge.store.edit(grant) { it.copy(routes = mapOf(linked.id to linked)) }
        return linked
    }

    private suspend fun HomeTextSearch.casey(vararg flags: String) = search(buildJsonObject {
        put("sender", "Casey"); put("contact_ref", ""); put("day", "recent")
        put("offset", 0); put("count_only", false); put("unread", "unread" in flags)
        for (flag in flags) put(flag, true)
    })

    private fun JsonObject.items() = getValue("items").jsonArray.map { it.jsonObject }

    @Test fun linkedRcsSupportsWebsiteRequestsAndHomeHistoryWithoutEatingTheOriginalReply() = runBlocking {
        settings.setHomeTextHistory(true)
        val search = HomeTextSearch(app, dao, linkedHistory = history)
        val listener = Listener()
        val family = "Can you bring dinner?"
        val request = "Change the hours on the website"
        val first = rcs { _, peer -> addMessage(family, at, peer) }
        val latest = rcs(posted = at + 2000) { me, peer ->
            addMessage(family, at, peer)
            addMessage("🤖 Joan · I am here.", at + 200, me)
            addMessage(request, at + 1500, peer)
        }
        val linked = linkRcs(listener, first, watching = true)
        for (alert in listOf(first, latest, latest)) {
            listener.current = arrayOf(alert)
            assertTrue(bridge.inbox.posted(listener, alert))
        }
        withTimeout(4000) {
            while (bridge.store.journal.value.outbox.size < 2 || history.alerts(0, Long.MAX_VALUE, 10).size < 2) delay(10)
        }
        assertEquals(listOf(family, request), bridge.store.journal.value.outbox.map { it.text })
        assertTrue(dao.getActiveDigestItems().isEmpty())
        val previous = "Earlier message"
        dao.insertNotificationRecord(NotificationRecordEntity(
            sbnKey = "prior", packageName = messages, appName = "Messages", category = "msg",
            sender = person.name, title = person.name, body = previous,
            threadMessagesJson = """["Casey Bell: Earlier message"]""", postedAt = at - 900,
            latestMessageAt = at - 1000, reasoningRationale = "", tier = TriageTier.URGENT, clearedFromDigest = true
        ))
        for (flags in listOf(emptyArray<String>(), arrayOf("thread"), arrayOf("summary"))) {
            val result = search.casey(*flags)
            assertEquals(result.toString(), "ok", result.string("status"))
            assertEquals(listOf(request, family, previous), result.items().map { it.string("body") })
            assertFalse(result.toString().contains(phone))
            assertFalse(result.toString().contains("🤖"))
        }
        bridge.inbox.removed(first)
        assertTrue(shadowOf(app).broadcastIntents.none { it.action == "rcs.reply" })
        val reply = "🤖 Joan · Is that for every Saturday?"
        assertEquals("submitted", bridge.inbox.reply(linked, reply) { true })
        val broadcast = shadowOf(app).broadcastIntents.single { it.action == "rcs.reply" }
        assertEquals(reply, RemoteInput.getResultsFromIntent(broadcast).getCharSequence("words"))
        assertTrue(request in search.casey("unread").items().map { it.string("body") })
        bridge.inbox.removed(latest)
        withTimeout(4000) { while (history.alerts(0, Long.MAX_VALUE, 10).any { !it.clearedFromDigest }) delay(10) }
        assertEquals("unsent", bridge.inbox.reply(linked, reply) { true })
        assertEquals(3, search.casey("thread").items().size)
    }

    @Test fun linkedRcsImageRequiresTheSameActiveMessageAndNeverPersistsTheUri() = runBlocking {
        settings.setHomeTextHistory(true)
        val listener = Listener()
        val uri = Uri.parse("content://messaging.test/photo/3")
        val alert = rcs { _, peer ->
            addMessage(Notification.MessagingStyle.Message("", at, peer).setData("image/png", uri))
        }
        linkRcs(listener, alert, watching = true)
        assertTrue(bridge.inbox.posted(listener, alert))
        withTimeout(4000) { while (history.alerts(0, Long.MAX_VALUE, 10).isEmpty()) delay(10) }
        assertFalse(history.alerts(0, Long.MAX_VALUE, 10).toString().contains(uri.toString()))
        val context = object : ContextWrapper(app) {
            override fun checkUriPermission(uri: Uri, pid: Int, uid: Int, modeFlags: Int) =
                PackageManager.PERMISSION_GRANTED
        }
        shadowOf(app.packageManager).addOrUpdateProvider(ProviderInfo().apply {
            packageName = messages; name = "TestProvider"; authority = "messaging.test"; exported = true
        })
        val inspected = mutableListOf<Uri>()
        val search = HomeTextSearch(context, dao, linkedHistory = history, describe = {
            inspected.add(it)
            "A bowl"
        })
        search.activePhotos.connect(listener)
        val result = search.casey("thread", "image_context")
        assertEquals(result.toString(), listOf(uri), inspected)
        assertEquals("A bowl", result.items().single().string("image_context"))
        assertFalse(result.toString().contains(uri.toString()))
        listener.current = emptyArray()
        val gone = search.casey("thread", "image_context")
        assertTrue(gone.items().isEmpty())
        assertEquals(listOf(uri), inspected)
    }

    @Test fun protectedTextCopiesRespectGrantChangesAndDiscardPrivateOrBlockedContent() = runBlocking {
        val listener = Listener()
        val inbox = bridge.inbox
        inbox.discover()
        val direct = rcs { _, peer -> addMessage("Can we talk?", at, peer) }
        assertTrue(inbox.posted(listener, rcs { _, peer -> addMessage("Before permission", at, peer) }))
        settings.setHomeTextHistory(true)
        assertTrue(history.alerts(0, Long.MAX_VALUE, 10).isEmpty())
        assertTrue(inbox.posted(listener, rcs(pkg = "other.app") { _, peer -> addMessage("Another app", at, peer) }))
        assertFalse(inbox.posted(listener, rcs(group = true) { _, peer -> addMessage("Group", at, peer) }))
        assertTrue(inbox.posted(listener, rcs { me, peer ->
            addMessage("Content hidden", at, peer)
            addMessage("Owner reply", at + 1, me)
        }))
        dao.insertMemory(MemoryEntity(category = MemoryCategory.STANDING_DIRECTIVE,
            content = "Block messages from 'Casey Bell' in '$messages' containing 'sale'.",
            sourceSummary = "Confirmed"))
        assertTrue(inbox.posted(listener, rcs { _, peer -> addMessage("Sale on now", at, peer) }))
        assertTrue(inbox.posted(listener, direct))
        withTimeout(4000) { while (history.alerts(0, Long.MAX_VALUE, 10).none { it.body == "Can we talk?" }) delay(10) }
        val search = HomeTextSearch(app, dao, linkedHistory = history)
        assertEquals(listOf("Can we talk?"), search.casey("thread").items().map { it.string("body") })
        settings.setHomeTextHistory(false)
        assertTrue(settings.state.value.websiteRequests)
        settings.setHomeTextHistory(true)
        assertTrue(history.alerts(0, Long.MAX_VALUE, 10).isEmpty())
        assertTrue(inbox.posted(listener, direct))
        withTimeout(4000) { while (history.alerts(0, Long.MAX_VALUE, 10).isEmpty()) delay(10) }
        settings.savePairing("different", "new")
        settings.setHomeTextHistory(true)
        settings.enableWebsites(true)
        assertTrue(history.alerts(0, Long.MAX_VALUE, 10).isEmpty())
    }

    @Test fun inactiveLinksDoNotPermanentlyBypassScreening() = runBlocking {
        val listener = Listener()
        val alert = rcs { _, peer -> addMessage("Family chat", at, peer) }
        val inbox = bridge.inbox
        inbox.discover()
        assertTrue(inbox.posted(listener, alert))
        inbox.endDiscovery()
        val linked = linkRcs(listener, alert, watching = false)
        assertFalse(inbox.posted(listener, alert))
        assertFalse(inbox.keepOriginal(alert))
        inbox.expectSetup(linked)
        // Setup can start after screening receives a post but before it cancels the alert.
        assertTrue(inbox.keepOriginal(alert))
        assertTrue(inbox.posted(listener, alert))
        inbox.endSetup(linked.id)
        assertFalse(inbox.keepOriginal(alert))
        assertFalse(inbox.posted(listener, alert))
        bridge.store.edit(grant) {
            it.copy(questions = mapOf("ask" to SiteQuestion("ask", linked.id, "Pottery", "Hours", "May I start?")))
        }
        assertTrue(inbox.posted(listener, alert))
        bridge.store.edit(grant) { it.unwatch(linked.id, "Pottery") }
        assertFalse(inbox.keepOriginal(alert))
        assertFalse(inbox.posted(listener, alert))
        assertTrue(bridge.store.journal.value.outbox.isEmpty())
    }

    @Suppress("DEPRECATION")
    private fun alert(pending: PendingIntent, id: Int, shortcut: String?, group: Boolean = false): StatusBarNotification {
        val me = Person.Builder().setName("Owner").build()
        val peer = Person.Builder().setName(person.name).setUri("tel:$phone").build()
        val style = Notification.MessagingStyle(me).setGroupConversation(group)
            .addMessage("Fix the website", 2000L, peer)
            .addMessage("Make it 7pm", 2001L, peer)
        val action = Notification.Action.Builder(android.R.drawable.ic_menu_send, "Reply", pending)
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
            .addRemoteInput(RemoteInput.Builder("words").build()).build()
        val n = Notification.Builder(app, "chat").setShortcutId(shortcut).setStyle(style).addAction(action).build()
        return StatusBarNotification(app.packageName, app.packageName, id, null, pending.creatorUid, 0, 0,
            n, Process.myUserHandle(), 2200L)
    }

    @Test fun onlyDirectStableConversationsAreEligibleAndSharedActionsAreNeverUsed() = runBlocking {
        val listener = Listener()
        val token = PendingIntent.getBroadcast(app, 0, Intent("test.reply").setPackage(app.packageName), PendingIntent.FLAG_MUTABLE)
        val inbox = bridge.inbox
        assertFalse(inbox.posted(listener, alert(token, 1, "group", group = true)))
        assertFalse(inbox.posted(listener, alert(token, 2, null)))
        assertTrue(inbox.active.value.isEmpty())
        val direct = alert(token, 3, "unique")
        listener.current = arrayOf(direct)
        inbox.connected(listener, listener.current)
        val candidate = inbox.active.value.values.single()
        val linked = route.copy(thread = candidate.thread, shortcut = candidate.shortcut,
            packageName = candidate.packageName, sites = mapOf("Pottery" to 1000L))
        bridge.store.edit(grant) { it.copy(routes = mapOf(linked.id to linked)) }
        assertEquals(listOf("Fix the website", "Make it 7pm"), inbox.visibleHistory(linked).map { it.text })
        assertTrue(inbox.posted(listener, direct))
        assertTrue(inbox.posted(listener, direct))
        withTimeout(4000) { while (bridge.store.journal.value.outbox.size < 2) delay(10) }
        assertEquals(listOf("Fix the website", "Make it 7pm"), bridge.store.journal.value.outbox.map { it.text })
        assertEquals("unsent", inbox.reply(linked, "Test") { false })
        assertEquals("submitted", inbox.reply(linked, "Test") { true })
        val broadcast = shadowOf(app).broadcastIntents.last { it.action == "test.reply" }
        assertEquals("Test", RemoteInput.getResultsFromIntent(broadcast).getCharSequence("words"))
        inbox.posted(listener, alert(token, 4, "different"))
        assertEquals("unsent", inbox.reply(linked, "Test") { true })
        connection.value = "Connected"
        withTimeout(4000) { while (bridge.store.journal.value.outbox.isNotEmpty()) delay(10) }
        assertEquals(listOf("Fix the website", "Make it 7pm"), events.map { it.string("text") })
        assertTrue(events.all { it.string("role") == "person" && it.string("route") == linked.id })
    }
}
