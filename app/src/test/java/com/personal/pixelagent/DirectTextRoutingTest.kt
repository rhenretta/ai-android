package com.personal.pixelagent

import com.personal.pixelagent.agent.TriageVerdict
import com.personal.pixelagent.data.local.MemoryCategory
import com.personal.pixelagent.data.local.MemoryEntity
import com.personal.pixelagent.data.local.TriageTier
import com.personal.pixelagent.data.memory.RetrievedMemoryContext
import com.personal.pixelagent.gatekeeper.applyDirectTextDefault
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class DirectTextRoutingTest {
    private val holdRule = MemoryEntity(
        id = 12,
        category = MemoryCategory.STANDING_DIRECTIVE,
        content = "Hold Alex's texts about weekly inventory.",
        sourceSummary = "User request"
    )
    private val memories = RetrievedMemoryContext(listOf(holdRule), emptyList())
    private val routine = TriageVerdict(
        rationale = "The request can wait because there is no deadline.",
        tier = TriageTier.SUMMARY,
        summaryBullet = "Can you import the emails?"
    )

    @Test
    fun `a routine direct text alerts even when the classifier selects summary`() {
        for (ruleId in listOf(null, 999L)) {
            val routed = routine.copy(matchedHoldRuleId = ruleId).applyDirectTextDefault(false, memories)
            assertEquals(TriageTier.URGENT, routed.tier)
            assertNull(routed.summaryBullet)
            assertNull(routed.matchedHoldRuleId)
        }
    }

    @Test
    fun `a direct text can be held under a cited rule included in triage`() {
        val verdict = routine.copy(rationale = holdRule.content, matchedHoldRuleId = holdRule.id)
        assertEquals(verdict, verdict.applyDirectTextDefault(false, memories))
    }

    @Test
    fun `spam and already urgent direct texts keep their verdicts`() {
        for (tier in listOf(TriageTier.SPAM, TriageTier.URGENT)) {
            val verdict = TriageVerdict(rationale = "Classified from message content", tier = tier)
            assertEquals(verdict, verdict.applyDirectTextDefault(false, memories))
        }
    }

    @Test
    fun `routine group and unidentified notifications retain normal triage`() {
        for (group in listOf(true, null)) {
            assertEquals(routine, routine.applyDirectTextDefault(group, memories))
        }
    }
}
