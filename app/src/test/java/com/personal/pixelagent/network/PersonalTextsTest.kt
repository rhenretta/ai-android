package com.personal.pixelagent.network

import android.Manifest
import android.app.*
import android.content.ContentProvider
import android.content.ContentValues
import android.content.Intent
import android.content.pm.PackageManager
import android.database.MatrixCursor
import android.net.Uri
import android.os.Process
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.service.notification.NotificationListenerService
import android.service.notification.StatusBarNotification
import android.telephony.TelephonyManager
import com.personal.pixelagent.PrivateModeTest
import com.personal.pixelagent.data.settings.PrivateSessionBounds
import com.personal.pixelagent.data.settings.SecureSettingsStore
import kotlinx.coroutines.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowSubscriptionManager
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PersonalTextsTest {
    private val context get() = RuntimeEnvironment.getApplication()
    private val prefs = PrivateModeTest.InMemorySharedPreferences()
    private val settings = SecureSettingsStore(prefs)
    private val owner = "current-pairing"
    private val number = "+12025550112"
    private val other = "+12025550113"
    private val casey = TextContact("key", "Casey Bell", mutableSetOf(number))
    private val target = PersonalTarget(casey, number)
    private val tag = "🤖 Joan · "
    private val message = tag + "Please let me know when the package arrives"
    private val sent = AtomicInteger()
    private val dao = PrivateModeTest.InMemoryAgentDao()
    private val contactSearch by lazy { HomeTextSearch(context, dao) }
    private val store = SiteStore(settings)
    private val inbox by lazy { WebsiteInbox(context, store) }
    private var valid = true
    private var now = 1000L
    private var directoryName = casey.name
    private var directoryNumber = number
    private var shared = false
    private var beforeSend: () -> Unit = {}
    private val transport = object : PersonalDispatch {
        override fun inspect(target: PersonalTarget, reply: Boolean, preferredApp: String) = PersonalChannel(sim = 10)
        override fun send(target: PersonalTarget, route: PersonalChannel, preferredApp: String, body: String,
                          key: String, nonce: String, parts: (Int) -> Unit, valid: () -> Boolean): String {
            beforeSend()
            if (!valid()) return "blocked"
            assertEquals(number, target.phone)
            assertEquals(message, body)
            assertEquals("unknown", PersonalTextLedger(settings, owner).lookup(key)?.status)
            parts(2)
            sent.incrementAndGet()
            if (lost) throw IllegalStateException("simulated lost acknowledgement")
            return "sms_submitted"
        }
    }
    private var lost = false
    private fun engine() = PersonalTexts(context, settings, contactSearch, inbox, transport) { now }
    private lateinit var texts: PersonalTexts
    private inner class Contacts : ContentProvider() {
        override fun onCreate() = true
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri = error("read only")
        override fun delete(uri: Uri, where: String?, args: Array<out String>?): Int = error("read only")
        override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<out String>?): Int = error("read only")
        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                           args: Array<out String>?, order: String?) = MatrixCursor(requireNotNull(projection)).apply {
            addRow(arrayOf(1, "key", directoryName, Phone.CONTENT_ITEM_TYPE, directoryNumber, directoryNumber))
            if (shared) addRow(arrayOf(2, "other", "Alex", Phone.CONTENT_ITEM_TYPE, number, number))
        }
    }

    @Before fun setup() {
        shadowOf(context).grantPermissions(Manifest.permission.READ_CONTACTS)
        ShadowContentResolver.registerProviderInternal("com.android.contacts", Contacts())
        settings.savePairing("phone", owner)
        settings.phoneRole(owner, true)
        texts = engine()
    }

    private suspend fun action(name: String, extra: JsonObjectBuilder.() -> Unit = {}) =
        texts.handle(owner, buildJsonObject { put("action", name); put("ref", target.ref); extra() }) { valid }

    private suspend fun grant(): String {
        assertEquals("ok", action("grant").string("status"))
        return action("inspect").string("route")
    }

    private suspend fun send(route: String, id: String = "attempt", words: String = message) =
        action("send") { put("route", route); put("request_id", id); put("body", words) }.string("status")

    @Test fun numberResolutionHandlesNamesDigitsAliasesAndAmbiguityWithoutExposingNumbers() {
        val second = TextContact("other", "Casey North", mutableSetOf(other), mutableSetOf("Maya"))
        val numbers = TextNumbers { null }
        val matches = PersonalDirectory(listOf(casey, second), numbers)
        val both = matches.resolve("Casey", "")
        assertEquals("ambiguous", both.string("status"))
        assertEquals(2, both["candidates"]!!.jsonArray.size)
        assertFalse(both.toString().contains(number))
        assertEquals("ok", matches.resolve("Casey", casey.ref).string("status"))
        assertEquals("missing", matches.resolve("Maya", casey.ref).string("status"))
        assertEquals("ok", matches.resolve("Maya", "").string("status"))
        assertEquals("ok", matches.resolve("Casey ending in 0112", "").string("status"))
        assertEquals("ok", matches.resolve("0113", "").string("status"))
        assertEquals("missing", matches.resolve("Casy", "").string("status"))
        assertEquals("missing", matches.resolve("+12025550999", "").string("status"))
        val multi = PersonalDirectory(listOf(TextContact("key", "Alex", mutableSetOf(number, other))), numbers)
        assertEquals("ambiguous", multi.resolve("Alex", "").string("status"))
        assertEquals("ok", multi.resolve(number, "").string("status"))
        assertNull(multi.byRef(target.ref))
    }

    @Test fun onlySpokenRequestsUseEquivalentPronunciations() = runBlocking {
        directoryName = "Marc North"
        val exact = action("resolve") { put("query", "Marc") }
        assertEquals("ok", exact.string("status"))
        assertEquals("missing", action("resolve") { put("query", "Mark") }.string("status"))
        assertEquals("missing", action("resolve") { put("query", "Mark"); put("spoken", "true") }.string("status"))
        assertEquals(exact, action("resolve") { put("query", "Mark"); put("spoken", true) })
        assertEquals("missing", action("resolve") { put("query", "Mary"); put("spoken", true) }.string("status"))
        assertFalse(exact.toString().contains(number))
        assertEquals(0, sent.get())
    }

    @Test fun spokenSpellingsHaveEqualWeightAndKeepEveryOtherContactClue() {
        val marc = TextContact("one", "Marc North", mutableSetOf(number))
        val mark = TextContact("two", "Mark West", mutableSetOf(other))
        val directory = PersonalDirectory(listOf(marc, mark), TextNumbers { null })
        val both = directory.resolve("Marc", "", spoken = true)
        assertEquals("ambiguous", both.string("status"))
        assertEquals(both, directory.resolve("Mark", "", spoken = true))
        assertEquals(2, both["candidates"]!!.jsonArray.size)
        assertFalse(both.toString().contains(number) || both.toString().contains(other))
        assertEquals(directory.resolve("Marc", ""), directory.resolve("Mark North", "", spoken = true))
        assertEquals(directory.resolve("Mark", ""), directory.resolve("Marc ending in 0113", "", spoken = true))
        for (query in listOf("Mark South", "Marc Mark", "Marc North ending in 0113", "+12025550999")) {
            assertEquals("missing", directory.resolve(query, "", spoken = true).string("status"))
        }
        assertEquals("missing", directory.resolve("Marc", mark.ref, spoken = true).string("status"))
        assertEquals("ok", directory.resolve("Mark", mark.ref, spoken = true).string("status"))
    }

    @Test fun spokenAliasesRespectMultipleAndSharedLines() {
        val person = TextContact("one", "Casey West", mutableSetOf(number, other), mutableSetOf("Bryan"))
        val numbers = TextNumbers { null }
        val directory = PersonalDirectory(listOf(person), numbers)
        val lines = directory.resolve("Brian", "", spoken = true)
        assertEquals("ambiguous", lines.string("status"))
        assertEquals(2, lines["candidates"]!!.jsonArray.size)
        assertEquals(directory.resolve(number, ""), directory.resolve("Brian ending in 0112", "", spoken = true))
        assertEquals("missing", directory.resolve("Brian West", "", spoken = true).string("status"))
        val shared = PersonalDirectory(listOf(person, casey), numbers).resolve("Brian", "", spoken = true)
        assertEquals("ambiguous", shared.string("status"))
        assertTrue(shared["candidates"]!!.jsonArray.isEmpty())
    }

    @Test fun grantRequiresNoSmsAccessAndAuthorizesNoSendByItself() = runBlocking {
        shadowOf(context).denyPermissions(Manifest.permission.SEND_SMS)
        texts = PersonalTexts(context, settings, contactSearch, inbox)
        val resolved = action("resolve") { put("query", "Casey") }["candidates"]!!.jsonArray.single().jsonObject
        assertEquals(target.ref, resolved.string("ref"))
        assertEquals(casey.ref, resolved.string("contact_ref"))
        val prior = action("inspect")
        assertEquals(JsonPrimitive(false), prior["authorized"])
        assertEquals(JsonPrimitive(false), prior["available"])
        assertEquals("sms_permission", prior.string("reason"))
        assertEquals("ok", action("grant").string("status"))
        assertEquals(JsonPrimitive(true), action("inspect")["authorized"])
        assertEquals("blocked", send(prior.string("route")))
        assertEquals(0, sent.get())
        shadowOf(context).denyPermissions(Manifest.permission.READ_CONTACTS)
        assertEquals("permission", action("inspect").string("status"))
        assertEquals("ok", action("revoke").string("status"))
    }

    @Test fun websiteAndReadoutGrantsCannotAuthorizeAnOrdinaryText() = runBlocking {
        settings.setHomeTextHistory(true)
        settings.enableWebsites(true)
        assertEquals("blocked", send(action("inspect").string("route")))
        val reviewed = grant()
        assertEquals("blocked", send(reviewed, words = "unsigned"))
        assertEquals("blocked", send(reviewed, words = tag + message))
        assertEquals("blocked", send(reviewed, words = tag + "a".repeat(1600)))
        assertEquals("blocked", send("unreviewed"))
        assertEquals(0, sent.get())
    }

    @Test fun revalidatesTheExactPersonAndLineImmediatelyBeforeSubmission() = runBlocking {
        val route = grant()
        shared = true
        assertEquals("blocked", send(route))
        assertEquals("ambiguous", action("resolve") { put("query", "Casey") }.string("status"))
        shared = false
        val next = action("inspect").string("route")
        directoryNumber = other
        assertEquals("blocked", send(next))
        assertEquals("blocked", action("inspect").string("status"))
        assertEquals(0, sent.get())
    }

    @Test fun revokeExpiryPrivateModeAndPrimaryHandoffAllInvalidatePendingWork() = runBlocking {
        val route = grant()
        assertEquals(route, action("inspect").string("route"))
        action("revoke")
        grant()
        assertEquals("blocked", send(route))
        val late = grant()
        now += 180001
        assertEquals("blocked", send(late))
        val held = grant()
        settings.enterPrivateMode(PrivateSessionBounds(1, 2, 3))
        assertEquals("blocked", send(held))
        settings.exitPrivateModeAndConsumeBounds()
        settings.phoneRole(owner, false)
        settings.phoneRole(owner, true)
        assertEquals("blocked", send(held))
        assertEquals(JsonPrimitive(false), action("inspect")["authorized"])
        val invalidated = grant()
        beforeSend = { valid = false }
        assertEquals("blocked", send(invalidated))
        assertEquals(0, sent.get())
    }

    @Test fun unknownHandoffIsNeverResentAfterRestartAndStoresNoText() = runBlocking {
        val route = grant()
        lost = true
        assertEquals("unknown", send(route))
        texts = engine()
        assertEquals("unknown", send(route))
        assertEquals("unknown", action("status") { put("request_id", "attempt") }.string("status"))
        assertEquals(1, sent.get())
        assertFalse(prefs.all.toString().contains(number))
        assertFalse(prefs.all.toString().contains(message))
        settings.savePairing(null, null)
        assertFalse(prefs.all.toString().contains(target.ref))
    }

    @Test fun duplicatedGrantCannotReauthorizeAfterRevocationAndRestart() = runBlocking {
        suspend fun allow() = action("grant") { put("request_id", "grant1") }.string("status")
        assertEquals("ok", allow())
        assertEquals("ok", action("revoke") { put("request_id", "revoke2") }.string("status"))
        texts = engine()
        assertEquals("blocked", allow())
        assertEquals(JsonPrimitive(false), action("inspect")["authorized"])
    }

    @Test fun operatorCheckDoesNotSendOrExposePrivateReferences() = runBlocking {
        suspend fun probe(extra: JsonObjectBuilder.() -> Unit = {}) = texts.handle(owner, buildJsonObject {
            put("action", "receipt_check")
            extra()
        }) { valid }
        assertEquals("none", probe().string("attempt"))
        assertEquals("blocked", probe { put("text_session", "direct") }.string("status"))
        assertEquals("blocked", probe { put("ref", target.ref) }.string("status"))
        assertEquals(0, sent.get())
        assertEquals("sms_submitted", send(grant()))
        val report = probe()
        assertEquals("sms_submitted", report.string("attempt"))
        assertEquals(JsonPrimitive(2), report["parts"])
        assertTrue(report.keys == setOf("status", "setup", "platform_split", "attempt", "handoff", "parts",
            "sent_parts", "delivered_parts", "failed_parts", "created_at"))
        for (secret in listOf(number, casey.name, target.ref, siteDigest("attempt"), message, owner))
            assertFalse(report.toString().contains(secret))
        valid = false
        assertNull(probe()["parts"])
        assertEquals(1, sent.get())
    }

    @Test fun receiptWaitSeesLateCarrierErrorsWithoutResending() = runBlocking {
        assertEquals("sms_submitted", send(grant()))
        val key = siteDigest("attempt")
        val ledger = PersonalTextLedger(settings, owner)
        val nonce = ledger.lookup(key)!!.nonce
        val check = async {
            action("status") { put("request_id", "attempt"); put("wait_for_sent", true) }
        }
        delay(40)
        ledger.update(key, nonce) { it.receipt(0, "sms_no_service").receipt(1, "sms_no_service") }
        assertEquals("sms_no_service", check.await().string("status"))
        assertEquals(1, sent.get())
    }

    @Test fun repeatedCallsAndMultipartReceiptsCannotSubmitTwiceOrOverstateDelivery() = runBlocking {
        val route = grant()
        assertEquals("sms_submitted", send(route))
        texts = engine()
        assertEquals("sms_submitted", send(route))
        assertEquals(1, sent.get())
        assertEquals(JsonPrimitive(false), action("inspect")["first"])
        val key = siteDigest("attempt")
        val ledger = PersonalTextLedger(settings, owner)
        val nonce = ledger.lookup(key)!!.nonce
        assertNull(ledger.update(key, "wrong") { it.receipt(0, "sent") })
        assertEquals("sms_submitted", ledger.update(key, nonce) { it.receipt(0, "sent") }!!.status)
        assertEquals("sent", ledger.update(key, nonce) { it.receipt(1, "sent") }!!.status)
        assertEquals("sent", ledger.update(key, nonce) { it.receipt(1, "delivered") }!!.status)
        assertEquals("sent", ledger.update(key, nonce) { it.receipt(1, "delivered") }!!.status)
        assertEquals("delivered", ledger.update(key, nonce) { it.receipt(0, "delivered") }!!.status)
        assertEquals("delivered", action("status") { put("request_id", "attempt") }.string("status"))
    }

    @Test fun unlockedDirectVoiceCanUseOnlyGrantedNumbersWithANewlyReviewedRoute() = runBlocking {
        val session = "phone-mic"
        suspend fun inspect() = action("inspect") { put("text_session", session) }
        suspend fun submit(review: JsonObject, id: String) = action("send") {
            put("text_session", session)
            put("route", review.string("route"))
            put("request_id", id)
            put("body", message)
        }.string("status")
        val prior = inspect()
        assertEquals(JsonPrimitive(false), prior["authorized"])
        assertEquals("blocked", submit(prior, "unapproved"))
        assertEquals("ok", action("grant") {
            put("text_session", session)
            put("request_id", "approval")
        }.string("status"))
        assertEquals(0, sent.get())
        val permitted = inspect()
        assertEquals(JsonPrimitive(true), permitted["authorized"])
        assertEquals("sms_submitted", submit(permitted, "approved"))
        assertEquals("sms_submitted", submit(permitted, "approved"))
        assertEquals(1, sent.get())
    }

    @Test fun lockedPhoneBlocksDirectTextingButRelaysThePairedHomeRequest() = runBlocking {
        shadowOf(context.getSystemService(KeyguardManager::class.java)).setIsDeviceLocked(true)
        for (operation in listOf("resolve", "grant", "inspect", "send")) {
            assertEquals("locked", action(operation) { put("text_session", "pixel") }.string("status"))
        }
        val found = action("resolve") { put("query", "Casey Bell") }
        assertEquals("ok", found.string("status"))
        assertEquals(target.ref, found["candidates"]!!.jsonArray.single().jsonObject.string("ref"))
        assertEquals(JsonPrimitive(false), action("inspect")["authorized"])
        assertEquals("ok", action("grant") { put("request_id", "home-1") }.string("status"))
        val ready = action("inspect")
        assertEquals("ok", ready.string("status"))
        assertEquals(JsonPrimitive(true), ready["authorized"])
        assertEquals("SMS", ready.string("channel"))
        assertEquals(0, sent.get())
        assertEquals("sms_submitted", send(ready.string("route"), "home-2"))
        assertEquals(1, sent.get())
        assertTrue(context.getSystemService(KeyguardManager::class.java).isDeviceLocked)
    }

    @Test fun handoffComparesBindingButRequiresItsOwnFreshRoute() = runBlocking {
        grant()
        val home = action("inspect")
        val phone = action("inspect") { put("text_session", "phone") }
        val binding = home.string("binding")
        assertTrue(binding.isNotBlank())
        assertEquals(binding, phone.string("binding"))
        assertNotEquals(home.string("route"), phone.string("route"))
        assertEquals("blocked", send(binding))
        assertEquals("blocked", send(phone.string("route")))
        val otherApp = action("inspect") { put("reply", true); put("app", "Google Messages") }
        assertNotEquals(binding, otherApp.string("binding"))
        action("revoke")
        grant()
        assertNotEquals(binding, action("inspect").string("binding"))
    }

    @Test fun defaultSimAndSmsPermissionAreRechecked() = runBlocking {
        val dispatch = AndroidPersonalDispatch(context, inbox, contactSearch)
        shadowOf(context).grantPermissions(Manifest.permission.SEND_SMS)
        ShadowSubscriptionManager.setDefaultSmsSubscriptionId(-1)
        assertEquals("sim", dispatch.inspect(target, false, "").reason)
        ShadowSubscriptionManager.setDefaultSmsSubscriptionId(3)
        shadowOf(context.packageManager).setSystemFeature(PackageManager.FEATURE_TELEPHONY_MESSAGING, true)
        val manager = context.getSystemService(TelephonyManager::class.java)
        shadowOf(manager).setTelephonyManagerForSubscriptionId(3, manager)
        shadowOf(manager).setSimState(TelephonyManager.SIM_STATE_READY)
        val channel = dispatch.inspect(target, false, "")
        assertEquals(3, channel.sim)
        ShadowSubscriptionManager.setDefaultSmsSubscriptionId(4)
        assertEquals("blocked", dispatch.send(target, channel, "", message, "key", "nonce", {}, { true }))
        shadowOf(context).denyPermissions(Manifest.permission.SEND_SMS)
        assertEquals("sms_permission", dispatch.inspect(target, false, "").reason)
    }

    private class Listener : NotificationListenerService() {
        var current = emptyArray<StatusBarNotification>()
        override fun getActiveNotifications() = current
    }

    @Suppress("DEPRECATION")
    private fun alert(id: Int, token: PendingIntent, auth: Boolean = false): StatusBarNotification {
        val me = Person.Builder().setName("Owner").build()
        val peer = Person.Builder().setName(casey.name).setUri("tel:$number").build()
        val style = Notification.MessagingStyle(me).setGroupConversation(false).addMessage("Hello", 1000L, peer)
        val action = Notification.Action.Builder(android.R.drawable.ic_menu_send, "Reply", token)
            .setSemanticAction(Notification.Action.SEMANTIC_ACTION_REPLY)
            .setAuthenticationRequired(auth).addRemoteInput(RemoteInput.Builder("text").build()).build()
        val n = Notification.Builder(context, "chat").setShortcutId("thread").setStyle(style).addAction(action).build()
        return StatusBarNotification(context.packageName, context.packageName, id, null, token.creatorUid,
            0, 0, n, Process.myUserHandle(), 2000L)
    }

    @Test fun liveActionRequiresAnExactThreadAndTokenWithNoSmsSwitchAroundALock() = runBlocking {
        settings.enableWebsites(true)
        store.load()
        texts = PersonalTexts(context, settings, contactSearch, inbox)
        val listener = Listener()
        val token = PendingIntent.getBroadcast(context, 0, Intent("test.reply").setPackage(context.packageName),
            PendingIntent.FLAG_MUTABLE)
        val original = alert(1, token, true)
        listener.current = arrayOf(original)
        inbox.connected(listener, listener.current)
        val candidate = inbox.active.value.values.single()
        val link = WebsiteRoute(candidate.thread, "Chat", candidate.packageName, candidate.shortcut, casey.name,
            casey.ref, number, candidate.sender)
        store.edit(store.active!!) { it.copy(routes = mapOf(link.id to link)) }
        grant()
        suspend fun inspect() = action("inspect") { put("reply", true) }
        val ready = inspect()
        assertEquals(JsonPrimitive(true), ready["available"])
        val keyguard = shadowOf(context.getSystemService(KeyguardManager::class.java))
        keyguard.setIsDeviceLocked(true)
        assertEquals("locked", send(ready.string("route"), "locked"))
        assertEquals("locked", inspect().string("status"))
        keyguard.setIsDeviceLocked(false)
        val replaced = inspect()
        listener.current = arrayOf(alert(2, token, true))
        assertEquals("blocked", send(replaced.string("route"), "stale"))
        listener.current = arrayOf(original)
        val disappeared = inspect()
        listener.current = emptyArray()
        assertEquals("unavailable", send(disappeared.string("route"), "gone"))
        listener.current = arrayOf(original)
        val route = inspect().string("route")
        assertEquals("submitted", send(route))
        assertEquals("submitted", send(route))
        val result = shadowOf(context).broadcastIntents.single { it.action == "test.reply" }
        assertEquals(message, RemoteInput.getResultsFromIntent(result).getCharSequence("text"))
    }
}
