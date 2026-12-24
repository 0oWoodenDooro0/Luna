package luna.assistant.schedule

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import luna.assistant.db.AssistantDatabase
import java.nio.file.Path
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.createDirectories
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class AssistantScheduleToolHandlerTest {
    private val taipei: ZoneId = ZoneId.of("Asia/Taipei")
    private lateinit var tempDir: Path
    private lateinit var db: AssistantDatabase
    private lateinit var clockMs: AtomicLong

    private val alice = ScheduleOwner(assistantUserId = "alice", channel = "line", externalUserId = "U-alice")
    private val bob = ScheduleOwner(assistantUserId = "bob", channel = "line", externalUserId = "U-bob")

    @BeforeTest
    fun setUp() {
        tempDir =
            java.nio.file.Files
                .createTempDirectory("luna-schedule-tool-test")
                .createDirectories()
        db = AssistantDatabase.connect(dbPath = tempDir.resolve("assistant.db").toString())
        clockMs = AtomicLong(ZonedDateTime.of(2026, 12, 23, 9, 0, 0, 0, taipei).toInstant().toEpochMilli())
    }

    @AfterTest
    fun tearDown() {
        db.close()
    }

    private fun repository(maxActive: Int = 10): SqliteScheduledPromptRepository =
        SqliteScheduledPromptRepository(sqlite = db.sqlite, maxActivePerPrincipal = maxActive, clock = { clockMs.get() })

    private fun handler(repo: ScheduledPromptRepository = repository()): AssistantScheduleToolHandler =
        AssistantScheduleToolHandler(repository = repo, defaultTimezone = taipei, clock = { clockMs.get() })

    private fun ScheduleToolResult.Success.stringField(name: String): String = payload[name]!!.jsonPrimitive.content

    @Test
    fun `declarations expose the five schedule management tools`() {
        val declarations = handler().toolDeclarations()
        assertEquals(
            setOf("schedule_create", "schedule_list", "schedule_update", "schedule_delete", "schedule_run_now"),
            declarations.map { it.name }.toSet(),
        )
        assertTrue(
            declarations.all { !it.description.isNullOrBlank() },
            "every schedule tool declaration should include a description",
        )
    }

    @Test
    fun `create, list, update, and delete round-trip scoped to owner`() =
        runTest {
            val repo = repository()
            val tool = handler(repo)

            val created =
                tool.execute(
                    toolName = "schedule_create",
                    arguments =
                        buildJsonObject {
                            put("title", "Morning inbox")
                            put("prompt", "Check unread bills")
                            put("schedule_kind", "WEEKLY")
                            put("time_of_day", "08:30")
                            put(
                                "days_of_week",
                                buildJsonArray {
                                    add(JsonPrimitive(1))
                                    add(JsonPrimitive(5))
                                },
                            )
                            put("notify_mode", "CONDITIONAL")
                        },
                    owner = alice,
                ) as ScheduleToolResult.Success
            val scheduleId = created.stringField("id")
            assertEquals("WEEKLY", created.stringField("schedule_kind"))
            assertEquals("CONDITIONAL", created.stringField("notify_mode"))

            val aliceList = tool.execute("schedule_list", buildJsonObject {}, alice) as ScheduleToolResult.Success
            assertEquals(1, (aliceList.payload["schedules"] as JsonArray).size)

            val bobList = tool.execute("schedule_list", buildJsonObject {}, bob) as ScheduleToolResult.Success
            assertEquals(0, (bobList.payload["schedules"] as JsonArray).size)

            // Cross-principal update and delete fail safely
            assertTrue(
                tool.execute(
                    "schedule_update",
                    buildJsonObject {
                        put("schedule_id", scheduleId)
                        put("title", "Steal")
                    },
                    bob,
                ) is ScheduleToolResult.Failure,
                "bob must not update alice's schedule",
            )
            val bobDelete =
                tool.execute("schedule_delete", buildJsonObject { put("schedule_id", scheduleId) }, bob) as ScheduleToolResult.Success
            assertFalse(
                (bobDelete.payload["deleted"] as JsonPrimitive).boolean,
                "bob must not delete alice's schedule",
            )

            // Owner pauses and then resumes with updated time
            val paused =
                tool.execute(
                    "schedule_update",
                    buildJsonObject {
                        put("schedule_id", scheduleId)
                        put("status", "PAUSED")
                    },
                    alice,
                ) as ScheduleToolResult.Success
            assertEquals("PAUSED", paused.stringField("status"))

            val resumed =
                tool.execute(
                    "schedule_update",
                    buildJsonObject {
                        put("schedule_id", scheduleId)
                        put("status", "ACTIVE")
                        put("schedule_kind", "DAILY")
                        put("time_of_day", "10:00")
                    },
                    alice,
                ) as ScheduleToolResult.Success
            assertEquals("ACTIVE", resumed.stringField("status"))
            assertEquals("DAILY", resumed.stringField("schedule_kind"))

            val deleted =
                tool.execute("schedule_delete", buildJsonObject { put("schedule_id", scheduleId) }, alice) as ScheduleToolResult.Success
            assertTrue(
                (deleted.payload["deleted"] as JsonPrimitive).boolean,
                "owner should be able to delete own schedule",
            )
        }

    @Test
    fun `create supports ONCE, MONTHLY, and INTERVAL schedules`() =
        runTest {
            val tool = handler()

            val once =
                tool.execute(
                    "schedule_create",
                    buildJsonObject {
                        put("title", "One-shot reminder")
                        put("prompt", "Pay rent")
                        put("schedule_kind", "ONCE")
                        put("run_at", "2026-12-23T12:00:00+08:00")
                    },
                    alice,
                )
            assertTrue(once is ScheduleToolResult.Success, "valid ONCE schedule should succeed: $once")

            val monthly =
                tool.execute(
                    "schedule_create",
                    buildJsonObject {
                        put("title", "Month-end summary")
                        put("prompt", "Summarize expenses")
                        put("schedule_kind", "MONTHLY")
                        put("day_of_month", 31)
                        put("time_of_day", "21:00")
                    },
                    alice,
                )
            assertTrue(monthly is ScheduleToolResult.Success, "valid MONTHLY schedule should succeed: $monthly")

            val interval =
                tool.execute(
                    "schedule_create",
                    buildJsonObject {
                        put("title", "Inbox watch")
                        put("prompt", "Check urgent mail")
                        put("schedule_kind", "INTERVAL")
                        put("interval_minutes", 15)
                    },
                    alice,
                )
            assertTrue(interval is ScheduleToolResult.Success, "valid INTERVAL schedule should succeed: $interval")
        }

    @Test
    fun `rejects invalid inputs, boundaries, and unknown tools`() =
        runTest {
            val tool = handler()
            val invalidCases =
                listOf(
                    // Interval below 15 minutes
                    buildJsonObject {
                        put("title", "Bad interval")
                        put("prompt", "p")
                        put("schedule_kind", "INTERVAL")
                        put("interval_minutes", 14)
                    },
                    // Invalid time_of_day
                    buildJsonObject {
                        put("title", "Bad time")
                        put("prompt", "p")
                        put("schedule_kind", "DAILY")
                        put("time_of_day", "25:00")
                    },
                    buildJsonObject {
                        put("title", "Bad minute")
                        put("prompt", "p")
                        put("schedule_kind", "DAILY")
                        put("time_of_day", "09:60")
                    },
                    // Invalid days_of_week
                    buildJsonObject {
                        put("title", "Empty days")
                        put("prompt", "p")
                        put("schedule_kind", "WEEKLY")
                        put("time_of_day", "09:00")
                        put("days_of_week", buildJsonArray {})
                    },
                    buildJsonObject {
                        put("title", "Day 8")
                        put("prompt", "p")
                        put("schedule_kind", "WEEKLY")
                        put("time_of_day", "09:00")
                        put("days_of_week", buildJsonArray { add(JsonPrimitive(8)) })
                    },
                    buildJsonObject {
                        put("title", "Day 0")
                        put("prompt", "p")
                        put("schedule_kind", "WEEKLY")
                        put("time_of_day", "09:00")
                        put("days_of_week", buildJsonArray { add(JsonPrimitive(0)) })
                    },
                    // Invalid day_of_month
                    buildJsonObject {
                        put("title", "DOM 0")
                        put("prompt", "p")
                        put("schedule_kind", "MONTHLY")
                        put("time_of_day", "09:00")
                        put("day_of_month", 0)
                    },
                    buildJsonObject {
                        put("title", "DOM 32")
                        put("prompt", "p")
                        put("schedule_kind", "MONTHLY")
                        put("time_of_day", "09:00")
                        put("day_of_month", 32)
                    },
                    // Past and malformed ONCE timestamps
                    buildJsonObject {
                        put("title", "Past once")
                        put("prompt", "p")
                        put("schedule_kind", "ONCE")
                        put("run_at", "2026-12-23T08:59:00+08:00")
                    },
                    buildJsonObject {
                        put("title", "Exact now once")
                        put("prompt", "p")
                        put("schedule_kind", "ONCE")
                        put("run_at", "2026-12-23T09:00:00+08:00")
                    },
                    buildJsonObject {
                        put("title", "Malformed once")
                        put("prompt", "p")
                        put("schedule_kind", "ONCE")
                        put("run_at", "tomorrow morning")
                    },
                    // Blank title / prompt / too long title
                    buildJsonObject {
                        put("title", "   ")
                        put("prompt", "p")
                        put("schedule_kind", "INTERVAL")
                        put("interval_minutes", 30)
                    },
                    buildJsonObject {
                        put("title", "t")
                        put("prompt", " ")
                        put("schedule_kind", "INTERVAL")
                        put("interval_minutes", 30)
                    },
                    buildJsonObject {
                        put("title", "x".repeat(121))
                        put("prompt", "p")
                        put("schedule_kind", "INTERVAL")
                        put("interval_minutes", 30)
                    },
                    // Invalid timezone / notify_mode / schedule_kind
                    buildJsonObject {
                        put("title", "t")
                        put("prompt", "p")
                        put("schedule_kind", "INTERVAL")
                        put("interval_minutes", 30)
                        put("timezone", "Mars/Olympus")
                    },
                    buildJsonObject {
                        put("title", "t")
                        put("prompt", "p")
                        put("schedule_kind", "INTERVAL")
                        put("interval_minutes", 30)
                        put("notify_mode", "SOMETIMES")
                    },
                    buildJsonObject {
                        put("title", "t")
                        put("prompt", "p")
                        put("schedule_kind", "CRON")
                    },
                )

            for (args in invalidCases) {
                val res = tool.execute("schedule_create", args, alice)
                assertTrue(res is ScheduleToolResult.Failure, "expected failure for args=$args but got $res")
            }

            assertTrue(
                tool.execute("schedule_list", buildJsonObject {}, alice.copy(assistantUserId = " ")) is ScheduleToolResult.Failure,
                "blank assistantUserId should be rejected",
            )
            assertTrue(
                tool.execute("unknown_tool", buildJsonObject {}, alice) is ScheduleToolResult.Failure,
                "unknown tool name should be rejected",
            )
        }

    @Test
    fun `update rejects invalid status and timing edits without schedule_kind`() =
        runTest {
            val tool = handler()
            val created =
                tool.execute(
                    "schedule_create",
                    buildJsonObject {
                        put("title", "Daily")
                        put("prompt", "Check")
                        put("schedule_kind", "DAILY")
                        put("time_of_day", "09:00")
                    },
                    alice,
                ) as ScheduleToolResult.Success
            val id = created.stringField("id")

            assertTrue(
                tool.execute(
                    "schedule_update",
                    buildJsonObject {
                        put("schedule_id", id)
                        put("status", "COMPLETED")
                    },
                    alice,
                ) is ScheduleToolResult.Failure,
                "setting status=COMPLETED via update should be rejected",
            )
            assertTrue(
                tool.execute(
                    "schedule_update",
                    buildJsonObject {
                        put("schedule_id", id)
                        put("time_of_day", "10:00")
                    },
                    alice,
                ) is ScheduleToolResult.Failure,
                "modifying timing without schedule_kind should be rejected",
            )
        }

    @Test
    fun `returns Failure on active cap exceeded and fails open on storage errors`() =
        runTest {
            val capped = handler(repository(maxActive = 1))
            assertTrue(
                capped.execute(
                    "schedule_create",
                    buildJsonObject {
                        put("title", "First")
                        put("prompt", "p")
                        put("schedule_kind", "INTERVAL")
                        put("interval_minutes", 30)
                    },
                    alice,
                ) is ScheduleToolResult.Success,
                "first schedule within active cap should succeed",
            )
            assertTrue(
                capped.execute(
                    "schedule_create",
                    buildJsonObject {
                        put("title", "Second")
                        put("prompt", "p")
                        put("schedule_kind", "INTERVAL")
                        put("interval_minutes", 30)
                    },
                    alice,
                ) is ScheduleToolResult.Failure,
                "second schedule exceeding active cap should fail",
            )

            val failingHandler =
                handler(
                    object : ScheduledPromptRepository {
                        override suspend fun create(draft: ScheduledPromptDraft): ScheduledPrompt = error("db down")

                        override suspend fun listByPrincipal(assistantUserId: String): List<ScheduledPrompt> = error("db down")

                        override suspend fun findById(
                            assistantUserId: String,
                            id: String,
                        ): ScheduledPrompt? = error("db down")

                        override suspend fun update(
                            assistantUserId: String,
                            id: String,
                            update: ScheduledPromptUpdate,
                        ): ScheduledPrompt? = error("db down")

                        override suspend fun delete(
                            assistantUserId: String,
                            id: String,
                        ): Boolean = error("db down")

                        override suspend fun claimDuePrompts(
                            nowMs: Long,
                            limit: Int,
                        ): List<DueScheduledPromptClaim> = error("db down")

                        override suspend fun recordSuccess(
                            id: String,
                            runAtMs: Long,
                        ) = error("db down")

                        override suspend fun recordSilentSkip(
                            id: String,
                            runAtMs: Long,
                        ) = error("db down")

                        override suspend fun recordFailure(
                            id: String,
                            runAtMs: Long,
                            errorMessage: String,
                        ): ScheduleFailureOutcome = error("db down")

                        override suspend fun recordManualFailure(
                            id: String,
                            runAtMs: Long,
                            errorMessage: String,
                        ) = error("db down")
                    },
                )

            assertTrue(
                failingHandler.execute("schedule_list", JsonObject(emptyMap()), alice) is ScheduleToolResult.Failure,
                "storage failure must fail open with Failure result",
            )
        }
}
