package com.example.foliodesk.core.shared.domain.viewer

import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

enum class PdfFitMode {
    FIT_PAGE,
    FIT_WIDTH,
    CUSTOM
}

data class PdfPanOffset(
    val x: Float = 0f,
    val y: Float = 0f
) {
    companion object {
        val Zero = PdfPanOffset(0f, 0f)
    }
}

data class PdfPanBounds(
    val maxPanX: Float,
    val maxPanY: Float,
    val basePageWidthPx: Float,
    val basePageHeightPx: Float,
    val scaledPageWidthPx: Float,
    val scaledPageHeightPx: Float
)

/**
 * Exact layout-aware Fit Width target computed from real viewport, layout paddings,
 * active page/spread geometries, and optional scrubber safe inset.
 */
data class PdfFitWidthTarget(
    val zoomScale: Float,
    val panOffset: PdfPanOffset,
    val usableWidthPx: Float,
    val baseContentWidthPx: Float,
    val scaledContentWidthPx: Float,
    val scaledContentHeightPx: Float
)

data class PdfViewportRect(
    val leftPx: Float,
    val topPx: Float,
    val rightPx: Float,
    val bottomPx: Float
) {
    val widthPx: Float get() = (rightPx - leftPx).coerceAtLeast(0f)
    val heightPx: Float get() = (bottomPx - topPx).coerceAtLeast(0f)
}

/**
 * Pure Kotlin specification for a single progressive high-resolution PDF page tile.
 */
data class PdfTileSpec(
    val col: Int,
    val row: Int,
    val gridCols: Int,
    val gridRows: Int,
    val qualityBucket: Int,
    val normalizedRect: OcrBoundingBox,
    val fullPageWidthPx: Int,
    val fullPageHeightPx: Int,
    val tileWidthPx: Int,
    val tileHeightPx: Int,
    val isVisible: Boolean,
    val priorityDistance: Float
)

/**
 * Pure Kotlin viewport tile plan for progressive high-resolution PDF rendering up to 8x zoom.
 */
data class PdfTilePlan(
    val qualityBucket: Int,
    val effectiveScaleMultiplier: Float,
    val fullPageWidthPx: Int,
    val fullPageHeightPx: Int,
    val gridCols: Int,
    val gridRows: Int,
    val visibleNormalizedRect: OcrBoundingBox,
    val tiles: List<PdfTileSpec>,
    val visibleTileCount: Int = tiles.count { it.isVisible },
    val prefetchTileCount: Int = tiles.count { !it.isVisible }
)

/**
 * Pure Kotlin viewport geometry, focal-point zoom, pan boundary, and progressive tile-grid
 * calculator for the PDF reader. Zero Android dependencies for deterministic unit testing and
 * clean cross-platform extraction.
 */
object PdfViewportCalculator {
    const val MIN_ZOOM: Float = 0.5f
    const val MAX_ZOOM: Float = 8.0f
    const val DEFAULT_ZOOM: Float = 1.0f
    const val DOUBLE_TAP_ZOOM: Float = 2.0f
    const val ZOOM_STEP: Float = 0.25f

    const val TILE_TRIGGER_ZOOM: Float = 1.20f
    const val MIN_CRISP_PREVIEW_DENSITY_RATIO: Float = 0.98f
    const val DEFAULT_TILE_SIZE_PX: Int = 640
    const val MAX_TILE_DIMENSION_PX: Int = 1024
    const val MAX_TILES_PER_PLAN: Int = 16
    const val MAX_PREFETCH_TILES_PER_PLAN: Int = 8
    const val MIN_VISIBLE_PREVIEW_WIDTH_PX: Int = 360
    const val MAX_PREVIEW_WIDTH_PX: Int = 1600
    const val MAX_PREVIEW_HEIGHT_PX: Int = 2400

    private const val DEFAULT_VIEWPORT_WIDTH_PX = 1080f
    private const val DEFAULT_VIEWPORT_HEIGHT_PX = 1600f
    private const val DEFAULT_PAGE_ASPECT = 1f / 1.4142f // ISO A4 portrait

    fun clampZoom(scale: Float): Float = scale.coerceIn(MIN_ZOOM, MAX_ZOOM)

    fun zoomPercentage(scale: Float): Int = (clampZoom(scale) * 100f).roundToInt()

    /**
     * Progressive zoom-in step for toolbar buttons:
     * - 0.5x..2.0x -> +0.25x (fine reading adjustments)
     * - 2.0x..4.0x -> +0.50x
     * - 4.0x..8.0x -> +1.00x (quick high-detail inspection up to 800%)
     */
    fun nextZoomInScale(currentZoom: Float): Float {
        val current = clampZoom(currentZoom)
        val step = when {
            current < 2.0f - 0.001f -> ZOOM_STEP
            current < 4.0f - 0.001f -> 0.5f
            else -> 1.0f
        }
        return clampZoom(((current + step) * 100f).roundToInt() / 100f)
    }

    /**
     * Symmetric zoom-out step for toolbar buttons.
     */
    fun nextZoomOutScale(currentZoom: Float): Float {
        val current = clampZoom(currentZoom)
        val step = when {
            current > 4.0f + 0.001f -> 1.0f
            current > 2.0f + 0.001f -> 0.5f
            else -> ZOOM_STEP
        }
        return clampZoom(((current - step) * 100f).roundToInt() / 100f)
    }

    /**
     * Computes the exact zoom scale required to fit the page width into the usable viewport width.
     *
     * Never applies an arbitrary reading magnification (such as 1.35x): if the page already fills
     * the usable width at 1.0x, Fit Width remains at 1.0x.
     */
    fun calculateFitWidthZoom(
        viewportWidthPx: Float,
        viewportHeightPx: Float,
        pageWidthPts: Int,
        pageHeightPts: Int
    ): Float {
        val safeViewportW = if (viewportWidthPx > 64f) viewportWidthPx else DEFAULT_VIEWPORT_WIDTH_PX
        val safeViewportH = if (viewportHeightPx > 64f) viewportHeightPx else DEFAULT_VIEWPORT_HEIGHT_PX
        val (baseW, _) = calculateBaseFittedPageSize(
            viewportWidthPx = safeViewportW,
            viewportHeightPx = safeViewportH,
            pageWidthPts = pageWidthPts,
            pageHeightPts = pageHeightPts
        )
        if (baseW <= 0.5f) return DEFAULT_ZOOM
        val ratio = safeViewportW / baseW
        return if (ratio <= 1.001f) DEFAULT_ZOOM else clampZoom(ratio)
    }

