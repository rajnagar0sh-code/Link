package com.example.foliodesk.platform.android.conversion

import java.io.File

/**
 * Security sanitizer for untrusted offline HTML-to-PDF conversion.
 *
 * Strictly enforces:
 * - No JavaScript execution (`<script>`, `on*=` handlers, `javascript:`/`vbscript:` URIs).
 * - No active embedded plugins (`<iframe>`, `<object>`, `<embed>`, `<applet>`, `<meta http-equiv="refresh">`).
 * - No remote network fetches (`http://`, `https://`, `//`, CSS `@import`, remote `url(...)`).
 * - No arbitrary filesystem access or path traversal (`..`, `/data/`, `file://`, `content://` outside allowed base dir).
 * - Safe inline `data:image/png|jpeg|webp` and relative local resources inside the HTML file's own directory are permitted when enabled.
 */
data class SanitizedHtmlResult(
    val sanitizedHtml: String,
    val blockedCount: Int,
    val blockedReasons: List<String>
)

object HtmlSecuritySanitizer {

    private val DANGEROUS_BLOCK_TAGS = listOf("script", "iframe", "object", "embed", "applet", "noscript")
    private val EVENT_HANDLER_ATTR = Regex("""\s+on[a-zA-Z0-9_-]+\s*=\s*(?:"[^"]*"|'[^']*'|[^\s>]+)""", RegexOption.IGNORE_CASE)
    private val META_REFRESH_TAG = Regex("""<meta\b[^>]*http-equiv\s*=\s*["']?refresh["']?[^>]*>""", RegexOption.IGNORE_CASE)
    private val BASE_TAG = Regex("""<base\b[^>]*>""", RegexOption.IGNORE_CASE)
    private val CSS_IMPORT_RULE = Regex("""@import\s+[^;]+;""", RegexOption.IGNORE_CASE)
    private val CSS_URL_FUNC = Regex("""url\(\s*(['"]?)([^)'"]+)\1\s*\)""", RegexOption.IGNORE_CASE)
    private val REMOTE_SRC_OR_HREF = Regex(
        """\b(src|href|action|poster|xlink:href)\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""",
        RegexOption.IGNORE_CASE
    )

    fun sanitize(rawHtml: String, allowSafeLocalResources: Boolean = true): SanitizedHtmlResult {
        var html = rawHtml
        var blocked = 0
        val reasons = mutableListOf<String>()

        for (tag in DANGEROUS_BLOCK_TAGS) {
            val paired = Regex("""<$tag\b[^>]*>[\s\S]*?</$tag\s*>""", RegexOption.IGNORE_CASE)
            val selfClosing = Regex("""<$tag\b[^>]*/?>""", RegexOption.IGNORE_CASE)
            paired.findAll(html).count().let { count ->
                if (count > 0) {
                    blocked += count
                    reasons.add("Blocked $count <$tag> element(s).")
                    html = paired.replace(html, "")
                }
            }
            selfClosing.findAll(html).count().let { count ->
                if (count > 0) {
                    blocked += count
                    reasons.add("Blocked $count <$tag> tag(s).")
                    html = selfClosing.replace(html, "")
                }
            }
        }

        META_REFRESH_TAG.findAll(html).count().let { count ->
            if (count > 0) {
                blocked += count
                reasons.add("Blocked $count <meta refresh> redirect(s).")
                html = META_REFRESH_TAG.replace(html, "")
            }
        }

        BASE_TAG.findAll(html).count().let { count ->
            if (count > 0) {
                blocked += count
                reasons.add("Blocked $count <base> tag(s).")
                html = BASE_TAG.replace(html, "")
            }
        }

        EVENT_HANDLER_ATTR.findAll(html).count().let { count ->
            if (count > 0) {
                blocked += count
                reasons.add("Stripped $count inline script event handler(s).")
                html = EVENT_HANDLER_ATTR.replace(html, "")
            }
        }

        CSS_IMPORT_RULE.findAll(html).count().let { count ->
            if (count > 0) {
                blocked += count
                reasons.add("Blocked $count CSS @import rule(s).")
                html = CSS_IMPORT_RULE.replace(html, "")
            }
        }

        html = CSS_URL_FUNC.replace(html) { match ->
            val target = match.groupValues[2].trim()
            if (isSafeResourceReference(target, allowSafeLocalResources)) {
                match.value
            } else {
                blocked++
                reasons.add("Blocked unsafe CSS url() reference.")
                "none"
            }
        }

        html = REMOTE_SRC_OR_HREF.replace(html) { match ->
            val attrName = match.groupValues[1]
            val value = (match.groupValues[2].ifEmpty { match.groupValues[3] }.ifEmpty { match.groupValues[4] }).trim()
            if (value.isEmpty() || value.startsWith("#") || isSafeResourceReference(value, allowSafeLocalResources)) {
                match.value
            } else {
                blocked++
                reasons.add("Blocked external or unsafe $attrName reference.")
                """$attrName="" data-foliodesk-blocked="true""""
            }
        }

        return SanitizedHtmlResult(
            sanitizedHtml = html,
            blockedCount = blocked,
            blockedReasons = reasons.distinct()
        )
    }

    fun isSafeResourceReference(reference: String, allowSafeLocalResources: Boolean): Boolean {
        val trimmed = reference.trim()
        if (trimmed.isEmpty()) return true
        val lower = trimmed.lowercase()

        // Explicitly block dangerous and remote schemes
        if (lower.startsWith("http://") ||
            lower.startsWith("https://") ||
            lower.startsWith("//") ||
            lower.startsWith("ftp://") ||
            lower.startsWith("ws://") ||
            lower.startsWith("wss://") ||
            lower.startsWith("javascript:") ||
            lower.startsWith("vbscript:") ||
            lower.startsWith("file://") ||
            lower.startsWith("content://")
        ) {
            return false
        }

        // Allow safe inline raster data URIs (PNG, JPEG, WEBP, GIF)
        if (lower.startsWith("data:")) {
            return lower.startsWith("data:image/png") ||
                lower.startsWith("data:image/jpeg") ||
                lower.startsWith("data:image/jpg") ||
                lower.startsWith("data:image/webp") ||
                lower.startsWith("data:image/gif")
        }

        if (!allowSafeLocalResources) return false

        // Only allow strictly relative paths with zero traversal or leading slashes
        if (trimmed.startsWith("/") || trimmed.startsWith("\\") || trimmed.contains("..") || trimmed.contains(':')) {
            return false
        }
        return true
    }

    /**
     * Resolves a relative local resource strictly within [baseDirectory].
     * Guarantees canonical path containment so symlinks or traversal can never escape [baseDirectory].
     */
    fun resolveSafeLocalFile(baseDirectory: File?, relativePath: String): File? {
        if (baseDirectory == null || !baseDirectory.isDirectory) return null
        if (!isSafeResourceReference(relativePath, allowSafeLocalResources = true)) return null
        if (relativePath.startsWith("data:", ignoreCase = true)) return null

        val cleanPath = relativePath.substringBefore('?').substringBefore('#').trim()
        if (cleanPath.isEmpty()) return null

        return runCatching {
            val canonicalBase = baseDirectory.canonicalFile
            val candidate = File(canonicalBase, cleanPath).canonicalFile
            val basePrefix = canonicalBase.path.trimEnd(File.separatorChar) + File.separatorChar
            if (candidate.path.startsWith(basePrefix) && candidate.exists() && candidate.isFile && candidate.canRead()) {
                candidate
            } else {
                null
            }
        }.getOrNull()
    }
}
