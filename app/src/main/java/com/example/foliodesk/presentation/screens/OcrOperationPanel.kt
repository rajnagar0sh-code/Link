package com.example.foliodesk.presentation.screens

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.ErrorOutline
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.Checkbox
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.InputChip
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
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
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.example.foliodesk.core.shared.ocr.OcrDocumentInspection
import com.example.foliodesk.core.shared.ocr.OcrJobSummary
import com.example.foliodesk.core.shared.ocr.OcrLanguageCatalog
import com.example.foliodesk.core.shared.ocr.OcrLanguageMode
import com.example.foliodesk.core.shared.ocr.OcrModelDefinition
import com.example.foliodesk.core.shared.ocr.OcrModelInfo
import com.example.foliodesk.core.shared.ocr.OcrModelInstallState
import com.example.foliodesk.core.shared.ocr.OcrModelType
import com.example.foliodesk.core.shared.ocr.OcrProviderDescriptor
import com.example.foliodesk.core.shared.ocr.UnavailableHandwritingOcrProvider
import com.example.foliodesk.core.shared.processing.ProcessingError
import com.example.foliodesk.presentation.components.StatusPill
import com.example.foliodesk.presentation.components.formatByteSize
import com.example.foliodesk.presentation.theme.FolioTheme
import java.util.Locale

private enum class ManageLanguagesFilter(val label: String) {
    INSTALLED("Installed"),
    AVAILABLE("Available"),
    ALL("All")
}

