package dev.stint.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.testTag
import dev.stint.shared.ClientController
import dev.stint.shared.ClientState
import dev.stint.shared.ConnectionStatus
import dev.stint.shared.DayPlan
import dev.stint.shared.HourPlan
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.minus
import kotlinx.datetime.plus

private val MorningPlan = Color(0xFFECE3CE)
private val AfternoonPlan = Color(0xFFD6DED2)
private val PlanGold = Color(0xFFB08B46)

private enum class PlanPeriod {
    AM, PM;

    companion object {
        fun forHour(hour: Int): PlanPeriod = if (hour < 12) AM else PM
    }
}

private data class PendingPlanSave(val hour: Int, val expectedRevision: Long, val plan: HourPlan?)

@Composable
internal fun PlanTab(
    controller: ClientController,
    state: ClientState,
    nowEpochMs: Long,
    foldPosture: FoldPosture,
    tabVisit: Int,
) {
    val now = localDateTime(nowEpochMs)
    val today = now.date
    var selectedDate by remember { mutableStateOf(today) }
    var chosenPeriod by remember(tabVisit) { mutableStateOf<PlanPeriod?>(null) }
    var draft by remember { mutableStateOf<HourPlanDraft?>(null) }
    var savedDraft by remember { mutableStateOf<HourPlanDraft?>(null) }
    var expectedPlanRevision by remember { mutableLongStateOf(0L) }
    var pendingSave by remember { mutableStateOf<PendingPlanSave?>(null) }
    var planConflict by remember { mutableStateOf(false) }
    var confirmClose by remember { mutableStateOf(false) }

    val planning = state.planning
    val day = planning.day?.takeIf { it.date == selectedDate.toString() }
    val connected = state.connection == ConnectionStatus.CONNECTED && !planning.saving
    val selectedHour = draft?.hour
    val period = if (selectedHour == null) {
        chosenPeriod ?: PlanPeriod.forHour(now.hour)
    } else {
        PlanPeriod.forHour(selectedHour)
    }
    var highlighted by remember(period) { mutableStateOf<Int?>(null) }

    fun closeHour() {
        draft = null
        savedDraft = null
        highlighted = null
        pendingSave = null
        planConflict = false
        confirmClose = false
    }
    LaunchedEffect(selectedDate) {
        closeHour()
        controller.selectPlanDate(selectedDate.toString())
    }
    DisposableEffect(controller) {
        onDispose { controller.selectPlanDate(null) }
    }
    LaunchedEffect(planning.saving, day?.revision, planning.error, pendingSave) {
        val pending = pendingSave ?: return@LaunchedEffect
        if (!planning.saving && day != null && day.revision > pending.expectedRevision) {
            val saved = day.hours.firstOrNull { it.hour == pending.hour }
            if (saved == pending.plan) {
                expectedPlanRevision = day.revision
                pendingSave = null
                planConflict = false
                if (saved == null) {
                    closeHour()
                } else {
                    val applied = saved.toDraft(pending.hour, day.defaultCycle)
                    draft = applied
                    savedDraft = applied
                }
            } else {
                pendingSave = null
                planConflict = true
            }
        }
    }
    LaunchedEffect(day?.revision, expectedPlanRevision, selectedHour) {
        if (selectedHour != null && day != null && day.revision != expectedPlanRevision && pendingSave == null) {
            planConflict = true
        }
    }

    fun openHour(hour: Int) {
        val currentDay = day ?: return
        val initial = currentDay.hours.firstOrNull { it.hour == hour }.toDraft(hour, currentDay.defaultCycle)
        draft = initial
        savedDraft = initial
        expectedPlanRevision = currentDay.revision
        highlighted = null
    }
    fun closeEditor() {
        when {
            planning.saving -> Unit
            draft != savedDraft -> confirmClose = true
            else -> closeHour()
        }
    }
    fun saveHour(plan: HourPlan?) {
        val hour = selectedHour ?: return
        val expected = expectedPlanRevision
        pendingSave = PendingPlanSave(hour, expected, plan)
        controller.saveHourPlan(selectedDate.toString(), hour, plan, expected)
    }

    ScreenBackHandler(enabled = selectedHour != null, onBack = ::closeEditor)
    if (confirmClose) {
        AlertDialog(
            onDismissRequest = { confirmClose = false },
            title = { Text("계획 편집을 닫을까요?") },
            text = { Text("저장하지 않은 변경이 있어요.") },
            confirmButton = { TextButton(onClick = ::closeHour) { Text("변경 버리기") } },
            dismissButton = { TextButton(onClick = { confirmClose = false }) { Text("계속 편집") } },
        )
    }

    val clock: @Composable (Modifier) -> Unit = { modifier ->
        PlanningClock(
            modifier = modifier,
            period = period,
            day = day,
            draft = draft,
            highlighted = highlighted,
            onHighlight = { highlighted = it },
            onSelect = { index -> openHour((if (period == PlanPeriod.AM) 0 else 12) + index) },
            onPeriod = {
                chosenPeriod = it
                highlighted = null
            },
            onBack = ::closeEditor,
        )
    }
    val details: @Composable (Modifier, Boolean) -> Unit = { modifier, scrollable ->
        val base = modifier.let { if (scrollable) it.verticalScroll(rememberScrollState()) else it }
        val editingDraft = draft
        Column(base.padding(horizontal = 22.dp, vertical = 22.dp)) {
            if (editingDraft == null) {
                PlanDateHeader(
                    selectedDate = selectedDate,
                    today = today,
                    onDate = { selectedDate = it },
                )
                Spacer(Modifier.height(16.dp))
            }
            when {
                editingDraft != null -> HourPlanEditor(
                    draft = editingDraft,
                    enabled = connected,
                    saving = planning.saving,
                    isExisting = day?.hours?.any { it.hour == selectedHour } == true,
                    conflict = planConflict,
                    onDraft = { draft = it },
                    onSave = { editingDraft.validatedPlan()?.let(::saveHour) },
                    onDelete = { saveHour(null) },
                    onReload = {
                        val latest = day ?: return@HourPlanEditor
                        val hour = editingDraft.hour
                        val loaded = latest.hours.firstOrNull { it.hour == hour }.toDraft(hour, latest.defaultCycle)
                        draft = loaded
                        savedDraft = loaded
                        expectedPlanRevision = latest.revision
                        pendingSave = null
                        planConflict = false
                    },
                    onClose = ::closeEditor,
                )
                else -> DayPlanOverview(
                    day = day,
                    loading = planning.loading,
                    enabled = connected,
                    period = period,
                    onHour = ::openHour,
                    onReload = { controller.selectPlanDate(selectedDate.toString()) },
                )
            }
            planning.error?.let {
                Spacer(Modifier.height(16.dp))
                Text(it, color = ErrorRed, style = MaterialTheme.typography.bodyMedium)
            }
            if (state.connection == ConnectionStatus.OFFLINE) {
                Spacer(Modifier.height(12.dp))
                Text("연결이 복구되면 계획을 수정할 수 있어요.", color = InkMuted)
            }
        }
    }

    val density = LocalDensity.current
    var bounds by remember { mutableStateOf(Rect.Zero) }
    BoxWithConstraints(Modifier.fillMaxSize().testTag("plan-tab").onGloballyPositioned { bounds = it.boundsInWindow() }) {
        val originX = with(density) { bounds.left.toDp().value }
        val originY = with(density) { bounds.top.toDp().value }
        val fold = resolveFoldContentGeometry(foldPosture, originX, originY, maxWidth.value, maxHeight.value)
        when {
            fold.validTabletop -> Column(Modifier.fillMaxSize()) {
                clock(Modifier.fillMaxWidth().height(fold.hingeTopDp.dp))
                Spacer(Modifier.height(foldPosture.hingeHeightDp.dp))
                details(Modifier.fillMaxWidth().weight(1f), true)
            }
            fold.validBook -> Row(Modifier.fillMaxSize()) {
                clock(Modifier.width(fold.hingeLeftDp.dp).fillMaxHeight())
                Spacer(Modifier.width(foldPosture.hingeWidthDp.dp))
                details(Modifier.weight(1f).fillMaxHeight(), true)
            }
            maxWidth >= 840.dp -> Row(Modifier.fillMaxSize()) {
                clock(Modifier.weight(1.05f).fillMaxHeight())
                Box(Modifier.width(1.dp).fillMaxHeight().background(Rule.copy(alpha = .75f)))
                details(Modifier.weight(.95f).fillMaxHeight(), true)
            }
            else -> Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState())) {
                clock(Modifier.fillMaxWidth().height(370.dp))
                ThinRule(Modifier.padding(horizontal = 20.dp))
                details(Modifier.fillMaxWidth(), false)
            }
        }
    }
}

