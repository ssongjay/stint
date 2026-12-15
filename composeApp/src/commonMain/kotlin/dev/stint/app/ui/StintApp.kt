package dev.stint.app.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.runtime.setValue
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import dev.stint.shared.AppBackground
import dev.stint.shared.ClientController
import dev.stint.shared.ClientState
import dev.stint.shared.ConnectionStatus
import dev.stint.shared.Subject
import kotlinx.coroutines.delay
import kotlin.time.TimeSource

private enum class MainTab(val title: String) {
    PLAN("계획"), FOCUS("집중"), HABIT("습관"), JOURNAL("기록"), RECORDS("통계"),
}
internal enum class SidePanel { NONE, SUBJECT, TIME, SETTINGS }

/**
 * Folding feature bounds in density-independent pixels, relative to the application window.
 * Responsive content measures its own position in that window before reserving the hinge gap.
 */
data class FoldPosture(
    val isTabletop: Boolean = false,
    val isBook: Boolean = false,
    val hingeLeftDp: Float = 0f,
    val hingeTopDp: Float = 0f,
    val hingeWidthDp: Float = 0f,
    val hingeHeightDp: Float = 0f,
)

@Composable
fun StintApp(
    controller: ClientController,
    foldPosture: FoldPosture = FoldPosture(),
    onTestNotification: (suspend () -> String)? = null,
    selectedSubjectId: String? = null,
    onSelectSubject: ((String) -> Unit)? = null,
    appSettingsContent: (@Composable () -> Unit)? = null,
    habitDestinationId: String? = null,
    onHabitDestinationConsumed: () -> Unit = {},
) {
    // Compose 화면의 유일한 서버 상태 입력. 재구성은 이 StateFlow 변화에서 시작한다.
    val state by controller.state.collectAsState()

    WorkbenchTheme(background = state.background) {
        Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
            if (state.connection == ConnectionStatus.SETUP || state.settings.baseUrl.isBlank()) {
                ConnectionSetup(
                    initialUrl = state.settings.baseUrl,
                    initialToken = state.settings.token,
                    isConnecting = state.connection == ConnectionStatus.CONNECTING,
                    message = state.message,
                    onConnect = controller::configure,
                    onDismissMessage = controller::dismissMessage,
                )
            } else {
                Workbench(
                    controller = controller,
                    state = state,
                    foldPosture = foldPosture,
                    onTestNotification = onTestNotification,
                    externalSelectedSubjectId = selectedSubjectId,
                    onSelectSubject = onSelectSubject,
                    appSettingsContent = appSettingsContent,
                    habitDestinationId = habitDestinationId,
                    onHabitDestinationConsumed = onHabitDestinationConsumed,
                )
            }
        }
    }
}

