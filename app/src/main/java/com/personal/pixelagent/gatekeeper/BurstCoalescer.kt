package com.personal.pixelagent.gatekeeper

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

/**
 * Coalesces updates for a notification key and cancels superseded work, even after evaluation starts.
 */
class BurstCoalescer<T>(
    private val scope: CoroutineScope,
    private val windowMillis: Long = 800L,
    private val onReady: suspend (key: String, latestPayload: T) -> Unit
) {
    private val lock = Any()
    private val pendingJobs = HashMap<String, PendingJob<T>>()

    fun submit(key: String, payload: T) {
        val job = scope.launch(start = CoroutineStart.LAZY) {
            delay(windowMillis)
            onReady(key, payload)
        }
        val previous = synchronized(lock) { pendingJobs.put(key, PendingJob(payload, job)) }
        previous?.job?.cancel()
        job.invokeOnCompletion {
            synchronized(lock) {
                if (pendingJobs[key]?.job === job) pendingJobs.remove(key)
            }
        }
        job.start()
    }

    fun cancel(key: String, matches: (T) -> Boolean = { true }) {
        val removed = synchronized(lock) {
            val pending = pendingJobs[key]
            if (pending != null && matches(pending.payload)) pendingJobs.remove(key) else null
        }
        removed?.job?.cancel()
    }

    private data class PendingJob<T>(val payload: T, val job: Job)
}
