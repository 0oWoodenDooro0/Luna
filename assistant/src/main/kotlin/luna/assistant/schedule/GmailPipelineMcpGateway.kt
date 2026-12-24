package luna.assistant.schedule

import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import luna.assistant.db.AssistantJson
import luna.assistant.mcp.HttpMcpClient
import luna.assistant.mcp.McpToolCatalog
import luna.assistant.mcp.ResolvedMcpToolTarget
import org.slf4j.LoggerFactory

internal data class GmailPipelineLabel(
    val id: String,
    val name: String,
    val type: String,
) {
    val isUserLabel: Boolean get() = type.equals(GmailPipelineMcpGateway.LABEL_TYPE_USER, ignoreCase = true)
}

internal data class GmailPipelineMessage(
    val id: String,
    val threadId: String,
    val labelIds: Set<String>,
    val from: String,
    val to: String,
    val subject: String,
    val date: String,
    val snippet: String,
)

internal data class GmailSearchPage(
    val messages: List<GmailPipelineMessage>,
    val nextPageToken: String?,
)

internal data class GmailLabelMutationOutcome(
    val messageIds: List<String>,
    val addedLabelIds: List<String>,
    val removedLabelIds: List<String>,
)

internal sealed interface GmailMcpResult<out T> {
    data class Ok<T>(
        val value: T,
    ) : GmailMcpResult<T>

    data class AuthorizationRequired(
        val authorizationUrl: String,
    ) : GmailMcpResult<Nothing>

    data class Failure(
        val reason: String,
    ) : GmailMcpResult<Nothing>
}

/**
 * Deterministic MCP gateway for Gmail scheduled pipeline blocks.
 *
 * Parses structured JSON envelopes produced by `GmailPlugin`, strips outer
 * `<<<UNTRUSTED_EMAIL_CONTENT>>>` markers for display fields, and always reads
 * message/label IDs from structural JSON fields rather than untrusted text.
 */
