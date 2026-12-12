package com.example.foliodesk

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.core.app.ApplicationProvider
import com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode
import com.example.foliodesk.core.shared.domain.viewer.PdfAutoScrollConfig
import com.example.foliodesk.core.shared.domain.viewer.PdfPageGeometry
import com.example.foliodesk.core.shared.domain.viewer.PdfPageLayoutMath
import com.example.foliodesk.core.shared.domain.viewer.PdfPanOffset
import com.example.foliodesk.core.shared.domain.viewer.PdfRawExtractedWord
import com.example.foliodesk.core.shared.domain.viewer.PdfSelectionAutoScrollMath
import com.example.foliodesk.core.shared.domain.viewer.PdfTextSearchEngine
import com.example.foliodesk.core.shared.domain.viewer.PdfTextSelectionHelper
import com.example.foliodesk.core.shared.domain.viewer.PdfViewportCalculator
import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import com.example.foliodesk.core.shared.ocr.OcrPageResult
import com.example.foliodesk.core.shared.ocr.OcrTextSource
import com.example.foliodesk.core.shared.ocr.OcrTextWord
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.example.foliodesk.di.WorkspaceContainer
import com.example.foliodesk.platform.android.ocr.SearchablePdfTextLayerWriter
import com.example.foliodesk.platform.android.pdf.AndroidPdfRendererEngine
import com.example.foliodesk.platform.android.pdf.PdfOpenResult
import com.example.foliodesk.platform.android.pdf.PositionedPdfTextExtractor
import com.example.foliodesk.presentation.brand.BrandIdentity
import com.example.foliodesk.presentation.screens.PdfPageCanvasStage
import com.example.foliodesk.presentation.screens.PdfSelectionActionBar
import com.example.foliodesk.presentation.screens.shouldDockSelectionBarAtBottom
import com.example.foliodesk.presentation.state.PdfViewerUiState
import com.example.foliodesk.presentation.state.PdfViewerViewModel
import com.example.foliodesk.presentation.theme.FolioDeskTheme
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.util.Matrix
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import kotlin.math.abs
import kotlin.math.min