@Composable
fun OcrPdfConfigPanel(
    languageMode: OcrLanguageMode,
    selectedManualLanguageCodes: List<String>,
    modelInfos: List<OcrModelInfo>,
    inspection: OcrDocumentInspection?,
    forceReOcrEmbeddedPages: Boolean,
    pendingConsent: ProcessingError.MissingOcrModels?,
    isDownloadingConsentModels: Boolean,
    ocrActionMessage: String?,
    isRunning: Boolean,
    isModelInUse: (String) -> Boolean,
    onSelectMode: (OcrLanguageMode) -> Unit,
    onConfirmManualLanguages: (List<String>) -> Unit,
    onDownloadModel: (OcrModelDefinition) -> Unit,
    onCancelDownload: (String) -> Unit,
    onDeleteModel: (OcrModelDefinition) -> Unit,
    onToggleForceReOcr: (Boolean) -> Unit,
    onApproveConsentAndResume: () -> Unit,
    onDismissConsent: () -> Unit,
    handwritingDescriptor: OcrProviderDescriptor = UnavailableHandwritingOcrProvider().descriptor
) {
    var showLanguagePicker by remember { mutableStateOf(false) }
    var showManageLanguages by remember { mutableStateOf(false) }
    var advancedExpanded by remember { mutableStateOf(false) }

    val modelsByCode = remember(modelInfos) {
        modelInfos.associateBy { it.model.code.lowercase() }
    }
    val installedUserPackCount = remember(modelInfos) {
        modelInfos.count { it.state == OcrModelInstallState.INSTALLED && it.model.modelType != OcrModelType.OSD_SUPPORT }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("ocr_config_panel"),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // 1. Compact Document Analysis Summary (1–2 lines)
        if (inspection != null) {
            Surface(
                color = MaterialTheme.colorScheme.surfaceContainerLow,
                border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
                shape = MaterialTheme.shapes.medium,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("ocr_inspection_summary")
            ) {
                Column(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 12.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    val summaryLine = when {
                        inspection.isFullyScanned ->
                            "${inspection.totalPages} scanned page(s) ready for text recognition."
                        inspection.isFullyDigital ->
                            "All ${inspection.totalPages} page(s) contain digital text with no embedded image regions."
                        inspection.mixedContentPageIndices.isNotEmpty() -> {
                            val parts = buildList {
                                if (inspection.scannedPageIndices.isNotEmpty()) {
                                    add("${inspection.scannedPageIndices.size} scanned")
                                }
                                add("${inspection.mixedContentPageIndices.size} mixed-content (text + images)")
                                if (inspection.embeddedTextPageIndices.isNotEmpty()) {
                                    add("${inspection.embeddedTextPageIndices.size} pure digital")
                                }
                            }
                            "Full-page OCR will scan image regions: ${parts.joinToString(" · ")}."
                        }
                        else ->
                            "${inspection.scannedPageIndices.size} scanned page(s) need OCR · ${inspection.embeddedTextPageIndices.size} already searchable."
                    }
                    Text(
                        text = summaryLine,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    if (inspection.embeddedDetectedScripts.isNotEmpty()) {
                        val scripts = inspection.embeddedDetectedScripts.joinToString(", ") { it.scriptName }
                        Text(
                            text = "Observed text scripts: $scripts",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        // 2. Language Mode Selector (Auto-detect default vs Manual)
        Surface(
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("ocr_language_mode_card")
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
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Translate,
                            contentDescription = null,
                            tint = FolioTheme.extended.accentCopper,
                            modifier = Modifier.size(18.dp)
                        )
                        Text(
                            text = "Languages",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold
                        )
                    }

                    TextButton(
                        onClick = { showManageLanguages = true },
                        enabled = !isRunning,
                        modifier = Modifier.testTag("ocr_manage_languages_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Storage,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp)
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(
                            if (installedUserPackCount > 0) "Manage ($installedUserPackCount)"
                            else "Manage Languages"
                        )
                    }
                }

                // Option A: Auto-detect writing scripts (Recommended, default)
                OcrModeOptionRow(
                    selected = languageMode == OcrLanguageMode.AUTO_DETECT,
                    title = "Auto-detect writing scripts",
                    badge = "Recommended",
                    subtitle = "Automatically identifies writing scripts (e.g. Latin, Bengali, Devanagari). Choose languages manually for exact language accuracy within a script.",
                    enabled = !isRunning,
                    onClick = { onSelectMode(OcrLanguageMode.AUTO_DETECT) },
                    modifier = Modifier.testTag("ocr_mode_auto")
                )

                // Option B: Manual language selection
                OcrModeOptionRow(
                    selected = languageMode == OcrLanguageMode.MANUAL,
                    title = "Choose languages manually",
                    badge = null,
                    subtitle = "Pick exact language(s) from ${OcrLanguageCatalog.allLanguages.size} supported languages (best for specific Latin/regional languages).",
                    enabled = !isRunning,
                    onClick = { onSelectMode(OcrLanguageMode.MANUAL) },
                    modifier = Modifier.testTag("ocr_mode_manual")
                )

                // Manual Mode compact picker trigger (shown ONLY in Manual mode)
                if (languageMode == OcrLanguageMode.MANUAL) {
                    HorizontalDivider(color = FolioTheme.extended.subtleBorder)
                    val selectedDefs = remember(selectedManualLanguageCodes) {
                        selectedManualLanguageCodes.mapNotNull { OcrLanguageCatalog.findLanguage(it) }
                    }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = if (selectedDefs.isEmpty()) {
                                    "No languages chosen"
                                } else {
                                    "${selectedDefs.size} selected: " + selectedDefs.joinToString(", ") { it.displayName }
                                },
                                style = MaterialTheme.typography.bodySmall,
                                fontWeight = FontWeight.Medium,
                                maxLines = 2,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.testTag("ocr_manual_selected_summary")
                            )
                            val missingSelected = selectedDefs.filter { def ->
                                modelsByCode[def.tessCode.lowercase()]?.state != OcrModelInstallState.INSTALLED
                            }
                            if (missingSelected.isNotEmpty()) {
                                val totalBytes = missingSelected.sumOf { it.approximateSizeBytes }
                                Text(
                                    text = "${missingSelected.size} pack(s) will download (${formatByteSize(totalBytes)})",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                        }
                        Spacer(modifier = Modifier.width(8.dp))
                        OutlinedButton(
                            onClick = { showLanguagePicker = true },
                            enabled = !isRunning,
                            modifier = Modifier.testTag("ocr_open_language_picker_button")
                        ) {
                            Text(if (selectedDefs.isEmpty()) "Choose" else "Edit")
                        }
                    }

                    if (selectedDefs.isNotEmpty()) {
                        LazyRow(
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("ocr_manual_selected_chips"),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            items(selectedDefs, key = { it.tessCode }) { def ->
                                val isInstalled = modelsByCode[def.tessCode.lowercase()]?.state == OcrModelInstallState.INSTALLED
                                InputChip(
                                    selected = true,
                                    enabled = !isRunning,
                                    onClick = {
                                        onConfirmManualLanguages(selectedManualLanguageCodes.filterNot { it.equals(def.tessCode, ignoreCase = true) })
                                    },
                                    label = {
                                        Text(
                                            text = if (isInstalled) def.displayName else "${def.displayName} (Download)",
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis
                                        )
                                    },
                                    trailingIcon = {
                                        Icon(
                                            imageVector = Icons.Outlined.Close,
                                            contentDescription = "Remove ${def.displayName}",
                                            modifier = Modifier.size(16.dp)
                                        )
                                    },
                                    modifier = Modifier.testTag("ocr_manual_remove_${def.tessCode}")
                                )
                            }
                        }
                    }
                }
            }
        }

        // 3. Explicit User Consent Card when missing packs are needed (OSD or detected/manual models)
        if (pendingConsent != null) {
            OcrMissingModelsConsentCard(
                consent = pendingConsent,
                modelsByCode = modelsByCode,
                isDownloading = isDownloadingConsentModels,
                onApproveAndDownload = onApproveConsentAndResume,
                onSwitchToManual = {
                    onDismissConsent()
                    onSelectMode(OcrLanguageMode.MANUAL)
                    showLanguagePicker = true
                },
                onDismiss = onDismissConsent
            )
        }

        // Inline feedback (e.g., download cancelled / active-job deletion guard)
        if (!ocrActionMessage.isNullOrBlank()) {
            Surface(
                color = MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.6f),
                shape = MaterialTheme.shapes.small,
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("ocr_action_message")
            ) {
                Text(
                    text = ocrActionMessage,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onErrorContainer,
                    modifier = Modifier.padding(12.dp)
                )
            }
        }

        // 3b. Honest Offline Handwriting Recognition Capability Disclosure
        Surface(
            color = MaterialTheme.colorScheme.surfaceContainerLow,
            border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier
                .fillMaxWidth()
                .testTag("ocr_handwriting_status_card")
        ) {
            Column(
                modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                verticalArrangement = Arrangement.spacedBy(3.dp)
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Handwriting Recognition",
                        style = MaterialTheme.typography.labelMedium,
                        fontWeight = FontWeight.SemiBold,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    StatusPill(
                        text = if (handwritingDescriptor.isAvailableOffline) "Ready" else "Not Yet Supported",
                        containerColor = if (handwritingDescriptor.isAvailableOffline) {
                            FolioTheme.extended.successContainer
                        } else {
                            MaterialTheme.colorScheme.surfaceContainerHighest
                        },
                        contentColor = if (handwritingDescriptor.isAvailableOffline) {
                            FolioTheme.extended.success
                        } else {
                            MaterialTheme.colorScheme.onSurfaceVariant
                        }
                    )
                }
                Text(
                    text = handwritingDescriptor.statusSummary,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("ocr_handwriting_status_text")
                )
            }
        }

        // 4. Collapsed Advanced Options (Re-OCR digital pages lives here)
        Surface(
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
            shape = MaterialTheme.shapes.medium,
            modifier = Modifier.fillMaxWidth()
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .clickable { advancedExpanded = !advancedExpanded }
                        .padding(horizontal = 14.dp, vertical = 12.dp)
                        .testTag("ocr_advanced_options_toggle"),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        text = "Advanced Options",
                        style = MaterialTheme.typography.labelLarge,
                        fontWeight = FontWeight.Medium
                    )
                    Icon(
                        imageVector = if (advancedExpanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                        contentDescription = if (advancedExpanded) "Collapse advanced options" else "Expand advanced options"
                    )
                }

                AnimatedVisibility(visible = advancedExpanded) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(start = 14.dp, end = 14.dp, bottom = 14.dp)
                    ) {
                        HorizontalDivider(color = FolioTheme.extended.subtleBorder)
                        Spacer(modifier = Modifier.height(10.dp))
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    text = "Re-OCR pages with existing text",
                                    style = MaterialTheme.typography.bodySmall,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = "Off by default to preserve crisp existing embedded text.",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                            }
                            Spacer(modifier = Modifier.width(8.dp))
                            Switch(
                                checked = forceReOcrEmbeddedPages,
                                onCheckedChange = onToggleForceReOcr,
                                enabled = !isRunning,
                                modifier = Modifier.testTag("ocr_force_reocr_switch")
                            )
                        }
                    }
                }
            }
        }
    }

    // Searchable Multi-Select Language Picker Dialog
    if (showLanguagePicker) {
        OcrLanguagePickerDialog(
            initialSelectedCodes = selectedManualLanguageCodes,
            modelsByCode = modelsByCode,
            onDismiss = { showLanguagePicker = false },
            onConfirm = { confirmed ->
                onConfirmManualLanguages(confirmed)
                showLanguagePicker = false
            }
        )
    }

    // Separate Compact Manage Languages Dialog
    if (showManageLanguages) {
        OcrManageLanguagesDialog(
            modelInfos = modelInfos,
            isRunningJob = isRunning,
            isModelInUse = isModelInUse,
            onDownload = onDownloadModel,
            onCancelDownload = onCancelDownload,
            onDelete = onDeleteModel,
            onDismiss = { showManageLanguages = false }
        )
    }
}

