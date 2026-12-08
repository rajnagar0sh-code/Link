package com.example.foliodesk.platform.android.ocr

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix as AndroidMatrix
import android.graphics.Paint
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.example.foliodesk.core.shared.ocr.OcrPageResolutionPlan
import com.example.foliodesk.core.shared.ocr.OcrSourceResolutionStrategy
import com.example.foliodesk.core.shared.ocr.OcrStripTileSpec
import com.example.foliodesk.core.shared.ocr.OcrStripTilingPlanner
import com.example.foliodesk.core.shared.ocr.PdfCanonicalPageGeometry
import com.example.foliodesk.core.shared.ocr.PdfRenderBackend
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.example.foliodesk.platform.android.processing.AndroidPdfFileIo
import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.cos.COSBase
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSNumber
import com.tom_roush.pdfbox.pdfparser.PDFStreamParser
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.graphics.form.PDFormXObject
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.rendering.PDFRenderer
import com.tom_roush.pdfbox.rendering.RenderDestination
import com.tom_roush.pdfbox.util.Matrix as PdfMatrix
import java.io.File
import java.util.ArrayDeque
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Result of inspecting a PDF page's content stream for a single full-page embedded raster scan.
 */
data class FullPageRasterInspection(
    val isSingleFullPageScan: Boolean,
    val canExtractDirectly: Boolean,
    val sourceRawWidthPx: Int = 0,
    val sourceRawHeightPx: Int = 0,
    val sourceVisualWidthPx: Int = 0,
    val sourceVisualHeightPx: Int = 0,
    val imageRotationToVisualUprightDegrees: Int = 0,
    val xObjectName: COSName? = null,
    val rejectionReason: String? = null
)

/**
 * Source-aware PDF page geometry, single full-page raster inspection, direct full-page scan
 * extraction (with exact CTM + `/Rotate` visual orientation), and bounded strip rendering for OCR.
 *
 * Guarantees:
 * - Preserves full useful source pixel detail on tall full-page scans (e.g. 1260x2800 or 717x1600)
 *   instead of crushing them below source density via a 2000px full-page ceiling.
 * - Keeps every strip bitmap bounded within safe memory limits and recycles intermediates reliably.
 * - Ensures zero double-rotation across Android `PdfRenderer`, PDFBox `PDFRenderer`, and direct
 *   `PDImageXObject` extraction by anchoring all pixel outputs to [PdfCanonicalPageGeometry]'s
 *   upright visual coordinate space.
 */
