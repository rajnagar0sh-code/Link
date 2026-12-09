package com.example.foliodesk.core.shared.domain.viewer

import com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode
import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Lightweight page dimensions and orientation metadata queried without rasterizing bitmaps,
 * enabling jitter-free placeholder sizing in 100+ page continuous layouts.
 */
data class PdfPageGeometry(
    val pageIndex: Int,
    val widthPoints: Int,
    val heightPoints: Int,
    val rotationDegrees: Int = 0,
    val cropSignature: Int = 0,
    val exactWidthPoints: Float = widthPoints.toFloat(),
    val exactHeightPoints: Float = heightPoints.toFloat()
) {
    val visualWidthPointsFloat: Float
        get() = if (exactWidthPoints > 1f) exactWidthPoints else widthPoints.coerceAtLeast(1).toFloat()

    val visualHeightPointsFloat: Float
        get() = if (exactHeightPoints > 1f) exactHeightPoints else heightPoints.coerceAtLeast(1).toFloat()

    val aspectRatio: Float
        get() = if (visualWidthPointsFloat > 0f && visualHeightPointsFloat > 0f) {
            visualWidthPointsFloat / visualHeightPointsFloat
        } else {
            1f / 1.4142f
        }
}

/**
 * One visual spread row in [PdfPageLayoutMode.TWO_PAGE_SPREAD]:
 * - Row 0 holds cover page `[0]` alone.
 * - Subsequent rows hold adjacent page pairs `[1, 2]`, `[3, 4]`, ..., with a trailing single page
 *   if `pageCount` is even.
 */
data class PdfSpreadRow(
    val rowIndex: Int,
    val pageIndices: List<Int>
)

/**
 * Visible layout item bounds along the primary scroll axis, used to compute the dominant visible
 * page for synchronized page counters and slider tracking.
 */
data class VisiblePageAxisSpan(
    val pageIndex: Int,
    val startPx: Int,
    val endPx: Int
)

/**
 * Explicit programmatic scroll command emitted when the user drags the page slider, taps Prev/Next,
 * picks a thumbnail, uses Jump-to-Page, switches layout modes, or navigates to a search match.
 */
data class PdfScrollToPageRequest(
    val nonce: Long,
    val pageIndex: Int,
    val focusBox: OcrBoundingBox? = null,
    val animate: Boolean = false
)

/**
 * Pure Kotlin multi-page layout math shared across Android, iOS, Desktop, and Web viewers.
 */
object PdfPageLayoutMath {

    fun computeSpreadRows(pageCount: Int): List<PdfSpreadRow> {
        if (pageCount <= 0) return emptyList()
        val rows = mutableListOf<PdfSpreadRow>()
        rows.add(PdfSpreadRow(rowIndex = 0, pageIndices = listOf(0)))
        var page = 1
        var rowIdx = 1
        while (page < pageCount) {
            if (page + 1 < pageCount) {
                rows.add(PdfSpreadRow(rowIndex = rowIdx, pageIndices = listOf(page, page + 1)))
                page += 2
            } else {
                rows.add(PdfSpreadRow(rowIndex = rowIdx, pageIndices = listOf(page)))
                page += 1
            }
            rowIdx++
        }
        return rows
    }

    fun spreadRowIndexForPage(pageIndex: Int, pageCount: Int): Int {
        if (pageCount <= 1 || pageIndex <= 0) return 0
        val clamped = pageIndex.coerceIn(0, pageCount - 1)
        return ((clamped - 1) / 2) + 1
    }

    fun panClampModeForLayout(layoutMode: PdfPageLayoutMode): PdfPanClampMode = when (layoutMode) {
        PdfPageLayoutMode.SINGLE_PAGE -> PdfPanClampMode.FULL_2D
        PdfPageLayoutMode.CONTINUOUS_VERTICAL,
        PdfPageLayoutMode.TWO_PAGE_SPREAD -> PdfPanClampMode.HORIZONTAL_ONLY
        PdfPageLayoutMode.CONTINUOUS_HORIZONTAL -> PdfPanClampMode.VERTICAL_ONLY
    }

