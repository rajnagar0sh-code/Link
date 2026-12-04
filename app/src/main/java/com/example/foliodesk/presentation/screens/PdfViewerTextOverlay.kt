package com.example.foliodesk.presentation.screens

import android.graphics.Paint
import android.graphics.RectF
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.SelectAll
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.foliodesk.core.shared.domain.viewer.PdfTextSelectionState
import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import com.example.foliodesk.platform.android.pdf.PdfRenderedTile
import com.example.foliodesk.presentation.theme.FolioTheme
import kotlin.math.hypot

/**
 * Progressive high-resolution tile layer drawn inside the ONE shared page-local coordinate
 * container. Uses floating-point `RectF` native canvas draws with a tiny sub-pixel bleed so
 * adjacent tiles render crisply with zero seam lines at zoom levels up to 8x.
 */
@Composable
fun PdfHighResTileLayer(
    tiles: List<PdfRenderedTile>,
    modifier: Modifier = Modifier
) {
    val tilePaint = remember {
        Paint(Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
    }
    val reusableDst = remember { RectF() }

    Canvas(
        modifier = modifier
            .fillMaxSize()
            .testTag("viewer_highres_tile_layer")
    ) {
        val pageW = size.width
        val pageH = size.height
        if (pageW <= 1f || pageH <= 1f) return@Canvas

        // Tiny sub-pixel overlap in page-local coords eliminates hairline seams between tiles at 8x
        val seamBleed = 0.25f

        drawIntoCanvas { canvas ->
            val nativeCanvas = canvas.nativeCanvas
            for (tile in tiles) {
                val bmp = tile.bitmap
                if (bmp.isRecycled) continue
                val r = tile.normalizedRect
                val left = (r.left * pageW - seamBleed).coerceAtLeast(0f)
                val top = (r.top * pageH - seamBleed).coerceAtLeast(0f)
                val right = (r.right * pageW + seamBleed).coerceAtMost(pageW)
                val bottom = (r.bottom * pageH + seamBleed).coerceAtMost(pageH)
                if (right <= left || bottom <= top) continue
                reusableDst.set(left, top, right, bottom)
                nativeCanvas.drawBitmap(bmp, null, reusableDst, tilePaint)
            }
        }
    }
}

/**
 * Pure Compose Canvas overlay dedicated strictly to in-document search result highlighting.
 * Lives inside the exact same page-local coordinate space as the PDF page, high-res tiles,
 * and geometry-accurate custom text selection overlay, staying locked from 1x up to 8x zoom.
 */
@Composable
fun PdfSearchHighlightOverlay(
    activeSearchMatchBoxes: List<OcrBoundingBox>,
    otherSearchMatchBoxes: List<OcrBoundingBox>,
    canvasScaleFactor: Float = 1f,
    modifier: Modifier = Modifier
) {
    val activeHighlightFill = FolioTheme.extended.accentCopper.copy(alpha = 0.34f)
    val activeHighlightStroke = FolioTheme.extended.accentCopper
    val secondaryHighlightFill = FolioTheme.extended.notice.copy(alpha = 0.18f)

    Canvas(
        modifier = modifier
            .fillMaxSize()
            .testTag("viewer_highlight_canvas")
    ) {
        val w = size.width
        val h = size.height
        val invScale = (1f / canvasScaleFactor.coerceAtLeast(0.5f)).coerceIn(0.125f, 1.5f)
        val cornerPx = 3f * invScale

        for (box in otherSearchMatchBoxes) {
            if (!box.isValid) continue
            val left = box.left * w
            val top = box.top * h
            val rectW = (box.width * w).coerceAtLeast(3f * invScale)
            val rectH = (box.height * h).coerceAtLeast(3f * invScale)
            drawRoundRect(
                color = secondaryHighlightFill,
                topLeft = Offset(left, top),
                size = Size(rectW, rectH),
                cornerRadius = CornerRadius(cornerPx, cornerPx)
            )
        }

        for (box in activeSearchMatchBoxes) {
            if (!box.isValid) continue
            val padX = 2.0f * invScale
            val padY = 1.5f * invScale
            val left = (box.left * w - padX).coerceAtLeast(0f)
            val top = (box.top * h - padY).coerceAtLeast(0f)
            val rectW = (box.width * w + padX * 2f).coerceAtMost(w - left).coerceAtLeast(4f * invScale)
            val rectH = (box.height * h + padY * 2f).coerceAtMost(h - top).coerceAtLeast(4f * invScale)
            drawRoundRect(
                color = activeHighlightFill,
                topLeft = Offset(left, top),
                size = Size(rectW, rectH),
                cornerRadius = CornerRadius(4f * invScale, 4f * invScale)
            )
            drawRoundRect(
                color = activeHighlightStroke,
                topLeft = Offset(left, top),
                size = Size(rectW, rectH),
                cornerRadius = CornerRadius(4f * invScale, 4f * invScale),
                style = Stroke(width = 1.8f * invScale)
            )
        }
    }
}

/**
 * Geometry-accurate custom Compose text selection overlay rendered directly inside the shared
 * page-local coordinate space (`0..pageW`, `0..pageH`).
 *
 * - Draws translucent selection highlight rectangles directly from extracted glyph/grapheme/word
 *   boxes so highlights stay pixel-aligned with the PDF glyphs at 1x–8x zoom, pan, rotation,
 *   cropBox, tile replacement, and continuous multi-page scrolling.
 * - Draws crisp start and end teardrop handles scaled inversely with [zoomScale] so handles remain
 *   ergonomic and never balloon or shrink away as the user zooms.
 */
@Composable
fun PdfCustomTextSelectionOverlay(
    selection: PdfTextSelectionState?,
    zoomScale: Float,
    canvasScaleFactor: Float = zoomScale,
    modifier: Modifier = Modifier
) {
    val highlightFill = Color(0x521A73E8)
    val handleColor = Color(0xFF1A73E8)
    val handleBorder = Color.White

    Canvas(
        modifier = modifier
            .fillMaxSize()
            .testTag("viewer_custom_text_selection_overlay")
    ) {
        val active = selection ?: return@Canvas
        if (!active.isNonEmpty) return@Canvas
        val w = size.width
        val h = size.height
        if (w <= 1f || h <= 1f) return@Canvas

        // In graphicsLayer-scaled Single Page mode, canvasScaleFactor == displayZoomScale;
        // in layout-sized Continuous/Spread modes, canvasScaleFactor == 1f so handles keep
        // constant physical dp size across 0.5x–8.0x without shrinking away or ballooning.
        val invZoom = (1f / canvasScaleFactor.coerceAtLeast(0.5f)).coerceIn(0.125f, 1.5f)

        // 1. Tight per-line highlight boxes matching real extracted text geometry
        for (box in active.highlightBoxes) {
            if (!box.isValid) continue
            val left = (box.left * w).coerceIn(0f, w)
            val top = (box.top * h).coerceIn(0f, h)
            val rectW = (box.width * w).coerceAtLeast(3f * invZoom).coerceAtMost(w - left)
            val rectH = (box.height * h).coerceAtLeast(3f * invZoom).coerceAtMost(h - top)
            drawRoundRect(
                color = highlightFill,
                topLeft = Offset(left, top),
                size = Size(rectW, rectH),
                cornerRadius = CornerRadius(2.5f * invZoom, 2.5f * invZoom)
            )
        }

        // 2. Start & End teardrop handles anchored precisely at the selection endpoints
        val handleRadius = (7.5f * density * invZoom).coerceIn(2.5f, 28f)
        val stemWidth = (1.8f * density * invZoom).coerceIn(0.8f, 5f)
        val firstBox = active.highlightBoxes.firstOrNull()
        val lastBox = active.highlightBoxes.lastOrNull()

        val startX = (active.startHandlePoint.first * w).coerceIn(0f, w)
        val startBottomY = (active.startHandlePoint.second * h).coerceIn(0f, h)
        val startTopY = ((firstBox?.top ?: active.startHandlePoint.second) * h).coerceIn(0f, startBottomY)

        drawLine(
            color = handleColor,
            start = Offset(startX, startTopY),
            end = Offset(startX, startBottomY),
            strokeWidth = stemWidth
        )
        drawTeardropHandle(
            tip = Offset(startX, startBottomY),
            radius = handleRadius,
            pointLeft = true,
            fillColor = handleColor,
            strokeColor = handleBorder,
            strokeWidth = (1.2f * density * invZoom).coerceIn(0.8f, 3f)
        )

        val endX = (active.endHandlePoint.first * w).coerceIn(0f, w)
        val endBottomY = (active.endHandlePoint.second * h).coerceIn(0f, h)
        val endTopY = ((lastBox?.top ?: active.endHandlePoint.second) * h).coerceIn(0f, endBottomY)

        drawLine(
            color = handleColor,
            start = Offset(endX, endTopY),
            end = Offset(endX, endBottomY),
            strokeWidth = stemWidth
        )
        drawTeardropHandle(
            tip = Offset(endX, endBottomY),
            radius = handleRadius,
            pointLeft = false,
            fillColor = handleColor,
            strokeColor = handleBorder,
            strokeWidth = (1.2f * density * invZoom).coerceIn(0.8f, 3f)
        )
    }
}

private fun androidx.compose.ui.graphics.drawscope.DrawScope.drawTeardropHandle(
    tip: Offset,
    radius: Float,
    pointLeft: Boolean,
    fillColor: Color,
    strokeColor: Color,
    strokeWidth: Float
) {
    val cx = if (pointLeft) tip.x - radius * 0.72f else tip.x + radius * 0.72f
    val cy = tip.y + radius * 1.05f
    val path = Path().apply {
        moveTo(tip.x, tip.y)
        if (pointLeft) {
            lineTo(cx + radius * 0.65f, cy - radius * 0.35f)
            lineTo(cx - radius * 0.65f, cy - radius * 0.35f)
        } else {
            lineTo(cx - radius * 0.65f, cy - radius * 0.35f)
            lineTo(cx + radius * 0.65f, cy - radius * 0.35f)
        }
        close()
    }
    drawPath(path = path, color = fillColor)
    drawCircle(color = fillColor, radius = radius, center = Offset(cx, cy))
    drawCircle(
        color = strokeColor,
        radius = radius,
        center = Offset(cx, cy),
        style = Stroke(width = strokeWidth)
    )
}

enum class SelectionHandleHit {
    START,
    END
}

/**
 * Pure hit-test determining whether a viewport touch point `(touchX, touchY)` falls within
 * the >= 48dp accessible hit area of the active selection's start or end handle.
 */
fun hitTestSelectionHandleInViewport(
    selection: PdfTextSelectionState,
    pageRectInViewport: androidx.compose.ui.geometry.Rect,
    touchX: Float,
    touchY: Float,
    hitRadiusPx: Float
): SelectionHandleHit? {
    val pageW = pageRectInViewport.width
    val pageH = pageRectInViewport.height
    if (pageW <= 1f || pageH <= 1f) return null

    val handleOffsetY = (hitRadiusPx * 0.35f).coerceAtMost(24f)
    val startCenterX = pageRectInViewport.left + selection.startHandlePoint.first * pageW - handleOffsetY * 0.45f
    val startCenterY = pageRectInViewport.top + selection.startHandlePoint.second * pageH + handleOffsetY
    val endCenterX = pageRectInViewport.left + selection.endHandlePoint.first * pageW + handleOffsetY * 0.45f
    val endCenterY = pageRectInViewport.top + selection.endHandlePoint.second * pageH + handleOffsetY

    val distStart = hypot(touchX - startCenterX, touchY - startCenterY)
    val distEnd = hypot(touchX - endCenterX, touchY - endCenterY)

    return when {
        distStart <= hitRadiusPx && distStart <= distEnd -> SelectionHandleHit.START
        distEnd <= hitRadiusPx -> SelectionHandleHit.END
        else -> null
    }
}

/**
 * Responsive, width-constrained contextual selection action bar.
 *
 * - Strictly respects available viewport width and safe margins (`horizontal = 12.dp`) with zero
 *   horizontal scrolling and zero right-edge button clipping.
 * - On compact/phone widths (`< 460.dp`): displays primary actions (`Copy`, `Select All`, `Search`)
 *   inline alongside an accessible 48dp overflow button revealing `Share` and `Clear`.
 * - On wide/tablet/landscape widths (`>= 460.dp`): displays all five actions inline cleanly.
 * - Never blocks or disables top toolbar actions, Search, Layout selector, Zoom controls,
 *   Page Slider, Thumbnails, or More menu.
 */
@Composable
fun PdfSelectionActionBar(
    onCopy: () -> Unit,
    onSelectAll: () -> Unit,
    onSearch: () -> Unit,
    onShare: () -> Unit,
    onClear: () -> Unit,
    modifier: Modifier = Modifier
) {
    var overflowExpanded by remember { mutableStateOf(false) }

    BoxWithConstraints(
        modifier = modifier,
        contentAlignment = Alignment.Center
    ) {
        val safeBarMaxWidth = (maxWidth - 8.dp).coerceAtLeast(220.dp)
        val showAllInline = safeBarMaxWidth >= 460.dp
        val isUltraCompact = safeBarMaxWidth < 330.dp

        Surface(
            shape = RoundedCornerShape(24.dp),
            color = MaterialTheme.colorScheme.surfaceContainerHigh,
            border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
            shadowElevation = 4.dp,
            modifier = Modifier
                .widthIn(max = safeBarMaxWidth)
                .testTag("viewer_selection_action_bar")
        ) {
            Row(
                modifier = Modifier.padding(horizontal = if (isUltraCompact) 4.dp else 6.dp, vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(if (isUltraCompact) 0.dp else 2.dp)
            ) {
                SelectionActionButton(
                    label = stringResource(R.string.viewer_selection_copy),
                    icon = Icons.Outlined.ContentCopy,
                    compact = isUltraCompact,
                    onClick = onCopy,
                    testTag = "viewer_selection_copy_button"
                )
                SelectionActionButton(
                    label = stringResource(R.string.viewer_selection_select_all),
                    icon = Icons.Outlined.SelectAll,
                    compact = isUltraCompact,
                    showIcon = !isUltraCompact,
                    onClick = onSelectAll,
                    testTag = "viewer_selection_select_all_button"
                )
                SelectionActionButton(
                    label = stringResource(R.string.viewer_selection_search),
                    icon = Icons.Outlined.Search,
                    compact = isUltraCompact,
                    onClick = onSearch,
                    testTag = "viewer_selection_search_button"
                )

                if (showAllInline) {
                    SelectionActionButton(
                        label = stringResource(R.string.viewer_selection_share),
                        icon = Icons.Outlined.Share,
                        compact = false,
                        onClick = onShare,
                        testTag = "viewer_selection_share_button"
                    )
                    SelectionActionButton(
                        label = stringResource(R.string.viewer_selection_clear),
                        icon = Icons.Outlined.Close,
                        compact = false,
                        onClick = onClear,
                        testTag = "viewer_selection_clear_button"
                    )
                } else {
                    Box {
                        IconButton(
                            onClick = { overflowExpanded = true },
                            modifier = Modifier
                                .size(48.dp)
                                .testTag("viewer_selection_overflow_button")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.MoreVert,
                                contentDescription = stringResource(R.string.viewer_selection_more_actions),
                                tint = MaterialTheme.colorScheme.onSurface
                            )
                        }

                        DropdownMenu(
                            expanded = overflowExpanded,
                            onDismissRequest = { overflowExpanded = false },
                            modifier = Modifier.testTag("viewer_selection_overflow_menu")
                        ) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.viewer_selection_share)) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Outlined.Share,
                                        contentDescription = null
                                    )
                                },
                                onClick = {
                                    overflowExpanded = false
                                    onShare()
                                },
                                modifier = Modifier.testTag("viewer_selection_share_button")
                            )
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.viewer_selection_clear)) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Outlined.Close,
                                        contentDescription = null
                                    )
                                },
                                onClick = {
                                    overflowExpanded = false
                                    onClear()
                                },
                                modifier = Modifier.testTag("viewer_selection_clear_button")
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SelectionActionButton(
    label: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    compact: Boolean = false,
    showIcon: Boolean = true,
    onClick: () -> Unit,
    testTag: String
) {
    TextButton(
        onClick = onClick,
        contentPadding = PaddingValues(
            horizontal = if (compact) 6.dp else 8.dp,
            vertical = 4.dp
        ),
        modifier = Modifier
            .heightIn(min = 48.dp)
            .testTag(testTag)
    ) {
        if (showIcon) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                modifier = Modifier
                    .padding(end = if (compact) 3.dp else 4.dp)
                    .size(16.dp)
            )
        }
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            softWrap = false
        )
    }
}
