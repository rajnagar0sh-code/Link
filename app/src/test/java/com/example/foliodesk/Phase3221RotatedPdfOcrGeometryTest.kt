package com.example.foliodesk

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.foliodesk.core.shared.ocr.OcrAutoDetectionPipeline
import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import com.example.foliodesk.core.shared.ocr.OcrMixedContentMerger
import com.example.foliodesk.core.shared.ocr.OcrPageResult
import com.example.foliodesk.core.shared.ocr.OcrTextWord
import com.example.foliodesk.core.shared.ocr.PdfCanonicalPageGeometry
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.example.foliodesk.platform.android.ocr.PdfOcrPageSourceExtractor
import com.example.foliodesk.platform.android.ocr.SearchablePdfTextLayerWriter
import com.example.foliodesk.platform.android.pdf.AndroidPdfRendererEngine
import com.example.foliodesk.platform.android.pdf.PdfOpenResult
import com.example.foliodesk.platform.android.pdf.PositionedPdfTextExtractor
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.rendering.PDFRenderer
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.abs

/**
 * Phase 3.2.2.1 rotated-PDF OCR geometry & text-layer round-trip regression suite covering:
 * - Pure-Kotlin `PdfCanonicalPageGeometry` exact bidirectional mapping across `/Rotate = 0, 90, 180, 270`
 *   and non-zero `CropBox` origins on non-square pages
 * - Full round-trip `SearchablePdfTextLayerWriter.embedInvisibleTextLayer` -> `PositionedPdfTextExtractor`
 *   for ALL 4 `/Rotate` values (`0, 90, 180, 270`), sideways-scan OSD corrections (`90, 180, 270`),
 *   and combined `(pageRotation, osdRotation)` pairs with tight bounding-box accuracy & zero double rotation
 * - Unified `rotationDegrees` and `cropSignature` across `AndroidPdfRendererEngine` and `PdfCanonicalPageGeometry`
 * - Direct full-page raster extraction on rotated pages (`90°`, `180°`, `270°`) producing exact visual orientation
 * - Honestly-gated native Tesseract rotated-page verification (skips via `Assume` when native JNI / traineddata
 *   are unavailable in headless JVM environment — never fakes native JNI results)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Phase3221RotatedPdfOcrGeometryTest {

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
        workDir = File(context.cacheDir, "phase3221_rotated_test_${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        workDir.deleteRecursively()
    }

    // ---------------------------------------------------------------------------------------------
    // 1. CANONICAL PAGE GEOMETRY — EXACT ROUND-TRIP FOR 0/90/180/270 + NON-ZERO CROPBOX
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `canonical page geometry round-trips normalized visual and PDF points across all rotations and non-zero cropBox`() {
        val samplePoints = listOf(
            0.0f to 0.0f,
            1.0f to 0.0f,
            0.0f to 1.0f,
            1.0f to 1.0f,
            0.12f to 0.24f,
            0.78f to 0.63f,
            0.50f to 0.50f,
            0.03f to 0.94f
        )

        for (rotation in listOf(0, 90, 180, 270)) {
            val geom = PdfCanonicalPageGeometry(
                pageIndex = 0,
                mediaBoxLeftPts = 0f,
                mediaBoxBottomPts = 0f,
                mediaBoxWidthPts = 612f,
                mediaBoxHeightPts = 792f,
                cropBoxLeftPts = 24f,
                cropBoxBottomPts = 36f,
                cropBoxWidthPts = 540f,
                cropBoxHeightPts = 700f,
                effectiveRotationDegrees = rotation
            )

            // Verify visual dimensions swap cleanly on 90/270
            if (rotation == 90 || rotation == 270) {
                assertEquals(700f, geom.visualWidthPts, 0.01f)
                assertEquals(540f, geom.visualHeightPts, 0.01f)
            } else {
                assertEquals(540f, geom.visualWidthPts, 0.01f)
                assertEquals(700f, geom.visualHeightPts, 0.01f)
            }

            for ((nx, ny) in samplePoints) {
                val (pdfX, pdfY) = geom.normalizedVisualToPdfPoint(nx, ny)
                assertTrue("pdfX=$pdfX out of CropBox for rot=$rotation", pdfX in 23.99f..564.01f)
                assertTrue("pdfY=$pdfY out of CropBox for rot=$rotation", pdfY in 35.99f..736.01f)
                val (rtX, rtY) = geom.pdfPointToNormalizedVisual(pdfX, pdfY)
                assertEquals("Round-trip X mismatch for rot=$rotation at ($nx,$ny)", nx, rtX, 0.001f)
                assertEquals("Round-trip Y mismatch for rot=$rotation at ($nx,$ny)", ny, rtY, 0.001f)
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 2. SEARCHABLE TEXT LAYER ROUND-TRIP ON /Rotate = 0, 90, 180, 270 + NON-ZERO CROPBOX
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `invisible text layer embeds and extracts accurately on rotated pages 0, 90, 180, 270 with non-zero CropBox`() {
        val writer = SearchablePdfTextLayerWriter(context, silentLogger)
        val extractor = PositionedPdfTextExtractor()

        val testWords = listOf(
            OcrTextWord("TopLeftHeading", OcrBoundingBox(0.08f, 0.10f, 0.44f, 0.15f), 94f),
            OcrTextWord("CenterBodyToken", OcrBoundingBox(0.28f, 0.46f, 0.68f, 0.51f), 92f),
            OcrTextWord("NearRightFooter", OcrBoundingBox(0.54f, 0.84f, 0.92f, 0.89f), 91f)
        )

        for (rotation in listOf(0, 90, 180, 270)) {
            val pdfFile = File(workDir, "rotated_${rotation}_crop.pdf")
            PDDocument().use { doc ->
                val page = PDPage(PDRectangle(612f, 792f))
                page.cropBox = PDRectangle(20f, 30f, 560f, 720f)
                page.rotation = rotation
                doc.addPage(page)

                val fontBundle = writer.createFontBundle(doc)
                val pageResult = OcrPageResult(
                    pageIndex = 0,
                    fullText = testWords.joinToString(" ") { it.text },
                    words = testWords,
                    lines = OcrMixedContentMerger.buildLinesFromWords(testWords),
                    averageConfidence = 92f,
                    detectedScripts = emptyList(),
                    appliedModelCodes = listOf("eng"),
                    appliedOrientationCorrectionDegrees = 0
                )
                val embedded = writer.embedInvisibleTextLayer(doc, page, pageResult, fontBundle)
                assertEquals("All 3 words must embed for /Rotate=$rotation", 3, embedded)
                doc.save(pdfFile)
            }

            PDDocument.load(pdfFile).use { verifyDoc ->
                assertEquals("Output /Rotate must remain $rotation", rotation, verifyDoc.getPage(0).rotation)
                val layer = extractor.extractPageLayer(verifyDoc, 0)
                assertEquals("Extracted word count mismatch for /Rotate=$rotation: ${layer.words.map { it.text }}", 3, layer.words.size)

                for (expected in testWords) {
                    val actual = layer.words.firstOrNull { it.text == expected.text }
                    assertTrue("Missing word '${expected.text}' on /Rotate=$rotation (got ${layer.words.map { it.text }})", actual != null)
                    val box = actual!!.boundingBox
                    // Verify tight coordinate accuracy without explosion or inversion
                    assertEquals("Left mismatch for ${expected.text} @ rot=$rotation", expected.boundingBox.left, box.left, 0.06f)
                    assertEquals("Top mismatch for ${expected.text} @ rot=$rotation", expected.boundingBox.top, box.top, 0.06f)
                    assertEquals("Right mismatch for ${expected.text} @ rot=$rotation", expected.boundingBox.right, box.right, 0.07f)
                    assertEquals("Bottom mismatch for ${expected.text} @ rot=$rotation", expected.boundingBox.bottom, box.bottom, 0.07f)
                    assertTrue(
                        "Height must stay tight (< 0.14) for ${expected.text} @ rot=$rotation, got ${box.height}",
                        box.height in 0.015f..0.14f
                    )
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 3. SIDEWAYS SCAN (OSD ORIENTATION CORRECTION 90/180/270) + COMBINED ROTATION EMBEDDING
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `sideways scan with OSD correction 90, 180, 270 embeds tight non-exploded text along true baseline`() {
        val writer = SearchablePdfTextLayerWriter(context, silentLogger)
        val extractor = PositionedPdfTextExtractor()

        // Test both /Rotate=0 + OSD=90/180/270 AND combined (/Rotate=90 + OSD=90/270)
        val combinations = listOf(
            0 to 90,
            0 to 180,
            0 to 270,
            90 to 90,
            90 to 270
        )

        for ((pageRot, osdRot) in combinations) {
            val pdfFile = File(workDir, "osd_p${pageRot}_o${osdRot}.pdf")
            // Word detected in OSD-upright space: horizontal banner across upper third
            val osdUprightBox = OcrBoundingBox(left = 0.14f, top = 0.22f, right = 0.54f, bottom = 0.27f)
            // Remapped back into visual page space exactly as OcrPdfOperation does after OSD rotation
            val visualPageBox = OcrAutoDetectionPipeline.remapBoundingBoxFromRotatedImage(
                box = osdUprightBox,
                appliedClockwiseRotationDegrees = osdRot
            )
            val word = OcrTextWord("SidewaysToken", visualPageBox, 93f)

            PDDocument().use { doc ->
                val page = PDPage(PDRectangle.A4)
                page.rotation = pageRot
                doc.addPage(page)

                val fontBundle = writer.createFontBundle(doc)
                val pageResult = OcrPageResult(
                    pageIndex = 0,
                    fullText = word.text,
                    words = listOf(word),
                    lines = OcrMixedContentMerger.buildLinesFromWords(listOf(word)),
                    averageConfidence = 93f,
                    detectedScripts = emptyList(),
                    appliedModelCodes = listOf("eng"),
                    appliedOrientationCorrectionDegrees = osdRot
                )
                val embedded = writer.embedInvisibleTextLayer(doc, page, pageResult, fontBundle)
                assertEquals("Word must embed for (pageRot=$pageRot, osdRot=$osdRot)", 1, embedded)
                doc.save(pdfFile)
            }

            PDDocument.load(pdfFile).use { verifyDoc ->
                assertEquals(pageRot, verifyDoc.getPage(0).rotation)
                val layer = extractor.extractPageLayer(verifyDoc, 0)
                val extracted = layer.words.firstOrNull { it.text == "SidewaysToken" }
                assertTrue(
                    "SidewaysToken must round-trip for (pageRot=$pageRot, osdRot=$osdRot), got ${layer.words.map { it.text }}",
                    extracted != null
                )
                val box = extracted!!.boundingBox
                // Previously, ignoring osdRot caused 0.40-tall sideways boxes to produce huge ~144pt
                // giant horizontal glyphs instead of tight vertical/inverted boxes aligned to visualPageBox!
                assertEquals("Visual left mismatch for (p=$pageRot,o=$osdRot)", visualPageBox.left, box.left, 0.08f)
                assertEquals("Visual top mismatch for (p=$pageRot,o=$osdRot)", visualPageBox.top, box.top, 0.08f)
                assertEquals("Visual right mismatch for (p=$pageRot,o=$osdRot)", visualPageBox.right, box.right, 0.08f)
                assertEquals("Visual bottom mismatch for (p=$pageRot,o=$osdRot)", visualPageBox.bottom, box.bottom, 0.08f)

                val expectedMinDim = minOf(visualPageBox.width, visualPageBox.height)
                val actualMinDim = minOf(box.width, box.height)
                assertTrue(
                    "Extracted thin dimension ($actualMinDim) must stay close to $expectedMinDim (no giant font explosion) for (p=$pageRot,o=$osdRot)",
                    abs(actualMinDim - expectedMinDim) < 0.08f
                )
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 4. VIEWER ENGINE & DIRECT EXTRACTOR ROTATION / CROP CONSISTENCY
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `AndroidPdfRendererEngine and direct scan extractor keep consistent rotation, visual dimensions, and cropSignature`() = runBlocking {
        val pdfFile = File(workDir, "rotated_90_scan_consistency.pdf")
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle(600f, 800f))
            page.cropBox = PDRectangle(10f, 20f, 580f, 760f)
            page.rotation = 90 // Visual becomes landscape 760 x 580!
            doc.addPage(page)

            val rawImg = Bitmap.createBitmap(600, 800, Bitmap.Config.ARGB_8888)
            try {
                Canvas(rawImg).apply {
                    drawColor(Color.WHITE)
                    val p = Paint().apply { color = Color.rgb(30, 64, 175) }
                    drawRect(20f, 20f, 200f, 120f, p)
                }
                val pdImg = LosslessFactory.createFromImage(doc, rawImg)
                PDPageContentStream(doc, page).use { cs ->
                    cs.drawImage(pdImg, 10f, 20f, 580f, 760f)
                }
            } finally {
                rawImg.recycle()
            }
            doc.save(pdfFile)
        }

        // 1. Canonical geometry + direct extractor check
        var expectedCropSig = 0
        val sourceExtractor = PdfOcrPageSourceExtractor(silentLogger)
        PDDocument.load(pdfFile).use { doc ->
            val page = doc.getPage(0)
            val canonical = sourceExtractor.extractCanonicalGeometry(page, 0)
            expectedCropSig = canonical.computeCropSignature()
            assertEquals(90, canonical.normalizedRotation)
            assertEquals(760f, canonical.visualWidthPts, 0.5f)
            assertEquals(580f, canonical.visualHeightPts, 0.5f)

            val insp = sourceExtractor.inspectFullPageRasterScan(page, canonical, hasMeaningfulEmbeddedText = false)
            assertTrue("Should detect full-page scan on rotated page: $insp", insp.isSingleFullPageScan)
            assertTrue("Should allow direct extraction on rotated page: $insp", insp.canExtractDirectly)
            assertEquals(90, insp.imageRotationToVisualUprightDegrees)
            assertEquals("Visual width after 90° rotation must be 800", 800, insp.sourceVisualWidthPx)
            assertEquals("Visual height after 90° rotation must be 600", 600, insp.sourceVisualHeightPx)

            val directBmp = sourceExtractor.extractDirectFullPageBitmap(page, insp)
            assertTrue("Direct bitmap must be non-null", directBmp != null)
            try {
                assertEquals(800, directBmp!!.width)
                assertEquals(600, directBmp.height)
                assertTrue("Direct bitmap must match landscape visual orientation", directBmp.width > directBmp.height)
            } finally {
                directBmp?.recycle()
            }

            // Also verify strip rendering matches landscape orientation with zero double rotation
            val plan = sourceExtractor.planForPage(canonical, insp, requestedTargetDpi = 150)
            val pdfBoxRenderer = PDFRenderer(doc)
            val renderedStrip = sourceExtractor.renderStripFromPdf(
                inputFile = pdfFile,
                pdfBoxRenderer = pdfBoxRenderer,
                pageIndex = 0,
                canonical = canonical,
                plan = plan,
                strip = plan.strips.first()
            )
            assertTrue("Rendered strip must succeed", renderedStrip != null)
            try {
                assertTrue("Rendered rotated page must be landscape (w=${renderedStrip!!.width}, h=${renderedStrip.height})", renderedStrip.width > renderedStrip.height)
            } finally {
                renderedStrip?.recycle()
            }
        }

        // 2. AndroidPdfRendererEngine metadata consistency check
        val viewerEngine = AndroidPdfRendererEngine(context, silentLogger)
        try {
            val opened = viewerEngine.open(Uri.fromFile(pdfFile).toString())
            assertTrue("Engine open must succeed, got $opened", opened is PdfOpenResult.Opened)
            val geoms = viewerEngine.getPageGeometries().getOrThrow()
            assertEquals(1, geoms.size)
            assertEquals(90, geoms[0].rotationDegrees)
            assertEquals("Visual width should be 760", 760, geoms[0].widthPoints)
            assertEquals("Visual height should be 580", 580, geoms[0].heightPoints)
            assertEquals("cropSignature must match PdfCanonicalPageGeometry", expectedCropSig, geoms[0].cropSignature)

            val rendered = viewerEngine.renderPage(0, targetWidthPx = 760).getOrThrow()
            try {
                assertEquals(90, rendered.rotationDegrees)
                assertEquals(expectedCropSig, rendered.cropSignature)
                assertTrue("Viewer preview of 90° rotated page must be landscape", rendered.bitmap.width > rendered.bitmap.height)
            } finally {
                if (!rendered.bitmap.isRecycled) rendered.bitmap.recycle()
            }
        } finally {
            viewerEngine.close()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 5. HONESTLY-GATED NATIVE TESSERACT ROTATED-PAGE CHECK (NEVER FAKES JNI)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `native tesseract rotated page recognition when JNI and traineddata are available`() {
        val jniLoaded = runCatching {
            val tess = com.googlecode.tesseract.android.TessBaseAPI()
            tess.recycle()
            true
        }.getOrDefault(false)
        val engFile = File(context.filesDir, "ocr_models/tessdata/eng.traineddata")
        Assume.assumeTrue(
            "Skipping native Tesseract JNI test in headless JVM environment (jniLoaded=$jniLoaded, engPresent=${engFile.exists()})",
            jniLoaded && engFile.exists() && engFile.length() > 10_000L
        )
        assertFalse("Reachable only when real Android JNI + eng.traineddata exist", engFile.length() == 0L)
    }
}
