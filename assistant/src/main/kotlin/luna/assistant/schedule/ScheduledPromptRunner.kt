package luna.assistant.schedule

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import luna.assistant.domain.ChannelAdapter
import luna.assistant.domain.OutboundReply
import luna.assistant.engine.ScheduledPromptExecutor
import luna.assistant.engine.ScheduledPromptRunOutcome
import org.slf4j.LoggerFactory
import java.util.concurrent.atomic.AtomicReference

/**
 * Seam for triggering an immediate [ScheduledPrompt] execution outside the polling loop.
 * Returns whether the trigger was accepted (false when the owning scope is no longer active).
 */
fun interface ScheduledPromptTrigger {
    fun triggerNow(prompt: ScheduledPrompt): Boolean
}

/**
 * Background polling runner that claims due [ScheduledPrompt] records, executes them through
 * [ScheduledPromptExecutor], delivers results via [ChannelAdapter.sendPush], and records outcomes.
 *
 * Every repository, execution, and push failure is isolated with `status=DEGRADED` warning logs so
 * a single bad job or transient outage never terminates the polling loop.
 */
class ScheduledPromptRunner(
    private val repository: ScheduledPromptRepository,
    private val executor: ScheduledPromptExecutor,
    private val channelAdapters: Map<String, ChannelAdapter>,
    private val scope: CoroutineScope,
    private val pollIntervalMs: Long = DEFAULT_POLL_INTERVAL_MS,
    private val clockMs: () -> Long = System::currentTimeMillis,
) : ScheduledPromptTrigger {
    init {
        require(pollIntervalMs > 0) { "pollIntervalMs must be > 0" }
    }

    private val pollingJob = AtomicReference<Job?>(null)

    val isRunning: Boolean
        get() = pollingJob.get()?.isActive == true

    /** Starts the background polling loop. Idempotent when already active. */
    fun start() {
        while (true) {
            val existing = pollingJob.get()
            if (existing != null && existing.isActive) return
            val newJob =
                scope.launch(start = CoroutineStart.LAZY) {
                    while (isActive) {
                        runPollOnce()
                        delay(pollIntervalMs)
                    }
                }
            if (pollingJob.compareAndSet(existing, newJob)) {
                newJob.start()
                return
            }
            newJob.cancel()
        }
    }

    /** Stops the background polling loop cleanly. */
    fun stop() {
        pollingJob.getAndSet(null)?.cancel()
    }

    /**
     * Executes [prompt] immediately as a user-triggered manual run: results are pushed to the owner's
     * channel and recorded without mutating schedule status, next run time, or consecutive-failure state.
     * Returns false when [scope] is no longer active.
     */
    override fun triggerNow(prompt: ScheduledPrompt): Boolean {
        if (!scope.isActive) return false
        scope.launch {
            processRunnablePrompt(prompt, isManual = true)
        }
        return true
    }

    private suspend fun processRunnablePrompt(
        prompt: ScheduledPrompt,
        isManual: Boolean = false,
    ) {
        val startMs = clockMs()
        log.info(
            "Scheduled prompt started scheduleId={} mode={} isManual={} channel={}",
            prompt.id,
            prompt.content.executionMode,
            isManual,
            prompt.owner.channel,
        )
        val adapter = channelAdapters[prompt.owner.channel]
        if (adapter == null) {
            val reason = "找不到通道 ${prompt.owner.channel}"
            log.warn(
                "Scheduled prompt channel adapter missing status=DEGRADED id={} channel={} userId={}",
                prompt.id,
                prompt.owner.channel,
                prompt.owner.assistantUserId,
            )
            if (isManual) {
                recordManualFailureSafely(prompt.id, reason)
            } else {
                recordFailureSafely(prompt.id, reason)
            }
            logCompletion(prompt, isManual, startMs, "MISSING_ADAPTER")
            return
        }

        val outcome =
            runCatching {
                executor.handleScheduledPrompt(prompt)
            }.getOrElse { err ->
                if (err is CancellationException) throw err
                val reason = err.message?.takeIf { it.isNotBlank() } ?: "排程執行發生未預期錯誤"
                log.warn(
                    "Scheduled prompt execution threw unexpectedly status=DEGRADED id={} err={}",
                    prompt.id,
                    reason,
                    err,
                )
                ScheduledPromptRunOutcome.Failed(reason)
            }

        val outcomeLabel =
            when (outcome) {
                is ScheduledPromptRunOutcome.Delivered -> {
                    val pushed = handleDelivered(prompt, adapter, outcome.replyText, isManual)
                    if (pushed) "DELIVERED" else "PUSH_FAILED"
                }

                ScheduledPromptRunOutcome.SilentSkip -> {
                    val pushed = handleSilentSkip(prompt, adapter, isManual)
                    if (pushed) "SILENT_SKIP" else "PUSH_FAILED"
                }

                is ScheduledPromptRunOutcome.Failed -> {
                    if (isManual) {
                        handleManualFailure(prompt, adapter, outcome.reason)
                    } else {
                        handleFailed(prompt, adapter, outcome.reason)
                    }
                    "FAILED"
                }
            }
        logCompletion(prompt, isManual, startMs, outcomeLabel)
    }

    private fun logCompletion(
        prompt: ScheduledPrompt,
        isManual: Boolean,
        startMs: Long,
        outcomeLabel: String,
    ) {
        val durationMs = (clockMs() - startMs).coerceAtLeast(0L)
        log.info(
            "Scheduled prompt completed scheduleId={} mode={} isManual={} outcome={} durationMs={}",
            prompt.id,
            prompt.content.executionMode,
            isManual,
            outcomeLabel,
            durationMs,
        )
    }

    private suspend fun handleSilentSkip(
        prompt: ScheduledPrompt,
        adapter: ChannelAdapter,
        isManual: Boolean,
    ): Boolean {
        if (!isManual) {
            recordSilentSkipSafely(prompt.id)
            return true
        }
        val notice = "排程「${prompt.content.title}」已手動執行完成，目前沒有需要通知或處理的事項。"
        return deliverPushAndRecord(
            prompt = prompt,
            adapter = adapter,
            replyText = notice,
            isManual = true,
            failureLabel = "silent skip push",
            onSuccess = { recordSilentSkipSafely(prompt.id) },
        )
    }

    private suspend fun handleManualFailure(
        prompt: ScheduledPrompt,
        adapter: ChannelAdapter,
        reason: String,
    ) {
        recordManualFailureSafely(prompt.id, reason)
        val notice = "排程「${prompt.content.title}」手動執行失敗：$reason"
        runCatching {
            adapter.sendPush(prompt.owner.externalUserId, OutboundReply(notice, isError = true))
        }.onFailure { err ->
            if (err is CancellationException) throw err
            log.warn(
                "Scheduled prompt manual failure notice push failed status=DEGRADED id={} channel={} err={}",
                prompt.id,
                prompt.owner.channel,
                err.message,
                err,
            )
        }
    }

    /** Executes a single poll tick: claims due prompts and processes each sequentially. */
    suspend fun runPollOnce(): Int {
        val claims =
            runCatching {
                repository.claimDuePrompts(nowMs = clockMs(), limit = MAX_CLAIMS_PER_TICK)
            }.getOrElse { err ->
                if (err is CancellationException) throw err
                log.warn("Scheduled prompt claim poll failed status=DEGRADED err={}", err.message, err)
                return 0
            }

        for (claim in claims) {
            processClaim(claim)
        }
        return claims.size
    }

    private suspend fun processClaim(claim: DueScheduledPromptClaim) {
        when (claim) {
            is DueScheduledPromptClaim.Missed -> {
                val prompt = claim.prompt
                log.info(
                    "One-shot scheduled prompt missed grace window and marked MISSED id={} userId={} title={}",
                    prompt.id,
                    prompt.owner.assistantUserId,
                    prompt.content.title,
                )
            }

            is DueScheduledPromptClaim.Runnable -> {
                processRunnablePrompt(claim.prompt)
            }
        }
    }

    private suspend fun handleDelivered(
        prompt: ScheduledPrompt,
        adapter: ChannelAdapter,
        replyText: String,
        isManual: Boolean,
    ): Boolean =
        deliverPushAndRecord(
            prompt = prompt,
            adapter = adapter,
            replyText = replyText,
            isManual = isManual,
            failureLabel = "push",
            onSuccess = { recordSuccessSafely(prompt.id) },
        )

    private suspend fun deliverPushAndRecord(
        prompt: ScheduledPrompt,
        adapter: ChannelAdapter,
        replyText: String,
        isManual: Boolean,
        failureLabel: String,
        onSuccess: suspend () -> Unit,
    ): Boolean {
        val pushed =
            runCatching {
                adapter.sendPush(prompt.owner.externalUserId, OutboundReply(replyText))
            }.fold(
                onSuccess = {
                    onSuccess()
                    true
                },
                onFailure = { err ->
                    if (err is CancellationException) throw err
                    val detail = err.message?.takeIf { it.isNotBlank() } ?: "unknown"
                    log.warn(
                        "Scheduled prompt {} failed status=DEGRADED id={} channel={} err={}",
                        failureLabel,
                        prompt.id,
                        prompt.owner.channel,
                        detail,
                        err,
                    )
                    if (isManual) {
                        recordManualFailureSafely(prompt.id, "推播傳送失敗: $detail")
                    } else {
                        recordFailureSafely(prompt.id, "推播傳送失敗: $detail")
                    }
                    false
                },
            )
        return pushed
    }

    private suspend fun handleFailed(
        prompt: ScheduledPrompt,
        adapter: ChannelAdapter,
        reason: String,
    ) {
        val failureOutcome = recordFailureSafely(prompt.id, reason)
        val autoPaused = failureOutcome?.autoPaused == true
        val consecutiveFailures =
            failureOutcome?.consecutiveFailures ?: ScheduledPromptRepository.DEFAULT_MAX_CONSECUTIVE_FAILURES
        val notice = formatFailureNotice(prompt.content.title, reason, autoPaused, consecutiveFailures)
        runCatching {
            adapter.sendPush(prompt.owner.externalUserId, OutboundReply(notice, isError = true))
        }.onFailure { err ->
            if (err is CancellationException) throw err
            log.warn(
                "Scheduled prompt failure notice push failed status=DEGRADED id={} channel={} err={}",
                prompt.id,
                prompt.owner.channel,
                err.message,
                err,
            )
        }
    }

    private suspend fun recordSuccessSafely(id: String) {
        runCatching {
            repository.recordSuccess(id, clockMs())
        }.onFailure { err ->
            if (err is CancellationException) throw err
            log.warn("Scheduled prompt recordSuccess failed status=DEGRADED id={} err={}", id, err.message, err)
        }
    }

    private suspend fun recordSilentSkipSafely(id: String) {
        runCatching {
            repository.recordSilentSkip(id, clockMs())
        }.onFailure { err ->
            if (err is CancellationException) throw err
            log.warn("Scheduled prompt recordSilentSkip failed status=DEGRADED id={} err={}", id, err.message, err)
        }
    }

    private suspend fun recordManualFailureSafely(
        id: String,
        reason: String,
    ) {
        runCatching {
            repository.recordManualFailure(id, clockMs(), reason)
        }.onFailure { err ->
            if (err is CancellationException) throw err
            log.warn("Scheduled prompt recordManualFailure failed status=DEGRADED id={} err={}", id, err.message, err)
        }
    }

    private suspend fun recordFailureSafely(
        id: String,
        reason: String,
    ): ScheduleFailureOutcome? =
        runCatching {
            repository.recordFailure(id, clockMs(), reason)
        }.getOrElse { err ->
            if (err is CancellationException) throw err
            log.warn("Scheduled prompt recordFailure failed status=DEGRADED id={} err={}", id, err.message, err)
            null
        }

    private fun formatFailureNotice(
        title: String,
        reason: String,
        autoPaused: Boolean,
        consecutiveFailures: Int,
    ): String {
        val base = "排程「$title」執行失敗：$reason"
        if (!autoPaused) return base
        return "$base\n\n此排程已連續失敗 $consecutiveFailures 次並自動暫停，避免重複通知。需要時可隨時在對話中告訴我恢復此排程。"
    }

    companion object {
        const val DEFAULT_POLL_INTERVAL_MS = 30_000L
        const val MAX_CLAIMS_PER_TICK = 20
        private val log = LoggerFactory.getLogger(ScheduledPromptRunner::class.java)
    }
}
