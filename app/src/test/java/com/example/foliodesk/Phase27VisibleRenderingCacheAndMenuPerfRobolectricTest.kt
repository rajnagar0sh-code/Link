package com.example.foliodesk

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.size
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.example.foliodesk.core.shared.domain.model.AppThemeMode
import com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode
import com.example.foliodesk.core.shared.domain.model.ToolAvailability
import com.example.foliodesk.core.shared.domain.registry.Phase1ToolCatalog
import com.example.foliodesk.core.shared.domain.viewer.PdfPageGeometry
import com.example.foliodesk.core.shared.domain.viewer.PdfPanOffset
import com.example.foliodesk.core.shared.domain.viewer.PdfViewportCalculator
import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import com.example.foliodesk.di.WorkspaceContainer
import com.example.foliodesk.platform.android.pdf.PdfDocumentInfo
import com.example.foliodesk.platform.android.pdf.PdfOpenResult
import com.example.foliodesk.platform.android.pdf.PdfPagePreviewCache
import com.example.foliodesk.platform.android.pdf.PdfRenderedPage
import com.example.foliodesk.platform.android.pdf.PdfRenderedTile
import com.example.foliodesk.platform.android.pdf.PdfTileCache
import com.example.foliodesk.platform.android.pdf.PdfTileKey
import com.example.foliodesk.platform.android.pdf.PdfViewerEngine
import com.example.foliodesk.presentation.brand.BrandIdentity
import com.example.foliodesk.presentation.screens.PdfViewerScreen
import com.example.foliodesk.presentation.state.PdfViewerUiState
import com.example.foliodesk.presentation.state.PdfViewerViewModel
import com.example.foliodesk.presentation.theme.FolioDeskTheme
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import org.junit.After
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
import org.robolectric.shadows.ShadowLooper
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 2.7 Acceptance & Regression Suite verifying:
 * A & D. Exact 3-page Two-Page Spread rendering guarantee (cover + spread pair 2-3 simultaneously
 *        rendered with zero dark/number-only placeholders) plus 10-, 40-, 100-page, and mixed-size PDFs.
 * B.     Strict three-tier cache pinning & eviction ordering for PdfPagePreviewCache and PdfTileCache
 *        (never evicts pinned visible entries under soft budget, evicts off-screen before adjacent,
 *        protects active UI bitmaps from premature recycling, downsamples fairly before evicting).
 * C.     Coalescing prioritized single-worker preview queue (no starvation on rapid viewport callbacks,
 *        no duplicate identical renders, clean cancellation on switchDocument, per-page error + Retry UI).
 * D(Tile). Required visible tiles are never truncated above 16 while optional prefetch tiles stay
 *        bounded, and ALL simultaneously visible pages (including all 3 in Two-Page Spread) receive tiles.
 * E.     Isolated View-Mode menu triggers ZERO canvas recompositions, ZERO render/OCR jobs, ZERO
 *        cache evictions, and records first-open vs subsequent-open latency on 3-page and 100-page PDFs.
 * F & G. Updated OCR ToolRegistry metadata, preserved 9 AVAILABLE / 44 PLANNED tools, and Phase 2.7 / 0.2.7 version.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class Phase27VisibleRenderingCacheAndMenuPerfRobolectricTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var testDir: File
    private val trackedViewModels = mutableListOf<PdfViewerViewModel>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)
        testDir = File(context.cacheDir, "phase27_fixtures_${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        trackedViewModels.forEach { runCatching { it.releaseForTest() } }
        trackedViewModels.clear()
        runCatching { testDir.deleteRecursively() }
    }

    private fun track(vm: PdfViewerViewModel): PdfViewerViewModel = vm.also { trackedViewModels.add(it) }

    // ---------------------------------------------------------------------------------------------
    // A & D. EXACT 3-PAGE TWO-PAGE SPREAD SCREENSHOT REGRESSION + MULTI-SIZE PDFS
    // ---------------------------------------------------------------------------------------------

    @Test
    @Config(sdk = [33], qualifiers = "w360dp-h640dp-mdpi")
    fun threePageTwoPageSpreadRendersCoverAndBothSpreadPagesWithNoBlankPlaceholder() {
        val pdf3 = createTextPdf("three_page_spread_fixture.pdf", pageCount = 3)
        val container = WorkspaceContainer(context)
        val vm = track(
            PdfViewerViewModel(
                container = container,
                initialDocumentId = null,
                initialUriReference = Uri.fromFile(pdf3).toString(),
                highResDebounceMs = 0L
            )
        )

        composeRule.setContent {
            // Render in Dark Theme matching the exact dark-mode Two-Page Spread bug report
            FolioDeskTheme(themeMode = AppThemeMode.DARK) {
                Box(modifier = Modifier.size(width = 360.dp, height = 640.dp)) {
                    PdfViewerScreen(
                        viewModel = vm,
                        onNavigateBack = {},
                        onShareDocument = {},
                        onPickAnotherPdf = {}
                    )
                }
            }
        }

        // Wait for initial load
        waitForReady(vm)

        // Switch to Two-Page Spread (cover page 0 on row 0 + spread pages 1 & 2 on row 1)
        vm.setPageLayoutMode(PdfPageLayoutMode.TWO_PAGE_SPREAD)
        composeRule.waitUntil(timeoutMillis = 12_000L) {
            ShadowLooper.idleMainLooper()
            val ready = vm.uiState.value as? PdfViewerUiState.Ready ?: return@waitUntil false
            ready.pageLayoutMode == PdfPageLayoutMode.TWO_PAGE_SPREAD &&
                (0..2).all { idx -> ready.pagePreviews[idx]?.bitmap?.let { !it.isRecycled } == true }
        }
        composeRule.waitForIdle()

        // Verify ALL 3 simultaneously visible pages (cover page 0 + spread pair 1 & 2) have valid bitmaps
        val spreadState = vm.uiState.value as PdfViewerUiState.Ready
        assertEquals(3, spreadState.pageCount)
        for (idx in 0..2) {
            val preview = spreadState.pagePreviews[idx]
            assertNotNull("Page ${idx + 1} preview must be rendered in Two-Page Spread", preview)
            assertFalse("Page ${idx + 1} bitmap must not be recycled", preview!!.bitmap.isRecycled)
            assertTrue("Page ${idx + 1} bitmap width must be positive", preview.bitmap.width >= 100)
        }
        assertEquals(0, vm.renderDiagnostics().missingVisiblePageCount)
        assertTrue(composeRule.onAllNodesWithTag("viewer_page_loading_0").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithTag("viewer_page_loading_1").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithTag("viewer_page_loading_2").fetchSemanticsNodes().isEmpty())

        // Simulate changing current page to page 3 (matching "Page 3 of 3" in screenshot) — cover page 1 MUST remain rendered!
        vm.goToPage(2)
        vm.onVisiblePagesChanged(linkedSetOf(0, 1, 2), dominantPageIndex = 2)
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            ShadowLooper.idleMainLooper()
            val ready = vm.uiState.value as? PdfViewerUiState.Ready ?: return@waitUntil false
            ready.currentPageIndex == 2 &&
                (0..2).all { idx -> ready.pagePreviews[idx]?.bitmap?.let { !it.isRecycled } == true }
        }
        val afterPage3 = vm.uiState.value as PdfViewerUiState.Ready
        assertNotNull("Cover page 0 must NEVER become blank when page 3 is current", afterPage3.pagePreviews[0])
        assertEquals(0, vm.renderDiagnostics().missingVisiblePageCount)

        // Open layout menu, switch through all 4 layouts and back to Two-Page Spread, then zoom to 4x
        composeRule.onNodeWithTag("viewer_action_layout").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("viewer_layout_menu").assertIsDisplayed()
        composeRule.onNodeWithTag("viewer_layout_option_continuous_vertical").performClick()
        composeRule.waitForIdle()
        vm.setPageLayoutMode(PdfPageLayoutMode.SINGLE_PAGE)
        composeRule.waitForIdle()
        vm.setPageLayoutMode(PdfPageLayoutMode.CONTINUOUS_HORIZONTAL)
        composeRule.waitForIdle()
        vm.setPageLayoutMode(PdfPageLayoutMode.TWO_PAGE_SPREAD)
        vm.setZoom(4.0f)

        composeRule.waitUntil(timeoutMillis = 12_000L) {
            ShadowLooper.idleMainLooper()
            val ready = vm.uiState.value as? PdfViewerUiState.Ready ?: return@waitUntil false
            ready.pageLayoutMode == PdfPageLayoutMode.TWO_PAGE_SPREAD &&
                (0..2).all { idx -> ready.pagePreviews[idx]?.bitmap?.let { !it.isRecycled } == true }
        }
        val finalSpread = vm.uiState.value as PdfViewerUiState.Ready
        assertTrue((0..2).all { finalSpread.pagePreviews[it]?.bitmap?.let { b -> !b.isRecycled } == true })
        assertEquals(0, vm.renderDiagnostics().missingVisiblePageCount)
    }

    @Test
    @Config(sdk = [33], qualifiers = "w360dp-h640dp-mdpi")
    fun multiSizeAndMixedDimensionPdfsGuaranteeVisiblePagesRenderedLazilyAndBounded() {
        val fixtures = listOf(
            "ten_page.pdf" to 10,
            "forty_page.pdf" to 40,
            "hundred_page.pdf" to 100
        )

        for ((name, count) in fixtures) {
            val file = createTextPdf(name, pageCount = count)
            val container = WorkspaceContainer(context)
            val vm = PdfViewerViewModel(
                container = container,
                initialDocumentId = null,
                initialUriReference = Uri.fromFile(file).toString(),
                highResDebounceMs = 0L,
                previewCache = PdfPagePreviewCache(maxBytes = 8L * 1024L * 1024L)
            )
            try {
                vm.updateViewportSize(480f, 800f)
                waitForReady(vm)

                // Jump to middle spread where 3 pages are visible
                vm.setPageLayoutMode(PdfPageLayoutMode.TWO_PAGE_SPREAD)
                val visibleWindow = linkedSetOf(count / 2 - 1, count / 2, count / 2 + 1)
                vm.onVisiblePagesChanged(visibleWindow, dominantPageIndex = count / 2)

                waitUntilCondition(timeoutMs = 12_000L) {
                    val ready = vm.uiState.value as? PdfViewerUiState.Ready ?: return@waitUntilCondition false
                    visibleWindow.all { idx -> ready.pagePreviews[idx]?.bitmap?.let { !it.isRecycled } == true }
                }

                val diag = vm.renderDiagnostics()
                val pStats = vm.previewCacheStats()
                assertEquals("Zero missing visible pages for $name", 0, diag.missingVisiblePageCount)
                assertTrue(
                    "Cache bytes must stay within hard safety ceiling for $name",
                    pStats.currentBytes <= pStats.hardCeilingBytes
                )
                if (count >= 40) {
                    assertTrue(
                        "Rendering must stay lazy for $count-page PDF (rendered=${vm.totalPreviewRendersPerformed()})",
                        vm.totalPreviewRendersPerformed() < count
                    )
                }
            } finally {
                vm.releaseForTest()
            }
        }

        // Mixed-dimension PDF (portrait + wide landscape + tall banner)
        val mixedFile = createMixedDimensionPdf("mixed_size_phase27.pdf")
        val container = WorkspaceContainer(context)
        val vm = PdfViewerViewModel(
            container = container,
            initialDocumentId = null,
            initialUriReference = Uri.fromFile(mixedFile).toString(),
            highResDebounceMs = 0L,
            previewCache = PdfPagePreviewCache(maxBytes = 8L * 1024L * 1024L)
        )
        try {
            vm.updateViewportSize(480f, 800f)
            waitForReady(vm)
            vm.onVisiblePagesChanged(linkedSetOf(0, 1, 2), dominantPageIndex = 1)
            waitUntilCondition(timeoutMs = 12_000L) {
                val ready = vm.uiState.value as? PdfViewerUiState.Ready ?: return@waitUntilCondition false
                (0..2).all { idx -> ready.pagePreviews[idx]?.bitmap?.let { !it.isRecycled } == true }
            }
            assertEquals(0, vm.renderDiagnostics().missingVisiblePageCount)
        } finally {
            vm.releaseForTest()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // B. CACHE PINNING, EVICTION ORDERING, ACTIVE-UI PROTECTION & DOWNSAMPLING
    // ---------------------------------------------------------------------------------------------

    @Test
    fun previewAndTileCachesProtectPinnedVisibleEntriesAndEvictOffScreenBeforeAdjacent() {
        val uriA = "file:///docA.pdf"
        val uriB = "file:///docB.pdf"
        // Each 400x400 ARGB_8888 bitmap = 640,000 bytes (~625 KB)
        fun makePreview(page: Int): PdfRenderedPage {
            val bmp = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)
            return PdfRenderedPage(page, bmp, 595, 842)
        }

        // Soft budget holds 2 bitmaps (1.4MB), reserved visible holds 4 bitmaps (2.8MB), ceiling 5 bitmaps (3.5MB)
        val previewCache = PdfPagePreviewCache(
            maxBytes = 1_400_000L,
            maxEntries = 10,
            reservedVisibleBytes = 2_800_000L,
            hardCeilingBytes = 3_500_000L
        )

        // Pin pages 0, 1, 2 as visible; mark page 3 as adjacent; pages 4 & 5 are off-screen
        previewCache.setPinnedAndAdjacentPages(uriA, visiblePages = setOf(0, 1, 2), adjacentPages = setOf(3))
        val p0 = makePreview(0)
        val p1 = makePreview(1)
        val p2 = makePreview(2)
        val p3 = makePreview(3)
        val p4 = makePreview(4)
        val p5 = makePreview(5)

        previewCache.onPreviewsCommittedInUi(setOf(p0.bitmap, p1.bitmap, p2.bitmap))
        previewCache.put(uriA, p0)
        previewCache.put(uriA, p1)
        previewCache.put(uriA, p2)
        previewCache.put(uriA, p3)
        previewCache.put(uriA, p4)
        previewCache.put(uriA, p5)

        // Visible pinned pages 0, 1, 2 MUST survive eviction under soft budget pressure
        assertNotNull("Visible pinned page 0 must not be evicted", previewCache.get(uriA, 0))
        assertNotNull("Visible pinned page 1 must not be evicted", previewCache.get(uriA, 1))
        assertNotNull("Visible pinned page 2 must not be evicted", previewCache.get(uriA, 2))
        assertFalse("Active UI bitmap 0 must never be recycled", p0.bitmap.isRecycled)
        assertFalse("Active UI bitmap 1 must never be recycled", p1.bitmap.isRecycled)
        assertFalse("Active UI bitmap 2 must never be recycled", p2.bitmap.isRecycled)
        assertTrue("Expected non-visible eviction under tight soft budget", previewCache.stats().evictionCount > 0)

        // Verify off-screen (page 9) is evicted strictly before adjacent (page 2)
        val orderCache = PdfPagePreviewCache(
            maxBytes = 2_600_000L, // fits 4 bitmaps (4 * 640KB = 2.56MB)
            maxEntries = 10,
            reservedVisibleBytes = 3_200_000L,
            hardCeilingBytes = 4_000_000L
        )
        orderCache.setPinnedAndAdjacentPages(uriA, visiblePages = setOf(0, 1), adjacentPages = setOf(2))
        orderCache.put(uriA, makePreview(0))
        orderCache.put(uriA, makePreview(1))
        orderCache.put(uriA, makePreview(2)) // adjacent
        orderCache.put(uriA, makePreview(9)) // off-screen
        orderCache.put(uriA, makePreview(10)) // triggers trim -> must evict off-screen 9 before adjacent 2
        assertNotNull("Visible page 0 retained", orderCache.get(uriA, 0))
        assertNotNull("Visible page 1 retained", orderCache.get(uriA, 1))
        assertNotNull("Adjacent page 2 retained over off-screen page 9", orderCache.get(uriA, 2))
        assertEquals("Off-screen page 9 evicted first", null, orderCache.get(uriA, 9))

        // Document switch clears stale entries cleanly without recycling active UI bitmaps until retired
        previewCache.put(uriB, makePreview(0))
        previewCache.evictDocument(uriA)
        assertEquals(null, previewCache.get(uriA, 0))
        assertFalse("Active UI bitmap stays safe until Compose commits replacement", p0.bitmap.isRecycled)
        previewCache.onPreviewsCommittedInUi(emptySet())
        assertTrue("Retired bitmap safely recycled once Compose drops reference", p0.bitmap.isRecycled)
        assertNotNull("Other document entry unaffected", previewCache.get(uriB, 0))

        // Verify PdfTileCache pins visible tiles against soft-budget eviction as well
        val tileCache = PdfTileCache(
            maxBytes = 1_400_000L, // ~2 bitmaps
            reservedVisibleBytes = 2_800_000L, // ~4 bitmaps
            hardCeilingBytes = 3_500_000L
        )
        val kVis0 = PdfTileKey(uriA, pageIndex = 0, col = 0, row = 0, gridCols = 2, gridRows = 2, qualityBucket = 2)
        val kVis1 = PdfTileKey(uriA, pageIndex = 1, col = 0, row = 0, gridCols = 2, gridRows = 2, qualityBucket = 2)
        val kVis2 = PdfTileKey(uriA, pageIndex = 2, col = 0, row = 0, gridCols = 2, gridRows = 2, qualityBucket = 2)
        val kOff = PdfTileKey(uriA, pageIndex = 9, col = 0, row = 0, gridCols = 2, gridRows = 2, qualityBucket = 2)
        tileCache.setPinnedKeys(setOf(kVis0, kVis1, kVis2))
        val box = OcrBoundingBox(0f, 0f, 0.5f, 0.5f)
        val t0 = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)
        val t1 = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)
        val t2 = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)
        val tOff = Bitmap.createBitmap(400, 400, Bitmap.Config.ARGB_8888)
        tileCache.onTilesCommittedInUi(setOf(t0, t1, t2))
        tileCache.put(PdfRenderedTile(kOff, box, tOff))
        tileCache.put(PdfRenderedTile(kVis0, box, t0))
        tileCache.put(PdfRenderedTile(kVis1, box, t1))
        tileCache.put(PdfRenderedTile(kVis2, box, t2))
        assertNotNull("Pinned visible tile 0 survives soft budget", tileCache.get(kVis0))
        assertNotNull("Pinned visible tile 1 survives soft budget", tileCache.get(kVis1))
        assertNotNull("Pinned visible tile 2 survives soft budget", tileCache.get(kVis2))
        assertEquals("Off-screen tile evicted first", null, tileCache.get(kOff))

        // Verify memory-aware preview resolution downsamples before evicting when multiple pages share tight budget
        val singlePageW = PdfViewportCalculator.targetPreviewWidthPx(
            viewportWidthPx = 1080f,
            viewportHeightPx = 1920f,
            pageWidthPts = 595,
            pageHeightPts = 842,
            visiblePageCount = 1,
            isDominantPage = true,
            availablePreviewBudgetBytes = 14L * 1024L * 1024L
        )
        val threeTightW = PdfViewportCalculator.targetPreviewWidthPx(
            viewportWidthPx = 1080f,
            viewportHeightPx = 1920f,
            pageWidthPts = 595,
            pageHeightPts = 842,
            visiblePageCount = 3,
            isDominantPage = false,
            availablePreviewBudgetBytes = 4L * 1024L * 1024L // tight 4MB budget shared across 3 pages
        )
        assertTrue(
            "Multi-page tight budget must downsample fairly (threeTightW=$threeTightW < singlePageW=$singlePageW)",
            threeTightW < singlePageW && threeTightW >= PdfViewportCalculator.MIN_VISIBLE_PREVIEW_WIDTH_PX
        )
    }

    // ---------------------------------------------------------------------------------------------
    // C. COALESCING QUEUE, NO STARVATION, DOCUMENT SWITCH CANCELLATION & PER-PAGE RETRY UI
    // ---------------------------------------------------------------------------------------------

    @Test
    @Config(sdk = [33], qualifiers = "w360dp-h640dp-mdpi")
    fun coalescingPreviewQueuePreventsStarvationAndSupportsPerPageFailureRetryInCompose() {
        val fakeEngine = FakeControllablePdfEngine(
            pageCount = 5,
            renderDelayMs = 25L
        )
        // Fail page 1 on the first render attempt to verify recoverable per-page error + Retry UI
        fakeEngine.failNextRenderForPage.set(1)

        val container = WorkspaceContainer(context)
        val vm = track(
            PdfViewerViewModel(
                container = container,
                initialDocumentId = null,
                initialUriReference = "file:///fake_coalescing_doc.pdf",
                highResDebounceMs = 0L,
                viewerEngineOverride = fakeEngine
            )
        )

        composeRule.setContent {
            FolioDeskTheme(themeMode = AppThemeMode.DARK) {
                Box(modifier = Modifier.size(width = 360.dp, height = 640.dp)) {
                    PdfViewerScreen(
                        viewModel = vm,
                        onNavigateBack = {},
                        onShareDocument = {},
                        onPickAnotherPdf = {}
                    )
                }
            }
        }

        waitForReady(vm)
        vm.setPageLayoutMode(PdfPageLayoutMode.TWO_PAGE_SPREAD)

        // Burst rapid viewport callbacks while page renders are in flight — MUST coalesce without starving page 0!
        repeat(8) { step ->
            vm.onVisiblePagesChanged(linkedSetOf(0, 1, 2), dominantPageIndex = if (step % 2 == 0) 2 else 1)
        }

        composeRule.waitUntil(timeoutMillis = 12_000L) {
            ShadowLooper.idleMainLooper()
            val ready = vm.uiState.value as? PdfViewerUiState.Ready ?: return@waitUntil false
            ready.pagePreviews[0] != null &&
                ready.pagePreviews[2] != null &&
                ready.pageRenderErrors.containsKey(1)
        }
        composeRule.waitForIdle()

        // Pages 0 and 2 rendered cleanly with zero starvation, and page 0 was NOT duplicated 8 times!
        val readyWithError = vm.uiState.value as PdfViewerUiState.Ready
        assertNotNull("Cover page 0 must complete despite rapid viewport callbacks", readyWithError.pagePreviews[0])
        assertNotNull("Spread page 2 must complete despite rapid viewport callbacks", readyWithError.pagePreviews[2])
        assertTrue(
            "Coalescing must prevent duplicate renders of page 0 (calls=${fakeEngine.renderCallsForPage(0)})",
            fakeEngine.renderCallsForPage(0) <= 2
        )
        assertNotNull("Failed page 1 must report recoverable error", readyWithError.pageRenderErrors[1])

        // Ensure spread row 1 (containing failed page 1) is fully in view inside 360x640 viewport, then tap Retry
        vm.goToPage(1)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("viewer_page_error_1").assertIsDisplayed()
        composeRule.onNodeWithTag("viewer_page_retry_1").assertIsDisplayed()
        composeRule.onNodeWithTag("viewer_page_retry_1").performClick()

        composeRule.waitUntil(timeoutMillis = 8_000L) {
            ShadowLooper.idleMainLooper()
            val ready = vm.uiState.value as? PdfViewerUiState.Ready ?: return@waitUntil false
            ready.pagePreviews[1] != null &&
                !ready.pageRenderErrors.containsKey(1) &&
                ready.renderingPageIndices.isEmpty()
        }
        val recovered = vm.uiState.value as PdfViewerUiState.Ready
        assertNotNull("Retried page 1 must render after tapping Retry", recovered.pagePreviews[1])
        assertEquals(0, vm.renderDiagnostics().missingVisiblePageCount)

        // Switching document cancels stale jobs and clears old document cache cleanly
        vm.switchDocument(newDocumentId = null, newUriReference = "file:///fake_second_doc.pdf")
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            ShadowLooper.idleMainLooper()
            val ready = vm.uiState.value as? PdfViewerUiState.Ready ?: return@waitUntil false
            ready.uriReference == "file:///fake_second_doc.pdf" &&
                (0..2).all { idx -> ready.pagePreviews[idx]?.bitmap?.let { !it.isRecycled } == true }
        }
        assertEquals(0, vm.renderDiagnostics().missingVisiblePageCount)
    }

    // ---------------------------------------------------------------------------------------------
    // D (TILES). REQUIRED VISIBLE TILES NEVER TRUNCATED (>16) & ALL 3 VISIBLE PAGES RECEIVE TILES
    // ---------------------------------------------------------------------------------------------

    @Test
    fun tilePlanNeverTruncatesRequiredVisibleTilesAbove16AndAllThreeVisiblePagesReceiveTiles() {
        // 1. Force a viewport where full visible area needs > 16 tiles (5x5 = 25+ required visible tiles)
        val hugePlan = requireNotNull(
            PdfViewportCalculator.computeTilePlan(
                viewportWidthPx = 1080f,
                viewportHeightPx = 1080f,
                pageWidthPts = 600,
                pageHeightPts = 600,
                zoomScale = 6.0f, // bucket 4 -> effectiveScale 8.0 -> 8640x8640 full page
                panOffset = PdfPanOffset.Zero,
                tileSizePx = 1024,
                includePrefetchRing = true,
                visibleNormalizedRectOverride = OcrBoundingBox(0f, 0f, 0.70f, 0.70f)
            )
        )
        assertTrue(
            "Visible tile count must exceed legacy 16-tile cap without truncation (actual=${hugePlan.visibleTileCount})",
            hugePlan.visibleTileCount > PdfViewportCalculator.MAX_TILES_PER_PLAN
        )
        assertEquals(
            "All required visible tiles must be retained in tiles list",
            hugePlan.visibleTileCount + hugePlan.prefetchTileCount,
            hugePlan.tiles.size
        )
        assertTrue(
            "Optional prefetch tiles remain separately bounded (actual=${hugePlan.prefetchTileCount})",
            hugePlan.prefetchTileCount <= PdfViewportCalculator.MAX_PREFETCH_TILES_PER_PLAN
        )
        // Verify full visible region [0..0.70] x [0..0.70] is completely covered by returned tiles
        val coveredMaxRight = hugePlan.tiles.maxOf { it.normalizedRect.right }
        val coveredMaxBottom = hugePlan.tiles.maxOf { it.normalizedRect.bottom }
        assertTrue("Tiles cover full visible right edge ($coveredMaxRight >= 0.70)", coveredMaxRight >= 0.70f)
        assertTrue("Tiles cover full visible bottom edge ($coveredMaxBottom >= 0.70)", coveredMaxBottom >= 0.70f)

        // 2. Verify ALL 3 simultaneously visible pages in Two-Page Spread receive high-res tiles at 3x zoom
        val fakeEngine = FakeControllablePdfEngine(pageCount = 3, renderDelayMs = 5L)
        val container = WorkspaceContainer(context)
        val vm = track(
            PdfViewerViewModel(
                container = container,
                initialDocumentId = null,
                initialUriReference = "file:///fake_3page_tiles.pdf",
                highResDebounceMs = 0L,
                viewerEngineOverride = fakeEngine
            )
        )
        vm.updateViewportSize(1080f, 1920f)
        waitForReady(vm)
        vm.setPageLayoutMode(PdfPageLayoutMode.TWO_PAGE_SPREAD)
        vm.onVisiblePagesChanged(linkedSetOf(0, 1, 2), dominantPageIndex = 0)
        vm.onVisiblePageRectsUpdated(
            mapOf(
                0 to OcrBoundingBox(0f, 0f, 1f, 1f),
                1 to OcrBoundingBox(0f, 0f, 1f, 1f),
                2 to OcrBoundingBox(0f, 0f, 1f, 1f)
            )
        )
        vm.setZoom(3.0f)

        waitUntilCondition(timeoutMs = 10_000L) {
            val ready = vm.uiState.value as? PdfViewerUiState.Ready ?: return@waitUntilCondition false
            (0..2).all { idx -> ready.pageTiles[idx]?.isNotEmpty() == true }
        }

        val tiledState = vm.uiState.value as PdfViewerUiState.Ready
        for (idx in 0..2) {
            assertTrue(
                "All 3 simultaneously visible pages must receive high-res tiles (missing page $idx)",
                tiledState.pageTiles[idx]?.isNotEmpty() == true
            )
        }
        assertTrue(vm.totalTileRendersPerformed() >= 3)
    }

    // ---------------------------------------------------------------------------------------------
    // E. ISOLATED VIEW-MODE MENU — ZERO CANVAS RECOMPOSITIONS, ZERO RENDER CHURN & LATENCY METRICS
    // ---------------------------------------------------------------------------------------------

    @Test
    @Config(sdk = [33], qualifiers = "w360dp-h640dp-mdpi")
    fun layoutMenuToggleCausesZeroCanvasRecompositionsZeroRenderJobsAndMeasuresLatency() {
        val pdf3 = createTextPdf("menu_perf_3page.pdf", pageCount = 3)
        val container = WorkspaceContainer(context)
        val vm = track(
            PdfViewerViewModel(
                container = container,
                initialDocumentId = null,
                initialUriReference = Uri.fromFile(pdf3).toString(),
                highResDebounceMs = 0L
            )
        )

        val canvasRecompositionCount = AtomicInteger(0)
        val toggleDurationsNs = CopyOnWriteArrayList<Pair<Boolean, Long>>()

        composeRule.setContent {
            FolioDeskTheme {
                Box(modifier = Modifier.size(width = 360.dp, height = 640.dp)) {
                    PdfViewerScreen(
                        viewModel = vm,
                        onNavigateBack = {},
                        onShareDocument = {},
                        onPickAnotherPdf = {},
                        onCanvasRecomposedForTesting = { canvasRecompositionCount.incrementAndGet() },
                        onLayoutMenuToggleTraced = { expanded, nanos -> toggleDurationsNs.add(expanded to nanos) }
                    )
                }
            }
        }

        // Wait until all initial previews, background renders, and text extraction settle cleanly
        composeRule.waitUntil(timeoutMillis = 12_000L) {
            ShadowLooper.idleMainLooper()
            val ready = vm.uiState.value as? PdfViewerUiState.Ready ?: return@waitUntil false
            val diag = vm.renderDiagnostics()
            ready.pagePreviews[0] != null &&
                ready.isTextLayerLoaded &&
                ready.renderingPageIndices.isEmpty() &&
                !ready.isRenderingPage &&
                diag.activeRenderCount == 0 &&
                diag.pendingRenderCount == 0
        }
        composeRule.waitForIdle()

        // Snapshot counters right before opening the View-Mode menu
        val canvasBefore = canvasRecompositionCount.get()
        val previewRendersBefore = vm.totalPreviewRendersPerformed()
        val tileRendersBefore = vm.totalTileRendersPerformed()
        val evictionsBefore = vm.previewCacheStats().evictionCount

        // First open of View-Mode menu
        val firstOpenStartNs = System.nanoTime()
        composeRule.onNodeWithTag("viewer_action_layout").performClick()
        composeRule.waitForIdle()
        val firstOpenElapsedMs = (System.nanoTime() - firstOpenStartNs) / 1_000_000.0

        composeRule.onNodeWithTag("viewer_layout_menu").assertIsDisplayed()
        composeRule.onNodeWithTag("viewer_layout_option_continuous_vertical").assertIsDisplayed()
        composeRule.onNodeWithTag("viewer_layout_option_single_page").assertIsDisplayed()
        composeRule.onNodeWithTag("viewer_layout_option_two_page_spread").assertIsDisplayed()
        composeRule.onNodeWithTag("viewer_layout_option_continuous_horizontal").assertIsDisplayed()

        // Dismiss by clicking current active option? No, test toggle/dismiss without changing layout first
        composeRule.onNodeWithTag("viewer_action_layout").performClick()
        composeRule.waitForIdle()

        // Subsequent open of View-Mode menu
        val secondOpenStartNs = System.nanoTime()
        composeRule.onNodeWithTag("viewer_action_layout").performClick()
        composeRule.waitForIdle()
        val secondOpenElapsedMs = (System.nanoTime() - secondOpenStartNs) / 1_000_000.0
        composeRule.onNodeWithTag("viewer_layout_menu").assertIsDisplayed()

        // STRICT ISOLATION ASSERTIONS: ZERO canvas recompositions, ZERO new renders, ZERO cache evictions!
        assertEquals(
            "Opening/dismissing View-Mode menu MUST cause 0 PdfPageCanvasStage recompositions",
            canvasBefore,
            canvasRecompositionCount.get()
        )
        assertEquals(
            "Opening/dismissing View-Mode menu MUST trigger 0 new preview renders",
            previewRendersBefore,
            vm.totalPreviewRendersPerformed()
        )
        assertEquals(
            "Opening/dismissing View-Mode menu MUST trigger 0 new tile renders",
            tileRendersBefore,
            vm.totalTileRendersPerformed()
        )
        assertEquals(
            "Opening/dismissing View-Mode menu MUST cause 0 cache evictions",
            evictionsBefore,
            vm.previewCacheStats().evictionCount
        )
        assertTrue("Trace hook recorded toggle events", toggleDurationsNs.size >= 2)

        println(
            "PHASE27_MENU_BENCH_3PAGE: firstOpenMs=${"%.2f".format(firstOpenElapsedMs)}, " +
                "secondOpenMs=${"%.2f".format(secondOpenElapsedMs)}, " +
                "stateToggleUs=${"%.2f".format(toggleDurationsNs.first().second / 1_000.0)}, " +
                "canvasRecompositionsDuringMenuToggle=${canvasRecompositionCount.get() - canvasBefore}"
        )

        // Selecting Two-Page Spread from menu actually switches layout cleanly
        composeRule.onNodeWithTag("viewer_layout_option_two_page_spread").performClick()
        composeRule.waitForIdle()
        assertEquals(
            PdfPageLayoutMode.TWO_PAGE_SPREAD,
            (vm.uiState.value as PdfViewerUiState.Ready).pageLayoutMode
        )
    }

    @Test
    @Config(sdk = [33], qualifiers = "w360dp-h640dp-mdpi")
    fun layoutMenuRemainsResponsiveOn100PagePdfDuringActiveRendering() {
        val slowEngine = FakeControllablePdfEngine(pageCount = 100, renderDelayMs = 40L)
        val container = WorkspaceContainer(context)
        val vm = track(
            PdfViewerViewModel(
                container = container,
                initialDocumentId = null,
                initialUriReference = "file:///fake_100page_perf.pdf",
                highResDebounceMs = 0L,
                viewerEngineOverride = slowEngine
            )
        )

        val canvasRecompositionCount = AtomicInteger(0)
        val toggleDurationsNs = CopyOnWriteArrayList<Long>()

        composeRule.setContent {
            FolioDeskTheme {
                Box(modifier = Modifier.size(width = 360.dp, height = 640.dp)) {
                    PdfViewerScreen(
                        viewModel = vm,
                        onNavigateBack = {},
                        onShareDocument = {},
                        onPickAnotherPdf = {},
                        onCanvasRecomposedForTesting = { canvasRecompositionCount.incrementAndGet() },
                        onLayoutMenuToggleTraced = { _, nanos -> toggleDurationsNs.add(nanos) }
                    )
                }
            }
        }

        waitForReady(vm)
        // Trigger background rendering on pages 10..12 while opening the menu
        vm.onVisiblePagesChanged(linkedSetOf(10, 11, 12), dominantPageIndex = 10)
        composeRule.waitForIdle()

        val firstOpenStartNs = System.nanoTime()
        composeRule.onNodeWithTag("viewer_action_layout").performClick()
        composeRule.waitForIdle()
        val firstOpenElapsedMs = (System.nanoTime() - firstOpenStartNs) / 1_000_000.0
        composeRule.onNodeWithTag("viewer_layout_menu").assertIsDisplayed()

        composeRule.onNodeWithTag("viewer_action_layout").performClick()
        composeRule.waitForIdle()

        val secondOpenStartNs = System.nanoTime()
        composeRule.onNodeWithTag("viewer_action_layout").performClick()
        composeRule.waitForIdle()
        val secondOpenElapsedMs = (System.nanoTime() - secondOpenStartNs) / 1_000_000.0
        composeRule.onNodeWithTag("viewer_layout_menu").assertIsDisplayed()

        assertTrue("State toggle itself must be sub-5ms on 100-page PDF", toggleDurationsNs.all { it < 5_000_000L })
        println(
            "PHASE27_MENU_BENCH_100PAGE_ACTIVE_RENDER: firstOpenMs=${"%.2f".format(firstOpenElapsedMs)}, " +
                "secondOpenMs=${"%.2f".format(secondOpenElapsedMs)}, " +
                "maxStateToggleUs=${"%.2f".format((toggleDurationsNs.maxOrNull() ?: 0L) / 1_000.0)}"
        )
    }

    // ---------------------------------------------------------------------------------------------
    // F & G. OCR METADATA CONSISTENCY, 9 AVAILABLE / 44 PLANNED TOOLS GUARD & PHASE 2.7 VERSION
    // ---------------------------------------------------------------------------------------------

    @Test
    fun ocrToolRegistryMetadataToolCountsAndVersionMatchPhase27() {
        assertEquals("Phase 3.2.2.1", BrandIdentity.RELEASE_PHASE)
        assertEquals("0.3.2.2.1-dev", BrandIdentity.VERSION_LABEL)

        val allTools = Phase1ToolCatalog.entries
        assertEquals(53, allTools.size)

        val available = allTools.filter { it.availability == ToolAvailability.AVAILABLE }
        val planned = allTools.filter { it.availability == ToolAvailability.PLANNED }
        assertEquals("Exactly 16 AVAILABLE tools must be registered in Phase 3", 16, available.size)
        assertEquals("Exactly 37 PLANNED tools must remain preserved in Phase 3", 37, planned.size)

        val expectedAvailableIds = setOf(
            Phase1ToolCatalog.TOOL_PDF_VIEWER,
            Phase1ToolCatalog.TOOL_MERGE_PDF,
            Phase1ToolCatalog.TOOL_SPLIT_PDF,
            Phase1ToolCatalog.TOOL_REMOVE_PAGES,
            Phase1ToolCatalog.TOOL_EXTRACT_PAGES,
            Phase1ToolCatalog.TOOL_ORGANIZE_PAGES,
            Phase1ToolCatalog.TOOL_ROTATE_PDF,
            Phase1ToolCatalog.TOOL_COMPRESS_PDF,
            Phase1ToolCatalog.TOOL_OCR_PDF,
            Phase1ToolCatalog.TOOL_JPG_TO_PDF,
            Phase1ToolCatalog.TOOL_PNG_TO_PDF,
            Phase1ToolCatalog.TOOL_PDF_TO_JPG,
            Phase1ToolCatalog.TOOL_PDF_TO_PNG,
            Phase1ToolCatalog.TOOL_PDF_TO_TXT,
            Phase1ToolCatalog.TOOL_TXT_TO_PDF,
            Phase1ToolCatalog.TOOL_HTML_TO_PDF
        )
        assertEquals(expectedAvailableIds, available.map { it.id }.toSet())

        // Scan to PDF MUST remain PLANNED
        val scanTool = allTools.first { it.id == Phase1ToolCatalog.TOOL_SCAN_TO_PDF }
        assertEquals(ToolAvailability.PLANNED, scanTool.availability)

        // TOOL_OCR_PDF metadata reflects automatic multilingual detection, 100+ models, manual selection, on-demand downloads
        val ocrTool = allTools.first { it.id == Phase1ToolCatalog.TOOL_OCR_PDF }
        assertTrue(ocrTool.shortDescription.contains("100+", ignoreCase = true))
        assertTrue(ocrTool.shortDescription.contains("auto", ignoreCase = true))
        assertTrue(ocrTool.shortDescription.contains("on-demand", ignoreCase = true))
        assertFalse(
            "Outdated English/Hindi/Bengali-only restriction must be removed",
            ocrTool.shortDescription.contains("English, Hindi, Bengali", ignoreCase = true)
        )
        assertTrue(ocrTool.searchKeywords.contains("multilingual"))
        assertTrue(ocrTool.searchKeywords.contains("auto-detect"))
        val modeField = ocrTool.configSchema.fields.firstOrNull { it.key == "ocr_language_mode" }
        assertNotNull("OCR config schema must expose ocr_language_mode", modeField)
        assertTrue(modeField!!.allowedValues.any { it.contains("Automatic", ignoreCase = true) })
        assertTrue(modeField.allowedValues.any { it.contains("Manual", ignoreCase = true) })
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers & Controllable Fake Engine
    // ---------------------------------------------------------------------------------------------

    private fun waitForReady(vm: PdfViewerViewModel, timeoutMs: Long = 10_000L) {
        waitUntilCondition(timeoutMs) {
            vm.uiState.value is PdfViewerUiState.Ready
        }
    }

    private fun waitUntilCondition(timeoutMs: Long = 10_000L, predicate: () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            if (predicate()) return
            Thread.sleep(15L)
        }
        ShadowLooper.idleMainLooper()
        assertTrue("Timed out after ${timeoutMs}ms waiting for condition", predicate())
    }

    private fun createTextPdf(fileName: String, pageCount: Int): File {
        val file = File(testDir, fileName)
        PDDocument().use { doc ->
            for (i in 0 until pageCount) {
                val page = PDPage(PDRectangle.A4)
                doc.addPage(page)
                PDPageContentStream(doc, page).use { stream ->
                    stream.beginText()
                    stream.setFont(PDType1Font.HELVETICA_BOLD, 18f)
                    stream.newLineAtOffset(72f, 750f)
                    stream.showText("FolioDesk Phase 2.7 — Page ${i + 1} of $pageCount")
                    stream.endText()
                }
            }
            doc.save(file)
        }
        return file
    }

    private fun createMixedDimensionPdf(fileName: String): File {
        val file = File(testDir, fileName)
        PDDocument().use { doc ->
            val rects = listOf(
                PDRectangle(595f, 842f), // A4 portrait
                PDRectangle(842f, 595f), // A4 landscape
                PDRectangle(420f, 920f)  // Tall narrow sheet
            )
            rects.forEachIndexed { i, rect ->
                val page = PDPage(rect)
                doc.addPage(page)
                PDPageContentStream(doc, page).use { stream ->
                    stream.beginText()
                    stream.setFont(PDType1Font.HELVETICA, 14f)
                    stream.newLineAtOffset(40f, rect.height - 60f)
                    stream.showText("Mixed Geometry Page ${i + 1}")
                    stream.endText()
                }
            }
            doc.save(file)
        }
        return file
    }

    private class FakeControllablePdfEngine(
        private val pageCount: Int,
        private val renderDelayMs: Long = 15L
    ) : PdfViewerEngine {
        val failNextRenderForPage = AtomicInteger(-1)
        private val renderCounts = java.util.concurrent.ConcurrentHashMap<Int, AtomicInteger>()

        fun renderCallsForPage(pageIndex: Int): Int = renderCounts[pageIndex]?.get() ?: 0

        override suspend fun open(uriReference: String): PdfOpenResult = withContext(Dispatchers.IO) {
            PdfOpenResult.Opened(PdfDocumentInfo(uriReference, pageCount))
        }

        override suspend fun getPageGeometries(): Result<List<PdfPageGeometry>> = withContext(Dispatchers.IO) {
            Result.success(
                List(pageCount) { idx ->
                    PdfPageGeometry(pageIndex = idx, widthPoints = 595, heightPoints = 842)
                }
            )
        }

        override suspend fun renderPage(pageIndex: Int, targetWidthPx: Int): Result<PdfRenderedPage> =
            withContext(Dispatchers.IO) {
                renderCounts.computeIfAbsent(pageIndex) { AtomicInteger(0) }.incrementAndGet()
                if (renderDelayMs > 0L) delay(renderDelayMs)
                if (failNextRenderForPage.compareAndSet(pageIndex, -1)) {
                    return@withContext Result.failure(
                        IllegalStateException("Simulated transient render failure on page $pageIndex")
                    )
                }
                val safeW = targetWidthPx.coerceIn(120, 1200)
                val safeH = (safeW * 842f / 595f).toInt().coerceAtLeast(160)
                val bmp = Bitmap.createBitmap(safeW, safeH, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(bmp)
                canvas.drawColor(Color.WHITE)
                val paint = Paint().apply {
                    color = Color.DKGRAY
                    textSize = 24f
                }
                canvas.drawText("Page ${pageIndex + 1}", 20f, 50f, paint)
                Result.success(PdfRenderedPage(pageIndex, bmp, 595, 842))
            }

        override suspend fun renderTile(
            pageIndex: Int,
            normalizedRect: OcrBoundingBox,
            tileWidthPx: Int,
            tileHeightPx: Int,
            fullPageWidthPx: Int,
            fullPageHeightPx: Int
        ): Result<Bitmap> = withContext(Dispatchers.IO) {
            if (renderDelayMs > 0L) delay(renderDelayMs.coerceAtMost(10L))
            val bmp = Bitmap.createBitmap(
                tileWidthPx.coerceIn(32, 128),
                tileHeightPx.coerceIn(32, 128),
                Bitmap.Config.ARGB_8888
            )
            bmp.eraseColor(Color.WHITE)
            Result.success(bmp)
        }

        override suspend fun close() = Unit
    }
}
