package com.example.foliodesk.core.shared.ocr

/**
 * Pure Kotlin contract for offline text-level language identification (e.g. Google ML Kit
 * Language Identification on Android) used strictly as a per-block text complement to
 * Tesseract OSD + Unicode script analysis.
 *
 * Never replaces Tesseract for OCR recognition; never requires network access.
 */
data class IdentifiedLanguageCandidate(
    val bcp47Tag: String,
    val confidence: Float,
    val mappedTesseractCode: String? = null,
    val mappedScriptName: String? = null
)

data class TextBlockLanguageReport(
    val blockIndex: Int,
    val sampleLetterCount: Int,
    val filteredReason: String? = null,
    val candidates: List<IdentifiedLanguageCandidate> = emptyList(),
    val chosenTesseractCode: String? = null,
    val chosenScriptName: String? = null
)

data class TextLanguageAnalysisSummary(
    val detectedScripts: List<OcrDetectedScript>,
    val blockReports: List<TextBlockLanguageReport>,
    val identifierName: String
)

interface TextLanguageIdentifier {
    val identifierName: String
    val isAvailableOffline: Boolean

    /**
     * Returns ranked language candidates for a single independent text block,
     * sorted descending by confidence in [0f..1f].
     */
    suspend fun identifyPossibleLanguages(textBlock: String): List<IdentifiedLanguageCandidate>
}

object UnavailableTextLanguageIdentifier : TextLanguageIdentifier {
    override val identifierName: String = "Unavailable"
    override val isAvailableOffline: Boolean = false

    override suspend fun identifyPossibleLanguages(textBlock: String): List<IdentifiedLanguageCandidate> =
        emptyList()
}

/**
 * Splits text into independent per-block samples, filters short/noisy/URL/numeric strings,
 * validates script consistency, maps BCP-47 tags to [OcrLanguageCatalog] Tesseract codes,
 * and preserves Assamese (`as`/`asm`) vs Bengali (`bn`/`ben`) without cross-script misclassification.
 */
object OcrTextLanguageAnalyzer {

    const val MIN_LETTERS_FOR_LANGUAGE_ID = 12
    const val DEFAULT_MIN_CONFIDENCE = 0.50f
    const val MAX_BLOCKS_PER_ANALYSIS = 16

    private val urlRegex = Regex("""https?://\S+|www\.\S+""", RegexOption.IGNORE_CASE)
    private val emailRegex = Regex("""\b[\w.%+-]+@[\w.-]+\.[A-Za-z]{2,}\b""")

