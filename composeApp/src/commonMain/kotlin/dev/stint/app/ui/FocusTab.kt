package dev.stint.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.LocalDensity
import dev.stint.shared.ClientController
import dev.stint.shared.ClientState
import dev.stint.shared.ConnectionStatus
import dev.stint.shared.FocusSession
import dev.stint.shared.Subject
import dev.stint.shared.TimerMode
import dev.stint.shared.TimerClockStyle
import dev.stint.shared.countdownClockReadingMillis
import dev.stint.shared.stopwatchClockReadingMillis
import dev.stint.shared.TimerPhase
import dev.stint.shared.TimerState
import dev.stint.shared.TimerStatus
import dev.stint.shared.elapsedMillis

@Composable
internal fun FocusTab(
    controller: ClientController,
    state: ClientState,
    nowEpochMs: Long,
    selectedSubjectId: String?,
    onSelectSubject: (String) -> Unit,
    onAddSubject: () -> Unit,
    onEditSubject: () -> Unit,
    onTimeSettings: () -> Unit,
    wide: Boolean,
    foldPosture: FoldPosture,
) {
    val snapshot = state.snapshot
    val subjects = snapshot?.subjects.orEmpty().filterNot { it.archived }
    val timer = snapshot?.timer ?: TimerState()
    val activeSubject = focusSubjectChoice(subjects, timer, selectedSubjectId)
    var selectedModeName by rememberSaveable { mutableStateOf(TimerMode.COUNTDOWN.name) }
    val selectedMode = TimerMode.entries.firstOrNull { it.name == selectedModeName } ?: TimerMode.COUNTDOWN
    var dialAdjusting by remember { mutableStateOf(false) }
    val actionAvailability = timerActionAvailability(state.connection, state.working, dialAdjusting)
    val cyclePresentation = focusCyclePresentation(
        timer = timer,
        subject = activeSubject,
        selectedMode = selectedMode,
        today = localDate(nowEpochMs).toString(),
    )

    if (subjects.isEmpty()) {
        EmptySubjects(onAddSubject)
        return
    }

    val mainContent: @Composable (Modifier, Boolean, Dp) -> Unit = { modifier, scrollable, faceHeight ->
        Column(
            modifier
                .let { if (scrollable) it.verticalScroll(rememberScrollState()) else it }
                .padding(horizontal = if (wide) 34.dp else 20.dp,
                    vertical = if (foldPosture.isBook) 12.dp else if (wide) 24.dp else 20.dp),
        ) {
            SectionEyebrow(if (timer.status == TimerStatus.IDLE) "작업대" else "다음 집중 주제")
            Spacer(Modifier.height(8.dp))
            SubjectRail(subjects, selectedSubjectId, onSelectSubject, onAddSubject)
            Spacer(Modifier.height(if (foldPosture.isBook) 12.dp else if (wide) 28.dp else 18.dp))
            TimerWorkbench(
                timer = timer,
                subject = activeSubject,
                nowEpochMs = nowEpochMs,
                selectedMode = selectedMode,
                clockStyle = state.clockStyle,
                onClockStyle = controller::setClockStyle,
                clockHeight = faceHeight,
                actionAvailability = actionAvailability,
                dialSession = timeDialSession(state, activeSubject, selectedMode),
                dialBusy = state.working,
                dialFeedback = state.message,
                onDialCommit = { seconds, key -> commitTimeDial(controller, activeSubject?.id, selectedMode, seconds, key) },
                onDialAdjustingChange = { dialAdjusting = it },
                onMode = { selectedModeName = it.name },
                onStart = { activeSubject?.let { controller.start(it.id, selectedMode, if (selectedMode == TimerMode.COUNTDOWN) it.focusSeconds else null) } },
                onPause = controller::pause,
                onResume = controller::resume,
                onFinish = controller::finish,
                onSkipBreak = controller::skipBreak,
                cyclePresentation = cyclePresentation,
                totalCompleted = timer.completedFocusCount,
                onResetCycle = { activeSubject?.let { controller.resetFocusCycle(it.id) } },
                onTimeSettings = onTimeSettings,
            )
            activeSubject?.let { subject ->
                Spacer(Modifier.height(22.dp))
                PomodoroControls(
                    subject = subject,
                    enabled = actionAvailability.canMutate,
                    countdown = (if (timer.status == TimerStatus.IDLE) selectedMode else timer.mode) == TimerMode.COUNTDOWN,
                    onSave = { updated ->
                        if (controller.state.value.snapshot?.revision == snapshot?.revision) controller.saveSubject(updated)
                        else controller.refresh()
                    },
                )
            }
            Spacer(Modifier.height(24.dp))
            ThinRule()
            Spacer(Modifier.height(18.dp))
            SubjectSummary(activeSubject, onEditSubject)
        }
    }

    val density = LocalDensity.current
    var contentOriginX by remember { mutableStateOf(0f) }
    var contentOriginY by remember { mutableStateOf(0f) }
    BoxWithConstraints(
        Modifier.fillMaxSize().onGloballyPositioned { coordinates ->
            val bounds = coordinates.boundsInWindow()
            with(density) {
                contentOriginX = bounds.left.toDp().value
                contentOriginY = bounds.top.toDp().value
            }
        },
    ) {
        val foldGeometry = resolveFoldContentGeometry(
            posture = foldPosture,
            contentOriginXDp = contentOriginX,
            contentOriginYDp = contentOriginY,
            contentWidthDp = maxWidth.value,
            contentHeightDp = maxHeight.value,
        )
        val hingeLeft = foldGeometry.hingeLeftDp
        val hingeTop = foldGeometry.hingeTopDp
        val bookClockHeight = (maxHeight.value - 320f).coerceIn(132f, 240f).dp

        when {
            foldGeometry.validTabletop -> TabletopFocus(
                controller = controller,
                state = state,
                nowEpochMs = nowEpochMs,
                subjects = subjects,
                activeSubject = activeSubject,
                selectedSubjectId = selectedSubjectId,
                selectedMode = selectedMode,
                onMode = { selectedModeName = it.name },
                onSelectSubject = onSelectSubject,
                onAddSubject = onAddSubject,
                onEditSubject = onEditSubject,
                onTimeSettings = onTimeSettings,
                hingeTopDp = hingeTop,
                hingeHeightDp = foldPosture.hingeHeightDp,
                onDialAdjustingChange = { dialAdjusting = it },
                actionAvailability = actionAvailability,
                cyclePresentation = cyclePresentation,
            )

            foldGeometry.validBook -> Row(Modifier.fillMaxSize()) {
                mainContent(Modifier.width(hingeLeft.dp).fillMaxHeight(), true, bookClockHeight)
                Spacer(Modifier.width(foldPosture.hingeWidthDp.dp))
                TodayLedger(
                    subjects = subjects,
                    sessions = snapshot?.sessions.orEmpty(),
                    nowEpochMs = nowEpochMs,
                    modifier = Modifier.weight(1f).fillMaxHeight(),
                    onMemo = controller::saveMemo,
                    canEdit = actionAvailability.canMutate,
                    recentMemos = recentMemoSuggestions(snapshot),
                )
            }

            wide -> Row(Modifier.fillMaxSize()) {
                mainContent(Modifier.weight(1.3f).fillMaxHeight(), true, 316.dp)
                Box(Modifier.width(1.dp).fillMaxHeight().background(Rule.copy(alpha = 0.75f)))
                TodayLedger(
                    subjects = subjects,
                    sessions = snapshot?.sessions.orEmpty(),
                    nowEpochMs = nowEpochMs,
                    modifier = Modifier.weight(0.8f).fillMaxHeight(),
                    onMemo = controller::saveMemo,
                    canEdit = actionAvailability.canMutate,
                    recentMemos = recentMemoSuggestions(snapshot),
                )
            }

            else -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                mainContent(Modifier.fillMaxWidth(), false, 262.dp)
                ThinRule(Modifier.padding(horizontal = 20.dp))
                TodayLedger(
                    subjects = subjects,
                    sessions = snapshot?.sessions.orEmpty(),
                    nowEpochMs = nowEpochMs,
                    modifier = Modifier.fillMaxWidth(),
                    onMemo = controller::saveMemo,
                    nestedScroll = false,
                    canEdit = actionAvailability.canMutate,
                    recentMemos = recentMemoSuggestions(snapshot),
                )
            }
        }
    }
}

