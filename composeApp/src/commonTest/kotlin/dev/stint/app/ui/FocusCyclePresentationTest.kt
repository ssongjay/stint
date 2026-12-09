package dev.stint.app.ui

import dev.stint.shared.FocusCycle
import dev.stint.shared.Subject
import dev.stint.shared.TimerMode
import dev.stint.shared.TimerPhase
import dev.stint.shared.TimerState
import dev.stint.shared.TimerStatus
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class FocusCyclePresentationTest {
    private val subject = Subject(
        id = "study",
        name = "공부",
        longBreakEvery = 4,
        pomodoroEnabled = true,
        longBreakEnabled = true,
    )

    @Test
    fun idleSameSubjectSameDayCanResetItsProgress() {
        val presentation = focusCyclePresentation(
            timer = idleTimer(completed = 2),
            subject = subject,
            selectedMode = TimerMode.COUNTDOWN,
            today = "2026-12-09",
        )

        assertTrue(presentation.visible)
        assertEquals(2, presentation.completed)
        assertEquals(4, presentation.interval)
        assertTrue(presentation.canReset)
    }

    @Test
    fun differentSubjectOrNextDayPreviewsANewCycleWithoutResettingStoredState() {
        val differentSubject = focusCyclePresentation(
            timer = idleTimer(completed = 2),
            subject = subject.copy(id = "other"),
            selectedMode = TimerMode.COUNTDOWN,
            today = "2026-12-09",
        )
        val nextDay = focusCyclePresentation(
            timer = idleTimer(completed = 2),
            subject = subject,
            selectedMode = TimerMode.COUNTDOWN,
            today = "2026-12-10",
        )

        assertEquals(0, differentSubject.completed)
        assertFalse(differentSubject.canReset)
        assertEquals(0, nextDay.completed)
        assertFalse(nextDay.canReset)
    }

    @Test
    fun completedCyclePreviewsZeroWhileActiveLongBreakShowsThreshold() {
        val idle = focusCyclePresentation(
            timer = idleTimer(completed = 4),
            subject = subject,
            selectedMode = TimerMode.COUNTDOWN,
            today = "2026-12-09",
        )
        val breakTimer = idleTimer(completed = 4).copy(
            status = TimerStatus.RUNNING,
            phase = TimerPhase.LONG_BREAK,
        )
        val active = focusCyclePresentation(
            timer = breakTimer,
            subject = subject,
            selectedMode = TimerMode.COUNTDOWN,
            today = "2026-12-09",
        )

        assertEquals(0, idle.completed)
        assertFalse(idle.canReset)
        assertEquals(4, active.completed)
        assertFalse(active.canReset)
    }

    @Test
    fun shortBreakOnlyAndStopwatchHideLongBreakCycle() {
        val shortOnly = focusCyclePresentation(
            timer = idleTimer(completed = 2),
            subject = subject.copy(longBreakEnabled = false),
            selectedMode = TimerMode.COUNTDOWN,
            today = "2026-12-09",
        )
        val stopwatch = focusCyclePresentation(
            timer = idleTimer(completed = 2),
            subject = subject,
            selectedMode = TimerMode.STOPWATCH,
            today = "2026-12-09",
        )

        assertFalse(shortOnly.visible)
        assertFalse(stopwatch.visible)
    }

    private fun idleTimer(completed: Int) = TimerState(
        subjectId = subject.id,
        focusCycle = FocusCycle("2026-12-09", "Asia/Seoul", completed),
    )
}
