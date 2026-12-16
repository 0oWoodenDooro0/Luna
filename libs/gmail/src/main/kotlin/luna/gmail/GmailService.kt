package luna.gmail

import java.util.Base64

/**
 * Domain seam for Gmail tooling: composes OAuth token acquisition, the REST client, the message
 * parser, and the attachment extractor behind per-owner validation and a single transparent 401
 * refresh retry on every call.
 *
 * Reads are capped and truncated by [GmailMessageParser]/[GmailAttachmentExtractor]; organization
 * operations are strictly reversible (label changes and trash), validated batch-wise, and never
 * send, draft, or permanently delete anything.
 */
class GmailService(
    private val oauthService: GmailOAuthService,
    private val apiClient: GmailApiClient,
    private val messageParser: GmailMessageParser,
    private val attachmentExtractor: GmailAttachmentExtractor,
) {
    // ---- reads ----

    /** Searches messages (R1), clamping page size into 1..50 and hydrating display headers. */
    suspend fun searchMessages(
        ownerId: String,
        query: String? = null,
        maxResults: Int = 10,
        pageToken: String? = null,
        labelIds: List<String> = emptyList(),
    ): GmailMessageSearchResults =
        withAuthorizedCall(ownerId, "searchMessages") { accessToken ->
            val page =
                apiClient.listMessages(
                    accessToken = accessToken,
                    query = blankToNull(query),
                    maxResults = maxResults.coerceIn(1, 50),
                    pageToken = blankToNull(pageToken),
                    labelIds = labelIds,
                )
            GmailMessageSearchResults(
                messages = page.messages.map { it.toSummary() },
                nextPageToken = page.nextPageToken,
            )
        }

    /** Fetches and parses one message (R2) with the Untrusted Email Content rendering. */
    suspend fun getMessage(
        ownerId: String,
        messageId: String,
    ): GmailMessageDetail =
        withAuthorizedCall(ownerId, "getMessage") { accessToken ->
            val safeMessageId = requireSafeId(messageId, "messageId")
            messageParser.parseMessage(apiClient.getMessage(accessToken, safeMessageId))
        }

    /** Fetches and parses one thread (R3), capping the combined rendering at 24,000 chars. */
    suspend fun getThread(
        ownerId: String,
        threadId: String,
    ): GmailThreadDetail =
        withAuthorizedCall(ownerId, "getThread") { accessToken ->
            val safeThreadId = requireSafeId(threadId, "threadId")
            messageParser.parseThread(apiClient.getThread(accessToken, safeThreadId))
        }

    /** Lists labels (R4) with message/unread counts, hydrated where the list response omitted them. */
    suspend fun listLabels(ownerId: String): List<GmailLabelSummary> =
        withAuthorizedCall(ownerId, "listLabels") { accessToken ->
            apiClient.listLabels(accessToken).map { it.toSummary() }
        }

    /**
     * Downloads and extracts one attachment: message metadata is fetched first so an oversized or
     * unknown attachment is rejected before any attachment bytes are downloaded.
     */
    suspend fun getAttachment(
        ownerId: String,
        messageId: String,
        attachmentId: String,
    ): GmailAttachmentExtraction =
        withAuthorizedCall(ownerId, "getAttachment") { accessToken ->
            val safeMessageId = requireSafeId(messageId, "messageId")
            val safeAttachmentId = requireSafeId(attachmentId, "attachmentId")
            val messageDto = apiClient.getMessage(accessToken, safeMessageId)
            val metadata =
                messageParser
                    .collectAttachmentMetadata(messageDto.payload)
                    .firstOrNull { it.attachmentId == safeAttachmentId }
                    ?: throw GmailNotFoundException(
                        "Attachment $safeAttachmentId was not found in message $safeMessageId",
                    )
            if (!attachmentExtractor.isSupportedMimeType(metadata.mimeType)) {
                attachmentExtractor.unsupportedResult(metadata)
            } else if (metadata.sizeBytes > MAX_ATTACHMENT_BYTES) {
                throw GmailAttachmentTooLargeException(
                    "Attachment '${metadata.filename}' declares ${metadata.sizeBytes} bytes, exceeding the " +
                        "${MAX_ATTACHMENT_BYTES / (1024 * 1024)} MB cap; refusing to download it",
                )
            } else {
                val resource = apiClient.getAttachment(accessToken, safeMessageId, safeAttachmentId)
                val decoded = decodeAttachmentData(resource.data)
                if (decoded.size > MAX_ATTACHMENT_BYTES) {
                    throw GmailAttachmentTooLargeException(
                        "Attachment '${metadata.filename}' decoded to ${decoded.size} bytes, exceeding the " +
                            "${MAX_ATTACHMENT_BYTES / (1024 * 1024)} MB cap; refusing to decode it",
                    )
                }
                attachmentExtractor.extract(metadata, decoded)
            }
        }

    // ---- reversible organization (O1–O5) ----

    /** Removes the UNREAD label from the batch (mark read). */
    suspend fun markRead(
        ownerId: String,
        messageIds: List<String>,
    ): GmailMutationResult = modifyLabels(ownerId, messageIds, addLabelIds = emptyList(), removeLabelIds = listOf(GmailLabels.UNREAD))

    /** Adds the UNREAD label to the batch (mark unread). */
    suspend fun markUnread(
        ownerId: String,
        messageIds: List<String>,
    ): GmailMutationResult = modifyLabels(ownerId, messageIds, addLabelIds = listOf(GmailLabels.UNREAD), removeLabelIds = emptyList())

    /** Removes the INBOX label from the batch (archive). */
    suspend fun archive(
        ownerId: String,
        messageIds: List<String>,
    ): GmailMutationResult = modifyLabels(ownerId, messageIds, addLabelIds = emptyList(), removeLabelIds = listOf(GmailLabels.INBOX))

    /** Adds the INBOX label to the batch (unarchive). */
    suspend fun unarchive(
        ownerId: String,
        messageIds: List<String>,
    ): GmailMutationResult = modifyLabels(ownerId, messageIds, addLabelIds = listOf(GmailLabels.INBOX), removeLabelIds = emptyList())

    /** Adds the STARRED label to the batch. */
    suspend fun star(
        ownerId: String,
        messageIds: List<String>,
    ): GmailMutationResult = modifyLabels(ownerId, messageIds, addLabelIds = listOf(GmailLabels.STARRED), removeLabelIds = emptyList())

    /** Removes the STARRED label from the batch. */
    suspend fun unstar(
        ownerId: String,
        messageIds: List<String>,
    ): GmailMutationResult = modifyLabels(ownerId, messageIds, addLabelIds = emptyList(), removeLabelIds = listOf(GmailLabels.STARRED))

    /** Applies one validated batchModify (O1) over 1..20 distinct message IDs. */
    suspend fun modifyLabels(
        ownerId: String,
        messageIds: List<String>,
        addLabelIds: List<String>,
        removeLabelIds: List<String>,
    ): GmailMutationResult {
        val ids = validateMessageIds(messageIds, "modifyLabels")
        if (addLabelIds.isEmpty() && removeLabelIds.isEmpty()) {
            throw GmailValidationException("modifyLabels requires at least one label to add or remove")
        }
        val normalizedAdd = addLabelIds.map { requireNotBlank(it, "addLabelId", "modifyLabels") }
        val normalizedRemove = removeLabelIds.map { requireNotBlank(it, "removeLabelId", "modifyLabels") }
        withAuthorizedCall(ownerId, "modifyLabels") { accessToken ->
            apiClient.batchModifyMessages(accessToken, ids, normalizedAdd, normalizedRemove)
        }
        return GmailMutationResult(ids, normalizedAdd, normalizedRemove)
    }

    /** Creates a user label (O2); the name must be non-blank after trimming. */
    suspend fun createLabel(
        ownerId: String,
        name: String,
    ): GmailLabelSummary {
        val trimmedName = requireNotBlank(name, "name", "createLabel")
        val labelDto =
            withAuthorizedCall(ownerId, "createLabel") { accessToken ->
                apiClient.createLabel(accessToken, trimmedName)
            }
        return labelDto.toSummary()
    }

    /** Moves each validated message ID to trash (O4); reversible, never permanent deletion. */
    suspend fun trash(
        ownerId: String,
        messageIds: List<String>,
    ): GmailMutationResult = moveMessagesToTrashOrBack(ownerId, messageIds, "trash", trashing = true)

    /** Moves each validated message ID out of trash (O5). */
    suspend fun untrash(
        ownerId: String,
        messageIds: List<String>,
    ): GmailMutationResult = moveMessagesToTrashOrBack(ownerId, messageIds, "untrash", trashing = false)

    private suspend fun moveMessagesToTrashOrBack(
        ownerId: String,
        messageIds: List<String>,
        operation: String,
        trashing: Boolean,
    ): GmailMutationResult {
        val ids = validateMessageIds(messageIds, operation)
        withAuthorizedCall(ownerId, operation) { accessToken ->
            ids.forEach { id ->
                if (trashing) apiClient.trashMessage(accessToken, id) else apiClient.untrashMessage(accessToken, id)
            }
        }
        return GmailMutationResult(ids)
    }

    // ---- shared plumbing ----

    /**
     * Acquires the owner's valid access token and runs [call], retrying exactly once with a
     * force-refreshed token when Gmail rejects the first attempt with HTTP 401.
     */
    private suspend fun <T> withAuthorizedCall(
        ownerId: String,
        operation: String,
        call: suspend (accessToken: String) -> T,
    ): T {
        val accessToken = oauthService.getValidAccessToken(ownerId)
        return try {
            call(accessToken)
        } catch (unauthorized: GmailUnauthorizedException) {
            val refreshedToken = oauthService.getValidAccessToken(ownerId, forceRefresh = true)
            call(refreshedToken)
        }
    }

    private fun validateMessageIds(
        messageIds: List<String>,
        operation: String,
    ): List<String> {
        if (messageIds.isEmpty()) {
            throw GmailValidationException("$operation requires at least one messageId")
        }
        val distinct = messageIds.map { requireSafeId(it, "messageId", operation) }.distinct()
        if (distinct.size > MAX_BATCH_MESSAGE_IDS) {
            throw GmailValidationException(
                "$operation accepts at most $MAX_BATCH_MESSAGE_IDS distinct message IDs per call (got ${distinct.size})",
            )
        }
        return distinct
    }

    private fun decodeAttachmentData(data: String?): ByteArray {
        if (data.isNullOrBlank()) return ByteArray(0)
        val normalized = data.filterNot { it.isWhitespace() }
        return try {
            Base64.getUrlDecoder().decode(normalized)
        } catch (exception: IllegalArgumentException) {
            try {
                Base64.getDecoder().decode(normalized)
            } catch (fallback: IllegalArgumentException) {
                throw GmailApiException("Gmail attachment payload was not valid base64url data")
            }
        }
    }

    private fun requireNotBlank(
        value: String,
        fieldName: String,
        operation: String,
    ): String {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) {
            throw GmailValidationException("$operation requires a non-blank $fieldName")
        }
        return trimmed
    }

    private fun requireSafeId(
        value: String,
        fieldName: String,
        operation: String = "gmail resource lookup",
    ): String {
        val trimmed = requireNotBlank(value, fieldName, operation)
        val safeCharset = trimmed.all { it in 'a'..'z' || it in 'A'..'Z' || it in '0'..'9' || it == '-' || it == '_' }
        if (!safeCharset) {
            throw GmailValidationException("$fieldName must contain only letters, digits, hyphens, or underscores")
        }
        return trimmed
    }

    private fun blankToNull(value: String?): String? = value?.trim()?.ifEmpty { null }

    private fun GmailMessageDto.toSummary(): GmailMessageSummary {
        val headers = payload?.headers.orEmpty()
        return GmailMessageSummary(
            id = id,
            threadId = threadId,
            labelIds = labelIds,
            snippet = snippet,
            from = findHeaderValue(headers, "From"),
            to = findHeaderValue(headers, "To"),
            subject = findHeaderValue(headers, "Subject"),
            date = findHeaderValue(headers, "Date"),
        )
    }

    private fun GmailLabelDto.toSummary(): GmailLabelSummary =
        GmailLabelSummary(
            id = id,
            name = name,
            type = type,
            messageCount = messagesTotal,
            unreadCount = messagesUnread,
        )
}
