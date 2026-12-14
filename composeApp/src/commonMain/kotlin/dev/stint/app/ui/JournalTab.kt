package dev.stint.app.ui

import androidx.compose.foundation.background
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
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalSoftwareKeyboardController
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.dp
import dev.stint.shared.ClientController
import dev.stint.shared.ClientState
import dev.stint.shared.ConnectionStatus
import dev.stint.shared.JOURNAL_SLOT_MINUTES
import dev.stint.shared.JournalChange
import dev.stint.shared.JournalDay
import dev.stint.shared.Observation
import dev.stint.shared.journalSlotStart
import kotlinx.datetime.DateTimeUnit
import kotlinx.datetime.LocalDate
import kotlinx.datetime.TimeZone
import kotlinx.datetime.minus
import kotlinx.datetime.plus
import kotlinx.datetime.toLocalDateTime
import kotlin.random.Random
import kotlin.time.ExperimentalTime
import kotlin.time.Instant

private data class ObservationEditorState(
    val id: String,
    val originalMinute: Int,
    val originalText: String,
    val isNew: Boolean,
    val date: String,
) {
    companion object {
        val Saver = listSaver<ObservationEditorState?, Any>(
            save = { editor -> editor?.let { listOf(it.id, it.originalMinute, it.originalText, it.isNew, it.date) }.orEmpty() },
            restore = { values ->
                values.takeIf { it.isNotEmpty() }?.let {
                    ObservationEditorState(
                        it[0] as String, it[1] as Int, it[2] as String, it[3] as Boolean,
                        it.getOrNull(4) as? String ?: "",
                    )
                }
            },
        )
    }
}