@Composable
private fun OcrModeOptionRow(
    selected: Boolean,
    title: String,
    badge: String?,
    subtitle: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        color = if (selected) {
            MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.35f)
        } else {
            MaterialTheme.colorScheme.surfaceContainerLowest
        },
        border = BorderStroke(
            width = if (selected) 1.5.dp else 1.dp,
            color = if (selected) MaterialTheme.colorScheme.primary else FolioTheme.extended.subtleBorder
        ),
        shape = MaterialTheme.shapes.medium,
        modifier = modifier
            .fillMaxWidth()
            .clickable(enabled = enabled, onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 10.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            RadioButton(
                selected = selected,
                onClick = if (enabled) onClick else null,
                enabled = enabled
            )
            Column(
                modifier = Modifier.weight(1f),
                verticalArrangement = Arrangement.spacedBy(2.dp)
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Text(
                        text = title,
                        style = MaterialTheme.typography.bodyMedium,
                        fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal
                    )
                    if (!badge.isNullOrBlank()) {
                        StatusPill(
                            text = badge,
                            containerColor = FolioTheme.extended.accentCopperContainer,
                            contentColor = FolioTheme.extended.accentCopper
                        )
                    }
                }
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun OcrMissingModelsConsentCard(
    consent: ProcessingError.MissingOcrModels,
    modelsByCode: Map<String, OcrModelInfo>,
    isDownloading: Boolean,
    onApproveAndDownload: () -> Unit,
    onSwitchToManual: () -> Unit,
    onDismiss: () -> Unit
) {
    val totalDownloadBytes = consent.missingModels.sumOf { it.approximateSizeBytes }

    Surface(
        color = FolioTheme.extended.accentCopperContainer.copy(alpha = 0.35f),
        border = BorderStroke(1.2.dp, FolioTheme.extended.accentCopper),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("ocr_missing_models_consent_card")
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Icon(
                    imageVector = Icons.Outlined.AutoAwesome,
                    contentDescription = null,
                    tint = FolioTheme.extended.accentCopper,
                    modifier = Modifier.size(18.dp)
                )
                Text(
                    text = if (consent.requiresOsdDownload) {
                        "Language Detection Pack Needed"
                    } else {
                        "Language Packs Required"
                    },
                    style = MaterialTheme.typography.titleSmall,
                    fontWeight = FontWeight.SemiBold
                )
            }

            Text(
                text = consent.userMessage,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurface
            )

            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                consent.missingModels.forEach { model ->
                    val live = modelsByCode[model.code.lowercase()]
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Text(
                            text = model.displayName,
                            style = MaterialTheme.typography.labelMedium,
                            fontWeight = FontWeight.Medium
                        )
                        Text(
                            text = if (live?.state == OcrModelInstallState.DOWNLOADING) {
                                "${(live.downloadProgress * 100).toInt()}%"
                            } else {
                                formatByteSize(model.approximateSizeBytes)
                            },
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (live?.state == OcrModelInstallState.DOWNLOADING) {
                        LinearProgressIndicator(
                            progress = { live.downloadProgress.coerceIn(0f, 1f) },
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(4.dp)
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Button(
                    onClick = onApproveAndDownload,
                    enabled = !isDownloading,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("ocr_consent_download_resume_button")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.CloudDownload,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        if (isDownloading) "Downloading…"
                        else "Download (${formatByteSize(totalDownloadBytes)}) & Continue"
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                TextButton(
                    onClick = onSwitchToManual,
                    enabled = !isDownloading,
                    modifier = Modifier.testTag("ocr_switch_manual_button")
                ) {
                    Text("Choose Manually")
                }
                TextButton(
                    onClick = onDismiss,
                    enabled = !isDownloading
                ) {
                    Text("Cancel")
                }
            }
        }
    }
}

@Composable
private fun OcrLanguagePickerDialog(
    initialSelectedCodes: List<String>,
    modelsByCode: Map<String, OcrModelInfo>,
    onDismiss: () -> Unit,
    onConfirm: (List<String>) -> Unit
) {
    var searchQuery by remember { mutableStateOf("") }
    var workingSelection by remember(initialSelectedCodes) {
        mutableStateOf(initialSelectedCodes.toMutableList())
    }
    val filteredLanguages = remember(searchQuery) {
        OcrLanguageCatalog.searchLanguages(searchQuery)
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("ocr_language_picker_dialog"),
        title = {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Choose Languages")
                Text(
                    text = "${workingSelection.size} selected",
                    style = MaterialTheme.typography.labelMedium,
                    color = FolioTheme.extended.accentCopper,
                    modifier = Modifier.testTag("ocr_picker_selected_count")
                )
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("Search language, native name, code, or script") },
                    singleLine = true,
                    leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                    trailingIcon = {
                        if (searchQuery.isNotEmpty()) {
                            IconButton(onClick = { searchQuery = "" }) {
                                Icon(Icons.Outlined.Close, contentDescription = "Clear search")
                            }
                        }
                    },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("ocr_language_picker_search")
                )

                LazyColumn(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(max = 340.dp)
                        .testTag("ocr_language_picker_list"),
                    verticalArrangement = Arrangement.spacedBy(2.dp)
                ) {
                    items(filteredLanguages, key = { it.tessCode }) { lang ->
                        val isSelected = lang.tessCode in workingSelection
                        val info = modelsByCode[lang.tessCode.lowercase()]
                        val isInstalled = info?.state == OcrModelInstallState.INSTALLED

                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    workingSelection = workingSelection.toMutableList().apply {
                                        if (isSelected) remove(lang.tessCode) else add(lang.tessCode)
                                    }
                                }
                                .padding(vertical = 6.dp)
                                .testTag("ocr_picker_lang_${lang.tessCode}"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            Checkbox(
                                checked = isSelected,
                                onCheckedChange = { checked ->
                                    workingSelection = workingSelection.toMutableList().apply {
                                        if (checked) {
                                            if (lang.tessCode !in this) add(lang.tessCode)
                                        } else {
                                            remove(lang.tessCode)
                                        }
                                    }
                                }
                            )
                            Column(modifier = Modifier.weight(1f)) {
                                val title = if (lang.nativeName != lang.displayName) {
                                    "${lang.displayName} (${lang.nativeName})"
                                } else {
                                    lang.displayName
                                }
                                Text(
                                    text = title,
                                    style = MaterialTheme.typography.bodyMedium,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                                Text(
                                    text = "${lang.scriptName} · ${lang.tessCode} · ${
                                        if (isInstalled) "Installed"
                                        else formatByteSize(lang.approximateSizeBytes)
                                    }",
                                    style = MaterialTheme.typography.labelSmall,
                                    color = if (isInstalled) {
                                        FolioTheme.extended.success
                                    } else {
                                        MaterialTheme.colorScheme.onSurfaceVariant
                                    }
                                )
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onConfirm(workingSelection.toList()) },
                enabled = workingSelection.isNotEmpty(),
                modifier = Modifier.testTag("ocr_picker_confirm_button")
            ) {
                Text("Confirm")
            }
        },
        dismissButton = {
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                if (workingSelection.isNotEmpty()) {
                    TextButton(
                        onClick = { workingSelection = mutableListOf() },
                        modifier = Modifier.testTag("ocr_picker_clear_button")
                    ) {
                        Text("Clear")
                    }
                }
                TextButton(onClick = onDismiss) {
                    Text("Cancel")
                }
            }
        }
    )
}

@Composable
private fun OcrManageLanguagesDialog(
    modelInfos: List<OcrModelInfo>,
    isRunningJob: Boolean,
    isModelInUse: (String) -> Boolean,
    onDownload: (OcrModelDefinition) -> Unit,
    onCancelDownload: (String) -> Unit,
    onDelete: (OcrModelDefinition) -> Unit,
    onDismiss: () -> Unit
) {
    var searchQuery by remember { mutableStateOf("") }
    var filter by remember { mutableStateOf(ManageLanguagesFilter.ALL) }

    val totalInstalledBytes = remember(modelInfos) {
        modelInfos.filter { it.state == OcrModelInstallState.INSTALLED }.sumOf { it.installedBytes }
    }

    // Show user-selectable languages plus installed script models (never show internal OSD as a language)
    val manageableModels = remember(modelInfos, searchQuery, filter) {
        val q = searchQuery.trim().lowercase()
        modelInfos
            .filter { info ->
                info.model.modelType == OcrModelType.LANGUAGE ||
                    (info.model.modelType == OcrModelType.SCRIPT && info.state != OcrModelInstallState.NOT_INSTALLED)
            }
            .filter { info ->
                when (filter) {
                    ManageLanguagesFilter.INSTALLED -> info.state == OcrModelInstallState.INSTALLED
                    ManageLanguagesFilter.AVAILABLE -> info.state != OcrModelInstallState.INSTALLED
                    ManageLanguagesFilter.ALL -> true
                }
            }
            .filter { info ->
                if (q.isEmpty()) true
                else {
                    info.model.displayName.lowercase().contains(q) ||
                        info.model.nativeName.lowercase().contains(q) ||
                        info.model.code.lowercase().contains(q) ||
                        info.model.scriptName.lowercase().contains(q)
                }
            }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        modifier = Modifier.testTag("ocr_manage_languages_dialog"),
        title = {
            Column {
                Text("Manage Offline Languages")
                Text(
                    text = "Storage used: ${formatByteSize(totalInstalledBytes)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.testTag("ocr_storage_usage_text")
                )
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                OutlinedTextField(
                    value = searchQuery,
                    onValueChange = { searchQuery = it },
                    placeholder = { Text("Search languages…") },
                    singleLine = true,
                    leadingIcon = { Icon(Icons.Outlined.Search, contentDescription = null) },
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("ocr_manage_search_input")
                )

                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    ManageLanguagesFilter.entries.forEach { tab ->
                        FilterChip(
                            selected = filter == tab,
                            onClick = { filter = tab },
                            label = { Text(tab.label) },
                            modifier = Modifier.testTag("ocr_manage_filter_${tab.name.lowercase()}")
                        )
                    }
                }

                if (manageableModels.isEmpty()) {
                    Text(
                        text = if (filter == ManageLanguagesFilter.INSTALLED) {
                            "No language packs downloaded yet."
                        } else {
                            "No languages match your search."
                        },
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 16.dp)
                    )
                } else {
                    LazyColumn(
                        modifier = Modifier
                            .fillMaxWidth()
                            .heightIn(max = 320.dp)
                            .testTag("ocr_manage_languages_list"),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        items(manageableModels, key = { it.model.code }) { info ->
                            OcrLanguagePackRow(
                                info = info,
                                isDeletionBlocked = isRunningJob || isModelInUse(info.model.code),
                                onDownload = { onDownload(info.model) },
                                onCancelDownload = { onCancelDownload(info.model.code) },
                                onDelete = { onDelete(info.model) }
                            )
                            HorizontalDivider(color = FolioTheme.extended.subtleBorder)
                        }
                    }
                }
            }
        },
        confirmButton = {
            TextButton(
                onClick = onDismiss,
                modifier = Modifier.testTag("ocr_manage_close_button")
            ) {
                Text("Done")
            }
        }
    )
}