    /**
     * Computes the exact layout-aware Fit Width zoom scale and aligned pan offset using the
     * unified [PdfLayoutMetrics] geometry authority shared with [PdfFocalZoomMath] and the
     * Compose layout stages.
     *
     * Rules across all four layout modes:
     * - [com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode.SINGLE_PAGE]:
     *   Fits the active page's visual width into `viewportW - 2 * singlePagePaddingPx` (minus any
     *   optional scrubber inset). If already filling width at 1.0x, stays at 1.0x. Top-aligns
     *   vertically when the scaled height exceeds the padded inner height.
     * - [com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode.CONTINUOUS_VERTICAL]:
     *   At 1.0x, pages already span `viewportW - 2 * verticalPaddingPx`. Stays at 1.0x without
     *   arbitrary magnification or horizontal edge clipping.
     * - [com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode.CONTINUOUS_HORIZONTAL]:
     *   Fits the active page's rendered width into `viewportW - 2 * horizontalPaddingPx`, top-aligning
     *   along the vertical cross-axis when the scaled page height exceeds the padded height.
     * - [com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode.TWO_PAGE_SPREAD]:
     *   Uses the active spread row's real page geometries (handling paired spreads with mixed aspect
     *   ratios, single cover page, and lone trailing page). Paired rows already fill the usable
     *   spread width at 1.0x and remain at 1.0x; lone cover/trailing pages scale cleanly to fill
     *   the usable spread width without clipping.
     */
    fun calculateFitWidthTarget(
        metrics: PdfLayoutMetrics,
        focusPageIndex: Int = metrics.currentPageIndex,
        scrubberReservedWidthPx: Float = 0f
    ): PdfFitWidthTarget {
        val safeViewportW = if (metrics.viewportWidthPx > 64f) metrics.viewportWidthPx else DEFAULT_VIEWPORT_WIDTH_PX
        val safeViewportH = if (metrics.viewportHeightPx > 64f) metrics.viewportHeightPx else DEFAULT_VIEWPORT_HEIGHT_PX
        val safeScrubberInset = scrubberReservedWidthPx.coerceAtLeast(0f)
        val safePageIndex = focusPageIndex.coerceIn(0, (metrics.pageCount - 1).coerceAtLeast(0))
        val geom = metrics.geometryFor(safePageIndex)

        return when (metrics.layoutMode) {
            com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode.SINGLE_PAGE -> {
                val innerW = (safeViewportW - metrics.singlePagePaddingPx * 2f).coerceAtLeast(64f)
                val innerH = (safeViewportH - metrics.singlePagePaddingPx * 2f).coerceAtLeast(64f)
                val usableW = (innerW - safeScrubberInset).coerceAtLeast(64f)
                val (baseW, baseH) = calculateBaseFittedPageSize(
                    viewportWidthPx = innerW,
                    viewportHeightPx = innerH,
                    pageWidthPts = geom.widthPoints,
                    pageHeightPts = geom.heightPoints
                )
                val rawRatio = if (baseW > 0.5f) usableW / baseW else DEFAULT_ZOOM
                val zoom = if (rawRatio <= 1.001f) DEFAULT_ZOOM else clampZoom(rawRatio)
                val scaledW = baseW * zoom
                val scaledH = baseH * zoom
                val bounds = PdfFocalZoomMath.computeCrossAxisPanBounds(
                    metrics = metrics,
                    zoomScale = zoom,
                    focusPageIndex = safePageIndex
                )
                val desiredTopPanY = if (scaledH > innerH + 0.5f) {
                    ((scaledH - innerH) * 0.5f).coerceIn(0f, bounds.maxPanY)
                } else {
                    0f
                }
                PdfFitWidthTarget(
                    zoomScale = zoom,
                    panOffset = PdfPanOffset(x = 0f, y = desiredTopPanY),
                    usableWidthPx = usableW,
                    baseContentWidthPx = baseW,
                    scaledContentWidthPx = scaledW,
                    scaledContentHeightPx = scaledH
                )
            }

            com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode.CONTINUOUS_VERTICAL -> {
                val contentBaseW = (safeViewportW - metrics.verticalPaddingPx * 2f).coerceAtLeast(120f)
                val usableW = (contentBaseW - safeScrubberInset).coerceAtLeast(120f)
                val (baseW, baseH) = PdfPageLayoutMath.computeContinuousVerticalPageSizePx(
                    containerWidthPx = contentBaseW,
                    geometry = geom,
                    zoomScale = DEFAULT_ZOOM
                )
                val rawRatio = if (baseW > 0.5f) usableW / baseW else DEFAULT_ZOOM
                val zoom = if (rawRatio <= 1.001f) DEFAULT_ZOOM else clampZoom(rawRatio)
                val (scaledW, scaledH) = PdfPageLayoutMath.computeContinuousVerticalPageSizePx(
                    containerWidthPx = contentBaseW,
                    geometry = geom,
                    zoomScale = zoom
                )
                PdfFitWidthTarget(
                    zoomScale = zoom,
                    panOffset = PdfPanOffset.Zero,
                    usableWidthPx = usableW,
                    baseContentWidthPx = baseW,
                    scaledContentWidthPx = scaledW,
                    scaledContentHeightPx = scaledH
                )
            }

            com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode.CONTINUOUS_HORIZONTAL -> {
                val innerW = (safeViewportW - metrics.horizontalPaddingPx * 2f).coerceAtLeast(120f)
                val innerH = (safeViewportH - metrics.horizontalPaddingPx * 2f).coerceAtLeast(120f)
                val usableW = (innerW - safeScrubberInset).coerceAtLeast(120f)
                val (baseW, baseH) = PdfPageLayoutMath.computeContinuousHorizontalPageSizePx(
                    containerHeightPx = innerH,
                    containerWidthPx = innerW,
                    geometry = geom,
                    zoomScale = DEFAULT_ZOOM
                )
                val rawRatio = if (baseW > 0.5f) usableW / baseW else DEFAULT_ZOOM
                val zoom = if (rawRatio <= 1.001f) DEFAULT_ZOOM else clampZoom(rawRatio)
                val (scaledW, scaledH) = PdfPageLayoutMath.computeContinuousHorizontalPageSizePx(
                    containerHeightPx = innerH,
                    containerWidthPx = innerW,
                    geometry = geom,
                    zoomScale = zoom
                )
                val bounds = PdfFocalZoomMath.computeCrossAxisPanBounds(
                    metrics = metrics,
                    zoomScale = zoom,
                    focusPageIndex = safePageIndex
                )
                val desiredTopPanY = if (scaledH > innerH + 0.5f) {
                    ((scaledH - innerH) * 0.5f).coerceIn(0f, bounds.maxPanY)
                } else {
                    0f
                }
                PdfFitWidthTarget(
                    zoomScale = zoom,
                    panOffset = PdfPanOffset(x = 0f, y = desiredTopPanY),
                    usableWidthPx = usableW,
                    baseContentWidthPx = baseW,
                    scaledContentWidthPx = scaledW,
                    scaledContentHeightPx = scaledH
                )
            }

            com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode.TWO_PAGE_SPREAD -> {
                val rowAvailW = (safeViewportW - metrics.spreadHorizontalPaddingPx * 2f).coerceAtLeast(160f)
                val usableW = (rowAvailW - safeScrubberInset).coerceAtLeast(160f)
                val spreadRows = PdfPageLayoutMath.computeSpreadRows(metrics.pageCount.coerceAtLeast(1))
                val rowIdx = PdfPageLayoutMath.spreadRowIndexForPage(safePageIndex, metrics.pageCount.coerceAtLeast(1))
                val row = spreadRows.getOrNull(rowIdx)
                val rowGeoms = row?.pageIndices?.map { metrics.geometryFor(it) } ?: listOf(geom)
                val rowLayout1x = PdfPageLayoutMath.computeTwoPageSpreadRowLayout(
                    rowAvailableWidthPx = rowAvailW,
                    baseSpreadGapPx = metrics.spreadBaseGapPx,
                    pageGeometries = rowGeoms,
                    zoomScale = DEFAULT_ZOOM
                )
                val baseW = rowLayout1x.totalWidthPx
                val rawRatio = if (baseW > 0.5f) usableW / baseW else DEFAULT_ZOOM
                val zoom = if (rawRatio <= 1.001f) DEFAULT_ZOOM else clampZoom(rawRatio)
                val scaledRowLayout = PdfPageLayoutMath.computeTwoPageSpreadRowLayout(
                    rowAvailableWidthPx = rowAvailW,
                    baseSpreadGapPx = metrics.spreadBaseGapPx,
                    pageGeometries = rowGeoms,
                    zoomScale = zoom
                )
                PdfFitWidthTarget(
                    zoomScale = zoom,
                    panOffset = PdfPanOffset.Zero,
                    usableWidthPx = usableW,
                    baseContentWidthPx = baseW,
                    scaledContentWidthPx = scaledRowLayout.totalWidthPx,
                    scaledContentHeightPx = scaledRowLayout.totalHeightPx
                )
            }
        }
    }

