package com.example.foliodesk.presentation.state

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.foliodesk.core.shared.backend.EnvironmentTier
import com.example.foliodesk.core.shared.domain.model.ActivityType
import com.example.foliodesk.core.shared.domain.model.AppThemeMode
import com.example.foliodesk.core.shared.domain.model.DocumentItem
import com.example.foliodesk.core.shared.domain.model.DocumentSortOrder
import com.example.foliodesk.core.shared.domain.model.DocumentSource
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.model.LibraryFilter
import com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode
import com.example.foliodesk.core.shared.domain.model.StorageOverview
import com.example.foliodesk.core.shared.domain.model.StorageUsageBreakdown
import com.example.foliodesk.core.shared.domain.model.ToolAvailability
import com.example.foliodesk.core.shared.domain.model.ToolCategory
import com.example.foliodesk.core.shared.domain.model.ToolDefinition
import com.example.foliodesk.core.shared.domain.model.ToolLayoutMode
import com.example.foliodesk.core.shared.domain.model.UserPreferences
import com.example.foliodesk.core.shared.domain.model.WorkflowDefinition
import com.example.foliodesk.core.shared.domain.model.WorkflowStatus
import com.example.foliodesk.core.shared.domain.model.WorkflowStep
import com.example.foliodesk.core.shared.domain.model.WorkspaceActivity
import com.example.foliodesk.core.shared.domain.validation.DocumentValidator
import com.example.foliodesk.core.shared.domain.validation.ValidationResult
import com.example.foliodesk.core.shared.domain.viewer.PdfFitMode
import com.example.foliodesk.core.shared.ocr.OcrModelDefinition
import com.example.foliodesk.core.shared.ocr.OcrModelDownloadResult
import com.example.foliodesk.core.shared.ocr.OcrModelInfo
import com.example.foliodesk.core.shared.ocr.OcrModelInstallState
import com.example.foliodesk.core.shared.processing.ProcessingJob
import com.example.foliodesk.di.WorkspaceContainer
import com.example.foliodesk.platform.android.DocumentImportResult
import com.example.foliodesk.presentation.brand.BrandIdentity
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import java.util.UUID

data class WorkspaceFeedback(
    val message: String,
    val isError: Boolean = false
)

sealed interface WorkspaceEvent {
    data class OpenPdfViewer(val documentId: String, val uriReference: String) : WorkspaceEvent
    data class ShareDocument(val document: DocumentItem) : WorkspaceEvent
    data class OpenExternalDocument(val document: DocumentItem) : WorkspaceEvent
}

