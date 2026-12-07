package com.example.foliodesk

import com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode
import com.example.foliodesk.core.shared.domain.viewer.PdfFocalZoomMath
import com.example.foliodesk.core.shared.domain.viewer.PdfLayoutMetrics
import com.example.foliodesk.core.shared.domain.viewer.PdfPageGeometry
import com.example.foliodesk.core.shared.domain.viewer.PdfPanOffset
import com.example.foliodesk.core.shared.domain.viewer.PdfPrimaryScrollPosition
import com.example.foliodesk.core.shared.domain.viewer.PdfZoomGestureCoordinator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Phase 3.2.1 focused verification suite for Objective A:
 * Preserves and stress-tests the existing [PdfFocalZoomMath] + [PdfZoomGestureCoordinator]
 * across deep scroll positions, spread left/right/gutter anchors, inter-page gaps,
 * non-page-1 starts, rapid pinch reversals, double-tap after scrolling, and layout switching while zoomed.
 */
class Phase321ZoomEdgeCasesTest {

    private fun longDocumentPages(count: Int = 30): List<PdfPageGeometry> =
        List(count) { idx ->
            when (idx % 4) {
                2 -> PdfPageGeometry(pageIndex = idx, widthPoints = 842, heightPoints = 595) // Landscape A4
                3 -> PdfPageGeometry(pageIndex = idx, widthPoints = 612, heightPoints = 792) // US Letter
                else -> PdfPageGeometry(pageIndex = idx, widthPoints = 595, heightPoints = 842) // Portrait A4
            }
        }

