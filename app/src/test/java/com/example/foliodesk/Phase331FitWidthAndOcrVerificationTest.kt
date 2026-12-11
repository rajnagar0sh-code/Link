package com.example.foliodesk

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.BuildConfig
import com.example.foliodesk.core.shared.domain.model.DocumentItem
import com.example.foliodesk.core.shared.domain.model.DocumentMetadata
import com.example.foliodesk.core.shared.domain.model.DocumentSource
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode
import com.example.foliodesk.core.shared.domain.model.ToolAvailability
import com.example.foliodesk.core.shared.domain.registry.Phase1ToolCatalog
import com.example.foliodesk.core.shared.domain.viewer.PdfFitMode
import com.example.foliodesk.core.shared.domain.viewer.PdfLayoutMetrics
import com.example.foliodesk.core.shared.domain.viewer.PdfPageGeometry
import com.example.foliodesk.core.shared.domain.viewer.PdfPageLayoutMath
import com.example.foliodesk.core.shared.domain.viewer.PdfPanOffset
import com.example.foliodesk.core.shared.domain.viewer.PdfViewportCalculator
import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import com.example.foliodesk.core.shared.ocr.OcrDetectedScript
import com.example.foliodesk.core.shared.ocr.OcrFailureCategory
import com.example.foliodesk.core.shared.ocr.OcrLanguageCatalog
import com.example.foliodesk.core.shared.ocr.OcrLanguageMode
import com.example.foliodesk.core.shared.ocr.OcrMixedContentMerger
import com.example.foliodesk.core.shared.ocr.OcrModelDefinition
import com.example.foliodesk.core.shared.ocr.OcrModelDownloadResult
import com.example.foliodesk.core.shared.ocr.OcrModelInfo
import com.example.foliodesk.core.shared.ocr.OcrModelInstallState
import com.example.foliodesk.core.shared.ocr.OcrModelManager
import com.example.foliodesk.core.shared.ocr.OcrPageResult
import com.example.foliodesk.core.shared.ocr.OcrPageScriptDetection
import com.example.foliodesk.core.shared.ocr.OcrProcessingEngine
import com.example.foliodesk.core.shared.ocr.OcrProcessingRequest
import com.example.foliodesk.core.shared.ocr.OcrProcessingResult
import com.example.foliodesk.core.shared.ocr.OcrScriptDetectionRequest
import com.example.foliodesk.core.shared.ocr.OcrTextWord
import com.example.foliodesk.core.shared.ocr.UnavailableHandwritingOcrProvider
import com.example.foliodesk.core.shared.processing.DefaultProcessingEngine
import com.example.foliodesk.core.shared.processing.ExpectedOutputCheck
import com.example.foliodesk.core.shared.processing.OutputVerificationResult
import com.example.foliodesk.core.shared.processing.OutputVerificationSpec
import com.example.foliodesk.core.shared.processing.PdfOperationSpec
import com.example.foliodesk.core.shared.processing.ProcessingRequest
import com.example.foliodesk.core.shared.processing.ProcessingResult
import com.example.foliodesk.core.shared.processing.UnconfiguredCloudProcessingProvider
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.example.foliodesk.di.WorkspaceContainer
import com.example.foliodesk.platform.android.ocr.OcrPdfOperation
import com.example.foliodesk.platform.android.ocr.SearchablePdfTextLayerWriter
import com.example.foliodesk.platform.android.pdf.PdfDocumentInfo
import com.example.foliodesk.platform.android.pdf.PdfOpenResult
import com.example.foliodesk.platform.android.pdf.PdfRenderedPage
import com.example.foliodesk.platform.android.pdf.PdfViewerEngine
import com.example.foliodesk.platform.android.processing.PdfBoxLocalProcessingProvider
import com.example.foliodesk.platform.android.processing.PdfBoxOutputVerifier
import com.example.foliodesk.presentation.brand.BrandIdentity
import com.example.foliodesk.presentation.state.PdfViewerUiState
import com.example.foliodesk.presentation.state.PdfViewerViewModel
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import kotlin.math.abs

