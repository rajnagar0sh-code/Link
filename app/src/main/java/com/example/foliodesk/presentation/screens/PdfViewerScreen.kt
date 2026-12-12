package com.example.foliodesk.presentation.screens

import android.graphics.Bitmap
import android.net.Uri
import android.os.Trace
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowLeft
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.automirrored.outlined.MenuBook
import androidx.compose.material.icons.filled.Bookmark
import androidx.compose.material.icons.outlined.AspectRatio
import androidx.compose.material.icons.outlined.BookmarkBorder
import androidx.compose.material.icons.outlined.CenterFocusWeak
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CropPortrait
import androidx.compose.material.icons.outlined.DocumentScanner
import androidx.compose.material.icons.outlined.DriveFileRenameOutline
import androidx.compose.material.icons.outlined.EditNote
import androidx.compose.material.icons.outlined.FileCopy
import androidx.compose.material.icons.outlined.FitScreen
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.KeyboardArrowDown
import androidx.compose.material.icons.outlined.KeyboardArrowUp
import androidx.compose.material.icons.outlined.MoreVert
import androidx.compose.material.icons.outlined.Print
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.ViewCarousel
import androidx.compose.material.icons.outlined.ViewDay
import androidx.compose.material.icons.outlined.ZoomIn
import androidx.compose.material.icons.outlined.ZoomOut
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.R
import com.example.foliodesk.core.shared.domain.model.DocumentItem
import com.example.foliodesk.core.shared.domain.model.DocumentMetadata
import com.example.foliodesk.core.shared.domain.model.DocumentSource
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode
import com.example.foliodesk.core.shared.domain.model.ToolAvailability
import com.example.foliodesk.core.shared.domain.viewer.PdfFitMode
import com.example.foliodesk.core.shared.domain.viewer.PdfViewportCalculator
import com.example.foliodesk.platform.android.pdf.PdfSearchState
import com.example.foliodesk.platform.android.pdf.PdfThumbnailProvider
import com.example.foliodesk.presentation.components.StatusPill
import com.example.foliodesk.presentation.components.WorkspaceErrorState
import com.example.foliodesk.presentation.components.WorkspaceLoadingState
import com.example.foliodesk.presentation.components.formatByteSize
import com.example.foliodesk.presentation.components.formatExactDate
import com.example.foliodesk.presentation.state.PdfViewerUiState
import com.example.foliodesk.presentation.state.PdfViewerViewModel
import com.example.foliodesk.presentation.theme.FolioTheme
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PdfViewerScreen(
    viewModel: PdfViewerViewModel,
    onNavigateBack: () -> Unit,
    onShareDocument: (DocumentItem) -> Unit,
    onPickAnotherPdf: () -> Unit,
    onRunOcrForCurrentDocument: (documentId: String?, uriReference: String) -> Unit = { _, _ -> },
    onCanvasRecomposedForTesting: (() -> Unit)? = null,
    onLayoutMenuToggleTraced: ((expanded: Boolean, durationNanos: Long) -> Unit)? = null
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val scrubberPreviewState by viewModel.scrubberPreviewState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }

    var showInfoDialog by remember { mutableStateOf(false) }
    var showJumpToPageDialog by remember { mutableStateOf(false) }
    var pendingSaveCopyDisplayName by remember { mutableStateOf<String?>(null) }
    var isScrubbingPageSlider by remember { mutableStateOf(false) }
    var scrubbedPageIndex by remember { mutableStateOf(0) }

    val activeReady = uiState as? PdfViewerUiState.Ready
    val titleText = activeReady?.document?.metadata?.fileName ?: "PDF Document"

    val saveCopyLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("application/pdf")
    ) { destUri: Uri? ->
        if (destUri != null) {
            viewModel.saveCopyToUri(destUri, pendingSaveCopyDisplayName)
        }
        pendingSaveCopyDisplayName = null
    }

    fun launchSaveCopyFlow(suggestedFileName: String? = null) {
        val baseName = suggestedFileName ?: activeReady?.document?.metadata?.fileName?.let { name ->
            val stem = name.substringBeforeLast('.')
            "${stem}_copy.pdf"
        } ?: "PageOrbit_Copy.pdf"
        pendingSaveCopyDisplayName = baseName
        saveCopyLauncher.launch(baseName)
    }

    fun triggerShareCurrentPdf(ready: PdfViewerUiState.Ready) {
        val doc = ready.document ?: DocumentItem(
            id = "temp_share",
            uriReference = ready.uriReference,
            metadata = DocumentMetadata(
                fileName = titleText,
                sizeBytes = 0L,
                mimeType = "application/pdf",
                type = DocumentType.PDF,
                lastModifiedEpochMs = System.currentTimeMillis(),
                pageCount = ready.pageCount
            ),
            source = DocumentSource.LOCAL_SAF,
            isFavorite = false,
            lastOpenedEpochMs = System.currentTimeMillis(),
            addedEpochMs = System.currentTimeMillis(),
            hasPersistedAccess = false
        )
        onShareDocument(doc)
    }

    LaunchedEffect(activeReady?.feedbackMessage) {
        val msg = activeReady?.feedbackMessage ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(msg)
        viewModel.dismissFeedback()
    }

    Scaffold(
        snackbarHost = { SnackbarHost(hostState = snackbarHostState) },
        topBar = {
            Column {
                TopAppBar(
                    title = {
                        Column {
                            Text(
                                text = titleText,
                                style = MaterialTheme.typography.titleMedium,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.testTag("viewer_document_title")
                            )
                            val subLabel = if (activeReady != null) {
                                "Page ${activeReady.currentPageIndex + 1} of ${activeReady.pageCount} · ${PdfViewportCalculator.zoomPercentage(activeReady.displayZoomScale)}%"
                            } else {
                                stringResource(R.string.viewer_readonly_badge)
                            }
                            Text(
                                text = subLabel,
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                        }
                    },
                    navigationIcon = {
                        IconButton(
                            onClick = onNavigateBack,
                            modifier = Modifier.testTag("viewer_back_button")
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                                contentDescription = stringResource(R.string.viewer_back)
                            )
                        }
                    },
                    actions = {
                        if (activeReady != null) {
                            IconButton(
                                onClick = { viewModel.toggleSearchPanel() },
                                modifier = Modifier.testTag("viewer_action_search")
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Search,
                                    contentDescription = stringResource(R.string.viewer_search),
                                    tint = if (activeReady.isSearchVisible) {
                                        FolioTheme.extended.accentCopper
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    }
                                )
                            }

                            // Isolated Page Layout Selector — local menu state prevents canvas recomposition
                            PageLayoutSelectorAction(
                                currentMode = activeReady.pageLayoutMode,
                                onSelectMode = viewModel::setPageLayoutMode,
                                onToggleTraced = onLayoutMenuToggleTraced
                            )

                            IconButton(
                                onClick = { viewModel.toggleThumbnailsSheet() },
                                modifier = Modifier.testTag("viewer_action_thumbnails")
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.GridView,
                                    contentDescription = stringResource(R.string.viewer_thumbnails),
                                    tint = if (activeReady.isThumbnailsVisible) {
                                        FolioTheme.extended.accentCopper
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    }
                                )
                            }

                            IconButton(
                                onClick = { viewModel.toggleMarkupPanel() },
                                modifier = Modifier.testTag("viewer_action_markup")
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.EditNote,
                                    contentDescription = stringResource(R.string.viewer_markup),
                                    tint = if (activeReady.isMarkupPanelVisible) {
                                        FolioTheme.extended.accentCopper
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    }
                                )
                            }

                            // Isolated Overflow Menu — local menu state prevents canvas recomposition
                            ViewerOverflowMenuAction(
                                hasDocumentRecord = activeReady.document != null,
                                isFavorite = activeReady.document?.isFavorite == true,
                                onRunOcr = {
                                    onRunOcrForCurrentDocument(activeReady.document?.id, activeReady.uriReference)
                                },
                                onShare = { triggerShareCurrentPdf(activeReady) },
                                onRename = viewModel::openRenameDialog,
                                onSaveCopy = { launchSaveCopyFlow() },
                                onPrint = { viewModel.printDocument(context) },
                                onShowInfo = { showInfoDialog = true },
                                onToggleFavorite = viewModel::toggleFavorite
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = MaterialTheme.colorScheme.surface
                    )
                )

                // Compact Collapsible In-PDF Text Search Bar
                if (activeReady != null) {
                    AnimatedVisibility(visible = activeReady.isSearchVisible) {
                        PdfInReaderSearchBar(
                            state = activeReady,
                            onQueryChange = viewModel::updateSearchQuery,
                            onPreviousMatch = viewModel::previousSearchMatch,
                            onNextMatch = viewModel::nextSearchMatch,
                            onRunOcr = {
                                onRunOcrForCurrentDocument(activeReady.document?.id, activeReady.uriReference)
                            },
                            onClose = { viewModel.toggleSearchPanel(false) }
                        )
                    }

                    AnimatedVisibility(visible = activeReady.isMarkupPanelVisible) {
                        PdfMarkupToolbarPanel(
                            state = activeReady,
                            onClose = { viewModel.toggleMarkupPanel(false) }
                        )
                    }
                }
            }
        },
        bottomBar = {
            if (activeReady != null) {
                Column {
                    AnimatedVisibility(visible = activeReady.isThumbnailsVisible) {
                        PdfThumbnailsStrip(
                            state = activeReady,
                            thumbnailProvider = viewModel.thumbnailProvider,
                            onSelectPage = { pageIdx -> viewModel.goToPage(pageIdx) },
                            onClose = { viewModel.toggleThumbnailsSheet(false) }
                        )
                    }
                    ViewerControlDeck(
                        state = activeReady,
                        onPreviousPage = viewModel::previousPage,
                        onNextPage = viewModel::nextPage,
                        onJumpToPage = { pageIdx -> viewModel.goToPage(pageIdx) },
                        onSliderDragStateChanged = { dragging, idx ->
                            isScrubbingPageSlider = dragging
                            scrubbedPageIndex = idx
                        },
                        onOpenJumpDialog = { showJumpToPageDialog = true },
                        onZoomOut = viewModel::zoomOut,
                        onZoomReset = viewModel::resetZoom,
                        onZoomIn = viewModel::zoomIn,
                        onFitPage = viewModel::fitToPage,
                        onFitWidth = viewModel::fitToWidth
                    )
                }
            }
        }
    ) { innerPadding ->
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.surfaceContainer)
                .padding(innerPadding),
            contentAlignment = Alignment.Center
        ) {
            when (val state = uiState) {
                PdfViewerUiState.Loading -> {
                    WorkspaceLoadingState(
                        message = stringResource(R.string.viewer_loading),
                        modifier = Modifier.testTag("viewer_loading_state")
                    )
                }

                is PdfViewerUiState.Error -> {
                    WorkspaceErrorState(
                        title = state.error.title,
                        message = state.error.message,
                        primaryLabel = stringResource(R.string.viewer_choose_another),
                        onPrimaryAction = onPickAnotherPdf,
                        secondaryLabel = stringResource(R.string.viewer_retry),
                        onSecondaryAction = viewModel::loadDocument,
                        modifier = Modifier
                            .padding(20.dp)
                            .testTag("viewer_error_state")
                    )
                }

                is PdfViewerUiState.Ready -> {
                    val onCopySelectionStable: () -> Unit = remember(viewModel, context) {
                        { viewModel.copySelectedTextToClipboard(context) }
                    }
                    val onSelectAllSelectionStable: () -> Unit = remember(viewModel) {
                        { viewModel.selectAllTextOnPage() }
                    }
                    val onShareSelectionStable: () -> Unit = remember(viewModel, context) {
                        { viewModel.shareSelectedText(context) }
                    }
                    PdfPageCanvasStage(
                        state = state,
                        onViewportSizeChanged = { w, h -> viewModel.updateViewportSize(w, h) },
                        onViewportMetricsChanged = viewModel::updateViewportSize,
                        onPrimaryScrollPositionChanged = viewModel::onPrimaryScrollPositionChanged,
                        onBeginPinch = { idA, ax, ay, idB, bx, by ->
                            viewModel.beginPinchSession(idA, ax, ay, idB, bx, by)
                        },
                        onUpdatePinch = viewModel::updatePinchSession,
                        onEndPinch = viewModel::endPinchSession,
                        onStepZoomFrame = viewModel::stepZoomFrame,
                        onSingleFingerPan = viewModel::onSingleFingerPan,
                        onDoubleTap = { tx, ty -> viewModel.onDoubleTap(tx, ty) },
                        onLongPressSelectWord = viewModel::selectWordAt,
                        onDragSelectionHandle = viewModel::updateSelectionHandle,
                        onTapOutsideText = viewModel::clearTextSelection,
                        onVisiblePagesChanged = viewModel::onVisiblePagesChanged,
                        onVisiblePageRectsUpdated = viewModel::onVisiblePageRectsUpdated,
                        onCopySelection = onCopySelectionStable,
                        onSelectAllSelection = onSelectAllSelectionStable,
                        onSearchSelection = viewModel::searchSelectedText,
                        onShareSelection = onShareSelectionStable,
                        onClearSelection = viewModel::clearTextSelection,
                        onPreviewsCommitted = viewModel::onPreviewsCommittedInUi,
                        onTilesCommitted = viewModel::onTilesCommittedInUi,
                        onRetryPageRender = viewModel::retryPageRender,
                        isExternalPageScrubbing = isScrubbingPageSlider,
                        externalActivePageOverlayIndex = scrubbedPageIndex,
                        scrubberPreviewState = scrubberPreviewState,
                        onScrubberDragStart = viewModel::onScrubberDragStart,
                        onScrubberDragPageChanged = viewModel::onScrubberDragPageChanged,
                        onScrubberDragEnd = viewModel::onScrubberDragEnd,
                        onCanvasRecomposedForTesting = onCanvasRecomposedForTesting
                    )
                }
            }
        }
    }

    if (showInfoDialog && activeReady != null) {
        PdfDocumentInfoDialog(
            state = activeReady,
            onDismiss = { showInfoDialog = false }
        )
    }

    if (showJumpToPageDialog && activeReady != null) {
        JumpToPageDialog(
            currentPageNumber = activeReady.currentPageIndex + 1,
            pageCount = activeReady.pageCount,
            onJump = { pageNumber ->
                showJumpToPageDialog = false
                viewModel.goToPage(pageNumber - 1)
            },
            onDismiss = { showJumpToPageDialog = false }
        )
    }

    if (activeReady?.isRenameDialogVisible == true) {
        RenameDocumentDialog(
            currentFileName = activeReady.document?.metadata?.fileName ?: "Document.pdf",
            onConfirmRename = viewModel::renameCurrentDocument,
            onDismiss = viewModel::dismissRenameDialog
        )
    }

    activeReady?.renameFallbackPrompt?.let { fallback ->
        RenameFallbackSaveCopyDialog(
            suggestedFileName = fallback.suggestedFileName,
            explanation = fallback.message,
            onSaveCopyInstead = {
                val suggested = fallback.suggestedFileName
                viewModel.dismissRenameFallbackPrompt()
                launchSaveCopyFlow(suggested)
            },
            onDismiss = viewModel::dismissRenameFallbackPrompt
        )
    }
}

