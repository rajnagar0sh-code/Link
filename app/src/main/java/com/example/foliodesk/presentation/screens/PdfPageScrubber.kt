package com.example.foliodesk.presentation.screens

import android.graphics.Bitmap
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInParent
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.example.foliodesk.core.shared.domain.viewer.PdfPageScrubberMath
import com.example.foliodesk.presentation.state.PdfScrubberPreviewState
import com.example.foliodesk.presentation.theme.FolioTheme
import kotlinx.coroutines.delay
import kotlin.math.roundToInt

private const val SCRUBBER_IDLE_HIDE_DELAY_MS = 1400L

/**
 * FolioDesk Google Drive-style interactive vertical PDF page scrubber placed along the right edge
 * of Continuous Vertical and Two-Page Spread viewports.
 *
 * - Auto-fades when idle and reappears smoothly during scroll or thumb drag.
 * - Only captures touch events on the accessible 48dp thumb handle (and visible track while active),
 *   so canvas pinch-to-zoom, panning, and text selection near the page edge remain unobstructed.
 * - Continuously scrolls actual PDF pages DURING drag and shows a floating low-cost thumbnail
 *   preview paired with a crisp `"Page X / Y"` indicator anchored beside the thumb.
 */
@Composable
fun PdfVerticalPageScrubber(
    pageCount: Int,
    currentPageIndex: Int,
    thumbFraction: Float,
    isListScrolling: Boolean,
    previewState: PdfScrubberPreviewState,
    onScrubStart: (fraction: Float) -> Unit,
    onScrubMove: (fraction: Float) -> Unit,
    onScrubEnd: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (pageCount <= 1) return

    val density = LocalDensity.current
    var isDragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableStateOf(thumbFraction.coerceIn(0f, 1f)) }
    var isVisible by remember { mutableStateOf(false) }
    var lastObservedPage by remember { mutableStateOf(currentPageIndex) }

    val currentOnStart by rememberUpdatedState(onScrubStart)
    val currentOnMove by rememberUpdatedState(onScrubMove)
    val currentOnEnd by rememberUpdatedState(onScrubEnd)

    LaunchedEffect(isListScrolling, isDragging, currentPageIndex, thumbFraction) {
        val pageChanged = currentPageIndex != lastObservedPage
        if (pageChanged) lastObservedPage = currentPageIndex
        if (isListScrolling || isDragging) {
            isVisible = true
        } else if (pageChanged || isVisible) {
            isVisible = true
            delay(SCRUBBER_IDLE_HIDE_DELAY_MS)
            if (!isDragging && !isListScrolling) {
                isVisible = false
            }
        }
    }

    val effectiveFraction = if (isDragging) dragFraction else thumbFraction.coerceIn(0f, 1f)
    val visualAlpha by animateFloatAsState(
        targetValue = when {
            isDragging -> 1f
            isVisible -> 0.96f
            else -> 0f
        },
        animationSpec = tween(durationMillis = if (isVisible || isDragging) 140 else 280),
        label = "vertical_scrubber_alpha"
    )

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .padding(vertical = 12.dp)
    ) {
        val trackHeightPx = with(density) { maxHeight.toPx().coerceAtLeast(1f) }
        val thumbTouchWidthDp = 48.dp
        val thumbTouchHeightDp = 56.dp
        val thumbTouchHeightPx = with(density) { thumbTouchHeightDp.toPx() }
        val usableTrackPx = (trackHeightPx - thumbTouchHeightPx).coerceAtLeast(1f)
        val thumbTopPx = (effectiveFraction * usableTrackPx).coerceIn(0f, usableTrackPx)

        // Subtle track guide (strictly visible while scrolling or dragging; tap-to-jump enabled only while visible)
        if (visualAlpha > 0.02f) {
            Box(
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .fillMaxHeight()
                    .width(if (isDragging) 36.dp else 20.dp)
                    .alpha(visualAlpha)
                    .testTag("viewer_page_scrubber_rail")
            ) {
                Box(
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 6.dp)
                        .fillMaxHeight()
                        .width(3.dp)
                        .background(
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                            shape = CircleShape
                        )
                )
            }
        }

        // Accessible 48dp x 56dp draggable thumb handle positioned right at thumbTopPx.
        // Keeping pointer capture strictly on this handle guarantees touches on the page canvas
        // above/below never get stolen by the scrubber.
        val laidOutThumbTopPx = remember { floatArrayOf(0f) }
        Box(
            modifier = Modifier
                .align(Alignment.TopEnd)
                .offset { IntOffset(x = 0, y = thumbTopPx.roundToInt()) }
                .onGloballyPositioned { coords ->
                    laidOutThumbTopPx[0] = coords.positionInParent().y
                }
                .size(width = thumbTouchWidthDp, height = thumbTouchHeightDp)
                .pointerInput(pageCount, usableTrackPx) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        isDragging = true
                        isVisible = true
                        val grabOffsetY = down.position.y
                        val initialPointerTrackY = laidOutThumbTopPx[0] + down.position.y
                        dragFraction = PdfPageScrubberMath.trackCoordinateToFraction(
                            coordinatePx = initialPointerTrackY - grabOffsetY,
                            trackStartPx = 0f,
                            trackUsableLengthPx = usableTrackPx
                        )
                        currentOnStart(dragFraction)

                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id }
                                    ?: event.changes.firstOrNull()
                                    ?: break
                                if (!change.pressed) {
                                    change.consume()
                                    break
                                }
                                // Map local pointer position through actual laid-out thumb offset
                                // so rapid multi-event frames never double-count drag deltas.
                                val pointerInTrackY = laidOutThumbTopPx[0] + change.position.y
                                val nextFraction = PdfPageScrubberMath.trackCoordinateToFraction(
                                    coordinatePx = pointerInTrackY - grabOffsetY,
                                    trackStartPx = 0f,
                                    trackUsableLengthPx = usableTrackPx
                                )
                                dragFraction = nextFraction
                                currentOnMove(nextFraction)
                                change.consume()
                            }
                        } finally {
                            isDragging = false
                            currentOnEnd()
                        }
                    }
                }
                .semantics(mergeDescendants = true) {
                    contentDescription = "Page scrubber, page ${currentPageIndex + 1} of $pageCount"
                }
                .testTag("viewer_page_scrubber_thumb"),
            contentAlignment = Alignment.CenterEnd
        ) {
            val handleAlpha = if (isDragging || isVisible) visualAlpha else 0.22f
            Surface(
                shape = RoundedCornerShape(topStart = 18.dp, bottomStart = 18.dp, topEnd = 6.dp, bottomEnd = 6.dp),
                color = if (isDragging) {
                    FolioTheme.extended.accentCopper
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f)
                },
                border = BorderStroke(
                    width = 1.dp,
                    color = if (isDragging) {
                        FolioTheme.extended.accentCopper
                    } else {
                        FolioTheme.extended.accentCopper.copy(alpha = 0.55f)
                    }
                ),
                shadowElevation = if (isDragging) 6.dp else 3.dp,
                modifier = Modifier
                    .alpha(handleAlpha)
                    .padding(end = 2.dp)
                    .size(width = if (isDragging) 24.dp else 18.dp, height = 44.dp)
            ) {
                Column(
                    modifier = Modifier.fillMaxSize(),
                    verticalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterVertically),
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    val barColor = if (isDragging) {
                        Color.White.copy(alpha = 0.92f)
                    } else {
                        FolioTheme.extended.accentCopper
                    }
                    repeat(3) {
                        Box(
                            modifier = Modifier
                                .size(width = 8.dp, height = 1.8.dp)
                                .background(barColor, CircleShape)
                        )
                    }
                }
            }
        }

        // Google Drive-style floating page thumbnail + "Page X / Y" preview card anchored beside the thumb
        val previewCardHeightPx = with(density) { 126.dp.toPx() }
        val previewCardTopPx = (thumbTopPx + thumbTouchHeightPx * 0.5f - previewCardHeightPx * 0.5f)
            .coerceIn(0f, (trackHeightPx - previewCardHeightPx).coerceAtLeast(0f))

        AnimatedVisibility(
            visible = isDragging || previewState.isDragging,
            enter = fadeIn(animationSpec = tween(durationMillis = 100)),
            exit = fadeOut(animationSpec = tween(durationMillis = 180)),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .offset { IntOffset(x = with(density) { (-56).dp.roundToPx() }, y = previewCardTopPx.roundToInt()) }
        ) {
            PdfScrubberPreviewCard(
                pageIndex = previewState.targetPageIndex.coerceIn(0, pageCount - 1),
                pageCount = pageCount,
                bitmap = previewState.bitmap?.takeIf { !it.isRecycled },
                isLoading = previewState.isLoadingThumbnail
            )
        }
    }
}

