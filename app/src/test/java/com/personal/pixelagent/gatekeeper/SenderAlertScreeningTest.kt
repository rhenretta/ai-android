package com.personal.pixelagent.gatekeeper

import com.personal.pixelagent.data.local.MemoryCategory
import com.personal.pixelagent.data.local.MemoryEntity
import com.personal.pixelagent.data.local.TriageTier
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SenderAlertScreeningTest {
    private val message = CapturedNotificationPayload(
        sbnKey = "chat:10", shortcutId = null, packageName = "chat.app", appName = "Chat",
        category = "msg", isConversationShortcut = false, sender = "Alex", title = "Alex",
        body = "Any plans?", messagingThreadLines = emptyList(), postedAt = 100, allowSound = true,
        isGroupConversation = false, latestIncomingAuthor = "Alex"
    )
    private val family = MemoryEntity(
        id = 1, category = MemoryCategory.STANDING_DIRECTIVE,
        content = "Alert messages from 'Alex', 'Taylor', 'Mom' in any app.", sourceSummary = "Confirmed"
    )

    private fun decision(item: CapturedNotificationPayload, vararg rules: MemoryEntity) =
        ScreeningPolicy.exactDecision(item, rules.toList(), requireSenderAlert = true)?.tier

    @Test fun exactAliasesWorkAcrossAppsBeforeRemoteTriageAndDuringRecovery() {
        for (name in listOf("Alex", " tayLOR ", "MOM")) {
            val item = message.copy(
                sender = name, latestIncomingAuthor = name, appName = "Other", packageName = "other.app"
            )
            assertEquals(TriageTier.URGENT, decision(item, family))
            assertEquals(TriageTier.URGENT, ScreeningPolicy.fallback(item, listOf(family)).tier)
        }
        val single = family.copy(content = "Alert messages from 'Renée O'Neil' in any app.")
        val item = message.copy(latestIncomingAuthor = "Rene\u0301e   O'NEIL")
        assertEquals(TriageTier.URGENT, decision(item, single))
        assertNull(decision(item.copy(latestIncomingAuthor = "Renee O'Neil"), single))
        assertNull(decision(message.copy(latestIncomingAuthor = "Alexander"), family))
    }

    @Test fun groupNamesBodyAndPriorThreadAuthorsNeverStandInForTheLatestAuthor() {
        val group = message.copy(
            sender = "Mom", title = "Mom", body = "Ask Taylor",
            messagingThreadLines = listOf("Alex: Hello", "Chris: Ask Taylor"),
            isGroupConversation = true, latestIncomingAuthor = "Chris"
        )
        for (other in listOf(group, group.copy(latestIncomingAuthor = ""), group.copy(latestIncomingAuthor = null))) {
            assertNull(decision(other, family))
            assertEquals(TriageTier.PASSTHROUGH_ERROR, ScreeningPolicy.fallback(other, listOf(family)).tier)
            assertTrue(ScreeningPolicy.relevant(other, listOf(family)).standingDirectives.isEmpty())
        }
        val incoming = group.copy(sender = "Friends", title = "Friends", latestIncomingAuthor = "Taylor")
        assertEquals(TriageTier.URGENT, decision(incoming, family))
        val journal = Json.encodeToString(incoming)
        assertEquals(incoming, Json.decodeFromString<CapturedNotificationPayload>(journal))
    }

    @Test fun oldJournalsDecodeWithoutAuthorAndOnlyUseAnEligibleSender() {
        val legacy = Json.encodeToString(message.copy(latestIncomingAuthor = null))
        assertTrue("latestIncomingAuthor" !in legacy)
        val restored = Json.decodeFromString<CapturedNotificationPayload>(legacy)
        assertEquals(TriageTier.URGENT, decision(restored, family))
        assertNull(decision(restored.copy(isGroupConversation = true), family))
        assertNull(decision(restored.copy(sender = ""), family))
        assertNull(decision(message.copy(latestIncomingAuthor = ""), family))
        val update = message.copy(category = "status", isGroupConversation = null)
        assertNull(decision(update, family))
        assertNull(decision(update.copy(isConversationShortcut = true), family))
    }

    @Test fun invalidListsWrongKindsAndCrossAppSuppressionAreNeverApplied() {
        val invalid = listOf(
            "Alert messages from 'Alex', '' in any app.",
            "Alert messages from 'Alex', 'Mom in any app.",
            "Alert messages from Alex in any app.",
            "Alert messages from 'Alex' in any app. Except Fridays.",
            "Hold messages from 'Alex' in any app.",
            "Block messages from 'Alex' in any app."
        ).map { family.copy(content = it) } + listOf(
            family.copy(active = false),
            family.copy(category = MemoryCategory.RELATIONSHIP),
            family.copy(category = MemoryCategory.PREFERENCE)
        )
        for (rule in invalid) {
            assertNull(decision(message, rule))
            assertEquals(TriageTier.PASSTHROUGH_ERROR, ScreeningPolicy.fallback(message, listOf(rule)).tier)
            val context = ScreeningPolicy.relevant(message, listOf(rule))
            assertTrue(context.standingDirectives.isEmpty() && context.relevantMemories.isEmpty())
        }
    }

    @Test fun specificAppThreadAndTopicRulesStillWinWithinTheirOwnScope() {
        val hold = family.copy(id = 2, category = MemoryCategory.PREFERENCE,
            content = "Hold messages from 'Alex' in 'Chat' containing 'plans'.")
        assertNull(decision(message, hold))
        assertEquals(TriageTier.SUMMARY, decision(message, family, hold))
        assertEquals(TriageTier.SUMMARY, ScreeningPolicy.fallback(message, listOf(hold, family)).tier)
        assertEquals(TriageTier.URGENT, decision(message.copy(body = "Hi"), family, hold))
        assertEquals(TriageTier.URGENT, decision(message.copy(appName = "Elsewhere"), family, hold))
        val block = hold.copy(content = "Block notifications from 'Friends' in 'chat.app'.")
        val group = message.copy(sender = "Friends", title = "Friends", isGroupConversation = true)
        assertEquals(TriageTier.SPAM, decision(group, block, family))
        assertEquals(TriageTier.URGENT, decision(message, block, family))
        assertEquals(TriageTier.URGENT, decision(group.copy(packageName = "other.app"), block, family))
    }
}