/**
 * Isolated View-Mode selector action owning its own [expanded] menu state so opening or dismissing
 * the layout dropdown NEVER recomposes [PdfViewerScreen] or [PdfPageCanvasStage], triggers zero
 * render/OCR jobs, and does not touch preview/tile caches.
 */
@Composable
private fun PageLayoutSelectorAction(
    currentMode: PdfPageLayoutMode,
    onSelectMode: (PdfPageLayoutMode) -> Unit,
    onToggleTraced: ((expanded: Boolean, durationNanos: Long) -> Unit)? = null
) {
    var expanded by remember { mutableStateOf(false) }
    val layoutModes = remember { PdfPageLayoutMode.entries }

    Box {
        IconButton(
            onClick = {
                val startNs = System.nanoTime()
                Trace.beginSection("FolioDesk.LayoutMenuToggle")
                try {
                    expanded = !expanded
                } finally {
                    Trace.endSection()
                }
                onToggleTraced?.invoke(expanded, System.nanoTime() - startNs)
            },
            modifier = Modifier.testTag("viewer_action_layout")
        ) {
            Icon(
                imageVector = layoutIconForMode(currentMode),
                contentDescription = stringResource(R.string.viewer_layout_selector),
                tint = if (expanded) {
                    FolioTheme.extended.accentCopper
                } else {
                    MaterialTheme.colorScheme.onSurface
                }
            )
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = {
                val startNs = System.nanoTime()
                Trace.beginSection("FolioDesk.LayoutMenuDismiss")
                try {
                    expanded = false
                } finally {
                    Trace.endSection()
                }
                onToggleTraced?.invoke(false, System.nanoTime() - startNs)
            },
            modifier = Modifier.testTag("viewer_layout_menu")
        ) {
            layoutModes.forEach { mode ->
                val isActive = mode == currentMode
                DropdownMenuItem(
                    text = {
                        Text(
                            text = layoutLabelForMode(mode),
                            fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (isActive) {
                                FolioTheme.extended.accentCopper
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            }
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = layoutIconForMode(mode),
                            contentDescription = null,
                            tint = if (isActive) {
                                FolioTheme.extended.accentCopper
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant
                            }
                        )
                    },
                    trailingIcon = if (isActive) {
                        {
                            Icon(
                                imageVector = Icons.Outlined.Check,
                                contentDescription = "Selected layout",
                                tint = FolioTheme.extended.accentCopper
                            )
                        }
                    } else null,
                    onClick = {
                        expanded = false
                        onSelectMode(mode)
                    },
                    modifier = Modifier.testTag("viewer_layout_option_${mode.name.lowercase()}")
                )
            }
        }
    }
}

