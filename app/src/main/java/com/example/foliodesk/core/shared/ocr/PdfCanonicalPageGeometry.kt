package com.example.foliodesk.core.shared.ocr

import kotlin.math.ceil
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Rendering / pixel extraction backend used for a PDF page.
 */
enum class PdfRenderBackend {
    ANDROID_PDF_RENDERER,
    PDFBOX,
    DIRECT_IMAGE_XOBJECT
}

/**
 * Resolution and tiling strategy chosen for OCR processing of a page.
 */
enum class OcrSourceResolutionStrategy {
    DIRECT_FULL_PAGE_IMAGE,
    SOURCE_AWARE_RENDER,
    STRIP_TILED_DIRECT_IMAGE,
    STRIP_TILED_RENDER
}

/**
 * Explicit machine-readable OCR diagnostic / failure category distinguishing infrastructure,
 * model integrity, OSD uncertainty, and genuine zero-word recognition.
 */
enum class OcrFailureCategory {
    NONE,
    OSD_MISSING,
    MODEL_MISSING,
    MODEL_CORRUPTED,
    JNI_UNAVAILABLE,
    INIT_FAILED,
    OSD_UNCERTAIN,
    ZERO_WORDS_RECOGNIZED,
    RENDER_FAILED,
    ROTATED_RASTER_COORDINATE_UNVERIFIED,
    TEXT_LAYER_EMBEDDING_FAILED,
    TEXT_LAYER_VERIFICATION_FAILED
}

/**
 * Single authoritative geometric model for a PDF page shared across viewer geometry,
 * OCR rendering/tiling, region analysis, invisible text embedding, and text extraction.
 *
 * Conventions (ISO 32000-1):
 * - PDF user space has origin at bottom-left, +X right, +Y up.
 * - `cropBox` defines the visible window in PDF user space (`[cropBoxLeftPts, cropBoxBottomPts]`
 *   with width `cropBoxWidthPts` and height `cropBoxHeightPts`).
 * - `effectiveRotationDegrees` (`0`, `90`, `180`, `270`) is the inherited page `/Rotate` value
 *   applied CLOCKWISE when displaying the page.
 * - Visual normalized coordinates `[0..1] x [0..1]` have `(0, 0)` at visual top-left of the
 *   displayed (rotated + cropped) page and `(1, 1)` at visual bottom-right.
 */
