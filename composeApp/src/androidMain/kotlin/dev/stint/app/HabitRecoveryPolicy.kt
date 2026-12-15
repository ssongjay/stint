package dev.stint.app

import java.time.Instant
import java.time.ZoneId

internal data class HabitRecoverySchedule(
    val triggerAtEpochMs: Long,
    val eligibleDate: String,
)

internal fun nextHabitRecoverySchedule(
    nowEpochMs: Long,
    zoneId: ZoneId,
    notBeforeEpochMs: Long? = null,
): HabitRecoverySchedule {
    val now = Instant.ofEpochMilli(nowEpochMs).atZone(zoneId)
    val todayAtNine = now.toLocalDate().atTime(9, 0).atZone(zoneId)
    val regular = if (now.isBefore(todayAtNine)) todayAtNine else todayAtNine.plusDays(1)
    val requested = notBeforeEpochMs
        ?.takeIf { it > nowEpochMs }
        ?.let { Instant.ofEpochMilli(it).atZone(zoneId) }
        ?.takeIf { it.toLocalDate() == now.toLocalDate() }
    val trigger = requested ?: regular
    return HabitRecoverySchedule(trigger.toInstant().toEpochMilli(), trigger.toLocalDate().toString())
}

internal fun habitRecoveryRetrySchedule(
    nowEpochMs: Long,
    zoneId: ZoneId,
    retryDelayMs: Long = 15 * 60 * 1_000L,
): HabitRecoverySchedule? {
    val now = Instant.ofEpochMilli(nowEpochMs).atZone(zoneId)
    val retry = now.plusSeconds(retryDelayMs / 1_000L)
    val endOfDay = now.toLocalDate().plusDays(1).atStartOfDay(zoneId)
    return retry.takeIf { it.isBefore(endOfDay) }?.let {
        HabitRecoverySchedule(it.toInstant().toEpochMilli(), now.toLocalDate().toString())
    }
}

internal fun shouldDeliverHabitRecovery(
    nowEpochMs: Long,
    expiresAtEpochMs: Long,
    enabled: Boolean,
    notificationsAllowed: Boolean,
    alreadyDelivered: Boolean,
): Boolean = enabled && notificationsAllowed && !alreadyDelivered && nowEpochMs < expiresAtEpochMs

internal fun habitRecoveryNotificationText(habitName: String, tinyAction: String): Pair<String, String> =
    "오늘은 이만큼만 해볼까요?" to "$habitName · $tinyAction"

internal enum class HabitRecoveryHttpDisposition { RESPONSE, RETRY_TODAY, NEXT_DAY }

internal fun habitRecoveryHttpDisposition(statusCode: Int): HabitRecoveryHttpDisposition = when (statusCode) {
    in 200..299 -> HabitRecoveryHttpDisposition.RESPONSE
    in 500..599 -> HabitRecoveryHttpDisposition.RETRY_TODAY
    else -> HabitRecoveryHttpDisposition.NEXT_DAY
}
