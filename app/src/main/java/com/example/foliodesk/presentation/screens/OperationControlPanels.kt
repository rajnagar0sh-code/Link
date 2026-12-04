package com.example.foliodesk.presentation.screens

import android.graphics.Bitmap
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.PictureAsPdf
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.RotateRight
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.foliodesk.core.shared.domain.model.DocumentItem
import com.example.foliodesk.core.shared.processing.CompressionLevel
import com.example.foliodesk.core.shared.processing.RotationAngle
import com.example.foliodesk.core.shared.processing.SplitPlanResult
import com.example.foliodesk.presentation.components.StatusPill
import com.example.foliodesk.presentation.components.formatByteSize
import com.example.foliodesk.presentation.state.OrganizePageItem
import com.example.foliodesk.presentation.state.PdfOperationUiState
import com.example.foliodesk.presentation.state.SplitUiTab
import com.example.foliodesk.presentation.theme.FolioTheme

@Composable
fun MergeOrderPanel(
    documents: List<DocumentItem>,
    pageCountsByUri: Map<String, Int>,
    onMoveUp: (Int) -> Unit,
    onMoveDown: (Int) -> Unit,
    onRemove: (Int) -> Unit
) {
    val totalPages = documents.sumOf { pageCountsByUri[it.uriReference] ?: it.metadata.pageCount ?: 0 }

    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Merge Order (${documents.size} document${if (documents.size == 1) "" else "s"})",
                style = MaterialTheme.typography.titleMedium,
                color = MaterialTheme.colorScheme.onSurface
            )
            if (totalPages > 0) {
                StatusPill(
                    text = "Expected: $totalPages pages",
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                )
            }
        }

        documents.forEachIndexed { index, doc ->
            val pages = pageCountsByUri[doc.uriReference] ?: doc.metadata.pageCount
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("merge_item_$index"),
                color = MaterialTheme.colorScheme.surface,
                border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
                shape = MaterialTheme.shapes.medium
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    StatusPill(
                        text = "#${index + 1}",
                        containerColor = FolioTheme.extended.accentCopperContainer,
                        contentColor = FolioTheme.extended.accentCopper
                    )
                    Spacer(modifier = Modifier.width(10.dp))
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = doc.metadata.fileName,
                            style = MaterialTheme.typography.titleSmall,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        val info = buildString {
                            append(formatByteSize(doc.metadata.sizeBytes))
                            if (pages != null) append(" · $pages page(s)")
                        }
                        Text(
                            text = info,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    IconButton(
                        onClick = { onMoveUp(index) },
                        enabled = index > 0,
                        modifier = Modifier.testTag("merge_up_$index")
                    ) {
                        Icon(Icons.Outlined.ArrowUpward, contentDescription = "Move up")
                    }
                    IconButton(
                        onClick = { onMoveDown(index) },
                        enabled = index < documents.lastIndex,
                        modifier = Modifier.testTag("merge_down_$index")
                    ) {
                        Icon(Icons.Outlined.ArrowDownward, contentDescription = "Move down")
                    }
                    IconButton(
                        onClick = { onRemove(index) },
                        modifier = Modifier.testTag("merge_remove_$index")
                    ) {
                        Icon(Icons.Outlined.Close, contentDescription = "Remove from merge")
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun SplitConfigPanel(
    uiState: PdfOperationUiState,
    onSelectTab: (SplitUiTab) -> Unit,
    onRangeChange: (String) -> Unit,
    onToggleOverlapping: (Boolean) -> Unit,
    onToggleSplitAfterPage: (Int) -> Unit
) {
    val totalPages = uiState.inspectedSource?.pageCount ?: return
    val planResult = uiState.computeSplitPlan()

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(
            text = "Split Mode",
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
        )

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            SplitUiTab.entries.forEach { tab ->
                FilterChip(
                    selected = uiState.splitTab == tab,
                    onClick = { onSelectTab(tab) },
                    label = { Text(tab.label, maxLines = 1, overflow = TextOverflow.Ellipsis) },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("split_tab_${tab.name.lowercase()}")
                )
            }
        }

        when (uiState.splitTab) {
            SplitUiTab.INDIVIDUAL -> {
                Text(
                    text = "Every page in this $totalPages-page PDF will be exported as its own verified single-page PDF.",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            SplitUiTab.RANGES -> {
                OutlinedTextField(
                    value = uiState.splitRangeInput,
                    onValueChange = onRangeChange,
                    label = { Text("Custom Page Ranges (1..$totalPages)") },
                    placeholder = { Text("e.g., 1-2, 3-5, 6") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("split_range_input")
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Allow overlapping page ranges",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Switch(
                        checked = uiState.splitAllowOverlapping,
                        onCheckedChange = onToggleOverlapping,
                        modifier = Modifier.testTag("split_overlap_toggle")
                    )
                }
            }

            SplitUiTab.POSITIONS -> {
                if (totalPages < 2) {
                    Text(
                        text = "At least 2 pages are required to choose split break positions.",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.error
                    )
                } else {
                    Text(
                        text = "Tap where to cut after a page:",
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        for (p in 1 until totalPages) {
                            FilterChip(
                                selected = p in uiState.splitAfterOneBasedPages,
                                onClick = { onToggleSplitAfterPage(p) },
                                label = { Text("After p.$p") },
                                modifier = Modifier.testTag("split_pos_$p")
                            )
                        }
                    }
                }
            }
        }

        // Mandatory pre-processing output count preview
        if (planResult is SplitPlanResult.Planned) {
            Surface(
                color = FolioTheme.extended.successContainer.copy(alpha = 0.7f),
                border = BorderStroke(1.dp, FolioTheme.extended.success.copy(alpha = 0.35f)),
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("split_output_count_banner")
            ) {
                Column(
                    modifier = Modifier.padding(12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Text(
                        text = "Will generate exactly ${planResult.parts.size} output PDF file(s)",
                        style = MaterialTheme.typography.titleSmall,
                        color = FolioTheme.extended.success
                    )
                    val summary = planResult.parts.take(6).joinToString("  ·  ") { part ->
                        val pages = part.zeroBasedPageIndices
                        if (pages.size == 1) "p.${pages.first() + 1}"
                        else "p.${pages.first() + 1}-${pages.last() + 1} (${pages.size}p)"
                    } + if (planResult.parts.size > 6) "  …" else ""
                    Text(
                        text = summary,
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }
            }
        }
    }
}

@Composable
fun RemovePagesPanel(
    uiState: PdfOperationUiState,
    onTogglePage: (Int) -> Unit,
    onRequestThumbnail: (Int) -> Unit
) {
    val totalPages = uiState.inspectedSource?.pageCount ?: return
    val remaining = (totalPages - uiState.pagesToRemove.size).coerceAtLeast(0)

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Tap pages to mark for removal",
                style = MaterialTheme.typography.titleMedium
            )
            StatusPill(
                text = "Keeping $remaining of $totalPages",
                containerColor = if (remaining > 0) FolioTheme.extended.successContainer else MaterialTheme.colorScheme.errorContainer,
                contentColor = if (remaining > 0) FolioTheme.extended.success else MaterialTheme.colorScheme.error
            )
        }

        PageThumbnailGrid(
            pageCount = totalPages,
            thumbnails = uiState.thumbnails,
            onRequestThumbnail = onRequestThumbnail
        ) { pageIdx, bitmap ->
            val marked = pageIdx in uiState.pagesToRemove
            PageThumbnailTile(
                pageNumber = pageIdx + 1,
                bitmap = bitmap,
                rotationPreviewDegrees = 0,
                badgeText = if (marked) "REMOVE" else null,
                isDestructiveSelected = marked,
                isPrimarySelected = false,
                onClick = { onTogglePage(pageIdx) },
                modifier = Modifier.testTag("remove_page_tile_$pageIdx")
            )
        }
    }
}

@Composable
fun ExtractPagesPanel(
    uiState: PdfOperationUiState,
    onTogglePage: (Int) -> Unit,
    onRangeInputChange: (String) -> Unit,
    onRequestThumbnail: (Int) -> Unit
) {
    val totalPages = uiState.inspectedSource?.pageCount ?: return

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Select pages in desired output order",
                style = MaterialTheme.typography.titleMedium
            )
            StatusPill(
                text = "${uiState.orderedPagesToExtract.size} selected",
                containerColor = FolioTheme.extended.accentCopperContainer,
                contentColor = FolioTheme.extended.accentCopper
            )
        }

        OutlinedTextField(
            value = uiState.extractRangeInput,
            onValueChange = onRangeInputChange,
            label = { Text("Pages or Ranges (e.g. 3, 1, 5-7)") },
            singleLine = true,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("extract_range_input")
        )

        PageThumbnailGrid(
            pageCount = totalPages,
            thumbnails = uiState.thumbnails,
            onRequestThumbnail = onRequestThumbnail
        ) { pageIdx, bitmap ->
            val orderPos = uiState.orderedPagesToExtract.indexOf(pageIdx)
            val isSelected = orderPos >= 0
            PageThumbnailTile(
                pageNumber = pageIdx + 1,
                bitmap = bitmap,
                rotationPreviewDegrees = 0,
                badgeText = if (isSelected) "#${orderPos + 1}" else null,
                isDestructiveSelected = false,
                isPrimarySelected = isSelected,
                onClick = { onTogglePage(pageIdx) },
                modifier = Modifier.testTag("extract_page_tile_$pageIdx")
            )
        }
    }
}

