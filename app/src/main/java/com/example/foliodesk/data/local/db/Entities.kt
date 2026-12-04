package com.example.foliodesk.data.local.db

import androidx.room.Entity
import androidx.room.Index
import androidx.room.PrimaryKey

/**
 * Room entities persist metadata and persisted URI references ONLY.
 * Full binary PDF files are intentionally never stored inside the SQLite database.
 */
@Entity(
    tableName = "documents",
    indices = [Index(value = ["uriReference"], unique = true)]
)
data class DocumentEntity(
    @PrimaryKey val id: String,
    val uriReference: String,
    val fileName: String,
    val sizeBytes: Long,
    val mimeType: String,
    val documentType: String,
    val lastModifiedEpochMs: Long?,
    val pageCount: Int?,
    val source: String,
    val isFavorite: Boolean,
    val lastOpenedEpochMs: Long,
    val addedEpochMs: Long,
    val hasPersistedAccess: Boolean
)

@Entity(tableName = "favorite_tools")
data class FavoriteToolEntity(
    @PrimaryKey val toolId: String,
    val pinnedEpochMs: Long
)

@Entity(
    tableName = "tool_settings",
    primaryKeys = ["toolId", "settingKey"]
)
data class ToolSettingEntity(
    val toolId: String,
    val settingKey: String,
    val settingValue: String,
    val updatedEpochMs: Long
)

@Entity(tableName = "workflows")
data class WorkflowEntity(
    @PrimaryKey val id: String,
    val name: String,
    val description: String,
    /** Encoded sequence of toolIds separated by `|` for lightweight Phase 1 local persistence. */
    val encodedStepToolIds: String,
    val status: String,
    val createdEpochMs: Long,
    val updatedEpochMs: Long
)

@Entity(tableName = "processing_jobs")
data class ProcessingJobEntity(
    @PrimaryKey val jobId: String,
    val toolId: String,
    val toolDisplayName: String,
    val inputCount: Int,
    val executionMode: String,
    val state: String,
    val progressFraction: Float,
    val stageLabel: String,
    val createdEpochMs: Long,
    val updatedEpochMs: Long,
    val outputUriReference: String?,
    val errorMessage: String?
)

@Entity(tableName = "workspace_activity")
data class ActivityEntity(
    @PrimaryKey val id: String,
    val type: String,
    val title: String,
    val detail: String,
    val timestampEpochMs: Long
)
