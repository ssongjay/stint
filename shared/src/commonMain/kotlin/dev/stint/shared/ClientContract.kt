package dev.stint.shared

import kotlinx.coroutines.flow.StateFlow
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

@Serializable
data class ConnectionSettings(
    val baseUrl: String = "",
    @Transient val token: String = "",
    val deviceId: String = "",
    val deviceName: String = "",
)

enum class ConnectionStatus { SETUP, CONNECTING, CONNECTED, OFFLINE }

enum class AppBackground {
    CREAM,
    WHITE;

    companion object {
        fun fromStored(value: String?): AppBackground =
            entries.firstOrNull { it.name == value } ?: CREAM
    }
}

data class ClientState(
    val settings: ConnectionSettings,
    val snapshot: Snapshot? = null,
    val serverNowEpochMs: Long = 0,
    val connection: ConnectionStatus = ConnectionStatus.SETUP,
    val working: Boolean = false,
    val message: String? = null,
    val clockStyle: TimerClockStyle = TimerClockStyle.ORBIT,
    val background: AppBackground = AppBackground.CREAM,
    val planning: PlanningState = PlanningState(),
    val journal: JournalState = JournalState(),
    val habits: HabitState = HabitState(),
)

data class HabitState(
    val dashboard: HabitDashboard? = null,
    val loading: Boolean = false,
    val saving: Boolean = false,
    val error: String? = null,
    val lastSavedChange: HabitChange? = null,
)

data class JournalState(
    val date: String? = null,
    val day: JournalDay? = null,
    val loading: Boolean = false,
    val saving: Boolean = false,
    val error: String? = null,
    val lastSavedChange: JournalChange? = null,
)

data class PlanningState(
    val date: String? = null,
    val day: DayPlan? = null,
    val loading: Boolean = false,
    val saving: Boolean = false,
    val error: String? = null,
)

/** 플랫폼 UI가 서버 동기화 구현을 직접 알지 않도록 사용자 명령과 관찰 상태만 노출하는 경계다. */
interface ClientController {
    val state: StateFlow<ClientState>
    fun configure(baseUrl: String, token: String)
    fun start(subjectId: String, mode: TimerMode = TimerMode.COUNTDOWN, focusSeconds: Int? = null)
    fun pause()
    fun resume()
    fun finish()
    fun skipBreak()
    fun resetFocusCycle(subjectId: String)
    fun setTimerDuration(targetSeconds: Int, expectedRevision: Long? = null)
    fun setSubjectFocusDuration(subjectId: String, targetSeconds: Int, expectedRevision: Long)
    fun saveSubject(subject: Subject)
    fun saveMemo(sessionId: String, memo: String)
    fun selectPlanDate(date: String?)
    fun saveHourPlan(date: String, hour: Int, plan: HourPlan?, expectedPlanRevision: Long)
    fun savePlanDefault(cycle: PlanCycle, expectedPlanRevision: Long)
    fun selectJournalDate(date: String?, zoneId: String)
    fun saveJournalChange(date: String, zoneId: String, change: JournalChange, expectedJournalRevision: Long)
    fun setHabitsOpen(open: Boolean)
    fun refreshHabits()
    fun saveHabitChange(change: HabitChange, expectedHabitRevision: Long)
    fun refresh()
    fun dismissMessage()
    fun setClockStyle(style: TimerClockStyle)
    fun setBackground(background: AppBackground)
    fun close()
}

/** 서버 스냅샷과 기기 전용 설정의 저장 위치를 Android와 macOS가 각자 구현하는 경계다. */
interface LocalStore {
    fun loadSettings(): ConnectionSettings
    fun saveSettings(settings: ConnectionSettings)
    fun loadSnapshot(): Snapshot?
    fun saveSnapshot(snapshot: Snapshot)
    fun loadClockStyle(): TimerClockStyle
    fun saveClockStyle(style: TimerClockStyle)
    fun loadBackground(): AppBackground
    fun saveBackground(background: AppBackground)
}
