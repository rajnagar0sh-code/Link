package com.example.foliodesk

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.BuildConfig
import com.example.foliodesk.core.shared.domain.model.DocumentItem
import com.example.foliodesk.core.shared.domain.model.DocumentMetadata
import com.example.foliodesk.core.shared.domain.model.DocumentSource
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.model.ToolAvailability
import com.example.foliodesk.core.shared.domain.registry.Phase1ToolCatalog
import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import com.example.foliodesk.core.shared.ocr.OcrDetectedScript
import com.example.foliodesk.core.shared.ocr.OcrFailureCategory
import com.example.foliodesk.core.shared.ocr.OcrLanguageCatalog
import com.example.foliodesk.core.shared.ocr.OcrLanguageMode
import com.example.foliodesk.core.shared.ocr.OcrMixedContentMerger
import com.example.foliodesk.core.shared.ocr.OcrModelDownloadResult
import com.example.foliodesk.core.shared.ocr.OcrPageResult
import com.example.foliodesk.core.shared.ocr.OcrPageScriptDetection
import com.example.foliodesk.core.shared.ocr.OcrProcessingEngine
import com.example.foliodesk.core.shared.ocr.OcrProcessingRequest
import com.example.foliodesk.core.shared.ocr.OcrProcessingResult
import com.example.foliodesk.core.shared.ocr.OcrScriptDetectionRequest
import com.example.foliodesk.core.shared.ocr.OcrSourceResolutionStrategy
import com.example.foliodesk.core.shared.ocr.OcrStripTilingPlanner
import com.example.foliodesk.core.shared.ocr.OcrTextWord
import com.example.foliodesk.core.shared.ocr.UnavailableHandwritingOcrProvider
import com.example.foliodesk.core.shared.processing.DefaultProcessingEngine
import com.example.foliodesk.core.shared.processing.PdfOperationSpec
import com.example.foliodesk.core.shared.processing.ProcessingRequest
import com.example.foliodesk.core.shared.processing.ProcessingResult
import com.example.foliodesk.core.shared.processing.UnconfiguredCloudProcessingProvider
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.example.foliodesk.di.WorkspaceContainer
import com.example.foliodesk.platform.android.ocr.AndroidBitmapOcrImageHandle
import com.example.foliodesk.platform.android.ocr.AndroidOcrModelManager
import com.example.foliodesk.platform.android.ocr.OcrModelDownloader
import com.example.foliodesk.platform.android.ocr.OcrPdfOperation
import com.example.foliodesk.platform.android.ocr.PdfOcrPageSourceExtractor
import com.example.foliodesk.platform.android.ocr.TesseractAndroidOcrEngine
import com.example.foliodesk.platform.android.pdf.PositionedPdfTextExtractor
import com.example.foliodesk.platform.android.processing.PdfBoxLocalProcessingProvider
import com.example.foliodesk.presentation.brand.BrandIdentity
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
 * Phase 3.2.2.1 regression suite covering:
 * - Versioning & tool registry integrity (`0.3.2.2.1-dev`, `versionCode = 12`, `Phase 3.2.2.1`)
 * - Source-aware OCR resolution & bounded overlapping strip tiling for tall single-image scans
 *   matching `Pp.pdf` geometry (Page 1: `1260x2800` @ ~96 DPI; Page 2: `717x1600` @ ~96 DPI; `/Rotate = 0`)
 * - Auto-Detect and Manual (`eng`) end-to-end OCR through `OcrPdfOperation` with strip remapping,
 *   overlap deduplication, invisible text-layer searchability, and full per-page diagnostics
 * - Explicit machine-readable failure categories (`OSD_MISSING`, `MODEL_MISSING`, `MODEL_CORRUPTED`,
 *   `INIT_FAILED`, `ZERO_WORDS_RECOGNIZED`) without silent failures
 * - Mixed digital + scanned page preservation alongside full-page tall scans
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Phase3221ScannedPdfOcrReliabilityTest {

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
        workDir = File(context.cacheDir, "phase3221_ocr_test_${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        workDir.deleteRecursively()
    }

    // ---------------------------------------------------------------------------------------------
    // HELPERS
    // ---------------------------------------------------------------------------------------------

    private fun drawTextBlock(
        canvas: Canvas,
        text: String,
        x: Float,
        baselineY: Float,
        color: Int,
        textSize: Float = 26f
    ) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            this.textSize = textSize
            strokeWidth = 2f
            style = Paint.Style.FILL_AND_STROKE
        }
        canvas.drawText(text, x, baselineY, paint)
        var cx = x + 4f
        val endX = (x + text.length * (textSize * 0.55f)).coerceAtMost(canvas.width - 8f)
        val topY = (baselineY - textSize * 0.72f).coerceAtLeast(2f)
        while (cx < endX - 8f) {
            canvas.drawLine(cx, topY, cx, baselineY, paint)
            canvas.drawLine(cx, topY, cx + 6f, topY, paint)
            canvas.drawLine(cx + 6f, topY, cx + 6f, baselineY, paint)
            cx += 11f
        }
    }

    /**
     * Synthesizes a 2-page image-only PDF matching the exact structural & geometric characteristics
     * of `Pp.pdf`:
     * - Page 1: single full-page RGB image `1260 x 2800` px (~96 DPI -> `945 x 2100` pt), `/Rotate = 0`,
     *   containing dark browser bar with light blue text, dark body text, blue hyperlinks, purple
     *   notice on pale grey, and small footer text.
     * - Page 2: single full-page RGB image `717 x 1600` px (~96 DPI -> `538 x 1200` pt), `/Rotate = 0`,
     *   containing email header, bold subject, blue link, and body lines.
     * - Zero existing embedded text layer.
     */
    private fun createSyntheticPpEquivalentPdf(fileName: String): File {
        val outFile = File(workDir, fileName)
        PDDocument().use { doc ->
            // Page 1: 1260 x 2800 px at 96 DPI -> 945 x 2100 pts
            val p1 = PDPage(PDRectangle(945f, 2100f))
            p1.rotation = 0
            doc.addPage(p1)
            val bmp1 = Bitmap.createBitmap(1260, 2800, Bitmap.Config.ARGB_8888)
            try {
                Canvas(bmp1).apply {
                    drawColor(Color.WHITE)
                    // Dark browser header with light blue text
                    val headerPaint = Paint().apply { color = Color.rgb(30, 41, 59) }
                    drawRect(0f, 0f, 1260f, 150f, headerPaint)
                    drawTextBlock(this, "https://docs.example.org/release", 36f, 92f, Color.rgb(125, 211, 252), 34f)
                    // Dark body + blue heading/hyperlink in top half
                    drawTextBlock(this, "Quarterly Statement Overview", 48f, 340f, Color.rgb(29, 78, 216), 44f)
                    drawTextBlock(this, "Account summary verified on schedule", 48f, 520f, Color.rgb(17, 24, 39), 30f)
                    // Purple text on pale grey panel in middle overlap zone
                    val panelPaint = Paint().apply { color = Color.rgb(241, 245, 249) }
                    drawRect(36f, 1260f, 1224f, 1520f, panelPaint)
                    drawTextBlock(this, "PurpleNotice MiddleOverlapToken", 56f, 1410f, Color.rgb(126, 34, 206), 34f)
                    // Lower strip content (below 2000px — previously crushed!)
                    drawTextBlock(this, "BottomHyperlink DownloadReceipt", 56f, 2240f, Color.rgb(37, 99, 235), 32f)
                    drawTextBlock(this, "SmallFooterConfirmation 2026", 56f, 2540f, Color.rgb(55, 65, 81), 22f)
                }
                val pdImg1 = LosslessFactory.createFromImage(doc, bmp1)
                PDPageContentStream(doc, p1).use { cs ->
                    cs.drawImage(pdImg1, 0f, 0f, 945f, 2100f)
                }
            } finally {
                bmp1.recycle()
            }

            // Page 2: 717 x 1600 px at 96 DPI -> 538 x 1200 pts
            val p2 = PDPage(PDRectangle(538f, 1200f))
            p2.rotation = 0
            doc.addPage(p2)
            val bmp2 = Bitmap.createBitmap(717, 1600, Bitmap.Config.ARGB_8888)
            try {
                Canvas(bmp2).apply {
                    drawColor(Color.WHITE)
                    drawTextBlock(this, "Inbox Confirmation Mail", 24f, 180f, Color.rgb(15, 23, 42), 30f)
                    drawTextBlock(this, "BlueActionLink OpenAttachment", 24f, 640f, Color.rgb(37, 99, 235), 26f)
                    drawTextBlock(this, "FinalEmailSignature Verified", 24f, 1340f, Color.rgb(71, 85, 105), 24f)
                }
                val pdImg2 = LosslessFactory.createFromImage(doc, bmp2)
                PDPageContentStream(doc, p2).use { cs ->
                    cs.drawImage(pdImg2, 0f, 0f, 538f, 1200f)
                }
            } finally {
                bmp2.recycle()
            }

            doc.save(outFile)
        }
        return outFile
    }

    private fun createModelManagerWithPreinstalled(codes: Set<String>): AndroidOcrModelManager {
        val fakeBytes = ByteArray(256) { i -> ((i * 29 + 13) and 0xFF).toByte() }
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

    private fun documentItemForFile(file: File, pageCount: Int): DocumentItem {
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

    // ---------------------------------------------------------------------------------------------
    // 1. VERSIONING, TOOL REGISTRY & HONEST HANDWRITING GUARDRAILS
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `versioning matches Phase 3_2_2_1 and preserves all 53 tools and honest handwriting status`() {
        assertEquals("Phase 3.2.2.1", BrandIdentity.RELEASE_PHASE)
        assertEquals("0.3.2.2.1-dev", BrandIdentity.VERSION_LABEL)
        assertEquals("0.3.2.2.1-dev", BuildConfig.VERSION_NAME)
        assertEquals(12, BuildConfig.VERSION_CODE)

        val tools = Phase1ToolCatalog.entries
        assertEquals(53, tools.size)
        assertEquals(16, tools.count { it.availability == ToolAvailability.AVAILABLE })
        assertEquals(37, tools.count { it.availability == ToolAvailability.PLANNED })

        val hw = UnavailableHandwritingOcrProvider()
        assertFalse(hw.descriptor.isAvailableOffline)
        assertTrue(hw.descriptor.statusSummary.contains("not yet supported", ignoreCase = true))
    }

    // ---------------------------------------------------------------------------------------------
    // 2. SOURCE-AWARE RESOLUTION PLANNER & DIRECT IMAGE INSPECTION (Pp.pdf GEOMETRY)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `source-aware planner preserves native 1260x2800 and 717x1600 resolution via bounded overlapping strips`() {
        // Page 1 equivalent: 945x2100 pts with single 1260x2800 px (~96 DPI) scan
        val plan1 = OcrStripTilingPlanner.planPageResolution(
            visualWidthPts = 945f,
            visualHeightPts = 2100f,
            requestedTargetDpi = 220,
            fullPageSourceImageWidthPx = 1260,
            fullPageSourceImageHeightPx = 2800,
            canExtractDirectImage = true
        )
        assertEquals(OcrSourceResolutionStrategy.STRIP_TILED_DIRECT_IMAGE, plan1.strategy)
        assertEquals("Page 1 must retain full 1260px native width", 1260, plan1.fullTargetWidthPx)
        assertEquals("Page 1 must retain full 2800px native height (NOT capped at 2000px!)", 2800, plan1.fullTargetHeightPx)
        assertTrue("Page 1 effective DPI must stay ~96 DPI, not crushed to 67 DPI (was ${plan1.effectiveDpi})", plan1.effectiveDpi >= 94f)
        assertTrue("Tall 2800px page must be sliced into >= 2 bounded strips", plan1.strips.size >= 2)
        plan1.strips.forEach { strip ->
            assertTrue("Strip width ${strip.pixelWidth} must stay <= 1800px", strip.pixelWidth <= 1800)
            assertTrue("Strip height ${strip.pixelHeight} must stay <= 1800px", strip.pixelHeight <= 1800)
        }
        // Adjacent vertical strips must overlap cleanly so boundary text lines are never clipped
        val overlapPx = (plan1.strips[0].pixelTop + plan1.strips[0].pixelHeight) - plan1.strips[1].pixelTop
        assertTrue("Adjacent strips must overlap by >= 48px (was $overlapPx)", overlapPx >= 48)
        // Strips must cover [0..2800] completely
        assertEquals(0, plan1.strips.first().pixelTop)
        assertEquals(2800, plan1.strips.last().pixelTop + plan1.strips.last().pixelHeight)

        // Page 2 equivalent: 538x1200 pts with single 717x1600 px (~96 DPI) scan -> direct single pass
        val plan2 = OcrStripTilingPlanner.planPageResolution(
            visualWidthPts = 538f,
            visualHeightPts = 1200f,
            requestedTargetDpi = 220,
            fullPageSourceImageWidthPx = 717,
            fullPageSourceImageHeightPx = 1600,
            canExtractDirectImage = true
        )
        assertEquals(OcrSourceResolutionStrategy.DIRECT_FULL_PAGE_IMAGE, plan2.strategy)
        assertEquals(717, plan2.fullTargetWidthPx)
        assertEquals(1600, plan2.fullTargetHeightPx)
        assertEquals(1, plan2.strips.size)
        assertTrue(plan2.preservesNativeSourceDetail)
    }

    @Test
    fun `source extractor inspects Pp-equivalent PDF as direct single full-page raster scans`() {
        val pdfFile = createSyntheticPpEquivalentPdf("pp_inspect_fixture.pdf")
        val extractor = PdfOcrPageSourceExtractor(silentLogger)
        PDDocument.load(pdfFile).use { doc ->
            assertEquals(2, doc.numberOfPages)

            val geom0 = extractor.extractCanonicalGeometry(doc.getPage(0), 0)
            val insp0 = extractor.inspectFullPageRasterScan(doc.getPage(0), geom0, hasMeaningfulEmbeddedText = false)
            assertTrue("Page 1 must be detected as single full-page scan: $insp0", insp0.isSingleFullPageScan)
            assertTrue("Page 1 must allow direct pixel extraction: $insp0", insp0.canExtractDirectly)
            assertEquals(1260, insp0.sourceVisualWidthPx)
            assertEquals(2800, insp0.sourceVisualHeightPx)
            assertEquals(0, insp0.imageRotationToVisualUprightDegrees)

            val geom1 = extractor.extractCanonicalGeometry(doc.getPage(1), 1)
            val insp1 = extractor.inspectFullPageRasterScan(doc.getPage(1), geom1, hasMeaningfulEmbeddedText = false)
            assertTrue("Page 2 must be detected as single full-page scan: $insp1", insp1.isSingleFullPageScan)
            assertTrue("Page 2 must allow direct pixel extraction: $insp1", insp1.canExtractDirectly)
            assertEquals(717, insp1.sourceVisualWidthPx)
            assertEquals(1600, insp1.sourceVisualHeightPx)
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 3. END-TO-END AUTO-DETECT & MANUAL OCR ON Pp-EQUIVALENT TALL 2-PAGE PDF
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `auto-detect and manual OCR process Pp-equivalent 2-page tall PDF with strip remapping, overlap dedup, and diagnostics`() = runBlocking {
        val pdfFile = createSyntheticPpEquivalentPdf("pp_e2e_fixture.pdf")
        val modelManager = createModelManagerWithPreinstalled(setOf("osd", "eng"))
        val container = WorkspaceContainer(context)

        val observedStripDimsPage0 = mutableListOf<Pair<Int, Int>>()
        val observedStripDimsPage1 = mutableListOf<Pair<Int, Int>>()
        var page0StripCallIdx = 0

        val stripAwareEngine = object : OcrProcessingEngine {
            override val engineName: String = "FakeStripAwareOcrEngine"

            override suspend fun detectPageScripts(request: OcrScriptDetectionRequest): OcrPageScriptDetection {
                return OcrPageScriptDetection(
                    pageIndex = request.pageIndex,
                    detectedScripts = listOf(OcrDetectedScript("Latin", 0.94f, "eng")),
                    orientationDegrees = 0,
                    rotateDegrees = 0,
                    orientationConfidence = 8.5f,
                    isUncertain = false,
                    osdInitSucceeded = true,
                    rawOsdOutput = "Orientation in degrees: 0\nRotate: 0\nOrientation confidence: 8.50\nScript: Latin\nScript confidence: 9.40"
                )
            }

            override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult {
                val dims = request.imageHandle.widthPx to request.imageHandle.heightPx
                val codes = request.models.map { it.code }
                val words = if (request.pageIndex == 0) {
                    observedStripDimsPage0.add(dims)
                    val call = page0StripCallIdx++
                    if (call % 2 == 0) {
                        // Top strip [0..1472/2800 = 0..0.5257]: physical Y [0.490..0.510] maps to local [0.932..0.970]
                        listOf(
                            OcrTextWord("QuarterlyHeaderLink", OcrBoundingBox(0.05f, 0.14f, 0.52f, 0.18f), 93f),
                            OcrTextWord("PurpleMiddleOverlap", OcrBoundingBox(0.06f, 0.932f, 0.56f, 0.970f), 91f)
                        )
                    } else {
                        // Bottom strip [1328..2800/2800 = 0.4743..1.0]: same physical Y [0.490..0.510] maps to local [0.030..0.068]
                        listOf(
                            OcrTextWord("PurpleMiddleOverlap", OcrBoundingBox(0.06f, 0.030f, 0.56f, 0.068f), 89f),
                            OcrTextWord("BottomHyperlinkReceipt", OcrBoundingBox(0.06f, 0.72f, 0.58f, 0.76f), 94f)
                        )
                    }
                } else {
                    observedStripDimsPage1.add(dims)
                    listOf(
                        OcrTextWord("InboxConfirmationMail", OcrBoundingBox(0.05f, 0.12f, 0.65f, 0.16f), 92f),
                        OcrTextWord("BlueActionLinkEmail", OcrBoundingBox(0.05f, 0.42f, 0.62f, 0.46f), 90f)
                    )
                }
                val lines = OcrMixedContentMerger.buildLinesFromWords(words)
                return OcrProcessingResult.Success(
                    OcrPageResult(
                        pageIndex = request.pageIndex,
                        fullText = lines.joinToString("\n") { it.text },
                        words = words,
                        lines = lines,
                        averageConfidence = 92f,
                        detectedScripts = listOf(OcrDetectedScript("Latin", 0.94f, "eng")),
                        appliedModelCodes = codes,
                        variantsAttempted = 2,
                        psmModesAttempted = listOf(3, 6),
                        perPassWordCounts = listOf(words.size, words.size),
                        perPassMeanConfidences = listOf(92f, 90f),
                        tesseractInitSucceeded = true
                    )
                )
            }
        }

        val ocrOp = OcrPdfOperation(
            context = context,
            fileIo = container.pdfFileIo,
            modelManager = modelManager,
            ocrEngine = stripAwareEngine,
            textLayerWriter = container.searchablePdfTextLayerWriter,
            logger = silentLogger
        )
        val engine = DefaultProcessingEngine(
            toolRegistry = container.toolRegistry,
            localProvider = PdfBoxLocalProcessingProvider(container.pdfFileIo, silentLogger, ocrOp, emptyList()),
            cloudProvider = UnconfiguredCloudProcessingProvider(),
            outputVerifier = container.outputVerifier,
            jobRepository = container.processingJobRepository,
            logger = silentLogger
        )

        // A. Run AUTO_DETECT mode
        val autoRes = engine.submit(
            ProcessingRequest(
                requestId = "pp-auto-detect",
                toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
                inputs = listOf(documentItemForFile(pdfFile, 2)),
                createdEpochMs = 1_700_000_000_001L,
                operationSpec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.AUTO_DETECT,
                    outputBaseName = "pp_auto_out"
                )
            )
        )
        assertTrue("Auto-detect OCR must succeed, got $autoRes", autoRes is ProcessingResult.Success)
        val autoSuccess = autoRes as ProcessingResult.Success
        val autoSummary = requireNotNull(autoSuccess.ocrSummary)
        assertEquals(2, autoSummary.totalPages)
        assertEquals(2, autoSummary.ocrProcessedPages)
        assertTrue("Zero-word OCR pages must be empty", autoSummary.zeroWordOcrPages.isEmpty())
        assertEquals(2, autoSummary.perPageDiagnostics.size)

        val d0 = autoSummary.perPageDiagnostics[0]
        assertEquals(OcrSourceResolutionStrategy.STRIP_TILED_DIRECT_IMAGE, d0.sourceResolutionStrategy)
        assertEquals(1260, d0.inputImageWidthPx)
        assertEquals(2800, d0.inputImageHeightPx)
        assertTrue("Page 1 must run >= 2 strips", d0.stripCount >= 2)
        assertTrue("Page 1 effective DPI >= 94", (d0.effectiveRenderDpi ?: 0f) >= 94f)
        assertEquals(listOf("eng"), d0.resolvedModelCodes)
        assertEquals(true, d0.tesseractInitSucceeded)
        assertEquals(OcrFailureCategory.NONE, d0.failureCategory)
        assertTrue("PSM modes attempted recorded", d0.psmModesAttempted.isNotEmpty())
        assertTrue("Page 1 strips were bounded <= 1800px", observedStripDimsPage0.all { it.first <= 1800 && it.second <= 1800 })

        val d1 = autoSummary.perPageDiagnostics[1]
        assertEquals(OcrSourceResolutionStrategy.DIRECT_FULL_PAGE_IMAGE, d1.sourceResolutionStrategy)
        assertEquals(717, d1.inputImageWidthPx)
        assertEquals(1600, d1.inputImageHeightPx)
        assertEquals(1, d1.stripCount)
        assertTrue("Page 2 received native 717x1600 pixels", observedStripDimsPage1.any { it.first == 717 && it.second == 1600 })

        // Verify searchable & selectable output PDF text layer
        val outFile = container.pdfFileIo.materializeInput(
            autoSuccess.outputUriReferences.first(),
            workDir,
            "pp_auto_verify"
        ).getOrThrow()
        PDDocument.load(outFile).use { outDoc ->
            assertEquals(2, outDoc.numberOfPages)
            val extractor = PositionedPdfTextExtractor()
            val layer0 = extractor.extractPageLayer(outDoc, 0)
            val layer1 = extractor.extractPageLayer(outDoc, 1)
            assertTrue("Page 1 header token must be selectable", layer0.fullText.contains("QuarterlyHeaderLink"))
            assertTrue("Page 1 overlap token must be selectable", layer0.fullText.contains("PurpleMiddleOverlap"))
            assertTrue("Page 1 bottom token must be selectable", layer0.fullText.contains("BottomHyperlinkReceipt"))
            // Overlap deduplication: PurpleMiddleOverlap must appear ONCE, not duplicated!
            val overlapOccurrences = Regex("PurpleMiddleOverlap").findAll(layer0.fullText).count()
            assertEquals("Overlap token must be deduplicated cleanly to 1 occurrence", 1, overlapOccurrences)
            assertTrue("Page 2 tokens must be selectable", layer1.fullText.contains("InboxConfirmationMail"))
            assertTrue("Page 2 link token must be selectable", layer1.fullText.contains("BlueActionLinkEmail"))
        }

        // B. Run MANUAL mode (`eng`)
        page0StripCallIdx = 0
        val manualRes = engine.submit(
            ProcessingRequest(
                requestId = "pp-manual-eng",
                toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
                inputs = listOf(documentItemForFile(pdfFile, 2)),
                createdEpochMs = 1_700_000_000_002L,
                operationSpec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.MANUAL,
                    manualLanguageCodes = listOf("eng"),
                    outputBaseName = "pp_manual_out"
                )
            )
        )
        assertTrue("Manual English OCR must succeed, got $manualRes", manualRes is ProcessingResult.Success)
        val manualSummary = requireNotNull((manualRes as ProcessingResult.Success).ocrSummary)
        assertEquals(2, manualSummary.ocrProcessedPages)
        assertTrue(manualSummary.recognizedWordCount >= 5)
    }

    // ---------------------------------------------------------------------------------------------
    // 4. EXPLICIT FAILURE CATEGORIES (MISSING OSD / MISSING MODEL / CORRUPT MODEL / ZERO WORDS)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `tesseract engine reports explicit machine-readable failure categories for missing OSD, missing model, and corrupted traineddata`() = runBlocking {
        val realEngine = TesseractAndroidOcrEngine(silentLogger)
        val sampleBmp = Bitmap.createBitmap(240, 120, Bitmap.Config.ARGB_8888)
        Canvas(sampleBmp).apply {
            drawColor(Color.WHITE)
            drawTextBlock(this, "Diagnostic Sample", 12f, 64f, Color.BLACK, 24f)
        }
        try {
            val handle = AndroidBitmapOcrImageHandle(sampleBmp)
            val emptyParent = File(workDir, "empty_tess_root").apply { File(this, "tessdata").mkdirs() }

            // 1. Missing osd.traineddata -> OSD_MISSING
            val missingOsd = realEngine.detectPageScripts(
                OcrScriptDetectionRequest(
                    pageIndex = 0,
                    tessdataParentPath = emptyParent.absolutePath,
                    imageHandle = handle
                )
            )
            assertTrue(missingOsd.isUncertain)
            assertEquals(OcrFailureCategory.OSD_MISSING, missingOsd.failureCategory)
            assertEquals(false, missingOsd.osdInitSucceeded)

            // 2. Zero-byte corrupted osd.traineddata -> MODEL_CORRUPTED
            val corruptOsdFile = File(File(emptyParent, "tessdata"), "osd.traineddata")
            corruptOsdFile.writeBytes(ByteArray(0))
            val corruptOsd = realEngine.detectPageScripts(
                OcrScriptDetectionRequest(
                    pageIndex = 0,
                    tessdataParentPath = emptyParent.absolutePath,
                    imageHandle = handle
                )
            )
            assertTrue(corruptOsd.isUncertain)
            assertEquals(OcrFailureCategory.MODEL_CORRUPTED, corruptOsd.failureCategory)
            assertEquals(false, corruptOsd.osdInitSucceeded)

            // 3. Missing eng.traineddata -> MODEL_MISSING
            val engModel = requireNotNull(OcrLanguageCatalog.findModel("eng"))
            val missingEng = realEngine.recognizePage(
                OcrProcessingRequest(
                    pageIndex = 0,
                    models = listOf(engModel),
                    tessdataParentPath = emptyParent.absolutePath,
                    imageHandle = handle
                )
            )
            assertTrue("Missing model must return Failure, got $missingEng", missingEng is OcrProcessingResult.Failure)
            assertEquals(OcrFailureCategory.MODEL_MISSING, (missingEng as OcrProcessingResult.Failure).failureCategory)

            // 4. Zero-byte corrupted eng.traineddata -> MODEL_CORRUPTED
            File(File(emptyParent, "tessdata"), "eng.traineddata").writeBytes(ByteArray(0))
            val corruptEng = realEngine.recognizePage(
                OcrProcessingRequest(
                    pageIndex = 0,
                    models = listOf(engModel),
                    tessdataParentPath = emptyParent.absolutePath,
                    imageHandle = handle
                )
            )
            assertTrue("Corrupt model must return Failure, got $corruptEng", corruptEng is OcrProcessingResult.Failure)
            assertEquals(OcrFailureCategory.MODEL_CORRUPTED, (corruptEng as OcrProcessingResult.Failure).failureCategory)
        } finally {
            sampleBmp.recycle()
        }
    }

    @Test
    fun `zero-word recognition on visible scanned page records ZERO_WORDS_RECOGNIZED diagnostic category`() = runBlocking {
        val pdfFile = createSyntheticPpEquivalentPdf("pp_zero_words_fixture.pdf")
        val modelManager = createModelManagerWithPreinstalled(setOf("eng"))

        val zeroEngine = object : OcrProcessingEngine {
            override val engineName: String = "ZeroWordsFakeEngine"
            override suspend fun detectPageScripts(request: OcrScriptDetectionRequest) =
                OcrPageScriptDetection(request.pageIndex, emptyList(), isUncertain = true)

            override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult {
                return OcrProcessingResult.Success(
                    OcrPageResult(
                        pageIndex = request.pageIndex,
                        fullText = "",
                        words = emptyList(),
                        lines = emptyList(),
                        averageConfidence = null,
                        detectedScripts = emptyList(),
                        appliedModelCodes = request.models.map { it.code },
                        variantsAttempted = 3,
                        psmModesAttempted = listOf(3, 6, 11),
                        perPassWordCounts = listOf(0, 0, 0),
                        perPassMeanConfidences = listOf(null, null, null),
                        tesseractInitSucceeded = true
                    )
                )
            }
        }

        val container = WorkspaceContainer(context)
        val ocrOp = OcrPdfOperation(
            context = context,
            fileIo = container.pdfFileIo,
            modelManager = modelManager,
            ocrEngine = zeroEngine,
            textLayerWriter = container.searchablePdfTextLayerWriter,
            logger = silentLogger
        )
        val engine = DefaultProcessingEngine(
            toolRegistry = container.toolRegistry,
            localProvider = PdfBoxLocalProcessingProvider(container.pdfFileIo, silentLogger, ocrOp, emptyList()),
            cloudProvider = UnconfiguredCloudProcessingProvider(),
            outputVerifier = container.outputVerifier,
            jobRepository = container.processingJobRepository,
            logger = silentLogger
        )

        val res = engine.submit(
            ProcessingRequest(
                requestId = "pp-zero-words",
                toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
                inputs = listOf(documentItemForFile(pdfFile, 2)),
                createdEpochMs = 1_700_000_000_003L,
                operationSpec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.MANUAL,
                    manualLanguageCodes = listOf("eng"),
                    outputBaseName = "pp_zero_out"
                )
            )
        )
        assertTrue("Operation completes with honest diagnostics, got $res", res is ProcessingResult.Success)
        val summary = requireNotNull((res as ProcessingResult.Success).ocrSummary)
        assertEquals(listOf(0, 1), summary.zeroWordOcrPages)
        assertTrue(summary.perPageDiagnostics.all { it.hadZeroWordsDespiteVisibleContent })
        assertTrue(summary.perPageDiagnostics.all { it.failureCategory == OcrFailureCategory.ZERO_WORDS_RECOGNIZED })
    }

    // ---------------------------------------------------------------------------------------------
    // 5. MIXED DIGITAL + SCANNED PAGE PRESERVATION
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `mixed digital and scanned document preserves digital text while OCRing scanned page`() = runBlocking {
        val mixedFile = File(workDir, "mixed_digital_plus_scan.pdf")
        PDDocument().use { doc ->
            // Page 1: Pure digital text page
            val digitalPage = PDPage(PDRectangle.A4)
            doc.addPage(digitalPage)
            PDPageContentStream(doc, digitalPage).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA_BOLD, 16f)
                cs.newLineAtOffset(60f, 720f)
                cs.showText("OriginalDigitalHeading PreservedVerbatim")
                cs.endText()
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA, 12f)
                cs.newLineAtOffset(60f, 690f)
                cs.showText("This page already contains crisp selectable digital PDF text.")
                cs.endText()
            }

            // Page 2: Image-only scanned page
            val scannedPage = PDPage(PDRectangle.A4)
            doc.addPage(scannedPage)
            val bmp = Bitmap.createBitmap(800, 1130, Bitmap.Config.ARGB_8888)
            try {
                Canvas(bmp).apply {
                    drawColor(Color.WHITE)
                    drawTextBlock(this, "ScannedAppendixPage Token", 40f, 220f, Color.rgb(37, 99, 235), 32f)
                }
                val pdImg = LosslessFactory.createFromImage(doc, bmp)
                PDPageContentStream(doc, scannedPage).use { cs ->
                    cs.drawImage(pdImg, 0f, 0f, PDRectangle.A4.width, PDRectangle.A4.height)
                }
            } finally {
                bmp.recycle()
            }
            doc.save(mixedFile)
        }

        val modelManager = createModelManagerWithPreinstalled(setOf("eng"))
        val fakeEngine = object : OcrProcessingEngine {
            override val engineName: String = "MixedFakeEngine"
            override suspend fun detectPageScripts(request: OcrScriptDetectionRequest) =
                OcrPageScriptDetection(request.pageIndex, listOf(OcrDetectedScript("Latin", 0.95f, "eng")))

            override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult {
                val words = listOf(
                    OcrTextWord("ScannedAppendixToken", OcrBoundingBox(0.08f, 0.18f, 0.56f, 0.23f), 93f)
                )
                val lines = OcrMixedContentMerger.buildLinesFromWords(words)
                return OcrProcessingResult.Success(
                    OcrPageResult(
                        pageIndex = request.pageIndex,
                        fullText = lines.joinToString("\n") { it.text },
                        words = words,
                        lines = lines,
                        averageConfidence = 93f,
                        detectedScripts = emptyList(),
                        appliedModelCodes = request.models.map { it.code }
                    )
                )
            }
        }

        val container = WorkspaceContainer(context)
        val ocrOp = OcrPdfOperation(
            context = context,
            fileIo = container.pdfFileIo,
            modelManager = modelManager,
            ocrEngine = fakeEngine,
            textLayerWriter = container.searchablePdfTextLayerWriter,
            logger = silentLogger
        )
        val engine = DefaultProcessingEngine(
            toolRegistry = container.toolRegistry,
            localProvider = PdfBoxLocalProcessingProvider(container.pdfFileIo, silentLogger, ocrOp, emptyList()),
            cloudProvider = UnconfiguredCloudProcessingProvider(),
            outputVerifier = container.outputVerifier,
            jobRepository = container.processingJobRepository,
            logger = silentLogger
        )

        val result = engine.submit(
            ProcessingRequest(
                requestId = "mixed-preserve",
                toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
                inputs = listOf(documentItemForFile(mixedFile, 2)),
                createdEpochMs = 1_700_000_000_004L,
                operationSpec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.MANUAL,
                    manualLanguageCodes = listOf("eng"),
                    outputBaseName = "mixed_preserve_out"
                )
            )
        )
        assertTrue("Expected Success, got $result", result is ProcessingResult.Success)
        val success = result as ProcessingResult.Success
        val summary = requireNotNull(success.ocrSummary)
        assertEquals(1, summary.embeddedTextPreservedPages)
        assertEquals(1, summary.ocrProcessedPages)

        val outFile = container.pdfFileIo.materializeInput(
            success.outputUriReferences.first(),
            workDir,
            "mixed_verify"
        ).getOrThrow()
        PDDocument.load(outFile).use { outDoc ->
            val allText = PDFTextStripper().getText(outDoc)
            assertTrue("Digital page text preserved", allText.contains("OriginalDigitalHeading"))
            assertTrue("Scanned page OCR text embedded", allText.contains("ScannedAppendixToken"))
        }
    }
}
