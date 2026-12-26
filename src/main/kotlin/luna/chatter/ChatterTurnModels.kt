package luna.chatter

import dev.kord.common.entity.Snowflake
import dev.kord.core.entity.Message
import kotlinx.coroutines.CoroutineScope
import luna.chatter.emoji.ChatterEmojiTurn
import luna.chatter.memory.UserRelationship
import luna.chatter.schedule.CatchUpTriageSelection
import luna.chatter.schedule.ChatterScheduleGate
import luna.chatter.schedule.ScheduleBlock
import luna.core.ai.AiTraceSession
import luna.core.ai.AiTraceTrigger
import luna.core.ai.ResolvedSliceMentions

internal data class LiveTurnRequest(
    val message: Message,
    val selfId: Snowflake?,
    val guildId: Snowflake?,
    val authorId: Snowflake?,
    val isBotAuthor: Boolean,
    val isDirectMention: Boolean,
    val trigger: AiTraceTrigger,
    val markDispatching: () -> Boolean,
    val backgroundScope: CoroutineScope? = null,
    val scheduleGate: ChatterScheduleGate? = null,
)

internal data class DeferredTurnRequest(
    val targetMessage: Message,
    val selection: CatchUpTriageSelection,
    val directInteraction: DirectInteractionType,
    val eligibleMessages: List<Message>,
    val selfId: Snowflake?,
    val currentBlock: ScheduleBlock,
    val markDispatching: () -> Boolean,
    val isUnavailableBeforeReplyDispatch: () -> Boolean,
    val isUnavailableBeforeReactDispatch: () -> Boolean,
    val preResolvedMentions: ResolvedSliceMentions? = null,
)

internal data class TurnExecutionContext(
    val message: Message,
    val selfId: Snowflake?,
    val guildId: Snowflake?,
    val authorId: Snowflake?,
    val isDirectInteraction: Boolean,
    val isDeferredCatchUp: Boolean,
    val forceReplyThreading: Boolean,
    val personaState: PersonaState,
    val relationship: UserRelationship,
    val effectiveThreshold: Double,
    val reactionThreshold: Double,
    val emojiTurn: ChatterEmojiTurn,
    val readingScope: ReadingSimulationScope,
    val session: AiTraceSession,
    val markDispatching: () -> Boolean,
    val turnContext: ChatterTurnContext,
) {
    fun toSilentReactionRequest(
        decisionContext: ChatterDecisionContext,
        noul: Double,
        confidence: Double?,
    ): SilentReactionRequest =
        SilentReactionRequest(
            message = message,
            decisionContext = decisionContext,
            personaState = personaState,
            noul = noul,
            confidence = confidence,
            effectiveThreshold = effectiveThreshold,
            reactionThreshold = reactionThreshold,
            readingScope = readingScope,
            session = session,
            markDispatching = markDispatching,
            emojiTurn = emojiTurn,
        )
}

internal data class TurnSetup(
    val message: Message,
    val selfId: Snowflake?,
    val guildId: Snowflake?,
    val authorId: Snowflake?,
    val isDirectInteraction: Boolean,
    val isDeferredCatchUp: Boolean,
    val forceReplyThreading: Boolean,
    val preScanScope: CoroutineScope?,
    val fallbackHistory: List<Message>?,
    val session: AiTraceSession,
    val markDispatching: () -> Boolean,
    val onPersonaResolved: (PersonaState) -> Unit = {},
    val preResolvedMentions: ResolvedSliceMentions? = null,
) {
    fun toExecutionContext(
        personaState: PersonaState,
        resolved: ChatterAffinityHelper.ResolvedThresholdState,
        emojiTurn: ChatterEmojiTurn,
        readingScope: ReadingSimulationScope,
        turnContext: ChatterTurnContext,
    ): TurnExecutionContext =
        TurnExecutionContext(
            message = message,
            selfId = selfId,
            guildId = guildId,
            authorId = authorId,
            isDirectInteraction = isDirectInteraction,
            isDeferredCatchUp = isDeferredCatchUp,
            forceReplyThreading = forceReplyThreading,
            personaState = personaState,
            relationship = resolved.relationship,
            effectiveThreshold = resolved.effectiveThreshold,
            reactionThreshold = resolved.effectiveReactionThreshold,
            emojiTurn = emojiTurn,
            readingScope = readingScope,
            session = session,
            markDispatching = markDispatching,
            turnContext = turnContext,
        )
}
