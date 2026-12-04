package com.example.foliodesk.core.shared.domain.viewer

import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import com.example.foliodesk.core.shared.ocr.OcrTextSource
import java.text.BreakIterator
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Pure Kotlin structured text layer models with glyph/grapheme geometry, custom geometric
 * selection state, and Unicode-aware in-document search indexer for the PDF reader.
 */

/**
 * Real extracted glyph or symbol bounding box within a word in normalized `[0..1]` visual page
 * coordinates (after cropBox and page rotation). Never fabricated by equal-width splitting.
 */
data class PdfTextGlyphBox(
    val text: String,
    val boundingBox: OcrBoundingBox,
    val charStartInWord: Int,
    val charEndInWord: Int,
    val isRtl: Boolean = false
)

/**
 * Atomic selectable unit along a page's logical reading order:
 * - A real Unicode grapheme cluster backed by actual PDFBox `TextPosition` glyph boxes or OCR
 *   `RIL_SYMBOL` boxes (`isWordFallback == false`), OR
 * - A whole word when symbol-level geometry is genuinely unavailable (`isWordFallback == true`).
 */
data class PdfTextSelectionUnit(
    val unitIndex: Int,
    val wordIndex: Int,
    val lineIndex: Int,
    val text: String,
    val charStart: Int,
    val charEnd: Int,
    val boundingBox: OcrBoundingBox,
    val isWordFallback: Boolean = false,
    val isRtl: Boolean = false
)

/**
 * Canonical range referencing both selection units and exact character indices inside
 * [PdfPageTextLayer.fullText] for a single page.
 */
data class PdfTextCharacterRange(
    val pageIndex: Int,
    val startUnitIndex: Int,
    val endUnitIndex: Int,
    val charStart: Int,
    val charEnd: Int
)

/**
 * Immutable page-bound custom text selection state rendered directly in page-local coordinates
 * alongside the PDF page, high-res tiles, and search highlights.
 */
data class PdfTextSelectionState(
    val pageIndex: Int,
    val anchorUnitIndex: Int,
    val focusUnitIndex: Int,
    val range: PdfTextCharacterRange,
    val selectedText: String,
    val highlightBoxes: List<OcrBoundingBox>,
    val startHandlePoint: Pair<Float, Float>,
    val endHandlePoint: Pair<Float, Float>,
    val isWordLevelFallback: Boolean
) {
    val isNonEmpty: Boolean get() = selectedText.isNotEmpty() && highlightBoxes.isNotEmpty()
}

/**
 * Raw extracted word input carrying optional real glyph boxes before line/block assembly.
 */
data class PdfRawExtractedWord(
    val text: String,
    val boundingBox: OcrBoundingBox,
    val glyphs: List<PdfTextGlyphBox> = emptyList(),
    val confidence: Float? = null
)

data class PdfTextWordBox(
    val wordIndex: Int,
    val lineIndex: Int,
    val text: String,
    val charStart: Int,
    val charEnd: Int,
    val boundingBox: OcrBoundingBox,
    val confidence: Float? = null,
    val glyphs: List<PdfTextGlyphBox> = emptyList()
)

data class PdfTextLineBox(
    val lineIndex: Int,
    val text: String,
    val charStart: Int,
    val charEnd: Int,
    val boundingBox: OcrBoundingBox,
    val wordIndices: List<Int>
)

data class PdfTextBlockBox(
    val blockIndex: Int,
    val text: String,
    val boundingBox: OcrBoundingBox,
    val lines: List<PdfTextLineBox>
)

data class PdfPageTextLayer(
    val pageIndex: Int,
    val source: OcrTextSource,
    val fullText: String,
    val words: List<PdfTextWordBox>,
    val lines: List<PdfTextLineBox>,
    val blocks: List<PdfTextBlockBox> = emptyList(),
    val selectionUnits: List<PdfTextSelectionUnit> = emptyList()
) {
    val hasSelectableText: Boolean get() = words.isNotEmpty() && fullText.isNotBlank()
    val hasGlyphPrecisionGeometry: Boolean get() = selectionUnits.any { !it.isWordFallback }
}

data class PdfIndexedTextMatch(
    val matchIndex: Int,
    val pageIndex: Int,
    val matchedText: String,
    val snippet: String,
    val charStart: Int,
    val charEnd: Int,
    val boundingBoxes: List<OcrBoundingBox>,
    val source: OcrTextSource
) {
    val primaryBoundingBox: OcrBoundingBox?
        get() = OcrBoundingBox.merge(boundingBoxes)
}

