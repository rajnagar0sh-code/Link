package com.example.foliodesk.core.shared.domain.viewer

import kotlin.math.roundToInt

/**
 * Scroll destination produced by mapping a normalized scrubber position (`0f..1f`)
 * back onto a continuous PDF layout's `LazyListState` and logical page index.
 */
data class PdfPageScrubberTarget(
    val itemIndex: Int,
    val itemScrollOffsetPx: Int,
    val targetPageIndex: Int,
    val fraction: Float
)

/**
 * Pure-Kotlin bidirectional geometry math for FolioDesk's Google Drive-style interactive PDF
 * page scrubber across variable-height pages, mixed portrait/landscape orientations, zoom levels,
 * Continuous Vertical, Two-Page Spread, and Continuous Horizontal layouts.
 */
object PdfPageScrubberMath {

    /**
     * Computes each item's start coordinate (in px) relative to the start of item 0.
     * Index `i` starts at `sum(itemExtentsPx[0 until i]) + i * itemSpacingPx`.
     */
    fun computeCumulativeStarts(
        itemExtentsPx: List<Float>,
        itemSpacingPx: Float
    ): FloatArray {
        val count = itemExtentsPx.size
        val starts = FloatArray(count)
        if (count == 0) return starts
        val safeSpacing = itemSpacingPx.coerceAtLeast(0f)
        var cursor = 0f
        for (i in 0 until count) {
            starts[i] = cursor
            cursor += itemExtentsPx[i].coerceAtLeast(1f)
            if (i + 1 < count) {
                cursor += safeSpacing
            }
        }
        return starts
    }

    /**
     * Computes total scrollable content extent along the primary axis, including item spacings
     * and both leading/trailing `contentPadding` values.
     */
    fun computeTotalContentExtentPx(
        itemExtentsPx: List<Float>,
        itemSpacingPx: Float,
        beforeContentPaddingPx: Float = 0f,
        afterContentPaddingPx: Float = 0f
    ): Float {
        if (itemExtentsPx.isEmpty()) return 0f
        val safeSpacing = itemSpacingPx.coerceAtLeast(0f)
        var itemsSum = 0f
        for (i in itemExtentsPx.indices) {
            itemsSum += itemExtentsPx[i].coerceAtLeast(1f)
        }
        val gapsSum = safeSpacing * (itemExtentsPx.size - 1).coerceAtLeast(0)
        return beforeContentPaddingPx.coerceAtLeast(0f) +
            itemsSum +
            gapsSum +
            afterContentPaddingPx.coerceAtLeast(0f)
    }

    /**
     * Computes the normalized thumb fraction `[0f..1f]` from the live `LazyListState` primary-axis
     * position (`firstVisibleItemIndex`, `firstVisibleItemScrollOffsetPx`).
     */
    fun computeThumbFraction(
        firstVisibleItemIndex: Int,
        firstVisibleItemScrollOffsetPx: Int,
        itemExtentsPx: List<Float>,
        itemSpacingPx: Float,
        beforeContentPaddingPx: Float,
        afterContentPaddingPx: Float,
        viewportMainAxisPx: Float
    ): Float {
        if (itemExtentsPx.isEmpty()) return 0f
        val totalExtent = computeTotalContentExtentPx(
            itemExtentsPx = itemExtentsPx,
            itemSpacingPx = itemSpacingPx,
            beforeContentPaddingPx = beforeContentPaddingPx,
            afterContentPaddingPx = afterContentPaddingPx
        )
        val maxScrollPx = (totalExtent - viewportMainAxisPx.coerceAtLeast(1f)).coerceAtLeast(0f)
        if (maxScrollPx <= 1f) return 0f

        val starts = computeCumulativeStarts(itemExtentsPx, itemSpacingPx)
        val clampedIdx = firstVisibleItemIndex.coerceIn(0, itemExtentsPx.lastIndex)
        val scrollPx = (starts[clampedIdx] + firstVisibleItemScrollOffsetPx.coerceAtLeast(0))
            .coerceIn(0f, maxScrollPx)
        return (scrollPx / maxScrollPx).coerceIn(0f, 1f)
    }

