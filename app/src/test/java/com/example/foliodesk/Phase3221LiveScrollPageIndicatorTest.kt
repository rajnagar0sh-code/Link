package com.example.foliodesk

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertContentDescriptionEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.test.core.app.ApplicationProvider
import com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode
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
 * Phase 3.2.2.1 Compose + Robolectric regression suite for the live floating current-page
 * indicator pill (`viewer_live_page_indicator`):
 * - Not permanently stuck visible at rest before scrolling on initial open
 * - Appears immediately when scrolling / changing pages across Continuous Vertical, Two-Page Spread,
 *   and Continuous Horizontal with accurate `"Page X / Y"` text and `"Page X of Y"` TalkBack label
 * - Displays live scrubbed page during bottom-slider drag (`isExternalPageScrubbing`) and auto-hides
 *   cleanly after `LIVE_PAGE_INDICATOR_HIDE_DELAY_MS` once scrolling/scrubbing stops
 * - Remains hidden on single-page PDFs (no pointless `"Page 1 / 1"` clutter)
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], qualifiers = "w360dp-h640dp-mdpi")
class Phase3221LiveScrollPageIndicatorTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var testDir: File
    private val trackedViewModels = mutableListOf<PdfViewerViewModel>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)
        testDir = File(context.cacheDir, "phase3221_indicator_test_${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        trackedViewModels.forEach { runCatching { it.releaseForTest() } }
        trackedViewModels.clear()
        testDir.deleteRecursively()
    }

    private fun createMultiPageFixturePdf(pageCount: Int, name: String): File {
        val file = File(testDir, name)
        PDDocument().use { doc ->
            for (i in 0 until pageCount) {
                val page = PDPage(PDRectangle.A4)
                doc.addPage(page)
                PDPageContentStream(doc, page).use { cs ->
                    cs.beginText()
                    cs.setFont(PDType1Font.HELVETICA_BOLD, 18f)
                    cs.newLineAtOffset(72f, 740f)
                    cs.showText("FolioDesk Live Page Indicator Test Page ${i + 1}")
                    cs.endText()
                }
            }
            doc.save(file)
        }
        return file
    }

    @Test
    fun livePageIndicatorAppearsOnScrollAndScrubUpdatesLiveAcrossLayoutsAndAutoHidesAtRest() {
        val pdfFile = createMultiPageFixturePdf(pageCount = 12, name = "live_indicator_12p.pdf")
        val vm = PdfViewerViewModel(
            container = WorkspaceContainer(context),
            initialDocumentId = null,
            initialUriReference = Uri.fromFile(pdfFile).toString(),
            highResDebounceMs = 0L
        ).also { trackedViewModels.add(it) }

        var isScrubbing by mutableStateOf(false)
        var scrubPageIndex by mutableStateOf<Int?>(null)

        composeRule.setContent {
            FolioDeskTheme {
                val uiState by vm.uiState.collectAsStateWithLifecycle()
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
                            isExternalPageScrubbing = isScrubbing,
                            externalActivePageOverlayIndex = scrubPageIndex
                        )
                    }
                }
            }
        }

        composeRule.waitUntil(timeoutMillis = 12_000L) {
            ShadowLooper.idleMainLooper()
            val s = vm.uiState.value as? PdfViewerUiState.Ready
            s != null && s.pageCount == 12 && s.pagePreviews.isNotEmpty()
        }
        composeRule.waitForIdle()

        // 1. At initial rest on Page 1, the floating live page indicator MUST NOT be stuck permanently visible
        assertEquals(
            "Floating page indicator should be hidden at initial rest",
            0,
            composeRule.onAllNodesWithTag("viewer_live_page_indicator").fetchSemanticsNodes().size
        )

        // 2. Simulate scrolling through Continuous Vertical -> dominant page advances to Page 5 (index 4)
        vm.setPageLayoutMode(PdfPageLayoutMode.CONTINUOUS_VERTICAL)
        composeRule.runOnIdle {
            vm.onVisiblePagesChanged(linkedSetOf(4, 5), dominantPageIndex = 4)
        }
        composeRule.waitUntil(timeoutMillis = 3_000L) {
            composeRule.onAllNodesWithTag("viewer_live_page_indicator").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("viewer_live_page_indicator")
            .assertIsDisplayed()
            .assertTextEquals("Page 5 / 12")
            .assertContentDescriptionEquals("Page 5 of 12")

        // 3. Auto-hide after inactivity (~1100ms delay + 220ms fade-out)
        composeRule.mainClock.advanceTimeBy(1_600L)
        composeRule.waitForIdle()
        assertEquals(
            "Floating page indicator must auto-hide after scroll stops",
            0,
            composeRule.onAllNodesWithTag("viewer_live_page_indicator").fetchSemanticsNodes().size
        )

        // 4. Switch to Two-Page Spread and advance to Page 8 (index 7)
        vm.setPageLayoutMode(PdfPageLayoutMode.TWO_PAGE_SPREAD)
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            vm.onVisiblePagesChanged(linkedSetOf(7, 8), dominantPageIndex = 7)
        }
        composeRule.waitUntil(timeoutMillis = 3_000L) {
            composeRule.onAllNodesWithTag("viewer_live_page_indicator").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("viewer_live_page_indicator")
            .assertIsDisplayed()
            .assertTextEquals("Page 8 / 12")

        // 5. Switch to Continuous Horizontal and advance to Page 11 (index 10)
        vm.setPageLayoutMode(PdfPageLayoutMode.CONTINUOUS_HORIZONTAL)
        composeRule.waitForIdle()
        composeRule.runOnIdle {
            vm.onVisiblePagesChanged(linkedSetOf(10), dominantPageIndex = 10)
        }
        composeRule.waitUntil(timeoutMillis = 3_000L) {
            composeRule.onAllNodesWithTag("viewer_live_page_indicator").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("viewer_live_page_indicator")
            .assertIsDisplayed()
            .assertTextEquals("Page 11 / 12")

        // 6. Bottom-slider scrubbing displays the live scrubbed page immediately while held
        composeRule.runOnIdle {
            isScrubbing = true
            scrubPageIndex = 2 // Page 3
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("viewer_live_page_indicator")
            .assertIsDisplayed()
            .assertTextEquals("Page 3 / 12")
            .assertContentDescriptionEquals("Page 3 of 12")

        // Advance past hide delay WHILE still scrubbing -> must STAY visible!
        composeRule.mainClock.advanceTimeBy(1_500L)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("viewer_live_page_indicator").assertIsDisplayed()

        // Release slider scrub -> must auto-hide cleanly after hide delay
        composeRule.runOnIdle {
            isScrubbing = false
            scrubPageIndex = null
        }
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(1_300L)
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(400L)
        composeRule.waitForIdle()
        assertEquals(
            "Floating page indicator must auto-hide after releasing slider scrub",
            0,
            composeRule.onAllNodesWithTag("viewer_live_page_indicator").fetchSemanticsNodes().size
        )
    }

    @Test
    fun singlePageDocumentDoesNotShowFloatingLivePageIndicator() {
        val pdfFile = createMultiPageFixturePdf(pageCount = 1, name = "single_page_indicator.pdf")
        val vm = PdfViewerViewModel(
            container = WorkspaceContainer(context),
            initialDocumentId = null,
            initialUriReference = Uri.fromFile(pdfFile).toString(),
            highResDebounceMs = 0L
        ).also { trackedViewModels.add(it) }

        composeRule.setContent {
            FolioDeskTheme {
                val uiState by vm.uiState.collectAsStateWithLifecycle()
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
                            onCopySelection = {},
                            onSelectAllSelection = {},
                            onSearchSelection = {},
                            onShareSelection = {},
                            onClearSelection = vm::clearTextSelection,
                            onPreviewsCommitted = vm::onPreviewsCommittedInUi,
                            onTilesCommitted = vm::onTilesCommittedInUi,
                            isExternalPageScrubbing = true,
                            externalActivePageOverlayIndex = 0
                        )
                    }
                }
            }
        }

        composeRule.waitUntil(timeoutMillis = 10_000L) {
            ShadowLooper.idleMainLooper()
            val s = vm.uiState.value as? PdfViewerUiState.Ready
            s != null && s.pageCount == 1
        }
        composeRule.waitForIdle()
        assertTrue(
            "Single-page PDF must never show floating page indicator",
            composeRule.onAllNodesWithTag("viewer_live_page_indicator").fetchSemanticsNodes().isEmpty()
        )
    }
}