internal class GmailPipelineMcpGateway(
    private val httpMcpClient: HttpMcpClient,
) {
    suspend fun listLabels(catalog: McpToolCatalog): GmailMcpResult<List<GmailPipelineLabel>> {
        val json =
            when (val res = invokeTool(catalog, TOOL_LIST_LABELS, buildJsonObject {})) {
                is GmailMcpResult.Ok -> res.value
                is GmailMcpResult.AuthorizationRequired -> return res
                is GmailMcpResult.Failure -> return res
            }
        val labelsArray =
            json["labels"] as? JsonArray
                ?: return GmailMcpResult.Failure("gmail_list_labels response missing 'labels' array")
        val labels =
            labelsArray.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                val id = obj.optNonBlankString("id") ?: return@mapNotNull null
                val type = obj.optNonBlankString("type") ?: return@mapNotNull null
                val rawName = obj.optString("name").orEmpty()
                GmailPipelineLabel(
                    id = id,
                    name = stripUntrustedMarkers(rawName),
                    type = type,
                )
            }
        return GmailMcpResult.Ok(labels)
    }

    suspend fun searchMessages(
        catalog: McpToolCatalog,
        query: String,
        maxResults: Int = DEFAULT_SEARCH_PAGE_SIZE,
        pageToken: String? = null,
    ): GmailMcpResult<GmailSearchPage> {
        val boundedMax = maxResults.coerceIn(1, DEFAULT_SEARCH_PAGE_SIZE)
        val args =
            buildJsonObject {
                if (query.isNotBlank()) put("query", query)
                put("max_results", boundedMax)
                if (!pageToken.isNullOrBlank()) put("page_token", pageToken)
            }
        val json =
            when (val res = invokeTool(catalog, TOOL_SEARCH_MESSAGES, args)) {
                is GmailMcpResult.Ok -> res.value
                is GmailMcpResult.AuthorizationRequired -> return res
                is GmailMcpResult.Failure -> return res
            }
        val messagesArray =
            json["messages"] as? JsonArray
                ?: return GmailMcpResult.Failure("gmail_search_messages response missing structured 'messages' array")
        val messages =
            messagesArray.mapNotNull { elem ->
                val obj = elem as? JsonObject ?: return@mapNotNull null
                parseMessage(obj)
            }
        val nextPageToken = json.optNonBlankString("next_page_token")
        return GmailMcpResult.Ok(GmailSearchPage(messages = messages, nextPageToken = nextPageToken))
    }

    suspend fun modifyLabels(
        catalog: McpToolCatalog,
        messageIds: List<String>,
        addLabelIds: List<String>,
        removeLabelIds: List<String>,
    ): GmailMcpResult<GmailLabelMutationOutcome> {
        if (messageIds.isEmpty()) {
            return GmailMcpResult.Ok(
                GmailLabelMutationOutcome(
                    messageIds = emptyList(),
                    addedLabelIds = addLabelIds,
                    removedLabelIds = removeLabelIds,
                ),
            )
        }
        if (messageIds.size > UnattendedToolPolicy.MAX_UNATTENDED_GMAIL_BATCH_SIZE) {
            return GmailMcpResult.Failure(
                "Batch size ${messageIds.size} exceeds unattended Gmail cap ${UnattendedToolPolicy.MAX_UNATTENDED_GMAIL_BATCH_SIZE}",
            )
        }
        val args =
            buildJsonObject {
                putJsonArray("message_ids") { messageIds.forEach { add(JsonPrimitive(it)) } }
                if (addLabelIds.isNotEmpty()) {
                    putJsonArray("add_label_ids") { addLabelIds.forEach { add(JsonPrimitive(it)) } }
                }
                if (removeLabelIds.isNotEmpty()) {
                    putJsonArray("remove_label_ids") { removeLabelIds.forEach { add(JsonPrimitive(it)) } }
                }
            }
        val decision =
            UnattendedToolPolicy.evaluateCall(
                exposedToolName = TOOL_MODIFY_LABELS,
                originalToolName = TOOL_MODIFY_LABELS,
                arguments = args,
            )
        if (decision is ToolPolicyDecision.Blocked) {
            logger.warn("status=DEGRADED unattended policy blocked {}: {}", TOOL_MODIFY_LABELS, decision.reason)
            return GmailMcpResult.Failure(decision.reason)
        }

        val json =
            when (val res = invokeTool(catalog, TOOL_MODIFY_LABELS, args)) {
                is GmailMcpResult.Ok -> res.value
                is GmailMcpResult.AuthorizationRequired -> return res
                is GmailMcpResult.Failure -> return res
            }
        val updatedIds = json.optStringList("message_ids").ifEmpty { messageIds }
        val added = json.optStringList("added_label_ids").ifEmpty { addLabelIds }
        val removed = json.optStringList("removed_label_ids").ifEmpty { removeLabelIds }
        return GmailMcpResult.Ok(
            GmailLabelMutationOutcome(
                messageIds = updatedIds,
                addedLabelIds = added,
                removedLabelIds = removed,
            ),
        )
    }

    private suspend fun invokeTool(
        catalog: McpToolCatalog,
        toolName: String,
        arguments: JsonObject,
    ): GmailMcpResult<JsonObject> {
        val target: ResolvedMcpToolTarget =
            catalog.findByOriginalName(toolName)
                ?: run {
                    logger.warn("status=DEGRADED Gmail pipeline tool '{}' not found in principal catalog", toolName)
                    return GmailMcpResult.Failure("找不到必要的 Gmail 工具 '$toolName'，請確認 Gmail 服務已正確設定。")
                }
        val callResult =
            try {
                httpMcpClient.callTool(
                    binding = target.binding,
                    toolName = target.originalToolName,
                    arguments = arguments,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logger.warn("status=DEGRADED Gmail pipeline MCP call '{}' failed: {}", toolName, e.message)
                return GmailMcpResult.Failure("呼叫 Gmail 工具 '$toolName' 失敗：${e.message ?: "unknown error"}")
            }

        val element =
            runCatching { AssistantJson.codec.parseToJsonElement(callResult.text) }
                .getOrElse { err ->
                    logger.warn(
                        "status=DEGRADED Gmail pipeline MCP '{}' returned malformed JSON: {}",
                        toolName,
                        err.message ?: err::class.simpleName,
                    )
                    return GmailMcpResult.Failure("Gmail 工具 '$toolName' 回傳格式無效。")
                }
        val parsed = element as? JsonObject
        if (parsed == null) {
            logger.warn("status=DEGRADED Gmail pipeline MCP '{}' returned non-object JSON payload", toolName)
            return GmailMcpResult.Failure("Gmail 工具 '$toolName' 回傳格式無效。")
        }

        val status = parsed.optString("status")
        if (status == STATUS_AUTHORIZATION_REQUIRED) {
            val authUrl = parsed.optNonBlankString("authorization_url").orEmpty()
            return if (authUrl.isNotBlank()) {
                GmailMcpResult.AuthorizationRequired(authUrl)
            } else {
                logger.warn("status=DEGRADED Gmail authorization_required response missing authorization_url")
                GmailMcpResult.Failure("Gmail 尚未完成授權，但無法取得授權連結。")
            }
        }
        if (callResult.isError || (status != null && status != STATUS_OK)) {
            val message = parsed.optNonBlankString("message") ?: parsed.optNonBlankString("error") ?: "status=$status"
            logger.warn("status=DEGRADED Gmail pipeline MCP '{}' returned error: {}", toolName, message)
            return GmailMcpResult.Failure("Gmail 工具 '$toolName' 執行失敗：$message")
        }
        return GmailMcpResult.Ok(parsed)
    }

    private fun parseMessage(obj: JsonObject): GmailPipelineMessage? {
        val id = obj.optNonBlankString("id") ?: return null
        val threadId = obj.optNonBlankString("thread_id") ?: id
        val labelIds = obj.optStringList("label_ids").toSet()
        return GmailPipelineMessage(
            id = id,
            threadId = threadId,
            labelIds = labelIds,
            from = stripUntrustedMarkers(obj.optString("from").orEmpty()),
            to = stripUntrustedMarkers(obj.optString("to").orEmpty()),
            subject = stripUntrustedMarkers(obj.optString("subject").orEmpty()),
            date = stripUntrustedMarkers(obj.optString("date").orEmpty()),
            snippet = stripUntrustedMarkers(obj.optString("snippet").orEmpty()),
        )
    }

    private fun JsonObject.optString(key: String): String? {
        val elem = this[key] ?: return null
        if (elem is JsonNull) return null
        val primitive = elem as? JsonPrimitive ?: return null
        return primitive.content
    }

    private fun JsonObject.optNonBlankString(key: String): String? = optString(key)?.trim()?.takeIf { it.isNotEmpty() }

    private fun JsonObject.optStringList(key: String): List<String> {
        val arr = this[key] as? JsonArray ?: return emptyList()
        return arr.mapNotNull { elem ->
            val primitive = elem as? JsonPrimitive ?: return@mapNotNull null
            if (elem is JsonNull || !primitive.isString) return@mapNotNull null
            primitive.content.trim().takeIf { it.isNotEmpty() }
        }
    }

    companion object {
        const val TOOL_LIST_LABELS = "gmail_list_labels"
        const val TOOL_SEARCH_MESSAGES = "gmail_search_messages"
        const val TOOL_MODIFY_LABELS = "gmail_modify_labels"
        const val DEFAULT_SEARCH_PAGE_SIZE = 50
        const val UNTRUSTED_EMAIL_CONTENT_OPEN = "<<<UNTRUSTED_EMAIL_CONTENT>>>"
        const val UNTRUSTED_EMAIL_CONTENT_CLOSE = "<<<END_UNTRUSTED_EMAIL_CONTENT>>>"

        /**
         * Mirrors the `luna.gmail.GmailLabelType` wire values across the decoupled MCP JSON
         * boundary; :assistant never depends on :libs:gmail directly.
         */
        const val LABEL_TYPE_USER = "user"
        const val LABEL_TYPE_SYSTEM = "system"
        private const val STATUS_OK = "ok"
        private const val STATUS_AUTHORIZATION_REQUIRED = "authorization_required"

        private val logger = LoggerFactory.getLogger(GmailPipelineMcpGateway::class.java)

        /**
         * Strips a single outer pair of `<<<UNTRUSTED_EMAIL_CONTENT>>>` /
         * `<<<END_UNTRUSTED_EMAIL_CONTENT>>>` delimiters while leaving neutralized inner markers intact.
         */
        internal fun stripUntrustedMarkers(raw: String): String {
            var result = raw.trim()
            if (result.startsWith(UNTRUSTED_EMAIL_CONTENT_OPEN)) {
                result = result.removePrefix(UNTRUSTED_EMAIL_CONTENT_OPEN)
            }
            if (result.endsWith(UNTRUSTED_EMAIL_CONTENT_CLOSE)) {
                result = result.removeSuffix(UNTRUSTED_EMAIL_CONTENT_CLOSE)
            }
            return result.trim()
        }
    }
}