@Composable
private fun TabletopFocus(
    controller: ClientController,
    state: ClientState,
    nowEpochMs: Long,
    subjects: List<Subject>,
    activeSubject: Subject?,
    selectedSubjectId: String?,
    selectedMode: TimerMode,
    onMode: (TimerMode) -> Unit,
    onSelectSubject: (String) -> Unit,
    onAddSubject: () -> Unit,
    onEditSubject: () -> Unit,
    onTimeSettings: () -> Unit,
    hingeTopDp: Float,
    hingeHeightDp: Float,
    onDialAdjustingChange: (Boolean) -> Unit,
    actionAvailability: TimerActionAvailability,
    cyclePresentation: FocusCyclePresentation,
) {
    val timer = state.snapshot?.timer ?: TimerState()
    val start: () -> Unit = {
        if (activeSubject != null) {
            controller.start(
                activeSubject.id,
                selectedMode,
                if (selectedMode == TimerMode.COUNTDOWN) activeSubject.focusSeconds else null,
            )
        }
    }
    Column(Modifier.fillMaxSize()) {
        Column(
            Modifier
                .fillMaxWidth()
                .height(hingeTopDp.dp)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 28.dp, vertical = 18.dp),
        ) {
            SectionEyebrow("테이블탑 · 보기")
            Spacer(Modifier.height(6.dp))
            TimerReadout(
                timer = timer,
                subject = activeSubject,
                nowEpochMs = nowEpochMs,
                selectedMode = selectedMode,
                onMode = onMode,
                clockStyle = state.clockStyle,
                onClockStyle = controller::setClockStyle,
                clockHeight = (hingeTopDp - 116f).coerceIn(72f, 180f).dp,
                showModeSelector = false,
                showStylePicker = false,
                showTimeSettings = false,
                dialSession = timeDialSession(state, activeSubject, selectedMode),
                dialBusy = state.working,
                dialFeedback = state.message,
                onDialCommit = { seconds, key -> commitTimeDial(controller, activeSubject?.id, selectedMode, seconds, key) },
                onDialAdjustingChange = onDialAdjustingChange,
            )
        }
        Spacer(Modifier.height(hingeHeightDp.dp))
        Row(Modifier.weight(1f).fillMaxWidth()) {
            Column(
                Modifier
                    .weight(1f)
                    .fillMaxHeight()
                    .verticalScroll(rememberScrollState())
                    .padding(horizontal = 28.dp, vertical = 18.dp),
            ) {
                Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                    Box(Modifier.weight(1f)) {
                        SectionEyebrow(if (timer.status == TimerStatus.IDLE) "손이 닿는 곳" else "다음 집중 주제")
                    }
                    ClockStylePicker(state.clockStyle, controller::setClockStyle)
                }
                Spacer(Modifier.height(8.dp))
                SubjectRail(subjects, selectedSubjectId, onSelectSubject, onAddSubject)
                if (timer.status == TimerStatus.IDLE && timer.phase == TimerPhase.FOCUS) {
                    Spacer(Modifier.height(8.dp))
                    ModeSwitch(selectedMode, onMode)
                }
                Spacer(Modifier.height(14.dp))
                TimerActions(
                    timer = timer,
                    subject = activeSubject,
                    selectedMode = selectedMode,
                    actionAvailability = actionAvailability,
                    onStart = start,
                    onPause = controller::pause,
                    onResume = controller::resume,
                    onFinish = controller::finish,
                    onSkipBreak = controller::skipBreak,
                    cyclePresentation = cyclePresentation,
                    totalCompleted = timer.completedFocusCount,
                    onResetCycle = { activeSubject?.let { controller.resetFocusCycle(it.id) } },
                )
                TextButton(
                    onClick = onTimeSettings,
                    modifier = Modifier.heightIn(min = 48.dp),
                ) { Text("시간 설정") }
                activeSubject?.let { subject ->
                    Spacer(Modifier.height(12.dp))
                    PomodoroControls(
                        subject = subject,
                        enabled = actionAvailability.canMutate,
                        countdown = (if (timer.status == TimerStatus.IDLE) selectedMode else timer.mode) == TimerMode.COUNTDOWN,
                        onSave = { updated ->
                            if (controller.state.value.snapshot?.revision == state.snapshot?.revision) controller.saveSubject(updated)
                            else controller.refresh()
                        },
                    )
                }
                Spacer(Modifier.height(22.dp))
                ThinRule()
                Spacer(Modifier.height(14.dp))
                SubjectSummary(activeSubject, onEditSubject)
            }
            Box(Modifier.width(1.dp).fillMaxHeight().background(Rule.copy(alpha = 0.75f)))
            TodayLedger(
                subjects = subjects,
                sessions = state.snapshot?.sessions.orEmpty(),
                nowEpochMs = nowEpochMs,
                modifier = Modifier.weight(1f).fillMaxHeight(),
                onMemo = controller::saveMemo,
                canEdit = actionAvailability.canMutate,
                recentMemos = recentMemoSuggestions(state.snapshot),
            )
        }
    }
}

