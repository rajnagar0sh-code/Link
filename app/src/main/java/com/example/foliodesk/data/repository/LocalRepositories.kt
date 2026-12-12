package com.example.foliodesk.data.repository

import com.example.foliodesk.core.shared.domain.model.ActivityType
import com.example.foliodesk.core.shared.domain.model.DocumentItem
import com.example.foliodesk.core.shared.domain.model.DocumentMetadata
import com.example.foliodesk.core.shared.domain.model.DocumentSource
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.model.ExecutionMode
import com.example.foliodesk.core.shared.domain.model.WorkflowDefinition
import com.example.foliodesk.core.shared.domain.model.WorkflowStatus
import com.example.foliodesk.core.shared.domain.model.WorkflowStep
import com.example.foliodesk.core.shared.domain.model.WorkspaceActivity
import com.example.foliodesk.core.shared.processing.ProcessingJob
import com.example.foliodesk.core.shared.processing.ProcessingProgress
import com.example.foliodesk.core.shared.processing.ProcessingState
import com.example.foliodesk.core.shared.repository.ActivityRepository
import com.example.foliodesk.core.shared.repository.DocumentRepository
import com.example.foliodesk.core.shared.repository.FavoriteToolRepository
import com.example.foliodesk.core.shared.repository.ProcessingJobRepository
import com.example.foliodesk.core.shared.repository.ToolSettingsRepository
import com.example.foliodesk.core.shared.repository.WorkflowRepository
import com.example.foliodesk.data.local.db.ActivityDao
import com.example.foliodesk.data.local.db.ActivityEntity
import com.example.foliodesk.data.local.db.DocumentDao
import com.example.foliodesk.data.local.db.DocumentEntity
import com.example.foliodesk.data.local.db.FavoriteToolDao
import com.example.foliodesk.data.local.db.FavoriteToolEntity
import com.example.foliodesk.data.local.db.ProcessingJobDao
import com.example.foliodesk.data.local.db.ProcessingJobEntity
import com.example.foliodesk.data.local.db.ToolSettingDao
import com.example.foliodesk.data.local.db.ToolSettingEntity
import com.example.foliodesk.data.local.db.WorkflowDao
import com.example.foliodesk.data.local.db.WorkflowEntity
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

class LocalDocumentRepository(
    private val dao: DocumentDao
) : DocumentRepository {

    override fun observeDocuments(): Flow<List<DocumentItem>> =
        dao.observeAll().map { list -> list.map { it.toDomain() } }

    override fun observeRecentDocuments(limit: Int): Flow<List<DocumentItem>> =
        dao.observeRecent(limit).map { list -> list.map { it.toDomain() } }

    override fun observeFavoriteDocuments(): Flow<List<DocumentItem>> =
        dao.observeFavorites().map { list -> list.map { it.toDomain() } }

    override suspend fun getById(id: String): DocumentItem? =
        dao.getById(id)?.toDomain()

    override suspend fun getByUri(uriReference: String): DocumentItem? =
        dao.getByUri(uriReference)?.toDomain()

    override suspend fun upsertDocument(item: DocumentItem) {
        dao.upsert(item.toEntity())
    }

    override suspend fun markOpened(id: String, openedAtEpochMs: Long, pageCount: Int?) {
        dao.markOpened(id, openedAtEpochMs, pageCount)
    }

    override suspend fun setFavorite(id: String, isFavorite: Boolean) {
        dao.setFavorite(id, isFavorite)
    }

    override suspend fun updateDocumentNameAndUri(
        id: String,
        newFileName: String,
        newUriReference: String,
        modifiedAtEpochMs: Long
    ) {
        dao.updateNameAndUri(
            id = id,
            fileName = newFileName,
            uriReference = newUriReference,
            modifiedAt = modifiedAtEpochMs
        )
    }

    override suspend fun removeDocumentReference(id: String) {
        dao.deleteById(id)
    }

    override suspend fun clearAllReferences() {
        dao.clearAll()
    }
}

class LocalFavoriteToolRepository(
    private val dao: FavoriteToolDao
) : FavoriteToolRepository {

    override fun observeFavoriteToolIds(): Flow<Set<String>> =
        dao.observeFavoriteToolIds().map { it.toSet() }

    override suspend fun toggleFavoriteTool(toolId: String) {
        if (dao.isFavorite(toolId)) {
            dao.delete(toolId)
        } else {
            dao.insert(FavoriteToolEntity(toolId = toolId, pinnedEpochMs = System.currentTimeMillis()))
        }
    }
}

class LocalToolSettingsRepository(
    private val dao: ToolSettingDao
) : ToolSettingsRepository {

    override fun observeSettingsForTool(toolId: String): Flow<Map<String, String>> =
        dao.observeForTool(toolId).map { list ->
            list.associate { it.settingKey to it.settingValue }
        }

    override suspend fun saveToolSetting(toolId: String, key: String, value: String) {
        dao.upsert(
            ToolSettingEntity(
                toolId = toolId,
                settingKey = key,
                settingValue = value,
                updatedEpochMs = System.currentTimeMillis()
            )
        )
    }
}

class LocalWorkflowRepository(
    private val dao: WorkflowDao
) : WorkflowRepository {

    override fun observeWorkflows(): Flow<List<WorkflowDefinition>> =
        dao.observeAll().map { list -> list.map { it.toDomain() } }

    override suspend fun saveWorkflow(workflow: WorkflowDefinition) {
        dao.upsert(workflow.toEntity())
    }

    override suspend fun deleteWorkflow(id: String) {
        dao.deleteById(id)
    }
}

