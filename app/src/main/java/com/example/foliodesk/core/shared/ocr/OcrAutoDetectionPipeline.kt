package com.example.foliodesk.core.shared.ocr

import kotlin.math.abs

/**
 * Pure Kotlin automatic multilingual OCR detection, model selection planner,
 * and multi-pass spatial deduplication + reading-order merger.
 *
 * Shared across all target platforms (Android, iOS, Desktop, Web).
 */
object OcrAutoDetectionPipeline {

    const val MIN_OSD_SCRIPT_CONFIDENCE = 0.35f
    const val HIGH_OSD_SCRIPT_CONFIDENCE = 0.65f
    const val MIN_OSD_ORIENTATION_CONFIDENCE = 1.5f
    const val MAX_CONCURRENT_MODELS_PER_INIT = 3
    const val MAX_INSTALLED_PROBE_MODELS = 6

    /**
     * Determines whether bounded probing of locally installed models should run after OSD.
     * Crucially separates script reliability from orientation confidence: a confident upright
     * or 90-degree orientation never prevents script probing when script evidence is weak or
     * sub-regions disagree / are uncertain.
     */
    fun shouldTriggerInstalledModelProbing(
        osdDetections: List<OcrDetectedScript>,
        installedModelCodes: Set<String>,
        hadUncertainSubregion: Boolean,
        hadRegionScriptDisagreement: Boolean
    ): Boolean {
        val probeableInstalled = installedModelCodes.filterNot { it.equals("osd", ignoreCase = true) }
        if (probeableInstalled.isEmpty()) return false
        if (osdDetections.isEmpty()) return true
        val bestScriptConf = osdDetections.maxOfOrNull { it.confidence } ?: 0f
        if (bestScriptConf < HIGH_OSD_SCRIPT_CONFIDENCE) return true
        if (hadRegionScriptDisagreement) return true
        val distinctScripts = osdDetections.mapNotNull { OcrLanguageCatalog.findScript(it.scriptName)?.scriptName }.toSet()
        if (distinctScripts.size == 1 && hadUncertainSubregion) return true
        return false
    }

    /**
     * Merges script detections from OSD, Unicode script counts, and per-block text language
     * identification (e.g. ML Kit Language ID). Keeps all distinct scripts found across regions,
     * preserves specific language hints (such as `asm` vs `ben` on Bengali script) when available,
     * and prevents one dominant script from erasing a secondary script.
     */
    fun mergeScriptAndLanguageEvidence(
        osdScripts: List<OcrDetectedScript>,
        unicodeScripts: List<OcrDetectedScript>,
        languageIdScripts: List<OcrDetectedScript>
    ): List<OcrDetectedScript> {
        val all = osdScripts + unicodeScripts + languageIdScripts
        if (all.isEmpty()) return emptyList()

        val grouped = LinkedHashMap<String, MutableList<OcrDetectedScript>>()
        for (item in all) {
            val canonical = OcrLanguageCatalog.findScript(item.scriptName)?.scriptName ?: continue
            grouped.getOrPut(canonical) { mutableListOf() }.add(item.copy(scriptName = canonical))
        }

        return grouped.entries.map { (canonical, group) ->
            val bestOverall = group.maxBy { it.confidence }
            // Prefer an explicit language-ID or Unicode-distinctive suggestion (e.g. "asm" over generic "ben")
            val specificSuggestion = group
                .filter { !it.suggestedLanguageCode.isNullOrBlank() }
                .sortedWith(
                    compareByDescending<OcrDetectedScript> { it.suggestedLanguageCode == "asm" }
                        .thenByDescending { it.regionLabel.startsWith("langid") }
                        .thenByDescending { it.confidence }
                )
                .firstOrNull()
                ?.suggestedLanguageCode
            bestOverall.copy(
                scriptName = canonical,
                suggestedLanguageCode = specificSuggestion ?: bestOverall.suggestedLanguageCode
            )
        }.sortedByDescending { it.confidence }
    }

