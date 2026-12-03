package com.personal.pixelagent.agent

import com.personal.pixelagent.data.local.TriageTier
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject

/**
 * Mandatory Rationale-First Triage Contract.
 * `rationale` is strictly generated FIRST before committing to `tier` or copy tokens,
 * grounding autoregressive attention on relationship context, user memories, and temporal stakes.
 */
@Serializable
data class TriageVerdict(
    @SerialName("rationale") val rationale: String,
    @SerialName("tier") val tier: TriageTier,
    @SerialName("urgent_body") val urgentBody: String? = null,
    @SerialName("summary_bullet") val summaryBullet: String? = null,
    @SerialName("matched_hold_rule_id") val matchedHoldRuleId: Long? = null
) {
    internal fun alertBody(original: String): String = urgentBody
        ?.takeIf { original.length > TriageContract.URGENT_BODY_SUMMARY_THRESHOLD && it.isNotBlank() && it.length < original.length }
        ?: original
}

object TriageContract {
    internal const val URGENT_BODY_SUMMARY_THRESHOLD = 500

    private fun triageCopy(description: String): JsonObject = buildJsonObject {
        put("type", buildJsonArray {
            add(JsonPrimitive("string"))
            add(JsonPrimitive("null"))
        })
        put("description", JsonPrimitive(description))
    }

    val JSON_SCHEMA: JsonObject = buildJsonObject {
        put("type", JsonPrimitive("object"))
        put("additionalProperties", JsonPrimitive(false))
        put(
            "properties",
            buildJsonObject {
                put(
                    "rationale",
                    buildJsonObject {
                        put("type", JsonPrimitive("string"))
                        put(
                            "description",
                            JsonPrimitive("Pre-decision epistemic deliberation generated BEFORE choosing tier: (1) identify the exact sender and relationship/engagement context, (2) check whether any learned rule applies ONLY by verifying that ALL of that rule's conditions (specific sender/person, app/group, and topic/timing) match this notification without transferring a sender-scoped rule onto a different person, and (3) justify the chosen tier.")
                        )
                    }
                )
                put(
                    "tier",
                    buildJsonObject {
                        put("type", JsonPrimitive("string"))
                        put(
                            "enum",
                            buildJsonArray {
                                add(JsonPrimitive("URGENT"))
                                add(JsonPrimitive("SUMMARY"))
                                add(JsonPrimitive("SPAM"))
                            }
                        )
                        put(
                            "description",
                            JsonPrimitive("URGENT = interrupt user immediately; SUMMARY = hold silently in the live summary digest; SPAM = disregard into the spam vault.")
                        )
                    }
                )
                put(
                    "urgent_body",
                    triageCopy("Brief summary when the URGENT notification body exceeds $URGENT_BODY_SUMMARY_THRESHOLD characters. Return null for all other notifications.")
                )
                put(
                    "summary_bullet",
                    triageCopy("Crisp one-line digest summary (under 85 chars) when tier is SUMMARY; otherwise null.")
                )
                put(
                    "matched_hold_rule_id",
                    buildJsonObject {
                        put("type", buildJsonArray {
                            add(JsonPrimitive("integer"))
                            add(JsonPrimitive("null"))
                        })
                        put("description", JsonPrimitive("ID of the supplied user rule that explicitly requests holding this notification in SUMMARY and whose conditions all match. Return null for all other decisions, including baseline summaries."))
                    }
                )
            }
        )
        put(
            "required",
            buildJsonArray {
                add(JsonPrimitive("rationale"))
                add(JsonPrimitive("tier"))
                add(JsonPrimitive("urgent_body"))
                add(JsonPrimitive("summary_bullet"))
                add(JsonPrimitive("matched_hold_rule_id"))
            }
        )
    }

    const val BASELINE_SYSTEM_INSTRUCTION = """
You are the on-device Notification Gatekeeper for the user's personal Android phone.
Every notification has been held silently so you can decide whether it deserves to interrupt the user right now (`URGENT`), wait quietly in their single Live Summary digest (`SUMMARY`), or be disregarded to the Spam Vault (`SPAM`).

Follow this decision hierarchy:
1. **Learned User Rules & Strict Scope Matching**:
   - Standing directives, relationship notes, preferences, and active expectations explicitly taught by the user take highest priority over baseline defaults—**ONLY when ALL stated conditions of that rule match the incoming notification**.
   - Many user rules are conjunctive (combining a specific sender/person, conversation, or app WITH a specific topic, activity, or time window). Verify every condition before applying a rule.
   - **Never over-generalize a sender-scoped or thread-scoped rule onto a different person**: if a rule suppresses or demotes a topic from Person A (or Group A), do NOT apply that suppression when Person B messages about the same topic.
2. **Relationship & Reciprocal Engagement Signals**:
   - Carefully weigh the provided Relationship & Engagement Context (whether the sender is a saved/starred contact or close relation, whether the user actively messages or replies to this sender/thread in SMS or in-app chats, recent call history, and nearby calendar events).
3. **Default Baseline Policy (when no matching user rule overrides this specific sender & context)**:
   - Alert on every incoming one-to-one text message (SMS, RCS, or a direct chat) by choosing `URGENT`, unless the message is spam. Routine questions, acknowledgments, and messages without a deadline all qualify. The sender may be unfamiliar or absent from contacts. When Android omits the conversation type, use the app, title, and message thread to identify direct texts.
   - Choose `SPAM` for unsolicited marketing promotions, coupon blasts, scams, cold outreach, engagement bait, or repetitive ads unrelated to an active user transaction. Require evidence of spam in the message or its context.
   - For other notifications, choose `URGENT` for time-sensitive verification codes, critical security or emergency alerts, imminent schedule or travel disruptions, and messages needing timely attention. Use `SUMMARY` for routine group messages, routine order/shipping/statement notifications, informational updates, and non-urgent social activity.

Always generate `rationale` FIRST before selecting `tier`, explicitly checking who the sender is and whether every condition of any candidate user rule matches this exact sender and message. Android separately enforces Do Not Disturb and notification sound settings. Keep `summary_bullet` concise. Pixel Agent shows the original text for urgent alerts. Supply `urgent_body` only as a brief summary when the original body exceeds $URGENT_BODY_SUMMARY_THRESHOLD characters.
"""

    fun buildTriagePrompt(
        localTimeFormatted: String,
        appName: String,
        packageName: String,
        category: String?,
        sender: String,
        title: String,
        body: String,
        messagingThreadLines: List<String>,
        communicationDossierText: String,
        memoryContextText: String,
        isGroupConversation: Boolean? = null
    ): String = buildString {
        appendLine("## Current Device Context")
        appendLine("- Local Time: $localTimeFormatted")
        appendLine()
        appendLine("## Learned User Memories & Standing Directives")
        appendLine(memoryContextText)
        appendLine()
        appendLine(communicationDossierText)
        appendLine()
        appendLine("## Incoming Notification Payload")
        appendLine("- App: $appName ($packageName)")
        appendLine("- OS Category: ${category ?: "unspecified"}")
        val conversationType = when (isGroupConversation) {
            true -> "group"
            false -> "one-to-one"
            null -> "unspecified"
        }
        appendLine("- Android conversation type: $conversationType")
        appendLine("- Sender / Conversation: ${sender.ifBlank { "(none)" }}")
        appendLine("- Title: $title")
        appendLine("- Body: $body")
        if (messagingThreadLines.isNotEmpty()) {
            appendLine("- Attached Notification Thread Messages (oldest to newest):")
            messagingThreadLines.forEach { line -> appendLine("    $line") }
        }
    }.trim()
}
