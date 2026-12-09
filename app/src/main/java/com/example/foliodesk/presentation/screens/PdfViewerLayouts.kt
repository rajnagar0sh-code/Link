package com.example.foliodesk.presentation.screens

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.PointerEventPass
import androidx.compose.ui.input.pointer.PointerId
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.delay
import com.example.R
import com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode
import com.example.foliodesk.core.shared.domain.viewer.PdfAutoScrollConfig
import com.example.foliodesk.core.shared.domain.viewer.PdfDisplayedContentRect
import com.example.foliodesk.core.shared.domain.viewer.PdfPageCoordinateMapper
import com.example.foliodesk.core.shared.domain.viewer.PdfPageGeometry
import com.example.foliodesk.core.shared.domain.viewer.PdfPageLayoutMath
import com.example.foliodesk.core.shared.domain.viewer.PdfPageScrubberMath
import com.example.foliodesk.core.shared.domain.viewer.PdfPrimaryScrollPosition
import com.example.foliodesk.core.shared.domain.viewer.PdfSelectionAutoScrollMath
import com.example.foliodesk.core.shared.domain.viewer.PdfTextSelectionState
import com.example.foliodesk.core.shared.domain.viewer.PdfViewportCalculator
import com.example.foliodesk.core.shared.domain.viewer.VisiblePageAxisSpan
import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import com.example.foliodesk.platform.android.pdf.PdfRenderedPage
import com.example.foliodesk.platform.android.pdf.PdfRenderedTile
import com.example.foliodesk.presentation.state.PdfScrubberPreviewState
import com.example.foliodesk.presentation.state.PdfViewerUiState
import com.example.foliodesk.presentation.theme.FolioTheme
import kotlinx.coroutines.flow.distinctUntilChanged
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * Live pointer drag state for an active text-selection handle, driving edge auto-scrolling and
 * crossover-safe endpoint updates even while the finger rests near a viewport edge.
 */
private data class ActiveSelectionHandleDrag(
    val isStartHandle: Boolean,
    val pageIndex: Int,
    val fixedAnchorUnitIndex: Int,
    val pointerViewportX: Float,
    val pointerViewportY: Float
)

/**
 * Bridges layout-specific scrolling (`LazyColumn.scrollBy`, `LazyRow.scrollBy`, or cross-axis /
 * single-page pan coordinator) into the unified viewport-level selection auto-scroll loop.
 */
private class ViewportAutoScrollExecutorHolder {
    @Volatile
    var execute: suspend (scrollDxPx: Float, scrollDyPx: Float) -> Pair<Float, Float> = { _, _ -> 0f to 0f }
}

/**
 * Exposes the exact live LazyList primary-axis scroll state (`firstVisibleItemIndex`,
 * `firstVisibleItemScrollOffset`) to the authoritative gesture coordinator the instant a pinch
 * or double-tap begins.
 */
private class ViewportPrimaryScrollHolder {
    @Volatile
    var readPosition: () -> PdfPrimaryScrollPosition = { PdfPrimaryScrollPosition() }
}

/**
 * Bridges live continuous `LazyListState` scrubbing (Continuous Vertical, Two-Page Spread,
 * Continuous Horizontal) into FolioDesk's interactive edge scrubber so dragging immediately
 * scrolls actual pages and returns the live target page index for the floating thumbnail preview.
 */
private class ViewportScrubberBridge {
    @Volatile
    var scrollToFraction: (Float) -> Int = { 0 }
}

/**
 * Authoritative PDF viewer viewport stage supporting all 4 page layouts:
 * - [PdfPageLayoutMode.CONTINUOUS_VERTICAL] (default, Google Drive style)
 * - [PdfPageLayoutMode.SINGLE_PAGE]
 * - [PdfPageLayoutMode.TWO_PAGE_SPREAD]
 * - [PdfPageLayoutMode.CONTINUOUS_HORIZONTAL]
 *
 * Phase 2.6 guarantees:
 * - Single aspect-ratio-safe page sizing invariant (`measuredWidth / measuredHeight == aspectRatio`)
 *   enforced via `requiredSize` inside unconstrained cross-axis slots so no layout ever stretches
 *   or squishes pages at any zoom level (0.5x–8.0x).
 * - Single authoritative viewport-local gesture coordinator for pinch, pan, double-tap, long-press,
 *   and handle dragging with progressive 4-edge auto-scrolling across all 4 layouts.
 * - Responsive, width-constrained contextual selection action bar with intelligent top/bottom
 *   docking so it never clips or covers viewer controls or active selection handles.
 */