    /**
     * Convenience overload returning the exact layout-aware Fit Width zoom scale from [metrics].
     */
    fun calculateFitWidthZoom(
        metrics: PdfLayoutMetrics,
        focusPageIndex: Int = metrics.currentPageIndex,
        scrubberReservedWidthPx: Float = 0f
    ): Float = calculateFitWidthTarget(
        metrics = metrics,
        focusPageIndex = focusPageIndex,
        scrubberReservedWidthPx = scrubberReservedWidthPx
    ).zoomScale

    /**
     * Computes dynamic horizontal and vertical pan limits from actual page aspect ratio,
     * viewport dimensions, and current zoom scale.
     */
    fun calculatePanBounds(
        zoomScale: Float,
        viewportWidthPx: Float,
        viewportHeightPx: Float,
        pageWidthPts: Int,
        pageHeightPts: Int
    ): PdfPanBounds {
        val clampedZoom = clampZoom(zoomScale)
        val safeViewportW = if (viewportWidthPx > 64f) viewportWidthPx else DEFAULT_VIEWPORT_WIDTH_PX
        val safeViewportH = if (viewportHeightPx > 64f) viewportHeightPx else DEFAULT_VIEWPORT_HEIGHT_PX

        val (baseW, baseH) = calculateBaseFittedPageSize(
            viewportWidthPx = safeViewportW,
            viewportHeightPx = safeViewportH,
            pageWidthPts = pageWidthPts,
            pageHeightPts = pageHeightPts
        )

        val scaledW = baseW * clampedZoom
        val scaledH = baseH * clampedZoom

        if (clampedZoom <= 1.005f) {
            return PdfPanBounds(
                maxPanX = 0f,
                maxPanY = 0f,
                basePageWidthPx = baseW,
                basePageHeightPx = baseH,
                scaledPageWidthPx = scaledW,
                scaledPageHeightPx = scaledH
            )
        }

        val viewportOverflowX = (scaledW - safeViewportW) / 2f
        val viewportOverflowY = (scaledH - safeViewportH) / 2f
        val pageGrowthX = (baseW * (clampedZoom - 1f)) / 2f
        val pageGrowthY = (baseH * (clampedZoom - 1f)) / 2f

        val maxPanX = max(viewportOverflowX, pageGrowthX).coerceAtLeast(0f)
        val maxPanY = max(viewportOverflowY, pageGrowthY).coerceAtLeast(0f)

        return PdfPanBounds(
            maxPanX = maxPanX,
            maxPanY = maxPanY,
            basePageWidthPx = baseW,
            basePageHeightPx = baseH,
            scaledPageWidthPx = scaledW,
            scaledPageHeightPx = scaledH
        )
    }

    /**
     * Clamps a requested pan offset within the dynamic bounds for the current zoom and viewport.
     */
    fun clampPan(
        pan: PdfPanOffset,
        zoomScale: Float,
        viewportWidthPx: Float,
        viewportHeightPx: Float,
        pageWidthPts: Int,
        pageHeightPts: Int
    ): PdfPanOffset {
        val bounds = calculatePanBounds(
            zoomScale = zoomScale,
            viewportWidthPx = viewportWidthPx,
            viewportHeightPx = viewportHeightPx,
            pageWidthPts = pageWidthPts,
            pageHeightPts = pageHeightPts
        )
        if (bounds.maxPanX <= 0f && bounds.maxPanY <= 0f) {
            return PdfPanOffset.Zero
        }
        return PdfPanOffset(
            x = pan.x.coerceIn(-bounds.maxPanX, bounds.maxPanX),
            y = pan.y.coerceIn(-bounds.maxPanY, bounds.maxPanY)
        )
    }