/**
 * Phase 3.3.1 regression verification suite covering:
 * 1. Layout-aware Fit Width across ALL 4 layouts (`SINGLE_PAGE`, `CONTINUOUS_VERTICAL`,
 *    `CONTINUOUS_HORIZONTAL`, `TWO_PAGE_SPREAD`), all page aspect ratios (A4 portrait, A4 landscape,
 *    square, very wide, very tall), mixed-size multi-page documents, cover page, paired spreads with
 *    different page sizes, unpaired trailing page, zero 1.35x fallback, 1% width accuracy tolerance,
 *    Fit Page independence, and full ViewModel lifecycle (repeated clicks, navigation, resize,
 *    orientation swap, and layout switching).
 * 2. Safe sideways-raster OCR refusal (`OcrFailureCategory.ROTATED_RASTER_COORDINATE_UNVERIFIED`)
 *    on a deterministic A4 `/Rotate = 0` sideways-90° raster fixture (preserving original input and
 *    publishing zero misleading artifacts), alongside upright image-only PDF regression verification.
 * 3. Structured [com.example.foliodesk.core.shared.ocr.TextLayerEmbeddingReport] diagnostics and
 *    strict [PdfBoxOutputVerifier] failure stage separation (all embedded, empty skipped, unsupported
 *    glyphs rejected, invalid geometry rejected, write failures counted, significant embedding loss
 *    blocking success, and extraction mismatch reported without leaking document text).
 * 4. Phase 3.3.1 versioning (`0.3.3.1-dev`, `versionCode = 14`, `Phase 3.3.1`) and 53-tool guardrails.
 *
 * Note: Tests using fake [OcrProcessingEngine] verify pipeline orchestration, safety gates, and
 * PDFBox text-layer embedding/verification deterministically; they do NOT claim native Android
 * Tesseract JNI execution.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Phase331FitWidthAndOcrVerificationTest {

    private lateinit var context: Context
    private lateinit var workDir: File
    private lateinit var tessdataParentDir: File

    private val loggedMessages = mutableListOf<String>()
    private val capturingLogger = object : DiagnosticLogger {
        override fun info(tag: String, message: String) {
            loggedMessages.add("I/$tag: $message")
        }

        override fun warn(tag: String, message: String) {
            loggedMessages.add("W/$tag: $message")
        }

        override fun error(tag: String, message: String) {
            loggedMessages.add("E/$tag: $message")
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)
        loggedMessages.clear()
        workDir = File(context.cacheDir, "phase331_test_${System.nanoTime()}").apply { mkdirs() }
        tessdataParentDir = File(workDir, "tess_root").apply {
            File(this, "tessdata").mkdirs()
        }
    }

    @After
    fun tearDown() {
        workDir.deleteRecursively()
    }

    // ---------------------------------------------------------------------------------------------
    // 1. VERSIONING & CATALOG GUARDRAILS (PHASE 3.3.1)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `versioning matches Phase 3_3_1 and preserves applicationId, 53-tool catalog, and honest handwriting status`() {
        assertEquals("Phase 3.3.1", BrandIdentity.RELEASE_PHASE)
        assertEquals("0.3.3.1-dev", BrandIdentity.VERSION_LABEL)
        assertEquals("0.3.3.1-dev", BuildConfig.VERSION_NAME)
        assertEquals(14, BuildConfig.VERSION_CODE)
        assertEquals("com.aistudio.foliodesk.vkmqrx", BuildConfig.APPLICATION_ID)

        val tools = Phase1ToolCatalog.entries
        assertEquals(53, tools.size)
        assertEquals(16, tools.count { it.availability == ToolAvailability.AVAILABLE })
        assertEquals(37, tools.count { it.availability == ToolAvailability.PLANNED })

        val hw = UnavailableHandwritingOcrProvider()
        assertFalse(hw.descriptor.isAvailableOffline)
    }

    // ---------------------------------------------------------------------------------------------
    // 2. FIT WIDTH — ZERO 1.35x FALLBACK & EXACT GEOMETRY ACROSS ALL 4 LAYOUTS & PAGE SHAPES
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `calculateFitWidthZoom never applies arbitrary 1_35x magnification when page already fills width`() {
        // Portrait phone viewport (1080 x 1920): landscape, square, wide, and A4 portrait pages
        // all touch left/right edges at 1.0x -> Fit Width MUST remain 1.0x!
        val alreadyFullWidthShapes = listOf(
            "A4 portrait" to (595 to 842),
            "A4 landscape" to (842 to 595),
            "Square" to (600 to 600),
            "Very wide" to (1200 to 400)
        )
        for ((label, dims) in alreadyFullWidthShapes) {
            val z = PdfViewportCalculator.calculateFitWidthZoom(
                viewportWidthPx = 1080f,
                viewportHeightPx = 1920f,
                pageWidthPts = dims.first,
                pageHeightPts = dims.second
            )
            assertEquals("$label already fills 1080x1920 width -> must stay 1.0x (no 1.35x bump)", 1.0f, z, 0.005f)
        }

        // Very tall page (360x1400) in portrait viewport (1080x1920) is height-constrained at 1.0x:
        // baseH = 1920, baseW = 1920 * (360/1400) = 493.71 -> exact ratio = 1080 / 493.71 = 2.1875x
        val tallZoom = PdfViewportCalculator.calculateFitWidthZoom(1080f, 1920f, 360, 1400)
        assertEquals(1080f / (1920f * 360f / 1400f), tallZoom, 0.01f)

        // Landscape viewport (1920 x 1080) with A4 portrait (595x842):
        // baseH = 1080, baseW = 1080 * (595/842) = 763.18 -> exact ratio = 1920 / 763.18 = 2.5158x
        val portraitInLandscapeZoom = PdfViewportCalculator.calculateFitWidthZoom(1920f, 1080f, 595, 842)
        assertEquals(1920f / (1080f * 595f / 842f), portraitInLandscapeZoom, 0.01f)
    }

    @Test
    fun `layout-aware Fit Width fits within 1 percent of usable width across all 4 layouts, aspect ratios, and viewports`() {
        val pageShapes = listOf(
            "A4_portrait" to PdfPageGeometry(0, 595, 842),
            "A4_landscape" to PdfPageGeometry(0, 842, 595),
            "Square" to PdfPageGeometry(0, 600, 600),
            "Very_wide" to PdfPageGeometry(0, 1200, 400),
            "Very_tall" to PdfPageGeometry(0, 360, 1400)
        )
        val viewports = listOf(
            "Phone_portrait" to (1080f to 1920f),
            "Phone_landscape" to (1920f to 1080f),
            "Tablet_portrait" to (1600f to 2400f),
            "Tablet_landscape" to (2400f to 1500f)
        )

        for ((vpName, vp) in viewports) {
            for ((shapeName, geom) in pageShapes) {
                for (mode in PdfPageLayoutMode.entries) {
                    val pages = List(4) { idx -> geom.copy(pageIndex = idx) }
                    val metrics = buildMetrics(mode, vp.first, vp.second, pages, currentPageIndex = 1)
                    val target = PdfViewportCalculator.calculateFitWidthTarget(metrics, focusPageIndex = 1)

                    assertTrue(
                        "$vpName/$shapeName/$mode zoom must be in [MIN_ZOOM, MAX_ZOOM], got ${target.zoomScale}",
                        target.zoomScale in PdfViewportCalculator.MIN_ZOOM..PdfViewportCalculator.MAX_ZOOM
                    )

                    // If not clamped by MAX_ZOOM, scaled width MUST be within 1% of usable width!
                    val rawRatio = target.usableWidthPx / target.baseContentWidthPx
                    if (rawRatio <= PdfViewportCalculator.MAX_ZOOM) {
                        val relError = abs(target.scaledContentWidthPx - target.usableWidthPx) / target.usableWidthPx
                        assertTrue(
                            "$vpName/$shapeName/$mode Fit Width drifted by ${relError * 100f}% " +
                                "(scaled=${target.scaledContentWidthPx}, usable=${target.usableWidthPx}, z=${target.zoomScale})",
                            relError <= 0.01f
                        )
                    }

                    // If base width already fills usable width, Fit Width MUST stay at 1.0x (never 1.35x!)
                    if (target.baseContentWidthPx >= target.usableWidthPx - 1f) {
                        assertEquals(
                            "$vpName/$shapeName/$mode already full width -> must stay 1.0x",
                            1.0f,
                            target.zoomScale,
                            0.005f
                        )
                    }

                    // Horizontal pan must always be centered (0f)
                    assertEquals("$vpName/$shapeName/$mode Fit Width must center horizontally", 0f, target.panOffset.x, 0.01f)
                }
            }
        }
    }

    @Test
    fun `two-page spread Fit Width handles cover page, mixed-size pairs, and unpaired last page accurately`() {
        // 6-page mixed document -> rows: [0] cover, [1,2] mixed pair, [3,4] portrait pair, [5] unpaired last
        val mixedPages = listOf(
            PdfPageGeometry(0, 595, 842),   // Cover (single)
            PdfPageGeometry(1, 595, 842),   // Spread 1 left (portrait)
            PdfPageGeometry(2, 842, 595),   // Spread 1 right (landscape)
            PdfPageGeometry(3, 600, 600),   // Spread 2 left (square)
            PdfPageGeometry(4, 1200, 400),  // Spread 2 right (very wide)
            PdfPageGeometry(5, 360, 1400)   // Trailing unpaired page (very tall)
        )
        val rows = PdfPageLayoutMath.computeSpreadRows(mixedPages.size)
        assertEquals(listOf(0), rows[0].pageIndices)
        assertEquals(listOf(1, 2), rows[1].pageIndices)
        assertEquals(listOf(3, 4), rows[2].pageIndices)
        assertEquals(listOf(5), rows[3].pageIndices)

        val metrics = buildMetrics(
            mode = PdfPageLayoutMode.TWO_PAGE_SPREAD,
            viewportW = 1920f,
            viewportH = 1080f,
            pages = mixedPages,
            currentPageIndex = 0
        )

        // Cover page (lone page at 68% of rowAvailW at 1.0x) -> scales to ~1.47x to fill usable width cleanly!
        val coverTarget = PdfViewportCalculator.calculateFitWidthTarget(metrics, focusPageIndex = 0)
        assertTrue("Cover page must scale up from 68% to fill spread width", coverTarget.zoomScale in 1.44f..1.50f)
        assertEquals(coverTarget.usableWidthPx, coverTarget.scaledContentWidthPx, coverTarget.usableWidthPx * 0.01f)

        // Mixed-size paired spread [1, 2] already spans rowAvailW at 1.0x -> stays at 1.0x!
        val mixedPairTarget = PdfViewportCalculator.calculateFitWidthTarget(metrics, focusPageIndex = 1)
        assertEquals("Paired mixed-size spread must stay 1.0x", 1.0f, mixedPairTarget.zoomScale, 0.005f)
        assertEquals(mixedPairTarget.usableWidthPx, mixedPairTarget.scaledContentWidthPx, mixedPairTarget.usableWidthPx * 0.01f)

        // Accessing via right-hand page index 2 resolves the same spread row [1, 2]
        val mixedPairRightTarget = PdfViewportCalculator.calculateFitWidthTarget(metrics, focusPageIndex = 2)
        assertEquals(mixedPairTarget.zoomScale, mixedPairRightTarget.zoomScale, 0.001f)

        // Unpaired last page (page 5) -> scales cleanly from 68% to fill usable spread width within 1%
        val trailingTarget = PdfViewportCalculator.calculateFitWidthTarget(metrics, focusPageIndex = 5)
        assertTrue("Unpaired last page must scale to fill spread width", trailingTarget.zoomScale in 1.44f..1.50f)
        assertEquals(trailingTarget.usableWidthPx, trailingTarget.scaledContentWidthPx, trailingTarget.usableWidthPx * 0.01f)
    }

    @Test
    fun `viewer ViewModel Fit Width lifecycle stays accurate across repeated taps, navigation, resize, rotation, layout switch, and Fit Page independence`() {
        val mixedPages = listOf(
            PdfPageGeometry(0, 595, 842),   // Portrait A4
            PdfPageGeometry(1, 842, 595),   // Landscape A4
            PdfPageGeometry(2, 360, 1400),  // Very tall narrow
            PdfPageGeometry(3, 1200, 400)   // Very wide banner
        )
        val container = WorkspaceContainer(context)
        val fakeEngine = FakeMultiGeometryPdfEngine(mixedPages)
        val viewModel = PdfViewerViewModel(
            container = container,
            initialDocumentId = null,
            initialUriReference = "content://foliodesk/test/mixed_fit_width.pdf",
            highResDebounceMs = 0L,
            viewerEngineOverride = fakeEngine
        )
        val ready = awaitReady(viewModel)
        assertEquals(PdfFitMode.FIT_PAGE, ready.fitMode)
        assertEquals(1.0f, ready.zoomScale, 0.005f)

        // 1. Landscape viewport in SINGLE_PAGE on Portrait A4 -> Fit Width scales accurately (~2.45x)
        viewModel.setPageLayoutMode(PdfPageLayoutMode.SINGLE_PAGE)
        viewModel.updateViewportSize(widthPx = 1920f, heightPx = 1080f, density = 3f)
        viewModel.fitToWidth()
        val afterFirstFitWidth = viewModel.uiState.value as PdfViewerUiState.Ready
        assertEquals(PdfFitMode.FIT_WIDTH, afterFirstFitWidth.fitMode)
        val expectedP0Landscape = PdfViewportCalculator.calculateFitWidthTarget(
            viewModel.buildLayoutMetrics(afterFirstFitWidth),
            focusPageIndex = 0
        )
        assertEquals(expectedP0Landscape.zoomScale, afterFirstFitWidth.zoomScale, 0.01f)
        assertTrue("Portrait page in 1920x1080 must scale > 2.0x to fit width", afterFirstFitWidth.zoomScale > 2.0f)

        // 2. Repeated Fit Width activation must remain idempotent (never grows!)
        viewModel.fitToWidth()
        viewModel.fitToWidth()
        val afterRepeated = viewModel.uiState.value as PdfViewerUiState.Ready
        assertEquals(afterFirstFitWidth.zoomScale, afterRepeated.zoomScale, 0.005f)
        assertEquals(afterFirstFitWidth.panOffset.x, afterRepeated.panOffset.x, 0.5f)
        assertEquals(afterFirstFitWidth.panOffset.y, afterRepeated.panOffset.y, 0.5f)

        // 3. Navigating to Landscape page (page 1) in Fit Width recalculates accurately (~1.30x instead of keeping ~2.45x!)
        viewModel.goToPage(1)
        val onLandscapePage = viewModel.uiState.value as PdfViewerUiState.Ready
        assertEquals(PdfFitMode.FIT_WIDTH, onLandscapePage.fitMode)
        val expectedP1Landscape = PdfViewportCalculator.calculateFitWidthTarget(
            viewModel.buildLayoutMetrics(onLandscapePage),
            focusPageIndex = 1
        )
        assertEquals(expectedP1Landscape.zoomScale, onLandscapePage.zoomScale, 0.01f)
        assertTrue(
            "Landscape page Fit Width (${onLandscapePage.zoomScale}) must be smaller than portrait page Fit Width (${afterFirstFitWidth.zoomScale})",
            onLandscapePage.zoomScale < afterFirstFitWidth.zoomScale
        )

        // 4. Device orientation swap (landscape 1920x1080 -> portrait 1080x1920):
        // Landscape A4 in portrait viewport ALREADY fills width -> Fit Width drops cleanly to 1.0x!
        viewModel.updateViewportSize(widthPx = 1080f, heightPx = 1920f, density = 3f)
        val afterRotateToPortrait = viewModel.uiState.value as PdfViewerUiState.Ready
        assertEquals(PdfFitMode.FIT_WIDTH, afterRotateToPortrait.fitMode)
        assertEquals("Landscape page in portrait viewport must stay at 1.0x (no 1.35x fallback!)", 1.0f, afterRotateToPortrait.zoomScale, 0.01f)

        // 5. Navigating to Very Tall narrow page (page 2, 360x1400) in portrait viewport -> scales to fill width (~2.2x)
        viewModel.goToPage(2)
        val onTallPage = viewModel.uiState.value as PdfViewerUiState.Ready
        assertEquals(PdfFitMode.FIT_WIDTH, onTallPage.fitMode)
        val expectedTall = PdfViewportCalculator.calculateFitWidthTarget(
            viewModel.buildLayoutMetrics(onTallPage),
            focusPageIndex = 2
        )
        assertEquals(expectedTall.zoomScale, onTallPage.zoomScale, 0.01f)
        assertTrue("Very tall narrow page must scale > 2.0x to fit width", onTallPage.zoomScale > 2.0f)

        // 6. Switching layout modes while in Fit Width recalculates for each layout's actual geometry!
        viewModel.setPageLayoutMode(PdfPageLayoutMode.CONTINUOUS_VERTICAL)
        val inVertical = viewModel.uiState.value as PdfViewerUiState.Ready
        assertEquals(PdfFitMode.FIT_WIDTH, inVertical.fitMode)
        assertEquals("Continuous Vertical Fit Width must be 1.0x", 1.0f, inVertical.zoomScale, 0.01f)

        viewModel.setPageLayoutMode(PdfPageLayoutMode.TWO_PAGE_SPREAD)
        val inSpreadPaired = viewModel.uiState.value as PdfViewerUiState.Ready
        assertEquals(PdfFitMode.FIT_WIDTH, inSpreadPaired.fitMode)
        // Page 2 is in paired spread row [1, 2] -> 1.0x
        assertEquals("Two-Page Spread paired row Fit Width must be 1.0x", 1.0f, inSpreadPaired.zoomScale, 0.01f)

        // Jump to cover page 0 in Two-Page Spread -> lone page scales up to fill spread width
        viewModel.goToPage(0)
        val inSpreadCover = viewModel.uiState.value as PdfViewerUiState.Ready
        assertEquals(PdfFitMode.FIT_WIDTH, inSpreadCover.fitMode)
        val expectedSpreadCover = PdfViewportCalculator.calculateFitWidthTarget(
            viewModel.buildLayoutMetrics(inSpreadCover),
            focusPageIndex = 0
        )
        assertEquals(expectedSpreadCover.zoomScale, inSpreadCover.zoomScale, 0.01f)
        assertTrue("Cover page in spread Fit Width should scale to ~1.47x", inSpreadCover.zoomScale in 1.44f..1.50f)

        // Switch to Continuous Horizontal on landscape viewport -> portrait cover page fills width accurately
        viewModel.updateViewportSize(widthPx = 1920f, heightPx = 1080f, density = 3f)
        viewModel.setPageLayoutMode(PdfPageLayoutMode.CONTINUOUS_HORIZONTAL)
        val inHorizontal = viewModel.uiState.value as PdfViewerUiState.Ready
        assertEquals(PdfFitMode.FIT_WIDTH, inHorizontal.fitMode)
        val expectedHorizontal = PdfViewportCalculator.calculateFitWidthTarget(
            viewModel.buildLayoutMetrics(inHorizontal),
            focusPageIndex = 0
        )
        assertEquals(expectedHorizontal.zoomScale, inHorizontal.zoomScale, 0.01f)

        // 7. Fit Page remains completely distinct from Fit Width: resets cleanly to 1.0x + Pan Zero
        viewModel.fitToPage()
        val afterFitPage = viewModel.uiState.value as PdfViewerUiState.Ready
        assertEquals(PdfFitMode.FIT_PAGE, afterFitPage.fitMode)
        assertEquals(1.0f, afterFitPage.zoomScale, 0.005f)
        assertEquals(PdfPanOffset.Zero, afterFitPage.panOffset)
    }

    // ---------------------------------------------------------------------------------------------
    // 3. ROTATED RASTER OCR SAFETY GATE + UPRIGHT IMAGE-ONLY PDF REGRESSION
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `sideways 90-degree raster A4 Rotate-0 fixture fails safely with ROTATED_RASTER_COORDINATE_UNVERIFIED in both auto and manual modes without modifying original`() = runBlocking {
        // Deterministic rotated-routine fixture: A4 (595x842), /Rotate = 0, single full-page raster
        // image with text drawn rotated 90° sideways, zero embedded text layer.
        val fixturePdf = createSideways90RoutineA4Fixture("provisional_routine_fixture.pdf")
        val originalBytes = fixturePdf.readBytes()
        val modelManager = FakeInstalledModelManager(tessdataParentDir, setOf("osd", "eng"))

        val sidewaysOsdEngine = object : OcrProcessingEngine {
            override val engineName: String = "SidewaysOsdFakeEngine"
            override suspend fun detectPageScripts(request: OcrScriptDetectionRequest): OcrPageScriptDetection =
                OcrPageScriptDetection(
                    pageIndex = request.pageIndex,
                    detectedScripts = listOf(OcrDetectedScript("Latin", 0.95f)),
                    orientationDegrees = 270,
                    rotateDegrees = 90,
                    orientationConfidence = 11.2f
                )

            override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult =
                OcrProcessingResult.Success(
                    OcrPageResult(
                        pageIndex = request.pageIndex,
                        fullText = "SHOULD_NOT_BE_PUBLISHED",
                        words = listOf(OcrTextWord("SHOULD_NOT_BE_PUBLISHED", OcrBoundingBox(0.1f, 0.1f, 0.5f, 0.2f), 90f)),
                        lines = emptyList(),
                        appliedModelCodes = listOf("eng")
                    )
                )
        }

        val container = WorkspaceContainer(context)
        val ocrOp = OcrPdfOperation(
            context = context,
            fileIo = container.pdfFileIo,
            modelManager = modelManager,
            ocrEngine = sidewaysOsdEngine,
            textLayerWriter = container.searchablePdfTextLayerWriter,
            logger = capturingLogger
        )
        val engine = DefaultProcessingEngine(
            toolRegistry = container.toolRegistry,
            localProvider = PdfBoxLocalProcessingProvider(container.pdfFileIo, capturingLogger, ocrOp, emptyList()),
            cloudProvider = UnconfiguredCloudProcessingProvider(),
            outputVerifier = container.outputVerifier,
            jobRepository = container.processingJobRepository,
            logger = capturingLogger
        )

        // A. Automatic language mode
        val autoResult = engine.submit(
            ProcessingRequest(
                requestId = "sideways-auto-331",
                toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
                inputs = listOf(documentItemForFile(fixturePdf, 1)),
                createdEpochMs = 1_700_000_000_100L,
                operationSpec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.AUTO_DETECT,
                    outputBaseName = "sideways_auto_out"
                )
            )
        )
        assertTrue("Auto mode must refuse sideways raster safely, got $autoResult", autoResult is ProcessingResult.Failure)
        val autoFailure = autoResult as ProcessingResult.Failure
        assertEquals(OcrFailureCategory.ROTATED_RASTER_COORDINATE_UNVERIFIED.name, autoFailure.error.code)
        assertTrue(autoFailure.error.userMessage.contains("Sideways scanned text was detected on page 1"))
        assertTrue(autoFailure.error.userMessage.contains("Your original PDF has not been changed."))

        // B. Manual language mode (with OSD locally installed)
        val manualResult = engine.submit(
            ProcessingRequest(
                requestId = "sideways-manual-331",
                toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
                inputs = listOf(documentItemForFile(fixturePdf, 1)),
                createdEpochMs = 1_700_000_000_200L,
                operationSpec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.MANUAL,
                    manualLanguageCodes = listOf("eng"),
                    outputBaseName = "sideways_manual_out"
                )
            )
        )
        assertTrue("Manual mode must also refuse sideways raster safely when OSD detects it, got $manualResult", manualResult is ProcessingResult.Failure)
        val manualFailure = manualResult as ProcessingResult.Failure
        assertEquals(OcrFailureCategory.ROTATED_RASTER_COORDINATE_UNVERIFIED.name, manualFailure.error.code)

        // Original input file must be byte-for-byte unchanged
        assertArrayEquals("Original input PDF must remain untouched", originalBytes, fixturePdf.readBytes())

        // Diagnostic logs recorded category + stage + orientation WITHOUT document text
        assertTrue(
            "Expected privacy-safe orientation_safety_gate diagnostic log",
            loggedMessages.any {
                it.contains("stage=orientation_safety_gate") &&
                    it.contains("ROTATED_RASTER_COORDINATE_UNVERIFIED") &&
                    it.contains("detectedRasterOrientationDeg=90")
            }
        )
        assertFalse(
            "Document text must never be logged",
            loggedMessages.any { it.contains("SHOULD_NOT_BE_PUBLISHED") }
        )
    }

    @Test
    fun `ordinary upright image-only PDF still completes OCR with verified searchable text and clean TextLayerEmbeddingReport`() = runBlocking {
        val uprightPdf = createUprightImageOnlyA4Pdf("upright_scan_331.pdf")
        val modelManager = FakeInstalledModelManager(tessdataParentDir, setOf("osd", "eng"))
        val secretPhrase = "ConfidentialInvoice9942"

        val uprightEngine = object : OcrProcessingEngine {
            override val engineName: String = "UprightFakeEngine"
            override suspend fun detectPageScripts(request: OcrScriptDetectionRequest): OcrPageScriptDetection =
                OcrPageScriptDetection(
                    pageIndex = request.pageIndex,
                    detectedScripts = listOf(OcrDetectedScript("Latin", 0.98f, suggestedLanguageCode = "eng")),
                    orientationDegrees = 0,
                    rotateDegrees = 0,
                    orientationConfidence = 12.0f
                )

            override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult {
                val words = listOf(
                    OcrTextWord(secretPhrase, OcrBoundingBox(0.10f, 0.14f, 0.48f, 0.19f), 96f),
                    OcrTextWord("VerifiedSummary", OcrBoundingBox(0.10f, 0.24f, 0.42f, 0.29f), 94f),
                    OcrTextWord("TotalAmount", OcrBoundingBox(0.10f, 0.34f, 0.38f, 0.39f), 95f)
                )
                return OcrProcessingResult.Success(
                    OcrPageResult(
                        pageIndex = request.pageIndex,
                        fullText = words.joinToString(" ") { it.text },
                        words = words,
                        lines = OcrMixedContentMerger.buildLinesFromWords(words),
                        averageConfidence = 95f,
                        appliedModelCodes = listOf("eng")
                    )
                )
            }
        }

        val container = WorkspaceContainer(context)
        val ocrOp = OcrPdfOperation(
            context = context,
            fileIo = container.pdfFileIo,
            modelManager = modelManager,
            ocrEngine = uprightEngine,
            textLayerWriter = container.searchablePdfTextLayerWriter,
            logger = capturingLogger
        )
        val engine = DefaultProcessingEngine(
            toolRegistry = container.toolRegistry,
            localProvider = PdfBoxLocalProcessingProvider(container.pdfFileIo, capturingLogger, ocrOp, emptyList()),
            cloudProvider = UnconfiguredCloudProcessingProvider(),
            outputVerifier = container.outputVerifier,
            jobRepository = container.processingJobRepository,
            logger = capturingLogger
        )

        val result = engine.submit(
            ProcessingRequest(
                requestId = "upright-ocr-331",
                toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
                inputs = listOf(documentItemForFile(uprightPdf, 1)),
                createdEpochMs = 1_700_000_000_300L,
                operationSpec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.AUTO_DETECT,
                    outputBaseName = "upright_out_331"
                )
            )
        )

        assertTrue("Upright scan must succeed, got $result", result is ProcessingResult.Success)
        val success = result as ProcessingResult.Success
        val diag = success.ocrSummary?.perPageDiagnostics?.firstOrNull()
        assertNotNull("Per-page diagnostics must be populated", diag)
        val report = diag!!.embeddingReport
        assertNotNull("Structured TextLayerEmbeddingReport must be attached", report)
        assertEquals(3, report!!.candidateWordsReceived)
        assertEquals(3, report.wordsSuccessfullyWritten)
        assertEquals(0, report.wordsSkipped)
        assertEquals(0, report.wordsRejectedUnsupportedGlyphs)
        assertEquals(0, report.wordsRejectedInvalidGeometry)
        assertEquals(0, report.textMatrixOrWriteFailures)
        assertEquals(3, report.wordsWithValidEmbeddedPositions)
        assertFalse(report.hasSignificantEmbeddingFailure)

        // Privacy check: raw user text must NEVER appear in diagnostic logs
        assertFalse(
            "Privacy invariant violated: raw document text appeared in logs!",
            loggedMessages.any { it.contains(secretPhrase) }
        )

        val outFile = container.pdfFileIo.materializeInput(
            success.outputUriReferences.first(),
            workDir,
            "upright_verify"
        ).getOrThrow()
        PDDocument.load(outFile).use { outDoc ->
            val extracted = PDFTextStripper().apply { sortByPosition = true }.getText(outDoc)
            assertTrue("Output PDF must contain searchable text", extracted.contains(secretPhrase))
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 4. STRUCTURED TEXT-LAYER EMBEDDING REPORT & VERIFIER FAILURE STAGE DIAGNOSTICS
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `TextLayerEmbeddingReport accurately tracks all embedded, empty skipped, unsupported glyphs, invalid geometry, and write failures`() {
        val writer = SearchablePdfTextLayerWriter(context, capturingLogger)

        // A. All words embedded cleanly
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.A4)
            doc.addPage(page)
            val bundle = writer.createFontBundle(doc)
            val words = listOf(
                OcrTextWord("AlphaToken", OcrBoundingBox(0.10f, 0.12f, 0.35f, 0.16f), 95f),
                OcrTextWord("BetaToken", OcrBoundingBox(0.10f, 0.22f, 0.35f, 0.26f), 94f),
                OcrTextWord("GammaToken", OcrBoundingBox(0.10f, 0.32f, 0.38f, 0.36f), 93f)
            )
            val report = writer.embedInvisibleTextLayerWithReport(
                document = doc,
                page = page,
                pageResult = OcrPageResult(0, "AlphaToken BetaToken GammaToken", words, emptyList()),
                fontBundle = bundle
            )
            assertEquals(3, report.candidateWordsReceived)
            assertEquals(3, report.wordsSuccessfullyWritten)
            assertEquals(0, report.wordsSkipped)
            assertEquals(0, report.wordsRejectedUnsupportedGlyphs)
            assertEquals(0, report.wordsRejectedInvalidGeometry)
            assertEquals(0, report.textMatrixOrWriteFailures)
            assertEquals(3, report.wordsWithValidEmbeddedPositions)
            assertFalse(report.hasSignificantEmbeddingFailure)
        }

        // B. Mixed batch: valid word + empty/control skipped + unsupported non-BMP glyph + invalid geometry
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.A4)
            doc.addPage(page)
            val bundle = writer.createFontBundle(doc)
            val mixedWords = listOf(
                OcrTextWord("ValidWord", OcrBoundingBox(0.10f, 0.12f, 0.35f, 0.16f), 95f),
                OcrTextWord("   \u0000\u0007  ", OcrBoundingBox(0.10f, 0.20f, 0.30f, 0.24f), 80f), // skipped empty/control
                OcrTextWord("\uD83D\uDE00\uD83D\uDE80", OcrBoundingBox(0.10f, 0.28f, 0.30f, 0.32f), 85f), // non-BMP unsupported glyphs
                OcrTextWord("InvertedBox", OcrBoundingBox(0.80f, 0.40f, 0.20f, 0.45f), 88f), // invalid geometry (right < left)
                OcrTextWord("NaNBox", OcrBoundingBox(Float.NaN, 0.50f, 0.40f, 0.55f), 88f) // invalid geometry (NaN)
            )
            val report = writer.embedInvisibleTextLayerWithReport(
                document = doc,
                page = page,
                pageResult = OcrPageResult(0, "mixed", mixedWords, emptyList()),
                fontBundle = bundle
            )
            assertEquals(5, report.candidateWordsReceived)
            assertEquals(1, report.wordsSuccessfullyWritten)
            assertEquals(1, report.wordsSkipped)
            assertEquals(1, report.wordsRejectedUnsupportedGlyphs)
            assertEquals(2, report.wordsRejectedInvalidGeometry)
            assertEquals(0, report.textMatrixOrWriteFailures)
            assertEquals(1, report.wordsWithValidEmbeddedPositions)
            assertTrue("1 of 5 written must flag significant embedding failure", report.hasSignificantEmbeddingFailure)
        }

        // C. Stream / write failure on closed document counted accurately without crashing
        val closedDoc = PDDocument()
        val orphanPage = PDPage(PDRectangle.A4)
        closedDoc.addPage(orphanPage)
        val bundleBeforeClose = writer.createFontBundle(closedDoc)
        closedDoc.close()
        val failWords = listOf(
            OcrTextWord("StreamFailOne", OcrBoundingBox(0.10f, 0.12f, 0.35f, 0.16f), 92f),
            OcrTextWord("StreamFailTwo", OcrBoundingBox(0.10f, 0.22f, 0.35f, 0.26f), 91f)
        )
        val streamFailReport = writer.embedInvisibleTextLayerWithReport(
            document = closedDoc,
            page = orphanPage,
            pageResult = OcrPageResult(0, "StreamFailOne StreamFailTwo", failWords, emptyList()),
            fontBundle = bundleBeforeClose
        )
        assertEquals(2, streamFailReport.candidateWordsReceived)
        assertEquals(0, streamFailReport.wordsSuccessfullyWritten)
        assertTrue("Closed stream must record textMatrixOrWriteFailures > 0", streamFailReport.textMatrixOrWriteFailures >= 1)
        assertTrue(streamFailReport.hasSignificantEmbeddingFailure)
    }

    @Test
    fun `OcrPdfOperation fails honestly with TEXT_LAYER_EMBEDDING_FAILED when recognized words fail to embed`() = runBlocking {
        val uprightPdf = createUprightImageOnlyA4Pdf("embed_failure_input.pdf")
        val originalBytes = uprightPdf.readBytes()
        val modelManager = FakeInstalledModelManager(tessdataParentDir, setOf("osd", "eng"))

        // Fake engine returns recognized words whose bounding boxes are all invalid -> 0 words embed!
        val invalidGeometryEngine = object : OcrProcessingEngine {
            override val engineName: String = "InvalidBoxFakeEngine"
            override suspend fun detectPageScripts(request: OcrScriptDetectionRequest): OcrPageScriptDetection =
                OcrPageScriptDetection(
                    pageIndex = request.pageIndex,
                    detectedScripts = listOf(OcrDetectedScript("Latin", 0.95f, suggestedLanguageCode = "eng")),
                    orientationDegrees = 0,
                    rotateDegrees = 0
                )

            override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult {
                val brokenWords = listOf(
                    OcrTextWord("UnembeddableOne", OcrBoundingBox(0.9f, 0.2f, 0.1f, 0.3f), 92f),
                    OcrTextWord("UnembeddableTwo", OcrBoundingBox(0.8f, 0.4f, 0.2f, 0.5f), 91f)
                )
                return OcrProcessingResult.Success(
                    OcrPageResult(
                        pageIndex = request.pageIndex,
                        fullText = "UnembeddableOne UnembeddableTwo",
                        words = brokenWords,
                        lines = emptyList(),
                        appliedModelCodes = listOf("eng")
                    )
                )
            }
        }

        val container = WorkspaceContainer(context)
        val ocrOp = OcrPdfOperation(
            context = context,
            fileIo = container.pdfFileIo,
            modelManager = modelManager,
            ocrEngine = invalidGeometryEngine,
            textLayerWriter = container.searchablePdfTextLayerWriter,
            logger = capturingLogger
        )
        val engine = DefaultProcessingEngine(
            toolRegistry = container.toolRegistry,
            localProvider = PdfBoxLocalProcessingProvider(container.pdfFileIo, capturingLogger, ocrOp, emptyList()),
            cloudProvider = UnconfiguredCloudProcessingProvider(),
            outputVerifier = container.outputVerifier,
            jobRepository = container.processingJobRepository,
            logger = capturingLogger
        )

        val result = engine.submit(
            ProcessingRequest(
                requestId = "embed-fail-331",
                toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
                inputs = listOf(documentItemForFile(uprightPdf, 1)),
                createdEpochMs = 1_700_000_000_400L,
                operationSpec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.AUTO_DETECT,
                    outputBaseName = "embed_fail_out"
                )
            )
        )

        assertTrue("Significant embedding failure must fail honestly, got $result", result is ProcessingResult.Failure)
        val failure = result as ProcessingResult.Failure
        assertEquals(OcrFailureCategory.TEXT_LAYER_EMBEDDING_FAILED.name, failure.error.code)
        assertTrue(failure.error.userMessage.contains("Text-layer embedding failed on page 1"))
        assertTrue(failure.error.userMessage.contains("invalid"))
        assertArrayEquals(originalBytes, uprightPdf.readBytes())

        // Also verify writer-level embedding failure (valid bounding boxes, unencodable glyphs)
        val unsupportedGlyphEngine = object : OcrProcessingEngine {
            override val engineName: String = "UnsupportedGlyphFakeEngine"
            override suspend fun detectPageScripts(request: OcrScriptDetectionRequest): OcrPageScriptDetection =
                OcrPageScriptDetection(
                    pageIndex = request.pageIndex,
                    detectedScripts = listOf(OcrDetectedScript("Latin", 0.95f, suggestedLanguageCode = "eng")),
                    orientationDegrees = 0,
                    rotateDegrees = 0
                )

            override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult {
                val glyphFailWords = listOf(
                    OcrTextWord("\uD83D\uDE00\uD83D\uDE80", OcrBoundingBox(0.10f, 0.20f, 0.35f, 0.25f), 92f),
                    OcrTextWord("\uD83D\uDE01\uD83D\uDE81", OcrBoundingBox(0.10f, 0.30f, 0.35f, 0.35f), 91f)
                )
                return OcrProcessingResult.Success(
                    OcrPageResult(
                        pageIndex = request.pageIndex,
                        fullText = "\uD83D\uDE00\uD83D\uDE80 \uD83D\uDE01\uD83D\uDE81",
                        words = glyphFailWords,
                        lines = emptyList(),
                        appliedModelCodes = listOf("eng")
                    )
                )
            }
        }
        val glyphOcrOp = OcrPdfOperation(
            context = context,
            fileIo = container.pdfFileIo,
            modelManager = modelManager,
            ocrEngine = unsupportedGlyphEngine,
            textLayerWriter = container.searchablePdfTextLayerWriter,
            logger = capturingLogger
        )
        val glyphEngine = DefaultProcessingEngine(
            toolRegistry = container.toolRegistry,
            localProvider = PdfBoxLocalProcessingProvider(container.pdfFileIo, capturingLogger, glyphOcrOp, emptyList()),
            cloudProvider = UnconfiguredCloudProcessingProvider(),
            outputVerifier = container.outputVerifier,
            jobRepository = container.processingJobRepository,
            logger = capturingLogger
        )
        val glyphResult = glyphEngine.submit(
            ProcessingRequest(
                requestId = "embed-glyph-fail-331",
                toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
                inputs = listOf(documentItemForFile(uprightPdf, 1)),
                createdEpochMs = 1_700_000_000_410L,
                operationSpec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.AUTO_DETECT,
                    outputBaseName = "embed_glyph_fail_out"
                )
            )
        )
        assertTrue("Writer-level glyph rejection must fail honestly, got $glyphResult", glyphResult is ProcessingResult.Failure)
        val glyphFailure = glyphResult as ProcessingResult.Failure
        assertEquals(OcrFailureCategory.TEXT_LAYER_EMBEDDING_FAILED.name, glyphFailure.error.code)
        assertTrue(glyphFailure.error.userMessage.contains("Text-layer embedding failed on page 1"))
        assertTrue(glyphFailure.error.userMessage.contains("unsupported"))
        assertArrayEquals(originalBytes, uprightPdf.readBytes())
    }

    @Test
    fun `PdfBoxOutputVerifier reports exact page and missing token count when embedded text is missing on extraction without leaking user text`() = runBlocking {
        val pdfWithoutExpectedToken = File(workDir, "missing_token_verify.pdf")
        val writer = SearchablePdfTextLayerWriter(context, capturingLogger)
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.A4)
            doc.addPage(page)
            val bundle = writer.createFontBundle(doc)
            writer.embedInvisibleTextLayerWithReport(
                document = doc,
                page = page,
                pageResult = OcrPageResult(
                    pageIndex = 0,
                    fullText = "PresentHeader",
                    words = listOf(OcrTextWord("PresentHeader", OcrBoundingBox(0.1f, 0.1f, 0.4f, 0.15f), 95f)),
                    lines = emptyList()
                ),
                fontBundle = bundle
            )
            doc.save(pdfWithoutExpectedToken)
        }

        val container = WorkspaceContainer(context)
        val verifier = PdfBoxOutputVerifier(container.pdfFileIo)
        val secretMissingToken = "TopSecretMissingToken8821"
        val expectedCheck = ExpectedOutputCheck(
            expectedPageCount = 1,
            requireSearchableTextLayer = true,
            expectedPerPageSearchableTokens = mapOf(
                0 to listOf("PresentHeader", secretMissingToken)
            )
        )
        val res = verifier.verifyArtifact(
            outputUriReference = Uri.fromFile(pdfWithoutExpectedToken).toString(),
            spec = OutputVerificationSpec(
                expectedDocumentType = DocumentType.PDF,
                minOutputBytes = 100L,
                expectedMinPageCount = 1,
                perOutputChecks = listOf(expectedCheck)
            ),
            expectedCheck = expectedCheck
        )
        assertTrue("Missing searchable token must fail strict verification", res is OutputVerificationResult.VerificationFailed)
        val failed = res as OutputVerificationResult.VerificationFailed
        assertTrue(
            "Failure reason should identify PDF text extraction stage and page 1: ${failed.reason}",
            failed.reason.contains("PDF text extraction verification failed on page 1") &&
                failed.reason.contains("1 of 2")
        )
        assertFalse(
            "Verifier failure message must not leak raw document text",
            failed.reason.contains(secretMissingToken)
        )
    }

    // ---------------------------------------------------------------------------------------------
    // HELPERS
    // ---------------------------------------------------------------------------------------------

    private fun buildMetrics(
        mode: PdfPageLayoutMode,
        viewportW: Float,
        viewportH: Float,
        pages: List<PdfPageGeometry>,
        currentPageIndex: Int = 0,
        density: Float = 3f
    ): PdfLayoutMetrics = PdfLayoutMetrics(
        layoutMode = mode,
        viewportWidthPx = viewportW,
        viewportHeightPx = viewportH,
        pageGeometries = pages,
        currentPageIndex = currentPageIndex,
        singlePagePaddingPx = 16f * density,
        verticalPaddingPx = 12f * density,
        verticalSpacingPx = 12f * density,
        spreadHorizontalPaddingPx = 12f * density,
        spreadVerticalPaddingPx = 12f * density,
        spreadRowSpacingPx = 12f * density,
        spreadBaseGapPx = 8f * density,
        horizontalPaddingPx = 14f * density,
        horizontalSpacingPx = 14f * density
    )

    private fun awaitReady(viewModel: PdfViewerViewModel): PdfViewerUiState.Ready {
        repeat(60) {
            shadowOf(android.os.Looper.getMainLooper()).idle()
            val s = viewModel.uiState.value
            if (s is PdfViewerUiState.Ready) return s
            Thread.sleep(10)
        }
        throw AssertionError("PdfViewerViewModel did not reach Ready state; got ${viewModel.uiState.value}")
    }

    private fun createSideways90RoutineA4Fixture(fileName: String): File {
        val file = File(workDir, fileName)
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.A4) // 595 x 842, /Rotate = 0
            page.rotation = 0
            doc.addPage(page)

            val bitmap = Bitmap.createBitmap(595, 842, Bitmap.Config.ARGB_8888)
            try {
                Canvas(bitmap).apply {
                    drawColor(Color.WHITE)
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = Color.BLACK
                        textSize = 26f
                        typeface = Typeface.DEFAULT_BOLD
                    }
                    // Draw timetable-like lines rotated 90° sideways inside the upright A4 raster
                    save()
                    translate(520f, 60f)
                    rotate(90f)
                    drawText("PROVISIONAL ROUTINE 3RD AND 5TH SEM CST", 0f, 40f, paint)
                    drawText("MONDAY  09:30  DATA STRUCTURES  LAB-2", 0f, 110f, paint)
                    drawText("TUESDAY 11:00  OPERATING SYSTEMS  ROOM-4", 0f, 180f, paint)
                    restore()
                }
                val pdImage = LosslessFactory.createFromImage(doc, bitmap)
                PDPageContentStream(doc, page).use { cs ->
                    cs.drawImage(pdImage, 0f, 0f, PDRectangle.A4.width, PDRectangle.A4.height)
                }
            } finally {
                bitmap.recycle()
            }
            doc.save(file)
        }
        return file
    }

    private fun createUprightImageOnlyA4Pdf(fileName: String): File {
        val file = File(workDir, fileName)
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.A4)
            page.rotation = 0
            doc.addPage(page)

            val bitmap = Bitmap.createBitmap(600, 840, Bitmap.Config.ARGB_8888)
            try {
                Canvas(bitmap).apply {
                    drawColor(Color.WHITE)
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = Color.BLACK
                        textSize = 28f
                        typeface = Typeface.DEFAULT_BOLD
                    }
                    drawText("ConfidentialInvoice9942", 50f, 140f, paint)
                    drawText("VerifiedSummary", 50f, 220f, paint)
                    drawText("TotalAmount", 50f, 300f, paint)
                }
                val pdImage = LosslessFactory.createFromImage(doc, bitmap)
                PDPageContentStream(doc, page).use { cs ->
                    cs.drawImage(pdImage, 0f, 0f, PDRectangle.A4.width, PDRectangle.A4.height)
                }
            } finally {
                bitmap.recycle()
            }
            doc.save(file)
        }
        return file
    }

    private fun documentItemForFile(file: File, pageCount: Int): DocumentItem {
        val uriRef = Uri.fromFile(file).toString()
        return DocumentItem(
            id = "doc-${file.nameWithoutExtension}",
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

    private class FakeMultiGeometryPdfEngine(
        private val geometries: List<PdfPageGeometry>
    ) : PdfViewerEngine {
        override val supportsRegionTileRendering: Boolean = true

        override suspend fun open(uriReference: String): PdfOpenResult =
            PdfOpenResult.Opened(
                PdfDocumentInfo(
                    uriReference = uriReference,
                    pageCount = geometries.size
                )
            )

        override suspend fun getPageGeometries(): Result<List<PdfPageGeometry>> =
            Result.success(geometries)

        override suspend fun renderPage(pageIndex: Int, targetWidthPx: Int): Result<PdfRenderedPage> {
            val g = geometries[pageIndex.coerceIn(0, geometries.lastIndex)]
            val w = targetWidthPx.coerceIn(64, 1600)
            val h = (w / g.aspectRatio).toInt().coerceIn(64, 2400)
            return Result.success(
                PdfRenderedPage(
                    pageIndex = pageIndex,
                    bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888),
                    pageWidthPoints = g.widthPoints,
                    pageHeightPoints = g.heightPoints,
                    rotationDegrees = g.rotationDegrees,
                    cropSignature = g.cropSignature
                )
            )
        }

        override suspend fun renderTile(
            pageIndex: Int,
            normalizedRect: OcrBoundingBox,
            tileWidthPx: Int,
            tileHeightPx: Int,
            fullPageWidthPx: Int,
            fullPageHeightPx: Int
        ): Result<Bitmap> = Result.success(
            Bitmap.createBitmap(tileWidthPx.coerceAtLeast(32), tileHeightPx.coerceAtLeast(32), Bitmap.Config.ARGB_8888)
        )

        override suspend fun close() = Unit
    }

    private class FakeInstalledModelManager(
        private val tessdataParent: File,
        private val installed: Set<String>
    ) : OcrModelManager {
        private val stateFlow = MutableStateFlow(buildInfos())

        init {
            val dir = File(tessdataParent, "tessdata").apply { mkdirs() }
            installed.forEach { code ->
                File(dir, "$code.traineddata").writeBytes(ByteArray(128) { 1 })
            }
        }

        private fun buildInfos(): List<OcrModelInfo> =
            (OcrLanguageCatalog.allLanguages.map { it.toModelDefinition() } +
                OcrLanguageCatalog.allScripts.map { it.toModelDefinition() } +
                listOf(OcrLanguageCatalog.OSD_MODEL))
                .distinctBy { it.code }
                .map { def ->
                    OcrModelInfo(
                        model = def,
                        state = if (def.code in installed) OcrModelInstallState.INSTALLED else OcrModelInstallState.NOT_INSTALLED,
                        installedBytes = if (def.code in installed) 128L else 0L
                    )
                }

        override fun observeModels(): Flow<List<OcrModelInfo>> = stateFlow
        override suspend fun refreshModelStates(): List<OcrModelInfo> = buildInfos()
        override suspend fun isInstalled(model: OcrModelDefinition): Boolean = model.code in installed
        override suspend fun isInstalledCode(modelCode: String): Boolean = modelCode in installed
        override suspend fun installedModelCodes(): Set<String> = installed
        override suspend fun missingModels(models: List<OcrModelDefinition>): List<OcrModelDefinition> =
            models.filter { it.code !in installed }

        override fun getTessdataParentDirectoryPath(): String = tessdataParent.absolutePath
        override suspend fun downloadModel(
            model: OcrModelDefinition,
            onProgress: suspend (Float, Long, Long) -> Unit
        ): OcrModelDownloadResult = OcrModelDownloadResult.Failure("Offline test manager")

        override fun cancelDownload(modelCode: String) = Unit
        override suspend fun deleteModel(model: OcrModelDefinition): Boolean = false
        override suspend fun verifyModelIntegrity(model: OcrModelDefinition): Boolean = model.code in installed
        override fun markModelsInUse(jobId: String, modelCodes: Collection<String>) = Unit
        override fun releaseModelsInUse(jobId: String) = Unit
        override fun isModelInUse(modelCode: String): Boolean = false
    }
}