@Composable
fun OrganizePagesPanel(
    items: List<OrganizePageItem>,
    thumbnails: Map<Int, Bitmap>,
    onMove: (Int, Int) -> Unit,
    onRotate: (Int) -> Unit,
    onDelete: (Int) -> Unit,
    onReset: () -> Unit,
    onRequestThumbnail: (Int) -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Text(
                text = "Reorder, Rotate, or Remove (${items.size} pages)",
                style = MaterialTheme.typography.titleMedium
            )
            TextButton(onClick = onReset, modifier = Modifier.testTag("organize_reset_button")) {
                Icon(Icons.Outlined.Refresh, contentDescription = null, modifier = Modifier.size(16.dp))
                Spacer(modifier = Modifier.width(4.dp))
                Text("Reset")
            }
        }

        items.chunked(2).forEachIndexed { rowIndex, rowItems ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                rowItems.forEachIndexed { colIndex, item ->
                    val globalIndex = rowIndex * 2 + colIndex
                    LaunchedEffect(item.sourcePageIndex) {
                        onRequestThumbnail(item.sourcePageIndex)
                    }
                    Surface(
                        modifier = Modifier
                            .weight(1f)
                            .testTag("organize_card_$globalIndex"),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
                        shape = MaterialTheme.shapes.medium
                    ) {
                        Column(
                            modifier = Modifier.padding(10.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = "Pos ${globalIndex + 1} (Src p.${item.sourcePageIndex + 1})",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                if (item.addedRotationDegrees != 0) {
                                    StatusPill(
                                        text = "+${item.addedRotationDegrees}°",
                                        containerColor = FolioTheme.extended.accentCopperContainer,
                                        contentColor = FolioTheme.extended.accentCopper
                                    )
                                }
                            }

                            ThumbnailPreviewBox(
                                bitmap = thumbnails[item.sourcePageIndex],
                                pageNumber = item.sourcePageIndex + 1,
                                rotationDegrees = item.addedRotationDegrees
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                IconButton(
                                    onClick = { onMove(globalIndex, globalIndex - 1) },
                                    enabled = globalIndex > 0,
                                    modifier = Modifier
                                        .size(36.dp)
                                        .testTag("organize_left_$globalIndex")
                                ) {
                                    Icon(Icons.AutoMirrored.Outlined.KeyboardArrowLeft, contentDescription = "Move earlier")
                                }
                                IconButton(
                                    onClick = { onRotate(globalIndex) },
                                    modifier = Modifier
                                        .size(36.dp)
                                        .testTag("organize_rotate_$globalIndex")
                                ) {
                                    Icon(Icons.Outlined.RotateRight, contentDescription = "Rotate 90 degrees")
                                }
                                IconButton(
                                    onClick = { onDelete(globalIndex) },
                                    enabled = items.size > 1,
                                    modifier = Modifier
                                        .size(36.dp)
                                        .testTag("organize_delete_$globalIndex")
                                ) {
                                    Icon(Icons.Outlined.DeleteOutline, contentDescription = "Remove page")
                                }
                                IconButton(
                                    onClick = { onMove(globalIndex, globalIndex + 1) },
                                    enabled = globalIndex < items.lastIndex,
                                    modifier = Modifier
                                        .size(36.dp)
                                        .testTag("organize_right_$globalIndex")
                                ) {
                                    Icon(Icons.AutoMirrored.Outlined.KeyboardArrowRight, contentDescription = "Move later")
                                }
                            }
                        }
                    }
                }
                if (rowItems.size == 1) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
fun RotatePdfPanel(
    uiState: PdfOperationUiState,
    onSelectAngle: (RotationAngle) -> Unit,
    onSetRotateAll: (Boolean) -> Unit,
    onTogglePage: (Int) -> Unit,
    onRequestThumbnail: (Int) -> Unit
) {
    val totalPages = uiState.inspectedSource?.pageCount ?: return

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Text(text = "Rotation Angle", style = MaterialTheme.typography.titleMedium)
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            RotationAngle.entries.forEach { angle ->
                FilterChip(
                    selected = uiState.rotationAngle == angle,
                    onClick = { onSelectAngle(angle) },
                    label = { Text(angle.label) },
                    modifier = Modifier
                        .weight(1f)
                        .testTag("rotate_angle_${angle.degrees}")
                )
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            FilterChip(
                selected = uiState.rotateAllPages,
                onClick = { onSetRotateAll(true) },
                label = { Text("All $totalPages Pages") },
                modifier = Modifier
                    .weight(1f)
                    .testTag("rotate_scope_all")
            )
            FilterChip(
                selected = !uiState.rotateAllPages,
                onClick = { onSetRotateAll(false) },
                label = { Text("Selected (${uiState.pagesToRotate.size})") },
                modifier = Modifier
                    .weight(1f)
                    .testTag("rotate_scope_selected")
            )
        }

        if (!uiState.rotateAllPages) {
            Text(
                text = "Tap individual pages to rotate:",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            PageThumbnailGrid(
                pageCount = totalPages,
                thumbnails = uiState.thumbnails,
                onRequestThumbnail = onRequestThumbnail
            ) { pageIdx, bitmap ->
                val selected = pageIdx in uiState.pagesToRotate
                PageThumbnailTile(
                    pageNumber = pageIdx + 1,
                    bitmap = bitmap,
                    rotationPreviewDegrees = if (selected) uiState.rotationAngle.degrees else 0,
                    badgeText = if (selected) "+${uiState.rotationAngle.degrees}°" else null,
                    isDestructiveSelected = false,
                    isPrimarySelected = selected,
                    onClick = { onTogglePage(pageIdx) },
                    modifier = Modifier.testTag("rotate_page_tile_$pageIdx")
                )
            }
        }
    }
}

@Composable
fun CompressPdfPanel(
    uiState: PdfOperationUiState,
    onSelectLevel: (CompressionLevel) -> Unit
) {
    val info = uiState.inspectedSource ?: return
    val doc = uiState.selectedDocuments.firstOrNull()

    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainer,
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(4.dp)
            ) {
                Text(
                    text = "Source Analysis",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                Text(
                    text = "Original Size: ${formatByteSize(doc?.metadata?.sizeBytes ?: info.sizeBytes)} · ${info.pageCount} page(s) · ${info.embeddedImageCount} embedded image(s)",
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                Text(
                    text = "Text and vector graphics are preserved without rasterization. Already-optimized PDFs may see minimal reduction.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }

        Text(text = "Compression Level", style = MaterialTheme.typography.titleMedium)

        CompressionLevel.entries.forEach { level ->
            val selected = uiState.compressionLevel == level
            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.medium)
                    .clickable { onSelectLevel(level) }
                    .testTag("compress_level_${level.id}"),
                color = if (selected) FolioTheme.extended.accentCopperContainer.copy(alpha = 0.55f) else MaterialTheme.colorScheme.surface,
                border = BorderStroke(
                    width = if (selected) 1.5.dp else 1.dp,
                    color = if (selected) FolioTheme.extended.accentCopper else FolioTheme.extended.subtleBorder
                ),
                shape = MaterialTheme.shapes.medium
            ) {
                Column(
                    modifier = Modifier.padding(14.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = level.displayName,
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        StatusPill(
                            text = "Max ${level.maxImageDimensionPx}px · Q${(level.jpegQuality * 100).toInt()}",
                            containerColor = MaterialTheme.colorScheme.surfaceContainer,
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Text(
                        text = level.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun PageThumbnailGrid(
    pageCount: Int,
    thumbnails: Map<Int, Bitmap>,
    onRequestThumbnail: (Int) -> Unit,
    tileContent: @Composable (pageIndex: Int, bitmap: Bitmap?) -> Unit
) {
    val indices = (0 until pageCount).toList()
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        indices.chunked(3).forEach { row ->
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                row.forEach { pageIdx ->
                    LaunchedEffect(pageIdx) { onRequestThumbnail(pageIdx) }
                    Box(modifier = Modifier.weight(1f)) {
                        tileContent(pageIdx, thumbnails[pageIdx])
                    }
                }
                repeat(3 - row.size) {
                    Spacer(modifier = Modifier.weight(1f))
                }
            }
        }
    }
}

@Composable
private fun PageThumbnailTile(
    pageNumber: Int,
    bitmap: Bitmap?,
    rotationPreviewDegrees: Int,
    badgeText: String?,
    isDestructiveSelected: Boolean,
    isPrimarySelected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    val borderColor = when {
        isDestructiveSelected -> MaterialTheme.colorScheme.error
        isPrimarySelected -> FolioTheme.extended.accentCopper
        else -> FolioTheme.extended.subtleBorder
    }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.small)
            .clickable(onClick = onClick),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(if (isDestructiveSelected || isPrimarySelected) 2.dp else 1.dp, borderColor),
        shape = MaterialTheme.shapes.small
    ) {
        Column(
            modifier = Modifier.padding(6.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Box(modifier = Modifier.fillMaxWidth()) {
                ThumbnailPreviewBox(
                    bitmap = bitmap,
                    pageNumber = pageNumber,
                    rotationDegrees = rotationPreviewDegrees
                )
                if (badgeText != null) {
                    StatusPill(
                        text = badgeText,
                        containerColor = if (isDestructiveSelected) {
                            MaterialTheme.colorScheme.error
                        } else {
                            FolioTheme.extended.accentCopper
                        },
                        contentColor = MaterialTheme.colorScheme.onError,
                        modifier = Modifier
                            .align(Alignment.TopEnd)
                            .padding(4.dp)
                    )
                }
            }
            Text(
                text = "Page $pageNumber",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun ThumbnailPreviewBox(
    bitmap: Bitmap?,
    pageNumber: Int,
    rotationDegrees: Int
) {
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .aspectRatio(0.75f)
            .clip(MaterialTheme.shapes.extraSmall)
            .background(MaterialTheme.colorScheme.surfaceContainer),
        contentAlignment = Alignment.Center
    ) {
        if (bitmap != null && !bitmap.isRecycled) {
            Image(
                bitmap = bitmap.asImageBitmap(),
                contentDescription = "Page $pageNumber thumbnail",
                contentScale = ContentScale.Fit,
                modifier = Modifier
                    .fillMaxWidth()
                    .graphicsLayer { rotationZ = rotationDegrees.toFloat() }
            )
        } else {
            Column(horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(
                    imageVector = Icons.Outlined.PictureAsPdf,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.size(22.dp)
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = "p.$pageNumber",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}
