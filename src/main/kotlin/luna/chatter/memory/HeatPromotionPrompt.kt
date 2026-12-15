package luna.chatter.memory

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.ExperimentalSerializationApi
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNames
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.decodeFromJsonElement
import luna.core.ai.AiAttemptStage
import luna.core.ai.AiTraceDiscordContext
import luna.core.ai.AiTracePipeline
import luna.core.ai.AiTraceRecorder
import luna.core.ai.AiTraceTrigger
import luna.core.ai.withAiTraceSession
import luna.core.ai.withDiscordTrace
import luna.gemini.AiTraceFailureCategory
import luna.gemini.GeminiInteractionClient
import luna.gemini.GeminiInteractionGenerationConfig
import luna.gemini.GeminiInteractionInput
import luna.gemini.GeminiInteractionRequest
import luna.gemini.InteractionExecutionResult
import luna.gemini.InteractionTraceContext
import org.slf4j.LoggerFactory
import java.time.Clock

@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class LtmFactMutationDto(
    @JsonNames("op", "type", "operation")
    val action: String? = null,
    val id: String? = null,
    val content: String? = null,
)

@OptIn(ExperimentalSerializationApi::class)
@Serializable
internal data class LtmFactMutationEnvelopeDto(
    @JsonNames("ltm_facts", "facts", "patches")
    val mutations: List<LtmFactMutationDto> = emptyList(),
)

internal data class HeatPromotionContext(
    val memoryStore: ChatterMemoryStore,
    val interactionClient: GeminiInteractionClient,
    val model: String,
    val baseUrl: String,
    val apiKey: String,
    val maxOutputTokens: Int,
    val clock: Clock,
    val traceRecorder: AiTraceRecorder,
)

internal data class PromotionScopeKey(
    val guildId: String,
    val scope: MemoryScope,
    val targetUserId: String?,
)

/**
 * Prompt builder, parser, and fail-open background executor for `Heat Promotion`,
 * condensing high-heat `Atomic Fact` rows into durable `Core Fact` entries in `ltm_facts`
 * and atomically deleting promoted source rows from `chatter_memories`.
 */
internal object HeatPromotionPrompt {
    private val logger = LoggerFactory.getLogger(HeatPromotionPrompt::class.java)
    private val json = Json { ignoreUnknownKeys = true }

    const val MAX_GROUPS_PER_TICK = 3
    const val MAX_MEMORIES_PER_GROUP = 10
    const val HOT_SCAN_LIMIT = 50

    val SYSTEM_INSTRUCTION: String =
        """
        You consolidate frequently recalled Atomic Facts into concise, durable Core Facts for long-term memory (`ltm_facts`).
        Rules:
        - Existing Core Facts for this exact scope are labeled with short aliases `[f1]`, `[f2]`, etc.
        - Condense and merge the hot Atomic Facts cleanly into durable, standalone Core Facts (preserving names/subjects; omit transient noise).
        - For each warranted change, output a mutation object with `"action"`:
          - `ADD`: create a new condensed Core Fact (`{"action": "ADD", "content": "<concise core fact>"}`).
          - `UPDATE`: merge into or refine an existing Core Fact (`{"action": "UPDATE", "id": "f1", "content": "<updated core fact>"}`).
          - `REAFFIRM`: keep an existing Core Fact as-is while refreshing its timestamp (`{"action": "REAFFIRM", "id": "f1"}`).
          - `DELETE`: remove an existing Core Fact contradicted by the newer hot facts (`{"action": "DELETE", "id": "f1"}`).
        - Output ONLY a valid JSON array `[...]` (or `[]` if all hot facts are already accurately captured and redundant).
        """.trimIndent()

