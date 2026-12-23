package luna.assistant.engine

import luna.assistant.schedule.ScheduledPrompt

/** Outcome of executing a single due [ScheduledPrompt] through [ScheduledPromptExecutor]. */
sealed interface ScheduledPromptRunOutcome {
    data class Delivered(
        val replyText: String,
    ) : ScheduledPromptRunOutcome

    data object SilentSkip : ScheduledPromptRunOutcome

    data class Failed(
        val reason: String,
    ) : ScheduledPromptRunOutcome
}

/**
 * Inbound port for executing due [ScheduledPrompt] records through the assistant engine.
 *
 * [PersonalAssistantEngine] is the production implementation; scheduler runner tests substitute
 * a lightweight fake so polling/push/retry behavior can be verified in isolation.
 */
interface ScheduledPromptExecutor {
    suspend fun handleScheduledPrompt(prompt: ScheduledPrompt): ScheduledPromptRunOutcome
}