/**
 * Unicode-aware in-document search engine operating over structured [PdfPageTextLayer] data.
 * Uses real glyph boxes when present and clean word-level boxes otherwise.
 */
object PdfTextSearchEngine {

    fun search(
        pageLayers: List<PdfPageTextLayer>,
        rawQuery: String,
        maxMatches: Int = 500
    ): List<PdfIndexedTextMatch> {
        val query = rawQuery.trim()
        if (query.isEmpty()) return emptyList()

        val foldedQuery = foldForSearch(query)
        if (foldedQuery.isEmpty()) return emptyList()

        val matches = mutableListOf<PdfIndexedTextMatch>()
        var globalMatchIndex = 0

        for (layer in pageLayers.sortedBy { it.pageIndex }) {
            if (matches.size >= maxMatches) break
            if (!layer.hasSelectableText) continue

            val text = layer.fullText
            val foldedText = foldForSearch(text)
            if (foldedText.isEmpty()) continue

            var searchFrom = 0
            while (searchFrom < foldedText.length && matches.size < maxMatches) {
                val foundIdx = foldedText.indexOf(foldedQuery, startIndex = searchFrom)
                if (foundIdx < 0) break

                val charStart = foundIdx.coerceIn(0, text.length)
                val charEnd = (foundIdx + query.length).coerceIn(charStart, text.length)
                val matchedText = text.substring(charStart, charEnd)

                val snippetStart = (charStart - 34).coerceAtLeast(0)
                val snippetEnd = (charEnd + 46).coerceAtMost(text.length)
                val prefix = if (snippetStart > 0) "…" else ""
                val suffix = if (snippetEnd < text.length) "…" else ""
                val snippet = prefix +
                    text.substring(snippetStart, snippetEnd).replace(Regex("\\s+"), " ").trim() +
                    suffix

                val boxes = resolveBoundingBoxesForRange(layer, charStart, charEnd)

                matches.add(
                    PdfIndexedTextMatch(
                        matchIndex = globalMatchIndex++,
                        pageIndex = layer.pageIndex,
                        matchedText = matchedText,
                        snippet = snippet,
                        charStart = charStart,
                        charEnd = charEnd,
                        boundingBoxes = boxes,
                        source = layer.source
                    )
                )

                searchFrom = foundIdx + max(1, foldedQuery.length)
            }
        }

        return matches
    }

    /**
     * Resolves tight per-line highlight boxes for `[charStart, charEnd)`:
     * - Uses exact extracted [PdfTextGlyphBox] boxes for sub-word matches whenever present.
     * - Merges contiguous selected segments cleanly per visual line.
     * - Falls back cleanly to word boxes when glyph boxes are unavailable.
     */
    fun resolveBoundingBoxesForRange(
        layer: PdfPageTextLayer,
        charStart: Int,
        charEnd: Int
    ): List<OcrBoundingBox> {
        if (charEnd <= charStart || layer.words.isEmpty()) return emptyList()

        val overlapping = layer.words.filter { word ->
            word.charEnd > charStart && word.charStart < charEnd
        }
        if (overlapping.isEmpty()) return emptyList()

        val perLineBoxes = LinkedHashMap<Int, MutableList<OcrBoundingBox>>()
        for (word in overlapping) {
            val wordLen = (word.charEnd - word.charStart).coerceAtLeast(1)
            val localStart = (charStart - word.charStart).coerceIn(0, wordLen)
            val localEnd = (charEnd - word.charStart).coerceIn(localStart, wordLen)

            val box = if (localStart == 0 && localEnd == wordLen) {
                word.boundingBox
            } else if (word.glyphs.isNotEmpty()) {
                val matchingGlyphBoxes = word.glyphs
                    .filter { g -> g.charEndInWord > localStart && g.charStartInWord < localEnd }
                    .map { it.boundingBox }
                OcrBoundingBox.merge(matchingGlyphBoxes) ?: word.boundingBox
            } else {
                // Honest word-level highlight when sub-word glyph geometry is unavailable
                word.boundingBox
            }
            if (box.isValid) {
                perLineBoxes.getOrPut(word.lineIndex) { mutableListOf() }.add(box)
            }
        }

        val result = mutableListOf<OcrBoundingBox>()
        for (lineBoxes in perLineBoxes.values) {
            result.addAll(mergeContiguousLineHighlightBoxes(lineBoxes))
        }
        return result
    }

