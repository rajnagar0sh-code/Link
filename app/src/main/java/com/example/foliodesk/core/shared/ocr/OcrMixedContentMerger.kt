package com.example.foliodesk.core.shared.ocr

import java.text.Normalizer
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Origin of a candidate non-searchable region selected for OCR on a PDF page.
 */
enum class OcrRegionSourceType {
    EMBEDDED_IMAGE,
    FORM_XOBJECT_IMAGE,
    VISUAL_INK_HEURISTIC,
    FULL_PAGE_FALLBACK
}

/**
 * Classification of a PDF page's text vs image composition before OCR execution.
 */
enum class OcrPageContentClassification {
    /** Page contains meaningful embedded digital text and no candidate non-searchable image regions. */
    PURE_DIGITAL,

    /** Page contains no meaningful embedded text and requires full-page OCR. */
    FULL_SCANNED,

    /** Page contains BOTH meaningful embedded digital text AND candidate image/visual regions requiring OCR. */
    MIXED_CONTENT,

    /** Page has neither embedded text nor detectable image/text ink (truly blank or decorative-only). */
    BLANK_OR_IMAGE_ONLY
}

/**
 * Supplementary structural signals gathered from a PDF page's resources, content streams
 * (including nested Form XObjects), and annotations.
 *
 * Signals guide whether pixel-domain visual-ink inspection is warranted; vector path activity
 * alone NEVER forces a digitally generated page into OCR without visual confirmation.
 */
data class PdfPageStructuralSignals(
    val imageXObjectCount: Int = 0,
    val formXObjectImageCount: Int = 0,
    val inlineImageCount: Int = 0,
    val vectorPathOperatorCount: Int = 0,
    val nonSearchableAnnotationCount: Int = 0,
    val annotationRegionBoxes: List<OcrBoundingBox> = emptyList(),
    val annotationSubtypesDetected: Set<String> = emptySet(),
    val hasUnresolvedImageTransform: Boolean = false
) {
    val hasRasterImages: Boolean
        get() = imageXObjectCount > 0 || formXObjectImageCount > 0 || inlineImageCount > 0

    val hasSignificantVectorActivity: Boolean
        get() = vectorPathOperatorCount >= VECTOR_PATH_ACTIVITY_THRESHOLD

    val hasVisualAnnotations: Boolean
        get() = nonSearchableAnnotationCount > 0

    val warrantsVisualInkInspection: Boolean
        get() = hasRasterImages || hasSignificantVectorActivity || hasVisualAnnotations

    companion object {
        /** Tunable starting heuristic for meaningful PDF vector path construction activity. */
        const val VECTOR_PATH_ACTIVITY_THRESHOLD: Int = 12
    }
}

/**
 * Candidate normalized `[0..1]` visual region on a PDF page that may contain rasterized or
 * non-searchable text (scanned inset, screenshot, photograph, vector strokes, annotation, or handwriting).
 */
data class OcrCandidateRegion(
    val regionId: String,
    val boundingBox: OcrBoundingBox,
    val sourceType: OcrRegionSourceType,
    val isFullPageFallback: Boolean = false
)

/**
 * Existing embedded digital word and its normalized `[0..1]` upright page bounding box.
 */
data class EmbeddedWordBox(
    val text: String,
    val boundingBox: OcrBoundingBox
)

/**
 * Result of merging newly recognized OCR words with existing embedded digital text on a page.
 */
data class OcrMixedContentMergeResult(
    /** Only the genuinely new, non-overlapping OCR words that should be embedded into the PDF layer. */
    val newOcrWordsToEmbed: List<OcrTextWord>,
    /** Number of OCR words suppressed because they duplicated existing embedded digital text. */
    val duplicateEmbeddedWordsSkipped: Int,
    /** Number of OCR words suppressed as overlapping duplicates across multiple OCR regions. */
    val duplicateRegionWordsSkipped: Int,
    /** Number of ultra-low-confidence garbage noise tokens filtered out. */
    val lowConfidenceNoiseSkipped: Int,
    /** Combined page text (embedded + new OCR) ordered in natural visual reading order. */
    val combinedReadingOrderText: String
)

