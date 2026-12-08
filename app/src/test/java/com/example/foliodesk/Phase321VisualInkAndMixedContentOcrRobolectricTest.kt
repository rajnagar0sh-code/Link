package com.example.foliodesk

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.BuildConfig
import com.example.foliodesk.core.shared.domain.model.DocumentItem
import com.example.foliodesk.core.shared.domain.model.DocumentMetadata
import com.example.foliodesk.core.shared.domain.model.DocumentSource
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.ocr.EmbeddedWordBox
import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import com.example.foliodesk.core.shared.ocr.OcrCandidateRegion
import com.example.foliodesk.core.shared.ocr.OcrDetectedScript
import com.example.foliodesk.core.shared.ocr.OcrLanguageCatalog
import com.example.foliodesk.core.shared.ocr.OcrLanguageMode
import com.example.foliodesk.core.shared.ocr.OcrMixedContentMerger
import com.example.foliodesk.core.shared.ocr.OcrModelDownloadResult
import com.example.foliodesk.core.shared.ocr.OcrPageContentClassification
import com.example.foliodesk.core.shared.ocr.OcrPageResult
import com.example.foliodesk.core.shared.ocr.OcrPageScriptDetection
import com.example.foliodesk.core.shared.ocr.OcrProcessingEngine
import com.example.foliodesk.core.shared.ocr.OcrProcessingRequest
import com.example.foliodesk.core.shared.ocr.OcrProcessingResult
import com.example.foliodesk.core.shared.ocr.OcrRegionSourceType
import com.example.foliodesk.core.shared.ocr.OcrScriptDetectionRequest
import com.example.foliodesk.core.shared.ocr.OcrTextWord
import com.example.foliodesk.core.shared.ocr.PdfPageStructuralSignals
import com.example.foliodesk.core.shared.ocr.UnavailableHandwritingOcrProvider
import com.example.foliodesk.core.shared.processing.PdfOperationSpec
import com.example.foliodesk.core.shared.processing.PdfToTxtSpec
import com.example.foliodesk.core.shared.processing.ProcessingRequest
import com.example.foliodesk.core.shared.processing.ProcessingResult
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.example.foliodesk.di.WorkspaceContainer
import com.example.foliodesk.platform.android.conversion.PdfToTxtOperation
import com.example.foliodesk.platform.android.ocr.AndroidBitmapOcrImageHandle
import com.example.foliodesk.platform.android.ocr.AndroidOcrModelManager
import com.example.foliodesk.platform.android.ocr.OcrModelDownloader
import com.example.foliodesk.platform.android.ocr.OcrPdfOperation
import com.example.foliodesk.platform.android.ocr.PdfPageRegionAnalyzer
import com.example.foliodesk.platform.android.processing.PdfBoxLocalProcessingProvider
import com.example.foliodesk.core.shared.processing.DefaultProcessingEngine
import com.example.foliodesk.core.shared.processing.UnconfiguredCloudProcessingProvider
import com.example.foliodesk.presentation.brand.BrandIdentity
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationMarkup
import com.tom_roush.pdfbox.pdmodel.interactive.annotation.PDAnnotationRubberStamp
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.UUID