    /**
     * Structured result parsed from Tesseract OSD (`PSM_OSD_ONLY`) output.
     */
    data class OcrOsdResult(
        val orientationDegrees: Int = 0,
        val rotateDegrees: Int = 0,
        val orientationConfidence: Float = 0f,
        val detectedScript: OcrDetectedScript? = null
    ) {
        /**
         * Clockwise rotation (0, 90, 180, 270) recommended strictly when orientation confidence
         * meets [MIN_OSD_ORIENTATION_CONFIDENCE] so noisy OSD output never rotates upright pages.
         */
        val recommendedClockwiseRotation: Int
            get() {
                val norm = normalizeRightAngle(rotateDegrees)
                return if (norm != 0 && orientationConfidence >= MIN_OSD_ORIENTATION_CONFIDENCE) norm else 0
            }
    }

    fun normalizeRightAngle(degrees: Int): Int {
        val mod = ((degrees % 360) + 360) % 360
        return when {
            mod in 45..134 -> 90
            mod in 135..224 -> 180
            mod in 225..314 -> 270
            else -> 0
        }
    }

    /**
     * Parses Tesseract OSD text output (e.g. from `PSM_OSD_ONLY`) into orientation, clockwise
     * correction rotation (`Rotate:`), orientation confidence, and detected writing script.
     */
    fun parseTesseractOsdDetailed(
        osdText: String,
        regionLabel: String = "page"
    ): OcrOsdResult {
        if (osdText.isBlank()) return OcrOsdResult()
        var orientation = 0
        var explicitRotate: Int? = null
        var orientationConf = 0f
        var sawOrientationConf = false
        var scriptRaw: String? = null
        var scriptConf = 0f

        osdText.lineSequence().forEach { line ->
            val trimmed = line.trim()
            when {
                trimmed.startsWith("Orientation in degrees:", ignoreCase = true) -> {
                    orientation = trimmed.substringAfter(":").trim().toIntOrNull() ?: 0
                }
                trimmed.startsWith("Rotate:", ignoreCase = true) -> {
                    explicitRotate = trimmed.substringAfter(":").trim().toIntOrNull()
                }
                trimmed.startsWith("Orientation confidence:", ignoreCase = true) -> {
                    orientationConf = trimmed.substringAfter(":").trim().toFloatOrNull() ?: 0f
                    sawOrientationConf = true
                }
                trimmed.startsWith("Script:", ignoreCase = true) -> {
                    scriptRaw = trimmed.substringAfter(":").trim()
                }
                trimmed.startsWith("Script confidence:", ignoreCase = true) -> {
                    scriptConf = trimmed.substringAfter(":").trim().toFloatOrNull() ?: 0f
                }
            }
        }

        val normOrient = normalizeRightAngle(orientation)
        val normRotate = normalizeRightAngle(explicitRotate ?: ((360 - normOrient) % 360))
        val effectiveOrientConf = if (sawOrientationConf) {
            orientationConf
        } else if (normRotate != 0 && explicitRotate != null) {
            // Explicit Rotate provided without a confidence line (e.g. concise OSD fixture)
            MIN_OSD_ORIENTATION_CONFIDENCE
        } else {
            0f
        }

        val canonicalScript = scriptRaw?.let { OcrLanguageCatalog.findScript(it)?.scriptName }
        val detectedScript = if (canonicalScript != null) {
            // Tesseract OSD script confidence is unbounded positive (typically 0..20); map gently to [0..1]
            val normalizedConfidence = (scriptConf / (scriptConf + 2.5f)).coerceIn(0f, 1f)
            if (normalizedConfidence >= MIN_OSD_SCRIPT_CONFIDENCE || scriptConf >= 0.8f) {
                OcrDetectedScript(
                    scriptName = canonicalScript,
                    confidence = normalizedConfidence,
                    regionLabel = regionLabel
                )
            } else {
                null
            }
        } else {
            null
        }

        return OcrOsdResult(
            orientationDegrees = normOrient,
            rotateDegrees = normRotate,
            orientationConfidence = effectiveOrientConf,
            detectedScript = detectedScript
        )
    }