    /**
     * Determines the dominant visible page inside `[viewportStartPx, viewportEndPx]` by measuring
     * the visible intersection length of each rendered page. Breaks ties by choosing the page
     * whose center is closest to the viewport midpoint, then lower page index.
     */
    fun findDominantVisiblePage(
        visibleSpans: List<VisiblePageAxisSpan>,
        viewportStartPx: Int,
        viewportEndPx: Int
    ): Int? {
        if (visibleSpans.isEmpty() || viewportEndPx <= viewportStartPx) return null
        val viewportMid = (viewportStartPx + viewportEndPx) * 0.5f

        var bestPage: Int? = null
        var bestVisibleLength = -1
        var bestCenterDist = Float.POSITIVE_INFINITY

        for (span in visibleSpans) {
            val visibleStart = max(span.startPx, viewportStartPx)
            val visibleEnd = min(span.endPx, viewportEndPx)
            val visibleLength = (visibleEnd - visibleStart).coerceAtLeast(0)
            if (visibleLength <= 0) continue

            val center = (span.startPx + span.endPx) * 0.5f
            val dist = abs(center - viewportMid)

            val isBetter = when {
                visibleLength > bestVisibleLength -> true
                visibleLength == bestVisibleLength && dist < bestCenterDist - 1f -> true
                visibleLength == bestVisibleLength && abs(dist - bestCenterDist) <= 1f &&
                    (bestPage == null || span.pageIndex < bestPage) -> true
                else -> false
            }
            if (isBetter) {
                bestPage = span.pageIndex
                bestVisibleLength = visibleLength
                bestCenterDist = dist
            }
        }
        return bestPage
    }

    /**
     * Single authoritative aspect-ratio-safe page sizing rule:
     * Given base 1x dimensions `(baseWidthPx, baseHeightPx)` matching `geometry.aspectRatio`,
     * multiplies BOTH dimensions by the exact same clamped zoom scale so
     * `measuredWidth / measuredHeight == geometry.aspectRatio` always holds.
     */
    fun scaleUniformlyPreservingAspect(
        baseWidthPx: Float,
        baseHeightPx: Float,
        zoomScale: Float
    ): Pair<Float, Float> {
        val safeBaseW = baseWidthPx.coerceAtLeast(1f)
        val safeBaseH = baseHeightPx.coerceAtLeast(1f)
        val clampedZoom = PdfViewportCalculator.clampZoom(zoomScale)
        var targetW = safeBaseW * clampedZoom
        var targetH = safeBaseH * clampedZoom
        val minDim = min(targetW, targetH)
        if (minDim < 32f && minDim > 0f) {
            val lift = 32f / minDim
            targetW *= lift
            targetH *= lift
        }
        return targetW to targetH
    }

    /**
     * Computes the exact aspect-ratio-preserving pixel size `(widthPx, heightPx)` for a single page
     * card inside a continuous vertical layout of base width [containerWidthPx] and zoom [zoomScale].
     * Never clamps width and height independently.
     */
    fun computeContinuousVerticalPageSizePx(
        containerWidthPx: Float,
        geometry: PdfPageGeometry,
        zoomScale: Float
    ): Pair<Float, Float> {
        val safeW = containerWidthPx.coerceAtLeast(64f)
        val baseH = (safeW / geometry.aspectRatio).coerceAtLeast(1f)
        return scaleUniformlyPreservingAspect(
            baseWidthPx = safeW,
            baseHeightPx = baseH,
            zoomScale = zoomScale
        )
    }

    /**
     * Individual page placement inside a two-page spread row, preserving every page's own real
     * aspect ratio without forcing mixed-size pages to stretch to match their neighbour.
     */
    data class SpreadPageMetrics(
        val pageIndex: Int,
        val widthPx: Float,
        val heightPx: Float
    )

    /**
     * Complete aspect-ratio-safe geometry for one row in [PdfPageLayoutMode.TWO_PAGE_SPREAD].
     */
    data class SpreadRowLayout(
        val pages: List<SpreadPageMetrics>,
        val gapPx: Float,
        val totalWidthPx: Float,
        val totalHeightPx: Float
    )