/**
 * Horizontal-axis equivalent of [PdfVerticalPageScrubber] placed along the bottom edge of
 * Continuous Horizontal mode so users can scrub smoothly across horizontally-laid-out pages.
 */
@Composable
fun PdfHorizontalPageScrubber(
    pageCount: Int,
    currentPageIndex: Int,
    thumbFraction: Float,
    isListScrolling: Boolean,
    previewState: PdfScrubberPreviewState,
    onScrubStart: (fraction: Float) -> Unit,
    onScrubMove: (fraction: Float) -> Unit,
    onScrubEnd: () -> Unit,
    modifier: Modifier = Modifier
) {
    if (pageCount <= 1) return

    val density = LocalDensity.current
    var isDragging by remember { mutableStateOf(false) }
    var dragFraction by remember { mutableStateOf(thumbFraction.coerceIn(0f, 1f)) }
    var isVisible by remember { mutableStateOf(false) }
    var lastObservedPage by remember { mutableStateOf(currentPageIndex) }

    val currentOnStart by rememberUpdatedState(onScrubStart)
    val currentOnMove by rememberUpdatedState(onScrubMove)
    val currentOnEnd by rememberUpdatedState(onScrubEnd)

    LaunchedEffect(isListScrolling, isDragging, currentPageIndex, thumbFraction) {
        val pageChanged = currentPageIndex != lastObservedPage
        if (pageChanged) lastObservedPage = currentPageIndex
        if (isListScrolling || isDragging) {
            isVisible = true
        } else if (pageChanged || isVisible) {
            isVisible = true
            delay(SCRUBBER_IDLE_HIDE_DELAY_MS)
            if (!isDragging && !isListScrolling) {
                isVisible = false
            }
        }
    }

    val effectiveFraction = if (isDragging) dragFraction else thumbFraction.coerceIn(0f, 1f)
    val visualAlpha by animateFloatAsState(
        targetValue = when {
            isDragging -> 1f
            isVisible -> 0.96f
            else -> 0f
        },
        animationSpec = tween(durationMillis = if (isVisible || isDragging) 140 else 280),
        label = "horizontal_scrubber_alpha"
    )

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .padding(horizontal = 16.dp)
    ) {
        val trackWidthPx = with(density) { maxWidth.toPx().coerceAtLeast(1f) }
        val thumbTouchWidthDp = 56.dp
        val thumbTouchHeightDp = 48.dp
        val thumbTouchWidthPx = with(density) { thumbTouchWidthDp.toPx() }
        val usableTrackPx = (trackWidthPx - thumbTouchWidthPx).coerceAtLeast(1f)
        val thumbLeftPx = (effectiveFraction * usableTrackPx).coerceIn(0f, usableTrackPx)

        if (visualAlpha > 0.02f) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .fillMaxWidth()
                    .height(20.dp)
                    .alpha(visualAlpha)
                    .testTag("viewer_page_scrubber_rail")
            ) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomCenter)
                        .padding(bottom = 6.dp)
                        .fillMaxWidth()
                        .height(3.dp)
                        .background(
                            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.45f),
                            shape = CircleShape
                        )
                )
            }
        }

        val laidOutThumbLeftPx = remember { floatArrayOf(0f) }
        Box(
            modifier = Modifier
                .align(Alignment.BottomStart)
                .offset { IntOffset(x = thumbLeftPx.roundToInt(), y = 0) }
                .onGloballyPositioned { coords ->
                    laidOutThumbLeftPx[0] = coords.positionInParent().x
                }
                .size(width = thumbTouchWidthDp, height = thumbTouchHeightDp)
                .pointerInput(pageCount, usableTrackPx) {
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        down.consume()
                        isDragging = true
                        isVisible = true
                        val grabOffsetX = down.position.x
                        val initialPointerTrackX = laidOutThumbLeftPx[0] + down.position.x
                        dragFraction = PdfPageScrubberMath.trackCoordinateToFraction(
                            coordinatePx = initialPointerTrackX - grabOffsetX,
                            trackStartPx = 0f,
                            trackUsableLengthPx = usableTrackPx
                        )
                        currentOnStart(dragFraction)

                        try {
                            while (true) {
                                val event = awaitPointerEvent()
                                val change = event.changes.firstOrNull { it.id == down.id }
                                    ?: event.changes.firstOrNull()
                                    ?: break
                                if (!change.pressed) {
                                    change.consume()
                                    break
                                }
                                val pointerInTrackX = laidOutThumbLeftPx[0] + change.position.x
                                val nextFraction = PdfPageScrubberMath.trackCoordinateToFraction(
                                    coordinatePx = pointerInTrackX - grabOffsetX,
                                    trackStartPx = 0f,
                                    trackUsableLengthPx = usableTrackPx
                                )
                                dragFraction = nextFraction
                                currentOnMove(nextFraction)
                                change.consume()
                            }
                        } finally {
                            isDragging = false
                            currentOnEnd()
                        }
                    }
                }
                .semantics(mergeDescendants = true) {
                    contentDescription = "Page scrubber, page ${currentPageIndex + 1} of $pageCount"
                }
                .testTag("viewer_page_scrubber_thumb"),
            contentAlignment = Alignment.BottomCenter
        ) {
            val handleAlpha = if (isDragging || isVisible) visualAlpha else 0.22f
            Surface(
                shape = RoundedCornerShape(topStart = 18.dp, topEnd = 18.dp, bottomStart = 6.dp, bottomEnd = 6.dp),
                color = if (isDragging) {
                    FolioTheme.extended.accentCopper
                } else {
                    MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.94f)
                },
                border = BorderStroke(
                    width = 1.dp,
                    color = if (isDragging) {
                        FolioTheme.extended.accentCopper
                    } else {
                        FolioTheme.extended.accentCopper.copy(alpha = 0.55f)
                    }
                ),
                shadowElevation = if (isDragging) 6.dp else 3.dp,
                modifier = Modifier
                    .alpha(handleAlpha)
                    .padding(bottom = 2.dp)
                    .size(width = 44.dp, height = if (isDragging) 24.dp else 18.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxSize(),
                    horizontalArrangement = Arrangement.spacedBy(3.dp, Alignment.CenterHorizontally),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    val barColor = if (isDragging) {
                        Color.White.copy(alpha = 0.92f)
                    } else {
                        FolioTheme.extended.accentCopper
                    }
                    repeat(3) {
                        Box(
                            modifier = Modifier
                                .size(width = 1.8.dp, height = 8.dp)
                                .background(barColor, CircleShape)
                        )
                    }
                }
            }
        }

        val previewCardWidthPx = with(density) { 100.dp.toPx() }
        val previewCardLeftPx = (thumbLeftPx + thumbTouchWidthPx * 0.5f - previewCardWidthPx * 0.5f)
            .coerceIn(0f, (trackWidthPx - previewCardWidthPx).coerceAtLeast(0f))

        AnimatedVisibility(
            visible = isDragging || previewState.isDragging,
            enter = fadeIn(animationSpec = tween(durationMillis = 100)),
            exit = fadeOut(animationSpec = tween(durationMillis = 180)),
            modifier = Modifier
                .align(Alignment.BottomStart)
                .offset { IntOffset(x = previewCardLeftPx.roundToInt(), y = with(density) { (-56).dp.roundToPx() }) }
        ) {
            PdfScrubberPreviewCard(
                pageIndex = previewState.targetPageIndex.coerceIn(0, pageCount - 1),
                pageCount = pageCount,
                bitmap = previewState.bitmap?.takeIf { !it.isRecycled },
                isLoading = previewState.isLoadingThumbnail
            )
        }
    }
}

