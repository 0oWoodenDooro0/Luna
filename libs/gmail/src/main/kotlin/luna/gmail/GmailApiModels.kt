package luna.gmail

import kotlinx.serialization.Serializable

/** Maximum number of message IDs accepted by a single batch organization call (O1–O5). */
const val MAX_BATCH_MESSAGE_IDS = 20

/** Default Gmail REST API v1 base URL scoped to the authenticated user. */
const val DEFAULT_GMAIL_API_BASE_URL = "https://gmail.googleapis.com/gmail/v1/users/me"

/** Gmail system label identifiers used by the reversible organization operations. */
object GmailLabels {
    const val UNREAD = "UNREAD"
    const val INBOX = "INBOX"
    const val STARRED = "STARRED"
}

/** Gmail label `type` wire values returned by the Gmail REST API v1 (`"user"` / `"system"`). */
enum class GmailLabelType(
    val wireValue: String,
) {
    USER("user"),
    SYSTEM("system"),
    ;

    fun matches(rawType: String?): Boolean = rawType.equals(wireValue, ignoreCase = true)

    companion object {
        fun fromWire(rawType: String?): GmailLabelType? =
            when {
                USER.matches(rawType) -> USER
                SYSTEM.matches(rawType) -> SYSTEM
                else -> null
            }
    }
}

/** One metadata-hydrated message entry returned by the search tool. */
data class GmailMessageSummary(
    val id: String,
    val threadId: String?,
    val labelIds: List<String>,
    val snippet: String?,
    val from: String?,
    val to: String?,
    val subject: String?,
    val date: String?,
)

/** Page of search results plus the optional continuation token for the next page. */
data class GmailMessageSearchResults(
    val messages: List<GmailMessageSummary>,
    val nextPageToken: String?,
)

/** Fully parsed message: plain-text body, attachment metadata, and the Untrusted Email Content rendering. */
data class GmailMessageDetail(
    val id: String,
    val threadId: String?,
    val labelIds: List<String>,
    val snippet: String?,
    val internalDateMs: Long?,
    val from: String?,
    val to: String?,
    val cc: String?,
    val subject: String?,
    val date: String?,
    val bodyText: String,
    val bodyTruncated: Boolean,
    val attachments: List<GmailAttachmentMetadata>,
    val formattedText: String,
)

/** Parsed conversation thread with the combined Untrusted Email Content rendering capped at 24,000 chars. */
data class GmailThreadDetail(
    val id: String,
    val messages: List<GmailMessageDetail>,
    val combinedText: String,
    val truncated: Boolean,
)

/** Attachment identity collected from a message payload without downloading its bytes. */
data class GmailAttachmentMetadata(
    val attachmentId: String,
    val filename: String,
    val mimeType: String,
    val sizeBytes: Long,
)

/** Result of extracting readable text from a downloaded attachment. */
data class GmailAttachmentExtraction(
    val attachmentId: String,
    val filename: String,
    val mimeType: String,
    val sizeBytes: Long,
    val supported: Boolean,
    val truncated: Boolean = false,
    val text: String? = null,
    val notice: String? = null,
)

/** Label entry for the label listing tool, with message/unread counts when available. */
data class GmailLabelSummary(
    val id: String,
    val name: String,
    val type: String?,
    val messageCount: Long?,
    val unreadCount: Long?,
)

/** Outcome of one reversible organization mutation over a validated batch of message IDs. */
data class GmailMutationResult(
    val messageIds: List<String>,
    val addedLabelIds: List<String> = emptyList(),
    val removedLabelIds: List<String> = emptyList(),
)

/** Internal page of hydrated messages plus the next-page token, bridging list and hydration. */
internal data class GmailMessageListPage(
    val messages: List<GmailMessageDto>,
    val nextPageToken: String?,
)

/** Looks up a header value case-insensitively; Gmail header names are case-insensitive per RFC 5322. */
internal fun findHeaderValue(
    headers: List<GmailHeaderDto>,
    name: String,
): String? = headers.firstOrNull { it.name.equals(name, ignoreCase = true) }?.value

// ---- Gmail REST API v1 JSON DTOs (internal wire format; never exposed across the module boundary) ----

@Serializable
internal data class GmailMessageListResponseDto(
    val messages: List<GmailMessageRefDto> = emptyList(),
    val nextPageToken: String? = null,
    val resultSizeEstimate: Long? = null,
)

@Serializable
internal data class GmailMessageRefDto(
    val id: String,
    val threadId: String? = null,
)

@Serializable
internal data class GmailMessageDto(
    val id: String,
    val threadId: String? = null,
    val labelIds: List<String> = emptyList(),
    val snippet: String? = null,
    val historyId: String? = null,
    val internalDate: String? = null,
    val payload: GmailMessagePartDto? = null,
)

@Serializable
internal data class GmailMessagePartDto(
    val partId: String? = null,
    val mimeType: String? = null,
    val filename: String? = null,
    val headers: List<GmailHeaderDto> = emptyList(),
    val body: GmailPartBodyDto? = null,
    val parts: List<GmailMessagePartDto> = emptyList(),
)

@Serializable
internal data class GmailHeaderDto(
    val name: String? = null,
    val value: String? = null,
)

@Serializable
internal data class GmailPartBodyDto(
    val attachmentId: String? = null,
    val size: Long? = null,
    val data: String? = null,
)

@Serializable
internal data class GmailThreadDto(
    val id: String,
    val messages: List<GmailMessageDto> = emptyList(),
)

@Serializable
internal data class GmailLabelListResponseDto(
    val labels: List<GmailLabelDto> = emptyList(),
)

@Serializable
internal data class GmailLabelDto(
    val id: String,
    val name: String,
    val type: String? = null,
    val messagesTotal: Long? = null,
    val messagesUnread: Long? = null,
)

@Serializable
internal data class GmailAttachmentResourceDto(
    val size: Long? = null,
    val data: String? = null,
)

@Serializable
internal data class GmailBatchModifyRequestDto(
    val ids: List<String>,
    val addLabelIds: List<String> = emptyList(),
    val removeLabelIds: List<String> = emptyList(),
)

@Serializable
internal data class GmailLabelCreateRequestDto(
    val name: String,
)

@Serializable
internal data class GmailErrorResponseDto(
    val error: GmailErrorDetailDto? = null,
)

@Serializable
internal data class GmailErrorDetailDto(
    val code: Int? = null,
    val message: String? = null,
)
