package luna.assistant.schedule

import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.boolean
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import luna.assistant.db.AssistantDatabase
import java.nio.file.Path
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.atomic.AtomicLong
import kotlin.io.path.createDirectories
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AssistantScheduleRunNowToolTest {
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
                .createTempDirectory("luna-run-now-test")
                .createDirectories()
        db = AssistantDatabase.connect(dbPath = tempDir.resolve("run-now.db").toString())
        clockMs = AtomicLong(System.currentTimeMillis())
    }

    @AfterTest
    fun tearDown() {
        db.close()
    }

    private fun repository(): ScheduledPromptRepository =
        SqliteScheduledPromptRepository(sqlite = db.sqlite, maxActivePerPrincipal = 10, clock = { clockMs.get() })

    private fun handler(
        repo: ScheduledPromptRepository,
        manualTrigger: ScheduledPromptTrigger? = null,
    ): AssistantScheduleToolHandler =
        AssistantScheduleToolHandler(
            repository = repo,
            defaultTimezone = taipei,
            clock = { clockMs.get() },
            manualTrigger = manualTrigger,
        )

    private suspend fun createOwnedSchedule(
        repo: ScheduledPromptRepository,
        owner: ScheduleOwner = alice,
        status: ScheduledPromptStatus = ScheduledPromptStatus.ACTIVE,
    ): ScheduledPrompt {
        val created =
            repo.create(
                ScheduledPromptDraft(
                    owner = owner,
                    content =
                        ScheduleContent(
                            title = "每日帳單檢查",
                            prompt = "檢查新帳單並記錄支出",
                            notifyMode = NotifyMode.CONDITIONAL,
                        ),
                    rule = ScheduleRule(ScheduleSpec.Daily(LocalTime.of(9, 0)), taipei),
                ),
            )
        if (status != ScheduledPromptStatus.ACTIVE) {
            repo.update(owner.assistantUserId, created.id, ScheduledPromptUpdate(status = status))
        }
        return requireNotNull(repo.findById(owner.assistantUserId, created.id))
    }

    @Test
    fun `run-now queues the owned schedule in every status without mutating state or next run time`() =
        runTest {
            val repo = repository()
            for (status in ScheduledPromptStatus.entries) {
                val prompt = createOwnedSchedule(repo, status = status)
                val triggered = mutableListOf<ScheduledPrompt>()
                val tool =
                    handler(
                        repo,
                        ScheduledPromptTrigger {
                            triggered += it
                            true
                        },
                    )

                val result =
                    tool.execute(
                        toolName = "schedule_run_now",
                        arguments = buildJsonObject { put("schedule_id", prompt.id) },
                        owner = alice,
                    )

                assertTrue(result is ScheduleToolResult.Success, "$status schedule must queue for manual run, got $result")
                val payload = (result as ScheduleToolResult.Success).payload
                assertEquals(prompt.id, payload["schedule_id"]!!.jsonPrimitive.content, "Payload must echo the schedule id")
                assertEquals("每日帳單檢查", payload["title"]!!.jsonPrimitive.content, "Payload must carry the schedule title")
                assertEquals(status.name, payload["status"]!!.jsonPrimitive.content, "Payload must report the stored status")
                assertEquals("CONDITIONAL", payload["notify_mode"]!!.jsonPrimitive.content, "Payload must carry the notify mode")
                assertEquals(true, payload["queued"]!!.jsonPrimitive.boolean, "Payload must report queued=true")
                assertEquals(listOf(prompt), triggered, "Trigger must receive exactly the stored ScheduledPrompt")

                val after = requireNotNull(repo.findById(alice.assistantUserId, prompt.id))
                assertEquals(prompt.state.status, after.state.status, "Manual run must not change the stored status")
                assertEquals(
                    prompt.state.nextRunAtMs,
                    after.state.nextRunAtMs,
                    "Manual run must not change the next run time",
                )
            }
        }

    @Test
    fun `run-now rejects another principal's schedule without invoking the trigger`() =
        runTest {
            val repo = repository()
            val prompt = createOwnedSchedule(repo)
            var triggerCalls = 0
            val tool =
                handler(
                    repo,
                    ScheduledPromptTrigger {
                        triggerCalls += 1
                        true
                    },
                )

            val result =
                tool.execute(
                    toolName = "schedule_run_now",
                    arguments = buildJsonObject { put("schedule_id", prompt.id) },
                    owner = bob,
                )

            assertTrue(result is ScheduleToolResult.Failure, "Cross-principal run-now must fail cleanly")
            assertTrue(
                result.message.contains("not found"),
                "Cross-principal run-now must report the schedule as not found",
            )
            assertEquals(0, triggerCalls, "Cross-principal run-now must never invoke the trigger")
        }

    @Test
    fun `run-now fails cleanly on invalid input missing trigger declined queue or throwing trigger`() =
        runTest {
            val repo = repository()
            val prompt = createOwnedSchedule(repo)

            val missingId =
                handler(repo).execute("schedule_run_now", buildJsonObject {}, alice)
            assertTrue(missingId is ScheduleToolResult.Failure, "Missing schedule_id must fail cleanly")
            assertTrue(missingId.message.contains("schedule_id"), "Missing schedule_id error must name the field")

            val blankId =
                handler(repo).execute(
                    "schedule_run_now",
                    buildJsonObject { put("schedule_id", "   ") },
                    alice,
                )
            assertTrue(blankId is ScheduleToolResult.Failure, "Blank schedule_id must fail cleanly")
            assertTrue(blankId.message.contains("schedule_id"), "Blank schedule_id error must name the field")

            val unknownId =
                handler(repo).execute(
                    "schedule_run_now",
                    buildJsonObject { put("schedule_id", "does-not-exist") },
                    alice,
                )
            assertTrue(unknownId is ScheduleToolResult.Failure, "Unknown schedule_id must fail cleanly")
            assertTrue(unknownId.message.contains("not found"), "Unknown schedule_id error must report not found")

            val noTrigger = handler(repo).execute("schedule_run_now", buildJsonObject { put("schedule_id", prompt.id) }, alice)
            assertTrue(noTrigger is ScheduleToolResult.Failure, "Null manualTrigger must fail cleanly")
            assertTrue(
                noTrigger.message.contains("immediate schedule execution is not available"),
                "Null manualTrigger error must explain unavailability",
            )

            val declined =
                handler(
                    repo,
                    ScheduledPromptTrigger { false },
                ).execute("schedule_run_now", buildJsonObject { put("schedule_id", prompt.id) }, alice)
            assertTrue(declined is ScheduleToolResult.Failure, "Declined queueing must fail cleanly")
            assertTrue(declined.message.contains("failed to queue"), "Declined queueing error must explain the failure")

            val throwing =
                handler(
                    repo,
                    ScheduledPromptTrigger { throw IllegalStateException("queue backend down") },
                ).execute("schedule_run_now", buildJsonObject { put("schedule_id", prompt.id) }, alice)
            assertTrue(throwing is ScheduleToolResult.Failure, "Throwing trigger must fail cleanly")
            assertTrue(throwing.message.contains("queue backend down"), "Throwing trigger error must preserve the cause")
        }
}