/**
 * Isolated viewer overflow menu owning its own [expanded] state so toggling it never recomposes
 * the PDF canvas stage.
 */
@Composable
private fun ViewerOverflowMenuAction(
    hasDocumentRecord: Boolean,
    isFavorite: Boolean,
    onRunOcr: () -> Unit,
    onShare: () -> Unit,
    onRename: () -> Unit,
    onSaveCopy: () -> Unit,
    onPrint: () -> Unit,
    onShowInfo: () -> Unit,
    onToggleFavorite: () -> Unit
) {
    var expanded by remember { mutableStateOf(false) }

    Box {
        IconButton(
            onClick = { expanded = true },
            modifier = Modifier.testTag("viewer_more_menu_button")
        ) {
            Icon(
                imageVector = Icons.Outlined.MoreVert,
                contentDescription = stringResource(R.string.viewer_more_options)
            )
        }

        DropdownMenu(
            expanded = expanded,
            onDismissRequest = { expanded = false },
            modifier = Modifier.testTag("viewer_overflow_menu")
        ) {
            DropdownMenuItem(
                text = { Text("Run OCR (Make Searchable)") },
                leadingIcon = {
                    Icon(Icons.Outlined.DocumentScanner, contentDescription = null)
                },
                onClick = {
                    expanded = false
                    onRunOcr()
                },
                modifier = Modifier.testTag("viewer_menu_run_ocr")
            )

            DropdownMenuItem(
                text = { Text(stringResource(R.string.viewer_share)) },
                leadingIcon = {
                    Icon(Icons.Outlined.Share, contentDescription = null)
                },
                onClick = {
                    expanded = false
                    onShare()
                },
                modifier = Modifier.testTag("viewer_menu_share")
            )

            DropdownMenuItem(
                text = { Text(stringResource(R.string.viewer_rename)) },
                leadingIcon = {
                    Icon(Icons.Outlined.DriveFileRenameOutline, contentDescription = null)
                },
                onClick = {
                    expanded = false
                    onRename()
                },
                modifier = Modifier.testTag("viewer_menu_rename")
            )

            DropdownMenuItem(
                text = { Text(stringResource(R.string.viewer_save_copy)) },
                leadingIcon = {
                    Icon(Icons.Outlined.FileCopy, contentDescription = null)
                },
                onClick = {
                    expanded = false
                    onSaveCopy()
                },
                modifier = Modifier.testTag("viewer_menu_save_copy")
            )

            DropdownMenuItem(
                text = { Text(stringResource(R.string.viewer_print)) },
                leadingIcon = {
                    Icon(Icons.Outlined.Print, contentDescription = null)
                },
                onClick = {
                    expanded = false
                    onPrint()
                },
                modifier = Modifier.testTag("viewer_menu_print")
            )

            DropdownMenuItem(
                text = { Text(stringResource(R.string.viewer_info)) },
                leadingIcon = {
                    Icon(Icons.Outlined.Info, contentDescription = null)
                },
                onClick = {
                    expanded = false
                    onShowInfo()
                },
                modifier = Modifier.testTag("viewer_menu_info")
            )

            if (hasDocumentRecord) {
                DropdownMenuItem(
                    text = {
                        Text(
                            if (isFavorite) {
                                stringResource(R.string.viewer_remove_favorite)
                            } else {
                                stringResource(R.string.viewer_add_favorite)
                            }
                        )
                    },
                    leadingIcon = {
                        Icon(
                            imageVector = if (isFavorite) Icons.Filled.Bookmark else Icons.Outlined.BookmarkBorder,
                            contentDescription = null
                        )
                    },
                    onClick = {
                        expanded = false
                        onToggleFavorite()
                    },
                    modifier = Modifier.testTag("viewer_menu_favorite")
                )
            }
        }
    }
}

