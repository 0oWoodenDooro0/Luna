package luna.chatter

import dev.kord.common.entity.Snowflake
import dev.kord.core.entity.Message
import luna.core.ai.ResolvedSliceMentions

/**
 * Per-turn context shared by the lightweight decision pass and the heavy reply pass of one
 * Chatter Pipeline turn.
 *
 * Each expensive assembly step — noise filtering, Working Memory Windowing, external Reply
 * Reference Chaining, mention resolution, and the channel-context block — runs at most once per
 * turn: whichever pass runs first pays the cost and the other reuses the accumulated state.
 * Instances are confined to a single turn coroutine and are not thread-safe.
 */
interface ChatterTurnContext {
    suspend fun collectDecisionContext(): ChatterDecisionContext

    suspend fun collectReplyContext(): PreparedChatterContext
}

/**
 * Default [ChatterTurnContext] implementation backed by [collector]. Reply-reference resolution is
 * incremental across passes via `preResolvedByMessageId` / attempted-id watermarks, and mention
 * resolution produced by the first pass seeds the second pass so known ids skip cache/REST work.
 */
internal class DefaultChatterTurnContext(
    private val collector: ChatterContextCollector,
    private val messages: List<Message>,
    private val kordSelfId: Snowflake?,
    seedMentions: ResolvedSliceMentions? = null,
) : ChatterTurnContext {
    private val policy = collector.chatterPolicy()

    private var resolvedSelfIdCache: Snowflake? = null
    private var selfIdResolved = false
    private var recentCache: List<Message>? = null
    private var replyReferences: Map<Snowflake, Message> = emptyMap()
    private var attemptedReferenceIds: Set<Snowflake> = emptySet()
    private var sharedMentions: ResolvedSliceMentions? = seedMentions
    private var channelContextComputed = false
    private var channelContextCache: String? = null
    private var decisionResult: ChatterDecisionContext? = null
    private var replyResult: PreparedChatterContext? = null

    override suspend fun collectDecisionContext(): ChatterDecisionContext {
        decisionResult?.let { return it }
        val recent = recentMessages()
        val result =
            if (recent.isEmpty()) {
                ChatterDecisionContext(transcript = "", images = emptyList())
            } else {
                val window = recent.takeLast(collector.decisionMessageCount.coerceAtLeast(1))
                val windowContext = formatWindow(window, collector.maxDecisionImages)
                val transcript =
                    collector.formatDecisionTranscript(
                        formattedTurns = windowContext.formatted.turns,
                        kordSelfId = resolvedSelfId(),
                        channelContext = channelContext(),
                    )
                ChatterDecisionContext(transcript = transcript, images = windowContext.images)
            }
        decisionResult = result
        return result
    }

    override suspend fun collectReplyContext(): PreparedChatterContext {
        replyResult?.let { return it }
        val recent = recentMessages()
        val result =
            if (recent.isEmpty()) {
                PreparedChatterContext(transcript = "")
            } else {
                val window = recent.takeLast(collector.historyMessageCount.coerceAtLeast(1))
                val oldestWindowTimestampMs =
                    window.firstNotNullOfOrNull { msg ->
                        runCatching { msg.timestamp.toEpochMilliseconds() }.getOrNull()
                    }
                val windowContext = formatWindow(window, collector.maxImages)
                val enrichment =
                    collector.contextEngine.enrichLinks(
                        messages = window,
                        policy = windowContext.policy,
                        imagesByMessage = windowContext.imagesByMessage,
                        peekResolver = collector.peekResolver,
                    )
                val dialogueTranscript = windowContext.formatted.transcript
                val transcript =
                    if (enrichment.resolvedPost != null) {
                        collector.buildEnrichedTranscript(
                            dialogueTranscript = dialogueTranscript,
                            postTitle = enrichment.title,
                            postUrl = enrichment.resolvedUrl ?: enrichment.primaryUrl.orEmpty(),
                            postContent = enrichment.postContent,
                            comments = enrichment.comments,
                        )
                    } else {
                        dialogueTranscript
                    }
                PreparedChatterContext(
                    transcript = transcript,
                    imageAttachments = windowContext.images,
                    primaryUrl = enrichment.primaryUrl,
                    title = enrichment.title,
                    url = enrichment.resolvedUrl,
                    postContent = enrichment.postContent,
                    comments = enrichment.comments,
                    videoUri = enrichment.videoUri,
                    videoDurationSeconds = enrichment.videoDurationSeconds,
                    webUrls = enrichment.classifiedUrls.webUrls,
                    oldestWindowTimestampMs = oldestWindowTimestampMs,
                    channelContext = channelContext(),
                )
            }
        replyResult = result
        return result
    }

    private suspend fun resolvedSelfId(): Snowflake? {
        if (selfIdResolved) return resolvedSelfIdCache
        val resolved = kordSelfId ?: messages.firstNotNullOfOrNull { runCatching { it.kord.selfId }.getOrNull() }
        resolvedSelfIdCache = resolved
        selfIdResolved = true
        return resolved
    }

    private suspend fun recentMessages(): List<Message> {
        recentCache?.let { return it }
        val selfId = resolvedSelfId()
        val filtered =
            collector.noiseFilter
                .filterContextMessagesResolvingReplies(messages, selfId)
                .distinctBy { it.id }
        val recent = if (filtered.isEmpty()) emptyList() else collector.filterByRecencyWindow(filtered)
        recentCache = recent
        return recent
    }

    private suspend fun formatWindow(
        window: List<Message>,
        maxWindowImages: Int,
    ): ChatterContextCollector.FormattedChatterWindow {
        val windowReplyReferences = resolveReplyReferencesForWindow(window)
        val windowContext =
            collector.formatChatterWindow(
                window = window,
                maxWindowImages = maxWindowImages,
                kordSelfId = resolvedSelfId(),
                replyReferencesByMessage = windowReplyReferences,
                seedMentions = sharedMentions,
            )
        windowContext.formatted.resolvedMentions?.let { sharedMentions = it }
        return windowContext
    }

    /**
     * Extends the turn-wide Reply Reference Chaining state to cover [window] without re-fetching
     * references already resolved (or already attempted) by an earlier pass in this same turn,
     * returning only references that remain external to [window].
     */
    private suspend fun resolveReplyReferencesForWindow(window: List<Message>): Map<Snowflake, Message> {
        val resolved =
            collector.contextEngine.resolveExternalReplyReferencesDetailed(
                messages = window,
                policy = policy,
                referenceFetcher = collector.referenceFetcher,
                preResolvedByMessageId = replyReferences,
                alreadyAttemptedMessageIds = attemptedReferenceIds,
            )
        replyReferences = replyReferences + resolved.referencesByMessage
        attemptedReferenceIds = resolved.attemptedMessageIds
        return resolved.referencesByMessage
    }

    private suspend fun channelContext(): String? {
        if (channelContextComputed) return channelContextCache
        val recent = recentMessages()
        channelContextCache =
            ChatterChannelContextResolver.resolveBlock(
                messages = recent,
                metadataCache = collector.contextEngine.mentionResolver.metadataCache,
            )
        channelContextComputed = true
        return channelContextCache
    }
}
