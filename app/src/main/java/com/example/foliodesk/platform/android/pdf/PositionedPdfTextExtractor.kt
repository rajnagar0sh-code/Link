package com.example.foliodesk.platform.android.pdf

import com.example.foliodesk.core.shared.domain.viewer.PdfPageCoordinateMapper
import com.example.foliodesk.core.shared.domain.viewer.PdfPageTextLayer
import com.example.foliodesk.core.shared.domain.viewer.PdfRawExtractedWord
import com.example.foliodesk.core.shared.domain.viewer.PdfTextGlyphBox
import com.example.foliodesk.core.shared.domain.viewer.PdfTextSelectionHelper
import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import com.example.foliodesk.core.shared.ocr.OcrTextSource
import com.example.foliodesk.platform.android.processing.AndroidPdfFileIo
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.text.PDFTextStripper
import com.tom_roush.pdfbox.text.TextPosition
import java.io.StringWriter
import java.text.Bidi
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

/**
 * Extracts structured word-level AND glyph-level text and normalized upright visual bounding boxes
 * `[0..1]` from any PDF page (both native digital PDFs and OCR-generated searchable PDFs).
 *
 * Coordinate & height guarantees (Phase 2.6):
 * - Projects glyph corners consistently from PDF user space through `cropBox` and `page.rotation`
 *   (0°, 90°, 180°, 270°) without mixing rotated display metrics with unrotated user coordinates.
 * - Uses actual `TextPosition.textMatrix` em-scale and `PDFontDescriptor` ascent/descent/capHeight
 *   metrics with sanity bounds against malformed `/FontBBox` or inflated `heightDir` values while
 *   preserving legitimate tall Indic vowel signs, matras, Arabic marks, and large headings.
 * - Sanitizes single-glyph height outliers against word/page median heights so malformed glyphs
 *   cannot inflate word boxes, selection rectangles, search highlights, or merge adjacent lines.
 * - Falls back honestly to word-level boxes whenever per-glyph geometry is invalid.
 */
class PositionedPdfTextExtractor {