data class PdfCanonicalPageGeometry(
    val pageIndex: Int,
    val mediaBoxLeftPts: Float,
    val mediaBoxBottomPts: Float,
    val mediaBoxWidthPts: Float,
    val mediaBoxHeightPts: Float,
    val cropBoxLeftPts: Float,
    val cropBoxBottomPts: Float,
    val cropBoxWidthPts: Float,
    val cropBoxHeightPts: Float,
    val effectiveRotationDegrees: Int,
    val renderBackend: PdfRenderBackend = PdfRenderBackend.PDFBOX,
    val backendAppliesPageRotation: Boolean = true,
    val actualBitmapWidthPx: Int = 0,
    val actualBitmapHeightPx: Int = 0
) {
    val normalizedRotation: Int
        get() = OcrAutoDetectionPipeline.normalizeRightAngle(effectiveRotationDegrees)

    val safeCropWidthPts: Float
        get() = cropBoxWidthPts.coerceAtLeast(1f)

    val safeCropHeightPts: Float
        get() = cropBoxHeightPts.coerceAtLeast(1f)

    val visualWidthPts: Float
        get() = if (normalizedRotation == 90 || normalizedRotation == 270) safeCropHeightPts else safeCropWidthPts

    val visualHeightPts: Float
        get() = if (normalizedRotation == 90 || normalizedRotation == 270) safeCropWidthPts else safeCropHeightPts

    val visualAspectRatio: Float
        get() = visualWidthPts / visualHeightPts.coerceAtLeast(1f)

    val hasNonZeroCropOrigin: Boolean
        get() = cropBoxLeftPts != 0f || cropBoxBottomPts != 0f

    val bitmapMatchesVisualOrientation: Boolean
        get() {
            if (actualBitmapWidthPx <= 0 || actualBitmapHeightPx <= 0) return true
            val pageIsLandscape = visualWidthPts > visualHeightPts * 1.05f
            val pageIsPortrait = visualHeightPts > visualWidthPts * 1.05f
            val bmpIsLandscape = actualBitmapWidthPx > actualBitmapHeightPx
            val bmpIsPortrait = actualBitmapHeightPx > actualBitmapWidthPx
            return when {
                pageIsLandscape -> bmpIsLandscape
                pageIsPortrait -> bmpIsPortrait
                else -> true
            }
        }

    /**
     * Maps an absolute PDF user-space point `(pdfX, pdfY)` into upright visual normalized
     * `[0..1]` coordinates, accounting for `cropBox` origin and clockwise `/Rotate`.
     */
    fun pdfPointToNormalizedVisual(pdfX: Float, pdfY: Float): Pair<Float, Float> {
        return cropLocalPdfPointToNormalizedVisual(
            localX = pdfX - cropBoxLeftPts,
            localY = pdfY - cropBoxBottomPts
        )
    }

    /**
     * Maps a CropBox-local PDF point `(localX, localY)` (where `(0, 0)` is `(cropBoxLeftPts, cropBoxBottomPts)`)
     * into upright visual normalized `[0..1]` coordinates.
     */
    fun cropLocalPdfPointToNormalizedVisual(localX: Float, localY: Float): Pair<Float, Float> {
        val u = localX / safeCropWidthPts
        val v = localY / safeCropHeightPts
        return when (normalizedRotation) {
            90 -> v to u
            180 -> (1f - u) to v
            270 -> (1f - v) to (1f - u)
            else -> u to (1f - v)
        }
    }

    /**
     * Exact inverse of [pdfPointToNormalizedVisual]: maps an upright visual normalized point
     * `(normX, normY)` back into absolute PDF user-space coordinates `(pdfX, pdfY)`.
     */
    fun normalizedVisualToPdfPoint(normX: Float, normY: Float): Pair<Float, Float> {
        val (u, v) = when (normalizedRotation) {
            90 -> normY to normX
            180 -> (1f - normX) to normY
            270 -> (1f - normY) to (1f - normX)
            else -> normX to (1f - normY)
        }
        return (cropBoxLeftPts + u * safeCropWidthPts) to (cropBoxBottomPts + v * safeCropHeightPts)
    }

    /**
     * Combines the PDF page's `/Rotate` metadata with any additional clockwise OSD orientation
     * correction applied to a sideways raster inside the visually-rendered page so text-layer
     * embedding writes along the true physical baseline without double rotation.
     */
    fun effectiveEmbeddingRotationDegrees(appliedOsdClockwiseRotationDegrees: Int): Int {
        val osdRot = OcrAutoDetectionPipeline.normalizeRightAngle(appliedOsdClockwiseRotationDegrees)
        return OcrAutoDetectionPipeline.normalizeRightAngle(normalizedRotation + osdRot)
    }

    /**
     * Deterministic crop signature consistent across Android `PdfRenderer` and PDFBox backends.
     */
    fun computeCropSignature(): Int =
        computeCropSignature(cropBoxLeftPts, cropBoxBottomPts, cropBoxWidthPts, cropBoxHeightPts)

    companion object {
        fun computeCropSignature(
            cropBoxLeftPts: Float,
            cropBoxBottomPts: Float,
            cropBoxWidthPts: Float,
            cropBoxHeightPts: Float
        ): Int {
            var hash = cropBoxLeftPts.roundToInt()
            hash = 31 * hash + cropBoxBottomPts.roundToInt()
            hash = 31 * hash + cropBoxWidthPts.roundToInt()
            hash = 31 * hash + cropBoxHeightPts.roundToInt()
            return hash
        }
    }
}

/**
 * A single bounded overlapping strip/tile inside a full-page OCR coordinate frame.
 */
