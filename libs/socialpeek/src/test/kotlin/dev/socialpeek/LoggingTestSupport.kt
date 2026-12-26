package dev.socialpeek

import ch.qos.logback.classic.Level
import ch.qos.logback.classic.Logger
import ch.qos.logback.classic.spi.ILoggingEvent
import ch.qos.logback.core.read.ListAppender
import dev.socialpeek.network.SocialPeekHttpClient
import org.slf4j.LoggerFactory

internal class ScriptedHttpClient(
    private val onGet: suspend (String) -> String = { throw IllegalStateException("unexpected get") },
    private val onResolveFinalUrl: suspend (String) -> String = { it },
) : SocialPeekHttpClient {
    val getUrls = mutableListOf<String>()
    val resolveUrls = mutableListOf<String>()

    override suspend fun get(
        url: String,
        headers: Map<String, String>,
    ): String {
        getUrls += url
        return onGet(url)
    }

    override suspend fun resolveFinalUrl(
        url: String,
        headers: Map<String, String>,
    ): String {
        resolveUrls += url
        return onResolveFinalUrl(url)
    }
}

internal suspend fun <T> captureLogs(
    loggerClass: Class<*>,
    block: suspend () -> T,
): Pair<T, List<ILoggingEvent>> {
    val logger = LoggerFactory.getLogger(loggerClass) as Logger
    val appender = ListAppender<ILoggingEvent>().apply { start() }
    logger.addAppender(appender)
    return try {
        val result = block()
        result to appender.list.toList()
    } finally {
        logger.detachAppender(appender)
    }
}

internal fun warnMessages(logs: List<ILoggingEvent>): List<String> = logs.filter { it.level == Level.WARN }.map { it.formattedMessage }
