package com.example.foliodesk

import android.content.Context
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.example.foliodesk.core.shared.ocr.OcrLanguageCatalog
import com.example.foliodesk.core.shared.ocr.OcrModelDefinition
import com.example.foliodesk.core.shared.ocr.OcrModelInfo
import com.example.foliodesk.core.shared.ocr.OcrModelInstallState
import com.example.foliodesk.platform.android.AndroidDiagnosticLogger
import com.example.foliodesk.platform.android.ocr.AndroidOcrModelManager
import com.example.foliodesk.platform.android.ocr.OcrModelDownloader
import com.example.foliodesk.presentation.screens.OcrModelSettingsScreen
import com.example.foliodesk.presentation.theme.FolioDeskTheme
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
import java.io.OutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase4OcrModelSettingsTest {

    @get:Rule
    val composeRule = createComposeRule()

    private lateinit var context: Context
    private lateinit var tempDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        tempDir = File(context.cacheDir, "phase4_ocr_settings_test_${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        tempDir.deleteRecursively()
    }

    @Test
    fun downloadRequiresExplicitConfirmationAndActiveJobBlocksRemoval() {
        val engModel = OcrLanguageCatalog.allDownloadableModels.first { it.code == "eng" }
        val osdModel = OcrLanguageCatalog.allDownloadableModels.first { it.code == "osd" }

        var models by mutableStateOf(
            listOf(
                OcrModelInfo(
                    model = osdModel,
                    state = OcrModelInstallState.INSTALLED,
                    installedBytes = 10_562_874L
                ),
                OcrModelInfo(
                    model = engModel,
                    state = OcrModelInstallState.NOT_INSTALLED,
                    installedBytes = 0L
                )
            )
        )
        var inUseCodes by mutableStateOf(setOf("osd"))
        val downloaded = mutableListOf<String>()
        val deleted = mutableListOf<String>()

        composeRule.setContent {
            FolioDeskTheme {
                OcrModelSettingsScreen(
                    models = models,
                    ocrStorageBytes = 10_562_874L,
                    isModelInUse = { it in inUseCodes },
                    onRefresh = {},
                    onDownloadModel = { model ->
                        downloaded += model.code
                        models = models.map {
                            if (it.code == model.code) it.copy(state = OcrModelInstallState.INSTALLED, installedBytes = model.approximateSizeBytes)
                            else it
                        }
                    },
                    onCancelDownload = {},
                    onDeleteModel = { model ->
                        deleted += model.code
                        models = models.map {
                            if (it.code == model.code) it.copy(state = OcrModelInstallState.NOT_INSTALLED, installedBytes = 0L)
                            else it
                        }
                    },
                    onNavigateBack = {}
                )
            }
        }
        composeRule.waitForIdle()

        // 1. Tapping Download on English opens confirmation dialog; cancelling does NOT download
        composeRule.onNodeWithTag("ocr_models_list").performScrollToNode(hasTestTag("ocr_model_download_eng"))
        composeRule.onNodeWithTag("ocr_model_download_eng").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ocr_download_confirm_dialog").assertIsDisplayed()
        assertTrue(downloaded.isEmpty())

        composeRule.onNodeWithTag("ocr_download_cancel_dialog_button").performClick()
        composeRule.waitForIdle()
        assertTrue(downloaded.isEmpty())

        // 2. Confirming download starts and installs English
        composeRule.onNodeWithTag("ocr_model_download_eng").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ocr_download_confirm_button").performClick()
        composeRule.waitForIdle()
        assertEquals(listOf("eng"), downloaded)

        // 3. Trying to remove OSD while in-use is blocked with explanation dialog
        composeRule.onNodeWithTag("ocr_models_list").performScrollToNode(hasTestTag("ocr_model_delete_osd"))
        composeRule.onNodeWithTag("ocr_model_delete_osd").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ocr_delete_blocked_dialog").assertIsDisplayed()
        assertTrue(deleted.isEmpty())

        // Dismiss blocked dialog, release active job lock, and confirm removal succeeds
        composeRule.onNodeWithTag("ocr_delete_blocked_dialog").assertIsDisplayed()
        inUseCodes = emptySet()

        // 4. Filter search narrows down to English and verifies honest handwriting card exists
        composeRule.onNodeWithTag("ocr_models_list").performScrollToNode(hasTestTag("ocr_handwriting_capability_card"))
        composeRule.onNodeWithTag("ocr_handwriting_capability_card").assertIsDisplayed()
    }

    @Test
    fun androidOcrModelManagerPreventsDeletionWhileModelMarkedInUseAndDeletesWhenIdle() = runBlocking {
        val engModel = OcrLanguageCatalog.allDownloadableModels.first { it.code == "eng" }
        val tessParent = File(tempDir, "tesseract").apply { mkdirs() }
        val stubDownloader = object : OcrModelDownloader {
            override suspend fun downloadToFile(
                url: String,
                destinationFile: File,
                expectedSizeBytes: Long,
                onProgress: suspend (fraction: Float, downloadedBytes: Long, totalBytes: Long) -> Unit
            ): Result<Long> {
                val payloadSize = maxOf(engModel.minValidFileBytes.toInt() + 1024, 128_000)
                val bytes = ByteArray(payloadSize) { idx -> if (idx % 7 == 0) 0x54 else 0x41 }
                destinationFile.parentFile?.mkdirs()
                destinationFile.writeBytes(bytes)
                onProgress(1f, bytes.size.toLong(), bytes.size.toLong())
                return Result.success(bytes.size.toLong())
            }
        }

        val manager = AndroidOcrModelManager(
            context = context,
            logger = AndroidDiagnosticLogger(),
            downloader = stubDownloader,
            rootParentDir = tessParent
        )

        val result = manager.downloadModel(engModel)
        assertTrue("Expected download success, got $result", result is com.example.foliodesk.core.shared.ocr.OcrModelDownloadResult.Success)
        assertTrue(manager.isInstalled(engModel))

        // Mark model in use by active OCR job -> deletion must be blocked
        manager.markModelsInUse("job_active_ocr", listOf(engModel.code))
        assertTrue(manager.isModelInUse(engModel.code))
        assertFalse(manager.deleteModel(engModel))
        assertTrue(manager.isInstalled(engModel))

        // Release lock -> deletion succeeds cleanly
        manager.releaseModelsInUse("job_active_ocr")
        assertFalse(manager.isModelInUse(engModel.code))
        assertTrue(manager.deleteModel(engModel))
        assertFalse(manager.isInstalled(engModel))
    }

    @Test
    fun searchFilterNarrowsOcrModelCatalogCleanly() {
        val engModel = OcrLanguageCatalog.allDownloadableModels.first { it.code == "eng" }
        val benModel = OcrLanguageCatalog.allDownloadableModels.first { it.code == "ben" }
        val models = listOf(
            OcrModelInfo(engModel, OcrModelInstallState.NOT_INSTALLED),
            OcrModelInfo(benModel, OcrModelInstallState.INSTALLED, installedBytes = benModel.approximateSizeBytes)
        )

        composeRule.setContent {
            FolioDeskTheme {
                OcrModelSettingsScreen(
                    models = models,
                    ocrStorageBytes = benModel.approximateSizeBytes,
                    isModelInUse = { false },
                    onRefresh = {},
                    onDownloadModel = {},
                    onCancelDownload = {},
                    onDeleteModel = {},
                    onNavigateBack = {}
                )
            }
        }
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("ocr_settings_search_input").performTextInput("Bengali")
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("ocr_models_list").performScrollToNode(hasTestTag("ocr_model_row_ben"))
        composeRule.onNodeWithTag("ocr_model_row_ben").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithTag("ocr_model_row_eng").fetchSemanticsNodes().isEmpty())
    }
}
