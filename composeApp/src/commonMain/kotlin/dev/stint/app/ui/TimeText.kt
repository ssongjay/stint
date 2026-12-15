package dev.stint.app.ui

import dev.stint.shared.FocusSession
import kotlinx.datetime.LocalDate
import kotlinx.datetime.LocalTime
import kotlinx.datetime.TimeZone
import kotlinx.datetime.toLocalDateTime
import kotlin.time.Instant

internal fun formatTimer(totalSeconds: Int): String {
    val safe = totalSeconds.coerceAtLeast(0)
    val hours = safe / 3600
    val minutes = (safe % 3600) / 60
    val seconds = safe % 60
    return if (hours > 0) {
        "${hours.toString().padStart(2, '0')}:${minutes.toString().padStart(2, '0')}:${seconds.toString().padStart(2, '0')}"
    } else {
        "${minutes.toString().padStart(2, '0')}:${seconds.toString().padStart(2, '0')}"
    }
}

internal fun formatDuration(totalSeconds: Int): String {
    val safe = totalSeconds.coerceAtLeast(0)
    val minutes = safe / 60
    val seconds = safe % 60
    if (minutes == 0 && seconds > 0) return "${seconds}초"
    val wholeMinutes = when {
        minutes < 60 -> "${minutes}분"
        minutes % 60 == 0 -> "${minutes / 60}시간"
        else -> "${minutes / 60}시간 ${minutes % 60}분"
    }
    return if (seconds == 0) wholeMinutes else "$wholeMinutes ${seconds}초"
}

@OptIn(kotlin.time.ExperimentalTime::class)
internal fun localDateTime(epochMs: Long) =
    Instant.fromEpochMilliseconds(epochMs).toLocalDateTime(TimeZone.currentSystemDefault())

internal fun localDate(epochMs: Long): LocalDate = localDateTime(epochMs).date

internal fun formatLocalTime(epochMs: Long): String = localDateTime(epochMs).time.hourMinute()

private fun LocalTime.hourMinute(): String =
    "${hour.toString().padStart(2, '0')}:${minute.toString().padStart(2, '0')}"

internal fun formatLocalDate(epochMs: Long): String = localDate(epochMs).monthDay()

internal fun LocalDate.monthDay(): String = "${month.ordinal + 1}월 ${day}일"

@OptIn(kotlin.time.ExperimentalTime::class)
internal fun FocusSession.localTimeRange(timeZone: TimeZone = TimeZone.currentSystemDefault()): String {
    val start = Instant.fromEpochMilliseconds(startedAtEpochMs).toLocalDateTime(timeZone)
    val end = Instant.fromEpochMilliseconds(endedAtEpochMs).toLocalDateTime(timeZone)
    val startTime = start.time.hourMinute()
    val endTime = end.time.hourMinute()
    return if (start.date == end.date) "$startTime–$endTime"
    else "${start.date.monthDay()} $startTime–${end.date.monthDay()} $endTime"
}

internal fun relativeTime(epochMs: Long, nowEpochMs: Long): String {
    val seconds = ((nowEpochMs - epochMs).coerceAtLeast(0) / 1000).toInt()
    return when {
        seconds < 60 -> "방금"
        seconds < 3600 -> "${seconds / 60}분 전"
        seconds < 86_400 -> "${seconds / 3600}시간 전"
        else -> formatLocalDate(epochMs)
    }
}

internal fun FocusSession.localDay(): LocalDate = localDate(endedAtEpochMs)

internal fun weekdayKorean(date: LocalDate): String = when (date.dayOfWeek.ordinal) {
    0 -> "월"
    1 -> "화"
    2 -> "수"
    3 -> "목"
    4 -> "금"
    5 -> "토"
    else -> "일"
}