@Composable
private fun TimerWorkbench(
    timer: TimerState,
    subject: Subject?,
    nowEpochMs: Long,
    selectedMode: TimerMode,
    clockStyle: TimerClockStyle,
    onClockStyle: (TimerClockStyle) -> Unit,
    clockHeight: Dp,
    actionAvailability: TimerActionAvailability,
    dialSession: TimeDialSession,
    dialBusy: Boolean,
    dialFeedback: String?,
    onDialCommit: (Int, String) -> Boolean,
    onDialAdjustingChange: (Boolean) -> Unit,
    onMode: (TimerMode) -> Unit,
    onStart: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onFinish: () -> Unit,
    onSkipBreak: () -> Unit,
    cyclePresentation: FocusCyclePresentation,
    totalCompleted: Int,
    onResetCycle: () -> Unit,
    onTimeSettings: () -> Unit,
) {
    TimerReadout(
        timer,
        subject,
        nowEpochMs,
        selectedMode,
        onMode,
        clockStyle,
        onClockStyle,
        clockHeight,
        onTimeSettings = onTimeSettings,
        dialSession = dialSession,
        dialBusy = dialBusy,
        dialFeedback = dialFeedback,
        onDialCommit = onDialCommit,
        onDialAdjustingChange = onDialAdjustingChange,
    )
    Spacer(Modifier.height(16.dp))
    TimerActions(
        timer = timer,
        subject = subject,
        selectedMode = selectedMode,
        actionAvailability = actionAvailability,
        onStart = onStart,
        onPause = onPause,
        onResume = onResume,
        onFinish = onFinish,
        onSkipBreak = onSkipBreak,
        cyclePresentation = cyclePresentation,
        totalCompleted = totalCompleted,
        onResetCycle = onResetCycle,
    )
}

