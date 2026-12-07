package com.example.foliodesk

import com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode
import com.example.foliodesk.core.shared.domain.viewer.PdfFocalZoomMath
import com.example.foliodesk.core.shared.domain.viewer.PdfLayoutMetrics
import com.example.foliodesk.core.shared.domain.viewer.PdfPageGeometry
import com.example.foliodesk.core.shared.domain.viewer.PdfPageLayoutMath
import com.example.foliodesk.core.shared.domain.viewer.PdfPanOffset
import com.example.foliodesk.core.shared.domain.viewer.PdfPrimaryScrollPosition
import com.example.foliodesk.core.shared.domain.viewer.PdfViewportCalculator
import com.example.foliodesk.core.shared.domain.viewer.PdfZoomGestureCoordinator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Comprehensive Phase 3.2 pure-JVM mathematical verification suite for exact focal-point-preserving
 * pinch-to-zoom, double-tap zoom, smooth frame interpolation, boundary clamping, and layout switching
 * across ALL four PDF viewer layout modes:
 * - [PdfPageLayoutMode.SINGLE_PAGE]
 * - [PdfPageLayoutMode.CONTINUOUS_VERTICAL]
 * - [PdfPageLayoutMode.TWO_PAGE_SPREAD]
 * - [PdfPageLayoutMode.CONTINUOUS_HORIZONTAL]
 */
class Phase32ZoomFocalAnchoringTest {

    private fun standardA4Pages(count: Int = 6): List<PdfPageGeometry> =
        List(count) { idx ->
            PdfPageGeometry(pageIndex = idx, widthPoints = 595, heightPoints = 842)
        }

    private fun mixedAspectPages(): List<PdfPageGeometry> = listOf(
        PdfPageGeometry(pageIndex = 0, widthPoints = 595, heightPoints = 842), // Portrait A4 cover
        PdfPageGeometry(pageIndex = 1, widthPoints = 595, heightPoints = 842), // Spread 1 left (portrait)
        PdfPageGeometry(pageIndex = 2, widthPoints = 842, heightPoints = 595), // Spread 1 right (landscape)
        PdfPageGeometry(pageIndex = 3, widthPoints = 612, heightPoints = 792), // Spread 2 left (US Letter)
        PdfPageGeometry(pageIndex = 4, widthPoints = 612, heightPoints = 792), // Spread 2 right (US Letter)
        PdfPageGeometry(pageIndex = 5, widthPoints = 595, heightPoints = 842)  // Trailing portrait
    )

    private fun buildMetrics(
        mode: PdfPageLayoutMode,
        viewportW: Float = 1080f,
        viewportH: Float = 1800f,
        pages: List<PdfPageGeometry> = standardA4Pages(),
        currentPageIndex: Int = 0
    ): PdfLayoutMetrics = PdfLayoutMetrics(
        layoutMode = mode,
        viewportWidthPx = viewportW,
        viewportHeightPx = viewportH,
        pageGeometries = pages,
        currentPageIndex = currentPageIndex,
        singlePagePaddingPx = 48f,
        verticalPaddingPx = 36f,
        verticalSpacingPx = 36f,
        spreadHorizontalPaddingPx = 36f,
        spreadVerticalPaddingPx = 36f,
        spreadRowSpacingPx = 36f,
        spreadBaseGapPx = 24f,
        horizontalPaddingPx = 42f,
        horizontalSpacingPx = 42f
    )