    /**
     * True focal-point-preserving zoom and simultaneous pan transform.
     * Keeps the exact document coordinate under `(focalXInViewport, focalYInViewport)` anchored
     * beneath the user's fingers while zooming from [currentZoom] to [targetZoom] and applying
     * centroid translation `(panDeltaX, panDeltaY)`, then clamps cleanly to dynamic pan bounds.
     */
    fun computeFocalPointZoomPan(
        currentZoom: Float,
        targetZoom: Float,
        currentPan: PdfPanOffset,
        panDeltaX: Float = 0f,
        panDeltaY: Float = 0f,
        focalXInViewport: Float,
        focalYInViewport: Float,
        viewportWidthPx: Float,
        viewportHeightPx: Float,
        pageWidthPts: Int,
        pageHeightPts: Int
    ): Pair<Float, PdfPanOffset> {
        val safeViewportW = if (viewportWidthPx > 64f) viewportWidthPx else DEFAULT_VIEWPORT_WIDTH_PX
        val safeViewportH = if (viewportHeightPx > 64f) viewportHeightPx else DEFAULT_VIEWPORT_HEIGHT_PX
        val oldZoom = clampZoom(currentZoom)
        val newZoom = clampZoom(targetZoom)

        val centerX = safeViewportW * 0.5f
        val centerY = safeViewportH * 0.5f

        val safeFocalX = if (focalXInViewport.isFinite()) focalXInViewport else centerX
        val safeFocalY = if (focalYInViewport.isFinite()) focalYInViewport else centerY

        // Unscaled document vector relative to page center underneath the focal point prior to zoom.
        val docRelX = (safeFocalX - centerX - currentPan.x) / oldZoom
        val docRelY = (safeFocalY - centerY - currentPan.y) / oldZoom

        // Anchor the exact same document point under (focal + panDelta) at newZoom.
        val desiredPan = PdfPanOffset(
            x = (safeFocalX + panDeltaX) - centerX - (docRelX * newZoom),
            y = (safeFocalY + panDeltaY) - centerY - (docRelY * newZoom)
        )

        val clampedPan = clampPan(
            pan = desiredPan,
            zoomScale = newZoom,
            viewportWidthPx = safeViewportW,
            viewportHeightPx = safeViewportH,
            pageWidthPts = pageWidthPts,
            pageHeightPts = pageHeightPts
        )
        return newZoom to clampedPan
    }

    /**
     * Cycles double-tap zoom between 1.0x (Fit Page) and 2.0x (or resets from >=1.75x to 1.0x),
     * anchoring the tapped focal point smoothly beneath the tap location.
     */
    fun computeDoubleTapTarget(
        currentZoom: Float,
        tapXInViewport: Float,
        tapYInViewport: Float,
        viewportWidthPx: Float,
        viewportHeightPx: Float,
        pageWidthPts: Int,
        pageHeightPts: Int,
        currentPan: PdfPanOffset = PdfPanOffset.Zero
    ): Pair<Float, PdfPanOffset> {
        return if (currentZoom < 1.75f) {
            computeFocalPointZoomPan(
                currentZoom = currentZoom,
                targetZoom = 2.0f,
                currentPan = currentPan,
                panDeltaX = 0f,
                panDeltaY = 0f,
                focalXInViewport = tapXInViewport,
                focalYInViewport = tapYInViewport,
                viewportWidthPx = viewportWidthPx,
                viewportHeightPx = viewportHeightPx,
                pageWidthPts = pageWidthPts,
                pageHeightPts = pageHeightPts
            )
        } else {
            DEFAULT_ZOOM to PdfPanOffset.Zero
        }
    }

    /**
     * Computes the exact CSS/Compose display dimensions `(widthPx, heightPx)` of a page in the
     * active [layoutMode] at [zoomScale], matching `PdfViewerLayouts.kt` without height-shrinking
     * full-width vertical continuous pages.
     */
    fun computeDisplayedPageSizePx(
        layoutMode: com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode,
        viewportWidthPx: Float,
        viewportHeightPx: Float,
        pageWidthPts: Int,
        pageHeightPts: Int,
        zoomScale: Float = DEFAULT_ZOOM,
        layoutDensity: Float = 1f,
        isSpreadPaired: Boolean = false
    ): Pair<Float, Float> {
        val safeViewportW = if (viewportWidthPx > 64f) viewportWidthPx else DEFAULT_VIEWPORT_WIDTH_PX
        val safeViewportH = if (viewportHeightPx > 64f) viewportHeightPx else DEFAULT_VIEWPORT_HEIGHT_PX
        val safeDensity = if (layoutDensity.isFinite() && layoutDensity > 0.25f) layoutDensity else 1f
        val clampedZoom = clampZoom(zoomScale)
        val geom = PdfPageGeometry(
            pageIndex = 0,
            widthPoints = pageWidthPts.coerceAtLeast(1),
            heightPoints = pageHeightPts.coerceAtLeast(1)
        )
        return when (layoutMode) {
            com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode.CONTINUOUS_VERTICAL -> {
                val contentW = (safeViewportW - 24f * safeDensity).coerceAtLeast(120f)
                PdfPageLayoutMath.computeContinuousVerticalPageSizePx(
                    containerWidthPx = contentW,
                    geometry = geom,
                    zoomScale = clampedZoom
                )
            }

            com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode.TWO_PAGE_SPREAD -> {
                val rowAvailW = (safeViewportW - 24f * safeDensity).coerceAtLeast(160f)
                val baseGap = 8f * safeDensity
                val geoms = if (isSpreadPaired) listOf(geom, geom.copy(pageIndex = 1)) else listOf(geom)
                val rowLayout = PdfPageLayoutMath.computeTwoPageSpreadRowLayout(
                    rowAvailableWidthPx = rowAvailW,
                    baseSpreadGapPx = baseGap,
                    pageGeometries = geoms,
                    zoomScale = clampedZoom
                )
                val first = rowLayout.pages.firstOrNull()
                if (first != null) first.widthPx to first.heightPx else {
                    val (bw, bh) = calculateBaseFittedPageSize(safeViewportW, safeViewportH, pageWidthPts, pageHeightPts)
                    (bw * clampedZoom) to (bh * clampedZoom)
                }
            }

            com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode.CONTINUOUS_HORIZONTAL -> {
                val innerW = (safeViewportW - 28f * safeDensity).coerceAtLeast(120f)
                val innerH = (safeViewportH - 28f * safeDensity).coerceAtLeast(120f)
                PdfPageLayoutMath.computeContinuousHorizontalPageSizePx(
                    containerHeightPx = innerH,
                    containerWidthPx = innerW,
                    geometry = geom,
                    zoomScale = clampedZoom
                )
            }

            com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode.SINGLE_PAGE -> {
                val innerW = (safeViewportW - 32f * safeDensity).coerceAtLeast(64f)
                val innerH = (safeViewportH - 32f * safeDensity).coerceAtLeast(64f)
                val (baseW, baseH) = calculateBaseFittedPageSize(
                    viewportWidthPx = innerW,
                    viewportHeightPx = innerH,
                    pageWidthPts = pageWidthPts,
                    pageHeightPts = pageHeightPts
                )
                (baseW * clampedZoom) to (baseH * clampedZoom)
            }
        }
    }

    /**
     * Ratio of actual preview bitmap pixels to required displayed pixels (`>= 1.0f` means at least
     * 1:1 physical pixel density on both axes; `< 0.98f` indicates visible upscaling/blurriness).
     */
    fun computePreviewPixelDensityRatio(
        previewWidthPx: Int,
        previewHeightPx: Int,
        requiredWidthPx: Float,
        requiredHeightPx: Float
    ): Float {
        if (previewWidthPx <= 0 || previewHeightPx <= 0 || requiredWidthPx <= 1f || requiredHeightPx <= 1f) {
            return 0f
        }
        val ratioX = previewWidthPx.toFloat() / requiredWidthPx
        val ratioY = previewHeightPx.toFloat() / requiredHeightPx
        return min(ratioX, ratioY)
    }

