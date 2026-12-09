package dev.stint.app.ui

import dev.stint.shared.FocusSession
import dev.stint.shared.JOURNAL_SLOT_MINUTES
import dev.stint.shared.JournalDay
import dev.stint.shared.Observation
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

internal sealed interface JournalTimelineItem {
    val stableId: String
    val minuteOfDay: Int
    val sortEpochMs: Long

    data class Note(val observation: Observation) : JournalTimelineItem {
        override val stableId = "observation:${observation.id}"
        override val minuteOfDay = observation.minuteOfDay
        override val sortEpochMs = observation.createdAtEpochMs
    }

    data class Session(val session: FocusSession, override val minuteOfDay: Int) : JournalTimelineItem {
        override val stableId = "session:${session.id}"
        override val sortEpochMs = session.startedAtEpochMs
    }
}

internal data class JournalSlot(val minuteOfDay: Int, val items: List<JournalTimelineItem>)

@OptIn(ExperimentalTime::class)
internal fun sessionMinuteOfDay(session: FocusSession, timeZone: TimeZone): Int {
    val time = Instant.fromEpochMilliseconds(session.startedAtEpochMs).toLocalDateTime(timeZone).time
    return time.hour * 60 + time.minute / JOURNAL_SLOT_MINUTES * JOURNAL_SLOT_MINUTES
}

/**
 * A stored order only changes the relative order of IDs that were present when it was saved.
 * Newly arrived items keep their natural chronological position instead of jumping to an edge.
 */
internal fun applyJournalOrder(
    naturallySorted: List<JournalTimelineItem>,
    orderedIds: List<String>,
): List<JournalTimelineItem> {
    if (naturallySorted.size < 2 || orderedIds.isEmpty()) return naturallySorted
    val present = naturallySorted.associateBy { it.stableId }
    val ordered = orderedIds.mapNotNull(present::get)
    if (ordered.size < 2) return naturallySorted
    val orderedSet = ordered.mapTo(hashSetOf()) { it.stableId }
    val iterator = ordered.iterator()
    return naturallySorted.map { item -> if (item.stableId in orderedSet) iterator.next() else item }
}

internal fun journalSlots(day: JournalDay, timeZone: TimeZone): List<JournalSlot> {
    val notes = day.observations.map(JournalTimelineItem::Note)
    val sessions = day.sessions.map { JournalTimelineItem.Session(it, sessionMinuteOfDay(it, timeZone)) }
    val orders = day.orders.associateBy { it.minuteOfDay }
    return (notes + sessions)
        .groupBy { it.minuteOfDay }
        .toSortedMap()
        .map { (minute, items) ->
            val natural = items.sortedWith(compareBy<JournalTimelineItem> { it.sortEpochMs }.thenBy { it.stableId })
            JournalSlot(minute, applyJournalOrder(natural, orders[minute]?.itemIds.orEmpty()))
        }
}

internal fun journalSlotLabel(minuteOfDay: Int): String {
    val hour = minuteOfDay / 60
    val minute = minuteOfDay % 60
    val end = minuteOfDay + JOURNAL_SLOT_MINUTES - 1
    val endHour = end / 60
    val endMinute = end % 60
    return "${hour.toString().padStart(2, '0')}:${minute.toString().padStart(2, '0')}–" +
        "${endHour.toString().padStart(2, '0')}:${endMinute.toString().padStart(2, '0')}"
}

internal fun adjustJournalMinute(minuteOfDay: Int, deltaMinutes: Int): Int =
    ((minuteOfDay + deltaMinutes) % (24 * 60) + 24 * 60) % (24 * 60)
