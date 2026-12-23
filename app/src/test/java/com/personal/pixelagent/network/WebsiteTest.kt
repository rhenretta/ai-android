package com.personal.pixelagent.network

import com.personal.pixelagent.PrivateModeTest
import com.personal.pixelagent.data.settings.SecureSettingsStore
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

class WebsiteTest {
    private val phone = "+12025550112"
    private val person = TextContact("id1", "Casey Bell", mutableSetOf(phone))
    private val route = WebsiteRoute("thread", "Messages", "chat", "shortcut",
        person.name, person.ref, phone, person.name, mapOf("pottery" to 1000L, "gallery" to 1100L))
    private val question = SiteQuestion("proposal", route.id, "pottery", "Hours", "Publish the new hours?")
    private val state = SiteJournal(mapOf(route.id to route), mapOf(question.decision to question))
    private val first = SiteMessage(route.id, "Change hours to 6", 1100L, "person")
    private val second = first.copy(text = "Actually 7", at = 1101L)

    @Test fun verifiedThreadRequiresAnExactUnsharedNumberAndStableContact() {
        assertTrue(route.verifies(listOf(person)))
        assertFalse(route.verifies(emptyList()))
        assertFalse(route.verifies(listOf(TextContact("id2", person.name, mutableSetOf(phone)))))
        assertFalse(route.verifies(listOf(TextContact("id1", person.name, mutableSetOf("+12025550113")))))
        assertFalse(route.verifies(listOf(person, TextContact("id2", "Sibling", mutableSetOf(phone)))))
        assertEquals(route.id, route.copy(sites = emptyMap()).id)
        assertNotEquals(route.id, route.copy(thread = "another").id)
    }

    @Test fun captureKeepsRapidCorrectionsOnceAcrossSitesAndRejectsEarlierMessagesAndEchoes() {
        val claimed = state.claim("owner", route.id, "OK", 1100)
        val burst = listOf(first.copy(at = 999), first, second, first, first.copy(route = "elsewhere"),
            first.copy(text = "🤖 Joan · Done", role = "owner"), first.copy(text = "OK", role = "owner"))
        val recorded = claimed.capture(burst).capture(burst)
        assertEquals(listOf(first, second), recorded.outbox)
        assertEquals(JsonPrimitive(1.101), second.event()["at"])
        assertEquals(second.id, second.event().string("message_id"))
        val afterAck = recorded.copy(outbox = emptyList())
        assertTrue(afterAck.capture(burst).outbox.isEmpty())
        assertEquals(1, afterAck.capture(listOf(second.copy(role = "owner"))).outbox.size)
        val oneLeft = recorded.unwatch(route.id, "pottery")
        assertTrue(oneLeft.questions.isEmpty())
        assertEquals(listOf(first, second), oneLeft.outbox)
        val noneLeft = oneLeft.unwatch(route.id, "gallery")
        assertTrue(noneLeft.capture(listOf(second.copy(at = 2000))).outbox.isEmpty())
    }

    @Test fun crashBeforeDispatchLeavesUnknownReceiptAndRevokeInvalidatesStaleWrites() {
        val prefs = PrivateModeTest.InMemorySharedPreferences()
        val settings = SecureSettingsStore(prefs)
        settings.enableWebsites(true)
        assertNull(settings.websiteGrant())
        settings.savePairing("phone", "pair")
        settings.enableWebsites(true)
        val store = SiteStore(settings).apply { load() }
        val grant = checkNotNull(store.active)
        store.edit(grant) { state.capture(listOf(first)).claim("key", route.id, "posted", 1100) }
        val afterCrash = SiteStore(SecureSettingsStore(prefs)).apply { load() }
        assertEquals("unknown", afterCrash.journal.value.sent["key"])
        assertEquals(question, afterCrash.journal.value.questions["proposal"])
        assertEquals(listOf(first), afterCrash.journal.value.outbox)
        assertThrows(IllegalStateException::class.java) {
            store.edit(grant) { it.claim("key", route.id, "posted", 1200) }
        }
        settings.enableWebsites(false)
        assertFalse(store.valid(grant))
        val disableTicket = checkNotNull(settings.websiteDisableTicket())
        settings.enableWebsites(true)
        store.load()
        assertNotEquals(grant, store.active)
        assertThrows(IllegalStateException::class.java) { store.edit(grant) { state } }
        assertEquals(SiteJournal(), store.journal.value)
        settings.ackWebsiteDisable("stale")
        assertEquals(disableTicket, settings.websiteDisableTicket())
        settings.ackWebsiteDisable(disableTicket)
        assertNull(settings.websiteDisableTicket())
        settings.savePairing("other", "other")
        store.load()
        assertNull(store.active)
        assertFalse(settings.state.value.websiteRequests)
    }

    @Test fun smsIsOnlyForUnsentVerifiedCompletions() {
        assertTrue(eligibleSMS("done", "unsent", true))
        for (other in listOf("setup", "started", "approval", "clarify", "update", "owner", ""))
            assertFalse(eligibleSMS(other, "unsent", true))
        for (other in listOf("submitted", "unknown", "sms_submitted", "disabled", ""))
            assertFalse(eligibleSMS("done", other, true))
        assertFalse(eligibleSMS("done", "unsent", false))
    }

    @Test fun bothDecisionMethodsRequireAnExplicitChoiceAndNoBlankCorrectionsOrReplies() {
        assertTrue(validSiteAnswer("approve", "", "already"))
        assertTrue(validSiteAnswer("revise", "Use 7pm", "already"))
        assertTrue(validSiteAnswer("deny", "Please wait", "reply"))
        assertFalse(validSiteAnswer("revise", "", "already"))
        assertFalse(validSiteAnswer("approve", " ", "reply"))
        assertFalse(validSiteAnswer("approve", "Yes", "sms"))
        assertFalse(validSiteAnswer("", "Yes", "already"))
    }
}
