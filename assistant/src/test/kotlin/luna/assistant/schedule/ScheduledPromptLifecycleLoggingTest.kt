package luna.assistant.schedule

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import luna.assistant.engine.ScheduledPromptRunOutcome
import org.junit.jupiter.api.Test
import org.slf4j.LoggerFactory
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * Verifies structured INFO lifecycle logging emitted by [ScheduledPromptRunner] across every
 * outcome path, including privacy guarantees that prompt bodies and reply text never leak into logs.
 */
class ScheduledPromptLifecycleLoggingTest {
    private val baseNowMs = DEFAULT_SCHEDULE_TEST_NOW_MS
    private val promptSecret = "SECRET-PROMPT-BODY-9f3a1c"
    private val replySecret = "SECRET-REPLY-BODY-7c1d4e"

    private fun samplePrompt() = sampleScheduledPrompt(prompt = promptSecret)

    private fun infoMessages(events: List<ILoggingEvent>): List<String> = events.filter { it.level == Level.INFO }.map { it.formattedMessage.orEmpty() }

    private fun assertNoSecretLeak(events: List<ILoggingEvent>) {
        val leaked =
            events
                .mapNotNull { event ->
                    val message = event.formattedMessage.orEmpty()
                    when {
                        message.contains(promptSecret) -> "prompt body leaked: $message"
                        message.contains(replySecret) -> "reply text leaked: $message"
                        else -> null
                    }
                }
        assertTrue(leaked.isEmpty(), "Lifecycle logs must never contain secrets: ${leaked.firstOrNull()}")
    }

    private suspend fun captureRunnerLogs(block: suspend (List<ILoggingEvent>) -> Unit) {
        val loggerContext = LoggerFactory.getILoggerFactory() as ch.qos.logback.classic.LoggerContext
        val logger = loggerContext.getLogger(ScheduledPromptRunner::class.java)
        val appender = ListAppender<ILoggingEvent>()
        appender.start()
        val originalLevel = logger.level
        logger.level = Level.INFO
        logger.addAppender(appender)
        try {
            block(appender.list)
        } finally {
            logger.detachAppender(appender)
            logger.level = originalLevel
            appender.stop()
        }
    }

    @Test
    fun `scheduled delivered run logs info start and completion with deterministic duration`() =
        runTest {
            var nowMs = baseNowMs
            val adapter =
                FakeChannelAdapter { _, _ ->
                    nowMs += 250L
                }
            val repo = FakeScheduledPromptRepository(listOf(DueScheduledPromptClaim.Runnable(samplePrompt())))
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor = FakeScheduledPromptExecutor { ScheduledPromptRunOutcome.Delivered(replySecret) },
                    channelAdapters = mapOf("line" to adapter),
                    scope = this,
                    clockMs = { nowMs },
                )