data class OcrStripTileSpec(
    val stripIndex: Int,
    val pixelLeft: Int,
    val pixelTop: Int,
    val pixelWidth: Int,
    val pixelHeight: Int,
    val normalizedBox: OcrBoundingBox
)

/**
 * Complete source-aware resolution and bounded strip/tile execution plan for one PDF page.
 */
data class OcrPageResolutionPlan(
    val strategy: OcrSourceResolutionStrategy,
    val fullTargetWidthPx: Int,
    val fullTargetHeightPx: Int,
    val effectiveDpi: Float,
    val strips: List<OcrStripTileSpec>,
    val preservesNativeSourceDetail: Boolean
) {
    val isStripTiled: Boolean get() = strips.size > 1
}

/**
 * Pure Kotlin source-aware OCR resolution & bounded overlapping strip planner.
 *
 * Prevents indiscriminate full-page downscaling (such as capping a 1260x2800 tall page at 2000px
 * height -> ~67 DPI) while keeping every individual raster passed to Tesseract within safe memory
 * bounds (`<= MAX_STRIP_DIM_PX`).
 */
object OcrStripTilingPlanner {
    const val DEFAULT_MAX_STRIP_DIM_PX = 1800
    const val DEFAULT_SINGLE_PASS_MAX_DIM_PX = 2600
    const val DEFAULT_MAX_DIRECT_BITMAP_PIXELS = 12_000_000L
    const val DEFAULT_MAX_RENDER_DPI = 300f
    const val DEFAULT_MIN_RENDER_DPI = 150f
    const val DEFAULT_OVERLAP_PX = 144