    /**
     * Computes a memory-aware full-page preview width proportional to the active layout's actual
     * displayed page width, simultaneously visible page count, page role (dominant visible,
     * non-dominant visible, or adjacent prefetch), and reserved preview memory budget so every
     * visible page gets a crisp, readable preview without evicting sibling visible pages.
     */
    fun targetPreviewWidthPx(
        viewportWidthPx: Float,
        viewportHeightPx: Float,
        pageWidthPts: Int,
        pageHeightPts: Int,
        visiblePageCount: Int = 1,
        isDominantPage: Boolean = true,
        isVisiblePage: Boolean = true,
        availablePreviewBudgetBytes: Long = 0L,
        layoutMode: com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode =
            com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode.SINGLE_PAGE,
        layoutDensity: Float = 1f
    ): Int {
        val safeViewportW = if (viewportWidthPx > 64f) viewportWidthPx else DEFAULT_VIEWPORT_WIDTH_PX
        val safeViewportH = if (viewportHeightPx > 64f) viewportHeightPx else DEFAULT_VIEWPORT_HEIGHT_PX
        val (baseW, _) = computeDisplayedPageSizePx(
            layoutMode = layoutMode,
            viewportWidthPx = safeViewportW,
            viewportHeightPx = safeViewportH,
            pageWidthPts = pageWidthPts,
            pageHeightPts = pageHeightPts,
            zoomScale = DEFAULT_ZOOM,
            layoutDensity = layoutDensity
        )
        val rawPreferred = (baseW * 1.25f).roundToInt().coerceIn(720, MAX_PREVIEW_WIDTH_PX)
        val safeVisibleCount = visiblePageCount.coerceAtLeast(1)

        // Role-based scaling: keep dominant visible pages sharpest; share budget smoothly across
        // multi-page spreads; render off-screen adjacent prefetch pages crisp enough to avoid blur
        // on immediate scroll entry while remaining memory-conscious.
        val roleScale = when {
            !isVisiblePage -> 0.85f
            safeVisibleCount >= 4 && !isDominantPage -> 0.78f
            safeVisibleCount >= 3 && !isDominantPage -> 0.84f
            safeVisibleCount >= 2 && !isDominantPage -> 0.92f
            else -> 1.0f
        }
        var targetW = (rawPreferred * roleScale).roundToInt()
            .coerceIn(if (isVisiblePage) 540 else 480, MAX_PREVIEW_WIDTH_PX)

        // Memory-budget-aware downsampling: estimate actual ARGB_8888 output bytes and scale down
        // proportionally before ever evicting a visible page when visible pages share a tight budget.
        if (availablePreviewBudgetBytes > 0L) {
            val aspect = if (pageWidthPts > 0 && pageHeightPts > 0) {
                pageWidthPts.toFloat() / pageHeightPts.toFloat()
            } else {
                DEFAULT_PAGE_ASPECT
            }.coerceIn(0.2f, 5.0f)

            val budgetShareBytes = if (isVisiblePage) {
                // Allocate ~85% of reserved preview budget fairly across all simultaneously visible pages
                ((availablePreviewBudgetBytes * 0.85) / safeVisibleCount.toDouble()).toLong()
            } else {
                // Prefetch pages take at most half of a single visible share
                ((availablePreviewBudgetBytes * 0.40) / safeVisibleCount.toDouble()).toLong()
            }.coerceAtLeast(360L * 360L * 4L)

            val estimatedBytes = estimatePreviewMemoryBytes(targetW, pageWidthPts, pageHeightPts)
            if (estimatedBytes > budgetShareBytes) {
                // width * (width / aspect) * 4 <= budgetShareBytes  =>  width <= sqrt(budget * aspect / 4)
                val maxWidthForBudget = kotlin.math.sqrt(
                    (budgetShareBytes.toDouble() * aspect.toDouble()) / 4.0
                ).roundToInt()
                targetW = min(targetW, maxWidthForBudget).coerceAtLeast(MIN_VISIBLE_PREVIEW_WIDTH_PX)
            }
        }

        return targetW.coerceIn(MIN_VISIBLE_PREVIEW_WIDTH_PX, MAX_PREVIEW_WIDTH_PX)
    }

    /**
     * Computes the actual bitmap width produced for [targetWidthPx] after isotropic height clamping
     * at [MAX_PREVIEW_HEIGHT_PX], preventing spurious upgrade re-renders on tall narrow pages.
     */
    fun expectedPreviewOutputWidthPx(
        targetWidthPx: Int,
        pageWidthPts: Int,
        pageHeightPts: Int
    ): Int {
        val safeW = targetWidthPx.coerceIn(MIN_VISIBLE_PREVIEW_WIDTH_PX, MAX_PREVIEW_WIDTH_PX)
        val pw = pageWidthPts.coerceAtLeast(1).toFloat()
        val ph = pageHeightPts.coerceAtLeast(1).toFloat()
        var scale = safeW.toFloat() / pw
        if (ph * scale > MAX_PREVIEW_HEIGHT_PX) {
            scale = MAX_PREVIEW_HEIGHT_PX.toFloat() / ph
        }
        return (pw * scale).roundToInt().coerceAtLeast(32)
    }

    /**
     * Estimates ARGB_8888 preview memory footprint in bytes using actual visual aspect ratio and
     * the isotropic [MAX_PREVIEW_HEIGHT_PX] clamp.
     */
    fun estimatePreviewMemoryBytes(
        targetWidthPx: Int,
        pageWidthPts: Int,
        pageHeightPts: Int
    ): Long {
        val safeW = targetWidthPx.coerceIn(MIN_VISIBLE_PREVIEW_WIDTH_PX, MAX_PREVIEW_WIDTH_PX)
        val pw = pageWidthPts.coerceAtLeast(1).toFloat()
        val ph = pageHeightPts.coerceAtLeast(1).toFloat()
        var scale = safeW.toFloat() / pw
        if (ph * scale > MAX_PREVIEW_HEIGHT_PX) {
            scale = MAX_PREVIEW_HEIGHT_PX.toFloat() / ph
        }
        val outW = (pw * scale).roundToInt().coerceAtLeast(32).toLong()
        val outH = (ph * scale).roundToInt().coerceAtLeast(32).toLong()
        return outW * outH * 4L
    }

    /**
     * Discrete progressive resolution quality bucket for zoomed tile rendering up to 8x.
     * Returns 0 when base preview alone is sufficient (`zoomScale <= TILE_TRIGGER_ZOOM`).
     */
    fun tileQualityBucketForZoom(zoomScale: Float): Int {
        val clamped = clampZoom(zoomScale)
        return when {
            clamped <= TILE_TRIGGER_ZOOM -> 0
            clamped <= 1.85f -> 1
            clamped <= 3.10f -> 2
            clamped <= 5.20f -> 3
            else -> 4
        }
    }