private fun layoutIconForMode(mode: PdfPageLayoutMode): ImageVector = when (mode) {
    PdfPageLayoutMode.CONTINUOUS_VERTICAL -> Icons.Outlined.ViewDay
    PdfPageLayoutMode.SINGLE_PAGE -> Icons.Outlined.CropPortrait
    PdfPageLayoutMode.TWO_PAGE_SPREAD -> Icons.AutoMirrored.Outlined.MenuBook
    PdfPageLayoutMode.CONTINUOUS_HORIZONTAL -> Icons.Outlined.ViewCarousel
}

@Composable
private fun layoutLabelForMode(mode: PdfPageLayoutMode): String = when (mode) {
    PdfPageLayoutMode.CONTINUOUS_VERTICAL -> stringResource(R.string.viewer_layout_continuous_vertical)
    PdfPageLayoutMode.SINGLE_PAGE -> stringResource(R.string.viewer_layout_single_page)
    PdfPageLayoutMode.TWO_PAGE_SPREAD -> stringResource(R.string.viewer_layout_two_page)
    PdfPageLayoutMode.CONTINUOUS_HORIZONTAL -> stringResource(R.string.viewer_layout_continuous_horizontal)
}

/**
 * Compact one-row in-reader search bar (~44dp input field height under normal density, 48dp icon
 * touch targets, inline `1/N` match counter, zero idle help paragraph). Expands minimally only
 * when showing `NoSearchableText` Run OCR CTA or concise `NoMatches` notice.
 */