@OptIn(ExperimentalTime::class)
@Composable
internal fun JournalTab(
    controller: ClientController,
    state: ClientState,
    nowEpochMs: Long,
    foldPosture: FoldPosture,
    tabVisit: Int,
) {
    val timeZone = TimeZone.currentSystemDefault()
    val now = Instant.fromEpochMilliseconds(nowEpochMs).toLocalDateTime(timeZone)
    val today = now.date
    var browsedDate by remember(today, tabVisit) { mutableStateOf<LocalDate?>(null) }
    var editor by rememberSaveable(stateSaver = ObservationEditorState.Saver) { mutableStateOf<ObservationEditorState?>(null) }
    var editingMemo by remember { mutableStateOf<Pair<String, LocalDate>?>(null) }
    // Browsing follows today by default. A draft keeps its original date through midnight or recreation.
    val editorDate = editor?.date?.takeIf(String::isNotBlank)?.let(LocalDate::parse)
    val selectedDate = editorDate ?: editingMemo?.second ?: browsedDate ?: today
    val selectedDateText = selectedDate.toString()
    val journal = state.journal
    val displayedDay = journal.day?.takeIf { it.date == selectedDateText }
    val connected = state.connection == ConnectionStatus.CONNECTED

    LaunchedEffect(selectedDateText, timeZone.id) {
        controller.selectJournalDate(selectedDateText, timeZone.id)
    }
    DisposableEffect(controller, timeZone.id) {
        onDispose { controller.selectJournalDate(null, timeZone.id) }
    }

    fun openNewObservation(slotOverride: Int? = null) {
        val slot = slotOverride ?: journalSlotStart(now.hour, now.minute)
        editor = ObservationEditorState(
            id = "${nowEpochMs}-${Random.nextInt().toUInt()}",
            originalMinute = slot,
            originalText = "",
            isNew = true,
            date = selectedDateText,
        )
    }

    val changeDate: (LocalDate) -> Unit = { date ->
        browsedDate = date.takeUnless { it == today }
        editor = null
        editingMemo = null
    }

    val editObservation: (Observation) -> Unit = { observation ->
        editor = ObservationEditorState(
            observation.id, observation.minuteOfDay, observation.text, isNew = false, date = selectedDateText,
        )
    }
    val reorder: (JournalChange.ReorderSlot) -> Unit = {
        controller.saveJournalChange(selectedDateText, timeZone.id, it, displayedDay?.revision ?: 0)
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
        val header: @Composable (Modifier) -> Unit = { modifier ->
            JournalHeader(
                selectedDate = selectedDate,
                today = today,
                loading = journal.loading,
                canAdd = connected && displayedDay != null,
                onDate = changeDate,
                onAdd = { openNewObservation() },
                modifier = modifier,
            )
        }
        val content: @Composable (Modifier) -> Unit = { modifier ->
            JournalDayContent(
                day = displayedDay,
                state = state,
                timeZone = timeZone,
                editingMemoSessionId = editingMemo?.first,
                onEditMemo = { editingMemo = it to selectedDate },
                onCloseMemo = { editingMemo = null },
                onSaveMemo = { id, memo -> controller.saveMemo(id, memo); editingMemo = null },
                onEditObservation = editObservation,
                onAddObservation = ::openNewObservation,
                onReorder = reorder,
                onReload = { controller.selectJournalDate(selectedDateText, timeZone.id) },
                modifier = modifier,
            )
        }
        when {
            foldGeometry.validBook -> Row(Modifier.fillMaxSize()) {
                header(Modifier.width(foldGeometry.hingeLeftDp.dp).fillMaxHeight().padding(30.dp))
                Spacer(Modifier.width(foldPosture.hingeWidthDp.dp))
                content(Modifier.weight(1f).fillMaxHeight())
            }
            foldGeometry.validTabletop -> Column(Modifier.fillMaxSize()) {
                header(Modifier.fillMaxWidth().height(foldGeometry.hingeTopDp.dp).padding(horizontal = 20.dp, vertical = 18.dp))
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

    editor?.let { active ->
        ObservationEditorDialog(
            state = active,
            current = displayedDay?.observations?.firstOrNull { it.id == active.id },
            canWrite = connected && displayedDay != null,
            saving = journal.saving,
            error = journal.error,
            lastSavedChange = journal.lastSavedChange,
            onSave = { change ->
                controller.saveJournalChange(selectedDateText, timeZone.id, change, displayedDay?.revision ?: 0)
            },
            onDelete = { id ->
                controller.saveJournalChange(
                    selectedDateText, timeZone.id, JournalChange.DeleteObservation(id), displayedDay?.revision ?: 0,
                )
            },
            onClose = { editor = null },
        )
    }
}

@Composable
private fun JournalHeader(
    selectedDate: LocalDate,
    today: LocalDate,
    loading: Boolean,
    canAdd: Boolean,
    onDate: (LocalDate) -> Unit,
    onAdd: () -> Unit,
    modifier: Modifier,
) {
    Column(modifier) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column {
                SectionEyebrow("하루 기록")
                Spacer(Modifier.height(4.dp))
                Text("있었던 일과 감정", style = MaterialTheme.typography.headlineMedium)
            }
            Spacer(Modifier.weight(1f))
            Button(onClick = onAdd, enabled = canAdd, shape = RoundedCornerShape(8.dp)) { Text("+ 기록") }
        }
        Spacer(Modifier.height(18.dp))
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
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
            Spacer(Modifier.weight(1f))
            if (selectedDate != today) TextButton(onClick = { onDate(today) }) { Text("오늘") }
            if (loading) Text("불러오는 중", color = InkMuted, style = MaterialTheme.typography.labelMedium)
        }
    }
}