    /**
     * Computes exact aspect-ratio-preserving page sizes and total spread extent for a row in
     * [PdfPageLayoutMode.TWO_PAGE_SPREAD]. Each page retains its own [PdfPageGeometry.aspectRatio],
     * and zoom multiplies every page's width and height by the identical scale factor.
     */
    fun computeTwoPageSpreadRowLayout(
        rowAvailableWidthPx: Float,
        baseSpreadGapPx: Float,
        pageGeometries: List<PdfPageGeometry>,
        zoomScale: Float
    ): SpreadRowLayout {
        if (pageGeometries.isEmpty()) {
            return SpreadRowLayout(emptyList(), 0f, 0f, 0f)
        }
        val safeRowW = rowAvailableWidthPx.coerceAtLeast(120f)
        val safeBaseGap = baseSpreadGapPx.coerceAtLeast(0f)
        val clampedZoom = PdfViewportCalculator.clampZoom(zoomScale)

        val isPair = pageGeometries.size >= 2
        val perPageBaseW = if (isPair) {
            ((safeRowW - safeBaseGap) * 0.5f).coerceAtLeast(48f)
        } else {
            // Cover page or lone trailing page uses balanced 68% width while preserving aspect ratio
            (safeRowW * 0.68f).coerceAtLeast(64f)
        }
        val scaledGap = if (isPair) safeBaseGap * clampedZoom else 0f

        val metrics = pageGeometries.map { geom ->
            val baseH = (perPageBaseW / geom.aspectRatio).coerceAtLeast(1f)
            val (wPx, hPx) = scaleUniformlyPreservingAspect(
                baseWidthPx = perPageBaseW,
                baseHeightPx = baseH,
                zoomScale = clampedZoom
            )
            SpreadPageMetrics(
                pageIndex = geom.pageIndex,
                widthPx = wPx,
                heightPx = hPx
            )
        }
        val totalW = metrics.sumOf { it.widthPx.toDouble() }.toFloat() +
            scaledGap * (metrics.size - 1).coerceAtLeast(0)
        val totalH = metrics.maxOfOrNull { it.heightPx } ?: 0f
        return SpreadRowLayout(
            pages = metrics,
            gapPx = scaledGap,
            totalWidthPx = totalW,
            totalHeightPx = totalH
        )
    }

    /**
     * Computes the exact aspect-ratio-preserving pixel size `(widthPx, heightPx)` for a single page
     * card inside a continuous horizontal layout of viewport `(containerWidthPx, containerHeightPx)`
     * and zoom [zoomScale]. Both axes scale uniformly.
     */
    fun computeContinuousHorizontalPageSizePx(
        containerHeightPx: Float,
        containerWidthPx: Float,
        geometry: PdfPageGeometry,
        zoomScale: Float
    ): Pair<Float, Float> {
        val safeH = containerHeightPx.coerceAtLeast(64f)
        val safeW = containerWidthPx.coerceAtLeast(64f)
        val (baseW, baseH) = PdfViewportCalculator.calculateBaseFittedPageSize(
            viewportWidthPx = safeW,
            viewportHeightPx = safeH,
            pageWidthPts = geometry.widthPoints,
            pageHeightPts = geometry.heightPoints
        )
        return scaleUniformlyPreservingAspect(
            baseWidthPx = baseW,
            baseHeightPx = baseH,
            zoomScale = zoomScale
        )
    }

    /**
     * Computes the lazy prefetch page window around currently visible pages, bounded cleanly
     * to `[0, pageCount - 1]`.
     */
    fun computePrefetchWindow(
        visiblePages: Set<Int>,
        pageCount: Int,
        radius: Int = 1
    ): List<Int> {
        if (pageCount <= 0 || visiblePages.isEmpty()) return emptyList()
        val sortedVisible = visiblePages.filter { it in 0 until pageCount }.sorted()
        if (sortedVisible.isEmpty()) return emptyList()
        val ordered = LinkedHashSet<Int>(sortedVisible.size + radius * 2)
        // Prioritize strictly visible pages first
        ordered.addAll(sortedVisible)
        val minVis = sortedVisible.first()
        val maxVis = sortedVisible.last()
        for (offset in 1..radius) {
            if (maxVis + offset < pageCount) ordered.add(maxVis + offset)
            if (minVis - offset >= 0) ordered.add(minVis - offset)
        }
        return ordered.toList()
    }
}