/**
 * Pure-Kotlin coordinate remapping, candidate-region consolidation, geometric+text deduplication,
 * and reading-order merger for full-page mixed-content OCR.
 *
 * Guarantees:
 * - Region-cropped OCR coordinates map accurately back into full-page `[0..1]` coordinates.
 * - Existing embedded digital text is NEVER duplicated into the searchable text layer.
 * - Distinct image-based or visual-ink text regions on mixed pages are preserved completely
 *   even when the same page already contains selectable digital text.
 */
object OcrMixedContentMerger {

    private const val MIN_WORD_CONFIDENCE = 18f
    private const val MIN_SYMBOL_ONLY_CONFIDENCE = 40f
    private const val EMBEDDED_OVERLAP_STRICT_FRACTION = 0.62f
    private const val EMBEDDED_OVERLAP_TEXT_MATCH_FRACTION = 0.35f
    private const val EMBEDDED_IOU_THRESHOLD = 0.30f
    private const val REGION_DEDUP_IOU_THRESHOLD = 0.45f

    const val DEFAULT_VISUAL_MERGE_HORIZONTAL_GAP_NORM = 0.035f
    const val DEFAULT_VISUAL_MERGE_VERTICAL_GAP_NORM = 0.028f

    /**
     * Projects word bounding boxes produced inside a cropped sub-region `[regionBox]` back into
     * full-page normalized `[0..1]` coordinates.
     */
    fun remapRegionWordsToPage(
        regionWords: List<OcrTextWord>,
        regionBox: OcrBoundingBox
    ): List<OcrTextWord> {
        val clampedRegion = regionBox.clamped()
        if (!clampedRegion.isValid || regionWords.isEmpty()) return emptyList()

        return regionWords.mapNotNull { word ->
            val cleanText = word.text.trim()
            if (cleanText.isEmpty()) return@mapNotNull null
            val wb = word.boundingBox.clamped()
            if (!wb.isValid) return@mapNotNull null

            val pageBox = OcrBoundingBox(
                left = clampedRegion.left + wb.left * clampedRegion.width,
                top = clampedRegion.top + wb.top * clampedRegion.height,
                right = clampedRegion.left + wb.right * clampedRegion.width,
                bottom = clampedRegion.top + wb.bottom * clampedRegion.height
            ).clamped()

            if (!pageBox.isValid) return@mapNotNull null
            word.copy(
                text = cleanText,
                boundingBox = pageBox
            )
        }
    }

