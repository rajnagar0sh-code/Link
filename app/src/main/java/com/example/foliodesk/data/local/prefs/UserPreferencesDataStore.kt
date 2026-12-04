package com.example.foliodesk.data.local.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.example.foliodesk.core.shared.domain.model.AppThemeMode
import com.example.foliodesk.core.shared.domain.model.ExecutionMode
import com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode
import com.example.foliodesk.core.shared.domain.model.ToolLayoutMode
import com.example.foliodesk.core.shared.domain.model.UserPreferences
import com.example.foliodesk.core.shared.repository.PreferencesRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private val Context.workspaceDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "foliodesk_user_preferences"
)

class DataStorePreferencesRepository(
    private val context: Context
) : PreferencesRepository {

    private object Keys {
        val THEME_MODE = stringPreferencesKey("theme_mode")
        val COMPACT_DENSITY = booleanPreferencesKey("compact_density")
        val PREFERRED_EXECUTION = stringPreferencesKey("preferred_execution_mode")
        val BACKEND_ENV = stringPreferencesKey("backend_environment_id")
        val TOOL_LAYOUT_MODE = stringPreferencesKey("tool_layout_mode")
        val PDF_PAGE_LAYOUT_MODE = stringPreferencesKey("pdf_page_layout_mode")
    }

    override fun observePreferences(): Flow<UserPreferences> =
        context.workspaceDataStore.data.map { prefs ->
            val theme = runCatching {
                AppThemeMode.valueOf(prefs[Keys.THEME_MODE] ?: AppThemeMode.SYSTEM.name)
            }.getOrDefault(AppThemeMode.SYSTEM)
            val execMode = runCatching {
                ExecutionMode.valueOf(prefs[Keys.PREFERRED_EXECUTION] ?: ExecutionMode.LOCAL.name)
            }.getOrDefault(ExecutionMode.LOCAL)
            val layoutMode = runCatching {
                ToolLayoutMode.valueOf(prefs[Keys.TOOL_LAYOUT_MODE] ?: ToolLayoutMode.LIST.name)
            }.getOrDefault(ToolLayoutMode.LIST)
            val pdfLayoutMode = runCatching {
                PdfPageLayoutMode.valueOf(
                    prefs[Keys.PDF_PAGE_LAYOUT_MODE] ?: PdfPageLayoutMode.CONTINUOUS_VERTICAL.name
                )
            }.getOrDefault(PdfPageLayoutMode.CONTINUOUS_VERTICAL)

            UserPreferences(
                themeMode = theme,
                compactDensity = prefs[Keys.COMPACT_DENSITY] ?: false,
                preferredExecutionMode = execMode,
                backendEnvironmentId = prefs[Keys.BACKEND_ENV] ?: "development",
                toolLayoutMode = layoutMode,
                pdfPageLayoutMode = pdfLayoutMode
            )
        }

    override suspend fun updateThemeMode(themeMode: AppThemeMode) {
        context.workspaceDataStore.edit { prefs ->
            prefs[Keys.THEME_MODE] = themeMode.name
        }
    }

    override suspend fun updateCompactDensity(compact: Boolean) {
        context.workspaceDataStore.edit { prefs ->
            prefs[Keys.COMPACT_DENSITY] = compact
        }
    }

    override suspend fun updateBackendEnvironment(environmentId: String) {
        context.workspaceDataStore.edit { prefs ->
            prefs[Keys.BACKEND_ENV] = environmentId
        }
    }

    override suspend fun updateToolLayoutMode(layoutMode: ToolLayoutMode) {
        context.workspaceDataStore.edit { prefs ->
            prefs[Keys.TOOL_LAYOUT_MODE] = layoutMode.name
        }
    }

    override suspend fun updatePdfPageLayoutMode(layoutMode: PdfPageLayoutMode) {
        context.workspaceDataStore.edit { prefs ->
            prefs[Keys.PDF_PAGE_LAYOUT_MODE] = layoutMode.name
        }
    }
}