@Composable
private fun TimerReadout(
    timer: TimerState,
    subject: Subject?,
    nowEpochMs: Long,
    selectedMode: TimerMode,
    onMode: (TimerMode) -> Unit,
    clockStyle: TimerClockStyle,
    onClockStyle: (TimerClockStyle) -> Unit,
    clockHeight: Dp,
    showModeSelector: Boolean = true,
    showStylePicker: Boolean = true,
    showTimeSettings: Boolean = true,
    onTimeSettings: () -> Unit = {},
    dialSession: TimeDialSession,
    dialBusy: Boolean,
    dialFeedback: String?,
    onDialCommit: (Int, String) -> Boolean,
    onDialAdjustingChange: (Boolean) -> Unit,
) {
    val status = timer.status
    val shownMode = if (status == TimerStatus.IDLE) selectedMode else timer.mode
    val elapsed = if (status == TimerStatus.IDLE) 0L else timer.elapsedMillis(nowEpochMs)
    val phaseLabel = when (timer.phase) {
        TimerPhase.FOCUS -> if (status == TimerStatus.IDLE) "다음 집중" else "집중 중"
        TimerPhase.SHORT_BREAK -> "짧은 휴식"
        TimerPhase.LONG_BREAK -> "긴 휴식"
    }

    Row(Modifier.fillMaxWidth().heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(phaseLabel, color = Clay, style = MaterialTheme.typography.labelLarge)
            Text(subject?.name ?: "주제를 고르세요", color = InkMuted, style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (showStylePicker) ClockStylePicker(clockStyle, onClockStyle)
    }
    if (showModeSelector && status == TimerStatus.IDLE && timer.phase == TimerPhase.FOCUS) {
        Spacer(Modifier.height(8.dp))
        ModeSwitch(selectedMode, onMode)
    }
    Spacer(Modifier.height(8.dp))
    // 대기 중에는 주제 기본값, 시작 뒤에는 서버 타이머의 고정 목표를 읽는다.
    val target = if (status == TimerStatus.IDLE) subject?.focusSeconds ?: timer.targetSeconds else timer.targetSeconds
    val targetMillis = target.coerceAtLeast(0) * 1000L
    // 서버에는 시작 시각과 누적값을 저장하고, 화면에서는 현재 시각으로 표시값을 계산한다.
    val reading = if (shownMode == TimerMode.STOPWATCH) {
        stopwatchClockReadingMillis(elapsed)
    } else {
        countdownClockReadingMillis((targetMillis - elapsed).coerceAtLeast(0), targetMillis)
    }
    if (shownMode == TimerMode.COUNTDOWN) {
        ClockTimeDial(
            valueSeconds = dialSession.valueSeconds,
            minimumSeconds = dialSession.minimumSeconds,
            maximumSeconds = dialSession.maximumSeconds,
            enabled = dialSession.enabled,
            interactionKey = dialSession.interactionKey,
            activationContextKey = dialSession.activationContextKey,
            busy = dialBusy,
            feedbackMessage = dialFeedback,
            onCommit = onDialCommit,
            height = clockHeight,
            onAdjustingChange = onDialAdjustingChange,
        ) { previewSeconds, faceHeight, timeContent ->
            val offset = if (status == TimerStatus.IDLE) 0 else (elapsed / 1000L).toInt()
            val previewTarget = previewSeconds?.plus(offset)
            TimerClockVisual(
                style = clockStyle,
                reading = if (previewTarget != null) countdownClockReadingMillis(
                    (previewTarget * 1000L - elapsed).coerceAtLeast(0), previewTarget * 1000L,
                ) else reading,
                running = previewTarget == null && status == TimerStatus.RUNNING,
                height = faceHeight,
                sizingReferenceSeconds = maxOf(target, previewTarget ?: 0,
                    dialSession.maximumSeconds + dialSession.targetOffsetSeconds),
                readoutLabel = if (previewTarget != null) "시간 조절" else null,
                timeContent = timeContent,
            )
        }
    } else {
        TimerClockVisual(
            style = clockStyle,
            reading = reading,
            running = status == TimerStatus.RUNNING,
            height = clockHeight,
            sizingReferenceSeconds = reading.valueSeconds,
        )
    }
    Spacer(Modifier.height(12.dp))
    Row(Modifier.fillMaxWidth()) {
        Text(
            when {
                timer.phase != TimerPhase.FOCUS -> "휴식이 끝나면 다음 집중을 직접 시작해요"
                shownMode == TimerMode.STOPWATCH -> "경과 시간을 기록해요"
                status == TimerStatus.IDLE -> "기본 ${formatDuration(subject?.focusSeconds ?: timer.targetSeconds)}"
                else -> "목표 ${formatDuration(timer.targetSeconds)}"
            },
            color = InkMuted,
            style = MaterialTheme.typography.labelMedium,
        )
        Spacer(Modifier.weight(1f))
        if (showTimeSettings) {
            TextButton(
                onClick = onTimeSettings,
                modifier = Modifier.heightIn(min = 48.dp),
            ) { Text("시간 설정") }
        }
        if (status != TimerStatus.IDLE) {
            Text(
                when (status) {
                    TimerStatus.RUNNING -> "진행 중"
                    TimerStatus.PAUSED -> "잠시 멈춤"
                    else -> ""
                },
                color = if (status == TimerStatus.RUNNING) Forest else Clay,
                style = MaterialTheme.typography.labelMedium,
            )
        }
    }
}

@Composable
private fun ClockStylePicker(style: TimerClockStyle, onStyle: (TimerClockStyle) -> Unit) {
    var expanded by remember { mutableStateOf(false) }
    val label = if (style == TimerClockStyle.ORBIT) "오빗 링" else "모래시계"
    Box {
        TextButton(
            onClick = { expanded = true },
            modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "시계 모양: $label" },
        ) { Text("$label ⌄", style = MaterialTheme.typography.labelMedium) }
        DropdownMenu(expanded = expanded, onDismissRequest = { expanded = false }) {
            TimerClockStyle.entries.forEach { option ->
                DropdownMenuItem(
                    text = { Text(if (option == TimerClockStyle.ORBIT) "오빗 링" else "모래시계") },
                    onClick = { onStyle(option); expanded = false },
                    trailingIcon = { if (option == style) Text("✓", color = Forest) },
                )
            }
        }
    }
}

