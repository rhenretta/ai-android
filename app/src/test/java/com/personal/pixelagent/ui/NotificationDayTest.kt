package com.personal.pixelagent.ui

import com.personal.pixelagent.PrivateModeTest.InMemoryAgentDao
import com.personal.pixelagent.data.local.NotificationRecordEntity
import com.personal.pixelagent.data.local.TriageTier
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test

class NotificationDayTest {
    private val pacific = ZoneId.of("America/Los_Angeles")
    private val date = LocalDate.of(2026, 12, 20)

    private fun record(id: Long, time: Long, tier: TriageTier = TriageTier.SUMMARY) =
        NotificationRecordEntity(
            id = id, sbnKey = "item-$id", packageName = "example", appName = "Messages",
            sender = "Example", title = "", body = "Test", postedAt = time,
            reasoningRationale = "Test", tier = tier
        )

    @Test
    fun includesOnlyLocalCalendarDayForEveryInboxTier() {
        val day = NotificationDay(date, pacific)
        for (tier in listOf(TriageTier.URGENT, TriageTier.SUMMARY, TriageTier.PASSTHROUGH_ERROR)) {
            val records = listOf(
                record(5, day.end, tier), record(4, day.end - 1, tier),
                record(3, day.start, tier), record(2, day.start - 1, tier),
                record(1, NotificationDay(date.minusWeeks(1), pacific).start, tier)
            )
            assertEquals(listOf(4L, 3L), day.today(records).map { it.id })
            assertEquals(5, records.size)
        }
    }

    @Test
    fun midnightMovesYesterdaysHeldItemOutOfClearSelection() {
        val today = NotificationDay(date, pacific)
        val tomorrow = NotificationDay(date.plusDays(1), pacific)
        val held = listOf(record(2, tomorrow.start), record(1, today.end - 1))
        assertEquals(mapOf(1L to today.end - 1), today.today(held).associate { it.id to it.postedAt })
        assertEquals(mapOf(2L to tomorrow.start), tomorrow.today(held).associate { it.id to it.postedAt })
        assertEquals(date, tomorrow.dateOf(held.last().postedAt))
    }

    @Test
    fun clearingTodayLeavesOlderAndNewlyArrivedItemsHeld() = runBlocking {
        val day = NotificationDay(date, pacific)
        val dao = InMemoryAgentDao()
        val old = record(1, day.start - 1)
        val current = record(2, day.start)
        val incoming = record(3, day.start + 1)
        dao.insertNotificationRecord(old)
        dao.insertNotificationRecord(current)
        val versions = day.today(dao.getActiveDigestItems()).associate { it.id to it.postedAt }
        dao.insertNotificationRecord(incoming)
        dao.clearDigestVersions(versions)
        assertEquals(listOf(incoming, old), dao.getActiveDigestItems())
        assertEquals(listOf(old), dao.observeNotificationHistory(day.start, "", 50).first())
        val tomorrow = dao.observeNotificationHistory(day.end, "Messages", 50).first()
        assertEquals(listOf(incoming, current.copy(clearedFromDigest = true), old), tomorrow)
    }

    @Test
    fun followsPhoneTimeZoneWhenTraveling() {
        val west = NotificationDay(date, pacific)
        val east = NotificationDay(date, ZoneId.of("America/New_York"))
        val records = listOf(record(1, Instant.parse("2026-12-20T06:00:00Z").toEpochMilli()))
        assertEquals(date.minusDays(1), west.dateOf(records.single().postedAt))
        assertEquals(emptyList<NotificationRecordEntity>(), west.today(records))
        assertEquals(records, east.today(records))
    }

    @Test
    fun springAndFallDaysUseBothLocalMidnights() {
        val spring = NotificationDay(LocalDate.of(2026, 3, 8), pacific)
        val fall = NotificationDay(LocalDate.of(2026, 11, 1), pacific)
        assertEquals(23 * 3_600_000L, spring.end - spring.start)
        assertEquals(25 * 3_600_000L, fall.end - fall.start)
        val repeatedHour = listOf(
            record(2, Instant.parse("2026-11-01T09:30:00Z").toEpochMilli()),
            record(1, Instant.parse("2026-11-01T08:30:00Z").toEpochMilli())
        )
        assertEquals(repeatedHour, fall.today(repeatedHour))
    }
}
