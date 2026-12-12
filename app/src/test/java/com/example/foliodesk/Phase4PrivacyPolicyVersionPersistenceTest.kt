package com.example.foliodesk

import android.content.Context
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.test.core.app.ApplicationProvider
import com.example.foliodesk.data.local.prefs.DataStorePreferencesRepository
import com.example.foliodesk.di.WorkspaceContainer
import com.example.foliodesk.presentation.brand.BrandIdentity
import com.example.foliodesk.presentation.navigation.FolioDeskApp
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase4PrivacyPolicyVersionPersistenceTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        runBlocking {
            DataStorePreferencesRepository(context).resetToDefaults(preservePrivacyAcknowledgement = false)
        }
    }

    @Test
    fun privacyPolicyAcknowledgementPersistsVersionAndTimestampAndReTriggersOnVersionBump() = runBlocking {
        val repo1 = DataStorePreferencesRepository(context)
        val initial = repo1.observePreferences().first()
        assertTrue(initial.requiresPrivacyAcknowledgement(BrandIdentity.PRIVACY_POLICY_VERSION))
        assertEquals(null, initial.acknowledgedPrivacyPolicyVersion)
        assertEquals(null, initial.privacyAcknowledgedEpochMs)

        val ackTime = 1_765_432_100_000L
        repo1.acknowledgePrivacyPolicy(
            policyVersion = BrandIdentity.PRIVACY_POLICY_VERSION,
            acknowledgedEpochMs = ackTime
        )

        // Fresh repository instance simulates process restart / relaunch
        val repo2 = DataStorePreferencesRepository(context)
        val reloaded = repo2.observePreferences().first()
        assertEquals(BrandIdentity.PRIVACY_POLICY_VERSION, reloaded.acknowledgedPrivacyPolicyVersion)
        assertEquals(ackTime, reloaded.privacyAcknowledgedEpochMs)
        assertFalse(reloaded.requiresPrivacyAcknowledgement(BrandIdentity.PRIVACY_POLICY_VERSION))

        // Material policy version bump must trigger re-display
        assertTrue(reloaded.requiresPrivacyAcknowledgement("2027-01-01-v2"))
    }

    @Test
    fun relaunchAfterAcknowledgementSkipsFirstLaunchPrivacyScreen() {
        val container = WorkspaceContainer(context)
        runBlocking {
            container.preferencesRepository.acknowledgePrivacyPolicy(
                policyVersion = BrandIdentity.PRIVACY_POLICY_VERSION,
                acknowledgedEpochMs = System.currentTimeMillis()
            )
        }

        composeRule.setContent {
            FolioDeskApp(container = container)
        }
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            composeRule.onAllNodesWithTag("home_universal_search_bar").fetchSemanticsNodes().isNotEmpty()
        }

        composeRule.onNodeWithTag("home_universal_search_bar").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithTag("first_launch_privacy_screen").fetchSemanticsNodes().isEmpty())
    }
}