@Composable
private fun OcrLanguagePackRow(
    info: OcrModelInfo,
    isDeletionBlocked: Boolean,
    onDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onDelete: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .testTag("ocr_pack_row_${info.model.code}"),
        verticalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            Column(modifier = Modifier.weight(1f)) {
                val title = if (info.model.nativeName != info.model.displayName) {
                    "${info.model.displayName} (${info.model.nativeName})"
                } else {
                    info.model.displayName
                }
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                val statusLabel = when (info.state) {
                    OcrModelInstallState.INSTALLED ->
                        "Installed · ${formatByteSize(info.installedBytes)}"
                    OcrModelInstallState.DOWNLOADING ->
                        "Downloading ${(info.downloadProgress * 100).toInt()}%"
                    OcrModelInstallState.NOT_INSTALLED ->
                        "${info.model.scriptName} · ${formatByteSize(info.expectedBytes)}"
                    OcrModelInstallState.CORRUPTED ->
                        info.errorMessage ?: "Corrupted — tap Retry"
                    OcrModelInstallState.ERROR ->
                        info.errorMessage ?: "Download failed — tap Retry"
                }
                Text(
                    text = statusLabel,
                    style = MaterialTheme.typography.labelSmall,
                    color = if (info.state == OcrModelInstallState.ERROR || info.state == OcrModelInstallState.CORRUPTED) {
                        MaterialTheme.colorScheme.error
                    } else {
                        MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }

            Spacer(modifier = Modifier.width(8.dp))

            when (info.state) {
                OcrModelInstallState.INSTALLED -> {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(
                            imageVector = Icons.Outlined.CheckCircle,
                            contentDescription = "Installed",
                            tint = FolioTheme.extended.success,
                            modifier = Modifier.size(18.dp)
                        )
                        IconButton(
                            onClick = onDelete,
                            enabled = !isDeletionBlocked,
                            modifier = Modifier.testTag("ocr_delete_pack_${info.model.code}")
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.DeleteOutline,
                                contentDescription = "Delete ${info.model.displayName}",
                                modifier = Modifier.size(18.dp)
                            )
                        }
                    }
                }

                OcrModelInstallState.DOWNLOADING -> {
                    IconButton(
                        onClick = onCancelDownload,
                        modifier = Modifier.testTag("ocr_cancel_pack_${info.model.code}")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Close,
                            contentDescription = "Cancel download"
                        )
                    }
                }

                OcrModelInstallState.NOT_INSTALLED -> {
                    IconButton(
                        onClick = onDownload,
                        modifier = Modifier.testTag("ocr_download_pack_${info.model.code}")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.CloudDownload,
                            contentDescription = "Download ${info.model.displayName}"
                        )
                    }
                }

                OcrModelInstallState.CORRUPTED,
                OcrModelInstallState.ERROR -> {
                    IconButton(
                        onClick = onDownload,
                        modifier = Modifier.testTag("ocr_retry_pack_${info.model.code}")
                    ) {
                        Icon(
                            imageVector = if (info.state == OcrModelInstallState.CORRUPTED) {
                                Icons.Outlined.ErrorOutline
                            } else {
                                Icons.Outlined.Refresh
                            },
                            contentDescription = "Retry ${info.model.displayName}"
                        )
                    }
                }
            }
        }

        if (info.state == OcrModelInstallState.DOWNLOADING) {
            LinearProgressIndicator(
                progress = { info.downloadProgress.coerceIn(0f, 1f) },
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
            )
        }
    }
}

