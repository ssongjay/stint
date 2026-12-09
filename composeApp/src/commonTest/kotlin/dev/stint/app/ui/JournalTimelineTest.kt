package dev.stint.app.ui

import dev.stint.shared.FocusSession
import dev.stint.shared.JournalDay
import dev.stint.shared.JournalOrder
import dev.stint.shared.Observation
import dev.stint.shared.TimerMode
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals

class JournalTimelineTest {
    @Test
    fun customOrderReordersKnownItemsWithoutMovingNewItem() {
        val first = note("first", 100)
        val newlyArrived = note("new", 200)
        val second = note("second", 300)

        val result = applyJournalOrder(listOf(first, newlyArrived, second), listOf(second.stableId, first.stableId))

        assertEquals(listOf("second", "new", "first"), result.map { (it as JournalTimelineItem.Note).observation.id })
    }

    @Test
    fun slotsCombineObservationsAndSessionsAndApplySparseOrder() {
        val session = FocusSession(
            id = "session", subjectId = "subject", startedAtEpochMs = 1_735_690_200_000,
            endedAtEpochMs = 1_735_690_800_000, durationSeconds = 600, mode = TimerMode.COUNTDOWN,
        )
        val observation = Observation("note", 10, session.startedAtEpochMs + 1, "text")
        val day = JournalDay(
            date = "2025-01-01", revision = 1, observations = listOf(observation),
            orders = listOf(JournalOrder(10, listOf("observation:note", "session:session"))),
            sessions = listOf(session),
        )

        val slots = journalSlots(day, TimeZone.UTC)

        assertEquals(listOf(10), slots.map { it.minuteOfDay })
        assertEquals(listOf("observation:note", "session:session"), slots.single().items.map { it.stableId })
    }

    @Test
    fun slotLabelsShowTenMinuteRange() {
        assertEquals("15:10–15:19", journalSlotLabel(15 * 60 + 10))
    }

    @Test
    fun tenMinuteAdjustmentCrossesHourAndDayBoundaries() {
        assertEquals(16 * 60, adjustJournalMinute(15 * 60 + 50, 10))
        assertEquals(23 * 60 + 50, adjustJournalMinute(0, -10))
    }

    private fun note(id: String, epoch: Long) = JournalTimelineItem.Note(Observation(id, 60, epoch, id))
}
