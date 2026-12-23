package com.personal.pixelagent.gatekeeper

import com.personal.pixelagent.agent.TriageVerdict
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withTimeoutOrNull

// The Jetson allows 12 seconds for triage. Include transport and local preparation
// in a single phone deadline, even when a burst fills all four slots.
private const val REVIEW_TIMEOUT_MS = 14_000L

internal enum class ReviewIssue(val description: String) {
    RECOVERED("The phone recovered this notification after a restart."),
    DISABLED("Review was off when the phone processed this notification."),
    TIMED_OUT("This notification’s review timed out."),
    FAILED("Joan couldn’t finish reviewing this notification.")
}

internal data class NotificationReview(val verdict: TriageVerdict? = null, val issue: ReviewIssue? = null)

internal class NotificationReviewer {
    private val slots = Semaphore(4)

    suspend fun review(
        recovering: Boolean,
        enabled: () -> Boolean,
        request: suspend () -> TriageVerdict
    ): NotificationReview {
        currentCoroutineContext().ensureActive()
        if (recovering) return NotificationReview(issue = ReviewIssue.RECOVERED)
        if (!enabled()) return NotificationReview(issue = ReviewIssue.DISABLED)
        return try {
            withTimeoutOrNull(REVIEW_TIMEOUT_MS) {
                slots.withPermit {
                    if (!enabled()) return@withPermit NotificationReview(issue = ReviewIssue.DISABLED)
                    NotificationReview(verdict = request())
                }
            } ?: NotificationReview(issue = ReviewIssue.TIMED_OUT)
        } catch (cancelled: CancellationException) {
            // A newer notification or a dismissal wins. Never deliver the old one.
            throw cancelled
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            NotificationReview(issue = ReviewIssue.FAILED)
        }
    }
}
