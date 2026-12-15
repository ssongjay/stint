package dev.stint.app.client

import dev.stint.shared.ApiError
import dev.stint.shared.AppBackground
import dev.stint.shared.ClientController
import dev.stint.shared.ClientState
import dev.stint.shared.ConnectionSettings
import dev.stint.shared.ConnectionStatus
import dev.stint.shared.DayPlan
import dev.stint.shared.HourPlan
import dev.stint.shared.HabitChange
import dev.stint.shared.HabitDashboard
import dev.stint.shared.HabitMutationRequest
import dev.stint.shared.HabitState
import dev.stint.shared.JournalChange
import dev.stint.shared.JournalDay
import dev.stint.shared.JournalMutationRequest
import dev.stint.shared.JournalState
import dev.stint.shared.LocalStore
import dev.stint.shared.MutationContext
import dev.stint.shared.PlanCycle
import dev.stint.shared.PlanningState
import dev.stint.shared.SaveMemoRequest
import dev.stint.shared.SaveHourPlanRequest
import dev.stint.shared.SavePlanDefaultRequest
import dev.stint.shared.SaveSubjectRequest
import dev.stint.shared.Snapshot
import dev.stint.shared.Subject
import dev.stint.shared.TimerAction
import dev.stint.shared.TimerClockStyle
import dev.stint.shared.TimerCommand
import dev.stint.shared.TimerMode
import dev.stint.shared.TimerStatus
import io.ktor.client.HttpClient
import io.ktor.client.call.body
import io.ktor.client.plugins.websocket.webSocket
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.HttpResponse
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.ContentType
import io.ktor.http.URLProtocol
import io.ktor.http.Url
import io.ktor.http.contentType
import io.ktor.http.content.TextContent
import io.ktor.http.encodeURLParameter
import io.ktor.http.isSuccess
import io.ktor.websocket.Frame
import io.ktor.websocket.readText
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.Json
import kotlin.concurrent.Volatile

/**
 * 서버의 Snapshot을 앱의 단일 상태 흐름으로 바꾸는 동기화 경계다.
 * 화면은 HTTP·WebSocket·로컬 저장소를 직접 다루지 않고 이 컨트롤러만 관찰한다.
 */