    fun effectiveScaleForQualityBucket(qualityBucket: Int): Float = when (qualityBucket) {
        1 -> 2.0f
        2 -> 3.25f
        3 -> 5.25f
        4 -> 8.0f
        else -> 1.0f
    }

    /**
     * Computes the normalized `[0..1]` rectangle of the page currently visible in the viewport.
     */
    fun computeVisibleNormalizedRect(
        viewportWidthPx: Float,
        viewportHeightPx: Float,
        pageWidthPts: Int,
        pageHeightPts: Int,
        zoomScale: Float,
        panOffset: PdfPanOffset
    ): OcrBoundingBox {
        val safeViewportW = if (viewportWidthPx > 64f) viewportWidthPx else DEFAULT_VIEWPORT_WIDTH_PX
        val safeViewportH = if (viewportHeightPx > 64f) viewportHeightPx else DEFAULT_VIEWPORT_HEIGHT_PX
        val clampedZoom = clampZoom(zoomScale)
        val (baseW, baseH) = calculateBaseFittedPageSize(
            viewportWidthPx = safeViewportW,
            viewportHeightPx = safeViewportH,
            pageWidthPts = pageWidthPts,
            pageHeightPts = pageHeightPts
        )
        if (baseW <= 0f || baseH <= 0f) {
            return OcrBoundingBox(0f, 0f, 1f, 1f)
        }

        val cx = safeViewportW * 0.5f
        val cy = safeViewportH * 0.5f
        val scaledW = baseW * clampedZoom
        val scaledH = baseH * clampedZoom
        val pageLeft = cx - scaledW * 0.5f + panOffset.x
        val pageTop = cy - scaledH * 0.5f + panOffset.y

        val normLeft = ((0f - pageLeft) / scaledW).coerceIn(0f, 1f)
        val normTop = ((0f - pageTop) / scaledH).coerceIn(0f, 1f)
        val normRight = ((safeViewportW - pageLeft) / scaledW).coerceIn(0f, 1f)
        val normBottom = ((safeViewportH - pageTop) / scaledH).coerceIn(0f, 1f)

        return OcrBoundingBox(
            left = min(normLeft, normRight),
            top = min(normTop, normBottom),
            right = max(normLeft, normRight),
            bottom = max(normTop, normBottom)
        ).clamped()
    }