    /**
     * Consolidates overlapping, contained, or (optionally) nearby candidate regions while:
     * - Preserving precise PDF structural image geometry ([OcrRegionSourceType.EMBEDDED_IMAGE],
     *   [OcrRegionSourceType.FORM_XOBJECT_IMAGE]) over coarser pixel-derived boxes when both
     *   refer to the same region.
     * - Merging nearby [OcrRegionSourceType.VISUAL_INK_HEURISTIC] regions within
     *   `mergeHorizontalGapNorm` / `mergeVerticalGapNorm` without merging distinct distant regions.
     * - Never truncating valid candidates to an arbitrary count.
     */
    fun consolidateCandidateRegions(
        regions: List<OcrCandidateRegion>,
        minWidthNorm: Float = 0.03f,
        minHeightNorm: Float = 0.018f,
        minAreaNorm: Float = 0.002f,
        mergeHorizontalGapNorm: Float = 0f,
        mergeVerticalGapNorm: Float = 0f
    ): List<OcrCandidateRegion> {
        val valid = regions
            .map { it.copy(boundingBox = it.boundingBox.clamped()) }
            .filter { r ->
                val b = r.boundingBox
                b.isValid &&
                    b.width >= minWidthNorm &&
                    b.height >= minHeightNorm &&
                    boxArea(b) >= minAreaNorm
            }
            // Process precise structural regions before pixel-derived heuristics so accurate
            // PDF XObject bounds take precedence over coarser pixel boxes covering the same area.
            .sortedWith(
                compareBy<OcrCandidateRegion> { sourcePriorityRank(it.sourceType) }
                    .thenByDescending { boxArea(it.boundingBox) }
            )

        if (valid.size <= 1) return valid

        val kept = mutableListOf<OcrCandidateRegion>()
        for (candidate in valid) {
            val cb = candidate.boundingBox
            var mergedIntoExisting = false
            for (i in kept.indices) {
                val existing = kept[i]
                val eb = existing.boundingBox
                val iou = boxIoU(cb, eb)
                val inter = intersectionArea(cb, eb)
                val candArea = max(boxArea(cb), 1e-6f)
                val existingArea = max(boxArea(eb), 1e-6f)
                val containedInExisting = inter / candArea
                val existingContainedInCand = inter / existingArea

                val existingIsStructural = isStructuralSource(existing.sourceType)
                val candIsStructural = isStructuralSource(candidate.sourceType)

                if (containedInExisting >= 0.85f) {
                    // Candidate is already covered by a kept region
                    mergedIntoExisting = true
                    break
                }

                if (existingIsStructural && !candIsStructural) {
                    // Visual-ink detection overlapping an already-isolated structural image:
                    // keep the precise structural geometry if they represent the same region.
                    val sameRegion = iou >= 0.45f ||
                        containedInExisting >= 0.72f ||
                        (existingContainedInCand >= 0.80f && candArea <= existingArea * 1.45f)
                    if (sameRegion) {
                        mergedIntoExisting = true
                        break
                    }
                } else if (iou >= 0.60f) {
                    val union = OcrBoundingBox.merge(listOf(eb, cb)) ?: eb
                    kept[i] = existing.copy(boundingBox = union.clamped())
                    mergedIntoExisting = true
                    break
                } else if (!existingIsStructural && !candIsStructural &&
                    (mergeHorizontalGapNorm > 0f || mergeVerticalGapNorm > 0f) &&
                    areRegionsWithinMergeGap(eb, cb, mergeHorizontalGapNorm, mergeVerticalGapNorm)
                ) {
                    val union = OcrBoundingBox.merge(listOf(eb, cb)) ?: eb
                    kept[i] = existing.copy(boundingBox = union.clamped())
                    mergedIntoExisting = true
                    break
                }
            }
            if (!mergedIntoExisting) {
                kept.add(candidate)
            }
        }

        // One deterministic closure pass for transitive visual-ink proximity merges (never merging distinct structural images)
        if (mergeHorizontalGapNorm > 0f || mergeVerticalGapNorm > 0f) {
            var changed = true
            while (changed && kept.size > 1) {
                changed = false
                outer@ for (i in 0 until kept.size) {
                    val a = kept[i]
                    if (isStructuralSource(a.sourceType)) continue
                    for (j in i + 1 until kept.size) {
                        val b = kept[j]
                        if (isStructuralSource(b.sourceType)) continue
                        if (areRegionsWithinMergeGap(a.boundingBox, b.boundingBox, mergeHorizontalGapNorm, mergeVerticalGapNorm)) {
                            val union = OcrBoundingBox.merge(listOf(a.boundingBox, b.boundingBox)) ?: a.boundingBox
                            kept[i] = a.copy(boundingBox = union.clamped())
                            kept.removeAt(j)
                            changed = true
                            break@outer
                        }
                    }
                }
            }
        }

        return kept.sortedWith(compareBy<OcrCandidateRegion> { it.boundingBox.top }.thenBy { it.boundingBox.left })
    }

    /**
     * Computes approximate union-clamped normalized page area covered by [regions] (`[0f..1f]`).
     * Uses a lightweight coarse grid to avoid double-counting overlapping candidate areas.
     */
    fun computeCombinedCoverageFraction(regions: List<OcrCandidateRegion>): Float {
        if (regions.isEmpty()) return 0f
        val cols = 32
        val rows = 32
        var covered = 0
        for (r in 0 until rows) {
            val cy = (r + 0.5f) / rows.toFloat()
            for (c in 0 until cols) {
                val cx = (c + 0.5f) / cols.toFloat()
                if (regions.any { it.boundingBox.contains(cx, cy) }) {
                    covered++
                }
            }
        }
        return covered.toFloat() / (cols * rows).toFloat()
    }

