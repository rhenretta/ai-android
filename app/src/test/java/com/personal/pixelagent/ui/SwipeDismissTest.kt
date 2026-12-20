package com.personal.pixelagent.ui

import android.app.Application
import android.app.NotificationManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.room.Room
import com.personal.pixelagent.data.local.AppDatabase
import com.personal.pixelagent.data.local.NotificationRecordEntity
import com.personal.pixelagent.data.local.TriageTier
import com.personal.pixelagent.gatekeeper.NotificationChannelsManager
import com.personal.pixelagent.ui.components.SwipeNotificationRow
import com.personal.pixelagent.ui.theme.JoanTheme
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class SwipeDismissTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val alert = NotificationRecordEntity(
        id = 1, sbnKey = "chat", packageName = "example.chat", appName = "Chat", sender = "Pat",
        title = "Pat", body = "First", reasoningRationale = "Direct", postedAt = 100, tier = TriageTier.URGENT
    )
    private val held = alert.copy(id = 2, sbnKey = "parcel", sender = "Parcel", tier = TriageTier.SUMMARY)

    @Test fun eitherDirectionRemovesOneRowWhileTapsAndShortDragsDoNotDismiss() {
        val rows = mutableStateOf(listOf(alert, held))
        val opened = mutableListOf<Long>()
        val dismissed = mutableListOf<Long>()
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent {
            JoanTheme {
                Column {
                    rows.value.forEach { item ->
                        SwipeNotificationRow(item, { opened.add(it) }) {
                            dismissed.add(it.id)
                            rows.value = rows.value - it
                            true
                        }
                    }
                }
            }
        }
        val first = compose.onNodeWithText("Pat")
        first.performClick()
        first.performTouchInput { swipe(center, center + Offset(width * .1f, 0f), durationMillis = 800) }
        compose.waitForIdle()
        assertEquals(listOf(alert.id), opened)
        assertTrue(dismissed.isEmpty())
        first.performTouchInput { swipeLeft() }
        first.assertDoesNotExist()
        assertEquals(listOf(alert.id), dismissed)
        val second = compose.onNodeWithText("Parcel")
        second.assertIsDisplayed().performTouchInput { swipeRight() }
        second.assertDoesNotExist()
        assertEquals(listOf(alert.id, held.id), dismissed)
    }

    @Test fun accessibleDismissalCanBeRetriedAfterFailureAndDoesNotTransferToReplacement() {
        val row = mutableStateOf(alert)
        val dismissed = mutableListOf<NotificationRecordEntity>()
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent {
            JoanTheme {
                SwipeNotificationRow(row.value, {}) {
                    dismissed.add(it)
                    false
                }
            }
        }
        val first = compose.onNodeWithText("Pat")
        first.performSemanticsAction(SemanticsActions.Dismiss)
        first.assertIsDisplayed()
        assertEquals(listOf(alert), dismissed)
        first.performTouchInput { swipeLeft() }
        first.assertIsDisplayed()
        assertEquals(listOf(alert, alert), dismissed)
        compose.runOnIdle { row.value = alert.copy(body = "Next", postedAt = 200) }
        compose.onNodeWithText("Next").assertIsDisplayed()
        assertEquals(2, dismissed.size)
    }

    @Test fun verticalScrollingAndAnUpdateDuringADragNeverDismissAnItem() {
        val list = LazyListState()
        val first = mutableStateOf(alert)
        val dismissed = mutableListOf<Long>()
        val activity = Robolectric.buildActivity(ComponentActivity::class.java).setup().get()
        activity.setContent {
            JoanTheme {
                LazyColumn(state = list) {
                    items(40, key = { it }) { index ->
                        val record = if (index == 0) first.value else alert.copy(id = index + 1L, sender = "Row $index")
                        SwipeNotificationRow(record, {}, { dismissed.add(it.id); true })
                    }
                }
            }
        }
        val row = compose.onNodeWithText("Pat")
        row.performTouchInput {
            down(centerRight)
            moveTo(center)
        }
        compose.runOnIdle { first.value = alert.copy(body = "Replaced", postedAt = 300) }
        compose.onNodeWithText("Replaced").performTouchInput { up() }
        compose.onNodeWithText("Replaced").assertIsDisplayed()
        compose.onNodeWithText("Row 2").performTouchInput {
            swipe(center, center - Offset(0f, height * 2f), durationMillis = 400)
        }
        compose.runOnIdle {
            assertTrue(list.firstVisibleItemIndex > 0)
            assertTrue(dismissed.isEmpty())
        }
    }

    @Test fun roomDismissAndUndoCompareTheEntireVersionAndKeepHistory() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, AppDatabase::class.java).build()
        try {
            val dao = db.agentDao()
            val offline = alert.copy(id = 3, sbnKey = "chat2", tier = TriageTier.PASSTHROUGH_ERROR)
            val blocked = alert.copy(id = 4, sbnKey = "ad", tier = TriageTier.SPAM)
            listOf(alert, held, offline, blocked).forEach { dao.insertNotificationRecord(it) }
            assertFalse(dao.setInboxDismissed(blocked, true))
            assertTrue(dao.setInboxDismissed(alert, true))
            assertFalse(dao.setInboxDismissed(alert, true))
            assertEquals(listOf(offline), dao.observeActiveAlerts().first())
            assertTrue(dao.setInboxDismissed(held, true))
            assertTrue(dao.getActiveDigestItems().isEmpty())
            assertTrue(dao.getAllUnseenNotifications().single() == offline)
            assertEquals(3, dao.observeNotificationHistory(101, "", 10).first().size)
            assertTrue(dao.setInboxDismissed(held, false))
            assertEquals(listOf(held), dao.getActiveDigestItems())
            assertTrue(dao.setInboxDismissed(offline, true))
            val replacement = alert.copy(id = 5, postedAt = 110, body = "Second")
            dao.insertNotificationRecord(replacement)
            assertFalse(dao.setInboxDismissed(alert, false))
            assertEquals(listOf(replacement), dao.observeActiveAlerts().first())
            dao.insertNotificationRecord(replacement.copy(body = "Edited"))
            assertFalse(dao.setInboxDismissed(replacement, true))
            dao.insertNotificationRecord(replacement.copy(tier = TriageTier.SUMMARY))
            assertFalse(dao.setInboxDismissed(replacement, true))
            assertEquals(2, dao.getActiveDigestItems().size)
        } finally {
            db.close()
        }
    }

    @Test fun aNewerAndroidAlertUsingTheSameTagSurvivesAnOlderSwipe() {
        val app = RuntimeEnvironment.getApplication()
        val channels = NotificationChannelsManager(app)
        val shade = app.getSystemService(NotificationManager::class.java)
        fun post(item: NotificationRecordEntity) {
            channels.postUrgentBreakthrough(
                recordId = item.id, sourcePostedAt = item.postedAt, title = item.title,
                body = item.body, appName = item.appName, cachedActions = null,
                isErrorPassthrough = false, allowSound = false, conversationKey = "same-thread"
            )
        }
        post(alert)
        val next = alert.copy(id = 2, postedAt = 120)
        post(next)
        channels.cancelDismissedAlert(alert)
        channels.cancelDismissedAlert(next.copy(postedAt = 100))
        assertEquals(1, shade.activeNotifications.size)
        channels.cancelDismissedAlert(next)
        assertTrue(shade.activeNotifications.isEmpty())
    }
}
