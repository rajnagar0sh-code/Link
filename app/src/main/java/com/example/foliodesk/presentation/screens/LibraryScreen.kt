package com.example.foliodesk.presentation.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material.icons.outlined.Code
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.LibraryAdd
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.PictureAsPdf
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.SwapVert
import androidx.compose.material3.Button
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.R
import com.example.foliodesk.core.shared.domain.model.DocumentItem
import com.example.foliodesk.core.shared.domain.model.DocumentSortOrder
import com.example.foliodesk.core.shared.domain.model.DocumentSource
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.model.LibraryFilter
import com.example.foliodesk.core.shared.domain.model.StorageOverview
import com.example.foliodesk.presentation.components.StatusPill
import com.example.foliodesk.presentation.components.WorkspaceEmptyState
import com.example.foliodesk.presentation.components.formatByteSize
import com.example.foliodesk.presentation.components.formatRelativeTimestamp
import com.example.foliodesk.presentation.state.WorkspaceUiState
import com.example.foliodesk.presentation.theme.FolioTheme

@Composable
fun LibraryScreen(
    uiState: WorkspaceUiState,
    onPickSinglePdf: () -> Unit,
    onPickImages: () -> Unit,
    onPickMultipleFiles: () -> Unit,
    onFilterChange: (LibraryFilter) -> Unit,
    onSortChange: (DocumentSortOrder) -> Unit,
    onOpenDocument: (DocumentItem) -> Unit,
    onToggleFavorite: (DocumentItem) -> Unit,
    onShareDocument: (DocumentItem) -> Unit,
    onRemoveDocument: (DocumentItem) -> Unit,
    modifier: Modifier = Modifier
) {
    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .testTag("library_screen_root"),
        contentAlignment = Alignment.TopCenter
    ) {
        val horizontalPadding = if (maxWidth >= 720.dp) 28.dp else 16.dp
        val activeFilter = uiState.libraryFilter
        val filteredItems = uiState.filteredLibraryDocuments

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 980.dp)
                .testTag("library_screen_list"),
            contentPadding = PaddingValues(
                start = horizontalPadding,
                end = horizontalPadding,
                top = 12.dp,
                bottom = 24.dp
            ),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            item(key = "library_header") {
                Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    Text(
                        text = stringResource(R.string.library_title),
                        style = MaterialTheme.typography.headlineMedium,
                        color = MaterialTheme.colorScheme.onBackground
                    )
                    Text(
                        text = stringResource(R.string.library_subtitle),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            item(key = "library_import_actions") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Button(
                        onClick = onPickSinglePdf,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("library_open_pdf_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.FolderOpen,
                            contentDescription = null,
                            modifier = Modifier
                                .padding(end = 6.dp)
                                .size(18.dp)
                        )
                        Text(stringResource(R.string.action_open_pdf))
                    }
                    OutlinedButton(
                        onClick = onPickMultipleFiles,
                        modifier = Modifier.testTag("library_multi_select_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.LibraryAdd,
                            contentDescription = null,
                            modifier = Modifier
                                .padding(end = 6.dp)
                                .size(18.dp)
                        )
                        Text(stringResource(R.string.action_select_multiple))
                    }
                    OutlinedButton(
                        onClick = onPickImages,
                        modifier = Modifier.testTag("library_import_images_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.AddPhotoAlternate,
                            contentDescription = stringResource(R.string.action_import_images),
                            modifier = Modifier.size(18.dp)
                        )
                    }
                }
            }

            item(key = "library_filters") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    LazyRow(
                        modifier = Modifier
                            .weight(1f)
                            .testTag("library_filter_strip"),
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(LibraryFilter.entries) { filter ->
                            val labelRes = when (filter) {
                                LibraryFilter.ALL -> R.string.library_filter_all
                                LibraryFilter.RECENT -> R.string.library_filter_recent
                                LibraryFilter.PROCESSED -> R.string.library_filter_processed
                                LibraryFilter.PDF -> R.string.library_filter_pdf
                                LibraryFilter.IMAGES -> R.string.library_filter_images
                                LibraryFilter.FAVORITES -> R.string.library_filter_favorites
                            }
                            val count = uiState.libraryCountFor(filter)
                            FilterChip(
                                selected = activeFilter == filter,
                                onClick = { onFilterChange(filter) },
                                label = { Text("${stringResource(labelRes)} ($count)") },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary
                                ),
                                modifier = Modifier.testTag("library_filter_${filter.name.lowercase()}")
                            )
                        }
                    }

                    val nextSort = when (uiState.librarySortOrder) {
                        DocumentSortOrder.RECENTLY_OPENED -> DocumentSortOrder.NAME_ASC
                        DocumentSortOrder.NAME_ASC -> DocumentSortOrder.SIZE_DESC
                        DocumentSortOrder.SIZE_DESC -> DocumentSortOrder.RECENTLY_OPENED
                    }
                    val sortLabel = when (uiState.librarySortOrder) {
                        DocumentSortOrder.RECENTLY_OPENED -> "Recent"
                        DocumentSortOrder.NAME_ASC -> "Name"
                        DocumentSortOrder.SIZE_DESC -> "Size"
                    }
                    TextButton(
                        onClick = { onSortChange(nextSort) },
                        modifier = Modifier.testTag("library_sort_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.SwapVert,
                            contentDescription = "Change sort order",
                            modifier = Modifier
                                .padding(end = 4.dp)
                                .size(16.dp)
                        )
                        Text(sortLabel)
                    }
                }
            }

            if (filteredItems.isEmpty()) {
                item(key = "library_empty") {
                    val (emptyTitle, emptyBody) = when {
                        uiState.documents.isEmpty() && activeFilter == LibraryFilter.ALL ->
                            stringResource(R.string.library_empty_all_title) to
                                stringResource(R.string.library_empty_all_body)

                        activeFilter == LibraryFilter.RECENT ->
                            stringResource(R.string.library_empty_recent_title) to
                                stringResource(R.string.library_empty_recent_body)

                        activeFilter == LibraryFilter.PROCESSED ->
                            stringResource(R.string.library_empty_processed_title) to
                                stringResource(R.string.library_empty_processed_body)

                        else ->
                            stringResource(R.string.library_empty_filtered_title) to
                                stringResource(R.string.library_empty_filtered_body)
                    }
                    WorkspaceEmptyState(
                        title = emptyTitle,
                        body = emptyBody,
                        showIllustration = uiState.documents.isEmpty() && activeFilter == LibraryFilter.ALL,
                        primaryActionLabel = stringResource(R.string.action_open_pdf),
                        onPrimaryAction = onPickSinglePdf,
                        modifier = Modifier.testTag("library_empty_state_${activeFilter.name.lowercase()}")
                    )
                }
            } else {
                items(filteredItems, key = { it.id }) { doc ->
                    LibraryDocumentCard(
                        document = doc,
                        compact = uiState.preferences.compactDensity,
                        onOpen = { onOpenDocument(doc) },
                        onToggleFavorite = { onToggleFavorite(doc) },
                        onShare = { onShareDocument(doc) },
                        onRemove = { onRemoveDocument(doc) }
                    )
                }
            }

            item(key = "library_storage_overview") {
                LibraryStorageOverviewCard(overview = uiState.storageOverview)
            }
        }
    }
}

