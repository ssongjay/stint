package dev.stint.app.ui

import dev.stint.shared.HourPlan
import dev.stint.shared.PlanCycle
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class PlanningDraftTest {
    @Test
    fun `a new hour saves a trimmed title with the compatible default payload`() {
        val draft = null.toDraft(3, PlanCycle.TWENTY_FIVE_FIVE)
        assertNull(draft.validatedPlan())
        assertNull(draft.copy(title = " ").validatedPlan())
        assertNull(draft.copy(title = "제".repeat(41)).validatedPlan())
        assertEquals(HourPlan(3, "제목", PlanCycle.TWENTY_FIVE_FIVE), draft.copy(title = " 제목 ").validatedPlan())
    }

    @Test
    fun `renaming an existing hour preserves its stored cycle and durations`() {
        val plan = HourPlan(23, "마무리", PlanCycle.TWENTY_FIVE_FIVE, listOf(23, 27))
        val draft = plan.toDraft(23, PlanCycle.FIFTEEN_FIVE)
        assertEquals(plan.copy(title = "새 계획"), draft.copy(title = "새 계획").validatedPlan())
        assertEquals("23:00–24:00", planningRange(23 * 60, 24 * 60))
    }
}