data class WorkspaceUiState(
    val isLoading: Boolean = true,
    val preferences: UserPreferences = UserPreferences(),
    val categories: List<ToolCategory> = emptyList(),
    val allTools: List<ToolDefinition> = emptyList(),
    val selectedCategory: ToolCategory? = null,
    val favoriteToolIds: Set<String> = emptySet(),
    val searchQuery: String = "",
    val isSearchActive: Boolean = false,
    val documents: List<DocumentItem> = emptyList(),
    val libraryFilter: LibraryFilter = LibraryFilter.ALL,
    val librarySortOrder: DocumentSortOrder = DocumentSortOrder.RECENTLY_OPENED,
    val workflows: List<WorkflowDefinition> = emptyList(),
    val processingJobs: List<ProcessingJob> = emptyList(),
    val recentActivity: List<WorkspaceActivity> = emptyList(),
    val tempCacheBytes: Long = 0L,
    val storageBreakdown: StorageUsageBreakdown = StorageUsageBreakdown(),
    val ocrModels: List<OcrModelInfo> = emptyList(),
    val inspectedTool: ToolDefinition? = null,
    val inspectedToolSettings: Map<String, String> = emptyMap(),
    val feedback: WorkspaceFeedback? = null
) {
    val favoriteTools: List<ToolDefinition>
        get() = allTools
            .filter { it.id in favoriteToolIds }
            .sortedBy { it.availability != ToolAvailability.AVAILABLE }

    val filteredDirectoryTools: List<ToolDefinition>
        get() = (if (selectedCategory == null) allTools else allTools.filter { it.category == selectedCategory })
            .sortedBy { it.availability != ToolAvailability.AVAILABLE }

    val viewedDocuments: List<DocumentItem>
        get() = documents
            .filter { it.lastOpenedEpochMs > 0L }
            .sortedByDescending { it.lastOpenedEpochMs }

    val processedDocuments: List<DocumentItem>
        get() = documents
            .filter { it.source == DocumentSource.APP_EXPORT }
            .sortedByDescending { maxOf(it.lastOpenedEpochMs, it.addedEpochMs) }

    val recentActivityDocuments: List<DocumentItem>
        get() = documents
            .filter { it.lastOpenedEpochMs > 0L || it.source == DocumentSource.APP_EXPORT }
            .sortedByDescending { maxOf(it.lastOpenedEpochMs, it.addedEpochMs) }

    fun libraryCountFor(filter: LibraryFilter): Int = when (filter) {
        LibraryFilter.ALL -> documents.size
        LibraryFilter.RECENT -> recentActivityDocuments.size
        LibraryFilter.PROCESSED -> processedDocuments.size
        LibraryFilter.PDF -> documents.count { it.metadata.type == DocumentType.PDF }
        LibraryFilter.IMAGES -> documents.count { it.metadata.type == DocumentType.IMAGE }
        LibraryFilter.FAVORITES -> documents.count { it.isFavorite }
    }

    val filteredLibraryDocuments: List<DocumentItem>
        get() {
            val base = when (libraryFilter) {
                LibraryFilter.ALL -> documents
                LibraryFilter.RECENT -> recentActivityDocuments
                LibraryFilter.PROCESSED -> processedDocuments
                LibraryFilter.PDF -> documents.filter { it.metadata.type == DocumentType.PDF }
                LibraryFilter.IMAGES -> documents.filter { it.metadata.type == DocumentType.IMAGE }
                LibraryFilter.FAVORITES -> documents.filter { it.isFavorite }
            }
            return when (librarySortOrder) {
                DocumentSortOrder.RECENTLY_OPENED -> base.sortedByDescending { maxOf(it.lastOpenedEpochMs, it.addedEpochMs) }
                DocumentSortOrder.NAME_ASC -> base.sortedBy { it.metadata.fileName.lowercase() }
                DocumentSortOrder.SIZE_DESC -> base.sortedByDescending { it.metadata.sizeBytes }
            }
        }

    val storageOverview: StorageOverview
        get() = StorageOverview(
            indexedDocumentCount = documents.size,
            pdfCount = documents.count { it.metadata.type == DocumentType.PDF },
            imageCount = documents.count { it.metadata.type == DocumentType.IMAGE },
            totalIndexedBytes = documents.sumOf { it.metadata.sizeBytes },
            tempCacheBytes = tempCacheBytes
        )

    val installedOcrModelCount: Int
        get() = ocrModels.count { it.state == OcrModelInstallState.INSTALLED }

    val activeBackendTier: EnvironmentTier
        get() = EnvironmentTier.fromId(preferences.backendEnvironmentId)
}

