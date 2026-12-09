package dev.stint.shared

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

const val JOURNAL_SLOT_MINUTES = 10
const val JOURNAL_TEXT_LIMIT = 4000

fun journalSlotStart(hour: Int, minute: Int): Int =
    hour * 60 + minute / JOURNAL_SLOT_MINUTES * JOURNAL_SLOT_MINUTES

@Serializable
data class Observation(
    val id: String,
    val minuteOfDay: Int,
    val createdAtEpochMs: Long,
    val text: String,
)

@Serializable
data class JournalOrder(val minuteOfDay: Int, val itemIds: List<String>)

@Serializable
data class JournalDay(
    val date: String,
    val revision: Long,
    val observations: List<Observation>,
    val orders: List<JournalOrder>,
    val sessions: List<FocusSession>,
)

@Serializable
sealed interface JournalChange {
    @Serializable
    @SerialName("save_observation")
    data class SaveObservation(val id: String, val minuteOfDay: Int, val text: String) : JournalChange

    @Serializable
    @SerialName("delete_observation")
    data class DeleteObservation(val id: String) : JournalChange

    @Serializable
    @SerialName("reorder_slot")
    data class ReorderSlot(val minuteOfDay: Int, val itemIds: List<String>) : JournalChange
}

@Serializable
data class JournalMutationRequest(
    val context: MutationContext,
    val expectedJournalRevision: Long,
    val change: JournalChange,
)
