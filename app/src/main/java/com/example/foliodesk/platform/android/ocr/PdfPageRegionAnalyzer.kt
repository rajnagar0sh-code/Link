package com.example.foliodesk.platform.android.ocr

import android.graphics.Bitmap
import android.graphics.Color
import com.example.foliodesk.core.shared.ocr.EmbeddedWordBox
import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import com.example.foliodesk.core.shared.ocr.OcrCandidateRegion
import com.example.foliodesk.core.shared.ocr.OcrMixedContentMerger
import com.example.foliodesk.core.shared.ocr.OcrPageContentClassification
import com.example.foliodesk.core.shared.ocr.OcrRegionSourceType
import com.example.foliodesk.core.shared.ocr.PdfPageStructuralSignals
import com.example.foliodesk.platform.android.pdf.PositionedPdfTextExtractor
import com.example.foliodesk.platform.android.processing.AndroidPdfFileIo
import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSNumber
import com.tom_roush.pdfbox.pdfparser.PDFStreamParser
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.util.Matrix
import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Full structural analysis of a single PDF page before OCR execution.
 */
data class PdfPageOcrAnalysis(
    val pageIndex: Int,
    val classification: OcrPageContentClassification,
    val embeddedFullText: String,
    val embeddedWordBoxes: List<EmbeddedWordBox>,
    val hasMeaningfulEmbeddedText: Boolean,
    val candidateImageRegions: List<OcrCandidateRegion>,
    val hasEmbeddedImageResources: Boolean,
    val requiresFullPageFallback: Boolean,
    val structuralSignals: PdfPageStructuralSignals = PdfPageStructuralSignals(),
    val requiresVisualInkInspection: Boolean = false
) {
    val needsOcr: Boolean
        get() = when (classification) {
            OcrPageContentClassification.FULL_SCANNED,
            OcrPageContentClassification.MIXED_CONTENT -> true
            OcrPageContentClassification.PURE_DIGITAL,
            OcrPageContentClassification.BLANK_OR_IMAGE_ONLY -> false
        }
}

/**
 * Result of bounded pixel-domain visual-ink inspection over a rendered PDF page bitmap.
 */
data class VisualInkDetectionResult(
    val visualRegions: List<OcrCandidateRegion>,
    val mergedRegions: List<OcrCandidateRegion>,
    val suggestFullPageFallback: Boolean,
    val coverageFraction: Float,
    val backgroundLuminance: Int
)

/**
 * Inspects every PDF page for:
 * 1. Embedded digital text (with exact upright word positions),
 * 2. Structural raster image resources (Image XObjects, nested Form XObjects, inline images)
 *    with PDF content-stream CTM tracking (CropBox + 0°/90°/180°/270° rotation),
 * 3. Supplementary PDF structural signals (vector path operator counts across page + nested
 *    Form XObjects and non-searchable visual annotations such as Ink, Stamp, Polygon, PolyLine,
 *    and non-embedded FreeText), and
 * 4. Bounded pixel-domain visual-ink region detection with embedded-text masking for vector-stroked
 *    text, handwritten notes, stamps, and unisolated raster regions.
 *
 * Guarantees:
 * - Never classifies a mixed-content page (digital text + text-bearing image/visual ink) as purely digital.
 * - Vector paths alone NEVER force OCR on a digital page without pixel-domain confirmation of text-like ink.
 * - Never truncates valid structural candidate regions (no `.take(4)` cap); falls back cleanly to
 *   full-page OCR + geometric deduplication when fragmented visual-ink regions exceed threshold or
 *   combined region coverage reaches >= 70%.
 * - Filters out tiny specks, long thin divider lines, hollow empty borders, and solid decorative blocks.
 */