@Composable
fun PdfPageCanvasStage(
    state: PdfViewerUiState.Ready,
    onViewportSizeChanged: (Float, Float) -> Unit,
    onViewportMetricsChanged: ((Float, Float, Float) -> Unit)? = null,
    onPrimaryScrollPositionChanged: (Int, Int) -> Unit = { _, _ -> },
    onBeginPinch: (Long, Float, Float, Long, Float, Float) -> Unit,
    onUpdatePinch: (Long, Float, Float, Long, Float, Float) -> Unit,
    onEndPinch: () -> Unit,
    onStepZoomFrame: (Float) -> Boolean,
    onSingleFingerPan: (Float, Float) -> Pair<Float, Float>,
    onDoubleTap: (Float, Float) -> Unit,
    onLongPressSelectWord: (pageIndex: Int, normX: Float, normY: Float) -> Boolean,
    onDragSelectionHandle: (isStartHandle: Boolean, pageIndex: Int, normX: Float, normY: Float, fixedAnchorUnitIndex: Int?) -> Unit,
    onTapOutsideText: () -> Unit,
    onVisiblePagesChanged: (visiblePages: Set<Int>, dominantPage: Int?) -> Unit,
    onVisiblePageRectsUpdated: (Map<Int, OcrBoundingBox>) -> Unit = {},
    onCopySelection: () -> Unit,
    onSelectAllSelection: () -> Unit,
    onSearchSelection: () -> Unit,
    onShareSelection: () -> Unit,
    onClearSelection: () -> Unit,
    onPreviewsCommitted: (Set<Bitmap>) -> Unit,
    onTilesCommitted: (Set<Bitmap>) -> Unit,
    onRetryPageRender: (Int) -> Unit = {},
    isExternalPageScrubbing: Boolean = false,
    externalActivePageOverlayIndex: Int? = null,
    scrubberPreviewState: PdfScrubberPreviewState = PdfScrubberPreviewState(),
    onScrubberDragStart: (Int) -> Unit = {},
    onScrubberDragPageChanged: (Int) -> Unit = {},
    onScrubberDragEnd: () -> Unit = {},
    onCanvasRecomposedForTesting: (() -> Unit)? = null
) {
    if (onCanvasRecomposedForTesting != null) {
        SideEffect { onCanvasRecomposedForTesting() }
    }
    val density = LocalDensity.current
    val handleHitRadiusPx = with(density) { 28.dp.toPx() } // 56dp diameter (>= 48dp accessibility minimum)
    val autoScrollConfig = remember(density) {
        PdfAutoScrollConfig(
            edgeZonePx = with(density) { 48.dp.toPx() }, // 48dp configurable edge zone (within 40–56dp)
            minVelocityPxPerSec = with(density) { 64.dp.toPx() },
            maxVelocityPxPerSec = with(density) { 460.dp.toPx() },
            maxStepPxPerFrame = with(density) { 18.dp.toPx() }
        )
    }

    // Smooth frame-driven interpolation loop advancing displayZoom/displayPan cleanly toward target
    val needsFrameLoop = state.isPinchActive ||
        abs(state.displayZoomScale - state.zoomScale) > 0.001f ||
        abs(state.displayPanOffset.x - state.panOffset.x) > 0.5f ||
        abs(state.displayPanOffset.y - state.panOffset.y) > 0.5f

    val currentStepFrame by rememberUpdatedState(onStepZoomFrame)
    LaunchedEffect(needsFrameLoop, state.zoomScale, state.panOffset, state.isPinchActive) {
        if (!needsFrameLoop) return@LaunchedEffect
        var lastNanos = 0L
        while (true) {
            val stillMoving = withFrameNanos { frameNanos ->
                val dt = if (lastNanos == 0L) {
                    1f / 60f
                } else {
                    ((frameNanos - lastNanos) / 1_000_000_000f).coerceIn(0.001f, 0.050f)
                }
                lastNanos = frameNanos
                currentStepFrame(dt)
            }
            if (!stillMoving) break
        }
    }

    // Safely retire displaced preview and tile bitmaps strictly after Compose commits replacements
    DisposableEffect(state.pagePreviews, state.renderedBitmap) {
        val activeBitmaps = HashSet<Bitmap>()
        state.renderedBitmap?.let { if (!it.isRecycled) activeBitmaps.add(it) }
        state.pagePreviews.values.forEach { if (!it.bitmap.isRecycled) activeBitmaps.add(it.bitmap) }
        onPreviewsCommitted(activeBitmaps)
        onDispose {}
    }
    DisposableEffect(state.visibleTiles, state.pageTiles) {
        val activeTileBitmaps = HashSet<Bitmap>()
        state.visibleTiles.forEach { if (!it.bitmap.isRecycled) activeTileBitmaps.add(it.bitmap) }
        state.pageTiles.values.flatten().forEach { if (!it.bitmap.isRecycled) activeTileBitmaps.add(it.bitmap) }
        onTilesCommitted(activeTileBitmaps)
        onDispose {}
    }

    // Live viewport-local bounding rects for every currently composed PDF page surface
    val pageRectsInViewport = remember(state.uriReference) { ConcurrentHashMap<Int, Rect>() }
    var viewportRootCoords by remember { mutableStateOf<LayoutCoordinates?>(null) }
    var activeSelectionDrag by remember(state.uriReference) { mutableStateOf<ActiveSelectionHandleDrag?>(null) }
    val autoScrollExecutorHolder = remember(state.uriReference) { ViewportAutoScrollExecutorHolder() }
    val primaryScrollHolder = remember(state.uriReference) { ViewportPrimaryScrollHolder() }
    val scrubberBridge = remember(state.uriReference, state.pageLayoutMode) { ViewportScrubberBridge() }

    val currentState by rememberUpdatedState(state)
    val currentOnPrimaryScrollChanged by rememberUpdatedState(onPrimaryScrollPositionChanged)
    val currentOnBeginPinch by rememberUpdatedState(onBeginPinch)
    val currentOnUpdatePinch by rememberUpdatedState(onUpdatePinch)
    val currentOnEndPinch by rememberUpdatedState(onEndPinch)
    val currentOnSingleFingerPan by rememberUpdatedState(onSingleFingerPan)
    val currentOnDoubleTap by rememberUpdatedState(onDoubleTap)
    val currentOnLongPressWord by rememberUpdatedState(onLongPressSelectWord)
    val currentOnDragHandle by rememberUpdatedState(onDragSelectionHandle)
    val currentOnTapOutside by rememberUpdatedState(onTapOutsideText)
    val currentOnVisiblePageRectsUpdated by rememberUpdatedState(onVisiblePageRectsUpdated)
    val currentOnScrubberDragStart by rememberUpdatedState(onScrubberDragStart)
    val currentOnScrubberDragPageChanged by rememberUpdatedState(onScrubberDragPageChanged)
    val currentOnScrubberDragEnd by rememberUpdatedState(onScrubberDragEnd)

    var isListScrolling by remember(state.uriReference, state.pageLayoutMode) { mutableStateOf(false) }
    var isScrubberDragging by remember(state.uriReference, state.pageLayoutMode) { mutableStateOf(false) }
    var scrubberThumbFraction by remember(state.uriReference, state.pageLayoutMode) { mutableStateOf(0f) }
    var isLivePageIndicatorVisible by remember(state.uriReference) { mutableStateOf(false) }
    var lastIndicatorPageIndex by remember(state.uriReference) { mutableStateOf(state.currentPageIndex) }

    LaunchedEffect(
        isListScrolling,
        isExternalPageScrubbing,
        state.currentPageIndex,
        state.pageCount
    ) {
        if (state.pageCount <= 1) {
            isLivePageIndicatorVisible = false
            return@LaunchedEffect
        }
        val pageChanged = state.currentPageIndex != lastIndicatorPageIndex
        if (pageChanged) {
            lastIndicatorPageIndex = state.currentPageIndex
        }
        if (isListScrolling || isExternalPageScrubbing) {
            isLivePageIndicatorVisible = true
        } else if (pageChanged || isLivePageIndicatorVisible) {
            isLivePageIndicatorVisible = true
            delay(LIVE_PAGE_INDICATOR_HIDE_DELAY_MS)
            isLivePageIndicatorVisible = false
        }
    }

    // Immediately stop any active auto-scroll if selection is cleared, layout changes, or document changes
    LaunchedEffect(state.textSelection == null, state.pageLayoutMode, state.uriReference) {
        if (state.textSelection == null) {
            activeSelectionDrag = null
        }
    }

    // Smooth frame-driven 4-edge selection auto-scroll loop across all 4 layouts
    val isHandleDragActive = activeSelectionDrag != null
    LaunchedEffect(isHandleDragActive, state.pageLayoutMode, state.uriReference) {
        if (!isHandleDragActive) return@LaunchedEffect
        var lastNanos = 0L
        while (true) {
            if (activeSelectionDrag == null) break
            val dt = withFrameNanos { frameNanos ->
                val step = if (lastNanos == 0L) {
                    1f / 60f
                } else {
                    ((frameNanos - lastNanos) / 1_000_000_000f).coerceIn(0.001f, 0.050f)
                }
                lastNanos = frameNanos
                step
            }
            val liveDrag = activeSelectionDrag ?: break
            val liveState = currentState
            val activeSel = liveState.textSelection ?: break
            if (liveState.isPinchActive || activeSel.pageIndex != liveDrag.pageIndex) {
                activeSelectionDrag = null
                break
            }

            val velocity = PdfSelectionAutoScrollMath.computeEdgeVelocity(
                pointerX = liveDrag.pointerViewportX,
                pointerY = liveDrag.pointerViewportY,
                viewportWidthPx = liveState.viewportWidthPx,
                viewportHeightPx = liveState.viewportHeightPx,
                config = autoScrollConfig
            )
            if (!velocity.isActive) {
                continue
            }

            val (scrollDx, scrollDy) = PdfSelectionAutoScrollMath.computeFrameDeltaPx(
                velocity = velocity,
                dtSeconds = dt,
                config = autoScrollConfig
            )
            val (scrolledX, scrolledY) = autoScrollExecutorHolder.execute(scrollDx, scrollDy)
            if (abs(scrolledX) > 0.1f || abs(scrolledY) > 0.1f) {
                val rawRect = pageRectsInViewport[activeSel.pageIndex]
                if (rawRect != null && rawRect.width > 1f && rawRect.height > 1f) {
                    val shiftedLeft = rawRect.left - scrolledX
                    val shiftedTop = rawRect.top - scrolledY
                    val normX = ((liveDrag.pointerViewportX - shiftedLeft) / rawRect.width).coerceIn(0f, 1f)
                    val normY = ((liveDrag.pointerViewportY - shiftedTop) / rawRect.height).coerceIn(0f, 1f)
                    currentOnDragHandle(
                        liveDrag.isStartHandle,
                        activeSel.pageIndex,
                        normX,
                        normY,
                        liveDrag.fixedAnchorUnitIndex
                    )
                }
            }
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .onGloballyPositioned { coords ->
                    viewportRootCoords = coords
                }
                .onSizeChanged { size ->
                    if (size.width > 0 && size.height > 0) {
                        if (onViewportMetricsChanged != null) {
                            onViewportMetricsChanged(size.width.toFloat(), size.height.toFloat(), density.density)
                        } else {
                            onViewportSizeChanged(size.width.toFloat(), size.height.toFloat())
                        }
                    }
                }
                // SINGLE AUTHORITATIVE GESTURE COORDINATOR in stable viewport-local coordinates
                .pointerInput(state.uriReference) {
                    val touchSlop = viewConfiguration.touchSlop
                    val longPressTimeoutMs = viewConfiguration.longPressTimeoutMillis
                    val doubleTapTimeoutMs = viewConfiguration.doubleTapTimeoutMillis
                    val doubleTapSlopPx = touchSlop * 4f

                    var lastTapTimeMs = 0L
                    var lastTapPos = Offset.Zero

                    awaitEachGesture {
                        try {
                            val firstDown = awaitFirstDown(requireUnconsumed = false, pass = PointerEventPass.Initial)
                            val downPos = firstDown.position
                            val downTimeMs = firstDown.uptimeMillis

                            // Check if pointer grabbed an active start/end selection handle first
                            val activeSel = currentState.textSelection
                            var draggingHandle: SelectionHandleHit? = if (activeSel != null) {
                                val pageRect = pageRectsInViewport[activeSel.pageIndex]
                                if (pageRect != null) {
                                    hitTestSelectionHandleInViewport(
                                        selection = activeSel,
                                        pageRectInViewport = pageRect,
                                        touchX = downPos.x,
                                        touchY = downPos.y,
                                        hitRadiusPx = handleHitRadiusPx
                                    )
                                } else {
                                    null
                                }
                            } else {
                                null
                            }

                            var fixedAnchorUnitIndex: Int? = if (draggingHandle != null && activeSel != null) {
                                if (draggingHandle == SelectionHandleHit.START) {
                                    activeSel.range.endUnitIndex
                                } else {
                                    activeSel.range.startUnitIndex
                                }
                            } else {
                                null
                            }

                            var pinchActive = false
                            var pinchIdA: PointerId? = null
                            var pinchIdB: PointerId? = null
                            var singleFingerPanning = false
                            var longPressTriggered = false
                            var movedBeyondSlop = false
                            var lastSinglePos = downPos

                            if (draggingHandle != null && activeSel != null && fixedAnchorUnitIndex != null) {
                                firstDown.consume()
                                activeSelectionDrag = ActiveSelectionHandleDrag(
                                    isStartHandle = draggingHandle == SelectionHandleHit.START,
                                    pageIndex = activeSel.pageIndex,
                                    fixedAnchorUnitIndex = fixedAnchorUnitIndex,
                                    pointerViewportX = downPos.x,
                                    pointerViewportY = downPos.y
                                )
                            }

                            while (true) {
                                val event = awaitPointerEvent(pass = PointerEventPass.Initial)
                                val pressed = event.changes.filter { it.pressed }

                                // 1. MULTI-TOUCH PINCH ALWAYS WINS (works over text, handles, blank space, highlights)
                                if (pressed.size >= 2) {
                                    draggingHandle = null
                                    fixedAnchorUnitIndex = null
                                    activeSelectionDrag = null
                                    singleFingerPanning = false
                                    movedBeyondSlop = true
                                    val p0 = pressed[0]
                                    val p1 = pressed[1]
                                    if (!pinchActive || pinchIdA != p0.id || pinchIdB != p1.id) {
                                        pinchActive = true
                                        pinchIdA = p0.id
                                        pinchIdB = p1.id
                                        val liveScroll = primaryScrollHolder.readPosition()
                                        currentOnPrimaryScrollChanged(
                                            liveScroll.firstVisibleItemIndex,
                                            liveScroll.firstVisibleItemScrollOffsetPx
                                        )
                                        currentOnBeginPinch(
                                            p0.id.value, p0.position.x, p0.position.y,
                                            p1.id.value, p1.position.x, p1.position.y
                                        )
                                    } else {
                                        currentOnUpdatePinch(
                                            p0.id.value, p0.position.x, p0.position.y,
                                            p1.id.value, p1.position.x, p1.position.y
                                        )
                                    }
                                    event.changes.forEach { it.consume() }
                                    continue
                                }

                                // Finish pinch cleanly when dropping below 2 pointers
                                if (pinchActive) {
                                    currentOnEndPinch()
                                    pinchActive = false
                                    pinchIdA = null
                                    pinchIdB = null
                                    if (pressed.isEmpty()) break
                                    lastSinglePos = pressed.first().position
                                    event.changes.forEach { it.consume() }
                                    continue
                                }

                                if (pressed.isEmpty()) {
                                    // Gesture ended (finger lifted) -> stop auto-scroll immediately
                                    activeSelectionDrag = null
                                    if (!movedBeyondSlop && !longPressTriggered && draggingHandle == null) {
                                        val nowMs = event.changes.firstOrNull()?.uptimeMillis ?: (downTimeMs + 10L)
                                        val heldMs = nowMs - downTimeMs
                                        if (heldMs >= longPressTimeoutMs) {
                                            val hit = hitTestPageNormalizedPoint(pageRectsInViewport, downPos)
                                            if (hit != null) {
                                                currentOnLongPressWord(hit.first, hit.second, hit.third)
                                            }
                                        } else {
                                            val isDoubleTap = (nowMs - lastTapTimeMs) <= doubleTapTimeoutMs &&
                                                hypot(downPos.x - lastTapPos.x, downPos.y - lastTapPos.y) <= doubleTapSlopPx
                                            if (isDoubleTap) {
                                                lastTapTimeMs = 0L
                                                val liveScroll = primaryScrollHolder.readPosition()
                                                currentOnPrimaryScrollChanged(
                                                    liveScroll.firstVisibleItemIndex,
                                                    liveScroll.firstVisibleItemScrollOffsetPx
                                                )
                                                currentOnDoubleTap(downPos.x, downPos.y)
                                            } else {
                                                lastTapTimeMs = nowMs
                                                lastTapPos = downPos
                                                if (currentState.textSelection != null) {
                                                    // Tap clears active selection unless tapping a handle
                                                    currentOnTapOutside()
                                                }
                                            }
                                        }
                                    }
                                    break
                                }

                                val change = pressed.first()
                                val currentPos = change.position
                                val totalDist = hypot(currentPos.x - downPos.x, currentPos.y - downPos.y)

                                // 2. Active Selection Handle Dragging (+ live edge auto-scroll tracking)
                                if (draggingHandle != null) {
                                    val sel = currentState.textSelection
                                    val pageRect = sel?.let { pageRectsInViewport[it.pageIndex] }
                                    if (sel != null) {
                                        val anchorIdx = fixedAnchorUnitIndex ?: if (draggingHandle == SelectionHandleHit.START) {
                                            sel.range.endUnitIndex
                                        } else {
                                            sel.range.startUnitIndex
                                        }
                                        fixedAnchorUnitIndex = anchorIdx
                                        activeSelectionDrag = ActiveSelectionHandleDrag(
                                            isStartHandle = draggingHandle == SelectionHandleHit.START,
                                            pageIndex = sel.pageIndex,
                                            fixedAnchorUnitIndex = anchorIdx,
                                            pointerViewportX = currentPos.x,
                                            pointerViewportY = currentPos.y
                                        )
                                        if (pageRect != null && pageRect.width > 1f && pageRect.height > 1f) {
                                            val normX = ((currentPos.x - pageRect.left) / pageRect.width).coerceIn(0f, 1f)
                                            val normY = ((currentPos.y - pageRect.top) / pageRect.height).coerceIn(0f, 1f)
                                            currentOnDragHandle(
                                                draggingHandle == SelectionHandleHit.START,
                                                sel.pageIndex,
                                                normX,
                                                normY,
                                                anchorIdx
                                            )
                                        }
                                    } else {
                                        activeSelectionDrag = null
                                    }
                                    change.consume()
                                    lastSinglePos = currentPos
                                    continue
                                }

                                // 3. Long-Press Trigger while finger is held steady over text
                                if (!movedBeyondSlop && !longPressTriggered &&
                                    (change.uptimeMillis - downTimeMs) >= longPressTimeoutMs
                                ) {
                                    val hit = hitTestPageNormalizedPoint(pageRectsInViewport, currentPos)
                                    if (hit != null && currentOnLongPressWord(hit.first, hit.second, hit.third)) {
                                        longPressTriggered = true
                                        val newSel = currentState.textSelection
                                        if (newSel != null) {
                                            fixedAnchorUnitIndex = newSel.range.startUnitIndex
                                            activeSelectionDrag = ActiveSelectionHandleDrag(
                                                isStartHandle = false,
                                                pageIndex = newSel.pageIndex,
                                                fixedAnchorUnitIndex = newSel.range.startUnitIndex,
                                                pointerViewportX = currentPos.x,
                                                pointerViewportY = currentPos.y
                                            )
                                        }
                                        change.consume()
                                        lastSinglePos = currentPos
                                        continue
                                    }
                                }

                                if (longPressTriggered) {
                                    // After long-press activates selection, dragging adjusts end handle + auto-scrolls edges
                                    val sel = currentState.textSelection
                                    val pageRect = sel?.let { pageRectsInViewport[it.pageIndex] }
                                    if (sel != null) {
                                        val anchorIdx = fixedAnchorUnitIndex ?: sel.range.startUnitIndex
                                        fixedAnchorUnitIndex = anchorIdx
                                        activeSelectionDrag = ActiveSelectionHandleDrag(
                                            isStartHandle = false,
                                            pageIndex = sel.pageIndex,
                                            fixedAnchorUnitIndex = anchorIdx,
                                            pointerViewportX = currentPos.x,
                                            pointerViewportY = currentPos.y
                                        )
                                        if (pageRect != null && pageRect.width > 1f && pageRect.height > 1f) {
                                            val normX = ((currentPos.x - pageRect.left) / pageRect.width).coerceIn(0f, 1f)
                                            val normY = ((currentPos.y - pageRect.top) / pageRect.height).coerceIn(0f, 1f)
                                            currentOnDragHandle(false, sel.pageIndex, normX, normY, anchorIdx)
                                        }
                                    } else {
                                        activeSelectionDrag = null
                                    }
                                    change.consume()
                                    lastSinglePos = currentPos
                                    continue
                                }

                                // 4. Single-Finger Panning when zoomed > 1x (never traps cross-page scroll in continuous layouts)
                                if (totalDist > touchSlop) {
                                    movedBeyondSlop = true
                                    val dx = currentPos.x - lastSinglePos.x
                                    val dy = currentPos.y - lastSinglePos.y
                                    val layoutMode = currentState.pageLayoutMode
                                    val isZoomed = currentState.displayZoomScale > 1.02f

                                    if (isZoomed) {
                                        when (layoutMode) {
                                            PdfPageLayoutMode.SINGLE_PAGE -> {
                                                singleFingerPanning = true
                                                currentOnSingleFingerPan(dx, dy)
                                                change.consume()
                                            }

                                            PdfPageLayoutMode.CONTINUOUS_VERTICAL,
                                            PdfPageLayoutMode.TWO_PAGE_SPREAD -> {
                                                // Consume horizontal pan across zoomed width, letting vertical
                                                // scroll flow effortlessly to LazyColumn across pages
                                                if (abs(dx) > abs(dy) * 0.75f || singleFingerPanning) {
                                                    val (consumedX, _) = currentOnSingleFingerPan(dx, 0f)
                                                    if (abs(consumedX) > 0.25f) {
                                                        singleFingerPanning = true
                                                        change.consume()
                                                    } else {
                                                        singleFingerPanning = false
                                                    }
                                                }
                                            }

                                            PdfPageLayoutMode.CONTINUOUS_HORIZONTAL -> {
                                                // Consume vertical pan across zoomed height, letting horizontal
                                                // scroll flow effortlessly to LazyRow across pages
                                                if (abs(dy) > abs(dx) * 0.75f || singleFingerPanning) {
                                                    val (_, consumedY) = currentOnSingleFingerPan(0f, dy)
                                                    if (abs(consumedY) > 0.25f) {
                                                        singleFingerPanning = true
                                                        change.consume()
                                                    } else {
                                                        singleFingerPanning = false
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                                lastSinglePos = currentPos
                            }
                        } finally {
                            // Guaranteed stop on release, gesture cancellation, or scope exit
                            activeSelectionDrag = null
                        }
                    }
                }
                .testTag("viewer_canvas_stage"),
            contentAlignment = Alignment.Center
        ) {
            val availableWidthPx = with(density) { maxWidth.toPx().coerceAtLeast(1f) }
            val availableHeightPx = with(density) { maxHeight.toPx().coerceAtLeast(1f) }

            val registerPageRect: (Int, LayoutCoordinates) -> Unit = { pageIdx, coords ->
                val root = viewportRootCoords
                if (root != null && root.isAttached && coords.isAttached) {
                    val rect = root.localBoundingBoxOf(coords, clipBounds = false)
                    pageRectsInViewport[pageIdx] = rect
                    if (currentState.pageLayoutMode != PdfPageLayoutMode.SINGLE_PAGE &&
                        rect.width > 1f && rect.height > 1f
                    ) {
                        val visibleNormalized = buildVisibleNormalizedRectsMap(
                            pageRects = pageRectsInViewport,
                            viewportWidthPx = availableWidthPx,
                            viewportHeightPx = availableHeightPx
                        )
                        currentOnVisiblePageRectsUpdated(visibleNormalized)
                    }
                }
            }
            val unregisterPageRect: (Int) -> Unit = { pageIdx ->
                pageRectsInViewport.remove(pageIdx)
            }

            when (state.pageLayoutMode) {
                PdfPageLayoutMode.SINGLE_PAGE -> {
                    SinglePagePdfStage(
                        state = state,
                        availableWidthPx = availableWidthPx,
                        availableHeightPx = availableHeightPx,
                        onSingleFingerPan = onSingleFingerPan,
                        autoScrollExecutorHolder = autoScrollExecutorHolder,
                        onPagePositioned = registerPageRect,
                        onPageDisposed = unregisterPageRect,
                        onRetryPageRender = onRetryPageRender
                    )
                }

                PdfPageLayoutMode.CONTINUOUS_VERTICAL -> {
                    ContinuousVerticalPdfStage(
                        state = state,
                        availableWidthPx = availableWidthPx,
                        availableHeightPx = availableHeightPx,
                        onSingleFingerPan = onSingleFingerPan,
                        autoScrollExecutorHolder = autoScrollExecutorHolder,
                        primaryScrollHolder = primaryScrollHolder,
                        scrubberBridge = scrubberBridge,
                        onScrubberFractionUpdated = { frac ->
                            if (!isScrubberDragging) scrubberThumbFraction = frac
                        },
                        onPrimaryScrollPositionChanged = onPrimaryScrollPositionChanged,
                        onVisiblePagesChanged = onVisiblePagesChanged,
                        onScrollInProgressChanged = { scrolling -> isListScrolling = scrolling },
                        onPagePositioned = registerPageRect,
                        onPageDisposed = unregisterPageRect,
                        onRetryPageRender = onRetryPageRender
                    )
                }

                PdfPageLayoutMode.TWO_PAGE_SPREAD -> {
                    TwoPageSpreadPdfStage(
                        state = state,
                        availableWidthPx = availableWidthPx,
                        availableHeightPx = availableHeightPx,
                        onSingleFingerPan = onSingleFingerPan,
                        autoScrollExecutorHolder = autoScrollExecutorHolder,
                        primaryScrollHolder = primaryScrollHolder,
                        scrubberBridge = scrubberBridge,
                        onScrubberFractionUpdated = { frac ->
                            if (!isScrubberDragging) scrubberThumbFraction = frac
                        },
                        onPrimaryScrollPositionChanged = onPrimaryScrollPositionChanged,
                        onVisiblePagesChanged = onVisiblePagesChanged,
                        onScrollInProgressChanged = { scrolling -> isListScrolling = scrolling },
                        onPagePositioned = registerPageRect,
                        onPageDisposed = unregisterPageRect,
                        onRetryPageRender = onRetryPageRender
                    )
                }

                PdfPageLayoutMode.CONTINUOUS_HORIZONTAL -> {
                    ContinuousHorizontalPdfStage(
                        state = state,
                        availableWidthPx = availableWidthPx,
                        availableHeightPx = availableHeightPx,
                        onSingleFingerPan = onSingleFingerPan,
                        autoScrollExecutorHolder = autoScrollExecutorHolder,
                        primaryScrollHolder = primaryScrollHolder,
                        scrubberBridge = scrubberBridge,
                        onScrubberFractionUpdated = { frac ->
                            if (!isScrubberDragging) scrubberThumbFraction = frac
                        },
                        onPrimaryScrollPositionChanged = onPrimaryScrollPositionChanged,
                        onVisiblePagesChanged = onVisiblePagesChanged,
                        onScrollInProgressChanged = { scrolling -> isListScrolling = scrolling },
                        onPagePositioned = registerPageRect,
                        onPageDisposed = unregisterPageRect,
                        onRetryPageRender = onRetryPageRender
                    )
                }
            }

            // Full loading pill only when initial page preview is not ready yet
            if (state.isRenderingPage && state.renderedBitmap == null && state.pagePreviews.isEmpty()) {
                Surface(
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.90f),
                    shape = MaterialTheme.shapes.medium,
                    shadowElevation = 2.dp
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = FolioTheme.extended.accentCopper
                        )
                        Text(
                            text = "Rendering page ${state.currentPageIndex + 1}…",
                            style = MaterialTheme.typography.labelMedium
                        )
                    }
                }
            }

            // Subtle corner sharpening pill during background high-res tile updates (never blanks page)
            if ((state.isRenderingHighRes || state.isRenderingTiles) &&
                (state.renderedBitmap != null || state.pagePreviews.isNotEmpty())
            ) {
                Surface(
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.88f),
                    shape = MaterialTheme.shapes.small,
                    border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(12.dp)
                        .testTag("viewer_highres_indicator")
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(12.dp),
                            strokeWidth = 1.8.dp,
                            color = FolioTheme.extended.accentCopper
                        )
                        Text(
                            text = "Sharpening…",
                            style = MaterialTheme.typography.labelSmall
                        )
                    }
                }
            }
        }

        // Responsive contextual selection action bar — intelligently docks at top or bottom so it
        // never covers top toolbar controls, bottom deck, or active selection handles
        val activeSelection = state.textSelection
        val hasActiveSelection = activeSelection != null && activeSelection.isNonEmpty
        val dockSelectionBarAtBottom = if (hasActiveSelection) {
            val topClearanceThresholdPx = with(density) { 80.dp.toPx() }
            shouldDockSelectionBarAtBottom(
                selection = activeSelection,
                pageRectInViewport = pageRectsInViewport[activeSelection.pageIndex],
                viewportHeightPx = state.viewportHeightPx,
                barClearancePx = topClearanceThresholdPx
            )
        } else {
            false
        }

        // Live floating current-page indicator pill while scrolling or scrubbing slider.
        // Strictly non-interactive so touch, zoom, scroll, and text selection pass through unobstructed.
        val indicatorPageIdx = if (isExternalPageScrubbing && externalActivePageOverlayIndex != null) {
            externalActivePageOverlayIndex.coerceIn(0, (state.pageCount - 1).coerceAtLeast(0))
        } else {
            state.currentPageIndex.coerceIn(0, (state.pageCount - 1).coerceAtLeast(0))
        }
        val indicatorAlignment = if (hasActiveSelection && !dockSelectionBarAtBottom) {
            Alignment.BottomCenter
        } else {
            Alignment.TopCenter
        }
        AnimatedVisibility(
            visible = isLivePageIndicatorVisible && !isScrubberDragging && !scrubberPreviewState.isDragging && state.pageCount > 1,
            enter = fadeIn(animationSpec = tween(durationMillis = 120)),
            exit = fadeOut(animationSpec = tween(durationMillis = 220)),
            modifier = Modifier
                .align(indicatorAlignment)
                .padding(
                    top = if (indicatorAlignment == Alignment.TopCenter) 12.dp else 0.dp,
                    bottom = if (indicatorAlignment == Alignment.BottomCenter) 14.dp else 0.dp
                )
        ) {
            val pillLabel = "Page ${indicatorPageIdx + 1} / ${state.pageCount}"
            Surface(
                shape = RoundedCornerShape(percent = 50),
                color = MaterialTheme.colorScheme.inverseSurface.copy(alpha = 0.90f),
                contentColor = MaterialTheme.colorScheme.inverseOnSurface,
                shadowElevation = 4.dp,
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.35f)),
                modifier = Modifier
                    .semantics(mergeDescendants = true) {
                        contentDescription = "Page ${indicatorPageIdx + 1} of ${state.pageCount}"
                    }
                    .testTag("viewer_live_page_indicator")
            ) {
                Text(
                    text = pillLabel,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                )
            }
        }

        if (state.pageCount > 1) {
            when (state.pageLayoutMode) {
                PdfPageLayoutMode.CONTINUOUS_VERTICAL,
                PdfPageLayoutMode.TWO_PAGE_SPREAD -> {
                    PdfVerticalPageScrubber(
                        pageCount = state.pageCount,
                        currentPageIndex = state.currentPageIndex,
                        thumbFraction = scrubberThumbFraction,
                        isListScrolling = isListScrolling,
                        previewState = scrubberPreviewState,
                        onScrubStart = { fraction ->
                            isScrubberDragging = true
                            scrubberThumbFraction = fraction
                            val pageIdx = scrubberBridge.scrollToFraction(fraction)
                            currentOnScrubberDragStart(pageIdx)
                        },
                        onScrubMove = { fraction ->
                            scrubberThumbFraction = fraction
                            val pageIdx = scrubberBridge.scrollToFraction(fraction)
                            currentOnScrubberDragPageChanged(pageIdx)
                        },
                        onScrubEnd = {
                            isScrubberDragging = false
                            currentOnScrubberDragEnd()
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }

                PdfPageLayoutMode.CONTINUOUS_HORIZONTAL -> {
                    PdfHorizontalPageScrubber(
                        pageCount = state.pageCount,
                        currentPageIndex = state.currentPageIndex,
                        thumbFraction = scrubberThumbFraction,
                        isListScrolling = isListScrolling,
                        previewState = scrubberPreviewState,
                        onScrubStart = { fraction ->
                            isScrubberDragging = true
                            scrubberThumbFraction = fraction
                            val pageIdx = scrubberBridge.scrollToFraction(fraction)
                            currentOnScrubberDragStart(pageIdx)
                        },
                        onScrubMove = { fraction ->
                            scrubberThumbFraction = fraction
                            val pageIdx = scrubberBridge.scrollToFraction(fraction)
                            currentOnScrubberDragPageChanged(pageIdx)
                        },
                        onScrubEnd = {
                            isScrubberDragging = false
                            currentOnScrubberDragEnd()
                        },
                        modifier = Modifier.fillMaxSize()
                    )
                }

                PdfPageLayoutMode.SINGLE_PAGE -> {
                    // Single-page mode keeps FolioDesk's existing Prev/Next & bottom slider controls untouched.
                }
            }
        }

        if (hasActiveSelection) {
            PdfSelectionActionBar(
                onCopy = onCopySelection,
                onSelectAll = onSelectAllSelection,
                onSearch = onSearchSelection,
                onShare = onShareSelection,
                onClear = onClearSelection,
                modifier = Modifier
                    .fillMaxWidth()
                    .align(if (dockSelectionBarAtBottom) Alignment.BottomCenter else Alignment.TopCenter)
                    .padding(
                        top = if (dockSelectionBarAtBottom) 0.dp else 8.dp,
                        bottom = when {
                            !dockSelectionBarAtBottom -> 0.dp
                            state.feedbackMessage != null -> 72.dp
                            else -> 12.dp
                        },
                        start = 12.dp,
                        end = 12.dp
                    )
            )
        }
    }
}