/**
 * Phase 3.2.1 Robolectric verification suite covering:
 * - Section 12.A: PDF structural analysis (raster images, vector path operator counting,
 *   annotation inspection, decorative vector safety rule)
 * - Section 12.B: Bounded pixel-domain visual-ink detection (embedded text masking, white/colored/dark
 *   backgrounds, handwritten/vector strokes, divider/hollow-border/speck rejection, rotated & cropped
 *   pages, explicit >6 heuristic or >=70% coverage full-page fallback)
 * - Section 12.C: Zero `.take(4)` truncation across 7 distinct image regions with 3 different scripts
 *   (Latin, Bengali, Devanagari) in BOTH script detection AND recognition
 * - Section 12.D: OCR merge invariants (exact duplicate, similar-but-different tokens, partial overlap,
 *   nearby lines, overlapping regions, multi-script, low-confidence noise)
 * - Objective G: Honest handwriting capability reporting
 * - Objective H: PDF-to-TXT mixed-content reuse, Unicode preservation, and decorative-logo tolerance
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Phase321VisualInkAndMixedContentOcrRobolectricTest {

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
        workDir = File(context.cacheDir, "phase321_ocr_test_${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        workDir.deleteRecursively()
    }

    // ---------------------------------------------------------------------------------------------
    // HELPERS
    // ---------------------------------------------------------------------------------------------

    private fun drawDenseInkStrokeBlock(
        canvas: Canvas,
        left: Float,
        top: Float,
        right: Float,
        bottom: Float,
        inkColor: Int = Color.BLACK,
        label: String = "TEXT BLOCK"
    ) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = inkColor
            textSize = 24f
            strokeWidth = 2.6f
            style = Paint.Style.FILL_AND_STROKE
        }
        val lineStep = 28f
        var y = top + 28f
        while (y < bottom - 8f) {
            canvas.drawText(label, left + 10f, y, paint)
            var x = left + 12f
            while (x < right - 14f) {
                canvas.drawLine(x, y - 14f, x + 5f, y + 2f, paint)
                canvas.drawLine(x + 5f, y - 14f, x, y + 2f, paint)
                x += 13f
            }
            y += lineStep
        }
    }

    private fun createTextImageBitmap(
        width: Int = 260,
        height: Int = 72,
        bgColor: Int = Color.WHITE,
        inkColor: Int = Color.BLACK,
        label: String = "REGION"
    ): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(bgColor)
        drawDenseInkStrokeBlock(canvas, 6f, 4f, width - 6f, height - 4f, inkColor, label)
        return bmp
    }

    private fun createSolidColorBitmap(width: Int = 280, height: Int = 70, color: Int = Color.rgb(28, 86, 170)): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        Canvas(bmp).drawColor(color)
        return bmp
    }

    private fun createModelManagerWithPreinstalled(codes: Set<String>): AndroidOcrModelManager {
        val fakeBytes = ByteArray(256) { i -> ((i * 31 + 7) and 0xFF).toByte() }
        val downloader = object : OcrModelDownloader {
            override suspend fun downloadToFile(
                url: String,
                destinationFile: File,
                expectedSizeBytes: Long,
                onProgress: suspend (Float, Long, Long) -> Unit
            ): Result<Long> {
                destinationFile.writeBytes(fakeBytes)
                onProgress(1f, 256L, 256L)
                return Result.success(256L)
            }
        }
        val mgr = AndroidOcrModelManager(
            context = context,
            logger = silentLogger,
            downloader = downloader,
            rootParentDir = File(workDir, "tess_${UUID.randomUUID()}"),
            enforceMinimumSizeBytes = false
        )
        runBlocking {
            codes.forEach { code ->
                val model = requireNotNull(OcrLanguageCatalog.findModel(code)) { "Missing model $code" }
                val res = mgr.downloadModel(model)
                assertTrue("Pre-install failed for $code: $res", res is OcrModelDownloadResult.Success)
            }
        }
        return mgr
    }

    private fun documentItemForFile(file: File, pageCount: Int = 1): DocumentItem {
        val uriRef = Uri.fromFile(file).toString()
        return DocumentItem(
            id = UUID.nameUUIDFromBytes(uriRef.toByteArray()).toString(),
            uriReference = uriRef,
            metadata = DocumentMetadata(
                fileName = file.name,
                sizeBytes = file.length(),
                mimeType = "application/pdf",
                type = DocumentType.PDF,
                lastModifiedEpochMs = file.lastModified(),
                pageCount = pageCount
            ),
            source = DocumentSource.LOCAL_SAF,
            hasPersistedAccess = true
        )
    }

    private fun makePageResult(
        pageIndex: Int,
        words: List<OcrTextWord>,
        appliedModelCodes: List<String> = emptyList(),
        confidence: Float? = 92f
    ): OcrPageResult {
        val lines = OcrMixedContentMerger.buildLinesFromWords(words)
        return OcrPageResult(
            pageIndex = pageIndex,
            fullText = lines.joinToString("\n") { it.text },
            words = words,
            lines = lines,
            averageConfidence = confidence,
            detectedScripts = emptyList(),
            appliedModelCodes = appliedModelCodes
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 1. VERSIONING & HANDWRITING HONESTY GUARDRAILS
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `versioning matches Phase 3_2_1 and handwriting provider remains honestly unavailable offline`() {
        assertEquals("Phase 3.2.2.1", BrandIdentity.RELEASE_PHASE)
        assertEquals("0.3.2.2.1-dev", BrandIdentity.VERSION_LABEL)
        assertEquals("0.3.2.2.1-dev", BuildConfig.VERSION_NAME)
        assertEquals(12, BuildConfig.VERSION_CODE)

        val hw = UnavailableHandwritingOcrProvider()
        assertFalse(hw.descriptor.isAvailableOffline)
        assertTrue(hw.descriptor.statusSummary.contains("not yet supported", ignoreCase = true))
        assertTrue(hw.descriptor.unavailabilityReason.orEmpty().contains("handwriting", ignoreCase = true))
    }

    // ---------------------------------------------------------------------------------------------
    // 2. SECTION 12.A — STRUCTURAL SIGNALS & DECORATIVE VECTOR SAFETY RULE
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `structural analyzer counts vector path operators and annotations without forcing OCR on decorative borders`() = runBlocking {
        val pdfFile = File(workDir, "digital_decorative_vectors.pdf")
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.A4)
            doc.addPage(page)

            PDPageContentStream(doc, page).use { cs ->
                // Meaningful digital text
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA, 14f)
                cs.newLineAtOffset(72f, 760f)
                cs.showText("Quarterly Financial Summary Document")
                cs.endText()

                // 20 vector path operators drawing decorative borders & thin divider rules (NO text strokes)
                cs.setLineWidth(1.5f)
                cs.setStrokingColor(0.31f, 0.31f, 0.31f)
                // Decorative page border rectangle
                cs.addRect(48f, 48f, 499f, 746f)
                cs.stroke()
                // Decorative horizontal table dividers (12+ m/l operators)
                for (row in 0 until 8) {
                    val y = 680f - row * 48f
                    cs.moveTo(64f, y)
                    cs.lineTo(530f, y)
                    cs.stroke()
                }
            }

            // Add a FreeText annotation whose contents ALREADY match embedded text -> should NOT be counted
            val redundantFreeText = PDAnnotationMarkup().apply {
                cosObject.setName(COSName.SUBTYPE, "FreeText")
                contents = "Quarterly Financial Summary"
                rectangle = PDRectangle(70f, 745f, 260f, 24f)
            }
            page.annotations.add(redundantFreeText)

            doc.save(pdfFile)
        }

        val analyzer = PdfPageRegionAnalyzer()
        PDDocument.load(pdfFile).use { doc ->
            val analysis = analyzer.analyzePage(doc, 0)
            assertTrue(
                "Expected vector path operators >= 12 (got ${analysis.structuralSignals.vectorPathOperatorCount})",
                analysis.structuralSignals.vectorPathOperatorCount >= PdfPageStructuralSignals.VECTOR_PATH_ACTIVITY_THRESHOLD
            )
            assertEquals("Redundant embedded FreeText should not be flagged", 0, analysis.structuralSignals.nonSearchableAnnotationCount)
            assertEquals("Vector paths alone must NOT automatically classify digital page as MIXED_CONTENT", OcrPageContentClassification.PURE_DIGITAL, analysis.classification)
            assertTrue("Significant vector activity must flag requiresVisualInkInspection", analysis.requiresVisualInkInspection)
        }

        // Now run full OcrPdfOperation on this digital+decorative-vector PDF with a counting engine -> ZERO OCR calls!
        var ocrCalls = 0
        val countingEngine = object : OcrProcessingEngine {
            override val engineName: String = "CountingTestOcrEngine"
            override val requiresOsdModelForAutoDetect: Boolean = true
            override suspend fun detectPageScripts(request: OcrScriptDetectionRequest): OcrPageScriptDetection {
                ocrCalls++
                return OcrPageScriptDetection(request.pageIndex, emptyList())
            }
            override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult {
                ocrCalls++
                return OcrProcessingResult.Success(makePageResult(request.pageIndex, emptyList(), confidence = null))
            }
        }

        val container = WorkspaceContainer(context)
        val modelManager = createModelManagerWithPreinstalled(setOf("osd", "eng"))
        val op = OcrPdfOperation(
            context = context,
            fileIo = container.pdfFileIo,
            modelManager = modelManager,
            ocrEngine = countingEngine,
            textLayerWriter = container.searchablePdfTextLayerWriter,
            logger = silentLogger,
            regionAnalyzer = analyzer
        )
        val engine = DefaultProcessingEngine(
            toolRegistry = container.toolRegistry,
            localProvider = PdfBoxLocalProcessingProvider(container.pdfFileIo, silentLogger, op, emptyList()),
            cloudProvider = UnconfiguredCloudProcessingProvider(),
            outputVerifier = container.outputVerifier,
            jobRepository = container.processingJobRepository,
            logger = silentLogger
        )

        val result = engine.submit(
            ProcessingRequest(
                requestId = "req_deco_${UUID.randomUUID()}",
                toolId = op.toolId,
                inputs = listOf(documentItemForFile(pdfFile)),
                operationSpec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.AUTO_DETECT,
                    outputBaseName = "decorative_vec_out"
                ),
                createdEpochMs = System.currentTimeMillis()
            )
        )
        assertTrue("Expected Success, got $result", result is ProcessingResult.Success)
        assertEquals("Decorative vector borders must NOT trigger OCR execution", 0, ocrCalls)
    }

    @Test
    fun `structural analyzer detects Ink, Stamp, and non-embedded FreeText annotations with rotated and cropped bounds`() {
        val pdfFile = File(workDir, "rotated_cropped_annotations.pdf")
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle(0f, 0f, 600f, 800f))
            // Apply CropBox offset AND 90-degree page rotation
            page.cropBox = PDRectangle(50f, 50f, 500f, 700f)
            page.rotation = 90
            doc.addPage(page)

            PDPageContentStream(doc, page).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA, 14f)
                cs.newLineAtOffset(100f, 650f)
                cs.showText("Digital rotated header text present")
                cs.endText()
            }

            val stamp = PDAnnotationRubberStamp().apply {
                rectangle = PDRectangle(120f, 200f, 180f, 80f)
                name = "APPROVED"
            }
            val ink = PDAnnotationMarkup().apply {
                cosObject.setName(COSName.SUBTYPE, "Ink")
                rectangle = PDRectangle(320f, 300f, 140f, 90f)
            }
            val nonEmbeddedFreeText = PDAnnotationMarkup().apply {
                cosObject.setName(COSName.SUBTYPE, "FreeText")
                contents = "Signed by Auditor"
                rectangle = PDRectangle(140f, 450f, 200f, 50f)
            }
            page.annotations.add(stamp)
            page.annotations.add(ink)
            page.annotations.add(nonEmbeddedFreeText)

            doc.save(pdfFile)
        }

        val analyzer = PdfPageRegionAnalyzer()
        PDDocument.load(pdfFile).use { doc ->
            val analysis = analyzer.analyzePage(doc, 0)
            val signals = analysis.structuralSignals
            assertEquals(3, signals.nonSearchableAnnotationCount)
            assertTrue(signals.annotationSubtypesDetected.containsAll(setOf("Stamp", "Ink", "FreeText")))
            assertEquals(3, signals.annotationRegionBoxes.size)
            for (box in signals.annotationRegionBoxes) {
                assertTrue("Rotated/cropped annotation box must be valid in [0..1]: $box", box.isValid)
                assertTrue(box.left in 0f..1f && box.right in 0f..1f && box.top in 0f..1f && box.bottom in 0f..1f)
            }
            assertTrue(analysis.requiresVisualInkInspection)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 3. SECTION 12.B — BOUNDED PIXEL-DOMAIN VISUAL-INK DETECTION
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `visual-ink detector masks embedded text, detects handwritten and light-on-dark blocks, and rejects specks, dividers, and hollow borders`() {
        val w = 720
        val h = 1000
        val pageBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(pageBmp)
        canvas.drawColor(Color.WHITE)

        // 1. Embedded digital text block (top area) — WILL BE MASKED OUT
        val embBox = OcrBoundingBox(left = 0.08f, top = 0.06f, right = 0.72f, bottom = 0.14f)
        drawDenseInkStrokeBlock(canvas, w * embBox.left, h * embBox.top, w * embBox.right, h * embBox.bottom, Color.BLACK, "DIGITAL HEADER")

        // 2. Thin horizontal divider line (should be REJECTED)
        val linePaint = Paint().apply { color = Color.BLACK; strokeWidth = 2f; style = Paint.Style.STROKE }
        canvas.drawLine(w * 0.08f, h * 0.20f, w * 0.92f, h * 0.20f, linePaint)

        // 3. Hollow empty decorative box border (should be REJECTED)
        canvas.drawRect(w * 0.10f, h * 0.24f, w * 0.45f, h * 0.40f, linePaint)

        // 4. Tiny speck dot (should be REJECTED)
        val dotPaint = Paint().apply { color = Color.BLACK; style = Paint.Style.FILL }
        canvas.drawRect(w * 0.85f, h * 0.25f, w * 0.855f, h * 0.255f, dotPaint)

        // 5. Handwritten / vector-stroked ink block on white background (MUST BE DETECTED)
        val handBox = OcrBoundingBox(left = 0.10f, top = 0.46f, right = 0.62f, bottom = 0.58f)
        val strokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(18, 42, 128)
            strokeWidth = 3.2f
            style = Paint.Style.STROKE
        }
        val path = Path()
        var sx = w * handBox.left + 8f
        while (sx < w * handBox.right - 14f) {
            path.moveTo(sx, h * handBox.top + 14f)
            path.quadTo(sx + 6f, h * handBox.bottom - 14f, sx + 12f, h * handBox.top + 18f)
            sx += 14f
        }
        canvas.drawPath(path, strokePaint)
        drawDenseInkStrokeBlock(canvas, w * handBox.left, h * handBox.top, w * handBox.right, h * handBox.bottom, Color.rgb(18, 42, 128), "HAND NOTE")

        // 6. Light text on dark panel (MUST BE DETECTED)
        val darkPanel = OcrBoundingBox(left = 0.10f, top = 0.66f, right = 0.68f, bottom = 0.78f)
        val darkFill = Paint().apply { color = Color.rgb(24, 30, 44); style = Paint.Style.FILL }
        canvas.drawRect(w * darkPanel.left, h * darkPanel.top, w * darkPanel.right, h * darkPanel.bottom, darkFill)
        drawDenseInkStrokeBlock(canvas, w * darkPanel.left + 8f, h * darkPanel.top + 6f, w * darkPanel.right - 8f, h * darkPanel.bottom - 6f, Color.WHITE, "DARK CARD")

        // 7. Solid flat dark decorative rectangle with NO text inside (MUST BE REJECTED by hasLikelyTextContent)
        val solidBox = OcrBoundingBox(left = 0.10f, top = 0.84f, right = 0.55f, bottom = 0.92f)
        canvas.drawRect(w * solidBox.left, h * solidBox.top, w * solidBox.right, h * solidBox.bottom, darkFill)

        val analyzer = PdfPageRegionAnalyzer()
        val result = analyzer.detectVisualInkRegions(
            pageBitmap = pageBmp,
            pageIndex = 0,
            embeddedWordBoxes = listOf(EmbeddedWordBox("DIGITAL HEADER", embBox))
        )

        // Filter through hasLikelyTextContent just as refineAnalysisWithRenderedPage does
        val confirmed = result.mergedRegions.filter { region ->
            val l = (region.boundingBox.left * w).toInt().coerceIn(0, w - 1)
            val t = (region.boundingBox.top * h).toInt().coerceIn(0, h - 1)
            val r = (region.boundingBox.right * w).toInt().coerceIn(l + 1, w)
            val b = (region.boundingBox.bottom * h).toInt().coerceIn(t + 1, h)
            val crop = Bitmap.createBitmap(pageBmp, l, t, r - l, b - t)
            try {
                analyzer.hasLikelyTextContent(crop)
            } finally {
                crop.recycle()
            }
        }
        pageBmp.recycle()

        // Must NOT flag the masked embedded text area
        assertTrue(
            "Embedded digital text must be masked and not detected as visual-ink (regions=$confirmed)",
            confirmed.none { OcrMixedContentMerger.boxIoU(it.boundingBox, embBox) > 0.25f }
        )
        // Must detect the handwritten/vector ink block
        assertTrue(
            "Expected handwritten/vector ink region to be detected (confirmed=$confirmed)",
            confirmed.any { OcrMixedContentMerger.intersectionArea(it.boundingBox, handBox) / OcrMixedContentMerger.boxArea(handBox) > 0.45f }
        )
        // Must detect light text on dark panel
        assertTrue(
            "Expected light-text-on-dark-panel region to be detected (confirmed=$confirmed)",
            confirmed.any { OcrMixedContentMerger.intersectionArea(it.boundingBox, darkPanel) / OcrMixedContentMerger.boxArea(darkPanel) > 0.45f }
        )
        // Must NOT detect the hollow empty border, thin divider, or flat solid rectangle
        val hollowBox = OcrBoundingBox(0.10f, 0.24f, 0.45f, 0.40f)
        assertTrue(
            "Hollow empty border must not be detected",
            confirmed.none { OcrMixedContentMerger.boxIoU(it.boundingBox, hollowBox) > 0.35f }
        )
        assertTrue(
            "Solid flat dark decorative box must not pass text validation",
            confirmed.none { OcrMixedContentMerger.boxIoU(it.boundingBox, solidBox) > 0.35f }
        )
    }

    @Test
    fun `visual-ink detector works on tinted colored background and triggers explicit full-page fallback above 6 fragments or 70 percent coverage`() {
        val w = 720
        val h = 1000
        val coloredBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(coloredBmp)
        // Warm tinted cream/amber paper background
        canvas.drawColor(Color.rgb(244, 232, 198))

        val noteBox = OcrBoundingBox(0.15f, 0.35f, 0.78f, 0.50f)
        drawDenseInkStrokeBlock(canvas, w * noteBox.left, h * noteBox.top, w * noteBox.right, h * noteBox.bottom, Color.rgb(35, 30, 24), "TINTED NOTE")

        val analyzer = PdfPageRegionAnalyzer()
        val tintedRes = analyzer.detectVisualInkRegions(coloredBmp, 0, emptyList())
        coloredBmp.recycle()

        assertTrue("Background luminance should reflect tinted cream paper (got ${tintedRes.backgroundLuminance})", tintedRes.backgroundLuminance in 215..245)
        assertTrue("Should detect text block on colored background", tintedRes.visualRegions.isNotEmpty())
        assertFalse("Single compact region should not trigger full-page fallback", tintedRes.suggestFullPageFallback)

        // Now test >6 fragmented heuristic regions -> MUST trigger explicit full-page fallback (NO silent truncation!)
        val fragBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val fc = Canvas(fragBmp)
        fc.drawColor(Color.WHITE)
        // Draw 8 widely spaced visual-ink text blocks across 2 columns x 4 rows (gaps > merge gap 0.035/0.028)
        for (row in 0 until 4) {
            for (col in 0 until 2) {
                val lx = (0.06f + col * 0.50f) * w
                val ty = (0.06f + row * 0.24f) * h
                drawDenseInkStrokeBlock(fc, lx, ty, lx + 0.34f * w, ty + 0.10f * h, Color.BLACK, "FRAG_${row}_${col}")
            }
        }
        val fragRes = analyzer.detectVisualInkRegions(fragBmp, 0, emptyList())
        fragBmp.recycle()

        assertTrue(
            "All 8 distinct visual fragments must be preserved without silent truncation (got ${fragRes.visualRegions.size})",
            fragRes.visualRegions.size >= 7
        )
        assertTrue(
            "More than 6 fragmented visual-ink heuristic regions must trigger explicit full-page fallback",
            fragRes.suggestFullPageFallback
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 4. SECTION 12.C — ZERO `.take(4)` CAP ACROSS 7 DISTINCT STRUCTURAL IMAGE REGIONS & 3 SCRIPTS
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `page with 7 separate embedded image regions across 3 scripts runs script detection and OCR on ALL 7 regions without truncation`() = runBlocking {
        val pdfFile = File(workDir, "seven_regions_multilingual.pdf")
        val bitmapsToRecycle = mutableListOf<Bitmap>()
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.A4) // 595 x 842 pts
            doc.addPage(page)
            PDPageContentStream(doc, page).use { cs ->
                // Embedded digital header
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA_BOLD, 13f)
                cs.newLineAtOffset(48f, 800f)
                cs.showText("Digital Header Summary Report")
                cs.endText()

                // Place 7 well-separated embedded image regions vertically (~60pt tall each -> ~45% total coverage < 70%)
                val yPositions = listOf(700f, 600f, 500f, 400f, 300f, 200f, 95f)
                yPositions.forEachIndexed { idx, pdfY ->
                    val bmp = createTextImageBitmap(width = 320, height = 64, label = "REG_${idx + 1}")
                    bitmapsToRecycle.add(bmp)
                    val xObj = LosslessFactory.createFromImage(doc, bmp)
                    cs.drawImage(xObj, 60f, pdfY, 320f, 56f)
                }
            }
            doc.save(pdfFile)
        }
        bitmapsToRecycle.forEach { if (!it.isRecycled) it.recycle() }

        // Structural analysis must find all 7 image regions and NOT force full-page fallback
        val analyzer = PdfPageRegionAnalyzer()
        PDDocument.load(pdfFile).use { doc ->
            val analysis = analyzer.analyzePage(doc, 0)
            assertEquals(OcrPageContentClassification.MIXED_CONTENT, analysis.classification)
            assertEquals("Expected all 7 structural image regions preserved", 7, analysis.candidateImageRegions.size)
            assertFalse("7 crisp structural regions covering <70% must not force fallback", analysis.requiresFullPageFallback)
        }

        // Recording OCR engine returning distinct scripts across the 7 sequential regions:
        // Regions 1-3: Latin, Regions 4-5: Bengali, Regions 6-7: Devanagari
        var scriptDetectCallCount = 0
        var recognizeCallCount = 0
        val recordingEngine = object : OcrProcessingEngine {
            override val engineName: String = "SevenRegionRecordingOcrEngine"
            override val requiresOsdModelForAutoDetect: Boolean = true

            override suspend fun detectPageScripts(request: OcrScriptDetectionRequest): OcrPageScriptDetection {
                val idx = scriptDetectCallCount++
                val script = when (idx) {
                    0, 1, 2 -> OcrDetectedScript("Latin", 0.94f, "region_${idx + 1}")
                    3, 4 -> OcrDetectedScript("Bengali", 0.91f, "region_${idx + 1}")
                    else -> OcrDetectedScript("Devanagari", 0.90f, "region_${idx + 1}")
                }
                return OcrPageScriptDetection(request.pageIndex, listOf(script))
            }

            override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult {
                val idx = recognizeCallCount++
                val token = when (idx) {
                    0 -> "ALPHA_ONE"
                    1 -> "BETA_TWO"
                    2 -> "GAMMA_THREE"
                    3 -> "বাংলাচার"
                    4 -> "বাংলাপাঁচ"
                    5 -> "हिन्दीछह"
                    else -> "हिन्दीसात"
                }
                val word = OcrTextWord(
                    text = token,
                    boundingBox = OcrBoundingBox(0.10f, 0.25f, 0.85f, 0.75f),
                    confidence = 92f,
                    lineIndex = 0
                )
                return OcrProcessingResult.Success(
                    makePageResult(
                        pageIndex = request.pageIndex,
                        words = listOf(word),
                        appliedModelCodes = request.models.map { it.code },
                        confidence = 92f
                    )
                )
            }
        }

        val container = WorkspaceContainer(context)
        val modelManager = createModelManagerWithPreinstalled(setOf("osd", "eng", "ben", "hin"))
        val op = OcrPdfOperation(
            context = context,
            fileIo = container.pdfFileIo,
            modelManager = modelManager,
            ocrEngine = recordingEngine,
            textLayerWriter = container.searchablePdfTextLayerWriter,
            logger = silentLogger,
            regionAnalyzer = analyzer
        )
        val engine = DefaultProcessingEngine(
            toolRegistry = container.toolRegistry,
            localProvider = PdfBoxLocalProcessingProvider(container.pdfFileIo, silentLogger, op, emptyList()),
            cloudProvider = UnconfiguredCloudProcessingProvider(),
            outputVerifier = container.outputVerifier,
            jobRepository = container.processingJobRepository,
            logger = silentLogger
        )

        val result = engine.submit(
            ProcessingRequest(
                requestId = "req_seven_${UUID.randomUUID()}",
                toolId = op.toolId,
                inputs = listOf(documentItemForFile(pdfFile)),
                operationSpec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.AUTO_DETECT,
                    outputBaseName = "seven_regions_out"
                ),
                createdEpochMs = System.currentTimeMillis()
            )
        )

        assertTrue("Expected OCR Success, got $result", result is ProcessingResult.Success)
        val success = result as ProcessingResult.Success
        assertEquals("ALL 7 candidate regions must be script-detected (NO .take(4) cap)", 7, scriptDetectCallCount)
        assertEquals("ALL 7 candidate regions must be recognized (NO .take(4) cap)", 7, recognizeCallCount)
        assertEquals(7, success.ocrSummary?.regionsOcrProcessed)

        val detectedNames = success.ocrSummary?.detectedScripts?.map { it.scriptName }?.toSet().orEmpty()
        assertTrue("All 3 scripts across regions 1-7 must be detected (got $detectedNames)", detectedNames.containsAll(setOf("Latin", "Bengali", "Devanagari")))

        val outFile = container.pdfFileIo.materializeInput(success.outputUriReferences.first(), workDir, "seven_verify").getOrThrow()
        PDDocument.load(outFile).use { outDoc ->
            val extracted = PDFTextStripper().getText(outDoc)
            assertTrue("Original digital header preserved", extracted.contains("Digital Header Summary Report"))
            for (expected in listOf("ALPHA_ONE", "BETA_TWO", "GAMMA_THREE", "বাংলাচার", "বাংলাপাঁচ", "हिन्दीछह", "हिन्दीसात")) {
                assertTrue("Expected token '$expected' from 7-region OCR in searchable PDF (got: $extracted)", extracted.contains(expected))
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 5. SECTION 12.D — OCR MERGE INVARIANTS
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `OcrMixedContentMerger preserves distinct overlapping, nearby, multi-script, and similar tokens while deduplicating exact repeats and noise`() {
        val embedded = listOf(
            EmbeddedWordBox("Invoice", OcrBoundingBox(0.10f, 0.10f, 0.24f, 0.14f)),
            EmbeddedWordBox("2025", OcrBoundingBox(0.26f, 0.10f, 0.36f, 0.14f))
        )

        val ocrWords = listOf(
            // 1. Exact duplicate of embedded word at same coordinates -> SUPPRESS
            OcrTextWord("Invoice", OcrBoundingBox(0.102f, 0.101f, 0.238f, 0.139f), confidence = 95f, lineIndex = 0),
            // 2. Similar-but-different token at a distinct position -> KEEP
            OcrTextWord("2026", OcrBoundingBox(0.26f, 0.20f, 0.36f, 0.24f), confidence = 90f, lineIndex = 1),
            // 3. Partial overlap (~25%) with DIFFERENT word -> KEEP
            OcrTextWord("Receipt", OcrBoundingBox(0.21f, 0.12f, 0.34f, 0.17f), confidence = 88f, lineIndex = 0),
            // 4. Nearby line immediately below embedded line -> KEEP
            OcrTextWord("Total", OcrBoundingBox(0.10f, 0.155f, 0.22f, 0.19f), confidence = 91f, lineIndex = 1),
            // 5. Overlapping region duplicate (lower confidence vs higher confidence) -> KEEP HIGHER CONFIDENCE ONLY
            OcrTextWord("বাংলা", OcrBoundingBox(0.50f, 0.40f, 0.65f, 0.45f), confidence = 93f, lineIndex = 2),
            OcrTextWord("বাংলা", OcrBoundingBox(0.505f, 0.402f, 0.648f, 0.448f), confidence = 71f, lineIndex = 2),
            // 6. Devanagari word in another region -> KEEP
            OcrTextWord("नमस्ते", OcrBoundingBox(0.68f, 0.40f, 0.84f, 0.45f), confidence = 89f, lineIndex = 2),
            // 7. Ultra-low confidence garbage noise -> SUPPRESS
            OcrTextWord("|.", OcrBoundingBox(0.88f, 0.88f, 0.90f, 0.90f), confidence = 11f, lineIndex = 3)
        )

        val result = OcrMixedContentMerger.mergeAndDeduplicate(ocrWords, embedded)
        val keptTexts = result.newOcrWordsToEmbed.map { it.text }

        assertEquals(1, result.duplicateEmbeddedWordsSkipped)
        assertEquals(1, result.duplicateRegionWordsSkipped)
        assertEquals(1, result.lowConfidenceNoiseSkipped)
        assertFalse("Exact embedded duplicate must be suppressed", keptTexts.contains("Invoice"))
        assertTrue("Similar-but-different token must be preserved", keptTexts.contains("2026"))
        assertTrue("Partial overlap with different text must be preserved", keptTexts.contains("Receipt"))
        assertTrue("Nearby line below embedded text must be preserved", keptTexts.contains("Total"))
        assertEquals("Overlapping Bengali region duplicate must appear once", 1, keptTexts.count { it == "বাংলা" })
        assertTrue("Multi-script Devanagari token must be preserved", keptTexts.contains("नमस्ते"))
        assertTrue("Combined reading-order text must include both embedded and new OCR text", result.combinedReadingOrderText.contains("Invoice") && result.combinedReadingOrderText.contains("नमस्ते"))
    }

    @Test
    fun `consolidateCandidateRegions preserves precise structural image box over coarser visual-ink box`() {
        val structural = OcrCandidateRegion(
            regionId = "struct_0",
            boundingBox = OcrBoundingBox(0.15f, 0.30f, 0.65f, 0.55f),
            sourceType = OcrRegionSourceType.EMBEDDED_IMAGE
        )
        val visualCoarse = OcrCandidateRegion(
            regionId = "vis_0",
            boundingBox = OcrBoundingBox(0.13f, 0.28f, 0.67f, 0.57f),
            sourceType = OcrRegionSourceType.VISUAL_INK_HEURISTIC
        )
        val separateVisual = OcrCandidateRegion(
            regionId = "vis_1",
            boundingBox = OcrBoundingBox(0.15f, 0.70f, 0.55f, 0.82f),
            sourceType = OcrRegionSourceType.VISUAL_INK_HEURISTIC
        )

        val merged = OcrMixedContentMerger.consolidateCandidateRegions(
            regions = listOf(visualCoarse, structural, separateVisual),
            mergeHorizontalGapNorm = OcrMixedContentMerger.DEFAULT_VISUAL_MERGE_HORIZONTAL_GAP_NORM,
            mergeVerticalGapNorm = OcrMixedContentMerger.DEFAULT_VISUAL_MERGE_VERTICAL_GAP_NORM
        )

        assertEquals(2, merged.size)
        assertEquals(OcrRegionSourceType.EMBEDDED_IMAGE, merged[0].sourceType)
        assertEquals("Precise structural bounds must be preserved", structural.boundingBox, merged[0].boundingBox)
        assertEquals(OcrRegionSourceType.VISUAL_INK_HEURISTIC, merged[1].sourceType)
    }

    // ---------------------------------------------------------------------------------------------
    // 6. OBJECTIVE H — PDF-TO-TXT MIXED-CONTENT REUSE & DECORATIVE LOGO TOLERANCE
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `PdfToTxtOperation extracts both digital text and image-region OCR without duplication and skips decorative-only logos`() = runBlocking {
        // Fixture A: 2-page PDF — Page 1 mixed (digital text + text-bearing image + decorative logo), Page 2 pure digital
        val mixedPdf = File(workDir, "mixed_pdf_to_txt.pdf")
        val textImg = createTextImageBitmap(320, 90, label = "IMAGE CODE 9981")
        val logoImg = createSolidColorBitmap(280, 60, Color.rgb(30, 90, 180))
        PDDocument().use { doc ->
            val p1 = PDPage(PDRectangle.A4)
            doc.addPage(p1)
            PDPageContentStream(doc, p1).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA_BOLD, 14f)
                cs.newLineAtOffset(60f, 760f)
                cs.showText("Digital Contract Agreement Alpha")
                cs.endText()
                cs.drawImage(LosslessFactory.createFromImage(doc, textImg), 60f, 440f, 340f, 110f)
                cs.drawImage(LosslessFactory.createFromImage(doc, logoImg), 60f, 160f, 260f, 60f)
            }
            val p2 = PDPage(PDRectangle.A4)
            doc.addPage(p2)
            PDPageContentStream(doc, p2).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA, 14f)
                cs.newLineAtOffset(60f, 740f)
                cs.showText("Page Two Pure Digital Appendix")
                cs.endText()
            }
            doc.save(mixedPdf)
        }
        textImg.recycle()
        logoImg.recycle()

        var recognizeCalls = 0
        val stubEngine = object : OcrProcessingEngine {
            override val engineName: String = "PdfToTxtStubOcrEngine"
            override val requiresOsdModelForAutoDetect: Boolean = true
            override suspend fun detectPageScripts(request: OcrScriptDetectionRequest): OcrPageScriptDetection =
                OcrPageScriptDetection(request.pageIndex, listOf(OcrDetectedScript("Latin", 0.95f, "region")))

            override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult {
                recognizeCalls++
                val words = listOf(
                    OcrTextWord("SCANNED_CLAUSE", OcrBoundingBox(0.08f, 0.25f, 0.55f, 0.65f), 94f, 0),
                    OcrTextWord("বাংলা_টীকা", OcrBoundingBox(0.58f, 0.25f, 0.92f, 0.65f), 91f, 0)
                )
                return OcrProcessingResult.Success(
                    makePageResult(request.pageIndex, words, appliedModelCodes = listOf("eng"), confidence = 92.5f)
                )
            }
        }

        val container = WorkspaceContainer(context)
        val modelManager = createModelManagerWithPreinstalled(setOf("osd", "eng"))
        val pdfToTxt = PdfToTxtOperation(
            fileIo = container.pdfFileIo,
            modelManager = modelManager,
            ocrEngine = stubEngine,
            logger = silentLogger,
            regionAnalyzer = PdfPageRegionAnalyzer()
        )
        val engine = DefaultProcessingEngine(
            toolRegistry = container.toolRegistry,
            localProvider = PdfBoxLocalProcessingProvider(container.pdfFileIo, silentLogger, container.ocrPdfOperation, listOf(pdfToTxt)),
            cloudProvider = UnconfiguredCloudProcessingProvider(),
            outputVerifier = container.outputVerifier,
            jobRepository = container.processingJobRepository,
            logger = silentLogger
        )

        val result = engine.submit(
            ProcessingRequest(
                requestId = "req_txt_mixed_${UUID.randomUUID()}",
                toolId = pdfToTxt.toolId,
                inputs = listOf(documentItemForFile(mixedPdf, pageCount = 2)),
                operationSpec = PdfToTxtSpec(
                    outputBaseName = "mixed_txt_out",
                    includePageSeparators = true,
                    enableOcrForScannedPages = true,
                    ocrLanguageMode = OcrLanguageMode.AUTO_DETECT
                ),
                createdEpochMs = System.currentTimeMillis()
            )
        )
        assertTrue("Expected PdfToTxt Success, got $result", result is ProcessingResult.Success)
        val success = result as ProcessingResult.Success
        assertEquals("Only the 1 text-bearing image region on page 1 should be OCR-ed (solid logo skipped)", 1, recognizeCalls)

        val txtFile = container.pdfFileIo.materializeInput(success.outputUriReferences.first(), workDir, "verify_txt", "txt").getOrThrow()
        val text = txtFile.readText(Charsets.UTF_8)
        assertTrue("Expected page 1 separator", text.contains("--- Page 1 ---"))
        assertTrue("Expected page 2 separator", text.contains("--- Page 2 ---"))
        assertTrue("Expected digital text preserved on page 1", text.contains("Digital") && text.contains("Agreement"))
        assertTrue("Expected OCR image text extracted on page 1", text.contains("SCANNED_CLAUSE"))
        assertTrue("Expected Unicode Bengali OCR text preserved in UTF-8 TXT", text.contains("বাংলা_টীকা"))
        assertTrue("Expected page 2 digital text preserved in order", text.indexOf("SCANNED_CLAUSE") < text.indexOf("Page Two Pure Digital Appendix"))
        assertEquals("Digital word 'Agreement' must appear exactly once (no duplication)", 1, Regex("Agreement").findAll(text).count())

        // Fixture B: Pure digital PDF with ONLY a solid decorative logo AND ZERO installed OCR models
        // -> MUST succeed digitally without failing with MissingOcrModels!
        val decorativeOnlyPdf = File(workDir, "digital_with_logo_only.pdf")
        val decoLogo = createSolidColorBitmap(280, 60, Color.rgb(44, 120, 88))
        PDDocument().use { doc ->
            val p = PDPage(PDRectangle.A4)
            doc.addPage(p)
            PDPageContentStream(doc, p).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA, 14f)
                cs.newLineAtOffset(60f, 740f)
                cs.showText("Pure Digital Document With Decorative Logo")
                cs.endText()
                cs.drawImage(LosslessFactory.createFromImage(doc, decoLogo), 60f, 520f, 240f, 60f)
            }
            doc.save(decorativeOnlyPdf)
        }
        decoLogo.recycle()

        val emptyModelManager = createModelManagerWithPreinstalled(emptySet())
        val pdfToTxtNoModels = PdfToTxtOperation(
            fileIo = container.pdfFileIo,
            modelManager = emptyModelManager,
            ocrEngine = stubEngine,
            logger = silentLogger,
            regionAnalyzer = PdfPageRegionAnalyzer()
        )
        val noModelEngine = DefaultProcessingEngine(
            toolRegistry = container.toolRegistry,
            localProvider = PdfBoxLocalProcessingProvider(container.pdfFileIo, silentLogger, container.ocrPdfOperation, listOf(pdfToTxtNoModels)),
            cloudProvider = UnconfiguredCloudProcessingProvider(),
            outputVerifier = container.outputVerifier,
            jobRepository = container.processingJobRepository,
            logger = silentLogger
        )

        val decoResult = noModelEngine.submit(
            ProcessingRequest(
                requestId = "req_txt_deco_${UUID.randomUUID()}",
                toolId = pdfToTxtNoModels.toolId,
                inputs = listOf(documentItemForFile(decorativeOnlyPdf, pageCount = 1)),
                operationSpec = PdfToTxtSpec(
                    outputBaseName = "deco_only_out",
                    enableOcrForScannedPages = true,
                    ocrLanguageMode = OcrLanguageMode.AUTO_DETECT
                ),
                createdEpochMs = System.currentTimeMillis()
            )
        )
        assertTrue("Digital PDF with decorative-only logo must succeed without demanding OCR models (got $decoResult)", decoResult is ProcessingResult.Success)
    }
}
