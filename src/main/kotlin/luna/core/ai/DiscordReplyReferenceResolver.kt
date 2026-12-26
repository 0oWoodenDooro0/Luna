package luna.core.ai

import dev.kord.common.entity.Snowflake
import dev.kord.core.entity.Message
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.slf4j.Logger

/**
 * Outcome of a [DiscordReplyReferenceResolver.resolve] pass: external reply references keyed by
 * the in-window message that referenced them, plus every message id whose reference metadata was
 * inspected (whether resolved, in-window, skipped-as-duplicate, or failed). Callers use
 * [attemptedMessageIds] to avoid re-attempting the same messages on subsequent passes.
 */
data class ResolvedReplyReferences(
    val referencesByMessage: Map<Snowflake, Message>,
    val attemptedMessageIds: Set<Snowflake>,
)

/**
 * Resolves out-of-slice replied-to messages for the Dialogue Context Engine with strictly bounded
 * Discord REST usage:
 * - messages already present in [preResolvedByMessageId] are reused without fetching;
 * - local reference metadata (`referencedMessage` / `messageReference.data.id`) that points inside
 *   the current window never triggers [referenceFetcher];
 * - distinct external reference ids are fetched at most once each, no more than
 *   [maxConcurrentFetches] concurrently, and never beyond [maxExternalReferences] total;
 * - messages listed in [alreadyAttemptedMessageIds] are skipped entirely.
 *
 * Logging is delegated to the caller-supplied [logger] so warnings stay attributable to the
 * owning pipeline component (e.g. `DiscordDialogueContextEngine`).
 */
internal class DiscordReplyReferenceResolver(
    val maxConcurrentFetches: Int = DEFAULT_MAX_CONCURRENT_FETCHES,
) {
    private class FetchRequest(
        val message: Message,
        val knownRefId: Snowflake?,
    )

    suspend fun resolve(
        messages: List<Message>,
        maxExternalReferences: Int,
        logger: Logger,
        referenceFetcher: suspend (Message) -> Message?,
        preResolvedByMessageId: Map<Snowflake, Message> = emptyMap(),
        alreadyAttemptedMessageIds: Set<Snowflake> = emptySet(),
    ): ResolvedReplyReferences {
        if (maxExternalReferences <= 0 || messages.isEmpty()) {
            return ResolvedReplyReferences(emptyMap(), alreadyAttemptedMessageIds)
        }
        val windowMessageIds = messages.map { it.id }.toSet()
        val attemptedMessageIds = linkedSetOf<Snowflake>().apply { addAll(alreadyAttemptedMessageIds) }
        val referencesByMessage = linkedMapOf<Snowflake, Message>()
        val externalRefsById = linkedMapOf<Snowflake, Message>()
        val knownRefOwners = linkedMapOf<Snowflake, MutableList<Snowflake>>()
        val fetchRequests = mutableListOf<FetchRequest>()
        var queuedKnownRefFetches = 0

        // Pre-seed valid out-of-window pre-resolved references so cap accounting and dedup
        // reflect them before inspecting older messages in an expanded window.
        for (msg in messages) {
            val preResolved = preResolvedByMessageId[msg.id] ?: continue
            attemptedMessageIds.add(msg.id)
            if (preResolved.id in windowMessageIds) continue
            val existing = externalRefsById[preResolved.id]
            if (existing != null) {
                referencesByMessage[msg.id] = existing
            } else if (externalRefsById.size < maxExternalReferences) {
                externalRefsById[preResolved.id] = preResolved
                referencesByMessage[msg.id] = preResolved
            }
        }

        for (msg in messages) {
            if (msg.id in preResolvedByMessageId) {
                continue
            }
            if (msg.id in alreadyAttemptedMessageIds) {
                continue
            }
            val knownRefId = resolveKnownRefId(msg)
            if (knownRefId == null) {
                fetchRequests.add(FetchRequest(msg, null))
                continue
            }
            if (knownRefId in windowMessageIds) {
                attemptedMessageIds.add(msg.id)
                continue
            }
            val alreadyResolved = externalRefsById[knownRefId]
            if (alreadyResolved != null) {
                referencesByMessage[msg.id] = alreadyResolved
                attemptedMessageIds.add(msg.id)
                continue
            }
            val existingOwners = knownRefOwners[knownRefId]
            if (existingOwners != null) {
                existingOwners.add(msg.id)
                continue
            }
            if (externalRefsById.size + queuedKnownRefFetches >= maxExternalReferences) {
                logger.debug(
                    "Skipping external reply reference {} for message {}: reached maxExternalReferences={}",
                    knownRefId,
                    msg.id,
                    maxExternalReferences,
                )
                // Do not mark cap-skipped messages as attempted: an expanded window may drop
                // decision-only external refs into the window, freeing slots for this message.
                continue
            }
            knownRefOwners[knownRefId] = mutableListOf(msg.id)
            fetchRequests.add(FetchRequest(msg, knownRefId))
            queuedKnownRefFetches++
        }

        if (fetchRequests.isNotEmpty()) {
            val semaphore = Semaphore(maxConcurrentFetches.coerceAtLeast(1))
            val fetched =
                coroutineScope {
                    fetchRequests
                        .map { request ->
                            async {
                                semaphore.withPermit {
                                    try {
                                        referenceFetcher(request.message)
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        logger.warn(
                                            "Failed to resolve external reply reference for message {}: {}",
                                            request.message.id,
                                            e.message ?: e::class.simpleName,
                                        )
                                        null
                                    }
                                }
                            }
                        }.awaitAll()
                }
            for ((request, ref) in fetchRequests.zip(fetched)) {
                val owners =
                    request.knownRefId?.let { knownRefOwners[it] } ?: listOf(request.message.id)
                if (ref == null || ref.id in windowMessageIds) {
                    attemptedMessageIds.addAll(owners)
                    continue
                }
                val existing = externalRefsById[ref.id]
                if (existing != null) {
                    for (ownerId in owners) {
                        referencesByMessage[ownerId] = existing
                    }
                    attemptedMessageIds.addAll(owners)
                    continue
                }
                if (externalRefsById.size < maxExternalReferences) {
                    externalRefsById[ref.id] = ref
                    for (ownerId in owners) {
                        referencesByMessage[ownerId] = ref
                    }
                    attemptedMessageIds.addAll(owners)
                } else {
                    logger.debug(
                        "Skipping external reply reference {} for message {}: reached maxExternalReferences={}",
                        ref.id,
                        request.message.id,
                        maxExternalReferences,
                    )
                }
            }
        }

        return ResolvedReplyReferences(referencesByMessage, attemptedMessageIds)
    }

    /** Reads zero-network local reference metadata; returns `null` when absent or non-positive. */
    private fun resolveKnownRefId(msg: Message): Snowflake? {
        val embeddedRefId = degradeToNull { msg.referencedMessage?.id }?.takeIf { it.value > 0UL }
        if (embeddedRefId != null) return embeddedRefId
        return degradeToNull {
            msg.messageReference
                ?.data
                ?.id
                ?.value
        }?.takeIf { it.value > 0UL }
    }

    companion object {
        const val DEFAULT_MAX_CONCURRENT_FETCHES = 4
    }
}
