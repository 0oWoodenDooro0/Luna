package luna.assistant.schedule

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.jsonPrimitive
import luna.assistant.db.AssistantDatabase
import org.junit.jupiter.api.io.TempDir
import org.slf4j.LoggerFactory
import java.nio.file.Path
import java.sql.DriverManager
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.util.concurrent.atomic.AtomicLong
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class SqliteScheduledPipelinePersistenceTest {
    @TempDir
    lateinit var tempDir: Path

    private val taipei: ZoneId = ZoneId.of("Asia/Taipei")

    private fun epoch(
        year: Int,
        month: Int,
        day: Int,
        hour: Int,
        minute: Int,
    ): Long = ZonedDateTime.of(year, month, day, hour, minute, 0, 0, taipei).toInstant().toEpochMilli()

    private fun samplePipeline(threshold: Double = 0.75): ScheduledPipeline =
        ScheduledPipeline(
            steps =
                listOf(
                    PipelineStep.GmailFetchLabels(includeNames = listOf("帳單", "電子報"), excludeNames = listOf("舊")),
                    PipelineStep.GmailFetchMessages(
                        beforeDays = 1,
                        withinDays = 14,
                        onlyInbox = true,
                        excludeUserLabeled = true,
                        extraQuery = "category:updates",
                        maxMessages = 150,
                    ),
                    PipelineStep.DecisionFilterEmails(instruction = "排除廣告信", threshold = 0.8),
                    PipelineStep.DecisionChoiceLabel(
                        threshold = threshold,
                        labelDescriptions = mapOf("帳單" to "每月帳單與收據"),
                        instructionHint = "優先辨識帳單",
                    ),
                    PipelineStep.GmailApplyLabels(archive = true, markRead = false, addLabelNames = emptyList()),
                ),
        )

    private fun repo(
        db: AssistantDatabase,
        clockMs: AtomicLong,
    ): SqliteScheduledPromptRepository =
        SqliteScheduledPromptRepository(
            sqlite = db.sqlite,
            clock = { clockMs.get() },
        )

    private fun pipelineDraft(
        pipeline: ScheduledPipeline? = samplePipeline(),
        mode: ScheduleExecutionMode = ScheduleExecutionMode.PIPELINE,
        spec: ScheduleSpec = ScheduleSpec.Daily(LocalTime.of(9, 0)),
    ): ScheduledPromptDraft =
        ScheduledPromptDraft(
            owner = ScheduleOwner(assistantUserId = "alice", channel = "line", externalUserId = "U-alice"),
            content =
                ScheduleContent(
                    title = "Daily mail triage",
                    prompt = "每天分類信件",
                    notifyMode = NotifyMode.CONDITIONAL,
                    executionMode = mode,
                    pipeline = pipeline,
                ),
            rule = ScheduleRule(spec = spec, timezone = taipei),
        )

    @Test
    fun `round-trips PIPELINE schedules across create, list, find, and claimDuePrompts`() =
        runTest {
            val dbPath = tempDir.resolve("roundtrip.db").toString()
            val clockMs = AtomicLong(epoch(2026, 12, 23, 8, 0))
            AssistantDatabase.connect(dbPath = dbPath).use { db ->
                val repository = repo(db, clockMs)
                val expectedPipeline = samplePipeline()

                val created = repository.create(pipelineDraft(pipeline = expectedPipeline))
                assertEquals(ScheduleExecutionMode.PIPELINE, created.content.executionMode)
                assertEquals(expectedPipeline, created.content.pipeline)

                val listed = repository.listByPrincipal("alice").single()
                assertEquals(ScheduleExecutionMode.PIPELINE, listed.content.executionMode)
                assertEquals(expectedPipeline, listed.content.pipeline)

                val found = assertNotNull(repository.findById("alice", created.id))
                assertEquals(ScheduleExecutionMode.PIPELINE, found.content.executionMode)
                assertEquals(expectedPipeline, found.content.pipeline)

                val dueMs = created.state.nextRunAtMs!!
                clockMs.set(dueMs)
                val claimed = repository.claimDuePrompts(nowMs = dueMs).single()
                assertEquals(ScheduleExecutionMode.PIPELINE, claimed.prompt.content.executionMode)
                assertEquals(expectedPipeline, claimed.prompt.content.pipeline)
            }
        }

    @Test
    fun `switches cleanly between PROMPT and PIPELINE and preserves pipeline on unrelated updates`() =
        runTest {
            val dbPath = tempDir.resolve("switch.db").toString()
            val clockMs = AtomicLong(epoch(2026, 12, 23, 8, 0))
            AssistantDatabase.connect(dbPath = dbPath).use { db ->
                val repository = repo(db, clockMs)
                val initial = repository.create(pipelineDraft(pipeline = null, mode = ScheduleExecutionMode.PROMPT))
                assertEquals(ScheduleExecutionMode.PROMPT, initial.content.executionMode)
                assertNull(initial.content.pipeline)

                val firstPipeline = samplePipeline(threshold = 0.75)
                val toPipeline =
                    assertNotNull(
                        repository.update(
                            "alice",
                            initial.id,
                            ScheduledPromptUpdate(
                                executionMode = ScheduleExecutionMode.PIPELINE,
                                pipeline = firstPipeline,
                            ),
                        ),
                    )
                assertEquals(ScheduleExecutionMode.PIPELINE, toPipeline.content.executionMode)
                assertEquals(firstPipeline, toPipeline.content.pipeline)

                val renamed =
                    assertNotNull(
                        repository.update("alice", initial.id, ScheduledPromptUpdate(title = "Renamed triage")),
                    )
                assertEquals("Renamed triage", renamed.content.title)
                assertEquals(ScheduleExecutionMode.PIPELINE, renamed.content.executionMode)
                assertEquals(firstPipeline, renamed.content.pipeline)

                val updatedPipeline = samplePipeline(threshold = 0.85)
                val replaced =
                    assertNotNull(
                        repository.update("alice", initial.id, ScheduledPromptUpdate(pipeline = updatedPipeline)),
                    )
                assertEquals(ScheduleExecutionMode.PIPELINE, replaced.content.executionMode)
                assertEquals(updatedPipeline, replaced.content.pipeline)

                val backToPromptExplicit =
                    assertNotNull(
                        repository.update(
                            "alice",
                            initial.id,
                            ScheduledPromptUpdate(
                                executionMode = ScheduleExecutionMode.PROMPT,
                                clearPipeline = true,
                            ),
                        ),
                    )
                assertEquals(ScheduleExecutionMode.PROMPT, backToPromptExplicit.content.executionMode)
                assertNull(backToPromptExplicit.content.pipeline)

                repository.update(
                    "alice",
                    initial.id,
                    ScheduledPromptUpdate(executionMode = ScheduleExecutionMode.PIPELINE, pipeline = firstPipeline),
                )
                val backToPromptImplicit =
                    assertNotNull(
                        repository.update(
                            "alice",
                            initial.id,
                            ScheduledPromptUpdate(executionMode = ScheduleExecutionMode.PROMPT),
                        ),
                    )
                assertEquals(ScheduleExecutionMode.PROMPT, backToPromptImplicit.content.executionMode)
                assertNull(backToPromptImplicit.content.pipeline)
            }
        }

    @Test
    fun `rejects inconsistent executionMode and pipeline combinations on create and update`() =
        runTest {
            val dbPath = tempDir.resolve("invalid.db").toString()
            val clockMs = AtomicLong(epoch(2026, 12, 23, 8, 0))
            AssistantDatabase.connect(dbPath = dbPath).use { db ->
                val repository = repo(db, clockMs)

                assertFailsWith<IllegalArgumentException> {
                    repository.create(pipelineDraft(pipeline = null, mode = ScheduleExecutionMode.PIPELINE))
                }
                assertFailsWith<IllegalArgumentException> {
                    repository.create(
                        pipelineDraft(
                            pipeline = ScheduledPipeline(steps = emptyList()),
                            mode = ScheduleExecutionMode.PIPELINE,
                        ),
                    )
                }
                assertFailsWith<IllegalArgumentException> {
                    repository.create(pipelineDraft(pipeline = samplePipeline(), mode = ScheduleExecutionMode.PROMPT))
                }

                val promptSchedule = repository.create(pipelineDraft(pipeline = null, mode = ScheduleExecutionMode.PROMPT))
                assertFailsWith<IllegalArgumentException> {
                    repository.update(
                        "alice",
                        promptSchedule.id,
                        ScheduledPromptUpdate(executionMode = ScheduleExecutionMode.PIPELINE),
                    )
                }
                assertFailsWith<IllegalArgumentException> {
                    repository.update(
                        "alice",
                        promptSchedule.id,
                        ScheduledPromptUpdate(pipeline = samplePipeline(), clearPipeline = true),
                    )
                }

                val pipeSchedule = repository.create(pipelineDraft(pipeline = samplePipeline(), mode = ScheduleExecutionMode.PIPELINE))
                assertFailsWith<IllegalArgumentException> {
                    repository.update(
                        "alice",
                        pipeSchedule.id,
                        ScheduledPromptUpdate(clearPipeline = true),
                    )
                }
            }
        }

    @Test
    fun `handles corrupt pipeline_json and unknown execution_mode gracefully with DEGRADED warning`() =
        runTest {
            val dbPath = tempDir.resolve("corrupt.db").toString()
            val clockMs = AtomicLong(epoch(2026, 12, 23, 8, 0))
            val logger = LoggerFactory.getLogger(ScheduledPromptRowMapper::class.java) as Logger
            val appender = ListAppender<ILoggingEvent>().apply { start() }
            logger.addAppender(appender)
            try {
                AssistantDatabase.connect(dbPath = dbPath).use { db ->
                    val repository = repo(db, clockMs)
                    val schedule1 = repository.create(pipelineDraft(pipeline = samplePipeline()))
                    val schedule2 = repository.create(pipelineDraft(pipeline = samplePipeline()))
                    val dueMs = schedule1.state.nextRunAtMs!!

                    DriverManager.getConnection("jdbc:sqlite:$dbPath").use { conn ->
                        conn.createStatement().use { stmt ->
                            stmt.executeUpdate(
                                "UPDATE assistant_scheduled_prompts SET pipeline_json = '{broken json' WHERE id = '${schedule1.id}'",
                            )
                            stmt.executeUpdate(
                                "UPDATE assistant_scheduled_prompts SET execution_mode = 'BOGUS', pipeline_json = '{\"version\":1,\"steps\":[{\"type\":\"gmail_trash\"}]}' WHERE id = '${schedule2.id}'",
                            )
                        }
                    }

                    val listed = repository.listByPrincipal("alice")
                    assertEquals(2, listed.size)
                    val loaded1 = listed.first { it.id == schedule1.id }
                    assertEquals(ScheduleExecutionMode.PIPELINE, loaded1.content.executionMode)
                    assertNull(loaded1.content.pipeline)

                    val loaded2 = listed.first { it.id == schedule2.id }
                    assertEquals(ScheduleExecutionMode.PROMPT, loaded2.content.executionMode)
                    assertNull(loaded2.content.pipeline)

                    val claims = repository.claimDuePrompts(nowMs = dueMs)
                    assertEquals(2, claims.size)

                    val paused =
                        assertNotNull(
                            repository.update("alice", schedule1.id, ScheduledPromptUpdate(status = ScheduledPromptStatus.PAUSED)),
                        )
                    assertEquals(ScheduledPromptStatus.PAUSED, paused.state.status)

                    assertTrue(
                        appender.list.any {
                            it.level == Level.WARN && it.formattedMessage.contains("status=DEGRADED")
                        },
                        "Expected WARN status=DEGRADED log for corrupt pipeline_json, got: ${appender.list.map { it.formattedMessage }}",
                    )
                }
            } finally {
                logger.detachAppender(appender)
            }
        }

    @Test
    fun `migrates pre-existing assistant_scheduled_prompts table missing pipeline columns idempotently`() =
        runTest {
            val dbPath = tempDir.resolve("legacy.db").toString()
            val nowMs = epoch(2026, 12, 23, 8, 0)
            val nextRunMs = epoch(2026, 12, 23, 9, 0)
            DriverManager.getConnection("jdbc:sqlite:$dbPath").use { conn ->
                conn.createStatement().use { stmt ->
                    stmt.execute(
                        """
                        CREATE TABLE assistant_scheduled_prompts (
                            id VARCHAR(36) PRIMARY KEY,
                            assistant_user_id VARCHAR(36) NOT NULL,
                            channel VARCHAR(32) NOT NULL,
                            external_user_id VARCHAR(128) NOT NULL,
                            title VARCHAR(120) NOT NULL,
                            prompt TEXT NOT NULL,
                            schedule_kind VARCHAR(16) NOT NULL,
                            timezone VARCHAR(64) NOT NULL,
                            time_of_day VARCHAR(5) NULL,
                            days_of_week TEXT NULL,
                            day_of_month INT NULL,
                            interval_minutes INT NULL,
                            run_at BIGINT NULL,
                            notify_mode VARCHAR(16) NOT NULL DEFAULT 'ALWAYS',
                            status VARCHAR(16) NOT NULL,
                            next_run_at BIGINT NULL,
                            last_run_at BIGINT NULL,
                            last_status VARCHAR(16) NULL,
                            last_error TEXT NULL,
                            consecutive_failures INT NOT NULL DEFAULT 0,
                            created_at BIGINT NOT NULL,
                            updated_at BIGINT NOT NULL
                        )
                        """.trimIndent(),
                    )
                    stmt.executeUpdate(
                        """
                        INSERT INTO assistant_scheduled_prompts (
                            id, assistant_user_id, channel, external_user_id, title, prompt,
                            schedule_kind, timezone, time_of_day, notify_mode, status,
                            next_run_at, consecutive_failures, created_at, updated_at
                        ) VALUES (
                            'legacy-1', 'alice', 'line', 'U-alice', 'Legacy brief', 'Old prompt',
                            'DAILY', 'Asia/Taipei', '09:00', 'ALWAYS', 'ACTIVE',
                            $nextRunMs, 0, $nowMs, $nowMs
                        )
                        """.trimIndent(),
                    )
                }
            }

            AssistantDatabase.connect(dbPath = dbPath).use { db ->
                // Re-running initSchema must be idempotent
                AssistantDatabase.initSchema(db.sqlite)

                val clockMs = AtomicLong(nowMs)
                val repository = repo(db, clockMs)
                val legacy = assertNotNull(repository.findById("alice", "legacy-1"))
                assertEquals(ScheduleExecutionMode.PROMPT, legacy.content.executionMode)
                assertNull(legacy.content.pipeline)
                assertEquals("Old prompt", legacy.content.prompt)

                val created = repository.create(pipelineDraft(pipeline = samplePipeline()))
                assertEquals(ScheduleExecutionMode.PIPELINE, created.content.executionMode)
                assertEquals(samplePipeline(), repository.findById("alice", created.id)?.content?.pipeline)
            }
        }

    @Test
    fun `toJson includes execution_mode and pipeline_summary only when pipeline is present`() =
        runTest {
            val dbPath = tempDir.resolve("tooljson.db").toString()
            val clockMs = AtomicLong(epoch(2026, 12, 23, 8, 0))
            AssistantDatabase.connect(dbPath = dbPath).use { db ->
                val repository = repo(db, clockMs)
                val promptItem = repository.create(pipelineDraft(pipeline = null, mode = ScheduleExecutionMode.PROMPT))
                val pipe = samplePipeline()
                val pipelineItem = repository.create(pipelineDraft(pipeline = pipe, mode = ScheduleExecutionMode.PIPELINE))

                val promptJson = AssistantScheduleToolDeclarations.toJson(promptItem)
                assertEquals("PROMPT", promptJson["execution_mode"]?.jsonPrimitive?.content)
                assertFalse("pipeline_summary" in promptJson, "PROMPT JSON must not include pipeline_summary")

                val pipelineJson = AssistantScheduleToolDeclarations.toJson(pipelineItem)
                assertEquals("PIPELINE", pipelineJson["execution_mode"]?.jsonPrimitive?.content)
                assertEquals(pipe.summarizeSteps(), pipelineJson["pipeline_summary"]?.jsonPrimitive?.content)
            }
        }
}
