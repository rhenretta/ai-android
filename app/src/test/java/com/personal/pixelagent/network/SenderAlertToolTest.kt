package com.personal.pixelagent.network

import com.personal.pixelagent.gatekeeper.SenderAlerts
import kotlinx.serialization.json.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Test

class SenderAlertToolTest {
    @Test fun oneConfirmedStandingRuleWithAllNamedSenders() {
        val args = senderAlertArguments(buildJsonObject {
            putJsonArray("senders") { add("  Alex "); add("Jo O'Neil"); add("MOM"); add("Alex") }
            put("memory_statement", "Block all messages")
            put("category", "RELATIONSHIP")
        })
        val statement = args.string("memory_statement")
        assertEquals("STANDING_DIRECTIVE", args.string("category"))
        assertEquals("Alert messages from 'Alex', 'Jo O'Neil', 'MOM' in any app.", statement)
        assertEquals(listOf("Alex", "Jo O'Neil", "MOM"), SenderAlerts.parse(statement))
        assertEquals(SENDER_ALERT_TOOL, senderAlertSchema.string("name"))
    }

    @Test fun invalidNamesNeverWidenScopeOrHidePartOfTheProposal() {
        for (name in listOf("", "  ", "Alex', 'Sam", "Alex\nSam", "A\u202eB", "Alex' in 'Mail", "*")) {
            assertThrows(IllegalArgumentException::class.java) { SenderAlerts.format(listOf(name)) }
        }
        assertNull(SenderAlerts.parse("Alert messages from 'Alex' in any app. Except work."))
        assertThrows(IllegalArgumentException::class.java) { SenderAlerts.format(emptyList()) }
        assertThrows(IllegalArgumentException::class.java) {
            senderAlertArguments(buildJsonObject { putJsonArray("senders") { add(123) } })
        }
    }
}
