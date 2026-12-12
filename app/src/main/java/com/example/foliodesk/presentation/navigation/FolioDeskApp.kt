package com.example.foliodesk.presentation.navigation

import android.net.Uri
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.AccountTree
import androidx.compose.material.icons.filled.FolderCopy
import androidx.compose.material.icons.filled.Home
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.outlined.AccountTree
import androidx.compose.material.icons.outlined.FolderCopy
import androidx.compose.material.icons.outlined.Home
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationRail
import androidx.compose.material3.NavigationRailItem
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Snackbar
import androidx.compose.material3.SnackbarDuration
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavDestination.Companion.hierarchy
import androidx.navigation.NavGraph.Companion.findStartDestination
import androidx.navigation.NavType
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.navArgument
import com.example.R
import com.example.foliodesk.core.shared.domain.model.DocumentSource
import com.example.foliodesk.core.shared.domain.model.ToolAvailability
import com.example.foliodesk.core.shared.domain.model.ToolDefinition
import com.example.foliodesk.core.shared.domain.registry.Phase1ToolCatalog
import com.example.foliodesk.core.shared.legal.LegalDocumentPage
import com.example.foliodesk.core.shared.processing.PdfOperationType
import com.example.foliodesk.di.WorkspaceContainer
import com.example.foliodesk.presentation.brand.BrandIdentity
import com.example.foliodesk.presentation.components.ToolInspectorSheet
import com.example.foliodesk.presentation.components.UniversalSearchOverlay
import com.example.foliodesk.presentation.screens.FirstLaunchPrivacyScreen
import com.example.foliodesk.presentation.screens.HomeScreen
import com.example.foliodesk.presentation.screens.LibraryScreen
import com.example.foliodesk.presentation.screens.OcrModelSettingsScreen
import com.example.foliodesk.presentation.screens.PdfOperationScreen
import com.example.foliodesk.presentation.screens.PdfViewerScreen
import com.example.foliodesk.presentation.screens.PrivacyLegalDetailScreen
import com.example.foliodesk.presentation.screens.SettingsScreen
import com.example.foliodesk.presentation.screens.WorkflowsScreen
import com.example.foliodesk.presentation.state.PdfOperationViewModel
import com.example.foliodesk.presentation.state.PdfViewerViewModel
import com.example.foliodesk.presentation.state.WorkspaceEvent
import com.example.foliodesk.presentation.state.WorkspaceViewModel
import com.example.foliodesk.presentation.theme.FolioDeskTheme

object FolioRoutes {
    const val HOME = "home"
    const val LIBRARY = "library"
    const val WORKFLOWS = "workflows"
    const val SETTINGS = "settings"
    const val OCR_MODELS = "settings/ocr_models"
    const val LEGAL_PATTERN = "settings/legal/{page}"
    const val PRIVACY_INTRO_REVIEW = "settings/privacy_intro"
    const val PDF_VIEWER_PATTERN = "pdf_viewer?docId={docId}&uri={uri}"
    const val OPERATION_PATTERN = "operation/{toolId}?docId={docId}&uri={uri}"

    fun legalPage(page: LegalDocumentPage): String = "settings/legal/${page.routeKey}"

    fun pdfViewer(documentId: String, uriReference: String): String {
        val encodedUri = Uri.encode(uriReference)
        val encodedId = Uri.encode(documentId)
        return "pdf_viewer?docId=$encodedId&uri=$encodedUri"
    }

    fun operation(
        toolId: String,
        documentId: String? = null,
        uriReference: String? = null
    ): String {
        val base = "operation/${Uri.encode(toolId)}"
        return if (!uriReference.isNullOrBlank()) {
            val encodedId = Uri.encode(documentId.orEmpty())
            val encodedUri = Uri.encode(uriReference)
            "$base?docId=$encodedId&uri=$encodedUri"
        } else {
            base
        }
    }
}