private const val LIVE_PAGE_INDICATOR_HIDE_DELAY_MS = 1100L

/**
 * Decides whether the floating selection bar should dock at the bottom of the canvas instead of
 * the top so it avoids covering selected text and handles sitting near the top edge of the viewport.
 */
internal fun shouldDockSelectionBarAtBottom(
    selection: PdfTextSelectionState,
    pageRectInViewport: Rect?,
    viewportHeightPx: Float,
    barClearancePx: Float
): Boolean {
    if (pageRectInViewport == null || pageRectInViewport.height <= 1f || viewportHeightPx <= barClearancePx * 2f) {
        return false
    }
    val selMinTopNorm = selection.highlightBoxes.minOfOrNull { it.top } ?: return false
    val selMaxBottomNorm = selection.highlightBoxes.maxOfOrNull { it.bottom } ?: return false
    val selTopPx = pageRectInViewport.top + selMinTopNorm * pageRectInViewport.height
    val selBottomPx = pageRectInViewport.top + selMaxBottomNorm * pageRectInViewport.height
    return selTopPx < barClearancePx && (viewportHeightPx - selBottomPx) > barClearancePx
}

private fun buildVisibleNormalizedRectsMap(
    pageRects: Map<Int, Rect>,
    viewportWidthPx: Float,
    viewportHeightPx: Float
): Map<Int, OcrBoundingBox> {
    if (viewportWidthPx <= 1f || viewportHeightPx <= 1f) return emptyMap()
    val result = HashMap<Int, OcrBoundingBox>(pageRects.size)
    for ((pageIdx, rect) in pageRects) {
        if (rect.width <= 1f || rect.height <= 1f) continue
        val visLeft = ((0f - rect.left) / rect.width).coerceIn(0f, 1f)
        val visTop = ((0f - rect.top) / rect.height).coerceIn(0f, 1f)
        val visRight = ((viewportWidthPx - rect.left) / rect.width).coerceIn(visLeft, 1f)
        val visBottom = ((viewportHeightPx - rect.top) / rect.height).coerceIn(visTop, 1f)
        if (visRight - visLeft > 0.005f && visBottom - visTop > 0.005f) {
            result[pageIdx] = OcrBoundingBox(
                left = visLeft,
                top = visTop,
                right = visRight,
                bottom = visBottom
            )
        }
    }
    return result
}

