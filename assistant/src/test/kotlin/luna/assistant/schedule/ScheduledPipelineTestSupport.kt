package luna.assistant.schedule

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.ContentType
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.content.TextContent
import io.ktor.http.headersOf
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import luna.assistant.db.AssistantJson
import luna.assistant.domain.AssistantPrincipal
import luna.assistant.mcp.HttpMcpClient
import luna.assistant.mcp.McpAuthType
import luna.assistant.mcp.McpBindingRecord
import luna.assistant.mcp.McpBindingSummary
import luna.assistant.mcp.McpCredentials
import luna.assistant.mcp.McpDiscoveredTool
import luna.assistant.mcp.McpToolCatalog
import luna.assistant.mcp.McpToolNamespace
import luna.assistant.mcp.McpUrlValidator
import java.time.Clock
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

internal object ScheduledPipelineTestSupport {
    val taipeiZone: ZoneId = ZoneId.of("Asia/Taipei")
    val fixedClock: Clock = Clock.fixed(Instant.parse("2026-12-24T01:00:00Z"), taipeiZone)
    val principal = AssistantPrincipal(id = "u-alice", createdAt = 1L, updatedAt = 1L)

    private val binding =
        McpBindingRecord(
            summary =
                McpBindingSummary(
                    id = "b1",
                    assistantUserId = principal.id,
                    alias = "luna",
                    endpointUrl = "https://mcp.internal/mcp",
                    authType = McpAuthType.BEARER,
                    enabled = true,
                    createdAt = 1L,
                    updatedAt = 1L,
                ),
            credentials = McpCredentials(authType = McpAuthType.BEARER, bearerToken = "tok"),
        )

    fun gmailCatalog(): McpToolCatalog {
        val emptySchema = buildJsonObject { put("type", "object") }
        return McpToolNamespace.buildCatalog(
            bindings = listOf(binding),
            toolsByAlias =
                mapOf(
                    "luna" to
                        listOf(
                            McpDiscoveredTool("gmail_list_labels", "list labels", emptySchema),
                            McpDiscoveredTool("gmail_search_messages", "search messages", emptySchema),
                            McpDiscoveredTool("gmail_modify_labels", "modify labels", emptySchema),
                        ),
                ),
            allowedToolPrefixes = listOf("gmail_"),
        )
    }

    fun rpcResponse(payload: JsonObject): String =
        buildJsonObject {
            put("jsonrpc", "2.0")
            put("id", 1)
            put(
                "result",
                buildJsonObject {
                    put(
                        "content",
                        buildJsonArray {
                            add(
                                buildJsonObject {
                                    put("type", "text")
                                    put("text", payload.toString())
                                },
                            )
                        },
                    )
                },
            )
        }.toString()

    fun labelJson(
        id: String,
        name: String,
        type: String = "user",
    ): JsonObject =
        buildJsonObject {
            put("id", id)
            put("name", "<<<UNTRUSTED_EMAIL_CONTENT>>>\n$name\n<<<END_UNTRUSTED_EMAIL_CONTENT>>>")
            put("type", type)
        }

    fun messageJson(
        id: String,
        subject: String,
        labelIds: List<String> = listOf("INBOX", "UNREAD"),
        from: String = "sender@example.com",
        snippet: String = "body snippet",
    ): JsonObject =
        buildJsonObject {
            put("id", id)
            put("thread_id", "thr-$id")
            put("label_ids", JsonArray(labelIds.map { JsonPrimitive(it) }))
            put("from", "<<<UNTRUSTED_EMAIL_CONTENT>>>\n$from\n<<<END_UNTRUSTED_EMAIL_CONTENT>>>")
            put("to", "<<<UNTRUSTED_EMAIL_CONTENT>>>\nalice@example.com\n<<<END_UNTRUSTED_EMAIL_CONTENT>>>")
            put("subject", "<<<UNTRUSTED_EMAIL_CONTENT>>>\n$subject\n<<<END_UNTRUSTED_EMAIL_CONTENT>>>")
            put("date", "<<<UNTRUSTED_EMAIL_CONTENT>>>\n2026-12-20\n<<<END_UNTRUSTED_EMAIL_CONTENT>>>")
            put("snippet", "<<<UNTRUSTED_EMAIL_CONTENT>>>\n$snippet\n<<<END_UNTRUSTED_EMAIL_CONTENT>>>")
        }