@Composable
private fun PdfInReaderSearchBar(
    state: PdfViewerUiState.Ready,
    onQueryChange: (String) -> Unit,
    onPreviousMatch: () -> Unit,
    onNextMatch: () -> Unit,
    onRunOcr: () -> Unit,
    onClose: () -> Unit
) {
    val results = state.searchState as? PdfSearchState.Results
    val hasMatches = results != null && results.matches.isNotEmpty()

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("viewer_search_panel")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 8.dp, vertical = 4.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(10.dp),
                    color = MaterialTheme.colorScheme.surface,
                    border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
                    modifier = Modifier
                        .weight(1f)
                        .heightIn(min = 44.dp)
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Search,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(18.dp)
                        )
                        Box(modifier = Modifier.weight(1f)) {
                            if (state.searchQuery.isEmpty()) {
                                Text(
                                    text = stringResource(R.string.viewer_search),
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            }
                            BasicTextField(
                                value = state.searchQuery,
                                onValueChange = onQueryChange,
                                singleLine = true,
                                textStyle = MaterialTheme.typography.bodyMedium.copy(
                                    color = MaterialTheme.colorScheme.onSurface
                                ),
                                cursorBrush = SolidColor(FolioTheme.extended.accentCopper),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("viewer_search_input")
                            )
                        }
                        if (results != null && results.matches.isNotEmpty()) {
                            Text(
                                text = "${results.activeMatchIndex + 1}/${results.matches.size}",
                                style = MaterialTheme.typography.labelMedium,
                                fontWeight = FontWeight.SemiBold,
                                color = FolioTheme.extended.accentCopper,
                                maxLines = 1,
                                modifier = Modifier.testTag("viewer_search_match_counter")
                            )
                        } else if (state.searchState is PdfSearchState.Searching) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(14.dp),
                                strokeWidth = 1.8.dp,
                                color = FolioTheme.extended.accentCopper
                            )
                        }
                    }
                }

                IconButton(
                    onClick = onPreviousMatch,
                    enabled = hasMatches,
                    modifier = Modifier.testTag("viewer_search_prev_match")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.KeyboardArrowUp,
                        contentDescription = "Previous search match"
                    )
                }

                IconButton(
                    onClick = onNextMatch,
                    enabled = hasMatches,
                    modifier = Modifier.testTag("viewer_search_next_match")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.KeyboardArrowDown,
                        contentDescription = "Next search match"
                    )
                }

                IconButton(
                    onClick = onClose,
                    modifier = Modifier.testTag("viewer_search_close")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = stringResource(R.string.tool_action_close)
                    )
                }
            }

            when (val searchState = state.searchState) {
                PdfSearchState.Idle,
                is PdfSearchState.Searching -> {
                    // Compact: zero idle instructional paragraph
                }

                is PdfSearchState.NoSearchableText -> {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 4.dp, vertical = 2.dp),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = searchState.message,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 8.dp)
                                .testTag("viewer_no_searchable_text")
                        )
                        Button(
                            onClick = onRunOcr,
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                            modifier = Modifier.testTag("viewer_no_searchable_text_run_ocr")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.DocumentScanner,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp)
                            )
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Run OCR", style = MaterialTheme.typography.labelMedium)
                        }
                    }
                }

                is PdfSearchState.NoMatches -> {
                    Text(
                        text = "No matches for \"${searchState.query}\"",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier
                            .padding(horizontal = 6.dp, vertical = 2.dp)
                            .testTag("viewer_search_no_matches")
                    )
                }

                is PdfSearchState.Results -> {
                    // Compact single-row bar displays inline match counter (1/N) + Prev/Next controls
                }
            }
        }
    }
}

