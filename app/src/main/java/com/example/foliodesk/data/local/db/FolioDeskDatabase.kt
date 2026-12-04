package com.example.foliodesk.data.local.db

import android.content.Context
import androidx.room.Database
import androidx.room.Room
import androidx.room.RoomDatabase

@Database(
    entities = [
        DocumentEntity::class,
        FavoriteToolEntity::class,
        ToolSettingEntity::class,
        WorkflowEntity::class,
        ProcessingJobEntity::class,
        ActivityEntity::class
    ],
    version = 1,
    exportSchema = false
)
abstract class FolioDeskDatabase : RoomDatabase() {
    abstract fun documentDao(): DocumentDao
    abstract fun favoriteToolDao(): FavoriteToolDao
    abstract fun toolSettingDao(): ToolSettingDao
    abstract fun workflowDao(): WorkflowDao
    abstract fun processingJobDao(): ProcessingJobDao
    abstract fun activityDao(): ActivityDao

    companion object {
        private const val DB_NAME = "foliodesk_workspace.db"

        @Volatile
        private var instance: FolioDeskDatabase? = null

        fun getInstance(context: Context): FolioDeskDatabase {
            return instance ?: synchronized(this) {
                instance ?: Room.databaseBuilder(
                    context.applicationContext,
                    FolioDeskDatabase::class.java,
                    DB_NAME
                ).build().also { instance = it }
            }
        }
    }
}