@Composable
private fun JournalDayContent(
    day: JournalDay?,
    state: ClientState,
    timeZone: TimeZone,
    editingMemoSessionId: String?,
    onEditMemo: (String) -> Unit,
    onCloseMemo: () -> Unit,
    onSaveMemo: (String, String) -> Unit,
    onEditObservation: (Observation) -> Unit,
    onAddObservation: (Int) -> Unit,
    onReorder: (JournalChange.ReorderSlot) -> Unit,
    onReload: () -> Unit,
    modifier: Modifier,
) {
    val canEdit = state.connection == ConnectionStatus.CONNECTED && !state.journal.saving
    Column(modifier.verticalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 24.dp)) {
        state.journal.error?.let { message ->
            Text(message, color = ErrorRed, style = MaterialTheme.typography.bodyMedium)
            TextButton(onClick = onReload, enabled = !state.journal.loading) { Text("다시 시도") }
            Spacer(Modifier.height(10.dp))
        }
        if (day == null) {
            Text("기록을 불러오지 못했어요.", color = InkMuted)
            if (!state.journal.loading && state.journal.error == null) TextButton(onClick = onReload) { Text("다시 시도") }
            return@Column
        }
        val slots = remember(day, timeZone) { journalSlots(day, timeZone) }
        if (slots.isEmpty()) {
            Text("아직 남긴 기록이 없어요.", style = MaterialTheme.typography.titleMedium)
            Spacer(Modifier.height(6.dp))
            Text("기억하고 싶은 일이 생기면 + 기록을 눌러 남겨 보세요.", color = InkMuted)
            return@Column
        }
        slots.forEachIndexed { slotIndex, slot ->
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(journalSlotLabel(slot.minuteOfDay), color = ForestDeep, style = MaterialTheme.typography.labelLarge)
                Spacer(Modifier.weight(1f))
                if (day.orders.any { it.minuteOfDay == slot.minuteOfDay && it.itemIds.size > 1 }) {
                    TextButton(
                        onClick = { onReorder(JournalChange.ReorderSlot(slot.minuteOfDay, emptyList())) },
                        enabled = canEdit,
                    ) { Text("시간순") }
                }
                TextButton(
                    onClick = { onAddObservation(slot.minuteOfDay) },
                    enabled = canEdit,
                    modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp).semantics {
                        contentDescription = "${journalSlotLabel(slot.minuteOfDay)} 구간에 기록 추가"
                    },
                ) { Text("+") }
            }
            Spacer(Modifier.height(8.dp))
            slot.items.forEachIndexed { index, item ->
                key(item.stableId) {
                    JournalItemRow(
                        item = item,
                        subjects = state.snapshot?.subjects.orEmpty(),
                        canEdit = canEdit,
                        editingMemo = item is JournalTimelineItem.Session && editingMemoSessionId == item.session.id,
                        recentMemos = state.snapshot?.recentMemos.orEmpty(),
                        onEditObservation = onEditObservation,
                        onEditMemo = onEditMemo,
                        onCloseMemo = onCloseMemo,
                        onSaveMemo = onSaveMemo,
                        onMove = { direction ->
                            val target = index + direction
                            if (target in slot.items.indices) {
                                val ids = slot.items.map { it.stableId }.toMutableList()
                                val moved = ids.removeAt(index)
                                ids.add(target, moved)
                                onReorder(JournalChange.ReorderSlot(slot.minuteOfDay, ids))
                            }
                        },
                        canMoveUp = index > 0,
                        canMoveDown = index < slot.items.lastIndex,
                    )
                    if (index != slot.items.lastIndex) ThinRule(Modifier.padding(vertical = 8.dp))
                }
            }
            if (slotIndex != slots.lastIndex) Spacer(Modifier.height(24.dp))
        }
    }
}

@Composable
private fun JournalItemRow(
    item: JournalTimelineItem,
    subjects: List<dev.stint.shared.Subject>,
    canEdit: Boolean,
    editingMemo: Boolean,
    recentMemos: List<String>,
    onEditObservation: (Observation) -> Unit,
    onEditMemo: (String) -> Unit,
    onCloseMemo: () -> Unit,
    onSaveMemo: (String, String) -> Unit,
    onMove: (Int) -> Unit,
    canMoveUp: Boolean,
    canMoveDown: Boolean,
) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
        Column(Modifier.weight(1f)) {
            when (item) {
                is JournalTimelineItem.Note -> {
                    Text("관찰", color = Clay, style = MaterialTheme.typography.labelMedium)
                    Spacer(Modifier.height(3.dp))
                    Text(item.observation.text, style = MaterialTheme.typography.bodyLarge)
                    TextButton(
                        onClick = { onEditObservation(item.observation) }, enabled = canEdit,
                        contentPadding = PaddingValues(horizontal = 0.dp),
                    ) { Text("수정") }
                }
                is JournalTimelineItem.Session -> {
                    val subject = subjects.firstOrNull { it.id == item.session.subjectId }
                    val start = formatLocalTime(item.session.startedAtEpochMs)
                    val end = formatLocalTime(item.session.endedAtEpochMs)
                    Text("집중 · $start–$end", color = Forest, style = MaterialTheme.typography.labelMedium)
                    Spacer(Modifier.height(3.dp))
                    Text(subject?.name ?: "보관된 주제", style = MaterialTheme.typography.titleMedium)
                    Text(formatDuration(item.session.durationSeconds), color = InkMuted, style = MaterialTheme.typography.bodyMedium)
                    if (editingMemo) {
                        Spacer(Modifier.height(8.dp))
                        MemoEditor(
                            sessionId = item.session.id,
                            initialMemo = item.session.memo,
                            recentMemos = recentMemos,
                            enabled = canEdit,
                            onSave = { onSaveMemo(item.session.id, it) },
                            onCancel = onCloseMemo,
                        )
                    } else {
                        if (item.session.memo.isNotBlank()) {
                            Spacer(Modifier.height(6.dp))
                            Text(item.session.memo, color = InkMuted, style = MaterialTheme.typography.bodyMedium)
                        }
                        TextButton(
                            onClick = { onEditMemo(item.session.id) }, enabled = canEdit,
                            contentPadding = PaddingValues(horizontal = 0.dp),
                        ) { Text(if (item.session.memo.isBlank()) "회고 쓰기" else "회고 수정") }
                    }
                }
            }
        }
        if (!editingMemo && (canMoveUp || canMoveDown)) {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                TextButton(
                    onClick = { onMove(-1) }, enabled = canEdit && canMoveUp,
                    modifier = Modifier.semantics { contentDescription = "기록을 위로 이동" },
                ) { Text("↑") }
                TextButton(
                    onClick = { onMove(1) }, enabled = canEdit && canMoveDown,
                    modifier = Modifier.semantics { contentDescription = "기록을 아래로 이동" },
                ) { Text("↓") }
            }
        }
    }
}

