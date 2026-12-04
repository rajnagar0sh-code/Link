package com.example.foliodesk.core.shared.domain.viewer

import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.pow

/**
 * Immutable baseline captured the exact instant a two-finger pinch session starts.
 * All zoom and focal-point pan targets are computed relative to this baseline rather than
 * compounding incremental per-event `currentZoom * zoomFactor` multiplications.
 */
data class PinchSessionBaseline(
    val pointerIdA: Long,
    val pointerIdB: Long,
    val startSpanPx: Float,
    val startZoom: Float,
    val startPan: PdfPanOffset,
    val startFocalX: Float,
    val startFocalY: Float,
    val anchorDocRelX: Float,
    val anchorDocRelY: Float
)

/**
 * Snapshot of authoritative gesture zoom/pan state separating live target values from
 * smoothly interpolated displayed values.
 */
data class PdfZoomCoordinatorSnapshot(
    val targetZoom: Float,
    val targetPan: PdfPanOffset,
    val displayZoom: Float,
    val displayPan: PdfPanOffset,
    val isPinchActive: Boolean,
    val isSettled: Boolean
)

/**
 * Single authoritative PDF viewer gesture zoom & pan coordinator operating strictly in a
 * stable viewport-local coordinate frame (`0..viewportWidthPx`, `0..viewportHeightPx`)
 * unaffected by any rendered `graphicsLayer` transforms.
 *
 * Key mathematical guarantees:
 * 1. **Gesture-start baseline scaling**: `targetZoom = clamp(startZoom * currentSpan / startSpan)`
 *    eliminating incremental multiplicative runaway/instant jump bugs.
 * 2. **Separate target vs displayed state**: smooth frame-based critically damped convergence
 *    with a bounded maximum display-scale ratio per frame so rapid pinches glide naturally without
 *    overshoot, oscillation, or ever discarding user movement.
 * 3. **Exact focal-point anchoring**: preserves the document point beneath the two-finger centroid
 *    across 0.5x–8.0x zoom and all four corners/off-center regions.
 * 4. **Clean multi-page axis pan clamping**: supports full 2D pan in single-page mode and
 *    cross-axis pan clamping in continuous vertical / horizontal / spread modes.
 */