    private val bcp47ToTesseract: Map<String, String> = mapOf(
        // Latin script languages
        "af" to "afr",
        "sq" to "sqi",
        "az" to "aze",
        "eu" to "eus",
        "bs" to "bos",
        "br" to "bre",
        "ca" to "cat",
        "ceb" to "ceb",
        "co" to "cos",
        "hr" to "hrv",
        "cs" to "ces",
        "da" to "dan",
        "nl" to "nld",
        "en" to "eng",
        "eo" to "epo",
        "et" to "est",
        "fo" to "fao",
        "fil" to "fil",
        "tl" to "fil",
        "fi" to "fin",
        "fr" to "fra",
        "gl" to "glg",
        "de" to "deu",
        "ht" to "hat",
        "hu" to "hun",
        "is" to "isl",
        "id" to "ind",
        "ga" to "gle",
        "it" to "ita",
        "jv" to "jav",
        "ku" to "kmr",
        "la" to "lat",
        "lv" to "lav",
        "lt" to "lit",
        "lb" to "ltz",
        "ms" to "msa",
        "mt" to "mlt",
        "mi" to "mri",
        "no" to "nor",
        "nb" to "nor",
        "nn" to "nor",
        "oc" to "oci",
        "pl" to "pol",
        "pt" to "por",
        "qu" to "que",
        "ro" to "ron",
        "gd" to "gla",
        "sr-latn" to "srp_latn",
        "sk" to "slk",
        "sl" to "slv",
        "es" to "spa",
        "su" to "sun",
        "sw" to "swa",
        "sv" to "swe",
        "to" to "ton",
        "tr" to "tur",
        "uz" to "uzb",
        "vi" to "vie",
        "cy" to "cym",
        "fy" to "fry",
        "yo" to "yor",

        // South Asian scripts (explicit Bengali vs Assamese separation; never route Bengali -> Devanagari)
        "bn" to "ben",
        "as" to "asm",
        "hi" to "hin",
        "mr" to "mar",
        "ne" to "nep",
        "sa" to "san",
        "gu" to "guj",
        "pa" to "pan",
        "or" to "ori",
        "ta" to "tam",
        "te" to "tel",
        "kn" to "kan",
        "ml" to "mal",
        "si" to "sin",
        "ur" to "urd",
        "sd" to "snd",

        // Cyrillic script languages
        "az-cyrl" to "aze_cyrl",
        "be" to "bel",
        "bg" to "bul",
        "kk" to "kaz",
        "ky" to "kir",
        "mk" to "mkd",
        "mn" to "mon",
        "ru" to "rus",
        "sr" to "srp",
        "tg" to "tgk",
        "tt" to "tat",
        "uk" to "ukr",
        "uz-cyrl" to "uzb_cyrl",

        // Arabic / Hebrew / Middle East scripts
        "ar" to "ara",
        "fa" to "fas",
        "ps" to "pus",
        "ug" to "uig",
        "he" to "heb",
        "iw" to "heb",
        "yi" to "yid",
        "dv" to "div",
        "syr" to "syr",

        // East & Southeast Asian scripts
        "zh" to "chi_sim",
        "zh-hans" to "chi_sim",
        "zh-cn" to "chi_sim",
        "zh-sg" to "chi_sim",
        "zh-hant" to "chi_tra",
        "zh-tw" to "chi_tra",
        "zh-hk" to "chi_tra",
        "ja" to "jpn",
        "ko" to "kor",
        "th" to "tha",
        "lo" to "lao",
        "my" to "mya",
        "km" to "khm",
        "bo" to "bod",
        "dz" to "dzo",

        // Other scripts
        "el" to "ell",
        "hy" to "hye",
        "ka" to "kat",
        "am" to "amh",
        "ti" to "tir",
        "chr" to "chr",
        "iu" to "iku"
    )

    /**
     * Maps a BCP-47 language tag (e.g. `"en"`, `"bn"`, `"as"`, `"hi"`, `"zh-Hant"`, `"sr-Latn"`)
     * to a verified [OcrLanguageCatalog] Tesseract language code, or `null` for `"und"` / unmapped tags.
     */
    fun mapBcp47ToTesseractCode(bcp47Tag: String): String? {
        val normalized = bcp47Tag.trim().lowercase().replace('_', '-')
        if (normalized.isEmpty() || normalized == "und" || normalized == "unknown") return null
        // Reject romanized pseudo-tags such as "hi-latn", "bn-latn", "ru-latn" unless explicitly mapped
        if (normalized.endsWith("-latn") && normalized != "sr-latn") return null

        bcp47ToTesseract[normalized]?.let { code ->
            return code.takeIf { OcrLanguageCatalog.findLanguage(it) != null }
        }
        val primary = normalized.substringBefore('-')
        if (primary == "und") return null
        val mapped = bcp47ToTesseract[primary] ?: return null
        return mapped.takeIf { OcrLanguageCatalog.findLanguage(it) != null }
    }

    /**
     * Splits text into independent per-block segments (separated by blank lines or major script
     * transitions across lines) so multilingual pages are NEVER concatenated into one mixed sample.
     */
    fun splitIndependentTextBlocks(rawText: String): List<String> {
        if (rawText.isBlank()) return emptyList()
        val rawParagraphs = rawText
            .replace("\r\n", "\n")
            .split(Regex("\n\\s*\n+"))
            .map { it.trim() }
            .filter { it.isNotEmpty() }

        val blocks = mutableListOf<String>()
        for (paragraph in rawParagraphs) {
            val lines = paragraph.lines().map { it.trim() }.filter { it.isNotEmpty() }
            if (lines.size <= 1) {
                blocks.add(paragraph)
                continue
            }
            var currentGroup = StringBuilder()
            var currentDominantScript: String? = null
            for (line in lines) {
                val lineScript = dominantUnicodeScriptOf(line)
                if (currentGroup.isNotEmpty() &&
                    currentDominantScript != null &&
                    lineScript != null &&
                    lineScript != currentDominantScript
                ) {
                    blocks.add(currentGroup.toString().trim())
                    currentGroup = StringBuilder(line)
                    currentDominantScript = lineScript
                } else {
                    if (currentGroup.isNotEmpty()) currentGroup.append('\n')
                    currentGroup.append(line)
                    if (currentDominantScript == null) currentDominantScript = lineScript
                }
            }
            if (currentGroup.isNotEmpty()) {
                blocks.add(currentGroup.toString().trim())
            }
        }
        return blocks.take(MAX_BLOCKS_PER_ANALYSIS)
    }