@Composable
private fun PdfMarkupToolbarPanel(
    state: PdfViewerUiState.Ready,
    onClose: () -> Unit
) {
    val tool = state.annotateToolDefinition
    val isAvailable = tool?.availability == ToolAvailability.AVAILABLE

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("viewer_markup_panel")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    Text(
                        text = tool?.displayName ?: "Annotate & Markup",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.SemiBold
                    )
                    StatusPill(
                        text = if (isAvailable) "Ready" else "Coming Soon",
                        containerColor = if (isAvailable) {
                            FolioTheme.extended.successContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHighest
                        },
                        contentColor = if (isAvailable) {
                            FolioTheme.extended.success
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = stringResource(R.string.tool_action_close),
                        modifier = Modifier.size(16.dp)
                    )
                }
            }

            Text(
                text = if (isAvailable) {
                    "Select a markup tool to annotate this document."
                } else {
                    "PDF annotations — including highlights, freehand drawing, underlines, and notes — are coming in a future update."
                },
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun PdfThumbnailsStrip(
    state: PdfViewerUiState.Ready,
    thumbnailProvider: PdfThumbnailProvider,
    onSelectPage: (Int) -> Unit,
    onClose: () -> Unit
) {
    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("viewer_thumbnails_sheet")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(vertical = 8.dp)
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 14.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = "Page Thumbnails (${state.pageCount})",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold
                )
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.size(32.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = stringResource(R.string.tool_action_close),
                        modifier = Modifier.size(16.dp)
                    )
                }
            }

            LazyRow(
                contentPadding = PaddingValues(horizontal = 14.dp, vertical = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                items(
                    count = state.pageCount,
                    key = { it }
                ) { pageIndex ->
                    val isCurrent = pageIndex == state.currentPageIndex
                    val thumbBitmap by produceState<Bitmap?>(
                        initialValue = null,
                        key1 = state.uriReference,
                        key2 = pageIndex
                    ) {
                        value = thumbnailProvider.loadThumbnail(
                            uriReference = state.uriReference,
                            pageIndex = pageIndex,
                            widthPx = 160
                        )
                    }

                    Surface(
                        shape = MaterialTheme.shapes.small,
                        color = if (isCurrent) {
                            MaterialTheme.colorScheme.primaryContainer
                        } else {
                            MaterialTheme.colorScheme.surface
                        },
                        border = BorderStroke(
                            width = if (isCurrent) 2.dp else 1.dp,
                            color = if (isCurrent) {
                                FolioTheme.extended.accentCopper
                            } else {
                                FolioTheme.extended.subtleBorder
                            }
                        ),
                        modifier = Modifier
                            .width(76.dp)
                            .clickable { onSelectPage(pageIndex) }
                            .testTag("viewer_thumbnail_page_${pageIndex + 1}")
                    ) {
                        Column(
                            modifier = Modifier.padding(6.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp)
                        ) {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(84.dp)
                                    .background(MaterialTheme.colorScheme.surfaceContainer),
                                contentAlignment = Alignment.Center
                            ) {
                                val bmp = thumbBitmap
                                if (bmp != null && !bmp.isRecycled) {
                                    Image(
                                        bitmap = bmp.asImageBitmap(),
                                        contentDescription = "Page ${pageIndex + 1} thumbnail",
                                        contentScale = ContentScale.Fit,
                                        modifier = Modifier.fillMaxSize()
                                    )
                                } else {
                                    Text(
                                        text = "${pageIndex + 1}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                            }
                            Text(
                                text = "P. ${pageIndex + 1}",
                                style = MaterialTheme.typography.labelSmall,
                                fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Normal
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ViewerControlDeck(
    state: PdfViewerUiState.Ready,
    onPreviousPage: () -> Unit,
    onNextPage: () -> Unit,
    onJumpToPage: (Int) -> Unit,
    onSliderDragStateChanged: (isDragging: Boolean, pageIndex: Int) -> Unit = { _, _ -> },
    onOpenJumpDialog: () -> Unit,
    onZoomOut: () -> Unit,
    onZoomReset: () -> Unit,
    onZoomIn: () -> Unit,
    onFitPage: () -> Unit,
    onFitWidth: () -> Unit
) {
    var isDraggingSlider by remember { mutableStateOf(false) }
    var sliderDragValue by remember(state.currentPageIndex) {
        mutableFloatStateOf(state.currentPageIndex.toFloat())
    }
    val shownPageIndex = if (isDraggingSlider) {
        sliderDragValue.roundToInt().coerceIn(0, (state.pageCount - 1).coerceAtLeast(0))
    } else {
        state.currentPageIndex
    }

    Surface(
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
        shadowElevation = 4.dp
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .navigationBarsPadding()
                .padding(horizontal = 12.dp, vertical = 6.dp)
        ) {
            // Fit Mode & Quick Zoom Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    FilterChip(
                        selected = state.fitMode == PdfFitMode.FIT_PAGE,
                        onClick = onFitPage,
                        label = {
                            Text(
                                text = stringResource(R.string.viewer_fit_page),
                                style = MaterialTheme.typography.labelSmall
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Outlined.FitScreen,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp)
                            )
                        },
                        modifier = Modifier.testTag("viewer_fit_page_button")
                    )

                    FilterChip(
                        selected = state.fitMode == PdfFitMode.FIT_WIDTH,
                        onClick = onFitWidth,
                        label = {
                            Text(
                                text = stringResource(R.string.viewer_fit_width),
                                style = MaterialTheme.typography.labelSmall
                            )
                        },
                        leadingIcon = {
                            Icon(
                                imageVector = Icons.Outlined.AspectRatio,
                                contentDescription = null,
                                modifier = Modifier.size(15.dp)
                            )
                        },
                        modifier = Modifier.testTag("viewer_fit_width_button")
                    )
                }

                // Zoom Controls
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(
                        onClick = onZoomOut,
                        enabled = state.zoomScale > PdfViewportCalculator.MIN_ZOOM + 0.01f,
                        modifier = Modifier.testTag("viewer_zoom_out_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.ZoomOut,
                            contentDescription = stringResource(R.string.viewer_zoom_out)
                        )
                    }
                    TextButton(
                        onClick = onZoomReset,
                        modifier = Modifier.testTag("viewer_zoom_reset_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.CenterFocusWeak,
                            contentDescription = stringResource(R.string.viewer_zoom_reset),
                            modifier = Modifier
                                .padding(end = 4.dp)
                                .size(16.dp)
                        )
                        Text(
                            text = "${PdfViewportCalculator.zoomPercentage(state.displayZoomScale)}%",
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                    IconButton(
                        onClick = onZoomIn,
                        enabled = state.zoomScale < PdfViewportCalculator.MAX_ZOOM - 0.01f,
                        modifier = Modifier.testTag("viewer_zoom_in_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.ZoomIn,
                            contentDescription = stringResource(R.string.viewer_zoom_in)
                        )
                    }
                }
            }

            if (state.pageCount > 1) {
                Slider(
                    value = if (isDraggingSlider) sliderDragValue else state.currentPageIndex.toFloat(),
                    onValueChange = { next ->
                        isDraggingSlider = true
                        sliderDragValue = next
                        val target = next.roundToInt().coerceIn(0, (state.pageCount - 1).coerceAtLeast(0))
                        onSliderDragStateChanged(true, target)
                    },
                    onValueChangeFinished = {
                        val target = sliderDragValue.roundToInt().coerceIn(0, state.pageCount - 1)
                        isDraggingSlider = false
                        onSliderDragStateChanged(false, target)
                        onJumpToPage(target)
                    },
                    valueRange = 0f..(state.pageCount - 1).toFloat(),
                    steps = if (state.pageCount <= 25) (state.pageCount - 2).coerceAtLeast(0) else 0,
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 8.dp)
                        .testTag("viewer_page_slider")
                )
            }

            // Page Navigation Row
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onPreviousPage,
                    enabled = state.currentPageIndex > 0,
                    modifier = Modifier.testTag("viewer_prev_page_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowLeft,
                        contentDescription = stringResource(R.string.viewer_prev_page)
                    )
                }

                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
                    modifier = Modifier
                        .clickable { onOpenJumpDialog() }
                        .testTag("viewer_jump_page_button")
                ) {
                    Text(
                        text = "Page ${shownPageIndex + 1} / ${state.pageCount}",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 6.dp)
                    )
                }

                IconButton(
                    onClick = onNextPage,
                    enabled = state.currentPageIndex < state.pageCount - 1,
                    modifier = Modifier.testTag("viewer_next_page_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
                        contentDescription = stringResource(R.string.viewer_next_page)
                    )
                }
            }
        }
    }
}