    private fun assertFocalInvariant(
        metrics: PdfLayoutMetrics,
        startZoom: Float,
        startPan: PdfPanOffset,
        startAbsScroll: Float,
        focalX: Float,
        focalY: Float,
        targetZoom: Float,
        liveFocalX: Float = focalX,
        liveFocalY: Float = focalY,
        tolerancePx: Float = 1.0f,
        label: String = ""
    ) {
        val anchor = PdfFocalZoomMath.captureFocalAnchor(
            metrics = metrics,
            zoomScale = startZoom,
            panOffset = startPan,
            absoluteScrollPx = startAbsScroll,
            focalX = focalX,
            focalY = focalY
        )

        // Round-trip sanity at initial transform
        val initialProjected = PdfFocalZoomMath.projectAnchorToViewport(
            metrics = metrics,
            anchor = anchor,
            zoomScale = startZoom,
            panOffset = startPan,
            absoluteScrollPx = startAbsScroll
        )
        assertEquals("$label initial X round-trip", focalX, initialProjected.x, 0.05f)
        assertEquals("$label initial Y round-trip", focalY, initialProjected.y, 0.05f)

        val resolved = PdfFocalZoomMath.resolveTransformForAnchor(
            metrics = metrics,
            anchor = anchor,
            targetZoomScale = targetZoom,
            liveFocalX = liveFocalX,
            liveFocalY = liveFocalY
        )

        val afterProjected = PdfFocalZoomMath.projectAnchorToViewport(
            metrics = metrics,
            anchor = anchor,
            zoomScale = resolved.zoomScale,
            panOffset = resolved.panOffset,
            absoluteScrollPx = resolved.absolutePrimaryScrollPx
        )

        if (!resolved.clampedX) {
            assertEquals(
                "$label unclamped focal X drifted (mode=${metrics.layoutMode})",
                liveFocalX,
                afterProjected.x,
                0.05f
            )
        }
        if (!resolved.clampedY) {
            assertEquals(
                "$label unclamped focal Y drifted (mode=${metrics.layoutMode})",
                liveFocalY,
                afterProjected.y,
                0.05f
            )
        }

        // Also verify integer LazyList scroll quantization remains within 1.0px!
        if (metrics.layoutMode != PdfPageLayoutMode.SINGLE_PAGE) {
            val quantizedAbsScroll = PdfFocalZoomMath.computeAbsoluteScrollPx(
                metrics = metrics,
                zoomScale = resolved.zoomScale,
                scrollPosition = resolved.primaryScrollPosition
            )
            val quantizedProjected = PdfFocalZoomMath.projectAnchorToViewport(
                metrics = metrics,
                anchor = anchor,
                zoomScale = resolved.zoomScale,
                panOffset = resolved.panOffset,
                absoluteScrollPx = quantizedAbsScroll
            )
            if (!resolved.clampedX) {
                assertEquals(
                    "$label quantized focal X drifted",
                    liveFocalX,
                    quantizedProjected.x,
                    tolerancePx
                )
            }
            if (!resolved.clampedY) {
                assertEquals(
                    "$label quantized focal Y drifted",
                    liveFocalY,
                    quantizedProjected.y,
                    tolerancePx
                )
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 1. CONTINUOUS VERTICAL — MUST NOT ANCHOR TO TOP OF PAGE
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `continuous vertical preserves focal point in both X and Y across center, corners, edges, and mid-document scroll`() {
        val metrics = buildMetrics(PdfPageLayoutMode.CONTINUOUS_VERTICAL)
        // Start scrolled to page 2 (middle of document so scroll has room in both directions)
        val startScroll = PdfFocalZoomMath.computeAbsoluteScrollPx(
            metrics = metrics,
            zoomScale = 1.0f,
            scrollPosition = PdfPrimaryScrollPosition(firstVisibleItemIndex = 2, firstVisibleItemScrollOffsetPx = 300)
        )

        val focalPoints = listOf(
            "center" to (540f to 900f),
            "top-left" to (160f to 220f),
            "top-right" to (920f to 240f),
            "bottom-left" to (180f to 1560f),
            "bottom-right" to (900f to 1540f),
            "lower-third-off-center" to (780f to 1320f)
        )

        for ((name, point) in focalPoints) {
            assertFocalInvariant(
                metrics = metrics,
                startZoom = 1.0f,
                startPan = PdfPanOffset.Zero,
                startAbsScroll = startScroll,
                focalX = point.first,
                focalY = point.second,
                targetZoom = 2.6f,
                label = "vertical-$name"
            )
        }

        // Explicitly prove Continuous Vertical does NOT anchor to top:
        // zooming at bottom-center (y=1500) must increase vertical scroll significantly MORE than zooming at top-center (y=250).
        val topAnchor = PdfFocalZoomMath.captureFocalAnchor(metrics, 1f, PdfPanOffset.Zero, startScroll, 540f, 250f)
        val bottomAnchor = PdfFocalZoomMath.captureFocalAnchor(metrics, 1f, PdfPanOffset.Zero, startScroll, 540f, 1500f)
        val topRes = PdfFocalZoomMath.resolveTransformForAnchor(metrics, topAnchor, 2.5f, 540f, 250f)
        val bottomRes = PdfFocalZoomMath.resolveTransformForAnchor(metrics, bottomAnchor, 2.5f, 540f, 1500f)
        assertTrue(
            "Zooming near bottom must scroll further down than zooming near top (top=${topRes.absolutePrimaryScrollPx}, bottom=${bottomRes.absolutePrimaryScrollPx})",
            bottomRes.absolutePrimaryScrollPx > topRes.absolutePrimaryScrollPx + 1200f
        )
        // Page aspect ratio must remain strictly undistorted (no vertical stretching)
        val rectBefore = PdfFocalZoomMath.computePageRectInViewport(metrics, 2, 1.0f, PdfPanOffset.Zero, startScroll)
        val rectAfter = PdfFocalZoomMath.computePageRectInViewport(metrics, 2, 2.5f, bottomRes.panOffset, bottomRes.absolutePrimaryScrollPx)
        assertEquals(
            "Continuous vertical page aspect ratio must not stretch",
            rectBefore.width / rectBefore.height,
            rectAfter.width / rectAfter.height,
            0.002f
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 2. CONTINUOUS HORIZONTAL — MUST NOT ANCHOR TO LEFT EDGE
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `continuous horizontal preserves focal point in both X and Y across center, corners, edges, and mid-document scroll`() {
        val metrics = buildMetrics(
            mode = PdfPageLayoutMode.CONTINUOUS_HORIZONTAL,
            viewportW = 1600f,
            viewportH = 1000f
        )
        val startScroll = PdfFocalZoomMath.computeAbsoluteScrollPx(
            metrics = metrics,
            zoomScale = 1.0f,
            scrollPosition = PdfPrimaryScrollPosition(firstVisibleItemIndex = 2, firstVisibleItemScrollOffsetPx = 220)
        )

        val focalPoints = listOf(
            "center" to (800f to 500f),
            "top-left" to (220f to 160f),
            "top-right" to (1380f to 180f),
            "bottom-left" to (240f to 840f),
            "bottom-right" to (1360f to 820f),
            "right-edge-mid" to (1450f to 520f)
        )

        for ((name, point) in focalPoints) {
            assertFocalInvariant(
                metrics = metrics,
                startZoom = 1.0f,
                startPan = PdfPanOffset.Zero,
                startAbsScroll = startScroll,
                focalX = point.first,
                focalY = point.second,
                targetZoom = 2.4f,
                label = "horizontal-$name"
            )
        }

        // Prove Continuous Horizontal does NOT anchor to left edge:
        val leftAnchor = PdfFocalZoomMath.captureFocalAnchor(metrics, 1f, PdfPanOffset.Zero, startScroll, 220f, 500f)
        val rightAnchor = PdfFocalZoomMath.captureFocalAnchor(metrics, 1f, PdfPanOffset.Zero, startScroll, 1380f, 500f)
        val leftRes = PdfFocalZoomMath.resolveTransformForAnchor(metrics, leftAnchor, 2.5f, 220f, 500f)
        val rightRes = PdfFocalZoomMath.resolveTransformForAnchor(metrics, rightAnchor, 2.5f, 1380f, 500f)
        assertTrue(
            "Zooming near right must scroll further right than zooming near left",
            rightRes.absolutePrimaryScrollPx > leftRes.absolutePrimaryScrollPx + 1000f
        )
        // Page aspect ratio must remain strictly undistorted (no horizontal stretching)
        val rectBefore = PdfFocalZoomMath.computePageRectInViewport(metrics, 2, 1.0f, PdfPanOffset.Zero, startScroll)
        val rectAfter = PdfFocalZoomMath.computePageRectInViewport(metrics, 2, 2.5f, rightRes.panOffset, rightRes.absolutePrimaryScrollPx)
        assertEquals(
            "Continuous horizontal page aspect ratio must not stretch",
            rectBefore.width / rectBefore.height,
            rectAfter.width / rectAfter.height,
            0.002f
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 3. TWO-PAGE SPREAD — LEFT PAGE, RIGHT PAGE, GUTTER, AND MIXED ASPECT RATIOS
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `two-page spread identifies exact page under midpoint for left page, right page, and gutter without anchoring to page 0`() {
        val metrics = buildMetrics(
            mode = PdfPageLayoutMode.TWO_PAGE_SPREAD,
            viewportW = 1800f,
            viewportH = 1200f,
            pages = mixedAspectPages()
        )
        // Spread rows for 6 pages: row 0 = [0], row 1 = [1, 2], row 2 = [3, 4], row 3 = [5]
        val rows = PdfPageLayoutMath.computeSpreadRows(6)
        assertEquals(listOf(0), rows[0].pageIndices)
        assertEquals(listOf(1, 2), rows[1].pageIndices)
        assertEquals(listOf(3, 4), rows[2].pageIndices)

        // Scroll to spread row 1 ([page 1, page 2])
        val startScroll = PdfFocalZoomMath.computeAbsoluteScrollPx(
            metrics = metrics,
            zoomScale = 1.0f,
            scrollPosition = PdfPrimaryScrollPosition(firstVisibleItemIndex = 1, firstVisibleItemScrollOffsetPx = 0)
        )

        val leftRect = PdfFocalZoomMath.computePageRectInViewport(metrics, 1, 1.0f, PdfPanOffset.Zero, startScroll)
        val rightRect = PdfFocalZoomMath.computePageRectInViewport(metrics, 2, 1.0f, PdfPanOffset.Zero, startScroll)
        assertTrue("Right page must lie to the right of left page + gutter", rightRect.left > leftRect.right)

        // A. Pinch inside LEFT page (page 1)
        val leftFx = leftRect.left + leftRect.width * 0.35f
        val leftFy = leftRect.top + leftRect.height * 0.65f
        val leftAnchor = PdfFocalZoomMath.captureFocalAnchor(metrics, 1.0f, PdfPanOffset.Zero, startScroll, leftFx, leftFy)
        assertEquals("Left-side pinch must anchor to page 1", 1, leftAnchor.pageIndex)
        assertEquals(1, leftAnchor.spreadRowIndex)
        assertFalse(leftAnchor.isSpreadGutterAnchor)
        assertEquals(0.35f, leftAnchor.pageNormX, 0.01f)
        assertEquals(0.65f, leftAnchor.pageNormY, 0.01f)
        assertFocalInvariant(metrics, 1.0f, PdfPanOffset.Zero, startScroll, leftFx, leftFy, 2.8f, label = "spread-left-page")

        // B. Pinch inside RIGHT page (page 2 — landscape page with different height!)
        val rightFx = rightRect.left + rightRect.width * 0.72f
        val rightFy = rightRect.top + rightRect.height * 0.30f
        val rightAnchor = PdfFocalZoomMath.captureFocalAnchor(metrics, 1.0f, PdfPanOffset.Zero, startScroll, rightFx, rightFy)
        assertEquals("Right-side pinch must anchor to page 2, NOT page 0 or page 1", 2, rightAnchor.pageIndex)
        assertEquals(1, rightAnchor.spreadRowIndex)
        assertFalse(rightAnchor.isSpreadGutterAnchor)
        assertEquals(0.72f, rightAnchor.pageNormX, 0.01f)
        assertEquals(0.30f, rightAnchor.pageNormY, 0.01f)
        assertFocalInvariant(metrics, 1.0f, PdfPanOffset.Zero, startScroll, rightFx, rightFy, 2.8f, label = "spread-right-page")

        // Prove left-page pinch pans right (+X) while right-page pinch pans left (-X)
        val leftRes = PdfFocalZoomMath.resolveTransformForAnchor(metrics, leftAnchor, 2.8f, leftFx, leftFy)
        val rightRes = PdfFocalZoomMath.resolveTransformForAnchor(metrics, rightAnchor, 2.8f, rightFx, rightFy)
        assertTrue("Left-page zoom should shift pan right (got ${leftRes.panOffset.x})", leftRes.panOffset.x > 0f)
        assertTrue("Right-page zoom should shift pan left (got ${rightRes.panOffset.x})", rightRes.panOffset.x < 0f)

        // C. Pinch directly inside the GUTTER between page 1 and page 2
        val gutterFx = (leftRect.right + rightRect.left) * 0.5f
        val gutterFy = (leftRect.top + leftRect.bottom) * 0.5f
        val gutterAnchor = PdfFocalZoomMath.captureFocalAnchor(metrics, 1.0f, PdfPanOffset.Zero, startScroll, gutterFx, gutterFy)
        assertTrue("Gutter pinch must set isSpreadGutterAnchor", gutterAnchor.isSpreadGutterAnchor)
        assertEquals(1, gutterAnchor.spreadRowIndex)
        assertEquals(0.5f, gutterAnchor.gutterFractionX, 0.02f)
        assertFocalInvariant(metrics, 1.0f, PdfPanOffset.Zero, startScroll, gutterFx, gutterFy, 3.0f, label = "spread-gutter")
    }

    // ---------------------------------------------------------------------------------------------
    // 4. SINGLE PAGE MODE — CONSISTENT UNIFIED MATHEMATICS
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `single page mode uses identical focal math across corners, center, and off-center zoom`() {
        val metrics = buildMetrics(PdfPageLayoutMode.SINGLE_PAGE, currentPageIndex = 1)
        val pageRect = PdfFocalZoomMath.computePageRectInViewport(metrics, 1, 1.0f, PdfPanOffset.Zero, 0f)

        val focalPoints = listOf(
            "center" to (pageRect.centerX to pageRect.centerY),
            "upper-left" to (pageRect.left + pageRect.width * 0.25f to pageRect.top + pageRect.height * 0.25f),
            "lower-right" to (pageRect.left + pageRect.width * 0.75f to pageRect.top + pageRect.height * 0.75f)
        )
        for ((name, pt) in focalPoints) {
            assertFocalInvariant(
                metrics = metrics,
                startZoom = 1.0f,
                startPan = PdfPanOffset.Zero,
                startAbsScroll = 0f,
                focalX = pt.first,
                focalY = pt.second,
                targetZoom = 3.0f,
                label = "single-$name"
            )
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 5. COORDINATOR: LIVE MOVING MIDPOINT, SMOOTH STEP-FRAME PINNING, REPEATED PINCH, PAN + PINCH
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `coordinator keeps focal anchor pinned across live moving midpoint and every intermediate smooth frame`() {
        val metrics = buildMetrics(PdfPageLayoutMode.CONTINUOUS_VERTICAL)
        val coordinator = PdfZoomGestureCoordinator()
        coordinator.updateLayoutMetrics(metrics)

        val startPos = PdfPrimaryScrollPosition(firstVisibleItemIndex = 2, firstVisibleItemScrollOffsetPx = 260)
        coordinator.syncObservedPrimaryScroll(startPos)

        // Start pinch centered at (740, 1220) with initial span 200px
        val baseline = coordinator.beginPinchSession(
            pointerIdA = 1L, ax = 640f, ay = 1220f,
            pointerIdB = 2L, bx = 840f, by = 1220f,
            currentPrimaryScrollPosition = startPos
        )
        val anchor = requireNotNull(baseline.documentAnchor) { "Expected documentAnchor to be captured" }

        // Expand fingers to 2.5x span while also translating the midpoint by (-40, -60)
        val liveFx = 700f
        val liveFy = 1160f
        val snap = coordinator.updatePinchSession(
            pointerIdA = 1L, ax = liveFx - 250f, ay = liveFy,
            pointerIdB = 2L, bx = liveFx + 250f, by = liveFy
        )
        assertEquals(2.5f, snap.targetZoom, 0.01f)
        assertTrue(snap.hasPrimaryScrollUpdate)

        // Step frame-by-frame and verify monotonic zoom AND exact focal pinning on EVERY intermediate frame
        var prevZoom = coordinator.displayZoom
        repeat(45) { frameIdx ->
            coordinator.stepFrame(1f / 60f)
            val currentZoom = coordinator.displayZoom
            assertTrue("Zoom must increase monotonically at frame $frameIdx", currentZoom >= prevZoom - 1e-4f)
            assertTrue("Zoom must never overshoot target", currentZoom <= snap.targetZoom + 1e-3f)
            prevZoom = currentZoom

            val projected = PdfFocalZoomMath.projectAnchorToViewport(
                metrics = metrics,
                anchor = anchor,
                zoomScale = coordinator.displayZoom,
                panOffset = coordinator.displayPan,
                absoluteScrollPx = coordinator.displayAbsoluteScrollPx
            )
            // Unclamped mid-document point must remain pinned beneath live midpoint on every single frame!
            assertEquals("Mid-glide focal X drift at frame $frameIdx", liveFx, projected.x, 0.25f)
            assertEquals("Mid-glide focal Y drift at frame $frameIdx", liveFy, projected.y, 0.25f)
        }

        coordinator.endPinchSession()
        assertFalse(coordinator.isPinchActive)
        assertEquals(2.5f, coordinator.displayZoom, 0.01f)

        // Single-finger horizontal pan while zoomed, followed by a second pinch-out back to 1.2x
        val (consumedX, consumedY) = coordinator.applySingleFingerPan(deltaX = -140f, deltaY = 80f)
        assertTrue("Cross-axis horizontal pan should be consumed", abs(consumedX) > 100f)
        assertEquals("Vertical pan offset must stay 0 in continuous vertical mode", 0f, consumedY, 0.001f)

        val secondStartPos = coordinator.displayPrimaryScrollPosition
        val secondBaseline = coordinator.beginPinchSession(
            pointerIdA = 10L, ax = 360f, ay = 800f,
            pointerIdB = 11L, bx = 660f, by = 800f,
            currentPrimaryScrollPosition = secondStartPos
        )
        val secondAnchor = requireNotNull(secondBaseline.documentAnchor)
        // Pinch in to ~1.25x (half span)
        coordinator.updatePinchSession(
            pointerIdA = 10L, ax = 435f, ay = 800f,
            pointerIdB = 11L, bx = 585f, by = 800f
        )
        repeat(45) { coordinator.stepFrame(1f / 60f) }
        coordinator.endPinchSession()
        assertEquals(1.25f, coordinator.displayZoom, 0.02f)

        val finalProj = PdfFocalZoomMath.projectAnchorToViewport(
            metrics = metrics,
            anchor = secondAnchor,
            zoomScale = coordinator.displayZoom,
            panOffset = coordinator.displayPan,
            absoluteScrollPx = coordinator.displayAbsoluteScrollPx
        )
        assertEquals("Second pinch-out focal Y preserved", 800f, finalProj.y, 1.0f)
    }

    // ---------------------------------------------------------------------------------------------
    // 6. BOUNDARY CLAMPING AFTER FOCAL MATH, DOUBLE-TAP FOCAL ZOOM, AND LAYOUT SWITCHING
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `boundary clamping applies strictly after focal transform and layout switching while zoomed stays valid`() {
        val vertMetrics = buildMetrics(PdfPageLayoutMode.CONTINUOUS_VERTICAL)

        // Pinch at very top-left corner of page 0 (scroll = 0) and zoom out -> scroll clamps cleanly to 0
        val cornerAnchor = PdfFocalZoomMath.captureFocalAnchor(
            metrics = vertMetrics,
            zoomScale = 2.0f,
            panOffset = PdfPanOffset(300f, 0f),
            absoluteScrollPx = 0f,
            focalX = 20f,
            focalY = 20f
        )
        val clampedRes = PdfFocalZoomMath.resolveTransformForAnchor(
            metrics = vertMetrics,
            anchor = cornerAnchor,
            targetZoomScale = 1.0f,
            liveFocalX = 20f,
            liveFocalY = 20f
        )
        assertTrue(clampedRes.absolutePrimaryScrollPx >= 0f)
        assertEquals(0f, clampedRes.panOffset.x, 0.001f)
        assertEquals(0f, clampedRes.panOffset.y, 0.001f)
        assertTrue(clampedRes.clampedX || clampedRes.clampedY)

        // Double-tap focal zoom across all 4 layouts
        for (mode in PdfPageLayoutMode.entries) {
            val m = buildMetrics(mode, viewportW = 1200f, viewportH = 1600f)
            val coord = PdfZoomGestureCoordinator()
            coord.updateLayoutMetrics(m)
            val startPos = if (mode == PdfPageLayoutMode.SINGLE_PAGE) {
                PdfPrimaryScrollPosition(0, 0)
            } else {
                PdfPrimaryScrollPosition(1, 120)
            }
            coord.syncObservedPrimaryScroll(startPos)

            val tapX = 760f
            val tapY = 940f
            val beforeAnchor = PdfFocalZoomMath.captureFocalAnchor(
                metrics = m,
                zoomScale = 1.0f,
                panOffset = PdfPanOffset.Zero,
                absoluteScrollPx = if (mode == PdfPageLayoutMode.SINGLE_PAGE) 0f else PdfFocalZoomMath.computeAbsoluteScrollPx(m, 1f, startPos),
                focalX = tapX,
                focalY = tapY
            )
            coord.setDiscreteFocalTarget(
                zoom = 2.2f,
                focalX = tapX,
                focalY = tapY,
                currentPrimaryScrollPosition = startPos,
                animate = false
            )
            assertEquals(2.2f, coord.displayZoom, 0.001f)
            val afterProj = PdfFocalZoomMath.projectAnchorToViewport(
                metrics = m,
                anchor = beforeAnchor,
                zoomScale = coord.displayZoom,
                panOffset = coord.displayPan,
                absoluteScrollPx = coord.displayAbsoluteScrollPx
            )
            assertTrue("Double-tap focal projection X finite for $mode", afterProj.x.isFinite())
            assertTrue("Double-tap focal projection Y finite for $mode", afterProj.y.isFinite())
            assertEquals("Double-tap focal X preserved for $mode", tapX, afterProj.x, 1.0f)
            assertEquals("Double-tap focal Y preserved for $mode", tapY, afterProj.y, 1.0f)

            // Switch to every other layout while zoomed at 2.2x — bounds remain valid and non-NaN
            for (nextMode in PdfPageLayoutMode.entries) {
                val nextMetrics = buildMetrics(nextMode, viewportW = 1200f, viewportH = 1600f)
                coord.updateLayoutMetrics(nextMetrics)
                val bounds = PdfFocalZoomMath.computeCrossAxisPanBounds(nextMetrics, coord.displayZoom)
                assertTrue(coord.displayPan.x in -bounds.maxPanX - 0.1f..bounds.maxPanX + 0.1f)
                assertTrue(coord.displayPan.y in -bounds.maxPanY - 0.1f..bounds.maxPanY + 0.1f)
                assertTrue(coord.displayAbsoluteScrollPx >= 0f)
                assertTrue(coord.displayAbsoluteScrollPx <= PdfFocalZoomMath.computeMaxPrimaryScrollPx(nextMetrics, coord.displayZoom) + 0.1f)
            }
        }
    }

    @Test
    fun `max zoom and min zoom limits remain respected without snapping or NaN`() {
        val metrics = buildMetrics(PdfPageLayoutMode.TWO_PAGE_SPREAD, viewportW = 1400f, viewportH = 1000f)
        val coord = PdfZoomGestureCoordinator()
        coord.updateLayoutMetrics(metrics)
        coord.beginPinchSession(1L, 500f, 500f, 2L, 600f, 500f)

        // Attempt extreme 20x spread -> clamps cleanly to MAX_ZOOM
        val maxSnap = coord.updatePinchSession(1L, 0f, 500f, 2L, 2000f, 500f)
        assertEquals(PdfViewportCalculator.MAX_ZOOM, maxSnap.targetZoom, 0.001f)
        assertNotNull(coord.activePinchBaseline)

        // Attempt tiny 0.05x collapse -> clamps cleanly to MIN_ZOOM
        val minSnap = coord.updatePinchSession(1L, 548f, 500f, 2L, 552f, 500f)
        assertEquals(PdfViewportCalculator.MIN_ZOOM, minSnap.targetZoom, 0.001f)
        assertTrue(minSnap.targetPan.x.isFinite() && minSnap.targetPan.y.isFinite())
    }
}
