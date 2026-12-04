package com.example.foliodesk.presentation.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ViewList
import androidx.compose.material.icons.outlined.GridView
import androidx.compose.material.icons.outlined.Search
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R
import com.example.foliodesk.core.shared.domain.model.GreetingPeriod
import com.example.foliodesk.core.shared.domain.model.ToolCategory
import com.example.foliodesk.core.shared.domain.model.ToolDefinition
import com.example.foliodesk.core.shared.domain.model.ToolLayoutMode
import com.example.foliodesk.presentation.brand.BrandIdentity
import com.example.foliodesk.presentation.components.SectionHeading
import com.example.foliodesk.presentation.components.ToolDirectoryGridCard
import com.example.foliodesk.presentation.components.ToolDirectoryRow
import com.example.foliodesk.presentation.components.WorkspaceLoadingState
import com.example.foliodesk.presentation.components.categoryIconVector
import com.example.foliodesk.presentation.state.WorkspaceUiState
import com.example.foliodesk.presentation.theme.FolioTheme
import kotlinx.coroutines.delay
import java.util.Calendar
import java.util.TimeZone

/**
 * Resolves the greeting string resource ID for a [GreetingPeriod].
 */
fun greetingStringResForPeriod(period: GreetingPeriod): Int = when (period) {
    GreetingPeriod.MORNING -> R.string.home_greeting_morning
    GreetingPeriod.NOON -> R.string.home_greeting_noon
    GreetingPeriod.AFTERNOON -> R.string.home_greeting_afternoon
    GreetingPeriod.EVENING -> R.string.home_greeting_evening
}

/**
 * Resolves the current local [GreetingPeriod] using the device's active [TimeZone].
 */
fun currentLocalGreetingPeriod(nowEpochMs: Long = System.currentTimeMillis(), timeZone: TimeZone = TimeZone.getDefault()): GreetingPeriod {
    val calendar = Calendar.getInstance(timeZone).apply {
        timeInMillis = nowEpochMs
    }
    return GreetingPeriod.forHourOfDay(calendar.get(Calendar.HOUR_OF_DAY))
}

