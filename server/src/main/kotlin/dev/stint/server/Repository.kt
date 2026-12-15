package dev.stint.server

import dev.stint.shared.DeviceInfo
import dev.stint.shared.DayPlan
import dev.stint.shared.FocusCycle
import dev.stint.shared.FocusSession
import dev.stint.shared.HourPlan
import dev.stint.shared.Habit
import dev.stint.shared.HabitChange
import dev.stint.shared.HabitCompletionKind
import dev.stint.shared.HabitDashboard
import dev.stint.shared.HabitDashboardRow
import dev.stint.shared.HabitMutationRequest
import dev.stint.shared.HabitRecoveryCandidate
import dev.stint.shared.HabitRecoveryResponse
import dev.stint.shared.HABIT_ACTION_LIMIT
import dev.stint.shared.HABIT_NAME_LIMIT
import dev.stint.shared.JOURNAL_TEXT_LIMIT
import dev.stint.shared.JournalChange
import dev.stint.shared.JournalDay
import dev.stint.shared.JournalMutationRequest
import dev.stint.shared.JournalOrder
import dev.stint.shared.MutationContext
import dev.stint.shared.Observation
import dev.stint.shared.PlanCycle
import dev.stint.shared.SaveHourPlanRequest
import dev.stint.shared.SaveMemoRequest
import dev.stint.shared.SavePlanDefaultRequest
import dev.stint.shared.SaveSubjectRequest
import dev.stint.shared.Snapshot
import dev.stint.shared.Subject
import dev.stint.shared.TimerAction
import dev.stint.shared.TimerCommand
import dev.stint.shared.TimerMode
import dev.stint.shared.TimerPhase
import dev.stint.shared.TimerState
import dev.stint.shared.TimerStatus
import java.sql.Connection
import java.sql.ResultSet
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.util.UUID

class ValidationException(message: String) : RuntimeException(message)
class NotFoundException(message: String) : RuntimeException(message)
class RevisionConflictException(
    val latest: Snapshot,
    val stateChanged: Boolean = false,
) : RuntimeException("The state changed on another device")

data class MutationResult(val snapshot: Snapshot, val changed: Boolean)