    private fun buildMetrics(
        mode: PdfPageLayoutMode,
        viewportW: Float = 1080f,
        viewportH: Float = 1800f,
        pages: List<PdfPageGeometry> = longDocumentPages(),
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

    private fun assertExactFocalPreservation(
        metrics: PdfLayoutMetrics,
        startZoom: Float,
        startPan: PdfPanOffset,
        startScrollPos: PdfPrimaryScrollPosition,
        focalX: Float,
        focalY: Float,
        targetZoom: Float,
        liveFocalX: Float = focalX,
        liveFocalY: Float = focalY,
        label: String
    ) {
        val startAbs = if (metrics.layoutMode == PdfPageLayoutMode.SINGLE_PAGE) {
            0f
        } else {
            PdfFocalZoomMath.computeAbsoluteScrollPx(metrics, startZoom, startScrollPos)
        }

        val anchor = PdfFocalZoomMath.captureFocalAnchor(
            metrics = metrics,
            zoomScale = startZoom,
            panOffset = startPan,
            absoluteScrollPx = startAbs,
            focalX = focalX,
            focalY = focalY
        )

        val resolved = PdfFocalZoomMath.resolveTransformForAnchor(
            metrics = metrics,
            anchor = anchor,
            targetZoomScale = targetZoom,
            liveFocalX = liveFocalX,
            liveFocalY = liveFocalY
        )

        val projected = PdfFocalZoomMath.projectAnchorToViewport(
            metrics = metrics,
            anchor = anchor,
            zoomScale = resolved.zoomScale,
            panOffset = resolved.panOffset,
            absoluteScrollPx = resolved.absolutePrimaryScrollPx
        )

        if (!resolved.clampedX) {
            assertEquals("$label unclamped X drifted", liveFocalX, projected.x, 0.05f)
        }
        if (!resolved.clampedY) {
            assertEquals("$label unclamped Y drifted", liveFocalY, projected.y, 0.05f)
        }

        if (metrics.layoutMode != PdfPageLayoutMode.SINGLE_PAGE) {
            val quantizedAbs = PdfFocalZoomMath.computeAbsoluteScrollPx(
                metrics = metrics,
                zoomScale = resolved.zoomScale,
                scrollPosition = resolved.primaryScrollPosition
            )
            val quantizedProj = PdfFocalZoomMath.projectAnchorToViewport(
                metrics = metrics,
                anchor = anchor,
                zoomScale = resolved.zoomScale,
                panOffset = resolved.panOffset,
                absoluteScrollPx = quantizedAbs
            )
            if (!resolved.clampedX) {
                assertEquals("$label quantized LazyList X drifted", liveFocalX, quantizedProj.x, 1.0f)
            }
            if (!resolved.clampedY) {
                assertEquals("$label quantized LazyList Y drifted", liveFocalY, quantizedProj.y, 1.0f)
            }
        }
    }

    @Test
    fun `continuous vertical pinch after scrolling far down a 30-page PDF preserves exact document point`() {
        val metrics = buildMetrics(PdfPageLayoutMode.CONTINUOUS_VERTICAL)
        val deepPos = PdfPrimaryScrollPosition(firstVisibleItemIndex = 23, firstVisibleItemScrollOffsetPx = 415)

        val points = listOf(
            "upper-left" to (190f to 260f),
            "center" to (540f to 900f),
            "lower-right" to (870f to 1520f)
        )
        for ((name, pt) in points) {
            assertExactFocalPreservation(
                metrics = metrics,
                startZoom = 1.0f,
                startPan = PdfPanOffset.Zero,
                startScrollPos = deepPos,
                focalX = pt.first,
                focalY = pt.second,
                targetZoom = 3.2f,
                label = "deep-vertical-$name"
            )
        }
    }

    @Test
    fun `continuous horizontal pinch after scrolling far across a 30-page PDF preserves exact document point`() {
        val metrics = buildMetrics(
            mode = PdfPageLayoutMode.CONTINUOUS_HORIZONTAL,
            viewportW = 1600f,
            viewportH = 1000f
        )
        val deepPos = PdfPrimaryScrollPosition(firstVisibleItemIndex = 21, firstVisibleItemScrollOffsetPx = 330)

        val points = listOf(
            "left-upper" to (240f to 220f),
            "center" to (800f to 500f),
            "right-lower" to (1390f to 810f)
        )
        for ((name, pt) in points) {
            assertExactFocalPreservation(
                metrics = metrics,
                startZoom = 1.0f,
                startPan = PdfPanOffset.Zero,
                startScrollPos = deepPos,
                focalX = pt.first,
                focalY = pt.second,
                targetZoom = 2.9f,
                label = "deep-horizontal-$name"
            )
        }
    }

    @Test
    fun `two-page spread deep in document anchors left page, right page, and gutter independently`() {
        val metrics = buildMetrics(
            mode = PdfPageLayoutMode.TWO_PAGE_SPREAD,
            viewportW = 1800f,
            viewportH = 1200f,
            pages = longDocumentPages(20)
        )
        // Spread row 7 contains pages [13, 14] (row 0 = [0], row 1 = [1,2], ..., row 7 = [13,14])
        val deepSpreadPos = PdfPrimaryScrollPosition(firstVisibleItemIndex = 7, firstVisibleItemScrollOffsetPx = 90)
        val absScroll = PdfFocalZoomMath.computeAbsoluteScrollPx(metrics, 1.0f, deepSpreadPos)

        val leftRect = PdfFocalZoomMath.computePageRectInViewport(metrics, 13, 1.0f, PdfPanOffset.Zero, absScroll)
        val rightRect = PdfFocalZoomMath.computePageRectInViewport(metrics, 14, 1.0f, PdfPanOffset.Zero, absScroll)
        assertTrue("Expected right page strictly right of left page", rightRect.left > leftRect.right)

        // Left page pinch
        val leftFx = leftRect.left + leftRect.width * 0.42f
        val leftFy = leftRect.top + leftRect.height * 0.58f
        val leftAnchor = PdfFocalZoomMath.captureFocalAnchor(metrics, 1.0f, PdfPanOffset.Zero, absScroll, leftFx, leftFy)
        assertEquals(13, leftAnchor.pageIndex)
        assertEquals(7, leftAnchor.spreadRowIndex)
        assertFalse(leftAnchor.isSpreadGutterAnchor)
        assertExactFocalPreservation(metrics, 1.0f, PdfPanOffset.Zero, deepSpreadPos, leftFx, leftFy, 2.6f, label = "deep-spread-left")

        // Right page pinch
        val rightFx = rightRect.left + rightRect.width * 0.68f
        val rightFy = rightRect.top + rightRect.height * 0.36f
        val rightAnchor = PdfFocalZoomMath.captureFocalAnchor(metrics, 1.0f, PdfPanOffset.Zero, absScroll, rightFx, rightFy)
        assertEquals(14, rightAnchor.pageIndex)
        assertEquals(7, rightAnchor.spreadRowIndex)
        assertFalse(rightAnchor.isSpreadGutterAnchor)
        assertExactFocalPreservation(metrics, 1.0f, PdfPanOffset.Zero, deepSpreadPos, rightFx, rightFy, 2.6f, label = "deep-spread-right")

        // Gutter pinch (midpoint directly between leftRect.right and rightRect.left)
        val gutterFx = (leftRect.right + rightRect.left) * 0.5f
        val gutterFy = (leftRect.top + leftRect.bottom) * 0.5f
        val gutterAnchor = PdfFocalZoomMath.captureFocalAnchor(metrics, 1.0f, PdfPanOffset.Zero, absScroll, gutterFx, gutterFy)
        assertTrue("Midpoint in gutter must capture spread gutter anchor", gutterAnchor.isSpreadGutterAnchor)
        assertEquals(7, gutterAnchor.spreadRowIndex)
        assertExactFocalPreservation(metrics, 1.0f, PdfPanOffset.Zero, deepSpreadPos, gutterFx, gutterFy, 3.1f, label = "deep-spread-gutter")
    }

    @Test
    fun `pinch inside and near inter-page gap in continuous vertical and horizontal preserves exact gap focal point`() {
        // 1. Continuous Vertical inter-page gap between page 4 and page 5
        val vMetrics = buildMetrics(PdfPageLayoutMode.CONTINUOUS_VERTICAL)
        val vPos = PdfPrimaryScrollPosition(firstVisibleItemIndex = 4, firstVisibleItemScrollOffsetPx = 500)
        val vAbs = PdfFocalZoomMath.computeAbsoluteScrollPx(vMetrics, 1.0f, vPos)
        val p4Rect = PdfFocalZoomMath.computePageRectInViewport(vMetrics, 4, 1.0f, PdfPanOffset.Zero, vAbs)
        val p5Rect = PdfFocalZoomMath.computePageRectInViewport(vMetrics, 5, 1.0f, PdfPanOffset.Zero, vAbs)
        assertTrue("Expected gap between page 4 bottom and page 5 top", p5Rect.top > p4Rect.bottom)

        val vGapMidY = (p4Rect.bottom + p5Rect.top) * 0.5f
        val vGapAnchor = PdfFocalZoomMath.captureFocalAnchor(vMetrics, 1.0f, PdfPanOffset.Zero, vAbs, 540f, vGapMidY)
        assertTrue("Gap pinch should record non-zero interItemGapOffsetPx", vGapAnchor.interItemGapOffsetPx > 0f)
        assertExactFocalPreservation(
            metrics = vMetrics,
            startZoom = 1.0f,
            startPan = PdfPanOffset.Zero,
            startScrollPos = vPos,
            focalX = 540f,
            focalY = vGapMidY,
            targetZoom = 2.75f,
            label = "vertical-interpage-gap"
        )
        // Also test right on the boundary just above/below the gap
        assertExactFocalPreservation(vMetrics, 1.0f, PdfPanOffset.Zero, vPos, 540f, p4Rect.bottom - 2f, 2.75f, label = "vertical-near-gap-above")
        assertExactFocalPreservation(vMetrics, 1.0f, PdfPanOffset.Zero, vPos, 540f, p5Rect.top + 2f, 2.75f, label = "vertical-near-gap-below")

        // 2. Continuous Horizontal inter-page gap between page 4 and page 5
        val hMetrics = buildMetrics(PdfPageLayoutMode.CONTINUOUS_HORIZONTAL, viewportW = 1600f, viewportH = 1000f)
        val hPos = PdfPrimaryScrollPosition(firstVisibleItemIndex = 4, firstVisibleItemScrollOffsetPx = 300)
        val hAbs = PdfFocalZoomMath.computeAbsoluteScrollPx(hMetrics, 1.0f, hPos)
        val hp4 = PdfFocalZoomMath.computePageRectInViewport(hMetrics, 4, 1.0f, PdfPanOffset.Zero, hAbs)
        val hp5 = PdfFocalZoomMath.computePageRectInViewport(hMetrics, 5, 1.0f, PdfPanOffset.Zero, hAbs)
        assertTrue("Expected horizontal gap between page 4 right and page 5 left", hp5.left > hp4.right)

        val hGapMidX = (hp4.right + hp5.left) * 0.5f
        val hGapAnchor = PdfFocalZoomMath.captureFocalAnchor(hMetrics, 1.0f, PdfPanOffset.Zero, hAbs, hGapMidX, 500f)
        assertTrue("Horizontal gap pinch should record interItemGapOffsetPx", hGapAnchor.interItemGapOffsetPx > 0f)
        assertExactFocalPreservation(
            metrics = hMetrics,
            startZoom = 1.0f,
            startPan = PdfPanOffset.Zero,
            startScrollPos = hPos,
            focalX = hGapMidX,
            focalY = 500f,
            targetZoom = 2.6f,
            label = "horizontal-interpage-gap"
        )
    }

    @Test
    fun `pinch when first visible page is not page 1 works cleanly across all continuous layouts`() {
        val modes = listOf(
            PdfPageLayoutMode.CONTINUOUS_VERTICAL,
            PdfPageLayoutMode.TWO_PAGE_SPREAD,
            PdfPageLayoutMode.CONTINUOUS_HORIZONTAL
        )
        for (mode in modes) {
            val metrics = buildMetrics(mode, viewportW = 1400f, viewportH = 1400f)
            val startPos = PdfPrimaryScrollPosition(firstVisibleItemIndex = 5, firstVisibleItemScrollOffsetPx = 180)
            assertExactFocalPreservation(
                metrics = metrics,
                startZoom = 1.2f,
                startPan = PdfPanOffset.Zero,
                startScrollPos = startPos,
                focalX = 910f,
                focalY = 820f,
                targetZoom = 2.8f,
                label = "non-page-1-$mode"
            )
        }
    }

    @Test
    fun `rapid pinch-in followed immediately by pinch-out keeps anchor stable with zero drift or NaN`() {
        val metrics = buildMetrics(PdfPageLayoutMode.CONTINUOUS_VERTICAL)
        val coord = PdfZoomGestureCoordinator(initialZoom = 1.0f)
        coord.updateLayoutMetrics(metrics)
        val startPos = PdfPrimaryScrollPosition(firstVisibleItemIndex = 10, firstVisibleItemScrollOffsetPx = 240)
        coord.syncObservedPrimaryScroll(startPos)

        val fx = 660f
        val fy = 1080f
        val baseline = coord.beginPinchSession(1L, fx - 100f, fy, 2L, fx + 100f, fy, startPos)
        val anchor = requireNotNull(baseline.documentAnchor)

        // Rapidly alternate span expansion and contraction within one continuous gesture
        val halfSpans = listOf(140f, 220f, 340f, 260f, 160f, 110f, 290f, 180f, 105f)
        for (hs in halfSpans) {
            val snap = coord.updatePinchSession(1L, fx - hs, fy, 2L, fx + hs, fy)
            assertTrue(snap.targetZoom.isFinite())
            assertTrue(snap.targetPan.x.isFinite() && snap.targetPan.y.isFinite())
            assertTrue(snap.targetAbsoluteScrollPx.isFinite())

            // Simulate 4 animation frames per reversal
            repeat(4) { coord.stepFrame(1f / 60f) }

            val proj = PdfFocalZoomMath.projectAnchorToViewport(
                metrics = metrics,
                anchor = anchor,
                zoomScale = coord.displayZoom,
                panOffset = coord.displayPan,
                absoluteScrollPx = coord.displayAbsoluteScrollPx
            )
            assertEquals("Rapid reversal X drift at halfSpan=$hs", fx, proj.x, 1.0f)
            assertEquals("Rapid reversal Y drift at halfSpan=$hs", fy, proj.y, 1.0f)
        }

        // Settle final pinch-out
        repeat(40) { coord.stepFrame(1f / 60f) }
        coord.endPinchSession()
        assertFalse(coord.isPinchActive)
        assertTrue(coord.displayZoom in 0.95f..1.15f)

        val settledProj = PdfFocalZoomMath.projectAnchorToViewport(
            metrics = metrics,
            anchor = anchor,
            zoomScale = coord.displayZoom,
            panOffset = coord.displayPan,
            absoluteScrollPx = coord.displayAbsoluteScrollPx
        )
        assertEquals("Settled X after rapid pinch-in/out", fx, settledProj.x, 1.0f)
        assertEquals("Settled Y after rapid pinch-in/out", fy, settledProj.y, 1.0f)
    }

    @Test
    fun `double-tap zoom after deep scrolling and layout switching while zoomed stay exact and bounded`() {
        val continuousModes = listOf(
            PdfPageLayoutMode.CONTINUOUS_VERTICAL,
            PdfPageLayoutMode.TWO_PAGE_SPREAD,
            PdfPageLayoutMode.CONTINUOUS_HORIZONTAL
        )

        for (mode in continuousModes) {
            val m = buildMetrics(mode, viewportW = 1300f, viewportH = 1500f)
            val coord = PdfZoomGestureCoordinator()
            coord.updateLayoutMetrics(m)
            val scrolledPos = PdfPrimaryScrollPosition(firstVisibleItemIndex = 8, firstVisibleItemScrollOffsetPx = 210)
            coord.syncObservedPrimaryScroll(scrolledPos)

            val tapX = 830f
            val tapY = 980f
            val absBefore = PdfFocalZoomMath.computeAbsoluteScrollPx(m, 1.0f, scrolledPos)
            val anchor = PdfFocalZoomMath.captureFocalAnchor(m, 1.0f, PdfPanOffset.Zero, absBefore, tapX, tapY)

            // Double-tap zoom in to 2.5x
            coord.setDiscreteFocalTarget(
                zoom = 2.5f,
                focalX = tapX,
                focalY = tapY,
                currentPrimaryScrollPosition = scrolledPos,
                animate = false
            )
            val afterZoomIn = PdfFocalZoomMath.projectAnchorToViewport(
                metrics = m,
                anchor = anchor,
                zoomScale = coord.displayZoom,
                panOffset = coord.displayPan,
                absoluteScrollPx = coord.displayAbsoluteScrollPx
            )
            assertEquals("Double-tap zoom-in X drifted for $mode", tapX, afterZoomIn.x, 1.0f)
            assertEquals("Double-tap zoom-in Y drifted for $mode", tapY, afterZoomIn.y, 1.0f)

            // Switch to every other layout while still zoomed at 2.5x
            for (targetMode in PdfPageLayoutMode.entries) {
                val targetMetrics = buildMetrics(targetMode, viewportW = 1300f, viewportH = 1500f, currentPageIndex = 8)
                coord.updateLayoutMetrics(targetMetrics)
                val bounds = PdfFocalZoomMath.computeCrossAxisPanBounds(targetMetrics, coord.displayZoom)
                val maxScroll = PdfFocalZoomMath.computeMaxPrimaryScrollPx(targetMetrics, coord.displayZoom)
                assertTrue("Pan X out of bounds after switch $mode -> $targetMode", abs(coord.displayPan.x) <= bounds.maxPanX + 0.25f)
                assertTrue("Pan Y out of bounds after switch $mode -> $targetMode", abs(coord.displayPan.y) <= bounds.maxPanY + 0.25f)
                assertTrue("Scroll < 0 after switch $mode -> $targetMode", coord.displayAbsoluteScrollPx >= -0.1f)
                assertTrue("Scroll > max after switch $mode -> $targetMode", coord.displayAbsoluteScrollPx <= maxScroll + 0.25f)
            }
        }
    }
}