@Composable
private fun TimerActions(
    timer: TimerState,
    subject: Subject?,
    selectedMode: TimerMode,
    actionAvailability: TimerActionAvailability,
    onStart: () -> Unit,
    onPause: () -> Unit,
    onResume: () -> Unit,
    onFinish: () -> Unit,
    onSkipBreak: () -> Unit,
    cyclePresentation: FocusCyclePresentation,
    totalCompleted: Int,
    onResetCycle: () -> Unit,
) {
    val status = timer.status
    val shownMode = if (status == TimerStatus.IDLE) selectedMode else timer.mode
    val primaryLabel = primaryTimerActionLabel(timer, shownMode, actionAvailability.operationPending)
    val primaryModifier = Modifier.height(52.dp)
    if (status == TimerStatus.IDLE && timer.phase == TimerPhase.FOCUS && subject != null) {
        Text(
            "선택한 주제 · ${subject.name}",
            color = InkMuted,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Spacer(Modifier.height(6.dp))
    }
    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
        when {
            status == TimerStatus.IDLE && timer.phase == TimerPhase.FOCUS -> {
                Button(
                    onClick = onStart,
                    enabled = actionAvailability.canMutate && subject != null,
                    modifier = primaryModifier,
                    shape = RoundedCornerShape(8.dp),
                    colors = ButtonDefaults.buttonColors(containerColor = Clay),
                ) { StablePrimaryActionLabel(primaryLabel) }
            }
            status == TimerStatus.RUNNING -> {
                Button(onClick = onPause, enabled = actionAvailability.canMutate, modifier = primaryModifier, shape = RoundedCornerShape(8.dp)) { StablePrimaryActionLabel(primaryLabel) }
                OutlinedButton(onClick = onFinish, enabled = actionAvailability.canMutate, modifier = Modifier.height(52.dp), shape = RoundedCornerShape(8.dp)) { Text("마치기") }
            }
            status == TimerStatus.PAUSED -> {
                Button(onClick = onResume, enabled = actionAvailability.canMutate, modifier = primaryModifier, shape = RoundedCornerShape(8.dp)) { StablePrimaryActionLabel(primaryLabel) }
                OutlinedButton(onClick = onFinish, enabled = actionAvailability.canMutate, modifier = Modifier.height(52.dp), shape = RoundedCornerShape(8.dp)) { Text("마치기") }
            }
            else -> Unit
        }
        if (timer.phase != TimerPhase.FOCUS) {
            TextButton(onClick = onSkipBreak, enabled = actionAvailability.canMutate, modifier = Modifier.height(52.dp)) { Text("휴식 건너뛰기") }
        }
    }
    if (actionAvailability.showOfflineMessage) {
        Spacer(Modifier.height(14.dp))
        Text("오프라인에서는 시간을 계속 보여주지만 조작은 연결 후 가능해요.", color = InkMuted, style = MaterialTheme.typography.bodyMedium)
    }
    if (cyclePresentation.visible || totalCompleted > 0) {
        Spacer(Modifier.height(28.dp))
        CycleProgress(
            presentation = cyclePresentation,
            totalCompleted = totalCompleted,
            canMutate = actionAvailability.canMutate,
            onReset = onResetCycle,
        )
    }
}