class LocalProcessingJobRepository(
    private val dao: ProcessingJobDao
) : ProcessingJobRepository {

    override fun observeJobs(): Flow<List<ProcessingJob>> =
        dao.observeAll().map { list -> list.map { it.toDomain() } }

    override suspend fun getJob(jobId: String): ProcessingJob? =
        dao.getById(jobId)?.toDomain()

    override suspend fun upsertJob(job: ProcessingJob) {
        dao.upsert(job.toEntity())
    }

    override suspend fun clearTerminalJobs() {
        dao.clearTerminal()
    }
}

class LocalActivityRepository(
    private val dao: ActivityDao
) : ActivityRepository {

    override fun observeRecentActivity(limit: Int): Flow<List<WorkspaceActivity>> =
        dao.observeRecent(limit).map { list -> list.map { it.toDomain() } }

    override suspend fun recordActivity(activity: WorkspaceActivity) {
        dao.insert(activity.toEntity())
    }

    override suspend fun clearAllActivity() {
        dao.clearAll()
    }
}

private fun DocumentEntity.toDomain(): DocumentItem = DocumentItem(
    id = id,
    uriReference = uriReference,
    metadata = DocumentMetadata(
        fileName = fileName,
        sizeBytes = sizeBytes,
        mimeType = mimeType,
        type = runCatching { DocumentType.valueOf(documentType) }.getOrDefault(DocumentType.UNKNOWN),
        lastModifiedEpochMs = lastModifiedEpochMs,
        pageCount = pageCount
    ),
    source = runCatching { DocumentSource.valueOf(source) }.getOrDefault(DocumentSource.LOCAL_SAF),
    isFavorite = isFavorite,
    lastOpenedEpochMs = lastOpenedEpochMs,
    addedEpochMs = addedEpochMs,
    hasPersistedAccess = hasPersistedAccess
)

private fun DocumentItem.toEntity(): DocumentEntity = DocumentEntity(
    id = id,
    uriReference = uriReference,
    fileName = metadata.fileName,
    sizeBytes = metadata.sizeBytes,
    mimeType = metadata.mimeType,
    documentType = metadata.type.name,
    lastModifiedEpochMs = metadata.lastModifiedEpochMs,
    pageCount = metadata.pageCount,
    source = source.name,
    isFavorite = isFavorite,
    lastOpenedEpochMs = lastOpenedEpochMs,
    addedEpochMs = addedEpochMs,
    hasPersistedAccess = hasPersistedAccess
)

private fun WorkflowEntity.toDomain(): WorkflowDefinition {
    val steps = encodedStepToolIds
        .split('|')
        .filter { it.isNotBlank() }
        .mapIndexed { idx, toolId -> WorkflowStep(stepIndex = idx, toolId = toolId) }

    return WorkflowDefinition(
        id = id,
        name = name,
        description = description,
        steps = steps,
        status = runCatching { WorkflowStatus.valueOf(status) }.getOrDefault(WorkflowStatus.DRAFT),
        createdEpochMs = createdEpochMs,
        updatedEpochMs = updatedEpochMs
    )
}

private fun WorkflowDefinition.toEntity(): WorkflowEntity = WorkflowEntity(
    id = id,
    name = name,
    description = description,
    encodedStepToolIds = steps.sortedBy { it.stepIndex }.joinToString("|") { it.toolId },
    status = status.name,
    createdEpochMs = createdEpochMs,
    updatedEpochMs = updatedEpochMs
)

private fun ProcessingJobEntity.toDomain(): ProcessingJob = ProcessingJob(
    jobId = jobId,
    toolId = toolId,
    toolDisplayName = toolDisplayName,
    inputCount = inputCount,
    executionMode = runCatching { ExecutionMode.valueOf(executionMode) }.getOrDefault(ExecutionMode.LOCAL),
    state = runCatching { ProcessingState.valueOf(state) }.getOrDefault(ProcessingState.FAILED),
    progress = ProcessingProgress(
        fraction = progressFraction.coerceIn(0f, 1f),
        stageLabel = stageLabel
    ),
    createdEpochMs = createdEpochMs,
    updatedEpochMs = updatedEpochMs,
    outputUriReference = outputUriReference,
    errorMessage = errorMessage
)

private fun ProcessingJob.toEntity(): ProcessingJobEntity = ProcessingJobEntity(
    jobId = jobId,
    toolId = toolId,
    toolDisplayName = toolDisplayName,
    inputCount = inputCount,
    executionMode = executionMode.name,
    state = state.name,
    progressFraction = progress.fraction,
    stageLabel = progress.stageLabel,
    createdEpochMs = createdEpochMs,
    updatedEpochMs = updatedEpochMs,
    outputUriReference = outputUriReference,
    errorMessage = errorMessage
)

private fun ActivityEntity.toDomain(): WorkspaceActivity = WorkspaceActivity(
    id = id,
    type = runCatching { ActivityType.valueOf(type) }.getOrDefault(ActivityType.DOCUMENT_OPENED),
    title = title,
    detail = detail,
    timestampEpochMs = timestampEpochMs
)

private fun WorkspaceActivity.toEntity(): ActivityEntity = ActivityEntity(
    id = id,
    type = type.name,
    title = title,
    detail = detail,
    timestampEpochMs = timestampEpochMs
)
