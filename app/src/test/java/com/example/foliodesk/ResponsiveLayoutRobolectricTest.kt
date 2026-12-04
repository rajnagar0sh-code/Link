package com.example.foliodesk

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.example.MainActivity
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36], qualifiers = "w840dp-h900dp")
class ResponsiveLayoutRobolectricTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    @Test
    fun `expanded tablet screen uses NavigationRail and navigates cleanly`() {
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("side_navigation_rail").assertIsDisplayed()

        composeRule.onNodeWithTag("nav_rail_library").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("library_screen_root").assertIsDisplayed()
        composeRule.onNodeWithTag("library_screen_list").assertIsDisplayed()

        composeRule.onNodeWithTag("nav_rail_workflows").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("workflows_screen_list").assertIsDisplayed()

        composeRule.onNodeWithTag("nav_rail_settings").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_screen_list").assertIsDisplayed()
    }
}