    /**
     * Merges boxes belonging to the same visual line while preserving separate highlight regions
     * across multi-column gutters and capping outlier vertical heights to the line's tight span.
     */
    internal fun mergeContiguousLineHighlightBoxes(boxes: List<OcrBoundingBox>): List<OcrBoundingBox> {
        val valid = boxes.filter { it.isValid }.sortedBy { it.left }
        if (valid.isEmpty()) return emptyList()
        if (valid.size == 1) return valid

        val heights = valid.map { it.height }.sorted()
        val medianH = heights[heights.size / 2].coerceAtLeast(0.006f)
        val columnGutterThreshold = max(medianH * 3.8f, 0.085f)

        val segments = mutableListOf<MutableList<OcrBoundingBox>>()
        for (box in valid) {
            val currentSeg = segments.lastOrNull()
            if (currentSeg == null) {
                segments.add(mutableListOf(box))
            } else {
                val prevRight = currentSeg.maxOf { it.right }
                val gap = box.left - prevRight
                if (gap > columnGutterThreshold) {
                    segments.add(mutableListOf(box))
                } else {
                    currentSeg.add(box)
                }
            }
        }

        return segments.mapNotNull { seg -> mergeSegmentTightly(seg) }
    }

    private fun mergeSegmentTightly(segment: List<OcrBoundingBox>): OcrBoundingBox? {
        if (segment.isEmpty()) return null
        if (segment.size == 1) return segment.first()
        val left = segment.minOf { it.left }
        val right = segment.maxOf { it.right }
        val heights = segment.map { it.height }.sorted()
        val medianH = heights[heights.size / 2].coerceAtLeast(0.006f)
        val maxSaneH = max(medianH * 2.1f, 0.05f)
        val sane = segment.filter { it.height <= maxSaneH }
        val verticalSource = if (sane.isNotEmpty()) sane else segment
        val top = verticalSource.minOf { it.top }
        val bottom = verticalSource.maxOf { it.bottom }
        return OcrBoundingBox(left = left, top = top, right = right, bottom = bottom).clamped()
    }

    private fun foldForSearch(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            sb.append(ch.lowercaseChar())
        }
        return sb.toString()
    }
}

/**
 * Pure Kotlin text layer assembler, Unicode grapheme-safe selection unit builder, and
 * geometry-accurate custom text selection engine.
 */
object PdfTextSelectionHelper {

    fun buildPageTextLayer(
        pageIndex: Int,
        source: OcrTextSource,
        rawWords: List<Pair<String, OcrBoundingBox>>,
        confidences: List<Float?> = emptyList()
    ): PdfPageTextLayer {
        val structuredInputs = rawWords.mapIndexed { idx, (text, box) ->
            PdfRawExtractedWord(
                text = text,
                boundingBox = box,
                glyphs = emptyList(),
                confidence = confidences.getOrNull(idx)
            )
        }
        return buildPageTextLayerWithGlyphs(
            pageIndex = pageIndex,
            source = source,
            rawWords = structuredInputs
        )
    }