@Composable
private fun LibraryDocumentCard(
    document: DocumentItem,
    compact: Boolean,
    onOpen: () -> Unit,
    onToggleFavorite: () -> Unit,
    onShare: () -> Unit,
    onRemove: () -> Unit,
    modifier: Modifier = Modifier
) {
    var menuExpanded by remember { mutableStateOf(false) }
    val isProcessed = document.source == DocumentSource.APP_EXPORT
    val wasViewed = document.lastOpenedEpochMs > 0L
    val activityTimestamp = maxOf(document.lastOpenedEpochMs, document.addedEpochMs)

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.medium)
            .clickable(onClick = onOpen)
            .testTag("library_card_${document.id}"),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
        shape = MaterialTheme.shapes.medium
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = if (compact) 8.dp else 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            if (document.metadata.type == DocumentType.IMAGE) {
                AsyncImage(
                    model = document.uriReference,
                    contentDescription = document.metadata.fileName,
                    contentScale = ContentScale.Crop,
                    modifier = Modifier
                        .size(46.dp)
                        .clip(MaterialTheme.shapes.small)
                        .background(MaterialTheme.colorScheme.surfaceContainer)
                )
            } else {
                Surface(
                    modifier = Modifier.size(46.dp),
                    shape = MaterialTheme.shapes.small,
                    color = when {
                        isProcessed -> FolioTheme.extended.successContainer
                        document.metadata.type == DocumentType.PDF -> FolioTheme.extended.accentCopperContainer
                        else -> MaterialTheme.colorScheme.surfaceContainer
                    }
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = when (document.metadata.type) {
                                DocumentType.PDF -> Icons.Outlined.PictureAsPdf
                                DocumentType.IMAGE -> Icons.Outlined.Image
                                DocumentType.HTML -> Icons.Outlined.Code
                                DocumentType.ARCHIVE -> Icons.Outlined.FolderZip
                                else -> Icons.Outlined.Description
                            },
                            contentDescription = null,
                            tint = when {
                                isProcessed -> FolioTheme.extended.success
                                document.metadata.type == DocumentType.PDF -> FolioTheme.extended.accentCopper
                                else -> MaterialTheme.colorScheme.primary
                            }
                        )
                    }
                }
            }

            Spacer(modifier = Modifier.width(12.dp))

            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = document.metadata.fileName,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )

                Spacer(modifier = Modifier.height(4.dp))

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    StatusPill(
                        text = document.metadata.type.displayLabel,
                        containerColor = if (document.metadata.type == DocumentType.PDF) {
                            FolioTheme.extended.accentCopperContainer
                        } else {
                            MaterialTheme.colorScheme.secondaryContainer
                        },
                        contentColor = if (document.metadata.type == DocumentType.PDF) {
                            FolioTheme.extended.accentCopper
                        } else {
                            MaterialTheme.colorScheme.onSecondaryContainer
                        }
                    )
                    if (isProcessed) {
                        StatusPill(
                            text = stringResource(R.string.library_badge_processed),
                            containerColor = FolioTheme.extended.successContainer,
                            contentColor = FolioTheme.extended.success
                        )
                    } else if (wasViewed) {
                        StatusPill(
                            text = stringResource(R.string.library_badge_viewed),
                            containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
                            contentColor = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }

                Spacer(modifier = Modifier.height(4.dp))

                val metaLine = buildList {
                    document.metadata.pageCount?.let { add("$it pages") }
                    add(formatByteSize(document.metadata.sizeBytes))
                    if (activityTimestamp > 0L) {
                        add(formatRelativeTimestamp(activityTimestamp))
                    }
                }.joinToString(" · ")

                Text(
                    text = metaLine,
                    style = MaterialTheme.typography.labelMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            IconButton(
                onClick = onToggleFavorite,
                modifier = Modifier.testTag("library_fav_${document.id}")
            ) {
                Icon(
                    imageVector = if (document.isFavorite) Icons.Filled.Star else Icons.Outlined.StarBorder,
                    contentDescription = stringResource(R.string.files_action_favorite),
                    tint = if (document.isFavorite) FolioTheme.extended.accentCopper else MaterialTheme.colorScheme.onSurfaceVariant
                )
            }

            Box {
                IconButton(
                    onClick = { menuExpanded = true },
                    modifier = Modifier.testTag("library_menu_${document.id}")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.MoreVert,
                        contentDescription = stringResource(R.string.viewer_more_options),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                DropdownMenu(
                    expanded = menuExpanded,
                    onDismissRequest = { menuExpanded = false }
                ) {
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.files_action_open)) },
                        leadingIcon = { Icon(Icons.Outlined.FolderOpen, contentDescription = null) },
                        onClick = {
                            menuExpanded = false
                            onOpen()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.files_action_share)) },
                        leadingIcon = { Icon(Icons.Outlined.Share, contentDescription = null) },
                        onClick = {
                            menuExpanded = false
                            onShare()
                        }
                    )
                    DropdownMenuItem(
                        text = { Text(stringResource(R.string.files_action_remove)) },
                        leadingIcon = { Icon(Icons.Outlined.DeleteOutline, contentDescription = null) },
                        onClick = {
                            menuExpanded = false
                            onRemove()
                        }
                    )
                }
            }
        }
    }
}

@Composable
private fun LibraryStorageOverviewCard(
    overview: StorageOverview,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("library_storage_overview"),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
        shape = MaterialTheme.shapes.medium
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.Storage,
                    contentDescription = null,
                    tint = MaterialTheme.colorScheme.secondary,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = stringResource(R.string.home_storage_overview),
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                LibraryStorageStatCell(label = "Indexed", value = "${overview.indexedDocumentCount}")
                LibraryStorageStatCell(label = "PDFs", value = "${overview.pdfCount}")
                LibraryStorageStatCell(label = "Referenced", value = formatByteSize(overview.totalIndexedBytes))
                LibraryStorageStatCell(label = "Temp Cache", value = formatByteSize(overview.tempCacheBytes))
            }

            Text(
                text = "Original documents remain untouched in their folders.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun LibraryStorageStatCell(label: String, value: String) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = value,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
        Text(
            text = label.uppercase(),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}
