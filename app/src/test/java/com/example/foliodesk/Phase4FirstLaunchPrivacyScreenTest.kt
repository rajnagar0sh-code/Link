package com.example.foliodesk

import android.content.Context
import android.net.Uri
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.test.core.app.ApplicationProvider
import com.example.foliodesk.di.WorkspaceContainer
import com.example.foliodesk.presentation.brand.BrandIdentity
import com.example.foliodesk.presentation.navigation.FolioDeskApp
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
class Phase4FirstLaunchPrivacyScreenTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)
        tempDir = File(context.cacheDir, "phase4_first_launch_test_${System.nanoTime()}").apply { mkdirs() }
        // Ensure clean unacknowledged state for fresh-install tests
        val container = WorkspaceContainer(context)
        runBlocking {
            container.preferencesRepository.resetToDefaults(preservePrivacyAcknowledgement = false)
        }
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun freshInstallShowsPrivacyIntroAllowsReadingFullOfflinePolicyAndEntersWorkspaceOnContinue() {
        val container = WorkspaceContainer(context)

        composeRule.setContent {
            FolioDeskApp(container = container)
        }
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            composeRule.onAllNodesWithTag("first_launch_privacy_screen").fetchSemanticsNodes().isNotEmpty()
        }

        // Fresh install must display first-launch privacy screen before workspace
        composeRule.onNodeWithTag("first_launch_privacy_screen").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithTag("home_universal_search_bar").fetchSemanticsNodes().isEmpty())

        // Opening full Privacy Policy works completely offline without dismissing gate
        composeRule.onNodeWithTag("first_launch_read_policy_button").performScrollTo().performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("legal_screen_privacy_policy").assertIsDisplayed()

        // Navigate back to first-launch privacy screen
        composeRule.onNodeWithTag("legal_back_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("first_launch_privacy_screen").assertIsDisplayed()

        // Tap Continue -> persists version & timestamp and enters Home workspace
        composeRule.onNodeWithTag("first_launch_continue_button").performClick()
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            composeRule.onAllNodesWithTag("home_universal_search_bar").fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("home_universal_search_bar").assertIsDisplayed()

        val prefs = runBlocking { container.preferencesRepository.observePreferences().first() }
        assertEquals(BrandIdentity.PRIVACY_POLICY_VERSION, prefs.acknowledgedPrivacyPolicyVersion)
        assertNotNull(prefs.privacyAcknowledgedEpochMs)
        assertTrue((prefs.privacyAcknowledgedEpochMs ?: 0L) > 0L)
    }

    @Test
    fun incomingExternalPdfIntentIsQueuedDuringFirstLaunchIntroAndOpensAfterContinue() {
        val container = WorkspaceContainer(context)
        val externalPdf = File(tempDir, "incoming_brief.pdf")
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.A4)
            doc.addPage(page)
            PDPageContentStream(doc, page).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA_BOLD, 16f)
                cs.newLineAtOffset(72f, 720f)
                cs.showText("Incoming External PDF Content")
                cs.endText()
            }
            doc.save(externalPdf)
        }

        var externalUri by mutableStateOf<Uri?>(Uri.fromFile(externalPdf))
        var consumedCount = 0

        composeRule.setContent {
            FolioDeskApp(
                container = container,
                initialExternalPdfUri = externalUri,
                onConsumeExternalUri = {
                    consumedCount++
                    externalUri = null
                }
            )
        }
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            composeRule.onAllNodesWithTag("first_launch_privacy_screen").fetchSemanticsNodes().isNotEmpty()
        }

        // Intro is shown with queued document banner, and external URI is NOT consumed yet
        composeRule.onNodeWithTag("first_launch_privacy_screen").assertIsDisplayed()
        composeRule.onNodeWithTag("first_launch_queued_document_banner").performScrollTo().assertIsDisplayed()
        assertEquals(0, consumedCount)
        assertFalse(externalUri == null)

        // Continue -> acknowledges privacy policy, consumes queued URI, and imports/opens the PDF
        composeRule.onNodeWithTag("first_launch_continue_button").performClick()
        composeRule.waitUntil(timeoutMillis = 10_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            consumedCount == 1
        }
        assertEquals(1, consumedCount)

        // Wait for Room upsert from importAndOptionallyOpen
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            runBlocking { container.documentRepository.observeDocuments().first() }
                .any { it.metadata.fileName == "incoming_brief.pdf" }
        }
        val docs = runBlocking { container.documentRepository.observeDocuments().first() }
        assertTrue(docs.any { it.metadata.fileName == "incoming_brief.pdf" })
    }
}