@Composable
private fun StablePrimaryActionLabel(label: String) {
    Box(contentAlignment = Alignment.Center) {
        Text(
            "이어서 하기",
            Modifier.alpha(0f).clearAndSetSemantics { },
        )
        Text(label)
    }
}

internal data class TimerActionAvailability(
    val canMutate: Boolean,
    val showOfflineMessage: Boolean,
    val operationPending: Boolean,
)

internal fun timerActionAvailability(
    connection: ConnectionStatus,
    working: Boolean,
    dialAdjusting: Boolean,
): TimerActionAvailability = TimerActionAvailability(
    canMutate = connection == ConnectionStatus.CONNECTED && !working && !dialAdjusting,
    showOfflineMessage = connection != ConnectionStatus.CONNECTED,
    operationPending = connection == ConnectionStatus.CONNECTED && working,
)

internal fun primaryTimerActionLabel(
    timer: TimerState,
    shownMode: TimerMode,
    operationPending: Boolean,
): String = when {
    operationPending -> "저장 중…"
    timer.status == TimerStatus.IDLE && shownMode == TimerMode.COUNTDOWN -> "집중 시작"
    timer.status == TimerStatus.IDLE -> "측정 시작"
    timer.status == TimerStatus.RUNNING -> "일시정지"
    timer.phase != TimerPhase.FOCUS && timer.accumulatedMillis == 0L -> "휴식 시작"
    else -> "이어서 하기"
}

