package com.example.foliodesk.data.local.db

import androidx.room.Dao
import androidx.room.Insert
import androidx.room.OnConflictStrategy
import androidx.room.Query
import kotlinx.coroutines.flow.Flow

@Dao
interface DocumentDao {
    @Query("SELECT * FROM documents ORDER BY lastOpenedEpochMs DESC, addedEpochMs DESC")
    fun observeAll(): Flow<List<DocumentEntity>>

    @Query("SELECT * FROM documents ORDER BY lastOpenedEpochMs DESC, addedEpochMs DESC LIMIT :limit")
    fun observeRecent(limit: Int): Flow<List<DocumentEntity>>

    @Query("SELECT * FROM documents WHERE isFavorite = 1 ORDER BY lastOpenedEpochMs DESC, addedEpochMs DESC")
    fun observeFavorites(): Flow<List<DocumentEntity>>

    @Query("SELECT * FROM documents WHERE id = :id LIMIT 1")
    suspend fun getById(id: String): DocumentEntity?

    @Query("SELECT * FROM documents WHERE uriReference = :uriReference LIMIT 1")
    suspend fun getByUri(uriReference: String): DocumentEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: DocumentEntity)

    @Query(
        "UPDATE documents SET lastOpenedEpochMs = :openedAt, pageCount = COALESCE(:pageCount, pageCount) WHERE id = :id"
    )
    suspend fun markOpened(id: String, openedAt: Long, pageCount: Int?)

    @Query("UPDATE documents SET isFavorite = :isFavorite WHERE id = :id")
    suspend fun setFavorite(id: String, isFavorite: Boolean)

    @Query(
        "UPDATE documents SET fileName = :fileName, uriReference = :uriReference, lastModifiedEpochMs = :modifiedAt WHERE id = :id"
    )
    suspend fun updateNameAndUri(id: String, fileName: String, uriReference: String, modifiedAt: Long)

    @Query("DELETE FROM documents WHERE id = :id")
    suspend fun deleteById(id: String)

    @Query("DELETE FROM documents")
    suspend fun clearAll()
}

@Dao
interface FavoriteToolDao {
    @Query("SELECT toolId FROM favorite_tools ORDER BY pinnedEpochMs ASC")
    fun observeFavoriteToolIds(): Flow<List<String>>

    @Query("SELECT EXISTS(SELECT 1 FROM favorite_tools WHERE toolId = :toolId)")
    suspend fun isFavorite(toolId: String): Boolean

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: FavoriteToolEntity)

    @Query("DELETE FROM favorite_tools WHERE toolId = :toolId")
    suspend fun delete(toolId: String)
}

@Dao
interface ToolSettingDao {
    @Query("SELECT * FROM tool_settings WHERE toolId = :toolId")
    fun observeForTool(toolId: String): Flow<List<ToolSettingEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ToolSettingEntity)
}

@Dao
interface WorkflowDao {
    @Query("SELECT * FROM workflows ORDER BY updatedEpochMs DESC")
    fun observeAll(): Flow<List<WorkflowEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: WorkflowEntity)

    @Query("DELETE FROM workflows WHERE id = :id")
    suspend fun deleteById(id: String)
}

@Dao
interface ProcessingJobDao {
    @Query("SELECT * FROM processing_jobs ORDER BY updatedEpochMs DESC LIMIT 50")
    fun observeAll(): Flow<List<ProcessingJobEntity>>

    @Query("SELECT * FROM processing_jobs WHERE jobId = :jobId LIMIT 1")
    suspend fun getById(jobId: String): ProcessingJobEntity?

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun upsert(entity: ProcessingJobEntity)

    @Query("DELETE FROM processing_jobs WHERE state IN ('COMPLETED', 'FAILED', 'CANCELLED')")
    suspend fun clearTerminal()
}

@Dao
interface ActivityDao {
    @Query("SELECT * FROM workspace_activity ORDER BY timestampEpochMs DESC LIMIT :limit")
    fun observeRecent(limit: Int): Flow<List<ActivityEntity>>

    @Insert(onConflict = OnConflictStrategy.REPLACE)
    suspend fun insert(entity: ActivityEntity)

    @Query("DELETE FROM workspace_activity")
    suspend fun clearAll()
}