    /**
     * Backwards-compatible wrapper returning `(orientationDegrees, detectedScript)`.
     */
    fun parseTesseractOsdOutput(
        osdText: String,
        regionLabel: String = "page"
    ): Pair<Int, OcrDetectedScript?> {
        val detailed = parseTesseractOsdDetailed(osdText, regionLabel)
        return detailed.orientationDegrees to detailed.detectedScript
    }

    /**
     * Maps a normalized `[0..1]` bounding box detected on a recognition bitmap that was rotated
     * clockwise by [appliedClockwiseRotationDegrees] (`0`, `90`, `180`, `270`) back into the
     * original unrotated image's normalized `[0..1]` coordinate system.
     */
    fun remapBoundingBoxFromRotatedImage(
        box: OcrBoundingBox,
        appliedClockwiseRotationDegrees: Int
    ): OcrBoundingBox {
        val c = box.clamped()
        return when (normalizeRightAngle(appliedClockwiseRotationDegrees)) {
            90 -> OcrBoundingBox(
                left = c.top,
                top = 1f - c.right,
                right = c.bottom,
                bottom = 1f - c.left
            ).clamped()
            180 -> OcrBoundingBox(
                left = 1f - c.right,
                top = 1f - c.bottom,
                right = 1f - c.left,
                bottom = 1f - c.top
            ).clamped()
            270 -> OcrBoundingBox(
                left = 1f - c.bottom,
                top = c.left,
                right = 1f - c.top,
                bottom = c.right
            ).clamped()
            else -> c
        }
    }

