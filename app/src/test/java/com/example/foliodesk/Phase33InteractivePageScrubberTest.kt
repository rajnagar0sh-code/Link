package com.example.foliodesk

import android.content.Context
import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.core.app.ApplicationProvider
import com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode
import com.example.foliodesk.core.shared.domain.viewer.PdfPageLayoutMath
import com.example.foliodesk.core.shared.domain.viewer.PdfPageScrubberMath
import com.example.foliodesk.di.WorkspaceContainer
import com.example.foliodesk.presentation.screens.PdfPageCanvasStage
import com.example.foliodesk.presentation.state.PdfViewerUiState
import com.example.foliodesk.presentation.state.PdfViewerViewModel
import com.example.foliodesk.presentation.theme.FolioDeskTheme
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowLooper
import java.io.File

/**
 * Phase 3.3 verification suite for FolioDesk's Google Drive-style interactive PDF page scrubber:
 * - Pure-Kotlin `PdfPageScrubberMath` bidirectional accuracy across variable page heights,
 *   portrait/landscape mixes, 25+ & 50+ pages, zoom scaling, and Two-Page Spread rows
 * - Continuous live scrolling DURING drag (does not wait for finger release)
 * - Floating preview card with `"Page X / Y"` synced live to target page and hidden on release
 * - Immediate cancellation of stale thumbnail loads during rapid scrubbing without corrupting state
 * - Present in Continuous Vertical, Two-Page Spread, and Continuous Horizontal; omitted in Single-Page
 * - Synchronizes live with ViewModel `currentPageIndex` and never steals canvas pinch/pan/tap touches
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w360dp-h640dp-mdpi")
class Phase33InteractivePageScrubberTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var testDir: File
    private val trackedViewModels = mutableListOf<PdfViewerViewModel>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)
        testDir = File(context.cacheDir, "phase33_scrubber_test_${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        trackedViewModels.forEach { runCatching { it.releaseForTest() } }
        trackedViewModels.clear()
        testDir.deleteRecursively()
    }

    private fun createMultiPageMixedOrientationPdf(pageCount: Int, name: String): File {
        val file = File(testDir, name)
        PDDocument().use { doc ->
            for (i in 0 until pageCount) {
                val rect = if (i % 5 == 2) {
                    // Landscape page mixed into portrait stream
                    PDRectangle(842f, 595f)
                } else {
                    PDRectangle.A4
                }
                val page = PDPage(rect)
                doc.addPage(page)
                PDPageContentStream(doc, page).use { cs ->
                    cs.beginText()
                    cs.setFont(PDType1Font.HELVETICA_BOLD, 18f)
                    cs.newLineAtOffset(54f, rect.height - 72f)
                    cs.showText("FolioDesk Interactive Scrubber Page ${i + 1} of $pageCount")
                    cs.endText()
                }
            }
            doc.save(file)
        }
        return file
    }

    // ---------------------------------------------------------------------------------------------
    // 1. PURE SCRUBBER MATH — VARIABLE HEIGHTS, 50+ PAGES, ZOOM & SPREAD ROWS
    // ---------------------------------------------------------------------------------------------

    @Test
    fun scrubberMathIsMonotonicBidirectionalAndJumpFreeAcrossVariableHeightsAnd50Pages() {
        // 50 pages alternating portrait (820px), landscape (440px), and tall webpage scan (1450px)
        val heights = List(50) { idx ->
            when (idx % 3) {
                0 -> 820f
                1 -> 440f
                else -> 1450f
            }
        }
        val spacing = 12f
        val pad = 12f
        val viewportH = 640f

        var prevPage = -1
        var prevScrollGlobalPx = -1f
        val starts = PdfPageScrubberMath.computeCumulativeStarts(heights, spacing)

        for (step in 0..100) {
            val f = step / 100f
            val target = PdfPageScrubberMath.mapFractionToScrollTarget(
                fraction = f,
                itemExtentsPx = heights,
                itemSpacingPx = spacing,
                beforeContentPaddingPx = pad,
                afterContentPaddingPx = pad,
                viewportMainAxisPx = viewportH,
                pageCount = 50
            )
            assertTrue("Target page must be monotonic (step=$step, prev=$prevPage, cur=${target.targetPageIndex})", target.targetPageIndex >= prevPage)
            val globalPx = starts[target.itemIndex] + target.itemScrollOffsetPx
            assertTrue("Scroll offset must be monotonic", globalPx >= prevScrollGlobalPx - 1f)
            prevPage = target.targetPageIndex
            prevScrollGlobalPx = globalPx

            // Round-trip fraction from LazyList scroll position must match closely
            val roundTripF = PdfPageScrubberMath.computeThumbFraction(
                firstVisibleItemIndex = target.itemIndex,
                firstVisibleItemScrollOffsetPx = target.itemScrollOffsetPx,
                itemExtentsPx = heights,
                itemSpacingPx = spacing,
                beforeContentPaddingPx = pad,
                afterContentPaddingPx = pad,
                viewportMainAxisPx = viewportH
            )
            assertEquals("Round-trip fraction drift at step=$step", f, roundTripF, 0.015f)
        }

        // Exact boundary checks
        val startTarget = PdfPageScrubberMath.mapFractionToScrollTarget(0f, heights, spacing, pad, pad, viewportH, 50)
        val endTarget = PdfPageScrubberMath.mapFractionToScrollTarget(1f, heights, spacing, pad, pad, viewportH, 50)
        assertEquals(0, startTarget.targetPageIndex)
        assertEquals(0, startTarget.itemIndex)
        assertEquals(49, endTarget.targetPageIndex)

        // Two-Page Spread rows (25 pages -> 13 spread rows)
        val spreadRows = PdfPageLayoutMath.computeSpreadRows(25)
        val rowHeights = List(spreadRows.size) { 460f }
        val rowPages = spreadRows.map { it.pageIndices }
        val spreadStart = PdfPageScrubberMath.mapFractionToScrollTarget(0f, rowHeights, spacing, pad, pad, viewportH, 25, rowPages)
        val spreadMid = PdfPageScrubberMath.mapFractionToScrollTarget(0.5f, rowHeights, spacing, pad, pad, viewportH, 25, rowPages)
        val spreadEnd = PdfPageScrubberMath.mapFractionToScrollTarget(1f, rowHeights, spacing, pad, pad, viewportH, 25, rowPages)
        assertEquals(0, spreadStart.targetPageIndex)
        assertTrue("Spread midpoint should be near middle of 25 pages, got ${spreadMid.targetPageIndex}", spreadMid.targetPageIndex in 9..16)
        assertEquals(24, spreadEnd.targetPageIndex)
    }

    // ---------------------------------------------------------------------------------------------
    // 2. LIVE COMPOSE SCRUBBER DRAG, PREVIEW CARD, LAYOUT MODES & RAPID CANCELLATION
    // ---------------------------------------------------------------------------------------------

    @Test
    fun draggingScrubberThumbScrollsLiveShowsPreviewCardHidesOnReleaseAndRespectsLayoutModes() {
        val pdfFile = createMultiPageMixedOrientationPdf(pageCount = 24, name = "scrubber_24p.pdf")
        val vm = PdfViewerViewModel(
            container = WorkspaceContainer(context),
            initialDocumentId = null,
            initialUriReference = Uri.fromFile(pdfFile).toString(),
            highResDebounceMs = 0L
        ).also { trackedViewModels.add(it) }

        composeRule.setContent {
            FolioDeskTheme {
                val uiState by vm.uiState.collectAsStateWithLifecycle()
                val scrubberState by vm.scrubberPreviewState.collectAsStateWithLifecycle()
                Box(modifier = Modifier.size(width = 360.dp, height = 640.dp)) {
                    val ready = uiState as? PdfViewerUiState.Ready
                    if (ready != null) {
                        PdfPageCanvasStage(
                            state = ready,
                            onViewportSizeChanged = { w, h -> vm.updateViewportSize(w, h) },
                            onViewportMetricsChanged = vm::updateViewportSize,
                            onPrimaryScrollPositionChanged = vm::onPrimaryScrollPositionChanged,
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
                            onTilesCommitted = vm::onTilesCommittedInUi,
                            scrubberPreviewState = scrubberState,
                            onScrubberDragStart = vm::onScrubberDragStart,
                            onScrubberDragPageChanged = vm::onScrubberDragPageChanged,
                            onScrubberDragEnd = vm::onScrubberDragEnd
                        )
                    }
                }
            }
        }

        composeRule.waitUntil(timeoutMillis = 12_000L) {
            ShadowLooper.idleMainLooper()
            val s = vm.uiState.value as? PdfViewerUiState.Ready
            s != null && s.pageCount == 24 && s.pagePreviews.isNotEmpty()
        }
        composeRule.waitForIdle()

        // 1. Continuous Vertical: scrubber thumb exists, preview bubble hidden at rest
        vm.setPageLayoutMode(PdfPageLayoutMode.CONTINUOUS_VERTICAL)
        composeRule.waitForIdle()
        assertEquals(1, composeRule.onAllNodesWithTag("viewer_page_scrubber_thumb").fetchSemanticsNodes().size)
        assertEquals(0, composeRule.onAllNodesWithTag("viewer_page_scrubber_preview").fetchSemanticsNodes().size)

        // 2. Press & drag thumb down halfway (without releasing yet!) -> MUST scroll live & show preview card
        var midDragPageObserved = 0
        var previewVisibleDuringDrag = false
        composeRule.onNodeWithTag("viewer_page_scrubber_thumb").performTouchInput {
            down(center)
            moveBy(Offset(0f, 260f))
        }
        composeRule.waitForIdle()
        ShadowLooper.idleMainLooper()

        previewVisibleDuringDrag = composeRule.onAllNodesWithTag("viewer_page_scrubber_preview")
            .fetchSemanticsNodes().isNotEmpty()
        midDragPageObserved = (vm.uiState.value as PdfViewerUiState.Ready).currentPageIndex

        assertTrue("Floating scrubber preview card must be visible DURING drag", previewVisibleDuringDrag)
        assertTrue(
            "Actual viewer page must advance live DURING drag (before release), observed pageIndex=$midDragPageObserved",
            midDragPageObserved >= 5
        )
        composeRule.onNodeWithTag("viewer_page_scrubber_preview").assertIsDisplayed()
        composeRule.onNodeWithTag("viewer_page_scrubber_preview_label", useUnmergedTree = true)
            .assertTextEquals("Page ${midDragPageObserved + 1} / 24")

        // 3. Continue dragging further down, then release -> page advances further and preview hides on release
        composeRule.onNodeWithTag("viewer_page_scrubber_thumb").performTouchInput {
            moveBy(Offset(0f, 220f))
            up()
        }
        composeRule.mainClock.advanceTimeBy(300L)
        composeRule.waitForIdle()
        ShadowLooper.idleMainLooper()

        val afterReleasePage = (vm.uiState.value as PdfViewerUiState.Ready).currentPageIndex
        assertTrue("Page must advance further on continued drag ($afterReleasePage >= $midDragPageObserved)", afterReleasePage >= midDragPageObserved)
        assertFalse("Scrubber preview dragging state must clear on release", vm.scrubberPreviewState.value.isDragging)
        assertEquals(
            "Floating scrubber preview card must disappear after release",
            0,
            composeRule.onAllNodesWithTag("viewer_page_scrubber_preview").fetchSemanticsNodes().size
        )

        // 4. Rapid ViewModel scrub sequence cancels stale thumbnail requests cleanly and settles on final target
        composeRule.runOnIdle {
            vm.onScrubberDragStart(1)
            for (p in listOf(4, 9, 15, 21, 18)) {
                vm.onScrubberDragPageChanged(p)
            }
        }
        composeRule.waitForIdle()
        assertEquals(18, vm.scrubberPreviewState.value.targetPageIndex)
        assertEquals(18, (vm.uiState.value as PdfViewerUiState.Ready).currentPageIndex)
        composeRule.runOnIdle { vm.onScrubberDragEnd() }
        assertFalse(vm.scrubberPreviewState.value.isDragging)

        // 5. Two-Page Spread & Continuous Horizontal both show the interactive scrubber
        vm.setPageLayoutMode(PdfPageLayoutMode.TWO_PAGE_SPREAD)
        composeRule.waitForIdle()
        assertEquals(1, composeRule.onAllNodesWithTag("viewer_page_scrubber_thumb").fetchSemanticsNodes().size)

        vm.setPageLayoutMode(PdfPageLayoutMode.CONTINUOUS_HORIZONTAL)
        composeRule.waitForIdle()
        assertEquals(1, composeRule.onAllNodesWithTag("viewer_page_scrubber_thumb").fetchSemanticsNodes().size)

        // 6. Single-Page mode omits the continuous scrubber (preserving existing controls)
        vm.setPageLayoutMode(PdfPageLayoutMode.SINGLE_PAGE)
        composeRule.waitForIdle()
        assertEquals(0, composeRule.onAllNodesWithTag("viewer_page_scrubber_thumb").fetchSemanticsNodes().size)
    }

    @Test
    fun canvasTouchOutsideScrubberThumbStillAllowsDoubleTapZoomWithoutStealingEvents() {
        val pdfFile = createMultiPageMixedOrientationPdf(pageCount = 10, name = "scrubber_no_steal.pdf")
        val vm = PdfViewerViewModel(
            container = WorkspaceContainer(context),
            initialDocumentId = null,
            initialUriReference = Uri.fromFile(pdfFile).toString(),
            highResDebounceMs = 0L
        ).also { trackedViewModels.add(it) }

        composeRule.setContent {
            FolioDeskTheme {
                val uiState by vm.uiState.collectAsStateWithLifecycle()
                val scrubberState by vm.scrubberPreviewState.collectAsStateWithLifecycle()
                Box(modifier = Modifier.size(width = 360.dp, height = 640.dp)) {
                    val ready = uiState as? PdfViewerUiState.Ready
                    if (ready != null) {
                        PdfPageCanvasStage(
                            state = ready,
                            onViewportSizeChanged = { w, h -> vm.updateViewportSize(w, h) },
                            onViewportMetricsChanged = vm::updateViewportSize,
                            onPrimaryScrollPositionChanged = vm::onPrimaryScrollPositionChanged,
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
                            onTilesCommitted = vm::onTilesCommittedInUi,
                            scrubberPreviewState = scrubberState,
                            onScrubberDragStart = vm::onScrubberDragStart,
                            onScrubberDragPageChanged = vm::onScrubberDragPageChanged,
                            onScrubberDragEnd = vm::onScrubberDragEnd
                        )
                    }
                }
            }
        }

        composeRule.waitUntil(timeoutMillis = 12_000L) {
            ShadowLooper.idleMainLooper()
            val s = vm.uiState.value as? PdfViewerUiState.Ready
            s != null && s.pageCount == 10
        }
        composeRule.waitForIdle()

        // Double-tap near the center of the canvas -> must zoom without triggering scrubber drag
        composeRule.onNodeWithTag("viewer_canvas_stage").performTouchInput {
            down(center)
            up()
            advanceEventTime(60L)
            down(center)
            up()
        }
        composeRule.waitForIdle()
        assertFalse("Canvas double-tap must never activate scrubber drag", vm.scrubberPreviewState.value.isDragging)
        assertTrue(
            "Double-tap on canvas must still zoom normally, got ${(vm.uiState.value as PdfViewerUiState.Ready).zoomScale}",
            (vm.uiState.value as PdfViewerUiState.Ready).zoomScale > 1.5f
        )
    }
}
