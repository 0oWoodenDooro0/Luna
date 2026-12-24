package luna.mcp.server

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.putJsonObject
import luna.gmail.GmailAccountStatus
import luna.gmail.GmailAttachmentExtraction
import luna.gmail.GmailAuthorizationLink
import luna.gmail.GmailLabelSummary
import luna.gmail.GmailMessageDetail
import luna.gmail.GmailMessageParser
import luna.gmail.GmailMessageSearchResults
import luna.gmail.GmailMutationResult
import luna.gmail.GmailThreadDetail
import luna.gmail.MAX_BATCH_MESSAGE_IDS
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/**
 * JSON Schema definitions and result envelopes for the 18 GmailPlugin MCP tools.
 *
 * Every tool result is a JSON object so callers can branch on `status`. Attacker-controlled
 * email content (headers, bodies, snippets, filenames, MIME types, label names) is only ever
 * carried inside [GmailMessageParser.wrapUntrustedContent]-fenced regions or the parser's
 * Untrusted Email Content renderings — never as a raw structural field.
 */
internal object GmailToolSchemas {
    private const val USER_LABEL_TYPE = "user"
    private const val SYSTEM_LABEL_TYPE = "system"

    // ---- schemas ----

    fun emptySchema(): JsonObject =
        buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {}
        }

    fun searchSchema(): JsonObject =
        buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                put(
                    "query",
                    stringProperty(
                        "Gmail search query, e.g. 'from:alice@example.com newer_than:7d has:attachment'. " +
                            "Omit to list the most recent messages.",
                    ),
                )
                put(
                    "max_results",
                    buildJsonObject {
                        put("type", "integer")
                        put("minimum", 1)
                        put("maximum", 50)
                        put("description", "Maximum number of messages to return (1..50, default 10).")
                    },
                )
                put("page_token", stringProperty("Continuation token from a previous gmail_search_messages response."))
                put(
                    "label_ids",
                    stringArrayProperty("Restrict the search to these label IDs, e.g. ['INBOX', 'UNREAD']."),
                )
            }
        }

    fun messageIdSchema(): JsonObject =
        singleRequiredStringSchema(
            "message_id",
            "Gmail message ID returned by gmail_search_messages or gmail_get_thread.",
        )

    fun threadIdSchema(): JsonObject = singleRequiredStringSchema("thread_id", "Gmail thread ID returned by gmail_search_messages.")

    fun attachmentSchema(): JsonObject =
        buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                put("message_id", stringProperty("Gmail message ID that owns the attachment."))
                put("attachment_id", stringProperty("Attachment ID reported by gmail_get_message."))
            }
            putJsonArray("required") {
                add(JsonPrimitive("message_id"))
                add(JsonPrimitive("attachment_id"))
            }
        }

    fun messageIdsSchema(action: String): JsonObject =
        buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                put(
                    "message_ids",
                    buildJsonObject {
                        put("type", "array")
                        put("minItems", 1)
                        put("maxItems", MAX_BATCH_MESSAGE_IDS)
                        putJsonObject("items") { put("type", "string") }
                        put("description", "Message IDs to $action (1..$MAX_BATCH_MESSAGE_IDS distinct IDs).")
                    },
                )
            }
            putJsonArray("required") { add(JsonPrimitive("message_ids")) }
        }

    fun modifyLabelsSchema(): JsonObject =
        buildJsonObject {
            put("type", "object")
            putJsonObject("properties") {
                put(
                    "message_ids",
                    buildJsonObject {
                        put("type", "array")
                        put("minItems", 1)
                        put("maxItems", MAX_BATCH_MESSAGE_IDS)
                        putJsonObject("items") { put("type", "string") }
                        put("description", "Message IDs to relabel (1..$MAX_BATCH_MESSAGE_IDS distinct IDs).")
                    },
                )
                put("add_label_ids", stringArrayProperty("Label IDs to add, e.g. ['Label_7']."))
                put("remove_label_ids", stringArrayProperty("Label IDs to remove, e.g. ['UNREAD']."))
            }
            putJsonArray("required") { add(JsonPrimitive("message_ids")) }
        }

    fun createLabelSchema(): JsonObject = singleRequiredStringSchema("name", "Display name of the new user label, e.g. 'Receipts'.")

    // ---- result envelopes ----

    fun authorizationLinkToJson(
        link: GmailAuthorizationLink,
        timezone: ZoneId,
    ): JsonObject =
        buildJsonObject {
            put("status", "ok")
            put("authorization_url", link.url)
            put("expires_at", formatTimestamp(link.expiresAtMs, timezone))
            put("expires_at_epoch_ms", link.expiresAtMs)
            put(
                "instructions",
                "Send authorization_url to the user and ask them to open it. The link is single-use and " +
                    "expires in 10 minutes; request a new one with gmail_get_auth_url if it lapses.",
            )
        }

    fun authorizationRequiredToJson(
        link: GmailAuthorizationLink,
        timezone: ZoneId,
    ): JsonObject =
        buildJsonObject {
            put("status", "authorization_required")
            put(
                "message",
                "No Gmail mailbox is connected for this user yet, so the requested operation could not run. " +
                    "Present authorization_url to the user, then retry once they have connected.",
            )
            put("authorization_url", link.url)
            put("expires_at", formatTimestamp(link.expiresAtMs, timezone))
            put("expires_at_epoch_ms", link.expiresAtMs)
        }

    fun accountStatusToJson(
        status: GmailAccountStatus,
        timezone: ZoneId,
    ): JsonObject =
        buildJsonObject {
            put("status", "ok")
            put("bound", status.bound)
            put("owner_id", status.ownerId)
            if (status.bound) {
                put("email", status.email)
                put("scope", status.scope)
                put("access_token_expires_at", status.accessTokenExpiresAtMs?.let { formatTimestamp(it, timezone) })
                put("bound_at", status.boundAtMs?.let { formatTimestamp(it, timezone) })
            } else {
                put("email", null)
                put(
                    "message",
                    "No Gmail mailbox is connected. Call gmail_get_auth_url and send the user the link.",
                )
            }
        }

    fun disconnectedToJson(wasBound: Boolean): JsonObject =
        buildJsonObject {
            put("status", "ok")
            put("disconnected", wasBound)
            put(
                "message",
                if (wasBound) {
                    "Gmail mailbox disconnected; the stored refresh token was revoked and the local binding deleted."
                } else {
                    "No Gmail mailbox was connected, so there was nothing to disconnect."
                },
            )
        }

    fun searchResultsToJson(
        results: GmailMessageSearchResults,
        rendered: String,
    ): JsonObject =
        buildJsonObject {
            put("status", "ok")
            put("count", results.messages.size)
            put("next_page_token", results.nextPageToken)
            put("results", rendered)
            putJsonArray("messages") {
                results.messages.forEach { summary ->
                    add(
                        buildJsonObject {
                            put("id", summary.id)
                            put("thread_id", summary.threadId)
                            putJsonArray("label_ids") { summary.labelIds.forEach { add(JsonPrimitive(it)) } }
                            put("from", summary.from?.let { GmailMessageParser.wrapUntrustedContent(it) })
                            put("to", summary.to?.let { GmailMessageParser.wrapUntrustedContent(it) })
                            put("subject", summary.subject?.let { GmailMessageParser.wrapUntrustedContent(it) })
                            put("date", summary.date?.let { GmailMessageParser.wrapUntrustedContent(it) })
                            put("snippet", summary.snippet?.let { GmailMessageParser.wrapUntrustedContent(it) })
                        },
                    )
                }
            }
        }

    fun messageDetailToJson(detail: GmailMessageDetail): JsonObject =
        buildJsonObject {
            put("status", "ok")
            put("id", detail.id)
            put("thread_id", detail.threadId)
            putJsonArray("label_ids") { detail.labelIds.forEach { add(JsonPrimitive(it)) } }
            put("body_truncated", detail.bodyTruncated)
            put("content", detail.formattedText)
            putJsonArray("attachments") {
                detail.attachments.forEach { metadata ->
                    add(
                        buildJsonObject {
                            put("attachment_id", metadata.attachmentId)
                            put("filename", GmailMessageParser.wrapUntrustedContent(metadata.filename))
                            put("mime_type", GmailMessageParser.wrapUntrustedContent(metadata.mimeType))
                            put("size_bytes", metadata.sizeBytes)
                        },
                    )
                }
            }
        }

    fun threadDetailToJson(detail: GmailThreadDetail): JsonObject =
        buildJsonObject {
            put("status", "ok")
            put("id", detail.id)
            put("message_count", detail.messages.size)
            put("truncated", detail.truncated)
            put("content", detail.combinedText)
        }

    fun attachmentToJson(
        extraction: GmailAttachmentExtraction,
        rendered: String,
    ): JsonObject =
        buildJsonObject {
            put("status", "ok")
            put("attachment_id", extraction.attachmentId)
            put("size_bytes", extraction.sizeBytes)
            put("supported", extraction.supported)
            put("truncated", extraction.truncated)
            put("content", rendered)
        }

    fun labelsToJson(labels: List<GmailLabelSummary>): JsonObject =
        buildJsonObject {
            put("status", "ok")
            put("count", labels.size)
            put("user_count", labels.count { it.type.equals(USER_LABEL_TYPE, ignoreCase = true) })
            put("system_count", labels.count { it.type.equals(SYSTEM_LABEL_TYPE, ignoreCase = true) })
            putJsonArray("labels") { labels.forEach { add(labelToJson(it)) } }
        }

    fun labelToJson(label: GmailLabelSummary): JsonObject =
        buildJsonObject {
            put("id", label.id)
            put("name", GmailMessageParser.wrapUntrustedContent(label.name))
            put("type", label.type)
            put("message_count", label.messageCount)
            put("unread_count", label.unreadCount)
        }

    fun mutationToJson(
        operation: String,
        result: GmailMutationResult,
    ): JsonObject =
        buildJsonObject {
            put("status", "ok")
            put("operation", operation)
            put("message_count", result.messageIds.size)
            putJsonArray("message_ids") { result.messageIds.forEach { add(JsonPrimitive(it)) } }
            putJsonArray("added_label_ids") { result.addedLabelIds.forEach { add(JsonPrimitive(it)) } }
            putJsonArray("removed_label_ids") { result.removedLabelIds.forEach { add(JsonPrimitive(it)) } }
            put("message", "Applied $operation to ${result.messageIds.size} message(s).")
        }

    fun formatTimestamp(
        epochMs: Long,
        timezone: ZoneId,
    ): String = DateTimeFormatter.ISO_OFFSET_DATE_TIME.format(Instant.ofEpochMilli(epochMs).atZone(timezone))

    private fun stringProperty(description: String): JsonObject =
        buildJsonObject {
            put("type", "string")
            put("description", description)
        }

    private fun stringArrayProperty(description: String): JsonObject =
        buildJsonObject {
            put("type", "array")
            putJsonObject("items") { put("type", "string") }
            put("description", description)
        }

    private fun singleRequiredStringSchema(
        name: String,
        description: String,
    ): JsonObject =
        buildJsonObject {
            put("type", "object")
            putJsonObject("properties") { put(name, stringProperty(description)) }
            putJsonArray("required") { add(JsonPrimitive(name)) }
        }
}