    fun buildPrompt(
        pipeline: ScheduledPipeline?,
        notifyMode: NotifyMode = NotifyMode.ALWAYS,
        executionMode: ScheduleExecutionMode = ScheduleExecutionMode.PIPELINE,
        title: String = "每日郵件分類",
    ): ScheduledPrompt =
        ScheduledPrompt(
            id = "sched-pipe-1",
            owner = ScheduleOwner(principal.id, "line", "U-alice"),
            content =
                ScheduleContent(
                    title = title,
                    prompt = "分類信件",
                    notifyMode = notifyMode,
                    executionMode = executionMode,
                    pipeline = pipeline,
                ),
            rule = ScheduleRule(ScheduleSpec.Daily(LocalTime.of(9, 0)), taipeiZone),
            state = ScheduleState(ScheduledPromptStatus.ACTIVE, nextRunAtMs = 1_000L),
            timestamps = ScheduleTimestamps(1_000L, 1_000L),
        )

    fun createHttpMcpClient(
        labels: List<JsonObject>,
        pages: List<Pair<List<JsonObject>, String?>>,
        onSearch: (JsonObject) -> Unit = {},
        onModify: (JsonObject) -> ModifyBehavior = { ModifyBehavior.Ok },
    ): HttpMcpClient {
        val searchIdx = AtomicInteger(0)
        val engine =
            MockEngine { request ->
                val rpc = AssistantJson.codec.parseToJsonElement((request.body as TextContent).text).jsonObject
                val params = rpc["params"]?.jsonObject ?: buildJsonObject {}
                val toolName = params["name"]?.jsonPrimitive?.content.orEmpty()
                val args = params["arguments"]?.jsonObject ?: buildJsonObject {}
                val responsePayload =
                    when (toolName) {
                        "gmail_list_labels" -> {
                            buildJsonObject {
                                put("status", "ok")
                                put("count", labels.size)
                                put("labels", JsonArray(labels))
                            }
                        }

                        "gmail_search_messages" -> {
                            onSearch(args)
                            val idx = searchIdx.getAndIncrement()
                            val (msgs, token) = pages.getOrElse(idx) { emptyList<JsonObject>() to null }
                            buildJsonObject {
                                put("status", "ok")
                                put("count", msgs.size)
                                if (token != null) put("next_page_token", token)
                                put("messages", JsonArray(msgs))
                            }
                        }

                        "gmail_modify_labels" -> {
                            when (val behavior = onModify(args)) {
                                is ModifyBehavior.Ok -> {
                                    buildJsonObject {
                                        put("status", "ok")
                                        put("message_ids", args["message_ids"] ?: JsonArray(emptyList()))
                                        put("added_label_ids", args["add_label_ids"] ?: JsonArray(emptyList()))
                                        put("removed_label_ids", args["remove_label_ids"] ?: JsonArray(emptyList()))
                                    }
                                }

                                is ModifyBehavior.Error -> {
                                    buildJsonObject {
                                        put("status", "error")
                                        put("message", behavior.message)
                                    }
                                }
                            }
                        }

                        else -> {
                            buildJsonObject {
                                put("status", "error")
                                put("message", "unexpected tool $toolName")
                            }
                        }
                    }
                respond(
                    content = rpcResponse(responsePayload),
                    status = HttpStatusCode.OK,
                    headers = headersOf(HttpHeaders.ContentType, ContentType.Application.Json.toString()),
                )
            }
        return HttpMcpClient(HttpClient(engine), McpUrlValidator(listOf("mcp.internal")))
    }

    sealed interface ModifyBehavior {
        data object Ok : ModifyBehavior

        data class Error(
            val message: String,
        ) : ModifyBehavior
    }

    class FakeDecisionPort(
        private val noulHandler: suspend (String, String) -> PipelineNoulDecision = { _, _ -> PipelineNoulDecision.Success(0.9) },
        private val choiceHandler: suspend (String, String, Map<String, String>) -> PipelineChoiceDecision = { _, _, _ ->
            PipelineChoiceDecision.Success("other", 0.9)
        },
    ) : PipelineDecisionPort {
        val choiceInputsSeen = CopyOnWriteArrayList<String>()
        val noulInputsSeen = CopyOnWriteArrayList<String>()

        override suspend fun evaluateNoul(
            inputText: String,
            instruction: String,
        ): PipelineNoulDecision {
            noulInputsSeen.add(inputText)
            return noulHandler(inputText, instruction)
        }

        override suspend fun evaluateChoice(
            inputText: String,
            instruction: String,
            criteria: Map<String, String>,
        ): PipelineChoiceDecision {
            choiceInputsSeen.add(inputText)
            return choiceHandler(inputText, instruction, criteria)
        }
    }
}
