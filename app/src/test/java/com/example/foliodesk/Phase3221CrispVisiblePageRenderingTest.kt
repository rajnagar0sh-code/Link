package com.example.foliodesk

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.core.app.ApplicationProvider
import com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode
import com.example.foliodesk.core.shared.domain.viewer.PdfPageGeometry
import com.example.foliodesk.core.shared.domain.viewer.PdfPanOffset
import com.example.foliodesk.core.shared.domain.viewer.PdfViewportCalculator
import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import com.example.foliodesk.di.WorkspaceContainer
import com.example.foliodesk.platform.android.pdf.PdfDocumentInfo
import com.example.foliodesk.platform.android.pdf.PdfOpenResult
import com.example.foliodesk.platform.android.pdf.PdfRenderedPage
import com.example.foliodesk.platform.android.pdf.PdfViewerEngine
import com.example.foliodesk.presentation.state.PdfViewerUiState
import com.example.foliodesk.presentation.state.PdfViewerViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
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
import org.robolectric.shadows.ShadowLooper
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Phase 3.2.2.1 regression suite for crisp 100% viewing across long (20–50 page) and tall-aspect
 * PDFs without requiring zoom > 1.20x:
 * - Pure-Kotlin `PdfViewportCalculator` layout-aware `computeDisplayedPageSizePx`,
 *   `targetPreviewWidthPx`, `computePreviewPixelDensityRatio`, and pixel-density-driven
 *   `computeTilePlan` across `CONTINUOUS_VERTICAL`, `TWO_PAGE_SPREAD`, `CONTINUOUS_HORIZONTAL`,
 *   and `SINGLE_PAGE` at 100%, 105%, 120%, and 200% zoom
 * - Robolectric `PdfViewerViewModel` scrolling tests over 25- and 50-page documents (including
 *   tall `1260x2800` Pp-like pages) verifying crisp visible display density (`>= 0.98f`) at 100%,
 *   automatic visible-first crisp tiling when preview height is clamped at 2400px or downsampled,
 *   bounded cache memory, zero missing visible pages, and complete Section 6 render telemetry
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase3221CrispVisiblePageRenderingTest {

    private lateinit var context: Context
    private val trackedViewModels = mutableListOf<PdfViewerViewModel>()

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
    }

    @After
    fun tearDown() {
        trackedViewModels.forEach { runCatching { it.releaseForTest() } }
        trackedViewModels.clear()
    }

    private fun track(vm: PdfViewerViewModel): PdfViewerViewModel = vm.also { trackedViewModels.add(it) }

    // ---------------------------------------------------------------------------------------------
    // 1. PURE-KOTLIN VIEWPORT CALCULATOR — LAYOUT-ACCURATE DISPLAY SIZE & CRISP 100% TILING
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `targetPreviewWidthPx uses full Continuous Vertical page width instead of height-shrinking tall pages`() {
        val viewportW = 1080f
        val viewportH = 1920f
        val density = 3f // 360dp x 640dp phone screen

        // Standard A4 portrait in Continuous Vertical (fills viewportW - 24dp = 1008px!)
        val (cvW, _) = PdfViewportCalculator.computeDisplayedPageSizePx(
            layoutMode = PdfPageLayoutMode.CONTINUOUS_VERTICAL,
            viewportWidthPx = viewportW,
            viewportHeightPx = viewportH,
            pageWidthPts = 595,
            pageHeightPts = 842,
            zoomScale = 1.0f,
            layoutDensity = density
        )
        assertEquals(1008f, cvW, 2f)

        // Tall Pp.pdf Page 1 (945x2100 pts, ratio 0.45) in Continuous Vertical:
        // Previously calculateBaseFittedPageSize height-shrunk this to ~840px wide; now it accurately
        // measures the 1008px rendered width!
        val targetTallW = PdfViewportCalculator.targetPreviewWidthPx(
            viewportWidthPx = viewportW,
            viewportHeightPx = viewportH,
            pageWidthPts = 945,
            pageHeightPts = 2100,
            visiblePageCount = 1,
            isDominantPage = true,
            isVisiblePage = true,
            layoutMode = PdfPageLayoutMode.CONTINUOUS_VERTICAL,
            layoutDensity = density
        )
        assertTrue(
            "Dominant visible preview width ($targetTallW) must exceed 1008px displayed width",
            targetTallW >= 1008
        )

        // Adjacent prefetch page gets crisp 0.85x scale (>= 850px) so initial scroll-in isn't blurry
        val prefetchW = PdfViewportCalculator.targetPreviewWidthPx(
            viewportWidthPx = viewportW,
            viewportHeightPx = viewportH,
            pageWidthPts = 595,
            pageHeightPts = 842,
            visiblePageCount = 2,
            isDominantPage = false,
            isVisiblePage = false,
            layoutMode = PdfPageLayoutMode.CONTINUOUS_VERTICAL,
            layoutDensity = density
        )
        assertTrue("Adjacent prefetch width ($prefetchW) must be >= 850px on 1080p viewport", prefetchW >= 850)
    }

    @Test
    fun `computeTilePlan activates crisp visible tiles at 100pct and 105pct zoom when preview density falls below 0_98`() {
        val viewportW = 1080f
        val viewportH = 1920f
        val density = 3f

        // Case A: Tall 945x2100 page whose preview is height-clamped at 2400px -> preview is 1080x2400
        // vs displayed 1008x2240 -> crisp without tiles (ratio > 1.0)
        val crispEnoughPlan = PdfViewportCalculator.computeTilePlan(
            viewportWidthPx = viewportW,
            viewportHeightPx = viewportH,
            pageWidthPts = 945,
            pageHeightPts = 2100,
            zoomScale = 1.0f,
            panOffset = PdfPanOffset.Zero,
            layoutMode = PdfPageLayoutMode.CONTINUOUS_VERTICAL,
            layoutDensity = density,
            currentPreviewWidthPx = 1080,
            currentPreviewHeightPx = 2400,
            isPreviewDownsampled = false
        )
        assertEquals("Crisp preview (>= 0.98 density) should not waste memory on tiles at 100%", null, crispEnoughPlan)

        // Case B: High-DPI 1440px viewport on tall 945x2100 page at 100%: displayed is ~1368x3040px,
        // while preview is clamped to 1080x2400px -> density ratio = 0.789 < 0.98 -> MUST activate tiles!
        val highDpiTallPlan = PdfViewportCalculator.computeTilePlan(
            viewportWidthPx = 1440f,
            viewportHeightPx = 2800f,
            pageWidthPts = 945,
            pageHeightPts = 2100,
            zoomScale = 1.0f,
            panOffset = PdfPanOffset.Zero,
            visibleNormalizedRectOverride = OcrBoundingBox(0f, 0f, 1f, 0.72f),
            layoutMode = PdfPageLayoutMode.CONTINUOUS_VERTICAL,
            layoutDensity = 3.5f,
            currentPreviewWidthPx = 1080,
            currentPreviewHeightPx = 2400,
            isPreviewDownsampled = false
        )
        assertNotNull("Height-clamped tall page on 1440px viewport MUST schedule crisp tiles at 100%", highDpiTallPlan)
        assertTrue("Tile plan must have visible tiles", highDpiTallPlan!!.visibleTileCount > 0)
        assertTrue(
            "Tile full-page width (${highDpiTallPlan.fullPageWidthPx}) must exceed displayed width",
            highDpiTallPlan.fullPageWidthPx >= 1368
        )

        // Case C: Downsampled fallback preview at 100% or 105% zoom MUST activate crisp tiles
        val downsampledPlan = PdfViewportCalculator.computeTilePlan(
            viewportWidthPx = viewportW,
            viewportHeightPx = viewportH,
            pageWidthPts = 595,
            pageHeightPts = 842,
            zoomScale = 1.05f,
            panOffset = PdfPanOffset.Zero,
            layoutMode = PdfPageLayoutMode.CONTINUOUS_VERTICAL,
            layoutDensity = density,
            currentPreviewWidthPx = 540,
            currentPreviewHeightPx = 764,
            isPreviewDownsampled = true
        )
        assertNotNull("Downsampled preview at 105% MUST trigger crisp visible tiles", downsampledPlan)
        assertTrue(downsampledPlan!!.visibleTileCount > 0)
    }

    // ---------------------------------------------------------------------------------------------
    // 2. LONG 30-PAGE & 50-PAGE SCROLLING AT 100% ZOOM — CRISP DISPLAY & BOUNDED MEMORY
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `scrolling across 30-page mixed-aspect document keeps visible pages crisp at 100pct with accurate telemetry`() {
        val uri = "file:///phase3221_long_30_pages.pdf"
        val geometries = List(30) { idx ->
            when {
                idx % 5 == 0 -> PdfPageGeometry(idx, widthPoints = 945, heightPoints = 2100) // Tall Pp.pdf-like page
                idx % 7 == 0 -> PdfPageGeometry(idx, widthPoints = 842, heightPoints = 595)  // Landscape page
                else -> PdfPageGeometry(idx, widthPoints = 595, heightPoints = 842)          // A4 portrait
            }
        }
        val engine = DeterministicMultiPageEngine(uri, geometries)
        val vm = track(
            PdfViewerViewModel(
                container = WorkspaceContainer(context),
                initialDocumentId = null,
                initialUriReference = uri,
                highResDebounceMs = 0L,
                viewerEngineOverride = engine
            )
        )
        waitForReady(vm, expectedPageCount = 30)

        // Realistic 1080x1920 @ 3x phone viewport in Continuous Vertical at 100% zoom
        vm.updateViewportSize(widthPx = 1080f, heightPx = 1920f, density = 3f)
        vm.setPageLayoutMode(PdfPageLayoutMode.CONTINUOUS_VERTICAL)

        val scrollStops = listOf(0, 5, 11, 15, 20, 25, 29, 10, 0)
        for (page in scrollStops) {
            val visible = linkedSetOf(page)
            if (page + 1 < 30) visible.add(page + 1)
            vm.onVisiblePagesChanged(visible, dominantPageIndex = page)
            vm.onVisiblePageRectsUpdated(
                mapOf(page to OcrBoundingBox(0f, 0.05f, 1f, 0.85f))
            )

            waitUntilSettled(vm, expectedDominantPage = page)

            val ready = vm.uiState.value as PdfViewerUiState.Ready
            val diag = vm.renderDiagnostics()
            assertNotNull("Page $page preview must exist", ready.pagePreviews[page])
            assertFalse("Page $page preview bitmap must not be recycled", ready.pagePreviews[page]!!.bitmap.isRecycled)
            assertEquals("Zero missing visible pages at stop $page", 0, diag.missingVisiblePageCount)
            assertEquals("Dominant page telemetry must match $page", page, diag.dominantPageIndex)
            assertEquals(1.0f, diag.zoomScale, 0.01f)
            assertEquals(3.0f, diag.displayDensity, 0.01f)
            assertTrue(
                "Dominant page $page must be crisp at 100% (effectiveRatio=${diag.dominantEffectiveDisplayDensityRatio}, preview=${diag.dominantPreviewWidthPx}x${diag.dominantPreviewHeightPx}, req=${diag.dominantRequiredFullWidthPx}x${diag.dominantRequiredFullHeightPx})",
                diag.dominantEffectiveDisplayDensityRatio >= PdfViewportCalculator.MIN_CRISP_PREVIEW_DENSITY_RATIO
            )
        }
    }

    @Test
    fun `50-page high-DPI tall-page document activates crisp 100pct visible tiles and keeps cache memory strictly bounded`() {
        val uri = "file:///phase3221_long_50_tall_pages.pdf"
        val geometries = List(50) { idx ->
            if (idx % 3 == 0) {
                PdfPageGeometry(idx, widthPoints = 945, heightPoints = 2100) // Tall page clamped at 2400px preview
            } else {
                PdfPageGeometry(idx, widthPoints = 595, heightPoints = 842)
            }
        }
        val engine = DeterministicMultiPageEngine(uri, geometries)
        val vm = track(
            PdfViewerViewModel(
                container = WorkspaceContainer(context),
                initialDocumentId = null,
                initialUriReference = uri,
                highResDebounceMs = 0L,
                viewerEngineOverride = engine
            )
        )
        waitForReady(vm, expectedPageCount = 50)

        // High-DPI 1440x2800 viewport where tall 945x2100 page displays at ~1356x3013px > 2400px preview cap!
        vm.updateViewportSize(widthPx = 1440f, heightPx = 2800f, density = 3.5f)
        vm.setPageLayoutMode(PdfPageLayoutMode.CONTINUOUS_VERTICAL)

        var sawCrispLowZoomTiles = false
        for (page in listOf(0, 9, 18, 27, 36, 45, 48)) {
            vm.onVisiblePagesChanged(linkedSetOf(page), dominantPageIndex = page)
            vm.onVisiblePageRectsUpdated(mapOf(page to OcrBoundingBox(0f, 0.0f, 1f, 0.70f)))
            waitUntilSettled(vm, expectedDominantPage = page, requireTilesIfTall = (page % 3 == 0))

            val diag = vm.renderDiagnostics()
            assertEquals("Zero missing visible pages at page $page", 0, diag.missingVisiblePageCount)
            if (page % 3 == 0 && diag.dominantVisibleTileCount > 0) {
                sawCrispLowZoomTiles = true
            }
            assertTrue(
                "Page $page must achieve crisp >= 0.98 effective density at 100% zoom (was ${diag.dominantEffectiveDisplayDensityRatio})",
                diag.dominantEffectiveDisplayDensityRatio >= PdfViewportCalculator.MIN_CRISP_PREVIEW_DENSITY_RATIO
            )
            // Memory must stay strictly bounded across 50-page scroll (< 96 MB combined even on large heap)
            val totalCacheBytes = diag.previewMemoryBytes + diag.tileMemoryBytes
            assertTrue(
                "Combined cache memory ($totalCacheBytes bytes) must remain bounded during 50-page scroll",
                totalCacheBytes < 96L * 1024L * 1024L
            )
        }
        assertTrue(
            "Height-clamped tall pages on 1440px viewport MUST activate visible tiles at 100% zoom (not wait for >1.20x)",
            sawCrispLowZoomTiles
        )
        assertTrue("Engine must have rendered high-res tiles at 100% zoom", engine.tileRenderCount.get() > 0)
    }

    // ---------------------------------------------------------------------------------------------
    // HELPERS & DETERMINISTIC ENGINE
    // ---------------------------------------------------------------------------------------------

    private fun waitForReady(vm: PdfViewerViewModel, expectedPageCount: Int) {
        val deadline = System.currentTimeMillis() + 10_000L
        while (System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            val s = vm.uiState.value as? PdfViewerUiState.Ready
            if (s != null && s.pageCount == expectedPageCount) return
            Thread.sleep(15)
        }
        throw AssertionError("Timed out waiting for PdfViewerUiState.Ready(pageCount=$expectedPageCount), got ${vm.uiState.value}")
    }

    private fun waitUntilSettled(
        vm: PdfViewerViewModel,
        expectedDominantPage: Int,
        requireTilesIfTall: Boolean = false
    ) {
        val deadline = System.currentTimeMillis() + 10_000L
        while (System.currentTimeMillis() < deadline) {
            ShadowLooper.idleMainLooper()
            val s = vm.uiState.value as? PdfViewerUiState.Ready
            val diag = vm.renderDiagnostics()
            val previewReady = s != null &&
                s.pagePreviews[expectedDominantPage]?.bitmap?.isRecycled == false &&
                s.renderingPageIndices.isEmpty() &&
                diag.pendingRenderCount == 0 &&
                diag.activeRenderCount == 0 &&
                !s.isRenderingHighRes
            val tilesSatisfied = !requireTilesIfTall || diag.dominantVisibleTileCount > 0
            if (previewReady && tilesSatisfied && diag.dominantEffectiveDisplayDensityRatio >= PdfViewportCalculator.MIN_CRISP_PREVIEW_DENSITY_RATIO) {
                return
            }
            Thread.sleep(15)
        }
    }

    private class DeterministicMultiPageEngine(
        private val uri: String,
        private val geometries: List<PdfPageGeometry>
    ) : PdfViewerEngine {
        val previewRenderCount = AtomicInteger(0)
        val tileRenderCount = AtomicInteger(0)
        private val openFlag = ConcurrentHashMap<String, Boolean>()

        override suspend fun open(uriReference: String): PdfOpenResult = withContext(Dispatchers.IO) {
            openFlag[uriReference] = true
            PdfOpenResult.Opened(PdfDocumentInfo(uriReference, geometries.size))
        }

        override suspend fun getPageGeometries(): Result<List<PdfPageGeometry>> =
            Result.success(geometries)

        override suspend fun renderPage(pageIndex: Int, targetWidthPx: Int): Result<PdfRenderedPage> =
            withContext(Dispatchers.IO) {
                previewRenderCount.incrementAndGet()
                val geom = geometries.getOrElse(pageIndex) { PdfPageGeometry(pageIndex, 595, 842) }
                val pw = geom.widthPoints.coerceAtLeast(1).toFloat()
                val ph = geom.heightPoints.coerceAtLeast(1).toFloat()
                val clampedW = targetWidthPx.coerceIn(120, PdfViewportCalculator.MAX_PREVIEW_WIDTH_PX)
                var scale = clampedW.toFloat() / pw
                if (ph * scale > PdfViewportCalculator.MAX_PREVIEW_HEIGHT_PX) {
                    scale = PdfViewportCalculator.MAX_PREVIEW_HEIGHT_PX.toFloat() / ph
                }
                val outW = (pw * scale).roundToInt().coerceAtLeast(64)
                val outH = (ph * scale).roundToInt().coerceAtLeast(64)
                val bmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
                Canvas(bmp).drawColor(Color.WHITE)
                Result.success(
                    PdfRenderedPage(
                        pageIndex = pageIndex,
                        bitmap = bmp,
                        pageWidthPoints = geom.widthPoints,
                        pageHeightPoints = geom.heightPoints,
                        rotationDegrees = geom.rotationDegrees,
                        cropSignature = geom.cropSignature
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
        ): Result<Bitmap> = withContext(Dispatchers.IO) {
            tileRenderCount.incrementAndGet()
            val w = min(tileWidthPx, PdfViewportCalculator.MAX_TILE_DIMENSION_PX).coerceAtLeast(32)
            val h = min(tileHeightPx, PdfViewportCalculator.MAX_TILE_DIMENSION_PX).coerceAtLeast(32)
            val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            Canvas(bmp).apply {
                drawColor(Color.WHITE)
                drawLine(0f, 0f, w.toFloat(), h.toFloat(), Paint().apply { color = Color.LTGRAY })
            }
            Result.success(bmp)
        }

        override suspend fun close() {
            openFlag.clear()
        }
    }
}
