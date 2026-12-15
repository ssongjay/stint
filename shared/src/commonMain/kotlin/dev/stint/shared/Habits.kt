package dev.stint.shared

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

const val HABIT_NAME_LIMIT = 40
const val HABIT_ACTION_LIMIT = 120

@Serializable
data class Habit(
    val id: String,
    val name: String,
    val regularAction: String,
    val tinyAction: String,
    val startsOn: String,
    val scheduleZoneId: String,
    val archived: Boolean = false,
)

@Serializable
enum class HabitCompletionKind { REGULAR, TINY }

@Serializable
data class HabitDashboardRow(
    val habit: Habit,
    val effectiveDate: String,
    val completion: HabitCompletionKind? = null,
    val missedYesterday: Boolean = false,
    val currentStreakDays: Int = 0,
)

@Serializable
data class HabitDashboard(
    val revision: Long,
    val rows: List<HabitDashboardRow>,
    val refreshAtEpochMs: Long? = null,
)

@Serializable
sealed interface HabitChange {
    @Serializable
    @SerialName("save")
    data class Save(
        val id: String,
        val name: String,
        val regularAction: String,
        val tinyAction: String,
        val zoneId: String,
    ) : HabitChange

    @Serializable
    @SerialName("set_archived")
    data class SetArchived(val id: String, val archived: Boolean) : HabitChange

    @Serializable
    @SerialName("set_completion")
    data class SetCompletion(
        val id: String,
        val expectedDate: String,
        val kind: HabitCompletionKind? = null,
    ) : HabitChange
}

@Serializable
data class HabitMutationRequest(
    val context: MutationContext,
    val expectedHabitRevision: Long,
    val change: HabitChange,
)

@Serializable
data class HabitRecoveryCandidate(
    val habitId: String,
    val habitName: String,
    val tinyAction: String,
    val recoveryKey: String,
    val expiresAtEpochMs: Long,
)

@Serializable
data class HabitRecoveryResponse(
    val candidates: List<HabitRecoveryCandidate>,
    val nextCheckAtEpochMs: Long? = null,
)
