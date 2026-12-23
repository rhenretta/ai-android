package com.personal.pixelagent.gatekeeper

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.drawable.Icon
import com.personal.pixelagent.PrivateModeTest.InMemoryAgentDao
import com.personal.pixelagent.PrivateModeTest.InMemorySharedPreferences
import com.personal.pixelagent.context.CommunicationContextEngine
import com.personal.pixelagent.context.SeenMessageTracker
import com.personal.pixelagent.data.local.NotificationRecordEntity
import com.personal.pixelagent.data.local.TriageTier
import com.personal.pixelagent.data.settings.SecureSettingsStore
import com.personal.pixelagent.network.JoanTransport
import com.personal.pixelagent.observability.TraceLogger
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class RichNotificationTest {
    private val app = RuntimeEnvironment.getApplication()
    private val shade = app.getSystemService(NotificationManager::class.java)
    private val manager = NotificationChannelsManager(app)
    private val dao = InMemoryAgentDao()
    private val cache = ActionIntentCache(dao)
    private val key = "0|${app.packageName}|42|front-door"
    private val title = "Front Door"
    private val body = "Someone is at your front door."

    private fun tap(action: String) = PendingIntent.getActivity(
        app, 0, Intent(action).setPackage(app.packageName), PendingIntent.FLAG_IMMUTABLE
    )

    private fun source() = Notification.Builder(app, "doorbell")
        .setSmallIcon(android.R.drawable.ic_menu_camera)
        .setContentTitle(title)
        .setContentText(body)
        .setContentIntent(tap("open"))

    private fun picture() = Notification.BigPictureStyle()
        .bigPicture(Bitmap.createBitmap(160, 90, Bitmap.Config.ARGB_8888))
        .setBigContentTitle("Person detected at Front Door")
        .setSummaryText("Porch camera")
        .setContentDescription("A visitor carrying a parcel")
        .showBigPictureWhenCollapsed(true)

    private fun capture(notification: Notification, postedAt: Long = 100L) {
        val entry = cache.captureFromNotification(key, app.packageName, "doorbell", title, notification, postedAt)
        if (entry.hasImage) {
            NotificationPreview.capture(app, app.packageName, notification)?.let { cache.attachPreview(entry, it) }
        }
    }

    private fun post(postedAt: Long = 100L, fullBody: String = body) {
        cache.bindRecordId(1L, key, postedAt)
        manager.postUrgentBreakthrough(
            recordId = 1L, appName = "Ring", title = title, body = body, fullBody = fullBody,
            cachedActions = cache.getByRecordId(1L), sourcePostedAt = postedAt
        )
    }

    private fun shown() = shade.activeNotifications.single().notification

    private fun assertPicture(notification: Notification) {
        val extras = notification.extras
        assertEquals(Notification.BigPictureStyle::class.java.name, extras.getString(Notification.EXTRA_TEMPLATE))
        assertNotNull(extras.getParcelable(Notification.EXTRA_PICTURE, Bitmap::class.java))
        assertEquals("A visitor carrying a parcel", extras.getCharSequence(Notification.EXTRA_PICTURE_CONTENT_DESCRIPTION))
        assertEquals("Person detected at Front Door", extras.getCharSequence(Notification.EXTRA_TITLE_BIG))
        assertEquals("Porch camera", extras.getCharSequence(Notification.EXTRA_SUMMARY_TEXT))
    }

    @Test fun screeningSeesOnlyTextAndRoutesALatePictureWithoutAnotherReview() = runBlocking {
        val prefs = InMemorySharedPreferences()
        val settings = SecureSettingsStore(prefs).apply { savePairing("test", "paired") }
        val logger = TraceLogger(dao)
        val requests = mutableListOf<JsonObject>()
        val transport = object : JoanTransport {
            override suspend fun request(op: String, body: JsonObject, id: String,
                                         onEvent: (JsonObject) -> Unit): JsonObject {
                assertEquals("triage", op)
                requests.add(body)
                return buildJsonObject {
                    put("tier", "URGENT")
                    put("rationale", "Visitors need attention")
                }
            }
        }
        val engine = NotificationTriageEngine(app, dao, settings, CommunicationContextEngine(app, dao),
            SeenMessageTracker(app, dao, settings, cache, manager, logger), transport, cache, manager, logger)
        val notice = CapturedNotificationPayload(key, null, app.packageName, "Ring", null, false,
            title, title, body, emptyList(), 100, false)
        capture(source().setWhen(100).build())
        engine.evaluateAndRoute(notice)
        assertEquals(body, shown().extras.getCharSequence(Notification.EXTRA_TEXT))
        capture(source().setWhen(110).setStyle(picture()).build(), 110)
        engine.evaluateAndRoute(notice.copy(postedAt = 110))
        assertPicture(shown())
        assertEquals(NotificationChannelsManager.CHANNEL_URGENT_SILENT, shown().channelId)
        assertEquals(1, requests.size)

        val next = notice.copy(postedAt = 90_000)
        capture(source().setWhen(90_000).setStyle(picture()).build(), next.postedAt)
        settings.stage(next)
        engine.evaluateAndRoute(next)
        assertPicture(shown())
        assertEquals(2, requests.size)
        assertTrue(requests.last().toString().contains(body))
        assertFalse(requests.last().toString().contains("carrying a parcel"))
        assertFalse(prefs.all.toString().contains("carrying a parcel"))
        assertEquals(body, dao.getLatestNotificationForKey(key)?.body)
        assertEquals(next.postedAt, shown().extras.getLong(NotificationChannelsManager.EXTRA_PIXEL_SOURCE_POSTED_AT))
    }

    @Test fun reEmitsTheDoorbellSnapshotCaptionAndOriginalActionsPrivately() {
        val original = source().setStyle(picture())
            .setSubText("Home")
            .addAction(Notification.Action.Builder(null, "Live view", tap("live"))
                .setAuthenticationRequired(true).build())
            .build()
        capture(original)
        post()

        val alert = shown()
        assertPicture(alert)
        assertTrue(alert.extras.getBoolean(Notification.EXTRA_SHOW_BIG_PICTURE_WHEN_COLLAPSED) ||
            alert.getLargeIcon() != null)
        assertEquals(title, alert.extras.getCharSequence(Notification.EXTRA_TITLE))
        assertEquals("Ring · Home", alert.extras.getCharSequence(Notification.EXTRA_SUB_TEXT))
        assertEquals(body, alert.extras.getCharSequence(Notification.EXTRA_TEXT))
        assertEquals(Notification.VISIBILITY_SECRET, alert.visibility)
        assertEquals(original.contentIntent, alert.contentIntent)
        val button = alert.actions.orEmpty().single()
        assertEquals("Live view", button.title)
        assertEquals(tap("live"), button.actionIntent)
        assertTrue(button.isAuthenticationRequired)
    }

    @Test fun keepsAThumbnailWhenTheSourceHasNoExpandedPicture() {
        val thumbnail = Bitmap.createBitmap(48, 48, Bitmap.Config.ARGB_8888)
        capture(source().setLargeIcon(Icon.createWithBitmap(thumbnail)).build())
        post()

        assertNotNull(shown().getLargeIcon())
        assertEquals(body, shown().extras.getCharSequence(Notification.EXTRA_TEXT))
    }

    @Test fun iconBackedSnapshotIsSizedForTheShadeAndEvictedSeparatelyFromTapActions() {
        val original = source().build().apply {
            extras.putParcelable(Notification.EXTRA_PICTURE_ICON,
                Icon.createWithBitmap(Bitmap.createBitmap(2048, 1024, Bitmap.Config.ARGB_8888)))
        }
        capture(original)
        post()
        val picture = checkNotNull(cache.getByRecordId(1L)?.preview?.picture)
        assertEquals(1024, picture.width)
        assertEquals(512, picture.height)
        for (id in 2L..10L) {
            capture(original, id * 100)
            cache.bindRecordId(id, key, id * 100)
        }
        assertNull(cache.getByRecordId(1L)?.preview)
        assertEquals(tap("open"), cache.getByRecordId(1L)?.contentIntent)
        cache.clear()
        assertNull(cache.getByRecordId(10L))
    }

    @Test fun inaccessibleImageIconsFallBackToTheTextAndOriginalTap() {
        for (uri in listOf("content://unrelated.provider/private", "file:///private/data", "https://example.org/photo")) {
            val original = source().setStyle(Notification.BigPictureStyle()
                .bigPicture(Icon.createWithContentUri(uri))).build()
            capture(original)
            post()
            assertEquals(Notification.BigTextStyle::class.java.name, shown().extras.getString(Notification.EXTRA_TEMPLATE))
            assertEquals(body, shown().extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
            assertEquals(tap("open"), shown().contentIntent)
        }
    }

    @Test fun latePhotoAfterDismissalStaysDismissedButAnotherVisitorWithTheSameTextIsNew() {
        val previous = NotificationRecordEntity(
            id = 1, sbnKey = key, packageName = app.packageName, appName = "Ring", sender = title,
            title = title, body = body, postedAt = 100, tier = TriageTier.URGENT,
            reasoningRationale = "Doorbell", clearedFromDigest = true
        )
        val late = CapturedNotificationPayload(key, null, app.packageName, "Ring", null, false,
            title, title, body, emptyList(), 2100, true)
        capture(source().setWhen(100).build())
        cache.bindRecordId(1L, key, 100L)
        capture(source().setWhen(2100).setStyle(picture()).build(), late.postedAt)
        assertTrue(previous.sameDelivery(late, "[]", cache.pictureUpdate(previous, late)))
        cache.bindRecordId(1L, key, late.postedAt, sameDelivery = true)
        val active = previous.copy(clearedFromDigest = false)
        val next = late.copy(postedAt = 60_000)
        capture(source().setWhen(60_000).build(), next.postedAt)
        assertFalse(active.sameDelivery(next, "[]", cache.pictureUpdate(active, next)))
        post(next.postedAt)
        assertNull(shown().extras.getParcelable(Notification.EXTRA_PICTURE, Bitmap::class.java))
    }

    @Test fun expandingAnAlertShowsTheFullOriginalTextBehindAShortPreview() {
        val original = source().setStyle(Notification.BigTextStyle()
            .bigText(body + " Additional details.".repeat(50))).build()
        // The framework caps a notification's text before the listener receives it.
        val fullBody = original.extras.getCharSequence(Notification.EXTRA_BIG_TEXT)!!.toString()
        assertTrue(fullBody.length > 500)
        capture(original)
        post(fullBody = fullBody)

        val extras = shown().extras
        assertEquals(body, extras.getCharSequence(Notification.EXTRA_TEXT))
        assertEquals(fullBody, extras.getCharSequence(Notification.EXTRA_BIG_TEXT))
    }

    @Test fun lateSnapshotAndActionUpdatesSilentlyRefreshTheSameAlert() {
        capture(source().build())
        post()
        val first = shade.activeNotifications.single()
        capture(source().setStyle(picture()).build(), 110L)
        cache.bindRecordId(1L, key, 110L, sameDelivery = true)
        manager.updateUrgentNotification(1L, cache.getByRecordId(1L), 100L, body)
        assertPicture(shown())
        assertTrue(shown().flags and Notification.FLAG_ONLY_ALERT_ONCE != 0)
        assertEquals(Notification.GROUP_ALERT_SUMMARY, shown().groupAlertBehavior)

        capture(source().setContentIntent(tap("updated")).build(), 120L)
        cache.bindRecordId(1L, key, 120L, sameDelivery = true)
        manager.updateUrgentNotification(1L, cache.getByRecordId(1L), 100L, body)
        val refreshed = shade.activeNotifications.single()
        assertEquals(first.tag, refreshed.tag)
        assertEquals(first.id, refreshed.id)
        assertEquals(100L, refreshed.notification.extras.getLong(NotificationChannelsManager.EXTRA_PIXEL_SOURCE_POSTED_AT))
        assertEquals(tap("updated"), refreshed.notification.contentIntent)
        assertPicture(refreshed.notification)
    }

    @Test fun lateSnapshotCannotOverwriteANewerAlertOrReviveADismissedOne() {
        capture(source().setStyle(picture()).build())
        cache.bindRecordId(1L, key, 100L)
        val stale = checkNotNull(cache.getByRecordId(1L))
        capture(source().setContentIntent(tap("next")).build(), 200L)
        post(200L)
        manager.updateUrgentNotification(1L, stale, 100L, body)
        assertEquals(tap("next"), shown().contentIntent)
        assertEquals(Notification.BigTextStyle::class.java.name, shown().extras.getString(Notification.EXTRA_TEMPLATE))

        val current = shade.activeNotifications.single()
        shade.cancel(current.tag, current.id)
        manager.updateUrgentNotification(1L, cache.getByRecordId(1L), 200L, body)
        assertTrue(shade.activeNotifications.isEmpty())
    }

    @Test fun delayedReviewCannotBindANewerSnapshotOrTapTargetSharingItsKey() {
        capture(source().build())
        capture(source().setStyle(picture()).setContentIntent(tap("next")).build(), 200L)
        post(100L)
        assertNull(shown().extras.getParcelable(Notification.EXTRA_PICTURE, Bitmap::class.java))
        assertNotEquals(tap("next"), shown().contentIntent)
    }
}
