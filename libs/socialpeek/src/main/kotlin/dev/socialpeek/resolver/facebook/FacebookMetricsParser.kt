package dev.socialpeek.resolver.facebook

import dev.socialpeek.model.Metrics

internal object FacebookMetricsParser {
    private val METRIC_VIEWS_REGEX =
        Regex(
            """([\d,.]+[KMBkmb萬億]?)\s*(?:views|觀看|次觀看)""",
            RegexOption.IGNORE_CASE,
        )
    private val METRIC_REACTIONS_REGEX =
        Regex(
            """([\d,.]+[KMBkmb萬億]?)\s*(?:reactions|likes|個心情|個讚|讚)""",
            RegexOption.IGNORE_CASE,
        )
    private val METRIC_COMMENTS_REGEX =
        Regex(
            """([\d,.]+[KMBkmb萬億]?)\s*(?:comments|則留言|留言)""",
            RegexOption.IGNORE_CASE,
        )
    private val METRIC_SHARES_REGEX =
        Regex(
            """([\d,.]+[KMBkmb萬億]?)\s*(?:shares|次分享|分享)""",
            RegexOption.IGNORE_CASE,
        )

    fun parse(text: String): Metrics? {
        val views =
            METRIC_VIEWS_REGEX
                .find(text)
                ?.groupValues
                ?.get(1)
                ?.let(::parseMetricNumber)
        val reactions =
            METRIC_REACTIONS_REGEX
                .find(text)
                ?.groupValues
                ?.get(1)
                ?.let(::parseMetricNumber)
        val comments =
            METRIC_COMMENTS_REGEX
                .find(text)
                ?.groupValues
                ?.get(1)
                ?.let(::parseMetricNumber)
        val shares =
            METRIC_SHARES_REGEX
                .find(text)
                ?.groupValues
                ?.get(1)
                ?.let(::parseMetricNumber)

        if (views == null && reactions == null && comments == null && shares == null) {
            return null
        }

        return Metrics(
            views = views,
            likes = reactions,
            comments = comments,
            reposts = shares,
        )
    }

    private fun parseMetricNumber(raw: String): Long? {
        val cleaned = raw.replace(",", "").trim()
        val lower = cleaned.lowercase()

        val multiplier =
            when {
                lower.endsWith("b") -> 1_000_000_000.0
                lower.endsWith("m") -> 1_000_000.0
                lower.endsWith("k") -> 1_000.0
                lower.endsWith("億") -> 100_000_000.0
                lower.endsWith("萬") -> 10_000.0
                else -> 1.0
            }

        val numStr = cleaned.filter { it.isDigit() || it == '.' }
        val value = numStr.toDoubleOrNull() ?: return null
        return (value * multiplier).toLong()
    }
}