@Composable
private fun PdfScrubberPreviewCard(
    pageIndex: Int,
    pageCount: Int,
    bitmap: Bitmap?,
    isLoading: Boolean
) {
    val label = "Page ${pageIndex + 1} / $pageCount"
    Surface(
        shape = RoundedCornerShape(14.dp),
        color = MaterialTheme.colorScheme.surfaceContainerHigh.copy(alpha = 0.96f),
        border = BorderStroke(1.dp, FolioTheme.extended.accentCopper.copy(alpha = 0.45f)),
        shadowElevation = 8.dp,
        modifier = Modifier
            .width(100.dp)
            .semantics(mergeDescendants = true) {
                contentDescription = "Page ${pageIndex + 1} of $pageCount"
            }
            .testTag("viewer_page_scrubber_preview")
    ) {
        Column(
            modifier = Modifier.padding(6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(5.dp)
        ) {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = Color(0xFFFAF9F6),
                border = BorderStroke(0.75.dp, FolioTheme.extended.subtleBorder),
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(0.78f)
            ) {
                Box(
                    modifier = Modifier.fillMaxSize(),
                    contentAlignment = Alignment.Center
                ) {
                    if (bitmap != null) {
                        Image(
                            bitmap = bitmap.asImageBitmap(),
                            contentDescription = null,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier.fillMaxSize()
                        )
                    } else if (isLoading) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(16.dp),
                            strokeWidth = 1.8.dp,
                            color = FolioTheme.extended.accentCopper
                        )
                    } else {
                        Column(
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(8.dp),
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(0.62f)
                                    .height(5.dp)
                                    .background(Color(0xFFE6E3DA), RoundedCornerShape(2.dp))
                            )
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(0.90f)
                                    .height(4.dp)
                                    .background(Color(0xFFECEAE2), RoundedCornerShape(2.dp))
                            )
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth(0.78f)
                                    .height(4.dp)
                                    .background(Color(0xFFECEAE2), RoundedCornerShape(2.dp))
                            )
                        }
                    }
                }
            }

            Surface(
                shape = RoundedCornerShape(percent = 50),
                color = FolioTheme.extended.accentCopper,
                contentColor = Color.White
            ) {
                Text(
                    text = label,
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    modifier = Modifier
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                        .testTag("viewer_page_scrubber_preview_label")
                )
            }
        }
    }
}