    private fun isStructuralSource(type: OcrRegionSourceType): Boolean =
        type == OcrRegionSourceType.EMBEDDED_IMAGE || type == OcrRegionSourceType.FORM_XOBJECT_IMAGE

    private fun sourcePriorityRank(type: OcrRegionSourceType): Int = when (type) {
        OcrRegionSourceType.EMBEDDED_IMAGE -> 0
        OcrRegionSourceType.FORM_XOBJECT_IMAGE -> 1
        OcrRegionSourceType.VISUAL_INK_HEURISTIC -> 2
        OcrRegionSourceType.FULL_PAGE_FALLBACK -> 3
    }

    private fun areRegionsWithinMergeGap(
        a: OcrBoundingBox,
        b: OcrBoundingBox,
        maxHorizontalGap: Float,
        maxVerticalGap: Float
    ): Boolean {
        val hGap = max(0f, max(a.left - b.right, b.left - a.right))
        val vGap = max(0f, max(a.top - b.bottom, b.top - a.bottom))
        val verticalOverlap = min(a.bottom, b.bottom) - max(a.top, b.top)
        val horizontalOverlap = min(a.right, b.right) - max(a.left, b.left)

        // Same horizontal band within horizontal gap OR stacked vertically with horizontal alignment
        return (hGap <= maxHorizontalGap && vGap <= maxVerticalGap) &&
            (verticalOverlap > -maxVerticalGap && horizontalOverlap > -maxHorizontalGap)
    }

    /**
     * Deduplicates newly recognized [ocrWords] against [embeddedWords] and against each other,
     * returning strictly the non-overlapping OCR words to embed plus a reading-order merged text.
     */
    fun mergeAndDeduplicate(
        ocrWords: List<OcrTextWord>,
        embeddedWords: List<EmbeddedWordBox>,
        allowReplaceEmbedded: Boolean = false
    ): OcrMixedContentMergeResult {
        var duplicateEmbeddedSkipped = 0
        var duplicateRegionSkipped = 0
        var noiseSkipped = 0

        val normalizedEmbedded = embeddedWords.map { emb ->
            emb to normalizeToken(emb.text)
        }

        // Step 1: Filter garbage noise and deduplicate against existing embedded digital words
        val afterEmbeddedFilter = mutableListOf<OcrTextWord>()
        for (word in ocrWords) {
            val trimmed = word.text.trim()
            if (trimmed.isEmpty() || !word.boundingBox.isValid) {
                noiseSkipped++
                continue
            }
            if (isLikelyNoiseToken(trimmed, word.confidence)) {
                noiseSkipped++
                continue
            }

            val cleanWord = word.copy(text = trimmed, boundingBox = word.boundingBox.clamped())
            if (!allowReplaceEmbedded && overlapsEmbeddedText(cleanWord, normalizedEmbedded)) {
                duplicateEmbeddedSkipped++
                continue
            }
            afterEmbeddedFilter.add(cleanWord)
        }

        // Step 2: Deduplicate overlapping OCR words from adjacent/overlapping regions (text-aware + quality-aware)
        val sortedByQuality = afterEmbeddedFilter.sortedWith(
            compareByDescending<OcrTextWord> { OcrAutoDetectionPipeline.wordQualityScore(it) }
                .thenByDescending { it.text.length }
        )
        val uniqueOcrWords = mutableListOf<OcrTextWord>()
        for (candidate in sortedByQuality) {
            val isDupOfKept = uniqueOcrWords.any { existing ->
                val iou = boxIoU(candidate.boundingBox, existing.boundingBox)
                val overlapOnCand = intersectionArea(candidate.boundingBox, existing.boundingBox) /
                    max(boxArea(candidate.boundingBox), 1e-6f)
                val similar = tokensLookSimilar(candidate.text, existing.text)
                if (similar) {
                    iou >= 0.24f || overlapOnCand >= 0.60f
                } else {
                    // Preserve genuinely different words unless it is a much weaker misread of the exact same box
                    iou >= 0.78f &&
                        (OcrAutoDetectionPipeline.wordQualityScore(existing) -
                            OcrAutoDetectionPipeline.wordQualityScore(candidate)) >= 18f
                }
            }
            if (isDupOfKept) {
                duplicateRegionSkipped++
            } else {
                uniqueOcrWords.add(candidate)
            }
        }

        val orderedNewWords = sortWordsInReadingOrder(uniqueOcrWords)

        // Step 3: Build combined reading-order text across embedded digital text + new OCR words
        val combinedItems = buildList {
            if (!allowReplaceEmbedded) {
                for (emb in embeddedWords) {
                    if (emb.text.isNotBlank() && emb.boundingBox.isValid) {
                        add(emb.text.trim() to emb.boundingBox.clamped())
                    }
                }
            }
            for (ocr in orderedNewWords) {
                add(ocr.text to ocr.boundingBox)
            }
        }
        val combinedText = formatBoxesInReadingOrder(combinedItems)

        return OcrMixedContentMergeResult(
            newOcrWordsToEmbed = orderedNewWords,
            duplicateEmbeddedWordsSkipped = duplicateEmbeddedSkipped,
            duplicateRegionWordsSkipped = duplicateRegionSkipped,
            lowConfidenceNoiseSkipped = noiseSkipped,
            combinedReadingOrderText = combinedText
        )
    }

