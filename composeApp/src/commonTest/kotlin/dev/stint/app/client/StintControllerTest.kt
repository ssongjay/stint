package dev.stint.app.client

import dev.stint.shared.ApiError
import dev.stint.shared.AppBackground
import dev.stint.shared.ConnectionSettings
import dev.stint.shared.ConnectionStatus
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
import dev.stint.shared.JournalChange
import dev.stint.shared.JournalDay
import dev.stint.shared.JournalMutationRequest
import dev.stint.shared.LocalStore
import dev.stint.shared.Observation
import dev.stint.shared.PlanCycle
import dev.stint.shared.SaveHourPlanRequest
import dev.stint.shared.SaveSubjectRequest
import dev.stint.shared.Snapshot
import dev.stint.shared.Subject
import dev.stint.shared.TimerAction
import dev.stint.shared.TimerCommand
import dev.stint.shared.TimerState
import dev.stint.shared.TimerStatus
import dev.stint.shared.TimerClockStyle
import dev.stint.shared.TimerMode
import dev.stint.shared.TimerPhase
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.MockRequestHandleScope
import io.ktor.client.engine.mock.respond
import io.ktor.client.plugins.contentnegotiation.ContentNegotiation
import io.ktor.client.plugins.api.createClientPlugin
import io.ktor.client.request.HttpRequestData
import io.ktor.client.request.HttpResponseData
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpMethod
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import io.ktor.http.content.OutgoingContent
import io.ktor.http.content.TextContent
import io.ktor.serialization.kotlinx.json.json
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.delay
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.datetime.TimeZone
import kotlinx.serialization.json.Json
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class StintControllerTest {
    private val json = Json { ignoreUnknownKeys = true }

    @Test
    fun `cancelling error body decoding does not become a user facing failure`() = runBlocking {
        for (status in listOf(HttpStatusCode.BadRequest, HttpStatusCode.InternalServerError)) {
            val initial = snapshot(serverNow = 1_000L, revision = 1, status = TimerStatus.RUNNING)
            val decoding = CompletableDeferred<Unit>()
            val cancelErrorBody = createClientPlugin("CancelErrorBody") {
                transformResponseBody { _, _, requestedType ->
                    if (requestedType.type == ApiError::class) {
                        decoding.complete(Unit)
                        throw CancellationException("error body decoding cancelled")
                    }
                    null
                }
            }
            val http = HttpClient(MockEngine { request ->
                if (request.url.encodedPath.endsWith("/timer/commands")) {
                    // No content type: leave this response to the injected error-body decoder.
                    respond("cancelled body", status)
                } else jsonResponse(initial)
            }) {
                expectSuccess = false
                install(ContentNegotiation) { json(json) }
                install(cancelErrorBody)
            }
            val controller = StintController(http, FakeStore(settings(), initial), { 1_000L }, { "cancelled-command" },
                realtimeEnabled = false)
            try {
                withTimeout(2_000) { controller.state.first { it.connection == ConnectionStatus.CONNECTED } }
                controller.pause()
                withTimeout(2_000) { decoding.await() }
                val settled = withTimeout(2_000) { controller.state.first { !it.working } }
                assertNull(settled.message, "Cancellation must not become a $status error message")
                assertEquals(ConnectionStatus.CONNECTED, settled.connection)
                assertEquals(initial, settled.snapshot)
            } finally {
                controller.close()
            }
        }
    }

    @Test
    fun `snapshot aligns the local clock to server time`() = runBlocking {
        var now = 1_000L
        val snapshot = snapshot(serverNow = 9_000L, revision = 3)
        val store = FakeStore(settings(), snapshot)
        val controller = StintController(
            client = client { jsonResponse(snapshot) },
            localStore = store,
            clock = { now },
            newId = { "command" },
            realtimeEnabled = false,
        )

        withTimeout(2_000) { controller.state.first { it.connection == ConnectionStatus.CONNECTED } }
        assertEquals(ConnectionStatus.CONNECTED, controller.state.value.connection)
        assertEquals(9_000L, controller.state.value.serverNowEpochMs)
        now = 1_750L
        delay(300)
        assertEquals(9_750L, controller.state.value.serverNowEpochMs)
        controller.close()
    }

    @Test
    fun `revision conflict applies server snapshot without replaying the command`() = runBlocking {
        val initial = snapshot(serverNow = 1_000L, revision = 4, status = TimerStatus.RUNNING)
        val latest = snapshot(serverNow = 1_100L, revision = 5, status = TimerStatus.PAUSED)
        var mutationCount = 0
        val controller = StintController(
            client = client { request ->
                if (request.url.encodedPath.endsWith("/timer/commands")) {
                    mutationCount += 1
                    jsonResponse(ApiError("revision_conflict", "changed", latest), HttpStatusCode.Conflict)
                } else jsonResponse(initial)
            },
            localStore = FakeStore(settings(), initial),
            clock = { 1_000L },
            newId = { "command-1" },
            realtimeEnabled = false,
        )
        withTimeout(2_000) { controller.state.first { it.connection == ConnectionStatus.CONNECTED } }

        controller.pause()
        withTimeout(2_000) { controller.state.first { it.message?.contains("다른 기기") == true } }

        assertEquals(1, mutationCount)
        assertEquals(5, controller.state.value.snapshot?.revision)
        assertEquals(TimerStatus.PAUSED, controller.state.value.snapshot?.timer?.status)
        assertTrue(controller.state.value.message.orEmpty().contains("다른 기기"))
        controller.close()
    }

    @Test
    fun `timeout retries once with the same idempotency command id`() = runBlocking {
        val initial = snapshot(serverNow = 1_000L, revision = 1, status = TimerStatus.RUNNING)
        val completed = snapshot(serverNow = 1_100L, revision = 2, status = TimerStatus.PAUSED)
        var mutationCount = 0
        val bodies = mutableListOf<String>()
        val controller = StintController(
            client = client { request ->
                if (request.url.encodedPath.endsWith("/timer/commands")) {
                    bodies += when (val body = request.body) {
                        is TextContent -> body.text
                        is OutgoingContent.ByteArrayContent -> body.bytes().decodeToString()
                        else -> body.toString()
                    }
                    mutationCount += 1
                    if (mutationCount == 1) throw TestTimeout()
                    jsonResponse(completed)
                } else jsonResponse(initial)
            },
            localStore = FakeStore(settings(), initial),
            clock = { 1_000L },
            newId = { "stable-command-id" },
            realtimeEnabled = false,
        )
        withTimeout(2_000) { controller.state.first { it.connection == ConnectionStatus.CONNECTED } }

        controller.pause()
        withTimeout(2_000) { controller.state.first { it.snapshot?.revision == 2L } }

        assertEquals(2, mutationCount)
        assertEquals(2, bodies.size)
        assertTrue(bodies.all { it.contains("stable-command-id") })
        assertEquals(2, controller.state.value.snapshot?.revision)
        controller.close()
    }

    @Test
    fun `duration validation remains connected and sends the new target once`() = runBlocking {
        val initial = snapshot(serverNow = 1_000L, revision = 3, status = TimerStatus.PAUSED)
        var mutationCount = 0
        var body = ""
        val controller = StintController(
            client = client { request ->
                if (request.url.encodedPath.endsWith("/timer/commands")) {
                    mutationCount += 1
                    body = when (val outgoing = request.body) {
                        is TextContent -> outgoing.text
                        is OutgoingContent.ByteArrayContent -> outgoing.bytes().decodeToString()
                        else -> outgoing.toString()
                    }
                    jsonResponse(
                        ApiError("invalid_request", "지난 시간보다 길게 설정해 주세요."),
                        HttpStatusCode.BadRequest,
                    )
                } else {
                    jsonResponse(initial)
                }
            },
            localStore = FakeStore(settings(), initial),
            clock = { 1_000L },
            newId = { "duration-command" },
            realtimeEnabled = false,
        )
        withTimeout(2_000) { controller.state.first { it.connection == ConnectionStatus.CONNECTED } }

        controller.setTimerDuration(1_200)
        withTimeout(2_000) { controller.state.first { it.message?.contains("지난 시간") == true } }

        assertEquals(1, mutationCount)
        assertTrue(body.contains("\"action\":\"SET_DURATION\""))
        assertTrue(body.contains("\"targetSeconds\":1200"))
        assertEquals(ConnectionStatus.CONNECTED, controller.state.value.connection)
        assertFalse(controller.state.value.working)
        assertEquals(3, controller.state.value.snapshot?.revision)
        controller.close()
    }

    @Test
    fun `stale paused duration intent is rejected without a timer request`() = runBlocking {
        val initial = snapshot(serverNow = 1_000L, revision = 3, status = TimerStatus.PAUSED)
        var timerRequests = 0
        val controller = StintController(
            client = client { request ->
                if (request.url.encodedPath.endsWith("/timer/commands")) timerRequests += 1
                jsonResponse(initial)
            },
            localStore = FakeStore(settings(), initial),
            clock = { 1_000L },
            newId = { "duration-command" },
            realtimeEnabled = false,
        )
        withTimeout(2_000) { controller.state.first { it.connection == ConnectionStatus.CONNECTED } }

        controller.setTimerDuration(1_200, expectedRevision = 2)

        assertEquals(0, timerRequests)
        assertEquals(ConnectionStatus.CONNECTED, controller.state.value.connection)
        assertTrue(controller.state.value.message.orEmpty().contains("다른 기기"))
        assertFalse(controller.state.value.working)
        controller.close()
    }

    @Test
    fun `authentication rejection is not treated as a local validation error`() = runBlocking {
        val initial = snapshot(serverNow = 1_000L, revision = 3, status = TimerStatus.PAUSED)
        var mutationCount = 0
        val controller = StintController(
            client = client { request ->
                if (request.url.encodedPath.endsWith("/timer/commands")) {
                    mutationCount += 1
                    jsonResponse(ApiError("unauthorized", "연결 키를 확인해 주세요."), HttpStatusCode.Unauthorized)
                } else {
                    jsonResponse(initial)
                }
            },
            localStore = FakeStore(settings(), initial),
            clock = { 1_000L },
            newId = { "duration-command" },
            realtimeEnabled = false,
        )
        withTimeout(2_000) { controller.state.first { it.connection == ConnectionStatus.CONNECTED } }

        controller.setTimerDuration(1_200)
        withTimeout(2_000) { controller.state.first { it.connection == ConnectionStatus.OFFLINE } }

        assertEquals(1, mutationCount)
        assertFalse(controller.state.value.working)
        assertTrue(controller.state.value.message.orEmpty().contains("서버 상태"))
        controller.close()
    }

    @Test
    fun `queued duration change does not rebase onto a replaced timer`() = runBlocking {
        val initial = snapshot(serverNow = 1_000L, revision = 1, status = TimerStatus.PAUSED).copy(
            timer = TimerState(
                id = "timer-a",
                subjectId = "study",
                status = TimerStatus.PAUSED,
                phase = TimerPhase.FOCUS,
                targetSeconds = 1_500,
                accumulatedMillis = 12_000,
            ),
        )
        val replaced = initial.copy(
            serverNowEpochMs = 1_100L,
            revision = 2,
            timer = initial.timer.copy(id = "timer-b", phase = TimerPhase.SHORT_BREAK),
        )
        val firstRequestStarted = CompletableDeferred<Unit>()
        val releaseFirstRequest = CompletableDeferred<Unit>()
        var durationRequests = 0
        val controller = StintController(
            client = client { request ->
                when {
                    request.url.encodedPath.endsWith("/subjects") -> {
                        firstRequestStarted.complete(Unit)
                        releaseFirstRequest.await()
                        jsonResponse(replaced)
                    }
                    request.url.encodedPath.endsWith("/timer/commands") -> {
                        durationRequests += 1
                        jsonResponse(replaced)
                    }
                    else -> jsonResponse(initial)
                }
            },
            localStore = FakeStore(settings(), initial),
            clock = { 1_000L },
            newId = { "command" },
            realtimeEnabled = false,
        )
        withTimeout(2_000) { controller.state.first { it.connection == ConnectionStatus.CONNECTED } }

        controller.saveSubject(initial.subjects.single())
        withTimeout(2_000) { firstRequestStarted.await() }
        controller.setTimerDuration(1_800)
        releaseFirstRequest.complete(Unit)

        withTimeout(2_000) { controller.state.first { it.message?.contains("변경을 보내지 않았어요") == true } }

        assertEquals(0, durationRequests)
        assertEquals("timer-b", controller.state.value.snapshot?.timer?.id)
        assertEquals(2, controller.state.value.snapshot?.revision)
        assertEquals(ConnectionStatus.CONNECTED, controller.state.value.connection)
        assertFalse(controller.state.value.working)
        controller.close()
    }

    @Test
    fun `stale idle focus duration is rejected without a subject request`() = runBlocking {
        val initial = snapshot(serverNow = 1_000L, revision = 3)
        var subjectRequests = 0
        val controller = StintController(
            client = client { request ->
                if (request.url.encodedPath.endsWith("/subjects")) subjectRequests += 1
                jsonResponse(initial)
            },
            localStore = FakeStore(settings(), initial),
            clock = { 1_000L },
            newId = { "command" },
            realtimeEnabled = false,
        )
        withTimeout(2_000) { controller.state.first { it.connection == ConnectionStatus.CONNECTED } }

        controller.setSubjectFocusDuration("study", 1_800, expectedRevision = 2)

        assertEquals(0, subjectRequests)
        assertEquals(ConnectionStatus.CONNECTED, controller.state.value.connection)
        assertTrue(controller.state.value.message.orEmpty().contains("다른 기기"))
        controller.close()
    }

    @Test
    fun `idle focus duration preserves the subject and pins its context revision`() = runBlocking {
        val subject = Subject(
            id = "study",
            name = "알고리즘",
            colorHex = "B9684C",
            focusSeconds = 1_500,
            shortBreakSeconds = 420,
            longBreakSeconds = 1_200,
            longBreakEvery = 3,
            pomodoroEnabled = false,
            autoStartBreak = false,
            longBreakEnabled = true,
        )
        val initial = snapshot(serverNow = 1_000L, revision = 3).copy(subjects = listOf(subject))
        val updated = initial.copy(revision = 4, subjects = listOf(subject.copy(focusSeconds = 1_800)))
        var saved: SaveSubjectRequest? = null
        val controller = StintController(
            client = client { request ->
                if (request.url.encodedPath.endsWith("/subjects")) {
                    val body = when (val outgoing = request.body) {
                        is TextContent -> outgoing.text
                        is OutgoingContent.ByteArrayContent -> outgoing.bytes().decodeToString()
                        else -> outgoing.toString()
                    }
                    saved = json.decodeFromString<SaveSubjectRequest>(body)
                    jsonResponse(updated)
                } else {
                    jsonResponse(initial)
                }
            },
            localStore = FakeStore(settings(), initial),
            clock = { 1_000L },
            newId = { "focus-duration" },
            realtimeEnabled = false,
        )
        withTimeout(2_000) { controller.state.first { it.connection == ConnectionStatus.CONNECTED } }

        controller.setSubjectFocusDuration("study", 1_800, expectedRevision = 3)
        withTimeout(2_000) { controller.state.first { it.snapshot?.revision == 4L } }

        assertEquals(3, saved?.context?.expectedRevision)
        assertEquals(subject.copy(focusSeconds = 1_800), saved?.subject)
        assertEquals(true, saved?.includesFlowSettings)
        assertEquals(true, saved?.includesLongBreakSetting)
        assertEquals(ConnectionStatus.CONNECTED, controller.state.value.connection)
        controller.close()
    }

    @Test
    fun `queued idle focus duration does not apply after timer and subject replacement`() = runBlocking {
        val initial = snapshot(serverNow = 1_000L, revision = 1).copy(
            timer = TimerState(id = "timer-a", subjectId = "study", status = TimerStatus.IDLE),
        )
        val replaced = initial.copy(
            serverNowEpochMs = 1_100L,
            revision = 2,
            subjects = listOf(initial.subjects.single().copy(name = "다른 기기에서 수정")),
            timer = initial.timer.copy(id = "timer-b"),
        )
        val blockerStarted = CompletableDeferred<Unit>()
        val releaseBlocker = CompletableDeferred<Unit>()
        var subjectRequests = 0
        val controller = StintController(
            client = client { request ->
                when {
                    request.url.encodedPath.endsWith("/timer/commands") -> {
                        blockerStarted.complete(Unit)
                        releaseBlocker.await()
                        jsonResponse(replaced)
                    }
                    request.url.encodedPath.endsWith("/subjects") -> {
                        subjectRequests += 1
                        jsonResponse(replaced)
                    }
                    else -> jsonResponse(initial)
                }
            },
            localStore = FakeStore(settings(), initial),
            clock = { 1_000L },
            newId = { "command" },
            realtimeEnabled = false,
        )
        withTimeout(2_000) { controller.state.first { it.connection == ConnectionStatus.CONNECTED } }

        controller.pause()
        withTimeout(2_000) { blockerStarted.await() }
        controller.setSubjectFocusDuration("study", 1_800, expectedRevision = 1)
        releaseBlocker.complete(Unit)
        withTimeout(2_000) { controller.state.first { it.message?.contains("변경을 보내지 않았어요") == true } }

        assertEquals(0, subjectRequests)
        assertEquals("timer-b", controller.state.value.snapshot?.timer?.id)
        assertEquals("다른 기기에서 수정", controller.state.value.snapshot?.subjects?.single()?.name)
        assertEquals(2, controller.state.value.snapshot?.revision)
        assertEquals(ConnectionStatus.CONNECTED, controller.state.value.connection)
        controller.close()
    }

    @Test
    fun `changing server identity does not display another account cache`() = runBlocking {
        val old = settings(baseUrl = "https://old.example")
        val store = FakeStore(old, snapshot(1_000L, 7))
        val controller = StintController(
            client = client { throw TestTimeout() },
            localStore = store,
            clock = { 1_000L },
            newId = { "id" },
            realtimeEnabled = false,
        )
        assertNotNull(controller.state.value.snapshot)
        controller.setBackground(AppBackground.WHITE)

        store.delayLoads = true
        controller.configure("https://new.example", "new-token")

        withTimeout(2_000) { controller.state.first { it.settings.baseUrl == "https://new.example" } }
        assertNull(controller.state.value.snapshot)
        assertEquals(AppBackground.WHITE, controller.state.value.background)
        assertEquals(AppBackground.WHITE, store.loadBackground())
        controller.close()
    }

    @Test
    fun `late lower revision cannot replace a newer mutation response`() = runBlocking {
        val revision10 = snapshot(1_000L, 10, TimerStatus.RUNNING)
        val revision11 = snapshot(1_100L, 11, TimerStatus.PAUSED)
        val refreshStarted = CompletableDeferred<Unit>()
        val releaseRefresh = CompletableDeferred<Unit>()
        var getCount = 0
        val store = FakeStore(settings(), revision10)
        val controller = StintController(
            client = client { request ->
                if (request.url.encodedPath.endsWith("/timer/commands")) jsonResponse(revision11)
                else {
                    getCount += 1
                    if (getCount == 1) jsonResponse(revision10) else {
                        refreshStarted.complete(Unit)
                        releaseRefresh.await()
                        jsonResponse(revision10)
                    }
                }
            },
            localStore = store,
            clock = { 1_000L },
            newId = { "command" },
            realtimeEnabled = false,
        )
        withTimeout(2_000) { controller.state.first { it.connection == ConnectionStatus.CONNECTED } }

        controller.refresh()
        withTimeout(2_000) { refreshStarted.await() }
        controller.pause()
        withTimeout(2_000) { controller.state.first { it.snapshot?.revision == 11L } }
        releaseRefresh.complete(Unit)
        delay(100)

        assertEquals(11, controller.state.value.snapshot?.revision)
        assertEquals(11, store.savedRevisions.last())
        controller.close()
    }

    @Test
    fun `response from previous server identity is discarded`() = runBlocking {
        val oldSnapshot = snapshot(1_000L, 7)
        val newSnapshot = snapshot(2_000L, 20)
        val oldRefreshStarted = CompletableDeferred<Unit>()
        val releaseOldRefresh = CompletableDeferred<Unit>()
        var oldGets = 0
        val store = FakeStore(settings("https://old.example"), oldSnapshot)
        val controller = StintController(
            client = client { request ->
                when (request.url.host) {
                    "old.example" -> {
                        oldGets += 1
                        if (oldGets == 1) jsonResponse(oldSnapshot) else {
                            oldRefreshStarted.complete(Unit)
                            releaseOldRefresh.await()
                            jsonResponse(oldSnapshot.copy(revision = 99))
                        }
                    }
                    "new.example" -> jsonResponse(newSnapshot)
                    else -> error("unexpected host")
                }
            },
            localStore = store,
            clock = { 1_000L },
            newId = { "command" },
            realtimeEnabled = false,
        )
        withTimeout(2_000) { controller.state.first { it.snapshot?.revision == 7L } }
        controller.refresh()
        withTimeout(2_000) { oldRefreshStarted.await() }

        controller.configure("https://new.example", "new-token")
        withTimeout(2_000) { controller.state.first { it.snapshot?.revision == 20L } }
        releaseOldRefresh.complete(Unit)
        delay(100)

        assertEquals("https://new.example", controller.state.value.settings.baseUrl)
        assertEquals(20, controller.state.value.snapshot?.revision)
        assertEquals(20, store.savedRevisions.last())
        controller.close()
    }

    @Test
    fun `identity switch waits for an accepted snapshot cache write`() = runBlocking {
        val oldSnapshot = snapshot(1_000L, 1, TimerStatus.RUNNING)
        val mutationSnapshot = snapshot(1_100L, 2, TimerStatus.PAUSED)
        val newSnapshot = snapshot(2_000L, 10)
        val saveEntered = CompletableDeferred<Unit>()
        val releaseSave = CompletableDeferred<Unit>()
        val store = FakeStore(settings("https://old.example"), oldSnapshot)
        val controller = StintController(
            client = client { request ->
                when {
                    request.url.host == "new.example" -> jsonResponse(newSnapshot)
                    request.url.encodedPath.endsWith("/timer/commands") -> jsonResponse(mutationSnapshot)
                    else -> jsonResponse(oldSnapshot)
                }
            },
            localStore = store,
            clock = { 1_000L },
            newId = { "command" },
            realtimeEnabled = false,
        )
        withTimeout(2_000) { controller.state.first { it.connection == ConnectionStatus.CONNECTED } }
        store.beforeSnapshotSave = { candidate ->
            if (candidate.revision == 2L) runBlocking {
                saveEntered.complete(Unit)
                releaseSave.await()
            }
        }

        controller.pause()
        withTimeout(2_000) { saveEntered.await() }
        controller.configure("https://new.example", "new-token")
        delay(100)
        assertEquals("https://old.example", controller.state.value.settings.baseUrl)

        releaseSave.complete(Unit)
        withTimeout(2_000) { controller.state.first { it.snapshot?.revision == 10L } }

        assertTrue(store.savedIdentityRevisions.contains("https://old.example:old-token" to 2L))
        assertFalse(store.savedIdentityRevisions.contains("https://new.example:new-token" to 2L))
        controller.close()
    }

    @Test
    fun `production connections reject cleartext even on private networks`() = runBlocking {
        val store = FakeStore(ConnectionSettings(deviceId = "device", deviceName = "test"), null)
        val controller = StintController(
            client = client { error("network should not be reached") },
            localStore = store,
            clock = { 1_000L },
            newId = { "id" },
            realtimeEnabled = false,
        )

        controller.configure("http://192.168.0.3:8787", "token")

        assertTrue(controller.state.value.message.orEmpty().contains("HTTPS"))
        assertEquals(ConnectionStatus.SETUP, controller.state.value.connection)
        controller.close()
    }

    @Test
    fun `release cold boot never contacts a stored cleartext server`() = runBlocking {
        var networkRequests = 0
        val cleartext = ConnectionSettings(
            baseUrl = "http://127.0.0.1:8787",
            token = "stored-token",
            deviceId = "device",
            deviceName = "test",
        )
        val controller = StintController(
            client = client {
                networkRequests += 1
                jsonResponse(snapshot(1_000L, 1))
            },
            localStore = FakeStore(cleartext, snapshot(1_000L, 1)),
            clock = { 1_000L },
            newId = { "id" },
            realtimeEnabled = false,
        )

        delay(100)

        assertEquals(0, networkRequests)
        assertEquals(ConnectionStatus.SETUP, controller.state.value.connection)
        assertNull(controller.state.value.snapshot)
        assertTrue(controller.state.value.message.orEmpty().contains("HTTPS"))
        controller.close()
    }

    @Test
    fun `clock style defaults locally and loads a persisted choice without network`() {
        var networkRequests = 0
        val blankSettings = ConnectionSettings(deviceId = "device", deviceName = "test")
        val defaultController = StintController(
            client = client { networkRequests += 1; error("clock preference must not use network") },
            localStore = FakeStore(blankSettings, null),
            clock = { 1_000L },
            newId = { "id" },
            realtimeEnabled = false,
        )
        assertEquals(TimerClockStyle.ORBIT, defaultController.state.value.clockStyle)
        defaultController.close()

        val persistedController = StintController(
            client = client { networkRequests += 1; error("clock preference must not use network") },
            localStore = FakeStore(blankSettings, null, TimerClockStyle.HOURGLASS),
            clock = { 1_000L },
            newId = { "id" },
            realtimeEnabled = false,
        )
        assertEquals(TimerClockStyle.HOURGLASS, persistedController.state.value.clockStyle)
        assertEquals(0, networkRequests)
        persistedController.close()
    }

    @Test
    fun `clock style changes locally survives restart and preserves timer snapshot`() = runBlocking {
        var networkRequests = 0
        val currentSnapshot = snapshot(1_000L, 7, TimerStatus.RUNNING)
        val store = FakeStore(settings(), currentSnapshot)
        val first = StintController(
            client = client { networkRequests += 1; jsonResponse(currentSnapshot) },
            localStore = store,
            clock = { 1_000L },
            newId = { "id" },
            realtimeEnabled = false,
        )
        withTimeout(2_000) { first.state.first { it.connection == ConnectionStatus.CONNECTED } }
        val before = first.state.value.snapshot
        val requestsBeforePreferenceChange = networkRequests

        first.setClockStyle(TimerClockStyle.HOURGLASS)

        assertEquals(TimerClockStyle.HOURGLASS, first.state.value.clockStyle)
        assertEquals(before, first.state.value.snapshot)
        assertEquals(requestsBeforePreferenceChange, networkRequests)
        first.close()

        val restored = StintController(
            client = client { networkRequests += 1; jsonResponse(currentSnapshot) },
            localStore = store,
            clock = { 1_000L },
            newId = { "id" },
            realtimeEnabled = false,
        )
        withTimeout(2_000) { restored.state.first { it.connection == ConnectionStatus.CONNECTED } }
        assertEquals(TimerClockStyle.HOURGLASS, restored.state.value.clockStyle)
        assertEquals(before, restored.state.value.snapshot)
        assertEquals(requestsBeforePreferenceChange + 1, networkRequests)
        restored.close()
    }

    @Test
    fun `clock style storage failure retains the prior style and reports a local error`() {
        val store = FakeStore(
            ConnectionSettings(deviceId = "device", deviceName = "test"),
            null,
            TimerClockStyle.ORBIT,
        ).apply { failClockSave = true }
        val controller = StintController(
            client = client { error("clock preference must not use network") },
            localStore = store,
            clock = { 1_000L },
            newId = { "id" },
            realtimeEnabled = false,
        )

        controller.setClockStyle(TimerClockStyle.HOURGLASS)

        assertEquals(TimerClockStyle.ORBIT, controller.state.value.clockStyle)
        assertEquals(TimerClockStyle.ORBIT, store.loadClockStyle())
        assertTrue(controller.state.value.message.orEmpty().contains("시계 모양"))
        controller.close()
    }

    @Test
    fun `background changes locally survives restart and preserves timer snapshot`() = runBlocking {
        var networkRequests = 0
        val currentSnapshot = snapshot(1_000L, 7, TimerStatus.RUNNING)
        val store = FakeStore(settings(), currentSnapshot)
        val first = StintController(
            client = client { networkRequests += 1; jsonResponse(currentSnapshot) },
            localStore = store,
            clock = { 1_000L },
            newId = { "id" },
            realtimeEnabled = false,
        )
        withTimeout(2_000) { first.state.first { it.connection == ConnectionStatus.CONNECTED } }
        val before = first.state.value.snapshot
        val requestsBeforePreferenceChange = networkRequests

        first.setBackground(AppBackground.WHITE)

        assertEquals(AppBackground.WHITE, first.state.value.background)
        assertEquals(before, first.state.value.snapshot)
        assertEquals(requestsBeforePreferenceChange, networkRequests)
        first.close()

        val restored = StintController(
            client = client { networkRequests += 1; jsonResponse(currentSnapshot) },
            localStore = store,
            clock = { 1_000L },
            newId = { "id" },
            realtimeEnabled = false,
        )
        withTimeout(2_000) { restored.state.first { it.connection == ConnectionStatus.CONNECTED } }
        assertEquals(AppBackground.WHITE, restored.state.value.background)
        assertEquals(before, restored.state.value.snapshot)
        restored.close()
    }

    @Test
    fun `background storage failure retains the prior background and reports a local error`() {
        val store = FakeStore(
            ConnectionSettings(deviceId = "device", deviceName = "test"),
            null,
        ).apply { failBackgroundSave = true }
        val controller = StintController(
            client = client { error("background preference must not use network") },
            localStore = store,
            clock = { 1_000L },
            newId = { "id" },
            realtimeEnabled = false,
        )

        controller.setBackground(AppBackground.WHITE)

        assertEquals(AppBackground.CREAM, controller.state.value.background)
        assertEquals(AppBackground.CREAM, store.loadBackground())
        assertTrue(controller.state.value.message.orEmpty().contains("배경색"))
        controller.close()
    }

    @Test
    fun `flow preference save is explicit and applies synchronized acknowledgement without changing timer`() = runBlocking {
        val initial = snapshot(serverNow = 1_000L, revision = 3, status = TimerStatus.RUNNING)
        val changed = initial.subjects.single().copy(pomodoroEnabled = false, autoStartBreak = false, longBreakEnabled = true)
        val updated = initial.copy(revision = 4, subjects = listOf(changed))
        var saved: SaveSubjectRequest? = null
        val store = FakeStore(settings(), initial)
        val controller = StintController(
            client = client { request ->
                if (request.url.encodedPath.endsWith("/subjects")) {
                    val body = when (val outgoing = request.body) {
                        is TextContent -> outgoing.text
                        is OutgoingContent.ByteArrayContent -> outgoing.bytes().decodeToString()
                        else -> outgoing.toString()
                    }
                    saved = json.decodeFromString<SaveSubjectRequest>(body)
                    jsonResponse(updated)
                } else jsonResponse(initial)
            },
            localStore = store,
            clock = { 1_000L },
            newId = { "flow-preferences" },
            realtimeEnabled = false,
        )
        try {
            withTimeout(2_000) { controller.state.first { it.connection == ConnectionStatus.CONNECTED } }
            controller.saveSubject(changed)
            withTimeout(2_000) { controller.state.first { it.snapshot?.revision == 4L && !it.working } }
            assertEquals(true, saved?.includesFlowSettings)
            assertEquals(true, saved?.includesLongBreakSetting)
            assertEquals(3, saved?.context?.expectedRevision)
            assertEquals(changed, controller.state.value.snapshot?.subjects?.single())
            assertEquals(initial.timer, controller.state.value.snapshot?.timer)
            assertEquals(changed, store.loadSnapshot()?.subjects?.single())
        } finally {
            controller.close()
        }
    }

    @Test
    fun `cycle reset targets the chosen subject and start supplies its local time zone`() = runBlocking {
        val initial = snapshot(serverNow = 1_000L, revision = 3).let {
            it.copy(
                subjects = it.subjects + Subject("reading", "읽기"),
                timer = it.timer.copy(focusCycle = FocusCycle("2026-12-09", "Asia/Seoul", completed = 2)),
            )
        }
        val reset = initial.copy(revision = 4, timer = initial.timer.copy(focusCycle = initial.timer.focusCycle?.copy(completed = 0)))
        val started = reset.copy(revision = 5, timer = reset.timer.copy(subjectId = "reading", status = TimerStatus.RUNNING))
        val commands = mutableListOf<TimerCommand>()
        var commandNumber = 0
        val controller = StintController(
            client = client { request ->
                if (request.url.encodedPath.endsWith("/timer/commands")) {
                    val command = json.decodeFromString<TimerCommand>(request.body.text())
                    commands += command
                    jsonResponse(if (command.action == TimerAction.RESET_CYCLE) reset else started)
                } else jsonResponse(initial)
            },
            localStore = FakeStore(settings(), initial),
            clock = { 1_000L },
            newId = { "cycle-command-${++commandNumber}" },
            realtimeEnabled = false,
        )
        try {
            withTimeout(2_000) { controller.state.first { it.connection == ConnectionStatus.CONNECTED } }
            controller.resetFocusCycle("study")
            withTimeout(2_000) { controller.state.first { it.snapshot?.revision == 4L && !it.working } }
            controller.start("reading")
            withTimeout(2_000) { controller.state.first { it.snapshot?.revision == 5L && !it.working } }

            assertEquals(listOf(TimerAction.RESET_CYCLE, TimerAction.START), commands.map { it.action })
            assertEquals(listOf("study", "reading"), commands.map { it.subjectId })
            assertEquals(listOf(3L, 4L), commands.map { it.context.expectedRevision })
            assertNull(commands[0].focusCycleZoneId)
            assertEquals(TimeZone.currentSystemDefault().id, commands[1].focusCycleZoneId)
        } finally {
            controller.close()
        }
    }

    @Test
    fun `rapid queued flow toggles cannot undo an acknowledged preference`() = runBlocking {
        val initial = snapshot(serverNow = 1_000L, revision = 3)
        val subject = initial.subjects.single()
        val changed = subject.copy(pomodoroEnabled = false)
        val updated = initial.copy(revision = 4, subjects = listOf(changed))
        val started = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        var requests = 0
        val controller = StintController(
            client = client { request ->
                if (request.url.encodedPath.endsWith("/subjects")) {
                    requests++
                    started.complete(Unit)
                    release.await()
                    jsonResponse(updated)
                } else jsonResponse(initial)
            },
            localStore = FakeStore(settings(), initial),
            clock = { 1_000L },
            newId = { "flow-toggle" },
            realtimeEnabled = false,
        )
        try {
            withTimeout(2_000) { controller.state.first { it.connection == ConnectionStatus.CONNECTED } }
            controller.saveSubject(changed)
            withTimeout(2_000) { started.await() }
            controller.saveSubject(subject.copy(autoStartBreak = false))
            release.complete(Unit)
            withTimeout(2_000) { controller.state.first { it.message?.contains("보내지 않았어요") == true } }
            assertEquals(1, requests)
            assertEquals(changed, controller.state.value.snapshot?.subjects?.single())
        } finally {
            release.complete(Unit)
            controller.close()
        }
    }

    @Test
    fun `selected day acknowledges a save and an explicit null deletion`() = runBlocking {
        val date = "2026-11-26"
        val initial = snapshot(serverNow = 1_000L, revision = 1).copy(planRevision = 1)
        val first = DayPlan(date, 1, PlanCycle.FIFTEEN_FIVE, emptyList())
        val hour = HourPlan(14, "자료 조사", PlanCycle.TWENTY_FIVE_FIVE)
        val saved = DayPlan(date, 2, PlanCycle.FIFTEEN_FIVE, listOf(hour))
        val acknowledged = initial.copy(revision = 2, planRevision = 2)
        val deleted = first.copy(revision = 3)
        val deletionAck = initial.copy(revision = 3, planRevision = 3)
        var currentDay = first
        var currentSnapshot = initial
        var request: SaveHourPlanRequest? = null
        val controller = StintController(
            client = client(Json { ignoreUnknownKeys = true; explicitNulls = false }) { call ->
                when {
                    call.url.encodedPath.endsWith("/v1/snapshot") -> jsonResponse(currentSnapshot)
                    call.url.encodedPath.endsWith("/v1/plans/$date/hours/14") -> {
                        request = json.decodeFromString<SaveHourPlanRequest>(call.body.text())
                        if (request?.plan == null) {
                            currentDay = deleted
                            currentSnapshot = deletionAck
                        } else {
                            currentDay = saved
                            currentSnapshot = acknowledged
                        }
                        jsonResponse(currentSnapshot)
                    }
                    call.url.encodedPath.endsWith("/v1/plans/$date") -> jsonResponse(currentDay)
                    else -> error("Unexpected request ${call.url.encodedPath}")
                }
            },
            localStore = FakeStore(settings(), initial),
            clock = { 1_000L },
            newId = { "plan-command" },
            realtimeEnabled = false,
        )
        try {
            withTimeout(2_000) { controller.state.first { it.connection == ConnectionStatus.CONNECTED } }
            controller.selectPlanDate(date)
            withTimeout(2_000) { controller.state.first { it.planning.day == first && !it.planning.loading } }

            controller.saveHourPlan(date, hour.hour, hour, expectedPlanRevision = first.revision)
            val state = withTimeout(2_000) { controller.state.first { it.planning.day == saved && !it.planning.saving } }

            assertEquals(1L, request?.expectedPlanRevision)
            assertEquals(1L, request?.context?.expectedRevision)
            assertEquals(hour, request?.plan)
            assertEquals(2L, state.snapshot?.planRevision)

            controller.saveHourPlan(date, hour.hour, null, expectedPlanRevision = saved.revision)
            withTimeout(2_000) { controller.state.first { it.planning.day == deleted && !it.planning.saving } }
            assertEquals(2L, request?.expectedPlanRevision)
            assertNull(request?.plan)
        } finally {
            controller.close()
        }
    }

    @Test
    fun `late plan response from a previous date cannot replace the selected day`() = runBlocking {
        val initial = snapshot(serverNow = 1_000L, revision = 1).copy(planRevision = 1)
        val firstDate = "2026-11-26"
        val secondDate = "2026-11-27"
        val firstStarted = CompletableDeferred<Unit>()
        val releaseFirst = CompletableDeferred<Unit>()
        val second = DayPlan(secondDate, 1, PlanCycle.FIFTEEN_FIVE, emptyList())
        val controller = StintController(
            client = client { call ->
                when {
                    call.url.encodedPath.endsWith("/v1/snapshot") -> jsonResponse(initial)
                    call.url.encodedPath.endsWith("/v1/plans/$firstDate") -> {
                        firstStarted.complete(Unit)
                        releaseFirst.await()
                        jsonResponse(DayPlan(firstDate, 1, PlanCycle.FIFTEEN_FIVE, emptyList()))
                    }
                    call.url.encodedPath.endsWith("/v1/plans/$secondDate") -> jsonResponse(second)
                    else -> error("Unexpected request ${call.url.encodedPath}")
                }
            },
            localStore = FakeStore(settings(), initial),
            clock = { 1_000L },
            newId = { "date-request" },
            realtimeEnabled = false,
        )
        try {
            withTimeout(2_000) { controller.state.first { it.connection == ConnectionStatus.CONNECTED } }
            controller.selectPlanDate(firstDate)
            withTimeout(2_000) { firstStarted.await() }
            controller.selectPlanDate(secondDate)
            withTimeout(2_000) { controller.state.first { it.planning.day == second } }
            releaseFirst.complete(Unit)
            delay(50)

            assertEquals(secondDate, controller.state.value.planning.date)
            assertEquals(second, controller.state.value.planning.day)
        } finally {
            releaseFirst.complete(Unit)
            controller.close()
        }
    }

    @Test
    fun `plan conflict refreshes the day without replaying the mutation`() = runBlocking {
        val date = "2026-11-26"
        val initial = snapshot(serverNow = 1_000L, revision = 3).copy(planRevision = 4)
        val original = DayPlan(date, 4, PlanCycle.FIFTEEN_FIVE, emptyList())
        val latestHour = HourPlan(9, "다른 기기의 계획", PlanCycle.FIFTEEN_FIVE)
        val latestDay = DayPlan(date, 5, PlanCycle.FIFTEEN_FIVE, listOf(latestHour))
        val latestSnapshot = initial.copy(revision = 4, planRevision = 5)
        var mutationCount = 0
        var day = original
        val controller = StintController(
            client = client { call ->
                when {
                    call.url.encodedPath.endsWith("/v1/snapshot") -> jsonResponse(initial)
                    call.url.encodedPath.endsWith("/hours/9") -> {
                        mutationCount++
                        day = latestDay
                        jsonResponse(ApiError("revision_conflict", "changed", latestSnapshot), HttpStatusCode.Conflict)
                    }
                    call.url.encodedPath.endsWith("/v1/plans/$date") -> jsonResponse(day)
                    else -> error("Unexpected request ${call.url.encodedPath}")
                }
            },
            localStore = FakeStore(settings(), initial),
            clock = { 1_000L },
            newId = { "conflicting-plan" },
            realtimeEnabled = false,
        )
        try {
            withTimeout(2_000) { controller.state.first { it.connection == ConnectionStatus.CONNECTED } }
            controller.selectPlanDate(date)
            withTimeout(2_000) { controller.state.first { it.planning.day == original } }

            controller.saveHourPlan(date, 9, HourPlan(9, "내 계획", PlanCycle.FIFTEEN_FIVE), original.revision)
            val state = withTimeout(2_000) { controller.state.first { it.planning.day == latestDay } }

            assertEquals(1, mutationCount)
            assertEquals(latestSnapshot, state.snapshot)
            assertTrue(state.message.orEmpty().contains("다른 기기"))
        } finally {
            controller.close()
        }
    }

    @Test
    fun `failed plan load can be retried without discarding another loaded day`() = runBlocking {
        val date = "2026-11-26"
        val initial = snapshot(serverNow = 1_000L, revision = 1).copy(planRevision = 1)
        val day = DayPlan(date, 1, PlanCycle.FIFTEEN_FIVE, emptyList())
        var attempts = 0
        val controller = StintController(
            client = client { call ->
                when {
                    call.url.encodedPath.endsWith("/v1/snapshot") -> jsonResponse(initial)
                    call.url.encodedPath.endsWith("/v1/plans/$date") -> {
                        attempts++
                        if (attempts == 1) respond("unavailable", HttpStatusCode.ServiceUnavailable)
                        else jsonResponse(day)
                    }
                    else -> error("Unexpected request ${call.url.encodedPath}")
                }
            },
            localStore = FakeStore(settings(), initial),
            clock = { 1_000L },
            newId = { "retry-plan" },
            realtimeEnabled = false,
        )
        try {
            withTimeout(2_000) { controller.state.first { it.connection == ConnectionStatus.CONNECTED } }
            controller.selectPlanDate(date)
            withTimeout(2_000) { controller.state.first { it.planning.error != null } }
            controller.selectPlanDate(date)
            withTimeout(2_000) { controller.state.first { it.planning.day == day } }

            assertEquals(2, attempts)
        } finally {
            controller.close()
        }
    }

    @Test
    fun `plan read follows a newer snapshot marker before becoming current`() = runBlocking {
        val date = "2026-11-26"
        val snapshot = snapshot(serverNow = 1_000L, revision = 3).copy(planRevision = 3)
        val stale = DayPlan(date, 2, PlanCycle.FIFTEEN_FIVE, emptyList())
        val current = DayPlan(date, 3, PlanCycle.TWENTY_FIVE_FIVE, emptyList())
        var reads = 0
        val controller = StintController(
            client = client { call ->
                when {
                    call.url.encodedPath.endsWith("/v1/snapshot") -> jsonResponse(snapshot)
                    call.url.encodedPath.endsWith("/v1/plans/$date") -> {
                        reads++
                        jsonResponse(if (reads == 1) stale else current)
                    }
                    else -> error("Unexpected request ${call.url.encodedPath}")
                }
            },
            localStore = FakeStore(settings(), snapshot),
            clock = { 1_000L },
            newId = { "marker-$reads" },
            realtimeEnabled = false,
        )
        try {
            withTimeout(2_000) { controller.state.first { it.connection == ConnectionStatus.CONNECTED } }
            controller.selectPlanDate(date)
            withTimeout(2_000) { controller.state.first { it.planning.day == current && !it.planning.loading } }

            assertEquals(2, reads)
        } finally {
            controller.close()
        }
    }

    @Test
    fun `saving an old date cannot replace a newly selected day`() = runBlocking {
        val firstDate = "2026-11-26"
        val secondDate = "2026-11-27"
        val initial = snapshot(serverNow = 1_000L, revision = 1).copy(planRevision = 1)
        val first = DayPlan(firstDate, 1, PlanCycle.FIFTEEN_FIVE, emptyList())
        val second = DayPlan(secondDate, 1, PlanCycle.TWENTY_FIVE_FIVE, emptyList())
        val saveStarted = CompletableDeferred<Unit>()
        val releaseSave = CompletableDeferred<Unit>()
        val controller = StintController(
            client = client { call ->
                when {
                    call.url.encodedPath.endsWith("/v1/snapshot") -> jsonResponse(initial)
                    call.url.encodedPath.endsWith("/v1/plans/$firstDate/hours/8") -> {
                        saveStarted.complete(Unit)
                        releaseSave.await()
                        jsonResponse(initial.copy(revision = 2, planRevision = 2))
                    }
                    call.url.encodedPath.endsWith("/v1/plans/$firstDate") -> jsonResponse(first)
                    call.url.encodedPath.endsWith("/v1/plans/$secondDate") -> jsonResponse(second)
                    else -> error("Unexpected request ${call.url.encodedPath}")
                }
            },
            localStore = FakeStore(settings(), initial),
            clock = { 1_000L },
            newId = { "save-date" },
            realtimeEnabled = false,
        )
        try {
            withTimeout(2_000) { controller.state.first { it.connection == ConnectionStatus.CONNECTED } }
            controller.selectPlanDate(firstDate)
            withTimeout(2_000) { controller.state.first { it.planning.day == first } }
            controller.saveHourPlan(firstDate, 8, HourPlan(8, "전공 공부", PlanCycle.FIFTEEN_FIVE), first.revision)
            withTimeout(2_000) { saveStarted.await() }

            controller.selectPlanDate(secondDate)
            withTimeout(2_000) { controller.state.first { it.planning.day == second } }
            releaseSave.complete(Unit)
            delay(50)

            assertEquals(secondDate, controller.state.value.planning.date)
            assertEquals(second, controller.state.value.planning.day)
        } finally {
            releaseSave.complete(Unit)
            controller.close()
        }
    }

    @Test
    fun `journal mutation acknowledges only after the saved day is reloaded`() = runBlocking {
        val date = "2026-12-09"
        val zoneId = "Asia/Seoul"
        val initialSnapshot = snapshot(1_000L, 1).copy(journalRevision = 1)
        val initialDay = JournalDay(date, 1, emptyList(), emptyList(), emptyList())
        val change = JournalChange.SaveObservation("observation-1", 910, "과제를 열었지만 막막했다")
        val savedDay = JournalDay(
            date,
            2,
            listOf(Observation("observation-1", 910, 1_100L, "과제를 열었지만 막막했다")),
            emptyList(),
            emptyList(),
        )
        var journalReads = 0
        var mutation: JournalMutationRequest? = null
        val controller = StintController(
            client = client { request ->
                when {
                    request.url.encodedPath.endsWith("/v1/snapshot") -> jsonResponse(initialSnapshot)
                    request.url.encodedPath.endsWith("/v1/journal/$date") && request.method == HttpMethod.Put -> {
                        mutation = json.decodeFromString(request.body.text())
                        jsonResponse(initialSnapshot.copy(revision = 2, journalRevision = 2))
                    }
                    request.url.encodedPath.endsWith("/v1/journal/$date") -> {
                        journalReads += 1
                        jsonResponse(if (journalReads == 1) initialDay else savedDay)
                    }
                    else -> error("Unexpected request ${request.method} ${request.url}")
                }
            },
            localStore = FakeStore(settings(), initialSnapshot),
            clock = { 1_000L },
            newId = { "journal-command" },
            realtimeEnabled = false,
        )
        try {
            withTimeout(2_000) { controller.state.first { it.connection == ConnectionStatus.CONNECTED } }
            controller.selectJournalDate(date, zoneId)
            withTimeout(2_000) { controller.state.first { it.journal.day == initialDay } }

            controller.saveJournalChange(date, zoneId, change, 1)
            val completed = withTimeout(2_000) {
                controller.state.first { it.journal.lastSavedChange == change }
            }

            assertEquals(savedDay, completed.journal.day)
            assertEquals(change, mutation?.change)
            assertEquals(1L, mutation?.expectedJournalRevision)
            assertTrue(mutation != null)
            assertFalse(completed.journal.saving)
            assertNull(completed.journal.error)
        } finally {
            controller.close()
        }
    }

    @Test
    fun `rejected journal mutation keeps the editor unacknowledged`() = runBlocking {
        val date = "2026-12-09"
        val zoneId = "Asia/Seoul"
        val initialSnapshot = snapshot(1_000L, 1).copy(journalRevision = 1)
        val initialDay = JournalDay(date, 1, emptyList(), emptyList(), emptyList())
        val change = JournalChange.SaveObservation("observation-1", 910, "기록")
        val controller = StintController(
            client = client { request ->
                when {
                    request.url.encodedPath.endsWith("/v1/snapshot") -> jsonResponse(initialSnapshot)
                    request.url.encodedPath.endsWith("/v1/journal/$date") && request.method == HttpMethod.Put ->
                        jsonResponse(ApiError("invalid_request", "기록 내용을 확인해 주세요."), HttpStatusCode.BadRequest)
                    request.url.encodedPath.endsWith("/v1/journal/$date") -> jsonResponse(initialDay)
                    else -> error("Unexpected request ${request.method} ${request.url}")
                }
            },
            localStore = FakeStore(settings(), initialSnapshot),
            clock = { 1_000L },
            newId = { "journal-command" },
            realtimeEnabled = false,
        )
        try {
            withTimeout(2_000) { controller.state.first { it.connection == ConnectionStatus.CONNECTED } }
            controller.selectJournalDate(date, zoneId)
            withTimeout(2_000) { controller.state.first { it.journal.day == initialDay } }

            controller.saveJournalChange(date, zoneId, change, 1)
            val failed = withTimeout(2_000) { controller.state.first { it.journal.error != null } }

            assertEquals("기록 내용을 확인해 주세요.", failed.journal.error)
            assertNull(failed.journal.lastSavedChange)
            assertEquals(initialDay, failed.journal.day)
            assertFalse(failed.journal.saving)
        } finally {
            controller.close()
        }
    }

    @Test
    fun `retry after a saved journal reload failure reconciles by stable observation id`() = runBlocking {
        val date = "2026-12-09"
        val zoneId = "Asia/Seoul"
        val initialSnapshot = snapshot(1_000L, 1).copy(journalRevision = 1)
        val savedSnapshot = initialSnapshot.copy(revision = 2, journalRevision = 2)
        val initialDay = JournalDay(date, 1, emptyList(), emptyList(), emptyList())
        val change = JournalChange.SaveObservation("stable-observation", 910, "막막해서 잠시 멈췄다")
        val savedDay = JournalDay(
            date,
            2,
            listOf(Observation("stable-observation", 910, 1_100L, "막막해서 잠시 멈췄다")),
            emptyList(),
            emptyList(),
        )
        var reads = 0
        var writes = 0
        val writtenIds = mutableListOf<String>()
        val controller = StintController(
            client = client { request ->
                when {
                    request.url.encodedPath.endsWith("/v1/snapshot") -> jsonResponse(initialSnapshot)
                    request.url.encodedPath.endsWith("/v1/journal/$date") && request.method == HttpMethod.Put -> {
                        writes += 1
                        val body = json.decodeFromString<JournalMutationRequest>(request.body.text())
                        writtenIds += (body.change as JournalChange.SaveObservation).id
                        if (writes == 1) {
                            jsonResponse(savedSnapshot)
                        } else {
                            jsonResponse(
                                ApiError("revision_conflict", "changed", savedSnapshot),
                                HttpStatusCode.Conflict,
                            )
                        }
                    }
                    request.url.encodedPath.endsWith("/v1/journal/$date") -> {
                        reads += 1
                        when (reads) {
                            1 -> jsonResponse(initialDay)
                            2 -> throw TestTimeout()
                            else -> jsonResponse(savedDay)
                        }
                    }
                    else -> error("Unexpected request ${request.method} ${request.url}")
                }
            },
            localStore = FakeStore(settings(), initialSnapshot),
            clock = { 1_000L },
            newId = { "journal-command-$writes" },
            realtimeEnabled = false,
        )
        try {
            withTimeout(2_000) { controller.state.first { it.connection == ConnectionStatus.CONNECTED } }
            controller.selectJournalDate(date, zoneId)
            withTimeout(2_000) { controller.state.first { it.journal.day == initialDay } }

            controller.saveJournalChange(date, zoneId, change, 1)
            withTimeout(2_000) { controller.state.first { it.journal.error?.contains("저장됐지만") == true } }
            controller.saveJournalChange(date, zoneId, change, 1)
            val reconciled = withTimeout(2_000) {
                controller.state.first { it.journal.lastSavedChange == change }
            }

            assertEquals(savedDay, reconciled.journal.day)
            assertEquals(listOf("stable-observation", "stable-observation"), writtenIds)
            assertEquals(2, writes)
            assertFalse(reconciled.journal.saving)
        } finally {
            controller.close()
        }
    }

    @Test
    fun `domain change during journal load triggers a follow up read`() = runBlocking {
        val date = "2026-12-09"
        val zoneId = "Asia/Seoul"
        val originalSession = FocusSession(
            id = "session-1",
            subjectId = "study",
            startedAtEpochMs = 1_000L,
            endedAtEpochMs = 2_000L,
            durationSeconds = 1,
            mode = TimerMode.COUNTDOWN,
        )
        val updatedSession = originalSession.copy(memo = "집중 전보다 마음이 가벼워졌다")
        val initialSnapshot = snapshot(1_000L, 1).copy(journalRevision = 1, sessions = listOf(originalSession))
        val updatedSnapshot = initialSnapshot.copy(
            serverNowEpochMs = 1_100L,
            revision = 2,
            sessions = listOf(updatedSession),
        )
        val staleDay = JournalDay(date, 1, emptyList(), emptyList(), listOf(originalSession))
        val currentDay = staleDay.copy(sessions = listOf(updatedSession))
        val firstReadStarted = CompletableDeferred<Unit>()
        val releaseFirstRead = CompletableDeferred<Unit>()
        var reads = 0
        val controller = StintController(
            client = client { request ->
                when {
                    request.url.encodedPath.endsWith("/v1/snapshot") -> jsonResponse(initialSnapshot)
                    request.url.encodedPath.endsWith("/v1/sessions/session-1/memo") -> jsonResponse(updatedSnapshot)
                    request.url.encodedPath.endsWith("/v1/journal/$date") -> {
                        reads += 1
                        if (reads == 1) {
                            firstReadStarted.complete(Unit)
                            releaseFirstRead.await()
                            jsonResponse(staleDay)
                        } else {
                            jsonResponse(currentDay)
                        }
                    }
                    else -> error("Unexpected request ${request.method} ${request.url}")
                }
            },
            localStore = FakeStore(settings(), initialSnapshot),
            clock = { 1_000L },
            newId = { "domain-change" },
            realtimeEnabled = false,
        )
        try {
            withTimeout(2_000) { controller.state.first { it.connection == ConnectionStatus.CONNECTED } }
            controller.selectJournalDate(date, zoneId)
            withTimeout(2_000) { firstReadStarted.await() }

            controller.saveMemo("session-1", updatedSession.memo)
            withTimeout(2_000) { controller.state.first { it.snapshot?.revision == 2L } }
            releaseFirstRead.complete(Unit)
            val refreshed = withTimeout(2_000) { controller.state.first { it.journal.day == currentDay } }

            assertEquals(2, reads)
            assertEquals(updatedSession.memo, refreshed.journal.day?.sessions?.single()?.memo)
        } finally {
            releaseFirstRead.complete(Unit)
            controller.close()
        }
    }

    @Test
    fun `habit mutation acknowledges only after the updated dashboard is loaded`() = runBlocking {
        val habit = Habit(
            id = "reading",
            name = "독서",
            regularAction = "10쪽 읽기",
            tinyAction = "1쪽 읽기",
            startsOn = "2026-12-12",
            scheduleZoneId = "Asia/Seoul",
        )
        val initialSnapshot = snapshot(1_000L, 1).copy(habitRevision = 1)
        val initialDashboard = HabitDashboard(
            revision = 1,
            rows = listOf(HabitDashboardRow(habit, "2026-12-15", currentStreakDays = 3)),
        )
        val change = HabitChange.SetCompletion(
            id = habit.id,
            expectedDate = "2026-12-15",
            kind = HabitCompletionKind.TINY,
        )
        val savedDashboard = HabitDashboard(
            revision = 2,
            rows = listOf(
                HabitDashboardRow(
                    habit = habit,
                    effectiveDate = "2026-12-15",
                    completion = HabitCompletionKind.TINY,
                    currentStreakDays = 4,
                ),
            ),
        )
        var reads = 0
        var writes = 0
        var mutation: HabitMutationRequest? = null
        val mutationStarted = CompletableDeferred<Unit>()
        val releaseMutation = CompletableDeferred<Unit>()
        val controller = StintController(
            client = client { request ->
                when {
                    request.url.encodedPath.endsWith("/v1/snapshot") -> jsonResponse(initialSnapshot)
                    request.url.encodedPath.endsWith("/v1/habits") && request.method == HttpMethod.Put -> {
                        writes += 1
                        mutation = json.decodeFromString(request.body.text())
                        mutationStarted.complete(Unit)
                        releaseMutation.await()
                        jsonResponse(initialSnapshot.copy(revision = 2, habitRevision = 2))
                    }
                    request.url.encodedPath.endsWith("/v1/habits") -> {
                        reads += 1
                        jsonResponse(if (reads == 1) initialDashboard else savedDashboard)
                    }
                    else -> error("Unexpected request ${request.method} ${request.url}")
                }
            },
            localStore = FakeStore(settings(), initialSnapshot),
            clock = { 1_000L },
            newId = { "habit-command" },
            realtimeEnabled = false,
        )
        try {
            withTimeout(2_000) { controller.state.first { it.connection == ConnectionStatus.CONNECTED } }
            controller.setHabitsOpen(true)
            withTimeout(2_000) { controller.state.first { it.habits.dashboard == initialDashboard } }

            controller.saveHabitChange(change, expectedHabitRevision = 1)
            withTimeout(2_000) { mutationStarted.await() }
            withTimeout(2_000) { controller.state.first { it.habits.saving } }
            controller.saveHabitChange(change, expectedHabitRevision = 1)
            releaseMutation.complete(Unit)
            val completed = withTimeout(2_000) {
                controller.state.first { it.habits.lastSavedChange == change }
            }

            assertEquals(savedDashboard, completed.habits.dashboard)
            assertEquals(change, mutation?.change)
            assertEquals(1L, mutation?.expectedHabitRevision)
            assertEquals(1, writes)
            assertEquals(2, reads)
            assertFalse(completed.habits.saving)
            assertNull(completed.habits.error)
        } finally {
            releaseMutation.complete(Unit)
            controller.close()
        }
    }

    @Test
    fun `habit read follows a newer snapshot marker before becoming current`() = runBlocking {
        val habit = Habit(
            id = "reading",
            name = "독서",
            regularAction = "10쪽 읽기",
            tinyAction = "1쪽 읽기",
            startsOn = "2026-12-12",
            scheduleZoneId = "Asia/Seoul",
        )
        val initialSnapshot = snapshot(1_000L, 1).copy(habitRevision = 1)
        val updatedSnapshot = initialSnapshot.copy(revision = 2, habitRevision = 2)
        val stale = HabitDashboard(1, listOf(HabitDashboardRow(habit, "2026-12-15", currentStreakDays = 3)))
        val current = HabitDashboard(2, listOf(HabitDashboardRow(habit, "2026-12-15", currentStreakDays = 4)))
        val firstReadStarted = CompletableDeferred<Unit>()
        val releaseFirstRead = CompletableDeferred<Unit>()
        var reads = 0
        val controller = StintController(
            client = client { request ->
                when {
                    request.url.encodedPath.endsWith("/v1/snapshot") -> jsonResponse(initialSnapshot)
                    request.url.encodedPath.endsWith("/v1/sessions/session-1/memo") -> jsonResponse(updatedSnapshot)
                    request.url.encodedPath.endsWith("/v1/habits") -> {
                        reads += 1
                        if (reads == 1) {
                            firstReadStarted.complete(Unit)
                            releaseFirstRead.await()
                            jsonResponse(stale)
                        } else {
                            jsonResponse(current)
                        }
                    }
                    else -> error("Unexpected request ${request.method} ${request.url}")
                }
            },
            localStore = FakeStore(settings(), initialSnapshot),
            clock = { 1_000L },
            newId = { "habit-marker-$reads" },
            realtimeEnabled = false,
        )
        try {
            withTimeout(2_000) { controller.state.first { it.connection == ConnectionStatus.CONNECTED } }
            controller.setHabitsOpen(true)
            withTimeout(2_000) { firstReadStarted.await() }

            controller.saveMemo("session-1", "메모")
            withTimeout(2_000) { controller.state.first { it.snapshot?.habitRevision == 2L } }
            releaseFirstRead.complete(Unit)
            val refreshed = withTimeout(2_000) { controller.state.first { it.habits.dashboard == current } }

            assertEquals(2, reads)
            assertEquals(4, refreshed.habits.dashboard?.rows?.single()?.currentStreakDays)
        } finally {
            releaseFirstRead.complete(Unit)
            controller.close()
        }
    }

    private fun client(
        codec: Json = json,
        handler: suspend MockRequestHandleScope.(HttpRequestData) -> HttpResponseData,
    ): HttpClient =
        HttpClient(MockEngine(handler)) {
            expectSuccess = false
            install(ContentNegotiation) { json(codec) }
        }

    private fun settings(baseUrl: String = "https://stint.example") = ConnectionSettings(
        baseUrl = baseUrl,
        token = if (baseUrl.contains("old")) "old-token" else "token",
        deviceId = "device",
        deviceName = "test",
    )

    private fun snapshot(
        serverNow: Long,
        revision: Long,
        status: TimerStatus = TimerStatus.IDLE,
    ) = Snapshot(
        serverNowEpochMs = serverNow,
        revision = revision,
        subjects = listOf(Subject("study", "공부")),
        timer = TimerState(subjectId = "study", status = status),
    )

    private inline fun <reified T> MockRequestHandleScope.jsonResponse(
        value: T,
        status: HttpStatusCode = HttpStatusCode.OK,
    ): HttpResponseData = respond(
        content = json.encodeToString(value),
        status = status,
        headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
    )

    private fun OutgoingContent.text(): String = when (this) {
        is TextContent -> text
        is OutgoingContent.ByteArrayContent -> bytes().decodeToString()
        else -> toString()
    }

    private class TestTimeout : Exception("timeout")

    private class FakeStore(
        initialSettings: ConnectionSettings,
        initialSnapshot: Snapshot?,
        initialClockStyle: TimerClockStyle = TimerClockStyle.ORBIT,
    ) : LocalStore {
        private var settings = initialSettings
        private var snapshot = initialSnapshot
        private var snapshotIdentity = identity(initialSettings)
        var delayLoads = false
        var beforeSnapshotSave: ((Snapshot) -> Unit)? = null
        private var clockStyle = initialClockStyle
        private var background = AppBackground.CREAM
        var failClockSave = false
        var failBackgroundSave = false
        val savedRevisions = mutableListOf<Long>()
        val savedIdentityRevisions = mutableListOf<Pair<String, Long>>()

        override fun loadSettings(): ConnectionSettings = settings

        override fun saveSettings(settings: ConnectionSettings) {
            this.settings = settings
        }

        override fun loadSnapshot(): Snapshot? =
            snapshot.takeIf { snapshotIdentity == identity(settings) && !delayLoads }

        override fun saveSnapshot(snapshot: Snapshot) {
            beforeSnapshotSave?.invoke(snapshot)
            this.snapshot = snapshot
            snapshotIdentity = identity(settings)
            savedRevisions += snapshot.revision
            savedIdentityRevisions += identity(settings) to snapshot.revision
        }

        override fun loadClockStyle(): TimerClockStyle = clockStyle

        override fun saveClockStyle(style: TimerClockStyle) {
            check(!failClockSave) { "injected clock style save failure" }
            clockStyle = style
        }
        override fun loadBackground(): AppBackground = background
        override fun saveBackground(background: AppBackground) {
            check(!failBackgroundSave) { "injected background save failure" }
            this.background = background
        }

        private fun identity(settings: ConnectionSettings) = "${settings.baseUrl}:${settings.token}"
    }
}