@Composable
private fun PlanningClock(
    modifier: Modifier,
    period: PlanPeriod,
    day: DayPlan?,
    draft: HourPlanDraft?,
    highlighted: Int?,
    onHighlight: (Int?) -> Unit,
    onSelect: (Int) -> Unit,
    onPeriod: (PlanPeriod) -> Unit,
    onBack: () -> Unit,
) {
    val selectedHour = draft?.hour
    Column(modifier.padding(18.dp), horizontalAlignment = Alignment.CenterHorizontally) {
        if (selectedHour == null) {
            PeriodSwitch(period, onPeriod)
        } else {
            Box(Modifier.fillMaxWidth().heightIn(min = 48.dp)) {
                TextButton(onClick = onBack, modifier = Modifier.align(Alignment.Center)) {
                    Text("‹ ${if (period == PlanPeriod.AM) "오전" else "오후"} 시간표")
                }
                Box(Modifier.align(Alignment.CenterEnd)) {
                    ScreenCloseButton("계획 편집 닫기", onBack)
                }
            }
        }
        Spacer(Modifier.height(4.dp))
        val periodStart = if (period == PlanPeriod.AM) 0 else 12
        val segments = List(12) { index ->
            val plan = day?.hours?.firstOrNull { it.hour == periodStart + index }
            PlanningDialSegment(
                from = (index - .5f) / 12f,
                to = (index + .5f) / 12f,
                color = when {
                    plan != null && index % 3 == 0 -> Clay
                    plan != null && index % 2 == 0 -> Forest
                    plan != null -> PlanGold
                    period == PlanPeriod.AM -> MorningPlan
                    else -> AfternoonPlan
                },
            )
        }
        val hour = selectedHour ?: highlighted?.let { periodStart + it }
        val centerTime = if (hour == null) {
            planningRange(periodStart * 60, (periodStart + 12) * 60)
        } else {
            planningRange(hour * 60, (hour + 1) * 60)
        }
        val centerTitle = when {
            draft != null -> draft.title.ifBlank { "빈 시간" }
            hour != null -> day?.hours?.firstOrNull { it.hour == hour }?.title ?: "빈 시간"
            else -> "12개 시간 조각"
        }
        PlanningDial(
            segments = segments,
            startHour = periodStart,
            centerCaption = if (period == PlanPeriod.AM) "오전" else "오후",
            centerTime = centerTime,
            centerTitle = centerTitle,
            highlightedIndex = highlighted,
            selectedIndex = selectedHour?.rem(12),
            onHighlight = onHighlight,
            onSelect = onSelect,
            enabled = draft == null,
            modifier = Modifier.fillMaxWidth().weight(1f),
        )
    }
}

