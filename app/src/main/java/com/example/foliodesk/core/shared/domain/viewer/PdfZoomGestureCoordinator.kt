package com.example.foliodesk.core.shared.domain.viewer

import com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode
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
    val anchorDocRelY: Float,
    val documentAnchor: PdfFocalDocumentAnchor? = null,
    val startAbsoluteScrollPx: Float = 0f
)

/**
 * Snapshot of authoritative gesture zoom/pan/scroll state separating live target values from
 * smoothly interpolated displayed values.
 */
data class PdfZoomCoordinatorSnapshot(
    val targetZoom: Float,
    val targetPan: PdfPanOffset,
    val displayZoom: Float,
    val displayPan: PdfPanOffset,
    val isPinchActive: Boolean,
    val isSettled: Boolean,
    val targetAbsoluteScrollPx: Float = 0f,
    val displayAbsoluteScrollPx: Float = 0f,
    val targetPrimaryScrollPosition: PdfPrimaryScrollPosition = PdfPrimaryScrollPosition(),
    val displayPrimaryScrollPosition: PdfPrimaryScrollPosition = PdfPrimaryScrollPosition(),
    val hasPrimaryScrollUpdate: Boolean = false
)

/**
 * Single authoritative PDF viewer gesture zoom & pan coordinator operating strictly in a
 * stable viewport-local coordinate frame (`0..viewportWidthPx`, `0..viewportHeightPx`)
 * unaffected by any rendered `graphicsLayer` transforms.
 *
 * Key mathematical guarantees (Phase 3.2 unified across all 4 layouts):
 * 1. **Gesture-start baseline scaling**: `targetZoom = clamp(startZoom * currentSpan / startSpan)`
 *    eliminating incremental multiplicative runaway/instant jump bugs.
 * 2. **Exact focal-point anchoring across ALL layouts**: when [PdfLayoutMetrics] is supplied,
 *    delegates coordinate capture and transform resolution to [PdfFocalZoomMath] so Single Page,
 *    Continuous Vertical, Two-Page Spread (including gutter), and Continuous Horizontal all keep
 *    the exact document point beneath the live pinch midpoint on both pan and primary scroll axes.
 * 3. **Focal-pinned frame interpolation**: during smooth [stepFrame] convergence, intermediate
 *    frames re-evaluate the exact focal transform at each intermediate `displayZoom` so the
 *    anchored document point never drifts off-center mid-glide.
 * 4. **Post-calculation boundary clamping**: clamps pan and scroll bounds ONLY AFTER solving
 *    for the exact focal-preserving offsets.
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

    /** Optional full layout metrics enabling exact multi-layout focal-anchored scrolling & panning. */
    private var layoutMetrics: PdfLayoutMetrics? = null

    var targetZoom: Float = PdfViewportCalculator.clampZoom(initialZoom)
        private set
    var targetPan: PdfPanOffset = initialPan
        private set
    var displayZoom: Float = targetZoom
        private set
    var displayPan: PdfPanOffset = targetPan
        private set

    var targetAbsoluteScrollPx: Float = 0f
        private set
    var displayAbsoluteScrollPx: Float = 0f
        private set
    var targetPrimaryScrollPosition: PdfPrimaryScrollPosition = PdfPrimaryScrollPosition()
        private set
    var displayPrimaryScrollPosition: PdfPrimaryScrollPosition = PdfPrimaryScrollPosition()
        private set

    var activePinchBaseline: PinchSessionBaseline? = null
        private set

    // Active focal anchor used to keep intermediate stepFrame() updates pinned to the exact focal point
    private var activeGlideAnchor: PdfFocalDocumentAnchor? = null
    private var activeGlideFocalX: Float = 0f
    private var activeGlideFocalY: Float = 0f
    private var primaryScrollDirty: Boolean = false

    val isPinchActive: Boolean
        get() = activePinchBaseline != null

    val isSettled: Boolean
        get() = !isPinchActive &&
            abs(displayZoom - targetZoom) <= ZOOM_SETTLE_EPSILON &&
            abs(displayPan.x - targetPan.x) <= PAN_SETTLE_EPSILON_PX &&
            abs(displayPan.y - targetPan.y) <= PAN_SETTLE_EPSILON_PX &&
            abs(displayAbsoluteScrollPx - targetAbsoluteScrollPx) <= PAN_SETTLE_EPSILON_PX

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

    /**
     * Supplies full multi-page layout metrics so pinch, double-tap, and zoom controls compute
     * mathematically exact focal-anchored pan AND primary-axis scroll across all four layouts.
     */
    fun updateLayoutMetrics(metrics: PdfLayoutMetrics) {
        val modeChanged = layoutMetrics?.layoutMode != metrics.layoutMode
        this.layoutMetrics = metrics
        if (metrics.viewportWidthPx > 64f) this.viewportWidthPx = metrics.viewportWidthPx
        if (metrics.viewportHeightPx > 64f) this.viewportHeightPx = metrics.viewportHeightPx
        val geom = metrics.geometryFor(metrics.currentPageIndex)
        if (geom.widthPoints > 0) this.pageWidthPts = geom.widthPoints
        if (geom.heightPoints > 0) this.pageHeightPts = geom.heightPoints
        this.panClampMode = PdfPageLayoutMath.panClampModeForLayout(metrics.layoutMode)

        if (modeChanged) {
            activePinchBaseline = null
            activeGlideAnchor = null
            primaryScrollDirty = false
        }

        targetPan = clampPanForMode(targetPan, targetZoom)
        displayPan = clampPanForMode(displayPan, displayZoom)
        if (metrics.layoutMode != PdfPageLayoutMode.SINGLE_PAGE) {
            val maxScrollT = PdfFocalZoomMath.computeMaxPrimaryScrollPx(metrics, targetZoom)
            val maxScrollD = PdfFocalZoomMath.computeMaxPrimaryScrollPx(metrics, displayZoom)
            targetAbsoluteScrollPx = targetAbsoluteScrollPx.coerceIn(0f, maxScrollT)
            displayAbsoluteScrollPx = displayAbsoluteScrollPx.coerceIn(0f, maxScrollD)
            targetPrimaryScrollPosition = PdfFocalZoomMath.absoluteScrollToLazyListPosition(
                metrics, targetZoom, targetAbsoluteScrollPx
            )
            displayPrimaryScrollPosition = PdfFocalZoomMath.absoluteScrollToLazyListPosition(
                metrics, displayZoom, displayAbsoluteScrollPx
            )
        } else {
            targetAbsoluteScrollPx = 0f
            displayAbsoluteScrollPx = 0f
            targetPrimaryScrollPosition = PdfPrimaryScrollPosition()
            displayPrimaryScrollPosition = PdfPrimaryScrollPosition()
        }
    }

    /**
     * Synchronizes the coordinator's live primary-axis scroll offset with user scrolling in
     * Continuous Vertical, Two-Page Spread, or Continuous Horizontal layouts.
     */
    fun syncObservedPrimaryScroll(scrollPosition: PdfPrimaryScrollPosition) {
        if (isPinchActive) return
        val metrics = layoutMetrics ?: return
        if (metrics.layoutMode == PdfPageLayoutMode.SINGLE_PAGE) return
        val absScroll = PdfFocalZoomMath.computeAbsoluteScrollPx(metrics, displayZoom, scrollPosition)
        targetAbsoluteScrollPx = absScroll
        displayAbsoluteScrollPx = absScroll
        targetPrimaryScrollPosition = scrollPosition
        displayPrimaryScrollPosition = scrollPosition
    }

    fun snapshot(): PdfZoomCoordinatorSnapshot = PdfZoomCoordinatorSnapshot(
        targetZoom = targetZoom,
        targetPan = targetPan,
        displayZoom = displayZoom,
        displayPan = displayPan,
        isPinchActive = isPinchActive,
        isSettled = isSettled,
        targetAbsoluteScrollPx = targetAbsoluteScrollPx,
        displayAbsoluteScrollPx = displayAbsoluteScrollPx,
        targetPrimaryScrollPosition = targetPrimaryScrollPosition,
        displayPrimaryScrollPosition = displayPrimaryScrollPosition,
        hasPrimaryScrollUpdate = primaryScrollDirty
    )

    /**
     * Immediately synchronizes both target and displayed state (e.g., on page switch or document load).
     */
    fun syncImmediate(
        zoom: Float,
        pan: PdfPanOffset,
        primaryScrollPosition: PdfPrimaryScrollPosition? = null
    ) {
        activePinchBaseline = null
        activeGlideAnchor = null
        targetZoom = PdfViewportCalculator.clampZoom(zoom)
        targetPan = clampPanForMode(pan, targetZoom)
        displayZoom = targetZoom
        displayPan = targetPan
        val metrics = layoutMetrics
        if (primaryScrollPosition != null && metrics != null && metrics.layoutMode != PdfPageLayoutMode.SINGLE_PAGE) {
            val absScroll = PdfFocalZoomMath.computeAbsoluteScrollPx(metrics, targetZoom, primaryScrollPosition)
            targetAbsoluteScrollPx = absScroll
            displayAbsoluteScrollPx = absScroll
            targetPrimaryScrollPosition = primaryScrollPosition
            displayPrimaryScrollPosition = primaryScrollPosition
            primaryScrollDirty = true
        } else {
            primaryScrollDirty = false
        }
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
        by: Float,
        currentPrimaryScrollPosition: PdfPrimaryScrollPosition? = null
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

        val metrics = layoutMetrics
        val startAbsScroll: Float
        val docAnchor: PdfFocalDocumentAnchor?
        if (metrics != null && metrics.pageCount > 0) {
            val observedScrollPos = currentPrimaryScrollPosition ?: displayPrimaryScrollPosition
            startAbsScroll = if (metrics.layoutMode == PdfPageLayoutMode.SINGLE_PAGE) {
                0f
            } else {
                PdfFocalZoomMath.computeAbsoluteScrollPx(metrics, baseZoom, observedScrollPos)
            }
            targetAbsoluteScrollPx = startAbsScroll
            displayAbsoluteScrollPx = startAbsScroll
            targetPrimaryScrollPosition = observedScrollPos
            displayPrimaryScrollPosition = observedScrollPos

            docAnchor = PdfFocalZoomMath.captureFocalAnchor(
                metrics = metrics,
                zoomScale = baseZoom,
                panOffset = basePan,
                absoluteScrollPx = startAbsScroll,
                focalX = focalX,
                focalY = focalY
            )
            activeGlideAnchor = docAnchor
            activeGlideFocalX = focalX
            activeGlideFocalY = focalY
        } else {
            startAbsScroll = 0f
            docAnchor = null
            activeGlideAnchor = null
        }

        primaryScrollDirty = false

        val baseline = PinchSessionBaseline(
            pointerIdA = pointerIdA,
            pointerIdB = pointerIdB,
            startSpanPx = span,
            startZoom = baseZoom,
            startPan = basePan,
            startFocalX = focalX,
            startFocalY = focalY,
            anchorDocRelX = docRelX,
            anchorDocRelY = docRelY,
            documentAnchor = docAnchor,
            startAbsoluteScrollPx = startAbsScroll
        )
        activePinchBaseline = baseline
        return baseline
    }

    /**
     * Updates target zoom, pan, and primary-axis scroll strictly from the active gesture-start
     * baseline and live two-finger midpoint in viewport-local coordinates.
     * Never multiplies `currentZoom * factor`.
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

        val ratio = currentSpan / baseline.startSpanPx
        val desiredZoom = PdfViewportCalculator.clampZoom(baseline.startZoom * ratio)

        val metrics = layoutMetrics
        val docAnchor = baseline.documentAnchor
        if (metrics != null && docAnchor != null) {
            val resolved = PdfFocalZoomMath.resolveTransformForAnchor(
                metrics = metrics,
                anchor = docAnchor,
                targetZoomScale = desiredZoom,
                liveFocalX = currentFocalX,
                liveFocalY = currentFocalY
            )
            targetZoom = resolved.zoomScale
            targetPan = resolved.panOffset
            targetAbsoluteScrollPx = resolved.absolutePrimaryScrollPx
            targetPrimaryScrollPosition = resolved.primaryScrollPosition
            activeGlideAnchor = docAnchor
            activeGlideFocalX = currentFocalX
            activeGlideFocalY = currentFocalY
            primaryScrollDirty = metrics.layoutMode != PdfPageLayoutMode.SINGLE_PAGE
        } else {
            val cx = viewportWidthPx * 0.5f
            val cy = viewportHeightPx * 0.5f
            val desiredPan = PdfPanOffset(
                x = currentFocalX - cx - (baseline.anchorDocRelX * desiredZoom),
                y = currentFocalY - cy - (baseline.anchorDocRelY * desiredZoom)
            )
            targetZoom = desiredZoom
            targetPan = clampPanForMode(desiredPan, desiredZoom)
            primaryScrollDirty = false
        }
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
        activeGlideAnchor = null
        primaryScrollDirty = false
        targetZoom = PdfViewportCalculator.clampZoom(zoom)
        targetPan = clampPanForMode(pan, targetZoom)
        return snapshot()
    }

    /**
     * Sets a discrete focal-anchored zoom target (used for double-tap, zoom buttons, and slider)
     * across ALL layouts so zooming toward `(focalX, focalY)` keeps that document point anchored.
     */
    fun setDiscreteFocalTarget(
        zoom: Float,
        focalX: Float,
        focalY: Float,
        currentPrimaryScrollPosition: PdfPrimaryScrollPosition? = null,
        animate: Boolean = true
    ): PdfZoomCoordinatorSnapshot {
        activePinchBaseline = null
        val metrics = layoutMetrics
        val clampedZoom = PdfViewportCalculator.clampZoom(zoom)
        if (metrics == null || metrics.pageCount <= 0) {
            val pan = PdfViewportCalculator.computeFocalPointZoomPan(
                currentZoom = displayZoom,
                targetZoom = clampedZoom,
                currentPan = displayPan,
                panDeltaX = 0f,
                panDeltaY = 0f,
                focalXInViewport = focalX,
                focalYInViewport = focalY,
                viewportWidthPx = viewportWidthPx,
                viewportHeightPx = viewportHeightPx,
                pageWidthPts = pageWidthPts,
                pageHeightPts = pageHeightPts
            ).second
            return if (animate) {
                setDiscreteTarget(clampedZoom, pan)
            } else {
                syncImmediate(clampedZoom, pan)
                snapshot()
            }
        }

        val observedScrollPos = currentPrimaryScrollPosition ?: displayPrimaryScrollPosition
        val startAbsScroll = if (metrics.layoutMode == PdfPageLayoutMode.SINGLE_PAGE) {
            0f
        } else {
            PdfFocalZoomMath.computeAbsoluteScrollPx(metrics, displayZoom, observedScrollPos)
        }
        displayAbsoluteScrollPx = startAbsScroll
        displayPrimaryScrollPosition = observedScrollPos

        val anchor = PdfFocalZoomMath.captureFocalAnchor(
            metrics = metrics,
            zoomScale = displayZoom,
            panOffset = displayPan,
            absoluteScrollPx = startAbsScroll,
            focalX = focalX,
            focalY = focalY
        )
        val resolved = PdfFocalZoomMath.resolveTransformForAnchor(
            metrics = metrics,
            anchor = anchor,
            targetZoomScale = clampedZoom,
            liveFocalX = focalX,
            liveFocalY = focalY
        )

        targetZoom = resolved.zoomScale
        targetPan = resolved.panOffset
        targetAbsoluteScrollPx = resolved.absolutePrimaryScrollPx
        targetPrimaryScrollPosition = resolved.primaryScrollPosition
        primaryScrollDirty = metrics.layoutMode != PdfPageLayoutMode.SINGLE_PAGE

        if (animate) {
            activeGlideAnchor = anchor
            activeGlideFocalX = focalX
            activeGlideFocalY = focalY
        } else {
            activeGlideAnchor = null
            displayZoom = targetZoom
            displayPan = targetPan
            displayAbsoluteScrollPx = targetAbsoluteScrollPx
            displayPrimaryScrollPosition = targetPrimaryScrollPosition
        }
        return snapshot()
    }

    /**
     * Applies a single-finger viewport pan delta directly and clamps cleanly to bounds.
     * Returns the actual consumed `(consumedX, consumedY)` delta so continuous scroll containers
     * can consume any remaining overflow smoothly.
     */
    fun applySingleFingerPan(deltaX: Float, deltaY: Float): Pair<Float, Float> {
        if (isPinchActive) return 0f to 0f
        activeGlideAnchor = null
        primaryScrollDirty = false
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
     * Advances [displayZoom], [displayPan], and [displayPrimaryScrollPosition] one display frame
     * toward their authoritative targets without overshoot or oscillation.
     *
     * When a focal document anchor is active (pinch or focal discrete zoom), every intermediate
     * frame re-evaluates [PdfFocalZoomMath.resolveTransformForAnchor] at `nextZoom` so the anchored
     * point remains mathematically pinned beneath the user's fingers on every single frame.
     *
     * @return `true` if display values changed or still need more frames; `false` when settled.
     */
    fun stepFrame(dtSeconds: Float): Boolean {
        val safeDt = dtSeconds.coerceIn(0.001f, 0.050f)
        val prevZoom = displayZoom
        val prevPan = displayPan
        val prevScroll = displayAbsoluteScrollPx

        val zoomDiff = targetZoom - prevZoom
        val panDiffX = targetPan.x - prevPan.x
        val panDiffY = targetPan.y - prevPan.y
        val scrollDiff = targetAbsoluteScrollPx - prevScroll

        if (abs(zoomDiff) <= ZOOM_SETTLE_EPSILON &&
            abs(panDiffX) <= PAN_SETTLE_EPSILON_PX &&
            abs(panDiffY) <= PAN_SETTLE_EPSILON_PX &&
            abs(scrollDiff) <= PAN_SETTLE_EPSILON_PX
        ) {
            displayZoom = targetZoom
            displayPan = targetPan
            displayAbsoluteScrollPx = targetAbsoluteScrollPx
            displayPrimaryScrollPosition = targetPrimaryScrollPosition
            if (!isPinchActive) {
                activeGlideAnchor = null
            }
            return isPinchActive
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

        val metrics = layoutMetrics
        val glideAnchor = activeGlideAnchor
        if (metrics != null && glideAnchor != null) {
            // Re-evaluate exact focal-preserving pan & scroll at nextZoom so there is zero drift mid-glide!
            val stepTransform = PdfFocalZoomMath.resolveTransformForAnchor(
                metrics = metrics,
                anchor = glideAnchor,
                targetZoomScale = nextZoom,
                liveFocalX = activeGlideFocalX,
                liveFocalY = activeGlideFocalY
            )
            displayZoom = stepTransform.zoomScale
            displayPan = stepTransform.panOffset
            displayAbsoluteScrollPx = stepTransform.absolutePrimaryScrollPx
            displayPrimaryScrollPosition = stepTransform.primaryScrollPosition
            primaryScrollDirty = metrics.layoutMode != PdfPageLayoutMode.SINGLE_PAGE
        } else {
            // Legacy/non-anchored smooth interpolation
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
        }

        val stillMoving = abs(displayZoom - targetZoom) > ZOOM_SETTLE_EPSILON ||
            abs(displayPan.x - targetPan.x) > PAN_SETTLE_EPSILON_PX ||
            abs(displayPan.y - targetPan.y) > PAN_SETTLE_EPSILON_PX ||
            abs(displayAbsoluteScrollPx - targetAbsoluteScrollPx) > PAN_SETTLE_EPSILON_PX

        if (!stillMoving) {
            displayZoom = targetZoom
            displayPan = targetPan
            displayAbsoluteScrollPx = targetAbsoluteScrollPx
            displayPrimaryScrollPosition = targetPrimaryScrollPosition
            if (!isPinchActive) {
                activeGlideAnchor = null
            }
        }
        return stillMoving || isPinchActive
    }

    private fun clampPanForMode(pan: PdfPanOffset, zoom: Float): PdfPanOffset {
        val metrics = layoutMetrics
        if (metrics != null && metrics.pageCount > 0) {
            val bounds = PdfFocalZoomMath.computeCrossAxisPanBounds(
                metrics = metrics,
                zoomScale = zoom,
                focusPageIndex = metrics.currentPageIndex
            )
            return PdfPanOffset(
                x = if (bounds.maxPanX > 0f) pan.x.coerceIn(-bounds.maxPanX, bounds.maxPanX) else 0f,
                y = if (bounds.maxPanY > 0f) pan.y.coerceIn(-bounds.maxPanY, bounds.maxPanY) else 0f
            )
        }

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