    /**
     * Remaps a list of recognized words (including nested symbol boxes) from a clockwise-rotated
     * recognition image back into the original unrotated image's normalized `[0..1]` coordinate space.
     */
    fun remapWordsFromRotatedImage(
        words: List<OcrTextWord>,
        appliedClockwiseRotationDegrees: Int
    ): List<OcrTextWord> {
        val norm = normalizeRightAngle(appliedClockwiseRotationDegrees)
        if (norm == 0 || words.isEmpty()) return words
        return words.mapNotNull { w ->
            val mappedBox = remapBoundingBoxFromRotatedImage(w.boundingBox, norm)
            if (!mappedBox.isValid) return@mapNotNull null
            val mappedSymbols = w.symbols.mapNotNull { sym ->
                val sb = remapBoundingBoxFromRotatedImage(sym.boundingBox, norm)
                if (sb.isValid) sym.copy(boundingBox = sb) else null
            }
            w.copy(boundingBox = mappedBox, symbols = mappedSymbols)
        }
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
     * Preserves ALL detected unique scripts (no silent 4-script truncation!); safe memory limits
     * during native Tesseract initialization are enforced via [partitionModelsIntoSafeBatches].
     */
    fun planModelsForDetectedScripts(
        detectedScripts: List<OcrDetectedScript>,
        installedModelCodes: Set<String>,
        maxModelsPerPage: Int = Int.MAX_VALUE
    ): List<OcrModelDefinition> {
        if (detectedScripts.isEmpty()) return emptyList()

        // Deduplicate by canonical script name keeping highest confidence while preserving all distinct explicit language hints
        val bestByScript = LinkedHashMap<String, OcrDetectedScript>()
        val explicitHintsByScript = LinkedHashMap<String, MutableList<String>>()
        for (detected in detectedScripts.sortedByDescending { it.confidence }) {
            val canonical = OcrLanguageCatalog.findScript(detected.scriptName)?.scriptName ?: continue
            val hint = detected.suggestedLanguageCode?.takeIf { it.isNotBlank() }
            if (hint != null) {
                val hintList = explicitHintsByScript.getOrPut(canonical) { mutableListOf() }
                if (hintList.none { it.equals(hint, ignoreCase = true) }) {
                    hintList.add(hint)
                }
            }
            val existing = bestByScript[canonical]
            if (existing == null) {
                bestByScript[canonical] = detected.copy(scriptName = canonical)
            } else {
                val mergedLang = when {
                    existing.suggestedLanguageCode == "asm" || detected.suggestedLanguageCode == "asm" -> "asm"
                    !existing.suggestedLanguageCode.isNullOrBlank() -> existing.suggestedLanguageCode
                    else -> detected.suggestedLanguageCode
                }
                val bestConf = maxOf(existing.confidence, detected.confidence)
                bestByScript[canonical] = existing.copy(
                    confidence = bestConf,
                    suggestedLanguageCode = mergedLang
                )
            }
        }

        val planned = mutableListOf<OcrModelDefinition>()
        val installedLower = installedModelCodes.map { it.lowercase() }.toSet()
        val limit = maxModelsPerPage.coerceAtLeast(1)

        for (detected in bestByScript.values.take(limit)) {
            val installedExplicitModels = explicitHintsByScript[detected.scriptName]
                .orEmpty()
                .mapNotNull { OcrLanguageCatalog.findModel(it) }
                .filter { it.code.lowercase() in installedLower }
            if (installedExplicitModels.isNotEmpty()) {
                installedExplicitModels.forEach { model ->
                    if (planned.none { it.code == model.code }) {
                        planned.add(model)
                    }
                }
            } else {
                val chosen = OcrLanguageCatalog.selectPreferredModelForScript(
                    scriptName = detected.scriptName,
                    installedModelCodes = installedModelCodes
                )
                if (chosen != null && planned.none { it.code == chosen.code }) {
                    planned.add(chosen)
                }
            }
        }
        return planned
    }

    /**
     * Partitions a list of models into memory-safe sequential execution batches so documents with
     * 5+ detected scripts or 5+ manually selected languages are processed completely without
     * dropping models and without exhausting Tesseract native memory.
     */
    fun partitionModelsIntoSafeBatches(
        models: List<OcrModelDefinition>,
        maxConcurrentPerInit: Int = MAX_CONCURRENT_MODELS_PER_INIT
    ): List<List<OcrModelDefinition>> {
        val unique = models
            .filter { it.modelType != OcrModelType.OSD_SUPPORT }
            .distinctBy { it.code }
        if (unique.isEmpty()) return emptyList()
        val batchSize = maxConcurrentPerInit.coerceIn(1, 4)
        return unique.chunked(batchSize)
    }

    /**
     * Merges word lists from one or more recognition passes (e.g., multi-script batches or
     * colour-preprocessing variants on the same page/region).
     *
     * Text-aware deduplication guarantees:
     * - Matching or similar normalized tokens at overlapping locations collapse to the highest-quality
     *   detection.
     * - Distinct tokens with different text are NOT blindly suppressed by coarse box overlap alone.
     * - When [mergeVariantPasses] is true (merging preprocessing variants of the exact same raster
     *   bitmap), alternate readings of the exact same tight token box (`iou >= 0.62f`) keep the
     *   stronger higher-quality token while still preserving distinct nearby/coloured words recovered
     *   by enhanced passes.
     */
    fun deduplicateAndMergeWords(
        pageIndex: Int,
        passWordLists: List<List<OcrTextWord>>,
        detectedScripts: List<OcrDetectedScript> = emptyList(),
        appliedModelCodes: List<String> = emptyList(),
        mergeVariantPasses: Boolean = false,
        variantsAttempted: Int = 1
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
                isSpatialDuplicate(kept, candidate, mergeVariantPasses = mergeVariantPasses)
            }
            if (!overlapsExisting) {
                accepted.add(candidate)
            }
        }