    fun buildPrompt(
        scopeKey: PromotionScopeKey,
        existingFacts: List<LtmFactRecord>,
        hotMemories: List<ChatterMemoryRecord>,
    ): Pair<String, Map<String, LtmFactRecord>> {
        val aliasMap = linkedMapOf<String, LtmFactRecord>()
        var nextIndex = 1

        val prompt =
            buildString {
                val scopeDesc =
                    if (scopeKey.scope == MemoryScope.USER) {
                        "user (uid:${scopeKey.targetUserId})"
                    } else {
                        "guild"
                    }
                appendLine("Target scope: $scopeDesc")
                appendLine()
                appendLine("Existing Core Facts (ltm_facts):")
                if (existingFacts.isEmpty()) {
                    appendLine("  (none)")
                } else {
                    existingFacts.forEach { fact ->
                        val alias = "f${nextIndex++}"
                        aliasMap[alias] = fact
                        appendLine("  [$alias] ${fact.content}")
                    }
                }
                appendLine()
                appendLine("Hot Atomic Facts to condense and promote:")
                hotMemories.forEachIndexed { idx, memory ->
                    appendLine("  ${idx + 1}. (importance=${memory.importance}) ${memory.content}")
                }
            }
        return prompt to aliasMap
    }

    fun parseMutations(
        scopeKey: PromotionScopeKey,
        responseText: String,
        aliasMap: Map<String, LtmFactRecord>,
    ): Result<List<LtmFactMutation>> =
        runCatching {
            val stripped = MemoryCandidateProcessor.stripJsonFences(responseText)
            val element = json.parseToJsonElement(stripped)
            val dtos =
                when (element) {
                    is JsonArray -> json.decodeFromJsonElement<List<LtmFactMutationDto>>(element)
                    is JsonObject -> json.decodeFromJsonElement<LtmFactMutationEnvelopeDto>(element).mutations
                    else -> throw IllegalArgumentException("Expected JSON array or object for HeatPromotion response")
                }
            val parsed = dtos.mapNotNull { dto -> toMutationOrNull(scopeKey, dto, aliasMap) }
            if (dtos.isNotEmpty() && parsed.isEmpty()) {
                throw IllegalArgumentException("All ${dtos.size} HeatPromotion mutations failed validation")
            }
            parsed
        }

    suspend fun executeFailOpen(ctx: HeatPromotionContext) {
        val hotMemories =
            runCatching { ctx.memoryStore.findHotMemories(nowMs = ctx.clock.millis(), limit = HOT_SCAN_LIMIT) }
                .onFailure { ex ->
                    if (ex is CancellationException) throw ex
                    logger.warn("Failed to scan hot memories for Heat Promotion (failing open): {}", ex.message)
                }.getOrElse { return }

        if (hotMemories.isEmpty()) return

        val grouped =
            hotMemories
                .groupBy { PromotionScopeKey(it.guildId, it.scope, it.targetUserId) }
                .entries
                .take(MAX_GROUPS_PER_TICK)

        for ((scopeKey, rawGroup) in grouped) {
            val groupMemories = rawGroup.take(MAX_MEMORIES_PER_GROUP)
            promoteGroupFailOpen(ctx, scopeKey, groupMemories)
        }
    }

