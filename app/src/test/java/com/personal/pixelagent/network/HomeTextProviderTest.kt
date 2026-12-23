package com.personal.pixelagent.network

import android.Manifest
import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.database.MatrixCursor
import android.net.Uri
import android.os.PowerManager
import android.provider.ContactsContract.CommonDataKinds.Nickname
import android.provider.ContactsContract.CommonDataKinds.Phone
import android.provider.ContactsContract.CommonDataKinds.StructuredName
import android.provider.ContactsContract.Data
import android.provider.Telephony.Mms
import android.provider.Telephony.Sms
import android.provider.Telephony.Threads
import androidx.room.Room
import com.personal.pixelagent.data.local.AppDatabase
import com.personal.pixelagent.data.local.NotificationRecordEntity
import com.personal.pixelagent.data.local.TriageTier
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver
import org.robolectric.shadows.ShadowPowerManager

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class HomeTextProviderTest {
    private val start = LocalDate.of(2026, 3, 8).atStartOfDay(ZoneId.systemDefault()).toInstant().toEpochMilli()

    inner class FakeProvider(private val includeCcCases: Boolean = false) : ContentProvider() {
        @Volatile var lookupLock: PowerManager.WakeLock? = null
        @Volatile var denyThreadMetadata = false
        override fun onCreate() = true
        override fun getType(uri: Uri): String? = null
        override fun insert(uri: Uri, values: ContentValues?): Uri = error("read only")
        override fun delete(uri: Uri, where: String?, args: Array<out String>?): Int = error("read only")
        override fun update(uri: Uri, values: ContentValues?, where: String?, args: Array<out String>?): Int = error("read only")

        override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                           args: Array<out String>?, order: String?) = MatrixCursor(requireNotNull(projection)).apply {
            when (uri) {
                Data.CONTENT_URI -> {
                    lookupLock = ShadowPowerManager.getLatestWakeLock()
                    assertTrue(lookupLock?.isHeld == true)
                    assertTrue(args!!.toList() in listOf(listOf(Phone.CONTENT_ITEM_TYPE), listOf(
                        Phone.CONTENT_ITEM_TYPE, Nickname.CONTENT_ITEM_TYPE, StructuredName.CONTENT_ITEM_TYPE)))
                    assertEquals("${Data.MIMETYPE} IN (${args.joinToString { "?" }})", selection)
                    addRow(arrayOf(1, "key", "Casey Bell", Nickname.CONTENT_ITEM_TYPE, "Rex", null))
                    addRow(arrayOf(1, "key", "Casey Bell", StructuredName.CONTENT_ITEM_TYPE, "Casey Ford", "Dr"))
                    addRow(arrayOf(1, "key", "Casey Bell", Phone.CONTENT_ITEM_TYPE, "+12025550112", "+12025550112"))
                    // A nickname without a phone number cannot own an SMS.
                    addRow(arrayOf(2, "unreachable", "Another", Nickname.CONTENT_ITEM_TYPE, "Rex", null))
                }
                Sms.Inbox.CONTENT_URI -> {
                    assertEquals(start.toString(), args!![0])
                    assertEquals(Sms.MESSAGE_TYPE_INBOX.toString(), args[2])
                    addRow(arrayOf("+12025550112", "SMS", start + 1000, 1, Sms.MESSAGE_TYPE_INBOX))
                }
                Sms.CONTENT_URI -> {
                    assertEquals(listOf(Sms.MESSAGE_TYPE_INBOX.toString(), Sms.MESSAGE_TYPE_SENT.toString()),
                        args!!.drop(2))
                    addRow(arrayOf("+12025550112", "SMS", start + 1000, 1, Sms.MESSAGE_TYPE_INBOX))
                    addRow(arrayOf("+12025550112", "My SMS", start + 5000, 1, Sms.MESSAGE_TYPE_SENT))
                    addRow(arrayOf("+12025550113", "Other", start + 5000, 1, Sms.MESSAGE_TYPE_SENT))
                    addRow(arrayOf("+12025550112", "Draft", start + 5000, 1, Sms.MESSAGE_TYPE_DRAFT))
                }
                Mms.Inbox.CONTENT_URI -> {
                    assertEquals((start / 1000).toString(), args!![0])
                    assertEquals(Mms.MESSAGE_BOX_INBOX.toString(), args[2])
                    addRow(arrayOf(42, start / 1000 + 2, 0, Mms.MESSAGE_BOX_INBOX, 42))
                }
                Mms.CONTENT_URI -> {
                    assertEquals(listOf(Mms.MESSAGE_BOX_INBOX.toString(), Mms.MESSAGE_BOX_SENT.toString()),
                        args!!.drop(2))
                    addRow(arrayOf(42, start / 1000 + 2, 0, Mms.MESSAGE_BOX_INBOX, 42))
                    for (id in 43..46) addRow(arrayOf(id, start / 1000 + 4, 1, Mms.MESSAGE_BOX_SENT, id))
                    addRow(arrayOf(47, start / 1000 + 7, 0, Mms.MESSAGE_BOX_INBOX, 47))
                    addRow(arrayOf(48, start / 1000 + 8, 0, Mms.MESSAGE_BOX_OUTBOX, 48))
                    addRow(arrayOf(49, start / 1000 + 9, 0, Mms.MESSAGE_BOX_INBOX, 49))
                    if (includeCcCases) for (id in 50..57) {
                        val box = if (id == 54) Mms.MESSAGE_BOX_SENT else Mms.MESSAGE_BOX_INBOX
                        val thread = when (id) {
                            51 -> 551 // group
                            56 -> 0
                            57 -> 557 // no metadata
                            else -> 550 // even a direct thread cannot override conflicting addresses
                        }
                        addRow(arrayOf(id, start / 1000 + id, 1, box, thread))
                    }
                }
                Threads.CONTENT_URI.buildUpon().appendQueryParameter("simple", "true").build() -> {
                    assertTrue(includeCcCases)
                    assertEquals(listOf(Threads._ID, Threads.RECIPIENT_IDS), projection!!.toList())
                    assertEquals(setOf("550", "551", "557"), args!!.toSet())
                    if (denyThreadMetadata) throw SecurityException("Thread metadata unavailable")
                    addRow(arrayOf(550, "31"))
                    addRow(arrayOf(551, "31 32"))
                }
                Mms.Part.CONTENT_URI -> {
                    if (args!!.last() == "image/%") {
                        val expected = setOf("42", "43", "49", "image/%")
                        if (includeCcCases && !denyThreadMetadata) {
                            assertEquals(expected + "50", args.toSet())
                            addRow(arrayOf(50, 60, "image/jpeg"))
                        } else assertEquals(expected, args.toSet())
                        addRow(arrayOf(49, 59, "image/jpeg"))
                        addRow(arrayOf(43, 53, "image/png"))
                        addRow(arrayOf(42, 52, "image/jpeg"))
                        addRow(arrayOf(42, 56, "text/plain"))
                        addRow(arrayOf(46, 57, "image/png"))
                        return@apply
                    }
                    assertEquals("text/plain", args!!.last())
                    addRow(arrayOf(42, "MMS"))
                    if ("43" in args) {
                        addRow(arrayOf(43, "My MMS"))
                        for (id in 44..47) addRow(arrayOf(id, "Not a direct message"))
                        if (includeCcCases) for (id in 50..57) addRow(arrayOf(id, "CC case $id"))
                    }
                }
                Mms.Addr.getAddrUriForMessage("42"), Mms.Addr.getAddrUriForMessage("49") -> {
                    addRow(arrayOf("+12025550111", 151))
                    addRow(arrayOf("+12025550112", 137))
                }
                Mms.Addr.getAddrUriForMessage("43") -> {
                    addRow(arrayOf("insert-address-token", 137))
                    addRow(arrayOf("+12025550112/TYPE=PLMN", 151))
                }
                Mms.Addr.getAddrUriForMessage("44") -> {
                    addRow(arrayOf("+12025550112", 151))
                    addRow(arrayOf("+12025550113", 151))
                }
                Mms.Addr.getAddrUriForMessage("45") -> {
                    addRow(arrayOf("+12025550112", 151))
                    addRow(arrayOf("+12025550113", 130))
                }
                Mms.Addr.getAddrUriForMessage("46") -> {
                    addRow(arrayOf("+12025550112", 137))
                    addRow(arrayOf("+12025550113", 151))
                }
                Mms.Addr.getAddrUriForMessage("47") -> {
                    addRow(arrayOf("+12025550112", 137))
                    addRow(arrayOf("+12025550113", 151))
                    addRow(arrayOf("+12025550111", 151))
                }
                in (50..57).map { Mms.Addr.getAddrUriForMessage(it.toString()) } -> {
                    val id = uri.pathSegments.first().toInt()
                    val from = if (id == 54) "+12025550111" else "+12025550112"
                    addRow(arrayOf(from, 137))
                    addRow(arrayOf(if (id == 54) "+12025550112" else "+12025550111", 151))
                    addRow(arrayOf(if (id == 52) "+12025550113" else from, 130))
                    if (id == 53) addRow(arrayOf("+12025550113", 129)) // BCC
                    if (id == 55) addRow(arrayOf(from, 130))
                }
                else -> throw AssertionError(uri)
            }
        }
    }

    @Test fun acceptsOnlyAnIncomingSenderCopyInAConfirmedDirectThread() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS, Manifest.permission.READ_SMS)
        val provider = FakeProvider(includeCcCases = true)
        listOf(Data.CONTENT_URI, Sms.CONTENT_URI, Mms.CONTENT_URI, Threads.CONTENT_URI).forEach {
            ShadowContentResolver.registerProviderInternal(it.authority, provider)
        }
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        try {
            val search = HomeTextSearch(app, db.agentDao(), jpeg = { throw AssertionError("Opened photo") },
                describe = { throw AssertionError("Read photo") })
            suspend fun items(photos: Boolean) = search.search(buildJsonObject {
                put("sender", "Casey"); put("contact_ref", ""); put("day", "2026-03-08")
                put("offset", 0); put("unread", false); put("count_only", false); put("thread", true)
                if (photos) put("image_candidates", true)
            }).getValue("items").jsonArray.map { it.jsonObject }
            val ordinary = listOf("My SMS", "My MMS", "MMS", "SMS")
            val direct = items(false)
            assertEquals(listOf("CC case 50") + ordinary, direct.map { it.string("body") })
            assertEquals(JsonPrimitive(false), direct.first()["outgoing"])
            val photos = items(true)
            assertEquals(listOf("CC case 50", "") + ordinary, photos.map { it.string("body") })
            assertTrue("image_ref" in photos.first())
            provider.denyThreadMetadata = true
            assertEquals(ordinary, items(false).map { it.string("body") })
            assertEquals(listOf("") + ordinary, items(true).map { it.string("body") })
        } finally { db.close() }
    }

    @Test fun readsOnlyReceivedTextAndMergesTheRoomHistory() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.READ_CONTACTS, Manifest.permission.READ_SMS)
        val provider = FakeProvider()
        listOf(Data.CONTENT_URI, Sms.Inbox.CONTENT_URI, Mms.Inbox.CONTENT_URI).forEach {
            ShadowContentResolver.registerProviderInternal(it.authority, provider)
        }
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).allowMainThreadQueries().build()
        try {
            val dao = db.agentDao()
            val notice = NotificationRecordEntity(
                sbnKey = "thread", packageName = "com.google.android.apps.messaging", appName = "Messages",
                sender = "Casey Bell", title = "Casey Bell", category = "msg", body = "RCS",
                threadMessagesJson = """["Casey Bell: RCS"]""", postedAt = start + 3100,
                latestMessageAt = start + 3000, reasoningRationale = "", tier = TriageTier.URGENT,
                clearedFromDigest = true
            )
            dao.insertNotificationRecord(notice)
            dao.insertNotificationRecord(notice.copy(sbnKey = "other", packageName = "other"))
            dao.insertNotificationRecord(notice.copy(sbnKey = "yesterday", latestMessageAt = start - 5))
            assertEquals(1, dao.savedTextAlerts(start, start + 60_000, 50).size)
            for (clue in listOf("Casey", "Rex", "Ford")) {
                val result = HomeTextSearch(app, dao).search(buildJsonObject {
                    put("sender", clue); put("contact_ref", ""); put("day", "2026-03-08")
                    put("offset", 0); put("unread", false); put("count_only", false)
                })
                assertEquals(result.toString(), "ok", result.string("status"))
                assertFalse(requireNotNull(provider.lookupLock).isHeld)
                assertEquals("Casey Bell", result.string("name"))
                assertEquals(listOf("RCS", "MMS", "SMS"), result.getValue("items").jsonArray.map { it.jsonObject.string("body") })
            }
            val thread = HomeTextSearch(app, dao).search(buildJsonObject {
                put("sender", "Casey"); put("contact_ref", ""); put("day", "2026-03-08")
                put("offset", 0); put("unread", false); put("count_only", false); put("thread", true)
            })
            assertEquals(JsonPrimitive(true), thread["thread"])
            assertEquals(JsonPrimitive(false), thread["partial"])
            val items = thread.getValue("items").jsonArray.map { it.jsonObject }
            assertEquals(listOf("My SMS", "My MMS", "RCS", "MMS", "SMS"), items.map { it.string("body") })
            assertEquals(listOf(true, true, false, false, false),
                items.map { it.getValue("outgoing").jsonPrimitive.boolean })
            assertTrue(items.all { it.string("sender") == "Casey Bell" })
            assertFalse(thread.toString().contains("+1202"))
            assertTrue(items.none { "image_context" in it })

            val inspected = mutableListOf<Uri>()
            val search = HomeTextSearch(app, dao) { uri ->
                inspected.add(uri)
                if (inspected.size == 1) "Possible labels: Bicycle. Detected text: Open" else
                    throw SecurityException("Do not expose provider errors")
            }
            val request = buildJsonObject {
                put("sender", "Casey"); put("contact_ref", ""); put("day", "2026-03-08")
                put("offset", 0); put("unread", false); put("count_only", false)
                put("thread", true); put("image_context", true)
            }
            val photos = search.search(request)
            val excerpts = photos.getValue("items").jsonArray.map { it.jsonObject }
            assertEquals(listOf("", "My SMS", "My MMS", "RCS", "MMS", "SMS"), excerpts.map { it.string("body") })
            assertEquals(listOf("59", "53"), inspected.map { it.lastPathSegment })
            assertEquals("Possible labels: Bicycle. Detected text: Open", excerpts[0].string("image_context"))
            assertEquals(JsonPrimitive(""), excerpts[2]["image_context"])
            assertEquals(JsonPrimitive(""), excerpts[4]["image_context"])
            assertFalse("image_context" in excerpts[1])
            assertTrue(photos.getValue("partial").jsonPrimitive.boolean)
            assertFalse(photos.toString().contains("content://"))
            assertFalse(photos.toString().contains("provider errors"))
            assertFalse(photos.toString().contains("image/jpeg"))
            assertFalse(photos.toString().contains("image_jpeg"))
            val captured = mutableListOf<Uri>()
            val direct = HomeTextSearch(app, dao, jpeg = {
                captured.add(it)
                "/9j/2Q=="
            }, describe = { throw AssertionError("Local descriptions are separate") })
            val discovery = direct.search(JsonObject(request + ("image_candidates" to JsonPrimitive(true))))
            val resolved = HomeTextSearch(app, dao).search(buildJsonObject {
                put("sender", "Casey"); put("contact_ref", ""); put("day", "2026-03-08")
                put("offset", 0); put("unread", false); put("count_only", false); put("resolve_only", true)
            })
            assertEquals(2, resolved.getValue("image_policy_refs").jsonArray.size)
            assertEquals(resolved["image_policy_refs"], discovery["image_policy_refs"])
            val discovered = discovery.getValue("items").jsonArray.map { it.jsonObject }
            assertEquals(3, discovered.mapNotNull { it["image_ref"] }.distinct().size)
            assertTrue(discovered.all { "image_context" !in it && "image_jpeg" !in it })
            assertEquals("", discovered.first().string("body"))
            assertTrue(captured.isEmpty())
            val upload = JsonObject(request + mapOf("image_input" to JsonPrimitive(true),
                "image_ref" to discovered.first().getValue("image_ref"),
                "contact_ref" to discovery.getValue("contact_ref")))
            val result = direct.search(upload)
            assertEquals(listOf("59"), captured.map { it.lastPathSegment })
            val parts = result.getValue("items").jsonArray.map { it.jsonObject }
            assertEquals(1, parts.count { "image_jpeg" in it })
            assertEquals("/9j/2Q==", parts.first().string("image_jpeg"))
            assertEquals("", parts.first().string("image_context"))
            assertFalse(result.toString().contains("content://"))
            assertTrue(parts.any { it.string("body") == "My SMS" })
            val unknown = search.search(JsonObject(request + ("sender" to JsonPrimitive("No Match"))))
            assertEquals("unknown", unknown.string("status"))
            assertEquals(2, inspected.size)
            val revoked = HomeTextSearch(app, dao, jpeg = {
                shadowOf(app).denyPermissions(Manifest.permission.READ_SMS)
                "/9j/2Q=="
            }).search(upload)
            assertFalse(revoked.toString().contains("image_jpeg"))
            assertTrue(revoked.getValue("partial").jsonPrimitive.boolean)
        } finally { db.close() }
    }
}