@Composable
private fun Workbench(
    controller: ClientController,
    state: ClientState,
    foldPosture: FoldPosture,
    onTestNotification: (suspend () -> String)?,
    externalSelectedSubjectId: String?,
    onSelectSubject: ((String) -> Unit)?,
    appSettingsContent: (@Composable () -> Unit)?,
    habitDestinationId: String?,
    onHabitDestinationConsumed: () -> Unit,
) {
    // 탭·열린 패널·주제 선택은 화면 탐색 상태이며 서버 도메인 상태와 분리해 둔다.
    var tabName by rememberSaveable { mutableStateOf(MainTab.FOCUS.name) }
    var tabVisit by remember { mutableIntStateOf(0) }
    var panelName by rememberSaveable { mutableStateOf(SidePanel.NONE.name) }
    var localSelectedSubjectId by rememberSaveable { mutableStateOf<String?>(null) }
    var recordSubjectId by rememberSaveable { mutableStateOf<String?>(null) }
    var editingSubjectId by rememberSaveable { mutableStateOf<String?>(null) }
    var highlightedHabitId by rememberSaveable { mutableStateOf<String?>(null) }
    var tickNow by remember { mutableLongStateOf(state.serverNowEpochMs) }

    val tab = MainTab.entries.firstOrNull { it.name == tabName } ?: MainTab.FOCUS
    val panel = SidePanel.entries.firstOrNull { it.name == panelName } ?: SidePanel.NONE
    val closePanel = {
        panelName = SidePanel.NONE.name
        editingSubjectId = null
    }
    ScreenBackHandler(enabled = panel != SidePanel.NONE, onBack = closePanel)

    val subjects = state.snapshot?.subjects.orEmpty().filterNot { it.archived }
    val draftSubjectId = if (onSelectSubject != null) externalSelectedSubjectId else localSelectedSubjectId
    val selectedSubjectId = state.snapshot?.let { nextFocusSubjectChoice(it.subjects, it.timer, draftSubjectId)?.id }
    val timerSubjectId = state.snapshot?.let { focusSubjectChoice(it.subjects, it.timer, draftSubjectId)?.id }
    val recordFilterSubjectId = subjects.firstOrNull { it.id == recordSubjectId }?.id
        ?: subjects.firstOrNull { it.id == timerSubjectId }?.id
        ?: subjects.firstOrNull()?.id
    val selectSubject: (String) -> Unit = { id ->
        if (onSelectSubject != null) onSelectSubject(id) else localSelectedSubjectId = id
    }
    LaunchedEffect(habitDestinationId) {
        if (habitDestinationId != null) {
            highlightedHabitId = habitDestinationId
            tabName = MainTab.HABIT.name
            panelName = SidePanel.NONE.name
            onHabitDestinationConsumed()
        }
    }
    // 서버 시각을 받은 뒤에는 단조 시계로 보간해 네트워크 요청 없이 숫자를 갱신한다.
    LaunchedEffect(state.serverNowEpochMs) {
        val base = state.serverNowEpochMs
        val mark = TimeSource.Monotonic.markNow()
        while (true) {
            tickNow = base + mark.elapsedNow().inWholeMilliseconds
            delay(250)
        }
    }

    BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        // 동일한 상태와 동작을 유지한 채 배치만 넓은 작업대/단일 열로 갈라진다.
        val wide = maxWidth >= 840.dp
        Column(Modifier.fillMaxSize()) {
            WorkbenchHeader(
                tab = tab,
                state = state,
                onTab = {
                    if (it == tab) tabVisit++
                    tabName = it.name
                    panelName = SidePanel.NONE.name
                },
                onRefresh = controller::refresh,
                onSettings = {
                    panelName = (if (panel == SidePanel.SETTINGS) SidePanel.NONE else SidePanel.SETTINGS).name
                    editingSubjectId = null
                },
                onClosePanel = closePanel.takeIf { panel != SidePanel.NONE },
            )
            ThinRule()

            when {
                panel == SidePanel.SETTINGS -> AppSettingsPanel(
                    state = state,
                    onSave = controller::configure,
                    onBackground = controller::setBackground,
                    onRefresh = controller::refresh,
                    onTestNotification = onTestNotification,
                    onClose = closePanel,
                    appSettingsContent = appSettingsContent,
                )

                panel == SidePanel.SUBJECT -> SubjectEditor(
                    original = subjects.firstOrNull { it.id == editingSubjectId },
                    nowEpochMs = tickNow,
                    onSave = {
                        controller.saveSubject(it)
                        selectSubject(it.id)
                        panelName = SidePanel.NONE.name
                    },
                    onClose = closePanel,
                )

                panel == SidePanel.TIME -> {
                    val timeSubject = subjects.firstOrNull { it.id == timerSubjectId }
                    TimeSettingsPanel(
                        state = state,
                        subject = timeSubject,
                        nowEpochMs = tickNow,
                        onPause = controller::pause,
                        onSaveCurrent = { controller.setTimerDuration(it, state.snapshot?.revision) },
                        onSaveDefaults = controller::saveSubject,
                        onClose = closePanel,
                    )
                }

                tab == MainTab.FOCUS -> FocusTab(
                    controller = controller,
                    state = state,
                    nowEpochMs = tickNow,
                    selectedSubjectId = selectedSubjectId,
                    onSelectSubject = selectSubject,
                    onAddSubject = {
                        editingSubjectId = null
                        panelName = SidePanel.SUBJECT.name
                    },
                    onEditSubject = {
                        editingSubjectId = timerSubjectId
                        panelName = SidePanel.SUBJECT.name
                    },
                    onTimeSettings = { panelName = SidePanel.TIME.name },
                    wide = wide,
                    foldPosture = foldPosture,
                )

                tab == MainTab.PLAN -> PlanTab(
                    controller = controller,
                    state = state,
                    nowEpochMs = tickNow,
                    foldPosture = foldPosture,
                    tabVisit = tabVisit,
                )

                tab == MainTab.HABIT -> HabitTab(
                    controller = controller,
                    state = state,
                    nowEpochMs = tickNow,
                    foldPosture = foldPosture,
                    tabVisit = tabVisit,
                    highlightedHabitId = highlightedHabitId,
                    onHighlightConsumed = { highlightedHabitId = null },
                )

                tab == MainTab.JOURNAL -> JournalTab(
                    controller = controller,
                    state = state,
                    nowEpochMs = tickNow,
                    foldPosture = foldPosture,
                    tabVisit = tabVisit,
                )

                else -> StatisticsTab(
                    controller = controller,
                    state = state,
                    nowEpochMs = tickNow,
                    selectedSubjectId = recordFilterSubjectId,
                    onSelectSubject = { recordSubjectId = it },
                    wide = wide,
                    foldPosture = foldPosture,
                )
            }
        }

        state.message?.let { message ->
            Row(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(18.dp)
                    .clip(RoundedCornerShape(10.dp))
                    .background(Ink)
                    .padding(start = 18.dp, top = 12.dp, bottom = 12.dp, end = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(message, color = PaperRaised, style = MaterialTheme.typography.bodyMedium)
                TextButton(onClick = controller::dismissMessage) { Text("닫기", color = PaperRaised) }
            }
        }
    }
}