@Composable
fun HomeScreen(
    uiState: WorkspaceUiState,
    onOpenSearch: () -> Unit,
    onSelectCategory: (ToolCategory?) -> Unit,
    onToolLayoutModeChange: (ToolLayoutMode) -> Unit,
    onToolClick: (ToolDefinition) -> Unit,
    onToggleFavoriteTool: (String) -> Unit,
    modifier: Modifier = Modifier,
    clockEpochMsProvider: () -> Long = { System.currentTimeMillis() }
) {
    if (uiState.isLoading) {
        WorkspaceLoadingState(
            message = stringResource(R.string.state_loading),
            modifier = modifier.fillMaxSize()
        )
        return
    }

    var refreshTick by remember { mutableIntStateOf(0) }
    val currentEpochMs = clockEpochMsProvider()
    val greetingPeriod = remember(currentEpochMs, refreshTick) {
        currentLocalGreetingPeriod(currentEpochMs)
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                refreshTick++
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
        }
    }

    LaunchedEffect(greetingPeriod, refreshTick) {
        val now = clockEpochMsProvider()
        val calendar = Calendar.getInstance(TimeZone.getDefault()).apply {
            timeInMillis = now
        }
        val waitMs = GreetingPeriod.millisUntilNextBoundary(
            hourOfDay = calendar.get(Calendar.HOUR_OF_DAY),
            minute = calendar.get(Calendar.MINUTE),
            second = calendar.get(Calendar.SECOND),
            millis = calendar.get(Calendar.MILLISECOND)
        )
        delay(waitMs)
        refreshTick++
    }

    val greetingText = stringResource(greetingStringResForPeriod(greetingPeriod))
    val layoutMode = uiState.preferences.toolLayoutMode

    BoxWithConstraints(
        modifier = modifier.fillMaxSize(),
        contentAlignment = Alignment.TopCenter
    ) {
        val isWide = maxWidth >= 720.dp
        val isMedium = maxWidth >= 480.dp
        val horizontalPadding = if (isWide) 28.dp else 16.dp
        val gridColumns = when {
            isWide -> 3
            isMedium -> 2
            else -> 2
        }

        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .widthIn(max = 980.dp)
                .testTag("home_screen_list"),
            contentPadding = PaddingValues(
                start = horizontalPadding,
                end = horizontalPadding,
                top = 10.dp,
                bottom = 28.dp
            ),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            // 1 & 2. Compact Editorial Greeting Banner + Universal Search Bar
            item(key = "hero_banner") {
                CompactWorkspaceHeroBanner(
                    greeting = greetingText,
                    onOpenSearch = onOpenSearch
                )
            }

            // 3 & 4. Tool Directory Header + View Mode Controls + Category Filters (Immediately after banner!)
            item(key = "tool_directory_header") {
                Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = stringResource(R.string.home_tool_directory),
                                style = MaterialTheme.typography.titleLarge,
                                color = MaterialTheme.colorScheme.onBackground
                            )
                            Text(
                                text = "${uiState.allTools.size} tools across ${uiState.categories.size} categories",
                                style = MaterialTheme.typography.bodySmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }

                        ToolLayoutModeToggle(
                            currentMode = layoutMode,
                            onModeSelected = onToolLayoutModeChange
                        )
                    }

                    LazyRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        modifier = Modifier.testTag("home_category_strip")
                    ) {
                        item(key = "cat_all") {
                            FilterChip(
                                selected = uiState.selectedCategory == null,
                                onClick = { onSelectCategory(null) },
                                label = { Text("All (${uiState.allTools.size})") },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary
                                ),
                                modifier = Modifier.testTag("category_chip_all")
                            )
                        }
                        items(uiState.categories, key = { it.id }) { category ->
                            val selected = uiState.selectedCategory == category
                            FilterChip(
                                selected = selected,
                                onClick = { onSelectCategory(category) },
                                leadingIcon = {
                                    Icon(
                                        imageVector = categoryIconVector(category),
                                        contentDescription = null,
                                        modifier = Modifier.size(16.dp)
                                    )
                                },
                                label = { Text(category.displayName) },
                                colors = FilterChipDefaults.filterChipColors(
                                    selectedContainerColor = MaterialTheme.colorScheme.primary,
                                    selectedLabelColor = MaterialTheme.colorScheme.onPrimary,
                                    selectedLeadingIconColor = MaterialTheme.colorScheme.onPrimary
                                ),
                                modifier = Modifier.testTag("category_chip_${category.id}")
                            )
                        }
                    }

                    uiState.selectedCategory?.let { cat ->
                        Text(
                            text = cat.tagline,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }

            // 5. Tool List or Grid
            if (layoutMode == ToolLayoutMode.GRID) {
                val rows = uiState.filteredDirectoryTools.chunked(gridColumns)
                items(
                    items = rows,
                    key = { row -> "grid_row_" + row.joinToString("_") { it.id } }
                ) { rowTools ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        rowTools.forEach { tool ->
                            ToolDirectoryGridCard(
                                tool = tool,
                                isFavorite = tool.id in uiState.favoriteToolIds,
                                compact = uiState.preferences.compactDensity,
                                onClick = { onToolClick(tool) },
                                onToggleFavorite = { onToggleFavoriteTool(tool.id) },
                                modifier = Modifier.weight(1f)
                            )
                        }
                        repeat(gridColumns - rowTools.size) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
            } else {
                if (isWide) {
                    val rows = uiState.filteredDirectoryTools.chunked(2)
                    items(
                        items = rows,
                        key = { pair -> "list_pair_" + pair.joinToString("_") { it.id } }
                    ) { pair ->
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            pair.forEach { tool ->
                                ToolDirectoryRow(
                                    tool = tool,
                                    isFavorite = tool.id in uiState.favoriteToolIds,
                                    compact = uiState.preferences.compactDensity,
                                    onClick = { onToolClick(tool) },
                                    onToggleFavorite = { onToggleFavoriteTool(tool.id) },
                                    modifier = Modifier.weight(1f)
                                )
                            }
                            if (pair.size == 1) {
                                Spacer(modifier = Modifier.weight(1f))
                            }
                        }
                    }
                } else {
                    items(uiState.filteredDirectoryTools, key = { it.id }) { tool ->
                        ToolDirectoryRow(
                            tool = tool,
                            isFavorite = tool.id in uiState.favoriteToolIds,
                            compact = uiState.preferences.compactDensity,
                            onClick = { onToolClick(tool) },
                            onToggleFavorite = { onToggleFavoriteTool(tool.id) }
                        )
                    }
                }
            }

            // 6. Pinned / Favorite Tools (below main tool directory)
            if (uiState.favoriteTools.isNotEmpty()) {
                item(key = "favorite_tools") {
                    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                        SectionHeading(
                            title = stringResource(R.string.home_favorite_tools),
                            subtitle = "Pinned for quick access"
                        )
                        Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            uiState.favoriteTools.forEach { tool ->
                                ToolDirectoryRow(
                                    tool = tool,
                                    isFavorite = true,
                                    compact = uiState.preferences.compactDensity,
                                    onClick = { onToolClick(tool) },
                                    onToggleFavorite = { onToggleFavoriteTool(tool.id) }
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
fun ToolLayoutModeToggle(
    currentMode: ToolLayoutMode,
    onModeSelected: (ToolLayoutMode) -> Unit,
    modifier: Modifier = Modifier
) {
    Surface(
        modifier = modifier.testTag("tool_layout_mode_toggle"),
        color = MaterialTheme.colorScheme.surfaceContainer,
        border = BorderStroke(1.dp, FolioTheme.extended.subtleBorder),
        shape = MaterialTheme.shapes.small
    ) {
        Row(
            modifier = Modifier.padding(2.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            val isList = currentMode == ToolLayoutMode.LIST
            val isGrid = currentMode == ToolLayoutMode.GRID

            Surface(
                color = if (isList) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainer,
                contentColor = if (isList) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                shape = MaterialTheme.shapes.extraSmall
            ) {
                IconButton(
                    onClick = { onModeSelected(ToolLayoutMode.LIST) },
                    modifier = Modifier
                        .size(40.dp)
                        .semantics { selected = isList }
                        .testTag("tool_view_mode_list")
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.ViewList,
                        contentDescription = stringResource(R.string.home_view_list_desc),
                        modifier = Modifier.size(20.dp)
                    )
                }
            }

            Surface(
                color = if (isGrid) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.surfaceContainer,
                contentColor = if (isGrid) MaterialTheme.colorScheme.onPrimary else MaterialTheme.colorScheme.onSurfaceVariant,
                shape = MaterialTheme.shapes.extraSmall
            ) {
                IconButton(
                    onClick = { onModeSelected(ToolLayoutMode.GRID) },
                    modifier = Modifier
                        .size(40.dp)
                        .semantics { selected = isGrid }
                        .testTag("tool_view_mode_grid")
                ) {
                    Icon(
                        imageVector = Icons.Outlined.GridView,
                        contentDescription = stringResource(R.string.home_view_grid_desc),
                        modifier = Modifier.size(20.dp)
                    )
                }
            }
        }
    }
}

@Composable
private fun CompactWorkspaceHeroBanner(
    greeting: String,
    onOpenSearch: () -> Unit
) {
    val extended = FolioTheme.extended
    Box(
        modifier = Modifier
            .fillMaxWidth()
            .clip(MaterialTheme.shapes.large)
            .testTag("home_compact_hero_banner")
    ) {
        Image(
            painter = painterResource(id = R.drawable.img_workspace_hero),
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.matchParentSize()
        )
        Box(
            modifier = Modifier
                .matchParentSize()
                .background(
                    Brush.horizontalGradient(
                        colors = listOf(extended.heroScrimStart, extended.heroScrimEnd)
                    )
                )
        )
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 16.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Text(
                    text = BrandIdentity.PRODUCT_NAME.uppercase(),
                    style = MaterialTheme.typography.labelMedium,
                    color = extended.accentCopper
                )
                Text(
                    text = "·",
                    style = MaterialTheme.typography.labelMedium,
                    color = extended.heroSubtleContent
                )
                Text(
                    text = stringResource(R.string.home_workspace_subtitle),
                    style = MaterialTheme.typography.labelSmall,
                    color = extended.heroSubtleContent,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Text(
                text = greeting,
                style = MaterialTheme.typography.headlineSmall,
                color = extended.heroContent,
                modifier = Modifier.testTag("home_greeting_text")
            )

            Surface(
                modifier = Modifier
                    .fillMaxWidth()
                    .clip(MaterialTheme.shapes.medium)
                    .clickable(onClick = onOpenSearch)
                    .testTag("home_universal_search_bar"),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.96f),
                shape = MaterialTheme.shapes.medium
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 12.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp)
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Search,
                        contentDescription = stringResource(R.string.search_title),
                        tint = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(20.dp)
                    )
                    Text(
                        text = stringResource(R.string.home_search_placeholder),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }
        }
    }
}