    /**
     * Plans the exact full-page target pixel grid and bounded overlapping strips for a page.
     *
     * @param visualWidthPts Upright visual page width in PDF points (1/72 in).
     * @param visualHeightPts Upright visual page height in PDF points (1/72 in).
     * @param requestedTargetDpi Caller-requested target DPI (typically 200–240).
     * @param fullPageSourceImageWidthPx Native visual pixel width if the page is a verified single
     *   full-page Image XObject scan, or `null` otherwise.
     * @param fullPageSourceImageHeightPx Native visual pixel height if the page is a verified single
     *   full-page Image XObject scan, or `null` otherwise.
     * @param canExtractDirectImage Whether the single full-page image can be safely extracted directly
     *   (no clipping, vector overlays, multiple images, or unsupported skew).
     */
    fun planPageResolution(
        visualWidthPts: Float,
        visualHeightPts: Float,
        requestedTargetDpi: Int = 220,
        fullPageSourceImageWidthPx: Int? = null,
        fullPageSourceImageHeightPx: Int? = null,
        canExtractDirectImage: Boolean = false,
        maxStripDimPx: Int = DEFAULT_MAX_STRIP_DIM_PX,
        singlePassMaxDimPx: Int = DEFAULT_SINGLE_PASS_MAX_DIM_PX,
        overlapPx: Int = DEFAULT_OVERLAP_PX
    ): OcrPageResolutionPlan {
        val safeW = visualWidthPts.coerceAtLeast(1f)
        val safeH = visualHeightPts.coerceAtLeast(1f)
        val safeMaxStrip = maxStripDimPx.coerceIn(600, 2400)
        val safeSingleMax = singlePassMaxDimPx.coerceAtLeast(safeMaxStrip)

        if (fullPageSourceImageWidthPx != null &&
            fullPageSourceImageHeightPx != null &&
            fullPageSourceImageWidthPx >= 64 &&
            fullPageSourceImageHeightPx >= 64
        ) {
            val srcW = fullPageSourceImageWidthPx
            val srcH = fullPageSourceImageHeightPx
            val srcPixels = srcW.toLong() * srcH.toLong()
            val sourceDpiX = (srcW.toFloat() * 72f) / safeW
            val sourceDpiY = (srcH.toFloat() * 72f) / safeH
            val sourceDpi = min(sourceDpiX, sourceDpiY).coerceAtLeast(36f)

            // Preserve native source pixels when safe in memory so 1260x2800 or 717x1600 scans
            // are NEVER crushed to ~67 DPI by a 2000px full-page ceiling.
            if (canExtractDirectImage && srcPixels <= DEFAULT_MAX_DIRECT_BITMAP_PIXELS) {
                val needsStrips = max(srcW, srcH) > safeSingleMax
                val strips = if (needsStrips) {
                    buildOverlappingStrips(
                        fullWidthPx = srcW,
                        fullHeightPx = srcH,
                        maxStripDimPx = safeMaxStrip,
                        overlapPx = overlapPx
                    )
                } else {
                    listOf(fullPageSingleStrip(srcW, srcH))
                }
                return OcrPageResolutionPlan(
                    strategy = if (needsStrips) {
                        OcrSourceResolutionStrategy.STRIP_TILED_DIRECT_IMAGE
                    } else {
                        OcrSourceResolutionStrategy.DIRECT_FULL_PAGE_IMAGE
                    },
                    fullTargetWidthPx = srcW,
                    fullTargetHeightPx = srcH,
                    effectiveDpi = sourceDpi,
                    strips = strips,
                    preservesNativeSourceDetail = true
                )
            }

            // Full-page scan exists, but direct extraction is unsafe or source exceeds safe direct
            // bitmap memory: render source-aware strips directly from PDF without downscaling below
            // useful detail (clamped cleanly to <= 300 DPI and <= 4800px per axis).
            val targetDpi = max(sourceDpi, requestedTargetDpi.toFloat().coerceAtMost(220f))
                .coerceIn(DEFAULT_MIN_RENDER_DPI, DEFAULT_MAX_RENDER_DPI)
            return buildRenderedPlan(
                visualWidthPts = safeW,
                visualHeightPts = safeH,
                targetDpi = targetDpi,
                maxStripDimPx = safeMaxStrip,
                singlePassMaxDimPx = safeSingleMax,
                overlapPx = overlapPx,
                preservesNativeDetail = targetDpi >= sourceDpi * 0.92f
            )
        }

        // General PDF page (vector text, mixed content, multi-image, or unisolated raster)
        val desiredDpi = requestedTargetDpi.toFloat().coerceIn(DEFAULT_MIN_RENDER_DPI, DEFAULT_MAX_RENDER_DPI)
        return buildRenderedPlan(
            visualWidthPts = safeW,
            visualHeightPts = safeH,
            targetDpi = desiredDpi,
            maxStripDimPx = safeMaxStrip,
            singlePassMaxDimPx = safeSingleMax,
            overlapPx = overlapPx,
            preservesNativeDetail = true
        )
    }

    private fun buildRenderedPlan(
        visualWidthPts: Float,
        visualHeightPts: Float,
        targetDpi: Float,
        maxStripDimPx: Int,
        singlePassMaxDimPx: Int,
        overlapPx: Int,
        preservesNativeDetail: Boolean
    ): OcrPageResolutionPlan {
        var scale = targetDpi / 72f
        val maxAxisCapPx = 4800f
        val rawLongest = max(visualWidthPts, visualHeightPts) * scale
        if (rawLongest > maxAxisCapPx) {
            scale *= (maxAxisCapPx / rawLongest)
        }
        val fullW = (visualWidthPts * scale).roundToInt().coerceAtLeast(320)
        val fullH = (visualHeightPts * scale).roundToInt().coerceAtLeast(320)
        val effectiveDpi = (scale * 72f)
        val needsStrips = max(fullW, fullH) > singlePassMaxDimPx
        val strips = if (needsStrips) {
            buildOverlappingStrips(
                fullWidthPx = fullW,
                fullHeightPx = fullH,
                maxStripDimPx = maxStripDimPx,
                overlapPx = overlapPx
            )
        } else {
            listOf(fullPageSingleStrip(fullW, fullH))
        }
        return OcrPageResolutionPlan(
            strategy = if (needsStrips) {
                OcrSourceResolutionStrategy.STRIP_TILED_RENDER
            } else {
                OcrSourceResolutionStrategy.SOURCE_AWARE_RENDER
            },
            fullTargetWidthPx = fullW,
            fullTargetHeightPx = fullH,
            effectiveDpi = effectiveDpi,
            strips = strips,
            preservesNativeSourceDetail = preservesNativeDetail
        )
    }