@Composable
private fun PeriodSwitch(selected: PlanPeriod, onSelect: (PlanPeriod) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(Modifier.selectableGroup().clip(RoundedCornerShape(9.dp)).background(colors.surfaceVariant).padding(3.dp)) {
        PlanPeriod.entries.forEach { period ->
            val chosen = period == selected
            Row(
                Modifier.heightIn(min = 44.dp).clip(RoundedCornerShape(7.dp))
                    .background(if (chosen) colors.surface else Color.Transparent)
                    .clickable(role = Role.RadioButton) { onSelect(period) }
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                RadioButton(selected = chosen, onClick = null)
                Text(if (period == PlanPeriod.AM) "오전" else "오후")
            }
        }
    }
}

@Composable
private fun PlanDateHeader(selectedDate: LocalDate, today: LocalDate, onDate: (LocalDate) -> Unit) {
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
        TextButton(
            onClick = { onDate(selectedDate.minus(1, DateTimeUnit.DAY)) },
            modifier = Modifier.semantics { contentDescription = "이전 날짜" },
        ) { Text("‹") }
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Text("${selectedDate.month.ordinal + 1}월 ${selectedDate.day}일", style = MaterialTheme.typography.titleLarge)
            Text("${weekdayKorean(selectedDate)}요일", color = InkMuted, style = MaterialTheme.typography.labelMedium)
        }
        TextButton(
            onClick = { onDate(selectedDate.plus(1, DateTimeUnit.DAY)) },
            modifier = Modifier.semantics { contentDescription = "다음 날짜" },
        ) { Text("›") }
        if (selectedDate != today) TextButton(onClick = { onDate(today) }) { Text("오늘") }
    }
}

