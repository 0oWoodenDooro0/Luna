package luna.chatter

import dev.kord.common.entity.Snowflake
import dev.kord.core.entity.Message
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import luna.chatter.emoji.ChatterEmojiService
import luna.chatter.emoji.ChatterEmojiTurn
import luna.chatter.emoji.DefaultChatterEmojiService
import luna.chatter.emoji.PreparedPromptEmojis
import luna.chatter.schedule.CatchUpAction
import luna.core.ai.AiTraceDiscordContext
import luna.core.ai.AiTracePipeline
import luna.core.ai.AiTraceRecorder
import luna.core.ai.AiTraceSession
import luna.core.ai.AiTraceTrigger
import luna.core.ai.NoOpAiTraceRecorder
import luna.core.ai.withAiTraceSession
import luna.gemini.AiTraceFailureCategory
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import kotlin.random.Random

/**
 * Unified turn execution engine for both live `Chatter Pipeline` and `Deferred Catch-Up` deliveries.
 *
 * Owns the shared [ChatterDeliveryEngine], [ChatterSilentReactionCoordinator], participation evaluation,
 * reply generation, `Selective Mention Disengagement`, segmented delivery, and post-delivery state updates.
 */
class ChatterTurnExecutor(
    val decisionClient: GeminiDecisionClient? = null,
    val chatterGenerator: ChatterGenerator,
    val filter: ChatterNoiseFilter = ChatterNoiseFilter(),
    val contextCollector: ChatterContextCollector = ChatterContextCollector(noiseFilter = filter),
    val channelPort: ChatterChannelPort = KordChatterChannelAdapter,
    val personaStateProvider: PersonaStateProvider = CircadianPersonaDrift(enabled = false),
    val emojiService: ChatterEmojiService = DefaultChatterEmojiService(),
    val traceRecorder: AiTraceRecorder = NoOpAiTraceRecorder,
    val config: ChatterConfig = ChatterConfig(),
    val randomProvider: (minInclusive: Long, maxInclusive: Long) -> Long = { min, max ->
        Random.nextLong(min, max + 1)
    },
) {
    private val logger: Logger = LoggerFactory.getLogger(ChatterTurnExecutor::class.java)
    private val deliveryEngine = ChatterDeliveryEngine(channelPort = channelPort, randomProvider = randomProvider)
    private val silentReactionCoordinator =
        ChatterSilentReactionCoordinator(chatterGenerator = chatterGenerator, deliveryEngine = deliveryEngine, logger = logger)

    internal suspend fun executeLiveTurn(request: LiveTurnRequest): Boolean {
        val message = request.message
        val session = startTraceSession(message, request.guildId, request.authorId, request.isDirectMention, request.trigger)
        return runTracedSession(
            session = session,
            burstSkipReason = "Cancelled by newer channel message before send",
            unexpectedErrorPrefix = "Unexpected error in ChatterTurnExecutor.executeLiveTurn",
        ) {
            request.scheduleGate?.activeUnavailableBlock()?.let { unavailableBlock ->
                request.scheduleGate.recordDeferredInSession(
                    message = message,
                    guildId = request.guildId,
                    isBotAuthor = request.isBotAuthor,
                    session = session,
                    block = unavailableBlock,
                )
                return@runTracedSession false
            }

            executeTurnWithReadingSimulation(
                TurnSetup(
                    message = message,
                    selfId = request.selfId,
                    guildId = request.guildId,
                    authorId = request.authorId,
                    isDirectInteraction = request.isDirectMention,
                    isDeferredCatchUp = false,
                    forceReplyThreading = false,
                    preScanScope = request.backgroundScope,
                    fallbackHistory = null,
                    session = session,
                    markDispatching = request.markDispatching,
                    onPersonaResolved = { request.scheduleGate?.recordActiveScheduleInSession(session, it.scheduleBlock) },
                ),
            ) { turnContext, baseThreshold ->
                if (!request.isDirectMention) {
                    val outcome = evaluateParticipation(turnContext, baseThreshold)
                    if (outcome != null) return@executeTurnWithReadingSimulation outcome
                } else {
                    logger.info("Direct bot mention detected on message {}; bypassing decision evaluation", message.id)
                }
                executeReplyPipeline(turnContext)
            }
        }
    }

    internal suspend fun executeDeferredTurn(request: DeferredTurnRequest): Boolean {
        val message = request.targetMessage
        val authorId = resolveAuthorId(message)
        val guildId = runCatching { message.data.guildId.value }.getOrNull()
        val isDirect = request.directInteraction.isDirect
        val session = startTraceSession(message, guildId, authorId, isDirect, request.directInteraction.toAiTraceTrigger())
        session.recordScheduleState(
            scheduleBlockTitle = request.currentBlock.activityTitle,
            scheduleAvailability = request.currentBlock.availability.name,
        )

        return runTracedSession(
            session = session,
            burstSkipReason = "Deferred catch-up yielded to live chat",
            unexpectedErrorPrefix = "Deferred catch-up delivery failed",
        ) {
            executeTurnWithReadingSimulation(
                TurnSetup(
                    message = message,
                    selfId = request.selfId,
                    guildId = guildId,
                    authorId = authorId,
                    isDirectInteraction = isDirect,
                    isDeferredCatchUp = true,
                    forceReplyThreading = true,
                    preScanScope = null,
                    fallbackHistory = request.eligibleMessages.filter { it.id <= message.id },
                    session = session,
                    markDispatching = request.markDispatching,
                    preResolvedMentions = request.preResolvedMentions,
                ),
            ) { turnContext, _ ->
                when (request.selection.action) {
                    CatchUpAction.REPLY -> executeReplyPipeline(turnContext, request.isUnavailableBeforeReplyDispatch)
                    CatchUpAction.REACT -> executeDeferredReact(turnContext, request.isUnavailableBeforeReactDispatch)
                }
            }
        }
    }

    private suspend fun executeTurnWithReadingSimulation(
        setup: TurnSetup,
        actionBlock: suspend (TurnExecutionContext, Double) -> Boolean,
    ): Boolean =
        deliveryEngine.withReadingSimulation {
            val baseThreshold = config.decision.threshold
            val personaState = personaStateProvider.currentState(baseThreshold)
            val resolved = resolveThresholdAndRecordTrace(setup.message, setup.guildId, setup.authorId, personaState, setup.session)
            setup.onPersonaResolved(personaState)

            val previousMessages = fetchHistoryBefore(setup.message)
            currentCoroutineContext().ensureActive()
            val allRaw =
                if (previousMessages.isNotEmpty() || setup.fallbackHistory == null) {
                    previousMessages + setup.message
                } else {
                    setup.fallbackHistory
                }
            val emojiTurn = beginEmojiTurn(setup.message, setup.guildId, setup.preScanScope)

            val sharedTurnContext = contextCollector.openTurnContext(allRaw, setup.selfId, setup.preResolvedMentions)
            val turnContext = setup.toExecutionContext(personaState, resolved, emojiTurn, this, sharedTurnContext)
            actionBlock(turnContext, baseThreshold)
        }

    private fun startTraceSession(
        message: Message,
        guildId: Snowflake?,
        authorId: Snowflake?,
        isDirectMention: Boolean,
        trigger: AiTraceTrigger,
    ): AiTraceSession =
        traceRecorder
            .startSession(
                pipeline = AiTracePipeline.CHATTER,
                trigger = trigger,
                discord =
                    AiTraceDiscordContext(
                        guildId = guildId?.toString(),
                        channelId = message.channelId.toString(),
                        messageId = message.id.toString(),
                        authorId = authorId?.toString(),
                        reactingUserId = null,
                        isDirectMention = isDirectMention,
                    ),
            ).also { it.registerSecret(config.apiKey) }

    private suspend fun runTracedSession(
        session: AiTraceSession,
        burstSkipReason: String,
        unexpectedErrorPrefix: String,
        block: suspend () -> Boolean,
    ): Boolean =
        try {
            withAiTraceSession(session) { block() }
        } catch (e: BurstInterruptedCancellationException) {
            logger.debug("Pre-send cancellation skipped Chatter run: {}", e.message)
            session.skip(reason = e.message ?: burstSkipReason)
            false
        } catch (e: CancellationException) {
            session.skip(reason = e.message ?: "Cancelled before send")
            throw e
        } catch (e: Exception) {
            logger.error("{}: {}", unexpectedErrorPrefix, e.message, e)
            session.fail(AiTraceFailureCategory.UNEXPECTED_ERROR, "$unexpectedErrorPrefix: ${e.message}")
            false
        } finally {
            session.finish()
        }

    private suspend fun resolveThresholdAndRecordTrace(
        message: Message,
        guildId: Snowflake?,
        authorId: Snowflake?,
        personaState: PersonaState,
        session: AiTraceSession,
    ): ChatterAffinityHelper.ResolvedThresholdState =
        ChatterAffinityHelper.resolveThresholdAndRecordTrace(
            memoryStore = chatterGenerator.memoryStore,
            context =
                ChatterAffinityHelper.ThresholdTraceContext(
                    guildId = guildId,
                    authorId = authorId,
                    personaState = personaState,
                    reactionThreshold = config.reactionThreshold,
                    momentumState = filter.currentMomentumState(message.channelId),
                    configuredMomentumBoost = config.momentumThresholdBoost,
                    fatigueState = filter.currentFatigueState(message.channelId),
                ),
            session = session,
            logger = logger,
        )

    private suspend fun fetchHistoryBefore(message: Message): List<Message> {
        val fetchLimit = maxOf(contextCollector.decisionMessageCount, contextCollector.historyMessageCount)
        return try {
            channelPort.fetchMessagesBefore(message, fetchLimit)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Failed to fetch channel history for message {}: {}", message.id, e.message)
            emptyList()
        }
    }

    private fun beginEmojiTurn(
        message: Message,
        guildId: Snowflake?,
        preScanScope: CoroutineScope?,
    ): ChatterEmojiTurn =
        emojiService.beginTurn(
            channelId = message.channelId,
            guildId = guildId,
            guildEmojisProvider = { resolveGuildCustomEmojis(message) },
            applicationEmojisProvider = { channelPort.listApplicationEmojis(message) },
            preScanScope = preScanScope,
        )

    private suspend fun evaluateParticipation(
        context: TurnExecutionContext,
        baseThreshold: Double,
    ): Boolean? {
        val message = context.message
        val annotatedContext = prepareAnnotatedDecisionContext(context) ?: return false

        val decision = evaluateDecision(annotatedContext, context) ?: return false
        currentCoroutineContext().ensureActive()
        if (decision.shouldParticipate) return null

        val noul = decision.noul
        if (noul != null && context.reactionThreshold < context.effectiveThreshold && noul >= context.reactionThreshold) {
            return handleSilentReactionBranch(context, annotatedContext, noul, decision.confidence)
        }

        logger.debug(
            "Decision client evaluated shouldParticipate=false for message {} (noul={}, effectiveThreshold={}, reactionThreshold={})",
            message.id,
            decision.noul,
            context.effectiveThreshold,
            context.reactionThreshold,
        )
        if (decision.noul != null) {
            context.session.skip(
                reason =
                    "Participation decision skipped (noul=${decision.noul}, confidence=${decision.confidence}, " +
                        "threshold=${context.effectiveThreshold}, reactionThreshold=${context.reactionThreshold}, baseThreshold=$baseThreshold)",
            )
        }
        return false
    }

    private suspend fun executeDeferredReact(
        context: TurnExecutionContext,
        isUnavailableBeforeDispatch: () -> Boolean,
    ): Boolean {
        val annotatedContext =
            prepareAnnotatedDecisionContext(
                context = context,
                abortReasonIfUnavailable = {
                    if (isUnavailableBeforeDispatch()) {
                        "Deferred catch-up aborted before reaction dispatch: schedule unavailable"
                    } else {
                        null
                    }
                },
            ) ?: return false
        return silentReactionCoordinator.handleSilentReactionPath(
            context.toSilentReactionRequest(annotatedContext, noul = 1.0, confidence = 1.0),
        )
    }

    private suspend fun prepareAnnotatedDecisionContext(
        context: TurnExecutionContext,
        abortReasonIfUnavailable: (() -> String?)? = null,
    ): ChatterDecisionContext? {
        val decisionContext = collectDecisionContext(context) ?: return null
        currentCoroutineContext().ensureActive()
        if (decisionContext.transcript.isBlank() && decisionContext.images.isEmpty()) {
            logger.debug("Assembled decision dialogue state is blank; skipping evaluation")
            context.session.fail(AiTraceFailureCategory.CONTEXT_ERROR, "Assembled decision dialogue state is blank")
            return null
        }
        val abortReason = abortReasonIfUnavailable?.invoke()
        if (abortReason != null) {
            context.session.skip(reason = abortReason)
            return null
        }
        val annotatedTranscript = context.emojiTurn.annotateTranscript(decisionContext.transcript)
        currentCoroutineContext().ensureActive()
        return decisionContext.copy(transcript = annotatedTranscript)
    }

    private suspend fun collectDecisionContext(context: TurnExecutionContext): ChatterDecisionContext? =
        collectContextSafely(context, "decision") { context.turnContext.collectDecisionContext() }

    private suspend fun evaluateDecision(
        annotatedContext: ChatterDecisionContext,
        context: TurnExecutionContext,
    ): ParticipationDecision? {
        val client = requireNotNull(decisionClient) { "ChatterTurnExecutor requires decisionClient for live evaluation" }
        return try {
            client.decide(annotatedContext.transcript, annotatedContext.images, effectiveThreshold = context.effectiveThreshold)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Gemini decision evaluation threw error for state: {}", e.message)
            context.session.fail(AiTraceFailureCategory.UNEXPECTED_ERROR, "Gemini decision evaluation threw error: ${e.message}")
            null
        }
    }

    private suspend fun handleSilentReactionBranch(
        context: TurnExecutionContext,
        annotatedContext: ChatterDecisionContext,
        noul: Double,
        confidence: Double?,
    ): Boolean {
        if (context.relationship.tier.suppressFriendlySilentReaction) {
            logger.debug(
                "Silent reaction suppressed for {} user {} on message {} (noul={}, effectiveThreshold={}, reactionThreshold={})",
                context.relationship.tier,
                context.authorId,
                context.message.id,
                noul,
                context.effectiveThreshold,
                context.reactionThreshold,
            )
            context.session.skip(
                reason =
                    "Silent reaction suppressed for ${context.relationship.tier.name} user " +
                        "(noul=$noul, confidence=$confidence, threshold=${context.effectiveThreshold}, reactionThreshold=${context.reactionThreshold})",
            )
            return false
        }

        return silentReactionCoordinator.handleSilentReactionPath(
            context.toSilentReactionRequest(annotatedContext, noul = noul, confidence = confidence),
        )
    }

    private suspend fun executeReplyPipeline(
        context: TurnExecutionContext,
        isUnavailableBeforeDispatch: () -> Boolean = { false },
    ): Boolean {
        val message = context.message
        val replyContext = collectReplyContext(context) ?: return false
        currentCoroutineContext().ensureActive()

        if (replyContext.transcript.isBlank() && replyContext.imageAttachments.isEmpty() && replyContext.videoUri.isNullOrBlank()) {
            logger.debug("No valid chat messages or media found in reply context for message {}", message.id)
            context.session.fail(AiTraceFailureCategory.CONTEXT_ERROR, "Reply context is blank and contains no media")
            return false
        }

        val preparedEmojis = context.emojiTurn.prepareReplyEmojis(replyContext.transcript)
        val allowMentionDisengagement =
            ChatterAffinityHelper.allowsMentionDisengagement(
                isDirectMention = context.isDirectInteraction,
                relationship = context.relationship,
            )
        val chatterInput = buildChatterInput(context, replyContext, preparedEmojis, allowMentionDisengagement)
        val replyText = generateReply(context, chatterInput) ?: return false
        currentCoroutineContext().ensureActive()

        val cleanedReplyText =
            when (val outcome = ChatterPromptBuilder.parseDisengagementOutcome(replyText, allowDisengagement = allowMentionDisengagement)) {
                is ChatterPromptBuilder.DisengagementOutcome.NoReply -> {
                    logger.info(
                        "Direct mention disengaged with [NO_REPLY] for {} user {} in channel {}",
                        context.relationship.tier,
                        context.authorId,
                        message.channelId,
                    )
                    context.session.skip(reason = "Direct mention disengaged with [NO_REPLY] for ${context.relationship.tier.name} user")
                    return false
                }

                is ChatterPromptBuilder.DisengagementOutcome.ColdReact -> {
                    if (isUnavailableBeforeDispatch()) {
                        context.session.skip(reason = "Deferred catch-up aborted before cold reaction dispatch: schedule unavailable")
                        return false
                    }
                    return handleColdReact(context, replyContext, preparedEmojis)
                }

                is ChatterPromptBuilder.DisengagementOutcome.Text -> {
                    outcome.text
                }
            }

        val segments = validateAndSplitSegments(context, cleanedReplyText) ?: return false
        if (isUnavailableBeforeDispatch()) {
            context.session.skip(reason = "Deferred catch-up aborted before reply dispatch: schedule unavailable")
            return false
        }
        if (!deliverSegments(context, segments)) return false

        recordDeliveryState(context, segments)
        return true
    }

    private suspend fun collectReplyContext(context: TurnExecutionContext): PreparedChatterContext? =
        collectContextSafely(context, "reply") { context.turnContext.collectReplyContext() }

    private suspend inline fun <T> collectContextSafely(
        context: TurnExecutionContext,
        label: String,
        block: () -> T,
    ): T? =
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.warn("Error collecting {} context for message {}: {}", label, context.message.id, e.message)
            context.session.fail(
                AiTraceFailureCategory.CONTEXT_ERROR,
                "Error collecting $label context for message ${context.message.id}: ${e.message}",
            )
            null
        }

    private fun buildChatterInput(
        context: TurnExecutionContext,
        replyContext: PreparedChatterContext,
        preparedEmojis: PreparedPromptEmojis,
        allowMentionDisengagement: Boolean,
    ): ChatterInput =
        replyContext
            .toChatterInput(isDirectMention = context.isDirectInteraction)
            .copy(
                transcript = preparedEmojis.transcript,
                personaState = context.personaState,
                guildEmojis = preparedEmojis.guildEmojis,
                applicationEmojis = preparedEmojis.applicationEmojis,
                guildId = context.guildId?.toString(),
                channelId = context.message.channelId.toString(),
                authorId = context.authorId?.toString(),
                authorRelationship =
                    context.relationship.takeIf { context.guildId != null && context.authorId != null && chatterGenerator.memoryStore != null },
                allowMentionDisengagement = allowMentionDisengagement,
            )

    private suspend fun generateReply(
        context: TurnExecutionContext,
        chatterInput: ChatterInput,
    ): String? =
        try {
            chatterGenerator.generateReply(chatterInput).also {
                if (it == null) logger.debug("ChatterGenerator returned null reply for message {}", context.message.id)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            logger.error("ChatterGenerator failed to generate reply: {}", e.message, e)
            context.session.fail(AiTraceFailureCategory.UNEXPECTED_ERROR, "ChatterGenerator failed to generate reply: ${e.message}")
            null
        }

    private suspend fun handleColdReact(
        context: TurnExecutionContext,
        replyContext: PreparedChatterContext,
        preparedEmojis: PreparedPromptEmojis,
    ): Boolean =
        silentReactionCoordinator.handleSilentReactionPath(
            context.toSilentReactionRequest(
                decisionContext = ChatterDecisionContext(preparedEmojis.transcript, replyContext.imageAttachments, coldReaction = true),
                noul = 0.0,
                confidence = null,
            ),
        )

    private fun validateAndSplitSegments(
        context: TurnExecutionContext,
        cleanedReplyText: String,
    ): List<String>? {
        if (cleanedReplyText.isBlank()) {
            logger.debug("ChatterGenerator returned blank reply for message {}", context.message.id)
            context.session.fail(AiTraceFailureCategory.EMPTY_OUTPUT, "ChatterGenerator returned blank reply")
            return null
        }
        val segments = ChatterPromptBuilder.splitReplySegments(cleanedReplyText)
        if (segments.isEmpty()) {
            logger.debug("ChatterPromptBuilder.splitReplySegments returned no segments for message {}", context.message.id)
            context.session.fail(AiTraceFailureCategory.EMPTY_OUTPUT, "ChatterGenerator returned blank segments")
            return null
        }
        return segments
    }

    private suspend fun deliverSegments(
        context: TurnExecutionContext,
        segments: List<String>,
    ): Boolean {
        val message = context.message
        val delivered =
            try {
                deliveryEngine.deliverSegmentedReply(
                    anchor = message,
                    segments = segments,
                    selfId = context.selfId,
                    readingSimulation = context.readingScope,
                    markDispatching = context.markDispatching,
                    forceReplyThreading = context.forceReplyThreading,
                    pingRepliedUser = context.isDirectInteraction,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.error("Failed to send reply to channel {}: {}", message.channelId, e.message, e)
                context.session.fail(AiTraceFailureCategory.UNEXPECTED_ERROR, "Failed to deliver Discord reply: ${e.message}")
                return false
            }
        if (delivered == DeliveryOutcome.CancelledBeforeDispatch) {
            context.session.skip(reason = "Cancelled right before dispatch lock in channel ${message.channelId}")
            return false
        }
        return true
    }

    private suspend fun recordDeliveryState(
        context: TurnExecutionContext,
        segments: List<String>,
    ) {
        val channelId = context.message.channelId
        val deliveredOutput = segments.joinToString("\n")
        filter.cooldownCache.record(channelId)
        if (context.isDirectInteraction) {
            filter.resetFatigue(channelId)
            filter.recordMomentumReply(channelId = channelId, isDirectMention = true)
        } else if (!context.isDeferredCatchUp) {
            if (filter.currentMomentumState(channelId).active) {
                filter.recordMomentumReply(channelId = channelId, isDirectMention = false)
            } else {
                filter.recordAmbientFatigue(channelId)
            }
        }
        context.emojiTurn.recordDeliveredReply(segments)
        context.session.complete(finalOutput = deliveredOutput)
        logger.info("Chatter sent reply to channel {}: {}", channelId, deliveredOutput)
    }

    private suspend fun resolveGuildCustomEmojis(message: Message): List<GuildCustomEmoji> {
        val guildEmojis =
            try {
                channelPort.listGuildCustomEmojis(message).toAvailableGuildCustomEmojis()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("Failed to resolve guild emojis for message {} in channel {}: {}", message.id, message.channelId, e.message)
                return emptyList()
            }
        if (guildEmojis.isEmpty()) {
            logger.debug("No guild custom emojis available for message {} in channel {}", message.id, message.channelId)
        }
        return guildEmojis
    }
}