@Composable
private fun ObservationEditorDialog(
    state: ObservationEditorState,
    current: Observation?,
    canWrite: Boolean,
    saving: Boolean,
    error: String?,
    lastSavedChange: JournalChange?,
    onSave: (JournalChange.SaveObservation) -> Unit,
    onDelete: (String) -> Unit,
    onClose: () -> Unit,
) {
    var draft by rememberSaveable(state.id, stateSaver = TextFieldValue.Saver) {
        mutableStateOf(TextFieldValue(state.originalText, selection = TextRange(state.originalText.length)))
    }
    val text = draft.text
    var minute by rememberSaveable(state.id) { mutableStateOf(state.originalMinute) }
    var submitted by remember(state.id) { mutableStateOf<JournalChange?>(null) }
    var showDiscard by remember(state.id) { mutableStateOf(false) }
    var showDelete by remember(state.id) { mutableStateOf(false) }
    var changingTime by rememberSaveable(state.id) { mutableStateOf(false) }
    val focusRequester = remember(state.id) { FocusRequester() }
    val focusManager = LocalFocusManager.current
    val keyboard = LocalSoftwareKeyboardController.current
    val dirty = text != state.originalText || minute != state.originalMinute
    val originalMatches = current?.minuteOfDay == state.originalMinute && current.text == state.originalText
    val draftMatches = current?.minuteOfDay == minute && current.text == text.trim()
    val changedElsewhere = canWrite && !state.isNew && !originalMatches && !draftMatches
    val canSave = canWrite && !changedElsewhere && !saving

    LaunchedEffect(state.id) { focusRequester.requestFocus() }
    LaunchedEffect(lastSavedChange, submitted) {
        if (submitted != null && lastSavedChange == submitted) onClose()
    }

    fun requestClose() {
        when {
            saving -> Unit
            changingTime -> changingTime = false
            dirty -> showDiscard = true
            else -> onClose()
        }
    }

    AlertDialog(
        onDismissRequest = ::requestClose,
        title = {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(if (state.isNew) "기록 남기기" else "기록 수정", style = MaterialTheme.typography.titleLarge)
                Spacer(Modifier.weight(1f))
                ScreenCloseButton(
                    if (changingTime) "시간 선택 닫기" else "기록 편집 닫기",
                    ::requestClose,
                    enabled = !saving,
                )
            }
        },
        text = {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())) {
                OutlinedButton(
                    onClick = {
                        if (!changingTime) {
                            focusManager.clearFocus()
                            keyboard?.hide()
                        }
                        changingTime = !changingTime
                    },
                    enabled = !saving,
                    modifier = Modifier.semantics {
                        contentDescription = "기록 시간 ${journalSlotLabel(minute)} 변경"
                    },
                ) { Text(journalSlotLabel(minute)) }
                if (changingTime) {
                    Spacer(Modifier.height(8.dp))
                    TimeSlotPicker(minute) { minute = it }
                }
                Spacer(Modifier.height(14.dp))
                JournalSpellingField(
                    value = draft,
                    onValueChange = { draft = it },
                    onCorrection = { checked, issue, replacement ->
                        if (!saving) applySpellingSuggestion(draft, checked, issue, replacement)?.let { draft = it }
                    },
                    modifier = Modifier.focusRequester(focusRequester),
                    enabled = !saving,
                )
                if (error != null) {
                    Spacer(Modifier.height(8.dp))
                    Text(error, color = ErrorRed, style = MaterialTheme.typography.bodyMedium)
                }
                if (changedElsewhere) {
                    Spacer(Modifier.height(8.dp))
                    Text(
                        "다른 기기에서 이 기록이 바뀌었어요. 작성한 내용을 복사한 뒤 기록을 다시 열어 주세요.",
                        color = ErrorRed,
                        style = MaterialTheme.typography.bodyMedium,
                    )
                }
                if (!state.isNew) {
                    Spacer(Modifier.height(6.dp))
                    TextButton(onClick = { showDelete = true }, enabled = canSave) { Text("기록 삭제", color = ErrorRed) }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = {
                    val change = JournalChange.SaveObservation(state.id, minute, text.trim())
                    changingTime = false
                    submitted = change
                    onSave(change)
                },
                enabled = text.isNotBlank() && canSave,
            ) { Text(if (saving) "저장 중" else "저장") }
        },
        dismissButton = { OutlinedButton(onClick = ::requestClose, enabled = !saving) { Text("취소") } },
    )

    if (showDiscard) {
        AlertDialog(
            onDismissRequest = { showDiscard = false },
            title = { Text("작성 중인 기록을 닫을까요?") },
            text = { Text("저장하지 않은 내용이 있어요.") },
            confirmButton = { TextButton(onClick = onClose) { Text("버리고 닫기", color = ErrorRed) } },
            dismissButton = { TextButton(onClick = { showDiscard = false }) { Text("계속 작성") } },
        )
    }
    if (showDelete) {
        AlertDialog(
            onDismissRequest = { showDelete = false },
            title = { Text("이 기록을 삭제할까요?") },
            confirmButton = {
                TextButton(onClick = {
                    val change = JournalChange.DeleteObservation(state.id)
                    submitted = change
                    showDelete = false
                    onDelete(state.id)
                }, enabled = canSave) { Text("삭제", color = ErrorRed) }
            },
            dismissButton = { TextButton(onClick = { showDelete = false }) { Text("취소") } },
        )
    }
}