    /**
     * Computes a bounded, visible-first high-resolution tile plan for the current viewport and zoom.
     * Supports effective full-page resolutions all the way up to 8x zoom (e.g., >8000px wide)
     * without allocating a full-page high-res bitmap, capping individual tile dimensions safely.
     *
     * Phase 3.2.2.1: Also activates crisp visible-first tiling at `zoomScale <= TILE_TRIGGER_ZOOM`
     * (including 100% / Fit Page / Fit Width / 105%) whenever [currentPreviewWidthPx] and
     * [currentPreviewHeightPx] cannot meet [MIN_CRISP_PREVIEW_DENSITY_RATIO] for the actual
     * displayed page size (e.g. tall pages clamped at 2400px, wide pages, high-DPI displays, or
     * downsampled fallback previews under memory pressure).
     */
    fun computeTilePlan(
        viewportWidthPx: Float,
        viewportHeightPx: Float,
        pageWidthPts: Int,
        pageHeightPts: Int,
        zoomScale: Float,
        panOffset: PdfPanOffset,
        tileSizePx: Int = DEFAULT_TILE_SIZE_PX,
        includePrefetchRing: Boolean = true,
        visibleNormalizedRectOverride: OcrBoundingBox? = null,
        layoutMode: com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode =
            com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode.SINGLE_PAGE,
        layoutDensity: Float = 1f,
        currentPreviewWidthPx: Int? = null,
        currentPreviewHeightPx: Int? = null,
        isPreviewDownsampled: Boolean = false
    ): PdfTilePlan? {
        val safeViewportW = if (viewportWidthPx > 64f) viewportWidthPx else DEFAULT_VIEWPORT_WIDTH_PX
        val safeViewportH = if (viewportHeightPx > 64f) viewportHeightPx else DEFAULT_VIEWPORT_HEIGHT_PX
        val clampedZoom = clampZoom(zoomScale)

        val (baseW, baseH) = computeDisplayedPageSizePx(
            layoutMode = layoutMode,
            viewportWidthPx = safeViewportW,
            viewportHeightPx = safeViewportH,
            pageWidthPts = pageWidthPts,
            pageHeightPts = pageHeightPts,
            zoomScale = DEFAULT_ZOOM,
            layoutDensity = layoutDensity
        )

        val zoomBucket = tileQualityBucketForZoom(clampedZoom)
        val requiredW = baseW * clampedZoom
        val requiredH = baseH * clampedZoom
        val needsCrispLowZoomTiles = if (zoomBucket == 0) {
            if (isPreviewDownsampled) {
                true
            } else if (currentPreviewWidthPx != null && currentPreviewHeightPx != null) {
                val ratio = computePreviewPixelDensityRatio(
                    previewWidthPx = currentPreviewWidthPx,
                    previewHeightPx = currentPreviewHeightPx,
                    requiredWidthPx = requiredW,
                    requiredHeightPx = requiredH
                )
                ratio < MIN_CRISP_PREVIEW_DENSITY_RATIO
            } else {
                false
            }
        } else {
            false
        }

        if (zoomBucket == 0 && !needsCrispLowZoomTiles) return null

        val bucket = if (zoomBucket > 0) zoomBucket else 1
        val effectiveScale = if (zoomBucket > 0) {
            effectiveScaleForQualityBucket(zoomBucket)
        } else {
            // Crisp 100%-120% tile density without bloated 2x allocation across long documents
            max(clampedZoom * 1.25f, 1.15f)
        }
        val safeTileSize = tileSizePx.coerceIn(256, MAX_TILE_DIMENSION_PX)
        // Preserve exact visual aspect ratio: scale BOTH axes uniformly without independent clamping
        val rawFullW = baseW * effectiveScale
        val rawFullH = baseH * effectiveScale
        val minAxis = min(rawFullW, rawFullH)
        val lift = if (minAxis < 64f && minAxis > 0f) 64f / minAxis else 1f
        val fullPageW = (rawFullW * lift).roundToInt().coerceAtLeast(64)
        val fullPageH = (rawFullH * lift).roundToInt().coerceAtLeast(64)

        val gridCols = ceil(fullPageW.toDouble() / safeTileSize.toDouble()).toInt().coerceAtLeast(1)
        val gridRows = ceil(fullPageH.toDouble() / safeTileSize.toDouble()).toInt().coerceAtLeast(1)

        val visibleNorm = visibleNormalizedRectOverride?.clamped()?.takeIf { it.isValid }
            ?: computeVisibleNormalizedRect(
                viewportWidthPx = safeViewportW,
                viewportHeightPx = safeViewportH,
                pageWidthPts = pageWidthPts,
                pageHeightPts = pageHeightPts,
                zoomScale = zoomScale,
                panOffset = panOffset
            )
        if (!visibleNorm.isValid) return null

        val visStartCol = floor((visibleNorm.left * fullPageW) / safeTileSize).toInt().coerceIn(0, gridCols - 1)
        val visEndCol = floor(((visibleNorm.right * fullPageW) - 0.5f).coerceAtLeast(0f) / safeTileSize).toInt().coerceIn(visStartCol, gridCols - 1)
        val visStartRow = floor((visibleNorm.top * fullPageH) / safeTileSize).toInt().coerceIn(0, gridRows - 1)
        val visEndRow = floor(((visibleNorm.bottom * fullPageH) - 0.5f).coerceAtLeast(0f) / safeTileSize).toInt().coerceIn(visStartRow, gridRows - 1)

        val ring = if (includePrefetchRing) 1 else 0
        val startCol = (visStartCol - ring).coerceAtLeast(0)
        val endCol = (visEndCol + ring).coerceAtMost(gridCols - 1)
        val startRow = (visStartRow - ring).coerceAtLeast(0)
        val endRow = (visEndRow + ring).coerceAtMost(gridRows - 1)

        val centerNormX = visibleNorm.centerX
        val centerNormY = visibleNorm.centerY

        val specs = mutableListOf<PdfTileSpec>()
        for (row in startRow..endRow) {
            val pxTop = row * safeTileSize
            val pxBottom = min((row + 1) * safeTileSize, fullPageH)
            val tileH = (pxBottom - pxTop).coerceAtLeast(1)
            val normTop = pxTop.toFloat() / fullPageH.toFloat()
            val normBottom = pxBottom.toFloat() / fullPageH.toFloat()

            for (col in startCol..endCol) {
                val pxLeft = col * safeTileSize
                val pxRight = min((col + 1) * safeTileSize, fullPageW)
                val tileW = (pxRight - pxLeft).coerceAtLeast(1)
                val normLeft = pxLeft.toFloat() / fullPageW.toFloat()
                val normRight = pxRight.toFloat() / fullPageW.toFloat()

                val isVis = col in visStartCol..visEndCol && row in visStartRow..visEndRow
                val tileBox = OcrBoundingBox(normLeft, normTop, normRight, normBottom).clamped()
                val dist = hypot(tileBox.centerX - centerNormX, tileBox.centerY - centerNormY)

                specs.add(
                    PdfTileSpec(
                        col = col,
                        row = row,
                        gridCols = gridCols,
                        gridRows = gridRows,
                        qualityBucket = bucket,
                        normalizedRect = tileBox,
                        fullPageWidthPx = fullPageW,
                        fullPageHeightPx = fullPageH,
                        tileWidthPx = tileW,
                        tileHeightPx = tileH,
                        isVisible = isVis,
                        priorityDistance = dist
                    )
                )
            }
        }

        // Phase 2.7: Separate required visible tiles from optional prefetch tiles.
        // Required visible tiles are NEVER truncated even when > MAX_TILES_PER_PLAN; optional
        // prefetch ring tiles use a separate bounded cap so memory and CPU remain controlled.
        val visibleSpecs = specs
            .filter { it.isVisible }
            .sortedBy { it.priorityDistance }
        val remainingPrefetchAllowance = if (visibleSpecs.size >= MAX_TILES_PER_PLAN) {
            0
        } else {
            min(MAX_PREFETCH_TILES_PER_PLAN, MAX_TILES_PER_PLAN - visibleSpecs.size)
        }
        val prefetchSpecs = if (includePrefetchRing && remainingPrefetchAllowance > 0) {
            specs
                .filterNot { it.isVisible }
                .sortedBy { it.priorityDistance }
                .take(remainingPrefetchAllowance)
        } else {
            emptyList()
        }
        val ordered = visibleSpecs + prefetchSpecs

        return PdfTilePlan(
            qualityBucket = bucket,
            effectiveScaleMultiplier = effectiveScale,
            fullPageWidthPx = fullPageW,
            fullPageHeightPx = fullPageH,
            gridCols = gridCols,
            gridRows = gridRows,
            visibleNormalizedRect = visibleNorm,
            tiles = ordered,
            visibleTileCount = visibleSpecs.size,
            prefetchTileCount = prefetchSpecs.size
        )
    }

    /**
     * Effective full-page target pixel width for [zoomScale] (unbounded by the legacy 2400px cap,
     * reflecting the progressive tile resolution pipeline up to 8x zoom).
     */
    fun targetRenderWidthPx(zoomScale: Float, baseWidthPx: Int = 1080): Int {
        val bucket = tileQualityBucketForZoom(zoomScale)
        val multiplier = if (bucket == 0) 1.25f else effectiveScaleForQualityBucket(bucket)
        return (baseWidthPx * multiplier).roundToInt().coerceAtLeast(720)
    }

    fun shouldTriggerHighResRender(currentRenderedWidthPx: Int, requestedZoomScale: Float): Boolean {
        val targetWidth = targetRenderWidthPx(requestedZoomScale)
        return abs(targetWidth - currentRenderedWidthPx) >= 160
    }

    /**
     * Computes an exact target zoom scale and clamped pan offset that brings [targetBox]
     * (normalized [0..1] visual page coordinates) cleanly into the visible viewport center.
     */
    fun computeFocusTargetForBox(
        targetBox: OcrBoundingBox,
        currentZoom: Float,
        viewportWidthPx: Float,
        viewportHeightPx: Float,
        pageWidthPts: Int,
        pageHeightPts: Int,
        minimumFocusZoom: Float = 1.85f
    ): Pair<Float, PdfPanOffset> {
        val safeViewportW = if (viewportWidthPx > 64f) viewportWidthPx else DEFAULT_VIEWPORT_WIDTH_PX
        val safeViewportH = if (viewportHeightPx > 64f) viewportHeightPx else DEFAULT_VIEWPORT_HEIGHT_PX
        val targetZoom = clampZoom(max(currentZoom, minimumFocusZoom))
        val (baseW, baseH) = calculateBaseFittedPageSize(
            viewportWidthPx = safeViewportW,
            viewportHeightPx = safeViewportH,
            pageWidthPts = pageWidthPts,
            pageHeightPts = pageHeightPts
        )

        val scaledOffsetFromCenterX = (targetBox.centerX - 0.5f) * baseW * targetZoom
        val scaledOffsetFromCenterY = (targetBox.centerY - 0.5f) * baseH * targetZoom

        val desiredPan = PdfPanOffset(
            x = -scaledOffsetFromCenterX,
            y = -scaledOffsetFromCenterY
        )
        val clampedPan = clampPan(
            pan = desiredPan,
            zoomScale = targetZoom,
            viewportWidthPx = safeViewportW,
            viewportHeightPx = safeViewportH,
            pageWidthPts = pageWidthPts,
            pageHeightPts = pageHeightPts
        )
        return targetZoom to clampedPan
    }

