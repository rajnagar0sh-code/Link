package com.example.foliodesk.platform.android.conversion

import java.io.File

/**
 * Explicit, transparent catalogue of Unicode scripts supported by FolioDesk's offline
 * TXT-to-PDF and HTML-to-PDF conversion engine.
 *
 * Design principles:
 * - Never claim uniform cross-device support for scripts that rely on device-specific system fonts.
 * - Clearly distinguish bundled guaranteed scripts (identical across all Android devices)
 *   from optional device-fallback scripts (checked strictly at runtime).
 * - Detect complex scripts and combining marks so they are routed through Android's native
 *   HarfBuzz/Minikin shaping pipeline instead of PDFBox's unshaped 1:1 glyph writer.
 */
object SupportedScriptCatalog {

    enum class ScriptSupportTier(val label: String) {
        /** Bundled inside the APK (SIL OFL 1.1 Noto fonts); identical output on every Android device. */
        BUNDLED_GUARANTEED("Bundled Offline"),

        /** Optional device system font fallback; checked at runtime and reported via conversion warning. */
        DEVICE_FALLBACK("Device Fallback")
    }

    data class ScriptEntry(
        val id: String,
        val displayName: String,
        val tier: ScriptSupportTier,
        val requiresComplexShaping: Boolean,
        val fontDescription: String
    )

    data class SystemFontCandidate(
        val scriptName: String,
        val paths: List<String>,
        val requiresComplexShaping: Boolean
    )

    val bundledGuaranteedScripts: List<ScriptEntry> = listOf(
        ScriptEntry(
            id = "latin",
            displayName = "Latin (English & European)",
            tier = ScriptSupportTier.BUNDLED_GUARANTEED,
            requiresComplexShaping = false,
            fontDescription = "Noto Sans Regular & Bold v2.015 (SIL OFL 1.1)"
        ),
        ScriptEntry(
            id = "greek",
            displayName = "Greek",
            tier = ScriptSupportTier.BUNDLED_GUARANTEED,
            requiresComplexShaping = false,
            fontDescription = "Noto Sans Regular & Bold v2.015 (SIL OFL 1.1)"
        ),
        ScriptEntry(
            id = "cyrillic",
            displayName = "Cyrillic",
            tier = ScriptSupportTier.BUNDLED_GUARANTEED,
            requiresComplexShaping = false,
            fontDescription = "Noto Sans Regular & Bold v2.015 (SIL OFL 1.1)"
        ),
        ScriptEntry(
            id = "bengali",
            displayName = "Bengali",
            tier = ScriptSupportTier.BUNDLED_GUARANTEED,
            requiresComplexShaping = true,
            fontDescription = "Noto Sans Bengali v3.011 (SIL OFL 1.1) + HarfBuzz/Minikin shaping"
        ),
        ScriptEntry(
            id = "devanagari",
            displayName = "Devanagari (Hindi / Marathi / Sanskrit)",
            tier = ScriptSupportTier.BUNDLED_GUARANTEED,
            requiresComplexShaping = true,
            fontDescription = "Noto Sans Devanagari v2.007 (SIL OFL 1.1) + HarfBuzz/Minikin shaping"
        )
    )

    /**
     * Verified Android system font fallback candidates (both `.ttf` and `.ttc` collections).
     * Never assumed to be present on every device; each file is checked for existence,
     * compatibility with PDFBox/FontBox (`TrueTypeCollection` for `.ttc`), and actual glyph coverage.
     */
    val deviceFallbackCandidates: List<SystemFontCandidate> = listOf(
        SystemFontCandidate(
            scriptName = "Arabic",
            paths = listOf(
                "/system/fonts/NotoNaskhArabic-Regular.ttf",
                "/system/fonts/NotoSansArabic-Regular.ttf"
            ),
            requiresComplexShaping = true
        ),
        SystemFontCandidate(
            scriptName = "Tamil",
            paths = listOf(
                "/system/fonts/NotoSansTamil-Regular.ttf",
                "/system/fonts/NotoSansTamilUI-Regular.ttf"
            ),
            requiresComplexShaping = true
        ),
        SystemFontCandidate(
            scriptName = "Telugu",
            paths = listOf(
                "/system/fonts/NotoSansTelugu-Regular.ttf",
                "/system/fonts/NotoSansTeluguUI-Regular.ttf"
            ),
            requiresComplexShaping = true
        ),
        SystemFontCandidate(
            scriptName = "Kannada",
            paths = listOf(
                "/system/fonts/NotoSansKannada-Regular.ttf",
                "/system/fonts/NotoSansKannadaUI-Regular.ttf"
            ),
            requiresComplexShaping = true
        ),
        SystemFontCandidate(
            scriptName = "Malayalam",
            paths = listOf(
                "/system/fonts/NotoSansMalayalam-Regular.ttf",
                "/system/fonts/NotoSansMalayalamUI-Regular.ttf"
            ),
            requiresComplexShaping = true
        ),
        SystemFontCandidate(
            scriptName = "Gujarati",
            paths = listOf(
                "/system/fonts/NotoSansGujarati-Regular.ttf",
                "/system/fonts/NotoSansGujaratiUI-Regular.ttf"
            ),
            requiresComplexShaping = true
        ),
        SystemFontCandidate(
            scriptName = "Gurmukhi",
            paths = listOf(
                "/system/fonts/NotoSansGurmukhi-Regular.ttf",
                "/system/fonts/NotoSansGurmukhiUI-Regular.ttf"
            ),
            requiresComplexShaping = true
        ),
        SystemFontCandidate(
            scriptName = "Thai",
            paths = listOf(
                "/system/fonts/NotoSansThai-Regular.ttf",
                "/system/fonts/NotoSansThaiUI-Regular.ttf"
            ),
            requiresComplexShaping = true
        ),
        SystemFontCandidate(
            scriptName = "CJK",
            paths = listOf(
                "/system/fonts/NotoSansCJK-Regular.ttc",
                "/system/fonts/NotoSerifCJK-Regular.ttc",
                "/system/fonts/DroidSansFallback.ttf"
            ),
            requiresComplexShaping = false
        )
    )