    /**
     * Cleans URLs/emails and decides whether a block has enough genuine alphabetic text for
     * reliable text-level language identification.
     */
    fun sanitizeAndValidateBlock(rawBlock: String): Pair<String, String?> {
        val trimmed = rawBlock.trim()
        if (trimmed.isEmpty()) return "" to "empty_block"

        val stripped = emailRegex.replace(urlRegex.replace(trimmed, " "), " ")
            .replace(Regex("\\s+"), " ")
            .trim()
        if (stripped.isEmpty()) return "" to "url_or_email_only"

        var letterCount = 0
        var digitCount = 0
        var nonSpaceCount = 0
        var i = 0
        while (i < stripped.length) {
            val cp = stripped.codePointAt(i)
            i += Character.charCount(cp)
            if (!Character.isWhitespace(cp)) {
                nonSpaceCount++
                when {
                    Character.isLetter(cp) -> letterCount++
                    Character.isDigit(cp) -> digitCount++
                }
            }
        }

        if (letterCount == 0 && digitCount > 0) return "" to "numeric_only"
        if (letterCount == 0) return "" to "punctuation_or_symbols_only"
        if (letterCount < MIN_LETTERS_FOR_LANGUAGE_ID) return "" to "too_short_$letterCount"
        val letterRatio = letterCount.toFloat() / nonSpaceCount.coerceAtLeast(1).toFloat()
        if (letterRatio < 0.45f) return "" to "low_letter_ratio"

        return stripped.take(800) to null
    }

