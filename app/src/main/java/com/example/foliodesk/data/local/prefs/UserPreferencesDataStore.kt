package com.example.foliodesk.data.local.prefs

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.longPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStoreFile
import com.example.foliodesk.core.shared.domain.model.AppThemeMode
import com.example.foliodesk.core.shared.domain.model.ExecutionMode
import com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode
import com.example.foliodesk.core.shared.domain.model.ToolLayoutMode
import com.example.foliodesk.core.shared.domain.model.UserPreferences
import com.example.foliodesk.core.shared.domain.viewer.PdfFitMode
import com.example.foliodesk.core.shared.repository.PreferencesRepository
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.map

private object WorkspaceDataStoreRegistry {
    private val lock = Any()
    private val storesByCanonicalPath = LinkedHashMap<String, DataStore<Preferences>>()

    fun getOrCreate(context: Context): DataStore<Preferences> {
        val appContext = context.applicationContext ?: context
        val targetFile = appContext.preferencesDataStoreFile("foliodesk_user_preferences")
        val key = runCatching { targetFile.canonicalPath }.getOrDefault(targetFile.absolutePath)
        synchronized(lock) {
            return storesByCanonicalPath.getOrPut(key) {
                PreferenceDataStoreFactory.create(
                    produceFile = { targetFile }
                )
            }
        }
    }
}

private val Context.workspaceDataStore: DataStore<Preferences>
    get() = WorkspaceDataStoreRegistry.getOrCreate(this)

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
        val DEFAULT_PDF_FIT_MODE = stringPreferencesKey("default_pdf_fit_mode")
        val ACKNOWLEDGED_PRIVACY_POLICY_VERSION = stringPreferencesKey("acknowledged_privacy_policy_version")
        val PRIVACY_ACKNOWLEDGED_EPOCH_MS = longPreferencesKey("privacy_acknowledged_epoch_ms")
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
            val fitMode = runCatching {
                val raw = prefs[Keys.DEFAULT_PDF_FIT_MODE] ?: PdfFitMode.FIT_PAGE.name
                val parsed = PdfFitMode.valueOf(raw)
                if (parsed == PdfFitMode.FIT_WIDTH) PdfFitMode.FIT_WIDTH else PdfFitMode.FIT_PAGE
            }.getOrDefault(PdfFitMode.FIT_PAGE)

            UserPreferences(
                themeMode = theme,
                compactDensity = prefs[Keys.COMPACT_DENSITY] ?: false,
                preferredExecutionMode = execMode,
                backendEnvironmentId = prefs[Keys.BACKEND_ENV] ?: "development",
                toolLayoutMode = layoutMode,
                pdfPageLayoutMode = pdfLayoutMode,
                defaultPdfFitMode = fitMode,
                acknowledgedPrivacyPolicyVersion = prefs[Keys.ACKNOWLEDGED_PRIVACY_POLICY_VERSION],
                privacyAcknowledgedEpochMs = prefs[Keys.PRIVACY_ACKNOWLEDGED_EPOCH_MS]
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

    override suspend fun updateDefaultPdfFitMode(fitMode: PdfFitMode) {
        val safeMode = if (fitMode == PdfFitMode.FIT_WIDTH) PdfFitMode.FIT_WIDTH else PdfFitMode.FIT_PAGE
        context.workspaceDataStore.edit { prefs ->
            prefs[Keys.DEFAULT_PDF_FIT_MODE] = safeMode.name
        }
    }

    override suspend fun acknowledgePrivacyPolicy(policyVersion: String, acknowledgedEpochMs: Long) {
        context.workspaceDataStore.edit { prefs ->
            prefs[Keys.ACKNOWLEDGED_PRIVACY_POLICY_VERSION] = policyVersion
            prefs[Keys.PRIVACY_ACKNOWLEDGED_EPOCH_MS] = acknowledgedEpochMs
        }
    }

    override suspend fun resetToDefaults(preservePrivacyAcknowledgement: Boolean) {
        context.workspaceDataStore.edit { prefs ->
            val savedPolicyVersion = prefs[Keys.ACKNOWLEDGED_PRIVACY_POLICY_VERSION]
            val savedPolicyEpoch = prefs[Keys.PRIVACY_ACKNOWLEDGED_EPOCH_MS]
            prefs.clear()
            prefs[Keys.THEME_MODE] = AppThemeMode.SYSTEM.name
            prefs[Keys.COMPACT_DENSITY] = false
            prefs[Keys.PREFERRED_EXECUTION] = ExecutionMode.LOCAL.name
            prefs[Keys.BACKEND_ENV] = "development"
            prefs[Keys.TOOL_LAYOUT_MODE] = ToolLayoutMode.LIST.name
            prefs[Keys.PDF_PAGE_LAYOUT_MODE] = PdfPageLayoutMode.CONTINUOUS_VERTICAL.name
            prefs[Keys.DEFAULT_PDF_FIT_MODE] = PdfFitMode.FIT_PAGE.name
            if (preservePrivacyAcknowledgement && savedPolicyVersion != null) {
                prefs[Keys.ACKNOWLEDGED_PRIVACY_POLICY_VERSION] = savedPolicyVersion
                if (savedPolicyEpoch != null) {
                    prefs[Keys.PRIVACY_ACKNOWLEDGED_EPOCH_MS] = savedPolicyEpoch
                }
            }
        }
    }
}