class StintController(
    private val client: HttpClient,
    private val localStore: LocalStore,
    private val clock: () -> Long,
    private val newId: () -> String,
    externalScope: CoroutineScope? = null,
    private val realtimeEnabled: Boolean = true,
    private val allowInsecureLoopback: Boolean = false,
) : ClientController {
    private val ownedJob = if (externalScope == null) SupervisorJob() else null
    private val scope = externalScope ?: CoroutineScope(ownedJob!! + Dispatchers.Default)
    private val json = Json { ignoreUnknownKeys = true }
    // 한 기기에서 보낸 명령 순서와 여러 통로로 도착한 Snapshot 적용 순서를 각각 직렬화한다.
    private val mutationMutex = Mutex()
    private val snapshotMutex = Mutex()
    private var syncJob: Job? = null
    private var planJob: Job? = null
    private var journalJob: Job? = null
    private var habitJob: Job? = null
    private var tickerJob: Job? = null
    // 연결 주소나 키가 바뀐 뒤 예전 연결의 늦은 응답이 새 계정 상태를 덮지 못하게 한다.
    @Volatile private var identityGeneration = 0L
    private var identityJob = SupervisorJob(scope.coroutineContext[Job])
    private var identityScope = CoroutineScope(scope.coroutineContext + identityJob)
    @Volatile private var closed = false
    @Volatile private var serverOffsetMs = 0L
    @Volatile private var lastSuccessAtMs = 0L
    @Volatile private var planRequestId: String? = null
    @Volatile private var planFollowUpRevision: Long? = null
    @Volatile private var journalRequestId: String? = null
    @Volatile private var journalRequestGlobalRevision: Long? = null
    @Volatile private var journalFollowUpRevision: Long? = null
    @Volatile private var journalZoneId: String? = null
    @Volatile private var pendingJournalAck: JournalChange? = null
    @Volatile private var habitsOpen = false
    @Volatile private var habitRequestId: String? = null
    @Volatile private var habitFollowUpRevision: Long? = null
    @Volatile private var pendingHabitAck: HabitChange? = null
    @Volatile private var pendingHabitAckRevision: Long? = null

    private val initialSettings = localStore.loadSettings().ensureDevice(newId)
    private val initialValidation = if (initialSettings.isComplete()) {
        validateConnection(initialSettings.baseUrl, initialSettings.token, allowInsecureLoopback)
    } else null
    private val initialConnectionAllowed = initialSettings.isComplete() && initialValidation == null
    private val initialSnapshot = initialSettings.takeIf { initialConnectionAllowed }?.let { localStore.loadSnapshot() }
    private val initialClockStyle = runCatching { localStore.loadClockStyle() }.getOrDefault(TimerClockStyle.ORBIT)
    private val initialBackground = runCatching { localStore.loadBackground() }.getOrDefault(AppBackground.CREAM)
    private val _state = MutableStateFlow(
        ClientState(
            settings = initialSettings,
            snapshot = initialSnapshot,
            serverNowEpochMs = initialSnapshot?.serverNowEpochMs ?: clock(),
            connection = if (initialConnectionAllowed) ConnectionStatus.CONNECTING else ConnectionStatus.SETUP,
            message = initialValidation,
            clockStyle = initialClockStyle,
            background = initialBackground,
        ),
    )
    override val state: StateFlow<ClientState> = _state.asStateFlow()

    init {
        localStore.saveSettings(initialSettings)
        // 서버에는 매 프레임 묻지 않는다. 마지막 서버 시각과 로컬 시계를 조합해 표시만 갱신한다.
        tickerJob = scope.launch {
            while (isActive) {
                _state.update { it.copy(serverNowEpochMs = clock() + serverOffsetMs) }
                delay(250)
            }
        }
        if (initialConnectionAllowed) restartSync()
    }

    override fun configure(baseUrl: String, token: String) {
        if (closed) return
        val normalized = normalizeUrl(baseUrl)
        val validationMessage = validateConnection(normalized, token, allowInsecureLoopback)
        if (validationMessage != null) {
            _state.update { it.copy(message = validationMessage) }
            return
        }
        scope.launch {
            snapshotMutex.withLock {
                if (closed) return@withLock
                val previous = _state.value.settings
                val next = previous.copy(baseUrl = normalized, token = token.trim()).ensureDevice(newId)
                val identityChanged = previous.baseUrl != next.baseUrl || previous.token != next.token
                try {
                    localStore.saveSettings(next)
                } catch (_: Throwable) {
                    _state.update { it.copy(message = "연결 키를 이 기기에 안전하게 저장하지 못했어요.") }
                    return@withLock
                }
                // 이전 identityScope 전체를 취소해야 진행 중 HTTP와 WebSocket도 함께 폐기된다.
                identityGeneration += 1
                identityJob.cancel()
                identityJob = SupervisorJob(scope.coroutineContext[Job])
                identityScope = CoroutineScope(scope.coroutineContext + identityJob)
                lastSuccessAtMs = 0L
                planJob = null
                planRequestId = null
                planFollowUpRevision = null
                journalJob = null
                journalRequestId = null
                journalRequestGlobalRevision = null
                journalRequestGlobalRevision = null
                journalFollowUpRevision = null
                journalZoneId = null
                pendingJournalAck = null
                habitJob = null
                habitRequestId = null
                habitFollowUpRevision = null
                pendingHabitAck = null
                pendingHabitAckRevision = null
                val cached = if (identityChanged) localStore.loadSnapshot() else _state.value.snapshot
                _state.update {
                    it.copy(
                        settings = next,
                        snapshot = cached,
                        serverNowEpochMs = cached?.serverNowEpochMs ?: clock(),
                        connection = ConnectionStatus.CONNECTING,
                        message = null,
                        planning = it.planning.copy(day = null, loading = false, saving = false, error = null),
                        journal = JournalState(),
                        habits = HabitState(),
                    )
                }
                restartSync()
            }
        }
    }

    override fun start(subjectId: String, mode: TimerMode, focusSeconds: Int?) =
        timerMutation(TimerAction.START, subjectId, mode, focusSeconds)

    override fun pause() = timerMutation(TimerAction.PAUSE)
    override fun resume() = timerMutation(TimerAction.RESUME)
    override fun finish() = timerMutation(TimerAction.FINISH)
    override fun skipBreak() = timerMutation(TimerAction.SKIP_BREAK)
    override fun resetFocusCycle(subjectId: String) {
        val snapshot = _state.value.snapshot ?: return
        timerMutation(
            TimerAction.RESET_CYCLE,
            subjectId = subjectId,
            guard = TimerMutationGuard(snapshot.revision, snapshot.timer.id, snapshot.timer.phase),
        )
    }
    override fun setTimerDuration(targetSeconds: Int, expectedRevision: Long?) {
        val snapshot = _state.value.snapshot
        if (snapshot == null) {
            _state.update { it.copy(message = "최신 타이머를 불러온 뒤 다시 시도해 주세요.") }
            return
        }
        if (expectedRevision != null && snapshot.revision != expectedRevision) {
            _state.update { it.copy(message = "다른 기기에서 상태가 변경됐어요. 시간을 다시 확인해 주세요.") }
            return
        }
        timerMutation(
            TimerAction.SET_DURATION,
            targetSeconds = targetSeconds,
            guard = TimerMutationGuard(
                revision = expectedRevision ?: snapshot.revision,
                timerId = snapshot.timer.id,
                phase = snapshot.timer.phase,
            ),
        )
    }

    override fun setSubjectFocusDuration(subjectId: String, targetSeconds: Int, expectedRevision: Long) {
        val invoked = _state.value
        if (invoked.connection != ConnectionStatus.CONNECTED) {
            _state.update { it.copy(message = "연결이 복구된 뒤 다시 시도해 주세요.") }
            return
        }
        val snapshot = invoked.snapshot
        if (snapshot == null) {
            _state.update { it.copy(message = "최신 타이머를 불러온 뒤 다시 시도해 주세요.") }
            return
        }
        if (snapshot.revision != expectedRevision) {
            _state.update { it.copy(message = "다른 기기에서 상태가 변경됐어요. 시간을 다시 확인해 주세요.") }
            return
        }
        if (snapshot.timer.status != TimerStatus.IDLE) {
            _state.update { it.copy(message = "진행 중인 타이머를 마친 뒤 기본 시간을 바꿀 수 있어요.") }
            return
        }
        val subject = snapshot.subjects.firstOrNull { it.id == subjectId && !it.archived }
        if (subject == null) {
            _state.update { it.copy(message = "선택한 주제를 찾지 못했어요. 다시 확인해 주세요.") }
            return
        }
        if (targetSeconds !in 1..14_400) {
            _state.update { it.copy(message = "집중 시간은 1초부터 4시간까지 설정할 수 있어요.") }
            return
        }
        val guard = TimerMutationGuard(
            revision = snapshot.revision,
            timerId = snapshot.timer.id,
            phase = snapshot.timer.phase,
        )
        launchMutation(guard) { settings, context ->
            mutate(
                settings,
                "/v1/subjects",
                SaveSubjectRequest(
                    context,
                    subject.copy(focusSeconds = targetSeconds),
                    includesFlowSettings = true,
                    includesLongBreakSetting = true,
                ),
                HttpMethod.POST,
            )
        }
    }

    override fun saveSubject(subject: Subject) {
        val snapshot = _state.value.snapshot ?: return
        val guard = TimerMutationGuard(snapshot.revision, snapshot.timer.id, snapshot.timer.phase)
        launchMutation(guard) { settings, context ->
            mutate(
                settings,
                "/v1/subjects",
                SaveSubjectRequest(context, subject, includesFlowSettings = true, includesLongBreakSetting = true),
                HttpMethod.POST,
            )
        }
    }

    override fun saveMemo(sessionId: String, memo: String) = launchMutation { settings, context ->
        mutate(settings, "/v1/sessions/$sessionId/memo", SaveMemoRequest(context, memo), HttpMethod.PUT)
    }

    override fun selectPlanDate(date: String?) {
        if (closed) return
        if (date == null) {
            planJob?.cancel()
            planJob = null
            planRequestId = null
            _state.update { it.copy(planning = PlanningState()) }
            return
        }
        if (!date.isCanonicalPlanDate()) {
            _state.update { it.copy(planning = PlanningState(date = date, error = "올바른 날짜를 선택해 주세요.")) }
            return
        }
        val current = _state.value.planning
        if (current.date != date) planFollowUpRevision = null
        if (current.date == date && current.loading) return
        if (current.date == date && current.day != null && current.error == null) return
        requestPlan(date, identityGeneration)
    }

    override fun saveHourPlan(date: String, hour: Int, plan: HourPlan?, expectedPlanRevision: Long) {
        if (!date.isCanonicalPlanDate() || hour !in 0..23 || plan?.hour?.let { it != hour } == true) {
            setPlanningError("계획 시간을 다시 확인해 주세요.")
            return
        }
        launchPlanMutation(date, expectedPlanRevision) { settings, context ->
            val request = SaveHourPlanRequest(context, expectedPlanRevision, plan)
            mutate(
                settings,
                "/v1/plans/$date/hours/$hour",
                // Both platform clients omit null fields by default. Deletion requires an explicit null plan.
                TextContent(json.encodeToString(SaveHourPlanRequest.serializer(), request), ContentType.Application.Json),
                HttpMethod.PUT,
            )
        }
    }

    override fun savePlanDefault(cycle: PlanCycle, expectedPlanRevision: Long) {
        val date = _state.value.planning.date
        if (date == null) {
            setPlanningError("먼저 계획 날짜를 선택해 주세요.")
            return
        }
        launchPlanMutation(date, expectedPlanRevision) { settings, context ->
            mutate(
                settings,
                "/v1/plans/default",
                SavePlanDefaultRequest(context, expectedPlanRevision, cycle),
                HttpMethod.PUT,
            )
        }
    }

    override fun selectJournalDate(date: String?, zoneId: String) {
        if (closed) return
        if (date == null) {
            journalJob?.cancel()
            journalJob = null
            journalRequestId = null
            journalRequestGlobalRevision = null
            journalZoneId = null
            journalFollowUpRevision = null
            pendingJournalAck = null
            _state.update { it.copy(journal = JournalState()) }
            return
        }
        if (!date.isCanonicalPlanDate() || zoneId.isBlank()) {
            _state.update {
                it.copy(journal = JournalState(date = date, error = "기록 날짜와 시간대를 다시 확인해 주세요."))
            }
            return
        }
        val current = _state.value.journal
        val zoneChanged = journalZoneId != zoneId
        if (current.date != date || zoneChanged) journalFollowUpRevision = null
        if (current.date != date || zoneChanged) pendingJournalAck = null
        journalZoneId = zoneId
        if (!zoneChanged && current.date == date && current.loading) return
        if (!zoneChanged && current.date == date && current.day != null && current.error == null) return
        requestJournal(date, zoneId, identityGeneration)
    }

    override fun saveJournalChange(
        date: String,
        zoneId: String,
        change: JournalChange,
        expectedJournalRevision: Long,
    ) {
        if (!date.isCanonicalPlanDate() || zoneId.isBlank()) {
            setJournalError("기록 날짜와 시간대를 다시 확인해 주세요.")
            return
        }
        launchJournalMutation(date, zoneId, change, expectedJournalRevision)
    }

    override fun setHabitsOpen(open: Boolean) {
        if (closed || habitsOpen == open) return
        habitsOpen = open
        if (!open) {
            habitJob?.cancel()
            habitJob = null
            habitRequestId = null
            _state.update { it.copy(habits = it.habits.copy(loading = false)) }
            return
        }
        requestHabits(identityGeneration)
    }

    override fun refreshHabits() {
        if (!closed && habitsOpen) requestHabits(identityGeneration, force = true)
    }

    override fun saveHabitChange(change: HabitChange, expectedHabitRevision: Long) {
        launchHabitMutation(change, expectedHabitRevision)
    }

    override fun refresh() {
        if (closed || !_state.value.settings.isComplete()) return
        val settings = _state.value.settings
        val generation = identityGeneration
        identityScope.launch { fetchSnapshot(settings, generation, showConnecting = true) }
        _state.value.planning.takeIf { !it.saving }?.date?.let { requestPlan(it, generation, force = true) }
        val journal = _state.value.journal
        val zoneId = journalZoneId
        if (!journal.saving && zoneId != null) {
            journal.date?.let { requestJournal(it, zoneId, generation, force = true) }
        }
        if (habitsOpen && !_state.value.habits.saving) requestHabits(generation, force = true)
    }

    override fun dismissMessage() {
        _state.update { it.copy(message = null) }
    }

    override fun setClockStyle(style: TimerClockStyle) {
        if (closed || style == _state.value.clockStyle) return
        try {
            localStore.saveClockStyle(style)
            _state.update { it.copy(clockStyle = style, message = null) }
        } catch (_: Throwable) {
            _state.update { it.copy(message = "시계 모양을 이 기기에 저장하지 못했어요.") }
        }
    }

    override fun setBackground(background: AppBackground) {
        if (closed || background == _state.value.background) return
        try {
            localStore.saveBackground(background)
            _state.update { it.copy(background = background, message = null) }
        } catch (_: Throwable) {
            _state.update { it.copy(message = "배경색을 이 기기에 저장하지 못했어요.") }
        }
    }

    override fun close() {
        if (closed) return
        closed = true
        syncJob?.cancel()
        planJob?.cancel()
        journalJob?.cancel()
        habitJob?.cancel()
        identityJob.cancel()
        tickerJob?.cancel()
        ownedJob?.cancel()
        client.close()
    }

    private fun timerMutation(
        action: TimerAction,
        subjectId: String? = null,
        mode: TimerMode = TimerMode.COUNTDOWN,
        focusSeconds: Int? = null,
        targetSeconds: Int? = null,
        guard: TimerMutationGuard? = null,
    ) = launchMutation(guard) { settings, context ->
        mutate(
            settings,
            "/v1/timer/commands",
            TimerCommand(
                context, action, subjectId, mode, focusSeconds, targetSeconds,
                focusCycleZoneId = if (action == TimerAction.START) TimeZone.currentSystemDefault().id else null,
            ),
            HttpMethod.POST,
        )
    }

    /** 연결된 최신 Snapshot을 기준으로 명령 문맥을 만들고, 서버가 돌려준 상태만 확정한다. */
    private fun launchMutation(
        guard: TimerMutationGuard? = null,
        block: suspend (ConnectionSettings, MutationContext) -> Snapshot,
    ) {
        if (closed) return
        val invoked = _state.value
        if (invoked.connection != ConnectionStatus.CONNECTED) {
            _state.update { it.copy(message = "연결이 복구된 뒤 다시 시도해 주세요.") }
            return
        }
        val settings = invoked.settings
        val generation = identityGeneration
        identityScope.launch {
            mutationMutex.withLock {
                if (generation != identityGeneration) return@withLock
                val current = _state.value
                val snapshot = current.snapshot ?: return@withLock
                if (guard != null && !guard.matches(snapshot)) {
                    _state.update {
                        it.copy(
                            connection = ConnectionStatus.CONNECTED,
                            message = "다른 기기에서 상태가 바뀌어 변경을 보내지 않았어요. 다시 확인해 주세요.",
                        )
                    }
                    return@withLock
                }
                // commandId는 재전송의 중복 실행을, revision은 다른 기기의 선행 변경을 막는다.
                val context = MutationContext(
                    commandId = newId(),
                    expectedRevision = guard?.revision ?: snapshot.revision,
                    deviceId = settings.deviceId,
                    deviceName = settings.deviceName,
                )
                _state.update { it.copy(working = true, message = null) }
                try {
                    applySnapshot(block(settings, context), generation)
                } catch (conflict: RevisionConflict) {
                    conflict.snapshot?.let { applySnapshot(it, generation) }
                    if (generation == identityGeneration) {
                        _state.update {
                            it.copy(
                                connection = ConnectionStatus.CONNECTED,
                                message = "다른 기기에서 상태가 변경됐어요. 최신 상태를 불러왔습니다.",
                            )
                        }
                    }
                } catch (failure: ClientRejected) {
                    if (generation == identityGeneration) {
                        _state.update {
                            it.copy(
                                connection = ConnectionStatus.CONNECTED,
                                message = failure.message ?: "변경 내용을 저장하지 못했어요.",
                            )
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Throwable) {
                    markOffline(generation, "변경 내용을 전송하지 못했어요. 서버 상태를 확인해 주세요.")
                } finally {
                    if (generation == identityGeneration) _state.update { it.copy(working = false) }
                }
            }
        }
    }

    private fun launchPlanMutation(
        date: String,
        expectedPlanRevision: Long,
        block: suspend (ConnectionSettings, MutationContext) -> Snapshot,
    ) {
        if (closed) return
        val invoked = _state.value
        val planning = invoked.planning
        if (invoked.connection != ConnectionStatus.CONNECTED) {
            setPlanningError("연결이 복구된 뒤 다시 시도해 주세요.")
            return
        }
        if (planning.date != date) {
            setPlanningError("선택한 날짜가 바뀌어 저장하지 않았어요.")
            return
        }
        if (planning.day?.revision != expectedPlanRevision || planning.saving) {
            setPlanningError("다른 기기에서 계획이 변경됐어요. 최신 계획을 다시 불러와 주세요.")
            requestPlan(date, identityGeneration, force = true)
            return
        }
        val settings = invoked.settings
        val generation = identityGeneration
        identityScope.launch {
            mutationMutex.withLock {
                if (generation != identityGeneration) return@withLock
                val current = _state.value
                val snapshot = current.snapshot ?: return@withLock
                val currentPlan = current.planning
                if (currentPlan.date != date) return@withLock
                if (currentPlan.day?.revision != expectedPlanRevision) {
                    setPlanningError("다른 기기에서 계획이 변경됐어요. 최신 계획을 다시 불러왔어요.")
                    requestPlan(date, generation, force = true)
                    return@withLock
                }
                planJob?.cancel()
                planJob = null
                planRequestId = null
                val context = MutationContext(
                    commandId = newId(),
                    expectedRevision = snapshot.revision,
                    deviceId = settings.deviceId,
                    deviceName = settings.deviceName,
                )
                _state.update {
                    it.copy(
                        working = true,
                        message = null,
                        planning = it.planning.copy(saving = true, loading = false, error = null),
                    )
                }
                try {
                    applySnapshot(block(settings, context), generation)
                    if (_state.value.planning.date == date) {
                        fetchPlan(date, settings, generation, newPlanRequest(date), saving = true)
                    }
                } catch (conflict: RevisionConflict) {
                    conflict.snapshot?.let { applySnapshot(it, generation) }
                    if (generation == identityGeneration && _state.value.planning.date == date) {
                        _state.update {
                            it.copy(
                                message = "다른 기기에서 계획이 변경됐어요. 최신 계획을 불러왔습니다.",
                                planning = it.planning.copy(saving = false),
                            )
                        }
                        requestPlan(date, generation, force = true)
                    }
                } catch (failure: ClientRejected) {
                    if (generation == identityGeneration && _state.value.planning.date == date) {
                        _state.update { it.copy(planning = it.planning.copy(saving = false, error = failure.message)) }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    if (generation == identityGeneration && _state.value.planning.date == date) {
                        _state.update { it.copy(planning = it.planning.copy(saving = false, error = "계획을 저장하지 못했어요. 연결을 확인해 주세요.")) }
                    }
                    markOffline(generation)
                } finally {
                    if (generation == identityGeneration) {
                        _state.update {
                            val selected = it.planning.date == date
                            it.copy(
                                working = false,
                                planning = if (selected) it.planning.copy(saving = false) else it.planning,
                            )
                        }
                    }
                }
            }
        }
    }

    private fun launchJournalMutation(
        date: String,
        zoneId: String,
        change: JournalChange,
        expectedJournalRevision: Long,
    ) {
        if (closed) return
        val invoked = _state.value
        val journal = invoked.journal
        if (invoked.connection != ConnectionStatus.CONNECTED) {
            setJournalError("연결이 복구된 뒤 다시 시도해 주세요.")
            return
        }
        if (journal.date != date || journalZoneId != zoneId) {
            setJournalError("선택한 날짜가 바뀌어 저장하지 않았어요.")
            return
        }
        if (journal.day?.revision != expectedJournalRevision || journal.saving) {
            setJournalError("다른 기기에서 기록이 변경됐어요. 최신 기록을 다시 불러와 주세요.")
            requestJournal(date, zoneId, identityGeneration, force = true)
            return
        }
        val settings = invoked.settings
        val generation = identityGeneration
        identityScope.launch {
            mutationMutex.withLock {
                if (generation != identityGeneration) return@withLock
                val current = _state.value
                val snapshot = current.snapshot ?: return@withLock
                val currentJournal = current.journal
                if (currentJournal.date != date || journalZoneId != zoneId) return@withLock
                if (currentJournal.day?.revision != expectedJournalRevision) {
                    setJournalError("다른 기기에서 기록이 변경됐어요. 최신 기록을 다시 불러왔어요.")
                    requestJournal(date, zoneId, generation, force = true)
                    return@withLock
                }
                journalJob?.cancel()
                journalJob = null
                journalRequestId = null
                val context = MutationContext(
                    commandId = newId(),
                    expectedRevision = snapshot.revision,
                    deviceId = settings.deviceId,
                    deviceName = settings.deviceName,
                )
                _state.update {
                    it.copy(
                        working = true,
                        message = null,
                        journal = it.journal.copy(
                            saving = true,
                            loading = false,
                            error = null,
                            lastSavedChange = null,
                        ),
                    )
                }
                pendingJournalAck = change
                try {
                    val request = JournalMutationRequest(context, expectedJournalRevision, change)
                    applySnapshot(
                        mutate(
                            settings,
                            journalPath(date, zoneId),
                            request,
                            HttpMethod.PUT,
                        ),
                        generation,
                    )
                    if (_state.value.journal.date == date && journalZoneId == zoneId) {
                        fetchJournal(
                            date,
                            zoneId,
                            settings,
                            generation,
                            newJournalRequest(date, zoneId),
                            saving = true,
                        )
                    }
                } catch (conflict: RevisionConflict) {
                    conflict.snapshot?.let { applySnapshot(it, generation) }
                    if (generation == identityGeneration &&
                        _state.value.journal.date == date && journalZoneId == zoneId
                    ) {
                        _state.update {
                            it.copy(
                                message = "다른 기기에서 기록이 변경됐어요. 최신 기록을 불러왔습니다.",
                                journal = it.journal.copy(saving = false, lastSavedChange = null),
                            )
                        }
                        requestJournal(date, zoneId, generation, force = true)
                    }
                } catch (failure: ClientRejected) {
                    pendingJournalAck = null
                    if (generation == identityGeneration &&
                        _state.value.journal.date == date && journalZoneId == zoneId
                    ) {
                        _state.update {
                            it.copy(
                                journal = it.journal.copy(
                                    saving = false,
                                    error = failure.message,
                                    lastSavedChange = null,
                                ),
                            )
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    pendingJournalAck = null
                    if (generation == identityGeneration &&
                        _state.value.journal.date == date && journalZoneId == zoneId
                    ) {
                        _state.update {
                            it.copy(
                                journal = it.journal.copy(
                                    saving = false,
                                    error = "기록을 저장하지 못했어요. 연결을 확인해 주세요.",
                                    lastSavedChange = null,
                                ),
                            )
                        }
                    }
                    markOffline(generation)
                } finally {
                    if (generation == identityGeneration) {
                        _state.update {
                            val selected = it.journal.date == date && journalZoneId == zoneId
                            it.copy(
                                working = false,
                                journal = if (selected) it.journal.copy(saving = false) else it.journal,
                            )
                        }
                    }
                }
            }
        }
    }

    private fun launchHabitMutation(change: HabitChange, expectedHabitRevision: Long) {
        if (closed) return
        val invoked = _state.value
        if (invoked.connection != ConnectionStatus.CONNECTED) {
            setHabitError("연결이 복구된 뒤 다시 시도해 주세요.")
            return
        }
        if (invoked.habits.saving) return
        val dashboardRevision = invoked.habits.dashboard?.revision
        val marker = invoked.snapshot?.habitRevision
        if (invoked.snapshot == null || dashboardRevision != expectedHabitRevision ||
            marker?.let { it > expectedHabitRevision } == true
        ) {
            setHabitError("다른 기기에서 습관이 변경됐어요. 최신 내용을 다시 불러와 주세요.")
            requestHabits(identityGeneration, force = true)
            return
        }
        val settings = invoked.settings
        val generation = identityGeneration
        identityScope.launch {
            mutationMutex.withLock {
                if (generation != identityGeneration) return@withLock
                val current = _state.value
                val snapshot = current.snapshot
                if (current.connection != ConnectionStatus.CONNECTED || snapshot == null) {
                    setHabitError("연결이 복구된 뒤 다시 시도해 주세요.")
                    return@withLock
                }
                if (current.habits.dashboard?.revision != expectedHabitRevision) {
                    setHabitError("다른 기기에서 습관이 변경됐어요. 최신 내용을 다시 불러왔어요.")
                    requestHabits(generation, force = true)
                    return@withLock
                }
                if (snapshot.habitRevision?.let { it > expectedHabitRevision } == true) {
                    setHabitError("다른 기기에서 습관이 변경됐어요. 최신 내용을 다시 불러왔어요.")
                    requestHabits(generation, force = true)
                    return@withLock
                }
                habitJob?.cancel()
                habitJob = null
                habitRequestId = null
                val context = MutationContext(
                    commandId = newId(),
                    expectedRevision = snapshot.revision,
                    deviceId = settings.deviceId,
                    deviceName = settings.deviceName,
                )
                _state.update {
                    it.copy(
                        working = true,
                        message = null,
                        habits = it.habits.copy(
                            saving = true,
                            loading = false,
                            error = null,
                            lastSavedChange = null,
                        ),
                    )
                }
                pendingHabitAck = change
                pendingHabitAckRevision = null
                try {
                    val updated = mutate(
                        settings,
                        "/v1/habits",
                        HabitMutationRequest(context, expectedHabitRevision, change),
                        HttpMethod.PUT,
                    )
                    applySnapshot(updated, generation)
                    pendingHabitAckRevision = updated.habitRevision
                    if (habitsOpen) {
                        fetchHabits(settings, generation, newHabitRequest(), saving = true)
                    } else {
                        pendingHabitAck = null
                        pendingHabitAckRevision = null
                    }
                } catch (conflict: RevisionConflict) {
                    pendingHabitAck = null
                    pendingHabitAckRevision = null
                    conflict.snapshot?.let { applySnapshot(it, generation) }
                    if (generation == identityGeneration) {
                        _state.update {
                            it.copy(
                                message = "다른 기기에서 습관이 변경됐어요. 최신 내용을 불러왔습니다.",
                                habits = it.habits.copy(saving = false, lastSavedChange = null),
                            )
                        }
                        if (habitsOpen) requestHabits(generation, force = true)
                    }
                } catch (failure: ClientRejected) {
                    pendingHabitAck = null
                    pendingHabitAckRevision = null
                    if (generation == identityGeneration) {
                        _state.update {
                            it.copy(
                                habits = it.habits.copy(
                                    saving = false,
                                    error = failure.message,
                                    lastSavedChange = null,
                                ),
                            )
                        }
                    }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Throwable) {
                    pendingHabitAck = null
                    pendingHabitAckRevision = null
                    if (generation == identityGeneration) {
                        _state.update {
                            it.copy(
                                habits = it.habits.copy(
                                    saving = false,
                                    error = "습관을 저장하지 못했어요. 연결을 확인해 주세요.",
                                    lastSavedChange = null,
                                ),
                            )
                        }
                    }
                    markOffline(generation)
                } finally {
                    if (generation == identityGeneration) {
                        _state.update { it.copy(working = false, habits = it.habits.copy(saving = false)) }
                    }
                }
            }
        }
    }

    /** 타임아웃일 때만 같은 payload를 한 번 재전송한다. 서버의 commandId 멱등성이 전제다. */
    private suspend inline fun <reified T> mutate(
        settings: ConnectionSettings,
        path: String,
        payload: T,
        method: HttpMethod,
    ): Snapshot {
        var lastFailure: Throwable? = null
        repeat(2) { attempt ->
            try {
                val response = when (method) {
                    HttpMethod.POST -> client.post(url(settings, path)) {
                        authenticatedHeaders(settings)
                        contentType(ContentType.Application.Json)
                        setBody(payload)
                    }
                    HttpMethod.PUT -> client.put(url(settings, path)) {
                        authenticatedHeaders(settings)
                        contentType(ContentType.Application.Json)
                        setBody(payload)
                    }
                }
                return decodeMutationResponse(response)
            } catch (failure: Throwable) {
                if (failure is CancellationException) throw failure
                lastFailure = failure
                if (attempt == 0 && failure.isTimeout()) return@repeat
                throw failure
            }
        }
        throw lastFailure ?: IllegalStateException("Mutation failed")
    }

    private suspend fun decodeMutationResponse(response: HttpResponse): Snapshot {
        if (response.status == HttpStatusCode.Conflict) {
            val error = response.body<ApiError>()
            throw RevisionConflict(error.snapshot)
        }
        if (response.status == HttpStatusCode.BadRequest) {
            val message = response.errorMessageOr("변경 내용을 확인해 주세요.")
            throw ClientRejected(message)
        }
        if (!response.status.isSuccess()) {
            val message = response.errorMessageOr("서버 요청이 실패했어요.")
            throw RemoteFailure(message)
        }
        return response.body()
    }

    private suspend fun HttpResponse.errorMessageOr(fallback: String): String = try {
        body<ApiError>().message
    } catch (cancelled: CancellationException) {
        // 요청 취소는 사용자에게 보여 줄 서버 오류가 아니라 코루틴의 종료 신호다.
        throw cancelled
    } catch (_: Exception) {
        fallback
    }

    /**
     * 현재 구현은 WebSocket 실시간 전달과 10초 HTTP 조회를 함께 사용한다.
     * 조회는 누락 복구용 안전망이지만 정상 연결 중에도 전체 Snapshot을 읽는 비용이 있다.
     */
    private fun restartSync() {
        syncJob?.cancel()
        if (!_state.value.settings.isComplete() || closed) return
        val settings = _state.value.settings
        val generation = identityGeneration
        syncJob = identityScope.launch {
            if (!realtimeEnabled) {
                fetchSnapshot(settings, generation, showConnecting = true)
                return@launch
            }
            // HTTP 경로: 최초 상태 확보와 WebSocket 누락 복구. 아직 연결 상태에 따라 멈추지는 않는다.
            launch {
                fetchSnapshot(settings, generation, showConnecting = true)
                while (isActive) {
                    delay(10_000)
                    fetchSnapshot(settings, generation, showConnecting = false)
                }
            }
            // WebSocket 경로: 변경이 생길 때 서버가 새 Snapshot을 즉시 밀어준다.
            launch {
                var retryDelayMs = 1_000L
                while (isActive) {
                    try {
                        client.webSocket(
                            urlString = websocketUrl(settings.baseUrl, "/v1/events"),
                            request = { authenticatedHeaders(settings) },
                        ) {
                            if (generation != identityGeneration) return@webSocket
                            lastSuccessAtMs = clock()
                            _state.update { it.copy(connection = ConnectionStatus.CONNECTED) }
                            retryDelayMs = 1_000L
                            for (frame in incoming) {
                                if (frame is Frame.Text) {
                                    applySnapshot(json.decodeFromString<Snapshot>(frame.readText()), generation)
                                }
                            }
                        }
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Throwable) {
                        if (clock() - lastSuccessAtMs > 12_000) markOffline(generation)
                    }
                    delay(retryDelayMs)
                    retryDelayMs = (retryDelayMs * 2).coerceAtMost(10_000)
                }
            }
        }
    }

    private suspend fun fetchSnapshot(
        settings: ConnectionSettings,
        generation: Long,
        showConnecting: Boolean,
    ) {
        if (generation != identityGeneration) return
        if (showConnecting && _state.value.connection != ConnectionStatus.CONNECTED) {
            _state.update { it.copy(connection = ConnectionStatus.CONNECTING) }
        }
        try {
            val response = client.get(url(settings, "/v1/snapshot")) { authenticatedHeaders(settings) }
            if (!response.status.isSuccess()) throw RemoteFailure("서버 인증 또는 연결 설정을 확인해 주세요.")
            applySnapshot(response.body(), generation)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            if (clock() - lastSuccessAtMs > 12_000) markOffline(generation)
        }
    }

    private fun requestPlan(date: String, generation: Long, force: Boolean = false) {
        if (generation != identityGeneration || closed || !_state.value.settings.isComplete()) return
        val current = _state.value.planning
        if (current.date == date && current.saving) return
        if (!force && current.date == date && current.loading) return
        planJob?.cancel()
        val requestId = newPlanRequest(date)
        _state.update {
            val day = it.planning.day?.takeIf { loaded -> loaded.date == date }
            it.copy(planning = PlanningState(date = date, day = day, loading = true, saving = false, error = null))
        }
        val settings = _state.value.settings
        planJob = identityScope.launch { fetchPlan(date, settings, generation, requestId) }
    }

    private fun newPlanRequest(date: String): String = "$date:${newId()}".also { planRequestId = it }

    private suspend fun fetchPlan(
        date: String,
        settings: ConnectionSettings,
        generation: Long,
        requestId: String,
        saving: Boolean = false,
    ): Boolean {
        if (!planRequestMatches(date, generation, requestId)) return false
        return try {
            val response = client.get(url(settings, "/v1/plans/$date")) { authenticatedHeaders(settings) }
            if (!response.status.isSuccess()) throw RemoteFailure("계획을 불러오지 못했어요.")
            val day = response.body<DayPlan>()
            if (!planRequestMatches(date, generation, requestId) || day.date != date) return false
            val currentDay = _state.value.planning.day?.takeIf { it.date == date }
            val accepted = if (currentDay != null && currentDay.revision > day.revision) currentDay else day
            _state.update {
                if (it.planning.date != date) it else it.copy(
                    planning = it.planning.copy(day = accepted, loading = false, saving = false, error = null),
                )
            }
            val marker = _state.value.snapshot?.planRevision
            when {
                marker == null || marker <= accepted.revision -> planFollowUpRevision = null
                marker != planFollowUpRevision && planRequestMatches(date, generation, requestId) -> {
                    planFollowUpRevision = marker
                    planJob = null
                    requestPlan(date, generation, force = true)
                }
            }
            true
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            if (planRequestMatches(date, generation, requestId)) {
                _state.update {
                    if (it.planning.date != date) it else it.copy(
                        planning = it.planning.copy(
                            loading = false,
                            saving = false,
                            error = if (saving) "계획은 저장됐지만 최신 내용을 불러오지 못했어요." else "계획을 불러오지 못했어요. 다시 시도해 주세요.",
                        ),
                    )
                }
            }
            false
        }
    }

    private fun planRequestMatches(date: String, generation: Long, requestId: String): Boolean =
        generation == identityGeneration && planRequestId == requestId && _state.value.planning.date == date

    private fun setPlanningError(message: String) {
        _state.update { it.copy(planning = it.planning.copy(loading = false, saving = false, error = message)) }
    }

    private fun requestJournal(
        date: String,
        zoneId: String,
        generation: Long,
        force: Boolean = false,
    ) {
        if (generation != identityGeneration || closed || !_state.value.settings.isComplete()) return
        val current = _state.value.journal
        if (current.date == date && current.saving) return
        if (!force && current.date == date && current.loading && journalZoneId == zoneId) return
        journalJob?.cancel()
        journalZoneId = zoneId
        val requestId = newJournalRequest(date, zoneId)
        _state.update {
            val day = it.journal.day?.takeIf { loaded -> loaded.date == date }
            val sameDate = it.journal.date == date
            it.copy(journal = it.journal.copy(
                date = date,
                day = day,
                loading = true,
                saving = false,
                error = null,
                lastSavedChange = if (sameDate) it.journal.lastSavedChange else null,
            ))
        }
        val settings = _state.value.settings
        journalJob = identityScope.launch { fetchJournal(date, zoneId, settings, generation, requestId) }
    }

    private fun newJournalRequest(date: String, zoneId: String): String =
        "$date:$zoneId:${newId()}".also {
            journalRequestId = it
            journalRequestGlobalRevision = _state.value.snapshot?.revision
        }

    private suspend fun fetchJournal(
        date: String,
        zoneId: String,
        settings: ConnectionSettings,
        generation: Long,
        requestId: String,
        saving: Boolean = false,
    ): Boolean {
        if (!journalRequestMatches(date, zoneId, generation, requestId)) return false
        val requestGlobalRevision = journalRequestGlobalRevision
        return try {
            val response = client.get(url(settings, journalPath(date, zoneId))) { authenticatedHeaders(settings) }
            if (!response.status.isSuccess()) throw RemoteFailure("기록을 불러오지 못했어요.")
            val day = response.body<JournalDay>()
            if (!journalRequestMatches(date, zoneId, generation, requestId) || day.date != date) return false
            val currentDay = _state.value.journal.day?.takeIf { it.date == date }
            val accepted = if (currentDay != null && currentDay.revision > day.revision) currentDay else day
            val currentSnapshot = _state.value.snapshot
            val marker = currentSnapshot?.journalRevision
            val caughtUp = marker == null || marker <= accepted.revision
            val pendingAck = pendingJournalAck
            val acknowledgement = pendingAck?.takeIf { caughtUp && accepted.reflects(it) }
            _state.update {
                if (it.journal.date != date || journalZoneId != zoneId) it else it.copy(
                    journal = it.journal.copy(
                        day = accepted,
                        loading = false,
                        saving = false,
                        error = null,
                        lastSavedChange = acknowledgement ?: it.journal.lastSavedChange,
                    ),
                )
            }
            if (caughtUp && pendingAck != null) pendingJournalAck = null
            val domainAdvanced = requestGlobalRevision != null &&
                currentSnapshot != null && currentSnapshot.revision > requestGlobalRevision
            var needsFollowUp = false
            when {
                caughtUp && !domainAdvanced -> journalFollowUpRevision = null
                marker != journalFollowUpRevision && journalRequestMatches(date, zoneId, generation, requestId) -> {
                    journalFollowUpRevision = marker
                    journalJob = null
                    needsFollowUp = true
                    requestJournal(date, zoneId, generation, force = true)
                }
                domainAdvanced && journalRequestMatches(date, zoneId, generation, requestId) -> {
                    journalJob = null
                    needsFollowUp = true
                    requestJournal(date, zoneId, generation, force = true)
                }
            }
            !needsFollowUp
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            if (journalRequestMatches(date, zoneId, generation, requestId)) {
                _state.update {
                    if (it.journal.date != date || journalZoneId != zoneId) it else it.copy(
                        journal = it.journal.copy(
                            loading = false,
                            saving = false,
                            error = if (saving) {
                                "기록은 저장됐지만 최신 내용을 불러오지 못했어요."
                            } else {
                                "기록을 불러오지 못했어요. 다시 시도해 주세요."
                            },
                        ),
                    )
                }
            }
            false
        }
    }

    private fun journalRequestMatches(
        date: String,
        zoneId: String,
        generation: Long,
        requestId: String,
    ): Boolean = generation == identityGeneration &&
        journalRequestId == requestId &&
        _state.value.journal.date == date &&
        journalZoneId == zoneId

    private fun setJournalError(message: String) {
        _state.update {
            it.copy(
                journal = it.journal.copy(
                    loading = false,
                    saving = false,
                    error = message,
                    lastSavedChange = null,
                ),
            )
        }
    }

    private fun requestHabits(generation: Long, force: Boolean = false) {
        if (generation != identityGeneration || closed || !habitsOpen || !_state.value.settings.isComplete()) return
        val current = _state.value.habits
        if (current.saving) return
        if (!force && current.loading) return
        habitJob?.cancel()
        val requestId = newHabitRequest()
        _state.update {
            it.copy(
                habits = it.habits.copy(
                    loading = true,
                    saving = false,
                    error = null,
                ),
            )
        }
        val settings = _state.value.settings
        habitJob = identityScope.launch { fetchHabits(settings, generation, requestId) }
    }

    private fun newHabitRequest(): String = newId().also { habitRequestId = it }

    private suspend fun fetchHabits(
        settings: ConnectionSettings,
        generation: Long,
        requestId: String,
        saving: Boolean = false,
    ): Boolean {
        if (!habitRequestMatches(generation, requestId)) return false
        return try {
            val response = client.get(url(settings, "/v1/habits")) { authenticatedHeaders(settings) }
            if (!response.status.isSuccess()) throw RemoteFailure("습관을 불러오지 못했어요.")
            val dashboard = response.body<HabitDashboard>()
            if (!habitRequestMatches(generation, requestId)) return false
            val currentDashboard = _state.value.habits.dashboard
            val accepted = if (currentDashboard != null && currentDashboard.revision > dashboard.revision) {
                currentDashboard
            } else {
                dashboard
            }
            val marker = _state.value.snapshot?.habitRevision
            val caughtUp = marker == null || marker <= accepted.revision
            val pendingAck = pendingHabitAck
            val acknowledgement = pendingAck?.takeIf {
                caughtUp && pendingHabitAckRevision?.let { revision -> accepted.revision >= revision } == true
            }
            _state.update {
                it.copy(
                    habits = it.habits.copy(
                        dashboard = accepted,
                        loading = false,
                        saving = false,
                        error = null,
                        lastSavedChange = acknowledgement ?: it.habits.lastSavedChange,
                    ),
                )
            }
            if (acknowledgement != null) {
                pendingHabitAck = null
                pendingHabitAckRevision = null
            }
            var needsFollowUp = false
            when {
                caughtUp -> habitFollowUpRevision = null
                marker != habitFollowUpRevision && habitRequestMatches(generation, requestId) -> {
                    habitFollowUpRevision = marker
                    habitJob = null
                    needsFollowUp = true
                    requestHabits(generation, force = true)
                }
            }
            !needsFollowUp
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Throwable) {
            if (habitRequestMatches(generation, requestId)) {
                _state.update {
                    it.copy(
                        habits = it.habits.copy(
                            loading = false,
                            saving = false,
                            error = if (saving) {
                                "습관은 저장됐지만 최신 내용을 불러오지 못했어요."
                            } else {
                                "습관을 불러오지 못했어요. 다시 시도해 주세요."
                            },
                        ),
                    )
                }
            }
            false
        }
    }

    private fun habitRequestMatches(generation: Long, requestId: String): Boolean =
        generation == identityGeneration && habitsOpen && habitRequestId == requestId

    private fun setHabitError(message: String) {
        _state.update {
            it.copy(
                habits = it.habits.copy(
                    loading = false,
                    saving = false,
                    error = message,
                    lastSavedChange = null,
                ),
            )
        }
    }

    /** 어느 수신 통로든 revision과 서버 시각이 현재 상태보다 역행하는 Snapshot은 거부한다. */
    private suspend fun applySnapshot(snapshot: Snapshot, generation: Long): Boolean = snapshotMutex.withLock {
        if (generation != identityGeneration) return@withLock false
        val currentSnapshot = _state.value.snapshot
        if (currentSnapshot != null &&
            (snapshot.revision < currentSnapshot.revision ||
                (snapshot.revision == currentSnapshot.revision &&
                    snapshot.serverNowEpochMs < currentSnapshot.serverNowEpochMs))
        ) return@withLock false
        val domainChanged = currentSnapshot == null || snapshot.revision > currentSnapshot.revision
        val receivedAt = clock()
        // 기기 시계가 조금 달라도 같은 남은 시간을 보이도록 서버-로컬 시각 차이를 기억한다.
        serverOffsetMs = snapshot.serverNowEpochMs - receivedAt
        lastSuccessAtMs = receivedAt
        runCatching { localStore.saveSnapshot(snapshot) }
        val wasConnected = _state.value.connection == ConnectionStatus.CONNECTED
        _state.update {
            it.copy(snapshot = snapshot, serverNowEpochMs = snapshot.serverNowEpochMs, connection = ConnectionStatus.CONNECTED)
        }
        val planning = _state.value.planning
        val date = planning.date
        val planChanged = snapshot.planRevision?.let { marker ->
            planning.day?.revision?.let { marker > it } ?: true
        } == true
        if (date != null && !planning.loading && !planning.saving &&
            (planning.day == null || planChanged || (!wasConnected && planning.error != null))
        ) {
            requestPlan(date, generation, force = true)
        }
        val journal = _state.value.journal
        val journalDate = journal.date
        val zoneId = journalZoneId
        val journalChanged = snapshot.journalRevision?.let { marker ->
            journal.day?.revision?.let { marker > it } ?: true
        } == true
        if (journalDate != null && zoneId != null && !journal.loading && !journal.saving &&
            (journal.day == null || journalChanged || domainChanged || (!wasConnected && journal.error != null))
        ) {
            requestJournal(journalDate, zoneId, generation, force = true)
        }
        val habits = _state.value.habits
        val habitsChanged = snapshot.habitRevision?.let { marker ->
            habits.dashboard?.revision?.let { marker > it } ?: true
        } == true
        if (habitsOpen && !habits.loading && !habits.saving &&
            (habits.dashboard == null || habitsChanged || (!wasConnected && habits.error != null))
        ) {
            requestHabits(generation, force = true)
        }
        true
    }

    private fun markOffline(generation: Long, message: String? = null) {
        if (generation != identityGeneration) return
        _state.update {
            it.copy(
                connection = ConnectionStatus.OFFLINE,
                message = message ?: it.message,
            )
        }
    }

    private fun io.ktor.client.request.HttpRequestBuilder.authenticatedHeaders(settings: ConnectionSettings) {
        header(HttpHeaders.Authorization, "Bearer ${settings.token}")
        header("X-Device-Id", settings.deviceId)
        header("X-Device-Name", settings.deviceName.encodeURLParameter())
    }

    private fun url(settings: ConnectionSettings, path: String): String = settings.baseUrl + path

    private fun journalPath(date: String, zoneId: String): String =
        "/v1/journal/$date?zone=${zoneId.encodeURLParameter()}"

    private enum class HttpMethod { POST, PUT }
    private data class TimerMutationGuard(
        val revision: Long,
        val timerId: String?,
        val phase: dev.stint.shared.TimerPhase,
    ) {
        fun matches(snapshot: Snapshot): Boolean =
            snapshot.revision == revision && snapshot.timer.id == timerId && snapshot.timer.phase == phase
    }
    private class RevisionConflict(val snapshot: Snapshot?) : Exception()
    private class ClientRejected(message: String) : Exception(message)
    private class RemoteFailure(message: String) : Exception(message)
}

private fun ConnectionSettings.ensureDevice(newId: () -> String): ConnectionSettings = copy(
    deviceId = deviceId.ifBlank(newId),
    deviceName = deviceName.ifBlank { "새 기기" },
)

private fun ConnectionSettings.isComplete(): Boolean =
    baseUrl.isNotBlank() && token.isNotBlank() && deviceId.isNotBlank()

private fun normalizeUrl(value: String): String = value.trim().trimEnd('/')

private fun validateConnection(baseUrl: String, token: String, allowInsecureLoopback: Boolean): String? {
    if (baseUrl.isBlank() || token.isBlank()) return "서버 주소와 연결 키를 입력해 주세요."
    if ('\n' in token || '\r' in token) return "연결 키에 줄바꿈을 사용할 수 없어요."
    val parsed = runCatching { Url(baseUrl) }.getOrNull() ?: return "올바른 서버 주소를 입력해 주세요."
    val host = parsed.host.lowercase()
    val isLoopback = host == "localhost" || host == "::1" || host.isLoopbackIpv4() || host == "10.0.2.2"
    if (parsed.protocol != URLProtocol.HTTPS &&
        !(allowInsecureLoopback && parsed.protocol == URLProtocol.HTTP && isLoopback)
    ) {
        return "외부 서버는 HTTPS 주소만 사용할 수 있어요."
    }
    return null
}

private fun String.isLoopbackIpv4(): Boolean {
    val octets = split('.').map { it.toIntOrNull() ?: return false }
    if (octets.size != 4 || octets.any { it !in 0..255 }) return false
    return octets[0] == 127
}

private fun String.isCanonicalPlanDate(): Boolean =
    length == 10 && runCatching { LocalDate.parse(this).toString() == this }.getOrDefault(false)

private fun JournalDay.reflects(change: JournalChange): Boolean = when (change) {
    is JournalChange.SaveObservation -> observations.any {
        it.id == change.id && it.minuteOfDay == change.minuteOfDay && it.text == change.text.trim()
    }
    is JournalChange.DeleteObservation -> observations.none { it.id == change.id }
    is JournalChange.ReorderSlot -> orders.firstOrNull { it.minuteOfDay == change.minuteOfDay }
        ?.itemIds == change.itemIds
}

private fun websocketUrl(baseUrl: String, path: String): String = when {
    baseUrl.startsWith("https://") -> "wss://${baseUrl.removePrefix("https://")}$path"
    baseUrl.startsWith("http://") -> "ws://${baseUrl.removePrefix("http://")}$path"
    else -> error("Unsupported server URL")
}

private fun Throwable.isTimeout(): Boolean =
    generateSequence(this) { it.cause }.any { it::class.simpleName?.contains("Timeout", ignoreCase = true) == true }
