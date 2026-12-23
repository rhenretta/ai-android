package com.personal.pixelagent.network

import android.os.SystemClock
import java.util.UUID
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.serialization.json.*

/** A foreground composer on the unlocked primary phone authenticates its own
 * typed turns. A voice session only binds replies to the current conversation.
 * A handoff transfers the pending question without any typed authentication. */
internal class TextingSessions(
    private val scope: CoroutineScope,
    private val eligible: () -> Boolean,
    private val ended: (String) -> Unit,
    private val clock: () -> Long = SystemClock::elapsedRealtime
) {
    private class Session(val id: String = UUID.randomUUID().toString()) {
        var deadline = 0L
        var followup = false
    }

    private var foreground = false
    private var typed: Session? = null
    private var voice: Session? = null
    private var transfer: Session? = null
    private var transferUntil = 0L
    private var timer: Job? = null

    @Synchronized fun chatForeground(active: Boolean) {
        foreground = active
        if (!active) endChat()
    }

    @Synchronized fun endChat() {
        typed?.let { ended(it.id) }
        typed = null
        update()
    }

    // MainActivity pauses while opening the microphone overlay. Keep the old
    // draft until the first voice request has reached Joan.
    @Synchronized fun prepareHandoff() {
        expire()
        val previous = typed ?: return
        if (!foreground || !eligible() || !previous.followup) return
        transfer?.let { ended(it.id) }
        transfer = previous
        transferUntil = minOf(clock() + 30_000, previous.deadline.takeIf { it > 0 } ?: Long.MAX_VALUE)
        typed = null
        update()
    }

    @Synchronized fun startVoice() {
        if (!eligible()) return
        expire()
        voice?.let { ended(it.id) }
        voice = Session()
        update()
    }

    @Synchronized fun stopVoice() {
        voice?.let { ended(it.id) }
        transfer?.let { ended(it.id) }
        transfer = null
        voice = null
        update()
    }

    @Synchronized fun clear(notify: Boolean = true) {
        if (notify) listOfNotNull(typed, transfer, voice).forEach { ended(it.id) }
        typed = null
        voice = null
        transfer = null
        update()
    }

    @Synchronized fun fields(op: String): JsonObject {
        expire()
        return buildJsonObject {
            if (!eligible()) return@buildJsonObject
            if (op == "chat" && foreground) {
                // Expiry retires a previous question. A later foreground
                // request gets its own fresh ID without another unlock.
                val active = typed ?: Session().also {
                    it.deadline = clock() + 120_000
                    typed = it
                }
                put("text_session", active.id)
                put("text_authenticated", true)
                active.followup = false
            } else if (op == "voice") {
                voice?.let {
                    put("text_session", it.id)
                    transfer?.let { previous -> put("text_handoff", previous.id) }
                }
            }
        }.also { update() }
    }

    @Synchronized fun valid(id: String): Boolean {
        expire()
        return eligible() && ((foreground && typed?.id == id && typed!!.deadline > clock()) || voice?.id == id)
    }

    @Synchronized fun result(fields: JsonObject, result: JsonObject) {
        val id = fields.string("text_session")
        if (id.isEmpty() || !valid(id)) return
        val active = listOfNotNull(typed, voice).firstOrNull { it.id == id } ?: return
        if (active === voice && transfer?.id == fields.string("text_handoff")) {
            transfer?.let { ended(it.id) }
            transfer = null
        }
        active.followup = result["text_followup"] == JsonPrimitive(true)
        val remaining = (result["text_session_seconds"] as? JsonPrimitive)?.intOrNull
        if (remaining != null && (active === voice || active.deadline > 0)) {
            val reported = clock() + remaining.coerceIn(0, 120) * 1000L
            if (remaining > 0) active.deadline = minOf(active.deadline.takeIf { it > 0 } ?: reported, reported)
            else if (active.deadline > 0) invalidate(id)
        }
        update()
    }

    @Synchronized fun invalidate(id: String) {
        if (id == typed?.id) typed = null
        if (id == voice?.id) voice = Session()
        if (id == transfer?.id) transfer = null
        update()
    }

    private fun expire() {
        if (!eligible()) {
            clear()
            return
        }
        val now = clock()
        for (s in listOfNotNull(typed, voice, transfer)) {
            if (s.deadline in 1..now || (s === transfer && transferUntil <= now)) {
                ended(s.id)
                invalidate(s.id)
            }
        }
    }

    private fun update() {
        if (typed == null && voice == null && transfer == null) {
            timer?.cancel()
            timer = null
        } else if (timer == null) {
            timer = scope.launch {
                while (true) {
                    delay(500)
                    synchronized(this@TextingSessions) {
                        expire()
                        update()
                    }
                }
            }
        }
    }
}
