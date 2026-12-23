package com.personal.pixelagent.network

import com.personal.pixelagent.PrivateModeTest
import com.personal.pixelagent.data.settings.SecureSettingsStore
import org.junit.Assert.*
import org.junit.Test

class PersonalTextsLedgerTest {
    private val prefs = PrivateModeTest.InMemorySharedPreferences()
    private val owner = "test-pair"
    private val settings = SecureSettingsStore(prefs).apply {
        savePairing("phone", owner)
        phoneRole(owner, true)
    }
    private val ledger = PersonalTextLedger(settings, owner)
    private val ref = siteDigest("test contact")
    private val key = siteDigest("test attempt")
    private val attempt = PersonalAttempt(ref, siteDigest("private sample"), parts = 2, createdAt = 1234L)

    private fun restart() = PersonalTextLedger(SecureSettingsStore(prefs), owner)

    private fun grant(): String {
        assertTrue(ledger.authorize(ref, true, "allow"))
        return checkNotNull(ledger.grant(ref))
    }

    @Test fun allPartsMustExplicitlyFailBeforeReportingNoSend() {
        val authority = grant()
        assertTrue(ledger.reserve(key, attempt, authority))
        // Android can report a failure before the platform call returns.
        ledger.update(key, attempt.nonce) { it.receipt(1, "sms_no_service") }
        ledger.update(key, attempt.nonce) { it.copy(result = "sms_submitted") }
        val pending = checkNotNull(restart().lookup(key))
        assertEquals("unknown", pending.status)
        assertEquals(1, pending.failedCount)
        assertFalse(ledger.first(ref))
        assertFalse(ledger.reserve(key, attempt, authority))
        assertNull(ledger.update(key, "different-nonce") { it.receipt(0, "sms_no_service") })
        ledger.update(key, attempt.nonce) { it.receipt(1, "sms_no_service") }
        assertEquals(pending, restart().lookup(key))
        ledger.update(key, attempt.nonce) { it.receipt(0, "sms_no_service") }
        val after = restart()
        assertEquals("sms_no_service", after.lookup(key)?.status)
        assertEquals(2, after.lookup(key)?.failedCount)
        assertTrue(after.first(ref))
        assertFalse(after.reserve(key, attempt, authority))
    }

    @Test fun explicitFailuresPreserveOnlyAnAgreedCause() {
        for (cause in listOf("sms_no_service", "sms_radio_off", "sms_limit", "sms_rejected", "sms_encoding",
            "sim", "sms_failed", "sms_permission")) {
            assertEquals(cause, attempt.receipt(0, cause).receipt(1, cause).status)
        }
        assertEquals("sms_failed", attempt.receipt(0, "failed").receipt(1, "failed").status)
        assertEquals("sms_failed", attempt.receipt(0, "sms_radio_off").receipt(1, "sms_limit").status)
        assertEquals("sms_failed", attempt.copy(parts = 1).receipt(0, "sim").receipt(0, "sms_rejected").status)
    }

    @Test fun mixedPartsRemainPartialAcrossRestartAndCannotBeRetried() {
        val authority = grant()
        assertTrue(ledger.reserve(key, attempt.copy(result = "sms_submitted"), authority))
        ledger.update(key, attempt.nonce) { it.receipt(1, "delivered") }
        ledger.update(key, attempt.nonce) { it.receipt(0, "sms_rejected") }
        val after = restart()
        val receipt = checkNotNull(after.latest())
        assertEquals("sms_partial", receipt.status)
        assertEquals(1, receipt.failedCount)
        assertEquals(setOf(1), receipt.sent)
        assertFalse(after.first(ref))
        assertFalse(after.reserve(key, attempt, authority))
        assertEquals("unknown", receipt.receipt(0, "delivered").status)
        assertEquals("unknown", attempt.receipt(1, "sent").receipt(1, "failed").status)
    }