    fun extractPageLayer(
        document: PDDocument,
        pageIndex: Int,
        source: OcrTextSource = OcrTextSource.EMBEDDED
    ): PdfPageTextLayer {
        if (pageIndex !in 0 until document.numberOfPages) {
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

        val page = document.getPage(pageIndex)
        val collector = PageWordCollectorStripper(page)
        collector.startPage = pageIndex + 1
        collector.endPage = pageIndex + 1
        collector.sortByPosition = true

        runCatching {
            val sink = StringWriter()
            collector.writeText(document, sink)
        }

        val sanitizedWords = sanitizePageWordOutliers(collector.collectedWords)

        return PdfTextSelectionHelper.buildPageTextLayerWithGlyphs(
            pageIndex = pageIndex,
            source = source,
            rawWords = sanitizedWords
        )
    }

    fun extractAllPageLayers(
        document: PDDocument,
        source: OcrTextSource = OcrTextSource.EMBEDDED
    ): List<PdfPageTextLayer> {
        val count = document.numberOfPages
        val layers = ArrayList<PdfPageTextLayer>(count.coerceAtLeast(0))
        for (i in 0 until count) {
            layers.add(extractPageLayer(document, i, source))
        }
        return layers
    }

    private class PageWordCollectorStripper(
        page: PDPage
    ) : PDFTextStripper() {

        private val cropBox = page.cropBox ?: page.mediaBox
        private val boxW = cropBox.width.coerceAtLeast(1f)
        private val boxH = cropBox.height.coerceAtLeast(1f)
        private val rotation = AndroidPdfFileIo.normalizeRotation(page.rotation)
        private val visualWidthPts = if (rotation == 90 || rotation == 270) boxH else boxW
        private val visualHeightPts = if (rotation == 90 || rotation == 270) boxW else boxH

        val collectedWords = mutableListOf<PdfRawExtractedWord>()

        private data class ProjectedGlyph(
            val box: OcrBoundingBox,
            val advDx: Float,
            val advDy: Float
        ) {
            val isVerticalVisual: Boolean
                get() = abs(advDy) > abs(advDx)
        }

        override fun writeString(text: String?, textPositions: MutableList<TextPosition>?) {
            if (textPositions.isNullOrEmpty()) return

            val currentWordText = StringBuilder()
            val currentWordVisualGlyphs = mutableListOf<Pair<String, OcrBoundingBox>>()
            var currentWordIsVertical = false
            var lastGlyph: ProjectedGlyph? = null

            fun flushCurrentWord() {
                val rawWord = currentWordText.toString().trim()
                if (rawWord.isNotEmpty() && currentWordVisualGlyphs.isNotEmpty()) {
                    val sanitizedGlyphs = if (currentWordIsVertical) {
                        currentWordVisualGlyphs
                    } else {
                        sanitizeWordGlyphHeights(currentWordVisualGlyphs)
                    }
                    val mergedWordBox = OcrBoundingBox.merge(sanitizedGlyphs.map { it.second })
                    if (mergedWordBox != null && mergedWordBox.isValid) {
                        val (logicalWord, logicalGlyphs) = normalizeVisualWordAndGlyphs(
                            visualWord = rawWord,
                            visualGlyphs = sanitizedGlyphs
                        )
                        val validGlyphs = if (areWordGlyphsGeometricallyConsistent(logicalGlyphs, mergedWordBox)) {
                            logicalGlyphs
                        } else {
                            // Honest word-level fallback when sub-word glyph boxes are inconsistent
                            emptyList()
                        }
                        if (logicalWord.isNotEmpty()) {
                            collectedWords.add(
                                PdfRawExtractedWord(
                                    text = logicalWord,
                                    boundingBox = mergedWordBox.clamped(),
                                    glyphs = validGlyphs
                                )
                            )
                        }
                    }
                }
                currentWordText.clear()
                currentWordVisualGlyphs.clear()
            }

            for (tp in textPositions) {
                val glyphStr = tp.unicode.orEmpty()
                if (glyphStr.isEmpty() || glyphStr.all { it.isWhitespace() || it.isISOControl() }) {
                    flushCurrentWord()
                    lastGlyph = null
                    continue
                }

                val projected = textPositionToProjectedGlyph(tp) ?: continue
                val glyphBox = projected.box

                // Split into a new word if orientation changes or there is a clear along-axis space or cross-axis line break
                val prev = lastGlyph
                if (prev != null && currentWordText.isNotEmpty()) {
                    val orientationChanged = prev.isVerticalVisual != projected.isVerticalVisual
                    if (orientationChanged) {
                        flushCurrentWord()
                    } else if (projected.isVerticalVisual) {
                        val alongGap = if (projected.advDy >= 0f) {
                            glyphBox.top - prev.box.bottom
                        } else {
                            prev.box.top - glyphBox.bottom
                        }
                        val crossShift = abs(glyphBox.centerX - prev.box.centerX)
                        val thickness = min(prev.box.width, glyphBox.width).coerceIn(0.006f, 0.12f)
                        val spaceThreshold = max(
                            (abs(tp.widthOfSpace) / visualHeightPts).coerceIn(0.0025f, 0.025f) * 0.45f,
                            thickness * 0.30f
                        )
                        val lineBreakThreshold = thickness.coerceAtLeast(0.006f) * 0.70f
                        if (alongGap > spaceThreshold || crossShift > lineBreakThreshold) {
                            flushCurrentWord()
                        }
                    } else {
                        val alongGap = if (projected.advDx >= 0f) {
                            glyphBox.left - prev.box.right
                        } else {
                            prev.box.left - glyphBox.right
                        }
                        val crossShift = abs(glyphBox.centerY - prev.box.centerY)
                        val thickness = min(prev.box.height, glyphBox.height).coerceIn(0.006f, 0.12f)
                        val spaceThreshold = max(
                            (abs(tp.widthOfSpace) / visualWidthPts).coerceIn(0.0025f, 0.025f) * 0.45f,
                            thickness * 0.30f
                        )
                        val lineBreakThreshold = thickness.coerceAtLeast(0.006f) * 0.70f
                        if (alongGap > spaceThreshold || crossShift > lineBreakThreshold) {
                            flushCurrentWord()
                        }
                    }
                }

                if (currentWordText.isEmpty()) {
                    currentWordIsVertical = projected.isVerticalVisual
                }
                currentWordText.append(glyphStr)
                currentWordVisualGlyphs.add(glyphStr to glyphBox)
                lastGlyph = projected
            }

            flushCurrentWord()
        }

        /**
         * Projects a CropBox-local point `(pdfX, pdfY)` from PDFBox `TextPosition.textMatrix`
         * (which `LegacyPDFStreamEngine` already translates by `(-cropBox.lowerLeftX, -cropBox.lowerLeftY)`)
         * into upright visual normalized `[0..1]` coordinates accounting for clockwise `page.rotation`.
         */
        private fun pdfPointToNormalizedVisual(pdfX: Float, pdfY: Float): Pair<Float, Float> =
            PdfPageCoordinateMapper.pdfCropLocalPointToNormalizedVisual(
                cropLocalX = pdfX,
                cropLocalY = pdfY,
                cropBoxWidthPts = boxW,
                cropBoxHeightPts = boxH,
                rotationDegrees = rotation
            )

        /**
         * Computes a tight, rotation-consistent visual normalized bounding box and visual advance
         * vector for [tp] strictly in PDF user space before projecting its 4 corners through
         * [pdfPointToNormalizedVisual].
         */
        private fun textPositionToProjectedGlyph(tp: TextPosition): ProjectedGlyph? {
            val tm = tp.textMatrix ?: return null
            val originX = tm.translateX
            val originY = tm.translateY
            if (!originX.isFinite() || !originY.isFinite()) return null

            // Basis vectors in PDF user space derived directly from textRenderingMatrix
            val advVecX = tm.scaleX
            val advVecY = tm.shearY
            val advLen = hypot(advVecX, advVecY)
            val (ux, uy) = if (advLen.isFinite() && advLen > 1e-4f) {
                (advVecX / advLen) to (advVecY / advLen)
            } else {
                1f to 0f
            }

            val upVecX = tm.shearX
            val upVecY = tm.scaleY
            val upLen = hypot(upVecX, upVecY)
            val (vx, vy) = if (upLen.isFinite() && upLen > 1e-4f) {
                (upVecX / upLen) to (upVecY / upLen)
            } else {
                (-uy) to ux
            }

            // Effective rendered em-height in PDF user points (immune to CTM scaling illusions)
            val rawFontSizeInPt = abs(tp.fontSizeInPt).takeIf { it.isFinite() && it > 0.5f }
            val emPts = when {
                upLen.isFinite() && upLen in 1.0f..(max(boxW, boxH) * 0.35f) -> upLen
                rawFontSizeInPt != null && rawFontSizeInPt <= max(boxW, boxH) * 0.35f -> rawFontSizeInPt
                else -> 11f
            }

            // Actual font metrics (ascent / descent / capHeight) with sanity validation against broken /FontBBox
            val fd = runCatching { tp.font?.fontDescriptor }.getOrNull()
            val fdAscentRatio = fd?.ascent?.takeIf { it.isFinite() }?.let { it / 1000f }
                ?.takeIf { it in 0.50f..1.35f }
            val fdDescentRatio = fd?.descent?.takeIf { it.isFinite() }?.let { abs(it) / 1000f }
                ?.takeIf { it in 0.08f..0.45f }
            val fdCapRatio = fd?.capHeight?.takeIf { it.isFinite() }?.let { it / 1000f }
                ?.takeIf { it in 0.45f..1.10f }

            val metricAscentRatio = fdAscentRatio
                ?: fdCapRatio?.let { (it * 1.18f).coerceIn(0.75f, 1.05f) }
                ?: 0.88f
            val metricDescentRatio = fdDescentRatio ?: 0.22f

            // Validate PDFBox heightDir strictly relative to true emPts so corrupt CID font boxes cannot explode
            val rawHeightDir = abs(tp.heightDir).takeIf { it.isFinite() && it > 0.5f }
            val saneHeightDir = rawHeightDir?.takeIf { it in (emPts * 0.32f)..(emPts * 1.32f) }

            val ascentPts = if (saneHeightDir != null) {
                max(saneHeightDir, emPts * min(metricAscentRatio, 0.90f)).coerceAtMost(emPts * 1.32f)
            } else {
                emPts * metricAscentRatio
            }
            val descentPts = (emPts * metricDescentRatio).coerceIn(emPts * 0.14f, emPts * 0.38f)

            // Advance width in PDF user points
            val rawWidth = abs(tp.widthDirAdj).takeIf { it.isFinite() && it > 0.15f }
                ?: abs(tp.width).takeIf { it.isFinite() && it > 0.15f }
                ?: (emPts * 0.42f)
            val maxReasonableGlyphWidth = max(emPts * 4.5f, min(visualWidthPts, visualHeightPts) * 0.35f)
            val advancePts = rawWidth.coerceIn(0.5f, maxReasonableGlyphWidth)

            // Project all 4 glyph corners through the single unified cropBox + rotation transform
            val c0 = pdfPointToNormalizedVisual(
                originX - descentPts * vx,
                originY - descentPts * vy
            )
            val c1 = pdfPointToNormalizedVisual(
                originX + ascentPts * vx,
                originY + ascentPts * vy
            )
            val c2 = pdfPointToNormalizedVisual(
                originX + advancePts * ux - descentPts * vx,
                originY + advancePts * uy - descentPts * vy
            )
            val c3 = pdfPointToNormalizedVisual(
                originX + advancePts * ux + ascentPts * vx,
                originY + advancePts * uy + ascentPts * vy
            )

            val rawLeft = minOf(c0.first, c1.first, c2.first, c3.first)
            val rawRight = maxOf(c0.first, c1.first, c2.first, c3.first)
            val rawTop = minOf(c0.second, c1.second, c2.second, c3.second)
            val rawBottom = maxOf(c0.second, c1.second, c2.second, c3.second)

            // Reject glyphs completely outside the visible cropBox
            if (rawRight <= 0f || rawLeft >= 1f || rawBottom <= 0f || rawTop >= 1f) {
                return null
            }

            val left = rawLeft.coerceIn(0f, 1f)
            val right = rawRight.coerceIn(left, 1f)
            val top = rawTop.coerceIn(0f, 1f)
            val bottom = rawBottom.coerceIn(top, 1f)

            val normW = right - left
            val normH = bottom - top
            if (min(normW, normH) < 0.0004f || max(normW, normH) < 0.002f) return null

            val visAdvDx = c2.first - c0.first
            val visAdvDy = c2.second - c0.second
            val isVerticalVisual = abs(visAdvDy) > abs(visAdvDx)

            // Guard against genuinely corrupt single-glyph geometry claiming an absurd page fraction
            val visualThickness = if (isVerticalVisual) normW else normH
            val thicknessAxisPts = if (isVerticalVisual) visualWidthPts else visualHeightPts
            if (visualThickness > MAX_SANE_NORMALIZED_GLYPH_HEIGHT && emPts < thicknessAxisPts * 0.15f) {
                return null
            }

            return ProjectedGlyph(
                box = OcrBoundingBox(left = left, top = top, right = right, bottom = bottom),
                advDx = visAdvDx,
                advDy = visAdvDy
            )
        }

        /**
         * Converts visual-order PDF glyphs into logical Unicode order while keeping every logical
         * character paired with its actual visual [OcrBoundingBox].
         */
        private fun normalizeVisualWordAndGlyphs(
            visualWord: String,
            visualGlyphs: List<Pair<String, OcrBoundingBox>>
        ): Pair<String, List<PdfTextGlyphBox>> {
            if (visualWord.isEmpty()) return "" to emptyList()

            val chars = visualWord.toCharArray()
            if (!Bidi.requiresBidi(chars, 0, chars.size)) {
                val glyphs = mutableListOf<PdfTextGlyphBox>()
                var cursor = 0
                for ((gText, gBox) in visualGlyphs) {
                    val clean = gText.filterNot { it.isISOControl() }
                    if (clean.isEmpty()) continue
                    val start = cursor
                    val end = (cursor + clean.length).coerceAtMost(visualWord.length)
                    if (end > start) {
                        glyphs.add(
                            PdfTextGlyphBox(
                                text = visualWord.substring(start, end),
                                boundingBox = gBox.clamped(),
                                charStartInWord = start,
                                charEndInWord = end,
                                isRtl = false
                            )
                        )
                        cursor = end
                    }
                }
                return visualWord to glyphs
            }

            // Build per-codepoint box map in visual order so BiDi reversal preserves true visual glyph boxes
            val visualCodePoints = mutableListOf<Pair<Int, OcrBoundingBox>>()
            for ((gText, gBox) in visualGlyphs) {
                var i = 0
                while (i < gText.length) {
                    val cp = gText.codePointAt(i)
                    if (!Character.isISOControl(cp)) {
                        visualCodePoints.add(cp to gBox.clamped())
                    }
                    i += Character.charCount(cp)
                }
            }

            val bidi = Bidi(visualWord, Bidi.DIRECTION_DEFAULT_LEFT_TO_RIGHT)
            val runCount = bidi.runCount
            if (runCount <= 0) return visualWord to emptyList()

            val runs = Array<Triple<String, Int, List<Pair<Int, OcrBoundingBox>>>>(runCount) { idx ->
                val start = bidi.getRunStart(idx)
                val limit = bidi.getRunLimit(idx)
                val runText = visualWord.substring(start, limit)
                val runSlice = sliceCodePointsForCharRange(visualWord, visualCodePoints, start, limit)
                Triple(runText, bidi.getRunLevel(idx), runSlice)
            }
            val levels = ByteArray(runCount) { idx -> runs[idx].second.toByte() }
            Bidi.reorderVisually(levels, 0, runs, 0, runCount)

            val outText = StringBuilder(visualWord.length)
            val outGlyphs = mutableListOf<PdfTextGlyphBox>()
            for ((runText, level, runCps) in runs) {
                val isRtlRun = (level and 1) == 1
                if (isRtlRun) {
                    if (runCps.isNotEmpty()) {
                        for (j in runCps.lastIndex downTo 0) {
                            val (cp, box) = runCps[j]
                            val start = outText.length
                            outText.appendCodePoint(cp)
                            val end = outText.length
                            outGlyphs.add(
                                PdfTextGlyphBox(
                                    text = outText.substring(start, end),
                                    boundingBox = box,
                                    charStartInWord = start,
                                    charEndInWord = end,
                                    isRtl = true
                                )
                            )
                        }
                    } else {
                        val cps = mutableListOf<Int>()
                        var i = 0
                        while (i < runText.length) {
                            val cp = runText.codePointAt(i)
                            cps.add(cp)
                            i += Character.charCount(cp)
                        }
                        for (j in cps.lastIndex downTo 0) {
                            outText.appendCodePoint(cps[j])
                        }
                    }
                } else {
                    if (runCps.isNotEmpty()) {
                        for ((cp, box) in runCps) {
                            val start = outText.length
                            outText.appendCodePoint(cp)
                            val end = outText.length
                            outGlyphs.add(
                                PdfTextGlyphBox(
                                    text = outText.substring(start, end),
                                    boundingBox = box,
                                    charStartInWord = start,
                                    charEndInWord = end,
                                    isRtl = false
                                )
                            )
                        }
                    } else {
                        outText.append(runText)
                    }
                }
            }
            return outText.toString() to outGlyphs
        }

        private fun sliceCodePointsForCharRange(
            source: String,
            visualCodePoints: List<Pair<Int, OcrBoundingBox>>,
            charStart: Int,
            charLimit: Int
        ): List<Pair<Int, OcrBoundingBox>> {
            if (visualCodePoints.isEmpty()) return emptyList()
            val result = mutableListOf<Pair<Int, OcrBoundingBox>>()
            var charCursor = 0
            var cpIdx = 0
            while (charCursor < source.length && cpIdx < visualCodePoints.size) {
                val cp = source.codePointAt(charCursor)
                val step = Character.charCount(cp)
                if (charCursor >= charStart && charCursor < charLimit) {
                    result.add(visualCodePoints[cpIdx])
                }
                charCursor += step
                cpIdx++
            }
            return result
        }
    }

    companion object {
        // An ordinary glyph should never exceed 28% of page height unless its true emPts is massive.
        private const val MAX_SANE_NORMALIZED_GLYPH_HEIGHT = 0.28f

        /**
         * Clamps any single malformed glyph whose vertical span is wildly taller than its sibling
         * glyphs in the same word, preventing a single corrupt metric from inflating the word box.
         */
        internal fun sanitizeWordGlyphHeights(
            glyphs: List<Pair<String, OcrBoundingBox>>
        ): List<Pair<String, OcrBoundingBox>> {
            if (glyphs.size < 3) return glyphs
            val heights = glyphs.map { it.second.height }.sorted()
            val medianH = heights[heights.size / 2].coerceAtLeast(0.004f)
            val tops = glyphs.map { it.second.top }.sorted()
            val bottoms = glyphs.map { it.second.bottom }.sorted()
            val medianTop = tops[tops.size / 2]
            val medianBottom = bottoms[bottoms.size / 2]
            val maxAllowedH = max(medianH * 2.1f, 0.045f)

            return glyphs.map { (text, box) ->
                if (box.height > maxAllowedH) {
                    val clampedTop = max(box.top, (medianTop - medianH * 0.35f).coerceAtLeast(0f))
                    val clampedBottom = min(box.bottom, (medianBottom + medianH * 0.35f).coerceAtMost(1f))
                    if (clampedBottom > clampedTop + 0.002f) {
                        text to OcrBoundingBox(box.left, clampedTop, box.right, clampedBottom).clamped()
                    } else {
                        text to box
                    }
                } else {
                    text to box
                }
            }
        }

        /**
         * Verifies that extracted glyph boxes are geometrically plausible relative to their word
         * box; if malformed, returns `false` so selection cleanly falls back to honest word units.
         */
        internal fun areWordGlyphsGeometricallyConsistent(
            glyphs: List<PdfTextGlyphBox>,
            wordBox: OcrBoundingBox
        ): Boolean {
            if (glyphs.isEmpty()) return false
            if (!wordBox.isValid) return false
            return glyphs.all { g ->
                g.boundingBox.isValid &&
                    g.boundingBox.height <= max(wordBox.height * 1.5f, 0.05f)
            }
        }

        /**
         * Guards against isolated malformed word boxes on a page (e.g., an individual corrupt font
         * metric producing a box 4x taller than surrounding same-line text) without clipping real
         * headings or Indic/Arabic marks.
         */
        internal fun sanitizePageWordOutliers(
            words: List<PdfRawExtractedWord>
        ): List<PdfRawExtractedWord> {
            if (words.size < 4) return words
            val sortedHeights = words.map { it.boundingBox.height }.sorted()
            val pageMedianH = sortedHeights[sortedHeights.size / 2].coerceAtLeast(0.006f)
            val extremeHeightThreshold = max(pageMedianH * 5.0f, 0.22f)

            return words.map { word ->
                val b = word.boundingBox
                if (b.height > extremeHeightThreshold && word.text.length <= 24) {
                    // Check if any immediate horizontal neighbor sits on a much tighter band
                    val neighbors = words.filter { other ->
                        other !== word &&
                            other.boundingBox.height < extremeHeightThreshold &&
                            other.boundingBox.top >= b.top - pageMedianH &&
                            other.boundingBox.bottom <= b.bottom + pageMedianH &&
                            min(abs(other.boundingBox.left - b.right), abs(b.left - other.boundingBox.right)) < 0.12f
                    }
                    if (neighbors.isNotEmpty()) {
                        val nTop = neighbors.minOf { it.boundingBox.top }
                        val nBottom = neighbors.maxOf { it.boundingBox.bottom }
                        val fixedBox = OcrBoundingBox(b.left, nTop, b.right, nBottom).clamped()
                        word.copy(boundingBox = fixedBox, glyphs = emptyList())
                    } else {
                        word
                    }
                } else {
                    word
                }
            }
        }
    }
}
