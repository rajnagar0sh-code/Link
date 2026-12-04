package com.example.foliodesk.presentation.components

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Star
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material.icons.outlined.StarBorder
import androidx.compose.material3.Button
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.foliodesk.core.shared.domain.model.ConfigFieldType
import com.example.foliodesk.core.shared.domain.model.ToolAvailability
import com.example.foliodesk.core.shared.domain.model.ToolDefinition
import com.example.foliodesk.presentation.theme.FolioTheme

/**
 * Inspects any registered tool dynamically from [ToolDefinition].
 * Allows persisting default configuration settings into Room while being completely transparent
 * about Phase 2+ deferred operations (no fake Run/Process button).
 */
@OptIn(ExperimentalMaterial3Api::class, ExperimentalLayoutApi::class)
@Composable
fun ToolInspectorSheet(
    tool: ToolDefinition,
    isFavorite: Boolean,
    savedSettings: Map<String, String>,
    onToggleFavorite: () -> Unit,
    onSettingChanged: (key: String, value: String) -> Unit,
    onLaunchAvailableTool: () -> Unit,
    onDismiss: () -> Unit
) {
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val isAvailable = tool.availability == ToolAvailability.AVAILABLE

    ModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surface,
        modifier = Modifier.testTag("tool_inspector_sheet")
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 20.dp)
                .padding(bottom = 24.dp)
                .navigationBarsPadding(),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Surface(
                    shape = MaterialTheme.shapes.small,
                    color = if (isAvailable) FolioTheme.extended.accentCopperContainer else MaterialTheme.colorScheme.surfaceContainer,
                    modifier = Modifier.size(48.dp)
                ) {
                    Icon(
                        imageVector = toolIconVector(tool.iconKey),
                        contentDescription = null,
                        tint = if (isAvailable) FolioTheme.extended.accentCopper else MaterialTheme.colorScheme.primary,
                        modifier = Modifier.padding(12.dp)
                    )
                }
                Column(
                    modifier = Modifier
                        .weight(1f)
                        .padding(horizontal = 14.dp)
                ) {
                    Text(
                        text = tool.displayName,
                        style = MaterialTheme.typography.headlineSmall,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = tool.category.displayName,
                        style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = onToggleFavorite) {
                    Icon(
                        imageVector = if (isFavorite) Icons.Filled.Star else Icons.Outlined.StarBorder,
                        contentDescription = stringResource(R.string.files_action_favorite),
                        tint = if (isFavorite) FolioTheme.extended.accentCopper else MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            Text(
                text = tool.shortDescription,
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurface
            )

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                if (!isAvailable) {
                    StatusPill(
                        text = stringResource(R.string.tool_status_planned),
                        containerColor = FolioTheme.extended.noticeContainer,
                        contentColor = FolioTheme.extended.notice
                    )
                }
                StatusPill(
                    text = tool.inputRequirements.acceptedTypes.joinToString("/") { it.displayLabel },
                    containerColor = MaterialTheme.colorScheme.secondaryContainer,
                    contentColor = MaterialTheme.colorScheme.onSecondaryContainer
                )
            }

            if (!isAvailable) {
                Surface(
                    color = FolioTheme.extended.noticeContainer.copy(alpha = 0.7f),
                    border = BorderStroke(1.dp, FolioTheme.extended.notice.copy(alpha = 0.35f)),
                    shape = MaterialTheme.shapes.medium
                ) {
                    Row(
                        modifier = Modifier.padding(14.dp),
                        horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.Top
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Info,
                            contentDescription = null,
                            tint = FolioTheme.extended.notice,
                            modifier = Modifier.size(20.dp)
                        )
                        Text(
                            text = stringResource(R.string.tool_not_implemented_banner),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }

            // Dynamic Configuration Schema Preview & Persistence
            if (tool.configSchema.fields.isNotEmpty()) {
                HorizontalDivider(color = FolioTheme.extended.subtleBorder)
                Text(
                    text = "Default Options",
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface
                )
                tool.configSchema.fields.forEach { field ->
                    val currentValue = savedSettings[field.key] ?: field.defaultValue
                    when (field.type) {
                        ConfigFieldType.BOOLEAN -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween,
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                Text(
                                    text = field.label,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                                Switch(
                                    checked = currentValue.equals("true", ignoreCase = true),
                                    onCheckedChange = { checked ->
                                        onSettingChanged(field.key, checked.toString())
                                    }
                                )
                            }
                        }

                        ConfigFieldType.ENUM_SINGLE -> {
                            Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(
                                    text = field.label,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                                    field.allowedValues.forEach { option ->
                                        FilterChip(
                                            selected = currentValue == option,
                                            onClick = { onSettingChanged(field.key, option) },
                                            label = { Text(option) }
                                        )
                                    }
                                }
                            }
                        }

                        ConfigFieldType.TEXT, ConfigFieldType.NUMBER_RANGE -> {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.SpaceBetween
                            ) {
                                Text(
                                    text = field.label,
                                    style = MaterialTheme.typography.bodyMedium,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant
                                )
                                Text(
                                    text = currentValue,
                                    style = MaterialTheme.typography.labelMedium,
                                    color = MaterialTheme.colorScheme.onSurface
                                )
                            }
                        }
                    }
                }
            }

            Spacer(modifier = Modifier.height(4.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                OutlinedButton(
                    onClick = onDismiss,
                    modifier = Modifier.weight(1f)
                ) {
                    Text(stringResource(R.string.tool_action_close))
                }
                if (isAvailable) {
                    Button(
                        onClick = onLaunchAvailableTool,
                        modifier = Modifier
                            .weight(1f)
                            .testTag("tool_launch_available_button")
                    ) {
                        val actionText = if (tool.id == com.example.foliodesk.core.shared.domain.registry.Phase1ToolCatalog.TOOL_PDF_VIEWER) {
                            stringResource(R.string.tool_action_open_viewer)
                        } else {
                            "Open Workspace"
                        }
                        Text(actionText)
                    }
                }
            }
        }
    }
}