            captureRunnerLogs { events ->
                assertEquals(1, runner.runPollOnce(), "Claim must process the runnable prompt")
                val infos = infoMessages(events)
                assertTrue(
                    infos.contains("Scheduled prompt started scheduleId=sched-1 mode=PROMPT isManual=false channel=line"),
                    "Start log must be present: $infos",
                )
                assertTrue(
                    infos.any {
                        it.startsWith("Scheduled prompt completed scheduleId=sched-1 mode=PROMPT isManual=false outcome=DELIVERED durationMs=") &&
                            it.endsWith("durationMs=250")
                    },
                    "Completion log must report DELIVERED with deterministic duration: $infos",
                )
                assertNoSecretLeak(events)
            }
        }

    @Test
    fun `scheduled silent skip logs info completion without pushing`() =
        runTest {
            var nowMs = baseNowMs
            val adapter = FakeChannelAdapter()
            val repo = FakeScheduledPromptRepository(listOf(DueScheduledPromptClaim.Runnable(samplePrompt())))
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor = FakeScheduledPromptExecutor { ScheduledPromptRunOutcome.SilentSkip },
                    channelAdapters = mapOf("line" to adapter),
                    scope = this,
                    clockMs = { nowMs },
                )

            captureRunnerLogs { events ->
                runner.runPollOnce()
                val infos = infoMessages(events)
                assertTrue(
                    infos.any {
                        it.startsWith("Scheduled prompt completed scheduleId=sched-1 mode=PROMPT isManual=false outcome=SILENT_SKIP durationMs=")
                    },
                    "SilentSkip completion must be logged: $infos",
                )
                assertTrue(adapter.pushes.isEmpty(), "SilentSkip must not push")
                assertNoSecretLeak(events)
            }
        }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test
    fun `manual silent skip logs isManual true on start and completion`() =
        runTest {
            var nowMs = baseNowMs
            val adapter = FakeChannelAdapter()
            val repo = FakeScheduledPromptRepository(emptyList())
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor = FakeScheduledPromptExecutor { ScheduledPromptRunOutcome.SilentSkip },
                    channelAdapters = mapOf("line" to adapter),
                    scope = this,
                    clockMs = { nowMs },
                )

            captureRunnerLogs { events ->
                assertTrue(runner.triggerNow(samplePrompt()), "Manual trigger must be accepted")
                runCurrent()
                val infos = infoMessages(events)
                assertTrue(
                    infos.contains("Scheduled prompt started scheduleId=sched-1 mode=PROMPT isManual=true channel=line"),
                    "Manual start log must flag isManual=true: $infos",
                )
                assertTrue(
                    infos.any {
                        it.startsWith("Scheduled prompt completed scheduleId=sched-1 mode=PROMPT isManual=true outcome=SILENT_SKIP durationMs=")
                    },
                    "Manual SilentSkip completion must be logged: $infos",
                )
                assertNoSecretLeak(events)
            }
        }

    @Test
    fun `push failure logs completion with PUSH_FAILED outcome`() =
        runTest {
            var nowMs = baseNowMs
            val adapter =
                FakeChannelAdapter { _, _ ->
                    throw IllegalStateException("channel down")
                }
            val repo = FakeScheduledPromptRepository(listOf(DueScheduledPromptClaim.Runnable(samplePrompt())))
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor = FakeScheduledPromptExecutor { ScheduledPromptRunOutcome.Delivered(replySecret) },
                    channelAdapters = mapOf("line" to adapter),
                    scope = this,
                    clockMs = { nowMs },
                )

            captureRunnerLogs { events ->
                runner.runPollOnce()
                val infos = infoMessages(events)
                assertTrue(
                    infos.any {
                        it.startsWith("Scheduled prompt completed scheduleId=sched-1 mode=PROMPT isManual=false outcome=PUSH_FAILED durationMs=")
                    },
                    "Push failure must log PUSH_FAILED: $infos",
                )
                assertNoSecretLeak(events)
            }
        }

    @Test
    fun `executor failure logs completion with FAILED outcome`() =
        runTest {
            var nowMs = baseNowMs
            val adapter = FakeChannelAdapter()
            val repo = FakeScheduledPromptRepository(listOf(DueScheduledPromptClaim.Runnable(samplePrompt())))
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor = FakeScheduledPromptExecutor { ScheduledPromptRunOutcome.Failed("gemini timeout") },
                    channelAdapters = mapOf("line" to adapter),
                    scope = this,
                    clockMs = { nowMs },
                )

            captureRunnerLogs { events ->
                runner.runPollOnce()
                val infos = infoMessages(events)
                assertTrue(
                    infos.any {
                        it.startsWith("Scheduled prompt completed scheduleId=sched-1 mode=PROMPT isManual=false outcome=FAILED durationMs=")
                    },
                    "Executor failure must log FAILED: $infos",
                )
                assertNoSecretLeak(events)
            }
        }

    @Test
    fun `missing channel adapter logs completion with MISSING_ADAPTER outcome`() =
        runTest {
            var nowMs = baseNowMs
            val repo = FakeScheduledPromptRepository(listOf(DueScheduledPromptClaim.Runnable(samplePrompt())))
            val runner =
                ScheduledPromptRunner(
                    repository = repo,
                    executor = FakeScheduledPromptExecutor { ScheduledPromptRunOutcome.Delivered(replySecret) },
                    channelAdapters = emptyMap(),
                    scope = this,
                    clockMs = { nowMs },
                )

            captureRunnerLogs { events ->
                runner.runPollOnce()
                val infos = infoMessages(events)
                assertTrue(
                    infos.any {
                        it.startsWith("Scheduled prompt completed scheduleId=sched-1 mode=PROMPT isManual=false outcome=MISSING_ADAPTER durationMs=")
                    },
                    "Missing adapter must log MISSING_ADAPTER: $infos",
                )
                assertNoSecretLeak(events)
            }
        }
}