class PdfPageRegionAnalyzer(
    private val positionedTextExtractor: PositionedPdfTextExtractor = PositionedPdfTextExtractor()
) {

    fun analyzePage(
        document: PDDocument,
        pageIndex: Int,
        meaningfulTextCharThreshold: Int = DEFAULT_MEANINGFUL_TEXT_CHARS
    ): PdfPageOcrAnalysis {
        val page = document.getPage(pageIndex)
        val layer = runCatching {
            positionedTextExtractor.extractPageLayer(document, pageIndex)
        }.getOrNull()

        val embeddedText = layer?.fullText.orEmpty()
        val embeddedWords = layer?.words?.mapNotNull { w ->
            val trimmed = w.text.trim()
            if (trimmed.isNotEmpty() && w.boundingBox.isValid) {
                EmbeddedWordBox(text = trimmed, boundingBox = w.boundingBox.clamped())
            } else {
                null
            }
        }.orEmpty()

        val nonWhitespaceChars = embeddedText.count { !it.isWhitespace() }
        val hasMeaningfulText = nonWhitespaceChars >= meaningfulTextCharThreshold

        val discovery = inspectPageStructure(page, pageIndex, embeddedText)
        val consolidatedRegions = OcrMixedContentMerger.consolidateCandidateRegions(
            regions = discovery.regions
        )

        val signals = discovery.structuralSignals
        val hasAnyImageContent = consolidatedRegions.isNotEmpty() || signals.hasRasterImages

        val requiresFallback = hasAnyImageContent &&
            (consolidatedRegions.isEmpty() || signals.hasUnresolvedImageTransform)

        // Safety rule: vector paths or annotations alone NEVER blindly force MIXED_CONTENT on a
        // digital page without pixel-domain visual-ink confirmation. Instead, they set
        // requiresVisualInkInspection = true so the rendered page is checked before OCR runs.
        val requiresVisualInspection = hasMeaningfulText &&
            (signals.hasSignificantVectorActivity || signals.hasVisualAnnotations)

        val classification = when {
            !hasMeaningfulText -> {
                OcrPageContentClassification.FULL_SCANNED
            }
            hasAnyImageContent -> {
                OcrPageContentClassification.MIXED_CONTENT
            }
            else -> {
                OcrPageContentClassification.PURE_DIGITAL
            }
        }

        return PdfPageOcrAnalysis(
            pageIndex = pageIndex,
            classification = classification,
            embeddedFullText = embeddedText,
            embeddedWordBoxes = embeddedWords,
            hasMeaningfulEmbeddedText = hasMeaningfulText,
            candidateImageRegions = consolidatedRegions,
            hasEmbeddedImageResources = hasAnyImageContent,
            requiresFullPageFallback = requiresFallback,
            structuralSignals = signals,
            requiresVisualInkInspection = requiresVisualInspection
        )
    }

    /**
     * Refines a structural [PdfPageOcrAnalysis] using the already-rendered upright [pageBitmap]
     * without allocating another full-size copy of the page.
     *
     * - Detects non-searchable visual-ink regions (vector-stroked text, ink annotations, stamps,
     *   handwritten notes, or unisolated visual blocks) while masking existing embedded digital text.
     * - Validates every visual-ink candidate through [hasLikelyTextContent].
     * - Preserves precise structural PDF image boxes whenever visual-ink overlaps an XObject image.
     * - Keeps pure digital pages with decorative vector graphics/borders as [OcrPageContentClassification.PURE_DIGITAL].
     */
    fun refineAnalysisWithRenderedPage(
        analysis: PdfPageOcrAnalysis,
        pageBitmap: Bitmap
    ): PdfPageOcrAnalysis {
        if (!analysis.hasMeaningfulEmbeddedText) return analysis
        if (!analysis.requiresVisualInkInspection && !analysis.hasEmbeddedImageResources) return analysis

        val detection = detectVisualInkRegions(
            pageBitmap = pageBitmap,
            pageIndex = analysis.pageIndex,
            embeddedWordBoxes = analysis.embeddedWordBoxes,
            structuralSignals = analysis.structuralSignals,
            existingStructuralRegions = analysis.candidateImageRegions
        )

        val validatedRegions = mutableListOf<OcrCandidateRegion>()
        var validatedVisualCount = 0
        for (region in detection.mergedRegions) {
            if (region.sourceType == OcrRegionSourceType.VISUAL_INK_HEURISTIC) {
                if (cropHasLikelyText(pageBitmap, region.boundingBox)) {
                    validatedRegions.add(region)
                    validatedVisualCount++
                }
            } else {
                validatedRegions.add(region)
            }
        }

        val coverage = OcrMixedContentMerger.computeCombinedCoverageFraction(validatedRegions)
        val visualFallbackSuggested = (validatedVisualCount > MAX_VISUAL_HEURISTIC_REGIONS_BEFORE_FALLBACK) ||
            (validatedVisualCount > 0 && coverage >= FULL_PAGE_FALLBACK_COVERAGE_THRESHOLD) ||
            (analysis.hasEmbeddedImageResources && detection.suggestFullPageFallback && validatedRegions.isNotEmpty())

        if (!analysis.hasEmbeddedImageResources) {
            if (validatedRegions.isEmpty()) {
                // Decorative vectors/borders only — remain PURE_DIGITAL and avoid unnecessary OCR
                return analysis.copy(
                    classification = OcrPageContentClassification.PURE_DIGITAL,
                    candidateImageRegions = emptyList(),
                    requiresFullPageFallback = false,
                    requiresVisualInkInspection = false
                )
            }
            return analysis.copy(
                classification = OcrPageContentClassification.MIXED_CONTENT,
                candidateImageRegions = validatedRegions,
                requiresFullPageFallback = visualFallbackSuggested,
                requiresVisualInkInspection = false
            )
        }

        // Page already had raster images: merge validated visual-ink candidates alongside precise structural regions
        return analysis.copy(
            classification = OcrPageContentClassification.MIXED_CONTENT,
            candidateImageRegions = validatedRegions,
            requiresFullPageFallback = analysis.requiresFullPageFallback || visualFallbackSuggested,
            requiresVisualInkInspection = false
        )
    }

    /**
     * Bounded pixel-domain visual-ink detector operating directly on an already-rendered [pageBitmap].
     *
     * Memory & complexity:
     * - Allocates only a single horizontal scanline buffer `IntArray(width)` (never clones the full bitmap).
     * - Samples on a coarse stride `sampleStep = max(1, max(w, h) / 420)` into a `36 x [24..68]` grid.
     * - Masks out [embeddedWordBoxes] with `0.005f` normalized padding and resets edge state across
     *   mask boundaries so masked digital text never creates spurious border edges.
     * - Supports white backgrounds, colored/tinted backgrounds, and light text on dark panels via
     *   outer-margin background luminance estimation combined with per-cell local contrast and interior edges.
     */
    fun detectVisualInkRegions(
        pageBitmap: Bitmap,
        pageIndex: Int,
        embeddedWordBoxes: List<EmbeddedWordBox>,
        structuralSignals: PdfPageStructuralSignals = PdfPageStructuralSignals(),
        existingStructuralRegions: List<OcrCandidateRegion> = emptyList()
    ): VisualInkDetectionResult {
        val w = pageBitmap.width
        val h = pageBitmap.height
        if (w < MIN_OCR_REGION_WIDTH_PX || h < MIN_OCR_REGION_HEIGHT_PX) {
            val existingCoverage = OcrMixedContentMerger.computeCombinedCoverageFraction(existingStructuralRegions)
            return VisualInkDetectionResult(
                visualRegions = emptyList(),
                mergedRegions = existingStructuralRegions,
                suggestFullPageFallback = existingCoverage >= FULL_PAGE_FALLBACK_COVERAGE_THRESHOLD,
                coverageFraction = existingCoverage,
                backgroundLuminance = 255
            )
        }

        val sampleStep = max(1, max(w, h) / TARGET_MAX_SAMPLE_DIM)
        val gridCols = VISUAL_GRID_COLUMNS
        val gridRows = ((h.toFloat() / w.toFloat()) * VISUAL_GRID_COLUMNS.toFloat())
            .roundToInt()
            .coerceIn(VISUAL_GRID_MIN_ROWS, VISUAL_GRID_MAX_ROWS)
        val cellCount = gridCols * gridRows

        // Precompute pixel-space embedded text masks with 0.005f normalized padding
        val maskCount = embeddedWordBoxes.size
        val maskLeft = IntArray(maskCount)
        val maskTop = IntArray(maskCount)
        val maskRight = IntArray(maskCount)
        val maskBottom = IntArray(maskCount)
        val padX = (EMBEDDED_TEXT_MASK_PAD_NORM * w).roundToInt().coerceAtLeast(1)
        val padY = (EMBEDDED_TEXT_MASK_PAD_NORM * h).roundToInt().coerceAtLeast(1)
        for (i in 0 until maskCount) {
            val b = embeddedWordBoxes[i].boundingBox.clamped()
            maskLeft[i] = (floor(b.left * w).toInt() - padX).coerceIn(0, w)
            maskTop[i] = (floor(b.top * h).toInt() - padY).coerceIn(0, h)
            maskRight[i] = (ceil(b.right * w).toInt() + padX).coerceIn(0, w)
            maskBottom[i] = (ceil(b.bottom * h).toInt() + padY).coerceIn(0, h)
        }

        val rowBuffer = IntArray(w)
        val bgRgb = estimateOuterMarginBackgroundRgb(
            bitmap = pageBitmap,
            rowBuffer = rowBuffer,
            sampleStep = sampleStep,
            maskCount = maskCount,
            maskLeft = maskLeft,
            maskTop = maskTop,
            maskRight = maskRight,
            maskBottom = maskBottom
        )
        val bgR = (bgRgb shr 16) and 0xFF
        val bgG = (bgRgb shr 8) and 0xFF
        val bgB = bgRgb and 0xFF
        val bgLuminance = (bgR * 299 + bgG * 587 + bgB * 114) / 1000

        val cellTotal = IntArray(cellCount)
        val cellNonBg = IntArray(cellCount)
        val cellHorizEdges = IntArray(cellCount)
        val cellVertEdges = IntArray(cellCount)
        val cellMultiEdgeScanlines = IntArray(cellCount)
        val cellMinLum = IntArray(cellCount) { 255 }
        val cellMaxLum = IntArray(cellCount) { 0 }
        val cellMinR = IntArray(cellCount) { 255 }
        val cellMaxR = IntArray(cellCount) { 0 }
        val cellMinG = IntArray(cellCount) { 255 }
        val cellMaxG = IntArray(cellCount) { 0 }
        val cellMinB = IntArray(cellCount) { 255 }
        val cellMaxB = IntArray(cellCount) { 0 }

        val sampledColCount = (w + sampleStep - 1) / sampleStep
        val prevRowR = IntArray(sampledColCount) { -1 }
        val prevRowG = IntArray(sampledColCount) { -1 }
        val prevRowB = IntArray(sampledColCount) { -1 }
        val rowCellEdgeCounts = IntArray(gridCols)

        var y = 0
        while (y < h) {
            pageBitmap.getPixels(rowBuffer, 0, w, 0, y, w, 1)
            val gy = ((y.toLong() * gridRows) / h).toInt().coerceIn(0, gridRows - 1)
            val rowBase = gy * gridCols
            rowCellEdgeCounts.fill(0)

            var prevR = -1
            var prevG = -1
            var prevB = -1
            var colIdx = 0
            var x = 0
            while (x < w) {
                if (isInsideAnyMask(x, y, maskCount, maskLeft, maskTop, maskRight, maskBottom)) {
                    // Reset edge state across mask boundaries so masked digital text creates zero fake edges
                    prevR = -1
                    prevG = -1
                    prevB = -1
                    prevRowR[colIdx] = -1
                    prevRowG[colIdx] = -1
                    prevRowB[colIdx] = -1
                } else {
                    val pixel = rowBuffer[x]
                    val r = (pixel shr 16) and 0xFF
                    val g = (pixel shr 8) and 0xFF
                    val b = pixel and 0xFF
                    val lum = (r * 299 + g * 587 + b * 114) / 1000
                    val gx = ((x.toLong() * gridCols) / w).toInt().coerceIn(0, gridCols - 1)
                    val cellIdx = rowBase + gx

                    cellTotal[cellIdx]++
                    if (lum < cellMinLum[cellIdx]) cellMinLum[cellIdx] = lum
                    if (lum > cellMaxLum[cellIdx]) cellMaxLum[cellIdx] = lum
                    if (r < cellMinR[cellIdx]) cellMinR[cellIdx] = r
                    if (r > cellMaxR[cellIdx]) cellMaxR[cellIdx] = r
                    if (g < cellMinG[cellIdx]) cellMinG[cellIdx] = g
                    if (g > cellMaxG[cellIdx]) cellMaxG[cellIdx] = g
                    if (b < cellMinB[cellIdx]) cellMinB[cellIdx] = b
                    if (b > cellMaxB[cellIdx]) cellMaxB[cellIdx] = b

                    val bgChannelDelta = max(abs(r - bgR), max(abs(g - bgG), abs(b - bgB)))
                    if (abs(lum - bgLuminance) >= VISUAL_BG_CONTRAST_DELTA ||
                        bgChannelDelta >= VISUAL_BG_CONTRAST_DELTA
                    ) {
                        cellNonBg[cellIdx]++
                    }

                    if (prevR >= 0) {
                        val hDelta = max(abs(r - prevR), max(abs(g - prevG), abs(b - prevB)))
                        if (hDelta >= VISUAL_EDGE_DELTA) {
                            cellHorizEdges[cellIdx]++
                            rowCellEdgeCounts[gx]++
                        }
                    }
                    val upR = prevRowR[colIdx]
                    if (upR >= 0) {
                        val vDelta = max(abs(r - upR), max(abs(g - prevRowG[colIdx]), abs(b - prevRowB[colIdx])))
                        if (vDelta >= VISUAL_EDGE_DELTA) {
                            cellVertEdges[cellIdx]++
                        }
                    }

                    prevR = r
                    prevG = g
                    prevB = b
                    prevRowR[colIdx] = r
                    prevRowG[colIdx] = g
                    prevRowB[colIdx] = b
                }
                colIdx++
                x += sampleStep
            }

            for (gx in 0 until gridCols) {
                if (rowCellEdgeCounts[gx] >= 3) {
                    cellMultiEdgeScanlines[rowBase + gx]++
                }
            }
            y += sampleStep
        }

        // Determine active cells with text/ink-like luminance OR RGB channel contrast & interior edges
        val activeGrid = BooleanArray(cellCount)
        for (idx in 0 until cellCount) {
            val total = cellTotal[idx]
            if (total < 3) continue
            val lumContrast = cellMaxLum[idx] - cellMinLum[idx]
            val rgbContrast = max(
                cellMaxR[idx] - cellMinR[idx],
                max(cellMaxG[idx] - cellMinG[idx], cellMaxB[idx] - cellMinB[idx])
            )
            val localContrast = max(lumContrast, rgbContrast)
            val horiz = cellHorizEdges[idx]
            val vert = cellVertEdges[idx]
            val totalEdges = horiz + vert
            val edgeRatio = totalEdges.toFloat() / total.toFloat()
            val nonBgRatio = cellNonBg[idx].toFloat() / total.toFloat()
            val multiScanlines = cellMultiEdgeScanlines[idx]

            // Requires genuine local luminance or colour-channel contrast plus stroke/edge activity
            val hasStrongLocalInk = localContrast >= VISUAL_BG_CONTRAST_DELTA &&
                (
                    (edgeRatio >= 0.032f && totalEdges >= 3) ||
                        (multiScanlines >= 2) ||
                        (nonBgRatio in 0.015f..0.985f && edgeRatio >= 0.022f && totalEdges >= 3)
                    )
            if (hasStrongLocalInk) {
                activeGrid[idx] = true
            }
        }

        // 8-neighbour connected component extraction
        val visited = BooleanArray(cellCount)
        val queue = IntArray(cellCount)
        val rawVisualRegions = mutableListOf<OcrCandidateRegion>()

        for (startIdx in 0 until cellCount) {
            if (!activeGrid[startIdx] || visited[startIdx]) continue

            var head = 0
            var tail = 0
            queue[tail++] = startIdx
            visited[startIdx] = true

            var compCells = 0
            var minGx = gridCols
            var maxGx = 0
            var minGy = gridRows
            var maxGy = 0
            var compHorizEdges = 0
            var compVertEdges = 0
            var compMultiScanlines = 0
            var compTotalSamples = 0

            while (head < tail) {
                val cur = queue[head++]
                val cgx = cur % gridCols
                val cgy = cur / gridCols
                compCells++
                if (cgx < minGx) minGx = cgx
                if (cgx > maxGx) maxGx = cgx
                if (cgy < minGy) minGy = cgy
                if (cgy > maxGy) maxGy = cgy
                compHorizEdges += cellHorizEdges[cur]
                compVertEdges += cellVertEdges[cur]
                compMultiScanlines += cellMultiEdgeScanlines[cur]
                compTotalSamples += cellTotal[cur]

                for (dy in -1..1) {
                    val ny = cgy + dy
                    if (ny !in 0 until gridRows) continue
                    for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        val nx = cgx + dx
                        if (nx !in 0 until gridCols) continue
                        val nIdx = ny * gridCols + nx
                        if (activeGrid[nIdx] && !visited[nIdx]) {
                            visited[nIdx] = true
                            queue[tail++] = nIdx
                        }
                    }
                }
            }

            val spanCols = maxGx - minGx + 1
            val spanRows = maxGy - minGy + 1
            val rawLeft = minGx.toFloat() / gridCols.toFloat()
            val rawTop = minGy.toFloat() / gridRows.toFloat()
            val rawRight = (maxGx + 1).toFloat() / gridCols.toFloat()
            val rawBottom = (maxGy + 1).toFloat() / gridRows.toFloat()
            val rawW = rawRight - rawLeft
            val rawH = rawBottom - rawTop
            val rawArea = rawW * rawH

            // 1. Reject tiny specks / isolated 1-cell noise dots
            if (compCells < 2 && compMultiScanlines < 2) continue
            if (rawW < 0.025f || rawH < 0.014f || rawArea < 0.0014f) continue

            // 2. Reject long thin horizontal divider lines (almost zero horizontal transitions)
            if (spanRows <= 2 && rawW / max(rawH, 1e-4f) >= 6.0f &&
                compHorizEdges <= max(3, (compVertEdges * 0.20f).roundToInt()) &&
                compMultiScanlines <= 1
            ) {
                continue
            }

            // 3. Reject long thin vertical divider lines (almost zero vertical transitions)
            if (spanCols <= 2 && rawH / max(rawW, 1e-4f) >= 6.0f &&
                compVertEdges <= max(3, (compHorizEdges * 0.20f).roundToInt()) &&
                compMultiScanlines <= 1
            ) {
                continue
            }

            // 4. Reject hollow empty box borders (active perimeter cells with empty interior & negligible text strokes)
            if (spanCols >= 4 && spanRows >= 4) {
                var interiorTotal = 0
                var interiorActive = 0
                for (iy in (minGy + 1) until maxGy) {
                    val rowOff = iy * gridCols
                    for (ix in (minGx + 1) until maxGx) {
                        interiorTotal++
                        if (activeGrid[rowOff + ix]) interiorActive++
                    }
                }
                val interiorRatio = if (interiorTotal > 0) interiorActive.toFloat() / interiorTotal.toFloat() else 0f
                val borderLikelyHollow = interiorTotal >= 4 &&
                    interiorRatio < 0.08f &&
                    compMultiScanlines < 4
                if (borderLikelyHollow) {
                    continue
                }
            }

            // Expand surviving visual component by 0.015f normalized padding
            val expanded = OcrBoundingBox(
                left = (rawLeft - VISUAL_REGION_EXPAND_NORM).coerceIn(0f, 1f),
                top = (rawTop - VISUAL_REGION_EXPAND_NORM).coerceIn(0f, 1f),
                right = (rawRight + VISUAL_REGION_EXPAND_NORM).coerceIn(0f, 1f),
                bottom = (rawBottom + VISUAL_REGION_EXPAND_NORM).coerceIn(0f, 1f)
            ).clamped()

            if (expanded.isValid) {
                rawVisualRegions.add(
                    OcrCandidateRegion(
                        regionId = "p${pageIndex}_vis_${rawVisualRegions.size}",
                        boundingBox = expanded,
                        sourceType = OcrRegionSourceType.VISUAL_INK_HEURISTIC
                    )
                )
            }
        }

        // Include non-searchable PDF annotation bounding boxes (Ink, Stamp, Polygon, PolyLine, non-embedded FreeText)
        val annotationRegions = structuralSignals.annotationRegionBoxes.mapIndexedNotNull { idx, box ->
            val expanded = OcrBoundingBox(
                left = (box.left - VISUAL_REGION_EXPAND_NORM).coerceIn(0f, 1f),
                top = (box.top - VISUAL_REGION_EXPAND_NORM).coerceIn(0f, 1f),
                right = (box.right + VISUAL_REGION_EXPAND_NORM).coerceIn(0f, 1f),
                bottom = (box.bottom + VISUAL_REGION_EXPAND_NORM).coerceIn(0f, 1f)
            ).clamped()
            if (expanded.isValid) {
                OcrCandidateRegion(
                    regionId = "p${pageIndex}_annot_$idx",
                    boundingBox = expanded,
                    sourceType = OcrRegionSourceType.VISUAL_INK_HEURISTIC
                )
            } else {
                null
            }
        }

        val consolidatedVisualOnly = OcrMixedContentMerger.consolidateCandidateRegions(
            regions = rawVisualRegions + annotationRegions,
            mergeHorizontalGapNorm = OcrMixedContentMerger.DEFAULT_VISUAL_MERGE_HORIZONTAL_GAP_NORM,
            mergeVerticalGapNorm = OcrMixedContentMerger.DEFAULT_VISUAL_MERGE_VERTICAL_GAP_NORM
        )

        val mergedAll = OcrMixedContentMerger.consolidateCandidateRegions(
            regions = existingStructuralRegions + consolidatedVisualOnly,
            mergeHorizontalGapNorm = OcrMixedContentMerger.DEFAULT_VISUAL_MERGE_HORIZONTAL_GAP_NORM,
            mergeVerticalGapNorm = OcrMixedContentMerger.DEFAULT_VISUAL_MERGE_VERTICAL_GAP_NORM
        )

        val heuristicCountInMerged = mergedAll.count { it.sourceType == OcrRegionSourceType.VISUAL_INK_HEURISTIC }
        val coverageFraction = OcrMixedContentMerger.computeCombinedCoverageFraction(mergedAll)
        val suggestFallback = (heuristicCountInMerged > MAX_VISUAL_HEURISTIC_REGIONS_BEFORE_FALLBACK) ||
            (coverageFraction >= FULL_PAGE_FALLBACK_COVERAGE_THRESHOLD)

        return VisualInkDetectionResult(
            visualRegions = consolidatedVisualOnly,
            mergedRegions = mergedAll,
            suggestFullPageFallback = suggestFallback,
            coverageFraction = coverageFraction,
            backgroundLuminance = bgLuminance
        )
    }

    /**
     * Multi-channel colour-aware contrast + stroke-edge transition heuristic.
     *
     * Retains:
     * - Dark text on light backgrounds,
     * - Coloured text (blue hyperlinks, purple headings, cyan links, tinted cards) whose RGB channel
     *   or chroma contrast is strong even when grayscale luminance contrast is modest,
     * - Light / light-blue text on dark headers or panels,
     * - Small text located close to top/bottom/left/right region boundaries (uses a minimal 1–2px
     *   border trim instead of an aggressive 10% crop inset).
     *
     * Rejects:
     * - Genuinely blank regions,
     * - Solid flat coloured blocks/banners (even with outer crop padding),
     * - Smooth colour gradients,
     * - Thin 1-axis divider rules,
     * - Hollow empty border frames with no text-stroke complexity.
     */
    fun hasLikelyTextContent(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w < MIN_OCR_REGION_WIDTH_PX || h < MIN_OCR_REGION_HEIGHT_PX) return false

        // Minimal 1-2px outer border trim preserves text near region edges without dropping 10%-25% margins
        val insetX = if (w > 32) 2 else 0
        val insetY = if (h > 20) 2 else 0
        val startX = insetX
        val endX = (w - insetX).coerceAtLeast(startX + 1)
        val startY = insetY
        val endY = (h - insetY).coerceAtLeast(startY + 1)
        val innerW = endX - startX
        val innerH = endY - startY

        val stepX = max(1, innerW / 128)
        val stepY = max(1, innerH / 128)
        val sampledCols = (innerW + stepX - 1) / stepX
        val sampledRows = (innerH + stepY - 1) / stepY
        val sampleCount = sampledRows * sampledCols
        if (sampleCount == 0) return false

        val rowBuffer = IntArray(w)
        val gridR = IntArray(sampleCount)
        val gridG = IntArray(sampleCount)
        val gridB = IntArray(sampleCount)

        var minLum = 255
        var maxLum = 0
        var minR = 255
        var maxR = 0
        var minG = 255
        var maxG = 0
        var minB = 255
        var maxB = 0

        var rIdx = 0
        var y = startY
        while (y < endY && rIdx < sampledRows) {
            bitmap.getPixels(rowBuffer, 0, w, 0, y, w, 1)
            val rowOffset = rIdx * sampledCols
            var cIdx = 0
            var x = startX
            while (x < endX && cIdx < sampledCols) {
                val pixel = rowBuffer[x]
                val r = (pixel shr 16) and 0xFF
                val g = (pixel shr 8) and 0xFF
                val b = pixel and 0xFF
                val lum = (r * 299 + g * 587 + b * 114) / 1000
                gridR[rowOffset + cIdx] = r
                gridG[rowOffset + cIdx] = g
                gridB[rowOffset + cIdx] = b

                if (lum < minLum) minLum = lum
                if (lum > maxLum) maxLum = lum
                if (r < minR) minR = r
                if (r > maxR) maxR = r
                if (g < minG) minG = g
                if (g > maxG) maxG = g
                if (b < minB) minB = b
                if (b > maxB) maxB = b

                cIdx++
                x += stepX
            }
            rIdx++
            y += stepY
        }

        val lumSpan = maxLum - minLum
        val channelSpan = max(maxR - minR, max(maxG - minG, maxB - minB))
        if (max(lumSpan, channelSpan) < MIN_CONTRAST_SPAN) return false

        // Estimate dominant background RGB per row via 8x8x8 quantized histogram so mixed
        // dark-header + light-body webpage crops each compare against their local band background.
        val binCounts = IntArray(512)
        val binSumR = IntArray(512)
        val binSumG = IntArray(512)
        val binSumB = IntArray(512)
        val touchedBins = IntArray(sampledCols)

        var strongHorizontalEdges = 0
        var strongVerticalEdges = 0
        var rowsWithTextRuns = 0
        var interiorHorizEdges = 0
        val interiorMinCol = (sampledCols * 0.12f).toInt()
        val interiorMaxCol = (sampledCols * 0.88f).toInt().coerceAtLeast(interiorMinCol + 1)
        val sharpStepThreshold = max(10, EDGE_CHANNEL_DELTA / 2)
        val isFgGrid = BooleanArray(sampleCount)

        for (row in 0 until sampledRows) {
            val rowOff = row * sampledCols
            var touchedCount = 0
            var bestBin = 0
            var bestCount = 0
            for (col in 0 until sampledCols) {
                val r = gridR[rowOff + col]
                val g = gridG[rowOff + col]
                val b = gridB[rowOff + col]
                val bin = ((r shr 5) shl 6) or ((g shr 5) shl 3) or (b shr 5)
                val nextCount = binCounts[bin] + 1
                if (nextCount == 1) touchedBins[touchedCount++] = bin
                binCounts[bin] = nextCount
                binSumR[bin] += r
                binSumG[bin] += g
                binSumB[bin] += b
                if (nextCount > bestCount) {
                    bestCount = nextCount
                    bestBin = bin
                }
            }
            val bgR = if (bestCount > 0) binSumR[bestBin] / bestCount else 255
            val bgG = if (bestCount > 0) binSumG[bestBin] / bestCount else 255
            val bgB = if (bestCount > 0) binSumB[bestBin] / bestCount else 255
            for (t in 0 until touchedCount) {
                val bin = touchedBins[t]
                binCounts[bin] = 0
                binSumR[bin] = 0
                binSumG[bin] = 0
                binSumB[bin] = 0
            }

            // Hysteresis-based sharp ink-run counting:
            // - Anti-aliased solid padded logos produce at most 1–2 runs/row -> rejected
            // - Hollow empty border frames produce at most 2 runs/row -> rejected
            // - Smooth gradients have hDelta < sharpStepThreshold -> rejected
            // - Horizontal dividers produce at most 1 run/row -> rejected
            // - Printed/coloured/near-edge/light-on-dark text produces >= 4 sharp narrow runs/row -> accepted
            var inFg = false
            var runStartCol = 0
            var runHasSharpEdge = false
            var sharpNarrowRuns = 0
            val maxGlyphRunCols = max(4, (sampledCols * 0.35f).toInt())

            for (col in 0 until sampledCols) {
                val r = gridR[rowOff + col]
                val g = gridG[rowOff + col]
                val b = gridB[rowOff + col]

                val hDelta = if (col > 0) {
                    val prevIdx = rowOff + col - 1
                    max(abs(r - gridR[prevIdx]), max(abs(g - gridG[prevIdx]), abs(b - gridB[prevIdx])))
                } else {
                    0
                }
                if (hDelta >= EDGE_CHANNEL_DELTA) {
                    strongHorizontalEdges++
                    if (col in interiorMinCol until interiorMaxCol) {
                        interiorHorizEdges++
                    }
                }
                if (row > 0) {
                    val upIdx = (row - 1) * sampledCols + col
                    val vDelta = max(abs(r - gridR[upIdx]), max(abs(g - gridG[upIdx]), abs(b - gridB[upIdx])))
                    if (vDelta >= EDGE_CHANNEL_DELTA) {
                        strongVerticalEdges++
                    }
                }

                val bgDelta = max(abs(r - bgR), max(abs(g - bgG), abs(b - bgB)))
                val nextInFg = if (!inFg) bgDelta >= EDGE_CHANNEL_DELTA else bgDelta >= sharpStepThreshold
                isFgGrid[rowOff + col] = nextInFg

                if (!inFg && nextInFg) {
                    inFg = true
                    runStartCol = col
                    runHasSharpEdge = hDelta >= sharpStepThreshold || (col == 0 && bgDelta >= EDGE_CHANNEL_DELTA)
                } else if (inFg && nextInFg) {
                    if (hDelta >= sharpStepThreshold) runHasSharpEdge = true
                } else if (inFg && !nextInFg) {
                    val runLen = col - runStartCol
                    if (hDelta >= sharpStepThreshold) runHasSharpEdge = true
                    if (runHasSharpEdge && runLen <= maxGlyphRunCols) {
                        sharpNarrowRuns++
                    }
                    inFg = false
                }
            }
            if (inFg) {
                val runLen = sampledCols - runStartCol
                if (runHasSharpEdge && runLen <= maxGlyphRunCols) {
                    sharpNarrowRuns++
                }
            }

            if (sharpNarrowRuns >= 4) {
                rowsWithTextRuns++
            }
        }

        // Reject pure 1-axis divider lines (text always creates transitions in both X and Y)
        if (min(strongHorizontalEdges, strongVerticalEdges) < 2) return false

        // Primary path: upright horizontal text (dark, coloured, light-on-dark, small, or near-edge)
        if (rowsWithTextRuns >= 2) {
            return true
        }

        // Secondary path: 90°-rotated vertical text (glyph strokes alternate vertically along columns).
        // Require interior horizontal edge activity so horizontal table dividers inside a border are rejected.
        if (interiorHorizEdges >= 4) {
            var colsWithTextRuns = 0
            val maxVertGlyphRunRows = max(4, (sampledRows * 0.35f).toInt())
            for (col in 0 until sampledCols) {
                var inFg = false
                var runStartRow = 0
                var runHasSharpEdge = false
                var sharpNarrowVertRuns = 0
                for (row in 0 until sampledRows) {
                    val idx = row * sampledCols + col
                    val vDelta = if (row > 0) {
                        val upIdx = (row - 1) * sampledCols + col
                        max(
                            abs(gridR[idx] - gridR[upIdx]),
                            max(abs(gridG[idx] - gridG[upIdx]), abs(gridB[idx] - gridB[upIdx]))
                        )
                    } else {
                        0
                    }
                    val nextInFg = isFgGrid[idx]
                    if (!inFg && nextInFg) {
                        inFg = true
                        runStartRow = row
                        runHasSharpEdge = vDelta >= sharpStepThreshold
                    } else if (inFg && nextInFg) {
                        if (vDelta >= sharpStepThreshold) runHasSharpEdge = true
                    } else if (inFg && !nextInFg) {
                        val runLen = row - runStartRow
                        if (vDelta >= sharpStepThreshold) runHasSharpEdge = true
                        if (runHasSharpEdge && runLen <= maxVertGlyphRunRows) {
                            sharpNarrowVertRuns++
                        }
                        inFg = false
                    }
                }
                if (inFg) {
                    val runLen = sampledRows - runStartRow
                    if (runHasSharpEdge && runLen <= maxVertGlyphRunRows) {
                        sharpNarrowVertRuns++
                    }
                }
                if (sharpNarrowVertRuns >= 4) {
                    colsWithTextRuns++
                }
            }
            if (colsWithTextRuns >= 2) {
                return true
            }
        }

        return false
    }

    private fun cropHasLikelyText(pageBitmap: Bitmap, box: OcrBoundingBox): Boolean {
        val bw = pageBitmap.width
        val bh = pageBitmap.height
        val clamped = box.clamped()
        if (!clamped.isValid || bw <= 4 || bh <= 4) return false

        val leftPx = floor(clamped.left * bw).toInt().coerceIn(0, bw - 1)
        val topPx = floor(clamped.top * bh).toInt().coerceIn(0, bh - 1)
        val rightPx = ceil(clamped.right * bw).toInt().coerceIn(leftPx + 1, bw)
        val bottomPx = ceil(clamped.bottom * bh).toInt().coerceIn(topPx + 1, bh)
        val cropW = rightPx - leftPx
        val cropH = bottomPx - topPx
        if (cropW < MIN_OCR_REGION_WIDTH_PX || cropH < MIN_OCR_REGION_HEIGHT_PX) return false

        val crop = runCatching {
            Bitmap.createBitmap(pageBitmap, leftPx, topPx, cropW, cropH)
        }.getOrNull() ?: return false
        return try {
            hasLikelyTextContent(crop)
        } finally {
            if (!crop.isRecycled) {
                crop.recycle()
            }
        }
    }

    private fun estimateOuterMarginBackgroundRgb(
        bitmap: Bitmap,
        rowBuffer: IntArray,
        sampleStep: Int,
        maskCount: Int,
        maskLeft: IntArray,
        maskTop: IntArray,
        maskRight: IntArray,
        maskBottom: IntArray
    ): Int {
        val w = bitmap.width
        val h = bitmap.height
        val marginX = max(4, (w * 0.06f).roundToInt())
        val marginY = max(4, (h * 0.06f).roundToInt())
        val histR = IntArray(256)
        val histG = IntArray(256)
        val histB = IntArray(256)
        var total = 0

        var y = 0
        while (y < h) {
            val isTopOrBottomMargin = y < marginY || y >= (h - marginY)
            bitmap.getPixels(rowBuffer, 0, w, 0, y, w, 1)
            var x = 0
            while (x < w) {
                val isLeftOrRightMargin = x < marginX || x >= (w - marginX)
                if ((isTopOrBottomMargin || isLeftOrRightMargin) &&
                    !isInsideAnyMask(x, y, maskCount, maskLeft, maskTop, maskRight, maskBottom)
                ) {
                    val p = rowBuffer[x]
                    histR[(p shr 16) and 0xFF]++
                    histG[(p shr 8) and 0xFF]++
                    histB[p and 0xFF]++
                    total++
                }
                x += sampleStep
            }
            y += sampleStep
        }

        if (total == 0) return Color.WHITE
        val medR = medianBin(histR, total)
        val medG = medianBin(histG, total)
        val medB = medianBin(histB, total)
        return Color.rgb(medR, medG, medB)
    }

    private fun medianBin(hist: IntArray, total: Int): Int {
        val target = total / 2
        var accum = 0
        for (i in 0..255) {
            accum += hist[i]
            if (accum >= target) return i
        }
        return 255
    }

    private fun isInsideAnyMask(
        x: Int,
        y: Int,
        maskCount: Int,
        maskLeft: IntArray,
        maskTop: IntArray,
        maskRight: IntArray,
        maskBottom: IntArray
    ): Boolean {
        for (i in 0 until maskCount) {
            if (x >= maskLeft[i] && x < maskRight[i] && y >= maskTop[i] && y < maskBottom[i]) {
                return true
            }
        }
        return false
    }

    private data class StructureDiscoveryResult(
        val regions: List<OcrCandidateRegion>,
        val structuralSignals: PdfPageStructuralSignals
    )

    private class SignalCounters {
        var imageXObjectCount: Int = 0
        var formXObjectImageCount: Int = 0
        var inlineImageCount: Int = 0
        var vectorPathOperatorCount: Int = 0
        var hasUnresolvedImageTransform: Boolean = false
    }

    private fun inspectPageStructure(
        page: PDPage,
        pageIndex: Int,
        embeddedText: String
    ): StructureDiscoveryResult {
        val cropBox = page.cropBox ?: page.mediaBox
        val boxW = cropBox.width.coerceAtLeast(1f)
        val boxH = cropBox.height.coerceAtLeast(1f)
        val rotation = AndroidPdfFileIo.normalizeRotation(page.rotation)

        val regions = mutableListOf<OcrCandidateRegion>()
        val counters = SignalCounters()

        val resources = page.resources
        val resourcesHaveAnyImage = if (resources != null) {
            resourcesContainAnyImage(resources, depth = 0)
        } else {
            false
        }

        if (page.hasContents()) {
            val parseOutcome = runCatching {
                val parser = PDFStreamParser(page)
                parser.parse()
                walkContentTokens(
                    tokens = parser.tokens,
                    resources = resources,
                    initialCtm = Matrix(),
                    cropLeft = cropBox.lowerLeftX,
                    cropBottom = cropBox.lowerLeftY,
                    boxW = boxW,
                    boxH = boxH,
                    rotation = rotation,
                    pageIndex = pageIndex,
                    fromFormXObject = false,
                    depth = 0,
                    outRegions = regions,
                    counters = counters
                )
            }
            if (parseOutcome.isFailure && resourcesHaveAnyImage) {
                counters.hasUnresolvedImageTransform = true
            }
        }

        if (resourcesHaveAnyImage &&
            counters.imageXObjectCount == 0 &&
            counters.formXObjectImageCount == 0 &&
            counters.inlineImageCount == 0
        ) {
            counters.imageXObjectCount = 1
        }

        val annotationInspection = inspectPageAnnotations(
            page = page,
            cropLeft = cropBox.lowerLeftX,
            cropBottom = cropBox.lowerLeftY,
            boxW = boxW,
            boxH = boxH,
            rotation = rotation,
            embeddedText = embeddedText
        )

        val signals = PdfPageStructuralSignals(
            imageXObjectCount = counters.imageXObjectCount,
            formXObjectImageCount = counters.formXObjectImageCount,
            inlineImageCount = counters.inlineImageCount,
            vectorPathOperatorCount = counters.vectorPathOperatorCount,
            nonSearchableAnnotationCount = annotationInspection.count,
            annotationRegionBoxes = annotationInspection.boxes,
            annotationSubtypesDetected = annotationInspection.subtypes,
            hasUnresolvedImageTransform = counters.hasUnresolvedImageTransform
        )

        return StructureDiscoveryResult(
            regions = regions,
            structuralSignals = signals
        )
    }

    private data class AnnotationInspectionResult(
        val count: Int,
        val boxes: List<OcrBoundingBox>,
        val subtypes: Set<String>
    )

    private fun inspectPageAnnotations(
        page: PDPage,
        cropLeft: Float,
        cropBottom: Float,
        boxW: Float,
        boxH: Float,
        rotation: Int,
        embeddedText: String
    ): AnnotationInspectionResult {
        val annotations = runCatching { page.annotations }.getOrDefault(emptyList())
        if (annotations.isEmpty()) {
            return AnnotationInspectionResult(0, emptyList(), emptySet())
        }

        val normalizedEmbedded = OcrMixedContentMerger.normalizeToken(embeddedText)
        val boxes = mutableListOf<OcrBoundingBox>()
        val subtypes = LinkedHashSet<String>()
        var count = 0

        for (annot in annotations) {
            val subtype = runCatching { annot.subtype }.getOrNull()?.trim().orEmpty()
            if (subtype.isEmpty()) continue

            val isNonSearchableVisual = when (subtype) {
                "Ink", "Stamp", "Polygon", "PolyLine" -> true
                "FreeText" -> {
                    val annotContents = runCatching { annot.contents }.getOrNull().orEmpty().trim()
                    if (annotContents.isEmpty()) {
                        true
                    } else {
                        val normAnnot = OcrMixedContentMerger.normalizeToken(annotContents)
                        normAnnot.isNotEmpty() && !normalizedEmbedded.contains(normAnnot)
                    }
                }
                else -> false
            }

            if (isNonSearchableVisual) {
                count++
                subtypes.add(subtype)
                val rect = runCatching { annot.rectangle }.getOrNull()
                if (rect != null) {
                    val projected = projectPdfRect(
                        llx = rect.lowerLeftX,
                        lly = rect.lowerLeftY,
                        urx = rect.upperRightX,
                        ury = rect.upperRightY,
                        cropLeft = cropLeft,
                        cropBottom = cropBottom,
                        boxW = boxW,
                        boxH = boxH,
                        rotation = rotation
                    )
                    if (projected != null && projected.isValid) {
                        boxes.add(projected)
                    }
                }
            }
        }

        return AnnotationInspectionResult(
            count = count,
            boxes = boxes,
            subtypes = subtypes
        )
    }

    private fun resourcesContainAnyImage(resources: PDResources, depth: Int): Boolean {
        if (depth > MAX_FORM_RECURSION_DEPTH) return false
        val names = runCatching { resources.xObjectNames }.getOrNull() ?: return false
        for (name in names) {
            val isImg = runCatching { resources.isImageXObject(name) }.getOrDefault(false)
            if (isImg) return true
            val xObj = runCatching { resources.getXObject(name) }.getOrNull()
            if (xObj is PDImageXObject) return true
            if (xObj is PDFormXObject) {
                val formRes = xObj.resources
                if (formRes != null && resourcesContainAnyImage(formRes, depth + 1)) {
                    return true
                }
            }
        }
        return false
    }

    private fun walkContentTokens(
        tokens: List<Any>,
        resources: PDResources?,
        initialCtm: Matrix,
        cropLeft: Float,
        cropBottom: Float,
        boxW: Float,
        boxH: Float,
        rotation: Int,
        pageIndex: Int,
        fromFormXObject: Boolean,
        depth: Int,
        outRegions: MutableList<OcrCandidateRegion>,
        counters: SignalCounters
    ) {
        if (depth > MAX_FORM_RECURSION_DEPTH) {
            counters.hasUnresolvedImageTransform = true
            return
        }

        val ctmStack = ArrayDeque<Matrix>()
        var currentCtm = initialCtm.clone()
        val operands = mutableListOf<COSBase>()

        for (token in tokens) {
            if (token is COSBase) {
                operands.add(token)
                continue
            }
            if (token !is Operator) continue

            when (token.name) {
                "q" -> {
                    ctmStack.push(currentCtm.clone())
                }

                "Q" -> {
                    if (ctmStack.isNotEmpty()) {
                        currentCtm = ctmStack.pop()
                    }
                }

                "cm" -> {
                    if (operands.size >= 6) {
                        val baseIdx = operands.size - 6
                        val a = (operands[baseIdx] as? COSNumber)?.floatValue()
                        val b = (operands[baseIdx + 1] as? COSNumber)?.floatValue()
                        val c = (operands[baseIdx + 2] as? COSNumber)?.floatValue()
                        val d = (operands[baseIdx + 3] as? COSNumber)?.floatValue()
                        val e = (operands[baseIdx + 4] as? COSNumber)?.floatValue()
                        val f = (operands[baseIdx + 5] as? COSNumber)?.floatValue()
                        if (a != null && b != null && c != null && d != null && e != null && f != null) {
                            val m = Matrix(a, b, c, d, e, f)
                            currentCtm = m.multiply(currentCtm)
                        }
                    }
                }

                "m", "l", "c", "v", "y", "re" -> {
                    counters.vectorPathOperatorCount++
                }

                "BI" -> {
                    counters.inlineImageCount++
                    val box = projectUnitSquare(currentCtm, cropLeft, cropBottom, boxW, boxH, rotation)
                    if (box != null && box.isValid) {
                        outRegions.add(
                            OcrCandidateRegion(
                                regionId = "p${pageIndex}_inline_${outRegions.size}",
                                boundingBox = box,
                                sourceType = if (fromFormXObject) {
                                    OcrRegionSourceType.FORM_XOBJECT_IMAGE
                                } else {
                                    OcrRegionSourceType.EMBEDDED_IMAGE
                                }
                            )
                        )
                    } else {
                        counters.hasUnresolvedImageTransform = true
                    }
                }

                "Do" -> {
                    val xObjName = operands.lastOrNull() as? COSName
                    if (xObjName != null && resources != null) {
                        val xObj = runCatching { resources.getXObject(xObjName) }.getOrNull()
                        when (xObj) {
                            is PDImageXObject -> {
                                if (fromFormXObject) {
                                    counters.formXObjectImageCount++
                                } else {
                                    counters.imageXObjectCount++
                                }
                                val pixelW = xObj.width
                                val pixelH = xObj.height
                                // Skip tiny 1px-24px decorative icons/spacers cleanly
                                if (pixelW >= MIN_IMAGE_XOBJECT_DIM_PX && pixelH >= MIN_IMAGE_XOBJECT_DIM_PX) {
                                    val box = projectUnitSquare(
                                        ctm = currentCtm,
                                        cropLeft = cropLeft,
                                        cropBottom = cropBottom,
                                        boxW = boxW,
                                        boxH = boxH,
                                        rotation = rotation
                                    )
                                    if (box != null && box.isValid) {
                                        outRegions.add(
                                            OcrCandidateRegion(
                                                regionId = "p${pageIndex}_img_${xObjName.name}_${outRegions.size}",
                                                boundingBox = box,
                                                sourceType = if (fromFormXObject) {
                                                    OcrRegionSourceType.FORM_XOBJECT_IMAGE
                                                } else {
                                                    OcrRegionSourceType.EMBEDDED_IMAGE
                                                }
                                            )
                                        )
                                    } else {
                                        counters.hasUnresolvedImageTransform = true
                                    }
                                }
                            }

                            is PDFormXObject -> {
                                val formMatrix = xObj.matrix ?: Matrix()
                                val nestedCtm = formMatrix.multiply(currentCtm)
                                val nestedRes = xObj.resources ?: resources
                                val nestedParse = runCatching {
                                    val formParser = PDFStreamParser(xObj)
                                    formParser.parse()
                                    walkContentTokens(
                                        tokens = formParser.tokens,
                                        resources = nestedRes,
                                        initialCtm = nestedCtm,
                                        cropLeft = cropLeft,
                                        cropBottom = cropBottom,
                                        boxW = boxW,
                                        boxH = boxH,
                                        rotation = rotation,
                                        pageIndex = pageIndex,
                                        fromFormXObject = true,
                                        depth = depth + 1,
                                        outRegions = outRegions,
                                        counters = counters
                                    )
                                }
                                if (nestedParse.isFailure) {
                                    counters.hasUnresolvedImageTransform = true
                                }
                            }
                        }
                    }
                }
            }
            operands.clear()
        }
    }

    private fun projectUnitSquare(
        ctm: Matrix,
        cropLeft: Float,
        cropBottom: Float,
        boxW: Float,
        boxH: Float,
        rotation: Int
    ): OcrBoundingBox? {
        val corners = arrayOf(
            0f to 0f,
            1f to 0f,
            0f to 1f,
            1f to 1f
        )
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY

        for ((ux, uy) in corners) {
            val pt = ctm.transformPoint(ux, uy)
            val px = pt.x - cropLeft
            val py = pt.y - cropBottom
            if (!px.isFinite() || !py.isFinite()) return null
            val u = px / boxW
            val v = py / boxH
            val (nx, ny) = when (rotation) {
                90 -> v to u
                180 -> (1f - u) to v
                270 -> (1f - v) to (1f - u)
                else -> u to (1f - v)
            }
            minX = min(minX, nx)
            minY = min(minY, ny)
            maxX = max(maxX, nx)
            maxY = max(maxY, ny)
        }

        if (maxX <= 0f || minX >= 1f || maxY <= 0f || minY >= 1f) return null
        val clamped = OcrBoundingBox(
            left = minX.coerceIn(0f, 1f),
            top = minY.coerceIn(0f, 1f),
            right = maxX.coerceIn(0f, 1f),
            bottom = maxY.coerceIn(0f, 1f)
        )
        return clamped.takeIf { it.isValid }
    }

    private fun projectPdfRect(
        llx: Float,
        lly: Float,
        urx: Float,
        ury: Float,
        cropLeft: Float,
        cropBottom: Float,
        boxW: Float,
        boxH: Float,
        rotation: Int
    ): OcrBoundingBox? {
        val corners = arrayOf(
            llx to lly,
            urx to lly,
            llx to ury,
            urx to ury
        )
        var minX = Float.POSITIVE_INFINITY
        var minY = Float.POSITIVE_INFINITY
        var maxX = Float.NEGATIVE_INFINITY
        var maxY = Float.NEGATIVE_INFINITY

        for ((rx, ry) in corners) {
            val px = rx - cropLeft
            val py = ry - cropBottom
            if (!px.isFinite() || !py.isFinite()) return null
            val u = px / boxW
            val v = py / boxH
            val (nx, ny) = when (rotation) {
                90 -> v to u
                180 -> (1f - u) to v
                270 -> (1f - v) to (1f - u)
                else -> u to (1f - v)
            }
            minX = min(minX, nx)
            minY = min(minY, ny)
            maxX = max(maxX, nx)
            maxY = max(maxY, ny)
        }

        if (maxX <= 0f || minX >= 1f || maxY <= 0f || minY >= 1f) return null
        val clamped = OcrBoundingBox(
            left = minX.coerceIn(0f, 1f),
            top = minY.coerceIn(0f, 1f),
            right = maxX.coerceIn(0f, 1f),
            bottom = maxY.coerceIn(0f, 1f)
        )
        return clamped.takeIf { it.isValid }
    }

    companion object {
        const val DEFAULT_MEANINGFUL_TEXT_CHARS = 12
        const val MAX_VISUAL_HEURISTIC_REGIONS_BEFORE_FALLBACK = 6
        const val FULL_PAGE_FALLBACK_COVERAGE_THRESHOLD = 0.70f

        private const val MAX_FORM_RECURSION_DEPTH = 6
        private const val MIN_IMAGE_XOBJECT_DIM_PX = 24
        private const val MIN_OCR_REGION_WIDTH_PX = 32
        private const val MIN_OCR_REGION_HEIGHT_PX = 16
        private const val EDGE_CHANNEL_DELTA = 22
        private const val MIN_CONTRAST_SPAN = 28
        private const val MIN_EDGE_DENSITY_RATIO = 0.008f

        private const val TARGET_MAX_SAMPLE_DIM = 420
        private const val VISUAL_GRID_COLUMNS = 36
        private const val VISUAL_GRID_MIN_ROWS = 24
        private const val VISUAL_GRID_MAX_ROWS = 68
        private const val EMBEDDED_TEXT_MASK_PAD_NORM = 0.005f
        private const val VISUAL_REGION_EXPAND_NORM = 0.015f
        private const val VISUAL_BG_CONTRAST_DELTA = 26
        private const val VISUAL_EDGE_DELTA = 20
    }
}
