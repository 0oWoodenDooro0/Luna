package luna.assistant.line

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import luna.assistant.domain.ChannelAdapter
import luna.assistant.domain.ChannelType
import luna.assistant.domain.InboundTurn
import luna.assistant.domain.OutboundReply
import luna.assistant.engine.AssistantTurnHandler
import org.slf4j.Logger
import org.slf4j.LoggerFactory

/**
 * Boundary through which [LineWebhookRoutes] hands signature-verified webhook events to a
 * [LineChannelAdapter] for asynchronous processing.
 */
fun interface LineEventDispatcher {
    fun dispatch(event: LineWebhookEvent)
}

/**
 * LINE [ChannelAdapter]: translates LINE webhook events into [InboundTurn]s for the Personal
 * Assistant engine and delivers replies back through the LINE Messaging API.
 *
 * MVP scope is 1-on-1 user chats only; group and room events are acknowledged but ignored.
 * Every event is processed in its own coroutine so one failing conversation never blocks the
 * webhook pipeline, and failures are logged with `status=DEGRADED` context.
 */
class LineChannelAdapter(
    private val turnEngine: AssistantTurnHandler,
    private val messagingClient: LineMessagingClient,
    private val dispatchScope: CoroutineScope,
) : ChannelAdapter,
    LineEventDispatcher {
    override val channelName: String = ChannelType.LINE.wireName

    override fun dispatch(event: LineWebhookEvent) {
        dispatchScope.launch {
            runCatching { processEvent(event) }.onFailure { error ->
                log.error(
                    "LINE webhook event processing failed status=DEGRADED eventType={} err={}",
                    event.type,
                    error.message,
                    error,
                )
            }
        }
    }

    override suspend fun sendReply(
        turn: InboundTurn,
        reply: OutboundReply,
    ) {
        messagingClient.sendMessagesWithPushFallback(
            replyToken = turn.replyContext[REPLY_TOKEN_CONTEXT_KEY],
            userId = turn.externalUserId,
            messages = LineMarkdownFlexRenderer.render(reply.text),
        )
    }

    override suspend fun sendPush(
        externalUserId: String,
        reply: OutboundReply,
    ) {
        messagingClient.sendMessagesWithPushFallback(
            replyToken = null,
            userId = externalUserId,
            messages = LineMarkdownFlexRenderer.render(reply.text),
        )
    }

    private suspend fun processEvent(event: LineWebhookEvent) {
        if (event.type != MESSAGE_EVENT_TYPE) {
            log.debug("Ignoring non-message LINE event type={}", event.type)
            return
        }
        val source = event.source
        if (source == null || source.type != SOURCE_TYPE_USER) {
            log.info("Ignoring LINE event from unsupported source type={} (MVP supports 1-on-1 user chats only)", source?.type)
            return
        }
        val userId = source.userId
        if (userId.isNullOrBlank()) {
            log.info("Ignoring LINE message event without a usable user id")
            return
        }
        val message = event.message
        if (message == null) {
            log.debug("Ignoring LINE message event without a message payload")
            return
        }

        val replyContext = buildReplyContext(event.replyToken)
        when (message.type) {
            MESSAGE_TYPE_TEXT -> {
                handleTextTurn(userId, message.text.orEmpty(), replyContext, event.timestamp)
            }

            MESSAGE_TYPE_IMAGE -> {
                handleImageTurn(userId, message.id, replyContext, event.timestamp)
            }

            else -> {
                log.info("Unsupported LINE message type={} for user={}", message.type, userId)
                messagingClient.sendReplyWithPushFallback(event.replyToken, userId, UNSUPPORTED_TYPE_NOTICE)
            }
        }
    }

    private suspend fun handleTextTurn(
        userId: String,
        text: String,
        replyContext: Map<String, String>,
        receivedAtEpochMs: Long,
    ) {
        if (text.isBlank()) {
            log.debug("Ignoring blank LINE text message for user={}", userId)
            return
        }
        messagingClient.showLoadingAnimation(userId)
        val turn =
            InboundTurn(
                channel = channelName,
                externalUserId = userId,
                text = text,
                replyContext = replyContext,
                receivedAtEpochMs = receivedAtEpochMs,
            )
        sendReply(turn, turnEngine.handleTurn(turn))
    }

    private suspend fun handleImageTurn(
        userId: String,
        messageId: String,
        replyContext: Map<String, String>,
        receivedAtEpochMs: Long,
    ) {
        val image =
            runCatching { messagingClient.downloadImage(messageId) }.getOrElse { cause ->
                log.warn("LINE image download failed status=DEGRADED messageId={} err={}", messageId, cause.message)
                messagingClient.sendReplyWithPushFallback(null, userId, IMAGE_REJECTED_NOTICE)
                return
            }
        messagingClient.showLoadingAnimation(userId)
        val turn =
            InboundTurn(
                channel = channelName,
                externalUserId = userId,
                text = "",
                images = listOf(image),
                replyContext = replyContext,
                receivedAtEpochMs = receivedAtEpochMs,
            )
        sendReply(turn, turnEngine.handleTurn(turn))
    }

    private fun buildReplyContext(replyToken: String?): Map<String, String> =
        if (replyToken.isNullOrBlank()) emptyMap() else mapOf(REPLY_TOKEN_CONTEXT_KEY to replyToken)

    companion object {
        const val REPLY_TOKEN_CONTEXT_KEY = "replyToken"

        private const val MESSAGE_EVENT_TYPE = "message"
        private const val SOURCE_TYPE_USER = "user"
        private const val MESSAGE_TYPE_TEXT = "text"
        private const val MESSAGE_TYPE_IMAGE = "image"

        private const val IMAGE_REJECTED_NOTICE = "抱歉，我無法處理這張圖片。圖片僅支援 JPEG、PNG、WebP、GIF 格式，且大小上限為 10MB。"
        private const val UNSUPPORTED_TYPE_NOTICE = "目前僅支援文字與圖片訊息，無法處理此類型的訊息。"

        private val log: Logger = LoggerFactory.getLogger(LineChannelAdapter::class.java)
    }
}