private fun hitTestPageNormalizedPoint(
    pageRects: Map<Int, Rect>,
    viewportPoint: Offset
): Triple<Int, Float, Float>? {
    for ((pageIdx, rect) in pageRects) {
        if (rect.width <= 1f || rect.height <= 1f) continue
        val contentRect = PdfDisplayedContentRect(
            leftPx = rect.left,
            topPx = rect.top,
            widthPx = rect.width,
            heightPx = rect.height
        )
        val norm = PdfPageCoordinateMapper.pixelPointToNormalized(
            pxX = viewportPoint.x,
            pxY = viewportPoint.y,
            contentRect = contentRect,
            requireInside = true
        )
        if (norm != null) {
            return Triple(pageIdx, norm.first, norm.second)
        }
    }
    return null
}

@Composable
private fun SinglePagePdfStage(
    state: PdfViewerUiState.Ready,
    availableWidthPx: Float,
    availableHeightPx: Float,
    onSingleFingerPan: (Float, Float) -> Pair<Float, Float>,
    autoScrollExecutorHolder: ViewportAutoScrollExecutorHolder,
    onPagePositioned: (Int, LayoutCoordinates) -> Unit,
    onPageDisposed: (Int) -> Unit,
    onRetryPageRender: (Int) -> Unit
) {
    val density = LocalDensity.current
    val currentOnSingleFingerPan by rememberUpdatedState(onSingleFingerPan)

    DisposableEffect(autoScrollExecutorHolder) {
        autoScrollExecutorHolder.execute = { scrollDxPx, scrollDyPx ->
            // Moving panOffset by (-scrollDx, -scrollDy) reveals content toward the dragged viewport edge
            val (panConsumedX, panConsumedY) = currentOnSingleFingerPan(-scrollDxPx, -scrollDyPx)
            (-panConsumedX) to (-panConsumedY)
        }
        onDispose {
            autoScrollExecutorHolder.execute = { _, _ -> 0f to 0f }
        }
    }

    val padPx = with(density) { 16.dp.toPx() }
    val innerW = (availableWidthPx - padPx * 2f).coerceAtLeast(64f)
    val innerH = (availableHeightPx - padPx * 2f).coerceAtLeast(64f)

    val geom = state.geometryForPage(state.currentPageIndex)
    val (fittedWidthPx, fittedHeightPx) = PdfViewportCalculator.calculateBaseFittedPageSize(
        viewportWidthPx = innerW,
        viewportHeightPx = innerH,
        pageWidthPts = geom.widthPoints,
        pageHeightPts = geom.heightPoints
    )
    val fittedWidthDp = with(density) { fittedWidthPx.toDp() }
    val fittedHeightDp = with(density) { fittedHeightPx.toDp() }

    val preview = state.pagePreviews[state.currentPageIndex]
    val fallbackBitmap = state.renderedBitmap?.takeIf { state.renderedBitmapPageIndex == state.currentPageIndex }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .testTag("viewer_layout_single_page"),
        contentAlignment = Alignment.Center
    ) {
        Box(
            modifier = Modifier
                .requiredSize(width = fittedWidthDp, height = fittedHeightDp)
                .graphicsLayer {
                    scaleX = state.displayZoomScale
                    scaleY = state.displayZoomScale
                    translationX = state.displayPanOffset.x
                    translationY = state.displayPanOffset.y
                }
                .testTag("viewer_shared_page_container")
        ) {
            PdfPageSurfaceCard(
                pageIndex = state.currentPageIndex,
                pageCount = state.pageCount,
                geometry = geom,
                preview = preview,
                fallbackBitmap = fallbackBitmap,
                tiles = state.tilesForPage(state.currentPageIndex),
                activeSearchBoxes = state.activeSearchMatchBoxesForPage(state.currentPageIndex),
                otherSearchBoxes = state.otherSearchMatchBoxesForPage(state.currentPageIndex),
                selection = state.textSelection?.takeIf { it.pageIndex == state.currentPageIndex },
                zoomScale = state.displayZoomScale,
                canvasScaleFactor = state.displayZoomScale,
                isPrimaryPage = true,
                widthDp = fittedWidthDp,
                heightDp = fittedHeightDp,
                isLoading = state.currentPageIndex in state.renderingPageIndices || state.isRenderingPage,
                errorMessage = state.pageRenderErrors[state.currentPageIndex],
                onRetryRender = { onRetryPageRender(state.currentPageIndex) },
                onContentPositioned = { coords -> onPagePositioned(state.currentPageIndex, coords) },
                onDisposed = { onPageDisposed(state.currentPageIndex) }
            )
        }
    }
}

