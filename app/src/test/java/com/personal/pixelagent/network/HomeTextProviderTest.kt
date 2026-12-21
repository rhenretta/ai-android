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

    inner class FakeProvider : ContentProvider() {
        @Volatile var lookupLock: PowerManager.WakeLock? = null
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
                    assertEquals(listOf(Phone.CONTENT_ITEM_TYPE, Nickname.CONTENT_ITEM_TYPE,
                        StructuredName.CONTENT_ITEM_TYPE), args!!.toList())
                    assertEquals("${Data.MIMETYPE} IN (?, ?, ?)", selection)
                    addRow(arrayOf(1, "key", "Casey Bell", Nickname.CONTENT_ITEM_TYPE, "Rex", null))
                    addRow(arrayOf(1, "key", "Casey Bell", StructuredName.CONTENT_ITEM_TYPE, "Casey Ford", "Dr"))
                    addRow(arrayOf(1, "key", "Casey Bell", Phone.CONTENT_ITEM_TYPE, "+12025550112", "+12025550112"))
                    // A nickname without a phone number cannot own an SMS.
                    addRow(arrayOf(2, "unreachable", "Another", Nickname.CONTENT_ITEM_TYPE, "Rex", null))
                }
                Sms.Inbox.CONTENT_URI -> {
                    assertEquals(start.toString(), args!![0])
                    assertEquals(Sms.MESSAGE_TYPE_INBOX.toString(), args[2])
                    addRow(arrayOf("+12025550112", "SMS", start + 1000, 1))
                }
                Mms.Inbox.CONTENT_URI -> {
                    assertEquals((start / 1000).toString(), args!![0])
                    assertEquals(Mms.MESSAGE_BOX_INBOX.toString(), args[2])
                    addRow(arrayOf(42, start / 1000 + 2, 0))
                }
                Mms.Part.CONTENT_URI -> {
                    assertEquals(listOf("42", "text/plain"), args!!.toList())
                    addRow(arrayOf(42, "MMS"))
                }
                Mms.Addr.getAddrUriForMessage("42") -> {
                    addRow(arrayOf("+12025550111", 151))
                    addRow(arrayOf("+12025550112", 137))
                }
                else -> throw AssertionError(uri)
            }
        }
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
        } finally { db.close() }
    }
}