/** MySQL 트랜잭션 안에서 상태 전이, 기록, revision, 명령 receipt를 한 번에 확정하는 저장 경계다. */
class StintRepository(
    private val database: Database,
    private val clock: Clock = SystemClock,
) {
    fun snapshot(): Snapshot = database.connection().use { connection ->
        // 한 스냅샷의 여러 SELECT가 서로 다른 시점을 보지 않도록 같은 읽기 트랜잭션으로 묶는다.
        connection.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
        connection.isReadOnly = true
        connection.autoCommit = false
        try {
            val result = snapshot(connection, clock.nowEpochMs())
            connection.commit()
            result
        } catch (error: Exception) {
            connection.rollbackAndRethrow(error)
        }
    }

    fun dayPlan(date: String): DayPlan {
        validatePlanDate(date)
        return database.connection().use { connection ->
            connection.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
            connection.isReadOnly = true
            connection.autoCommit = false
            try {
                val result = readDayPlan(connection, date)
                connection.commit()
                result
            } catch (error: Exception) {
                connection.rollbackAndRethrow(error)
            }
        }
    }

    fun journalDay(date: String, zone: String): JournalDay {
        val bounds = journalDayBounds(date, zone)
        return database.connection().use { connection ->
            connection.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
            connection.isReadOnly = true
            connection.autoCommit = false
            try {
                val result = readJournalDay(connection, date, bounds)
                connection.commit()
                result
            } catch (error: Exception) {
                connection.rollbackAndRethrow(error)
            }
        }
    }

    fun habitDashboard(): HabitDashboard = database.connection().use { connection ->
        connection.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
        connection.isReadOnly = true
        connection.autoCommit = false
        try {
            val result = readHabitDashboard(connection, clock.nowEpochMs())
            connection.commit()
            result
        } catch (error: Exception) {
            connection.rollbackAndRethrow(error)
        }
    }

    fun habitRecovery(date: String, zone: String): HabitRecoveryResponse {
        validatePlanDate(date)
        val deliveryZone = parseZone(zone)
        val now = clock.nowEpochMs()
        val deliveryNow = Instant.ofEpochMilli(now).atZone(deliveryZone)
        if (deliveryNow.toLocalDate().toString() != date) throw ValidationException("Recovery date must be today")
        val nine = deliveryNow.toLocalDate().atTime(9, 0).atZone(deliveryZone)
        val nextMidnight = deliveryNow.toLocalDate().plusDays(1).atStartOfDay(deliveryZone)
        if (deliveryNow.isBefore(nine)) {
            return HabitRecoveryResponse(emptyList(), nine.toInstant().toEpochMilli())
        }
        return database.connection().use { connection ->
            connection.transactionIsolation = Connection.TRANSACTION_REPEATABLE_READ
            connection.isReadOnly = true
            connection.autoCommit = false
            try {
                var nextCheckAt: Long? = null
                val candidates = readHabits(connection, includeArchived = false).mapNotNull { habit ->
                    val habitZone = parseZone(habit.scheduleZoneId)
                    val habitNow = Instant.ofEpochMilli(now).atZone(habitZone)
                    val effectiveDate = habitNow.toLocalDate()
                    val habitMidnight = effectiveDate.plusDays(1).atStartOfDay(habitZone).toInstant().toEpochMilli()
                    if (habitMidnight < nextMidnight.toInstant().toEpochMilli()) {
                        nextCheckAt = minOf(nextCheckAt ?: Long.MAX_VALUE, habitMidnight)
                    }
                    if (hasHabitCompletion(connection, habit.id, effectiveDate)) return@mapNotNull null
                    val missedDate = effectiveDate.minusDays(1)
                    if (missedDate.isBefore(LocalDate.parse(habit.startsOn)) ||
                        hasHabitCompletion(connection, habit.id, missedDate)
                    ) return@mapNotNull null
                    val priorDate = missedDate.minusDays(1)
                    val firstMiss = missedDate.toString() == habit.startsOn ||
                        hasHabitCompletion(connection, habit.id, priorDate)
                    if (!firstMiss) return@mapNotNull null
                    HabitRecoveryCandidate(
                        habitId = habit.id,
                        habitName = habit.name,
                        tinyAction = habit.tinyAction,
                        recoveryKey = "${habit.id}:${missedDate}",
                        expiresAtEpochMs = minOf(nextMidnight.toInstant().toEpochMilli(), habitMidnight),
                    )
                }
                connection.commit()
                val nextDeliveryMorning = deliveryNow.toLocalDate().plusDays(1).atTime(9, 0)
                    .atZone(deliveryZone).toInstant().toEpochMilli()
                HabitRecoveryResponse(candidates, nextCheckAt ?: nextDeliveryMorning)
            } catch (error: Exception) {
                connection.rollbackAndRethrow(error)
            }
        }
    }

    fun touchDevice(id: String, name: String) {
        validateDevice(id, name)
        database.connection().use { connection ->
            connection.prepareStatement(
                """
                INSERT INTO devices(id, name, last_seen_at_ms) VALUES (?, ?, ?)
                ON DUPLICATE KEY UPDATE name = VALUES(name), last_seen_at_ms = VALUES(last_seen_at_ms)
                """.trimIndent(),
            ).use { statement ->
                statement.setString(1, id)
                statement.setString(2, name)
                statement.setLong(3, clock.nowEpochMs())
                statement.executeUpdate()
            }
        }
    }

    fun execute(command: TimerCommand): MutationResult = mutate(command.context) { connection, now, _ ->
        val timer = readTimer(connection, forUpdate = true)
        val subject = timer.subjectId?.let { readSubject(connection, it) }
        val next = when (command.action) {
            TimerAction.START -> {
                if (timer.status != TimerStatus.IDLE) throw ValidationException("Finish the current timer before starting another")
                val requestedSubjectId = command.subjectId ?: timer.subjectId
                    ?: throw ValidationException("subjectId is required")
                val requestedSubject = readSubject(connection, requestedSubjectId)
                    ?: throw NotFoundException("Subject was not found")
                if (requestedSubject.archived) throw ValidationException("An archived subject cannot be started")
                val target = command.focusSeconds ?: requestedSubject.focusSeconds
                validateDuration(target, "focusSeconds")
                val previousCycle = timer.focusCycle
                val cycleZone = focusCycleZone(command.focusCycleZoneId, previousCycle?.zoneId)
                val cycleDate = Instant.ofEpochMilli(now).atZone(cycleZone).toLocalDate().toString()
                val retainedCompleted = previousCycle?.completed?.takeIf {
                    timer.subjectId == requestedSubject.id &&
                        previousCycle.date == cycleDate &&
                        requestedSubject.pomodoroEnabled &&
                        requestedSubject.longBreakEnabled &&
                        it < requestedSubject.longBreakEvery
                } ?: 0
                timer.copy(
                    id = UUID.randomUUID().toString(),
                    subjectId = requestedSubject.id,
                    status = TimerStatus.RUNNING,
                    phase = TimerPhase.FOCUS,
                    mode = command.mode,
                    targetSeconds = target,
                    accumulatedMillis = 0,
                    runningSinceEpochMs = now,
                    startedAtEpochMs = now,
                    controllingDeviceId = command.context.deviceId,
                    controllingDeviceName = command.context.deviceName,
                    focusCycle = FocusCycle(cycleDate, cycleZone.id, retainedCompleted),
                )
            }
            TimerAction.PAUSE -> TimerEngine.pause(timer, now)
            TimerAction.RESUME -> TimerEngine.resume(
                timer,
                now,
                command.context.deviceId,
                command.context.deviceName,
            )
            TimerAction.FINISH -> {
                if (timer.status == TimerStatus.IDLE) throw ValidationException("There is no active timer")
                val settlement = TimerEngine.finish(timer, subject, now, command.context.deviceName)
                settlement.session?.let { insertSession(connection, it, now) }
                settlement.timer
            }
            TimerAction.SKIP_BREAK -> {
                if (timer.phase == TimerPhase.FOCUS || timer.status == TimerStatus.IDLE) {
                    throw ValidationException("There is no break to skip")
                }
                TimerEngine.idleFocus(timer, subject)
            }
            TimerAction.SET_DURATION -> {
                val target = command.targetSeconds
                    ?: throw ValidationException("바꿀 시간을 입력해 주세요.")
                if (timer.status != TimerStatus.PAUSED || timer.mode != TimerMode.COUNTDOWN) {
                    throw ValidationException("일시정지한 카운트다운에서만 시간을 바꿀 수 있어요.")
                }
                if (target !in 1..14_400) {
                    throw ValidationException("시간은 1초부터 4시간까지 설정할 수 있어요.")
                }
                if (target * 1000L <= timer.accumulatedMillis) {
                    throw ValidationException("지난 시간보다 길게 설정해 주세요.")
                }
                TimerEngine.setDuration(timer, target)
            }
            TimerAction.RESET_CYCLE -> {
                if (timer.status != TimerStatus.IDLE) {
                    throw ValidationException("집중이나 휴식을 마친 뒤 새 사이클을 시작해 주세요.")
                }
                val requestedSubjectId = command.subjectId
                    ?: throw ValidationException("subjectId is required")
                if (timer.subjectId != requestedSubjectId) {
                    throw ValidationException("선택한 주제의 사이클만 초기화할 수 있어요.")
                }
                val cycle = timer.focusCycle
                    ?: throw ValidationException("초기화할 사이클이 없어요.")
                timer.copy(focusCycle = cycle.copy(completed = 0))
            }
        }
        writeTimer(connection, next)
    }

    fun saveSubject(request: SaveSubjectRequest): MutationResult = mutate(request.context) { connection, now, _ ->
        validateSubject(request.subject)
        connection.prepareStatement(
            """
            INSERT INTO subjects(
              id, name, color_hex, focus_seconds, short_break_seconds, long_break_seconds,
              long_break_every, archived, pomodoro_enabled, auto_start_break, long_break_enabled, created_at_ms
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
            ON DUPLICATE KEY UPDATE
              name = VALUES(name), color_hex = VALUES(color_hex), focus_seconds = VALUES(focus_seconds),
              short_break_seconds = VALUES(short_break_seconds), long_break_seconds = VALUES(long_break_seconds),
              long_break_every = VALUES(long_break_every), archived = VALUES(archived),
              pomodoro_enabled = IF(?, VALUES(pomodoro_enabled), pomodoro_enabled),
              auto_start_break = IF(?, VALUES(auto_start_break), auto_start_break),
              long_break_enabled = IF(?, VALUES(long_break_enabled), long_break_enabled)
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, request.subject.id)
            statement.setString(2, request.subject.name.trim())
            statement.setString(3, request.subject.colorHex.uppercase())
            statement.setInt(4, request.subject.focusSeconds)
            statement.setInt(5, request.subject.shortBreakSeconds)
            statement.setInt(6, request.subject.longBreakSeconds)
            statement.setInt(7, request.subject.longBreakEvery)
            statement.setBoolean(8, request.subject.archived)
            statement.setBoolean(9, request.subject.pomodoroEnabled)
            statement.setBoolean(10, request.subject.autoStartBreak)
            statement.setBoolean(11, request.subject.longBreakEnabled)
            statement.setLong(12, now)
            statement.setBoolean(13, request.includesFlowSettings)
            statement.setBoolean(14, request.includesFlowSettings)
            statement.setBoolean(15, request.includesLongBreakSetting)
            statement.executeUpdate()
        }
    }

    fun saveMemo(sessionId: String, request: SaveMemoRequest): MutationResult = mutate(request.context) { connection, now, nextRevision ->
        if (sessionId.isBlank() || sessionId.length > 64) throw ValidationException("Invalid session id")
        if (request.memo.length > 4_000) throw ValidationException("Memo must be at most 4000 characters")
        val normalizedMemo = request.memo.trim()
        val updated = connection.prepareStatement("UPDATE focus_sessions SET memo = ? WHERE id = ?").use { statement ->
            statement.setString(1, normalizedMemo)
            statement.setString(2, sessionId)
            statement.executeUpdate()
        }
        if (updated == 0 && !sessionExists(connection, sessionId)) throw NotFoundException("Session was not found")
        if (normalizedMemo.isNotEmpty()) rememberMemo(connection, normalizedMemo, nextRevision, now)
    }

    fun saveHourPlan(date: String, hour: Int, request: SaveHourPlanRequest): MutationResult {
        validatePlanDate(date)
        if (hour !in 0..23) throw ValidationException("Hour must be between 0 and 23")
        return mutate(request.context, request.expectedPlanRevision) { connection, now, _ ->
            val normalized = request.plan?.let { plan ->
                if (plan.hour != hour) throw ValidationException("Plan hour must match the path hour")
                validateHourPlan(plan)
            }
            if (normalized == null) {
                connection.prepareStatement("DELETE FROM hour_plans WHERE plan_date = ? AND plan_hour = ?").use { statement ->
                    statement.setString(1, date)
                    statement.setInt(2, hour)
                    statement.executeUpdate()
                }
            } else {
                connection.prepareStatement(
                    """
                    INSERT INTO hour_plans(plan_date, plan_hour, title, cycle, study_minutes, updated_at_ms)
                    VALUES (?, ?, ?, ?, ?, ?)
                    ON DUPLICATE KEY UPDATE
                      title=VALUES(title), cycle=VALUES(cycle), study_minutes=VALUES(study_minutes),
                      updated_at_ms=VALUES(updated_at_ms)
                    """.trimIndent(),
                ).use { statement ->
                    statement.setString(1, date)
                    statement.setInt(2, hour)
                    statement.setString(3, normalized.title)
                    statement.setString(4, normalized.cycle.name)
                    statement.setString(5, normalized.studyMinutes.joinToString(","))
                    statement.setLong(6, now)
                    statement.executeUpdate()
                }
            }
        }
    }

    fun savePlanDefault(request: SavePlanDefaultRequest): MutationResult =
        mutate(request.context, request.expectedPlanRevision) { connection, _, _ ->
            connection.prepareStatement("UPDATE plan_state SET default_cycle = ? WHERE id = 1").use { statement ->
                statement.setString(1, request.cycle.name)
                statement.executeUpdate()
            }
        }

    fun mutateJournal(date: String, zone: String, request: JournalMutationRequest): MutationResult {
        val bounds = journalDayBounds(date, zone)
        return mutate(request.context, expectedJournalRevision = request.expectedJournalRevision) { connection, now, _ ->
            when (val change = request.change) {
                is JournalChange.SaveObservation -> saveObservation(connection, date, change, now)
                is JournalChange.DeleteObservation -> deleteObservation(connection, date, change.id)
                is JournalChange.ReorderSlot -> reorderJournalSlot(connection, date, bounds, change, now)
            }
        }
    }

    fun mutateHabit(request: HabitMutationRequest): MutationResult =
        mutate(request.context, expectedHabitRevision = request.expectedHabitRevision) { connection, now, _ ->
            when (val change = request.change) {
                is HabitChange.Save -> saveHabit(connection, change, now)
                is HabitChange.SetArchived -> setHabitArchived(connection, change, now)
                is HabitChange.SetCompletion -> setHabitCompletion(connection, change, now)
            }
        }

    fun settleExpired(): MutationResult? = database.connection().use { connection ->
        connection.autoCommit = false
        try {
            val revision = lockRevision(connection)
            val settlement = settleLocked(connection, clock.nowEpochMs())
            if (settlement == null) {
                connection.rollback()
                return@use null
            }
            val now = clock.nowEpochMs()
            setRevision(connection, revision + 1)
            val result = snapshot(connection, now)
            connection.commit()
            MutationResult(result, changed = true)
        } catch (error: Exception) {
            connection.rollbackAndRethrow(error)
        }
    }

    /**
     * 같은 commandId는 재실행하지 않고, 최신 revision을 본 요청만 변경한다.
     * 도메인 변경과 receipt 저장을 같은 커밋에 넣어 응답 유실 후 재시도도 안전하게 만든다.
     */
    private fun mutate(
        context: MutationContext,
        expectedPlanRevision: Long? = null,
        expectedJournalRevision: Long? = null,
        expectedHabitRevision: Long? = null,
        change: (Connection, Long, Long) -> Unit,
    ): MutationResult {
        validateContext(context)
        if (expectedPlanRevision != null && expectedPlanRevision < 0) {
            throw ValidationException("Invalid plan revision")
        }
        if (expectedJournalRevision != null && expectedJournalRevision < 0) {
            throw ValidationException("Invalid journal revision")
        }
        if (expectedHabitRevision != null && expectedHabitRevision < 0) {
            throw ValidationException("Invalid habit revision")
        }
        return database.connection().use { connection ->
            connection.autoCommit = false
            try {
                val currentRevision = lockRevision(connection)
                // receipt를 revision보다 먼저 확인해야 이미 성공한 요청의 네트워크 재시도가 충돌로 오인되지 않는다.
                if (isProcessed(connection, context.commandId)) {
                    val current = snapshot(connection, clock.nowEpochMs())
                    connection.commit()
                    return@use MutationResult(current, changed = false)
                }
                val now = clock.nowEpochMs()
                // 명령 직전에 만료를 먼저 확정해 이미 끝난 타이머에 PAUSE 같은 오래된 동작이 적용되지 않게 한다.
                val settlement = settleLocked(connection, now)
                val effectiveRevision = currentRevision + if (settlement == null) 0 else 1
                if (settlement != null) setRevision(connection, effectiveRevision)
                val planRevision = expectedPlanRevision?.let { lockPlanRevision(connection) }
                val journalRevision = expectedJournalRevision?.let { lockJournalRevision(connection) }
                val habitRevision = expectedHabitRevision?.let { lockHabitRevision(connection) }
                val revisionMatches = when {
                    expectedPlanRevision != null -> expectedPlanRevision == planRevision
                    expectedJournalRevision != null -> expectedJournalRevision == journalRevision
                    expectedHabitRevision != null -> expectedHabitRevision == habitRevision
                    else -> context.expectedRevision == effectiveRevision
                }
                if (!revisionMatches) {
                    val latest = snapshot(connection, clock.nowEpochMs())
                    if (settlement == null) connection.rollback() else connection.commit()
                    throw RevisionConflictException(latest, stateChanged = settlement != null)
                }
                val nextRevision = effectiveRevision + 1
                change(connection, now, nextRevision)
                touchDevice(connection, context.deviceId, context.deviceName, now)
                connection.prepareStatement(
                    "INSERT INTO processed_commands(command_id, processed_at_ms) VALUES (?, ?)",
                ).use { statement ->
                    statement.setString(1, context.commandId)
                    statement.setLong(2, now)
                    statement.executeUpdate()
                }
                if (planRevision != null) setPlanRevision(connection, planRevision + 1)
                if (journalRevision != null) setJournalRevision(connection, journalRevision + 1)
                if (habitRevision != null) setHabitRevision(connection, habitRevision + 1)
                setRevision(connection, nextRevision)
                val result = snapshot(connection, now)
                connection.commit()
                MutationResult(result, changed = true)
            } catch (error: Exception) {
                if (error is RevisionConflictException && error.stateChanged) throw error
                connection.rollbackAndRethrow(error)
            }
        }
    }

    private fun settleLocked(connection: Connection, now: Long): Settlement? {
        val timer = readTimer(connection, forUpdate = true)
        val subject = timer.subjectId?.let { readSubject(connection, it) } ?: return null
        val settlement = TimerEngine.settleExpired(timer, subject, now) ?: return null
        settlement.session?.let { insertSession(connection, it, now) }
        writeTimer(connection, settlement.timer)
        return settlement
    }

    private fun snapshot(connection: Connection, now: Long): Snapshot = Snapshot(
        serverNowEpochMs = now,
        revision = connection.createStatement().use { statement ->
            statement.executeQuery("SELECT revision FROM app_state WHERE id = 1").use { result ->
                check(result.next()) { "app_state is missing" }
                result.getLong(1)
            }
        },
        subjects = readSubjects(connection),
        timer = readTimer(connection),
        sessions = readSessions(connection),
        devices = readDevices(connection, now),
        recentMemos = readRecentMemos(connection),
        planRevision = readPlanRevision(connection),
        journalRevision = readJournalRevision(connection),
        habitRevision = readHabitRevision(connection),
    )

    private fun readHabitDashboard(connection: Connection, now: Long): HabitDashboard {
        val rows = readHabits(connection, includeArchived = true).map { habit ->
            val effectiveDate = Instant.ofEpochMilli(now).atZone(parseZone(habit.scheduleZoneId)).toLocalDate()
            val completion = readHabitCompletion(connection, habit.id, effectiveDate)
            HabitDashboardRow(
                habit = habit,
                effectiveDate = effectiveDate.toString(),
                completion = completion,
                missedYesterday = !effectiveDate.minusDays(1).isBefore(LocalDate.parse(habit.startsOn)) &&
                    !hasHabitCompletion(connection, habit.id, effectiveDate.minusDays(1)),
                currentStreakDays = habitStreak(connection, habit, effectiveDate, completion != null),
            )
        }
        val refreshAt = rows.filterNot { it.habit.archived }.minOfOrNull { row ->
            LocalDate.parse(row.effectiveDate).plusDays(1)
                .atStartOfDay(parseZone(row.habit.scheduleZoneId)).toInstant().toEpochMilli()
        }
        return HabitDashboard(readHabitRevision(connection), rows, refreshAt)
    }

    private fun readHabits(connection: Connection, includeArchived: Boolean): List<Habit> =
        connection.prepareStatement(
            """
            SELECT id, habit_name, regular_action, tiny_action, starts_on, schedule_zone_id, archived
            FROM habits
            ${if (includeArchived) "" else "WHERE archived = FALSE"}
            ORDER BY created_at_ms, id
            """.trimIndent(),
        ).use { statement ->
            statement.executeQuery().use { result ->
                buildList {
                    while (result.next()) add(
                        Habit(
                            id = result.getString("id"),
                            name = result.getString("habit_name"),
                            regularAction = result.getString("regular_action"),
                            tinyAction = result.getString("tiny_action"),
                            startsOn = result.getString("starts_on"),
                            scheduleZoneId = result.getString("schedule_zone_id"),
                            archived = result.getBoolean("archived"),
                        ),
                    )
                }
            }
        }

    private fun readHabit(connection: Connection, id: String, forUpdate: Boolean = false): Habit? =
        connection.prepareStatement(
            """
            SELECT id, habit_name, regular_action, tiny_action, starts_on, schedule_zone_id, archived
            FROM habits WHERE id = ?${if (forUpdate) " FOR UPDATE" else ""}
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, id)
            statement.executeQuery().use { result ->
                if (!result.next()) null else Habit(
                    id = result.getString("id"),
                    name = result.getString("habit_name"),
                    regularAction = result.getString("regular_action"),
                    tinyAction = result.getString("tiny_action"),
                    startsOn = result.getString("starts_on"),
                    scheduleZoneId = result.getString("schedule_zone_id"),
                    archived = result.getBoolean("archived"),
                )
            }
        }

    private fun readHabitCompletion(connection: Connection, habitId: String, date: LocalDate): HabitCompletionKind? =
        connection.prepareStatement(
            "SELECT completion_kind FROM habit_completions WHERE habit_id = ? AND completion_date = ?",
        ).use { statement ->
            statement.setString(1, habitId)
            statement.setString(2, date.toString())
            statement.executeQuery().use { result ->
                if (result.next()) HabitCompletionKind.valueOf(result.getString(1)) else null
            }
        }

    private fun hasHabitCompletion(connection: Connection, habitId: String, date: LocalDate): Boolean =
        readHabitCompletion(connection, habitId, date) != null

    private fun habitStreak(
        connection: Connection,
        habit: Habit,
        effectiveDate: LocalDate,
        completedToday: Boolean,
    ): Int {
        val start = LocalDate.parse(habit.startsOn)
        var date = if (completedToday) effectiveDate else effectiveDate.minusDays(1)
        if (date.isBefore(start)) return 0
        var count = 0
        connection.prepareStatement(
            """
            SELECT completion_date FROM habit_completions
            WHERE habit_id = ? AND completion_date BETWEEN ? AND ?
            ORDER BY completion_date DESC
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, habit.id)
            statement.setString(2, start.toString())
            statement.setString(3, date.toString())
            statement.executeQuery().use { result ->
                while (result.next() && LocalDate.parse(result.getString(1)) == date) {
                    count++
                    date = date.minusDays(1)
                }
            }
        }
        return count
    }

    private fun saveHabit(connection: Connection, change: HabitChange.Save, now: Long) {
        validateHabitId(change.id)
        val name = change.name.trim()
        val regularAction = change.regularAction.trim()
        val tinyAction = change.tinyAction.trim()
        if (name.isEmpty() || name.length > HABIT_NAME_LIMIT) {
            throw ValidationException("Habit name must be 1 to $HABIT_NAME_LIMIT characters")
        }
        if (regularAction.isEmpty() || regularAction.length > HABIT_ACTION_LIMIT) {
            throw ValidationException("Regular action must be 1 to $HABIT_ACTION_LIMIT characters")
        }
        if (tinyAction.isEmpty() || tinyAction.length > HABIT_ACTION_LIMIT) {
            throw ValidationException("Tiny action must be 1 to $HABIT_ACTION_LIMIT characters")
        }
        val requestedZone = parseZone(change.zoneId)
        val existing = readHabit(connection, change.id, forUpdate = true)
        val zone = existing?.let { parseZone(it.scheduleZoneId) } ?: requestedZone
        val today = Instant.ofEpochMilli(now).atZone(zone).toLocalDate().toString()
        val startsOn = existing?.startsOn ?: today
        connection.prepareStatement(
            """
            INSERT INTO habits(
              id, habit_name, regular_action, tiny_action, starts_on, schedule_zone_id,
              archived, created_at_ms, updated_at_ms
            ) VALUES (?, ?, ?, ?, ?, ?, FALSE, ?, ?)
            ON DUPLICATE KEY UPDATE habit_name=VALUES(habit_name), regular_action=VALUES(regular_action),
              tiny_action=VALUES(tiny_action), starts_on=VALUES(starts_on),
              schedule_zone_id=VALUES(schedule_zone_id), updated_at_ms=VALUES(updated_at_ms)
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, change.id)
            statement.setString(2, name)
            statement.setString(3, regularAction)
            statement.setString(4, tinyAction)
            statement.setString(5, startsOn)
            statement.setString(6, zone.id)
            statement.setLong(7, now)
            statement.setLong(8, now)
            statement.executeUpdate()
        }
    }

    private fun setHabitArchived(connection: Connection, change: HabitChange.SetArchived, now: Long) {
        validateHabitId(change.id)
        val habit = readHabit(connection, change.id, forUpdate = true)
            ?: throw NotFoundException("Habit was not found")
        val startsOn = if (habit.archived && !change.archived) {
            Instant.ofEpochMilli(now).atZone(parseZone(habit.scheduleZoneId)).toLocalDate().toString()
        } else {
            habit.startsOn
        }
        connection.prepareStatement(
            "UPDATE habits SET archived = ?, starts_on = ?, updated_at_ms = ? WHERE id = ?",
        ).use { statement ->
            statement.setBoolean(1, change.archived)
            statement.setString(2, startsOn)
            statement.setLong(3, now)
            statement.setString(4, change.id)
            statement.executeUpdate()
        }
    }

    private fun setHabitCompletion(connection: Connection, change: HabitChange.SetCompletion, now: Long) {
        validateHabitId(change.id)
        val habit = readHabit(connection, change.id, forUpdate = true)
            ?: throw NotFoundException("Habit was not found")
        if (habit.archived) throw ValidationException("An archived habit cannot be completed")
        validatePlanDate(change.expectedDate)
        val today = Instant.ofEpochMilli(now).atZone(parseZone(habit.scheduleZoneId)).toLocalDate().toString()
        if (change.expectedDate != today) throw ValidationException("Habit date changed; refresh and try again")
        if (LocalDate.parse(today).isBefore(LocalDate.parse(habit.startsOn))) {
            throw ValidationException("Habit cannot be completed before its start date")
        }
        val kind = change.kind
        if (kind == null) {
            connection.prepareStatement(
                "DELETE FROM habit_completions WHERE habit_id = ? AND completion_date = ?",
            ).use { statement ->
                statement.setString(1, habit.id)
                statement.setString(2, today)
                statement.executeUpdate()
            }
            return
        }
        connection.prepareStatement(
            """
            INSERT INTO habit_completions(habit_id, completion_date, completion_kind, completed_at_ms)
            VALUES (?, ?, ?, ?)
            ON DUPLICATE KEY UPDATE
              completion_kind = IF(completion_kind = 'REGULAR', completion_kind, VALUES(completion_kind)),
              completed_at_ms = VALUES(completed_at_ms)
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, habit.id)
            statement.setString(2, today)
            statement.setString(3, kind.name)
            statement.setLong(4, now)
            statement.executeUpdate()
        }
    }

    private fun readJournalDay(connection: Connection, date: String, bounds: JournalDayBounds): JournalDay {
        val observations = readJournalObservations(connection, date)
        val sessions = readJournalSessions(connection, bounds)
        val validIdsBySlot = mutableMapOf<Int, MutableSet<String>>()
        observations.forEach { observation ->
            validIdsBySlot.getOrPut(observation.minuteOfDay, ::mutableSetOf).add("observation:${observation.id}")
        }
        sessions.forEach { session ->
            val minute = session.startedAtEpochMs.toJournalMinute(bounds.zone)
            validIdsBySlot.getOrPut(minute, ::mutableSetOf).add("session:${session.id}")
        }
        val orders = readJournalOrders(connection, date).mapNotNull { order ->
            val active = validIdsBySlot[order.minuteOfDay].orEmpty()
            order.copy(itemIds = order.itemIds.filter(active::contains)).takeIf { it.itemIds.isNotEmpty() }
        }
        return JournalDay(date, readJournalRevision(connection), observations, orders, sessions)
    }

    private fun readJournalObservations(connection: Connection, date: String): List<Observation> =
        connection.prepareStatement(
            """
            SELECT id, minute_of_day, created_at_ms, observation_text
            FROM journal_observations
            WHERE journal_date = ?
            ORDER BY minute_of_day, created_at_ms, id
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, date)
            statement.executeQuery().use { result ->
                buildList {
                    while (result.next()) add(
                        Observation(
                            id = result.getString("id"),
                            minuteOfDay = result.getInt("minute_of_day"),
                            createdAtEpochMs = result.getLong("created_at_ms"),
                            text = result.getString("observation_text"),
                        ),
                    )
                }
            }
        }

    private fun readJournalSessions(connection: Connection, bounds: JournalDayBounds): List<FocusSession> =
        connection.prepareStatement(
            """
            SELECT id, subject_id, started_at_ms, ended_at_ms, duration_seconds, mode, memo, device_name
            FROM focus_sessions
            WHERE started_at_ms >= ? AND started_at_ms < ?
            ORDER BY started_at_ms, id
            """.trimIndent(),
        ).use { statement ->
            statement.setLong(1, bounds.startEpochMs)
            statement.setLong(2, bounds.endEpochMs)
            statement.executeQuery().use { result -> buildList { while (result.next()) add(result.focusSession()) } }
        }

    private fun readJournalOrders(connection: Connection, date: String): List<JournalOrder> =
        connection.prepareStatement(
            "SELECT minute_of_day, item_ids FROM journal_orders WHERE journal_date = ? ORDER BY minute_of_day",
        ).use { statement ->
            statement.setString(1, date)
            statement.executeQuery().use { result ->
                buildList {
                    while (result.next()) {
                        add(JournalOrder(result.getInt("minute_of_day"), decodeJournalItemIds(result.getString("item_ids"))))
                    }
                }
            }
        }

    private fun saveObservation(connection: Connection, date: String, change: JournalChange.SaveObservation, now: Long) {
        validateObservationId(change.id)
        validateJournalMinute(change.minuteOfDay)
        val text = change.text.trim()
        if (text.isEmpty() || text.length > JOURNAL_TEXT_LIMIT) {
            throw ValidationException("Observation text must be between 1 and $JOURNAL_TEXT_LIMIT characters")
        }
        val existing = connection.prepareStatement(
            "SELECT journal_date, minute_of_day FROM journal_observations WHERE id = ? FOR UPDATE",
        ).use { statement ->
            statement.setString(1, change.id)
            statement.executeQuery().use { result ->
                if (result.next()) result.getString("journal_date") to result.getInt("minute_of_day") else null
            }
        }
        if (existing != null && existing.first != date) throw ValidationException("Observation belongs to another date")
        if (existing != null && existing.second != change.minuteOfDay) {
            pruneJournalOrderItem(connection, date, existing.second, "observation:${change.id}")
        }
        connection.prepareStatement(
            """
            INSERT INTO journal_observations(
              id, journal_date, minute_of_day, observation_text, created_at_ms, updated_at_ms
            ) VALUES (?, ?, ?, ?, ?, ?)
            ON DUPLICATE KEY UPDATE
              minute_of_day=VALUES(minute_of_day), observation_text=VALUES(observation_text),
              updated_at_ms=VALUES(updated_at_ms)
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, change.id)
            statement.setString(2, date)
            statement.setInt(3, change.minuteOfDay)
            statement.setString(4, text)
            statement.setLong(5, now)
            statement.setLong(6, now)
            statement.executeUpdate()
        }
    }

    private fun deleteObservation(connection: Connection, date: String, id: String) {
        validateObservationId(id)
        val minute = connection.prepareStatement(
            "SELECT minute_of_day FROM journal_observations WHERE id = ? AND journal_date = ? FOR UPDATE",
        ).use { statement ->
            statement.setString(1, id)
            statement.setString(2, date)
            statement.executeQuery().use { result -> if (result.next()) result.getInt(1) else null }
        } ?: throw NotFoundException("Observation was not found")
        val deleted = connection.prepareStatement(
            "DELETE FROM journal_observations WHERE id = ? AND journal_date = ?",
        ).use { statement ->
            statement.setString(1, id)
            statement.setString(2, date)
            statement.executeUpdate()
        }
        check(deleted == 1) { "Locked observation disappeared before deletion" }
        pruneJournalOrderItem(connection, date, minute, "observation:$id")
    }

    private fun reorderJournalSlot(
        connection: Connection,
        date: String,
        bounds: JournalDayBounds,
        change: JournalChange.ReorderSlot,
        now: Long,
    ) {
        validateJournalMinute(change.minuteOfDay)
        if (change.itemIds.size > MAX_JOURNAL_ITEMS_PER_SLOT || change.itemIds.distinct().size != change.itemIds.size) {
            throw ValidationException("Journal order must contain distinct items")
        }
        val active = readJournalObservations(connection, date)
            .asSequence()
            .filter { it.minuteOfDay == change.minuteOfDay }
            .mapTo(mutableSetOf()) { "observation:${it.id}" }
        readJournalSessions(connection, bounds)
            .asSequence()
            .filter { it.startedAtEpochMs.toJournalMinute(bounds.zone) == change.minuteOfDay }
            .mapTo(active) { "session:${it.id}" }
        if (change.itemIds.any { it !in active }) throw ValidationException("Journal order contains an item outside this slot")
        if (change.itemIds.isEmpty()) {
            connection.prepareStatement("DELETE FROM journal_orders WHERE journal_date = ? AND minute_of_day = ?").use { statement ->
                statement.setString(1, date)
                statement.setInt(2, change.minuteOfDay)
                statement.executeUpdate()
            }
            return
        }
        connection.prepareStatement(
            """
            INSERT INTO journal_orders(journal_date, minute_of_day, item_ids, updated_at_ms)
            VALUES (?, ?, ?, ?)
            ON DUPLICATE KEY UPDATE item_ids=VALUES(item_ids), updated_at_ms=VALUES(updated_at_ms)
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, date)
            statement.setInt(2, change.minuteOfDay)
            statement.setString(3, encodeJournalItemIds(change.itemIds))
            statement.setLong(4, now)
            statement.executeUpdate()
        }
    }

    private fun pruneJournalOrderItem(connection: Connection, date: String, minute: Int, itemId: String) {
        connection.prepareStatement(
            "SELECT item_ids FROM journal_orders WHERE journal_date = ? AND minute_of_day = ? FOR UPDATE",
        ).use { statement ->
            statement.setString(1, date)
            statement.setInt(2, minute)
            statement.executeQuery().use { result ->
                if (!result.next()) return
                val remaining = decodeJournalItemIds(result.getString("item_ids")).filterNot { it == itemId }
                if (remaining.isEmpty()) {
                    connection.prepareStatement(
                        "DELETE FROM journal_orders WHERE journal_date = ? AND minute_of_day = ?",
                    ).use { delete ->
                        delete.setString(1, date)
                        delete.setInt(2, minute)
                        delete.executeUpdate()
                    }
                } else {
                    connection.prepareStatement(
                        "UPDATE journal_orders SET item_ids = ? WHERE journal_date = ? AND minute_of_day = ?",
                    ).use { update ->
                        update.setString(1, encodeJournalItemIds(remaining))
                        update.setString(2, date)
                        update.setInt(3, minute)
                        update.executeUpdate()
                    }
                }
            }
        }
    }

    private fun readDayPlan(connection: Connection, date: String): DayPlan {
        var revision = 0L
        var defaultCycle = PlanCycle.FIFTEEN_FIVE
        connection.createStatement().use { statement ->
            statement.executeQuery("SELECT revision, default_cycle FROM plan_state WHERE id = 1").use { result ->
                check(result.next()) { "plan_state is missing" }
                revision = result.getLong("revision")
                defaultCycle = PlanCycle.valueOf(result.getString("default_cycle"))
            }
        }
        val hours = connection.prepareStatement(
            """
            SELECT plan_hour, title, cycle, study_minutes
            FROM hour_plans WHERE plan_date = ? ORDER BY plan_hour
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, date)
            statement.executeQuery().use { result ->
                buildList {
                    while (result.next()) {
                        val cycle = PlanCycle.valueOf(result.getString("cycle"))
                        add(
                            HourPlan(
                                hour = result.getInt("plan_hour"),
                                title = result.getString("title"),
                                cycle = cycle,
                                studyMinutes = parseStudyMinutes(result.getString("study_minutes"), cycle),
                            ),
                        )
                    }
                }
            }
        }
        return DayPlan(date, revision, defaultCycle, hours)
    }

    private fun readPlanRevision(connection: Connection): Long = connection.createStatement().use { statement ->
        statement.executeQuery("SELECT revision FROM plan_state WHERE id = 1").use { result ->
            check(result.next()) { "plan_state is missing" }
            result.getLong(1)
        }
    }

    private fun readJournalRevision(connection: Connection): Long = connection.createStatement().use { statement ->
        statement.executeQuery("SELECT revision FROM journal_state WHERE id = 1").use { result ->
            check(result.next()) { "journal_state is missing" }
            result.getLong(1)
        }
    }

    private fun readHabitRevision(connection: Connection): Long = connection.createStatement().use { statement ->
        statement.executeQuery("SELECT revision FROM habit_state WHERE id = 1").use { result ->
            check(result.next()) { "habit_state is missing" }
            result.getLong(1)
        }
    }

    private fun readRecentMemos(connection: Connection): List<String> = connection.createStatement().use { statement ->
        statement.executeQuery(
            """
            SELECT memo FROM recent_memos
            ORDER BY last_used_revision DESC, last_used_at_ms DESC, memo_hash DESC
            LIMIT 5
            """.trimIndent(),
        ).use { result -> buildList { while (result.next()) add(result.getString("memo")) } }
    }

    private fun rememberMemo(connection: Connection, memo: String, revision: Long, now: Long) {
        connection.prepareStatement(
            """
            INSERT INTO recent_memos(memo_hash, memo, last_used_revision, last_used_at_ms)
            VALUES (?, ?, ?, ?)
            ON DUPLICATE KEY UPDATE
              memo=VALUES(memo), last_used_revision=VALUES(last_used_revision),
              last_used_at_ms=VALUES(last_used_at_ms)
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, memoHash(memo))
            statement.setString(2, memo)
            statement.setLong(3, revision)
            statement.setLong(4, now)
            statement.executeUpdate()
        }
        connection.createStatement().use { statement ->
            statement.executeUpdate(
                """
                DELETE FROM recent_memos
                WHERE memo_hash NOT IN (
                  SELECT memo_hash FROM (
                    SELECT memo_hash FROM recent_memos
                    ORDER BY last_used_revision DESC, last_used_at_ms DESC, memo_hash DESC
                    LIMIT 5
                  ) AS kept_memos
                )
                """.trimIndent(),
            )
        }
    }

    private fun sessionExists(connection: Connection, sessionId: String): Boolean = connection.prepareStatement(
        "SELECT 1 FROM focus_sessions WHERE id = ?",
    ).use { statement ->
        statement.setString(1, sessionId)
        statement.executeQuery().use { it.next() }
    }

    private fun readSubjects(connection: Connection): List<Subject> = connection.createStatement().use { statement ->
        statement.executeQuery(
            """
            SELECT id, name, color_hex, focus_seconds, short_break_seconds, long_break_seconds,
                   long_break_every, archived, pomodoro_enabled, auto_start_break, long_break_enabled
            FROM subjects ORDER BY archived, created_at_ms, id
            """.trimIndent(),
        ).use { result -> buildList { while (result.next()) add(result.subject()) } }
    }

    private fun readSubject(connection: Connection, id: String): Subject? = connection.prepareStatement(
        """
        SELECT id, name, color_hex, focus_seconds, short_break_seconds, long_break_seconds,
               long_break_every, archived, pomodoro_enabled, auto_start_break, long_break_enabled
        FROM subjects WHERE id = ?
        """.trimIndent(),
    ).use { statement ->
        statement.setString(1, id)
        statement.executeQuery().use { result -> if (result.next()) result.subject() else null }
    }

    private fun ResultSet.subject(): Subject = Subject(
        id = getString("id"),
        name = getString("name"),
        colorHex = getString("color_hex"),
        focusSeconds = getInt("focus_seconds"),
        shortBreakSeconds = getInt("short_break_seconds"),
        longBreakSeconds = getInt("long_break_seconds"),
        longBreakEvery = getInt("long_break_every"),
        archived = getBoolean("archived"),
        pomodoroEnabled = getBoolean("pomodoro_enabled"),
        autoStartBreak = getBoolean("auto_start_break"),
        longBreakEnabled = getBoolean("long_break_enabled"),
    )

    private fun readTimer(connection: Connection, forUpdate: Boolean = false): TimerState {
        val suffix = if (forUpdate) " FOR UPDATE" else ""
        return connection.createStatement().use { statement ->
            statement.executeQuery("SELECT * FROM timer_state WHERE id = 1$suffix").use { result ->
                check(result.next()) { "timer_state is missing" }
                TimerState(
                    id = result.getString("timer_id"),
                    subjectId = result.getString("subject_id"),
                    status = TimerStatus.valueOf(result.getString("status")),
                    phase = TimerPhase.valueOf(result.getString("phase")),
                    mode = TimerMode.valueOf(result.getString("mode")),
                    targetSeconds = result.getInt("target_seconds"),
                    accumulatedMillis = result.getLong("accumulated_millis"),
                    runningSinceEpochMs = result.nullableLong("running_since_ms"),
                    startedAtEpochMs = result.nullableLong("started_at_ms"),
                    completedFocusCount = result.getInt("completed_focus_count"),
                    controllingDeviceId = result.getString("controlling_device_id"),
                    controllingDeviceName = result.getString("controlling_device_name"),
                    focusCycle = result.getString("focus_cycle_date")?.let { date ->
                        val zone = result.getString("focus_cycle_zone")
                        val completed = result.getInt("focus_cycle_completed")
                        if (zone == null || result.wasNull()) null else FocusCycle(date, zone, completed)
                    },
                )
            }
        }
    }

    private fun writeTimer(connection: Connection, timer: TimerState) {
        val focusCycle = timer.focusCycle
        connection.prepareStatement(
            """
            UPDATE timer_state SET timer_id=?, subject_id=?, status=?, phase=?, mode=?, target_seconds=?,
              accumulated_millis=?, running_since_ms=?, started_at_ms=?, completed_focus_count=?,
              controlling_device_id=?, controlling_device_name=?, focus_cycle_date=?, focus_cycle_zone=?,
              focus_cycle_completed=? WHERE id=1
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, timer.id)
            statement.setString(2, timer.subjectId)
            statement.setString(3, timer.status.name)
            statement.setString(4, timer.phase.name)
            statement.setString(5, timer.mode.name)
            statement.setInt(6, timer.targetSeconds)
            statement.setLong(7, timer.accumulatedMillis)
            statement.setNullableLong(8, timer.runningSinceEpochMs)
            statement.setNullableLong(9, timer.startedAtEpochMs)
            statement.setInt(10, timer.completedFocusCount)
            statement.setString(11, timer.controllingDeviceId)
            statement.setString(12, timer.controllingDeviceName)
            statement.setString(13, focusCycle?.date)
            statement.setString(14, focusCycle?.zoneId)
            if (focusCycle == null) statement.setNull(15, java.sql.Types.INTEGER)
            else statement.setInt(15, focusCycle.completed)
            statement.executeUpdate()
        }
    }

    private fun readSessions(connection: Connection): List<FocusSession> = connection.createStatement().use { statement ->
        statement.executeQuery(
            """
            SELECT id, subject_id, started_at_ms, ended_at_ms, duration_seconds, mode, memo, device_name
            FROM focus_sessions ORDER BY started_at_ms DESC LIMIT 200
            """.trimIndent(),
        ).use { result ->
            buildList {
                while (result.next()) add(result.focusSession())
            }
        }
    }

    private fun ResultSet.focusSession(): FocusSession = FocusSession(
        id = getString("id"),
        subjectId = getString("subject_id"),
        startedAtEpochMs = getLong("started_at_ms"),
        endedAtEpochMs = getLong("ended_at_ms"),
        durationSeconds = getInt("duration_seconds"),
        mode = TimerMode.valueOf(getString("mode")),
        memo = getString("memo"),
        deviceName = getString("device_name"),
    )

    private fun insertSession(connection: Connection, session: FocusSession, now: Long) {
        connection.prepareStatement(
            """
            INSERT INTO focus_sessions(
              id, subject_id, started_at_ms, ended_at_ms, duration_seconds, mode, memo, device_name, created_at_ms
            ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, session.id)
            statement.setString(2, session.subjectId)
            statement.setLong(3, session.startedAtEpochMs)
            statement.setLong(4, session.endedAtEpochMs)
            statement.setInt(5, session.durationSeconds)
            statement.setString(6, session.mode.name)
            statement.setString(7, session.memo)
            statement.setString(8, session.deviceName.take(128))
            statement.setLong(9, now)
            statement.executeUpdate()
        }
    }

    private fun readDevices(connection: Connection, now: Long): List<DeviceInfo> = connection.prepareStatement(
        "SELECT id, name, last_seen_at_ms FROM devices WHERE last_seen_at_ms >= ? ORDER BY last_seen_at_ms DESC",
    ).use { statement ->
        statement.setLong(1, now - 30L * 24 * 60 * 60 * 1000)
        statement.executeQuery().use { result ->
            buildList {
                while (result.next()) add(
                    DeviceInfo(result.getString("id"), result.getString("name"), result.getLong("last_seen_at_ms")),
                )
            }
        }
    }

    private fun lockRevision(connection: Connection): Long = connection.createStatement().use { statement ->
        statement.executeQuery("SELECT revision FROM app_state WHERE id=1 FOR UPDATE").use { result ->
            check(result.next()) { "app_state is missing" }
            result.getLong(1)
        }
    }

    private fun lockPlanRevision(connection: Connection): Long = connection.createStatement().use { statement ->
        statement.executeQuery("SELECT revision FROM plan_state WHERE id=1 FOR UPDATE").use { result ->
            check(result.next()) { "plan_state is missing" }
            result.getLong(1)
        }
    }

    private fun lockJournalRevision(connection: Connection): Long = connection.createStatement().use { statement ->
        statement.executeQuery("SELECT revision FROM journal_state WHERE id=1 FOR UPDATE").use { result ->
            check(result.next()) { "journal_state is missing" }
            result.getLong(1)
        }
    }

    private fun lockHabitRevision(connection: Connection): Long = connection.createStatement().use { statement ->
        statement.executeQuery("SELECT revision FROM habit_state WHERE id=1 FOR UPDATE").use { result ->
            check(result.next()) { "habit_state is missing" }
            result.getLong(1)
        }
    }

    private fun setRevision(connection: Connection, revision: Long) {
        connection.prepareStatement("UPDATE app_state SET revision=? WHERE id=1").use { statement ->
            statement.setLong(1, revision)
            statement.executeUpdate()
        }
    }

    private fun setPlanRevision(connection: Connection, revision: Long) {
        connection.prepareStatement("UPDATE plan_state SET revision=? WHERE id=1").use { statement ->
            statement.setLong(1, revision)
            check(statement.executeUpdate() == 1) { "plan_state is missing" }
        }
    }

    private fun setJournalRevision(connection: Connection, revision: Long) {
        connection.prepareStatement("UPDATE journal_state SET revision=? WHERE id=1").use { statement ->
            statement.setLong(1, revision)
            check(statement.executeUpdate() == 1) { "journal_state is missing" }
        }
    }

    private fun setHabitRevision(connection: Connection, revision: Long) {
        connection.prepareStatement("UPDATE habit_state SET revision=? WHERE id=1").use { statement ->
            statement.setLong(1, revision)
            check(statement.executeUpdate() == 1) { "habit_state is missing" }
        }
    }

    private fun isProcessed(connection: Connection, commandId: String): Boolean = connection.prepareStatement(
        "SELECT 1 FROM processed_commands WHERE command_id=?",
    ).use { statement ->
        statement.setString(1, commandId)
        statement.executeQuery().use { it.next() }
    }

    private fun touchDevice(connection: Connection, id: String, name: String, now: Long) {
        connection.prepareStatement(
            """
            INSERT INTO devices(id, name, last_seen_at_ms) VALUES (?, ?, ?)
            ON DUPLICATE KEY UPDATE name=VALUES(name), last_seen_at_ms=VALUES(last_seen_at_ms)
            """.trimIndent(),
        ).use { statement ->
            statement.setString(1, id)
            statement.setString(2, name)
            statement.setLong(3, now)
            statement.executeUpdate()
        }
    }

    private fun validateContext(context: MutationContext) {
        if (context.commandId.isBlank() || context.commandId.length > 128) throw ValidationException("Invalid commandId")
        if (context.expectedRevision < 0) throw ValidationException("Invalid expectedRevision")
        validateDevice(context.deviceId, context.deviceName)
    }

    private fun validateDevice(id: String, name: String) {
        if (id.isBlank() || id.length > 128) throw ValidationException("Invalid device id")
        if (name.isBlank() || name.length > 128) throw ValidationException("Invalid device name")
    }

    private fun validateSubject(subject: Subject) {
        if (!subject.id.matches(Regex("[A-Za-z0-9_-]{1,64}"))) throw ValidationException("Invalid subject id")
        if (subject.name.isBlank() || subject.name.length > 80) throw ValidationException("Subject name must be 1 to 80 characters")
        if (!subject.colorHex.matches(Regex("[0-9A-Fa-f]{6}"))) throw ValidationException("colorHex must contain six hex digits")
        validateDuration(subject.focusSeconds, "focusSeconds")
        validateDuration(subject.shortBreakSeconds, "shortBreakSeconds")
        validateDuration(subject.longBreakSeconds, "longBreakSeconds")
        if (subject.longBreakEvery !in 1..100) throw ValidationException("longBreakEvery must be between 1 and 100")
    }

    private fun focusCycleZone(requested: String?, previous: String?): ZoneId {
        if (requested != null) {
            if (requested.isBlank() || requested.length > 64) {
                throw ValidationException("시간대를 다시 확인해 주세요.")
            }
            return try {
                ZoneId.of(requested)
            } catch (_: DateTimeException) {
                throw ValidationException("시간대를 다시 확인해 주세요.")
            }
        }
        return previous?.takeIf { it.length <= 64 }?.let { zone ->
            try {
                ZoneId.of(zone)
            } catch (_: DateTimeException) {
                null
            }
        } ?: ZoneId.systemDefault()
    }

    private fun parseZone(value: String): ZoneId {
        if (value.isBlank() || value.length > 64) throw ValidationException("Invalid time zone")
        return try {
            ZoneId.of(value)
        } catch (_: DateTimeException) {
            throw ValidationException("Invalid time zone")
        }
    }

    private fun validateHabitId(id: String) {
        if (!id.matches(Regex("[A-Za-z0-9_-]{1,64}"))) throw ValidationException("Invalid habit id")
    }

    private fun validatePlanDate(date: String) {
        if (!PLAN_DATE.matches(date)) throw ValidationException("Date must use yyyy-MM-dd")
        try {
            val parsed = LocalDate.parse(date, DateTimeFormatter.ISO_LOCAL_DATE)
            if (parsed.year !in 1..9999 || parsed.toString() != date) {
                throw ValidationException("Date must use yyyy-MM-dd")
            }
        } catch (_: DateTimeParseException) {
            throw ValidationException("Date must use yyyy-MM-dd")
        }
    }

    private fun journalDayBounds(date: String, zone: String): JournalDayBounds {
        validatePlanDate(date)
        try {
            val zoneId = ZoneId.of(zone)
            val start = LocalDate.parse(date, DateTimeFormatter.ISO_LOCAL_DATE).atStartOfDay(zoneId)
            return JournalDayBounds(
                zone = zoneId,
                startEpochMs = start.toInstant().toEpochMilli(),
                endEpochMs = start.plusDays(1).toInstant().toEpochMilli(),
            )
        } catch (_: DateTimeException) {
            throw ValidationException("Invalid time zone")
        }
    }

    private fun validateObservationId(id: String) {
        if (!id.matches(Regex("[A-Za-z0-9_-]{1,64}"))) throw ValidationException("Invalid observation id")
    }

    private fun validateJournalMinute(minuteOfDay: Int) {
        if (minuteOfDay !in 0..1430 || minuteOfDay % 10 != 0) {
            throw ValidationException("Journal minute must be a ten-minute slot")
        }
    }

    private fun Long.toJournalMinute(zone: ZoneId): Int {
        val time = java.time.Instant.ofEpochMilli(this).atZone(zone).toLocalTime()
        return time.hour * 60 + time.minute / 10 * 10
    }

    private fun encodeJournalItemIds(ids: List<String>): String = ids.joinToString("\n")

    private fun decodeJournalItemIds(value: String): List<String> = value.lineSequence().filter(String::isNotBlank).toList()

    private fun validateHourPlan(plan: HourPlan): HourPlan {
        if (plan.hour !in 0..23) throw ValidationException("Hour must be between 0 and 23")
        val title = plan.title.trim()
        if (title.isEmpty() || title.length > 40) throw ValidationException("Title must be between 1 and 40 characters")
        if (plan.studyMinutes.size != plan.cycle.repetitions ||
            plan.studyMinutes.any { it !in 1 until plan.cycle.cycleMinutes }
        ) {
            throw ValidationException("Study minutes must keep every study and rest phase non-empty")
        }
        return plan.copy(title = title)
    }

    private fun parseStudyMinutes(value: String, cycle: PlanCycle): List<Int> {
        val parsed = value.split(',').mapNotNull(String::toIntOrNull)
        val candidate = HourPlan(0, "stored", cycle, parsed)
        return try {
            validateHourPlan(candidate).studyMinutes
        } catch (_: ValidationException) {
            cycle.defaultStudyMinutes()
        }
    }

    private fun validateDuration(seconds: Int, name: String) {
        if (seconds !in 1..14_400) throw ValidationException("$name must be between 1 and 14400")
    }

    private fun ResultSet.nullableLong(column: String): Long? {
        val value = getLong(column)
        return if (wasNull()) null else value
    }

    private fun java.sql.PreparedStatement.setNullableLong(index: Int, value: Long?) {
        if (value == null) setNull(index, java.sql.Types.BIGINT) else setLong(index, value)
    }

    private companion object {
        val PLAN_DATE = Regex("\\d{4}-\\d{2}-\\d{2}")
        const val MAX_JOURNAL_ITEMS_PER_SLOT = 100
    }

    private data class JournalDayBounds(val zone: ZoneId, val startEpochMs: Long, val endEpochMs: Long)

}
