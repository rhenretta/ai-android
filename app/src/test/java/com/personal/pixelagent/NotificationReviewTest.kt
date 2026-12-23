package com.personal.pixelagent

import com.personal.pixelagent.PrivateModeTest.InMemorySharedPreferences
import com.personal.pixelagent.agent.TriageVerdict
import com.personal.pixelagent.data.local.NotificationRecordEntity
import com.personal.pixelagent.data.local.TriageTier
import com.personal.pixelagent.data.settings.SecureSettingsStore
import com.personal.pixelagent.gatekeeper.BurstCoalescer
import com.personal.pixelagent.gatekeeper.CapturedNotificationPayload
import com.personal.pixelagent.gatekeeper.sameDelivery
import com.personal.pixelagent.gatekeeper.NotificationReview
import com.personal.pixelagent.gatekeeper.NotificationReviewer
import com.personal.pixelagent.gatekeeper.ReviewIssue
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.delay
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class NotificationReviewTest {
    private val reviewer = NotificationReviewer()
    private val verdict = TriageVerdict("Routine update", TriageTier.SUMMARY)
    private val item = CapturedNotificationPayload("a", null, "chat.app", "Chat", "msg", false,
        "Alex", "Alex", "Hello", emptyList(), 101, true, false, latestMessageAt = 99)

    @Test fun anActionUpdateCannotReplayAnUnreviewedMessage() {
        val saved = NotificationRecordEntity(sbnKey = item.sbnKey, packageName = item.packageName, appName = item.appName,
            sender = item.sender, title = item.title, body = item.body, category = item.category, postedAt = item.postedAt,
            reasoningRationale = "Unreviewed", tier = TriageTier.PASSTHROUGH_ERROR,
            errorContext = "Review timed out", latestMessageAt = item.latestMessageAt)
        assertTrue(saved.sameDelivery(item.copy(postedAt = 110), "[]"))
        assertFalse(saved.sameDelivery(item.copy(postedAt = 110, latestMessageAt = 108), "[]"))
    }

    @Test fun onlyFinishingTheLastSavedNotificationClearsARecoveryWarning() {
        val store = SecureSettingsStore(InMemorySharedPreferences())
        assertTrue(store.stage(item))
        assertTrue(store.stage(item.copy(sbnKey = "b")))
        store.setLastDegradedError(SecureSettingsStore.RECOVERY_WARNING)
        store.finished("a", 101)
        assertEquals(SecureSettingsStore.RECOVERY_WARNING, store.state.value.lastDegradedError)
        store.finished("b", 101)
        assertNull(store.state.value.lastDegradedError)
    }

    @Test fun acceptsOneAnswerAfterTheOldCutoffAndAfterTheFullServerBudgetPlusTransit() = runTest {
        for (latency in listOf(5_121L, 12_400L)) {
            var calls = 0
            val start = currentTime
            val review = reviewer.review(false, { true }) {
                calls++
                delay(latency)
                verdict
            }
            assertEquals(NotificationReview(verdict = verdict), review)
            assertEquals(latency, currentTime - start)
            assertEquals(1, calls)
        }
    }

    @Test fun deadlineCancelsTheOriginalRequestOnce() = runTest {
        var starts = 0
        var cancellations = 0
        val pending = async {
            reviewer.review(false, { true }) {
                starts++
                try {
                    awaitCancellation()
                } finally {
                    cancellations++
                }
            }
        }
        advanceTimeBy(13_999L)
        assertFalse(pending.isCompleted)
        advanceTimeBy(1L)
        runCurrent()
        assertTrue(pending.isCompleted)
        assertEquals(NotificationReview(issue = ReviewIssue.TIMED_OUT), pending.await())
        assertEquals(1, starts)
        assertEquals(1, cancellations)
    }

    @Test fun fourIndependentReviewsStartTogetherAndQueueTimeCountsAgainstTheDeadline() = runTest {
        val release = CompletableDeferred<Unit>()
        val starts = mutableListOf<Pair<Int, Long>>()
        val reviews = List(5) { index ->
            async {
                reviewer.review(false, { true }) {
                    starts.add(index to currentTime)
                    if (index < 4) release.await() else delay(2_000L)
                    verdict
                }
            }
        }
        runCurrent()
        assertEquals(List(4) { it to 0L }, starts)
        advanceTimeBy(13_000L)
        release.complete(Unit)
        runCurrent()
        assertEquals(5, starts.size)
        assertEquals(4 to 13_000L, starts.last())
        reviews.take(4).forEach { assertEquals(NotificationReview(verdict = verdict), it.await()) }
        assertEquals(NotificationReview(issue = ReviewIssue.TIMED_OUT), reviews.last().await())
        assertEquals(14_000L, currentTime)
    }

    @Test fun newerNotificationCancelsTheOldReviewWithoutPublishingAnError() = runTest {
        val starts = mutableListOf<String>()
        val published = mutableListOf<Pair<String, NotificationReview>>()
        val coalescer = BurstCoalescer<String>(backgroundScope, 150L) { _, version ->
            val review = reviewer.review(false, { true }) {
                starts.add(version)
                if (version == "old") delay(12_000L)
                verdict
            }
            published.add(version to review)
        }
        coalescer.submit("thread", "old")
        advanceTimeBy(6_000L)
        assertEquals(listOf("old"), starts)
        assertTrue(published.isEmpty())
        coalescer.submit("thread", "new")
        advanceTimeBy(200L)
        assertEquals(listOf("old", "new"), starts)
        advanceTimeBy(14_000L)
        assertEquals(listOf("new" to NotificationReview(verdict = verdict)), published)
    }

    @Test fun journalRecoveryAndDisabledFilteringNeverContactJoan() = runTest {
        var calls = 0
        val request: suspend () -> TriageVerdict = {
            calls++
            verdict
        }
        assertEquals(NotificationReview(issue = ReviewIssue.RECOVERED), reviewer.review(true, { true }, request))
        assertEquals(NotificationReview(issue = ReviewIssue.DISABLED), reviewer.review(false, { false }, request))
        assertEquals(0, calls)
        assertEquals(0L, currentTime)
    }

    @Test fun aFailedRequestIsReportedOnceWithoutWaitingForTheDeadline() = runTest {
        var calls = 0
        val result = reviewer.review(false, { true }) {
            calls++
            throw IOException("Request interrupted")
        }
        assertEquals(NotificationReview(issue = ReviewIssue.FAILED), result)
        assertEquals(1, calls)
        assertEquals(0L, currentTime)
    }

    @Test fun startupRemovesOnlyTheObsoleteConnectionWarning() {
        val prefs = InMemorySharedPreferences()
        val key = "last_degraded_error"
        prefs.edit().putString(key, "Using local rules. Joan is unavailable.").apply()
        assertNull(SecureSettingsStore(prefs).state.value.lastDegradedError)
        assertFalse(prefs.contains(key))

        val pending = "Notification saved. Waiting for recovery."
        prefs.edit().putString(key, pending).apply()
        assertEquals(pending, SecureSettingsStore(prefs).state.value.lastDegradedError)
        assertEquals(pending, prefs.getString(key, null))
    }
}