@Composable
private fun TimeSlotPicker(minuteOfDay: Int, onChange: (Int) -> Unit) {
    val hour = minuteOfDay / 60
    val minute = minuteOfDay % 60
    var chooseHour by remember { mutableStateOf(false) }
    val colors = MaterialTheme.colorScheme
    Column(Modifier.clip(RoundedCornerShape(8.dp)).background(colors.surfaceVariant).padding(8.dp)) {
        Box(Modifier.align(Alignment.CenterHorizontally)) {
            OutlinedButton(onClick = { chooseHour = true }) { Text("${hour}시 선택") }
            DropdownMenu(expanded = chooseHour, onDismissRequest = { chooseHour = false }, modifier = Modifier.heightIn(max = 280.dp)) {
                for (candidate in 0..23) {
                    DropdownMenuItem(text = { Text("${candidate}시") }, onClick = {
                        onChange(candidate * 60 + minute)
                        chooseHour = false
                    })
                }
            }
        }
        (0 until 60 step JOURNAL_SLOT_MINUTES).chunked(3).forEach { row ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
                row.forEach { minuteChoice ->
                    TextButton(
                        onClick = { onChange(hour * 60 + minuteChoice) },
                        colors = ButtonDefaults.textButtonColors(
                            containerColor = if (minuteChoice == minute) colors.surface else androidx.compose.ui.graphics.Color.Transparent,
                        ),
                        modifier = Modifier.semantics { contentDescription = "${minuteChoice}분 선택" },
                    ) { Text(minuteChoice.toString().padStart(2, '0')) }
                }
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(onClick = { onChange(adjustJournalMinute(minuteOfDay, -10)) }) { Text("− 10분") }
            TextButton(onClick = { onChange(adjustJournalMinute(minuteOfDay, 10)) }) { Text("+ 10분") }
        }
    }
}