    /**
     * Runs per-block language identification via [identifier] without concatenating separate blocks.
     * Validates each ML Kit candidate against the actual Unicode script present in the block so
     * cross-script misclassifications (e.g. Bengali routed to Devanagari) are impossible.
     */
    suspend fun analyzeBlocks(
        blocks: List<String>,
        identifier: TextLanguageIdentifier,
        regionLabelPrefix: String = "langid",
        minConfidence: Float = DEFAULT_MIN_CONFIDENCE
    ): TextLanguageAnalysisSummary {
        if (blocks.isEmpty() || !identifier.isAvailableOffline) {
            return TextLanguageAnalysisSummary(
                detectedScripts = emptyList(),
                blockReports = emptyList(),
                identifierName = identifier.identifierName
            )
        }

        val reports = mutableListOf<TextBlockLanguageReport>()
        val detections = mutableListOf<OcrDetectedScript>()

        blocks.take(MAX_BLOCKS_PER_ANALYSIS).forEachIndexed { idx, rawBlock ->
            val (cleaned, skipReason) = sanitizeAndValidateBlock(rawBlock)
            val letterCount = cleaned.count { Character.isLetter(it) }
            if (skipReason != null) {
                reports.add(
                    TextBlockLanguageReport(
                        blockIndex = idx,
                        sampleLetterCount = letterCount,
                        filteredReason = skipReason
                    )
                )
                return@forEachIndexed
            }

            val unicodeScriptsInBlock = OcrAutoDetectionPipeline.detectScriptsFromUnicodeText(
                text = cleaned,
                regionLabel = "${regionLabelPrefix}_b${idx}_unicode"
            )
            val blockAllowedScripts = unicodeScriptsInBlock.map { it.scriptName.lowercase() }.toSet()
            val hasAssameseDistinctiveChars = containsAssameseDistinctiveChars(cleaned)

            val rawCandidates = runCatching {
                identifier.identifyPossibleLanguages(cleaned)
            }.getOrDefault(emptyList())

            val mappedCandidates = rawCandidates.map { cand ->
                val tessCode = mapBcp47ToTesseractCode(cand.bcp47Tag)
                val langDef = tessCode?.let { OcrLanguageCatalog.findLanguage(it) }
                cand.copy(
                    mappedTesseractCode = langDef?.tessCode,
                    mappedScriptName = langDef?.scriptName
                )
            }

            val bestValid = mappedCandidates
                .filter { cand ->
                    cand.confidence >= minConfidence &&
                        cand.mappedTesseractCode != null &&
                        cand.mappedScriptName != null &&
                        isScriptConsistentWithBlock(cand.mappedScriptName, blockAllowedScripts)
                }
                .maxByOrNull { it.confidence }

            if (bestValid == null) {
                val reason = when {
                    rawCandidates.isEmpty() -> "no_candidates"
                    rawCandidates.all { it.bcp47Tag.equals("und", ignoreCase = true) } -> "undetermined"
                    rawCandidates.all { it.confidence < minConfidence } -> "below_confidence_threshold"
                    mappedCandidates.all { it.mappedTesseractCode == null } -> "unmapped_bcp47"
                    else -> "script_mismatch_rejected"
                }
                reports.add(
                    TextBlockLanguageReport(
                        blockIndex = idx,
                        sampleLetterCount = letterCount,
                        filteredReason = reason,
                        candidates = mappedCandidates
                    )
                )
                return@forEachIndexed
            }

            // Preserve Assamese when distinctive Assamese letters (ৰ, ৱ) are present in Bengali-script block
            val finalCode = if (bestValid.mappedScriptName == "Bengali" && hasAssameseDistinctiveChars) {
                "asm"
            } else {
                bestValid.mappedTesseractCode!!
            }
            val finalScript = bestValid.mappedScriptName!!

            reports.add(
                TextBlockLanguageReport(
                    blockIndex = idx,
                    sampleLetterCount = letterCount,
                    filteredReason = null,
                    candidates = mappedCandidates,
                    chosenTesseractCode = finalCode,
                    chosenScriptName = finalScript
                )
            )
            detections.add(
                OcrDetectedScript(
                    scriptName = finalScript,
                    confidence = bestValid.confidence.coerceIn(0.50f, 0.99f),
                    suggestedLanguageCode = finalCode,
                    regionLabel = "${regionLabelPrefix}_b$idx"
                )
            )
        }

        return TextLanguageAnalysisSummary(
            detectedScripts = detections,
            blockReports = reports,
            identifierName = identifier.identifierName
        )
    }

    private fun isScriptConsistentWithBlock(
        candidateScriptName: String,
        blockUnicodeScriptsLower: Set<String>
    ): Boolean {
        if (blockUnicodeScriptsLower.isEmpty()) return true
        val norm = candidateScriptName.lowercase()
        if (norm in blockUnicodeScriptsLower) return true
        // Allow Vietnamese (Latin + diacritics) when block is classified as Latin or Vietnamese
        if (norm == "vietnamese" && "latin" in blockUnicodeScriptsLower) return true
        if (norm == "latin" && "vietnamese" in blockUnicodeScriptsLower) return true
        // Allow HanT when Unicode scanner counted HanS (Shared CJK Unified Ideographs block)
        if (norm == "hant" && "hans" in blockUnicodeScriptsLower) return true
        if (norm == "hans" && "hant" in blockUnicodeScriptsLower) return true
        return false
    }

    private fun dominantUnicodeScriptOf(line: String): String? {
        val counts = HashMap<String, Int>()
        var i = 0
        while (i < line.length) {
            val cp = line.codePointAt(i)
            i += Character.charCount(cp)
            val script = OcrAutoDetectionPipeline.classifyCodePointScript(cp) ?: continue
            counts[script] = (counts[script] ?: 0) + 1
        }
        return counts.maxByOrNull { it.value }?.key
    }

    fun containsAssameseDistinctiveChars(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (cp == 0x09F0 || cp == 0x09F1) return true // ৰ, ৱ
        }
        return false
    }
}
