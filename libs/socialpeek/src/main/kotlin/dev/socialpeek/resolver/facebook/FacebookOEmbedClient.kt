package dev.socialpeek.resolver.facebook

import dev.socialpeek.network.SocialPeekHttpClient
import io.ktor.http.Url
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import org.jsoup.Jsoup

internal data class FacebookOEmbedAuthor(
    val displayName: String?,
    val username: String?,
    val profileUrl: String?,
)

internal object FacebookOEmbedClient {
    suspend fun fetchAuthor(
        client: SocialPeekHttpClient,
        oembedUrl: String,
        headers: Map<String, String>,
        extractUsername: (String) -> String?,
    ): FacebookOEmbedAuthor? {
        val oembedTarget = extractAuthorFromUrl(oembedUrl, extractUsername)
        val jsonText =
            try {
                client.get(oembedUrl, headers)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                return oembedTarget
            }

        val json =
            try {
                Json.parseToJsonElement(jsonText).jsonObject
            } catch (_: Exception) {
                return oembedTarget
            }

        val html = json["html"]?.jsonPrimitive?.contentOrNull
        if (!html.isNullOrBlank()) {
            val oembedDoc = Jsoup.parse(html)
            val blockquote = oembedDoc.selectFirst("blockquote")
            val authorLink = blockquote?.select("a")?.last()
            if (authorLink != null) {
                val authorUrl = authorLink.attr("href").takeIf { it.isNotBlank() }?.trimEnd('/')
                val displayName = authorLink.text().takeIf { it.isNotBlank() }
                val username = (authorUrl?.let(extractUsername)) ?: oembedTarget?.username
                if (displayName != null || username != null) {
                    return FacebookOEmbedAuthor(
                        displayName = displayName ?: username,
                        username = username,
                        profileUrl = authorUrl ?: username?.let { "https://www.facebook.com/$it" },
                    )
                }
            }
        }

        val authorName = json["author_name"]?.jsonPrimitive?.contentOrNull
        val authorUrl = json["author_url"]?.jsonPrimitive?.contentOrNull
        if (!authorName.isNullOrBlank() || !authorUrl.isNullOrBlank()) {
            val username = (authorUrl?.let(extractUsername)) ?: oembedTarget?.username
            return FacebookOEmbedAuthor(
                displayName = authorName ?: username,
                username = username,
                profileUrl = authorUrl ?: username?.let { "https://www.facebook.com/$it" },
            )
        }

        return oembedTarget
    }

    private fun extractAuthorFromUrl(
        oembedUrl: String,
        extractUsername: (String) -> String?,
    ): FacebookOEmbedAuthor? {
        val parsed = runCatching { Url(oembedUrl) }.getOrNull() ?: return null
        val targetUrl = parsed.parameters["url"] ?: return null
        val decodedTarget = runCatching { java.net.URLDecoder.decode(targetUrl, "UTF-8") }.getOrDefault(targetUrl)
        val username = extractUsername(decodedTarget) ?: return null
        return FacebookOEmbedAuthor(
            displayName = username,
            username = username,
            profileUrl = "https://www.facebook.com/$username",
        )
    }
}