class PdfZoomGestureCoordinator(
    initialZoom: Float = PdfViewportCalculator.DEFAULT_ZOOM,
    initialPan: PdfPanOffset = PdfPanOffset.Zero,
    private val responseRatePerSec: Float = DEFAULT_RESPONSE_RATE_PER_SEC,
    private val maxScaleRatioPer16MsFrame: Float = DEFAULT_MAX_SCALE_RATIO_PER_FRAME
) {
    private var viewportWidthPx: Float = 1080f
    private var viewportHeightPx: Float = 1600f
    private var pageWidthPts: Int = 595
    private var pageHeightPts: Int = 842
    private var panClampMode: PdfPanClampMode = PdfPanClampMode.FULL_2D

    var targetZoom: Float = PdfViewportCalculator.clampZoom(initialZoom)
        private set
    var targetPan: PdfPanOffset = initialPan
        private set
    var displayZoom: Float = targetZoom
        private set
    var displayPan: PdfPanOffset = targetPan
        private set

    var activePinchBaseline: PinchSessionBaseline? = null
        private set

    val isPinchActive: Boolean
        get() = activePinchBaseline != null

    val isSettled: Boolean
        get() = !isPinchActive &&
            abs(displayZoom - targetZoom) <= ZOOM_SETTLE_EPSILON &&
            abs(displayPan.x - targetPan.x) <= PAN_SETTLE_EPSILON_PX &&
            abs(displayPan.y - targetPan.y) <= PAN_SETTLE_EPSILON_PX

    fun updateGeometry(
        viewportWidthPx: Float,
        viewportHeightPx: Float,
        pageWidthPts: Int,
        pageHeightPts: Int,
        panClampMode: PdfPanClampMode = this.panClampMode
    ) {
        if (viewportWidthPx > 64f) this.viewportWidthPx = viewportWidthPx
        if (viewportHeightPx > 64f) this.viewportHeightPx = viewportHeightPx
        if (pageWidthPts > 0) this.pageWidthPts = pageWidthPts
        if (pageHeightPts > 0) this.pageHeightPts = pageHeightPts
        this.panClampMode = panClampMode

        targetPan = clampPanForMode(targetPan, targetZoom)
        displayPan = clampPanForMode(displayPan, displayZoom)
    }

    fun snapshot(): PdfZoomCoordinatorSnapshot = PdfZoomCoordinatorSnapshot(
        targetZoom = targetZoom,
        targetPan = targetPan,
        displayZoom = displayZoom,
        displayPan = displayPan,
        isPinchActive = isPinchActive,
        isSettled = isSettled
    )

    /**
     * Immediately synchronizes both target and displayed state (e.g., on page switch or document load).
     */
    fun syncImmediate(zoom: Float, pan: PdfPanOffset) {
        activePinchBaseline = null
        targetZoom = PdfViewportCalculator.clampZoom(zoom)
        targetPan = clampPanForMode(pan, targetZoom)
        displayZoom = targetZoom
        displayPan = targetPan
    }

    /**
     * Starts (or re-anchors if pointer IDs change) a two-finger pinch session in stable
     * viewport-local coordinates.
     */
    fun beginPinchSession(
        pointerIdA: Long,
        ax: Float,
        ay: Float,
        pointerIdB: Long,
        bx: Float,
        by: Float
    ): PinchSessionBaseline {
        val span = hypot(bx - ax, by - ay).coerceAtLeast(MIN_PINCH_SPAN_PX)
        val focalX = (ax + bx) * 0.5f
        val focalY = (ay + by) * 0.5f
        val cx = viewportWidthPx * 0.5f
        val cy = viewportHeightPx * 0.5f

        // Anchor to current displayed transform so starting a pinch mid-glide never snaps or jumps.
        val baseZoom = displayZoom
        val basePan = displayPan
        targetZoom = baseZoom
        targetPan = basePan

        val docRelX = (focalX - cx - basePan.x) / baseZoom
        val docRelY = (focalY - cy - basePan.y) / baseZoom

        val baseline = PinchSessionBaseline(
            pointerIdA = pointerIdA,
            pointerIdB = pointerIdB,
            startSpanPx = span,
            startZoom = baseZoom,
            startPan = basePan,
            startFocalX = focalX,
            startFocalY = focalY,
            anchorDocRelX = docRelX,
            anchorDocRelY = docRelY
        )
        activePinchBaseline = baseline
        return baseline
    }

    /**
     * Updates target zoom & pan strictly from the active gesture-start baseline and current
     * two-finger positions in viewport-local coordinates. Never multiplies `currentZoom * factor`.
     */
    fun updatePinchSession(
        pointerIdA: Long,
        ax: Float,
        ay: Float,
        pointerIdB: Long,
        bx: Float,
        by: Float
    ): PdfZoomCoordinatorSnapshot {
        val existing = activePinchBaseline
        val baseline = if (existing == null ||
            !((existing.pointerIdA == pointerIdA && existing.pointerIdB == pointerIdB) ||
                (existing.pointerIdA == pointerIdB && existing.pointerIdB == pointerIdA))
        ) {
            beginPinchSession(pointerIdA, ax, ay, pointerIdB, bx, by)
        } else {
            existing
        }

        val currentSpan = hypot(bx - ax, by - ay).coerceAtLeast(MIN_PINCH_SPAN_PX)
        val currentFocalX = (ax + bx) * 0.5f
        val currentFocalY = (ay + by) * 0.5f
        val cx = viewportWidthPx * 0.5f
        val cy = viewportHeightPx * 0.5f

        val ratio = currentSpan / baseline.startSpanPx
        val desiredZoom = PdfViewportCalculator.clampZoom(baseline.startZoom * ratio)

        val desiredPan = PdfPanOffset(
            x = currentFocalX - cx - (baseline.anchorDocRelX * desiredZoom),
            y = currentFocalY - cy - (baseline.anchorDocRelY * desiredZoom)
        )

        targetZoom = desiredZoom
        targetPan = clampPanForMode(desiredPan, desiredZoom)
        return snapshot()
    }

    /**
     * Finalizes the active pinch session cleanly without discarding remaining target convergence.
     */
    fun endPinchSession(): PdfZoomCoordinatorSnapshot {
        activePinchBaseline = null
        targetPan = clampPanForMode(targetPan, targetZoom)
        return snapshot()
    }

    /**
     * Sets a discrete target transform (toolbar Zoom +/-, Fit Page, Fit Width, Double-tap, Search Focus)
     * that converges smoothly through [stepFrame] with zero overshoot.
     */
    fun setDiscreteTarget(zoom: Float, pan: PdfPanOffset): PdfZoomCoordinatorSnapshot {
        activePinchBaseline = null
        targetZoom = PdfViewportCalculator.clampZoom(zoom)
        targetPan = clampPanForMode(pan, targetZoom)
        return snapshot()
    }

    /**
     * Applies a single-finger viewport pan delta directly and clamps cleanly to bounds.
     * Returns the actual consumed `(consumedX, consumedY)` delta so continuous scroll containers
     * can consume any remaining overflow smoothly.
     */
    fun applySingleFingerPan(deltaX: Float, deltaY: Float): Pair<Float, Float> {
        if (isPinchActive) return 0f to 0f
        val prevTarget = targetPan
        val requested = PdfPanOffset(x = prevTarget.x + deltaX, y = prevTarget.y + deltaY)
        val clamped = clampPanForMode(requested, targetZoom)
        val consumedX = clamped.x - prevTarget.x
        val consumedY = clamped.y - prevTarget.y
        targetPan = clamped
        displayPan = clampPanForMode(
            PdfPanOffset(x = displayPan.x + consumedX, y = displayPan.y + consumedY),
            displayZoom
        )
        return consumedX to consumedY
    }

    /**
     * Advances [displayZoom] and [displayPan] one display frame toward [targetZoom] and [targetPan].
     *
     * Guarantees:
     * - Strictly monotonic convergence (zero overshoot, zero oscillation).
     * - Bounded maximum per-frame multiplicative scale ratio (`maxScaleRatioPer16MsFrame`) so
     *   sudden target jumps glide smoothly across multiple frames instead of snapping instantaneously.
     * - Never discards remaining target delta; continues smoothly until exact settlement.
     *
     * @return `true` if display values changed or still need more frames; `false` when already settled.
     */
    fun stepFrame(dtSeconds: Float): Boolean {
        val safeDt = dtSeconds.coerceIn(0.001f, 0.050f)
        val prevZoom = displayZoom
        val prevPan = displayPan

        val zoomDiff = targetZoom - prevZoom
        val panDiffX = targetPan.x - prevPan.x
        val panDiffY = targetPan.y - prevPan.y

        if (abs(zoomDiff) <= ZOOM_SETTLE_EPSILON &&
            abs(panDiffX) <= PAN_SETTLE_EPSILON_PX &&
            abs(panDiffY) <= PAN_SETTLE_EPSILON_PX
        ) {
            displayZoom = targetZoom
            displayPan = targetPan
            return false
        }

        // First-order exponential smoothing (critically damped: 0 < alpha < 1 => strictly monotonic)
        val alpha = (1f - exp(-responseRatePerSec * safeDt)).coerceIn(0.05f, 0.92f)

        // Frame-scaled multiplicative cap prevents instantaneous visual jumps while preserving target
        val frameUnits = (safeDt / REFERENCE_FRAME_SECONDS).coerceIn(0.25f, 3.0f)
        val maxFrameRatio = maxScaleRatioPer16MsFrame.toDouble().pow(frameUnits.toDouble()).toFloat()

        val nextZoom = if (abs(zoomDiff) <= ZOOM_SETTLE_EPSILON) {
            targetZoom
        } else {
            val expCandidate = prevZoom + zoomDiff * alpha
            val boundedCandidate = if (targetZoom > prevZoom) {
                minOf(expCandidate, prevZoom * maxFrameRatio, targetZoom)
            } else {
                maxOf(expCandidate, prevZoom / maxFrameRatio, targetZoom)
            }
            if (abs(targetZoom - boundedCandidate) <= ZOOM_SETTLE_EPSILON) {
                targetZoom
            } else {
                PdfViewportCalculator.clampZoom(boundedCandidate)
            }
        }

        // Couple pan progress closely with zoom progress so the focal point stays rock-steady during glide
        val panAlpha = if (abs(zoomDiff) > 0.004f) {
            ((nextZoom - prevZoom) / zoomDiff).coerceIn(0.05f, 1.0f)
        } else {
            alpha
        }

        val nextPanX = if (abs(panDiffX) <= PAN_SETTLE_EPSILON_PX) {
            targetPan.x
        } else {
            prevPan.x + panDiffX * panAlpha
        }
        val nextPanY = if (abs(panDiffY) <= PAN_SETTLE_EPSILON_PX) {
            targetPan.y
        } else {
            prevPan.y + panDiffY * panAlpha
        }

        displayZoom = nextZoom
        displayPan = clampPanForMode(PdfPanOffset(nextPanX, nextPanY), nextZoom)

        val stillMoving = abs(displayZoom - targetZoom) > ZOOM_SETTLE_EPSILON ||
            abs(displayPan.x - targetPan.x) > PAN_SETTLE_EPSILON_PX ||
            abs(displayPan.y - targetPan.y) > PAN_SETTLE_EPSILON_PX

        if (!stillMoving) {
            displayZoom = targetZoom
            displayPan = targetPan
        }
        return stillMoving || isPinchActive
    }

    private fun clampPanForMode(pan: PdfPanOffset, zoom: Float): PdfPanOffset {
        val bounds = PdfViewportCalculator.calculatePanBounds(
            zoomScale = zoom,
            viewportWidthPx = viewportWidthPx,
            viewportHeightPx = viewportHeightPx,
            pageWidthPts = pageWidthPts,
            pageHeightPts = pageHeightPts
        )
        return when (panClampMode) {
            PdfPanClampMode.FULL_2D -> PdfPanOffset(
                x = if (bounds.maxPanX > 0f) pan.x.coerceIn(-bounds.maxPanX, bounds.maxPanX) else 0f,
                y = if (bounds.maxPanY > 0f) pan.y.coerceIn(-bounds.maxPanY, bounds.maxPanY) else 0f
            )

            PdfPanClampMode.HORIZONTAL_ONLY -> {
                val maxHorizontal = computeContinuousCrossAxisMaxPan(
                    viewportCrossPx = viewportWidthPx,
                    zoomScale = zoom
                )
                PdfPanOffset(
                    x = if (maxHorizontal > 0f) pan.x.coerceIn(-maxHorizontal, maxHorizontal) else 0f,
                    y = 0f
                )
            }

            PdfPanClampMode.VERTICAL_ONLY -> {
                val maxVertical = computeContinuousCrossAxisMaxPan(
                    viewportCrossPx = viewportHeightPx,
                    zoomScale = zoom
                )
                PdfPanOffset(
                    x = 0f,
                    y = if (maxVertical > 0f) pan.y.coerceIn(-maxVertical, maxVertical) else 0f
                )
            }
        }
    }

    companion object {
        const val MIN_PINCH_SPAN_PX: Float = 16f
        const val ZOOM_SETTLE_EPSILON: Float = 0.001f
        const val PAN_SETTLE_EPSILON_PX: Float = 0.5f
        const val REFERENCE_FRAME_SECONDS: Float = 1f / 60f
        const val DEFAULT_RESPONSE_RATE_PER_SEC: Float = 22f
        const val DEFAULT_MAX_SCALE_RATIO_PER_FRAME: Float = 1.15f

        /**
         * In continuous vertical (or horizontal) scrolling modes, pages fill the cross-axis at 1x.
         * When zoomed to `zoomScale > 1x`, the scaled width (or height) overflows the viewport by
         * `(viewportCrossPx * (zoomScale - 1f)) / 2f` on each side.
         */
        fun computeContinuousCrossAxisMaxPan(
            viewportCrossPx: Float,
            zoomScale: Float
        ): Float {
            val clampedZoom = PdfViewportCalculator.clampZoom(zoomScale)
            if (clampedZoom <= 1.005f || viewportCrossPx <= 1f) return 0f
            return (viewportCrossPx * (clampedZoom - 1f)) * 0.5f
        }
    }
}

enum class PdfPanClampMode {
    FULL_2D,
    HORIZONTAL_ONLY,
    VERTICAL_ONLY
}