@Composable
private fun ContinuousVerticalPdfStage(
    state: PdfViewerUiState.Ready,
    availableWidthPx: Float,
    availableHeightPx: Float,
    onSingleFingerPan: (Float, Float) -> Pair<Float, Float>,
    autoScrollExecutorHolder: ViewportAutoScrollExecutorHolder,
    primaryScrollHolder: ViewportPrimaryScrollHolder,
    scrubberBridge: ViewportScrubberBridge,
    onScrubberFractionUpdated: (Float) -> Unit,
    onPrimaryScrollPositionChanged: (Int, Int) -> Unit,
    onVisiblePagesChanged: (Set<Int>, Int?) -> Unit,
    onScrollInProgressChanged: (Boolean) -> Unit,
    onPagePositioned: (Int, LayoutCoordinates) -> Unit,
    onPageDisposed: (Int) -> Unit,
    onRetryPageRender: (Int) -> Unit
) {
    val density = LocalDensity.current
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = state.currentPageIndex)
    val currentOnVisibleChanged by rememberUpdatedState(onVisiblePagesChanged)
    val currentOnSingleFingerPan by rememberUpdatedState(onSingleFingerPan)
    val currentOnPrimaryScrollChanged by rememberUpdatedState(onPrimaryScrollPositionChanged)
    val currentOnScrollInProgressChanged by rememberUpdatedState(onScrollInProgressChanged)
    val currentOnScrubberFractionUpdated by rememberUpdatedState(onScrubberFractionUpdated)
    val currentIsPinchActive by rememberUpdatedState(state.isPinchActive)

    val horizontalPaddingPx = with(density) { 12.dp.toPx() }
    val verticalPaddingPx = with(density) { 12.dp.toPx() }
    val itemSpacingPx = with(density) { 12.dp.toPx() }
    val contentBaseWidthPx = (availableWidthPx - horizontalPaddingPx * 2f).coerceAtLeast(120f)

    val estimatedItemHeightsPx = remember(
        state.pageCount,
        state.pageGeometries,
        contentBaseWidthPx,
        state.displayZoomScale
    ) {
        List(state.pageCount) { pageIndex ->
            val geom = state.geometryForPage(pageIndex)
            PdfPageLayoutMath.computeContinuousVerticalPageSizePx(
                containerWidthPx = contentBaseWidthPx,
                geometry = geom,
                zoomScale = state.displayZoomScale
            ).second
        }
    }
    val currentEstimatedHeights by rememberUpdatedState(estimatedItemHeightsPx)
    val currentPageCount by rememberUpdatedState(state.pageCount)
    val currentViewportHeightPx by rememberUpdatedState(availableHeightPx)

    DisposableEffect(autoScrollExecutorHolder, primaryScrollHolder, scrubberBridge, listState) {
        primaryScrollHolder.readPosition = {
            PdfPrimaryScrollPosition(
                firstVisibleItemIndex = listState.firstVisibleItemIndex,
                firstVisibleItemScrollOffsetPx = listState.firstVisibleItemScrollOffset
            )
        }
        scrubberBridge.scrollToFraction = { fraction ->
            val target = PdfPageScrubberMath.mapFractionToScrollTarget(
                fraction = fraction,
                itemExtentsPx = currentEstimatedHeights,
                itemSpacingPx = itemSpacingPx,
                beforeContentPaddingPx = verticalPaddingPx,
                afterContentPaddingPx = verticalPaddingPx,
                viewportMainAxisPx = currentViewportHeightPx,
                pageCount = currentPageCount
            )
            if (currentPageCount > 0) {
                listState.requestScrollToItem(
                    index = target.itemIndex.coerceIn(0, currentPageCount - 1),
                    scrollOffset = target.itemScrollOffsetPx.coerceAtLeast(0)
                )
            }
            target.targetPageIndex
        }
        autoScrollExecutorHolder.execute = { scrollDxPx, scrollDyPx ->
            val consumedY = if (abs(scrollDyPx) > 0.05f) listState.scrollBy(scrollDyPx) else 0f
            val (panConsumedX, _) = if (abs(scrollDxPx) > 0.05f) {
                currentOnSingleFingerPan(-scrollDxPx, 0f)
            } else {
                0f to 0f
            }
            (-panConsumedX) to consumedY
        }
        onDispose {
            currentOnScrollInProgressChanged(false)
            primaryScrollHolder.readPosition = { PdfPrimaryScrollPosition() }
            scrubberBridge.scrollToFraction = { 0 }
            autoScrollExecutorHolder.execute = { _, _ -> 0f to 0f }
        }
    }

    // Apply focal-anchored vertical scroll synchronously in the same measure/layout frame as zoom
    var lastAppliedFocalNonce by remember(state.uriReference) { mutableStateOf(0L) }
    val focalTarget = state.focalScrollTarget
    if (focalTarget != null && focalTarget.nonce != lastAppliedFocalNonce && state.pageCount > 0) {
        SideEffect {
            if (focalTarget.nonce != lastAppliedFocalNonce) {
                lastAppliedFocalNonce = focalTarget.nonce
                listState.requestScrollToItem(
                    index = focalTarget.itemIndex.coerceIn(0, (state.pageCount - 1).coerceAtLeast(0)),
                    scrollOffset = focalTarget.itemScrollOffsetPx.coerceAtLeast(0)
                )
            }
        }
    }

    LaunchedEffect(state.scrollRequest?.nonce) {
        val req = state.scrollRequest ?: return@LaunchedEffect
        val targetIdx = req.pageIndex.coerceIn(0, (state.pageCount - 1).coerceAtLeast(0))
        if (req.animate) {
            listState.animateScrollToItem(targetIdx)
        } else {
            listState.scrollToItem(targetIdx)
        }
    }

    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }
            .distinctUntilChanged()
            .collect { scrolling ->
                currentOnScrollInProgressChanged(scrolling)
            }
    }

    LaunchedEffect(listState, state.pageCount) {
        snapshotFlow {
            val info = listState.layoutInfo
            val visibleItems = info.visibleItemsInfo
            val spans = visibleItems.map { item ->
                VisiblePageAxisSpan(
                    pageIndex = item.index,
                    startPx = item.offset,
                    endPx = item.offset + item.size
                )
            }
            val visibleSet = visibleItems.mapTo(LinkedHashSet()) { it.index }
            val dominant = PdfPageLayoutMath.findDominantVisiblePage(
                visibleSpans = spans,
                viewportStartPx = info.viewportStartOffset,
                viewportEndPx = info.viewportEndOffset
            )
            Triple(
                visibleSet to dominant,
                listState.firstVisibleItemIndex,
                listState.firstVisibleItemScrollOffset
            )
        }
            .distinctUntilChanged()
            .collect { (pageInfo, firstIdx, firstOffset) ->
                if (!currentIsPinchActive) {
                    currentOnPrimaryScrollChanged(firstIdx, firstOffset)
                }
                val thumbFrac = PdfPageScrubberMath.computeThumbFraction(
                    firstVisibleItemIndex = firstIdx,
                    firstVisibleItemScrollOffsetPx = firstOffset,
                    itemExtentsPx = currentEstimatedHeights,
                    itemSpacingPx = itemSpacingPx,
                    beforeContentPaddingPx = verticalPaddingPx,
                    afterContentPaddingPx = verticalPaddingPx,
                    viewportMainAxisPx = currentViewportHeightPx
                )
                currentOnScrubberFractionUpdated(thumbFrac)
                val (visibleSet, dominant) = pageInfo
                if (visibleSet.isNotEmpty()) {
                    currentOnVisibleChanged(visibleSet, dominant)
                }
            }
    }

    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(vertical = 12.dp, horizontal = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .fillMaxSize()
            .testTag("viewer_layout_continuous_vertical")
    ) {
        items(
            count = state.pageCount,
            key = { pageIndex -> "${state.uriReference}_v_$pageIndex" }
        ) { pageIndex ->
            val geom = state.geometryForPage(pageIndex)
            val (pageWPx, pageHPx) = PdfPageLayoutMath.computeContinuousVerticalPageSizePx(
                containerWidthPx = contentBaseWidthPx,
                geometry = geom,
                zoomScale = state.displayZoomScale
            )
            val pageWDp = with(density) { pageWPx.toDp() }
            val pageHDp = with(density) { pageHPx.toDp() }

            // Outer slot allocates exact proportional vertical height in LazyColumn while allowing
            // horizontal overflow via requiredSize + pan translationX (never squeezes page width!)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(pageHDp)
                    .graphicsLayer {
                        translationX = state.displayPanOffset.x
                    },
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .requiredSize(width = pageWDp, height = pageHDp)
                        .then(
                            if (pageIndex == state.currentPageIndex) {
                                Modifier.testTag("viewer_shared_page_container")
                            } else {
                                Modifier.testTag("viewer_page_container_$pageIndex")
                            }
                        )
                ) {
                    PdfPageSurfaceCard(
                        pageIndex = pageIndex,
                        pageCount = state.pageCount,
                        geometry = geom,
                        preview = state.pagePreviews[pageIndex],
                        fallbackBitmap = state.renderedBitmap?.takeIf { state.renderedBitmapPageIndex == pageIndex },
                        tiles = state.tilesForPage(pageIndex),
                        activeSearchBoxes = state.activeSearchMatchBoxesForPage(pageIndex),
                        otherSearchBoxes = state.otherSearchMatchBoxesForPage(pageIndex),
                        selection = state.textSelection?.takeIf { it.pageIndex == pageIndex },
                        zoomScale = state.displayZoomScale,
                        canvasScaleFactor = 1f,
                        isPrimaryPage = pageIndex == state.currentPageIndex,
                        widthDp = pageWDp,
                        heightDp = pageHDp,
                        isLoading = pageIndex in state.renderingPageIndices,
                        errorMessage = state.pageRenderErrors[pageIndex],
                        onRetryRender = { onRetryPageRender(pageIndex) },
                        onContentPositioned = { coords -> onPagePositioned(pageIndex, coords) },
                        onDisposed = { onPageDisposed(pageIndex) }
                    )
                }
            }
        }
    }
}

