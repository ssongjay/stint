package dev.stint.app

import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class HabitRecoveryPolicyTest {
    private val seoul = ZoneId.of("Asia/Seoul")

    @Test
    fun `before nine schedules today and after nine schedules tomorrow`() {
        val before = epoch(2026, 12, 15, 8, 59)
        val after = epoch(2026, 12, 15, 9, 1)

        assertEquals(epoch(2026, 12, 15, 9, 0), nextHabitRecoverySchedule(before, seoul).triggerAtEpochMs)
        assertEquals(epoch(2026, 12, 16, 9, 0), nextHabitRecoverySchedule(after, seoul).triggerAtEpochMs)
    }

    @Test
    fun `server same-day check takes precedence over next daily check`() {
        val now = epoch(2026, 12, 15, 10, 0)
        val serverCheck = epoch(2026, 12, 15, 14, 30)

        assertEquals(
            serverCheck,
            nextHabitRecoverySchedule(now, seoul, serverCheck).triggerAtEpochMs,
        )
    }

    @Test
    fun `server check on another local date does not replace daily schedule`() {
        val now = epoch(2026, 12, 15, 10, 0)
        val tomorrowAfternoon = epoch(2026, 12, 16, 14, 30)

        assertEquals(
            epoch(2026, 12, 16, 9, 0),
            nextHabitRecoverySchedule(now, seoul, tomorrowAfternoon).triggerAtEpochMs,
        )
    }

    @Test
    fun `daily schedule follows daylight saving local time`() {
        val newYork = ZoneId.of("America/New_York")
        val beforeSpringForward = ZonedDateTime.of(2026, 3, 7, 10, 0, 0, 0, newYork)
        val next = nextHabitRecoverySchedule(beforeSpringForward.toInstant().toEpochMilli(), newYork)

        assertEquals(
            ZonedDateTime.of(2026, 3, 8, 9, 0, 0, 0, newYork).toInstant().toEpochMilli(),
            next.triggerAtEpochMs,
        )
        assertEquals(23, (next.triggerAtEpochMs - epochNewYork(2026, 3, 7, 9, 0)) / 3_600_000)
    }

    @Test
    fun `retry stops at local midnight`() {
        assertNotNull(habitRecoveryRetrySchedule(epoch(2026, 12, 15, 23, 30), seoul))
        assertNull(habitRecoveryRetrySchedule(epoch(2026, 12, 15, 23, 50), seoul))
    }

    @Test
    fun `notification requires opt-in permission fresh candidate and new key`() {
        assertTrue(shouldDeliverHabitRecovery(100, 101, true, true, false))
        assertFalse(shouldDeliverHabitRecovery(100, 101, false, true, false))
        assertFalse(shouldDeliverHabitRecovery(100, 101, true, false, false))
        assertFalse(shouldDeliverHabitRecovery(100, 101, true, true, true))
        assertFalse(shouldDeliverHabitRecovery(101, 101, true, true, false))
    }

    @Test
    fun `message keeps the small action supplied by the habit`() {
        assertEquals(
            "오늘은 이만큼만 해볼까요?" to "독서 · 1쪽 읽기",
            habitRecoveryNotificationText("독서", "1쪽 읽기"),
        )
    }

    @Test
    fun `request rejection waits until next day while server failure retries today`() {
        assertEquals(HabitRecoveryHttpDisposition.NEXT_DAY, habitRecoveryHttpDisposition(400))
        assertEquals(HabitRecoveryHttpDisposition.NEXT_DAY, habitRecoveryHttpDisposition(401))
        assertEquals(HabitRecoveryHttpDisposition.NEXT_DAY, habitRecoveryHttpDisposition(403))
        assertEquals(HabitRecoveryHttpDisposition.RETRY_TODAY, habitRecoveryHttpDisposition(500))
        assertEquals(HabitRecoveryHttpDisposition.RESPONSE, habitRecoveryHttpDisposition(200))
    }

    private fun epoch(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        ZonedDateTime.of(year, month, day, hour, minute, 0, 0, seoul).toInstant().toEpochMilli()

    private fun epochNewYork(year: Int, month: Int, day: Int, hour: Int, minute: Int): Long =
        ZonedDateTime.of(year, month, day, hour, minute, 0, 0, ZoneId.of("America/New_York"))
            .toInstant().toEpochMilli()
}