@Composable
private fun JumpToPageDialog(
    currentPageNumber: Int,
    pageCount: Int,
    onJump: (Int) -> Unit,
    onDismiss: () -> Unit
) {
    var input by remember(currentPageNumber) { mutableStateOf(currentPageNumber.toString()) }
    val parsed = input.trim().toIntOrNull()
    val isValid = parsed != null && parsed in 1..pageCount

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("viewer_jump_page_dialog"),
        title = { Text(stringResource(R.string.viewer_jump_page)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Enter a page number between 1 and $pageCount:",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = input,
                    onValueChange = { input = it },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    isError = input.isNotBlank() && !isValid,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("viewer_jump_page_input")
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { if (parsed != null) onJump(parsed) },
                enabled = isValid,
                modifier = Modifier.testTag("viewer_jump_page_confirm")
            ) {
                Text("Go to Page")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

@Composable
private fun RenameDocumentDialog(
    currentFileName: String,
    onConfirmRename: (String) -> Unit,
    onDismiss: () -> Unit
) {
    var nameInput by remember(currentFileName) {
        mutableStateOf(currentFileName.removeSuffix(".pdf").removeSuffix(".PDF"))
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("viewer_rename_dialog"),
        title = { Text(stringResource(R.string.viewer_rename)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = "Enter a new file name (.pdf extension will be preserved):",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
                OutlinedTextField(
                    value = nameInput,
                    onValueChange = { nameInput = it },
                    label = { Text("New PDF Name") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("viewer_rename_input")
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirmRename(nameInput) },
                enabled = nameInput.trim().isNotEmpty(),
                modifier = Modifier.testTag("viewer_rename_confirm_button")
            ) {
                Text(stringResource(R.string.viewer_rename))
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

@Composable
private fun RenameFallbackSaveCopyDialog(
    suggestedFileName: String,
    explanation: String,
    onSaveCopyInstead: () -> Unit,
    onDismiss: () -> Unit
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("viewer_rename_fallback_dialog"),
        title = { Text("In-Place Rename Not Supported") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(
                    text = explanation,
                    style = MaterialTheme.typography.bodyMedium
                )
                Text(
                    text = "Proposed copy name: $suggestedFileName",
                    style = MaterialTheme.typography.labelMedium,
                    color = FolioTheme.extended.accentCopper
                )
            }
        },
        confirmButton = {
            Button(
                onClick = onSaveCopyInstead,
                modifier = Modifier.testTag("viewer_rename_fallback_save_copy_button")
            ) {
                Text("Save a Copy as $suggestedFileName")
            }
        },
        dismissButton = {
            OutlinedButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}

@Composable
private fun PdfDocumentInfoDialog(
    state: PdfViewerUiState.Ready,
    onDismiss: () -> Unit
) {
    val doc = state.document
    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("viewer_info_dialog"),
        title = { Text(stringResource(R.string.viewer_info)) },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                MetadataLine("File Name", doc?.metadata?.fileName ?: "External PDF")
                MetadataLine("File Type", doc?.metadata?.type?.displayLabel ?: "PDF Document")
                MetadataLine("Pages", "${state.pageCount}")
                MetadataLine("Layout", state.pageLayoutMode.label)
                if (state.pageWidthPoints > 0 && state.pageHeightPoints > 0) {
                    MetadataLine("Page Dimensions", "${state.pageWidthPoints} × ${state.pageHeightPoints} pt")
                }
                doc?.let {
                    MetadataLine("File Size", formatByteSize(it.metadata.sizeBytes))
                    MetadataLine("MIME Type", it.metadata.mimeType)
                    MetadataLine("Last Modified", formatExactDate(it.metadata.lastModifiedEpochMs))
                    val sourceLabel = when (it.source) {
                        DocumentSource.APP_EXPORT -> "Saved by App"
                        DocumentSource.LOCAL_SAF -> "Device Storage"
                        DocumentSource.PHOTO_PICKER -> "Photos"
                        DocumentSource.CLOUD_SYNC -> "Cloud"
                    }
                    MetadataLine("Source", sourceLabel)
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("viewer_info_close_button")
            ) {
                Text(stringResource(R.string.tool_action_close))
            }
        }
    )
}

@Composable
private fun MetadataLine(label: String, value: String) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Text(
            text = value,
            style = MaterialTheme.typography.labelMedium,
            color = MaterialTheme.colorScheme.onSurface
        )
    }
}
