package com.example.foliodesk.platform.android.pdf

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.pdf.PdfRenderer
import android.net.Uri
import android.os.ParcelFileDescriptor
import com.example.foliodesk.core.shared.domain.validation.DocumentValidator
import com.example.foliodesk.core.shared.domain.validation.ValidationResult
import com.example.foliodesk.core.shared.domain.viewer.PdfViewportCalculator
import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.example.foliodesk.platform.android.processing.AndroidPdfFileIo
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.rendering.PDFRenderer
import com.tom_roush.pdfbox.rendering.RenderDestination
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.IOException
import kotlin.math.roundToInt

/**
 * Isolated PDF viewing contract so rendering engines can be swapped or adapted across platforms
 * (PdfRenderer on Android, PDFKit on iOS/macOS, PDFium/PDF.js on desktop/Web).
 */
data class PdfDocumentInfo(
    val uriReference: String,
    val pageCount: Int
)

data class PdfRenderedPage(
    val pageIndex: Int,
    val bitmap: Bitmap,
    val pageWidthPoints: Int,
    val pageHeightPoints: Int,
    val rotationDegrees: Int = 0,
    val cropSignature: Int = 0
)

sealed interface PdfViewerError {
    val title: String
    val message: String

    data class InvalidOrCorruptedFile(
        override val title: String = "Invalid or corrupted PDF",
        override val message: String
    ) : PdfViewerError

    data class PasswordProtected(
        override val title: String = "Protected PDF",
        override val message: String = "This PDF is password-protected and cannot be opened yet."
    ) : PdfViewerError

    data class AccessDenied(
        override val title: String = "Document access unavailable",
        override val message: String = "System read access to this file has expired or been revoked. Re-select the document to reopen it."
    ) : PdfViewerError

    data class RenderFailure(
        override val title: String = "Rendering error",
        override val message: String = "Unable to render this PDF page safely."
    ) : PdfViewerError
}

sealed interface PdfOpenResult {
    data class Opened(val info: PdfDocumentInfo) : PdfOpenResult
    data class Failed(val error: PdfViewerError) : PdfOpenResult
}

interface PdfViewerEngine {
    val supportsRegionTileRendering: Boolean get() = true

    suspend fun open(uriReference: String): PdfOpenResult
    suspend fun getPageGeometries(): Result<List<com.example.foliodesk.core.shared.domain.viewer.PdfPageGeometry>> =
        Result.success(emptyList())
    suspend fun renderPage(pageIndex: Int, targetWidthPx: Int): Result<PdfRenderedPage>
    suspend fun renderTile(
        pageIndex: Int,
        normalizedRect: OcrBoundingBox,
        tileWidthPx: Int,
        tileHeightPx: Int,
        fullPageWidthPx: Int,
        fullPageHeightPx: Int
    ): Result<Bitmap>
    suspend fun close()
}

/**
 * Thread-safe Android `PdfRenderer` implementation behind [PdfViewerEngine] with automatic
 * PDFBox (`PDDocument` / `PDFRenderer`) fallback when native `PdfRenderer` reports 0 pages
 * (e.g., in JVM/headless environments or PDFs using streams unsupported by platform PdfRenderer).
 *
 * Both paths render crisp high-resolution region tiles directly from the original vector PDF source:
 * - Primary Android `PdfRenderer`: uses an affine [Matrix] (`postScale` + `postTranslate`) directly
 *   into a bounded tile [Bitmap] via `page.render(bitmap, null, matrix, RENDER_MODE_FOR_DISPLAY)`.
 * - Secondary PDFBox fallback: translates a bounded tile [Canvas] and renders directly from
 *   `PDDocument` via `PDFRenderer.renderPageToGraphics(pageIndex, paint, canvas, scaleX, scaleY, VIEW)`.
 */