@Composable
private fun WorkbenchHeader(
    tab: MainTab,
    state: ClientState,
    onTab: (MainTab) -> Unit,
    onRefresh: () -> Unit,
    onSettings: () -> Unit,
    onClosePanel: (() -> Unit)?,
) {
    BoxWithConstraints(Modifier.fillMaxWidth()) {
        val compact = maxWidth < 760.dp
        Row(
            modifier = Modifier.fillMaxWidth().height(if (compact) 64.dp else 72.dp)
                .padding(horizontal = if (compact) 8.dp else 24.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!compact) {
                Canvas(Modifier.size(15.dp)) { drawCircle(Clay) }
                Spacer(Modifier.width(10.dp))
                Text("STINT", color = Ink, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                Spacer(Modifier.width(32.dp))
            }
            MainTab.entries.forEach { item ->
                HeaderTab(item.title, tab == item, compact) { onTab(item) }
            }
            if (compact) {
                Spacer(Modifier.weight(1f))
                if (onClosePanel != null) {
                    ScreenCloseButton("설정 패널 닫기", onClosePanel)
                } else {
                    CompactSettingsButton(state.connection, onSettings)
                }
            } else {
                Box(Modifier.weight(1f), contentAlignment = Alignment.CenterEnd) {
                    ConnectionBadge(
                        state.connection,
                        state.snapshot?.timer?.controllingDeviceName,
                        compact = false,
                        showLabel = true,
                        onClick = onSettings,
                    )
                }
                if (onClosePanel != null) {
                    ScreenCloseButton("설정 패널 닫기", onClosePanel)
                } else {
                    TextButton(onClick = onRefresh, enabled = !state.working) {
                        Text("새로고침", style = MaterialTheme.typography.labelMedium)
                    }
                    AppSettingsButton(onSettings)
                }
            }
        }
    }
}

@Composable
private fun CompactSettingsButton(status: ConnectionStatus, onClick: () -> Unit) {
    val (color, label) = when (status) {
        ConnectionStatus.CONNECTED -> Forest to "동기화됨"
        ConnectionStatus.CONNECTING -> Clay to "연결 중"
        ConnectionStatus.OFFLINE -> InkMuted to "오프라인"
        ConnectionStatus.SETUP -> InkMuted to "연결 설정"
    }
    Box(
        Modifier.size(48.dp).semantics { contentDescription = "설정 · $label" },
        contentAlignment = Alignment.Center,
    ) {
        AppSettingsButton(onClick)
        Canvas(Modifier.align(Alignment.TopEnd).padding(top = 8.dp, end = 7.dp).size(8.dp)) { drawCircle(color) }
    }
}

@Composable
private fun HeaderTab(label: String, selected: Boolean, compact: Boolean, onClick: () -> Unit) {
    Box(
        Modifier
            .width(if (compact) 48.dp else 84.dp)
            .height(if (compact) 64.dp else 72.dp)
            .selectable(selected = selected, role = Role.Tab, onClick = onClick)
            .padding(horizontal = if (compact) 9.dp else 14.dp),
        contentAlignment = Alignment.Center,
    ) {
        Text(
            label,
            color = if (selected) Ink else InkMuted,
            style = MaterialTheme.typography.labelLarge,
        )
        if (selected) Box(Modifier.align(Alignment.BottomCenter).fillMaxWidth().height(2.dp).background(Clay))
    }
}

@Composable
private fun ConnectionBadge(
    status: ConnectionStatus,
    deviceName: String?,
    compact: Boolean,
    showLabel: Boolean,
    onClick: () -> Unit,
) {
    val (color, label) = when (status) {
        ConnectionStatus.CONNECTED -> Forest to (deviceName?.let { "$it · 동기화됨" } ?: "동기화됨")
        ConnectionStatus.CONNECTING -> Clay to "연결 중"
        ConnectionStatus.OFFLINE -> InkMuted to "오프라인"
        ConnectionStatus.SETUP -> InkMuted to "연결 설정"
    }
    Row(
        Modifier
            .widthIn(max = if (compact) 88.dp else 180.dp)
            .heightIn(min = 48.dp)
            .clip(RoundedCornerShape(50))
            .clickable(role = Role.Button, onClick = onClick)
            .then(if (showLabel) Modifier else Modifier.width(48.dp).semantics { contentDescription = label })
            .padding(horizontal = if (compact) 8.dp else 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = if (showLabel) Arrangement.Start else Arrangement.Center,
    ) {
        Canvas(Modifier.size(8.dp)) { drawCircle(color) }
        if (showLabel) {
            Spacer(Modifier.width(7.dp))
            Text(
                if (compact && status == ConnectionStatus.CONNECTED) "연결" else label,
                modifier = Modifier.weight(1f, fill = false),
                color = InkMuted,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun ConnectionSetup(
    initialUrl: String,
    initialToken: String,
    isConnecting: Boolean,
    message: String?,
    onConnect: (String, String) -> Unit,
    onDismissMessage: () -> Unit,
) {
    var url by remember(initialUrl) { mutableStateOf(initialUrl) }
    var token by remember(initialToken) { mutableStateOf(initialToken) }
    var localError by remember { mutableStateOf<String?>(null) }

    BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing)) {
        val compact = maxWidth < 700.dp
        Row(Modifier.fillMaxSize()) {
            if (!compact) {
                Column(
                    Modifier.weight(0.85f).fillMaxHeight().background(Ink).padding(52.dp),
                    verticalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text("STINT", color = Paper, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Column {
                        Text("집중은 기기를\n옮겨도 이어져야 하니까.", color = PaperRaised, style = MaterialTheme.typography.headlineLarge)
                        Spacer(Modifier.height(22.dp))
                        Text("Mac에서 시작하고 Android에서 이어 보세요.", color = PaperDeep, style = MaterialTheme.typography.bodyLarge)
                    }
                    Text("개인 연결 · iCloud 없이", color = Rule, style = MaterialTheme.typography.labelMedium)
                }
            }
            Column(
                Modifier.weight(1f).fillMaxHeight().verticalScroll(rememberScrollState()).padding(if (compact) 28.dp else 56.dp),
                verticalArrangement = Arrangement.Center,
            ) {
                if (compact) {
                    Text("STINT", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.Bold)
                    Spacer(Modifier.height(48.dp))
                }
                Text("작업대 연결", style = MaterialTheme.typography.headlineMedium, color = Ink)
                Spacer(Modifier.height(8.dp))
                Text("같은 서버 주소와 연결 키를 두 기기에 입력하세요.", color = InkMuted, style = MaterialTheme.typography.bodyMedium)
                Spacer(Modifier.height(30.dp))
                OutlinedTextField(
                    value = url,
                    onValueChange = { url = it; localError = null },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("서버 주소") },
                    placeholder = { Text("https://focus.example.com") },
                    singleLine = true,
                )
                Spacer(Modifier.height(14.dp))
                OutlinedTextField(
                    value = token,
                    onValueChange = { token = it; localError = null },
                    modifier = Modifier.fillMaxWidth(),
                    label = { Text("개인 연결 키") },
                    visualTransformation = PasswordVisualTransformation(),
                    singleLine = true,
                )
                val error = localError ?: message
                if (error != null) {
                    Spacer(Modifier.height(12.dp))
                    Text(error, color = ErrorRed, style = MaterialTheme.typography.bodyMedium)
                }
                Spacer(Modifier.height(24.dp))
                Button(
                    onClick = {
                        val normalized = url.trim().trimEnd('/')
                        if (!normalized.startsWith("https://") && !normalized.startsWith("http://")) {
                            localError = "http:// 또는 https://로 시작하는 주소를 입력해 주세요."
                        } else if (token.isBlank()) {
                            localError = "연결 키를 입력해 주세요."
                        } else {
                            onDismissMessage()
                            onConnect(normalized, token.trim())
                        }
                    },
                    modifier = Modifier.fillMaxWidth().height(52.dp),
                    enabled = !isConnecting,
                    shape = RoundedCornerShape(8.dp),
                ) { Text(if (isConnecting) "연결하는 중" else "연결하기") }
                Spacer(Modifier.height(16.dp))
                Text("연결 키는 이 기기에만 저장돼요.", color = InkMuted, style = MaterialTheme.typography.labelSmall)
            }
        }
    }
}

@Composable
@Suppress("DEPRECATION")
private fun AppSettingsPanel(
    state: ClientState,
    onSave: (String, String) -> Unit,
    onBackground: (AppBackground) -> Unit,
    onRefresh: () -> Unit,
    onClose: () -> Unit,
    onTestNotification: (suspend () -> String)?,
    appSettingsContent: (@Composable () -> Unit)?,
) {
    val scope = rememberCoroutineScope()
    var notificationMessage by remember { mutableStateOf<String?>(null) }
    var testingNotification by remember { mutableStateOf(false) }
    var url by remember(state.settings.baseUrl) { mutableStateOf(state.settings.baseUrl) }
    var token by remember(state.settings.token) { mutableStateOf(state.settings.token) }
    var copiedMessage by remember { mutableStateOf<String?>(null) }
    val clipboard = LocalClipboardManager.current
    LaunchedEffect(copiedMessage) {
        if (copiedMessage != null) {
            delay(2_500)
            copiedMessage = null
        }
    }
    Column(
        Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(horizontal = 24.dp, vertical = 28.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(Modifier.fillMaxWidth().widthIn(max = 620.dp)) {
            Text("설정", style = MaterialTheme.typography.headlineMedium)
            Spacer(Modifier.height(22.dp))
            BackgroundSettings(state.background, onBackground)
            Spacer(Modifier.height(24.dp))
            ThinRule()
            Spacer(Modifier.height(18.dp))
            if (appSettingsContent != null) {
                appSettingsContent()
                Spacer(Modifier.height(24.dp))
                ThinRule()
                Spacer(Modifier.height(18.dp))
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text("서버 연결", modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                TextButton(onClick = onRefresh, enabled = !state.working) { Text("새로고침") }
            }
            Spacer(Modifier.height(10.dp))
            Text("서버를 바꾸면 새 스냅샷을 받아와요. 진행 중인 조작은 먼저 끝내는 편이 안전해요.", color = InkMuted)
            Spacer(Modifier.height(28.dp))
            OutlinedTextField(url, { url = it }, Modifier.fillMaxWidth(), label = { Text("서버 주소") }, singleLine = true)
            Spacer(Modifier.height(14.dp))
            OutlinedTextField(token, { token = it }, Modifier.fillMaxWidth(), label = { Text("개인 연결 키") }, visualTransformation = PasswordVisualTransformation(), singleLine = true)
            Spacer(Modifier.height(22.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Button(onClick = { onSave(url.trim().trimEnd('/'), token.trim()) }, shape = RoundedCornerShape(8.dp)) { Text("저장하고 연결") }
                OutlinedButton(onClick = onClose, shape = RoundedCornerShape(8.dp)) { Text("돌아가기") }
            }
            Spacer(Modifier.height(36.dp))
            ThinRule()
            Spacer(Modifier.height(18.dp))
            Text("이 기기", style = MaterialTheme.typography.labelMedium, color = InkMuted)
            Text(state.settings.deviceName.ifBlank { "이름 없음" }, style = MaterialTheme.typography.titleMedium)
            Text(state.settings.deviceId, style = MaterialTheme.typography.labelSmall, color = InkMuted)
            Spacer(Modifier.height(24.dp))
            if (onTestNotification != null) {
                Text("종료 알림", style = MaterialTheme.typography.labelMedium, color = InkMuted)
                Spacer(Modifier.height(8.dp))
                Text("집중과 휴식이 끝나면 시스템 알림음으로 알려드려요.", style = MaterialTheme.typography.bodyMedium)
                TextButton(
                    enabled = !testingNotification,
                    onClick = {
                        scope.launch {
                            testingNotification = true
                            notificationMessage = runCatching { onTestNotification() }
                                .getOrDefault("알림을 보내지 못했어요. 시스템 알림 설정을 확인해 주세요.")
                            testingNotification = false
                        }
                    },
                ) { Text(if (testingNotification) "확인하는 중" else "알림 테스트") }
                notificationMessage?.let { Text(it, color = InkMuted, style = MaterialTheme.typography.bodySmall) }
                Spacer(Modifier.height(20.dp))
            }
            Text("다른 기기 연결", style = MaterialTheme.typography.labelMedium, color = InkMuted)
            Spacer(Modifier.height(8.dp))
            Text("새 기기에 같은 서버 주소와 연결 키를 붙여 넣으세요.", style = MaterialTheme.typography.bodyMedium)
            Spacer(Modifier.height(14.dp))
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                OutlinedButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(state.settings.baseUrl))
                        copiedMessage = "서버 주소를 복사했어요."
                    },
                    enabled = state.settings.baseUrl.isNotBlank(),
                    modifier = Modifier.heightIn(min = 48.dp),
                    shape = RoundedCornerShape(8.dp),
                ) { Text("서버 주소 복사") }
                OutlinedButton(
                    onClick = {
                        clipboard.setText(AnnotatedString(state.settings.token))
                        copiedMessage = "연결 키를 복사했어요."
                    },
                    enabled = state.settings.token.isNotBlank(),
                    modifier = Modifier.heightIn(min = 48.dp),
                    shape = RoundedCornerShape(8.dp),
                ) { Text("연결 키 복사") }
            }
            if (copiedMessage != null) {
                Spacer(Modifier.height(10.dp))
                Text(copiedMessage.orEmpty(), color = Forest, style = MaterialTheme.typography.labelMedium)
            }
        }
    }
}

@Composable
internal fun ThinRule(modifier: Modifier = Modifier) {
    Box(modifier.fillMaxWidth().height(1.dp).background(Rule.copy(alpha = 0.75f)))
}

@Composable
internal fun SectionEyebrow(text: String) {
    Text(text.uppercase(), color = Clay, style = MaterialTheme.typography.labelSmall, fontWeight = FontWeight.Bold)
}

@Composable
internal fun SubjectRail(
    subjects: List<Subject>,
    selectedId: String?,
    onSelect: (String) -> Unit,
    onAdd: (() -> Unit)? = null,
) {
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        subjects.forEach { subject ->
            val selected = subject.id == selectedId
            Row(
                Modifier
                    .clip(RoundedCornerShape(50))
                    .background(if (selected) Ink else Color.Transparent)
                    .border(1.dp, if (selected) Ink else Rule, RoundedCornerShape(50))
                    .selectable(selected, role = Role.RadioButton, onClick = { onSelect(subject.id) })
                    .heightIn(min = 48.dp)
                    .padding(horizontal = 14.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Canvas(Modifier.size(8.dp)) { drawCircle(parseSubjectColor(subject.colorHex)) }
                Spacer(Modifier.width(8.dp))
                Text(subject.name, color = if (selected) PaperRaised else Ink, style = MaterialTheme.typography.labelLarge)
            }
        }
        if (onAdd != null) {
            TextButton(onClick = onAdd, modifier = Modifier.height(48.dp)) { Text("+ 새 주제") }
        }
    }
}

internal fun parseSubjectColor(value: String): Color = runCatching {
    val normalized = value.removePrefix("#")
    Color(("FF$normalized").toLong(16))
}.getOrElse { Forest }
