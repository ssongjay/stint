package dev.stint.app.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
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
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.platform.testTag
import dev.stint.shared.ClientController
import dev.stint.shared.ClientState
import dev.stint.shared.ConnectionStatus
import dev.stint.shared.HABIT_ACTION_LIMIT
import dev.stint.shared.HABIT_NAME_LIMIT
import dev.stint.shared.Habit
import dev.stint.shared.HabitChange
import dev.stint.shared.HabitCompletionKind
import dev.stint.shared.HabitDashboardRow
import kotlinx.coroutines.delay
import kotlinx.datetime.TimeZone
import kotlin.uuid.ExperimentalUuidApi
import kotlin.uuid.Uuid

@Composable
internal fun HabitTab(
    controller: ClientController,
    state: ClientState,
    nowEpochMs: Long,
    foldPosture: FoldPosture,
    tabVisit: Int,
    highlightedHabitId: String?,
    onHighlightConsumed: () -> Unit,
) {
    val habitState = state.habits
    val dashboard = habitState.dashboard
    val rows = dashboard?.rows.orEmpty().sortedWith(
        compareBy<HabitDashboardRow> { it.habit.archived }.thenBy { it.habit.name },
    )
    val connected = state.connection == ConnectionStatus.CONNECTED
    var editingHabit by remember { mutableStateOf<Habit?>(null) }
    var creating by rememberSaveable { mutableStateOf(false) }
    var pendingSave by remember { mutableStateOf<HabitChange?>(null) }
    var visibleHighlightId by rememberSaveable { mutableStateOf<String?>(null) }
    val listState = rememberLazyListState()

    DisposableEffect(controller) {
        controller.setHabitsOpen(true)
        onDispose { controller.setHabitsOpen(false) }
    }
    LaunchedEffect(tabVisit) {
        if (tabVisit > 0) controller.refreshHabits()
    }
    LaunchedEffect(dashboard?.refreshAtEpochMs, nowEpochMs >= (dashboard?.refreshAtEpochMs ?: Long.MAX_VALUE)) {
        val refreshAt = dashboard?.refreshAtEpochMs
        if (refreshAt != null && nowEpochMs >= refreshAt) controller.refreshHabits()
    }
    LaunchedEffect(highlightedHabitId, rows) {
        val target = highlightedHabitId ?: return@LaunchedEffect
        val index = rows.indexOfFirst { it.habit.id == target }
        if (index >= 0) {
            visibleHighlightId = target
            listState.animateScrollToItem(index)
            onHighlightConsumed()
            delay(2_500)
            visibleHighlightId = null
        } else if (dashboard != null) {
            onHighlightConsumed()
        }
    }
    LaunchedEffect(habitState.saving, habitState.lastSavedChange, pendingSave) {
        val pending = pendingSave ?: return@LaunchedEffect
        if (!habitState.saving && habitState.lastSavedChange == pending) {
            if (creating && pending is HabitChange.Save) {
                val index = rows.indexOfFirst { it.habit.id == pending.id }
                if (index >= 0) listState.requestScrollToItem(index)
            }
            pendingSave = null
            editingHabit = null
            creating = false
        }
    }

    fun save(change: HabitChange) {
        val revision = dashboard?.revision ?: return
        pendingSave = change
        controller.saveHabitChange(change, revision)
    }

    val header: @Composable (Modifier) -> Unit = { modifier ->
        Column(modifier) {
            Text("오늘 이어갈 일", color = Ink, style = MaterialTheme.typography.headlineMedium)
            Spacer(Modifier.height(18.dp))
            Button(
                onClick = { editingHabit = null; creating = true },
                enabled = connected && dashboard != null,
                modifier = Modifier.heightIn(min = 48.dp).testTag("habit-add"),
                shape = RoundedCornerShape(10.dp),
            ) { Text("+ 새 습관") }
        }
    }
    val content: @Composable (Modifier) -> Unit = { modifier ->
        when {
            dashboard == null && habitState.loading -> Box(modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(color = Clay, modifier = Modifier.size(30.dp))
            }
            dashboard == null -> HabitUnavailable(
                modifier = modifier,
                error = habitState.error,
                onReload = controller::refreshHabits,
            )
            rows.isEmpty() -> HabitEmpty(modifier)
            else -> LazyColumn(
                state = listState,
                modifier = modifier.fillMaxSize().testTag("habit-tab"),
                contentPadding = androidx.compose.foundation.layout.PaddingValues(20.dp),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                items(rows, key = { it.habit.id }) { row ->
                    HabitCard(
                        row = row,
                        connected = connected && !habitState.saving,
                        highlighted = row.habit.id == visibleHighlightId,
                        onRegular = {
                            save(HabitChange.SetCompletion(row.habit.id, row.effectiveDate, HabitCompletionKind.REGULAR))
                        },
                        onTiny = {
                            save(HabitChange.SetCompletion(row.habit.id, row.effectiveDate, HabitCompletionKind.TINY))
                        },
                        onUndo = { save(HabitChange.SetCompletion(row.habit.id, row.effectiveDate, null)) },
                        onEdit = { editingHabit = row.habit; creating = false },
                        onRestore = { save(HabitChange.SetArchived(row.habit.id, false)) },
                    )
                }
                habitState.error?.let { error ->
                    item("error") { Text(error, color = ErrorRed, style = MaterialTheme.typography.bodyMedium) }
                }
                if (!connected) {
                    item("offline") { Text("연결이 복구되면 습관을 기록할 수 있어요.", color = InkMuted) }
                }
            }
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
        val fold = resolveFoldContentGeometry(
            posture = foldPosture,
            contentOriginXDp = contentOriginX,
            contentOriginYDp = contentOriginY,
            contentWidthDp = maxWidth.value,
            contentHeightDp = maxHeight.value,
        )
        when {
            fold.validBook -> Row(Modifier.fillMaxSize()) {
                header(Modifier.width(fold.hingeLeftDp.dp).fillMaxHeight().padding(28.dp))
                Spacer(Modifier.width(foldPosture.hingeWidthDp.dp))
                content(Modifier.weight(1f).fillMaxHeight())
            }
            fold.validTabletop -> Column(Modifier.fillMaxSize()) {
                header(Modifier.fillMaxWidth().height(fold.hingeTopDp.dp).padding(horizontal = 20.dp, vertical = 16.dp))
                Spacer(Modifier.height(foldPosture.hingeHeightDp.dp))
                content(Modifier.weight(1f))
            }
            else -> Column(Modifier.fillMaxSize()) {
                header(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 18.dp))
                ThinRule()
                content(Modifier.weight(1f))
            }
        }
    }

    val activeEditor = editingHabit
    if (creating || activeEditor != null) {
        HabitEditorDialog(
            habit = activeEditor,
            saving = habitState.saving,
            error = habitState.error,
            onSave = ::save,
            onArchive = activeEditor?.let { habit -> { save(HabitChange.SetArchived(habit.id, true)) } },
            onClose = { if (!habitState.saving) { editingHabit = null; creating = false; pendingSave = null } },
        )
    }
}