@Composable
private fun ModeSwitch(mode: TimerMode, onMode: (TimerMode) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.clip(RoundedCornerShape(50)).background(colors.surfaceVariant).padding(3.dp)) {
        listOf(TimerMode.COUNTDOWN to "카운트다운", TimerMode.STOPWATCH to "스톱워치").forEach { (value, label) ->
            TextButton(
                onClick = { onMode(value) },
                modifier = Modifier.height(48.dp),
                colors = ButtonDefaults.textButtonColors(
                    containerColor = if (mode == value) colors.surface else androidx.compose.ui.graphics.Color.Transparent,
                    contentColor = if (mode == value) Ink else InkMuted,
                ),
                shape = RoundedCornerShape(50),
            ) { Text(label, style = MaterialTheme.typography.labelMedium) }
        }
    }
}

@Composable
private fun CycleProgress(
    presentation: FocusCyclePresentation,
    totalCompleted: Int,
    canMutate: Boolean,
    onReset: () -> Unit,
) {
    Column {
        if (presentation.visible) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "사이클 ${presentation.completed}/${presentation.interval}",
                    color = InkMuted,
                    style = MaterialTheme.typography.labelMedium,
                )
                Spacer(Modifier.width(12.dp))
                if (presentation.interval <= 8) {
                    repeat(presentation.interval) { index ->
                        Box(
                            Modifier.padding(end = 7.dp).size(9.dp).clip(CircleShape)
                                .background(if (index < presentation.completed) Forest else Rule),
                        )
                    }
                }
                Spacer(Modifier.weight(1f))
                if (presentation.canReset) {
                    TextButton(
                        onClick = onReset,
                        enabled = canMutate,
                        modifier = Modifier.heightIn(min = 48.dp),
                    ) { Text("새 사이클") }
                }
            }
        }
        if (totalCompleted > 0) {
            Text("누적 ${totalCompleted}회 완료", color = InkMuted, style = MaterialTheme.typography.labelSmall)
        }
    }
}

internal data class FocusCyclePresentation(
    val visible: Boolean,
    val completed: Int,
    val interval: Int,
    val canReset: Boolean,
)

internal fun focusCyclePresentation(
    timer: TimerState,
    subject: Subject?,
    selectedMode: TimerMode,
    today: String,
): FocusCyclePresentation {
    val interval = (subject?.longBreakEvery ?: 4).coerceIn(2, 12)
    val actualMode = if (timer.status == TimerStatus.IDLE) selectedMode else timer.mode
    val eligible = subject != null && subject.pomodoroEnabled && subject.longBreakEnabled &&
        actualMode == TimerMode.COUNTDOWN
    val cycle = timer.focusCycle
    val sameSubject = subject != null && timer.subjectId == subject.id
    val sameDay = cycle?.date == today
    val active = timer.status != TimerStatus.IDLE
    val completed = when {
        !eligible || cycle == null || !sameSubject -> 0
        active -> cycle.completed.coerceIn(0, interval)
        !sameDay || cycle.completed >= interval -> 0
        else -> cycle.completed.coerceIn(0, interval)
    }
    return FocusCyclePresentation(
        visible = eligible,
        completed = completed,
        interval = interval,
        canReset = eligible && !active && sameSubject && sameDay && completed > 0,
    )
}

@Composable
private fun SubjectSummary(subject: Subject?, onEdit: () -> Unit) {
    if (subject == null) return
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column {
            Text("${formatDuration(subject.focusSeconds)} 집중", style = MaterialTheme.typography.titleMedium)
            Text(
                if (subject.pomodoroEnabled && subject.longBreakEnabled) {
                    "짧은 휴식 ${formatDuration(subject.shortBreakSeconds)} · " +
                        "${subject.longBreakEvery}회마다 ${formatDuration(subject.longBreakSeconds)} 긴 휴식"
                } else {
                    "짧은 휴식 ${formatDuration(subject.shortBreakSeconds)}"
                },
                color = InkMuted,
                style = MaterialTheme.typography.bodyMedium,
            )
        }
        Spacer(Modifier.weight(1f))
        TextButton(onClick = onEdit) { Text("주제 설정") }
    }
}

