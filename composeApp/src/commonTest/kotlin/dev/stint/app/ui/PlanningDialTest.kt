package dev.stint.app.ui

import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlanningDialTest {
    @Test
    fun `segment containment handles the twelve oclock wrap`() {
        assertTrue(planningTurnContains(-1f / 24f, 1f / 24f, 0f))
        assertTrue(planningTurnContains(-1f / 24f, 1f / 24f, .99f))
        assertTrue(planningTurnContains(-1f / 24f, 1f / 24f, .01f))
        assertFalse(planningTurnContains(-1f / 24f, 1f / 24f, .1f))
    }

    @Test
    fun `hit testing returns the painted segment without changing geometry`() {
        val segments = (0 until 12).map { index ->
            PlanningDialSegment(
                from = index / 12f - 1f / 24f,
                to = index / 12f + 1f / 24f,
                color = Color.Black,
            )
        }
        val size = Size(320f, 320f)
        fun point(turn: Float, radius: Float = 110f): Offset {
            val angle = turn * 2f * PI.toFloat() - PI.toFloat() / 2f
            return Offset(
                size.width / 2f + cos(angle) * radius,
                size.height / 2f + sin(angle) * radius,
            )
        }

        assertEquals(0, planningDialSegmentAt(point(0f), size, segments))
        assertEquals(3, planningDialSegmentAt(point(.25f), size, segments))
        assertEquals(11, planningDialSegmentAt(point(11f / 12f), size, segments))
        assertNull(planningDialSegmentAt(point(.25f, radius = 40f), size, segments))
        assertNull(planningDialSegmentAt(point(.25f, radius = 150f), size, segments))
    }
}
