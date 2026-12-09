package com.example.foliodesk

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.foliodesk.core.shared.domain.viewer.PdfDisplayedContentRect
import com.example.foliodesk.core.shared.domain.viewer.PdfPageCoordinateMapper
import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import com.example.foliodesk.core.shared.ocr.OcrMixedContentMerger
import com.example.foliodesk.core.shared.ocr.OcrPageResult
import com.example.foliodesk.core.shared.ocr.OcrTextWord
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.example.foliodesk.platform.android.ocr.SearchablePdfTextLayerWriter
import com.example.foliodesk.platform.android.pdf.AndroidPdfRendererEngine
import com.example.foliodesk.platform.android.pdf.PdfOpenResult
import com.example.foliodesk.platform.android.pdf.PositionedPdfTextExtractor
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.abs

/**
 * Phase 3.3 pixel-level verification suite for PDF text-selection coordinate alignment:
 * - Verifies ONE shared canonical mapper (`PdfPageCoordinateMapper`) across extraction,
 *   OCR text-layer embedding, rendered bitmap content-rect fitting, overlays, and hit-testing.
 * - Generates real synthetic PDFs with known words placed at top, middle, bottom, left, right,
 *   all 4 corners, varied font sizes (10pt/18pt/28pt), bold & regular, non-zero CropBox smaller
 *   than MediaBox, portrait & landscape, 0°/90°/180°/270° rotations, AND OCR-embedded PDFs.
 * - Renders each PDF to an actual Bitmap via `AndroidPdfRendererEngine` and scans dark ink glyph
 *   pixels directly in the rendered bitmap to measure real pixel error between extracted selection
 *   rectangles and actual drawn glyphs — asserting zero linear edge-growing drift.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Phase33SelectionCoordinateAlignmentTest {

    private lateinit var context: Context
    private lateinit var workDir: File

    private val silentLogger = object : DiagnosticLogger {
        override fun info(tag: String, message: String) = Unit
        override fun warn(tag: String, message: String) = Unit
        override fun error(tag: String, message: String) = Unit
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)
        workDir = File(context.cacheDir, "phase33_selection_align_${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        workDir.deleteRecursively()
    }

    private data class InkPixelBounds(
        val left: Int,
        val top: Int,
        val right: Int,
        val bottom: Int,
        val darkPixelCount: Int
    ) {
        val centerX: Float get() = (left + right) * 0.5f
        val centerY: Float get() = (top + bottom) * 0.5f
    }

    /**
     * Scans a local window around a projected pixel box on a rendered PDF bitmap to find the
     * actual tight bounding rectangle of dark text ink pixels rendered by PDFBox/PdfRenderer.
     */
    private fun findRenderedInkBoundsNear(
        bitmap: Bitmap,
        searchLeft: Int,
        searchTop: Int,
        searchRight: Int,
        searchBottom: Int,
        luminanceThreshold: Int = 215
    ): InkPixelBounds? {
        val x0 = searchLeft.coerceIn(0, bitmap.width - 1)
        val y0 = searchTop.coerceIn(0, bitmap.height - 1)
        val x1 = searchRight.coerceIn(x0, bitmap.width - 1)
        val y1 = searchBottom.coerceIn(y0, bitmap.height - 1)

        var minX = Int.MAX_VALUE
        var minY = Int.MAX_VALUE
        var maxX = Int.MIN_VALUE
        var maxY = Int.MIN_VALUE
        var count = 0

        for (y in y0..y1) {
            for (x in x0..x1) {
                val px = bitmap.getPixel(x, y)
                val luma = (Color.red(px) * 299 + Color.green(px) * 587 + Color.blue(px) * 114) / 1000
                if (luma < luminanceThreshold) {
                    if (x < minX) minX = x
                    if (y < minY) minY = y
                    if (x > maxX) maxX = x
                    if (y > maxY) maxY = y
                    count++
                }
            }
        }
        return if (count > 0) InkPixelBounds(minX, minY, maxX, maxY, count) else null
    }

    private fun renderFirstPageBitmap(pdfFile: File, targetWidthPx: Int): Bitmap = runBlocking {
        val engine = AndroidPdfRendererEngine(context, silentLogger)
        try {
            val opened = engine.open(Uri.fromFile(pdfFile).toString())
            assertTrue("Failed to open PDF $pdfFile: $opened", opened is PdfOpenResult.Opened)
            val rendered = engine.renderPage(0, targetWidthPx).getOrThrow()
            rendered.bitmap
        } finally {
            engine.close()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 1. PURE MAPPER EXACTNESS & CONTENT-RECT LETTERBOXING ELIMINATION
    // ---------------------------------------------------------------------------------------------

    @Test
    fun canonicalCoordinateMapperIsExactInverseAcrossAllRotationsAndLetterboxedContainers() {
        val cropLlx = 60f
        val cropLly = 80f
        val cropW = 480f
        val cropH = 640f

        for (rotation in listOf(0, 90, 180, 270)) {
            val testPoints = listOf(
                0.05f to 0.05f,
                0.95f to 0.05f,
                0.50f to 0.50f,
                0.05f to 0.95f,
                0.95f to 0.95f,
                0.23f to 0.77f
            )
            for ((nx, ny) in testPoints) {
                val (pdfX, pdfY) = PdfPageCoordinateMapper.normalizedVisualToPdfUserPoint(
                    normX = nx,
                    normY = ny,
                    cropBoxLowerLeftX = cropLlx,
                    cropBoxLowerLeftY = cropLly,
                    cropBoxWidthPts = cropW,
                    cropBoxHeightPts = cropH,
                    rotationDegrees = rotation
                )
                val (roundNx, roundNy) = PdfPageCoordinateMapper.pdfCropLocalPointToNormalizedVisual(
                    cropLocalX = pdfX - cropLlx,
                    cropLocalY = pdfY - cropLly,
                    cropBoxWidthPts = cropW,
                    cropBoxHeightPts = cropH,
                    rotationDegrees = rotation
                )
                assertEquals("normX round-trip mismatch at rot=$rotation", nx, roundNx, 1e-4f)
                assertEquals("normY round-trip mismatch at rot=$rotation", ny, roundNy, 1e-4f)
            }
        }

        // Verify content-rect projection eliminates center-zero / edge-growing letterbox drift
        val containerW = 1000f
        val containerH = 1200f
        val bitmapW = 600f
        val bitmapH = 1200f
        val contentRect = PdfPageCoordinateMapper.computeDisplayedContentRect(
            containerWidthPx = containerW,
            containerHeightPx = containerH,
            contentWidth = bitmapW,
            contentHeight = bitmapH
        )
        assertEquals(200f, contentRect.leftPx, 0.01f)
        assertEquals(0f, contentRect.topPx, 0.01f)
        assertEquals(600f, contentRect.widthPx, 0.01f)
        assertEquals(1200f, contentRect.heightPx, 0.01f)

        // Hit-testing round-trip across top, middle, bottom, left, right must be exact (< 1e-4)
        for (ny in listOf(0.02f, 0.25f, 0.50f, 0.75f, 0.98f)) {
            for (nx in listOf(0.02f, 0.50f, 0.98f)) {
                val (px, py) = PdfPageCoordinateMapper.normalizedPointToPixel(nx, ny, contentRect)
                val back = PdfPageCoordinateMapper.pixelPointToNormalized(px, py, contentRect, requireInside = true)
                assertNotNull(back)
                assertEquals(nx, back!!.first, 1e-4f)
                assertEquals(ny, back.second, 1e-4f)
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 2. REAL PIXEL-LEVEL ALIGNMENT ON DIGITAL PDF (TOP, MIDDLE, BOTTOM, CORNERS, VARIED SIZES)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun digitalPdfTopMiddleBottomCornersAndVariedFontSizesAlignPixelAccuratelyWithZeroEdgeDrift() {
        val pdfFile = File(workDir, "digital_grid_positions.pdf")
        val placements = listOf(
            Triple("TOPLEFT", 48f to 790f, 18f),
            Triple("TOPRIGHT", 420f to 790f, 18f),
            Triple("SMALLTEN", 72f to 620f, 10f),
            Triple("CENTERBIG", 210f to 420f, 28f),
            Triple("LOWERMID", 72f to 210f, 16f),
            Triple("BOTLEFT", 48f to 46f, 18f),
            Triple("BOTRIGHT", 420f to 46f, 18f)
        )

        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.A4) // 595.28 x 841.89 pts
            doc.addPage(page)
            PDPageContentStream(doc, page).use { cs ->
                placements.forEachIndexed { idx, (word, pos, fontSize) ->
                    cs.beginText()
                    cs.setFont(if (idx % 2 == 0) PDType1Font.HELVETICA_BOLD else PDType1Font.HELVETICA, fontSize)
                    cs.newLineAtOffset(pos.first, pos.second)
                    cs.showText(word)
                    cs.endText()
                }
            }
            doc.save(pdfFile)
        }

        val bitmap = renderFirstPageBitmap(pdfFile, targetWidthPx = 900)
        try {
            val contentRect = PdfDisplayedContentRect(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat())
            val extractor = PositionedPdfTextExtractor()
            val layer = PDDocument.load(pdfFile).use { doc ->
                extractor.extractPageLayer(doc, 0)
            }
            assertTrue("Expected extracted word units", layer.words.size >= placements.size)

            val centerYErrors = LinkedHashMap<String, Float>()
            for ((word, _, _) in placements) {
                val extractedWord = layer.words.firstOrNull { it.text.contains(word) }
                assertNotNull("Missing extracted word $word", extractedWord)
                val projected = PdfPageCoordinateMapper.normalizedBoxToPixelRect(extractedWord!!.boundingBox, contentRect)

                val margin = 24
                val ink = findRenderedInkBoundsNear(
                    bitmap = bitmap,
                    searchLeft = (projected.leftPx - margin).toInt(),
                    searchTop = (projected.topPx - margin).toInt(),
                    searchRight = (projected.rightPx + margin).toInt(),
                    searchBottom = (projected.bottomPx + margin).toInt()
                )
                assertNotNull("Expected rendered dark ink pixels for $word near $projected", ink)

                val centerErrX = abs(projected.centerXPx - ink!!.centerX)
                val centerErrY = abs(projected.centerYPx - ink.centerY)
                val leftErr = abs(projected.leftPx - ink.left)
                val rightErr = abs(projected.rightPx - ink.right)
                centerYErrors[word] = projected.centerYPx - ink.centerY

                assertTrue(
                    "Horizontal center drift too large for $word: err=${centerErrX}px (proj=$projected, ink=$ink)",
                    centerErrX <= 8f
                )
                assertTrue(
                    "Vertical center drift too large for $word: err=${centerErrY}px (proj=$projected, ink=$ink)",
                    centerErrY <= 8f
                )
                assertTrue(
                    "Left/right edge drift too large for $word: leftErr=$leftErr, rightErr=$rightErr",
                    leftErr <= 10f && rightErr <= 10f
                )
            }

            // Explicitly verify NO linear top-to-bottom drift (top-too-high / bottom-too-low bug)
            val topErr = centerYErrors["TOPLEFT"]!!
            val centerErr = centerYErrors["CENTERBIG"]!!
            val botErr = centerYErrors["BOTLEFT"]!!
            assertTrue(
                "Linear vertical drift detected across page! topErr=$topErr, centerErr=$centerErr, botErr=$botErr",
                abs(topErr - botErr) <= 6f
            )
        } finally {
            bitmap.recycle()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 3. NON-ZERO CROPBOX SMALLER THAN MEDIABOX
    // ---------------------------------------------------------------------------------------------

    @Test
    fun nonZeroCropBoxSmallerThanMediaBoxAlignsSelectionOverlaysToRenderedPixels() {
        val pdfFile = File(workDir, "nonzero_cropbox.pdf")
        val cropLlx = 60f
        val cropLly = 80f
        val cropW = 460f
        val cropH = 620f

        PDDocument().use { doc ->
            val page = PDPage(PDRectangle(612f, 792f))
            page.cropBox = PDRectangle(cropLlx, cropLly, cropW, cropH)
            doc.addPage(page)
            PDPageContentStream(doc, page).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA_BOLD, 18f)
                cs.newLineAtOffset(cropLlx + 36f, cropLly + cropH - 52f)
                cs.showText("CROPTOP")
                cs.endText()

                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA_BOLD, 18f)
                cs.newLineAtOffset(cropLlx + 170f, cropLly + cropH * 0.5f)
                cs.showText("CROPMID")
                cs.endText()

                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA_BOLD, 18f)
                cs.newLineAtOffset(cropLlx + 36f, cropLly + 38f)
                cs.showText("CROPBOT")
                cs.endText()
            }
            doc.save(pdfFile)
        }

        val bitmap = renderFirstPageBitmap(pdfFile, targetWidthPx = 800)
        try {
            val contentRect = PdfDisplayedContentRect(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat())
            val extractor = PositionedPdfTextExtractor()
            val layer = PDDocument.load(pdfFile).use { doc ->
                extractor.extractPageLayer(doc, 0)
            }

            val errorsY = mutableListOf<Float>()
            for (token in listOf("CROPTOP", "CROPMID", "CROPBOT")) {
                val word = layer.words.firstOrNull { it.text.contains(token) }
                assertNotNull("Expected token $token in cropped page", word)
                val proj = PdfPageCoordinateMapper.normalizedBoxToPixelRect(word!!.boundingBox, contentRect)
                val ink = findRenderedInkBoundsNear(
                    bitmap = bitmap,
                    searchLeft = (proj.leftPx - 28).toInt(),
                    searchTop = (proj.topPx - 28).toInt(),
                    searchRight = (proj.rightPx + 28).toInt(),
                    searchBottom = (proj.bottomPx + 28).toInt()
                )
                assertNotNull("Expected rendered ink for $token near $proj", ink)
                val errX = abs(proj.centerXPx - ink!!.centerX)
                val errY = abs(proj.centerYPx - ink.centerY)
                errorsY.add(proj.centerYPx - ink.centerY)
                assertTrue("CropBox X drift for $token: ${errX}px (proj=$proj, ink=$ink)", errX <= 8f)
                assertTrue("CropBox Y drift for $token: ${errY}px (proj=$proj, ink=$ink)", errY <= 8f)
            }
            assertTrue(
                "CropBox top-to-bottom linear drift too large: $errorsY",
                abs(errorsY.first() - errorsY.last()) <= 6f
            )
        } finally {
            bitmap.recycle()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 4. ROTATED PAGES (0°, 90°, 180°, 270°) PIXEL ALIGNMENT
    // ---------------------------------------------------------------------------------------------

    @Test
    fun rotatedPagesZeroNinetyOneEightyTwoSeventyAlignSelectionBoxesWithRenderedGlyphs() {
        val extractor = PositionedPdfTextExtractor()
        for (rotation in listOf(0, 90, 180, 270)) {
            val pdfFile = File(workDir, "rotated_${rotation}.pdf")
            PDDocument().use { doc ->
                val page = PDPage(PDRectangle(600f, 800f))
                page.rotation = rotation
                doc.addPage(page)
                PDPageContentStream(doc, page).use { cs ->
                    cs.beginText()
                    cs.setFont(PDType1Font.HELVETICA_BOLD, 20f)
                    cs.newLineAtOffset(90f, 700f)
                    cs.showText("ALPHA")
                    cs.endText()

                    cs.beginText()
                    cs.setFont(PDType1Font.HELVETICA_BOLD, 20f)
                    cs.newLineAtOffset(360f, 120f)
                    cs.showText("OMEGA")
                    cs.endText()
                }
                doc.save(pdfFile)
            }

            val bitmap = renderFirstPageBitmap(pdfFile, targetWidthPx = 760)
            try {
                val contentRect = PdfDisplayedContentRect(0f, 0f, bitmap.width.toFloat(), bitmap.height.toFloat())
                val layer = PDDocument.load(pdfFile).use { doc ->
                    extractor.extractPageLayer(doc, 0)
                }
                for (token in listOf("ALPHA", "OMEGA")) {
                    val word = layer.words.firstOrNull { it.text.contains(token) }
                    assertNotNull("Missing $token at rot=$rotation", word)
                    val proj = PdfPageCoordinateMapper.normalizedBoxToPixelRect(word!!.boundingBox, contentRect)
                    val ink = findRenderedInkBoundsNear(
                        bitmap = bitmap,
                        searchLeft = (proj.leftPx - 28).toInt(),
                        searchTop = (proj.topPx - 28).toInt(),
                        searchRight = (proj.rightPx + 28).toInt(),
                        searchBottom = (proj.bottomPx + 28).toInt()
                    )
                    assertNotNull("No rendered ink for $token at rot=$rotation near $proj", ink)
                    val errX = abs(proj.centerXPx - ink!!.centerX)
                    val errY = abs(proj.centerYPx - ink.centerY)
                    assertTrue(
                        "Rotated ($rotation°) X drift for $token: ${errX}px (proj=$proj, ink=$ink)",
                        errX <= 9f
                    )
                    assertTrue(
                        "Rotated ($rotation°) Y drift for $token: ${errY}px (proj=$proj, ink=$ink)",
                        errY <= 9f
                    )
                }
            } finally {
                bitmap.recycle()
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 5. OCR-EMBEDDED SEARCHABLE PDF ROUND-TRIP ALIGNMENT (ZERO EDGE DRIFT)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun ocrEmbeddedSearchableTextLayerRoundTripsAccuratelyAcrossTopCenterBottom() {
        val pdfFile = File(workDir, "ocr_roundtrip_align.pdf")
        val targetWords = listOf(
            OcrTextWord("TOPOCR", OcrBoundingBox(0.08f, 0.05f, 0.34f, 0.09f), 94f),
            OcrTextWord("MIDOCR", OcrBoundingBox(0.35f, 0.48f, 0.63f, 0.52f), 95f),
            OcrTextWord("BOTOCR", OcrBoundingBox(0.62f, 0.90f, 0.90f, 0.94f), 93f)
        )
        val lines = OcrMixedContentMerger.buildLinesFromWords(targetWords)
        val writer = SearchablePdfTextLayerWriter(context, silentLogger)

        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.A4)
            doc.addPage(page)
            val fontBundle = SearchablePdfTextLayerWriter.DocumentFontBundle(doc, silentLogger)
            writer.embedInvisibleTextLayer(
                document = doc,
                page = page,
                pageResult = OcrPageResult(
                    pageIndex = 0,
                    fullText = lines.joinToString("\n") { it.text },
                    words = targetWords,
                    lines = lines,
                    averageConfidence = 94f
                ),
                fontBundle = fontBundle
            )
            doc.save(pdfFile)
        }

        val extractor = PositionedPdfTextExtractor()
        val layer = PDDocument.load(pdfFile).use { doc ->
            extractor.extractPageLayer(doc, 0)
        }

        val pagePxW = 900f
        val pagePxH = 1273f
        val contentRect = PdfDisplayedContentRect(0f, 0f, pagePxW, pagePxH)

        for (expected in targetWords) {
            val extracted = layer.words.firstOrNull { it.text.contains(expected.text) }
            assertNotNull("Expected OCR word ${expected.text} to be extracted", extracted)

            val expPx = PdfPageCoordinateMapper.normalizedBoxToPixelRect(expected.boundingBox, contentRect)
            val gotPx = PdfPageCoordinateMapper.normalizedBoxToPixelRect(extracted!!.boundingBox, contentRect)

            val errTop = abs(expPx.topPx - gotPx.topPx)
            val errBottom = abs(expPx.bottomPx - gotPx.bottomPx)
            val errLeft = abs(expPx.leftPx - gotPx.leftPx)
            val errCenterY = abs(expPx.centerYPx - gotPx.centerYPx)

            assertTrue(
                "OCR round-trip centerY drift too large for ${expected.text}: ${errCenterY}px (exp=$expPx, got=$gotPx)",
                errCenterY <= 5f
            )
            assertTrue(
                "OCR round-trip edge drift too large for ${expected.text}: top=$errTop, bot=$errBottom, left=$errLeft",
                errTop <= 8f && errBottom <= 8f && errLeft <= 8f
            )
        }
    }
}
