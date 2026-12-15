package dev.stint.app

import android.Manifest
import android.app.Application
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.setValue
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import androidx.core.view.WindowCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import androidx.window.layout.FoldingFeature
import androidx.window.layout.WindowInfoTracker
import dev.stint.app.ui.FoldPosture
import dev.stint.app.ui.StintApp
import dev.stint.app.updates.AndroidAppUpdater
import dev.stint.app.updates.AndroidUpdateSection
import dev.stint.shared.TimerStatus
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import kotlinx.serialization.json.Json

class MainActivity : ComponentActivity() {
    // 화면 회전·접힘 전환으로 Activity가 다시 만들어져도 Application의 컨트롤러는 그대로 쓴다.
    private val viewModel: StintViewModel by viewModels()
    private val controller get() = viewModel.controller
    private lateinit var habitRecoveryStore: HabitRecoveryStore
    private lateinit var habitRecoveryCoordinator: HabitRecoveryCoordinator
    private var enableHabitRecoveryAfterPermission = false
    private var habitRecoveryEnabled by mutableStateOf(false)
    private var habitNotificationsAllowed by mutableStateOf(false)
    private var habitDestinationId by mutableStateOf<String?>(null)
    private val notificationPermission = registerForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) { granted ->
        if (granted) startTimerStatus()
        habitNotificationsAllowed = canPostHabitRecoveryNotifications(this)
        if (granted && enableHabitRecoveryAfterPermission) {
            habitRecoveryStore.setEnabled(true)
            habitRecoveryEnabled = true
            reconcileHabitRecoverySchedule(this)
        }
        enableHabitRecoveryAfterPermission = false
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        habitRecoveryStore = HabitRecoveryStore(this)
        habitRecoveryCoordinator = HabitRecoveryCoordinator(this)
        habitRecoveryEnabled = habitRecoveryStore.enabled()
        habitNotificationsAllowed = canPostHabitRecoveryNotifications(this)
        acceptHabitDestination(intent)
        if (Build.VERSION.SDK_INT >= 35) {
            // Both app backgrounds are light beneath the Android edge-to-edge status bar.
            WindowCompat.getInsetsController(window, window.decorView).isAppearanceLightStatusBars = true
        }
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                controller.state.map { it.snapshot?.timer?.status?.let { status -> status != TimerStatus.IDLE } == true }
                    .distinctUntilChanged().collect { active -> if (active) startTimerStatus() }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                controller.state.collect(habitRecoveryCoordinator::update)
            }
        }
        val windowInfoTracker = WindowInfoTracker.getOrCreate(this)
        setContent {
            // 폴더블 자세는 서버 상태가 아니라 현재 창의 물리 배치이므로 기기에서만 관찰한다.
            val foldPosture by produceState(FoldPosture(), windowInfoTracker) {
                windowInfoTracker.windowLayoutInfo(this@MainActivity).collect { layoutInfo ->
                    value = layoutInfo.displayFeatures
                        .filterIsInstance<FoldingFeature>()
                        .firstOrNull()
                        .toFoldPosture(resources.displayMetrics.density)
                }
            }
            StintApp(controller, foldPosture, appSettingsContent = {
                HabitRecoverySettings(
                    enabled = habitRecoveryEnabled,
                    notificationsAllowed = habitNotificationsAllowed,
                    onEnabledChange = ::onHabitRecoverySettingChanged,
                )
                Spacer(Modifier.height(24.dp))
                AndroidUpdateSection(viewModel.updater, BuildConfig.VERSION_NAME)
            }, onTestNotification = {
                if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) {
                    "시스템 설정에서 Stint 알림을 허용해 주세요."
                } else {
                    val manager = getSystemService(android.content.Context.NOTIFICATION_SERVICE) as android.app.NotificationManager
                    ensureCompletionChannel(manager)
                    manager.notify(1203, buildCompletionNotification(this@MainActivity,
                        dev.stint.app.client.TimerCompletionEvent(
                            key = "preview", phase = dev.stint.shared.TimerPhase.FOCUS, subjectName = "",
                            title = "알림 테스트", body = "집중과 휴식이 끝나면 이렇게 알려드려요.",
                        )))
                    "테스트 알림을 보냈어요. 무음·방해 금지 설정에 따라 소리가 나지 않을 수 있어요."
                }
            }, habitDestinationId = habitDestinationId, onHabitDestinationConsumed = {
                habitDestinationId = null
            })
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        acceptHabitDestination(intent)
    }

    override fun onResume() {
        super.onResume()
        startTimerStatus()
        habitRecoveryEnabled = habitRecoveryStore.enabled()
        habitNotificationsAllowed = canPostHabitRecoveryNotifications(this)
        reconcileHabitRecoverySchedule(this)
    }

    private fun onHabitRecoverySettingChanged(enabled: Boolean) {
        if (!enabled) {
            enableHabitRecoveryAfterPermission = false
            habitRecoveryStore.setEnabled(false)
            habitRecoveryEnabled = false
            reconcileHabitRecoverySchedule(this)
            return
        }
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            enableHabitRecoveryAfterPermission = true
            notificationPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
            return
        }
        habitRecoveryStore.setEnabled(true)
        habitRecoveryEnabled = true
        habitNotificationsAllowed = canPostHabitRecoveryNotifications(this)
        reconcileHabitRecoverySchedule(this)
    }

    private fun acceptHabitDestination(intent: Intent?) {
        if (intent?.action == ACTION_OPEN_HABIT) {
            habitDestinationId = intent.getStringExtra(EXTRA_HABIT_ID)
        }
    }

    private fun startTimerStatus() {
        // 진행 중 타이머가 없으면 foreground service를 띄우지 않아 상시 알림과 배터리 비용을 피한다.
        if (controller.state.value.snapshot?.timer?.status?.let { it != TimerStatus.IDLE } != true) return
        if (Build.VERSION.SDK_INT >= 33 && checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return
        try {
            startForegroundService(Intent(this, TimerStatusService::class.java))
        } catch (_: IllegalStateException) {
            // A concurrent transition to the background may revoke the foreground-start exemption.
        }
    }
}

