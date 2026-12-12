package com.example.foliodesk

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import com.example.MainActivity
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class OperationUiRobolectricTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun `clicking Phase 2 tools from search launches real operation workspace screens`() {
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

        // Open Universal Search -> search "Merge" -> tap Merge PDF -> opens PdfOperationScreen
        composeRule.onNodeWithTag("home_universal_search_bar").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("universal_search_input").performTextInput("Merge")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Merge PDF").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("operation_screen_list").assertIsDisplayed()
        composeRule.onNodeWithTag("operation_pick_pdf_button").assertIsDisplayed()
        composeRule.onNodeWithTag("operation_run_button").assertIsDisplayed()

        // Navigate back to Home
        composeRule.onNodeWithTag("operation_back_button").performClick()
        composeRule.waitForIdle()

        // Search "Rotate" -> tap Rotate PDF -> opens Rotate workspace
        composeRule.onNodeWithTag("home_universal_search_bar").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("universal_search_input").performTextInput("Rotate")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Rotate PDF").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("operation_screen_list").assertIsDisplayed()
        composeRule.onNodeWithTag("operation_back_button").performClick()
        composeRule.waitForIdle()

        // Phase 2.2: OCR PDF is now AVAILABLE and launches the real OCR operation workspace screen
        composeRule.onNodeWithTag("home_universal_search_bar").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("universal_search_input").performTextInput("OCR")
        composeRule.waitForIdle()
        composeRule.onNodeWithText("OCR PDF").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("operation_screen_list").assertIsDisplayed()
        composeRule.onNodeWithTag("operation_back_button").performClick()
        composeRule.waitForIdle()

        // Verify genuinely planned future tools (e.g. Watermark) still open honest ToolInspectorSheet
        composeRule.onNodeWithTag("home_universal_search_bar").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("universal_search_input").performTextInput("Watermark")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("tool_row_tool.edit.watermark_pdf").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("tool_inspector_sheet").assertIsDisplayed()
    }
}
