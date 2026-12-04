package com.example.foliodesk.presentation.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.OpenInNew
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.ContentCopy
import androidx.compose.material.icons.outlined.FolderZip
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.SaveAlt
import androidx.compose.material.icons.outlined.Share
import androidx.compose.material.icons.outlined.Visibility
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil.compose.AsyncImage
import com.example.foliodesk.core.shared.domain.model.DocumentItem
import com.example.foliodesk.core.shared.ocr.OcrJobSummary
import com.example.foliodesk.core.shared.processing.ArtifactFormat
import com.example.foliodesk.core.shared.processing.CompressionSummary
import com.example.foliodesk.core.shared.processing.ConversionSummary
import com.example.foliodesk.core.shared.processing.ProcessingArtifact
import com.example.foliodesk.presentation.components.StatusPill
import com.example.foliodesk.presentation.components.formatByteSize
import com.example.foliodesk.presentation.theme.FolioTheme
import java.util.Locale
import kotlin.math.abs

/**
 * Reusable format-aware verified result surface for all Phase 2 PDF tools and Phase 3 conversion tools.
 * Supports PDF, JPG, PNG, TXT, HTML, and ZIP artifacts with Save As, Share, Preview, Open With, and ZIP bundling.
 */
@Composable
fun ConversionVerifiedResultSection(
    summaryText: String,
    compressionSummary: CompressionSummary?,
    ocrSummary: OcrJobSummary?,
    conversionSummary: ConversionSummary?,
    artifacts: List<ProcessingArtifact>,
    indexedDocs: List<DocumentItem>,
    zipBundleArtifact: ProcessingArtifact?,
    zipBundleDocument: DocumentItem?,
    isCreatingZipBundle: Boolean,
    exportMessage: String?,
    onPackageAsZip: () -> Unit,
    onLoadTextContent: suspend (String) -> String?,
    onOpenInViewer: (documentId: String, uriReference: String) -> Unit,
    onOpenExternal: (DocumentItem) -> Unit,
    onSaveCopy: (ProcessingArtifact) -> Unit,
    onShare: (DocumentItem) -> Unit,
    onRetryOcrManually: () -> Unit
) {
    var previewImageArtifact by remember { mutableStateOf<ProcessingArtifact?>(null) }
    var previewTextArtifact by remember { mutableStateOf<ProcessingArtifact?>(null) }
    val hasMultipleImages = artifacts.count { it.format == ArtifactFormat.JPG || it.format == ArtifactFormat.PNG } >= 2

    Surface(
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.5.dp, FolioTheme.extended.success),
        shape = MaterialTheme.shapes.large,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("operation_verified_result_card")
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.CheckCircle,
                    contentDescription = null,
                    tint = FolioTheme.extended.success
                )
                Column {
                    Text(
                        text = "Saved to Workspace",
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = summaryText,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            if (compressionSummary != null) {
                CompressionDeltaCard(summary = compressionSummary)
            }

            if (ocrSummary != null) {
                OcrSummaryResultCard(
                    summary = ocrSummary,
                    onRetryManually = onRetryOcrManually
                )
            }

            if (conversionSummary != null) {
                ConversionSummaryBanner(summary = conversionSummary)
            }

            if (!exportMessage.isNullOrBlank()) {
                Surface(
                    color = FolioTheme.extended.successContainer.copy(alpha = 0.7f),
                    shape = MaterialTheme.shapes.small,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Text(
                        text = exportMessage,
                        style = MaterialTheme.typography.bodySmall,
                        color = FolioTheme.extended.success,
                        modifier = Modifier.padding(10.dp)
                    )
                }
            }

            // Multi-image ZIP packaging card (PDF to JPG / PDF to PNG)
            if (hasMultipleImages) {
                Surface(
                    color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.55f),
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        if (zipBundleArtifact == null) {
                            OutlinedButton(
                                onClick = onPackageAsZip,
                                enabled = !isCreatingZipBundle,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("result_package_zip_button")
                            ) {
                                if (isCreatingZipBundle) {
                                    CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp)
                                    Spacer(Modifier.width(8.dp))
                                    Text("Creating Verified ZIP…")
                                } else {
                                    Icon(Icons.Outlined.FolderZip, contentDescription = null, modifier = Modifier.size(18.dp))
                                    Spacer(Modifier.width(8.dp))
                                    Text("Save All ${artifacts.size} Images as ZIP")
                                }
                            }
                        } else {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Column(modifier = Modifier.weight(1f)) {
                                    Text(zipBundleArtifact.fileName, style = MaterialTheme.typography.titleSmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                    Text(
                                        "ZIP archive · ${formatByteSize(zipBundleArtifact.sizeBytes)}",
                                        style = MaterialTheme.typography.labelSmall,
                                        color = MaterialTheme.colorScheme.onSurfaceVariant
                                    )
                                }
                                StatusPill(
                                    text = "Verified ZIP",
                                    containerColor = FolioTheme.extended.successContainer,
                                    contentColor = FolioTheme.extended.success
                                )
                            }
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp)
                            ) {
                                Button(
                                    onClick = { onSaveCopy(zipBundleArtifact) },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("result_zip_save_as")
                                ) {
                                    Icon(Icons.Outlined.SaveAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                                    Spacer(Modifier.width(6.dp))
                                    Text("Save ZIP")
                                }
                                if (zipBundleDocument != null) {
                                    OutlinedButton(
                                        onClick = { onShare(zipBundleDocument) },
                                        modifier = Modifier.testTag("result_zip_share")
                                    ) {
                                        Icon(Icons.Outlined.Share, contentDescription = null, modifier = Modifier.size(16.dp))
                                        Spacer(Modifier.width(4.dp))
                                        Text("Share")
                                    }
                                }
                            }
                        }
                    }
                }
            }

            artifacts.forEachIndexed { idx, artifact ->
                val matchingDoc = indexedDocs.getOrNull(idx)
                Surface(
                    color = MaterialTheme.colorScheme.surfaceContainer,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("result_artifact_card_$idx")
                ) {
                    Column(
                        modifier = Modifier.padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            if (artifact.format == ArtifactFormat.JPG || artifact.format == ArtifactFormat.PNG) {
                                AsyncImage(
                                    model = artifact.uriReference,
                                    contentDescription = artifact.fileName,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier
                                        .size(52.dp)
                                        .clip(MaterialTheme.shapes.small)
                                        .background(MaterialTheme.colorScheme.surfaceContainerHigh)
                                )
                            }
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = artifact.fileName,
                                    style = MaterialTheme.typography.titleSmall,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                val detail = buildList {
                                    add(artifact.format.displayLabel)
                                    add(formatByteSize(artifact.sizeBytes))
                                    if (artifact.format == ArtifactFormat.PDF && artifact.pageCount != null) {
                                        add("${artifact.pageCount} page(s)")
                                    }
                                    if (artifact.imageWidthPx != null && artifact.imageHeightPx != null) {
                                        add("${artifact.imageWidthPx}×${artifact.imageHeightPx}px")
                                    }
                                }.joinToString(" · ")
                                Text(
                                    text = detail,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Button(
                                onClick = {
                                    when (artifact.format) {
                                        ArtifactFormat.PDF -> onOpenInViewer(matchingDoc?.id.orEmpty(), artifact.uriReference)
                                        ArtifactFormat.JPG, ArtifactFormat.PNG -> previewImageArtifact = artifact
                                        ArtifactFormat.TXT -> previewTextArtifact = artifact
                                        else -> matchingDoc?.let(onOpenExternal)
                                    }
                                },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("result_open_viewer_$idx")
                            ) {
                                Icon(
                                    imageVector = if (artifact.format == ArtifactFormat.PDF) Icons.AutoMirrored.Outlined.OpenInNew else Icons.Outlined.Visibility,
                                    contentDescription = null,
                                    modifier = Modifier.size(16.dp)
                                )
                                Spacer(modifier = Modifier.width(6.dp))
                                Text("Preview")
                            }
                            OutlinedButton(
                                onClick = { onSaveCopy(artifact) },
                                modifier = Modifier.testTag("result_export_$idx")
                            ) {
                                Icon(Icons.Outlined.SaveAlt, contentDescription = null, modifier = Modifier.size(16.dp))
                                Spacer(modifier = Modifier.width(4.dp))
                                Text("Save As")
                            }
                            if (matchingDoc != null) {
                                IconButton(
                                    onClick = { onShare(matchingDoc) },
                                    modifier = Modifier.testTag("result_share_$idx")
                                ) {
                                    Icon(Icons.Outlined.Share, contentDescription = "Share output")
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    previewImageArtifact?.let { img ->
        AlertDialog(
            onDismissRequest = { previewImageArtifact = null },
            title = { Text(img.fileName, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    AsyncImage(
                        model = img.uriReference,
                        contentDescription = img.fileName,
                        contentScale = ContentScale.Fit,
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(min = 180.dp, max = 420.dp)
                            .clip(MaterialTheme.shapes.medium)
                            .background(MaterialTheme.colorScheme.surfaceContainer)
                    )
                    if (img.imageWidthPx != null && img.imageHeightPx != null) {
                        Text(
                            text = "${img.format.displayLabel} · ${img.imageWidthPx}×${img.imageHeightPx}px · ${formatByteSize(img.sizeBytes)}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { previewImageArtifact = null }) { Text("Close") }
            }
        )
    }

    previewTextArtifact?.let { txt ->
        val clipboard = LocalClipboardManager.current
        var loadedText by remember(txt.uriReference) { mutableStateOf<String?>(null) }
        LaunchedEffect(txt.uriReference) {
            loadedText = onLoadTextContent(txt.uriReference) ?: "(Unable to read text file)"
        }
        AlertDialog(
            onDismissRequest = { previewTextArtifact = null },
            title = { Text(txt.fileName, maxLines = 1, overflow = TextOverflow.Ellipsis) },
            text = {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 140.dp, max = 380.dp)
                        .verticalScroll(rememberScrollState())
                ) {
                    Text(
                        text = loadedText ?: "Loading UTF-8 text…",
                        style = MaterialTheme.typography.bodySmall
                    )
                }
            },
            dismissButton = {
                TextButton(
                    onClick = {
                        loadedText?.let { clipboard.setText(AnnotatedString(it)) }
                    }
                ) {
                    Icon(Icons.Outlined.ContentCopy, contentDescription = null, modifier = Modifier.size(16.dp))
                    Spacer(Modifier.width(4.dp))
                    Text("Copy All")
                }
            },
            confirmButton = {
                TextButton(onClick = { previewTextArtifact = null }) { Text("Close") }
            }
        )
    }
}

@Composable
private fun ConversionSummaryBanner(summary: ConversionSummary) {
    val lines = buildList {
        summary.effectiveDpi?.let { add("Rendered at $it DPI") }
        if (summary.digitalPagesExtracted > 0 || summary.ocrPagesExtracted > 0) {
            add("Text extracted: ${summary.digitalPagesExtracted} digital page(s), ${summary.ocrPagesExtracted} OCR page(s)")
        }
        if (summary.blockedExternalResourceCount > 0) {
            add("Privacy shield blocked ${summary.blockedExternalResourceCount} external/unsafe HTML reference(s)")
        }
        addAll(summary.warnings)
    }
    if (lines.isEmpty()) return

    Surface(
        color = MaterialTheme.colorScheme.surfaceContainerLow,
        shape = MaterialTheme.shapes.small,
        modifier = Modifier.fillMaxWidth()
    ) {
        Column(
            modifier = Modifier.padding(10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp)
        ) {
            lines.forEach { msg ->
                Row(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Icon(
                        Icons.Outlined.Info,
                        contentDescription = null,
                        modifier = Modifier.size(14.dp),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }
        }
    }
}

@Composable
private fun CompressionDeltaCard(summary: CompressionSummary) {
    val pctText = String.format(Locale.US, "%.1f%%", abs(summary.percentReduction))
    Surface(
        color = if (summary.sizeIncreased) {
            FolioTheme.extended.noticeContainer.copy(alpha = 0.75f)
        } else {
            FolioTheme.extended.successContainer.copy(alpha = 0.55f)
        },
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("compression_delta_card")
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                Column {
                    Text("ORIGINAL", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(formatByteSize(summary.originalBytes), style = MaterialTheme.typography.titleMedium)
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("RESULT", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(formatByteSize(summary.compressedBytes), style = MaterialTheme.typography.titleMedium)
                }
                Column(horizontalAlignment = Alignment.End) {
                    Text("CHANGE", style = MaterialTheme.typography.labelSmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                    Text(
                        text = when {
                            summary.sizeIncreased -> "+$pctText"
                            summary.deltaBytes == 0L -> "0.0%"
                            else -> "-$pctText"
                        },
                        style = MaterialTheme.typography.titleMedium,
                        color = if (summary.sizeIncreased) FolioTheme.extended.notice else FolioTheme.extended.success
                    )
                }
            }

            Text(
                text = "Inspected ${summary.imagesInspected} image(s) · Optimized ${summary.imagesOptimized} image(s) · Compressed ${summary.streamsOptimized} stream(s)",
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )

            if (summary.sizeIncreased) {
                Text(
                    text = "Notice: This PDF was already tightly optimized and re-saving increased its size. Your original file remains completely untouched.",
                    style = MaterialTheme.typography.bodySmall,
                    color = FolioTheme.extended.notice
                )
            }
        }
    }
}
