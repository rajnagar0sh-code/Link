package com.example.foliodesk.core.shared.domain.viewer

import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import kotlin.math.min

/**
 * Exact displayed pixel rectangle of the PDF page bitmap inside its host container,
 * matching `ContentScale.Fit` centered alignment.
 */
data class PdfDisplayedContentRect(
    val leftPx: Float,
    val topPx: Float,
    val widthPx: Float,
    val heightPx: Float
) {
    val rightPx: Float get() = leftPx + widthPx
    val bottomPx: Float get() = topPx + heightPx
    val isValid: Boolean get() = widthPx > 0.5f && heightPx > 0.5f
}

/**
 * Pixel-space rectangle inside a displayed page content rect or viewport.
 */
data class PdfPixelRect(
    val leftPx: Float,
    val topPx: Float,
    val rightPx: Float,
    val bottomPx: Float
) {
    val widthPx: Float get() = (rightPx - leftPx).coerceAtLeast(0f)
    val heightPx: Float get() = (bottomPx - topPx).coerceAtLeast(0f)
    val centerXPx: Float get() = (leftPx + rightPx) * 0.5f
    val centerYPx: Float get() = (topPx + bottomPx) * 0.5f
}

/**
 * Single canonical pure-Kotlin PDF page coordinate mapper shared across:
 * 1. PDF text extraction (`PositionedPdfTextExtractor`)
 * 2. Searchable OCR text-layer embedding (`SearchablePdfTextLayerWriter`)
 * 3. Rendered bitmap content-rect fitting (`PdfPageSurfaceCard`)
 * 4. High-res tile, search highlight, and text-selection overlays
 * 5. Pointer hit-testing and selection handle dragging
 *
 * Guarantees that PDF user space <-> CropBox <-> page rotation <-> upright normalized [0..1]
 * <-> displayed page content rect <-> viewport pointer coordinates are exact mathematical inverses,
 * eliminating position-dependent top/bottom/left/right drift.
 */
object PdfPageCoordinateMapper {

    fun normalizeRightAngle(rotationDegrees: Int): Int {
        val mod = ((rotationDegrees % 360) + 360) % 360
        return when (mod) {
            90, 180, 270 -> mod
            else -> 0
        }
    }

    /**
     * Projects a CropBox-local point `(cropLocalX, cropLocalY)` (where `(0, 0)` is the bottom-left
     * of the page's visible CropBox and `(cropBoxWidthPts, cropBoxHeightPts)` is its top-right)
     * into upright visual normalized `[0..1]` coordinates accounting for clockwise [rotationDegrees].
     */
    fun pdfCropLocalPointToNormalizedVisual(
        cropLocalX: Float,
        cropLocalY: Float,
        cropBoxWidthPts: Float,
        cropBoxHeightPts: Float,
        rotationDegrees: Int
    ): Pair<Float, Float> {
        val safeW = cropBoxWidthPts.coerceAtLeast(1f)
        val safeH = cropBoxHeightPts.coerceAtLeast(1f)
        val u = cropLocalX / safeW
        val v = cropLocalY / safeH
        return when (normalizeRightAngle(rotationDegrees)) {
            90 -> v to u
            180 -> (1f - u) to v
            270 -> (1f - v) to (1f - u)
            else -> u to (1f - v)
        }
    }

    /**
     * Exact inverse of [pdfCropLocalPointToNormalizedVisual]: converts an upright visual
     * normalized point `(normX, normY)` in `[0..1]` back into PDF user-space coordinates
     * `(pdfX, pdfY)` relative to CropBox origin `(cropBoxLowerLeftX, cropBoxLowerLeftY)`.
     */
    fun normalizedVisualToPdfUserPoint(
        normX: Float,
        normY: Float,
        cropBoxLowerLeftX: Float,
        cropBoxLowerLeftY: Float,
        cropBoxWidthPts: Float,
        cropBoxHeightPts: Float,
        rotationDegrees: Int
    ): Pair<Float, Float> {
        val safeW = cropBoxWidthPts.coerceAtLeast(1f)
        val safeH = cropBoxHeightPts.coerceAtLeast(1f)
        return when (normalizeRightAngle(rotationDegrees)) {
            90 -> (cropBoxLowerLeftX + normY * safeW) to (cropBoxLowerLeftY + normX * safeH)
            180 -> (cropBoxLowerLeftX + (1f - normX) * safeW) to (cropBoxLowerLeftY + normY * safeH)
            270 -> (cropBoxLowerLeftX + (1f - normY) * safeW) to (cropBoxLowerLeftY + (1f - normX) * safeH)
            else -> (cropBoxLowerLeftX + normX * safeW) to (cropBoxLowerLeftY + (1f - normY) * safeH)
        }
    }

