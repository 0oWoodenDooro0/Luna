package luna.gemini

import io.ktor.http.Url

/**
 * Pure URL normalization and YouTube host detection utilities for Gemini grounding citations
 * and multimodal video inputs.
 */
object GeminiUrlUtils {
    private val TRAILING_PUNCTUATION_CHARS =
        setOf(
            '.',
            ',',
            ';',
            ':',
            '!',
            '?',
            '\'',
            '"',
            '`',
            '}',
            '>',
            '。',
            '，',
            '、',
            '；',
            '：',
            '！',
            '？',
            '」',
            '』',
            '）',
            '】',
            '》',
        )

    private val SCHEME_PREFIX_REGEX = Regex("""^https?://""", RegexOption.IGNORE_CASE)

    fun isYouTubeUrl(url: String): Boolean {
        val cleaned = trimTrailingPunctuation(url.trim())
        val parsed = parseValidHttpUrl(cleaned) ?: return false
        return isYouTubeHost(parsed.host.lowercase())
    }

    fun isYouTubeHost(host: String): Boolean =
        host == "youtube.com" ||
            host.endsWith(".youtube.com") ||
            host == "youtu.be" ||
            host.endsWith(".youtu.be")

    /**
     * Produces a canonical normalized representation of an HTTP(S) [url] for deduplication and
     * citation filtering (lowercased scheme/host, default port removed, trailing slash trimmed,
     * fragment stripped), or returns `null` if [url] is malformed or not HTTP(S).
     */
    fun normalizeUrl(url: String): String? {
        val cleaned = trimTrailingPunctuation(url.trim())
        val parsed = parseValidHttpUrl(cleaned) ?: return null
        val scheme = parsed.protocol.name.lowercase()
        val host = parsed.host.lowercase()
        val port = parsed.specifiedPort
        val portPart =
            if (port == 0 || port == parsed.protocol.defaultPort) {
                ""
            } else {
                ":$port"
            }
        val path = parsed.encodedPath.trimEnd('/')
        val query = parsed.encodedQuery
        val queryPart = if (query.isNotEmpty()) "?$query" else ""
        return "$scheme://$host$portPart$path$queryPart"
    }

    /**
     * Canonicalizes [rawUrl] for cross-scheme citation comparison (`http` -> `https`),
     * falling back to trimmed lowercase for non-HTTP strings.
     */
    fun normalizeUrlForComparison(rawUrl: String): String {
        val trimmed = rawUrl.trim()
        if (trimmed.isEmpty()) return ""
        val normalized = normalizeUrl(trimmed) ?: return trimmed.lowercase().trimEnd('/')
        return if (normalized.startsWith("http://")) {
            "https://" + normalized.removePrefix("http://")
        } else {
            normalized
        }
    }

    fun trimTrailingPunctuation(raw: String): String {
        var current = raw
        while (current.isNotEmpty()) {
            val last = current.last()
            when {
                last in TRAILING_PUNCTUATION_CHARS -> {
                    current = current.dropLast(1)
                }

                last == ')' && current.count { it == ')' } > current.count { it == '(' } -> {
                    current = current.dropLast(1)
                }

                last == ']' && current.count { it == ']' } > current.count { it == '[' } -> {
                    current = current.dropLast(1)
                }

                else -> {
                    break
                }
            }
        }
        return current
    }

    fun parseValidHttpUrl(candidate: String): Url? {
        if (candidate.isBlank() || candidate.any { it.isWhitespace() }) return null
        if (!SCHEME_PREFIX_REGEX.containsMatchIn(candidate)) return null

        val afterScheme = candidate.substringAfter("://")
        val authority = afterScheme.substringBefore('/').substringBefore('?').substringBefore('#')
        if (authority.isBlank()) return null

        val hostPort = if ('@' in authority) authority.substringAfterLast('@') else authority
        if (hostPort.isBlank()) return null

        val host =
            if (hostPort.startsWith("[")) {
                val closeIdx = hostPort.indexOf(']')
                if (closeIdx <= 1) return null
                val portPart = hostPort.substring(closeIdx + 1)
                if (portPart.isNotEmpty()) {
                    if (!portPart.startsWith(":")) return null
                    val portNum = portPart.substring(1).toIntOrNull() ?: return null
                    if (portNum !in 1..65535) return null
                }
                hostPort.substring(0, closeIdx + 1)
            } else {
                val colonCount = hostPort.count { it == ':' }
                if (colonCount > 1) return null
                if (colonCount == 1) {
                    val portStr = hostPort.substringAfter(':')
                    val portNum = portStr.toIntOrNull() ?: return null
                    if (portNum !in 1..65535) return null
                }
                hostPort.substringBefore(':')
            }

        if (host.isBlank() || host.startsWith('.') || host.endsWith('.') || ".." in host) {
            return null
        }

        val parsed = runCatching { Url(candidate) }.getOrNull() ?: return null
        val scheme = parsed.protocol.name.lowercase()
        if (scheme != "http" && scheme != "https") return null
        if (parsed.host.isBlank()) return null
        return parsed
    }
}
