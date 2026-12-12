package com.example.foliodesk.presentation.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.KeyboardArrowRight
import androidx.compose.material.icons.outlined.ChromeReaderMode
import androidx.compose.material.icons.outlined.CleaningServices
import androidx.compose.material.icons.outlined.ContactSupport
import androidx.compose.material.icons.outlined.DeleteSweep
import androidx.compose.material.icons.outlined.Description
import androidx.compose.material.icons.outlined.FolderOff
import androidx.compose.material.icons.outlined.Gavel
import androidx.compose.material.icons.outlined.History
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.Palette
import androidx.compose.material.icons.outlined.Policy
import androidx.compose.material.icons.outlined.RestartAlt
import androidx.compose.material.icons.outlined.Shield
import androidx.compose.material.icons.outlined.Storage
import androidx.compose.material.icons.outlined.Translate
import androidx.compose.material.icons.outlined.VerifiedUser
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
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
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.unit.dp
import com.example.BuildConfig
import com.example.R
import com.example.foliodesk.core.shared.domain.model.AppThemeMode
import com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode
import com.example.foliodesk.core.shared.domain.model.ToolLayoutMode
import com.example.foliodesk.core.shared.domain.viewer.PdfFitMode
import com.example.foliodesk.core.shared.legal.LegalDocumentPage
import com.example.foliodesk.presentation.brand.BrandIdentity
import com.example.foliodesk.presentation.components.formatByteSize
import com.example.foliodesk.presentation.state.WorkspaceUiState
import com.example.foliodesk.presentation.theme.FolioTheme

private enum class SettingsConfirmAction {
    CLEAN_TEMP_CACHE,
    CLEAR_COMPLETED_JOBS,
    CLEAR_RECENT_ACTIVITY,
    CLEAR_LIBRARY_REFERENCES,
    RESET_SETTINGS
}

