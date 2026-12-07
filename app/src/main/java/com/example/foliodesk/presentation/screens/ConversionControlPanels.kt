package com.example.foliodesk.presentation.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.RotateRight
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.ArrowUpward
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Security
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.foliodesk.core.shared.processing.ConversionLayoutMath
import com.example.foliodesk.core.shared.processing.ConversionMarginPreset
import com.example.foliodesk.core.shared.processing.ConversionOrientation
import com.example.foliodesk.core.shared.processing.ConversionPageSize
import com.example.foliodesk.core.shared.processing.ImagePdfCompressionPreset
import com.example.foliodesk.core.shared.processing.ImagePlacementMode
import com.example.foliodesk.core.shared.processing.JpegExportQuality
import com.example.foliodesk.core.shared.processing.PdfToImageSelectionMode
import com.example.foliodesk.core.shared.processing.TextAlignmentOption
import com.example.foliodesk.presentation.components.StatusPill
import com.example.foliodesk.presentation.components.formatByteSize
import com.example.foliodesk.presentation.state.ConversionUiState
import com.example.foliodesk.presentation.state.PdfOperationUiState
import com.example.foliodesk.presentation.state.PdfOperationViewModel
import com.example.foliodesk.presentation.theme.FolioTheme
import java.util.Locale

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun ImageToPdfControlPanel(
    conversion: ConversionUiState,
    onMoveUp: (Int) -> Unit,
    onMoveDown: (Int) -> Unit,
    onRotate90: (Int) -> Unit,
    onRemove: (Int) -> Unit,
    onSelectPageSize: (ConversionPageSize) -> Unit,
    onSelectOrientation: (ConversionOrientation) -> Unit,
    onSelectMargins: (ConversionMarginPreset) -> Unit,
    onSelectPlacement: (ImagePlacementMode) -> Unit,
    onSelectCompression: (ImagePdfCompressionPreset) -> Unit
) {
    var showAdvanced by remember { mutableStateOf(false) }

    Column(
        verticalArrangement = Arrangement.spacedBy(14.dp),
        modifier = Modifier.testTag("image_to_pdf_panel")
    ) {
        // Selected Images Order Queue
        Surface(
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Images (${conversion.selectedImages.size})",
                        style = MaterialTheme.typography.titleMedium
                    )
                    Text(
                        text = "Order = PDF page sequence",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                conversion.selectedImages.forEachIndexed { idx, img ->
                    Surface(
                        color = MaterialTheme.colorScheme.surfaceContainer,
                        shape = MaterialTheme.shapes.small,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("image_queue_item_$idx")
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            AsyncImage(
                                model = img.uriReference,
                                contentDescription = img.fileName,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .size(48.dp)
                                    .clip(MaterialTheme.shapes.small)
                                    .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "${idx + 1}. ${img.fileName}",
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val dims = if (img.widthPx > 0 && img.heightPx > 0) "${img.widthPx}×${img.heightPx}px · " else ""
                                val rotText = if (img.extraRotationDegrees != 0) " · +${img.extraRotationDegrees}°" else ""
                                Text(
                                    text = "$dims${formatByteSize(img.sizeBytes)}$rotText",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            IconButton(onClick = { onRotate90(idx) }, modifier = Modifier.size(36.dp)) {
                                Icon(Icons.AutoMirrored.Outlined.RotateRight, contentDescription = "Rotate 90°", modifier = Modifier.size(18.dp))
                            }
                            IconButton(onClick = { onMoveUp(idx) }, enabled = idx > 0, modifier = Modifier.size(36.dp)) {
                                Icon(Icons.Outlined.ArrowUpward, contentDescription = "Move up", modifier = Modifier.size(18.dp))
                            }
                            IconButton(onClick = { onMoveDown(idx) }, enabled = idx < conversion.selectedImages.lastIndex, modifier = Modifier.size(36.dp)) {
                                Icon(Icons.Outlined.ArrowDownward, contentDescription = "Move down", modifier = Modifier.size(18.dp))
                            }
                            IconButton(onClick = { onRemove(idx) }, modifier = Modifier.size(36.dp)) {
                                Icon(Icons.Outlined.Close, contentDescription = "Remove image", modifier = Modifier.size(18.dp))
                            }
                        }
                    }
                }
            }
        }

        // Primary Page Settings
        Surface(
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                Text("Page Size", style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    ConversionPageSize.entries.forEach { size ->
                        FilterChip(
                            selected = conversion.imagePageSize == size,
                            onClick = { onSelectPageSize(size) },
                            label = { Text(size.displayLabel) }
                        )
                    }
                }

                Text("Orientation", style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ConversionOrientation.entries.forEach { orient ->
                        FilterChip(
                            selected = conversion.imageOrientation == orient,
                            onClick = { onSelectOrientation(orient) },
                            label = { Text(orient.displayLabel) }
                        )
                    }
                }

                TextButton(
                    onClick = { showAdvanced = !showAdvanced },
                    modifier = Modifier.testTag("image_to_pdf_advanced_toggle")
                ) {
                    Text(if (showAdvanced) "Hide Layout & Quality Options" else "More Layout & Quality Options")
                    Spacer(Modifier.width(4.dp))
                    Icon(
                        imageVector = if (showAdvanced) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                }

                if (showAdvanced) {
                    Text("Margins", style = MaterialTheme.typography.titleSmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            ConversionMarginPreset.NONE,
                            ConversionMarginPreset.SMALL,
                            ConversionMarginPreset.NORMAL
                        ).forEach { margin ->
                            FilterChip(
                                selected = conversion.imageMargins == margin,
                                onClick = { onSelectMargins(margin) },
                                label = { Text(margin.displayLabel) }
                            )
                        }
                    }

                    Text("Image Placement", style = MaterialTheme.typography.titleSmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ImagePlacementMode.entries.forEach { mode ->
                            FilterChip(
                                selected = conversion.imagePlacement == mode,
                                onClick = { onSelectPlacement(mode) },
                                label = { Text(mode.displayLabel) }
                            )
                        }
                    }

                    Text("Quality & Compression", style = MaterialTheme.typography.titleSmall)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        ImagePdfCompressionPreset.entries.forEach { comp ->
                            FilterChip(
                                selected = conversion.imageCompression == comp,
                                onClick = { onSelectCompression(comp) },
                                label = { Text(comp.displayLabel) }
                            )
                        }
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun PdfToImageControlPanel(
    uiState: PdfOperationUiState,
    isPng: Boolean,
    onSelectMode: (PdfToImageSelectionMode) -> Unit,
    onSelectCurrentPage: (Int) -> Unit,
    onCustomRangeChange: (String) -> Unit,
    onTogglePage: (Int) -> Unit,
    onSelectDpi: (Int) -> Unit,
    onCustomDpiChange: (String) -> Unit,
    onSelectJpegQuality: (JpegExportQuality) -> Unit
) {
    val conv = uiState.conversion
    val totalPages = uiState.inspectedSource?.pageCount ?: 0
    val estimatedCount = uiState.estimatedPdfToImageCount()
    val showLargeWarning = ConversionLayoutMath.shouldWarnLargeImageExport(estimatedCount, conv.pdfToImageDpi)

    Surface(
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("pdf_to_image_panel")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Text("Pages to Export", style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                PdfToImageSelectionMode.entries.forEach { mode ->
                    FilterChip(
                        selected = conv.pdfToImageSelectionMode == mode,
                        onClick = { onSelectMode(mode) },
                        label = { Text(mode.displayLabel) }
                    )
                }
            }

            when (conv.pdfToImageSelectionMode) {
                PdfToImageSelectionMode.ALL_PAGES -> {
                    Text(
                        text = "Exports all $totalPages page(s) as numbered ${if (isPng) "PNG" else "JPG"} files.",
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                PdfToImageSelectionMode.CURRENT_PAGE -> {
                    Text("Choose Page (1–$totalPages)", style = MaterialTheme.typography.labelMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        for (idx in 0 until minOf(totalPages, 24)) {
                            FilterChip(
                                selected = conv.pdfToImageCurrentPage == idx,
                                onClick = { onSelectCurrentPage(idx) },
                                label = { Text("${idx + 1}") }
                            )
                        }
                    }
                }
                PdfToImageSelectionMode.CUSTOM_RANGE -> {
                    OutlinedTextField(
                        value = conv.pdfToImageCustomRange,
                        onValueChange = onCustomRangeChange,
                        label = { Text("Page range (e.g., 1-3, 5)") },
                        singleLine = true,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("pdf_to_image_range_input")
                    )
                }
                PdfToImageSelectionMode.INDIVIDUAL_PAGES -> {
                    Text("Tap pages to include:", style = MaterialTheme.typography.labelMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                        for (idx in 0 until minOf(totalPages, 30)) {
                            FilterChip(
                                selected = idx in conv.pdfToImageSelectedPages,
                                onClick = { onTogglePage(idx) },
                                label = { Text("P${idx + 1}") }
                            )
                        }
                    }
                }
            }

            Text("Resolution (DPI)", style = MaterialTheme.typography.titleSmall)
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                ConversionLayoutMath.DPI_PRESETS.forEach { dpi ->
                    FilterChip(
                        selected = conv.pdfToImageDpi == dpi && conv.pdfToImageCustomDpiInput.isBlank(),
                        onClick = { onSelectDpi(dpi) },
                        label = { Text("$dpi DPI") }
                    )
                }
            }

            OutlinedTextField(
                value = conv.pdfToImageCustomDpiInput,
                onValueChange = onCustomDpiChange,
                label = { Text("Custom DPI (${ConversionLayoutMath.MIN_DPI}–${ConversionLayoutMath.MAX_DPI}, optional)") },
                singleLine = true,
                modifier = Modifier.fillMaxWidth()
            )

            if (!isPng) {
                Text("JPEG Quality", style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    JpegExportQuality.entries.forEach { quality ->
                        FilterChip(
                            selected = conv.pdfToImageJpegQuality == quality,
                            onClick = { onSelectJpegQuality(quality) },
                            label = { Text(quality.displayLabel) }
                        )
                    }
                }
            } else {
                StatusPill(
                    text = "Lossless PNG · Sharp text & graphics",
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                )
            }

            if (showLargeWarning) {
                Surface(
                    color = FolioTheme.extended.noticeContainer.copy(alpha = 0.7f),
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier.padding(10.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.WarningAmber,
                            contentDescription = null,
                            tint = FolioTheme.extended.notice,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = "Exporting $estimatedCount page(s) at ${conv.pdfToImageDpi} DPI may use extra storage and time. Pages render sequentially to stay memory-safe.",
                            style = MaterialTheme.typography.bodySmall
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun PdfToTxtControlPanel(
    uiState: PdfOperationUiState,
    viewModel: PdfOperationViewModel
) {
    val conv = uiState.conversion
    Column(
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.testTag("pdf_to_txt_panel")
    ) {
        Surface(
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("Page Separators", style = MaterialTheme.typography.titleSmall)
                        Text(
                            text = "Insert readable '--- Page N ---' headings between pages.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = conv.pdfToTxtIncludeSeparators,
                        onCheckedChange = viewModel::setPdfToTxtIncludeSeparators
                    )
                }

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text("OCR Scanned Pages", style = MaterialTheme.typography.titleSmall)
                        Text(
                            text = "Automatically run offline OCR on image-only pages while preserving digital text directly.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    Switch(
                        checked = conv.pdfToTxtEnableOcr,
                        onCheckedChange = viewModel::setPdfToTxtEnableOcr
                    )
                }
            }
        }

        if (conv.pdfToTxtEnableOcr && (
                uiState.ocrInspection?.scannedPageIndices?.isNotEmpty() == true ||
                    uiState.ocrInspection?.mixedContentPageIndices?.isNotEmpty() == true ||
                    uiState.pendingOcrModelConsent != null
                )
        ) {
            OcrPdfConfigPanel(
                languageMode = uiState.ocrLanguageMode,
                selectedManualLanguageCodes = uiState.selectedManualLanguageCodes,
                modelInfos = uiState.ocrModels,
                inspection = uiState.ocrInspection,
                forceReOcrEmbeddedPages = false,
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
                onToggleForceReOcr = {},
                onApproveConsentAndResume = viewModel::approveAndDownloadMissingModelsThenResume,
                onDismissConsent = viewModel::dismissOcrModelConsent,
                handwritingDescriptor = uiState.handwritingDescriptor
            )
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun TxtToPdfControlPanel(
    uiState: PdfOperationUiState,
    viewModel: PdfOperationViewModel
) {
    val conv = uiState.conversion
    var showAdvanced by remember { mutableStateOf(false) }

    Column(
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.testTag("txt_to_pdf_panel")
    ) {
        if (uiState.selectedDocuments.isNotEmpty()) {
            val file = uiState.selectedDocuments.first()
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(file.metadata.fileName, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(formatByteSize(file.metadata.sizeBytes), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    OutlinedButton(onClick = viewModel::clearSelectedInputFile) {
                        Text("Use Pasted Text")
                    }
                }
            }
        } else {
            OutlinedTextField(
                value = conv.txtInlineContent,
                onValueChange = viewModel::updateTxtInlineContent,
                label = { Text("Paste or type Unicode text (English, বাংলা, हिन्दी, etc.)") },
                minLines = 5,
                maxLines = 12,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("txt_to_pdf_inline_input")
            )
        }

        Surface(
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Page Size & Orientation", style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(ConversionPageSize.A4, ConversionPageSize.LETTER).forEach { sz ->
                        FilterChip(
                            selected = conv.txtPageSize == sz,
                            onClick = { viewModel.setTxtPageSize(sz) },
                            label = { Text(sz.displayLabel) }
                        )
                    }
                    listOf(ConversionOrientation.PORTRAIT, ConversionOrientation.LANDSCAPE).forEach { orient ->
                        FilterChip(
                            selected = conv.txtOrientation == orient,
                            onClick = { viewModel.setTxtOrientation(orient) },
                            label = { Text(orient.displayLabel) }
                        )
                    }
                }

                TextButton(
                    onClick = { showAdvanced = !showAdvanced },
                    modifier = Modifier.testTag("txt_to_pdf_advanced_toggle")
                ) {
                    Text(if (showAdvanced) "Hide Typography & Margins" else "Typography & Margins")
                    Spacer(Modifier.width(4.dp))
                    Icon(
                        imageVector = if (showAdvanced) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                }

                if (showAdvanced) {
                    Text("Margins", style = MaterialTheme.typography.labelMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            ConversionMarginPreset.SMALL,
                            ConversionMarginPreset.NORMAL,
                            ConversionMarginPreset.LARGE
                        ).forEach { m ->
                            FilterChip(
                                selected = conv.txtMargins == m,
                                onClick = { viewModel.setTxtMargins(m) },
                                label = { Text(m.displayLabel) }
                            )
                        }
                    }

                    Text("Font Size: ${String.format(Locale.US, "%.1f pt", conv.txtFontSizePt)}", style = MaterialTheme.typography.labelMedium)
                    Slider(
                        value = conv.txtFontSizePt,
                        onValueChange = viewModel::setTxtFontSizePt,
                        valueRange = 8f..20f
                    )

                    Text("Line Spacing: ${String.format(Locale.US, "%.2fx", conv.txtLineSpacing)}", style = MaterialTheme.typography.labelMedium)
                    Slider(
                        value = conv.txtLineSpacing,
                        onValueChange = viewModel::setTxtLineSpacing,
                        valueRange = 1.1f..2.0f
                    )

                    Text("Alignment", style = MaterialTheme.typography.labelMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        TextAlignmentOption.entries.forEach { align ->
                            FilterChip(
                                selected = conv.txtAlignment == align,
                                onClick = { viewModel.setTxtAlignment(align) },
                                label = { Text(align.displayLabel) }
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Include Page Numbers", style = MaterialTheme.typography.bodyMedium)
                        Switch(
                            checked = conv.txtIncludePageNumbers,
                            onCheckedChange = viewModel::setTxtIncludePageNumbers
                        )
                    }
                }
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun HtmlToPdfControlPanel(
    uiState: PdfOperationUiState,
    viewModel: PdfOperationViewModel
) {
    val conv = uiState.conversion
    var showAdvanced by remember { mutableStateOf(false) }

    Column(
        verticalArrangement = Arrangement.spacedBy(12.dp),
        modifier = Modifier.testTag("html_to_pdf_panel")
    ) {
        Surface(
            color = FolioTheme.extended.successContainer.copy(alpha = 0.55f),
            shape = MaterialTheme.shapes.small,
            modifier = Modifier.fillMaxWidth()
        ) {
            Row(
                modifier = Modifier.padding(10.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Icon(Icons.Outlined.Security, contentDescription = null, tint = FolioTheme.extended.success, modifier = Modifier.size(18.dp))
                Text(
                    text = "Offline Safe Mode: scripts, remote URLs, and unsafe paths are blocked automatically.",
                    style = MaterialTheme.typography.bodySmall
                )
            }
        }

        if (uiState.selectedDocuments.isNotEmpty()) {
            val file = uiState.selectedDocuments.first()
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainer,
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(file.metadata.fileName, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(formatByteSize(file.metadata.sizeBytes), style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    OutlinedButton(onClick = viewModel::clearSelectedInputFile) {
                        Text("Use Pasted HTML")
                    }
                }
            }
        } else {
            OutlinedTextField(
                value = conv.htmlInlineContent,
                onValueChange = viewModel::updateHtmlInlineContent,
                label = { Text("Paste HTML markup (e.g., <h1>Report</h1><p>…</p>)") },
                minLines = 5,
                maxLines = 12,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("html_to_pdf_inline_input")
            )
        }

        Surface(
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(
                modifier = Modifier.padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Text("Page Size & Orientation", style = MaterialTheme.typography.titleSmall)
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    listOf(ConversionPageSize.A4, ConversionPageSize.LETTER).forEach { sz ->
                        FilterChip(
                            selected = conv.htmlPageSize == sz,
                            onClick = { viewModel.setHtmlPageSize(sz) },
                            label = { Text(sz.displayLabel) }
                        )
                    }
                    listOf(ConversionOrientation.PORTRAIT, ConversionOrientation.LANDSCAPE).forEach { orient ->
                        FilterChip(
                            selected = conv.htmlOrientation == orient,
                            onClick = { viewModel.setHtmlOrientation(orient) },
                            label = { Text(orient.displayLabel) }
                        )
                    }
                }

                TextButton(
                    onClick = { showAdvanced = !showAdvanced },
                    modifier = Modifier.testTag("html_to_pdf_advanced_toggle")
                ) {
                    Text(if (showAdvanced) "Hide Layout & Resource Options" else "Layout & Resource Options")
                    Spacer(Modifier.width(4.dp))
                    Icon(
                        imageVector = if (showAdvanced) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                        contentDescription = null,
                        modifier = Modifier.size(18.dp)
                    )
                }

                if (showAdvanced) {
                    Text("Margins", style = MaterialTheme.typography.labelMedium)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            ConversionMarginPreset.SMALL,
                            ConversionMarginPreset.NORMAL,
                            ConversionMarginPreset.LARGE
                        ).forEach { m ->
                            FilterChip(
                                selected = conv.htmlMargins == m,
                                onClick = { viewModel.setHtmlMargins(m) },
                                label = { Text(m.displayLabel) }
                            )
                        }
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text("Background Graphics & Shading", style = MaterialTheme.typography.bodyMedium)
                        Switch(
                            checked = conv.htmlIncludeBackgrounds,
                            onCheckedChange = viewModel::setHtmlIncludeBackgrounds
                        )
                    }

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Safe Local Resources", style = MaterialTheme.typography.bodyMedium)
                            Text(
                                text = "Allow relative CSS/images inside the HTML file's own folder.",
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = conv.htmlAllowSafeLocalResources,
                            onCheckedChange = viewModel::setHtmlAllowSafeLocalResources
                        )
                    }
                }
            }
        }
    }
}
