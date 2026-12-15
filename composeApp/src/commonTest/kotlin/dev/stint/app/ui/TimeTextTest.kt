package dev.stint.app.ui

import dev.stint.shared.FocusSession
import dev.stint.shared.TimerMode
import kotlinx.datetime.TimeZone
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.time.Instant

class TimeTextTest {
    @Test fun durationLabelsRetainSecondPrecision() {
        assertEquals("30초", formatDuration(30))
        assertEquals("25분 17초", formatDuration(1_517))
        assertEquals("2시간 17초", formatDuration(7_217))
        assertEquals("0분", formatDuration(0))
        assertEquals("25분", formatDuration(1_500))
    }

    @OptIn(kotlin.time.ExperimentalTime::class)
    @Test fun sessionRangeShowsEndTimeAndBothDatesWhenItCrossesMidnight() {
        val zone = TimeZone.of("Asia/Seoul")
        val session = FocusSession(
            id = "session",
            subjectId = "subject",
            startedAtEpochMs = Instant.parse("2026-12-15T14:45:00Z").toEpochMilliseconds(),
            endedAtEpochMs = Instant.parse("2026-12-15T14:55:00Z").toEpochMilliseconds(),
            durationSeconds = 600,
            mode = TimerMode.COUNTDOWN,
        )
        assertEquals("23:45–23:55", session.localTimeRange(zone))
        val overnight = session.copy(endedAtEpochMs = Instant.parse("2026-12-15T15:10:00Z").toEpochMilliseconds())
        assertEquals("12월 15일 23:45–12월 16일 00:10", overnight.localTimeRange(zone))
    }
}