        return buildStructuredResult(
            pageIndex = pageIndex,
            words = accepted,
            detectedScripts = detectedScripts,
            appliedModelCodes = appliedModelCodes,
            variantsAttempted = variantsAttempted
        )
    }

    private fun isSpatialDuplicate(
        kept: OcrTextWord,
        candidate: OcrTextWord,
        mergeVariantPasses: Boolean
    ): Boolean {
        val iou = kept.boundingBox.intersectionOverUnion(candidate.boundingBox)
        val inter = OcrMixedContentMerger.intersectionArea(kept.boundingBox, candidate.boundingBox)
        if (inter <= 0f) return false

        val candArea = OcrMixedContentMerger.boxArea(candidate.boundingBox).coerceAtLeast(1e-6f)
        val keptArea = OcrMixedContentMerger.boxArea(kept.boundingBox).coerceAtLeast(1e-6f)
        val candContained = inter / candArea
        val keptContained = inter / keptArea
        val similarText = OcrMixedContentMerger.tokensLookSimilar(kept.text, candidate.text)

        // 1. Same or similar normalized text occupying the same or contained region
        if (similarText && (iou >= 0.22f || candContained >= 0.60f || keptContained >= 0.72f)) {
            return true
        }

        // 2. Different text: NEVER discard purely on coarse overlap!
        //    Only suppress an alternate reading of the EXACT same tight glyph box:
        //    - During preprocessing-variant merge: tight same-word box (iou >= 0.62f) keeps the higher-quality variant.
        //    - Outside variant merge: only if nearly identical box (iou >= 0.78f) AND kept is clearly stronger
        //      (e.g., high-confidence real word vs garbled cross-script noise at the exact same coordinates).
        if (mergeVariantPasses && iou >= 0.62f) {
            return true
        }
        if (iou >= 0.78f && (wordQualityScore(kept) - wordQualityScore(candidate)) >= 18f) {
            return true
        }
        return false
    }

    internal fun wordQualityScore(word: OcrTextWord): Float {
        val baseConf = (word.confidence ?: 50f).coerceIn(0f, 100f)
        val len = word.text.length
        val letterOrDigitRatio = if (len > 0) {
            word.text.count { Character.isLetterOrDigit(it) }.toFloat() / len.toFloat()
        } else 0f
        val hasValidScriptChar = word.text.any { ch -> classifyCodePointScript(ch.code) != null }
        val scriptBonus = if (hasValidScriptChar) 6f else 0f
        val lengthBonus = (len.coerceAtMost(8)) * 0.6f
        return baseConf + letterOrDigitRatio * 12f + scriptBonus + lengthBonus
    }

    fun buildStructuredResult(
        pageIndex: Int,
        words: List<OcrTextWord>,
        fallbackFullText: String = "",
        detectedScripts: List<OcrDetectedScript> = emptyList(),
        appliedModelCodes: List<String> = emptyList(),
        variantsAttempted: Int = 1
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
                appliedModelCodes = appliedModelCodes,
                variantsAttempted = variantsAttempted
            )
        }

        val blockGroups = OcrMixedContentMerger.buildReadingOrderBlocks(validWords)
        val orderedWords = mutableListOf<OcrTextWord>()
        val lines = mutableListOf<OcrTextLine>()
        val blocks = mutableListOf<OcrTextBlock>()
        val fullTextBuilder = StringBuilder()

        var globalLineIdx = 0
        blockGroups.forEachIndexed { blockIdx, blockWords ->
            val blockLinesRaw = OcrMixedContentMerger.buildSingleColumnLinesFromWords(blockWords)
            val reindexedLines = blockLinesRaw.map { line ->
                val idx = globalLineIdx++
                val reindexedWords = line.words.map { it.copy(lineIndex = idx) }
                orderedWords.addAll(reindexedWords)
                if (idx > 0) fullTextBuilder.append('\n')
                fullTextBuilder.append(line.text)
                line.copy(lineIndex = idx, words = reindexedWords)
            }
            lines.addAll(reindexedLines)
            val blockBox = OcrBoundingBox.merge(reindexedLines.map { it.boundingBox })
            if (blockBox != null) {
                blocks.add(
                    OcrTextBlock(
                        blockIndex = blockIdx,
                        boundingBox = blockBox,
                        lines = reindexedLines
                    )
                )
            }
        }

        val confidences = orderedWords.mapNotNull { it.confidence }
        val avgConfidence = if (confidences.isNotEmpty()) confidences.average().toFloat() else null

        return OcrPageResult(
            pageIndex = pageIndex,
            fullText = fullTextBuilder.toString(),
            words = orderedWords,
            lines = lines,
            blocks = blocks,
            averageConfidence = avgConfidence,
            source = OcrTextSource.OCR,
            detectedScripts = detectedScripts,
            appliedModelCodes = appliedModelCodes,
            variantsAttempted = variantsAttempted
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