@Composable
fun OcrSummaryResultCard(
    summary: OcrJobSummary,
    onRetryManually: (() -> Unit)? = null
) {
    var detailsExpanded by remember { mutableStateOf(false) }

    Surface(
        color = FolioTheme.extended.successContainer.copy(alpha = 0.5f),
        shape = MaterialTheme.shapes.medium,
        modifier = Modifier
            .fillMaxWidth()
            .testTag("ocr_result_summary_card")
    ) {
        Column(
            modifier = Modifier.padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Searchable Text Added",
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        color = FolioTheme.extended.success
                    )
                    val modeLabel = if (summary.mode == OcrLanguageMode.AUTO_DETECT) "Auto-detected" else "Manual"
                    val modelsText = summary.appliedModels.joinToString(", ") { it.displayName }
                        .ifBlank { "Preserved existing text" }
                    Text(
                        text = "$modeLabel: $modelsText · ${summary.recognizedWordCount} words",
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                }

                TextButton(
                    onClick = { detailsExpanded = !detailsExpanded },
                    modifier = Modifier.testTag("ocr_result_details_toggle")
                ) {
                    Text(if (detailsExpanded) "Hide" else "Details")
                    Icon(
                        imageVector = if (detailsExpanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp)
                    )
                }
            }

            if (!summary.uncertaintyNote.isNullOrBlank()) {
                Text(
                    text = summary.uncertaintyNote,
                    style = MaterialTheme.typography.bodySmall,
                    color = FolioTheme.extended.notice,
                    modifier = Modifier.testTag("ocr_result_uncertainty_note")
                )
                if (onRetryManually != null) {
                    TextButton(
                        onClick = onRetryManually,
                        modifier = Modifier.testTag("ocr_result_retry_manual_button")
                    ) {
                        Text("Retry with manual languages")
                    }
                }
            }

            AnimatedVisibility(visible = detailsExpanded) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(top = 4.dp)
                        .testTag("ocr_result_details_section"),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    HorizontalDivider(color = FolioTheme.extended.subtleBorder)
                    val confText = summary.averageConfidence?.let {
                        " · Confidence ${String.format(Locale.US, "%.0f%%", it)}"
                    }.orEmpty()
                    Text(
                        text = "OCR pages: ${summary.ocrProcessedPages} · Mixed pages: ${summary.mixedContentPagesProcessed} · Preserved digital: ${summary.embeddedTextPreservedPages} · Blank: ${summary.blankOrEmptyPages}$confText",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                    if (summary.regionsOcrProcessed > 0 || summary.duplicateEmbeddedWordsSkipped > 0) {
                        Text(
                            text = "Regions scanned: ${summary.regionsOcrProcessed} · Duplicate digital words skipped: ${summary.duplicateEmbeddedWordsSkipped}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (summary.zeroWordOcrPages.isNotEmpty()) {
                        val pagesText = summary.zeroWordOcrPages.joinToString(", ") { (it + 1).toString() }
                        Text(
                            text = "Zero-word OCR pages with visible content: $pagesText",
                            style = MaterialTheme.typography.labelSmall,
                            color = FolioTheme.extended.notice
                        )
                    }
                    if (summary.detectedScripts.isNotEmpty()) {
                        val scripts = summary.detectedScripts.joinToString(", ") { it.scriptName }
                        Text(
                            text = "Detected scripts: $scripts",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                    if (!summary.handwritingStatusNote.isNullOrBlank()) {
                        Text(
                            text = "Handwriting: ${summary.handwritingStatusNote}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }
    }
}
