package com.example.foliodesk.core.shared.repository

import com.example.foliodesk.core.shared.domain.model.DocumentItem
import com.example.foliodesk.core.shared.domain.model.UserPreferences
import com.example.foliodesk.core.shared.domain.model.WorkflowDefinition
import com.example.foliodesk.core.shared.domain.model.WorkspaceActivity
import com.example.foliodesk.core.shared.processing.ProcessingJob
import kotlinx.coroutines.flow.Flow

/**
 * Pure Kotlin repository, storage provider, and privacy-conscious logging abstractions.
 * Enables seamless addition of remote sync decorators or alternative platform implementations
 * without modifying Presentation or Domain layers.
 */
interface DocumentRepository {
    fun observeDocuments(): Flow<List<DocumentItem>>
    fun observeRecentDocuments(limit: Int = 10): Flow<List<DocumentItem>>
    fun observeFavoriteDocuments(): Flow<List<DocumentItem>>
    suspend fun getById(id: String): DocumentItem?
    suspend fun getByUri(uriReference: String): DocumentItem?
    suspend fun upsertDocument(item: DocumentItem)
    suspend fun markOpened(id: String, openedAtEpochMs: Long, pageCount: Int? = null)
    suspend fun setFavorite(id: String, isFavorite: Boolean)
    suspend fun updateDocumentNameAndUri(
        id: String,
        newFileName: String,
        newUriReference: String,
        modifiedAtEpochMs: Long
    )
    suspend fun removeDocumentReference(id: String)
    suspend fun clearAllReferences()
}

interface FavoriteToolRepository {
    fun observeFavoriteToolIds(): Flow<Set<String>>
    suspend fun toggleFavoriteTool(toolId: String)
}

interface ToolSettingsRepository {
    fun observeSettingsForTool(toolId: String): Flow<Map<String, String>>
    suspend fun saveToolSetting(toolId: String, key: String, value: String)
}

interface WorkflowRepository {
    fun observeWorkflows(): Flow<List<WorkflowDefinition>>
    suspend fun saveWorkflow(workflow: WorkflowDefinition)
    suspend fun deleteWorkflow(id: String)
}

interface ProcessingJobRepository {
    fun observeJobs(): Flow<List<ProcessingJob>>
    suspend fun getJob(jobId: String): ProcessingJob?
    suspend fun upsertJob(job: ProcessingJob)
    suspend fun clearTerminalJobs()
}

interface ActivityRepository {
    fun observeRecentActivity(limit: Int = 15): Flow<List<WorkspaceActivity>>
    suspend fun recordActivity(activity: WorkspaceActivity)
    suspend fun clearAllActivity()
}

interface PreferencesRepository {
    fun observePreferences(): Flow<UserPreferences>
    suspend fun updateThemeMode(themeMode: com.example.foliodesk.core.shared.domain.model.AppThemeMode)
    suspend fun updateCompactDensity(compact: Boolean)
    suspend fun updateBackendEnvironment(environmentId: String)
    suspend fun updateToolLayoutMode(layoutMode: com.example.foliodesk.core.shared.domain.model.ToolLayoutMode)
    suspend fun updatePdfPageLayoutMode(layoutMode: com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode)
    suspend fun updateDefaultPdfFitMode(fitMode: com.example.foliodesk.core.shared.domain.viewer.PdfFitMode)
    suspend fun acknowledgePrivacyPolicy(policyVersion: String, acknowledgedEpochMs: Long)
    suspend fun resetToDefaults(preservePrivacyAcknowledgement: Boolean = true)
}

/**
 * Platform-abstracted file storage provider contract (SAF on Android, UIDocumentPicker on iOS,
 * native file dialogs on desktop, File System Access API on Web).
 */
interface FileStorageProvider {
    val providerId: String
    suspend fun measureTempCacheBytes(): Long
    suspend fun cleanTempCache(): Long
}

/**
 * Privacy-conscious logging contract.
 * Implementations MUST redact raw URIs/paths and NEVER log document contents.
 */
interface DiagnosticLogger {
    fun info(tag: String, message: String)
    fun warn(tag: String, message: String)
    fun error(tag: String, message: String)
}