    /**
     * Maps a normalized scrubber drag fraction (`0f..1f`) to:
     * 1. Exact `(itemIndex, itemScrollOffsetPx)` for frame-immediate `LazyListState` scrolling.
     * 2. Monotonic, variable-height-aware `targetPageIndex` in `0 until pageCount` guaranteeing
     *    that `0f -> page 0` and `1f -> pageCount - 1`.
     */
    fun mapFractionToScrollTarget(
        fraction: Float,
        itemExtentsPx: List<Float>,
        itemSpacingPx: Float,
        beforeContentPaddingPx: Float,
        afterContentPaddingPx: Float,
        viewportMainAxisPx: Float,
        pageCount: Int,
        itemPageIndices: List<List<Int>>? = null
    ): PdfPageScrubberTarget {
        val safePageCount = pageCount.coerceAtLeast(1)
        val clampedFraction = fraction.coerceIn(0f, 1f)
        if (itemExtentsPx.isEmpty()) {
            return PdfPageScrubberTarget(
                itemIndex = 0,
                itemScrollOffsetPx = 0,
                targetPageIndex = 0,
                fraction = clampedFraction
            )
        }

        val starts = computeCumulativeStarts(itemExtentsPx, itemSpacingPx)
        val safeSpacing = itemSpacingPx.coerceAtLeast(0f)
        val itemsSpanPx = starts.last() + itemExtentsPx.last().coerceAtLeast(1f)
        val beforePad = beforeContentPaddingPx.coerceAtLeast(0f)
        val afterPad = afterContentPaddingPx.coerceAtLeast(0f)
        val viewportPx = viewportMainAxisPx.coerceAtLeast(1f)
        val totalExtent = beforePad + itemsSpanPx + afterPad
        val maxScrollPx = (totalExtent - viewportPx).coerceAtLeast(0f)

        val targetScrollPx = clampedFraction * maxScrollPx
        val scrollItemIdx = findItemIndexForOffset(starts, targetScrollPx)
        val scrollItemOffset = (targetScrollPx - starts[scrollItemIdx])
            .roundToInt()
            .coerceAtLeast(0)

        // Focal probe sweeps smoothly from top of viewport at fraction=0 to bottom at fraction=1,
        // ensuring every page (including short final pages) is reachable and monotonic.
        val innerViewportSpan = (viewportPx - beforePad - afterPad).coerceAtLeast(0f)
        val focalContentPx = (targetScrollPx + clampedFraction * innerViewportSpan)
            .coerceIn(0f, itemsSpanPx)
        val focalItemIdx = findItemIndexForOffset(starts, focalContentPx)

        val targetPage = when {
            clampedFraction <= 0.0005f -> 0
            clampedFraction >= 0.9995f -> safePageCount - 1
            itemPageIndices != null && focalItemIdx in itemPageIndices.indices -> {
                val pagesInItem = itemPageIndices[focalItemIdx]
                if (pagesInItem.isEmpty()) {
                    focalItemIdx.coerceIn(0, safePageCount - 1)
                } else if (pagesInItem.size == 1) {
                    pagesInItem.first().coerceIn(0, safePageCount - 1)
                } else {
                    val itemStart = starts[focalItemIdx]
                    val itemExtent = (itemExtentsPx[focalItemIdx].coerceAtLeast(1f) + safeSpacing)
                    val localProgress = ((focalContentPx - itemStart) / itemExtent).coerceIn(0f, 0.999f)
                    val subIdx = (localProgress * pagesInItem.size).toInt().coerceIn(0, pagesInItem.lastIndex)
                    pagesInItem[subIdx].coerceIn(0, safePageCount - 1)
                }
            }
            else -> focalItemIdx.coerceIn(0, safePageCount - 1)
        }

        return PdfPageScrubberTarget(
            itemIndex = scrollItemIdx,
            itemScrollOffsetPx = scrollItemOffset,
            targetPageIndex = targetPage,
            fraction = clampedFraction
        )
    }

    /**
     * Converts a drag pointer coordinate along the scrubber track into a normalized fraction `[0f..1f]`.
     */
    fun trackCoordinateToFraction(
        coordinatePx: Float,
        trackStartPx: Float,
        trackUsableLengthPx: Float
    ): Float {
        if (trackUsableLengthPx <= 1f) return 0f
        return ((coordinatePx - trackStartPx) / trackUsableLengthPx).coerceIn(0f, 1f)
    }

    private fun findItemIndexForOffset(starts: FloatArray, offsetPx: Float): Int {
        if (starts.isEmpty()) return 0
        var low = 0
        var high = starts.lastIndex
        var result = 0
        while (low <= high) {
            val mid = (low + high) ushr 1
            if (starts[mid] <= offsetPx + 0.5f) {
                result = mid
                low = mid + 1
            } else {
                high = mid - 1
            }
        }
        return result
    }
}
