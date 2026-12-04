package com.example.foliodesk.presentation.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Info
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.foliodesk.core.shared.domain.model.ToolDefinition
import com.example.foliodesk.core.shared.domain.model.WorkflowDefinition
import com.example.foliodesk.core.shared.processing.ProcessingJob
import com.example.foliodesk.core.shared.processing.ProcessingState
import com.example.foliodesk.presentation.components.SectionHeading
import com.example.foliodesk.presentation.components.StatusPill
import com.example.foliodesk.presentation.components.WorkspaceEmptyState
import com.example.foliodesk.presentation.components.formatRelativeTimestamp
import com.example.foliodesk.presentation.state.WorkspaceUiState
import com.example.foliodesk.presentation.theme.FolioTheme

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun WorkflowsScreen(
    uiState: WorkspaceUiState,
    onCreateWorkflow: (name: String, description: String, stepToolIds: List<String>) -> Unit,
    onDeleteWorkflow: (String) -> Unit,
    onClearCompletedJobs: () -> Unit,
    modifier: Modifier = Modifier
) {
    var showComposer by remember { mutableStateOf(false) }
    val chainableTools = remember(uiState.allTools) {
        uiState.allTools.filter { it.supportsWorkflowChaining }
    }

    BoxWithConstraints(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        val horizontalPadding = if (maxWidth >= 720.dp) 28.dp else 16.dp

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 980.dp)
                .testTag("workflows_screen_list"),
            contentPadding = PaddingValues(
                start = horizontalPadding,
                end = horizontalPadding,
                top = 16.dp,
                bottom = 28.dp
            ),
            verticalArrangement = Arrangement.spacedBy(18.dp)
        ) {
            item(key = "workflows_header") {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Top
                ) {
                    Column(modifier = Modifier.weight(1f)) {
                        Text(
                            text = stringResource(R.string.workflows_title),
                            style = MaterialTheme.typography.headlineLarge,
                            color = MaterialTheme.colorScheme.onBackground
                        )
                        Text(
                            text = stringResource(R.string.workflows_subtitle),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 4.dp)
                        )
                    }
                    Button(
                        onClick = { showComposer = true },
                        modifier = Modifier.testTag("workflows_new_blueprint_button")
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Add,
                            contentDescription = null,
                            modifier = Modifier
                                .padding(end = 6.dp)
                                .size(18.dp)
                        )
                        Text(stringResource(R.string.workflows_create_blueprint))
                    }
                }
            }

            item(key = "phase_notice") {
                Surface(
                    color = FolioTheme.extended.noticeContainer.copy(alpha = 0.65f),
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
                            text = stringResource(R.string.workflows_phase_notice),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface
                        )
                    }
                }
            }

            // Saved Workflow Blueprints
            item(key = "blueprints_heading") {
                SectionHeading(
                    title = stringResource(R.string.workflows_section_blueprints),
                    subtitle = "Saved multi-step pipelines"
                )
            }

            if (uiState.workflows.isEmpty()) {
                item(key = "blueprints_empty") {
                    WorkspaceEmptyState(
                        title = stringResource(R.string.workflows_empty_title),
                        body = stringResource(R.string.workflows_empty_body),
                        primaryActionLabel = stringResource(R.string.workflows_create_blueprint),
                        onPrimaryAction = { showComposer = true }
                    )
                }
            } else {
                items(uiState.workflows, key = { it.id }) { workflow ->
                    WorkflowBlueprintCard(
                        workflow = workflow,
                        allTools = uiState.allTools,
                        onDelete = { onDeleteWorkflow(workflow.id) }
                    )
                }
            }

            // Recent Processing Job History
            item(key = "jobs_heading") {
                SectionHeading(
                    title = stringResource(R.string.workflows_section_jobs),
                    actionLabel = if (uiState.processingJobs.isNotEmpty()) "Clear finished" else null,
                    onActionClick = onClearCompletedJobs
                )
            }

            if (uiState.processingJobs.isEmpty()) {
                item(key = "jobs_empty") {
                    Surface(
                        color = MaterialTheme.colorScheme.surface,
                        border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
                        shape = MaterialTheme.shapes.medium
                    ) {
                        Text(
                            text = stringResource(R.string.workflows_jobs_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(16.dp)
                        )
                    }
                }
            } else {
                items(uiState.processingJobs, key = { it.jobId }) { job ->
                    ProcessingJobRow(job = job)
                }
            }
        }
    }

    if (showComposer) {
        WorkflowBlueprintComposerDialog(
            availableTools = chainableTools,
            onSave = { name, desc, stepIds ->
                onCreateWorkflow(name, desc, stepIds)
                showComposer = false
            },
            onDismiss = { showComposer = false }
        )
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WorkflowBlueprintCard(
    workflow: WorkflowDefinition,
    allTools: List<ToolDefinition>,
    onDelete: () -> Unit
) {
    val toolLookup = remember(allTools) { allTools.associateBy { it.id } }

    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
        shape = MaterialTheme.shapes.medium
    ) {
        Column(
            modifier = Modifier.padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = workflow.name,
                        style = MaterialTheme.typography.titleMedium,
                        color = MaterialTheme.colorScheme.onSurface
                    )
                    Text(
                        text = workflow.description,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
                IconButton(onClick = onDelete) {
                    Icon(
                        imageVector = Icons.Outlined.DeleteOutline,
                        contentDescription = "Delete workflow",
                        tint = MaterialTheme.colorScheme.onSurfaceVariant
                    )
                }
            }

            FlowRow(
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                workflow.steps.sortedBy { it.stepIndex }.forEachIndexed { idx, step ->
                    val label = toolLookup[step.toolId]?.displayName ?: step.toolId
                    StatusPill(
                        text = "${idx + 1}. $label",
                        containerColor = MaterialTheme.colorScheme.surfaceContainer,
                        contentColor = MaterialTheme.colorScheme.onSurface
                    )
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                StatusPill(
                    text = workflow.status.label,
                    containerColor = FolioTheme.extended.noticeContainer,
                    contentColor = FolioTheme.extended.notice
                )
                Text(
                    text = "Updated ${formatRelativeTimestamp(workflow.updatedEpochMs)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
    }
}

@Composable
private fun ProcessingJobRow(job: ProcessingJob) {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
        shape = MaterialTheme.shapes.medium
    ) {
        Column(
            modifier = Modifier.padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = job.toolDisplayName,
                    style = MaterialTheme.typography.titleMedium,
                    color = MaterialTheme.colorScheme.onSurface
                )
                StatusPill(
                    text = job.state.displayLabel,
                    containerColor = when (job.state) {
                        ProcessingState.COMPLETED -> FolioTheme.extended.successContainer
                        ProcessingState.FAILED -> MaterialTheme.colorScheme.errorContainer
                        else -> MaterialTheme.colorScheme.surfaceContainer
                    },
                    contentColor = when (job.state) {
                        ProcessingState.COMPLETED -> FolioTheme.extended.success
                        ProcessingState.FAILED -> MaterialTheme.colorScheme.error
                        else -> MaterialTheme.colorScheme.onSurfaceVariant
                    }
                )
            }
            Text(
                text = "${job.inputCount} file(s) · ${formatRelativeTimestamp(job.updatedEpochMs)}",
                style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            job.errorMessage?.let { err ->
                Text(
                    text = err,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.error
                )
            }
        }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun WorkflowBlueprintComposerDialog(
    availableTools: List<ToolDefinition>,
    onSave: (name: String, description: String, stepToolIds: List<String>) -> Unit,
    onDismiss: () -> Unit
) {
    var name by remember { mutableStateOf("") }
    var description by remember { mutableStateOf("") }
    val selectedToolIds = remember { mutableStateListOf<String>() }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Create Workflow Blueprint") },
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it },
                    label = { Text("Blueprint Name") },
                    placeholder = { Text("e.g., Archive & Compress Pack") },
                    singleLine = true,
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("workflow_name_input")
                )
                OutlinedTextField(
                    value = description,
                    onValueChange = { description = it },
                    label = { Text("Notes (optional)") },
                    maxLines = 2,
                    modifier = Modifier.fillMaxWidth()
                )
                Text(
                    text = "Select chained steps (${selectedToolIds.size} selected):",
                    style = MaterialTheme.typography.titleSmall
                )
                FlowRow(
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    availableTools.forEach { tool ->
                        val isSelected = tool.id in selectedToolIds
                        FilterChip(
                            selected = isSelected,
                            onClick = {
                                if (isSelected) selectedToolIds.remove(tool.id)
                                else selectedToolIds.add(tool.id)
                            },
                            label = { Text(tool.displayName) }
                        )
                    }
                }
                Spacer(modifier = Modifier.height(2.dp))
                Text(
                    text = "Blueprints are saved to your device. Automated multi-step execution is coming soon.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        },
        confirmButton = {
            Button(
                onClick = { onSave(name, description, selectedToolIds.toList()) },
                enabled = name.isNotBlank() && selectedToolIds.isNotEmpty(),
                modifier = Modifier.testTag("workflow_save_button")
            ) {
                Text("Save Blueprint")
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("Cancel")
            }
        }
    )
}
