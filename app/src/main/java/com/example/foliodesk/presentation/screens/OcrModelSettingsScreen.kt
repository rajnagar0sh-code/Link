package com.example.foliodesk.presentation.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Cancel
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.foliodesk.core.shared.ocr.OcrModelDefinition
import com.example.foliodesk.core.shared.ocr.OcrModelInfo
import com.example.foliodesk.core.shared.ocr.OcrModelInstallState
import com.example.foliodesk.core.shared.ocr.OcrModelType
import com.example.foliodesk.core.shared.ocr.UnavailableHandwritingOcrProvider
import com.example.foliodesk.presentation.components.StatusPill
import com.example.foliodesk.presentation.components.formatByteSize
import com.example.foliodesk.presentation.theme.FolioTheme
import kotlin.math.roundToInt

private enum class OcrModelFilter(val label: String) {
    ALL("All"),
    INSTALLED("Installed"),
    LANGUAGES("Languages"),
    SCRIPTS("Scripts"),
    OSD("Auto-Detect OSD")
}

@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun OcrModelSettingsScreen(
    models: List<OcrModelInfo>,
    ocrStorageBytes: Long,
    isModelInUse: (String) -> Boolean,
    onRefresh: () -> Unit,
    onDownloadModel: (OcrModelDefinition) -> Unit,
    onCancelDownload: (String) -> Unit,
    onDeleteModel: (OcrModelDefinition) -> Unit,
    onNavigateBack: () -> Unit,
    modifier: Modifier = Modifier
) {
    var searchQuery by remember { mutableStateOf("") }
    var activeFilter by remember { mutableStateOf(OcrModelFilter.ALL) }
    var pendingDownload by remember { mutableStateOf<OcrModelDefinition?>(null) }
    var pendingDelete by remember { mutableStateOf<OcrModelDefinition?>(null) }
    var blockedDeleteModel by remember { mutableStateOf<OcrModelDefinition?>(null) }

    LaunchedEffect(Unit) {
        onRefresh()
    }

    val osdModel = remember(models) {
        models.firstOrNull { it.model.modelType == OcrModelType.OSD_SUPPORT }
    }
    val installedLanguages = remember(models) {
        models.count { it.model.modelType == OcrModelType.LANGUAGE && it.state == OcrModelInstallState.INSTALLED }
    }
    val installedScripts = remember(models) {
        models.count { it.model.modelType == OcrModelType.SCRIPT && it.state == OcrModelInstallState.INSTALLED }
    }
    val measuredInstalledBytes = remember(models, ocrStorageBytes) {
        maxOf(ocrStorageBytes, models.filter { it.state == OcrModelInstallState.INSTALLED }.sumOf { it.installedBytes })
    }

    val filteredModels = remember(models, searchQuery, activeFilter) {
        val q = searchQuery.trim().lowercase()
        models.filter { info ->
            val matchesFilter = when (activeFilter) {
                OcrModelFilter.ALL -> true
                OcrModelFilter.INSTALLED -> info.state == OcrModelInstallState.INSTALLED
                OcrModelFilter.LANGUAGES -> info.model.modelType == OcrModelType.LANGUAGE
                OcrModelFilter.SCRIPTS -> info.model.modelType == OcrModelType.SCRIPT
                OcrModelFilter.OSD -> info.model.modelType == OcrModelType.OSD_SUPPORT
            }
            val matchesQuery = q.isEmpty() ||
                info.model.displayName.lowercase().contains(q) ||
                info.model.nativeName.lowercase().contains(q) ||
                info.model.code.lowercase().contains(q) ||
                info.model.scriptName.lowercase().contains(q)
            matchesFilter && matchesQuery
        }
    }

    val osdEntries = remember(filteredModels) {
        filteredModels.filter { it.model.modelType == OcrModelType.OSD_SUPPORT }
    }
    val languageEntries = remember(filteredModels) {
        filteredModels.filter { it.model.modelType == OcrModelType.LANGUAGE }
    }
    val scriptEntries = remember(filteredModels) {
        filteredModels.filter { it.model.modelType == OcrModelType.SCRIPT }
    }

    Scaffold(
        modifier = modifier
            .fillMaxSize()
            .testTag("ocr_model_settings_screen"),
        topBar = {
            TopAppBar(
                title = {
                    Text(
                        text = stringResource(R.string.settings_section_ocr),
                        style = MaterialTheme.typography.titleLarge
                    )
                },
                navigationIcon = {
                    IconButton(
                        onClick = onNavigateBack,
                        modifier = Modifier.testTag("ocr_settings_back_button")
                    ) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                            contentDescription = stringResource(R.string.viewer_back)
                        )
                    }
                },
                actions = {
                    IconButton(
                        onClick = onRefresh,
                        modifier = Modifier.testTag("ocr_settings_refresh_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Refresh,
                            contentDescription = "Refresh OCR model status"
                        )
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
                    .widthIn(max = 880.dp)
                    .testTag("ocr_models_list"),
                contentPadding = PaddingValues(
                    start = horizontalPadding,
                    end = horizontalPadding,
                    top = 14.dp,
                    bottom = 32.dp
                ),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                item(key = "ocr_summary_card") {
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
                        shape = MaterialTheme.shapes.medium
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Text(
                                text = "Offline OCR Storage Summary",
                                style = MaterialTheme.typography.titleMedium,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            SummaryMetricRow(
                                label = "Installed language packs",
                                value = installedLanguages.toString()
                            )
                            SummaryMetricRow(
                                label = "Installed script models",
                                value = installedScripts.toString()
                            )
                            SummaryMetricRow(
                                label = "Auto-detect OSD support",
                                value = when (osdModel?.state) {
                                    OcrModelInstallState.INSTALLED -> "Installed"
                                    OcrModelInstallState.DOWNLOADING -> "Downloading"
                                    OcrModelInstallState.CORRUPTED -> "Needs re-download"
                                    else -> "Not installed"
                                }
                            )
                            SummaryMetricRow(
                                label = "Total OCR pack storage",
                                value = formatByteSize(measuredInstalledBytes)
                            )
                            HorizontalDivider(color = FolioTheme.extended.subtleBorder)
                            Text(
                                text = "Models download over HTTPS from tesseract-ocr/tessdata_fast (4.1.0) only after your confirmation. No document data is ever uploaded.",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                }

                item(key = "ocr_search_and_filters") {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        OutlinedTextField(
                            value = searchQuery,
                            onValueChange = { searchQuery = it },
                            placeholder = { Text("Filter languages, codes, or scripts…") },
                            leadingIcon = {
                                Icon(
                                    imageVector = Icons.Outlined.Search,
                                    contentDescription = null
                                )
                            },
                            singleLine = true,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("ocr_settings_search_input")
                        )
                        FlowRow(
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                            verticalArrangement = Arrangement.spacedBy(6.dp)
                        ) {
                            OcrModelFilter.entries.forEach { filter ->
                                FilterChip(
                                    selected = activeFilter == filter,
                                    onClick = { activeFilter = filter },
                                    label = { Text(filter.label) },
                                    modifier = Modifier.testTag("ocr_filter_${filter.name.lowercase()}")
                                )
                            }
                        }
                    }
                }

                if (osdEntries.isNotEmpty()) {
                    item(key = "header_osd") {
                        OcrGroupHeader(
                            title = "Orientation & Script Detection (OSD)",
                            subtitle = "Used by Automatic language detection to identify page scripts."
                        )
                    }
                    items(osdEntries, key = { "osd_${it.code}" }) { info ->
                        OcrModelRowCard(
                            info = info,
                            inUse = isModelInUse(info.code),
                            onRequestDownload = { pendingDownload = info.model },
                            onCancelDownload = { onCancelDownload(info.code) },
                            onRequestDelete = {
                                if (isModelInUse(info.code)) {
                                    blockedDeleteModel = info.model
                                } else {
                                    pendingDelete = info.model
                                }
                            }
                        )
                    }
                }

                if (languageEntries.isNotEmpty()) {
                    item(key = "header_languages") {
                        OcrGroupHeader(
                            title = "Language Models (${languageEntries.size})",
                            subtitle = "Download printed-text recognition packs for manual or automatic OCR."
                        )
                    }
                    items(languageEntries, key = { "lang_${it.code}" }) { info ->
                        OcrModelRowCard(
                            info = info,
                            inUse = isModelInUse(info.code),
                            onRequestDownload = { pendingDownload = info.model },
                            onCancelDownload = { onCancelDownload(info.code) },
                            onRequestDelete = {
                                if (isModelInUse(info.code)) {
                                    blockedDeleteModel = info.model
                                } else {
                                    pendingDelete = info.model
                                }
                            }
                        )
                    }
                }

                if (scriptEntries.isNotEmpty()) {
                    item(key = "header_scripts") {
                        OcrGroupHeader(
                            title = "Script Models (${scriptEntries.size})",
                            subtitle = "Broad writing-system models supporting multilingual automatic detection."
                        )
                    }
                    items(scriptEntries, key = { "script_${it.code}" }) { info ->
                        OcrModelRowCard(
                            info = info,
                            inUse = isModelInUse(info.code),
                            onRequestDownload = { pendingDownload = info.model },
                            onCancelDownload = { onCancelDownload(info.code) },
                            onRequestDelete = {
                                if (isModelInUse(info.code)) {
                                    blockedDeleteModel = info.model
                                } else {
                                    pendingDelete = info.model
                                }
                            }
                        )
                    }
                }

                if (filteredModels.isEmpty()) {
                    item(key = "ocr_empty_filter") {
                        Surface(
                            modifier = Modifier.fillMaxWidth(),
                            color = MaterialTheme.colorScheme.surface,
                            border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
                            shape = MaterialTheme.shapes.medium
                        ) {
                            Text(
                                text = "No OCR models match your current filter.",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.padding(16.dp)
                            )
                        }
                    }
                }

                item(key = "ocr_handwriting_notice") {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("ocr_handwriting_capability_card"),
                        color = MaterialTheme.colorScheme.surfaceContainerLow,
                        border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
                        shape = MaterialTheme.shapes.medium
                    ) {
                        Row(
                            modifier = Modifier.padding(14.dp),
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                            verticalAlignment = Alignment.Top
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Info,
                                contentDescription = null,
                                tint = FolioTheme.extended.accentCopper,
                                modifier = Modifier.size(20.dp)
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                Text(
                                    text = "Handwriting OCR Status",
                                    style = MaterialTheme.typography.titleSmall,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Text(
                                    text = UnavailableHandwritingOcrProvider.DEFAULT_UNAVAILABLE_REASON,
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                    }
                }
            }
        }
    }

    pendingDownload?.let { model ->
        AlertDialog(
            onDismissRequest = { pendingDownload = null },
            modifier = Modifier.testTag("ocr_download_confirm_dialog"),
            title = { Text("Download ${model.displayName}?") },
            text = {
                Text(
                    text = "This will download approximately ${formatByteSize(model.approximateSizeBytes)} over HTTPS from the official Tesseract tessdata_fast 4.1.0 repository (raw.githubusercontent.com) into app storage for offline OCR.\n\nNo document data is uploaded."
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val target = model
                        pendingDownload = null
                        onDownloadModel(target)
                    },
                    modifier = Modifier.testTag("ocr_download_confirm_button")
                ) {
                    Text("Download")
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingDownload = null },
                    modifier = Modifier.testTag("ocr_download_cancel_dialog_button")
                ) {
                    Text("Cancel")
                }
            }
        )
    }

    pendingDelete?.let { model ->
        val extraWarning = when (model.code) {
            "osd" -> "\n\nNote: Removing OSD support disables offline script auto-detection until it is downloaded again."
            "eng" -> "\n\nNote: Removing English disables English OCR until you download it again."
            else -> ""
        }
        AlertDialog(
            onDismissRequest = { pendingDelete = null },
            modifier = Modifier.testTag("ocr_delete_confirm_dialog"),
            title = { Text("Remove ${model.displayName}?") },
            text = {
                Text(
                    text = "This deletes the offline OCR language pack from app storage to free space. Your documents and exports are not affected.$extraWarning"
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        val target = model
                        pendingDelete = null
                        onDeleteModel(target)
                    },
                    modifier = Modifier.testTag("ocr_delete_confirm_button")
                ) {
                    Text("Remove")
                }
            },
            dismissButton = {
                TextButton(onClick = { pendingDelete = null }) {
                    Text("Cancel")
                }
            }
        )
    }

    blockedDeleteModel?.let { model ->
        AlertDialog(
            onDismissRequest = { blockedDeleteModel = null },
            modifier = Modifier.testTag("ocr_delete_blocked_dialog"),
            title = { Text("Model Currently In Use") },
            text = {
                Text(
                    text = "${model.displayName} is actively used by a running OCR job. Wait for the OCR job to finish or cancel it before removing this pack."
                )
            },
            confirmButton = {
                TextButton(onClick = { blockedDeleteModel = null }) {
                    Text("OK")
                }
            }
        )
    }
}