@Composable
private fun HabitCard(
    row: HabitDashboardRow,
    connected: Boolean,
    highlighted: Boolean,
    onRegular: () -> Unit,
    onTiny: () -> Unit,
    onUndo: () -> Unit,
    onEdit: () -> Unit,
    onRestore: () -> Unit,
) {
    val habit = row.habit
    val shape = RoundedCornerShape(16.dp)
    val outline = if (highlighted) Clay else Rule
    Surface(
        modifier = Modifier.fillMaxWidth().testTag("habit-card-${habit.id}").border(if (highlighted) 2.dp else 1.dp, outline, shape),
        color = if (highlighted) ClayWash.copy(alpha = .34f) else MaterialTheme.colorScheme.surface,
        shape = shape,
    ) {
        Column(Modifier.padding(18.dp)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                Column(Modifier.weight(1f)) {
                    Text(habit.name, color = Ink, style = MaterialTheme.typography.titleLarge, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Spacer(Modifier.height(5.dp))
                    val statusColor = when {
                        habit.archived -> InkMuted
                        row.currentStreakDays > 0 -> ForestDeep
                        else -> Clay
                    }
                    Text(
                        if (habit.archived) "보관 중" else streakLabel(row),
                        color = statusColor,
                        style = MaterialTheme.typography.labelLarge,
                    )
                }
                TextButton(
                    onClick = onEdit,
                    enabled = connected,
                    modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "${habit.name} 편집" },
                ) { Text("편집") }
            }
            Spacer(Modifier.height(14.dp))
            if (habit.archived) {
                OutlinedButton(onClick = onRestore, enabled = connected, modifier = Modifier.heightIn(min = 48.dp)) {
                    Text("다시 시작하기")
                }
                return@Column
            }
            when (row.completion) {
                HabitCompletionKind.REGULAR -> CompletedHabit("평소 목표를 해냈어요", habit.name, connected, onUndo)
                HabitCompletionKind.TINY -> {
                    CompletedHabit("작은 행동으로 이어갔어요", habit.name, connected, onUndo)
                    Spacer(Modifier.height(10.dp))
                    OutlinedButton(
                        onClick = onRegular,
                        enabled = connected,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
                            contentDescription = "${habit.name} 평소 행동 완료"
                        },
                    ) { Text("평소 목표도 완료 · ${habit.regularAction}", maxLines = 2) }
                }
                null -> {
                    val tinyFirst = row.missedYesterday
                    val primaryLabel = if (tinyFirst) "오늘은 ${habit.tinyAction}" else habit.regularAction
                    val primaryAction = if (tinyFirst) onTiny else onRegular
                    val primaryDescription = "${habit.name} ${if (tinyFirst) "작은" else "평소"} 행동 완료"
                    Button(
                        onClick = primaryAction,
                        enabled = connected,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp).semantics { contentDescription = primaryDescription },
                        shape = RoundedCornerShape(10.dp),
                    ) { Text(primaryLabel, maxLines = 2) }
                    Spacer(Modifier.height(9.dp))
                    OutlinedButton(
                        onClick = if (tinyFirst) onRegular else onTiny,
                        enabled = connected,
                        modifier = Modifier.fillMaxWidth().heightIn(min = 48.dp).semantics {
                            contentDescription = "${habit.name} ${if (tinyFirst) "평소" else "작은"} 행동 완료"
                        },
                    ) {
                        Text(
                            if (tinyFirst) "평소대로 · ${habit.regularAction}" else "작게 시작 · ${habit.tinyAction}",
                            maxLines = 2,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun CompletedHabit(label: String, habitName: String, connected: Boolean, onUndo: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.size(9.dp).background(Forest, CircleShape))
        Spacer(Modifier.width(8.dp))
        Text(label, color = ForestDeep, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
        TextButton(
            onClick = onUndo,
            enabled = connected,
            modifier = Modifier.heightIn(min = 48.dp).semantics { contentDescription = "$habitName 오늘 완료 취소" },
        ) { Text("취소") }
    }
}

private fun streakLabel(row: HabitDashboardRow): String = when {
    row.currentStreakDays > 0 -> "${row.currentStreakDays}일째 이어가는 중"
    row.habit.startsOn == row.effectiveDate -> "오늘부터 시작"
    else -> "오늘 다시 시작"
}

@OptIn(ExperimentalUuidApi::class)
@Composable
private fun HabitEditorDialog(
    habit: Habit?,
    saving: Boolean,
    error: String?,
    onSave: (HabitChange) -> Unit,
    onArchive: (() -> Unit)?,
    onClose: () -> Unit,
) {
    var name by rememberSaveable(habit?.id) { mutableStateOf(habit?.name.orEmpty()) }
    var regularAction by rememberSaveable(habit?.id) { mutableStateOf(habit?.regularAction.orEmpty()) }
    var tinyAction by rememberSaveable(habit?.id) { mutableStateOf(habit?.tinyAction.orEmpty()) }
    val valid = name.isNotBlank() && regularAction.isNotBlank() && tinyAction.isNotBlank()
    val id = habit?.id ?: rememberSaveable { Uuid.random().toString() }
    val zoneId = habit?.scheduleZoneId ?: TimeZone.currentSystemDefault().id

    AlertDialog(
        onDismissRequest = onClose,
        title = { Text(if (habit == null) "새 습관" else "습관 편집") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(HABIT_NAME_LIMIT) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("습관 이름") },
                    placeholder = { Text("독서") },
                    singleLine = true,
                    enabled = !saving,
                )
                OutlinedTextField(
                    value = regularAction,
                    onValueChange = { regularAction = it.take(HABIT_ACTION_LIMIT) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("평소 행동") },
                    placeholder = { Text("책 10쪽 읽기") },
                    singleLine = true,
                    enabled = !saving,
                )
                OutlinedTextField(
                    value = tinyAction,
                    onValueChange = { tinyAction = it.take(HABIT_ACTION_LIMIT) },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("작은 행동") },
                    placeholder = { Text("책 1쪽 읽기") },
                    singleLine = true,
                    enabled = !saving,
                )
                Text("놓친 다음 날에는 작은 행동을 먼저 보여줘요.", color = InkMuted, style = MaterialTheme.typography.bodyMedium)
                error?.let { Text(it, color = ErrorRed, style = MaterialTheme.typography.bodyMedium) }
                if (onArchive != null) {
                    TextButton(onClick = onArchive, enabled = !saving, modifier = Modifier.heightIn(min = 48.dp)) {
                        Text("보관하기", color = ErrorRed)
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(HabitChange.Save(id, name.trim(), regularAction.trim(), tinyAction.trim(), zoneId)) },
                enabled = valid && !saving,
                shape = RoundedCornerShape(9.dp),
            ) { Text(if (saving) "저장 중" else "저장") }
        },
        dismissButton = { TextButton(onClick = onClose, enabled = !saving) { Text("닫기") } },
    )
}

@Composable
private fun HabitUnavailable(modifier: Modifier, error: String?, onReload: () -> Unit) {
    Column(
        modifier.fillMaxSize().padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text(error ?: "습관을 불러오지 못했어요.", color = if (error == null) InkMuted else ErrorRed)
        Spacer(Modifier.height(12.dp))
        OutlinedButton(onClick = onReload, modifier = Modifier.heightIn(min = 48.dp)) { Text("다시 불러오기") }
    }
}

@Composable
private fun HabitEmpty(modifier: Modifier) {
    Column(
        modifier.fillMaxSize().padding(28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Text("첫 습관을 만들어 보세요.", color = Ink, style = MaterialTheme.typography.titleMedium)
        Spacer(Modifier.height(6.dp))
        Text("평소 행동과 부담 없는 작은 행동을 함께 정해요.", color = InkMuted, style = MaterialTheme.typography.bodyMedium)
    }
}
