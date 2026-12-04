package com.example.foliodesk.core.shared.ocr

import kotlin.math.abs

/**
 * Pure Kotlin automatic multilingual OCR detection, model selection planner,
 * and multi-pass spatial deduplication + reading-order merger.
 *
 * Shared across all target platforms (Android, iOS, Desktop, Web).
 */
object OcrAutoDetectionPipeline {

    private const val MIN_OSD_SCRIPT_CONFIDENCE = 0.35f
    private const val OVERLAP_IOU_THRESHOLD = 0.45f

    /**
     * Parses Tesseract OSD text output (e.g. from `PSM_OSD_ONLY`) into detected script & orientation.
     * Example Tesseract OSD format:
     * ```
     * Page number: 0
     * Orientation in degrees: 0
     * Rotate: 0
     * Orientation confidence: 12.34
     * Script: Bengali
     * Script confidence: 8.91
     * ```
     */
    fun parseTesseractOsdOutput(
        osdText: String,
        regionLabel: String = "page"
    ): Pair<Int, OcrDetectedScript?> {
        if (osdText.isBlank()) return 0 to null
        var orientation = 0
        var scriptRaw: String? = null
        var scriptConf = 0f

        osdText.lineSequence().forEach { line ->
            val trimmed = line.trim()
            when {
                trimmed.startsWith("Orientation in degrees:", ignoreCase = true) -> {
                    orientation = trimmed.substringAfter(":").trim().toIntOrNull() ?: 0
                }
                trimmed.startsWith("Script:", ignoreCase = true) -> {
                    scriptRaw = trimmed.substringAfter(":").trim()
                }
                trimmed.startsWith("Script confidence:", ignoreCase = true) -> {
                    scriptConf = trimmed.substringAfter(":").trim().toFloatOrNull() ?: 0f
                }
            }
        }

        val canonicalScript = scriptRaw?.let { OcrLanguageCatalog.findScript(it)?.scriptName }
            ?: return orientation to null

        // Tesseract OSD script confidence is unbounded positive (typically 0..20); map gently to [0..1]
        val normalizedConfidence = (scriptConf / (scriptConf + 2.5f)).coerceIn(0f, 1f)
        if (normalizedConfidence < MIN_OSD_SCRIPT_CONFIDENCE && scriptConf < 0.8f) {
            return orientation to null
        }

        return orientation to OcrDetectedScript(
            scriptName = canonicalScript,
            confidence = normalizedConfidence,
            regionLabel = regionLabel
        )
    }

    /**
     * Classifies Unicode text (from embedded PDF text or probe passes) into ranked [OcrDetectedScript]s.
     * Handles mixed-script pages cleanly (e.g., English + Bengali, English + Hindi, Arabic + Latin,
     * Japanese + Latin, Chinese + English, etc.) without collapsing everything into a single script.
     */
    fun detectScriptsFromUnicodeText(
        text: String,
        regionLabel: String = "text"
    ): List<OcrDetectedScript> {
        if (text.isBlank()) return emptyList()

        val counts = LinkedHashMap<String, Int>()
        var totalScriptChars = 0
        var hasHiraganaOrKatakana = false
        var hasCjkIdeographs = false
        var hasVietnameseDiacritics = false
        var hasAssameseSpecificChars = false

        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            val script = classifyCodePointScript(cp) ?: continue
            counts[script] = (counts[script] ?: 0) + 1
            totalScriptChars++

            when {
                cp in 0x3040..0x30FF || cp in 0x31F0..0x31FF -> hasHiraganaOrKatakana = true
                cp in 0x4E00..0x9FFF || cp in 0x3400..0x4DBF -> hasCjkIdeographs = true
                cp == 0x09F0 || cp == 0x09F1 -> hasAssameseSpecificChars = true // ৰ, ৱ
                cp in 0x1EA0..0x1EF9 || cp == 0x0110 || cp == 0x0111 -> hasVietnameseDiacritics = true
            }
        }