    /**
     * Converts a touch point in viewport pixel coordinates back into normalized [0..1]
     * upright page coordinates, accounting for current zoom, pan offset, and aspect-fit centering.
     */
    fun viewportPointToNormalizedPage(
        viewportX: Float,
        viewportY: Float,
        viewportWidthPx: Float,
        viewportHeightPx: Float,
        pageWidthPts: Int,
        pageHeightPts: Int,
        zoomScale: Float,
        panOffset: PdfPanOffset,
        outsideTolerance: Float = 0.04f
    ): Pair<Float, Float>? {
        val safeViewportW = if (viewportWidthPx > 64f) viewportWidthPx else DEFAULT_VIEWPORT_WIDTH_PX
        val safeViewportH = if (viewportHeightPx > 64f) viewportHeightPx else DEFAULT_VIEWPORT_HEIGHT_PX
        val clampedZoom = clampZoom(zoomScale)
        val (baseW, baseH) = calculateBaseFittedPageSize(
            viewportWidthPx = safeViewportW,
            viewportHeightPx = safeViewportH,
            pageWidthPts = pageWidthPts,
            pageHeightPts = pageHeightPts
        )
        if (baseW <= 0f || baseH <= 0f) return null

        val viewportCenterX = safeViewportW / 2f
        val viewportCenterY = safeViewportH / 2f

        val unscaledRelX = (viewportX - viewportCenterX - panOffset.x) / clampedZoom
        val unscaledRelY = (viewportY - viewportCenterY - panOffset.y) / clampedZoom

        val normX = (unscaledRelX / baseW) + 0.5f
        val normY = (unscaledRelY / baseH) + 0.5f

        if (normX < -outsideTolerance || normX > 1f + outsideTolerance ||
            normY < -outsideTolerance || normY > 1f + outsideTolerance
        ) {
            return null
        }
        return normX.coerceIn(0f, 1f) to normY.coerceIn(0f, 1f)
    }

    /**
     * Maps a normalized `[0..1]` box directly into unscaled page-local pixel coordinates
     * `(0..pageWidthPx, 0..pageHeightPx)` inside the single shared page coordinate container.
     */
    fun normalizedBoxToPageLocalRect(
        box: OcrBoundingBox,
        pageWidthPx: Float,
        pageHeightPx: Float
    ): PdfViewportRect {
        val safeW = pageWidthPx.coerceAtLeast(1f)
        val safeH = pageHeightPx.coerceAtLeast(1f)
        val clamped = box.clamped()
        return PdfViewportRect(
            leftPx = clamped.left * safeW,
            topPx = clamped.top * safeH,
            rightPx = clamped.right * safeW,
            bottomPx = clamped.bottom * safeH
        )
    }

    /**
     * Forward maps an unscaled page-local point `(localX, localY)` inside the shared page container
     * into viewport pixel coordinates `(viewportX, viewportY)` for consistent gesture focal math.
     */
    fun pageLocalPointToViewport(
        localX: Float,
        localY: Float,
        pageWidthPx: Float,
        pageHeightPx: Float,
        viewportWidthPx: Float,
        viewportHeightPx: Float,
        zoomScale: Float,
        panOffset: PdfPanOffset
    ): Pair<Float, Float> {
        val clampedZoom = clampZoom(zoomScale)
        val vx = (viewportWidthPx * 0.5f) + panOffset.x + (localX - pageWidthPx * 0.5f) * clampedZoom
        val vy = (viewportHeightPx * 0.5f) + panOffset.y + (localY - pageHeightPx * 0.5f) * clampedZoom
        return vx to vy
    }

    /**
     * Exact forward projection from normalized [0..1] upright page coordinates into viewport pixel
     * coordinates, matching `graphicsLayer(scaleX = zoom, scaleY = zoom, translationX = pan.x, translationY = pan.y)`.
     */
    fun normalizedBoxToViewportRect(
        box: OcrBoundingBox,
        viewportWidthPx: Float,
        viewportHeightPx: Float,
        pageWidthPts: Int,
        pageHeightPts: Int,
        zoomScale: Float,
        panOffset: PdfPanOffset
    ): PdfViewportRect {
        val safeViewportW = if (viewportWidthPx > 1f) viewportWidthPx else DEFAULT_VIEWPORT_WIDTH_PX
        val safeViewportH = if (viewportHeightPx > 1f) viewportHeightPx else DEFAULT_VIEWPORT_HEIGHT_PX
        val clampedZoom = clampZoom(zoomScale)
        val (baseW, baseH) = calculateBaseFittedPageSize(
            viewportWidthPx = safeViewportW,
            viewportHeightPx = safeViewportH,
            pageWidthPts = pageWidthPts,
            pageHeightPts = pageHeightPts
        )

        val viewportCenterX = safeViewportW / 2f
        val viewportCenterY = safeViewportH / 2f
        val scaledW = baseW * clampedZoom
        val scaledH = baseH * clampedZoom
        val pageLeftPx = viewportCenterX - (scaledW / 2f) + panOffset.x
        val pageTopPx = viewportCenterY - (scaledH / 2f) + panOffset.y

        val clamped = box.clamped()
        return PdfViewportRect(
            leftPx = pageLeftPx + clamped.left * scaledW,
            topPx = pageTopPx + clamped.top * scaledH,
            rightPx = pageLeftPx + clamped.right * scaledW,
            bottomPx = pageTopPx + clamped.bottom * scaledH
        )
    }

    fun calculateBaseFittedPageSize(
        viewportWidthPx: Float,
        viewportHeightPx: Float,
        pageWidthPts: Int,
        pageHeightPts: Int
    ): Pair<Float, Float> {
        val pageAspect = if (pageWidthPts > 0 && pageHeightPts > 0) {
            pageWidthPts.toFloat() / pageHeightPts.toFloat()
        } else {
            DEFAULT_PAGE_ASPECT
        }
        val viewportAspect = viewportWidthPx / viewportHeightPx
        return if (pageAspect >= viewportAspect) {
            val width = viewportWidthPx
            val height = (viewportWidthPx / pageAspect).coerceAtLeast(1f)
            width to height
        } else {
            val height = viewportHeightPx
            val width = (viewportHeightPx * pageAspect).coerceAtLeast(1f)
            width to height
        }
    }
}