    fun buildPageTextLayerWithGlyphs(
        pageIndex: Int,
        source: OcrTextSource,
        rawWords: List<PdfRawExtractedWord>
    ): PdfPageTextLayer {
        val cleaned = rawWords.mapNotNull { item ->
            val trimmed = item.text.trim()
            if (trimmed.isEmpty() || !item.boundingBox.isValid) null
            else {
                val leadingTrim = item.text.indexOf(trimmed).coerceAtLeast(0)
                val adjustedGlyphs = item.glyphs.mapNotNull { g ->
                    if (!g.boundingBox.isValid) return@mapNotNull null
                    val s = (g.charStartInWord - leadingTrim).coerceIn(0, trimmed.length)
                    val e = (g.charEndInWord - leadingTrim).coerceIn(s, trimmed.length)
                    if (e <= s) null
                    else g.copy(
                        text = trimmed.substring(s, e),
                        boundingBox = g.boundingBox.clamped(),
                        charStartInWord = s,
                        charEndInWord = e
                    )
                }
                item.copy(
                    text = trimmed,
                    boundingBox = item.boundingBox.clamped(),
                    glyphs = adjustedGlyphs
                )
            }
        }
        if (cleaned.isEmpty()) {
            return PdfPageTextLayer(
                pageIndex = pageIndex,
                source = source,
                fullText = "",
                words = emptyList(),
                lines = emptyList(),
                blocks = emptyList(),
                selectionUnits = emptyList()
            )
        }

        // Cluster words into visual lines using baseline proximity + median height + vertical overlap
        // so a single unusually tall glyph or heading can NEVER swallow neighboring visual lines.
        val sortedByBaseline = cleaned.sortedWith(
            compareBy<PdfRawExtractedWord> { estimatedBaselineY(it.boundingBox) }
                .thenBy { it.boundingBox.left }
        )
        val lineBuckets = mutableListOf<MutableList<PdfRawExtractedWord>>()

        for (item in sortedByBaseline) {
            val box = item.boundingBox
            var bestBucket: MutableList<PdfRawExtractedWord>? = null
            var bestScore = Float.POSITIVE_INFINITY

            for (bucket in lineBuckets) {
                val score = lineMembershipDistance(bucket, box)
                if (score != null && score < bestScore) {
                    bestScore = score
                    bestBucket = bucket
                }
            }

            if (bestBucket != null) {
                bestBucket.add(item)
            } else {
                lineBuckets.add(mutableListOf(item))
            }
        }

        lineBuckets.sortBy { bucket ->
            val baselines = bucket.map { estimatedBaselineY(it.boundingBox) }.sorted()
            baselines[baselines.size / 2]
        }

        val fullTextBuilder = StringBuilder()
        val wordBoxes = mutableListOf<PdfTextWordBox>()
        val lineBoxes = mutableListOf<PdfTextLineBox>()
        val selectionUnits = mutableListOf<PdfTextSelectionUnit>()
        var wordCounter = 0

        lineBuckets.forEachIndexed { lineIdx, bucket ->
            val sortedLine = bucket.sortedBy { it.boundingBox.left }
            if (lineIdx > 0) {
                fullTextBuilder.append('\n')
            }
            val lineStartOffset = fullTextBuilder.length
            val lineWordIndices = mutableListOf<Int>()
            val lineWordRects = mutableListOf<OcrBoundingBox>()

            sortedLine.forEachIndexed { posInLine, extracted ->
                if (posInLine > 0) {
                    fullTextBuilder.append(' ')
                }
                val startOffset = fullTextBuilder.length
                fullTextBuilder.append(extracted.text)
                val endOffset = fullTextBuilder.length

                val wordBox = PdfTextWordBox(
                    wordIndex = wordCounter,
                    lineIndex = lineIdx,
                    text = extracted.text,
                    charStart = startOffset,
                    charEnd = endOffset,
                    boundingBox = extracted.boundingBox,
                    confidence = extracted.confidence,
                    glyphs = extracted.glyphs
                )
                wordBoxes.add(wordBox)
                lineWordIndices.add(wordCounter)
                lineWordRects.add(extracted.boundingBox)

                appendSelectionUnitsForWord(
                    word = wordBox,
                    outUnits = selectionUnits
                )
                wordCounter++
            }

            val lineEndOffset = fullTextBuilder.length
            val mergedLineBox = OcrBoundingBox.merge(lineWordRects) ?: sortedLine.first().boundingBox
            lineBoxes.add(
                PdfTextLineBox(
                    lineIndex = lineIdx,
                    text = fullTextBuilder.substring(lineStartOffset, lineEndOffset),
                    charStart = lineStartOffset,
                    charEnd = lineEndOffset,
                    boundingBox = mergedLineBox,
                    wordIndices = lineWordIndices
                )
            )
        }

        val blocks = groupLinesIntoBlocks(lineBoxes)

        return PdfPageTextLayer(
            pageIndex = pageIndex,
            source = source,
            fullText = fullTextBuilder.toString(),
            words = wordBoxes,
            lines = lineBoxes,
            blocks = blocks,
            selectionUnits = selectionUnits
        )
    }

    private fun estimatedBaselineY(box: OcrBoundingBox): Float =
        box.bottom - box.height * 0.18f