@Composable
private fun EmptySubjects(onAdd: () -> Unit) {
    Column(
        Modifier.fillMaxSize().padding(28.dp),
        verticalArrangement = Arrangement.Center,
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Text("첫 주제를 놓아볼까요", style = MaterialTheme.typography.headlineMedium, textAlign = TextAlign.Center)
        Spacer(Modifier.height(10.dp))
        Text("공부, 독서, 만들기처럼 시간을 모아볼 대상을 적어 주세요.", color = InkMuted, textAlign = TextAlign.Center)
        Spacer(Modifier.height(24.dp))
        Button(onClick = onAdd, shape = RoundedCornerShape(8.dp)) { Text("주제 만들기") }
    }
}

@Composable
internal fun TodayLedger(
    subjects: List<Subject>,
    sessions: List<FocusSession>,
    nowEpochMs: Long,
    modifier: Modifier = Modifier,
    onMemo: (String, String) -> Unit,
    nestedScroll: Boolean = true,
    canEdit: Boolean = true,
    recentMemos: List<String> = emptyList(),
) {
    // 기록과 회고는 서버 Snapshot의 일부다. 여기서는 오늘 범위만 골라 시간순 원장을 만든다.
    val today = localDate(nowEpochMs)
    val todaySessions = sessions.filter { it.localDay() == today }.sortedByDescending { it.startedAtEpochMs }
    val duration = todaySessions.sumOf { it.durationSeconds }
    val content = Modifier.padding(horizontal = 24.dp, vertical = 28.dp)
        .let { if (nestedScroll) it.verticalScroll(rememberScrollState()) else it }
    Column(modifier.then(content)) {
        SectionEyebrow("오늘")
        Spacer(Modifier.height(8.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Bottom) {
            Text(formatDuration(duration), style = MaterialTheme.typography.headlineMedium)
            Spacer(Modifier.weight(1f))
            Text("${todaySessions.size}번의 집중", color = InkMuted, style = MaterialTheme.typography.labelMedium)
        }
        Spacer(Modifier.height(22.dp))
        ThinRule()
        if (todaySessions.isEmpty()) {
            Spacer(Modifier.height(28.dp))
            Text("아직 기록이 없어요.", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(6.dp))
            Text("첫 집중을 마치면 시간순으로 이곳에 쌓여요.", color = InkMuted, style = MaterialTheme.typography.bodyMedium)
        } else {
            todaySessions.forEach { session ->
                LedgerRow(session, subjects.firstOrNull { it.id == session.subjectId }, nowEpochMs, onMemo, canEdit, recentMemos)
                ThinRule()
            }
        }
    }
}

@Composable
internal fun LedgerRow(session: FocusSession, subject: Subject?, nowEpochMs: Long, onMemo: (String, String) -> Unit, canEdit: Boolean, recentMemos: List<String>) {
    var editing by rememberSaveable(session.id) { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(vertical = 18.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(formatLocalTime(session.startedAtEpochMs), style = MaterialTheme.typography.labelMedium, color = InkMuted)
            Spacer(Modifier.width(12.dp))
            Box(Modifier.size(8.dp).clip(CircleShape).background(parseSubjectColor(subject?.colorHex ?: "466B57")))
            Spacer(Modifier.width(8.dp))
            Text(subject?.name ?: "보관된 주제", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.weight(1f))
            Text(formatDuration(session.durationSeconds), style = MaterialTheme.typography.labelLarge)
        }
        Spacer(Modifier.height(6.dp))
        if (editing) {
            MemoEditor(
                sessionId = session.id,
                initialMemo = session.memo,
                recentMemos = recentMemos,
                enabled = canEdit,
                onSave = { onMemo(session.id, it); editing = false },
                onCancel = { editing = false },
            )
        } else {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    session.memo.ifBlank { "회고를 남겨보세요" },
                    color = if (session.memo.isBlank()) InkMuted else Ink,
                    style = MaterialTheme.typography.bodyMedium,
                    modifier = Modifier.weight(1f),
                )
                TextButton(onClick = { editing = true }, enabled = canEdit) { Text(if (session.memo.isBlank()) "쓰기" else "수정") }
            }
        }
        Text(relativeTime(session.endedAtEpochMs, nowEpochMs), color = InkMuted, style = MaterialTheme.typography.labelSmall)
    }
}