    /**
     * Computes the exact centered fit rectangle of content `(contentWidth, contentHeight)` inside
     * a container `(containerWidthPx, containerHeightPx)`, identical to `ContentScale.Fit` with
     * `Alignment.Center`.
     *
     * Because the bitmap, high-res tiles, search highlights, text-selection highlights, handles,
     * and pointer hit-testing ALL bind to this exact rectangle, letterboxing can NEVER introduce
     * linear center-zero / edge-growing positional drift.
     */
    fun computeDisplayedContentRect(
        containerWidthPx: Float,
        containerHeightPx: Float,
        contentWidth: Float,
        contentHeight: Float
    ): PdfDisplayedContentRect {
        val cw = containerWidthPx.coerceAtLeast(0f)
        val ch = containerHeightPx.coerceAtLeast(0f)
        if (cw <= 0.5f || ch <= 0.5f) {
            return PdfDisplayedContentRect(0f, 0f, cw, ch)
        }
        if (contentWidth <= 0.5f || contentHeight <= 0.5f) {
            return PdfDisplayedContentRect(0f, 0f, cw, ch)
        }
        val scale = min(cw / contentWidth, ch / contentHeight)
        val fittedW = (contentWidth * scale).coerceIn(1f, cw)
        val fittedH = (contentHeight * scale).coerceIn(1f, ch)
        val left = (cw - fittedW) * 0.5f
        val top = (ch - fittedH) * 0.5f
        return PdfDisplayedContentRect(
            leftPx = left,
            topPx = top,
            widthPx = fittedW,
            heightPx = fittedH
        )
    }

    /**
     * Maps an upright visual normalized `[0..1]` box into exact pixel coordinates inside
     * [contentRect] (either local to the page card or global in viewport coordinates).
     */
    fun normalizedBoxToPixelRect(
        box: OcrBoundingBox,
        contentRect: PdfDisplayedContentRect
    ): PdfPixelRect {
        val c = box.clamped()
        return PdfPixelRect(
            leftPx = contentRect.leftPx + c.left * contentRect.widthPx,
            topPx = contentRect.topPx + c.top * contentRect.heightPx,
            rightPx = contentRect.leftPx + c.right * contentRect.widthPx,
            bottomPx = contentRect.topPx + c.bottom * contentRect.heightPx
        )
    }

    /**
     * Maps a normalized point `(normX, normY)` in `[0..1]` into exact pixel coordinates inside
     * [contentRect].
     */
    fun normalizedPointToPixel(
        normX: Float,
        normY: Float,
        contentRect: PdfDisplayedContentRect
    ): Pair<Float, Float> {
        val x = contentRect.leftPx + normX.coerceIn(0f, 1f) * contentRect.widthPx
        val y = contentRect.topPx + normY.coerceIn(0f, 1f) * contentRect.heightPx
        return x to y
    }

    /**
     * Exact inverse of [normalizedPointToPixel]: converts a pointer position `(pxX, pxY)` inside
     * [contentRect] back into upright visual normalized `[0..1]` coordinates, or `null` if the
     * point lies outside [contentRect] (when [requireInside] is `true`).
     */
    fun pixelPointToNormalized(
        pxX: Float,
        pxY: Float,
        contentRect: PdfDisplayedContentRect,
        requireInside: Boolean = true
    ): Pair<Float, Float>? {
        if (!contentRect.isValid) return null
        if (requireInside &&
            (pxX < contentRect.leftPx || pxX > contentRect.rightPx ||
                pxY < contentRect.topPx || pxY > contentRect.bottomPx)
        ) {
            return null
        }
        val nx = ((pxX - contentRect.leftPx) / contentRect.widthPx).coerceIn(0f, 1f)
        val ny = ((pxY - contentRect.topPx) / contentRect.heightPx).coerceIn(0f, 1f)
        return nx to ny
    }
}
