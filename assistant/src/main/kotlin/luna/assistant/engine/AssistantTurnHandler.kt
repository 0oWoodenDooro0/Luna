package luna.assistant.engine

import luna.assistant.domain.InboundTurn
import luna.assistant.domain.OutboundReply

/**
 * Inbound port through which [luna.assistant.domain.ChannelAdapter] implementations submit a
 * single user turn to the Personal Assistant engine and receive the platform-agnostic reply.
 *
 * [PersonalAssistantEngine] is the production implementation; channel-adapter tests substitute a
 * lightweight fake so webhook handling can be verified without the full engine stack.
 */
interface AssistantTurnHandler {
    suspend fun handleTurn(turn: InboundTurn): OutboundReply
}