/**
 * Phase 2.6 Acceptance & Regression Suite verifying:
 * A. Aspect-ratio-safe PDF page sizing across all 4 layouts (Continuous Vertical, Two-Page Spread,
 *    Continuous Horizontal, Single Page) and all zoom levels (1x, 2x, 4x, 6x, 8x) with real
 *    Compose measured bounds under phone viewport constraints + real mixed-size/rotated/cropped PDFs.
 * B. Selection & search highlight rectangle height accuracy for digital PDFs, OCR searchable PDFs
 *    (English, Bengali, Hindi), multi-column text, rotated/cropped pages, scanned image-only PDFs,
 *    and malformed outlier glyph sanitization.
 * C. Responsive selection action toolbar with zero right-edge clipping on narrow (320dp, 360dp)
 *    and wide (600dp) phones plus intelligent top/bottom docking.
 * D. Selection handle edge auto-scroll math and live Compose UI handle-drag auto-scrolling across
 *    viewport edges and layouts.
 * E. Phase 2.6 / 0.2.6 version metadata consistency.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class Phase26AspectRatioTextGeometryAndAutoScrollRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var testDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)
        testDir = File(context.cacheDir, "phase26_fixtures_${System.nanoTime()}").apply { mkdirs() }
    }

    // ---------------------------------------------------------------------------------------------
    // A. ASPECT-RATIO VERIFICATION (Real PDFs + Real Compose Measured Bounds across 4 Layouts)
    // ---------------------------------------------------------------------------------------------

    @Test
    @Config(sdk = [33], qualifiers = "w360dp-h640dp-mdpi")
    fun aspectRatioPreservedAcrossAllFourLayoutsAndZoomLevelsInCompose() {
        val mixedPdf = createMixedGeometryFixturePdf()
        val container = WorkspaceContainer(context)
        val vm = PdfViewerViewModel(
            container = container,
            initialDocumentId = null,
            initialUriReference = Uri.fromFile(mixedPdf).toString(),
            highResDebounceMs = 0L
        )

        composeRule.setContent {
            FolioDeskTheme {
                val uiState by vm.uiState.collectAsStateWithLifecycle()
                // Constrain to realistic phone viewport (360dp x 640dp) so parent maxWidth/maxHeight
                // constraints strictly test unconstrained requiredSize behavior at 2x–8x zoom!
                Box(modifier = Modifier.size(width = 360.dp, height = 640.dp)) {
                    val ready = uiState as? PdfViewerUiState.Ready
                    if (ready != null) {
                        PdfPageCanvasStage(
                            state = ready,
                            onViewportSizeChanged = vm::updateViewportSize,
                            onBeginPinch = vm::beginPinchSession,
                            onUpdatePinch = vm::updatePinchSession,
                            onEndPinch = vm::endPinchSession,
                            onStepZoomFrame = vm::stepZoomFrame,
                            onSingleFingerPan = vm::onSingleFingerPan,
                            onDoubleTap = vm::onDoubleTap,
                            onLongPressSelectWord = vm::selectWordAt,
                            onDragSelectionHandle = vm::updateSelectionHandle,
                            onTapOutsideText = vm::clearTextSelection,
                            onVisiblePagesChanged = vm::onVisiblePagesChanged,
                            onVisiblePageRectsUpdated = vm::onVisiblePageRectsUpdated,
                            onCopySelection = {},
                            onSelectAllSelection = {},
                            onSearchSelection = {},
                            onShareSelection = {},
                            onClearSelection = vm::clearTextSelection,
                            onPreviewsCommitted = vm::onPreviewsCommittedInUi,
                            onTilesCommitted = vm::onTilesCommittedInUi
                        )
                    }
                }
            }
        }

        composeRule.waitUntil(timeoutMillis = 12_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            val s = vm.uiState.value as? PdfViewerUiState.Ready
            s != null && s.pageCount == 6 && s.pagePreviews.isNotEmpty()
        }
        composeRule.waitForIdle()

        val initialReady = vm.uiState.value as PdfViewerUiState.Ready
        val page0ExpectedRatio = initialReady.geometryForPage(0).aspectRatio // A4 Portrait ~0.7066

        // Verify ALL 4 layout modes across 1x, 2x, 4x, 6x, 8x zoom!
        val zoomLevels = listOf(1f, 2f, 4f, 6f, 8f)
        for (mode in PdfPageLayoutMode.entries) {
            vm.setPageLayoutMode(mode)
            vm.goToPage(0)
            composeRule.waitForIdle()

            var baseWidth1x = 0f
            var baseHeight1x = 0f

            for (zoom in zoomLevels) {
                vm.setZoom(scale = zoom, animate = false)
                composeRule.waitForIdle()

                val liveReady = vm.uiState.value as PdfViewerUiState.Ready
                val pageNode = composeRule.onNodeWithTag("viewer_rendered_page").fetchSemanticsNode()
                // Use true unclipped measured layout size (SemanticsNode.size) because boundsInRoot is
                // clipped to the LazyColumn/LazyRow viewport. SinglePage uses uniform graphicsLayer scale.
                val scaleMultiplier = if (mode == PdfPageLayoutMode.SINGLE_PAGE) liveReady.displayZoomScale else 1f
                val measuredW = pageNode.size.width.toFloat() * scaleMultiplier
                val measuredH = pageNode.size.height.toFloat() * scaleMultiplier
                assertTrue("Mode=$mode zoom=$zoom must have positive width ($measuredW)", measuredW > 20f)
                assertTrue("Mode=$mode zoom=$zoom must have positive height ($measuredH)", measuredH > 20f)

                val measuredRatio = measuredW / measuredH
                assertEquals(
                    "Mode=$mode zoom=${zoom}x stretched page! expected ratio=$page0ExpectedRatio, actual=$measuredRatio (W=$measuredW, H=$measuredH)",
                    page0ExpectedRatio,
                    measuredRatio,
                    0.03f
                )

                if (zoom == 1f) {
                    baseWidth1x = measuredW
                    baseHeight1x = measuredH
                } else {
                    // Both width AND height must scale proportionally by the exact zoom factor!
                    val widthScale = measuredW / baseWidth1x
                    val heightScale = measuredH / baseHeight1x
                    assertEquals(
                        "Mode=$mode zoom=${zoom}x width did not scale proportionally! widthScale=$widthScale",
                        zoom,
                        widthScale,
                        0.15f
                    )
                    assertEquals(
                        "Mode=$mode zoom=${zoom}x height did not scale proportionally! heightScale=$heightScale",
                        zoom,
                        heightScale,
                        0.15f
                    )
                }
            }
        }

        // Verify TWO_PAGE_SPREAD with mixed-ratio pages side by side (Page 1 Landscape + Page 2 Square)
        vm.setPageLayoutMode(PdfPageLayoutMode.TWO_PAGE_SPREAD)
        vm.setZoom(scale = 2f, animate = false)
        vm.goToPage(1)
        composeRule.waitForIdle()

        val spreadReady = vm.uiState.value as PdfViewerUiState.Ready
        val landscapeRatio = spreadReady.geometryForPage(1).aspectRatio // ~1.415
        val squareRatio = spreadReady.geometryForPage(2).aspectRatio // ~1.0

        val spreadRowLayout = PdfPageLayoutMath.computeTwoPageSpreadRowLayout(
            rowAvailableWidthPx = 336f,
            baseSpreadGapPx = 8f,
            pageGeometries = listOf(spreadReady.geometryForPage(1), spreadReady.geometryForPage(2)),
            zoomScale = 2f
        )
        assertEquals(2, spreadRowLayout.pages.size)
        assertEquals(
            "Landscape page in spread must retain its own aspect ratio",
            landscapeRatio,
            spreadRowLayout.pages[0].widthPx / spreadRowLayout.pages[0].heightPx,
            0.01f
        )
        assertEquals(
            "Square page in spread must retain its own aspect ratio without matching neighbor height",
            squareRatio,
            spreadRowLayout.pages[1].widthPx / spreadRowLayout.pages[1].heightPx,
            0.01f
        )

        // Verify actual unclipped Compose measured sizes for the rendered landscape & square pages in the spread
        val p1Size = composeRule.onNodeWithTag("viewer_rendered_page").fetchSemanticsNode().size
        assertEquals(
            "Rendered Landscape page 1 in 2x spread must retain landscape aspect ratio",
            landscapeRatio,
            p1Size.width.toFloat() / p1Size.height.toFloat(),
            0.04f
        )
        val p2Nodes = composeRule.onAllNodesWithTag("viewer_rendered_page_2").fetchSemanticsNodes()
        assertTrue("Spread row must render second page (Square page 2)", p2Nodes.isNotEmpty())
        val p2Size = p2Nodes.first().size
        assertEquals(
            "Rendered Square page 2 in 2x spread must retain square aspect ratio",
            squareRatio,
            p2Size.width.toFloat() / p2Size.height.toFloat(),
            0.04f
        )
    }

    @Test
    fun renderedBitmapsAndTilePlansPreserveExactAspectRatioForAllPageShapes() = runBlocking {
        val mixedPdf = createMixedGeometryFixturePdf()
        val logger = object : DiagnosticLogger {
            override fun info(tag: String, message: String) {}
            override fun warn(tag: String, message: String) {}
            override fun error(tag: String, message: String) {}
        }
        val engine = AndroidPdfRendererEngine(context, logger)
        val openRes = engine.open(Uri.fromFile(mixedPdf).toString()) as PdfOpenResult.Opened
        assertEquals(6, openRes.info.pageCount)
        val pageGeometries = engine.getPageGeometries().getOrThrow()
        assertEquals(6, pageGeometries.size)

        // Expected visual aspect ratios for the 6 pages:
        // 0: A4 portrait (595/842), 1: A4 landscape (842/595), 2: Square (600/600),
        // 3: Long portrait (500/1400), 4: Rotated 90° A4 (842/595), 5: Custom cropBox (420/640)
        val expectedRatios = listOf(
            595f / 842f,
            842f / 595f,
            1.0f,
            500f / 1400f,
            842f / 595f,
            420f / 640f
        )

        for (pageIdx in expectedRatios.indices) {
            val geom = pageGeometries[pageIdx]
            assertEquals(
                "Page $pageIdx geometry aspect ratio mismatch",
                expectedRatios[pageIdx],
                geom.aspectRatio,
                0.02f
            )
            val rendered = engine.renderPage(pageIdx, targetWidthPx = 900).getOrThrow()
            val bmpRatio = rendered.bitmap.width.toFloat() / rendered.bitmap.height.toFloat()
            assertEquals(
                "Rendered bitmap aspect ratio distorted on page $pageIdx (bmp=${rendered.bitmap.width}x${rendered.bitmap.height})",
                expectedRatios[pageIdx],
                bmpRatio,
                0.025f
            )
            rendered.bitmap.recycle()

            // Verify high-zoom tile plans keep fullPageWidthPx / fullPageHeightPx isotropic
            for (zoom in listOf(2f, 4f, 6f, 8f)) {
                val plan = PdfViewportCalculator.computeTilePlan(
                    viewportWidthPx = 1080f,
                    viewportHeightPx = 1920f,
                    pageWidthPts = geom.widthPoints,
                    pageHeightPts = geom.heightPoints,
                    zoomScale = zoom,
                    panOffset = PdfPanOffset.Zero
                )
                assertNotNull("Tile plan should exist at ${zoom}x on page $pageIdx", plan)
                val fullRatio = plan!!.fullPageWidthPx.toFloat() / plan.fullPageHeightPx.toFloat()
                assertEquals(
                    "Tile full-page aspect ratio distorted on page $pageIdx at ${zoom}x",
                    expectedRatios[pageIdx],
                    fullRatio,
                    0.025f
                )
            }
        }
        engine.close()
    }

    // ---------------------------------------------------------------------------------------------
    // B. SELECTION & SEARCH RECTANGLE HEIGHT VERIFICATION (Digital + OCR + Multi-Column + Outliers)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun digitalPdfSelectionAndSearchRectanglesAreTightAcrossLinesColumnsRotationsAndCrops() {
        val pdfFile = createMultiLineMultiColumnRotatedCroppedPdf()
        val extractor = PositionedPdfTextExtractor()

        PDDocument.load(pdfFile).use { doc ->
            // Page 0: Heading + 3 body lines + 2-column row
            val page0 = extractor.extractPageLayer(doc, 0, OcrTextSource.EMBEDDED)
            assertTrue("Page 0 must extract structured words", page0.words.size >= 12)
            assertTrue("Page 0 must extract separate lines (not collapsed into 1)", page0.lines.size >= 5)

            // Every extracted body word must have tight normalized height (12pt on 842pt ~ 0.015–0.032)
            val quarterlyWord = page0.words.first { it.text == "Quarterly" }
            assertTrue(
                "Single body word height must be tight (< 0.045), got ${quarterlyWord.boundingBox.height}",
                quarterlyWord.boundingBox.height in 0.008f..0.045f
            )

            // Select single word -> verify tight single highlight box
            val wordSel = PdfTextSelectionHelper.selectWordAt(
                layer = page0,
                normX = quarterlyWord.boundingBox.centerX,
                normY = quarterlyWord.boundingBox.centerY
            )
            assertNotNull(wordSel)
            assertEquals("Quarterly", wordSel!!.selectedText)
            assertEquals(1, wordSel.highlightBoxes.size)
            assertTrue(
                "Word selection highlight must match tight glyph height (< 0.045), got ${wordSel.highlightBoxes.first().height}",
                wordSel.highlightBoxes.first().height in 0.008f..0.045f
            )

            // Select across 2 separate body lines -> MUST emit separate line highlight boxes (never 1 giant union!)
            val line1Word = page0.words.first { it.text == "Quarterly" }
            val line2Word = page0.words.first { it.text == "Expense" }
            assertTrue("Line 1 and Line 2 must have distinct lineIndex", line1Word.lineIndex != line2Word.lineIndex)
            val units = PdfTextSelectionHelper.resolveEffectiveSelectionUnits(page0)
            val uStart = units.first { it.wordIndex == line1Word.wordIndex }.unitIndex
            val uEnd = units.last { it.wordIndex == line2Word.wordIndex }.unitIndex
            val multiLineSel = PdfTextSelectionHelper.buildSelectionForUnitRange(page0, uStart, uEnd)!!
            assertTrue(
                "Multi-line selection must produce separate per-line rectangles (got ${multiLineSel.highlightBoxes.size})",
                multiLineSel.highlightBoxes.size >= 2
            )
            for (box in multiLineSel.highlightBoxes) {
                assertTrue(
                    "Each line highlight box must remain tight (< 0.05), got ${box.height}",
                    box.height < 0.05f
                )
            }

            // Multi-column line ("LeftColumnAlpha" at x=60 and "RightColumnBeta" at x=360) must split across gutter!
            val leftColWord = page0.words.first { it.text == "LeftColumnAlpha" }
            val rightColWord = page0.words.first { it.text == "RightColumnBeta" }
            val colStart = units.first { it.wordIndex == leftColWord.wordIndex }.unitIndex
            val colEnd = units.last { it.wordIndex == rightColWord.wordIndex }.unitIndex
            val colSel = PdfTextSelectionHelper.buildSelectionForUnitRange(page0, colStart, colEnd)!!
            assertTrue(
                "Selecting across a multi-column gutter must keep separate column highlights (got ${colSel.highlightBoxes.size})",
                colSel.highlightBoxes.size >= 2
            )

            // Search exact text -> tight search highlight box matching source glyph geometry
            val searchMatches = PdfTextSearchEngine.search(listOf(page0), "Quarterly Revenue")
            assertEquals(1, searchMatches.size)
            val matchBox = searchMatches.first().boundingBoxes.first()
            assertTrue(
                "Search highlight height must be tight (< 0.045), got ${matchBox.height}",
                matchBox.height in 0.008f..0.045f
            )

            // Page 1: Rotated 90° page -> both sideways text and counter-rotated upright text extract cleanly with tight thickness
            val page1 = extractor.extractPageLayer(doc, 1, OcrTextSource.EMBEDDED)
            assertTrue("Rotated page must extract sideways word cleanly: '${page1.fullText}'", page1.fullText.contains("RotatedHeading"))
            val rotWord = page1.words.first { it.text == "RotatedHeading" }
            val rotThickness = min(rotWord.boundingBox.width, rotWord.boundingBox.height)
            assertTrue(
                "Rotated 90° sideways word cross-axis glyph thickness must remain tight (< 0.06), got $rotThickness (box=${rotWord.boundingBox})",
                rotThickness in 0.008f..0.06f
            )
            assertTrue("Rotated page must extract visually-upright counter-rotated word cleanly: '${page1.fullText}'", page1.fullText.contains("UprightLandscape"))
            val uprightWord = page1.words.first { it.text == "UprightLandscape" }
            assertTrue(
                "Rotated 90° visually-upright word height must remain tight (< 0.06), got ${uprightWord.boundingBox.height}",
                uprightWord.boundingBox.height in 0.008f..0.06f
            )

            // Page 2: Non-default CropBox page -> tight upright normalized boxes
            val page2 = extractor.extractPageLayer(doc, 2, OcrTextSource.EMBEDDED)
            assertTrue("Cropped page must extract text", page2.fullText.contains("CroppedLine"))
            val cropWord = page2.words.first { it.text == "CroppedLine" }
            assertTrue(
                "Cropped page word box must remain tight (< 0.06), got ${cropWord.boundingBox.height}",
                cropWord.boundingBox.height in 0.008f..0.06f
            )
        }
    }

    @Test
    fun ocrSearchablePdfMultilingualGeometryAndOutlierLineProtection() {
        // 1. Build a real OCR searchable PDF with English, Bengali, and Hindi words at known normalized coords
        val ocrPdf = File(testDir, "ocr_multilingual.pdf")
        val logger = object : DiagnosticLogger {
            override fun info(tag: String, message: String) {}
            override fun warn(tag: String, message: String) {}
            override fun error(tag: String, message: String) {}
        }
        val writer = SearchablePdfTextLayerWriter(context, logger)

        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.A4)
            doc.addPage(page)
            val fontBundle = writer.createFontBundle(doc)
            val ocrWords = listOf(
                OcrTextWord("Invoice", OcrBoundingBox(0.10f, 0.14f, 0.24f, 0.168f), 96f, lineIndex = 0),
                OcrTextWord("Summary", OcrBoundingBox(0.26f, 0.14f, 0.43f, 0.168f), 95f, lineIndex = 0),
                OcrTextWord("বাংলা", OcrBoundingBox(0.10f, 0.22f, 0.24f, 0.252f), 92f, lineIndex = 1),
                OcrTextWord("নথি", OcrBoundingBox(0.26f, 0.22f, 0.36f, 0.252f), 91f, lineIndex = 1),
                OcrTextWord("हिन्दी", OcrBoundingBox(0.10f, 0.30f, 0.25f, 0.332f), 93f, lineIndex = 2),
                OcrTextWord("दस्तावेज़", OcrBoundingBox(0.27f, 0.30f, 0.46f, 0.332f), 90f, lineIndex = 2)
            )
            val embedded = writer.embedInvisibleTextLayer(
                document = doc,
                page = page,
                pageResult = OcrPageResult(
                    pageIndex = 0,
                    fullText = "Invoice Summary\nবাংলা নথি\nहिन्दी दस्तावेज़",
                    words = ocrWords,
                    lines = emptyList(),
                    averageConfidence = 93f,
                    source = OcrTextSource.OCR,
                    appliedModelCodes = listOf("eng", "ben", "hin")
                ),
                fontBundle = fontBundle
            )
            assertEquals(6, embedded)
            doc.save(ocrPdf)
        }

        // Reload and extract via PositionedPdfTextExtractor just like the live PDF viewer does!
        val extractor = PositionedPdfTextExtractor()
        PDDocument.load(ocrPdf).use { doc ->
            val layer = extractor.extractPageLayer(doc, 0, OcrTextSource.OCR)
            assertTrue("OCR searchable PDF must preserve English text", layer.fullText.contains("Invoice"))
            assertTrue("OCR searchable PDF must preserve Bengali text", layer.fullText.contains("বাংলা"))
            assertTrue("OCR searchable PDF must preserve Hindi text", layer.fullText.contains("हिन्दी"))
            assertEquals("3 distinct visual OCR lines must stay separated", 3, layer.lines.size)

            for (word in layer.words) {
                assertTrue(
                    "OCR word '${word.text}' highlight height must stay tight (< 0.055), got ${word.boundingBox.height}",
                    word.boundingBox.height in 0.008f..0.055f
                )
            }

            // Search Bengali & Hindi terms directly
            val benMatches = PdfTextSearchEngine.search(listOf(layer), "বাংলা")
            assertEquals(1, benMatches.size)
            assertTrue(benMatches.first().boundingBoxes.first().height < 0.055f)

            val hinMatches = PdfTextSearchEngine.search(listOf(layer), "हिन्दी")
            assertEquals(1, hinMatches.size)
            assertTrue(hinMatches.first().boundingBoxes.first().height < 0.055f)
        }

        // 2. Verify a single malformed tall outlier word CANNOT merge adjacent lines together
        val wordsWithOutlier = listOf(
            PdfRawExtractedWord("LineOneA", OcrBoundingBox(0.10f, 0.10f, 0.25f, 0.125f)),
            PdfRawExtractedWord("Outlier", OcrBoundingBox(0.28f, 0.04f, 0.40f, 0.38f)), // corrupt 34% height box!
            PdfRawExtractedWord("LineTwoB", OcrBoundingBox(0.10f, 0.16f, 0.25f, 0.185f)),
            PdfRawExtractedWord("LineThreeC", OcrBoundingBox(0.10f, 0.22f, 0.28f, 0.245f))
        )
        val built = PdfTextSelectionHelper.buildPageTextLayerWithGlyphs(0, OcrTextSource.EMBEDDED, wordsWithOutlier)
        val lineIdx1 = built.words.first { it.text == "LineOneA" }.lineIndex
        val lineIdx2 = built.words.first { it.text == "LineTwoB" }.lineIndex
        val lineIdx3 = built.words.first { it.text == "LineThreeC" }.lineIndex
        assertTrue("Adjacent lines must NEVER collapse due to an outlier box", lineIdx1 != lineIdx2 && lineIdx2 != lineIdx3)

        // 3. Scanned image-only PDF (blank page with no text) and mixed digital/scanned PDF
        val mixedScannedPdf = File(testDir, "mixed_digital_scanned.pdf")
        PDDocument().use { doc ->
            // Page 0: image-only / scanned (no text)
            doc.addPage(PDPage(PDRectangle.A4))
            // Page 1: digital text
            val digitalPage = PDPage(PDRectangle.A4)
            doc.addPage(digitalPage)
            PDPageContentStream(doc, digitalPage).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA, 12f)
                cs.newLineAtOffset(72f, 740f)
                cs.showText("DigitalPageContent")
                cs.endText()
            }
            doc.save(mixedScannedPdf)
        }
        PDDocument.load(mixedScannedPdf).use { doc ->
            val scannedLayer = extractor.extractPageLayer(doc, 0)
            val digitalLayer = extractor.extractPageLayer(doc, 1)
            assertFalse("Scanned page without OCR has no selectable text", scannedLayer.hasSelectableText)
            assertTrue("Digital page in mixed PDF extracts cleanly", digitalLayer.hasSelectableText)
            assertTrue(digitalLayer.fullText.contains("DigitalPageContent"))
        }
    }

    // ---------------------------------------------------------------------------------------------
    // C. RESPONSIVE SELECTION ACTION TOOLBAR TESTS (Narrow 320dp/360dp vs Wide 600dp)
    // ---------------------------------------------------------------------------------------------

    @Test
    @Config(sdk = [33], qualifiers = "w720dp-h960dp-mdpi")
    fun responsiveSelectionToolbarNeverClipsOnNarrowAndWideScreensAndDocksIntelligently() {
        var containerWidthDp by mutableStateOf(320.dp)
        var copyClicks = 0
        var selectAllClicks = 0
        var searchClicks = 0
        var shareClicks = 0
        var clearClicks = 0

        composeRule.setContent {
            FolioDeskTheme {
                Box(
                    modifier = Modifier
                        .width(containerWidthDp)
                        .testTag("toolbar_host_container"),
                    contentAlignment = Alignment.Center
                ) {
                    PdfSelectionActionBar(
                        onCopy = { copyClicks++ },
                        onSelectAll = { selectAllClicks++ },
                        onSearch = { searchClicks++ },
                        onShare = { shareClicks++ },
                        onClear = { clearClicks++ },
                        modifier = Modifier.width(containerWidthDp)
                    )
                }
            }
        }

        // 1. Ultra-narrow phone (320dp) & standard phone (360dp): Copy, Select All, Search + Overflow, ZERO clipping!
        for (narrowWidth in listOf(320.dp, 360.dp)) {
            containerWidthDp = narrowWidth
            composeRule.waitForIdle()

            val hostBounds = composeRule.onNodeWithTag("toolbar_host_container").fetchSemanticsNode().boundsInRoot
            val barBounds = composeRule.onNodeWithTag("viewer_selection_action_bar").fetchSemanticsNode().boundsInRoot
            assertTrue(
                "Action bar right (${barBounds.right}) must fit within ${narrowWidth} host (${hostBounds.right})",
                barBounds.right <= hostBounds.right + 1f
            )
            assertTrue(
                "Action bar left (${barBounds.left}) must fit within ${narrowWidth} host (${hostBounds.left})",
                barBounds.left >= hostBounds.left - 1f
            )

            for (tag in listOf(
                "viewer_selection_copy_button",
                "viewer_selection_select_all_button",
                "viewer_selection_search_button",
                "viewer_selection_overflow_button"
            )) {
                composeRule.onNodeWithTag(tag).assertIsDisplayed().assertIsEnabled()
                val btnBounds = composeRule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
                assertTrue(
                    "Button $tag right (${btnBounds.right}) clipped on $narrowWidth (host right=${hostBounds.right})",
                    btnBounds.right <= hostBounds.right + 1f
                )
            }
        }

        // Trigger primary buttons & overflow Share / Clear on narrow screen
        composeRule.onNodeWithTag("viewer_selection_copy_button").performClick()
        composeRule.onNodeWithTag("viewer_selection_select_all_button").performClick()
        composeRule.onNodeWithTag("viewer_selection_search_button").performClick()
        composeRule.onNodeWithTag("viewer_selection_overflow_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("viewer_selection_share_button").assertIsDisplayed().assertIsEnabled().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("viewer_selection_overflow_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("viewer_selection_clear_button").assertIsDisplayed().assertIsEnabled().performClick()
        composeRule.waitForIdle()

        assertEquals(1, copyClicks)
        assertEquals(1, selectAllClicks)
        assertEquals(1, searchClicks)
        assertEquals(1, shareClicks)
        assertEquals(1, clearClicks)

        // 2. Wide phone landscape / tablet (600dp): ALL 5 actions inline with zero clipping & no overflow button!
        containerWidthDp = 600.dp
        composeRule.waitForIdle()

        val wideHost = composeRule.onNodeWithTag("toolbar_host_container").fetchSemanticsNode().boundsInRoot
        assertTrue(
            "Wide 600dp bar should show all 5 actions inline without overflow button",
            composeRule.onAllNodesWithTag("viewer_selection_overflow_button").fetchSemanticsNodes().isEmpty()
        )
        for (tag in listOf(
            "viewer_selection_copy_button",
            "viewer_selection_select_all_button",
            "viewer_selection_search_button",
            "viewer_selection_share_button",
            "viewer_selection_clear_button"
        )) {
            composeRule.onNodeWithTag(tag).assertIsDisplayed().assertIsEnabled()
            val b = composeRule.onNodeWithTag(tag).fetchSemanticsNode().boundsInRoot
            assertTrue("Wide button $tag must not clip right edge", b.right <= wideHost.right + 1f)
        }

        // 3. Intelligent vertical docking avoids covering top-edge text selections
        val topLayer = PdfTextSelectionHelper.buildPageTextLayer(
            pageIndex = 0,
            source = OcrTextSource.EMBEDDED,
            rawWords = listOf(
                "TopHeader" to OcrBoundingBox(0.10f, 0.02f, 0.40f, 0.045f),
                "LowerBody" to OcrBoundingBox(0.10f, 0.55f, 0.40f, 0.575f)
            )
        )
        val topSel = PdfTextSelectionHelper.selectWordAt(topLayer, 0.20f, 0.03f)!!
        val lowerSel = PdfTextSelectionHelper.selectWordAt(topLayer, 0.20f, 0.56f)!!
        val pageRect = Rect(left = 0f, top = 0f, right = 1080f, bottom = 1600f)

        assertTrue(
            "Selection near top edge must dock action bar at bottom to avoid covering text/handles",
            shouldDockSelectionBarAtBottom(topSel, pageRect, viewportHeightPx = 1600f, barClearancePx = 220f)
        )
        assertFalse(
            "Selection lower on page keeps default top docking",
            shouldDockSelectionBarAtBottom(lowerSel, pageRect, viewportHeightPx = 1600f, barClearancePx = 220f)
        )
    }

    // ---------------------------------------------------------------------------------------------
    // D. TEXT-SELECTION EDGE AUTO-SCROLL TESTS (4-Edge Velocity Math + Live Compose Handle Drag)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun selectionAutoScrollMathProducesSmoothProgressiveBoundedVelocityAtAllFourEdges() {
        val config = PdfAutoScrollConfig(
            edgeZonePx = 120f,
            minVelocityPxPerSec = 100f,
            maxVelocityPxPerSec = 800f,
            maxStepPxPerFrame = 28f
        )

        // 1. Interior content area -> strictly zero velocity
        val centerVel = PdfSelectionAutoScrollMath.computeEdgeVelocity(
            pointerX = 500f,
            pointerY = 800f,
            viewportWidthPx = 1000f,
            viewportHeightPx = 1600f,
            config = config
        )
        assertFalse("Interior pointer must never trigger auto-scroll", centerVel.isActive)
        assertEquals(0f, centerVel.vxPxPerSec, 0.001f)
        assertEquals(0f, centerVel.vyPxPerSec, 0.001f)

        // 2. Top edge -> negative vy, faster closer to edge
        val topMild = PdfSelectionAutoScrollMath.computeEdgeVelocity(500f, 90f, 1000f, 1600f, config)
        val topDeep = PdfSelectionAutoScrollMath.computeEdgeVelocity(500f, 10f, 1000f, 1600f, config)
        assertTrue("Top edge must scroll upward (vy < 0)", topMild.vyPxPerSec < 0f)
        assertTrue("Closer to top edge must scroll faster", abs(topDeep.vyPxPerSec) > abs(topMild.vyPxPerSec))
        assertTrue("Top velocity must remain bounded", abs(topDeep.vyPxPerSec) <= config.maxVelocityPxPerSec + 0.01f)

        // 3. Bottom edge -> positive vy, faster closer to edge
        val botMild = PdfSelectionAutoScrollMath.computeEdgeVelocity(500f, 1510f, 1000f, 1600f, config)
        val botDeep = PdfSelectionAutoScrollMath.computeEdgeVelocity(500f, 1590f, 1000f, 1600f, config)
        assertTrue("Bottom edge must scroll downward (vy > 0)", botMild.vyPxPerSec > 0f)
        assertTrue("Closer to bottom edge must scroll faster", botDeep.vyPxPerSec > botMild.vyPxPerSec)

        // 4. Left & right edges -> negative vx and positive vx respectively
        val leftVel = PdfSelectionAutoScrollMath.computeEdgeVelocity(20f, 800f, 1000f, 1600f, config)
        val rightVel = PdfSelectionAutoScrollMath.computeEdgeVelocity(980f, 800f, 1000f, 1600f, config)
        assertTrue("Left edge must scroll left (vx < 0)", leftVel.vxPxPerSec < 0f)
        assertTrue("Right edge must scroll right (vx > 0)", rightVel.vxPxPerSec > 0f)

        // 5. Frame step is strictly bounded even during a slow dropped frame (dt = 0.25s)
        val (stepX, stepY) = PdfSelectionAutoScrollMath.computeFrameDeltaPx(botDeep, dtSeconds = 0.25f, config = config)
        assertEquals(0f, stepX, 0.001f)
        assertTrue("Frame step must be clamped to maxStepPxPerFrame", stepY in 0.1f..config.maxStepPxPerFrame + 0.01f)
    }

    @Test
    @Config(sdk = [33], qualifiers = "w360dp-h640dp-mdpi")
    fun liveComposeSelectionHandleDragAutoScrollsExtendsSelectionAndStopsOnRelease() {
        val tallLinesPdf = createTallManyLinesPdf()
        val container = WorkspaceContainer(context)
        val vm = PdfViewerViewModel(
            container = container,
            initialDocumentId = null,
            initialUriReference = Uri.fromFile(tallLinesPdf).toString(),
            highResDebounceMs = 0L
        )

        composeRule.setContent {
            FolioDeskTheme {
                val uiState by vm.uiState.collectAsStateWithLifecycle()
                Box(modifier = Modifier.size(width = 360.dp, height = 560.dp)) {
                    val ready = uiState as? PdfViewerUiState.Ready
                    if (ready != null) {
                        PdfPageCanvasStage(
                            state = ready,
                            onViewportSizeChanged = vm::updateViewportSize,
                            onBeginPinch = vm::beginPinchSession,
                            onUpdatePinch = vm::updatePinchSession,
                            onEndPinch = vm::endPinchSession,
                            onStepZoomFrame = vm::stepZoomFrame,
                            onSingleFingerPan = vm::onSingleFingerPan,
                            onDoubleTap = vm::onDoubleTap,
                            onLongPressSelectWord = vm::selectWordAt,
                            onDragSelectionHandle = vm::updateSelectionHandle,
                            onTapOutsideText = vm::clearTextSelection,
                            onVisiblePagesChanged = vm::onVisiblePagesChanged,
                            onVisiblePageRectsUpdated = vm::onVisiblePageRectsUpdated,
                            onCopySelection = {},
                            onSelectAllSelection = {},
                            onSearchSelection = {},
                            onShareSelection = {},
                            onClearSelection = vm::clearTextSelection,
                            onPreviewsCommitted = vm::onPreviewsCommittedInUi,
                            onTilesCommitted = vm::onTilesCommittedInUi
                        )
                    }
                }
            }
        }

        composeRule.waitUntil(timeoutMillis = 12_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            val s = vm.uiState.value as? PdfViewerUiState.Ready
            s != null && s.isTextLayerLoaded && s.pagePreviews.isNotEmpty()
        }
        composeRule.waitForIdle()

        // Zoom to 2.5x in Continuous Vertical while keeping top of Page 1 (Line01) in view
        vm.setPageLayoutMode(PdfPageLayoutMode.CONTINUOUS_VERTICAL)
        vm.setZoom(scale = 2.5f, panOverride = PdfPanOffset.Zero, animate = false)
        composeRule.waitForIdle()

        // Select horizontally centered word "Charlie" on Line01 so its handle is clearly visible inside the viewport
        val ready = vm.uiState.value as PdfViewerUiState.Ready
        val line01Words = ready.currentPageTextLayer!!.words.filter { it.lineIndex == 0 }
        val targetWord = line01Words.first { it.text == "Charlie" }
        assertTrue(vm.selectWordAt(0, targetWord.boundingBox.centerX, targetWord.boundingBox.centerY))
        composeRule.waitForIdle()

        val initialSel = (vm.uiState.value as PdfViewerUiState.Ready).textSelection!!
        val initialEndChar = initialSel.range.charEnd
        val pageNodeBefore = composeRule.onNodeWithTag("viewer_rendered_page").fetchSemanticsNode()
        val stageNode = composeRule.onNodeWithTag("viewer_canvas_stage").fetchSemanticsNode()
        val stageBounds = stageNode.boundsInRoot

        // Compute true unclipped end handle coordinates in stage-local space
        val unclippedLeftBefore = pageNodeBefore.positionInRoot.x - stageNode.positionInRoot.x
        val unclippedTopBefore = pageNodeBefore.positionInRoot.y - stageNode.positionInRoot.y
        val unclippedW = pageNodeBefore.size.width.toFloat()
        val unclippedH = pageNodeBefore.size.height.toFloat()
        val endHandleX = unclippedLeftBefore + initialSel.endHandlePoint.first * unclippedW
        val endHandleY = unclippedTopBefore + initialSel.endHandlePoint.second * unclippedH + 8f
        assertTrue("End handle X ($endHandleX) must be within stage width (${stageBounds.width})", endHandleX in 0f..stageBounds.width)
        assertTrue("End handle Y ($endHandleY) must be within stage height (${stageBounds.height})", endHandleY in 0f..stageBounds.height)

        // Pause autoAdvance while finger is held in the continuous frame-driven edge auto-scroll loop
        val bottomEdgeY = stageBounds.height - 8f
        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.onNodeWithTag("viewer_canvas_stage").performTouchInput {
                down(Offset(endHandleX, endHandleY))
                moveTo(Offset(stageBounds.width * 0.5f, bottomEdgeY))
            }

            // Advance frame clock explicitly to drive smooth frame-based auto-scroll
            repeat(24) {
                composeRule.mainClock.advanceTimeByFrame()
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
            }

            val pageNodeDuringScroll = composeRule.onNodeWithTag("viewer_rendered_page").fetchSemanticsNode()
            val unclippedTopDuringScroll = pageNodeDuringScroll.positionInRoot.y - stageNode.positionInRoot.y
            val extendedSel = (vm.uiState.value as PdfViewerUiState.Ready).textSelection!!
            assertTrue(
                "Bottom-edge handle drag must auto-scroll page upward (beforeTop=$unclippedTopBefore, afterTop=$unclippedTopDuringScroll)",
                unclippedTopDuringScroll < unclippedTopBefore - 10f
            )
            assertTrue(
                "Selection must extend continuously through newly revealed text during auto-scroll (before=$initialEndChar, after=${extendedSel.range.charEnd})",
                extendedSel.range.charEnd > initialEndChar
            )
            assertEquals("Selection must remain strictly page-bound on page 0", 0, extendedSel.pageIndex)

            // Release finger -> auto-scroll MUST stop immediately so waitForIdle returns cleanly!
            composeRule.onNodeWithTag("viewer_canvas_stage").performTouchInput {
                up()
            }
            composeRule.mainClock.advanceTimeByFrame()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
        composeRule.waitForIdle()
        val topAtRelease = composeRule.onNodeWithTag("viewer_rendered_page").fetchSemanticsNode().positionInRoot.y
        repeat(10) {
            composeRule.mainClock.advanceTimeByFrame()
            composeRule.waitForIdle()
        }
        val topAfterReleaseFrames = composeRule.onNodeWithTag("viewer_rendered_page").fetchSemanticsNode().positionInRoot.y
        assertEquals(
            "Auto-scroll must stop immediately after finger release",
            topAtRelease,
            topAfterReleaseFrames,
            1.5f
        )

        // Verify Single Page mode auto-scroll uses pan coordinator (panY moves negative when dragging near bottom edge)
        vm.setPageLayoutMode(PdfPageLayoutMode.SINGLE_PAGE)
        vm.setZoom(scale = 2.5f, animate = false)
        vm.onSingleFingerPan(0f, 1200f) // pan toward top of page so Line01 is clearly visible
        composeRule.waitForIdle()
        val spReady = vm.uiState.value as PdfViewerUiState.Ready
        val spWord = spReady.currentPageTextLayer!!.words.first { it.lineIndex == 0 && it.text == "Charlie" }
        assertTrue(vm.selectWordAt(0, spWord.boundingBox.centerX, spWord.boundingBox.centerY))
        composeRule.waitForIdle()

        val spStateBefore = vm.uiState.value as PdfViewerUiState.Ready
        val spSelBefore = spStateBefore.textSelection!!
        val spPanYBefore = spStateBefore.displayPanOffset.y
        val spPageNode = composeRule.onNodeWithTag("viewer_rendered_page").fetchSemanticsNode()
        val spUnclippedLeft = spPageNode.positionInRoot.x - stageNode.positionInRoot.x
        val spUnclippedTop = spPageNode.positionInRoot.y - stageNode.positionInRoot.y
        val spUnclippedW = spPageNode.size.width.toFloat() * spStateBefore.displayZoomScale
        val spUnclippedH = spPageNode.size.height.toFloat() * spStateBefore.displayZoomScale
        val spHandleX = spUnclippedLeft + spSelBefore.endHandlePoint.first * spUnclippedW
        val spHandleY = spUnclippedTop + spSelBefore.endHandlePoint.second * spUnclippedH + 8f

        var spPanYAfter: Float
        composeRule.mainClock.autoAdvance = false
        try {
            composeRule.onNodeWithTag("viewer_canvas_stage").performTouchInput {
                down(Offset(spHandleX, spHandleY))
                moveTo(Offset(stageBounds.width * 0.5f, bottomEdgeY))
            }
            repeat(20) {
                composeRule.mainClock.advanceTimeByFrame()
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
            }
            spPanYAfter = (vm.uiState.value as PdfViewerUiState.Ready).displayPanOffset.y
            composeRule.onNodeWithTag("viewer_canvas_stage").performTouchInput { up() }
            composeRule.mainClock.advanceTimeByFrame()
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
        } finally {
            composeRule.mainClock.autoAdvance = true
        }
        composeRule.waitForIdle()
        assertTrue(
            "Single-page mode bottom-edge handle drag must pan downward via pan coordinator (before=$spPanYBefore, after=$spPanYAfter)",
            spPanYAfter < spPanYBefore - 10f
        )

        // Verify crossover-safe fixed anchor unit index
        vm.updateSelectionHandle(
            isStartHandle = false,
            pageIndex = 0,
            normX = 0.20f,
            normY = 0.05f,
            fixedAnchorUnitIndex = 12
        )
        val crossSel = (vm.uiState.value as PdfViewerUiState.Ready).textSelection!!
        assertEquals("Fixed anchor unit index must be preserved during handle crossover", 12, crossSel.anchorUnitIndex)

        // Switching pages clears selection cleanly so no invalid cross-page state exists
        vm.clearTextSelection()
        assertEquals(null, (vm.uiState.value as PdfViewerUiState.Ready).textSelection)
    }

    @Test
    fun versionMetadataMatchesPhase26Release() {
        assertEquals("Phase 4", BrandIdentity.RELEASE_PHASE)
        assertEquals("0.4.0-dev", BrandIdentity.VERSION_LABEL)
    }

    // ---------------------------------------------------------------------------------------------
    // Deterministic Real PDF Fixture Generators
    // ---------------------------------------------------------------------------------------------

    private fun createMixedGeometryFixturePdf(): File {
        val file = File(testDir, "mixed_geometries.pdf")
        PDDocument().use { doc ->
            // 0: A4 Portrait (595 x 842)
            addLabeledPage(doc, PDRectangle(595f, 842f), "Page 1 A4 Portrait")
            // 1: A4 Landscape (842 x 595)
            addLabeledPage(doc, PDRectangle(842f, 595f), "Page 2 A4 Landscape")
            // 2: Square (600 x 600)
            addLabeledPage(doc, PDRectangle(600f, 600f), "Page 3 Square")
            // 3: Long Portrait (500 x 1400)
            addLabeledPage(doc, PDRectangle(500f, 1400f), "Page 4 Long Portrait")
            // 4: Rotated 90° A4 (effective landscape 842 x 595)
            val rotPage = PDPage(PDRectangle(595f, 842f)).apply { rotation = 90 }
            doc.addPage(rotPage)
            PDPageContentStream(doc, rotPage).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA_BOLD, 16f)
                cs.newLineAtOffset(72f, 700f)
                cs.showText("Page 5 Rotated 90")
                cs.endText()
            }
            // 5: Custom CropBox (420 x 640 inside A4 MediaBox)
            val cropPage = PDPage(PDRectangle(595f, 842f)).apply {
                cropBox = PDRectangle(60f, 80f, 420f, 640f)
            }
            doc.addPage(cropPage)
            PDPageContentStream(doc, cropPage).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA_BOLD, 14f)
                cs.newLineAtOffset(90f, 650f)
                cs.showText("Page 6 Cropped")
                cs.endText()
            }
            doc.save(file)
        }
        return file
    }

    private fun addLabeledPage(doc: PDDocument, rect: PDRectangle, label: String) {
        val page = PDPage(rect)
        doc.addPage(page)
        PDPageContentStream(doc, page).use { cs ->
            cs.beginText()
            cs.setFont(PDType1Font.HELVETICA_BOLD, 16f)
            cs.newLineAtOffset(48f, rect.height - 72f)
            cs.showText(label)
            cs.endText()
        }
    }

    private fun createMultiLineMultiColumnRotatedCroppedPdf(): File {
        val file = File(testDir, "multiline_multicolumn_rot_crop.pdf")
        PDDocument().use { doc ->
            // Page 0: Heading + 3 body lines + 2-column row
            val p0 = PDPage(PDRectangle.A4)
            doc.addPage(p0)
            PDPageContentStream(doc, p0).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA_BOLD, 20f)
                cs.newLineAtOffset(60f, 760f)
                cs.showText("Annual Report Overview")
                cs.endText()

                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA, 12f)
                cs.newLineAtOffset(60f, 710f)
                cs.showText("Quarterly Revenue Summary grew steadily.")
                cs.endText()

                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA, 12f)
                cs.newLineAtOffset(60f, 688f)
                cs.showText("Expense Discipline remained on target.")
                cs.endText()

                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA, 12f)
                cs.newLineAtOffset(60f, 666f)
                cs.showText("Operating Margin improved across teams.")
                cs.endText()

                // Two columns at identical Y = 610 with wide gutter between x=60 and x=360
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA, 12f)
                cs.newLineAtOffset(60f, 610f)
                cs.showText("LeftColumnAlpha")
                cs.endText()

                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA, 12f)
                cs.newLineAtOffset(360f, 610f)
                cs.showText("RightColumnBeta")
                cs.endText()
            }

            // Page 1: Rotated 90° with both sideways unrotated text and visually-upright counter-rotated text
            val p1 = PDPage(PDRectangle.A4).apply { rotation = 90 }
            doc.addPage(p1)
            PDPageContentStream(doc, p1).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA_BOLD, 14f)
                cs.newLineAtOffset(120f, 650f)
                cs.showText("RotatedHeading Sample")
                cs.endText()

                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA, 13f)
                cs.setTextMatrix(Matrix(0f, 1f, -1f, 0f, 360f, 120f))
                cs.showText("UprightLandscape Label")
                cs.endText()
            }

            // Page 2: Non-default cropBox
            val p2 = PDPage(PDRectangle.A4).apply {
                cropBox = PDRectangle(50f, 100f, 460f, 620f)
            }
            doc.addPage(p2)
            PDPageContentStream(doc, p2).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA, 13f)
                cs.newLineAtOffset(90f, 640f)
                cs.showText("CroppedLine Verification")
                cs.endText()
            }

            doc.save(file)
        }
        return file
    }

    private fun createTallManyLinesPdf(): File {
        val file = File(testDir, "tall_many_lines.pdf")
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.A4)
            doc.addPage(page)
            PDPageContentStream(doc, page).use { cs ->
                for (i in 1..28) {
                    val y = 800f - (i - 1) * 26f
                    val tag = "Line${i.toString().padStart(2, '0')}"
                    cs.beginText()
                    cs.setFont(PDType1Font.HELVETICA, 12f)
                    cs.newLineAtOffset(60f, y)
                    cs.showText("$tag Alpha Bravo Charlie Delta Echo Foxtrot")
                    cs.endText()
                }
            }
            doc.save(file)
        }
        return file
    }
}
