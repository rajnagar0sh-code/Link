package com.example.foliodesk.core.shared.domain.viewer

import kotlin.math.abs

/**
 * Configuration for viewport edge auto-scrolling while dragging a text selection handle.
 */
data class PdfAutoScrollConfig(
    val edgeZonePx: Float = 144f,
    val minVelocityPxPerSec: Float = 120f,
    val maxVelocityPxPerSec: Float = 960f,
    val maxStepPxPerFrame: Float = 32f
)

/**
 * Computed auto-scroll velocity in viewport pixels per second.
 *
 * Sign convention (document scroll direction):
 * - `vxPxPerSec > 0`: reveal content to the RIGHT (pointer near right edge)
 * - `vxPxPerSec < 0`: reveal content to the LEFT (pointer near left edge)
 * - `vyPxPerSec > 0`: reveal content BELOW (pointer near bottom edge)
 * - `vyPxPerSec < 0`: reveal content ABOVE (pointer near top edge)
 */
data class PdfAutoScrollVelocity(
    val vxPxPerSec: Float = 0f,
    val vyPxPerSec: Float = 0f
) {
    val isActive: Boolean
        get() = abs(vxPxPerSec) > 0.1f || abs(vyPxPerSec) > 0.1f

    companion object {
        val Zero = PdfAutoScrollVelocity(0f, 0f)
    }
}

/**
 * Pure Kotlin edge-zone detection and smooth progressive velocity math for text-selection
 * auto-scrolling across all 4 PDF viewer layouts.
 */
object PdfSelectionAutoScrollMath {

    /**
     * Computes progressive auto-scroll velocity from the pointer's viewport-local position.
     *
     * Guarantees:
     * - Zero velocity while pointer is safely inside the interior content area.
     * - Smooth progressive quadratic acceleration as the pointer approaches any of the 4 edges.
     * - Strictly bounded velocity (never exceeds [PdfAutoScrollConfig.maxVelocityPxPerSec]).
     */
    fun computeEdgeVelocity(
        pointerX: Float,
        pointerY: Float,
        viewportWidthPx: Float,
        viewportHeightPx: Float,
        config: PdfAutoScrollConfig
    ): PdfAutoScrollVelocity {
        if (viewportWidthPx <= 1f || viewportHeightPx <= 1f || config.edgeZonePx <= 1f) {
            return PdfAutoScrollVelocity.Zero
        }
        val effectiveZoneX = config.edgeZonePx.coerceAtMost(viewportWidthPx * 0.35f)
        val effectiveZoneY = config.edgeZonePx.coerceAtMost(viewportHeightPx * 0.35f)

        val vx = computeAxisVelocity(
            positionPx = pointerX,
            viewportSpanPx = viewportWidthPx,
            edgeZonePx = effectiveZoneX,
            minVel = config.minVelocityPxPerSec,
            maxVel = config.maxVelocityPxPerSec
        )
        val vy = computeAxisVelocity(
            positionPx = pointerY,
            viewportSpanPx = viewportHeightPx,
            edgeZonePx = effectiveZoneY,
            minVel = config.minVelocityPxPerSec,
            maxVel = config.maxVelocityPxPerSec
        )
        return PdfAutoScrollVelocity(vxPxPerSec = vx, vyPxPerSec = vy)
    }

    /**
     * Converts velocity into a bounded single-frame scroll delta `(scrollDxPx, scrollDyPx)` so
     * frame drops never produce abrupt scroll jumps.
     */
    fun computeFrameDeltaPx(
        velocity: PdfAutoScrollVelocity,
        dtSeconds: Float,
        config: PdfAutoScrollConfig
    ): Pair<Float, Float> {
        if (!velocity.isActive) return 0f to 0f
        val safeDt = dtSeconds.coerceIn(0.001f, 0.050f)
        val maxStep = config.maxStepPxPerFrame.coerceAtLeast(1f)
        val dx = (velocity.vxPxPerSec * safeDt).coerceIn(-maxStep, maxStep)
        val dy = (velocity.vyPxPerSec * safeDt).coerceIn(-maxStep, maxStep)
        return dx to dy
    }

    private fun computeAxisVelocity(
        positionPx: Float,
        viewportSpanPx: Float,
        edgeZonePx: Float,
        minVel: Float,
        maxVel: Float
    ): Float {
        if (edgeZonePx <= 1f) return 0f
        val safeMin = minVel.coerceAtLeast(0f)
        val safeMax = maxVel.coerceAtLeast(safeMin)

        return when {
            positionPx < edgeZonePx -> {
                val proximity = ((edgeZonePx - positionPx) / edgeZonePx).coerceIn(0f, 1f)
                val speed = safeMin + (safeMax - safeMin) * (proximity * proximity)
                -speed
            }

            positionPx > viewportSpanPx - edgeZonePx -> {
                val proximity = ((positionPx - (viewportSpanPx - edgeZonePx)) / edgeZonePx).coerceIn(0f, 1f)
                val speed = safeMin + (safeMax - safeMin) * (proximity * proximity)
                speed
            }

            else -> 0f
        }
    }
}