@Composable
private fun TwoPageSpreadPdfStage(
    state: PdfViewerUiState.Ready,
    availableWidthPx: Float,
    availableHeightPx: Float,
    onSingleFingerPan: (Float, Float) -> Pair<Float, Float>,
    autoScrollExecutorHolder: ViewportAutoScrollExecutorHolder,
    primaryScrollHolder: ViewportPrimaryScrollHolder,
    scrubberBridge: ViewportScrubberBridge,
    onScrubberFractionUpdated: (Float) -> Unit,
    onPrimaryScrollPositionChanged: (Int, Int) -> Unit,
    onVisiblePagesChanged: (Set<Int>, Int?) -> Unit,
    onScrollInProgressChanged: (Boolean) -> Unit,
    onPagePositioned: (Int, LayoutCoordinates) -> Unit,
    onPageDisposed: (Int) -> Unit,
    onRetryPageRender: (Int) -> Unit
) {
    val density = LocalDensity.current
    val spreadRows = remember(state.pageCount) {
        PdfPageLayoutMath.computeSpreadRows(state.pageCount)
    }
    val initialRow = remember(state.currentPageIndex, state.pageCount) {
        PdfPageLayoutMath.spreadRowIndexForPage(state.currentPageIndex, state.pageCount)
    }
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = initialRow)
    val currentOnVisibleChanged by rememberUpdatedState(onVisiblePagesChanged)
    val currentOnSingleFingerPan by rememberUpdatedState(onSingleFingerPan)
    val currentOnPrimaryScrollChanged by rememberUpdatedState(onPrimaryScrollPositionChanged)
    val currentOnScrollInProgressChanged by rememberUpdatedState(onScrollInProgressChanged)
    val currentOnScrubberFractionUpdated by rememberUpdatedState(onScrubberFractionUpdated)
    val currentIsPinchActive by rememberUpdatedState(state.isPinchActive)

    val paddingPx = with(density) { 12.dp.toPx() }
    val itemSpacingPx = with(density) { 12.dp.toPx() }
    val baseSpreadGapPx = with(density) { 8.dp.toPx() }
    val rowAvailWidthPx = (availableWidthPx - paddingPx * 2f).coerceAtLeast(160f)

    val estimatedSpreadRowHeightsPx = remember(
        spreadRows,
        state.pageGeometries,
        rowAvailWidthPx,
        baseSpreadGapPx,
        state.displayZoomScale
    ) {
        spreadRows.map { row ->
            val rowGeoms = row.pageIndices.map { state.geometryForPage(it) }
            PdfPageLayoutMath.computeTwoPageSpreadRowLayout(
                rowAvailableWidthPx = rowAvailWidthPx,
                baseSpreadGapPx = baseSpreadGapPx,
                pageGeometries = rowGeoms,
                zoomScale = state.displayZoomScale
            ).totalHeightPx
        }
    }
    val spreadRowPageLists = remember(spreadRows) { spreadRows.map { it.pageIndices } }
    val currentRowHeights by rememberUpdatedState(estimatedSpreadRowHeightsPx)
    val currentRowPageLists by rememberUpdatedState(spreadRowPageLists)
    val currentPageCount by rememberUpdatedState(state.pageCount)
    val currentViewportHeightPx by rememberUpdatedState(availableHeightPx)

    DisposableEffect(autoScrollExecutorHolder, primaryScrollHolder, scrubberBridge, listState) {
        primaryScrollHolder.readPosition = {
            PdfPrimaryScrollPosition(
                firstVisibleItemIndex = listState.firstVisibleItemIndex,
                firstVisibleItemScrollOffsetPx = listState.firstVisibleItemScrollOffset
            )
        }
        scrubberBridge.scrollToFraction = { fraction ->
            val target = PdfPageScrubberMath.mapFractionToScrollTarget(
                fraction = fraction,
                itemExtentsPx = currentRowHeights,
                itemSpacingPx = itemSpacingPx,
                beforeContentPaddingPx = paddingPx,
                afterContentPaddingPx = paddingPx,
                viewportMainAxisPx = currentViewportHeightPx,
                pageCount = currentPageCount,
                itemPageIndices = currentRowPageLists
            )
            if (currentRowHeights.isNotEmpty()) {
                listState.requestScrollToItem(
                    index = target.itemIndex.coerceIn(0, currentRowHeights.lastIndex),
                    scrollOffset = target.itemScrollOffsetPx.coerceAtLeast(0)
                )
            }
            target.targetPageIndex
        }
        autoScrollExecutorHolder.execute = { scrollDxPx, scrollDyPx ->
            val consumedY = if (abs(scrollDyPx) > 0.05f) listState.scrollBy(scrollDyPx) else 0f
            val (panConsumedX, _) = if (abs(scrollDxPx) > 0.05f) {
                currentOnSingleFingerPan(-scrollDxPx, 0f)
            } else {
                0f to 0f
            }
            (-panConsumedX) to consumedY
        }
        onDispose {
            currentOnScrollInProgressChanged(false)
            primaryScrollHolder.readPosition = { PdfPrimaryScrollPosition() }
            scrubberBridge.scrollToFraction = { 0 }
            autoScrollExecutorHolder.execute = { _, _ -> 0f to 0f }
        }
    }

    var lastAppliedFocalNonce by remember(state.uriReference) { mutableStateOf(0L) }
    val focalTarget = state.focalScrollTarget
    if (focalTarget != null && focalTarget.nonce != lastAppliedFocalNonce && spreadRows.isNotEmpty()) {
        SideEffect {
            if (focalTarget.nonce != lastAppliedFocalNonce) {
                lastAppliedFocalNonce = focalTarget.nonce
                listState.requestScrollToItem(
                    index = focalTarget.itemIndex.coerceIn(0, (spreadRows.size - 1).coerceAtLeast(0)),
                    scrollOffset = focalTarget.itemScrollOffsetPx.coerceAtLeast(0)
                )
            }
        }
    }

    LaunchedEffect(state.scrollRequest?.nonce) {
        val req = state.scrollRequest ?: return@LaunchedEffect
        val targetRow = PdfPageLayoutMath.spreadRowIndexForPage(req.pageIndex, state.pageCount)
            .coerceIn(0, (spreadRows.size - 1).coerceAtLeast(0))
        if (req.animate) {
            listState.animateScrollToItem(targetRow)
        } else {
            listState.scrollToItem(targetRow)
        }
    }

    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }
            .distinctUntilChanged()
            .collect { scrolling ->
                currentOnScrollInProgressChanged(scrolling)
            }
    }

    LaunchedEffect(listState, spreadRows) {
        snapshotFlow {
            val info = listState.layoutInfo
            val visibleSet = LinkedHashSet<Int>()
            val spans = mutableListOf<VisiblePageAxisSpan>()
            for (item in info.visibleItemsInfo) {
                val row = spreadRows.getOrNull(item.index) ?: continue
                for (pIdx in row.pageIndices) {
                    visibleSet.add(pIdx)
                    spans.add(
                        VisiblePageAxisSpan(
                            pageIndex = pIdx,
                            startPx = item.offset,
                            endPx = item.offset + item.size
                        )
                    )
                }
            }
            val dominant = PdfPageLayoutMath.findDominantVisiblePage(
                visibleSpans = spans,
                viewportStartPx = info.viewportStartOffset,
                viewportEndPx = info.viewportEndOffset
            )
            Triple(
                visibleSet to dominant,
                listState.firstVisibleItemIndex,
                listState.firstVisibleItemScrollOffset
            )
        }
            .distinctUntilChanged()
            .collect { (pageInfo, firstIdx, firstOffset) ->
                if (!currentIsPinchActive) {
                    currentOnPrimaryScrollChanged(firstIdx, firstOffset)
                }
                val thumbFrac = PdfPageScrubberMath.computeThumbFraction(
                    firstVisibleItemIndex = firstIdx,
                    firstVisibleItemScrollOffsetPx = firstOffset,
                    itemExtentsPx = currentRowHeights,
                    itemSpacingPx = itemSpacingPx,
                    beforeContentPaddingPx = paddingPx,
                    afterContentPaddingPx = paddingPx,
                    viewportMainAxisPx = currentViewportHeightPx
                )
                currentOnScrubberFractionUpdated(thumbFrac)
                val (visibleSet, dominant) = pageInfo
                if (visibleSet.isNotEmpty()) {
                    currentOnVisibleChanged(visibleSet, dominant)
                }
            }
    }

    LazyColumn(
        state = listState,
        contentPadding = PaddingValues(vertical = 12.dp, horizontal = 12.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = Modifier
            .fillMaxSize()
            .testTag("viewer_layout_two_page_spread")
    ) {
        items(
            items = spreadRows,
            key = { row -> "${state.uriReference}_spread_${row.rowIndex}" }
        ) { row ->
            val rowGeoms = row.pageIndices.map { state.geometryForPage(it) }
            val spreadLayout = PdfPageLayoutMath.computeTwoPageSpreadRowLayout(
                rowAvailableWidthPx = rowAvailWidthPx,
                baseSpreadGapPx = baseSpreadGapPx,
                pageGeometries = rowGeoms,
                zoomScale = state.displayZoomScale
            )
            val spreadTotalWDp = with(density) { spreadLayout.totalWidthPx.toDp() }
            val spreadTotalHDp = with(density) { spreadLayout.totalHeightPx.toDp() }
            val spreadGapDp = with(density) { spreadLayout.gapPx.toDp() }

            // Outer slot preserves exact spread row height for LazyColumn while requiredSize on
            // the inner Row lets zoomed spreads overflow horizontally for smooth horizontal panning
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(spreadTotalHDp)
                    .graphicsLayer {
                        translationX = state.displayPanOffset.x
                    }
                    .testTag("viewer_spread_row_${row.rowIndex}"),
                contentAlignment = Alignment.Center
            ) {
                Row(
                    modifier = Modifier.requiredSize(width = spreadTotalWDp, height = spreadTotalHDp),
                    horizontalArrangement = Arrangement.spacedBy(spreadGapDp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    for (metrics in spreadLayout.pages) {
                        val pageIndex = metrics.pageIndex
                        val geom = state.geometryForPage(pageIndex)
                        val pageWDp = with(density) { metrics.widthPx.toDp() }
                        val pageHDp = with(density) { metrics.heightPx.toDp() }

                        Box(
                            modifier = Modifier
                                .requiredSize(width = pageWDp, height = pageHDp)
                                .then(
                                    if (pageIndex == state.currentPageIndex) {
                                        Modifier.testTag("viewer_shared_page_container")
                                    } else {
                                        Modifier.testTag("viewer_page_container_$pageIndex")
                                    }
                                )
                        ) {
                            PdfPageSurfaceCard(
                                pageIndex = pageIndex,
                                pageCount = state.pageCount,
                                geometry = geom,
                                preview = state.pagePreviews[pageIndex],
                                fallbackBitmap = state.renderedBitmap?.takeIf { state.renderedBitmapPageIndex == pageIndex },
                                tiles = state.tilesForPage(pageIndex),
                                activeSearchBoxes = state.activeSearchMatchBoxesForPage(pageIndex),
                                otherSearchBoxes = state.otherSearchMatchBoxesForPage(pageIndex),
                                selection = state.textSelection?.takeIf { it.pageIndex == pageIndex },
                                zoomScale = state.displayZoomScale,
                                canvasScaleFactor = 1f,
                                isPrimaryPage = pageIndex == state.currentPageIndex,
                                widthDp = pageWDp,
                                heightDp = pageHDp,
                                isLoading = pageIndex in state.renderingPageIndices,
                                errorMessage = state.pageRenderErrors[pageIndex],
                                onRetryRender = { onRetryPageRender(pageIndex) },
                                onContentPositioned = { coords -> onPagePositioned(pageIndex, coords) },
                                onDisposed = { onPageDisposed(pageIndex) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ContinuousHorizontalPdfStage(
    state: PdfViewerUiState.Ready,
    availableWidthPx: Float,
    availableHeightPx: Float,
    onSingleFingerPan: (Float, Float) -> Pair<Float, Float>,
    autoScrollExecutorHolder: ViewportAutoScrollExecutorHolder,
    primaryScrollHolder: ViewportPrimaryScrollHolder,
    scrubberBridge: ViewportScrubberBridge,
    onScrubberFractionUpdated: (Float) -> Unit,
    onPrimaryScrollPositionChanged: (Int, Int) -> Unit,
    onVisiblePagesChanged: (Set<Int>, Int?) -> Unit,
    onScrollInProgressChanged: (Boolean) -> Unit,
    onPagePositioned: (Int, LayoutCoordinates) -> Unit,
    onPageDisposed: (Int) -> Unit,
    onRetryPageRender: (Int) -> Unit
) {
    val density = LocalDensity.current
    val listState = rememberLazyListState(initialFirstVisibleItemIndex = state.currentPageIndex)
    val currentOnVisibleChanged by rememberUpdatedState(onVisiblePagesChanged)
    val currentOnSingleFingerPan by rememberUpdatedState(onSingleFingerPan)
    val currentOnPrimaryScrollChanged by rememberUpdatedState(onPrimaryScrollPositionChanged)
    val currentOnScrollInProgressChanged by rememberUpdatedState(onScrollInProgressChanged)
    val currentOnScrubberFractionUpdated by rememberUpdatedState(onScrubberFractionUpdated)
    val currentIsPinchActive by rememberUpdatedState(state.isPinchActive)

    val padPx = with(density) { 14.dp.toPx() }
    val itemSpacingPx = with(density) { 14.dp.toPx() }
    val innerW = (availableWidthPx - padPx * 2f).coerceAtLeast(120f)
    val innerH = (availableHeightPx - padPx * 2f).coerceAtLeast(120f)

    val estimatedItemWidthsPx = remember(
        state.pageCount,
        state.pageGeometries,
        innerW,
        innerH,
        state.displayZoomScale
    ) {
        List(state.pageCount) { pageIndex ->
            val geom = state.geometryForPage(pageIndex)
            PdfPageLayoutMath.computeContinuousHorizontalPageSizePx(
                containerHeightPx = innerH,
                containerWidthPx = innerW,
                geometry = geom,
                zoomScale = state.displayZoomScale
            ).first
        }
    }
    val currentEstimatedWidths by rememberUpdatedState(estimatedItemWidthsPx)
    val currentPageCount by rememberUpdatedState(state.pageCount)
    val currentViewportWidthPx by rememberUpdatedState(availableWidthPx)

    DisposableEffect(autoScrollExecutorHolder, primaryScrollHolder, scrubberBridge, listState) {
        primaryScrollHolder.readPosition = {
            PdfPrimaryScrollPosition(
                firstVisibleItemIndex = listState.firstVisibleItemIndex,
                firstVisibleItemScrollOffsetPx = listState.firstVisibleItemScrollOffset
            )
        }
        scrubberBridge.scrollToFraction = { fraction ->
            val target = PdfPageScrubberMath.mapFractionToScrollTarget(
                fraction = fraction,
                itemExtentsPx = currentEstimatedWidths,
                itemSpacingPx = itemSpacingPx,
                beforeContentPaddingPx = padPx,
                afterContentPaddingPx = padPx,
                viewportMainAxisPx = currentViewportWidthPx,
                pageCount = currentPageCount
            )
            if (currentPageCount > 0) {
                listState.requestScrollToItem(
                    index = target.itemIndex.coerceIn(0, currentPageCount - 1),
                    scrollOffset = target.itemScrollOffsetPx.coerceAtLeast(0)
                )
            }
            target.targetPageIndex
        }
        autoScrollExecutorHolder.execute = { scrollDxPx, scrollDyPx ->
            val consumedX = if (abs(scrollDxPx) > 0.05f) listState.scrollBy(scrollDxPx) else 0f
            val (_, panConsumedY) = if (abs(scrollDyPx) > 0.05f) {
                currentOnSingleFingerPan(0f, -scrollDyPx)
            } else {
                0f to 0f
            }
            consumedX to (-panConsumedY)
        }
        onDispose {
            currentOnScrollInProgressChanged(false)
            primaryScrollHolder.readPosition = { PdfPrimaryScrollPosition() }
            scrubberBridge.scrollToFraction = { 0 }
            autoScrollExecutorHolder.execute = { _, _ -> 0f to 0f }
        }
    }

    var lastAppliedFocalNonce by remember(state.uriReference) { mutableStateOf(0L) }
    val focalTarget = state.focalScrollTarget
    if (focalTarget != null && focalTarget.nonce != lastAppliedFocalNonce && state.pageCount > 0) {
        SideEffect {
            if (focalTarget.nonce != lastAppliedFocalNonce) {
                lastAppliedFocalNonce = focalTarget.nonce
                listState.requestScrollToItem(
                    index = focalTarget.itemIndex.coerceIn(0, (state.pageCount - 1).coerceAtLeast(0)),
                    scrollOffset = focalTarget.itemScrollOffsetPx.coerceAtLeast(0)
                )
            }
        }
    }

    LaunchedEffect(state.scrollRequest?.nonce) {
        val req = state.scrollRequest ?: return@LaunchedEffect
        val targetIdx = req.pageIndex.coerceIn(0, (state.pageCount - 1).coerceAtLeast(0))
        if (req.animate) {
            listState.animateScrollToItem(targetIdx)
        } else {
            listState.scrollToItem(targetIdx)
        }
    }

    LaunchedEffect(listState) {
        snapshotFlow { listState.isScrollInProgress }
            .distinctUntilChanged()
            .collect { scrolling ->
                currentOnScrollInProgressChanged(scrolling)
            }
    }

    LaunchedEffect(listState, state.pageCount) {
        snapshotFlow {
            val info = listState.layoutInfo
            val visibleItems = info.visibleItemsInfo
            val spans = visibleItems.map { item ->
                VisiblePageAxisSpan(
                    pageIndex = item.index,
                    startPx = item.offset,
                    endPx = item.offset + item.size
                )
            }
            val visibleSet = visibleItems.mapTo(LinkedHashSet()) { it.index }
            val dominant = PdfPageLayoutMath.findDominantVisiblePage(
                visibleSpans = spans,
                viewportStartPx = info.viewportStartOffset,
                viewportEndPx = info.viewportEndOffset
            )
            Triple(
                visibleSet to dominant,
                listState.firstVisibleItemIndex,
                listState.firstVisibleItemScrollOffset
            )
        }
            .distinctUntilChanged()
            .collect { (pageInfo, firstIdx, firstOffset) ->
                if (!currentIsPinchActive) {
                    currentOnPrimaryScrollChanged(firstIdx, firstOffset)
                }
                val thumbFrac = PdfPageScrubberMath.computeThumbFraction(
                    firstVisibleItemIndex = firstIdx,
                    firstVisibleItemScrollOffsetPx = firstOffset,
                    itemExtentsPx = currentEstimatedWidths,
                    itemSpacingPx = itemSpacingPx,
                    beforeContentPaddingPx = padPx,
                    afterContentPaddingPx = padPx,
                    viewportMainAxisPx = currentViewportWidthPx
                )
                currentOnScrubberFractionUpdated(thumbFrac)
                val (visibleSet, dominant) = pageInfo
                if (visibleSet.isNotEmpty()) {
                    currentOnVisibleChanged(visibleSet, dominant)
                }
            }
    }

    LazyRow(
        state = listState,
        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 14.dp),
        horizontalArrangement = Arrangement.spacedBy(14.dp),
        verticalAlignment = Alignment.CenterVertically,
        modifier = Modifier
            .fillMaxSize()
            .testTag("viewer_layout_continuous_horizontal")
    ) {
        items(
            count = state.pageCount,
            key = { pageIndex -> "${state.uriReference}_h_$pageIndex" }
        ) { pageIndex ->
            val geom = state.geometryForPage(pageIndex)
            val (pageWPx, pageHPx) = PdfPageLayoutMath.computeContinuousHorizontalPageSizePx(
                containerHeightPx = innerH,
                containerWidthPx = innerW,
                geometry = geom,
                zoomScale = state.displayZoomScale
            )
            val pageWDp = with(density) { pageWPx.toDp() }
            val pageHDp = with(density) { pageHPx.toDp() }

            // Outer slot allocates exact proportional horizontal width in LazyRow while requiredSize
            // lets zoomed height overflow vertically for smooth vertical panning (never squishes height!)
            Box(
                modifier = Modifier
                    .width(pageWDp)
                    .fillMaxHeight()
                    .graphicsLayer {
                        translationY = state.displayPanOffset.y
                    },
                contentAlignment = Alignment.Center
            ) {
                Box(
                    modifier = Modifier
                        .requiredSize(width = pageWDp, height = pageHDp)
                        .then(
                            if (pageIndex == state.currentPageIndex) {
                                Modifier.testTag("viewer_shared_page_container")
                            } else {
                                Modifier.testTag("viewer_page_container_$pageIndex")
                            }
                        )
                ) {
                    PdfPageSurfaceCard(
                        pageIndex = pageIndex,
                        pageCount = state.pageCount,
                        geometry = geom,
                        preview = state.pagePreviews[pageIndex],
                        fallbackBitmap = state.renderedBitmap?.takeIf { state.renderedBitmapPageIndex == pageIndex },
                        tiles = state.tilesForPage(pageIndex),
                        activeSearchBoxes = state.activeSearchMatchBoxesForPage(pageIndex),
                        otherSearchBoxes = state.otherSearchMatchBoxesForPage(pageIndex),
                        selection = state.textSelection?.takeIf { it.pageIndex == pageIndex },
                        zoomScale = state.displayZoomScale,
                        canvasScaleFactor = 1f,
                        isPrimaryPage = pageIndex == state.currentPageIndex,
                        widthDp = pageWDp,
                        heightDp = pageHDp,
                        isLoading = pageIndex in state.renderingPageIndices,
                        errorMessage = state.pageRenderErrors[pageIndex],
                        onRetryRender = { onRetryPageRender(pageIndex) },
                        onContentPositioned = { coords -> onPagePositioned(pageIndex, coords) },
                        onDisposed = { onPageDisposed(pageIndex) }
                    )
                }
            }
        }
    }
}

private val PdfPagePaperSurface = Color(0xFFFAF9F6)
private val PdfPageSkeletonBar = Color(0xFFE6E3DA)
private val PdfPagePaperMutedInk = Color(0xFF5D5952)
private val PdfPagePaperErrorInk = Color(0xFFB3261E)

/**
 * Shared aspect-ratio-safe page card rendering the preview bitmap, progressive high-resolution
 * tiles, search highlights, and geometry-accurate custom text selection overlay inside ONE
 * authoritative page-local coordinate frame (`requiredSize(widthDp, heightDp)`).
 *
 * Phase 2.7: Uses a clean light paper loading skeleton (never a dark/blank page-number-only box)
 * while the coalescing worker renders a visible page, and displays a recoverable Retry action if
 * a specific page fails to render.
 */
@Composable
private fun PdfPageSurfaceCard(
    pageIndex: Int,
    pageCount: Int,
    geometry: PdfPageGeometry,
    preview: PdfRenderedPage?,
    fallbackBitmap: Bitmap?,
    tiles: List<PdfRenderedTile>,
    activeSearchBoxes: List<com.example.foliodesk.core.shared.ocr.OcrBoundingBox>,
    otherSearchBoxes: List<com.example.foliodesk.core.shared.ocr.OcrBoundingBox>,
    selection: PdfTextSelectionState?,
    zoomScale: Float,
    canvasScaleFactor: Float,
    isPrimaryPage: Boolean,
    widthDp: Dp,
    heightDp: Dp,
    isLoading: Boolean,
    errorMessage: String?,
    onRetryRender: () -> Unit,
    onContentPositioned: (LayoutCoordinates) -> Unit,
    onDisposed: () -> Unit
) {
    DisposableEffect(pageIndex) {
        onDispose { onDisposed() }
    }

    val activeBitmap = preview?.bitmap?.takeIf { !it.isRecycled }
        ?: fallbackBitmap?.takeIf { !it.isRecycled }
    val density = LocalDensity.current

    Surface(
        shadowElevation = 3.dp,
        border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
        shape = MaterialTheme.shapes.extraSmall,
        color = PdfPagePaperSurface,
        modifier = Modifier
            .requiredSize(width = widthDp, height = heightDp)
            .then(
                if (isPrimaryPage) {
                    Modifier.testTag("viewer_rendered_page")
                } else {
                    Modifier.testTag("viewer_rendered_page_$pageIndex")
                }
            )
    ) {
        // Compute the SINGLE canonical displayed page content rect matching ContentScale.Fit so
        // the bitmap, high-res tiles, search highlights, text-selection highlights, handles, AND
        // pointer hit-test LayoutCoordinates bind to the exact same pixel rectangle with zero drift.
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val containerWidthPx = with(density) { maxWidth.toPx().coerceAtLeast(1f) }
            val containerHeightPx = with(density) { maxHeight.toPx().coerceAtLeast(1f) }
            val contentRefW = activeBitmap?.width?.toFloat() ?: geometry.visualWidthPointsFloat
            val contentRefH = activeBitmap?.height?.toFloat() ?: geometry.visualHeightPointsFloat
            val displayedRect = PdfPageCoordinateMapper.computeDisplayedContentRect(
                containerWidthPx = containerWidthPx,
                containerHeightPx = containerHeightPx,
                contentWidth = contentRefW,
                contentHeight = contentRefH
            )
            val contentWidthDp = with(density) { displayedRect.widthPx.toDp() }
            val contentHeightDp = with(density) { displayedRect.heightPx.toDp() }

            Box(
                modifier = Modifier
                    .offset {
                        IntOffset(
                            x = displayedRect.leftPx.roundToInt(),
                            y = displayedRect.topPx.roundToInt()
                        )
                    }
                    .size(width = contentWidthDp, height = contentHeightDp)
                    .onGloballyPositioned { coords ->
                        onContentPositioned(coords)
                    }
            ) {
                if (activeBitmap != null) {
                    Image(
                        bitmap = activeBitmap.asImageBitmap(),
                        contentDescription = stringResource(
                            R.string.viewer_page_counter,
                            pageIndex + 1,
                            pageCount
                        ),
                        // Box dimensions already match activeBitmap's exact aspect ratio via
                        // computeDisplayedContentRect, so FillBounds renders 1:1 with zero drift.
                        contentScale = ContentScale.FillBounds,
                        modifier = Modifier.fillMaxSize()
                    )
                } else if (errorMessage != null) {
                    // Recoverable per-page render error state on clean paper surface
                    Column(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(PdfPagePaperSurface)
                            .padding(10.dp)
                            .testTag("viewer_page_error_$pageIndex"),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.Center
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.ErrorOutline,
                            contentDescription = null,
                            tint = PdfPagePaperErrorInk,
                            modifier = Modifier.size(22.dp)
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                        Text(
                            text = stringResource(R.string.viewer_page_render_failed, pageIndex + 1),
                            style = MaterialTheme.typography.labelMedium,
                            color = PdfPagePaperMutedInk,
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(6.dp))
                        OutlinedButton(
                            onClick = onRetryRender,
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = PdfPagePaperMutedInk
                            ),
                            border = BorderStroke(1.dp, PdfPagePaperMutedInk.copy(alpha = 0.45f)),
                            modifier = Modifier
                                .heightIn(min = 48.dp)
                                .testTag("viewer_page_retry_$pageIndex")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Refresh,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp)
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(text = stringResource(R.string.viewer_page_retry))
                        }
                    }
                } else {
                    // Clean light paper loading skeleton while page renders (never dark/number-only blank box)
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(PdfPagePaperSurface)
                            .padding(horizontal = 20.dp, vertical = 22.dp)
                            .testTag("viewer_page_loading_$pageIndex")
                    ) {
                        Column(
                            modifier = Modifier.fillMaxWidth(),
                            verticalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(0.55f)
                                    .height(10.dp)
                                    .background(PdfPageSkeletonBar, RoundedCornerShape(4.dp))
                            )
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(0.88f)
                                    .height(7.dp)
                                    .background(PdfPageSkeletonBar.copy(alpha = 0.72f), RoundedCornerShape(3.dp))
                            )
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(0.76f)
                                    .height(7.dp)
                                    .background(PdfPageSkeletonBar.copy(alpha = 0.58f), RoundedCornerShape(3.dp))
                            )
                        }
                        Column(
                            modifier = Modifier.align(Alignment.Center),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.dp,
                                color = FolioTheme.extended.accentCopper
                            )
                            Text(
                                text = stringResource(R.string.viewer_page_loading, pageIndex + 1),
                                style = MaterialTheme.typography.labelSmall,
                                color = PdfPagePaperMutedInk,
                                textAlign = TextAlign.Center
                            )
                        }
                    }
                }

                if (tiles.isNotEmpty()) {
                    PdfHighResTileLayer(
                        tiles = tiles,
                        modifier = Modifier.fillMaxSize()
                    )
                }

                if (activeSearchBoxes.isNotEmpty() || otherSearchBoxes.isNotEmpty() || isPrimaryPage) {
                    PdfSearchHighlightOverlay(
                        activeSearchMatchBoxes = activeSearchBoxes,
                        otherSearchMatchBoxes = otherSearchBoxes,
                        canvasScaleFactor = canvasScaleFactor,
                        modifier = Modifier.fillMaxSize()
                    )
                }

                if (selection != null && selection.isNonEmpty) {
                    PdfCustomTextSelectionOverlay(
                        selection = selection,
                        zoomScale = zoomScale,
                        canvasScaleFactor = canvasScaleFactor,
                        modifier = Modifier.fillMaxSize()
                    )
                }
            }
        }
    }
}