    fun fullPageSingleStrip(fullWidthPx: Int, fullHeightPx: Int): OcrStripTileSpec =
        OcrStripTileSpec(
            stripIndex = 0,
            pixelLeft = 0,
            pixelTop = 0,
            pixelWidth = fullWidthPx,
            pixelHeight = fullHeightPx,
            normalizedBox = OcrBoundingBox(0f, 0f, 1f, 1f)
        )

    /**
     * Partitions `[0..fullWidthPx) x [0..fullHeightPx)` into bounded overlapping strips/tiles
     * where every tile is `<= maxStripDimPx` in both axes and adjacent tiles overlap by `overlapPx`
     * so lines crossing strip boundaries are captured cleanly and deduplicated after remapping.
     */
    fun buildOverlappingStrips(
        fullWidthPx: Int,
        fullHeightPx: Int,
        maxStripDimPx: Int = DEFAULT_MAX_STRIP_DIM_PX,
        overlapPx: Int = DEFAULT_OVERLAP_PX
    ): List<OcrStripTileSpec> {
        val safeW = fullWidthPx.coerceAtLeast(1)
        val safeH = fullHeightPx.coerceAtLeast(1)
        val maxTile = maxStripDimPx.coerceAtLeast(320)
        val overlap = overlapPx.coerceIn(48, maxTile / 4)

        val xRanges = partitionAxisWithOverlap(safeW, maxTile, overlap)
        val yRanges = partitionAxisWithOverlap(safeH, maxTile, overlap)

        val strips = ArrayList<OcrStripTileSpec>(xRanges.size * yRanges.size)
        var idx = 0
        for ((yStart, yEnd) in yRanges) {
            for ((xStart, xEnd) in xRanges) {
                val tileW = (xEnd - xStart).coerceAtLeast(1)
                val tileH = (yEnd - yStart).coerceAtLeast(1)
                val normBox = OcrBoundingBox(
                    left = xStart.toFloat() / safeW.toFloat(),
                    top = yStart.toFloat() / safeH.toFloat(),
                    right = xEnd.toFloat() / safeW.toFloat(),
                    bottom = yEnd.toFloat() / safeH.toFloat()
                ).clamped()
                strips.add(
                    OcrStripTileSpec(
                        stripIndex = idx++,
                        pixelLeft = xStart,
                        pixelTop = yStart,
                        pixelWidth = tileW,
                        pixelHeight = tileH,
                        normalizedBox = normBox
                    )
                )
            }
        }
        return strips
    }

    private fun partitionAxisWithOverlap(
        totalPx: Int,
        maxTilePx: Int,
        overlapPx: Int
    ): List<Pair<Int, Int>> {
        if (totalPx <= maxTilePx) return listOf(0 to totalPx)
        val step = (maxTilePx - overlapPx).coerceAtLeast(maxTilePx / 2)
        val count = ceil((totalPx - overlapPx).toDouble() / step.toDouble()).toInt().coerceAtLeast(2)
        // Distribute strip spans evenly so the final strip isn't a tiny sliver
        val evenSpan = ceil((totalPx + (count - 1) * overlapPx).toDouble() / count.toDouble())
            .toInt()
            .coerceAtMost(maxTilePx)
        val evenStep = (evenSpan - overlapPx).coerceAtLeast(1)

        val ranges = ArrayList<Pair<Int, Int>>(count)
        for (i in 0 until count) {
            val start = if (i == count - 1) {
                (totalPx - evenSpan).coerceAtLeast(0)
            } else {
                (i * evenStep).coerceIn(0, (totalPx - 1).coerceAtLeast(0))
            }
            val end = if (i == count - 1) {
                totalPx
            } else {
                (start + evenSpan).coerceAtMost(totalPx)
            }
            if (end > start) {
                ranges.add(start to end)
            }
        }
        return ranges
    }
}
