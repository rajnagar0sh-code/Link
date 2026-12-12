package com.example.foliodesk

import android.content.Context
import android.net.Uri
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.example.foliodesk.core.shared.domain.model.AppThemeMode
import com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode
import com.example.foliodesk.core.shared.domain.model.ToolLayoutMode
import com.example.foliodesk.core.shared.domain.viewer.PdfFitMode
import com.example.foliodesk.core.shared.legal.LegalDocumentPage
import com.example.foliodesk.data.local.prefs.DataStorePreferencesRepository
import com.example.foliodesk.di.WorkspaceContainer
import com.example.foliodesk.presentation.brand.BrandIdentity
import com.example.foliodesk.presentation.navigation.FolioDeskApp
import com.example.foliodesk.presentation.screens.PrivacyLegalDetailScreen
import com.example.foliodesk.presentation.state.PdfViewerUiState
import com.example.foliodesk.presentation.state.PdfViewerViewModel
import com.example.foliodesk.presentation.theme.FolioDeskTheme
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase4SettingsPersistenceTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)
        tempDir = File(context.cacheDir, "phase4_settings_test_${System.nanoTime()}").apply { mkdirs() }
        runBlocking {
            val prefs = DataStorePreferencesRepository(context)
            prefs.resetToDefaults(preservePrivacyAcknowledgement = false)
            prefs.acknowledgePrivacyPolicy(BrandIdentity.PRIVACY_POLICY_VERSION, System.currentTimeMillis())
        }
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun appearanceAndReaderPreferencesPersistAcrossRestartsAndApplyToNewPdfs() {
        val container = WorkspaceContainer(context)

        composeRule.setContent {
            FolioDeskApp(container = container)
        }
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithTag("nav_tab_settings").fetchSemanticsNodes().isNotEmpty()
        }

        // Navigate to Settings
        composeRule.onNodeWithTag("nav_tab_settings").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_screen_list").assertIsDisplayed()

        // 1. Change Theme -> Dark
        composeRule.onNodeWithTag("settings_theme_dark").performClick()
        composeRule.waitForIdle()

        // 2. Toggle Compact density -> true
        composeRule.onNodeWithTag("settings_compact_toggle").performClick()
        composeRule.waitForIdle()

        // 3. Switch Tool layout -> Grid
        composeRule.onNodeWithTag("settings_tool_layout_grid").performClick()
        composeRule.waitForIdle()

        // 4. Change Default PDF page layout -> Single Page
        composeRule.onNodeWithTag("settings_screen_list")
            .performScrollToNode(hasTestTag("settings_reader_layout_row"))
        composeRule.onNodeWithTag("settings_reader_layout_row").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_pdf_layout_single_page").performClick()
        composeRule.waitForIdle()

        // 5. Change Default PDF fit mode -> Fit Width
        composeRule.onNodeWithTag("settings_screen_list")
            .performScrollToNode(hasTestTag("settings_reader_fit_width"))
        composeRule.onNodeWithTag("settings_reader_fit_width").performClick()
        composeRule.waitForIdle()

        // Verify all 5 settings persisted to fresh DataStore instance
        val persisted = runBlocking {
            var latest = DataStorePreferencesRepository(context).observePreferences().first()
            var attempts = 0
            while (
                (latest.themeMode != AppThemeMode.DARK ||
                    !latest.compactDensity ||
                    latest.toolLayoutMode != ToolLayoutMode.GRID ||
                    latest.pdfPageLayoutMode != PdfPageLayoutMode.SINGLE_PAGE ||
                    latest.defaultPdfFitMode != PdfFitMode.FIT_WIDTH) &&
                attempts < 40
            ) {
                delay(50)
                latest = DataStorePreferencesRepository(context).observePreferences().first()
                attempts++
            }
            latest
        }
        assertEquals(AppThemeMode.DARK, persisted.themeMode)
        assertTrue(persisted.compactDensity)
        assertEquals(ToolLayoutMode.GRID, persisted.toolLayoutMode)
        assertEquals(PdfPageLayoutMode.SINGLE_PAGE, persisted.pdfPageLayoutMode)
        assertEquals(PdfFitMode.FIT_WIDTH, persisted.defaultPdfFitMode)

        // Verify a newly opened PDF in PdfViewerViewModel applies the saved defaultPdfFitMode
        val samplePdf = File(tempDir, "reader_defaults.pdf")
        PDDocument().use { doc ->
            doc.addPage(PDPage(PDRectangle.A4))
            doc.save(samplePdf)
        }
        val viewerVm = PdfViewerViewModel(
            container = container,
            initialDocumentId = null,
            initialUriReference = Uri.fromFile(samplePdf).toString()
        )
        runBlocking {
            var attempts = 0
            while (viewerVm.uiState.value !is PdfViewerUiState.Ready && attempts < 80) {
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                delay(50)
                attempts++
            }
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
        }
        val ready = viewerVm.uiState.value as? PdfViewerUiState.Ready
        assertTrue("Expected viewer ready state, got ${viewerVm.uiState.value}", ready != null)
        assertEquals(PdfFitMode.FIT_WIDTH, ready!!.fitMode)
    }

    @Test
    fun externalPrivacyPolicyButtonAppearsOnlyForValidPublicHttpsUrl() {
        var openedUrl: String? = null
        composeRule.setContent {
            FolioDeskTheme {
                PrivacyLegalDetailScreen(
                    page = LegalDocumentPage.PRIVACY_POLICY,
                    publicPrivacyPolicyUrl = "https://pageorbit.app/privacy-policy.html",
                    onNavigateBack = {},
                    onOpenExternalUrl = { openedUrl = it }
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("legal_open_external_policy_button").assertIsDisplayed()
        composeRule.onNodeWithTag("legal_open_external_policy_button").performClick()
        assertEquals("https://pageorbit.app/privacy-policy.html", openedUrl)

        // Validator strictly rejects blank, http, localhost, example.com, or placeholder URLs
        assertFalse(BrandIdentity.isValidPublicHttpsUrl(""))
        assertFalse(BrandIdentity.isValidPublicHttpsUrl("http://pageorbit.app/privacy"))
        assertFalse(BrandIdentity.isValidPublicHttpsUrl("https://localhost/privacy"))
        assertFalse(BrandIdentity.isValidPublicHttpsUrl("https://example.com/privacy"))
        assertFalse(BrandIdentity.isValidPublicHttpsUrl("https://pageorbit.app/TODO"))
        assertTrue(BrandIdentity.isValidPublicHttpsUrl("https://rajnagar0sh-code.github.io/pageorbit/privacy-policy.html"))
    }

    @Test
    fun unconfiguredExternalPolicyUrlShowsOfflineNoticeInsteadOfBrokenLinkButton() {
        composeRule.setContent {
            FolioDeskTheme {
                PrivacyLegalDetailScreen(
                    page = LegalDocumentPage.PRIVACY_POLICY,
                    publicPrivacyPolicyUrl = "",
                    onNavigateBack = {}
                )
            }
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("legal_external_policy_unconfigured").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithTag("legal_open_external_policy_button").fetchSemanticsNodes().isEmpty())
    }
}