    /**
     * Text-aware + spatial check determining whether an OCR word duplicates an existing embedded
     * digital word on the same page.
     *
     * Guarantees:
     * - Never suppresses an OCR word purely because it falls inside a large/inaccurate embedded
     *   bounding box when the recognized text is genuinely different.
     * - Suppresses exact matches, case/diacritic/NFC-normalized matches, minor OCR spelling variants,
     *   and multi-token spans whose concatenated overlapping embedded text matches the OCR word.
     */
    internal fun overlapsEmbeddedText(
        ocrWord: OcrTextWord,
        embeddedWithNorm: List<Pair<EmbeddedWordBox, String>>
    ): Boolean {
        if (embeddedWithNorm.isEmpty()) return false
        val ocrBox = ocrWord.boundingBox
        val ocrArea = max(boxArea(ocrBox), 1e-6f)
        val ocrNorm = normalizeToken(ocrWord.text)

        var totalCoveredArea = 0f
        val overlappingEmbedded = mutableListOf<Pair<EmbeddedWordBox, String>>()

        for (pair in embeddedWithNorm) {
            val (emb, embNorm) = pair
            val embBox = emb.boundingBox
            val inter = intersectionArea(ocrBox, embBox)
            if (inter <= 0f) continue

            val fracOfOcr = inter / ocrArea
            val embArea = max(boxArea(embBox), 1e-6f)
            val fracOfEmb = inter / embArea
            val iou = boxIoU(ocrBox, embBox)

            val pad = 0.004f
            val centerInside = ocrBox.centerX in (embBox.left - pad)..(embBox.right + pad) &&
                ocrBox.centerY in (embBox.top - pad)..(embBox.bottom + pad)

            val similar = tokensLookSimilar(ocrNorm, embNorm)
            if (similar && (iou >= EMBEDDED_IOU_THRESHOLD ||
                    fracOfOcr >= EMBEDDED_OVERLAP_TEXT_MATCH_FRACTION ||
                    fracOfEmb >= 0.45f ||
                    centerInside)
            ) {
                return true
            }

            // Punctuation/symbol-only OCR token sitting squarely on top of identical symbol embedded text
            if (ocrNorm.isEmpty() && embNorm.isEmpty() &&
                ocrWord.text.trim() == emb.text.trim() &&
                (iou >= 0.30f || fracOfOcr >= 0.55f)
            ) {
                return true
            }

            if (fracOfOcr >= 0.12f || fracOfEmb >= 0.25f) {
                overlappingEmbedded.add(pair)
                totalCoveredArea += inter
            }
        }

        // Multi-word span check: e.g. OCR merged two adjacent embedded digital words (or OCR is a
        // substring of a multi-word embedded span) — still REQUIRES normalized text similarity!
        if (overlappingEmbedded.size >= 2 && (totalCoveredArea / ocrArea) >= 0.55f && ocrNorm.isNotEmpty()) {
            val combinedEmbNorm = overlappingEmbedded
                .sortedBy { it.first.boundingBox.left }
                .joinToString("") { it.second }
            if (combinedEmbNorm.isNotEmpty() && tokensLookSimilar(ocrNorm, combinedEmbNorm)) {
                return true
            }
        }
        return false
    }