        if (totalScriptChars < 2) return emptyList()

        // If Hiragana/Katakana are present alongside Kanji (HanS), treat HanS chars as Japanese
        if (hasHiraganaOrKatakana && hasCjkIdeographs) {
            val hanCount = counts.remove("HanS") ?: 0
            counts["Japanese"] = (counts["Japanese"] ?: 0) + hanCount
        }
        // If Vietnamese-specific diacritics appear inside Latin text, upgrade script to Vietnamese
        if (hasVietnameseDiacritics && (counts["Latin"] ?: 0) > 0) {
            val latinCount = counts["Latin"] ?: 0
            if (latinCount >= 4) {
                counts["Vietnamese"] = (counts["Vietnamese"] ?: 0) + latinCount
                counts.remove("Latin")
            }
        }

        return counts.entries
            .filter { (_, count) ->
                val ratio = count.toFloat() / totalScriptChars.toFloat()
                count >= 2 && (ratio >= 0.08f || count >= 5)
            }
            .sortedByDescending { it.value }
            .map { (scriptName, count) ->
                val ratio = (count.toFloat() / totalScriptChars.toFloat()).coerceIn(0f, 1f)
                val confidence = (0.55f + ratio * 0.45f).coerceIn(0.55f, 0.99f)
                val suggestedLang = when {
                    scriptName == "Bengali" && hasAssameseSpecificChars -> "asm"
                    scriptName == "Bengali" -> "ben"
                    scriptName == "Devanagari" -> "hin"
                    scriptName == "Gujarati" -> "guj"
                    scriptName == "Gurmukhi" -> "pan"
                    scriptName == "Arabic" -> "ara"
                    scriptName == "HanS" -> "chi_sim"
                    scriptName == "Japanese" -> "jpn"
                    scriptName == "Hangul" -> "kor"
                    else -> null
                }
                OcrDetectedScript(
                    scriptName = scriptName,
                    confidence = confidence,
                    suggestedLanguageCode = suggestedLang,
                    regionLabel = regionLabel
                )
            }
    }

    /**
     * Plans the minimal set of OCR models required for a set of detected scripts.
     * Preserves mixed scripts on the same page (capped to a safe maximum of 4 concurrent models
     * per page to prevent Tesseract memory exhaustion) and reuses already-installed models whenever
     * they cover a detected script.
     */
    fun planModelsForDetectedScripts(
        detectedScripts: List<OcrDetectedScript>,
        installedModelCodes: Set<String>,
        maxModelsPerPage: Int = 4
    ): List<OcrModelDefinition> {
        if (detectedScripts.isEmpty()) return emptyList()

        // Deduplicate by canonical script name keeping highest confidence
        val bestByScript = LinkedHashMap<String, OcrDetectedScript>()
        for (detected in detectedScripts.sortedByDescending { it.confidence }) {
            val canonical = OcrLanguageCatalog.findScript(detected.scriptName)?.scriptName ?: continue
            val existing = bestByScript[canonical]
            if (existing == null || detected.confidence > existing.confidence) {
                bestByScript[canonical] = detected.copy(scriptName = canonical)
            }
        }

        val planned = mutableListOf<OcrModelDefinition>()
        val installedLower = installedModelCodes.map { it.lowercase() }.toSet()

        for (detected in bestByScript.values.take(maxModelsPerPage)) {
            val suggestedLang = detected.suggestedLanguageCode?.let { OcrLanguageCatalog.findModel(it) }
            val chosen = if (suggestedLang != null && suggestedLang.code.lowercase() in installedLower) {
                suggestedLang
            } else {
                OcrLanguageCatalog.selectPreferredModelForScript(
                    scriptName = detected.scriptName,
                    installedModelCodes = installedModelCodes
                )
            }
            if (chosen != null && planned.none { it.code == chosen.code }) {
                planned.add(chosen)
            }
        }
        return planned
    }

    /**
     * Merges word lists from one or more recognition passes (e.g., multi-script passes on the same page),
     * deduplicating spatially overlapping detections by keeping the higher-confidence word (preferring
     * native non-garbled script tokens), then rebuilding lines and blocks in visual reading order.
     */
    fun deduplicateAndMergeWords(
        pageIndex: Int,
        passWordLists: List<List<OcrTextWord>>,
        detectedScripts: List<OcrDetectedScript> = emptyList(),
        appliedModelCodes: List<String> = emptyList()
    ): OcrPageResult {
        val candidates = passWordLists
            .flatten()
            .filter { it.text.isNotBlank() && it.boundingBox.isValid }
            .sortedWith(
                compareByDescending<OcrTextWord> { wordQualityScore(it) }
                    .thenBy { it.boundingBox.top }
                    .thenBy { it.boundingBox.left }
            )

        val accepted = mutableListOf<OcrTextWord>()
        for (candidate in candidates) {
            val overlapsExisting = accepted.any { kept ->
                isSpatialDuplicate(kept, candidate)
            }
            if (!overlapsExisting) {
                accepted.add(candidate)
            }
        }

        return buildStructuredResult(
            pageIndex = pageIndex,
            words = accepted,
            detectedScripts = detectedScripts,
            appliedModelCodes = appliedModelCodes
        )
    }

    private fun isSpatialDuplicate(a: OcrTextWord, b: OcrTextWord): Boolean {
        val iou = a.boundingBox.intersectionOverUnion(b.boundingBox)
        if (iou >= OVERLAP_IOU_THRESHOLD) return true
        // Also catch identical text with nearly identical centers
        if (a.text.equals(b.text, ignoreCase = true) && iou >= 0.25f) return true
        return false
    }

    private fun wordQualityScore(word: OcrTextWord): Float {
        val baseConf = (word.confidence ?: 50f).coerceIn(0f, 100f)
        val letterOrDigitRatio = if (word.text.isNotEmpty()) {
            word.text.count { it.isLetterOrDigit() }.toFloat() / word.text.length.toFloat()
        } else 0f
        return baseConf + letterOrDigitRatio * 10f
    }

    fun buildStructuredResult(
        pageIndex: Int,
        words: List<OcrTextWord>,
        fallbackFullText: String = "",
        detectedScripts: List<OcrDetectedScript> = emptyList(),
        appliedModelCodes: List<String> = emptyList()
    ): OcrPageResult {
        val validWords = words.filter { it.text.isNotBlank() && it.boundingBox.isValid }
        if (validWords.isEmpty()) {
            return OcrPageResult(
                pageIndex = pageIndex,
                fullText = fallbackFullText.trim(),
                words = emptyList(),
                lines = emptyList(),
                blocks = emptyList(),
                averageConfidence = null,
                source = OcrTextSource.OCR,
                detectedScripts = detectedScripts,
                appliedModelCodes = appliedModelCodes
            )
        }

        val sortedByY = validWords.sortedWith(
            compareBy<OcrTextWord> { it.boundingBox.top }.thenBy { it.boundingBox.left }
        )
        val lineBuckets = mutableListOf<MutableList<OcrTextWord>>()
        for (word in sortedByY) {
            val targetLine = lineBuckets.firstOrNull { bucket ->
                val ref = bucket.first().boundingBox
                val avgH = ((ref.height + word.boundingBox.height) / 2f).coerceAtLeast(0.008f)
                abs(ref.centerY - word.boundingBox.centerY) <= avgH * 0.65f
            }
            if (targetLine != null) {
                targetLine.add(word)
            } else {
                lineBuckets.add(mutableListOf(word))
            }
        }

        lineBuckets.sortBy { bucket -> bucket.minOf { it.boundingBox.top } }

        val orderedWords = mutableListOf<OcrTextWord>()
        val lines = mutableListOf<OcrTextLine>()
        val fullTextBuilder = StringBuilder()

        lineBuckets.forEachIndexed { lineIdx, bucket ->
            val sortedLine = bucket.sortedBy { it.boundingBox.left }
                .map { it.copy(lineIndex = lineIdx) }
            orderedWords.addAll(sortedLine)
            val lineText = sortedLine.joinToString(" ") { it.text }
            if (lineIdx > 0) fullTextBuilder.append('\n')
            fullTextBuilder.append(lineText)
            val lineBox = OcrBoundingBox.merge(sortedLine.map { it.boundingBox })
                ?: sortedLine.first().boundingBox
            lines.add(
                OcrTextLine(
                    lineIndex = lineIdx,
                    text = lineText,
                    boundingBox = lineBox,
                    words = sortedLine
                )
            )
        }

        val confidences = orderedWords.mapNotNull { it.confidence }
        val avgConfidence = if (confidences.isNotEmpty()) confidences.average().toFloat() else null
        val blockBox = OcrBoundingBox.merge(lines.map { it.boundingBox })
        val blocks = if (blockBox != null) {
            listOf(OcrTextBlock(blockIndex = 0, boundingBox = blockBox, lines = lines))
        } else {
            emptyList()
        }

        return OcrPageResult(
            pageIndex = pageIndex,
            fullText = fullTextBuilder.toString(),
            words = orderedWords,
            lines = lines,
            blocks = blocks,
            averageConfidence = avgConfidence,
            source = OcrTextSource.OCR,
            detectedScripts = detectedScripts,
            appliedModelCodes = appliedModelCodes
        )
    }

    /**
     * Maps a Unicode code point to its canonical `tessdata_fast` script name, or `null`
     * for script-neutral characters (digits, ASCII punctuation, whitespace).
     */
    fun classifyCodePointScript(cp: Int): String? = when (cp) {
        in 0x0041..0x005A, in 0x0061..0x007A,
        in 0x00C0..0x00D6, in 0x00D8..0x00F6, in 0x00F8..0x024F,
        in 0x1E00..0x1EFF -> "Latin"
        in 0x0370..0x03FF, in 0x1F00..0x1FFF -> "Greek"
        in 0x0400..0x052F -> "Cyrillic"
        in 0x0530..0x058F -> "Armenian"
        in 0x0590..0x05FF -> "Hebrew"
        in 0x0600..0x06FF, in 0x0750..0x077F, in 0x08A0..0x08FF,
        in 0xFB50..0xFDFF, in 0xFE70..0xFEFF -> "Arabic"
        in 0x0700..0x074F -> "Syriac"
        in 0x0780..0x07BF -> "Thaana"
        in 0x0900..0x097F, in 0xA8E0..0xA8FF -> "Devanagari"
        in 0x0980..0x09FF -> "Bengali"
        in 0x0A00..0x0A7F -> "Gurmukhi"
        in 0x0A80..0x0AFF -> "Gujarati"
        in 0x0B00..0x0B7F -> "Oriya"
        in 0x0B80..0x0BFF -> "Tamil"
        in 0x0C00..0x0C7F -> "Telugu"
        in 0x0C80..0x0CFF -> "Kannada"
        in 0x0D00..0x0D7F -> "Malayalam"
        in 0x0D80..0x0DFF -> "Sinhala"
        in 0x0E00..0x0E7F -> "Thai"
        in 0x0E80..0x0EFF -> "Lao"
        in 0x0F00..0x0FFF -> "Tibetan"
        in 0x1000..0x109F -> "Myanmar"
        in 0x10A0..0x10FF -> "Georgian"
        in 0x1100..0x11FF, in 0x3130..0x318F, in 0xAC00..0xD7AF -> "Hangul"
        in 0x1200..0x137F -> "Ethiopic"
        in 0x13A0..0x13FF -> "Cherokee"
        in 0x1400..0x167F -> "Canadian_Aboriginal"
        in 0x1780..0x17FF -> "Khmer"
        in 0x3040..0x30FF, in 0x31F0..0x31FF -> "Japanese"
        in 0x3400..0x4DBF, in 0x4E00..0x9FFF -> "HanS"
        else -> null
    }
}
