package com.example.foliodesk.presentation.screens

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.AddPhotoAlternate
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.LibraryAdd
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.AssistChip
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.foliodesk.core.shared.domain.model.DocumentItem
import com.example.foliodesk.core.shared.domain.model.DocumentSource
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.ocr.OcrLanguageMode
import com.example.foliodesk.core.shared.processing.PdfOperationType
import com.example.foliodesk.core.shared.processing.ProcessingError
import com.example.foliodesk.presentation.components.StatusPill
import com.example.foliodesk.presentation.components.WorkspaceErrorState
import com.example.foliodesk.presentation.components.WorkspaceLoadingState
import com.example.foliodesk.presentation.components.formatByteSize
import com.example.foliodesk.presentation.state.OperationExecutionPhase
import com.example.foliodesk.presentation.state.PdfOperationViewModel
import com.example.foliodesk.presentation.theme.FolioTheme

/**
 * Standard Android SAF CreateDocument contract supporting dynamic MIME types per artifact
 * (PDF, JPG, PNG, TXT, ZIP) with zero broad storage permissions.
 */
private class DynamicCreateDocumentContract : ActivityResultContract<Pair<String, String>, Uri?>() {
    override fun createIntent(context: Context, input: Pair<String, String>): Intent {
        val (fileName, mimeType) = input
        return Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
            addCategory(Intent.CATEGORY_OPENABLE)
            type = mimeType.ifBlank { "application/octet-stream" }
            putExtra(Intent.EXTRA_TITLE, fileName)
        }
    }

    override fun parseResult(resultCode: Int, intent: Intent?): Uri? {
        return if (resultCode == Activity.RESULT_OK) intent?.data else null
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PdfOperationScreen(
    viewModel: PdfOperationViewModel,
    workspaceDocuments: List<DocumentItem>,
    onNavigateBack: () -> Unit,
    onOpenInViewer: (documentId: String, uriReference: String) -> Unit,
    onShareDocument: (DocumentItem) -> Unit,
    onOpenExternalDocument: (DocumentItem) -> Unit = {}
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val opType = uiState.operationType
    val isMerge = opType == PdfOperationType.MERGE_PDF
    val isImageToPdf = opType == PdfOperationType.JPG_TO_PDF || opType == PdfOperationType.PNG_TO_PDF
    val isTxtToPdf = opType == PdfOperationType.TXT_TO_PDF
    val isHtmlToPdf = opType == PdfOperationType.HTML_TO_PDF
    val isInlineCapable = isTxtToPdf || isHtmlToPdf

    val compatibleWorkspaceDocs = when {
        isImageToPdf -> workspaceDocuments.filter { it.metadata.type == DocumentType.IMAGE }
        isTxtToPdf -> workspaceDocuments.filter { it.metadata.type == DocumentType.TEXT }
        isHtmlToPdf -> workspaceDocuments.filter { it.metadata.type == DocumentType.HTML }
        else -> workspaceDocuments.filter { it.metadata.type == DocumentType.PDF }
    }

    val singlePicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) viewModel.onImportUrisFromPicker(listOf(uri), DocumentSource.LOCAL_SAF)
    }

    val multiPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) viewModel.onImportUrisFromPicker(uris, DocumentSource.LOCAL_SAF)
    }

    val photoPicker = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = 30)
    ) { uris ->
        if (uris.isNotEmpty()) viewModel.onImportUrisFromPicker(uris, DocumentSource.PHOTO_PICKER)
    }

    val exportLauncher = rememberLauncherForActivityResult(
        contract = DynamicCreateDocumentContract()
    ) { destUri ->
        if (destUri != null) viewModel.completeExportToUri(destUri)
    }

    Scaffold(
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(
                            text = uiState.tool?.displayName ?: "Document Operation",
                            style = MaterialTheme.typography.titleLarge,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            text = "Offline · Original files are never modified",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                },
                navigationIcon = {
                    IconButton(
                        onClick = onNavigateBack,
                        modifier = Modifier.testTag("operation_back_button")
                    ) {
                        Icon(Icons.AutoMirrored.Outlined.ArrowBack, contentDescription = "Back")
                    }
                },
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = MaterialTheme.colorScheme.surface
                )
            )
        }
    ) { innerPadding ->
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentAlignment = Alignment.TopCenter
        ) {
            val horizontalPadding = if (maxWidth >= 720.dp) 28.dp else 16.dp

            LazyColumn(
                modifier = Modifier
                    .fillMaxSize()
                    .widthIn(max = 960.dp)
                    .testTag("operation_screen_list"),
                contentPadding = PaddingValues(
                    start = horizontalPadding,
                    end = horizontalPadding,
                    top = 16.dp,
                    bottom = 32.dp
                ),
                verticalArrangement = Arrangement.spacedBy(16.dp)
            ) {
                // 1. Operation Description & Source File Picker Section
                item(key = "header_and_picker") {
                    Surface(
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
                        shape = MaterialTheme.shapes.medium
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            Text(
                                text = uiState.tool?.shortDescription.orEmpty(),
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )

                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                Button(
                                    onClick = {
                                        when {
                                            isMerge -> multiPicker.launch(arrayOf("application/pdf", "*/*"))
                                            isImageToPdf -> photoPicker.launch(
                                                PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)
                                            )
                                            isTxtToPdf -> singlePicker.launch(arrayOf("text/plain", "*/*"))
                                            isHtmlToPdf -> singlePicker.launch(arrayOf("text/html", "application/xhtml+xml", "*/*"))
                                            else -> singlePicker.launch(arrayOf("application/pdf", "*/*"))
                                        }
                                    },
                                    enabled = !uiState.isRunning,
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("operation_pick_pdf_button")
                                ) {
                                    Icon(
                                        imageVector = when {
                                            isImageToPdf -> Icons.Outlined.AddPhotoAlternate
                                            isMerge -> Icons.Outlined.LibraryAdd
                                            else -> Icons.Outlined.FolderOpen
                                        },
                                        contentDescription = null,
                                        modifier = Modifier
                                            .padding(end = 6.dp)
                                            .size(18.dp)
                                    )
                                    Text(
                                        when {
                                            isMerge -> "Add PDF Files"
                                            isImageToPdf -> if (uiState.conversion.selectedImages.isEmpty()) "Select Images" else "Add More Images"
                                            isTxtToPdf -> if (uiState.selectedDocuments.isEmpty()) "Import TXT File" else "Change TXT File"
                                            isHtmlToPdf -> if (uiState.selectedDocuments.isEmpty()) "Import HTML File" else "Change HTML File"
                                            uiState.selectedDocuments.isEmpty() -> "Select PDF"
                                            else -> "Change PDF"
                                        }
                                    )
                                }
                                if (isImageToPdf) {
                                    OutlinedButton(
                                        onClick = { multiPicker.launch(arrayOf("image/jpeg", "image/png", "image/*")) },
                                        enabled = !uiState.isRunning,
                                        modifier = Modifier.testTag("operation_pick_files_images_button")
                                    ) {
                                        Text("Files")
                                    }
                                }
                            }

                            if (compatibleWorkspaceDocs.isNotEmpty()) {
                                Text(
                                    text = "Or pick from Workspace:",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    items(compatibleWorkspaceDocs.take(8), key = { it.id }) { doc ->
                                        AssistChip(
                                            onClick = { if (!uiState.isRunning) viewModel.selectExistingDocument(doc) },
                                            label = {
                                                Text(
                                                    text = doc.metadata.fileName,
                                                    maxLines = 1,
                                                    overflow = TextOverflow.Ellipsis
                                                )
                                            }
                                        )
                                    }
                                }
                            }
                        }
                    }
                }

                // 2. Inspection Loading or Error
                if (uiState.isInspecting) {
                    item(key = "inspecting") {
                        WorkspaceLoadingState(message = "Preparing document…")
                    }
                }

                uiState.inspectionError?.let { err ->
                    item(key = "inspection_error") {
                        WorkspaceErrorState(
                            title = err.code.replace('_', ' '),
                            message = err.userMessage,
                            modifier = Modifier.testTag("operation_inspection_error")
                        )
                    }
                }

                // 3. Selected Single-PDF Summary
                if (!isMerge && !isImageToPdf && !isInlineCapable &&
                    uiState.selectedDocuments.isNotEmpty() && uiState.inspectedSource != null
                ) {
                    val doc = uiState.selectedDocuments.first()
                    val info = uiState.inspectedSource!!
                    item(key = "selected_doc_summary") {
                        Surface(
                            color = MaterialTheme.colorScheme.surfaceContainer,
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(14.dp),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(
                                        text = doc.metadata.fileName,
                                        style = MaterialTheme.typography.titleSmall,
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis
                                    )
                                    Text(
                                        text = "${info.pageCount} page(s) · ${formatByteSize(doc.metadata.sizeBytes.takeIf { it > 0 } ?: info.sizeBytes)}",
                                        style = MaterialTheme.typography.labelMedium,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                StatusPill(
                                    text = "Ready",
                                    containerColor = FolioTheme.extended.successContainer,
                                    contentColor = FolioTheme.extended.success
                                )
                            }
                        }
                    }
                }

                // 4. Operation-Specific Interactive Controls
                val showControls = opType != null && when {
                    isInlineCapable -> true
                    isImageToPdf -> uiState.conversion.selectedImages.isNotEmpty()
                    isMerge -> uiState.selectedDocuments.isNotEmpty()
                    else -> uiState.inspectedSource != null
                }

                if (showControls && opType != null) {
                    item(key = "operation_controls") {
                        when (opType) {
                            PdfOperationType.MERGE_PDF -> MergeOrderPanel(
                                documents = uiState.selectedDocuments,
                                pageCountsByUri = uiState.docPageCountsByUri,
                                onMoveUp = viewModel::moveMergeDocumentUp,
                                onMoveDown = viewModel::moveMergeDocumentDown,
                                onRemove = viewModel::removeMergeDocument
                            )

                            PdfOperationType.SPLIT_PDF -> SplitConfigPanel(
                                uiState = uiState,
                                onSelectTab = viewModel::selectSplitTab,
                                onRangeChange = viewModel::updateSplitRangeInput,
                                onToggleOverlapping = viewModel::toggleSplitAllowOverlapping,
                                onToggleSplitAfterPage = viewModel::toggleSplitAfterPage
                            )

                            PdfOperationType.REMOVE_PAGES -> RemovePagesPanel(
                                uiState = uiState,
                                onTogglePage = viewModel::togglePageToRemove,
                                onRequestThumbnail = viewModel::requestThumbnail
                            )

                            PdfOperationType.EXTRACT_PAGES -> ExtractPagesPanel(
                                uiState = uiState,
                                onTogglePage = viewModel::togglePageToExtract,
                                onRangeInputChange = viewModel::updateExtractRangeInput,
                                onRequestThumbnail = viewModel::requestThumbnail
                            )

                            PdfOperationType.ORGANIZE_PDF -> OrganizePagesPanel(
                                items = uiState.organizePages,
                                thumbnails = uiState.thumbnails,
                                onMove = viewModel::moveOrganizePage,
                                onRotate = viewModel::rotateOrganizePage,
                                onDelete = viewModel::deleteOrganizePage,
                                onReset = viewModel::resetOrganizePages,
                                onRequestThumbnail = viewModel::requestThumbnail
                            )

                            PdfOperationType.ROTATE_PDF -> RotatePdfPanel(
                                uiState = uiState,
                                onSelectAngle = viewModel::selectRotationAngle,
                                onSetRotateAll = viewModel::setRotateAllPages,
                                onTogglePage = viewModel::togglePageToRotate,
                                onRequestThumbnail = viewModel::requestThumbnail
                            )

                            PdfOperationType.COMPRESS_PDF -> CompressPdfPanel(
                                uiState = uiState,
                                onSelectLevel = viewModel::selectCompressionLevel
                            )

                            PdfOperationType.OCR_PDF -> OcrPdfConfigPanel(
                                languageMode = uiState.ocrLanguageMode,
                                selectedManualLanguageCodes = uiState.selectedManualLanguageCodes,
                                modelInfos = uiState.ocrModels,
                                inspection = uiState.ocrInspection,
                                forceReOcrEmbeddedPages = uiState.forceReOcrEmbeddedPages,
                                pendingConsent = uiState.pendingOcrModelConsent,
                                isDownloadingConsentModels = uiState.isDownloadingConsentModels,
                                ocrActionMessage = uiState.ocrActionMessage,
                                isRunning = uiState.isRunning,
                                isModelInUse = viewModel::isOcrModelInUse,
                                onSelectMode = viewModel::setOcrLanguageMode,
                                onConfirmManualLanguages = viewModel::setSelectedManualLanguageCodes,
                                onDownloadModel = viewModel::downloadOcrModel,
                                onCancelDownload = viewModel::cancelOcrModelDownload,
                                onDeleteModel = viewModel::deleteOcrModel,
                                onToggleForceReOcr = viewModel::setForceReOcrEmbeddedPages,
                                onApproveConsentAndResume = viewModel::approveAndDownloadMissingModelsThenResume,
                                onDismissConsent = viewModel::dismissOcrModelConsent,
                                handwritingDescriptor = uiState.handwritingDescriptor
                            )

                            PdfOperationType.JPG_TO_PDF, PdfOperationType.PNG_TO_PDF -> ImageToPdfControlPanel(
                                conversion = uiState.conversion,
                                onMoveUp = viewModel::moveImageUp,
                                onMoveDown = viewModel::moveImageDown,
                                onRotate90 = viewModel::rotateImage90,
                                onRemove = viewModel::removeImage,
                                onSelectPageSize = viewModel::setImagePageSize,
                                onSelectOrientation = viewModel::setImageOrientation,
                                onSelectMargins = viewModel::setImageMargins,
                                onSelectPlacement = viewModel::setImagePlacement,
                                onSelectCompression = viewModel::setImageCompression
                            )

                            PdfOperationType.PDF_TO_JPG, PdfOperationType.PDF_TO_PNG -> PdfToImageControlPanel(
                                uiState = uiState,
                                isPng = opType == PdfOperationType.PDF_TO_PNG,
                                onSelectMode = viewModel::setPdfToImageSelectionMode,
                                onSelectCurrentPage = viewModel::setPdfToImageCurrentPage,
                                onCustomRangeChange = viewModel::setPdfToImageCustomRange,
                                onTogglePage = viewModel::togglePdfToImagePage,
                                onSelectDpi = viewModel::setPdfToImageDpi,
                                onCustomDpiChange = viewModel::updatePdfToImageCustomDpi,
                                onSelectJpegQuality = viewModel::setPdfToImageJpegQuality
                            )

                            PdfOperationType.PDF_TO_TXT -> PdfToTxtControlPanel(
                                uiState = uiState,
                                viewModel = viewModel
                            )

                            PdfOperationType.TXT_TO_PDF -> TxtToPdfControlPanel(
                                uiState = uiState,
                                viewModel = viewModel
                            )

                            PdfOperationType.HTML_TO_PDF -> HtmlToPdfControlPanel(
                                uiState = uiState,
                                viewModel = viewModel
                            )
                        }
                    }
                }

                // 5. Validation Guidance & Execute Action
                val validationMsg = uiState.currentValidationMessage()
                val hasUserInputStarted = uiState.selectedDocuments.isNotEmpty() ||
                    uiState.conversion.selectedImages.isNotEmpty() ||
                    uiState.conversion.txtInlineContent.isNotEmpty() ||
                    uiState.conversion.htmlInlineContent.isNotEmpty()

                if (hasUserInputStarted && validationMsg != null && !uiState.isInspecting && uiState.inspectionError == null) {
                    item(key = "validation_hint") {
                        Surface(
                            color = FolioTheme.extended.noticeContainer.copy(alpha = 0.7f),
                            border = BorderStroke(1.dp, FolioTheme.extended.notice.copy(alpha = 0.35f)),
                            shape = MaterialTheme.shapes.medium,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("operation_validation_banner")
                        ) {
                            Row(
                                modifier = Modifier.padding(12.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.WarningAmber,
                                    contentDescription = null,
                                    tint = FolioTheme.extended.notice,
                                    modifier = Modifier.size(18.dp)
                                )
                                Text(
                                    text = validationMsg,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }

                item(key = "execute_cta") {
                    Button(
                        onClick = viewModel::startProcessing,
                        enabled = validationMsg == null && !uiState.isRunning && !uiState.isInspecting,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(50.dp)
                            .testTag("operation_run_button")
                    ) {
                        Text(
                            text = if (uiState.isRunning) {
                                "Converting…"
                            } else if (opType?.isConversionTool == true) {
                                "Convert (${uiState.tool?.displayName ?: "Document"})"
                            } else {
                                "Run ${uiState.tool?.displayName ?: "Operation"}"
                            },
                            style = MaterialTheme.typography.labelLarge
                        )
                    }
                }

                // 6. Live Processing / Failed / Verified Result State
                when (val phase = uiState.executionPhase) {
                    OperationExecutionPhase.Idle -> Unit

                    is OperationExecutionPhase.Running -> {
                        item(key = "execution_running") {
                            Surface(
                                color = MaterialTheme.colorScheme.surface,
                                border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
                                shape = MaterialTheme.shapes.medium,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("operation_running_card")
                            ) {
                                Column(
                                    modifier = Modifier.padding(16.dp),
                                    verticalArrangement = Arrangement.spacedBy(12.dp)
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        StatusPill(
                                            text = phase.state.displayLabel,
                                            containerColor = FolioTheme.extended.accentCopperContainer,
                                            contentColor = FolioTheme.extended.accentCopper
                                        )
                                        Text(
                                            text = "${(phase.progress.fraction * 100).toInt()}%",
                                            style = MaterialTheme.typography.labelMedium
                                        )
                                    }
                                    LinearProgressIndicator(
                                        progress = { phase.progress.fraction },
                                        modifier = Modifier.fillMaxWidth()
                                    )
                                    Text(
                                        text = phase.progress.stageLabel,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                    OutlinedButton(
                                        onClick = viewModel::cancelProcessing,
                                        modifier = Modifier.testTag("operation_cancel_button")
                                    ) {
                                        Text("Cancel")
                                    }
                                }
                            }
                        }
                    }

                    is OperationExecutionPhase.Failed -> {
                        item(key = "execution_failed") {
                            val isUncertainOcr = phase.error is ProcessingError.OcrDetectionUncertain
                            WorkspaceErrorState(
                                title = if (isUncertainOcr) "Language Detection Uncertain" else "Unable to Complete",
                                message = phase.error.userMessage,
                                primaryLabel = if (isUncertainOcr) "Choose Languages Manually" else "Try Again",
                                onPrimaryAction = {
                                    if (isUncertainOcr) {
                                        viewModel.setOcrLanguageMode(OcrLanguageMode.MANUAL)
                                    } else {
                                        viewModel.startProcessing()
                                    }
                                },
                                secondaryLabel = if (isUncertainOcr) "Try Again" else null,
                                onSecondaryAction = if (isUncertainOcr) viewModel::startProcessing else null,
                                modifier = Modifier.testTag("operation_failed_card")
                            )
                        }
                    }

                    is OperationExecutionPhase.VerifiedSuccess -> {
                        item(key = "execution_success") {
                            ConversionVerifiedResultSection(
                                summaryText = phase.result.verificationSummary,
                                compressionSummary = phase.result.compressionSummary,
                                ocrSummary = phase.result.ocrSummary,
                                conversionSummary = phase.result.conversionSummary,
                                artifacts = phase.result.artifacts,
                                indexedDocs = phase.indexedOutputDocs,
                                zipBundleArtifact = uiState.conversion.zipBundleArtifact,
                                zipBundleDocument = uiState.conversion.zipBundleDocument,
                                isCreatingZipBundle = uiState.conversion.isCreatingZipBundle,
                                exportMessage = uiState.exportMessage,
                                onPackageAsZip = viewModel::packageImageResultsAsZip,
                                onLoadTextContent = viewModel::loadTextArtifactContent,
                                onOpenInViewer = onOpenInViewer,
                                onOpenExternal = onOpenExternalDocument,
                                onSaveCopy = { artifact ->
                                    exportLauncher.launch(viewModel.prepareExportArtifactWithMime(artifact))
                                },
                                onShare = onShareDocument,
                                onRetryOcrManually = {
                                    viewModel.setOcrLanguageMode(OcrLanguageMode.MANUAL)
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}
