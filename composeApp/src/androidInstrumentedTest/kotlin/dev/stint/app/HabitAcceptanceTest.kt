package dev.stint.app

import android.Manifest
import android.graphics.Bitmap
import android.graphics.Canvas
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.view.PixelCopy
import android.view.accessibility.AccessibilityNodeInfo
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModelProvider
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import dev.stint.app.client.StintController
import dev.stint.shared.ConnectionSettings
import dev.stint.shared.ConnectionStatus
import dev.stint.shared.HabitChange
import dev.stint.shared.HabitDashboard
import java.io.File
import java.io.FileOutputStream
import java.util.ArrayDeque
import java.util.UUID
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith

/** Production Activity acceptance against the disposable loopback habit server. */
@RunWith(AndroidJUnit4::class)
class HabitAcceptanceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext
    private var scenario: ActivityScenario<MainActivity>? = null

    @Before
    fun requireExplicitIsolatedLoopbackOptIn() {
        assumeTrue(
            "Habit acceptance is opt-in because it writes disposable test data",
            argument(OPT_IN_ARGUMENT) == "true",
        )
        instrumentation.uiAutomation.executeShellCommand("cmd power wakeup").close()
        consumeIsolatedAcceptanceConfiguration()
        val settings = AndroidLocalStore(context).loadSettings()
        assertEquals("Habit acceptance must never target production", ISOLATED_BASE_URL, settings.baseUrl)
        assertTrue("The isolated test connection must have a token", settings.token.isNotBlank())
        if (Build.VERSION.SDK_INT >= 33) {
            instrumentation.uiAutomation.grantRuntimePermission(
                context.packageName,
                Manifest.permission.POST_NOTIFICATIONS,
            )
        }
    }

    @After
    fun closeProductionActivity() {
        scenario?.close()
        scenario = null
    }

    @Test
    fun newlyCreatedHabitRendersBothActionsAndARecoveryReadyCard() {
        val launched = launchConnectedProductionActivity()
        val controller = viewModel(launched).controller
        val suffix = UUID.randomUUID().toString().take(6)
        val habitName = "독서 $suffix"
        val regularAction = "10쪽 읽기"
        val tinyAction = "1쪽 읽기"
        var habitId: String? = null

        try {
            openHabitTab(controller)
            createHabit(habitName, regularAction, tinyAction)
            val dashboard = awaitHabits(controller) { current ->
                current.rows.any { it.habit.name == habitName && !it.habit.archived }
            }
            val row = dashboard.rows.single { it.habit.name == habitName }
            habitId = row.habit.id

            assertOwnDescription("$habitName 작은 행동 완료")
            assertOwnDescription("$habitName 평소 행동 완료")
            assertOwnText(habitName)
            assertOwnText(regularAction)
            assertOwnTextContaining(tinyAction)
            assertOwnText("오늘부터 시작")
            writePrivateWindowScreenshot(launched, "habit-tab")
        } finally {
            habitId?.let { archiveHabit(controller, it) }
        }
    }

    @Test
    fun tinyCompletionAdvancesTheCurrentStreakAndUndoRestoresIt() {
        val launched = launchConnectedProductionActivity()
        val controller = viewModel(launched).controller
        val suffix = UUID.randomUUID().toString().take(6)
        val habitName = "산책 $suffix"
        var habitId: String? = null

        try {
            openHabitTab(controller)
            createHabit(habitName, "20분 걷기", "신발 신고 나가기")
            val created = awaitHabits(controller) { dashboard ->
                dashboard.rows.any { it.habit.name == habitName && !it.habit.archived }
            }
            habitId = created.rows.single { it.habit.name == habitName }.habit.id

            clickExact("$habitName 작은 행동 완료")
            awaitHabits(controller) { dashboard ->
                dashboard.rows.singleOrNull { it.habit.id == habitId }
                    ?.let { it.currentStreakDays == 1 && it.completion != null } == true
            }
            assertOwnText("1일째 이어가는 중")
            assertOwnDescription("$habitName 오늘 완료 취소")

            clickExact("$habitName 오늘 완료 취소")
            awaitHabits(controller) { dashboard ->
                dashboard.rows.singleOrNull { it.habit.id == habitId }
                    ?.let { it.currentStreakDays == 0 && it.completion == null } == true
            }
            assertOwnDescription("$habitName 작은 행동 완료")
            assertOwnText("오늘부터 시작")
        } finally {
            habitId?.let { archiveHabit(controller, it) }
        }
    }

    @Test
    fun narrowHeaderKeepsEveryDestinationReachableWithoutOverlappingHitTargets() {
        val launched = launchConnectedProductionActivity()
        val controller = viewModel(launched).controller
        openHabitTab(controller)

        val expected = listOf("계획", "집중", "습관", "기록", "통계")
        val windowBounds = android.graphics.Rect().also {
            instrumentation.uiAutomation.rootInActiveWindow.getBoundsInScreen(it)
        }
        val density = context.resources.displayMetrics.density
        assertTrue(
            "This acceptance must run in the compact layout: ${windowBounds.width() / density}dp",
            windowBounds.width() / density < 600f,
        )
        val bounds = expected.map { label ->
            val node = awaitNavigationNode(label)
            assertTrue(
                "$label tab must be selected or expose a click action",
                node.isSelected || node.isClickable || node.actionList.any {
                    it.id == AccessibilityNodeInfo.ACTION_CLICK
                },
            )
            android.graphics.Rect().also(node::getBoundsInScreen)
        }
        val minimumPixels = (48f * density).toInt()
        bounds.forEachIndexed { index, rect ->
            assertTrue("${expected[index]} tab must remain at least 48dp wide: $rect", rect.width() >= minimumPixels)
            assertTrue("${expected[index]} tab must remain at least 48dp high: $rect", rect.height() >= minimumPixels)
        }
        bounds.zipWithNext().forEachIndexed { index, (left, right) ->
            assertTrue("${expected[index]} and ${expected[index + 1]} tabs must not overlap", left.right <= right.left)
        }
        writePrivateWindowScreenshot(launched, "habit-navigation-narrow")
    }

    private fun openHabitTab(controller: StintController) {
        clickExact("습관")
        awaitHabits(controller) { true }
    }

    private fun createHabit(name: String, regularAction: String, tinyAction: String) {
        clickExact("+ 새 습관")
        setEditableValue("습관 이름", name)
        setEditableValue("평소 행동", regularAction)
        setEditableValue("작은 행동", tinyAction)
        clickExact("저장")
    }

    private fun archiveHabit(controller: StintController, habitId: String) {
        val current = controller.state.value.habits.dashboard ?: return
        val row = current.rows.singleOrNull { it.habit.id == habitId } ?: return
        if (row.habit.archived) return
        controller.saveHabitChange(HabitChange.SetArchived(habitId, true), current.revision)
        awaitHabits(controller) { dashboard ->
            dashboard.revision > current.revision &&
                dashboard.rows.none { it.habit.id == habitId && !it.habit.archived }
        }
    }

    private fun launchConnectedProductionActivity(): ActivityScenario<MainActivity> {
        val launched = ActivityScenario.launch(MainActivity::class.java).also { scenario = it }
        launched.moveToState(Lifecycle.State.RESUMED)
        awaitOwnActivityWindow(launched)
        val controller = viewModel(launched).controller
        assertEquals(
            "The production controller must be isolated before UI interaction",
            ISOLATED_BASE_URL,
            controller.state.value.settings.baseUrl,
        )
        runBlocking {
            withTimeout(20_000L) {
                controller.state.first { state ->
                    state.settings.baseUrl == ISOLATED_BASE_URL &&
                        state.connection == ConnectionStatus.CONNECTED && state.snapshot != null
                }
            }
        }
        return launched
    }

    private fun viewModel(launched: ActivityScenario<MainActivity>): StintViewModel {
        val reference = AtomicReference<StintViewModel>()
        launched.onActivity { activity ->
            reference.set(ViewModelProvider(activity)[StintViewModel::class.java])
        }
        return checkNotNull(reference.get())
    }

    private fun awaitHabits(
        controller: StintController,
        predicate: (HabitDashboard) -> Boolean,
    ): HabitDashboard = runBlocking {
        try {
            withTimeout(20_000L) {
                controller.state.first { state ->
                    val habits = state.habits
                    state.settings.baseUrl == ISOLATED_BASE_URL && !habits.loading && !habits.saving &&
                        habits.error == null && habits.dashboard?.let(predicate) == true
                }.habits.dashboard ?: error("The habit dashboard is missing")
            }
        } catch (timeout: TimeoutCancellationException) {
            throw AssertionError(
                "Timed out waiting for habits; ${habitDiagnostics(controller)}; ${visibleLabels()}",
                timeout,
            )
        }
    }

    private fun setEditableValue(hint: String, value: String) {
        val field = waitForEditable(hint)
        val arguments = Bundle().apply {
            putCharSequence(AccessibilityNodeInfo.ACTION_ARGUMENT_SET_TEXT_CHARSEQUENCE, value)
        }
        assertTrue(
            "The habit field '$hint' must accept native accessibility text entry",
            field.performAction(AccessibilityNodeInfo.ACTION_SET_TEXT, arguments),
        )
        instrumentation.waitForIdleSync()
        waitUntil("habit field '$hint' value '$value'") {
            editableNodes().any { node -> node.text?.toString() == value }
        }
    }

    private fun waitForEditable(hint: String): AccessibilityNodeInfo {
        var result: AccessibilityNodeInfo? = null
        waitUntil("habit field '$hint'") {
            val nodes = ownAccessibilityTree()
            result = nodes.firstOrNull { node ->
                node.text?.toString() == hint || node.hintText?.toString() == hint ||
                    node.contentDescription?.toString() == hint
            }?.let { label ->
                generateSequence(label) { it.parent }.firstOrNull(::isEditable)
            }
            result != null
        }
        return checkNotNull(result)
    }

    private fun editableNodes(): List<AccessibilityNodeInfo> = ownAccessibilityTree().filter(::isEditable)

    private fun isEditable(node: AccessibilityNodeInfo): Boolean =
        node.isEditable || node.actionList.any { it.id == AccessibilityNodeInfo.ACTION_SET_TEXT }

    private fun clickExact(label: String) {
        var clicked = false
        var reachedListStart = false
        waitUntil("clickable habit control '$label'", 12_000L) {
            val target = ownAccessibilityTree().firstOrNull { node ->
                node.text?.toString() == label || node.contentDescription?.toString() == label
            }
            val clickable = generateSequence(target) { it.parent }.firstOrNull { node ->
                node.isEnabled && (node.isClickable || node.actionList.any {
                    it.id == AccessibilityNodeInfo.ACTION_CLICK
                })
            }
            clicked = clickable?.isVisibleToUser == true &&
                clickable.performAction(AccessibilityNodeInfo.ACTION_CLICK)
            if (!clicked && !reachedListStart) {
                reachedListStart = !scrollHabitList(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            } else if (!clicked) {
                scrollHabitList(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            }
            clicked
        }
        assertTrue("Could not click habit control '$label'", clicked)
        instrumentation.waitForIdleSync()
    }

    private fun assertOwnText(text: String) {
        waitUntil("Stint habit text '$text'") {
            ownAccessibilityTree().any { node -> node.isVisibleToUser && node.text?.toString() == text }
        }
    }

    private fun assertOwnTextContaining(text: String) {
        waitUntil("Stint habit text containing '$text'") {
            ownAccessibilityTree().any { node ->
                node.isVisibleToUser && node.text?.toString()?.contains(text) == true
            }
        }
    }

    private fun assertOwnDescription(description: String) {
        var reachedListStart = false
        waitUntil("Stint habit action '$description'") {
            val visible = ownAccessibilityTree().any { node ->
                node.isVisibleToUser && node.contentDescription?.toString() == description
            }
            if (!visible && !reachedListStart) {
                reachedListStart = !scrollHabitList(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD)
            } else if (!visible) {
                scrollHabitList(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)
            }
            visible
        }
    }

    private fun scrollHabitList(action: Int): Boolean {
        val candidate = ownAccessibilityTree().firstOrNull { node ->
            node.packageName?.toString() == context.packageName && node.isVisibleToUser && node.isScrollable &&
                node.actionList.any { it.id == action }
        } ?: return false
        val scrolled = candidate.performAction(action)
        if (scrolled) {
            instrumentation.waitForIdleSync()
            SystemClock.sleep(150L)
        }
        return scrolled
    }

    private fun awaitNavigationNode(label: String): AccessibilityNodeInfo {
        var result: AccessibilityNodeInfo? = null
        waitUntil("visible habit navigation '$label'") {
            val target = ownAccessibilityTree().firstOrNull { node ->
                node.isVisibleToUser &&
                    (node.text?.toString() == label || node.contentDescription?.toString() == label)
            }
            result = target?.parent?.takeIf { it.isVisibleToUser }
            result != null
        }
        return checkNotNull(result)
    }

    private fun awaitOwnActivityWindow(launched: ActivityScenario<MainActivity>) {
        waitUntil("focused Stint habit window", 12_000L) {
            var ready = false
            launched.onActivity { activity ->
                val decor = activity.window.decorView
                ready = decor.isAttachedToWindow && decor.hasWindowFocus() && decor.width > 0 && decor.height > 0
            }
            ready && instrumentation.uiAutomation.rootInActiveWindow?.packageName?.toString() == context.packageName
        }
    }

    private fun ownAccessibilityTree(): List<AccessibilityNodeInfo> {
        if (Build.VERSION.SDK_INT >= 33) instrumentation.uiAutomation.clearCache()
        val root = instrumentation.uiAutomation.rootInActiveWindow
        if (root?.packageName?.toString() != context.packageName) return emptyList()
        val pending = ArrayDeque<AccessibilityNodeInfo>()
        val result = ArrayList<AccessibilityNodeInfo>()
        pending.add(root)
        while (pending.isNotEmpty() && result.size < MAX_ACCESSIBILITY_NODES) {
            val node = pending.removeFirst()
            result += node
            repeat(node.childCount) { index -> node.getChild(index)?.let(pending::addLast) }
        }
        return result
    }

    private fun waitUntil(label: String, timeoutMillis: Long = 10_000L, predicate: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + timeoutMillis
        while (SystemClock.elapsedRealtime() < deadline) {
            if (predicate()) return
            SystemClock.sleep(100L)
        }
        throw AssertionError("Timed out waiting for $label; ${visibleLabels()}")
    }

    private fun visibleLabels(): String = ownAccessibilityTree().asSequence()
        .filter { it.isVisibleToUser }
        .mapNotNull { node -> node.contentDescription?.toString() ?: node.text?.toString() }
        .filter(String::isNotBlank)
        .take(50)
        .joinToString(prefix = "visible=[", postfix = "]") { it.take(90) }

    private fun habitDiagnostics(controller: StintController): String {
        val habits = controller.state.value.habits
        return "habits={revision=${habits.dashboard?.revision},loading=${habits.loading}," +
            "saving=${habits.saving},error=${habits.error},rows=" +
            habits.dashboard?.rows?.joinToString { row ->
                "${row.habit.id}:${row.habit.name}:${row.currentStreakDays}:${row.completion}"
            } + "}"
    }

    private fun writePrivateWindowScreenshot(
        launched: ActivityScenario<MainActivity>,
        name: String,
    ) {
        val completed = kotlinx.coroutines.CompletableDeferred<Bitmap>()
        launched.onActivity { activity ->
            val view = activity.window.decorView
            require(view.width > 0 && view.height > 0)
            val bitmap = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
            fun fallback() {
                view.draw(Canvas(bitmap))
                completed.complete(bitmap)
            }
            try {
                PixelCopy.request(
                    activity.window,
                    bitmap,
                    { result -> if (result == PixelCopy.SUCCESS) completed.complete(bitmap) else fallback() },
                    Handler(Looper.getMainLooper()),
                )
            } catch (_: IllegalArgumentException) {
                fallback()
            }
        }
        val bitmap = runBlocking { withTimeout(10_000L) { completed.await() } }
        assertFalse("Habit screenshot must not be empty", bitmap.width == 0 || bitmap.height == 0)
        val folder = File(context.filesDir, "screenshots").apply { mkdirs() }
        FileOutputStream(File(folder, "$name.png")).use { output ->
            check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
            output.fd.sync()
        }
        bitmap.recycle()
    }

    private fun consumeIsolatedAcceptanceConfiguration() {
        val file = File(context.filesDir, "acceptance-config.json")
        if (!file.isFile) return
        try {
            val value = JSONObject(file.readText())
            val url = value.getString("url").trim().trimEnd('/')
            val token = value.getString("token").trim()
            require(url == ISOLATED_BASE_URL && token.isNotBlank()) {
                "Habit acceptance configuration must target the isolated loopback server"
            }
            val existing = AndroidLocalStore(context).loadSettings()
            AndroidLocalStore(context).saveSettings(
                ConnectionSettings(
                    baseUrl = url,
                    token = token,
                    deviceId = existing.deviceId.ifBlank { "habit-acceptance-emulator" },
                    deviceName = "Habit acceptance emulator",
                ),
            )
        } finally {
            check(file.delete()) { "Habit acceptance configuration could not be removed" }
        }
    }

    private fun argument(name: String): String =
        InstrumentationRegistry.getArguments().getString(name).orEmpty()

    private companion object {
        const val ISOLATED_BASE_URL = "http://10.0.2.2:18787"
        const val OPT_IN_ARGUMENT = "runHabitAcceptance"
        const val MAX_ACCESSIBILITY_NODES = 4_096
    }
}