@Composable
fun SettingsScreen(
    uiState: WorkspaceUiState,
    onThemeModeChange: (AppThemeMode) -> Unit,
    onCompactDensityChange: (Boolean) -> Unit,
    onToolLayoutModeChange: (ToolLayoutMode) -> Unit,
    onPdfPageLayoutModeChange: (PdfPageLayoutMode) -> Unit,
    onDefaultPdfFitModeChange: (PdfFitMode) -> Unit,
    onOpenOcrModelManager: () -> Unit,
    onCleanTempCache: () -> Unit,
    onClearCompletedJobs: () -> Unit,
    onClearRecentActivity: () -> Unit,
    onClearLibraryReferences: () -> Unit,
    onOpenLegalPage: (LegalDocumentPage) -> Unit,
    onOpenPrivacyIntro: () -> Unit,
    onResetSettings: () -> Unit,
    onRefreshStorage: () -> Unit = {},
    modifier: Modifier = Modifier
) {
    var showPdfLayoutDialog by remember { mutableStateOf(false) }
    var pendingConfirmAction by remember { mutableStateOf<SettingsConfirmAction?>(null) }

    LaunchedEffect(Unit) {
        onRefreshStorage()
    }

    BoxWithConstraints(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        val horizontalPadding = if (maxWidth >= 720.dp) 28.dp else 16.dp

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 860.dp)
                .testTag("settings_screen_list"),
            contentPadding = PaddingValues(
                start = horizontalPadding,
                end = horizontalPadding,
                top = 16.dp,
                bottom = 32.dp
            ),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            item(key = "settings_header") {
                Text(
                    text = stringResource(R.string.settings_title),
                    style = MaterialTheme.typography.headlineLarge,
                    color = MaterialTheme.colorScheme.onBackground
                )
            }

            // 1. Appearance
            item(key = "settings_appearance") {
                SettingsGroup(
                    title = stringResource(R.string.settings_section_appearance),
                    icon = Icons.Outlined.Palette
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.settings_theme_label),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            AppThemeMode.entries.forEach { mode ->
                                val labelRes = when (mode) {
                                    AppThemeMode.SYSTEM -> R.string.settings_theme_system
                                    AppThemeMode.LIGHT -> R.string.settings_theme_light
                                    AppThemeMode.DARK -> R.string.settings_theme_dark
                                }
                                FilterChip(
                                    selected = uiState.preferences.themeMode == mode,
                                    onClick = { onThemeModeChange(mode) },
                                    label = { Text(stringResource(labelRes)) },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("settings_theme_${mode.name.lowercase()}")
                                )
                            }
                        }
                    }

                    SettingsDivider()

                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .defaultMinSize(minHeight = 56.dp)
                            .clickable { onCompactDensityChange(!uiState.preferences.compactDensity) }
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween
                    ) {
                        Column(
                            modifier = Modifier
                                .weight(1f)
                                .padding(end = 12.dp),
                            verticalArrangement = Arrangement.spacedBy(2.dp)
                        ) {
                            Text(
                                text = stringResource(R.string.settings_compact_density),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                            Text(
                                text = stringResource(R.string.settings_compact_density_desc),
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        Switch(
                            checked = uiState.preferences.compactDensity,
                            onCheckedChange = onCompactDensityChange,
                            modifier = Modifier.testTag("settings_compact_toggle")
                        )
                    }

                    SettingsDivider()

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.settings_tool_layout),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            ToolLayoutMode.entries.forEach { mode ->
                                val labelRes = when (mode) {
                                    ToolLayoutMode.LIST -> R.string.settings_tool_layout_list
                                    ToolLayoutMode.GRID -> R.string.settings_tool_layout_grid
                                }
                                FilterChip(
                                    selected = uiState.preferences.toolLayoutMode == mode,
                                    onClick = { onToolLayoutModeChange(mode) },
                                    label = { Text(stringResource(labelRes)) },
                                    modifier = Modifier
                                        .weight(1f)
                                        .testTag("settings_tool_layout_${mode.name.lowercase()}")
                                )
                            }
                        }
                    }
                }
            }

            // 2. PDF Reader
            item(key = "settings_reader") {
                SettingsGroup(
                    title = stringResource(R.string.settings_section_reader),
                    icon = Icons.Outlined.ChromeReaderMode
                ) {
                    SettingsNavigationRow(
                        title = stringResource(R.string.settings_reader_default_layout),
                        subtitle = pdfLayoutLabel(uiState.preferences.pdfPageLayoutMode),
                        icon = Icons.Outlined.ChromeReaderMode,
                        testTag = "settings_reader_layout_row",
                        onClick = { showPdfLayoutDialog = true }
                    )

                    SettingsDivider()

                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        Text(
                            text = stringResource(R.string.settings_reader_default_fit),
                            style = MaterialTheme.typography.titleSmall,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                        Text(
                            text = stringResource(R.string.settings_reader_default_fit_desc),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp)
                        ) {
                            FilterChip(
                                selected = uiState.preferences.defaultPdfFitMode == PdfFitMode.FIT_PAGE,
                                onClick = { onDefaultPdfFitModeChange(PdfFitMode.FIT_PAGE) },
                                label = { Text(stringResource(R.string.viewer_fit_page)) },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("settings_reader_fit_page")
                            )
                            FilterChip(
                                selected = uiState.preferences.defaultPdfFitMode == PdfFitMode.FIT_WIDTH,
                                onClick = { onDefaultPdfFitModeChange(PdfFitMode.FIT_WIDTH) },
                                label = { Text(stringResource(R.string.viewer_fit_width)) },
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("settings_reader_fit_width")
                            )
                        }
                    }
                }
            }

            // 3. OCR & Language Models
            item(key = "settings_ocr") {
                SettingsGroup(
                    title = stringResource(R.string.settings_section_ocr),
                    icon = Icons.Outlined.Translate
                ) {
                    val installedCount = uiState.installedOcrModelCount
                    val ocrBytes = uiState.storageBreakdown.ocrModelsBytes
                    val summary = if (installedCount == 0) {
                        "No offline packs downloaded yet"
                    } else {
                        "$installedCount pack(s) installed · ${formatByteSize(ocrBytes)}"
                    }
                    SettingsNavigationRow(
                        title = stringResource(R.string.settings_ocr_manage),
                        subtitle = "$summary\n${stringResource(R.string.settings_ocr_manage_desc)}",
                        icon = Icons.Outlined.Translate,
                        testTag = "settings_ocr_models_row",
                        onClick = onOpenOcrModelManager
                    )
                }
            }

            // 4. Storage & Data
            item(key = "settings_storage") {
                SettingsGroup(
                    title = stringResource(R.string.settings_section_storage),
                    icon = Icons.Outlined.Storage
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 12.dp)
                            .testTag("settings_storage_breakdown"),
                        verticalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        StorageBreakdownLine(
                            label = "Temporary cache",
                            value = formatByteSize(uiState.storageBreakdown.tempCacheBytes)
                        )
                        StorageBreakdownLine(
                            label = "Downloaded OCR models",
                            value = formatByteSize(uiState.storageBreakdown.ocrModelsBytes)
                        )
                        StorageBreakdownLine(
                            label = "Workspace database",
                            value = formatByteSize(uiState.storageBreakdown.workspaceDatabaseBytes)
                        )
                        StorageBreakdownLine(
                            label = "App-saved outputs",
                            value = formatByteSize(uiState.storageBreakdown.appManagedExportsBytes)
                        )
                    }

                    SettingsDivider()

                    SettingsActionRow(
                        title = stringResource(R.string.settings_clear_temp),
                        subtitle = "${stringResource(R.string.settings_clear_temp_desc)} (${formatByteSize(uiState.tempCacheBytes)})",
                        icon = Icons.Outlined.CleaningServices,
                        testTag = "settings_clean_cache_button",
                        onClick = { pendingConfirmAction = SettingsConfirmAction.CLEAN_TEMP_CACHE }
                    )

                    SettingsDivider()

                    SettingsActionRow(
                        title = stringResource(R.string.settings_clear_jobs),
                        subtitle = stringResource(R.string.settings_clear_jobs_desc),
                        icon = Icons.Outlined.DeleteSweep,
                        testTag = "settings_clear_jobs_button",
                        onClick = { pendingConfirmAction = SettingsConfirmAction.CLEAR_COMPLETED_JOBS }
                    )

                    SettingsDivider()

                    SettingsActionRow(
                        title = stringResource(R.string.settings_clear_activity),
                        subtitle = stringResource(R.string.settings_clear_activity_desc),
                        icon = Icons.Outlined.History,
                        testTag = "settings_clear_activity_button",
                        onClick = { pendingConfirmAction = SettingsConfirmAction.CLEAR_RECENT_ACTIVITY }
                    )

                    SettingsDivider()

                    SettingsActionRow(
                        title = stringResource(R.string.settings_clear_library),
                        subtitle = stringResource(R.string.settings_clear_library_desc),
                        icon = Icons.Outlined.FolderOff,
                        testTag = "settings_clear_library_button",
                        onClick = { pendingConfirmAction = SettingsConfirmAction.CLEAR_LIBRARY_REFERENCES }
                    )
                }
            }

            // 5. Privacy & Legal
            item(key = "settings_privacy_legal") {
                SettingsGroup(
                    title = stringResource(R.string.settings_section_privacy_legal),
                    icon = Icons.Outlined.Shield
                ) {
                    SettingsNavigationRow(
                        title = stringResource(R.string.settings_legal_privacy_policy),
                        subtitle = "Version ${BrandIdentity.PRIVACY_POLICY_VERSION} · Full offline policy",
                        icon = Icons.Outlined.Policy,
                        testTag = "settings_privacy_policy_row",
                        onClick = { onOpenLegalPage(LegalDocumentPage.PRIVACY_POLICY) }
                    )
                    SettingsDivider()
                    SettingsNavigationRow(
                        title = stringResource(R.string.settings_legal_data_summary),
                        subtitle = "What stays on-device, what uses network, and how to delete",
                        icon = Icons.Outlined.VerifiedUser,
                        testTag = "settings_data_summary_row",
                        onClick = { onOpenLegalPage(LegalDocumentPage.DATA_HANDLING_SUMMARY) }
                    )
                    SettingsDivider()
                    SettingsNavigationRow(
                        title = stringResource(R.string.settings_legal_terms),
                        subtitle = "Local document usage terms and responsibilities",
                        icon = Icons.Outlined.Description,
                        testTag = "settings_terms_row",
                        onClick = { onOpenLegalPage(LegalDocumentPage.TERMS_OF_USE) }
                    )
                    SettingsDivider()
                    SettingsNavigationRow(
                        title = stringResource(R.string.settings_legal_licences),
                        subtitle = "Apache 2.0, MIT, BSD, and SIL OFL 1.1 attributions",
                        icon = Icons.Outlined.Gavel,
                        testTag = "settings_licences_row",
                        onClick = { onOpenLegalPage(LegalDocumentPage.OPEN_SOURCE_LICENCES) }
                    )
                    SettingsDivider()
                    SettingsNavigationRow(
                        title = stringResource(R.string.settings_legal_contact),
                        subtitle = "Developer, privacy, and support channels",
                        icon = Icons.Outlined.ContactSupport,
                        testTag = "settings_contact_row",
                        onClick = { onOpenLegalPage(LegalDocumentPage.CONTACT_SUPPORT) }
                    )
                    SettingsDivider()
                    SettingsNavigationRow(
                        title = stringResource(R.string.settings_legal_review_intro),
                        subtitle = "Re-open the welcome and privacy overview",
                        icon = Icons.Outlined.Shield,
                        testTag = "settings_privacy_intro_row",
                        onClick = onOpenPrivacyIntro
                    )
                }
            }

            // 6. About & Reset Settings
            item(key = "settings_about") {
                SettingsGroup(
                    title = stringResource(R.string.settings_section_about),
                    icon = Icons.Outlined.Info
                ) {
                    SettingsNavigationRow(
                        title = BrandIdentity.PRODUCT_NAME,
                        subtitle = "Version ${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE}) · ${BrandIdentity.RELEASE_CHANNEL}",
                        icon = Icons.Outlined.Info,
                        testTag = "settings_about_row",
                        onClick = { onOpenLegalPage(LegalDocumentPage.ABOUT) }
                    )
                    SettingsDivider()
                    SettingsActionRow(
                        title = stringResource(R.string.settings_reset_settings),
                        subtitle = stringResource(R.string.settings_reset_settings_desc),
                        icon = Icons.Outlined.RestartAlt,
                        testTag = "settings_reset_button",
                        onClick = { pendingConfirmAction = SettingsConfirmAction.RESET_SETTINGS }
                    )
                }
            }
        }
    }

    if (showPdfLayoutDialog) {
        AlertDialog(
            onDismissRequest = { showPdfLayoutDialog = false },
            modifier = Modifier.testTag("settings_pdf_layout_dialog"),
            title = { Text(stringResource(R.string.settings_reader_default_layout)) },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    PdfPageLayoutMode.entries.forEach { mode ->
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .defaultMinSize(minHeight = 48.dp)
                                .clickable(role = Role.RadioButton) {
                                    onPdfPageLayoutModeChange(mode)
                                    showPdfLayoutDialog = false
                                }
                                .padding(horizontal = 4.dp, vertical = 6.dp)
                                .testTag("settings_pdf_layout_${mode.name.lowercase()}"),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp)
                        ) {
                            RadioButton(
                                selected = uiState.preferences.pdfPageLayoutMode == mode,
                                onClick = null
                            )
                            Text(
                                text = pdfLayoutLabel(mode),
                                style = MaterialTheme.typography.bodyLarge,
                                color = MaterialTheme.colorScheme.onSurface
                            )
                        }
                    }
                }
            },
            confirmButton = {
                TextButton(onClick = { showPdfLayoutDialog = false }) {
                    Text("Close")
                }
            }
        )
    }

    pendingConfirmAction?.let { action ->
        val (title, body, confirmLabel) = when (action) {
            SettingsConfirmAction.CLEAN_TEMP_CACHE -> Triple(
                "Clean temporary cache?",
                "Removes temporary scratch and preview files from app cache. Your original documents, saved exports, and OCR language packs are not affected.",
                "Clean Cache"
            )
            SettingsConfirmAction.CLEAR_COMPLETED_JOBS -> Triple(
                "Clear completed job history?",
                "Removes finished, failed, and cancelled job entries from Recent Jobs. Your saved output files are not deleted.",
                "Clear History"
            )
            SettingsConfirmAction.CLEAR_RECENT_ACTIVITY -> Triple(
                "Clear recent activity log?",
                "Clears recorded activity entries from app storage. Your documents and preferences are not affected.",
                "Clear Activity"
            )
            SettingsConfirmAction.CLEAR_LIBRARY_REFERENCES -> Triple(
                "Clear Library references?",
                "Removes all document references from PageOrbit's Library list. Original files stored on your device are never deleted.",
                "Clear References"
            )
            SettingsConfirmAction.RESET_SETTINGS -> Triple(
                "Reset Settings to defaults?",
                "Restores Appearance (theme, density, tool layout) and PDF Reader preferences (default layout and fit mode) to their defaults. Your documents, exports, OCR packs, and saved workflow blueprints are kept.",
                "Reset Settings"
            )
        }

        AlertDialog(
            onDismissRequest = { pendingConfirmAction = null },
            modifier = Modifier.testTag("settings_confirm_dialog"),
            title = { Text(title) },
            text = { Text(body) },
            confirmButton = {
                Button(
                    onClick = {
                        pendingConfirmAction = null
                        when (action) {
                            SettingsConfirmAction.CLEAN_TEMP_CACHE -> onCleanTempCache()
                            SettingsConfirmAction.CLEAR_COMPLETED_JOBS -> onClearCompletedJobs()
                            SettingsConfirmAction.CLEAR_RECENT_ACTIVITY -> onClearRecentActivity()
                            SettingsConfirmAction.CLEAR_LIBRARY_REFERENCES -> onClearLibraryReferences()
                            SettingsConfirmAction.RESET_SETTINGS -> onResetSettings()
                        }
                    },
                    modifier = Modifier.testTag("settings_confirm_action_button")
                ) {
                    Text(confirmLabel)
                }
            },
            dismissButton = {
                TextButton(
                    onClick = { pendingConfirmAction = null },
                    modifier = Modifier.testTag("settings_cancel_action_button")
                ) {
                    Text("Cancel")
                }
            }
        )
    }
}

