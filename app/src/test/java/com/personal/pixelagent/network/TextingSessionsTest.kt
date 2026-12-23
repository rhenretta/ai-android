package com.personal.pixelagent.network

import kotlinx.coroutines.delay
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class TextingSessionsTest {
    private fun result(seconds: Int, followup: Boolean = false) = buildJsonObject {
        put("text_session_seconds", seconds)
        put("text_followup", followup)
    }

    @Test fun foregroundTypedTurnIsAuthenticatedImmediatelyAndExpiredQuestionsDoNotFollow() = runTest {
        var now = 10_000L
        val ended = mutableListOf<String>()
        val sessions = TextingSessions(backgroundScope, { true }, { ended += it }, { now })
        assertTrue(sessions.fields("chat").isEmpty())
        sessions.chatForeground(true)
        val chat = sessions.fields("chat")
        val id = chat.string("text_session")
        assertTrue(id.isNotEmpty())
        assertEquals(JsonPrimitive(true), chat["text_authenticated"])
        assertTrue(sessions.valid(id))
        now += 91_000
        sessions.result(chat, result(120, true))
        assertTrue(sessions.valid(id))
        now += 29_000
        assertFalse(sessions.valid(id))
        assertEquals(listOf(id), ended)
        val next = sessions.fields("chat")
        assertNotEquals(id, next.string("text_session"))
        assertEquals(JsonPrimitive(true), next["text_authenticated"])
        sessions.prepareHandoff()
        sessions.chatForeground(false)
        assertFalse(sessions.valid(next.string("text_session")))
        assertTrue(sessions.fields("chat").isEmpty())
        sessions.startVoice()
        assertFalse("text_handoff" in sessions.fields("voice"))
    }

    @Test fun lockedPrivateDemotedAndDisconnectedSessionsCannotResumeAfterEligibilityReturns() = runTest {
        var eligible = false
        val ended = mutableListOf<String>()
        val sessions = TextingSessions(backgroundScope, { eligible }, { ended += it }, { 12_000 })
        sessions.chatForeground(true)
        assertTrue(sessions.fields("chat").isEmpty())
        eligible = true
        val first = sessions.fields("chat").string("text_session")
        assertTrue(sessions.valid(first))
        eligible = false
        assertFalse(sessions.valid(first))
        assertTrue(sessions.fields("chat").isEmpty())
        eligible = true
        assertFalse(sessions.valid(first))
        val second = sessions.fields("chat").string("text_session")
        assertNotEquals(first, second)
        sessions.clear(notify = false)
        assertFalse(sessions.valid(second))
        assertNotEquals(second, sessions.fields("chat").string("text_session"))
        assertEquals(listOf(first), ended)
    }

    @Test fun voiceCannotReuseTypedAuthenticationOrTransferWithoutExplicitHandoff() = runTest {
        val sessions = TextingSessions(backgroundScope, { true }, {}, { 12_000 })
        sessions.chatForeground(true)
        val chat = sessions.fields("chat")
        sessions.result(chat, result(120, true))
        assertTrue(sessions.fields("voice").isEmpty())
        sessions.startVoice()
        val voice = sessions.fields("voice")
        assertNotEquals(chat.string("text_session"), voice.string("text_session"))
        assertFalse("text_authenticated" in voice || "text_handoff" in voice)
        sessions.result(voice, result(120))
        sessions.chatForeground(false)
        assertTrue(sessions.fields("chat").isEmpty())
        assertFalse(sessions.valid(chat.string("text_session")))
        assertTrue(sessions.valid(voice.string("text_session")))
        assertTrue(sessions.fields("locked_voice").isEmpty())
    }

    @Test fun handoffTransfersOnlyThePendingQuestionUntilJoanAnswers() = runTest {
        val ended = mutableListOf<String>()
        val sessions = TextingSessions(backgroundScope, { true }, { ended += it }, { 42_000 })
        sessions.chatForeground(true)
        val chat = sessions.fields("chat")
        val typedId = chat.string("text_session")
        sessions.result(chat, result(118, true))
        sessions.prepareHandoff()
        sessions.chatForeground(false)
        sessions.startVoice()
        val voice = sessions.fields("voice")
        val id = voice.string("text_session")
        assertNotEquals(typedId, id)
        assertFalse(sessions.valid(typedId))
        assertTrue(sessions.valid(id))
        assertEquals(typedId, voice.string("text_handoff"))
        assertFalse("text_authenticated" in voice)
        assertTrue(ended.isEmpty())
        sessions.result(voice, result(110))
        assertEquals(listOf(typedId), ended)
        assertTrue(sessions.valid(id))
        assertFalse("text_handoff" in sessions.fields("voice"))
        sessions.stopVoice()
        assertFalse(sessions.valid(id))
        assertEquals(listOf(typedId, id), ended)
    }

    @Test fun voiceReplyLifetimeCanOnlyShrinkAndEndsOnInvalidationOrLock() = runTest {
        var now = 9_000L
        var unlocked = true
        val ended = mutableListOf<String>()
        val sessions = TextingSessions(backgroundScope, { unlocked }, { ended += it }, { now })
        sessions.startVoice()
        val voice = sessions.fields("voice")
        sessions.result(voice, result(120))
        now += 101_000
        sessions.result(voice, result(120))
        assertTrue(sessions.valid(voice.string("text_session")))
        now += 19_000
        val second = sessions.fields("voice")
        assertNotEquals(voice, second)
        sessions.result(voice, result(120))
        assertFalse(sessions.valid(voice.string("text_session")))
        assertTrue(sessions.valid(second.string("text_session")))
        sessions.result(second, result(80))
        sessions.invalidate(second.string("text_session"))
        assertFalse(sessions.valid(second.string("text_session")))
        val third = sessions.fields("voice")
        assertNotEquals(second, third)
        sessions.result(third, result(60))
        unlocked = false
        delay(501)
        unlocked = true
        assertTrue(sessions.fields("voice").isEmpty())
        assertFalse(sessions.valid(third.string("text_session")))
        assertEquals(listOf(voice, third).map { it.string("text_session") }, ended)
    }

    @Test fun expiredHandoffCannotAuthorizeACanceledOrLaterVoiceConversation() = runTest {
        var now = 10_000L
        val ended = mutableListOf<String>()
        val sessions = TextingSessions(backgroundScope, { true }, { ended += it }, { now })
        sessions.chatForeground(true)
        val draft = sessions.fields("chat")
        sessions.result(draft, result(120, true))
        sessions.prepareHandoff()
        sessions.chatForeground(false)
        now += 30_001
        sessions.startVoice()
        assertFalse("text_handoff" in sessions.fields("voice"))
        assertEquals(listOf(draft.string("text_session")), ended)
        sessions.clear(notify = false)
        assertTrue(sessions.fields("voice").isEmpty())
        assertEquals(1, ended.size)
    }

    @Test fun muteThenUnmuteRetiresOldQuestionEvenIfADelayedReplyArrives() = runTest {
        val ended = mutableListOf<String>()
        val sessions = TextingSessions(backgroundScope, { true }, { ended += it }, { 1000L })
        sessions.startVoice()
        val first = sessions.fields("voice")
        sessions.result(first, result(120, true))
        sessions.stopVoice()
        assertEquals(listOf(first.string("text_session")), ended)
        assertTrue(sessions.fields("voice").isEmpty())
        sessions.startVoice()
        sessions.result(first, result(119))
        val fresh = sessions.fields("voice").string("text_session")
        assertNotEquals(first.string("text_session"), fresh)
        assertTrue(sessions.valid(fresh))
        assertFalse(sessions.valid(first.string("text_session")))
    }

    @Test fun spokenFollowupUsesTheActiveSessionWithoutAnyVoiceCheck() = runTest {
        var now = 30_000L
        val sessions = TextingSessions(backgroundScope, { true }, {}, { now })
        sessions.startVoice()
        val request = sessions.fields("voice")
        val id = request.string("text_session")
        assertTrue(id.isNotBlank())
        assertTrue(sessions.valid(id))
        assertFalse("text_authenticated" in request)
        sessions.result(request, result(0, true))
        assertEquals(id, sessions.fields("voice").string("text_session"))
        sessions.result(request, result(32, true))
        now += 32_000L
        assertFalse(sessions.valid(id))
        assertNotEquals(id, sessions.fields("voice").string("text_session"))
    }
}