    private suspend fun promoteGroupFailOpen(
        ctx: HeatPromotionContext,
        scopeKey: PromotionScopeKey,
        hotMemories: List<ChatterMemoryRecord>,
    ) {
        val session =
            ctx.traceRecorder.startSession(
                pipeline = AiTracePipeline.CHATTER_MEMORY_DISTILL,
                trigger = AiTraceTrigger.AMBIENT,
                discord =
                    AiTraceDiscordContext(
                        guildId = scopeKey.guildId,
                        channelId = "heat-promotion",
                        messageId = "promote-${hotMemories.first().id}",
                        authorId = scopeKey.targetUserId,
                    ),
            )
        session.use {
            try {
                withAiTraceSession(session) {
                    val existingFacts =
                        when (scopeKey.scope) {
                            MemoryScope.USER -> {
                                val uid = scopeKey.targetUserId ?: return@withAiTraceSession
                                ctx.memoryStore.listUserLtmFacts(guildId = scopeKey.guildId, userId = uid)
                            }

                            MemoryScope.GUILD -> {
                                ctx.memoryStore.listGuildLtmFacts(guildId = scopeKey.guildId)
                            }
                        }
                    val (prompt, aliasMap) = buildPrompt(scopeKey, existingFacts, hotMemories)
                    val request =
                        GeminiInteractionRequest(
                            model = ctx.model,
                            systemInstruction = SYSTEM_INSTRUCTION,
                            input = listOf(GeminiInteractionInput.text(prompt)),
                            generationConfig = GeminiInteractionGenerationConfig(maxOutputTokens = ctx.maxOutputTokens),
                            background = false,
                        )
                    val result =
                        ctx.interactionClient.interact(
                            baseUrl = ctx.baseUrl,
                            apiKey = ctx.apiKey,
                            request = request,
                            traceContext =
                                InteractionTraceContext(
                                    stage = AiAttemptStage.MEMORY_HEAT_PROMOTE.name,
                                    transcriptLength = prompt.length,
                                    stripOutputEmojis = false,
                                ).withDiscordTrace(
                                    pipeline = AiTracePipeline.CHATTER_MEMORY_DISTILL,
                                    trigger = AiTraceTrigger.AMBIENT,
                                ),
                        )
                    val responseText =
                        when (result) {
                            is InteractionExecutionResult.Success -> {
                                result.text
                            }

                            is InteractionExecutionResult.FunctionCall -> {
                                logger.warn("Unexpected function call during HeatPromotion for guild {} (failing open)", scopeKey.guildId)
                                session.fail(AiTraceFailureCategory.PARSE_ERROR, "Unexpected function call during heat promotion")
                                return@withAiTraceSession
                            }

                            is InteractionExecutionResult.Error -> {
                                session.fail(result.failureCategory, result.message)
                                return@withAiTraceSession
                            }
                        }

                    val mutations =
                        parseMutations(scopeKey, responseText, aliasMap).getOrElse { ex ->
                            logger.warn("Failed to parse HeatPromotion JSON for guild {} (failing open): {}", scopeKey.guildId, ex.message)
                            session.fail(AiTraceFailureCategory.PARSE_ERROR, "HeatPromotion JSON parse error: ${ex.message}")
                            return@withAiTraceSession
                        }

                    val promotedIds = hotMemories.map { it.id }
                    ctx.memoryStore.applyHeatPromotion(
                        mutations = mutations,
                        promotedMemoryIds = promotedIds,
                        guildId = scopeKey.guildId,
                    )
                    session.complete(finalOutput = "promoted=${promotedIds.size}, mutations=${mutations.size}")
                }
            } catch (ex: CancellationException) {
                session.fail(AiTraceFailureCategory.UNEXPECTED_ERROR, "Heat promotion cancelled")
                throw ex
            } catch (ex: Exception) {
                logger.warn("HeatPromotion failed open for guild {}: {}", scopeKey.guildId, ex.message)
                session.fail(AiTraceFailureCategory.UNEXPECTED_ERROR, ex.message ?: ex::class.simpleName)
            }
        }
    }

    private fun toMutationOrNull(
        scopeKey: PromotionScopeKey,
        dto: LtmFactMutationDto,
        aliasMap: Map<String, LtmFactRecord>,
    ): LtmFactMutation? {
        val action =
            dto.action
                ?.trim()
                ?.uppercase()
                ?.takeIf { it.isNotEmpty() } ?: return null
        return when (action) {
            "ADD" -> {
                val content = dto.content?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                LtmFactMutation.Add(
                    guildId = scopeKey.guildId,
                    scope = scopeKey.scope,
                    targetUserId = scopeKey.targetUserId,
                    content = content,
                )
            }

            "UPDATE" -> {
                val existing = resolveAlias(dto.id, aliasMap) ?: return null
                val content = dto.content?.trim()?.takeIf { it.isNotEmpty() } ?: return null
                LtmFactMutation.Update(id = existing.id, guildId = scopeKey.guildId, content = content)
            }

            "REAFFIRM" -> {
                val existing = resolveAlias(dto.id, aliasMap) ?: return null
                LtmFactMutation.Reaffirm(id = existing.id, guildId = scopeKey.guildId)
            }

            "DELETE" -> {
                val existing = resolveAlias(dto.id, aliasMap) ?: return null
                LtmFactMutation.Delete(id = existing.id, guildId = scopeKey.guildId)
            }

            else -> {
                null
            }
        }
    }

    private fun resolveAlias(
        rawId: String?,
        aliasMap: Map<String, LtmFactRecord>,
    ): LtmFactRecord? {
        val normalized =
            rawId
                ?.trim()
                ?.removePrefix("[")
                ?.removeSuffix("]")
                ?.trim() ?: return null
        return aliasMap[normalized]
    }
}