    /**
     * Sorts OCR words in natural reading order, separating distinct columns before sorting each
     * column top-to-bottom and each line left-to-right.
     */
    fun sortWordsInReadingOrder(words: List<OcrTextWord>): List<OcrTextWord> {
        if (words.size <= 1) return words
        return buildLinesFromWords(words).flatMap { it.words }
    }

    /**
     * Groups [words] into reading-order [OcrTextLine]s, preserving multi-column layout order
     * (Header -> Left Column -> Right Column -> Footer) when a clear vertical column gutter exists.
     */
    fun buildLinesFromWords(words: List<OcrTextWord>): List<OcrTextLine> {
        if (words.isEmpty()) return emptyList()
        val blocks = buildReadingOrderBlocks(words)
        val allLines = mutableListOf<OcrTextLine>()
        var lineIdx = 0
        for (blockWords in blocks) {
            for (line in buildSingleColumnLinesFromWords(blockWords)) {
                val idx = lineIdx++
                allLines.add(
                    line.copy(
                        lineIndex = idx,
                        words = line.words.map { it.copy(lineIndex = idx) }
                    )
                )
            }
        }
        return allLines
    }

    /**
     * Segments words into reading-order blocks (detecting a clean 2-column vertical gutter when
     * multiple vertically overlapping lines sit cleanly on opposite sides of a persistent gap).
     * Single-column paragraphs, full-width lines, and dense tables remain a single coherent block.
     */
    internal fun buildReadingOrderBlocks(words: List<OcrTextWord>): List<List<OcrTextWord>> {
        if (words.size < 4) return listOf(words)

        val medianH = words.map { it.boundingBox.height }.sorted()[words.size / 2].coerceIn(0.008f, 0.08f)
        val minGutterWidth = max(0.035f, medianH * 1.4f)

        // Probe candidate column split X positions across the middle [0.28..0.72] of the page
        var bestSplitX = -1f
        var bestScore = -1f

        var probe = 0.28f
        while (probe <= 0.72f) {
            val leftWords = mutableListOf<OcrTextWord>()
            val rightWords = mutableListOf<OcrTextWord>()
            val crossingWords = mutableListOf<OcrTextWord>()
            var maxLeftRight = 0f
            var minRightLeft = 1f

            for (w in words) {
                val b = w.boundingBox
                when {
                    b.right <= probe -> {
                        leftWords.add(w)
                        if (b.right > maxLeftRight) maxLeftRight = b.right
                    }
                    b.left >= probe -> {
                        rightWords.add(w)
                        if (b.left < minRightLeft) minRightLeft = b.left
                    }
                    else -> crossingWords.add(w)
                }
            }

            if (leftWords.size >= 2 && rightWords.size >= 2) {
                val gapWidth = minRightLeft - maxLeftRight
                // Count how many distinct vertical rows exist on each side and whether their Y ranges overlap
                val leftRowCount = countDistinctVerticalRows(leftWords, medianH)
                val rightRowCount = countDistinctVerticalRows(rightWords, medianH)
                val leftTop = leftWords.minOf { it.boundingBox.top }
                val leftBottom = leftWords.maxOf { it.boundingBox.bottom }
                val rightTop = rightWords.minOf { it.boundingBox.top }
                val rightBottom = rightWords.maxOf { it.boundingBox.bottom }
                val yOverlap = min(leftBottom, rightBottom) - max(leftTop, rightTop)

                // Check that any words crossing the gutter lie STRICTLY above or below the column band
                // (i.e. full-width header/footer), NOT cutting across the middle of the two columns
                val columnBandTop = max(leftTop, rightTop)
                val columnBandBottom = min(leftBottom, rightBottom)
                val midBandCrossers = crossingWords.count { cw ->
                    cw.boundingBox.centerY > columnBandTop + medianH * 0.25f &&
                        cw.boundingBox.centerY < columnBandBottom - medianH * 0.25f
                }

                if (gapWidth >= minGutterWidth &&
                    leftRowCount >= 2 &&
                    rightRowCount >= 2 &&
                    yOverlap >= medianH * 1.5f &&
                    midBandCrossers == 0
                ) {
                    val balance = min(leftRowCount, rightRowCount).toFloat()
                    val score = gapWidth * 10f + balance
                    if (score > bestScore) {
                        bestScore = score
                        bestSplitX = (maxLeftRight + minRightLeft) / 2f
                    }
                }
            }
            probe += 0.02f
        }

        if (bestSplitX < 0f) return listOf(words)

        // Partition into optional full-width header, Left Column, Right Column, optional full-width footer
        val nonCrossingLeft = words.filter { it.boundingBox.right <= bestSplitX }
        val nonCrossingRight = words.filter { it.boundingBox.left >= bestSplitX }
        val crossing = words.filter { it.boundingBox.left < bestSplitX && it.boundingBox.right > bestSplitX }

        val colBandTop = max(
            nonCrossingLeft.minOf { it.boundingBox.top },
            nonCrossingRight.minOf { it.boundingBox.top }
        )
        val colBandBottom = min(
            nonCrossingLeft.maxOf { it.boundingBox.bottom },
            nonCrossingRight.maxOf { it.boundingBox.bottom }
        )

        val headerWords = mutableListOf<OcrTextWord>()
        val footerWords = mutableListOf<OcrTextWord>()
        val leftCol = mutableListOf<OcrTextWord>()
        val rightCol = mutableListOf<OcrTextWord>()

        for (cw in crossing) {
            if (cw.boundingBox.centerY <= colBandTop + medianH * 0.35f) {
                headerWords.add(cw)
            } else {
                footerWords.add(cw)
            }
        }
        val headerBottom = headerWords.maxOfOrNull { it.boundingBox.bottom }
        val footerTop = footerWords.minOfOrNull { it.boundingBox.top }

        for (w in nonCrossingLeft) {
            when {
                headerBottom != null && w.boundingBox.centerY <= headerBottom + medianH * 0.25f -> headerWords.add(w)
                footerTop != null && w.boundingBox.centerY >= footerTop - medianH * 0.25f -> footerWords.add(w)
                else -> leftCol.add(w)
            }
        }
        for (w in nonCrossingRight) {
            when {
                headerBottom != null && w.boundingBox.centerY <= headerBottom + medianH * 0.25f -> headerWords.add(w)
                footerTop != null && w.boundingBox.centerY >= footerTop - medianH * 0.25f -> footerWords.add(w)
                else -> rightCol.add(w)
            }
        }

        val blocks = mutableListOf<List<OcrTextWord>>()
        if (headerWords.isNotEmpty()) blocks.add(headerWords)
        if (leftCol.isNotEmpty()) blocks.add(leftCol)
        if (rightCol.isNotEmpty()) blocks.add(rightCol)
        if (footerWords.isNotEmpty()) blocks.add(footerWords)
        return if (blocks.isNotEmpty()) blocks else listOf(words)
    }