class PdfOcrPageSourceExtractor(
    private val logger: DiagnosticLogger
) {

    fun extractCanonicalGeometry(
        page: PDPage,
        pageIndex: Int,
        backend: PdfRenderBackend = PdfRenderBackend.PDFBOX,
        backendAppliesPageRotation: Boolean = true
    ): PdfCanonicalPageGeometry {
        val mediaBox = page.mediaBox
        val cropBox = page.cropBox ?: mediaBox
        val rotation = AndroidPdfFileIo.normalizeRotation(page.rotation)
        return PdfCanonicalPageGeometry(
            pageIndex = pageIndex,
            mediaBoxLeftPts = mediaBox.lowerLeftX,
            mediaBoxBottomPts = mediaBox.lowerLeftY,
            mediaBoxWidthPts = mediaBox.width.coerceAtLeast(1f),
            mediaBoxHeightPts = mediaBox.height.coerceAtLeast(1f),
            cropBoxLeftPts = cropBox.lowerLeftX,
            cropBoxBottomPts = cropBox.lowerLeftY,
            cropBoxWidthPts = cropBox.width.coerceAtLeast(1f),
            cropBoxHeightPts = cropBox.height.coerceAtLeast(1f),
            effectiveRotationDegrees = rotation,
            renderBackend = backend,
            backendAppliesPageRotation = backendAppliesPageRotation
        )
    }

    /**
     * Inspects whether [page] consists solely of a single axis-aligned full-page raster Image XObject
     * covering >= 92% of the visible CropBox with no clipping, vector overlays, or extra images.
     */
    fun inspectFullPageRasterScan(
        page: PDPage,
        canonical: PdfCanonicalPageGeometry,
        hasMeaningfulEmbeddedText: Boolean
    ): FullPageRasterInspection {
        if (hasMeaningfulEmbeddedText) {
            return FullPageRasterInspection(
                isSingleFullPageScan = false,
                canExtractDirectly = false,
                rejectionReason = "page_has_embedded_text"
            )
        }
        val resources = page.resources ?: return FullPageRasterInspection(
            isSingleFullPageScan = false,
            canExtractDirectly = false,
            rejectionReason = "no_page_resources"
        )
        if (!page.hasContents()) {
            return FullPageRasterInspection(
                isSingleFullPageScan = false,
                canExtractDirectly = false,
                rejectionReason = "no_page_contents"
            )
        }

        val parsed = runCatching {
            val parser = PDFStreamParser(page)
            parser.parse()
            parser.tokens
        }.getOrNull() ?: return FullPageRasterInspection(
            isSingleFullPageScan = false,
            canExtractDirectly = false,
            rejectionReason = "stream_parse_failed"
        )

        val ctmStack = ArrayDeque<PdfMatrix>()
        var currentCtm = PdfMatrix()
        val operands = mutableListOf<COSBase>()

        var imageCount = 0
        var formCount = 0
        var inlineImageCount = 0
        var clipOpCount = 0
        var vectorDrawOpCount = 0
        var textDrawOpCount = 0

        var soleImageName: COSName? = null
        var soleImage: PDImageXObject? = null
        var soleImageCtm: PdfMatrix? = null

        for (token in parsed) {
            if (token is COSBase) {
                operands.add(token)
                continue
            }
            if (token !is Operator) continue

            when (token.name) {
                "q" -> ctmStack.push(currentCtm.clone())
                "Q" -> if (ctmStack.isNotEmpty()) currentCtm = ctmStack.pop()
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
                            currentCtm = PdfMatrix(a, b, c, d, e, f).multiply(currentCtm)
                        }
                    }
                }
                "W", "W*" -> clipOpCount++
                "BI" -> inlineImageCount++
                "S", "s", "f", "F", "f*", "B", "B*", "b", "b*" -> vectorDrawOpCount++
                "Tj", "TJ", "'", "\"" -> textDrawOpCount++
                "Do" -> {
                    val xName = operands.lastOrNull() as? COSName
                    if (xName != null) {
                        val xObj = runCatching { resources.getXObject(xName) }.getOrNull()
                        when (xObj) {
                            is PDImageXObject -> {
                                imageCount++
                                soleImageName = xName
                                soleImage = xObj
                                soleImageCtm = currentCtm.clone()
                            }
                            is PDFormXObject -> formCount++
                        }
                    }
                }
            }
            operands.clear()
        }

        if (imageCount != 1 || formCount > 0 || inlineImageCount > 0 || soleImage == null || soleImageCtm == null) {
            return FullPageRasterInspection(
                isSingleFullPageScan = false,
                canExtractDirectly = false,
                rejectionReason = "not_single_image_xobject(images=$imageCount,forms=$formCount,inline=$inlineImageCount)"
            )
        }

        val rawW = soleImage.width
        val rawH = soleImage.height
        if (rawW < 64 || rawH < 64) {
            return FullPageRasterInspection(
                isSingleFullPageScan = false,
                canExtractDirectly = false,
                rejectionReason = "image_too_small(${rawW}x${rawH})"
            )
        }

        // Map the image's top-left (0,1), top-right (1,1), bottom-left (0,0), bottom-right (1,0)
        // unit-square corners through CTM -> canonical visual [0..1] space.
        val pTL = soleImageCtm.transformPoint(0f, 1f)
        val pTR = soleImageCtm.transformPoint(1f, 1f)
        val pBL = soleImageCtm.transformPoint(0f, 0f)
        val pBR = soleImageCtm.transformPoint(1f, 0f)

        val vTL = canonical.pdfPointToNormalizedVisual(pTL.x, pTL.y)
        val vTR = canonical.pdfPointToNormalizedVisual(pTR.x, pTR.y)
        val vBL = canonical.pdfPointToNormalizedVisual(pBL.x, pBL.y)
        val vBR = canonical.pdfPointToNormalizedVisual(pBR.x, pBR.y)

        val minX = minOf(vTL.first, vTR.first, vBL.first, vBR.first)
        val maxX = maxOf(vTL.first, vTR.first, vBL.first, vBR.first)
        val minY = minOf(vTL.second, vTR.second, vBL.second, vBR.second)
        val maxY = maxOf(vTL.second, vTR.second, vBL.second, vBR.second)

        val covW = (min(maxX, 1f) - max(minX, 0f)).coerceAtLeast(0f)
        val covH = (min(maxY, 1f) - max(minY, 0f)).coerceAtLeast(0f)
        val coversCropBox = covW >= 0.92f && covH >= 0.92f &&
            minX >= -0.04f && maxX <= 1.04f && minY >= -0.04f && maxY <= 1.04f

        if (!coversCropBox) {
            return FullPageRasterInspection(
                isSingleFullPageScan = false,
                canExtractDirectly = false,
                sourceRawWidthPx = rawW,
                sourceRawHeightPx = rawH,
                rejectionReason = "partial_or_cropped_coverage(w=$covW,h=$covH)"
            )
        }

        // Determine exact clockwise rotation needed to bring raw image pixels to upright visual orientation.
        val rx = vTR.first - vTL.first
        val ry = vTR.second - vTL.second
        val dx = vBL.first - vTL.first
        val dy = vBL.second - vTL.second

        val rotToVisual: Int? = when {
            rx > 0.7f && abs(ry) < 0.08f && abs(dx) < 0.08f && dy > 0.7f -> 0
            abs(rx) < 0.08f && ry > 0.7f && dx < -0.7f && abs(dy) < 0.08f -> 90
            rx < -0.7f && abs(ry) < 0.08f && abs(dx) < 0.08f && dy < -0.7f -> 180
            abs(rx) < 0.08f && ry < -0.7f && dx > 0.7f && abs(dy) < 0.08f -> 270
            else -> null
        }

        val visualW = if (rotToVisual == 90 || rotToVisual == 270) rawH else rawW
        val visualH = if (rotToVisual == 90 || rotToVisual == 270) rawW else rawH

        val hasOverlaysOrClip = clipOpCount > 0 || vectorDrawOpCount > 0 || textDrawOpCount > 0
        val canDirect = rotToVisual != null && !hasOverlaysOrClip

        return FullPageRasterInspection(
            isSingleFullPageScan = true,
            canExtractDirectly = canDirect,
            sourceRawWidthPx = rawW,
            sourceRawHeightPx = rawH,
            sourceVisualWidthPx = visualW,
            sourceVisualHeightPx = visualH,
            imageRotationToVisualUprightDegrees = rotToVisual ?: 0,
            xObjectName = soleImageName,
            rejectionReason = when {
                rotToVisual == null -> "non_orthogonal_or_flipped_ctm"
                hasOverlaysOrClip -> "has_overlays_or_clip(clip=$clipOpCount,vec=$vectorDrawOpCount,txt=$textDrawOpCount)"
                else -> null
            }
        )
    }

    /**
     * Plans source-aware OCR resolution & bounded strips for [page].
     */
    fun planForPage(
        canonical: PdfCanonicalPageGeometry,
        inspection: FullPageRasterInspection,
        requestedTargetDpi: Int
    ): OcrPageResolutionPlan {
        return OcrStripTilingPlanner.planPageResolution(
            visualWidthPts = canonical.visualWidthPts,
            visualHeightPts = canonical.visualHeightPts,
            requestedTargetDpi = requestedTargetDpi,
            fullPageSourceImageWidthPx = inspection.sourceVisualWidthPx.takeIf { inspection.isSingleFullPageScan && it > 0 },
            fullPageSourceImageHeightPx = inspection.sourceVisualHeightPx.takeIf { inspection.isSingleFullPageScan && it > 0 },
            canExtractDirectImage = inspection.canExtractDirectly
        )
    }

    /**
     * Extracts a visually upright ARGB_8888 bitmap directly from a verified single full-page
     * Image XObject scan, preserving 100% of its native pixel detail and applying the exact
     * CTM + `/Rotate` visual rotation ONCE.
     */
    fun extractDirectFullPageBitmap(
        page: PDPage,
        inspection: FullPageRasterInspection
    ): Bitmap? {
        if (!inspection.canExtractDirectly) return null
        val xName = inspection.xObjectName ?: return null
        val xObj = runCatching { page.resources?.getXObject(xName) as? PDImageXObject }.getOrNull()
            ?: return null
        val rawBmp = runCatching { xObj.image }.getOrNull() ?: return null
        if (rawBmp.isRecycled || rawBmp.width <= 0 || rawBmp.height <= 0) return null

        // CRITICAL: PDFBox-Android's PDImageXObject caches `rawBmp` internally in a SoftReference
        // and reuses it across shared XObject draws and PDFRenderer passes. NEVER recycle `rawBmp`;
        // always draw into a fresh caller-owned ARGB_8888 bitmap (works reliably across Android and
        // both Robolectric Native and Legacy graphics modes).
        val ownedArgb = runCatching {
            val fresh = Bitmap.createBitmap(rawBmp.width, rawBmp.height, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(fresh)
            canvas.drawColor(Color.WHITE)
            canvas.drawBitmap(rawBmp, 0f, 0f, null)
            fresh
        }.getOrNull() ?: return null

        val rot = inspection.imageRotationToVisualUprightDegrees
        if (rot == 0) return ownedArgb

        val rotated = OcrImagePreprocessor.rotateBitmapClockwise(ownedArgb, rot)
        if (rotated.ownsBitmap && !ownedArgb.isRecycled) {
            ownedArgb.recycle()
        }
        return rotated.bitmap
    }

    /**
     * Slices a single bounded strip from an already-extracted full-page bitmap without cloning
     * unrelated regions. Caller owns and must recycle the returned bitmap when `bitmap !== fullBitmap`.
     */
    fun sliceStripFromBitmap(
        fullBitmap: Bitmap,
        strip: OcrStripTileSpec
    ): Bitmap? {
        if (strip.pixelLeft == 0 && strip.pixelTop == 0 &&
            strip.pixelWidth == fullBitmap.width && strip.pixelHeight == fullBitmap.height
        ) {
            return fullBitmap
        }
        val left = strip.pixelLeft.coerceIn(0, (fullBitmap.width - 1).coerceAtLeast(0))
        val top = strip.pixelTop.coerceIn(0, (fullBitmap.height - 1).coerceAtLeast(0))
        val width = strip.pixelWidth.coerceIn(1, fullBitmap.width - left)
        val height = strip.pixelHeight.coerceIn(1, fullBitmap.height - top)
        return runCatching {
            Bitmap.createBitmap(fullBitmap, left, top, width, height)
        }.getOrNull()
    }

    /**
     * Renders a single bounded strip directly from the PDF page at [plan]'s full-page resolution
     * (`plan.fullTargetWidthPx x plan.fullTargetHeightPx`), using Android `PdfRenderer` affine
     * matrix first and PDFBox translated `Canvas` fallback second.
     *
     * Both backends produce visually upright pixels (already accounting for `/Rotate` and `CropBox`)
     * with ZERO double rotation and bounded single-strip bitmap allocation.
     */
    fun renderStripFromPdf(
        inputFile: File,
        pdfBoxRenderer: PDFRenderer,
        pageIndex: Int,
        canonical: PdfCanonicalPageGeometry,
        plan: OcrPageResolutionPlan,
        strip: OcrStripTileSpec
    ): Bitmap? {
        val fullW = plan.fullTargetWidthPx.coerceAtLeast(320)
        val fullH = plan.fullTargetHeightPx.coerceAtLeast(320)
        val stripW = strip.pixelWidth.coerceIn(32, 2400)
        val stripH = strip.pixelHeight.coerceIn(32, 2400)

        // Primary: Android native PdfRenderer (already applies CropBox + /Rotate visually upright)
        val nativeStrip = runCatching {
            ParcelFileDescriptor.open(inputFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    if (pageIndex !in 0 until renderer.pageCount) return@runCatching null
                    renderer.openPage(pageIndex).use { rPage ->
                        val pageW = rPage.width.coerceAtLeast(1).toFloat()
                        val pageH = rPage.height.coerceAtLeast(1).toFloat()
                        val scaleX = fullW.toFloat() / pageW
                        val scaleY = fullH.toFloat() / pageH

                        val bmp = Bitmap.createBitmap(stripW, stripH, Bitmap.Config.ARGB_8888)
                        try {
                            Canvas(bmp).drawColor(Color.WHITE)
                            val matrix = AndroidMatrix().apply {
                                postScale(scaleX, scaleY)
                                postTranslate(-strip.pixelLeft.toFloat(), -strip.pixelTop.toFloat())
                            }
                            rPage.render(bmp, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            bmp
                        } catch (t: Throwable) {
                            if (!bmp.isRecycled) bmp.recycle()
                            throw t
                        }
                    }
                }
            }
        }.getOrNull()

        if (nativeStrip != null) return nativeStrip

        // Secondary: PDFBox vector rendering onto translated bounded strip Canvas
        return runCatching {
            val scaleX = fullW.toFloat() / canonical.visualWidthPts.coerceAtLeast(1f)
            val scaleY = fullH.toFloat() / canonical.visualHeightPts.coerceAtLeast(1f)
            val bmp = Bitmap.createBitmap(stripW, stripH, Bitmap.Config.ARGB_8888)
            try {
                val canvas = Canvas(bmp)
                canvas.drawColor(Color.WHITE)
                val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                canvas.save()
                canvas.translate(-strip.pixelLeft.toFloat(), -strip.pixelTop.toFloat())
                pdfBoxRenderer.renderPageToGraphics(
                    pageIndex,
                    paint,
                    canvas,
                    scaleX,
                    scaleY,
                    RenderDestination.VIEW
                )
                canvas.restore()
                bmp
            } catch (t: Throwable) {
                if (!bmp.isRecycled) bmp.recycle()
                throw t
            }
        }.onFailure { t ->
            logger.warn(
                "PdfOcrSourceExtractor",
                "Strip ${strip.stripIndex} render failed on page ${pageIndex + 1}: ${t::class.simpleName}"
            )
        }.getOrNull()
    }

    /**
     * Renders a full upright page bitmap for region-based mixed-content analysis at source-aware
     * resolution (bounded safely so mixed-content pages with embedded text never OOM).
     */
    fun renderFullPageForMixedContent(
        inputFile: File,
        pdfBoxRenderer: PDFRenderer,
        pageIndex: Int,
        canonical: PdfCanonicalPageGeometry,
        targetDpi: Int
    ): Bitmap? {
        val scaleForDpi = (targetDpi.toFloat() / 72f).coerceIn(1.5f, 3.5f)
        val longest = max(canonical.visualWidthPts, canonical.visualHeightPts) * scaleForDpi
        val maxMixedDim = 2400f
        val boundedScale = if (longest > maxMixedDim) {
            scaleForDpi * (maxMixedDim / longest)
        } else {
            scaleForDpi
        }
        val fullW = (canonical.visualWidthPts * boundedScale).toInt().coerceAtLeast(320)
        val fullH = (canonical.visualHeightPts * boundedScale).toInt().coerceAtLeast(320)
        val singlePlan = OcrPageResolutionPlan(
            strategy = OcrSourceResolutionStrategy.SOURCE_AWARE_RENDER,
            fullTargetWidthPx = fullW,
            fullTargetHeightPx = fullH,
            effectiveDpi = boundedScale * 72f,
            strips = listOf(OcrStripTilingPlanner.fullPageSingleStrip(fullW, fullH)),
            preservesNativeSourceDetail = true
        )
        return renderStripFromPdf(
            inputFile = inputFile,
            pdfBoxRenderer = pdfBoxRenderer,
            pageIndex = pageIndex,
            canonical = canonical,
            plan = singlePlan,
            strip = singlePlan.strips.first()
        )
    }
}
