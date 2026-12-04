package com.example.foliodesk.presentation.components

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.Arrangement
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
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.AssistChip
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.example.R
import com.example.foliodesk.core.shared.domain.model.DocumentItem
import com.example.foliodesk.core.shared.domain.model.ToolDefinition
import com.example.foliodesk.presentation.theme.FolioTheme

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun UniversalSearchOverlay(
    query: String,
    matchedTools: List<ToolDefinition>,
    matchedDocuments: List<DocumentItem>,
    favoriteToolIds: Set<String>,
    compact: Boolean,
    onQueryChange: (String) -> Unit,
    onToolClick: (ToolDefinition) -> Unit,
    onToggleFavoriteTool: (String) -> Unit,
    onDocumentClick: (DocumentItem) -> Unit,
    onToggleFavoriteDocument: (DocumentItem) -> Unit,
    onShareDocument: (DocumentItem) -> Unit,
    onRemoveDocument: (DocumentItem) -> Unit,
    onClose: () -> Unit
) {
    BackHandler(onBack = onClose)

    val suggestionQueries = remember { listOf("Merge", "Compress", "OCR", "Summarize", "Protect", "Read") }

    Surface(
        modifier = Modifier
            .fillMaxSize()
            .testTag("universal_search_overlay"),
        color = MaterialTheme.colorScheme.background
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.testTag("search_close_button")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                        contentDescription = stringResource(R.string.search_back)
                    )
                }

                OutlinedTextField(
                    value = query,
                    onValueChange = onQueryChange,
                    placeholder = { Text(stringResource(R.string.home_search_placeholder)) },
                    leadingIcon = {
                        Icon(
                            imageVector = Icons.Outlined.Search,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    },
                    trailingIcon = {
                        if (query.isNotEmpty()) {
                            IconButton(
                                onClick = { onQueryChange("") },
                                modifier = Modifier.testTag("search_clear_button")
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Close,
                                    contentDescription = stringResource(R.string.search_clear)
                                )
                            }
                        }
                    },
                    singleLine = true,
                    shape = MaterialTheme.shapes.medium,
                    modifier = Modifier
                        .weight(1f)
                        .testTag("universal_search_input")
                )
            }

            if (query.isBlank()) {
                FlowRow(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    suggestionQueries.forEach { chip ->
                        AssistChip(
                            onClick = { onQueryChange(chip) },
                            label = { Text(chip) },
                            modifier = Modifier.testTag("search_chip_${chip.lowercase()}")
                        )
                    }
                }
            }

            HorizontalDivider(color = FolioTheme.extended.subtleBorder)

            LazyColumn(
                modifier = Modifier.fillMaxSize(),
                contentPadding = PaddingValues(16.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                if (matchedTools.isEmpty() && matchedDocuments.isEmpty()) {
                    item {
                        Spacer(modifier = Modifier.height(24.dp))
                        WorkspaceEmptyState(
                            title = stringResource(R.string.search_empty_title),
                            body = stringResource(R.string.search_empty_body)
                        )
                    }
                } else {
                    if (matchedTools.isNotEmpty()) {
                        item {
                            Text(
                                text = "${stringResource(R.string.search_section_tools)} (${matchedTools.size})",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        items(matchedTools, key = { it.id }) { tool ->
                            ToolDirectoryRow(
                                tool = tool,
                                isFavorite = tool.id in favoriteToolIds,
                                compact = compact,
                                onClick = { onToolClick(tool) },
                                onToggleFavorite = { onToggleFavoriteTool(tool.id) }
                            )
                        }
                    }

                    if (matchedDocuments.isNotEmpty()) {
                        item {
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                text = "${stringResource(R.string.search_section_files)} (${matchedDocuments.size})",
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                        items(matchedDocuments, key = { it.id }) { doc ->
                            DocumentListRow(
                                document = doc,
                                compact = compact,
                                onOpen = {
                                    onClose()
                                    onDocumentClick(doc)
                                },
                                onToggleFavorite = { onToggleFavoriteDocument(doc) },
                                onShare = { onShareDocument(doc) },
                                onRemove = { onRemoveDocument(doc) }
                            )
                        }
                    }
                }
            }
        }
    }
}
