package dev.stint.app.ui

import dev.stint.shared.HourPlan
import dev.stint.shared.PlanCycle

internal data class HourPlanDraft(
    private val plan: HourPlan,
    val title: String = plan.title,
) {
    val hour: Int get() = plan.hour

    fun validatedPlan(): HourPlan? {
        val normalizedTitle = title.trim()
        if (hour !in 0..23 || normalizedTitle.isEmpty() || normalizedTitle.length > 40) return null
        return plan.copy(title = normalizedTitle)
    }
}

// Keep the existing payload readable by clients that still edit within-hour plans.
internal fun HourPlan?.toDraft(hour: Int, defaultCycle: PlanCycle): HourPlanDraft =
    HourPlanDraft(this ?: HourPlan(hour, "", defaultCycle))

internal fun planningClock(minutes: Int): String {
    val safe = minutes.coerceIn(0, 24 * 60)
    return "${(safe / 60).toString().padStart(2, '0')}:${(safe % 60).toString().padStart(2, '0')}"
}

internal fun planningRange(fromMinutes: Int, toMinutes: Int): String =
    "${planningClock(fromMinutes)}–${planningClock(toMinutes)}"