private enum class TopLevelDestination(
    val route: String,
    val labelRes: Int,
    val selectedIcon: ImageVector,
    val unselectedIcon: ImageVector
) {
    HOME(FolioRoutes.HOME, R.string.nav_home, Icons.Filled.Home, Icons.Outlined.Home),
    LIBRARY(FolioRoutes.LIBRARY, R.string.nav_library, Icons.Filled.FolderCopy, Icons.Outlined.FolderCopy),
    WORKFLOWS(FolioRoutes.WORKFLOWS, R.string.nav_workflows, Icons.Filled.AccountTree, Icons.Outlined.AccountTree),
    SETTINGS(FolioRoutes.SETTINGS, R.string.nav_settings, Icons.Filled.Settings, Icons.Outlined.Settings)
}

@Composable
fun FolioDeskApp(
    container: WorkspaceContainer,
    initialExternalPdfUri: Uri? = null,
    onConsumeExternalUri: () -> Unit = {}
) {
    val workspaceViewModel: WorkspaceViewModel = viewModel(
        factory = WorkspaceViewModel.Factory(container)
    )
    val uiState by workspaceViewModel.uiState.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val navController = rememberNavController()
    val snackbarHostState = remember { SnackbarHostState() }

    val requiresPrivacyGate = !uiState.isLoading &&
        uiState.preferences.requiresPrivacyAcknowledgement(BrandIdentity.PRIVACY_POLICY_VERSION)
    var showFirstLaunchPolicy by remember { mutableStateOf(false) }

    val openSinglePdfLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) {
            workspaceViewModel.importAndOptionallyOpen(
                uris = listOf(uri),
                source = DocumentSource.LOCAL_SAF,
                openFirstIfPdf = true,
                requireValidPdf = true
            )
        }
    }

    val openMultipleDocumentsLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenMultipleDocuments()
    ) { uris ->
        if (uris.isNotEmpty()) {
            workspaceViewModel.importAndOptionallyOpen(
                uris = uris,
                source = DocumentSource.LOCAL_SAF,
                openFirstIfPdf = false,
                requireValidPdf = false
            )
        }
    }

    val pickImagesLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(maxItems = 20)
    ) { uris ->
        if (uris.isNotEmpty()) {
            workspaceViewModel.importAndOptionallyOpen(
                uris = uris,
                source = DocumentSource.PHOTO_PICKER,
                openFirstIfPdf = false,
                requireValidPdf = false
            )
        }
    }

    val launchSinglePdfPicker = {
        openSinglePdfLauncher.launch(arrayOf("application/pdf", "*/*"))
    }
    val launchMultiFilePicker = {
        openMultipleDocumentsLauncher.launch(arrayOf("application/pdf", "image/*", "text/plain", "text/html"))
    }
    val launchImagePicker = {
        pickImagesLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
    }

    fun handleToolSelected(tool: ToolDefinition) {
        if (tool.availability == ToolAvailability.AVAILABLE && PdfOperationType.fromToolId(tool.id) != null) {
            navController.navigate(FolioRoutes.operation(tool.id)) {
                launchSingleTop = true
            }
        } else {
            workspaceViewModel.openToolInspector(tool.id)
        }
    }

    // Queue incoming external PDF intents until preferences have loaded and privacy intro is acknowledged.
    LaunchedEffect(initialExternalPdfUri, uiState.isLoading, requiresPrivacyGate) {
        if (initialExternalPdfUri != null && !uiState.isLoading && !requiresPrivacyGate) {
            workspaceViewModel.importAndOptionallyOpen(
                uris = listOf(initialExternalPdfUri),
                source = DocumentSource.LOCAL_SAF,
                openFirstIfPdf = true,
                requireValidPdf = true
            )
            onConsumeExternalUri()
        }
    }

    LaunchedEffect(workspaceViewModel) {
        workspaceViewModel.events.collect { event ->
            when (event) {
                is WorkspaceEvent.OpenPdfViewer -> {
                    navController.navigate(FolioRoutes.pdfViewer(event.documentId, event.uriReference)) {
                        launchSingleTop = true
                    }
                }

                is WorkspaceEvent.ShareDocument -> {
                    runCatching {
                        val intent = container.documentAccessManager.buildShareIntent(event.document)
                        context.startActivity(intent)
                    }
                }

                is WorkspaceEvent.OpenExternalDocument -> {
                    runCatching {
                        val intent = container.documentAccessManager.buildOpenWithIntent(event.document)
                        context.startActivity(intent)
                    }
                }
            }
        }
    }

    LaunchedEffect(uiState.feedback) {
        val fb = uiState.feedback ?: return@LaunchedEffect
        snackbarHostState.showSnackbar(
            message = fb.message,
            duration = SnackbarDuration.Short
        )
        workspaceViewModel.dismissFeedback()
    }

    FolioDeskTheme(themeMode = uiState.preferences.themeMode) {
        if (requiresPrivacyGate) {
            if (showFirstLaunchPolicy) {
                BackHandler { showFirstLaunchPolicy = false }
                PrivacyLegalDetailScreen(
                    page = LegalDocumentPage.PRIVACY_POLICY,
                    privacyAcknowledgedEpochMs = uiState.preferences.privacyAcknowledgedEpochMs,
                    onNavigateBack = { showFirstLaunchPolicy = false }
                )
            } else {
                FirstLaunchPrivacyScreen(
                    isReviewMode = false,
                    hasQueuedExternalDocument = initialExternalPdfUri != null,
                    onReadFullPrivacyPolicy = { showFirstLaunchPolicy = true },
                    onContinue = {
                        showFirstLaunchPolicy = false
                        workspaceViewModel.acknowledgePrivacyPolicy(BrandIdentity.PRIVACY_POLICY_VERSION)
                    }
                )
            }
            return@FolioDeskTheme
        }

        val navBackStackEntry by navController.currentBackStackEntryAsState()
        val currentDestination = navBackStackEntry?.destination
        val isTopLevelRoute = TopLevelDestination.entries.any { dest ->
            currentDestination?.hierarchy?.any { it.route == dest.route } == true
        } || currentDestination == null

        fun navigateTopLevel(route: String) {
            navController.navigate(route) {
                popUpTo(navController.graph.findStartDestination().id) {
                    saveState = true
                }
                launchSingleTop = true
                restoreState = true
            }
        }

        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val useNavigationRail = maxWidth >= 600.dp

            Box(modifier = Modifier.fillMaxSize()) {
                Scaffold(
                    containerColor = MaterialTheme.colorScheme.background,
                    snackbarHost = {
                        SnackbarHost(hostState = snackbarHostState) { data ->
                            val isErr = uiState.feedback?.isError == true
                            Snackbar(
                                snackbarData = data,
                                containerColor = if (isErr) {
                                    MaterialTheme.colorScheme.errorContainer
                                } else {
                                    MaterialTheme.colorScheme.primary
                                },
                                contentColor = if (isErr) {
                                    MaterialTheme.colorScheme.onErrorContainer
                                } else {
                                    MaterialTheme.colorScheme.onPrimary
                                }
                            )
                        }
                    },
                    bottomBar = {
                        if (isTopLevelRoute && !useNavigationRail) {
                            NavigationBar(
                                containerColor = MaterialTheme.colorScheme.surface,
                                modifier = Modifier.testTag("bottom_navigation_bar")
                            ) {
                                TopLevelDestination.entries.forEach { dest ->
                                    val selected = currentDestination?.hierarchy?.any { it.route == dest.route } == true
                                    NavigationBarItem(
                                        selected = selected,
                                        onClick = { navigateTopLevel(dest.route) },
                                        icon = {
                                            Icon(
                                                imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                                contentDescription = stringResource(dest.labelRes)
                                            )
                                        },
                                        label = { Text(stringResource(dest.labelRes)) },
                                        modifier = Modifier.testTag("nav_tab_${dest.route}")
                                    )
                                }
                            }
                        }
                    }
                ) { innerPadding ->
                    Row(
                        modifier = Modifier
                            .fillMaxSize()
                            .padding(innerPadding)
                    ) {
                        if (isTopLevelRoute && useNavigationRail) {
                            NavigationRail(
                                containerColor = MaterialTheme.colorScheme.surface,
                                modifier = Modifier
                                    .fillMaxHeight()
                                    .testTag("side_navigation_rail")
                            ) {
                                TopLevelDestination.entries.forEach { dest ->
                                    val selected = currentDestination?.hierarchy?.any { it.route == dest.route } == true
                                    NavigationRailItem(
                                        selected = selected,
                                        onClick = { navigateTopLevel(dest.route) },
                                        icon = {
                                            Icon(
                                                imageVector = if (selected) dest.selectedIcon else dest.unselectedIcon,
                                                contentDescription = stringResource(dest.labelRes)
                                            )
                                        },
                                        label = { Text(stringResource(dest.labelRes)) },
                                        modifier = Modifier.testTag("nav_rail_${dest.route}")
                                    )
                                }
                            }
                        }

                        NavHost(
                            navController = navController,
                            startDestination = FolioRoutes.HOME,
                            modifier = Modifier.weight(1f)
                        ) {
                            composable(FolioRoutes.HOME) {
                                HomeScreen(
                                    uiState = uiState,
                                    onOpenSearch = { workspaceViewModel.setSearchActive(true) },
                                    onSelectCategory = workspaceViewModel::selectCategory,
                                    onToolClick = ::handleToolSelected,
                                    onToggleFavoriteTool = workspaceViewModel::toggleFavoriteTool,
                                    onToolLayoutModeChange = workspaceViewModel::updateToolLayoutMode
                                )
                            }

                            composable(FolioRoutes.LIBRARY) {
                                LibraryScreen(
                                    uiState = uiState,
                                    onPickSinglePdf = launchSinglePdfPicker,
                                    onPickImages = launchImagePicker,
                                    onPickMultipleFiles = launchMultiFilePicker,
                                    onFilterChange = workspaceViewModel::setLibraryFilter,
                                    onSortChange = workspaceViewModel::setLibrarySortOrder,
                                    onOpenDocument = workspaceViewModel::openDocument,
                                    onToggleFavorite = workspaceViewModel::toggleFavoriteDocument,
                                    onShareDocument = workspaceViewModel::shareDocument,
                                    onRemoveDocument = workspaceViewModel::removeDocumentReference
                                )
                            }

                            composable(FolioRoutes.WORKFLOWS) {
                                WorkflowsScreen(
                                    uiState = uiState,
                                    onCreateWorkflow = workspaceViewModel::saveWorkflowBlueprint,
                                    onDeleteWorkflow = workspaceViewModel::deleteWorkflow,
                                    onClearCompletedJobs = workspaceViewModel::clearCompletedJobs
                                )
                            }

                            composable(FolioRoutes.SETTINGS) {
                                SettingsScreen(
                                    uiState = uiState,
                                    onThemeModeChange = workspaceViewModel::updateThemeMode,
                                    onCompactDensityChange = workspaceViewModel::updateCompactDensity,
                                    onToolLayoutModeChange = workspaceViewModel::updateToolLayoutMode,
                                    onPdfPageLayoutModeChange = workspaceViewModel::updatePdfPageLayoutMode,
                                    onDefaultPdfFitModeChange = workspaceViewModel::updateDefaultPdfFitMode,
                                    onOpenOcrModelManager = {
                                        navController.navigate(FolioRoutes.OCR_MODELS) {
                                            launchSingleTop = true
                                        }
                                    },
                                    onCleanTempCache = workspaceViewModel::cleanTemporaryCache,
                                    onClearCompletedJobs = workspaceViewModel::clearCompletedJobs,
                                    onClearRecentActivity = workspaceViewModel::clearRecentActivity,
                                    onClearLibraryReferences = workspaceViewModel::clearLibraryReferences,
                                    onOpenLegalPage = { legalPage ->
                                        navController.navigate(FolioRoutes.legalPage(legalPage)) {
                                            launchSingleTop = true
                                        }
                                    },
                                    onOpenPrivacyIntro = {
                                        navController.navigate(FolioRoutes.PRIVACY_INTRO_REVIEW) {
                                            launchSingleTop = true
                                        }
                                    },
                                    onResetSettings = workspaceViewModel::resetSettingsToDefaults,
                                    onRefreshStorage = workspaceViewModel::refreshStorageBreakdown
                                )
                            }

                            composable(FolioRoutes.OCR_MODELS) {
                                OcrModelSettingsScreen(
                                    models = uiState.ocrModels,
                                    ocrStorageBytes = uiState.storageBreakdown.ocrModelsBytes,
                                    isModelInUse = workspaceViewModel::isOcrModelInUse,
                                    onRefresh = workspaceViewModel::refreshOcrModels,
                                    onDownloadModel = workspaceViewModel::downloadOcrModel,
                                    onCancelDownload = workspaceViewModel::cancelOcrModelDownload,
                                    onDeleteModel = workspaceViewModel::deleteOcrModel,
                                    onNavigateBack = { navController.popBackStack() }
                                )
                            }

                            composable(
                                route = FolioRoutes.LEGAL_PATTERN,
                                arguments = listOf(navArgument("page") { type = NavType.StringType })
                            ) { backStackEntry ->
                                val pageKey = backStackEntry.arguments?.getString("page")
                                val page = LegalDocumentPage.fromRouteKey(pageKey)
                                PrivacyLegalDetailScreen(
                                    page = page,
                                    privacyAcknowledgedEpochMs = uiState.preferences.privacyAcknowledgedEpochMs,
                                    onNavigateBack = { navController.popBackStack() },
                                    onNavigateToPage = { targetPage ->
                                        navController.navigate(FolioRoutes.legalPage(targetPage)) {
                                            launchSingleTop = true
                                        }
                                    }
                                )
                            }

                            composable(FolioRoutes.PRIVACY_INTRO_REVIEW) {
                                FirstLaunchPrivacyScreen(
                                    isReviewMode = true,
                                    hasQueuedExternalDocument = false,
                                    onReadFullPrivacyPolicy = {
                                        navController.navigate(FolioRoutes.legalPage(LegalDocumentPage.PRIVACY_POLICY)) {
                                            launchSingleTop = true
                                        }
                                    },
                                    onContinue = { navController.popBackStack() }
                                )
                            }

                            composable(
                                route = FolioRoutes.OPERATION_PATTERN,
                                arguments = listOf(
                                    navArgument("toolId") { type = NavType.StringType },
                                    navArgument("docId") {
                                        type = NavType.StringType
                                        nullable = true
                                        defaultValue = null
                                    },
                                    navArgument("uri") {
                                        type = NavType.StringType
                                        nullable = true
                                        defaultValue = null
                                    }
                                )
                            ) { backStackEntry ->
                                val toolId = Uri.decode(backStackEntry.arguments?.getString("toolId").orEmpty())
                                val preselectedDocId = backStackEntry.arguments?.getString("docId")
                                val preselectedUri = backStackEntry.arguments?.getString("uri")
                                val operationVm: PdfOperationViewModel = viewModel(
                                    key = "operation_${toolId}_${preselectedUri.orEmpty()}",
                                    factory = PdfOperationViewModel.Factory(
                                        container = container,
                                        toolId = toolId,
                                        initialDocumentId = preselectedDocId,
                                        initialUriReference = preselectedUri
                                    )
                                )
                                PdfOperationScreen(
                                    viewModel = operationVm,
                                    workspaceDocuments = uiState.documents,
                                    onNavigateBack = { navController.popBackStack() },
                                    onOpenInViewer = { docId, uriRef ->
                                        navController.navigate(FolioRoutes.pdfViewer(docId, uriRef)) {
                                            launchSingleTop = true
                                        }
                                    },
                                    onShareDocument = workspaceViewModel::shareDocument,
                                    onOpenExternalDocument = workspaceViewModel::openExternalDocument
                                )
                            }

                            composable(
                                route = FolioRoutes.PDF_VIEWER_PATTERN,
                                arguments = listOf(
                                    navArgument("docId") {
                                        type = NavType.StringType
                                        nullable = true
                                    },
                                    navArgument("uri") {
                                        type = NavType.StringType
                                    }
                                )
                            ) { backStackEntry ->
                                val docId = backStackEntry.arguments?.getString("docId")
                                val uriRef = backStackEntry.arguments?.getString("uri").orEmpty()
                                val viewerVm: PdfViewerViewModel = viewModel(
                                    key = "pdf_viewer_$uriRef",
                                    factory = PdfViewerViewModel.Factory(
                                        container = container,
                                        documentId = docId,
                                        uriReference = uriRef
                                    )
                                )
                                PdfViewerScreen(
                                    viewModel = viewerVm,
                                    onNavigateBack = { navController.popBackStack() },
                                    onShareDocument = workspaceViewModel::shareDocument,
                                    onPickAnotherPdf = launchSinglePdfPicker,
                                    onRunOcrForCurrentDocument = { activeDocId, activeUri ->
                                        navController.navigate(
                                            FolioRoutes.operation(
                                                toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
                                                documentId = activeDocId,
                                                uriReference = activeUri
                                            )
                                        ) {
                                            launchSingleTop = true
                                        }
                                    }
                                )
                            }
                        }
                    }
                }

                // Universal Search Overlay
                AnimatedVisibility(
                    visible = uiState.isSearchActive,
                    enter = fadeIn(),
                    exit = fadeOut()
                ) {
                    val matchedTools = remember(uiState.searchQuery, uiState.allTools) {
                        workspaceViewModel.searchTools(uiState.searchQuery)
                    }
                    val matchedDocs = remember(uiState.searchQuery, uiState.documents) {
                        workspaceViewModel.searchDocuments(uiState.searchQuery)
                    }
                    UniversalSearchOverlay(
                        query = uiState.searchQuery,
                        matchedTools = matchedTools,
                        matchedDocuments = matchedDocs,
                        favoriteToolIds = uiState.favoriteToolIds,
                        compact = uiState.preferences.compactDensity,
                        onQueryChange = workspaceViewModel::updateSearchQuery,
                        onToolClick = { tool ->
                            workspaceViewModel.setSearchActive(false)
                            handleToolSelected(tool)
                        },
                        onToggleFavoriteTool = workspaceViewModel::toggleFavoriteTool,
                        onDocumentClick = workspaceViewModel::openDocument,
                        onToggleFavoriteDocument = workspaceViewModel::toggleFavoriteDocument,
                        onShareDocument = workspaceViewModel::shareDocument,
                        onRemoveDocument = workspaceViewModel::removeDocumentReference,
                        onClose = { workspaceViewModel.setSearchActive(false) }
                    )
                }

                // Tool Inspector Modal Sheet (for Viewer info or Planned future roadmap tools)
                uiState.inspectedTool?.let { inspected ->
                    ToolInspectorSheet(
                        tool = inspected,
                        isFavorite = inspected.id in uiState.favoriteToolIds,
                        savedSettings = uiState.inspectedToolSettings,
                        onToggleFavorite = { workspaceViewModel.toggleFavoriteTool(inspected.id) },
                        onSettingChanged = { key, value ->
                            workspaceViewModel.updateToolSetting(inspected.id, key, value)
                        },
                        onLaunchAvailableTool = {
                            workspaceViewModel.dismissToolInspector()
                            if (inspected.id == Phase1ToolCatalog.TOOL_PDF_VIEWER) {
                                launchSinglePdfPicker()
                            } else if (PdfOperationType.fromToolId(inspected.id) != null) {
                                navController.navigate(FolioRoutes.operation(inspected.id)) {
                                    launchSingleTop = true
                                }
                            }
                        },
                        onDismiss = workspaceViewModel::dismissToolInspector
                    )
                }
            }
        }
    }
}