    /**
     * Evaluates whether [candidate] belongs on the same visual line as [bucket] using median line
     * height and baseline proximity. Uses `min(candidateH, medianBucketH)` to prevent an outlier
     * tall box from ever widening the merge tolerance and collapsing adjacent lines together.
     *
     * Returns a non-null distance score when the word belongs on this line, or `null` otherwise.
     */
    private fun lineMembershipDistance(
        bucket: List<PdfRawExtractedWord>,
        candidate: OcrBoundingBox
    ): Float? {
        if (bucket.isEmpty()) return null
        val heights = bucket.map { it.boundingBox.height }.sorted()
        val medianH = heights[heights.size / 2].coerceAtLeast(0.005f)
        val baselines = bucket.map { estimatedBaselineY(it.boundingBox) }.sorted()
        val medianBaseline = baselines[baselines.size / 2]
        val tops = bucket.map { it.boundingBox.top }.sorted()
        val bottoms = bucket.map { it.boundingBox.bottom }.sorted()
        val medianTop = tops[tops.size / 2]
        val medianBottom = bottoms[bottoms.size / 2]

        val candH = candidate.height.coerceAtLeast(0.004f)
        val candBaseline = estimatedBaselineY(candidate)

        // Strict min-based height reference prevents an outlier tall word from swallowing neighboring lines
        val strictRefH = min(medianH, candH).coerceAtLeast(0.005f)
        val overlap = min(medianBottom, candidate.bottom) - max(medianTop, candidate.top)
        val overlapRatio = overlap / strictRefH

        val baselineDelta = abs(candBaseline - medianBaseline)
        val centerDelta = abs(candidate.centerY - (medianTop + medianBottom) * 0.5f)

        // Height compatibility check: allow superscripts/subscripts & small inline marks when
        // sitting cleanly inside the line band, but never merge a huge outlier into a normal line
        val heightRatio = max(medianH, candH) / strictRefH
        if (heightRatio > 2.4f) {
            val isInlineSubOrSuper = candH < medianH &&
                candidate.top >= medianTop - medianH * 0.15f &&
                candidate.bottom <= medianBottom + medianH * 0.15f
            if (!isInlineSubOrSuper) return null
        }

        val matchesBaseline = baselineDelta <= strictRefH * 0.52f && overlapRatio >= 0.25f
        val matchesOverlap = overlapRatio >= 0.48f && centerDelta <= strictRefH * 0.55f

        return if (matchesBaseline || matchesOverlap) {
            baselineDelta + centerDelta * 0.35f
        } else {
            null
        }
    }

    /**
     * Converts a word into grapheme-safe [PdfTextSelectionUnit]s using real glyph boxes when
     * available, or emits one whole-word unit (`isWordFallback = true`) when real glyph boxes
     * do not exist. Never synthesizes approximate equal-width character boxes.
     */
    private fun appendSelectionUnitsForWord(
        word: PdfTextWordBox,
        outUnits: MutableList<PdfTextSelectionUnit>
    ) {
        val text = word.text
        if (text.isEmpty()) return

        if (word.glyphs.isEmpty()) {
            outUnits.add(
                PdfTextSelectionUnit(
                    unitIndex = outUnits.size,
                    wordIndex = word.wordIndex,
                    lineIndex = word.lineIndex,
                    text = text,
                    charStart = word.charStart,
                    charEnd = word.charEnd,
                    boundingBox = word.boundingBox,
                    isWordFallback = true,
                    isRtl = containsRtlCodePoint(text)
                )
            )
            return
        }

        // Partition logical Unicode word into valid grapheme clusters so combining marks,
        // Bengali/Devanagari conjuncts/vowel signs, Arabic marks, and surrogate pairs stay intact.
        val graphemeRanges = splitIntoGraphemeClusterRanges(text)
        val builtForWord = mutableListOf<PdfTextSelectionUnit>()
        var allClustersMapped = true

        for ((gStart, gEnd) in graphemeRanges) {
            val overlappingGlyphs = word.glyphs.filter { glyph ->
                glyph.charEndInWord > gStart && glyph.charStartInWord < gEnd
            }
            val mergedBox = OcrBoundingBox.merge(overlappingGlyphs.map { it.boundingBox })
            if (mergedBox == null || !mergedBox.isValid) {
                allClustersMapped = false
                break
            }
            val clusterText = text.substring(gStart, gEnd)
            val isRtl = overlappingGlyphs.any { it.isRtl } || containsRtlCodePoint(clusterText)
            builtForWord.add(
                PdfTextSelectionUnit(
                    unitIndex = outUnits.size + builtForWord.size,
                    wordIndex = word.wordIndex,
                    lineIndex = word.lineIndex,
                    text = clusterText,
                    charStart = word.charStart + gStart,
                    charEnd = word.charStart + gEnd,
                    boundingBox = mergedBox,
                    isWordFallback = false,
                    isRtl = isRtl
                )
            )
        }

        if (allClustersMapped && builtForWord.isNotEmpty()) {
            outUnits.addAll(builtForWord)
        } else {
            outUnits.add(
                PdfTextSelectionUnit(
                    unitIndex = outUnits.size,
                    wordIndex = word.wordIndex,
                    lineIndex = word.lineIndex,
                    text = text,
                    charStart = word.charStart,
                    charEnd = word.charEnd,
                    boundingBox = word.boundingBox,
                    isWordFallback = true,
                    isRtl = containsRtlCodePoint(text)
                )
            )
        }
    }

