package luna.chatter

import dev.kord.common.entity.Snowflake
import dev.kord.core.Kord
import dev.kord.core.entity.Message
import dev.kord.core.event.guild.EmojisUpdateEvent
import dev.kord.core.event.message.MessageCreateEvent
import dev.kord.core.event.message.ReactionAddEvent
import dev.kord.core.on
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import luna.chatter.emoji.ChatterEmojiService
import luna.chatter.schedule.ChatterScheduleGate
import luna.chatter.schedule.DailyScheduleProvider
import luna.chatter.schedule.DailyScheduleStore
import luna.core.ai.AiTraceRecorder
import org.slf4j.LoggerFactory

/**
 * Discord event ingress, pre-filtering, schedule gating, and `Burst Debounce Window` coordinator
 * for the `Chatter Pipeline`, delegating turn execution to [ChatterTurnExecutor].
 */
class ChatterService(
    val turnExecutor: ChatterTurnExecutor,
    val filter: ChatterNoiseFilter = turnExecutor.filter,
    val burstCoordinator: BoundedChannelBurstCoordinator = BoundedChannelBurstCoordinator(),
    val emojiService: ChatterEmojiService = turnExecutor.emojiService,
    val traceRecorder: AiTraceRecorder = turnExecutor.traceRecorder,
    val config: ChatterConfig = turnExecutor.config,
    val scheduleProvider: DailyScheduleProvider? = null,
    val scheduleStore: DailyScheduleStore? = null,
) {
    private val logger = LoggerFactory.getLogger(ChatterService::class.java)

    @Volatile
    private var backgroundScope: CoroutineScope? = null
    private val scheduleGate =
        ChatterScheduleGate(
            scheduleProvider = scheduleProvider,
            scheduleStore = scheduleStore,
            traceRecorder = traceRecorder,
            apiKey = config.apiKey,
        )

    private data class TriggerSnapshot(
        val selfId: Snowflake?,
        val guildId: Snowflake?,
        val authorId: Snowflake?,
        val isBotAuthor: Boolean,
        val content: String,
    )

    /**
     * Registers the message create and reaction add listeners onto Kord.
     */
    fun register(
        kord: Kord,
        scope: CoroutineScope = kord,
    ): Job {
        val parentJob = Job(scope.coroutineContext[Job])
        val listenerScope = CoroutineScope(scope.coroutineContext + parentJob)
        backgroundScope = listenerScope
        parentJob.invokeOnCompletion { if (backgroundScope === listenerScope) backgroundScope = null }
        kord.on<MessageCreateEvent>(scope = listenerScope) { onMessageCreate(this) }
        kord.on<ReactionAddEvent>(scope = listenerScope) { onReactionAdd(this) }
        kord.on<EmojisUpdateEvent>(scope = listenerScope) { onEmojisUpdate(this) }
        listenerScope.launch { emojiService.preScanStartup(kord) }
        return parentJob
    }

    /**
     * Handles incoming [MessageCreateEvent].
     */
    internal suspend fun onMessageCreate(event: MessageCreateEvent): Boolean = processMessage(event.message)

    /**
     * Handles incoming [ReactionAddEvent] for custom emoji usage tracking.
     */
    internal suspend fun onReactionAdd(event: ReactionAddEvent) {
        val selfId = runCatching { event.kord.selfId }.getOrNull()
        if (selfId != null && event.userId == selfId) return
        emojiService.recordReactionUsage(
            guildId = event.guildId,
            emoji = event.emoji,
        )
    }

    /**
     * Handles incoming [EmojisUpdateEvent] for background guild custom emoji pre-scanning.
     */
    internal suspend fun onEmojisUpdate(event: EmojisUpdateEvent) {
        val availableEmojis = event.emojis.toAvailableGuildCustomEmojis()
        emojiService.preScanGuild(guildId = event.guildId, emojis = availableEmojis)
    }

    /**
     * Core pipeline processing an incoming [Message].
     */
    suspend fun processMessage(message: Message): Boolean {
        val snapshot = extractTriggerSnapshot(message)
        val directInteraction = filter.directInteractionResolver.classifyDirectInteraction(message, snapshot.selfId)
        val isDirectMention = directInteraction.isDirect

        if (!snapshot.isBotAuthor) {
            emojiService.recordMessageUsage(
                guildId = snapshot.guildId,
                content = snapshot.content,
            )
        }

        // 1. Pre-checks filter before opening/extending/cancelling any debounce window
        if (!filter.shouldEvaluate(message, isDirectMention = isDirectMention, kordSelfId = snapshot.selfId)) {
            logger.debug("ChatterNoiseFilter rejected message {}", message.id)
            return false
        }

        // 1b. DailySchedule availability gating: defer BUSY / SLEEPING without debounce or LLM calls
        scheduleGate.activeUnavailableBlock()?.let { unavailableBlock ->
            scheduleGate.recordDeferredUnavailableMessage(
                message = message,
                guildId = snapshot.guildId,
                authorId = snapshot.authorId,
                isBotAuthor = snapshot.isBotAuthor,
                isDirectMention = isDirectMention,
                block = unavailableBlock,
                trigger = directInteraction.toAiTraceTrigger(),
            )
            return false
        }

        val channelId = message.channelId

        return burstCoordinator.executeWithDirectInteraction(
            channelId = channelId,
            messageId = message.id,
            authorId = snapshot.authorId,
            directInteraction = directInteraction,
            canProceedAfterWait = { filter.shouldEvaluate(message, isDirectMention = isDirectMention, kordSelfId = snapshot.selfId) },
        ) { effectiveDirectInteraction, markDispatching ->
            turnExecutor.executeLiveTurn(
                LiveTurnRequest(
                    message = message,
                    selfId = snapshot.selfId,
                    guildId = snapshot.guildId,
                    authorId = snapshot.authorId,
                    isBotAuthor = snapshot.isBotAuthor,
                    isDirectMention = effectiveDirectInteraction.isDirect,
                    trigger = effectiveDirectInteraction.toAiTraceTrigger(),
                    markDispatching = markDispatching,
                    backgroundScope = backgroundScope,
                    scheduleGate = scheduleGate,
                ),
            )
        }
    }

    private fun extractTriggerSnapshot(message: Message): TriggerSnapshot =
        TriggerSnapshot(
            selfId = runCatching { message.kord.selfId }.getOrNull(),
            guildId = runCatching { message.data.guildId.value }.getOrNull(),
            authorId = resolveAuthorId(message),
            isBotAuthor = runCatching { message.author?.isBot }.getOrNull() ?: false,
            content = runCatching { message.content }.getOrNull().orEmpty(),
        )
}