@Composable
private fun pdfLayoutLabel(mode: PdfPageLayoutMode): String = when (mode) {
    PdfPageLayoutMode.CONTINUOUS_VERTICAL -> stringResource(R.string.viewer_layout_continuous_vertical)
    PdfPageLayoutMode.SINGLE_PAGE -> stringResource(R.string.viewer_layout_single_page)
    PdfPageLayoutMode.TWO_PAGE_SPREAD -> stringResource(R.string.viewer_layout_two_page)
    PdfPageLayoutMode.CONTINUOUS_HORIZONTAL -> stringResource(R.string.viewer_layout_continuous_horizontal)
}

@Composable
private fun SettingsGroup(
    title: String,
    icon: ImageVector,
    content: @Composable () -> Unit
) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Row(
            modifier = Modifier.padding(horizontal = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Icon(
                imageVector = icon,
                contentDescription = null,
                tint = FolioTheme.extended.accentCopper,
                modifier = Modifier.size(18.dp)
            )
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Surface(
            modifier = Modifier.fillMaxWidth(),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
            shape = MaterialTheme.shapes.medium
        ) {
            Column(modifier = Modifier.fillMaxWidth()) {
                content()
            }
        }
    }
}

@Composable
private fun SettingsNavigationRow(
    title: String,
    subtitle: String,
    icon: ImageVector,
    testTag: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 56.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp)
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        Icon(
            imageVector = Icons.AutoMirrored.Outlined.KeyboardArrowRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp)
        )
    }
}

@Composable
private fun SettingsActionRow(
    title: String,
    subtitle: String,
    icon: ImageVector,
    testTag: String,
    onClick: () -> Unit
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .defaultMinSize(minHeight = 56.dp)
            .clickable(onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 12.dp)
            .testTag(testTag),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(20.dp)
        )
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
private fun SettingsDivider() {
    HorizontalDivider(
        color = FolioTheme.extended.subtleBorder,
        modifier = Modifier.padding(horizontal = 16.dp)
    )
}

@Composable
private fun StorageBreakdownLine(label: String, value: String) {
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