    private fun countDistinctVerticalRows(words: List<OcrTextWord>, medianH: Float): Int {
        if (words.isEmpty()) return 0
        val tol = medianH * 0.65f
        val centers = mutableListOf<Float>()
        for (w in words.sortedBy { it.boundingBox.centerY }) {
            val cy = w.boundingBox.centerY
            if (centers.none { abs(it - cy) <= tol }) {
                centers.add(cy)
            }
        }
        return centers.size
    }

    internal fun buildSingleColumnLinesFromWords(words: List<OcrTextWord>): List<OcrTextLine> {
        if (words.isEmpty()) return emptyList()
        val medianH = words.map { it.boundingBox.height }.sorted()[words.size / 2].coerceIn(0.008f, 0.08f)

        val lines = mutableListOf<MutableList<OcrTextWord>>()
        for (w in words.sortedBy { it.boundingBox.centerY }) {
            val matchingLine = lines.firstOrNull { line ->
                val avgCy = line.map { it.boundingBox.centerY }.average().toFloat()
                val avgH = ((line.map { it.boundingBox.height }.average().toFloat() + w.boundingBox.height) / 2f)
                    .coerceIn(medianH * 0.6f, 0.09f)
                abs(w.boundingBox.centerY - avgCy) <= avgH * 0.65f
            }
            if (matchingLine != null) {
                matchingLine.add(w)
            } else {
                lines.add(mutableListOf(w))
            }
        }
        return lines
            .sortedBy { line -> line.minOf { it.boundingBox.top } }
            .mapIndexedNotNull { lineIdx, line ->
                val sorted = line.sortedBy { it.boundingBox.left }.map { it.copy(lineIndex = lineIdx) }
                val mergedBox = OcrBoundingBox.merge(sorted.map { it.boundingBox }) ?: return@mapIndexedNotNull null
                OcrTextLine(
                    lineIndex = lineIdx,
                    text = sorted.joinToString(" ") { it.text },
                    boundingBox = mergedBox,
                    words = sorted
                )
            }
    }