    /**
     * Splits [text] into valid Unicode grapheme cluster index pairs `(start, end)`.
     * Keeps Indic virama/halant conjuncts (e.g., Bengali/Devanagari `C + ্/् + C`) together
     * along with combining marks so handles never break inside a visual ligature/cluster.
     */
    fun splitIntoGraphemeClusterRanges(text: String): List<Pair<Int, Int>> {
        if (text.isEmpty()) return emptyList()
        val iterator = BreakIterator.getCharacterInstance()
        iterator.setText(text)
        val rawRanges = mutableListOf<Pair<Int, Int>>()
        var start = iterator.first()
        var end = iterator.next()
        while (end != BreakIterator.DONE) {
            if (end > start) {
                rawRanges.add(start to end)
            }
            start = end
            end = iterator.next()
        }
        if (rawRanges.isEmpty()) return listOf(0 to text.length)

        // Merge across Indic virama/halant (e.g., U+094D Devanagari, U+09CD Bengali, U+0ACD Gujarati, U+0A4D Gurmukhi)
        val merged = mutableListOf<Pair<Int, Int>>()
        for (range in rawRanges) {
            if (merged.isNotEmpty()) {
                val prev = merged.last()
                val prevText = text.substring(prev.first, prev.second)
                val lastChar = prevText.last()
                if (isIndicVirama(lastChar) || lastChar == '\u200D') {
                    merged[merged.lastIndex] = prev.first to range.second
                    continue
                }
            }
            merged.add(range)
        }
        return merged
    }

    private fun isIndicVirama(ch: Char): Boolean = when (ch) {
        '\u094D', // Devanagari Virama
        '\u09CD', // Bengali Hasanta
        '\u0A4D', // Gurmukhi Virama
        '\u0ACD', // Gujarati Virama
        '\u0B4D', // Oriya Virama
        '\u0BCD', // Tamil Virama
        '\u0C4D', // Telugu Virama
        '\u0CCD', // Kannada Virama
        '\u0D4D', // Malayalam Virama
        '\u0DCA'  // Sinhala Al-Lakuna
        -> true
        else -> false
    }

