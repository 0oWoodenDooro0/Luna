package dev.socialpeek.resolver.facebook

import io.ktor.http.Url
import org.jsoup.nodes.Document

internal class FacebookLoginWallException(
    reason: String,
) : Exception(reason)

internal object FacebookAuthGateDetector {
    private val AUTH_GATE_SEGMENTS =
        setOf(
            "login",
            "login.php",
            "checkpoint",
            "r.php",
        )

    private val LOGIN_EXACT_TITLES =
        setOf(
            "log into facebook",
            "log in to facebook",
            "log in or sign up to view",
            "facebook – log in or sign up",
            "facebook - log in or sign up",
            "登入 facebook",
            "登入或註冊即可查看",
            "facebook — 登入或註冊",
            "facebook - 登入或註冊",
        )

    fun isAuthGateUrl(url: String?): Boolean {
        if (url.isNullOrBlank()) return false
        val parsed =
            runCatching { Url(if (url.contains("://")) url else "https://$url") }.getOrNull()
                ?: return false
        val firstSegment =
            parsed.encodedPath
                .split("/")
                .firstOrNull { it.isNotBlank() }
                ?.lowercase()
                ?: return false
        return firstSegment in AUTH_GATE_SEGMENTS
    }

    fun detectLoginWallReason(
        doc: Document,
        cleanUrl: String,
        isPlaceholder: (String) -> Boolean,
    ): String? {
        val ogUrl = doc.selectFirst("meta[property=og:url]")?.attr("content")
        val canonicalHref = doc.selectFirst("link[rel=canonical]")?.attr("href")

        if (isAuthGateUrl(cleanUrl)) {
            return "Redirected to Facebook auth gate: $cleanUrl"
        }
        if (isAuthGateUrl(ogUrl)) {
            return "Facebook og:url points to auth gate: $ogUrl"
        }
        if (isAuthGateUrl(canonicalHref)) {
            return "Facebook canonical URL points to auth gate: $canonicalHref"
        }

        val ogTitle =
            doc.selectFirst("meta[property=og:title]")?.attr("content")
                ?: doc.selectFirst("meta[name=twitter:title]")?.attr("content")
        val socialOgDescription =
            doc.selectFirst("meta[property=og:description]")?.attr("content")
                ?: doc.selectFirst("meta[name=twitter:description]")?.attr("content")
        val ogVideo =
            doc
                .selectFirst("meta[property=og:video], meta[property=og:video:url], meta[property=og:video:secure_url]")
                ?.attr("content")
        val hasRealImage =
            doc
                .select("meta[property=og:image], meta[name=twitter:image]")
                .mapNotNull { it.attr("content").takeIf { c -> c.isNotBlank() } }
                .any { !isPlaceholder(it) }
        val hasMedia = hasRealImage || !ogVideo.isNullOrBlank()
        val hasSocialMeta = !ogTitle.isNullOrBlank() || !socialOgDescription.isNullOrBlank() || hasMedia

        val normalizedOgTitle = ogTitle?.trim()?.lowercase()
        if (normalizedOgTitle != null && normalizedOgTitle in LOGIN_EXACT_TITLES && !hasMedia) {
            return "Facebook returned login-wall og:title: $ogTitle"
        }

        if (!hasSocialMeta) {
            val pageTitle = doc.title()
            val normalizedPageTitle = pageTitle.trim().lowercase()
            val hasLoginTitle =
                normalizedPageTitle in LOGIN_EXACT_TITLES ||
                    normalizedPageTitle.contains("log in") ||
                    normalizedPageTitle.contains("登入")
            val hasLoginForm = doc.selectFirst("#login_form, form[action*=/login]") != null
            if (hasLoginTitle || hasLoginForm) {
                return "Facebook returned login-wall page (title='$pageTitle')"
            }
        }

        return null
    }
}