@Composable
private fun DayPlanOverview(
    day: DayPlan?, loading: Boolean, enabled: Boolean, period: PlanPeriod,
    onHour: (Int) -> Unit, onReload: () -> Unit,
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(if (period == PlanPeriod.AM) "오전 일정" else "오후 일정", style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.weight(1f))
        if (loading) Text("불러오는 중", color = InkMuted, style = MaterialTheme.typography.labelMedium)
    }
    Spacer(Modifier.height(16.dp))
    if (day == null) {
        Text("계획을 불러오면 시간을 선택할 수 있어요.", color = InkMuted)
        if (!loading) TextButton(onClick = onReload) { Text("다시 시도") }
        return
    }
    val first = if (period == PlanPeriod.AM) 0 else 12
    for (row in 0 until 3) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (column in 0 until 4) {
                val hour = first + row * 4 + column
                val plan = day.hours.firstOrNull { it.hour == hour }
                OutlinedButton(
                    onClick = { onHour(hour) }, enabled = enabled,
                    modifier = Modifier.weight(1f).heightIn(min = 52.dp).semantics {
                        contentDescription = "${planningRange(hour * 60, (hour + 1) * 60)} ${plan?.title ?: "빈 시간"}"
                    },
                    contentPadding = PaddingValues(horizontal = 6.dp, vertical = 8.dp),
                ) {
                    Column(horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(hour.toString().padStart(2, '0'), fontWeight = FontWeight.SemiBold)
                        Text(plan?.title ?: "빈 시간", maxLines = 1, overflow = TextOverflow.Ellipsis,
                            color = if (plan == null) InkMuted else Ink, style = MaterialTheme.typography.labelSmall)
                    }
                }
            }
        }
        Spacer(Modifier.height(6.dp))
    }
}

@Composable
private fun HourPlanEditor(
    draft: HourPlanDraft,
    enabled: Boolean,
    saving: Boolean,
    isExisting: Boolean,
    conflict: Boolean,
    onDraft: (HourPlanDraft) -> Unit,
    onSave: () -> Unit,
    onDelete: () -> Unit,
    onReload: () -> Unit,
    onClose: () -> Unit,
) {
    TextButton(onClick = onClose) { Text("‹ 일정 목록") }
    Text(planningRange(draft.hour * 60, (draft.hour + 1) * 60), color = Forest, style = MaterialTheme.typography.titleMedium)
    Spacer(Modifier.height(12.dp))
    if (conflict) {
        Text("다른 기기에서 이 날짜의 계획이 바뀌었어요.", color = ErrorRed, style = MaterialTheme.typography.bodyMedium)
        TextButton(onClick = onReload) { Text("최신 계획 불러오기") }
        Spacer(Modifier.height(6.dp))
    }
    OutlinedTextField(
        value = draft.title,
        onValueChange = { if (it.length <= 40) onDraft(draft.copy(title = it)) },
        enabled = enabled,
        modifier = Modifier.fillMaxWidth().testTag("plan-hour-title"),
        label = { Text("시간 제목") },
        placeholder = { Text("전공 공부") },
        singleLine = true,
    )
    Spacer(Modifier.height(10.dp))
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        Button(onClick = onSave, enabled = enabled && draft.validatedPlan() != null) { Text(if (saving) "저장 중" else "저장") }
        if (isExisting) TextButton(onClick = onDelete, enabled = enabled) { Text("계획 지우기", color = ErrorRed) }
    }
}