    @Test fun missingOrInconclusiveCallbacksNeverProveSendingOrDelivery() {
        val submitted = attempt.copy(result = "sms_submitted")
        assertEquals("sms_submitted", submitted.status)
        assertEquals("sms_submitted", submitted.receipt(0, "delivered").status)
        assertEquals("unknown", submitted.receipt(0, "unknown").receipt(1, "sent").status)
        assertEquals("unknown", submitted.receipt(0, "unknown").receipt(1, "failed").status)
        assertEquals("unknown", attempt.receipt(0, "sent").status)
        val sent = attempt.receipt(1, "delivered").receipt(0, "sent")
        assertEquals("sent", sent.status)
        assertEquals("sent", sent.receipt(1, "delivered").status)
        assertEquals("delivered", sent.receipt(0, "delivered").status)
        assertEquals("unknown", submitted.copy(result = "sent").status)
        assertEquals("unknown", submitted.copy(result = "delivered").status)
        assertEquals(submitted, submitted.receipt(-1, "sent").receipt(2, "failed"))
    }

    @Test fun waitOnlyForOutstandingSentCallbacksEvenIfFirstPartFailed() {
        val submitted = attempt.copy(result = "sms_submitted")
        val pending = submitted.receipt(0, "sms_no_service")
        assertTrue(submitted.awaitingSent)
        assertTrue(pending.awaitingSent)
        assertTrue(attempt.receipt(0, "unknown").awaitingSent)
        for (final in listOf("sms_no_service", "sent", "delivered", "unknown"))
            assertFalse(pending.receipt(1, final).awaitingSent)
        assertFalse(submitted.receipt(0, "sent").receipt(1, "sent").awaitingSent)
        assertFalse(attempt.copy(parts = 0).awaitingSent)
        assertFalse(attempt.copy(failed = true).awaitingSent)
        assertFalse(attempt.copy(result = "storage").awaitingSent)
    }

    @Test fun diagnosticHandoffReportsOnlyRecognizedDispatchResults() {
        assertEquals("unknown", attempt.copy(result = "private modem message").handoff)
        assertEquals("unknown", attempt.copy(result = "delivered").handoff)
        assertEquals("submitted", attempt.copy(parts = 0, result = "submitted").handoff)
        assertEquals("sms_submitted", attempt.copy(result = "sms_submitted").receipt(0, "failed").handoff)
        assertEquals("sms_app_op", attempt.copy(result = "sms_app_op").handoff)
    }

    @Test fun definitePreflightRejectionsPreserveTheIntroductionButNeverAllowDuplicateAttempts() {
        val authority = grant()
        for (cause in listOf("sms_app_op", "sms_permission", "sim", "sms_setup", "sms_encoding",
            "storage", "blocked", "locked", "unavailable")) {
            val id = siteDigest(cause)
            assertTrue(ledger.reserve(id, attempt, authority))
            ledger.update(id, attempt.nonce) { it.copy(result = cause) }
            assertEquals(cause, ledger.lookup(id)?.status)
            assertTrue(ledger.first(ref))
            assertFalse(ledger.reserve(id, attempt, authority))
        }
        assertTrue(ledger.reserve(key, attempt.copy(parts = 0, result = "submitted"), authority))
        assertEquals("submitted", ledger.latest()?.status)
        assertFalse(ledger.first(ref))
    }

    @Test fun legacyJournalsHaveNoInferredTimestampOrFailureCountAndLateReceiptsDoNotReorder() {
        assertNull(ledger.latest())
        settings.savePersonalTextData(owner, false, """
            {"old":{"ref":"opaque","fingerprint":"fp","nonce":"n","parts":2,"result":"sms_submitted","failed":true}}
        """.trimIndent())
        val old = checkNotNull(ledger.latest())
        assertEquals("unknown", old.status)
        assertNull(old.failedCount)
        assertNull(old.createdAt)
        assertTrue(ledger.reserve(key, attempt, grant()))
        ledger.update("old", "n") { it.receipt(0, "sent") }
        ledger.update(key, attempt.nonce) { it.receipt(0, "private carrier detail") }
        val latest = checkNotNull(restart().latest())
        assertEquals(attempt, latest)
        assertEquals(1234L, latest.createdAt)
        assertEquals(0, latest.failedCount)
        val data = checkNotNull(settings.personalTextData(owner, false))
        assertFalse(data.contains("private carrier detail"))
        assertFalse(data.contains("private sample"))
        assertFalse(data.contains("test contact"))
        settings.savePairing("phone", "different-pair")
        assertNull(PersonalTextLedger(settings, "different-pair").latest())
    }
}