    private fun containsRtlCodePoint(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val dir = Character.getDirectionality(cp)
            if (dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT ||
                dir == Character.DIRECTIONALITY_RIGHT_TO_LEFT_ARABIC
            ) {
                return true
            }
            i += Character.charCount(cp)
        }
        return false
    }

    /**
     * Geometric hit-test finding the word directly under `(normX, normY)` in `[0..1]` visual page
     * space, with a small finger-friendly hit margin [tolerance]. Returns `null` if the user touched
     * blank page whitespace.
     */
    fun hitTestWord(
        layer: PdfPageTextLayer,
        normX: Float,
        normY: Float,
        tolerance: Float = 0.022f
    ): PdfTextWordBox? {
        if (!layer.hasSelectableText) return null
        // 1. Direct containment match first
        val exact = layer.words.firstOrNull { it.boundingBox.contains(normX, normY, padding = 0f) }
        if (exact != null) return exact

        // 2. Nearest word within touch tolerance
        var bestWord: PdfTextWordBox? = null
        var bestDist = Float.POSITIVE_INFINITY
        for (word in layer.words) {
            val b = word.boundingBox
            if (!b.contains(normX, normY, padding = tolerance)) continue
            val dx = when {
                normX < b.left -> b.left - normX
                normX > b.right -> normX - b.right
                else -> 0f
            }
            val dy = when {
                normY < b.top -> b.top - normY
                normY > b.bottom -> normY - b.bottom
                else -> 0f
            }
            val dist = hypot(dx, dy)
            if (dist < bestDist) {
                bestDist = dist
                bestWord = word
            }
        }
        return bestWord
    }

    /**
     * Resolves the closest [PdfTextSelectionUnit] on [layer] for handle-dragging at `(normX, normY)`.
     * Prioritizes the visual line matching `normY` before comparing horizontal distance so dragging
     * along a line feels crisp and predictable without jumping onto adjacent lines.
     */
    fun hitTestSelectionUnit(
        layer: PdfPageTextLayer,
        normX: Float,
        normY: Float
    ): PdfTextSelectionUnit? {
        val units = resolveEffectiveSelectionUnits(layer)
        if (units.isEmpty()) return null

        // Exact box containment wins immediately
        val exact = units.firstOrNull { it.boundingBox.contains(normX, normY, padding = 0f) }
        if (exact != null) return exact

        // Find the closest visual line vertically first
        val bestLine = layer.lines.minByOrNull { line ->
            val b = line.boundingBox
            when {
                normY < b.top -> b.top - normY
                normY > b.bottom -> normY - b.bottom
                else -> abs(normY - b.centerY) * 0.25f
            }
        }

        val candidates = if (bestLine != null) {
            val lineUnits = units.filter { it.lineIndex == bestLine.lineIndex }
            if (lineUnits.isNotEmpty()) lineUnits else units
        } else {
            units
        }

        return candidates.minByOrNull { unit ->
            val b = unit.boundingBox
            val dx = when {
                normX < b.left -> b.left - normX
                normX > b.right -> normX - b.right
                else -> abs(normX - b.centerX) * 0.25f
            }
            val dy = when {
                normY < b.top -> b.top - normY
                normY > b.bottom -> normY - b.bottom
                else -> 0f
            }
            dx + dy * 2.5f
        }
    }

    /**
     * Long-press word selection at `(normX, normY)` in normalized visual page coordinates.
     * Selects all selection units belonging to the hit word.
     */
    fun selectWordAt(
        layer: PdfPageTextLayer,
        normX: Float,
        normY: Float,
        tolerance: Float = 0.022f
    ): PdfTextSelectionState? {
        val word = hitTestWord(layer, normX, normY, tolerance) ?: return null
        val units = resolveEffectiveSelectionUnits(layer)
        val wordUnits = units.filter { it.wordIndex == word.wordIndex }
        if (wordUnits.isEmpty()) return null
        return buildSelectionForUnitRange(
            layer = layer,
            anchorUnitIndex = wordUnits.first().unitIndex,
            focusUnitIndex = wordUnits.last().unitIndex
        )
    }

    /**
     * Builds a geometry-accurate [PdfTextSelectionState] spanning `[min(anchor, focus), max(anchor, focus)]`
     * with per-line merged highlight boxes built strictly from the actual selected unit boxes.
     */
    fun buildSelectionForUnitRange(
        layer: PdfPageTextLayer,
        anchorUnitIndex: Int,
        focusUnitIndex: Int
    ): PdfTextSelectionState? {
        val units = resolveEffectiveSelectionUnits(layer)
        if (units.isEmpty()) return null

        val clampedAnchor = anchorUnitIndex.coerceIn(0, units.lastIndex)
        val clampedFocus = focusUnitIndex.coerceIn(0, units.lastIndex)
        val startUnitIdx = min(clampedAnchor, clampedFocus)
        val endUnitIdx = max(clampedAnchor, clampedFocus)

        val selectedUnits = units.subList(startUnitIdx, endUnitIdx + 1)
        if (selectedUnits.isEmpty()) return null

        val charStart = selectedUnits.first().charStart.coerceIn(0, layer.fullText.length)
        val charEnd = selectedUnits.last().charEnd.coerceIn(charStart, layer.fullText.length)
        val selectedText = layer.fullText.substring(charStart, charEnd)
        if (selectedText.isEmpty()) return null

        // Merge highlight boxes strictly per visual line using actual selected unit bounding boxes,
        // splitting across multi-column gutters and never forming a single union rect across lines.
        val perLine = LinkedHashMap<Int, MutableList<OcrBoundingBox>>()
        for (unit in selectedUnits) {
            if (unit.boundingBox.isValid) {
                perLine.getOrPut(unit.lineIndex) { mutableListOf() }.add(unit.boundingBox)
            }
        }
        val highlightBoxes = perLine.values.flatMap { lineBoxes ->
            PdfTextSearchEngine.mergeContiguousLineHighlightBoxes(lineBoxes)
        }
        if (highlightBoxes.isEmpty()) return null

        val firstUnit = selectedUnits.first()
        val lastUnit = selectedUnits.last()

        // Start handle sits at the leading bottom corner of the first selected unit;
        // End handle sits at the trailing bottom corner of the last selected unit (RTL-aware).
        val startHandleX = if (firstUnit.isRtl) firstUnit.boundingBox.right else firstUnit.boundingBox.left
        val startHandleY = firstUnit.boundingBox.bottom
        val endHandleX = if (lastUnit.isRtl) lastUnit.boundingBox.left else lastUnit.boundingBox.right
        val endHandleY = lastUnit.boundingBox.bottom

        return PdfTextSelectionState(
            pageIndex = layer.pageIndex,
            anchorUnitIndex = clampedAnchor,
            focusUnitIndex = clampedFocus,
            range = PdfTextCharacterRange(
                pageIndex = layer.pageIndex,
                startUnitIndex = startUnitIdx,
                endUnitIndex = endUnitIdx,
                charStart = charStart,
                charEnd = charEnd
            ),
            selectedText = selectedText,
            highlightBoxes = highlightBoxes,
            startHandlePoint = startHandleX to startHandleY,
            endHandlePoint = endHandleX to endHandleY,
            isWordLevelFallback = selectedUnits.all { it.isWordFallback }
        )
    }

    /**
     * Selects all selectable text on [layer] (current page only — never bleeds across pages).
     */
    fun selectAllOnPage(layer: PdfPageTextLayer): PdfTextSelectionState? {
        val units = resolveEffectiveSelectionUnits(layer)
        if (units.isEmpty()) return null
        return buildSelectionForUnitRange(
            layer = layer,
            anchorUnitIndex = 0,
            focusUnitIndex = units.lastIndex
        )
    }

    /**
     * Returns [PdfPageTextLayer.selectionUnits] if already built, or lazily derives word-level
     * selection units if a caller constructed [PdfPageTextLayer] manually without populating them.
     */
    fun resolveEffectiveSelectionUnits(layer: PdfPageTextLayer): List<PdfTextSelectionUnit> {
        if (layer.selectionUnits.isNotEmpty()) return layer.selectionUnits
        if (layer.words.isEmpty()) return emptyList()
        val out = mutableListOf<PdfTextSelectionUnit>()
        for (word in layer.words) {
            appendSelectionUnitsForWord(word, out)
        }
        return out
    }

    /**
     * Groups contiguous visual lines into logical [PdfTextBlockBox] paragraphs/columns.
     */
    fun groupLinesIntoBlocks(lines: List<PdfTextLineBox>): List<PdfTextBlockBox> {
        if (lines.isEmpty()) return emptyList()

        val clusters = mutableListOf<MutableList<PdfTextLineBox>>()

        for (line in lines) {
            val matchingCluster = clusters.lastOrNull { cluster ->
                canAppendLineToCluster(cluster, line)
            }

            if (matchingCluster != null) {
                matchingCluster.add(line)
            } else {
                clusters.add(mutableListOf(line))
            }
        }

        return clusters.mapIndexedNotNull { idx, clusterLines ->
            val mergedBox = OcrBoundingBox.merge(clusterLines.map { it.boundingBox }) ?: return@mapIndexedNotNull null
            PdfTextBlockBox(
                blockIndex = idx,
                text = clusterLines.joinToString("\n") { it.text },
                boundingBox = mergedBox,
                lines = clusterLines
            )
        }
    }

    private fun canAppendLineToCluster(
        cluster: List<PdfTextLineBox>,
        candidate: PdfTextLineBox
    ): Boolean {
        val last = cluster.last()
        val a = last.boundingBox
        val b = candidate.boundingBox

        val avgLineH = ((a.height + b.height) / 2f).coerceAtLeast(0.010f)
        val verticalGap = b.top - a.bottom
        if (verticalGap > avgLineH * 1.45f || verticalGap < -avgLineH * 0.35f) {
            return false
        }

        val maxH = max(a.height, b.height).coerceAtLeast(0.001f)
        val minH = min(a.height, b.height).coerceAtLeast(0.001f)
        if (maxH / minH > 1.35f) {
            return false
        }

        if (abs(a.left - b.left) > 0.025f) {
            return false
        }

        val overlap = min(a.right, b.right) - max(a.left, b.left)
        if (overlap <= 0f) {
            return false
        }
        if (b.width > a.width * 1.35f + 0.02f) {
            return false
        }

        if (cluster.size >= 2) {
            val prev = cluster[cluster.size - 2].boundingBox
            val prevGap = a.top - prev.bottom
            if (abs(verticalGap - prevGap) > avgLineH * 0.45f) {
                return false
            }
        }

        return true
    }
}
