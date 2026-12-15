package dev.stint.server

import dev.stint.shared.MutationContext
import dev.stint.shared.DayPlan
import dev.stint.shared.HourPlan
import dev.stint.shared.HabitChange
import dev.stint.shared.HabitCompletionKind
import dev.stint.shared.HabitDashboard
import dev.stint.shared.HabitMutationRequest
import dev.stint.shared.HabitRecoveryResponse
import dev.stint.shared.JournalChange
import dev.stint.shared.JournalDay
import dev.stint.shared.JournalMutationRequest
import dev.stint.shared.PlanCycle
import dev.stint.shared.SaveHourPlanRequest
import dev.stint.shared.SavePlanDefaultRequest
import dev.stint.shared.Snapshot
import dev.stint.shared.TimerAction
import dev.stint.shared.TimerCommand
import io.ktor.client.request.get
import io.ktor.client.request.header
import io.ktor.client.request.post
import io.ktor.client.request.put
import io.ktor.client.request.setBody
import io.ktor.client.statement.bodyAsText
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.contentType
import io.ktor.server.testing.testApplication
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import org.junit.jupiter.api.Assumptions.assumeTrue
import java.time.LocalDate
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class ApiIntegrationTest {
    @Test
    fun `health is public while snapshots require auth and bounded device headers`() {
        val testConfig = testConfigOrSkip()
        val database = Database(testConfig)
        reset(database)

        testApplication {
            application { stintModule(testConfig, database, Clock { 10_000 }) }

            assertEquals(HttpStatusCode.OK, client.get("/health").status)
            assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/snapshot").status)
            assertEquals(
                HttpStatusCode.BadRequest,
                client.get("/v1/snapshot") {
                    header(HttpHeaders.Authorization, "Bearer ${testConfig.authToken}")
                }.status,
            )
            assertEquals(
                HttpStatusCode.OK,
                client.get("/v1/snapshot") {
                    header(HttpHeaders.Authorization, "Bearer ${testConfig.authToken}")
                    header("X-Device-Id", "integration-test")
                    header("X-Device-Name", "%EB%A7%A5%EB%B6%81")
                }.status,
            )
            val koreanDeviceCommand = TimerCommand(
                context = MutationContext("korean-device", 0, "integration-test", "맥북"),
                action = TimerAction.START,
                subjectId = "study",
            )
            assertEquals(
                HttpStatusCode.OK,
                client.post("/v1/timer/commands") {
                    header(HttpHeaders.Authorization, "Bearer ${testConfig.authToken}")
                    header("X-Device-Id", "integration-test")
                    header("X-Device-Name", "%EB%A7%A5%EB%B6%81")
                    contentType(ContentType.Application.Json)
                    setBody(Json.encodeToString(koreanDeviceCommand))
                }.status,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                client.post("/v1/timer/commands") {
                    header(HttpHeaders.Authorization, "Bearer ${testConfig.authToken}")
                    header("X-Device-Id", "integration-test")
                    header("X-Device-Name", "%EB%A7%A5%EB%B6%81")
                    contentType(ContentType.Application.Json)
                    setBody(
                        Json.encodeToString(
                            koreanDeviceCommand.copy(
                                context = koreanDeviceCommand.context.copy(
                                    commandId = "wrong-name",
                                    expectedRevision = 1,
                                    deviceName = "다른 기기",
                                ),
                            ),
                        ),
                    )
                }.status,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                client.get("/v1/snapshot") {
                    header(HttpHeaders.Authorization, "Bearer ${testConfig.authToken}")
                    header("X-Device-Id", "integration-test")
                    header("X-Device-Name", "%ZZ")
                }.status,
            )
            assertEquals(
                HttpStatusCode.BadRequest,
                client.post("/v1/timer/commands") {
                    header(HttpHeaders.Authorization, "Bearer ${testConfig.authToken}")
                    header("X-Device-Id", "integration-test")
                    header("X-Device-Name", "Integration test")
                    contentType(ContentType.Application.Json)
                    setBody("{not-json")
                }.status,
            )
        }
    }

    @Test
    fun `plan routes synchronize hour edits defaults and stale device conflicts`() {
        val testConfig = testConfigOrSkip()
        val database = Database(testConfig)
        reset(database)
        val json = Json { ignoreUnknownKeys = true }
        val authenticated: io.ktor.client.request.HttpRequestBuilder.() -> Unit = {
            header(HttpHeaders.Authorization, "Bearer ${testConfig.authToken}")
            header("X-Device-Id", "plan-device")
            header("X-Device-Name", "Plan%20device")
        }

        testApplication {
            application { stintModule(testConfig, database, Clock { 20_000 }) }

            assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/plans/2026-11-26").status)
            val emptyResponse = client.get("/v1/plans/2026-11-26") { authenticated() }
            assertEquals(HttpStatusCode.OK, emptyResponse.status)
            val empty = json.decodeFromString<DayPlan>(emptyResponse.bodyAsText())
            val snapshotResponse = client.get("/v1/snapshot") { authenticated() }
            val snapshot = json.decodeFromString<Snapshot>(snapshotResponse.bodyAsText())

            val save = SaveHourPlanRequest(
                context = MutationContext("api-plan", snapshot.revision, "plan-device", "Plan device"),
                expectedPlanRevision = empty.revision,
                plan = HourPlan(14, "자료 조사", PlanCycle.FIFTEEN_FIVE, listOf(13, 15, 15)),
            )
            val savedResponse = client.put("/v1/plans/2026-11-26/hours/14") {
                authenticated()
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(save))
            }
            assertEquals(HttpStatusCode.OK, savedResponse.status)
            val saved = json.decodeFromString<Snapshot>(savedResponse.bodyAsText())
            assertEquals(1, saved.planRevision)

            val staleResponse = client.put("/v1/plans/2026-11-26/hours/15") {
                authenticated()
                contentType(ContentType.Application.Json)
                setBody(
                    Json.encodeToString(
                        save.copy(
                            context = save.context.copy(commandId = "api-stale"),
                            plan = HourPlan(15, "오래된 변경", PlanCycle.TWENTY_FIVE_FIVE),
                        ),
                    ),
                )
            }
            assertEquals(HttpStatusCode.Conflict, staleResponse.status)

            val defaultResponse = client.put("/v1/plans/default") {
                authenticated()
                contentType(ContentType.Application.Json)
                setBody(
                    Json.encodeToString(
                        SavePlanDefaultRequest(
                            context = save.context.copy(commandId = "api-default"),
                            expectedPlanRevision = 1,
                            cycle = PlanCycle.TWENTY_FIVE_FIVE,
                        ),
                    ),
                )
            }
            assertEquals(HttpStatusCode.OK, defaultResponse.status)
            val actualResponse = client.get("/v1/plans/2026-11-26") { authenticated() }
            val actual = json.decodeFromString<DayPlan>(actualResponse.bodyAsText())
            assertEquals(2, actual.revision)
            assertEquals(PlanCycle.TWENTY_FIVE_FIVE, actual.defaultCycle)
            assertEquals(save.plan, actual.hours.single())
        }
    }

    @Test
    fun `journal routes save ten minute observations and reject stale or invalid ordering`() {
        val testConfig = testConfigOrSkip()
        val database = Database(testConfig)
        reset(database)
        val sessionStart = LocalDate.parse("2026-12-09")
            .atTime(15, 14)
            .atZone(ZoneId.of("Asia/Seoul"))
            .toInstant()
            .toEpochMilli()
        database.connection().use { connection ->
            connection.prepareStatement(
                """
                INSERT INTO focus_sessions(
                  id, subject_id, started_at_ms, ended_at_ms, duration_seconds, mode, memo, device_name, created_at_ms
                ) VALUES ('journal-session', 'study', ?, ?, 1500, 'COUNTDOWN', '시작했다', 'Test', ?)
                """.trimIndent(),
            ).use { statement ->
                statement.setLong(1, sessionStart)
                statement.setLong(2, sessionStart + 1_500_000)
                statement.setLong(3, sessionStart + 1_500_000)
                statement.executeUpdate()
            }
        }
        val json = Json { ignoreUnknownKeys = true }
        val authenticated: io.ktor.client.request.HttpRequestBuilder.() -> Unit = {
            header(HttpHeaders.Authorization, "Bearer ${testConfig.authToken}")
            header("X-Device-Id", "journal-device")
            header("X-Device-Name", "Journal%20device")
        }

        testApplication {
            application { stintModule(testConfig, database, Clock { 1_796_780_000_000 }) }

            assertEquals(
                HttpStatusCode.BadRequest,
                client.get("/v1/journal/2026-12-09") { authenticated() }.status,
            )
            val emptyResponse = client.get("/v1/journal/2026-12-09?zone=Asia%2FSeoul") { authenticated() }
            assertEquals(HttpStatusCode.OK, emptyResponse.status)
            val empty = json.decodeFromString<JournalDay>(emptyResponse.bodyAsText())
            assertEquals(0, empty.revision)
            assertTrue(empty.observations.isEmpty())
            assertEquals("journal-session", empty.sessions.single().id)

            val snapshot = json.decodeFromString<Snapshot>(
                client.get("/v1/snapshot") { authenticated() }.bodyAsText(),
            )
            val request = JournalMutationRequest(
                context = MutationContext("journal-save", snapshot.revision, "journal-device", "Journal device"),
                expectedJournalRevision = empty.revision,
                change = JournalChange.SaveObservation("entry-1", 15 * 60 + 10, " 막막해서 영상을 봤다. "),
            )
            val savedResponse = client.put("/v1/journal/2026-12-09?zone=Asia%2FSeoul") {
                authenticated()
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(request))
            }
            assertEquals(HttpStatusCode.OK, savedResponse.status)
            val saved = json.decodeFromString<Snapshot>(savedResponse.bodyAsText())
            assertEquals(1, saved.journalRevision)

            val staleResponse = client.put("/v1/journal/2026-12-09?zone=Asia%2FSeoul") {
                authenticated()
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(request.copy(context = request.context.copy(commandId = "journal-stale"))))
            }
            assertEquals(HttpStatusCode.Conflict, staleResponse.status)

            val invalidOrder = request.copy(
                context = request.context.copy(commandId = "journal-invalid", expectedRevision = saved.revision),
                expectedJournalRevision = 1,
                change = JournalChange.ReorderSlot(15 * 60 + 10, listOf("observation:missing")),
            )
            val invalidOrderResponse = client.put("/v1/journal/2026-12-09?zone=Asia%2FSeoul") {
                authenticated()
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(invalidOrder))
            }
            assertEquals(HttpStatusCode.BadRequest, invalidOrderResponse.status)

            var current = saved
            suspend fun mutate(commandId: String, change: JournalChange): Snapshot {
                val mutation = request.copy(
                    context = request.context.copy(commandId = commandId, expectedRevision = current.revision),
                    expectedJournalRevision = current.journalRevision ?: error("Missing journal revision"),
                    change = change,
                )
                val response = client.put("/v1/journal/2026-12-09?zone=Asia%2FSeoul") {
                    authenticated()
                    contentType(ContentType.Application.Json)
                    setBody(Json.encodeToString(mutation))
                }
                assertEquals(HttpStatusCode.OK, response.status)
                return json.decodeFromString<Snapshot>(response.bodyAsText()).also { current = it }
            }

            mutate("journal-save-second", JournalChange.SaveObservation("entry-2", 15 * 60 + 10, "잠깐 쉬었다."))
            mutate(
                "journal-reorder",
                JournalChange.ReorderSlot(
                    15 * 60 + 10,
                    listOf("session:journal-session", "observation:entry-2", "observation:entry-1"),
                ),
            )
            mutate("journal-edit", JournalChange.SaveObservation("entry-1", 15 * 60 + 10, "마음을 다시 살폈다."))

            val afterEdit = json.decodeFromString<JournalDay>(
                client.get("/v1/journal/2026-12-09?zone=Asia%2FSeoul") { authenticated() }.bodyAsText(),
            )
            assertEquals(
                listOf("session:journal-session", "observation:entry-2", "observation:entry-1"),
                afterEdit.orders.single().itemIds,
            )

            mutate("journal-move", JournalChange.SaveObservation("entry-1", 15 * 60 + 20, "마음을 다시 살폈다."))

            val actual = json.decodeFromString<JournalDay>(
                client.get("/v1/journal/2026-12-09?zone=Asia%2FSeoul") { authenticated() }.bodyAsText(),
            )
            assertEquals("마음을 다시 살폈다.", actual.observations.first { it.id == "entry-1" }.text)
            assertEquals(15 * 60 + 20, actual.observations.first { it.id == "entry-1" }.minuteOfDay)
            assertEquals(listOf("session:journal-session", "observation:entry-2"), actual.orders.single().itemIds)
        }
    }

    @Test
    fun `habit routes synchronize streaks and suppress recovery after a same day completion`() {
        val testConfig = testConfigOrSkip()
        val database = Database(testConfig)
        reset(database)
        val now = ZonedDateTime.of(2026, 12, 15, 10, 0, 0, 0, ZoneId.of("Asia/Seoul"))
            .toInstant().toEpochMilli()
        val json = Json { ignoreUnknownKeys = true }
        val authenticated: io.ktor.client.request.HttpRequestBuilder.() -> Unit = {
            header(HttpHeaders.Authorization, "Bearer ${testConfig.authToken}")
            header("X-Device-Id", "habit-device")
            header("X-Device-Name", "Habit%20device")
        }

        testApplication {
            application { stintModule(testConfig, database, Clock { now }) }

            assertEquals(HttpStatusCode.Unauthorized, client.get("/v1/habits").status)
            val snapshot = json.decodeFromString<Snapshot>(
                client.get("/v1/snapshot") { authenticated() }.bodyAsText(),
            )
            val create = HabitMutationRequest(
                context = MutationContext("habit-create", snapshot.revision, "habit-device", "Habit device"),
                expectedHabitRevision = snapshot.habitRevision ?: error("Missing habit revision"),
                change = HabitChange.Save("reading-daily", "독서", "10쪽 읽기", "1쪽 읽기", "Asia/Seoul"),
            )
            val createdResponse = client.put("/v1/habits") {
                authenticated()
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(create))
            }
            assertEquals(HttpStatusCode.OK, createdResponse.status)
            var current = json.decodeFromString<Snapshot>(createdResponse.bodyAsText())

            database.connection().use { connection ->
                connection.prepareStatement("UPDATE habits SET starts_on = '2026-12-13' WHERE id = 'reading-daily'")
                    .use { it.executeUpdate() }
                connection.prepareStatement(
                    """
                    INSERT INTO habit_completions(habit_id, completion_date, completion_kind, completed_at_ms)
                    VALUES ('reading-daily', '2026-12-13', 'REGULAR', ?)
                    """.trimIndent(),
                ).use { statement ->
                    statement.setLong(1, now - 2 * 24 * 60 * 60 * 1000L)
                    statement.executeUpdate()
                }
            }

            val missed = json.decodeFromString<HabitDashboard>(
                client.get("/v1/habits") { authenticated() }.bodyAsText(),
            ).rows.single()
            assertEquals(0, missed.currentStreakDays)
            assertTrue(missed.missedYesterday)
            val recoveryBefore = json.decodeFromString<HabitRecoveryResponse>(
                client.get("/v1/habits/recovery?date=2026-12-15&zone=Asia%2FSeoul") { authenticated() }.bodyAsText(),
            )
            assertEquals("1쪽 읽기", recoveryBefore.candidates.single().tinyAction)

            val complete = HabitMutationRequest(
                context = create.context.copy(commandId = "habit-complete", expectedRevision = current.revision),
                expectedHabitRevision = current.habitRevision ?: error("Missing habit revision"),
                change = HabitChange.SetCompletion("reading-daily", "2026-12-15", HabitCompletionKind.TINY),
            )
            val completedResponse = client.put("/v1/habits") {
                authenticated()
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(complete))
            }
            assertEquals(HttpStatusCode.OK, completedResponse.status)
            current = json.decodeFromString(completedResponse.bodyAsText())
            assertEquals(2, current.habitRevision)

            val completed = json.decodeFromString<HabitDashboard>(
                client.get("/v1/habits") { authenticated() }.bodyAsText(),
            ).rows.single()
            assertEquals(HabitCompletionKind.TINY, completed.completion)
            assertEquals(1, completed.currentStreakDays)
            assertTrue(
                json.decodeFromString<HabitRecoveryResponse>(
                    client.get("/v1/habits/recovery?date=2026-12-15&zone=Asia%2FSeoul") { authenticated() }
                        .bodyAsText(),
                ).candidates.isEmpty(),
            )

            val edit = HabitMutationRequest(
                context = create.context.copy(commandId = "habit-edit", expectedRevision = current.revision),
                expectedHabitRevision = current.habitRevision ?: error("Missing habit revision"),
                change = HabitChange.Save(
                    "reading-daily",
                    "매일 독서",
                    "10쪽 읽기",
                    "1쪽 읽기",
                    "America/New_York",
                ),
            )
            val editedResponse = client.put("/v1/habits") {
                authenticated()
                contentType(ContentType.Application.Json)
                setBody(Json.encodeToString(edit))
            }
            assertEquals(HttpStatusCode.OK, editedResponse.status)
            current = json.decodeFromString(editedResponse.bodyAsText())
            val edited = json.decodeFromString<HabitDashboard>(
                client.get("/v1/habits") { authenticated() }.bodyAsText(),
            ).rows.single()
            assertEquals("Asia/Seoul", edited.habit.scheduleZoneId)
            assertEquals("2026-12-13", edited.habit.startsOn)

            val archivedResponse = client.put("/v1/habits") {
                authenticated()
                contentType(ContentType.Application.Json)
                setBody(
                    Json.encodeToString(
                        HabitMutationRequest(
                            context = create.context.copy(
                                commandId = "habit-archive",
                                expectedRevision = current.revision,
                            ),
                            expectedHabitRevision = current.habitRevision ?: error("Missing habit revision"),
                            change = HabitChange.SetArchived("reading-daily", true),
                        ),
                    ),
                )
            }
            assertEquals(HttpStatusCode.OK, archivedResponse.status)
            val archived = json.decodeFromString<HabitDashboard>(
                client.get("/v1/habits") { authenticated() }.bodyAsText(),
            ).rows.single()
            assertTrue(archived.habit.archived)
            assertTrue(
                json.decodeFromString<HabitRecoveryResponse>(
                    client.get("/v1/habits/recovery?date=2026-12-15&zone=Asia%2FSeoul") { authenticated() }
                        .bodyAsText(),
                ).candidates.isEmpty(),
            )
        }
    }

    private fun testConfigOrSkip(): ServerConfig {
        val url = System.getenv("STINT_TEST_DB_URL")
        val user = System.getenv("STINT_TEST_DB_USER")
        val password = System.getenv("STINT_TEST_DB_PASSWORD")
        assumeTrue(!url.isNullOrBlank() && !user.isNullOrBlank() && password != null, "MySQL test environment is not configured")
        return ServerConfig(url!!, user!!, password!!, "test-token-that-is-long-enough", "127.0.0.1", 0)
    }

    private fun reset(database: Database) {
        database.migrate()
        database.connection().use { connection ->
            connection.createStatement().use { statement ->
                statement.execute("SET FOREIGN_KEY_CHECKS=0")
                listOf(
                    "processed_commands", "habit_completions", "habits", "journal_orders", "journal_observations", "hour_plans",
                    "recent_memos", "focus_sessions", "devices", "timer_state", "subjects",
                    "habit_state", "journal_state", "plan_state", "app_state",
                )
                    .forEach { statement.execute("TRUNCATE TABLE $it") }
                statement.execute("SET FOREIGN_KEY_CHECKS=1")
            }
        }
        database.migrate()
    }
}