@Composable
private fun OcrGroupHeader(title: String, subtitle: String) {
    Column(
        modifier = Modifier.padding(top = 6.dp),
        verticalArrangement = Arrangement.spacedBy(2.dp)
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
            color = MaterialTheme.colorScheme.onBackground
        )
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
    }
}

@Composable
private fun OcrModelRowCard(
    info: OcrModelInfo,
    inUse: Boolean,
    onRequestDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onRequestDelete: () -> Unit
) {
    Surface(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("ocr_model_row_${info.code}"),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
        shape = MaterialTheme.shapes.medium
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(end = 10.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    val title = if (info.model.nativeName.isNotBlank() && info.model.nativeName != info.model.displayName) {
                        "${info.model.displayName} (${info.model.nativeName})"
                    } else {
                        info.model.displayName
                    }
                    Text(
                        text = title,
                        style = MaterialTheme.typography.titleSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    val sizeText = if (info.state == OcrModelInstallState.INSTALLED && info.installedBytes > 0L) {
                        "Installed · ${formatByteSize(info.installedBytes)}"
                    } else {
                        "Approx. ${formatByteSize(info.model.approximateSizeBytes)}"
                    }
                    Text(
                        text = "${info.model.code} · ${info.model.scriptName} · $sizeText",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }

                StatusPill(
                    text = when (info.state) {
                        OcrModelInstallState.INSTALLED -> if (inUse) "In Use" else "Installed"
                        OcrModelInstallState.DOWNLOADING -> "${(info.downloadProgress * 100f).roundToInt()}%"
                        OcrModelInstallState.CORRUPTED -> "Corrupted"
                        OcrModelInstallState.ERROR -> "Error"
                        OcrModelInstallState.NOT_INSTALLED -> "Not Installed"
                    },
                    containerColor = when (info.state) {
                        OcrModelInstallState.INSTALLED -> FolioTheme.extended.successContainer
                        OcrModelInstallState.DOWNLOADING -> FolioTheme.extended.accentCopperContainer
                        OcrModelInstallState.CORRUPTED, OcrModelInstallState.ERROR -> MaterialTheme.colorScheme.errorContainer
                        OcrModelInstallState.NOT_INSTALLED -> MaterialTheme.colorScheme.surfaceContainer
                    },
                    contentColor = when (info.state) {
                        OcrModelInstallState.INSTALLED -> FolioTheme.extended.success
                        OcrModelInstallState.DOWNLOADING -> FolioTheme.extended.accentCopper
                        OcrModelInstallState.CORRUPTED, OcrModelInstallState.ERROR -> MaterialTheme.colorScheme.error
                        OcrModelInstallState.NOT_INSTALLED -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }

            if (info.state == OcrModelInstallState.DOWNLOADING) {
                LinearProgressIndicator(
                    progress = { info.downloadProgress.coerceIn(0f, 1f) },
                    modifier = Modifier.fillMaxWidth()
                )
            }

            info.errorMessage?.takeIf { it.isNotBlank() }?.let { err ->
                Text(
                    text = err,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End
            ) {
                when (info.state) {
                    OcrModelInstallState.NOT_INSTALLED,
                    OcrModelInstallState.CORRUPTED,
                    OcrModelInstallState.ERROR -> {
                        OutlinedButton(
                            onClick = onRequestDownload,
                            modifier = Modifier.testTag("ocr_model_download_${info.code}")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.CloudDownload,
                                contentDescription = null,
                                modifier = Modifier
                                    .padding(end = 6.dp)
                                    .size(16.dp)
                            )
                            Text(if (info.state == OcrModelInstallState.CORRUPTED) "Re-download" else "Download")
                        }
                    }

                    OcrModelInstallState.DOWNLOADING -> {
                        OutlinedButton(
                            onClick = onCancelDownload,
                            modifier = Modifier.testTag("ocr_model_cancel_${info.code}")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Cancel,
                                contentDescription = null,
                                modifier = Modifier
                                    .padding(end = 6.dp)
                                    .size(16.dp)
                            )
                            Text("Cancel")
                        }
                    }

                    OcrModelInstallState.INSTALLED -> {
                        OutlinedButton(
                            onClick = onRequestDelete,
                            modifier = Modifier.testTag("ocr_model_delete_${info.code}")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.DeleteOutline,
                                contentDescription = null,
                                modifier = Modifier
                                    .padding(end = 6.dp)
                                    .size(16.dp)
                            )
                            Text(if (inUse) "In Use" else "Remove")
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SummaryMetricRow(label: String, value: String) {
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