class StintViewModel(application: Application) : AndroidViewModel(application) {
    val controller get() = (getApplication<Application>() as StintApplication).controller
    internal val updater = AndroidAppUpdater(BuildConfig.VERSION_CODE.toLong(), BuildConfig.VERSION_NAME)
}

internal data class FoldFeatureGeometry(
    val halfOpened: Boolean,
    val horizontal: Boolean,
    val separating: Boolean,
    val leftPx: Int,
    val topPx: Int,
    val widthPx: Int,
    val heightPx: Int,
)

internal fun mapFoldPosture(feature: FoldFeatureGeometry?, density: Float): FoldPosture {
    if (feature == null) return FoldPosture()
    val safeDensity = density.takeIf { it > 0f } ?: 1f
    return FoldPosture(
        isTabletop = feature.halfOpened && feature.horizontal,
        // A vertical feature exists only on the inner display. FLAT still identifies Fold's two work areas.
        isBook = !feature.horizontal,
        hingeLeftDp = feature.leftPx / safeDensity,
        hingeTopDp = feature.topPx / safeDensity,
        hingeWidthDp = feature.widthPx / safeDensity,
        hingeHeightDp = feature.heightPx / safeDensity,
    )
}

private fun FoldingFeature?.toFoldPosture(density: Float): FoldPosture {
    if (this == null) return mapFoldPosture(null, density)
    return mapFoldPosture(FoldFeatureGeometry(
        halfOpened = state == FoldingFeature.State.HALF_OPENED,
        horizontal = orientation == FoldingFeature.Orientation.HORIZONTAL,
        separating = isSeparating,
        leftPx = bounds.left,
        topPx = bounds.top,
        widthPx = bounds.width(),
        heightPx = bounds.height(),
    ), density)
}

internal fun androidHttpClient(): HttpClient = HttpClient(OkHttp) {
    expectSuccess = false
    install(ContentNegotiation) {
        json(Json { ignoreUnknownKeys = true; explicitNulls = false })
    }
    install(WebSockets)
    install(HttpTimeout) {
        requestTimeoutMillis = 10_000
        connectTimeoutMillis = 7_000
        socketTimeoutMillis = 20_000
    }
}
