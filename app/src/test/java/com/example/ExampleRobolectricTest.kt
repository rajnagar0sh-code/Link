package com.example

import android.content.Context
import android.graphics.pdf.PdfDocument
import android.net.Uri
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.example.foliodesk.platform.android.AndroidDiagnosticLogger
import com.example.foliodesk.platform.android.pdf.AndroidPdfRendererEngine
import com.example.foliodesk.platform.android.pdf.PdfOpenResult
import com.example.foliodesk.platform.android.pdf.PdfViewerError
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.FileOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun `app name matches centralized brand identity`() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val appName = context.getString(R.string.app_name)
        assertEquals("PageOrbit", appName)
        assertEquals(com.example.foliodesk.presentation.brand.BrandIdentity.PRODUCT_NAME, appName)
    }

    @Test
    fun `navigation tabs, universal search, and theme selector work end to end`() {
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            composeRule.onAllNodesWithTag("first_launch_continue_button").fetchSemanticsNodes().isNotEmpty() ||
                composeRule.onAllNodesWithTag("home_universal_search_bar").fetchSemanticsNodes().isNotEmpty()
        }
        if (composeRule.onAllNodesWithTag("first_launch_continue_button").fetchSemanticsNodes().isNotEmpty()) {
            composeRule.onNodeWithTag("first_launch_continue_button").performClick()
            composeRule.waitUntil(timeoutMillis = 8_000L) {
                org.robolectric.shadows.ShadowLooper.idleMainLooper()
                composeRule.onAllNodesWithTag("home_universal_search_bar").fetchSemanticsNodes().isNotEmpty()
            }
        }

        // Home screen renders universal search trigger and category strip
        composeRule.onNodeWithTag("home_universal_search_bar").assertIsDisplayed()

        // Open Universal Search and search registered sample tool "OCR"
        composeRule.onNodeWithTag("home_universal_search_bar").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("universal_search_input").performTextInput("OCR")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("OCR PDF").assertIsDisplayed()

        // Close Universal Search
        composeRule.onNodeWithTag("search_close_button").performClick()
        composeRule.waitForIdle()

        // Navigate across Library -> Workflows -> Settings -> Home
        composeRule.onNodeWithTag("nav_tab_library").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("library_screen_list").assertIsDisplayed()

        composeRule.onNodeWithTag("nav_tab_workflows").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("workflows_screen_list").assertIsDisplayed()

        composeRule.onNodeWithTag("nav_tab_settings").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_screen_list").assertIsDisplayed()

        // Toggle Dark and Light themes in Settings
        composeRule.onNodeWithTag("settings_theme_dark").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_theme_light").performClick()
        composeRule.waitForIdle()

        // Return Home
        composeRule.onNodeWithTag("nav_tab_home").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("home_screen_list").assertIsDisplayed()
    }

    @Test
    fun `pdf viewer engine rejects invalid non-pdf file cleanly`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val invalidFile = File(context.cacheDir, "invalid_sample.pdf")
        invalidFile.writeText("NOT_A_VALID_PDF_HEADER")

        val engine = AndroidPdfRendererEngine(context, AndroidDiagnosticLogger())
        val result = engine.open(Uri.fromFile(invalidFile).toString())

        assertTrue(result is PdfOpenResult.Failed)
        assertTrue((result as PdfOpenResult.Failed).error is PdfViewerError.InvalidOrCorruptedFile)
        engine.close()
        invalidFile.delete()
    }

    @Test
    fun `valid PDF file is accepted and invalid file is rejected by AndroidDocumentAccessManager`() = runTest {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val manager = com.example.foliodesk.platform.android.AndroidDocumentAccessManager(
            context = context,
            logger = AndroidDiagnosticLogger()
        )

        val validPdf = File(context.cacheDir, "valid_sample.pdf")
        val minimalValidPdf = buildString {
            append("%PDF-1.4\n")
            append("1 0 obj << /Type /Catalog /Pages 2 0 R >> endobj\n")
            append("2 0 obj << /Type /Pages /Kids [3 0 R] /Count 1 >> endobj\n")
            append("3 0 obj << /Type /Page /Parent 2 0 R /MediaBox [0 0 300 420] >> endobj\n")
            append("trailer << /Root 1 0 R >>\n")
            append("%%EOF\n")
        }
        validPdf.writeText(minimalValidPdf)

        val validBytes = validPdf.readBytes()
        assertTrue(com.example.foliodesk.core.shared.domain.validation.DocumentValidator.hasValidPdfHeader(validBytes))

        val validResult = manager.inspectAndBuildDocument(
            uri = Uri.fromFile(validPdf),
            source = com.example.foliodesk.core.shared.domain.model.DocumentSource.LOCAL_SAF,
            requireValidPdf = true
        )
        assertTrue(validResult is com.example.foliodesk.platform.android.DocumentImportResult.Imported)
        val imported = (validResult as com.example.foliodesk.platform.android.DocumentImportResult.Imported).document
        assertEquals("valid_sample.pdf", imported.metadata.fileName)
        assertEquals(com.example.foliodesk.core.shared.domain.model.DocumentType.PDF, imported.metadata.type)

        val invalidFile = File(context.cacheDir, "corrupt_sample.pdf")
        invalidFile.writeText("plain text pretending to be pdf")
        val invalidResult = manager.inspectAndBuildDocument(
            uri = Uri.fromFile(invalidFile),
            source = com.example.foliodesk.core.shared.domain.model.DocumentSource.LOCAL_SAF,
            requireValidPdf = true
        )
        assertTrue(invalidResult is com.example.foliodesk.platform.android.DocumentImportResult.Rejected)

        validPdf.delete()
        invalidFile.delete()
    }
}