class AndroidPdfRendererEngine(
    private val context: Context,
    private val logger: DiagnosticLogger
) : PdfViewerEngine {

    private data class PageBoxMeta(
        val rotationDegrees: Int,
        val cropSignature: Int,
        val exactVisualWidthPts: Float,
        val exactVisualHeightPts: Float
    )

    private val mutex = Mutex()
    private var fileDescriptor: ParcelFileDescriptor? = null
    private var renderer: PdfRenderer? = null
    private var fallbackPdDocument: PDDocument? = null
    private var fallbackRenderer: PDFRenderer? = null
    private var currentUri: String? = null
    private var cachedPageMeta: List<PageBoxMeta> = emptyList()

    override suspend fun open(uriReference: String): PdfOpenResult = withContext(Dispatchers.IO) {
        mutex.withLock {
            closeLocked()

            val schemeCheck = DocumentValidator.validateUriScheme(uriReference)
            if (schemeCheck is ValidationResult.Invalid) {
                return@withLock PdfOpenResult.Failed(
                    PdfViewerError.InvalidOrCorruptedFile(message = schemeCheck.message)
                )
            }

            val uri = Uri.parse(uriReference)

            // Verify PDF header bytes before handing off to native PdfRenderer
            val headerBytes = try {
                context.contentResolver.openInputStream(uri)?.use { stream ->
                    val buf = ByteArray(1024)
                    val read = stream.read(buf)
                    if (read <= 0) ByteArray(0) else buf.copyOf(read)
                }
            } catch (_: SecurityException) {
                return@withLock PdfOpenResult.Failed(PdfViewerError.AccessDenied())
            } catch (_: Exception) {
                return@withLock PdfOpenResult.Failed(
                    PdfViewerError.InvalidOrCorruptedFile(
                        message = "Could not open file stream for inspection."
                    )
                )
            }

            if (headerBytes == null || headerBytes.isEmpty()) {
                return@withLock PdfOpenResult.Failed(
                    PdfViewerError.InvalidOrCorruptedFile(
                        message = "The selected file is empty or unreadable."
                    )
                )
            }

            if (!DocumentValidator.hasValidPdfHeader(headerBytes)) {
                return@withLock PdfOpenResult.Failed(
                    PdfViewerError.InvalidOrCorruptedFile(
                        message = "This file is not a valid PDF document (missing %PDF- signature)."
                    )
                )
            }

            // Primary path: Android native PdfRenderer
            try {
                val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                if (pfd != null) {
                    val pdfRenderer = runCatching { PdfRenderer(pfd) }.getOrNull()
                    if (pdfRenderer != null && pdfRenderer.pageCount > 0) {
                        fileDescriptor = pfd
                        renderer = pdfRenderer
                        currentUri = uriReference
                        cachedPageMeta = readCanonicalPageMetadata(uri)
                        logger.info("PdfViewerEngine", "Opened PDF via Android PdfRenderer: pages=${pdfRenderer.pageCount}")
                        return@withLock PdfOpenResult.Opened(
                            PdfDocumentInfo(uriReference = uriReference, pageCount = pdfRenderer.pageCount)
                        )
                    } else {
                        runCatching { pdfRenderer?.close() }
                        runCatching { pfd.close() }
                    }
                }
            } catch (_: SecurityException) {
                closeLocked()
                return@withLock PdfOpenResult.Failed(PdfViewerError.PasswordProtected())
            }

            // Secondary path: PDFBox PDDocument + PDFRenderer fallback
            try {
                runCatching { PDFBoxResourceLoader.init(context.applicationContext) }
                val inputStream = context.contentResolver.openInputStream(uri)
                    ?: return@withLock PdfOpenResult.Failed(PdfViewerError.AccessDenied())
                val pdDoc = inputStream.use { PDDocument.load(it) }
                val count = pdDoc.numberOfPages
                if (count <= 0) {
                    pdDoc.close()
                    return@withLock PdfOpenResult.Failed(
                        PdfViewerError.InvalidOrCorruptedFile(message = "This PDF contains zero renderable pages.")
                    )
                }
                fallbackPdDocument = pdDoc
                fallbackRenderer = PDFRenderer(pdDoc)
                currentUri = uriReference
                logger.info("PdfViewerEngine", "Opened PDF via PDFBox fallback renderer: pages=$count")
                PdfOpenResult.Opened(PdfDocumentInfo(uriReference = uriReference, pageCount = count))
            } catch (_: InvalidPasswordException) {
                closeLocked()
                PdfOpenResult.Failed(PdfViewerError.PasswordProtected())
            } catch (_: SecurityException) {
                closeLocked()
                PdfOpenResult.Failed(PdfViewerError.PasswordProtected())
            } catch (_: IOException) {
                closeLocked()
                PdfOpenResult.Failed(
                    PdfViewerError.InvalidOrCorruptedFile(
                        message = "The PDF structure appears damaged or unsupported by the renderer."
                    )
                )
            } catch (t: Throwable) {
                closeLocked()
                logger.error("PdfViewerEngine", "Failed to open PDF: ${t::class.simpleName}")
                PdfOpenResult.Failed(
                    PdfViewerError.RenderFailure(message = "Unexpected error while opening the PDF document.")
                )
            }
        }
    }

    override suspend fun getPageGeometries(): Result<List<com.example.foliodesk.core.shared.domain.viewer.PdfPageGeometry>> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val activeRenderer = renderer
                if (activeRenderer != null) {
                    return@withLock runCatching {
                        val count = activeRenderer.pageCount
                        val out = ArrayList<com.example.foliodesk.core.shared.domain.viewer.PdfPageGeometry>(count)
                        for (idx in 0 until count) {
                            activeRenderer.openPage(idx).use { page ->
                                val meta = cachedPageMeta.getOrNull(idx)
                                out.add(
                                    com.example.foliodesk.core.shared.domain.viewer.PdfPageGeometry(
                                        pageIndex = idx,
                                        widthPoints = page.width.coerceAtLeast(72),
                                        heightPoints = page.height.coerceAtLeast(72),
                                        rotationDegrees = meta?.rotationDegrees ?: 0,
                                        cropSignature = meta?.cropSignature ?: computeCropSignature(
                                            llx = 0f,
                                            lly = 0f,
                                            w = page.width.toFloat(),
                                            h = page.height.toFloat()
                                        ),
                                        exactWidthPoints = meta?.exactVisualWidthPts?.takeIf { it > 1f }
                                            ?: page.width.coerceAtLeast(72).toFloat(),
                                        exactHeightPoints = meta?.exactVisualHeightPts?.takeIf { it > 1f }
                                            ?: page.height.coerceAtLeast(72).toFloat()
                                    )
                                )
                            }
                        }
                        out
                    }
                }

                val pdDoc = fallbackPdDocument
                if (pdDoc != null) {
                    return@withLock runCatching {
                        val count = pdDoc.numberOfPages
                        val out = ArrayList<com.example.foliodesk.core.shared.domain.viewer.PdfPageGeometry>(count)
                        for (idx in 0 until count) {
                            val page = pdDoc.getPage(idx)
                            val box = page.cropBox ?: page.mediaBox
                            val rotation = AndroidPdfFileIo.normalizeRotation(page.rotation)
                            val exactVisualW = (if (rotation == 90 || rotation == 270) box.height else box.width)
                                .coerceAtLeast(72f)
                            val exactVisualH = (if (rotation == 90 || rotation == 270) box.width else box.height)
                                .coerceAtLeast(72f)
                            val visualWidthPts = exactVisualW.roundToInt().coerceAtLeast(72)
                            val visualHeightPts = exactVisualH.roundToInt().coerceAtLeast(72)
                            val cropHash = computeCropSignature(box.lowerLeftX, box.lowerLeftY, box.width, box.height)
                            out.add(
                                com.example.foliodesk.core.shared.domain.viewer.PdfPageGeometry(
                                    pageIndex = idx,
                                    widthPoints = visualWidthPts,
                                    heightPoints = visualHeightPts,
                                    rotationDegrees = rotation,
                                    cropSignature = cropHash,
                                    exactWidthPoints = exactVisualW,
                                    exactHeightPoints = exactVisualH
                                )
                            )
                        }
                        out
                    }
                }

                Result.failure(IllegalStateException("PDF renderer is not open."))
            }
        }

    override suspend fun renderPage(pageIndex: Int, targetWidthPx: Int): Result<PdfRenderedPage> =
        withContext(Dispatchers.IO) {
            mutex.withLock {
                val activeRenderer = renderer
                if (activeRenderer != null) {
                    if (pageIndex !in 0 until activeRenderer.pageCount) {
                        return@withLock Result.failure(IndexOutOfBoundsException("Page index $pageIndex out of bounds."))
                    }
                    return@withLock runCatching {
                        activeRenderer.openPage(pageIndex).use { page ->
                            val pageW = page.width.coerceAtLeast(1).toFloat()
                            val pageH = page.height.coerceAtLeast(1).toFloat()
                            val requestedW = targetWidthPx.coerceIn(360, PREVIEW_MAX_WIDTH_PX).toFloat()
                            var uniformScale = requestedW / pageW
                            if (pageH * uniformScale > PREVIEW_MAX_HEIGHT_PX) {
                                uniformScale = PREVIEW_MAX_HEIGHT_PX.toFloat() / pageH
                            }
                            val safeWidth = (pageW * uniformScale).roundToInt().coerceAtLeast(32)
                            val safeHeight = (pageH * uniformScale).roundToInt().coerceAtLeast(32)

                            val bitmap = Bitmap.createBitmap(safeWidth, safeHeight, Bitmap.Config.ARGB_8888)
                            Canvas(bitmap).drawColor(Color.WHITE)
                            page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)

                            val meta = cachedPageMeta.getOrNull(pageIndex)
                            PdfRenderedPage(
                                pageIndex = pageIndex,
                                bitmap = bitmap,
                                pageWidthPoints = page.width.coerceAtLeast(72),
                                pageHeightPoints = page.height.coerceAtLeast(72),
                                rotationDegrees = meta?.rotationDegrees ?: 0,
                                cropSignature = meta?.cropSignature ?: computeCropSignature(
                                    llx = 0f,
                                    lly = 0f,
                                    w = page.width.toFloat(),
                                    h = page.height.toFloat()
                                )
                            )
                        }
                    }
                }

                val pdDoc = fallbackPdDocument
                val pdfBoxRenderer = fallbackRenderer
                if (pdDoc != null && pdfBoxRenderer != null) {
                    if (pageIndex !in 0 until pdDoc.numberOfPages) {
                        return@withLock Result.failure(IndexOutOfBoundsException("Page index $pageIndex out of bounds."))
                    }
                    return@withLock runCatching {
                        val page = pdDoc.getPage(pageIndex)
                        val box = page.cropBox ?: page.mediaBox
                        val rotation = AndroidPdfFileIo.normalizeRotation(page.rotation)
                        val exactVisualW = (if (rotation == 90 || rotation == 270) box.height else box.width)
                            .coerceAtLeast(72f)
                        val exactVisualH = (if (rotation == 90 || rotation == 270) box.width else box.height)
                            .coerceAtLeast(72f)
                        val visualWidthPts = exactVisualW.roundToInt().coerceAtLeast(72)
                        val visualHeightPts = exactVisualH.roundToInt().coerceAtLeast(72)
                        val requestedW = targetWidthPx.coerceIn(360, PREVIEW_MAX_WIDTH_PX).toFloat()
                        var scale = requestedW / exactVisualW
                        if (exactVisualH * scale > PREVIEW_MAX_HEIGHT_PX) {
                            scale = PREVIEW_MAX_HEIGHT_PX.toFloat() / exactVisualH
                        }
                        scale = scale.coerceIn(0.25f, 3.0f)
                        val renderedBitmap = pdfBoxRenderer.renderImage(pageIndex, scale)
                        val cropHash = computeCropSignature(box.lowerLeftX, box.lowerLeftY, box.width, box.height)
                        PdfRenderedPage(
                            pageIndex = pageIndex,
                            bitmap = renderedBitmap,
                            pageWidthPoints = visualWidthPts,
                            pageHeightPoints = visualHeightPts,
                            rotationDegrees = rotation,
                            cropSignature = cropHash
                        )
                    }
                }

                Result.failure(IllegalStateException("PDF renderer is not open."))
            }
        }

    override suspend fun renderTile(
        pageIndex: Int,
        normalizedRect: OcrBoundingBox,
        tileWidthPx: Int,
        tileHeightPx: Int,
        fullPageWidthPx: Int,
        fullPageHeightPx: Int
    ): Result<Bitmap> = withContext(Dispatchers.IO) {
        mutex.withLock {
            val clampedRect = normalizedRect.clamped()
            if (!clampedRect.isValid) {
                return@withLock Result.failure(IllegalArgumentException("Invalid normalized tile rect: $normalizedRect"))
            }
            val safeTileW = tileWidthPx.coerceIn(16, PdfViewportCalculator.MAX_TILE_DIMENSION_PX)
            val safeTileH = tileHeightPx.coerceIn(16, PdfViewportCalculator.MAX_TILE_DIMENSION_PX)
            val safeFullW = fullPageWidthPx.coerceAtLeast(safeTileW)
            val safeFullH = fullPageHeightPx.coerceAtLeast(safeTileH)

            val originX = clampedRect.left * safeFullW.toFloat()
            val originY = clampedRect.top * safeFullH.toFloat()

            // Primary path: Android native PdfRenderer affine matrix region rendering directly from PDF source
            val activeRenderer = renderer
            if (activeRenderer != null) {
                if (pageIndex !in 0 until activeRenderer.pageCount) {
                    return@withLock Result.failure(IndexOutOfBoundsException("Page index $pageIndex out of bounds."))
                }
                return@withLock runCatching {
                    activeRenderer.openPage(pageIndex).use { page ->
                        val pageW = page.width.coerceAtLeast(1).toFloat()
                        val pageH = page.height.coerceAtLeast(1).toFloat()
                        val scaleX = safeFullW.toFloat() / pageW
                        val scaleY = safeFullH.toFloat() / pageH

                        val bitmap = Bitmap.createBitmap(safeTileW, safeTileH, Bitmap.Config.ARGB_8888)
                        try {
                            Canvas(bitmap).drawColor(Color.WHITE)
                            val matrix = Matrix().apply {
                                postScale(scaleX, scaleY)
                                postTranslate(-originX, -originY)
                            }
                            page.render(bitmap, null, matrix, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                            bitmap
                        } catch (t: Throwable) {
                            if (!bitmap.isRecycled) bitmap.recycle()
                            throw t
                        }
                    }
                }
            }

            // Secondary path: PDFBox true vector region rendering directly onto translated tile Canvas
            val pdDoc = fallbackPdDocument
            val pdfBoxRenderer = fallbackRenderer
            if (pdDoc != null && pdfBoxRenderer != null) {
                if (pageIndex !in 0 until pdDoc.numberOfPages) {
                    return@withLock Result.failure(IndexOutOfBoundsException("Page index $pageIndex out of bounds."))
                }
                return@withLock runCatching {
                    val page = pdDoc.getPage(pageIndex)
                    val box = page.cropBox ?: page.mediaBox
                    val rotation = AndroidPdfFileIo.normalizeRotation(page.rotation)
                    val visualW = (if (rotation == 90 || rotation == 270) box.height else box.width).coerceAtLeast(1f)
                    val visualH = (if (rotation == 90 || rotation == 270) box.width else box.height).coerceAtLeast(1f)
                    val scaleX = safeFullW.toFloat() / visualW
                    val scaleY = safeFullH.toFloat() / visualH

                    val bitmap = Bitmap.createBitmap(safeTileW, safeTileH, Bitmap.Config.ARGB_8888)
                    try {
                        val canvas = Canvas(bitmap)
                        canvas.drawColor(Color.WHITE)
                        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
                        canvas.save()
                        canvas.translate(-originX, -originY)
                        pdfBoxRenderer.renderPageToGraphics(
                            pageIndex,
                            paint,
                            canvas,
                            scaleX,
                            scaleY,
                            RenderDestination.VIEW
                        )
                        canvas.restore()
                        bitmap
                    } catch (t: Throwable) {
                        if (!bitmap.isRecycled) bitmap.recycle()
                        throw t
                    }
                }
            }

            Result.failure(IllegalStateException("PDF renderer is not open."))
        }
    }

    override suspend fun close() = withContext(Dispatchers.IO) {
        mutex.withLock {
            closeLocked()
        }
    }

    private fun closeLocked() {
        runCatching { renderer?.close() }
        runCatching { fileDescriptor?.close() }
        runCatching { fallbackPdDocument?.close() }
        renderer = null
        fileDescriptor = null
        fallbackPdDocument = null
        fallbackRenderer = null
        currentUri = null
        cachedPageMeta = emptyList()
    }

    private fun readCanonicalPageMetadata(uri: Uri): List<PageBoxMeta> {
        return runCatching {
            runCatching { PDFBoxResourceLoader.init(context.applicationContext) }
            context.contentResolver.openInputStream(uri)?.use { stream ->
                PDDocument.load(stream).use { doc ->
                    val list = ArrayList<PageBoxMeta>(doc.numberOfPages)
                    for (i in 0 until doc.numberOfPages) {
                        val page = doc.getPage(i)
                        val box = page.cropBox ?: page.mediaBox
                        val rot = AndroidPdfFileIo.normalizeRotation(page.rotation)
                        val exactW = (if (rot == 90 || rot == 270) box.height else box.width).coerceAtLeast(1f)
                        val exactH = (if (rot == 90 || rot == 270) box.width else box.height).coerceAtLeast(1f)
                        val sig = computeCropSignature(box.lowerLeftX, box.lowerLeftY, box.width, box.height)
                        list.add(
                            PageBoxMeta(
                                rotationDegrees = rot,
                                cropSignature = sig,
                                exactVisualWidthPts = exactW,
                                exactVisualHeightPts = exactH
                            )
                        )
                    }
                    list
                }
            }.orEmpty()
        }.getOrDefault(emptyList())
    }

    private fun computeCropSignature(llx: Float, lly: Float, w: Float, h: Float): Int =
        com.example.foliodesk.core.shared.ocr.PdfCanonicalPageGeometry.computeCropSignature(llx, lly, w, h)

    companion object {
        private const val PREVIEW_MAX_WIDTH_PX = 1600
        private const val PREVIEW_MAX_HEIGHT_PX = 2400
    }
}
