package com.personal.pixelagent.network

import android.app.Application
import android.app.Notification
import android.app.Person
import android.content.ContextWrapper
import android.content.pm.PackageManager
import android.content.pm.ProviderInfo
import android.net.Uri
import android.os.Process
import android.service.notification.StatusBarNotification
import com.personal.pixelagent.data.local.SavedTextAlert
import com.personal.pixelagent.data.local.TriageTier
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ActiveMessagePhotosTest {
    private val messages = "com.google.android.apps.messaging"
    private val app get() = RuntimeEnvironment.getApplication()
    private val uri = Uri.parse("content://messaging.test/photo/3")

    private fun incoming(
        address: Uri = uri, group: Boolean = false, pkg: String = messages
    ): StatusBarNotification {
        val author = Person.Builder().setName("Taylor").build()
        val local = Person.Builder().setName("Owner").build()
        val style = Notification.MessagingStyle(local).setGroupConversation(group)
            .addMessage(Notification.MessagingStyle.Message("Photo", 333L, author).setData("image/png", address))
        val notification = Notification.Builder(app, "texts").setStyle(style).build()
        return StatusBarNotification(pkg, pkg, 123, null, 1, 1, 0, notification, Process.myUserHandle(), 334L)
    }

    @Test fun onlyAnExactActiveIncomingVersionFromTheGrantedMessagesProviderCanBeRead() {
        var permitted = false
        val context = object : ContextWrapper(app) {
            override fun checkUriPermission(uri: Uri, pid: Int, uid: Int, modeFlags: Int): Int =
                if (permitted) PackageManager.PERMISSION_GRANTED else PackageManager.PERMISSION_DENIED
        }
        val active = ActiveMessagePhotos(context)
        val sbn = incoming()
        val saved = SavedTextAlert(sbn.key, "Taylor", "Photo", "[]", 334L, 333L, TriageTier.URGENT, false)
        val source = PhotoSource.Notice(saved)
        assertNull(active.attachment(source, sbn))
        shadowOf(app.packageManager).addOrUpdateProvider(ProviderInfo().apply {
            packageName = messages
            name = "TestProvider"
            authority = "messaging.test"
            exported = true
        })
        assertNull(active.attachment(source, sbn))
        permitted = true
        assertEquals(uri, active.attachment(source, sbn))
        for (notice in listOf(saved.copy(postedAt = 332L), saved.copy(sender = "Other"), saved.copy(body = "X"),
                saved.copy(latestMessageAt = 332L), saved.copy(sbnKey = "other"))) {
            assertNull(active.attachment(PhotoSource.Notice(notice), sbn))
        }
        for (wrong in listOf(incoming(group = true), incoming(pkg = "other"), incoming(Uri.parse("file:///private")),
                incoming(Uri.parse("content://other/photo")), incoming(Uri.parse("content://2@messaging.test/photo")))) {
            assertNull(active.attachment(source, wrong))
        }
    }
}