@OptIn(ExperimentalCoroutinesApi::class)
class WorkspaceViewModel(
    private val container: WorkspaceContainer
) : ViewModel() {

    private val selectedCategoryFlow = MutableStateFlow<ToolCategory?>(null)
    private val searchQueryFlow = MutableStateFlow("")
    private val isSearchActiveFlow = MutableStateFlow(false)
    private val libraryFilterFlow = MutableStateFlow(LibraryFilter.ALL)
    private val librarySortOrderFlow = MutableStateFlow(DocumentSortOrder.RECENTLY_OPENED)
    private val storageBreakdownFlow = MutableStateFlow(StorageUsageBreakdown())
    private val inspectedToolIdFlow = MutableStateFlow<String?>(null)
    private val feedbackFlow = MutableStateFlow<WorkspaceFeedback?>(null)

    private val _events = MutableSharedFlow<WorkspaceEvent>(extraBufferCapacity = 4)
    val events: SharedFlow<WorkspaceEvent> = _events.asSharedFlow()

    private val inspectedToolSettingsFlow = inspectedToolIdFlow.flatMapLatest { toolId ->
        if (toolId == null) flowOf(emptyMap())
        else container.toolSettingsRepository.observeSettingsForTool(toolId)
    }

    private val dataGroupFlow = combine(
        container.preferencesRepository.observePreferences(),
        container.documentRepository.observeDocuments(),
        container.favoriteToolRepository.observeFavoriteToolIds(),
        container.workflowRepository.observeWorkflows(),
        container.processingJobRepository.observeJobs()
    ) { prefs, docs, favTools, workflows, jobs ->
        DataSnapshot(prefs, docs, favTools, workflows, jobs)
    }

    private val uiControlGroupFlow = combine(
        selectedCategoryFlow,
        searchQueryFlow,
        isSearchActiveFlow,
        libraryFilterFlow,
        librarySortOrderFlow
    ) { category, query, searchActive, libraryFilter, sortOrder ->
        UiControlSnapshot(category, query, searchActive, libraryFilter, sortOrder)
    }

    private val systemGroupFlow = combine(
        container.activityRepository.observeRecentActivity(limit = 12),
        storageBreakdownFlow,
        container.ocrModelManager.observeModels()
    ) { activities, breakdown, ocrModels ->
        SystemSnapshot(activities, breakdown, ocrModels)
    }

    val uiState: StateFlow<WorkspaceUiState> = combine(
        dataGroupFlow,
        uiControlGroupFlow,
        systemGroupFlow,
        combine(inspectedToolIdFlow, inspectedToolSettingsFlow, feedbackFlow) { toolId, settings, fb ->
            Triple(toolId, settings, fb)
        }
    ) { data, controls, sys, inspector ->
        val (inspectedId, toolSettings, feedback) = inspector
        val allTools = container.toolRegistry.getAll()
        WorkspaceUiState(
            isLoading = false,
            preferences = data.preferences,
            categories = container.toolRegistry.getCategories(),
            allTools = allTools,
            selectedCategory = controls.selectedCategory,
            favoriteToolIds = data.favoriteToolIds,
            searchQuery = controls.searchQuery,
            isSearchActive = controls.isSearchActive,
            documents = data.documents,
            libraryFilter = controls.libraryFilter,
            librarySortOrder = controls.librarySortOrder,
            workflows = data.workflows,
            processingJobs = data.jobs,
            recentActivity = sys.activities,
            tempCacheBytes = sys.storageBreakdown.tempCacheBytes,
            storageBreakdown = sys.storageBreakdown,
            ocrModels = sys.ocrModels,
            inspectedTool = inspectedId?.let { container.toolRegistry.getById(it) },
            inspectedToolSettings = toolSettings,
            feedback = feedback
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5_000),
        initialValue = WorkspaceUiState(
            isLoading = true,
            categories = container.toolRegistry.getCategories(),
            allTools = container.toolRegistry.getAll()
        )
    )

    init {
        refreshStorageBreakdown()
        refreshOcrModels()
    }

    fun searchTools(query: String): List<ToolDefinition> =
        container.toolRegistry.search(query)

    fun searchDocuments(query: String): List<DocumentItem> {
        val trimmed = query.trim().lowercase()
        val docs = uiState.value.documents
        if (trimmed.isEmpty()) return docs.take(5)
        return docs.filter {
            it.metadata.fileName.lowercase().contains(trimmed) ||
                it.metadata.type.displayLabel.lowercase().contains(trimmed)
        }
    }

    fun setSearchActive(active: Boolean) {
        isSearchActiveFlow.value = active
        if (!active) searchQueryFlow.value = ""
    }

    fun updateSearchQuery(query: String) {
        searchQueryFlow.value = query
    }

    fun selectCategory(category: ToolCategory?) {
        selectedCategoryFlow.value = if (selectedCategoryFlow.value == category) null else category
    }

    fun setLibraryFilter(filter: LibraryFilter) {
        libraryFilterFlow.value = filter
    }

    fun setLibrarySortOrder(order: DocumentSortOrder) {
        librarySortOrderFlow.value = order
    }

    fun openToolInspector(toolId: String) {
        inspectedToolIdFlow.value = toolId
        val tool = container.toolRegistry.getById(toolId)
        if (tool != null) {
            recordActivity(
                type = ActivityType.TOOL_INSPECTED,
                title = tool.displayName,
                detail = "${tool.category.displayName} · ${tool.availability.label}"
            )
        }
    }

    fun dismissToolInspector() {
        inspectedToolIdFlow.value = null
    }

    fun toggleFavoriteTool(toolId: String) {
        viewModelScope.launch {
            container.favoriteToolRepository.toggleFavoriteTool(toolId)
        }
    }

    fun updateToolSetting(toolId: String, key: String, value: String) {
        viewModelScope.launch {
            container.toolSettingsRepository.saveToolSetting(toolId, key, value)
        }
    }

    fun importAndOptionallyOpen(
        uris: List<Uri>,
        source: DocumentSource,
        openFirstIfPdf: Boolean = false,
        requireValidPdf: Boolean = false
    ) {
        if (uris.isEmpty()) return
        viewModelScope.launch {
            var importedCount = 0
            var firstError: String? = null
            var firstPdfToOpen: DocumentItem? = null

            for (uri in uris) {
                when (val result = container.documentAccessManager.inspectAndBuildDocument(uri, source, requireValidPdf)) {
                    is DocumentImportResult.Imported -> {
                        val existing = container.documentRepository.getByUri(result.document.uriReference)
                        val merged = if (existing != null) {
                            result.document.copy(
                                id = existing.id,
                                isFavorite = existing.isFavorite,
                                addedEpochMs = existing.addedEpochMs,
                                lastOpenedEpochMs = existing.lastOpenedEpochMs,
                                metadata = result.document.metadata.copy(
                                    pageCount = existing.metadata.pageCount
                                )
                            )
                        } else {
                            if (openFirstIfPdf && firstPdfToOpen == null && result.document.metadata.type == DocumentType.PDF) {
                                result.document
                            } else {
                                result.document.copy(lastOpenedEpochMs = 0L)
                            }
                        }
                        container.documentRepository.upsertDocument(merged)
                        importedCount++
                        if (firstPdfToOpen == null && merged.metadata.type == DocumentType.PDF) {
                            firstPdfToOpen = merged
                        }
                    }

                    is DocumentImportResult.Rejected -> {
                        if (firstError == null) firstError = result.reason
                    }
                }
            }

            if (importedCount > 0) {
                recordActivity(
                    type = ActivityType.DOCUMENT_IMPORTED,
                    title = if (importedCount == 1) "Added 1 document" else "Added $importedCount documents",
                    detail = if (source == DocumentSource.PHOTO_PICKER) "Photo Library" else "Device Storage"
                )
            }

            if (firstError != null && importedCount == 0) {
                showFeedback(firstError, isError = true)
            } else if (firstError != null) {
                showFeedback("Added $importedCount file(s). Some items skipped: $firstError", isError = true)
            } else if (importedCount > 0 && !openFirstIfPdf) {
                showFeedback(
                    if (importedCount == 1) "Added document to workspace" else "Added $importedCount files to workspace",
                    isError = false
                )
            }

            if (openFirstIfPdf && firstPdfToOpen != null) {
                openDocument(firstPdfToOpen)
            }
            refreshStorageBreakdown()
        }
    }

    fun openDocument(document: DocumentItem) {
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            if (document.metadata.type != DocumentType.PDF) {
                container.documentRepository.markOpened(document.id, now, document.metadata.pageCount)
                recordActivity(
                    type = ActivityType.DOCUMENT_OPENED,
                    title = document.metadata.fileName,
                    detail = "Opened ${document.metadata.type.displayLabel} file"
                )
                _events.tryEmit(WorkspaceEvent.OpenExternalDocument(document))
                return@launch
            }
            container.documentRepository.markOpened(document.id, now, document.metadata.pageCount)
            recordActivity(
                type = ActivityType.DOCUMENT_OPENED,
                title = document.metadata.fileName,
                detail = "Opened in local PDF viewer"
            )
            _events.tryEmit(WorkspaceEvent.OpenPdfViewer(document.id, document.uriReference))
        }
    }

    fun openExternalDocument(document: DocumentItem) {
        _events.tryEmit(WorkspaceEvent.OpenExternalDocument(document))
    }

    fun updateDocumentPageCount(documentId: String, pageCount: Int) {
        viewModelScope.launch {
            container.documentRepository.markOpened(documentId, System.currentTimeMillis(), pageCount)
        }
    }

    fun toggleFavoriteDocument(document: DocumentItem) {
        viewModelScope.launch {
            container.documentRepository.setFavorite(document.id, !document.isFavorite)
        }
    }

    fun removeDocumentReference(document: DocumentItem) {
        viewModelScope.launch {
            container.documentRepository.removeDocumentReference(document.id)
            refreshStorageBreakdown()
            showFeedback("Removed reference from Library. Your original file was not deleted.", isError = false)
        }
    }

    fun shareDocument(document: DocumentItem) {
        recordActivity(
            type = ActivityType.DOCUMENT_SHARED,
            title = document.metadata.fileName,
            detail = "Shared"
        )
        _events.tryEmit(WorkspaceEvent.ShareDocument(document))
    }

    fun saveWorkflowBlueprint(name: String, description: String, stepToolIds: List<String>) {
        viewModelScope.launch {
            val now = System.currentTimeMillis()
            val candidate = WorkflowDefinition(
                id = UUID.randomUUID().toString(),
                name = name.trim(),
                description = description.trim().ifBlank { "Custom multi-step document tool sequence." },
                steps = stepToolIds.mapIndexed { idx, toolId -> WorkflowStep(idx, toolId) },
                status = WorkflowStatus.READY,
                createdEpochMs = now,
                updatedEpochMs = now
            )

            when (val validation = DocumentValidator.validateWorkflow(candidate, container.toolRegistry)) {
                is ValidationResult.Invalid -> {
                    showFeedback(validation.message, isError = true)
                }

                ValidationResult.Valid -> {
                    container.workflowRepository.saveWorkflow(candidate)
                    recordActivity(
                        type = ActivityType.WORKFLOW_SAVED,
                        title = candidate.name,
                        detail = "${candidate.steps.size} step(s) saved"
                    )
                    showFeedback("Saved workflow blueprint '${candidate.name}'.", isError = false)
                }
            }
        }
    }

    fun deleteWorkflow(workflowId: String) {
        viewModelScope.launch {
            container.workflowRepository.deleteWorkflow(workflowId)
            showFeedback("Deleted workflow blueprint.", isError = false)
        }
    }

    fun clearCompletedJobs() {
        viewModelScope.launch {
            container.processingJobRepository.clearTerminalJobs()
            refreshStorageBreakdown()
            showFeedback("Cleared completed job history.", isError = false)
        }
    }

    fun clearRecentActivity() {
        viewModelScope.launch {
            container.activityRepository.clearAllActivity()
            refreshStorageBreakdown()
            showFeedback("Cleared recent workspace activity.", isError = false)
        }
    }

    fun clearLibraryReferences() {
        viewModelScope.launch {
            container.documentRepository.clearAllReferences()
            refreshStorageBreakdown()
            showFeedback("Cleared Library references. Original files on your device were not deleted.", isError = false)
        }
    }

    fun updateThemeMode(mode: AppThemeMode) {
        viewModelScope.launch {
            container.preferencesRepository.updateThemeMode(mode)
        }
    }

    fun updateCompactDensity(compact: Boolean) {
        viewModelScope.launch {
            container.preferencesRepository.updateCompactDensity(compact)
        }
    }

    fun updateBackendEnvironment(tier: EnvironmentTier) {
        viewModelScope.launch {
            container.preferencesRepository.updateBackendEnvironment(tier.id)
        }
    }

    fun updateToolLayoutMode(layoutMode: ToolLayoutMode) {
        viewModelScope.launch {
            container.preferencesRepository.updateToolLayoutMode(layoutMode)
        }
    }

    fun updatePdfPageLayoutMode(layoutMode: PdfPageLayoutMode) {
        viewModelScope.launch {
            container.preferencesRepository.updatePdfPageLayoutMode(layoutMode)
        }
    }

    fun updateDefaultPdfFitMode(fitMode: PdfFitMode) {
        viewModelScope.launch {
            container.preferencesRepository.updateDefaultPdfFitMode(fitMode)
        }
    }

    fun acknowledgePrivacyPolicy(
        policyVersion: String = BrandIdentity.PRIVACY_POLICY_VERSION,
        timestampEpochMs: Long = System.currentTimeMillis()
    ) {
        viewModelScope.launch {
            container.preferencesRepository.acknowledgePrivacyPolicy(
                policyVersion = policyVersion,
                acknowledgedEpochMs = timestampEpochMs
            )
        }
    }

    fun resetSettingsToDefaults() {
        viewModelScope.launch {
            container.preferencesRepository.resetToDefaults(preservePrivacyAcknowledgement = true)
            showFeedback("Settings restored to defaults. Your documents, OCR packs, and workflows were kept.", isError = false)
        }
    }

    fun cleanTemporaryCache() {
        viewModelScope.launch {
            val reclaimed = container.documentAccessManager.cleanTempCache()
            refreshStorageBreakdown()
            recordActivity(
                type = ActivityType.CACHE_CLEANED,
                title = "Temporary cache cleaned",
                detail = if (reclaimed > 0L) "Reclaimed $reclaimed bytes" else "Cache already clean"
            )
            showFeedback(
                if (reclaimed > 0L) "Cleaned temporary cache successfully." else "Temporary workspace cache is already clean.",
                isError = false
            )
        }
    }

    fun refreshStorageBreakdown() {
        viewModelScope.launch {
            storageBreakdownFlow.value = container.documentAccessManager.measureStorageBreakdown()
        }
    }

    fun refreshOcrModels() {
        viewModelScope.launch {
            container.ocrModelManager.refreshModelStates()
            refreshStorageBreakdown()
        }
    }

    fun isOcrModelInUse(modelCode: String): Boolean = container.ocrModelManager.isModelInUse(modelCode)

    fun downloadOcrModel(model: OcrModelDefinition) {
        viewModelScope.launch {
            when (val result = container.ocrModelManager.downloadModel(model)) {
                is OcrModelDownloadResult.Success -> {
                    refreshStorageBreakdown()
                    showFeedback("Downloaded ${model.displayName} OCR pack.", isError = false)
                }

                is OcrModelDownloadResult.Cancelled -> {
                    refreshStorageBreakdown()
                    showFeedback("Cancelled download of ${model.displayName}.", isError = false)
                }

                is OcrModelDownloadResult.Failure -> {
                    refreshStorageBreakdown()
                    showFeedback(result.message, isError = true)
                }
            }
        }
    }

    fun cancelOcrModelDownload(modelCode: String) {
        container.ocrModelManager.cancelDownload(modelCode)
    }

    fun deleteOcrModel(model: OcrModelDefinition) {
        viewModelScope.launch {
            if (container.ocrModelManager.isModelInUse(model.code)) {
                showFeedback(
                    "${model.displayName} is currently in use by an active OCR job and cannot be removed right now.",
                    isError = true
                )
                return@launch
            }
            val deleted = container.ocrModelManager.deleteModel(model)
            refreshStorageBreakdown()
            if (deleted) {
                showFeedback("Removed ${model.displayName} OCR pack from device storage.", isError = false)
            } else {
                showFeedback("Could not remove ${model.displayName}. It may currently be in use.", isError = true)
            }
        }
    }

    fun dismissFeedback() {
        feedbackFlow.value = null
    }

    private fun showFeedback(message: String, isError: Boolean) {
        feedbackFlow.value = WorkspaceFeedback(message = message, isError = isError)
    }

    private fun recordActivity(type: ActivityType, title: String, detail: String) {
        viewModelScope.launch {
            container.activityRepository.recordActivity(
                WorkspaceActivity(
                    id = UUID.randomUUID().toString(),
                    type = type,
                    title = title,
                    detail = detail,
                    timestampEpochMs = System.currentTimeMillis()
                )
            )
        }
    }

    private data class DataSnapshot(
        val preferences: UserPreferences,
        val documents: List<DocumentItem>,
        val favoriteToolIds: Set<String>,
        val workflows: List<WorkflowDefinition>,
        val jobs: List<ProcessingJob>
    )

    private data class UiControlSnapshot(
        val selectedCategory: ToolCategory?,
        val searchQuery: String,
        val isSearchActive: Boolean,
        val libraryFilter: LibraryFilter,
        val librarySortOrder: DocumentSortOrder
    )

    private data class SystemSnapshot(
        val activities: List<WorkspaceActivity>,
        val storageBreakdown: StorageUsageBreakdown,
        val ocrModels: List<OcrModelInfo>
    )

    class Factory(private val container: WorkspaceContainer) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return WorkspaceViewModel(container) as T
        }
    }
}
