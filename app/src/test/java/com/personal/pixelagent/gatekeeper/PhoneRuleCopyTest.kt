package com.personal.pixelagent.gatekeeper

import android.app.Application
import androidx.room.Room
import com.personal.pixelagent.data.local.AppDatabase
import com.personal.pixelagent.data.local.MemoryCategory
import com.personal.pixelagent.data.local.MemoryEntity
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PhoneRuleCopyTest {
    private fun database() = Room.inMemoryDatabaseBuilder(
        RuntimeEnvironment.getApplication(), AppDatabase::class.java
    ).build()

    private fun memory(text: String, time: Long = 100L, category: MemoryCategory = MemoryCategory.PREFERENCE) =
        MemoryEntity(category = category, content = text, updatedAt = time, sourceSummary = "Private provenance")

    private fun entry(text: String, category: MemoryCategory = MemoryCategory.PREFERENCE) = buildJsonObject {
        put("category", category.name)
        put("content", text)
    }

    private fun counts(added: Int, duplicates: Int, conflicts: Int) = buildJsonObject {
        put("added", added)
        put("duplicates", duplicates)
        put("conflicts", conflicts)
    }

    @Test fun copyExcludesPrivateDataAndPreservesOrderingAndLocalRows() = runBlocking {
        val source = database()
        val target = database()
        try {
            val newest = "Hold calendar notifications"
            val oldest = "Alert for messages about rehearsal"
            val expectation = MemoryCategory.ACTIVE_EXPECTATION
            val pixel = source.agentDao()
            pixel.insertMemory(memory(oldest, 21L, expectation))
            pixel.insertMemory(memory(newest, 51L).copy(embeddingBlob = byteArrayOf(1, 2)))
            pixel.insertMemory(memory("Silence notifications").copy(active = false))
            pixel.insertMemory(memory("My friend sends messages", category = MemoryCategory.RELATIONSHIP))
            pixel.insertMemory(memory("I like tea"))
            val rules = PhoneRuleCopy.export(pixel)
            assertEquals(JsonArray(listOf(entry(newest), entry(oldest, expectation))), rules)

            val galaxy = target.agentDao()
            val local = memory("Alert on calls")
            val id = galaxy.insertMemory(local)
            assertEquals(counts(2, 0, 0), PhoneRuleCopy.merge(target, rules, "first"))
            val result = galaxy.getActiveMemories()
            assertEquals(listOf(local.content, newest, oldest), result.map { it.content })
            assertEquals(local.copy(id = id), result.first())
            assertTrue(result.drop(1).all { it.id != id && it.embeddingBlob == null && it.sourceSummary != local.sourceSummary })
            assertEquals(expectation, result.last().category)
            assertEquals(counts(0, 2, 0), PhoneRuleCopy.merge(target, rules, "second"))
        } finally {
            source.close()
            target.close()
        }
    }

    @Test fun scopedConflictsAndEquivalentAlertsAreSkippedWithoutLosingExceptions() = runBlocking {
        val db = database()
        try {
            val dao = db.agentDao()
            val standing = MemoryCategory.STANDING_DIRECTIVE
            dao.insertMemory(memory("Alert messages from 'Renée O'Neil', 'Kim' in any app.", category = standing))
            dao.insertMemory(memory("Hold messages from 'Kim' in 'Chat' containing 'order'."))
            dao.insertMemory(memory("Treat notifications from 'Alex' in Mail similar to 'Work' as URGENT."))
            val rules = JsonArray(listOf(
                entry("Alert messages from 'KIM', 'Rene\u0301e  O'Neil' in any app.", standing),
                entry("Hold notifications from 'Kim' in 'CHAT' containing 'Order'"),
                entry("Block messages from 'Kim' in 'Chat' containing 'order'."),
                entry("Block messages from 'Kim' in 'Chat'."),
                entry("Disregard unsolicited or noisy notifications from 'Alex' in Mail similar to 'Work' as SPAM."),
                entry("Alert messages from 'Kim' in 'Chat' containing 'urgent'."),
                entry("Block messages from 'Kim' in 'Mail'."),
                entry("Alert messages from 'Kim' in 'Mail'.")
            ))
            assertEquals(counts(2, 2, 4), PhoneRuleCopy.merge(db, rules, "scoped"))
            assertEquals(5, dao.getActiveMemories().size)
        } finally {
            db.close()
        }
    }

    @Test fun concurrentRetriesUseOneReceiptAndNeverUndoDeletionOrEdit() = runBlocking {
        val db = database()
        try {
            val dao = db.agentDao()
            val rules = JsonArray(listOf(entry("Mute shipping notices"), entry("Hold calendar notifications")))
            val transferId = "sensitive-transfer-id"
            val results = List(2) { async { PhoneRuleCopy.merge(db, rules, transferId) } }.awaitAll()
            assertEquals(listOf(counts(2, 0, 0), counts(2, 0, 0)), results)
            val (first, second) = dao.getActiveMemories()
            dao.deactivateMemory(first.id)
            dao.updateMemoryById(second.id, second.category, "Alert on calendar notifications", "Edited", null)
            assertEquals(results.first(), PhoneRuleCopy.merge(db, rules, transferId))
            assertEquals("Alert on calendar notifications", dao.getActiveMemories().single().content)
            val receipt = dao.observeRecentTraces().first().single()
            assertEquals(results.first().toString(), receipt.decisionPayload)
            assertFalse(receipt.toString().contains(transferId))
            assertFalse(receipt.toString().contains(first.content))
        } finally {
            db.close()
        }
    }

    @Test fun losingAccessBeforeCommitRollsBackBothRulesAndReceipt() = runBlocking {
        val db = database()
        try {
            val rules = JsonArray(listOf(entry("Hold shipping notifications")))
            var checks = 0
            val failure = runCatching {
                PhoneRuleCopy.merge(db, rules, "locked") { ++checks == 1 }
            }.exceptionOrNull()
            assertTrue(failure is IllegalStateException)
            assertEquals(2, checks)
            assertTrue(db.agentDao().getActiveMemories().isEmpty())
            assertTrue(db.agentDao().observeRecentTraces().first().isEmpty())
            assertEquals(counts(1, 0, 0), PhoneRuleCopy.merge(db, rules, "locked"))
        } finally {
            db.close()
        }
    }

    @Test fun invalidEntriesFailTheEntireBatchAndLimitsNeverTruncate() = runBlocking {
        val db = database()
        try {
            val valid = entry("Hold notifications")
            val invalid = listOf(
                entry("Hold alerts", MemoryCategory.RELATIONSHIP),
                entry("Not a rule"),
                entry("Alert ".padEnd(4097, 'x')),
                JsonObject(valid + ("id" to JsonPrimitive(123))),
                JsonObject(valid + ("content" to JsonPrimitive(false))),
                JsonNull
            )
            for (item in invalid) {
                val batch = JsonArray(listOf(valid, item))
                val failure = runCatching { PhoneRuleCopy.merge(db, batch, "invalid") }.exceptionOrNull()
                assertTrue(failure is IllegalArgumentException)
            }
            val oversized = JsonArray(List(1001) { valid })
            assertTrue(runCatching { PhoneRuleCopy.merge(db, oversized, "large") }.isFailure)
            val dao = db.agentDao()
            assertTrue(dao.getActiveMemories().isEmpty())
            assertTrue(dao.observeRecentTraces().first().isEmpty())
            val limit = "Alert ".padEnd(4096, 'x')
            dao.insertMemory(memory(limit))
            assertEquals(JsonArray(listOf(entry(limit))), PhoneRuleCopy.export(dao))
            dao.insertMemory(memory(limit + "x"))
            assertTrue(runCatching { PhoneRuleCopy.export(dao) }.isFailure)
        } finally {
            db.close()
        }
    }
}