    val guaranteedScriptSummary: String =
        "Latin, Greek, Cyrillic, Bengali, and Devanagari (Hindi)"

    /**
     * Returns true ONLY for non-visual control/BOM characters that do not carry visible glyphs.
     * Deliberately preserves ZWNJ (U+200C), ZWJ (U+200D), and U+FFFD so joiners are kept for
     * Indic shaping and replacement characters are explicitly flagged instead of silently dropped.
     */
    fun isIgnorableControlCodePoint(cp: Int): Boolean {
        return cp == 0xFEFF ||
            cp == 0x0A ||
            cp == 0x0D ||
            cp == 0x09 ||
            (cp in 0x00..0x1F) ||
            cp == 0x7F
    }

    /**
     * Returns true for zero-width joiner controls that govern ligature/conjunct shaping
     * in Bengali, Devanagari, and other complex scripts.
     */
    fun isShapingJoiner(cp: Int): Boolean = cp == 0x200C || cp == 0x200D

    /**
     * Returns true if a code point belongs to a script or category requiring OpenType GSUB/GPOS
     * shaping (vowel reordering, conjunct ligatures, mark attachment, or BiDi/contextual forms).
     */
    fun requiresComplexShaping(cp: Int): Boolean {
        if (isShapingJoiner(cp)) return true
        val charType = Character.getType(cp)
        if (charType == Character.NON_SPACING_MARK.toInt() ||
            charType == Character.COMBINING_SPACING_MARK.toInt() ||
            charType == Character.ENCLOSING_MARK.toInt()
        ) {
            return true
        }
        return when (Character.UnicodeScript.of(cp)) {
            Character.UnicodeScript.BENGALI,
            Character.UnicodeScript.DEVANAGARI,
            Character.UnicodeScript.ARABIC,
            Character.UnicodeScript.HEBREW,
            Character.UnicodeScript.SYRIAC,
            Character.UnicodeScript.THAANA,
            Character.UnicodeScript.GURMUKHI,
            Character.UnicodeScript.GUJARATI,
            Character.UnicodeScript.ORIYA,
            Character.UnicodeScript.TAMIL,
            Character.UnicodeScript.TELUGU,
            Character.UnicodeScript.KANNADA,
            Character.UnicodeScript.MALAYALAM,
            Character.UnicodeScript.SINHALA,
            Character.UnicodeScript.THAI,
            Character.UnicodeScript.LAO,
            Character.UnicodeScript.TIBETAN,
            Character.UnicodeScript.MYANMAR,
            Character.UnicodeScript.KHMER -> true
            else -> false
        }
    }

    fun requiresComplexShaping(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            if (requiresComplexShaping(cp)) return true
            i += Character.charCount(cp)
        }
        return false
    }

    fun scriptDisplayName(cp: Int): String {
        val script = runCatching { Character.UnicodeScript.of(cp) }.getOrNull()
        return when (script) {
            Character.UnicodeScript.HAN -> "CJK (Han)"
            Character.UnicodeScript.HIRAGANA -> "Japanese (Hiragana)"
            Character.UnicodeScript.KATAKANA -> "Japanese (Katakana)"
            Character.UnicodeScript.HANGUL -> "Korean (Hangul)"
            Character.UnicodeScript.BENGALI -> "Bengali"
            Character.UnicodeScript.DEVANAGARI -> "Devanagari"
            Character.UnicodeScript.ARABIC -> "Arabic"
            Character.UnicodeScript.LATIN -> "Latin"
            Character.UnicodeScript.GREEK -> "Greek"
            Character.UnicodeScript.CYRILLIC -> "Cyrillic"
            Character.UnicodeScript.TAMIL -> "Tamil"
            Character.UnicodeScript.TELUGU -> "Telugu"
            Character.UnicodeScript.KANNADA -> "Kannada"
            Character.UnicodeScript.MALAYALAM -> "Malayalam"
            Character.UnicodeScript.GUJARATI -> "Gujarati"
            Character.UnicodeScript.GURMUKHI -> "Gurmukhi"
            Character.UnicodeScript.THAI -> "Thai"
            Character.UnicodeScript.COMMON,
            Character.UnicodeScript.INHERITED,
            Character.UnicodeScript.UNKNOWN,
            null -> {
                val block = runCatching { Character.UnicodeBlock.of(cp)?.toString() }.getOrNull()
                block?.lowercase()?.replace('_', ' ')?.replaceFirstChar { it.uppercase() } ?: "Unicode Symbol"
            }
            else -> script.name.lowercase().replace('_', ' ').replaceFirstChar { it.uppercase() }
        }
    }

    fun existingFallbackFiles(): List<Pair<SystemFontCandidate, File>> {
        val found = mutableListOf<Pair<SystemFontCandidate, File>>()
        for (candidate in deviceFallbackCandidates) {
            for (path in candidate.paths) {
                val file = File(path)
                if (file.exists() && file.isFile && file.canRead()) {
                    found.add(candidate to file)
                    break
                }
            }
        }
        return found
    }
}
