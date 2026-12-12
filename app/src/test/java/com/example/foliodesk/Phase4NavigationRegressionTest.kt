package com.example.foliodesk

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.example.foliodesk.di.WorkspaceContainer
import com.example.foliodesk.presentation.brand.BrandIdentity
import com.example.foliodesk.presentation.navigation.FolioDeskApp
import kotlinx.coroutines.runBlocking
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase4NavigationRegressionTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        val container = WorkspaceContainer(context)
        runBlocking {
            container.preferencesRepository.acknowledgePrivacyPolicy(
                BrandIdentity.PRIVACY_POLICY_VERSION,
                System.currentTimeMillis()
            )
        }
    }

    @Test
    fun allFourDestinationsWorkflowsHonestNoticeAndSettingsSubpagesNavigateCleanly() {
        val container = WorkspaceContainer(context)

        composeRule.setContent {
            FolioDeskApp(container = container)
        }
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithTag("nav_tab_home").fetchSemanticsNodes().isNotEmpty()
        }

        // 1. All 4 top-level tabs exist and render
        composeRule.onNodeWithTag("nav_tab_home").assertIsDisplayed()
        composeRule.onNodeWithTag("nav_tab_library").assertIsDisplayed()
        composeRule.onNodeWithTag("nav_tab_workflows").assertIsDisplayed()
        composeRule.onNodeWithTag("nav_tab_settings").assertIsDisplayed()

        // 2. Library
        composeRule.onNodeWithTag("nav_tab_library").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("library_screen_list").assertIsDisplayed()

        // 3. Workflows displays exact honest non-execution explanation
        composeRule.onNodeWithTag("nav_tab_workflows").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("workflows_screen_list").assertIsDisplayed()
        composeRule.onNodeWithText(
            "Save a sequence of document tools for future use and review your recent jobs here. Automatic multi-step execution is not available yet."
        ).assertIsDisplayed()

        // 4. Settings -> OCR Models -> Back
        composeRule.onNodeWithTag("nav_tab_settings").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_screen_list").assertIsDisplayed()

        composeRule.onNodeWithTag("settings_screen_list")
            .performScrollToNode(hasTestTag("settings_ocr_models_row"))
        composeRule.onNodeWithTag("settings_ocr_models_row").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ocr_model_settings_screen").assertIsDisplayed()
        composeRule.onNodeWithTag("ocr_settings_back_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_screen_list").assertIsDisplayed()

        // 5. Settings -> Privacy Policy -> Back
        composeRule.onNodeWithTag("settings_screen_list")
            .performScrollToNode(hasTestTag("settings_privacy_policy_row"))
        composeRule.onNodeWithTag("settings_privacy_policy_row").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("legal_screen_privacy_policy").assertIsDisplayed()
        composeRule.onNodeWithTag("legal_back_button").performClick()
        composeRule.waitForIdle()

        // 6. Settings -> Data Handling Summary -> Back
        composeRule.onNodeWithTag("settings_screen_list")
            .performScrollToNode(hasTestTag("settings_data_summary_row"))
        composeRule.onNodeWithTag("settings_data_summary_row").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("legal_screen_data_handling_summary").assertIsDisplayed()
        composeRule.onNodeWithTag("legal_back_button").performClick()
        composeRule.waitForIdle()

        // 7. Settings -> Open-Source Licences -> Back
        composeRule.onNodeWithTag("settings_screen_list")
            .performScrollToNode(hasTestTag("settings_licences_row"))
        composeRule.onNodeWithTag("settings_licences_row").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("legal_screen_open_source_licences").assertIsDisplayed()
        composeRule.onNodeWithTag("legal_back_button").performClick()
        composeRule.waitForIdle()

        // 8. Settings -> About -> Back
        composeRule.onNodeWithTag("settings_screen_list")
            .performScrollToNode(hasTestTag("settings_about_row"))
        composeRule.onNodeWithTag("settings_about_row").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("legal_screen_about").assertIsDisplayed()
        composeRule.onNodeWithTag("legal_back_button").performClick()
        composeRule.waitForIdle()

        // 9. Settings -> Privacy Introduction Review -> Close -> Back to Settings
        composeRule.onNodeWithTag("settings_screen_list")
            .performScrollToNode(hasTestTag("settings_privacy_intro_row"))
        composeRule.onNodeWithTag("settings_privacy_intro_row").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("first_launch_privacy_screen").assertIsDisplayed()
        composeRule.onNodeWithTag("first_launch_continue_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_screen_list").assertIsDisplayed()
    }
}