    private fun formatBoxesInReadingOrder(items: List<Pair<String, OcrBoundingBox>>): String {
        if (items.isEmpty()) return ""
        val asWords = items.map { (text, box) -> OcrTextWord(text = text, boundingBox = box) }
        return buildLinesFromWords(asWords).joinToString("\n") { it.text }
    }

    private fun isLikelyNoiseToken(text: String, confidence: Float?): Boolean {
        val conf = confidence ?: 75f
        if (conf < MIN_WORD_CONFIDENCE) return true
        val hasLetterOrDigit = text.any { ch -> Character.isLetterOrDigit(ch) }
        if (!hasLetterOrDigit && text.length <= 2 && conf < MIN_SYMBOL_ONLY_CONFIDENCE) {
            return true
        }
        return false
    }

    internal fun normalizeToken(raw: String): String {
        val nfc = Normalizer.normalize(raw, Normalizer.Form.NFC)
        val sb = StringBuilder(nfc.length)
        for (ch in nfc) {
            if (Character.isLetterOrDigit(ch)) {
                sb.append(ch.lowercaseChar())
            }
        }
        return sb.toString()
    }

    internal fun tokensLookSimilar(aRaw: String, bRaw: String): Boolean {
        val a = normalizeToken(aRaw)
        val b = normalizeToken(bRaw)
        if (a.isEmpty() || b.isEmpty()) return false
        if (a == b) return true
        if (a.length >= 3 && b.contains(a)) return true
        if (b.length >= 3 && a.contains(b)) return true
        val maxLen = max(a.length, b.length)
        if (maxLen <= 2) return false
        val dist = levenshteinDistance(a, b)
        val similarity = 1f - (dist.toFloat() / maxLen.toFloat())
        return similarity >= 0.60f
    }

    internal fun boxArea(b: OcrBoundingBox): Float =
        max(0f, b.right - b.left) * max(0f, b.bottom - b.top)

    internal fun intersectionArea(a: OcrBoundingBox, b: OcrBoundingBox): Float {
        val ix0 = max(a.left, b.left)
        val iy0 = max(a.top, b.top)
        val ix1 = min(a.right, b.right)
        val iy1 = min(a.bottom, b.bottom)
        if (ix1 <= ix0 || iy1 <= iy0) return 0f
        return (ix1 - ix0) * (iy1 - iy0)
    }

    internal fun boxIoU(a: OcrBoundingBox, b: OcrBoundingBox): Float {
        val inter = intersectionArea(a, b)
        if (inter <= 0f) return 0f
        val union = boxArea(a) + boxArea(b) - inter
        return if (union > 1e-6f) inter / union else 0f
    }

    private fun levenshteinDistance(s: String, t: String): Int {
        val m = s.length
        val n = t.length
        val prev = IntArray(n + 1) { it }
        val curr = IntArray(n + 1)
        for (i in 1..m) {
            curr[0] = i
            for (j in 1..n) {
                val cost = if (s[i - 1] == t[j - 1]) 0 else 1
                curr[j] = minOf(
                    curr[j - 1] + 1,
                    prev[j] + 1,
                    prev[j - 1] + cost
                )
            }
            System.arraycopy(curr, 0, prev, 0, n + 1)
        }
        return prev[n]
    }
}
