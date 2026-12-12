package com.example.foliodesk

import android.content.Context
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.foliodesk.core.shared.domain.model.ActivityType
import com.example.foliodesk.core.shared.domain.model.AppThemeMode
import com.example.foliodesk.core.shared.domain.model.DocumentItem
import com.example.foliodesk.core.shared.domain.model.DocumentMetadata
import com.example.foliodesk.core.shared.domain.model.DocumentSource
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.model.ExecutionMode
import com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode
import com.example.foliodesk.core.shared.domain.model.ToolLayoutMode
import com.example.foliodesk.core.shared.domain.model.WorkflowDefinition
import com.example.foliodesk.core.shared.domain.model.WorkflowStatus
import com.example.foliodesk.core.shared.domain.model.WorkflowStep
import com.example.foliodesk.core.shared.domain.model.WorkspaceActivity
import com.example.foliodesk.core.shared.domain.registry.Phase1ToolCatalog
import com.example.foliodesk.core.shared.domain.viewer.PdfFitMode
import com.example.foliodesk.core.shared.processing.ProcessingJob
import com.example.foliodesk.core.shared.processing.ProcessingProgress
import com.example.foliodesk.core.shared.processing.ProcessingState
import com.example.foliodesk.di.WorkspaceContainer
import com.example.foliodesk.presentation.brand.BrandIdentity
import com.example.foliodesk.presentation.state.WorkspaceViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase4StorageAndResetActionsTest {

    private lateinit var context: Context
    private lateinit var externalOriginalsDir: File
    private lateinit var container: WorkspaceContainer

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        externalOriginalsDir = File(context.cacheDir, "phase4_user_originals_${System.nanoTime()}").apply { mkdirs() }
        container = WorkspaceContainer(context)
        runBlocking {
            container.preferencesRepository.resetToDefaults(preservePrivacyAcknowledgement = false)
            container.preferencesRepository.acknowledgePrivacyPolicy(BrandIdentity.PRIVACY_POLICY_VERSION, 1_765_000_000_000L)
            container.documentRepository.clearAllReferences()
            container.activityRepository.clearAllActivity()
            container.processingJobRepository.clearTerminalJobs()
        }
    }

    @After
    fun tearDown() {
        externalOriginalsDir.deleteRecursively()
        File(context.cacheDir, "folios_tmp").deleteRecursively()
    }

    @Test
    fun storageCleanupActionsClearAppDataSafelyWithoutDeletingUserOriginals() = runBlocking {
        // Seed user original outside app scratch dir
        val originalPdf = File(externalOriginalsDir, "important_original.pdf").apply {
            writeBytes("%PDF-1.4\n%%EOF\n".toByteArray())
        }
        val scratchFile = File(File(context.cacheDir, "folios_tmp").apply { mkdirs() }, "scratch.bin").apply {
            writeBytes(ByteArray(4096) { 0x2A })
        }

        // Seed Room document reference, completed job, and recent activity
        val now = System.currentTimeMillis()
        container.documentRepository.upsertDocument(
            DocumentItem(
                id = "doc_orig_1",
                uriReference = Uri.fromFile(originalPdf).toString(),
                metadata = DocumentMetadata(
                    fileName = originalPdf.name,
                    sizeBytes = originalPdf.length(),
                    mimeType = "application/pdf",
                    type = DocumentType.PDF,
                    lastModifiedEpochMs = now,
                    pageCount = 1
                ),
                source = DocumentSource.LOCAL_SAF,
                isFavorite = false,
                lastOpenedEpochMs = now,
                addedEpochMs = now,
                hasPersistedAccess = true
            )
        )
        container.processingJobRepository.upsertJob(
            ProcessingJob(
                jobId = "job_completed_1",
                toolId = Phase1ToolCatalog.TOOL_MERGE_PDF,
                toolDisplayName = "Merge PDF",
                inputCount = 2,
                executionMode = ExecutionMode.LOCAL,
                state = ProcessingState.COMPLETED,
                progress = ProcessingProgress(1f, "Completed", 2, 2),
                createdEpochMs = now,
                updatedEpochMs = now
            )
        )
        container.activityRepository.recordActivity(
            WorkspaceActivity(
                id = "act_1",
                type = ActivityType.DOCUMENT_OPENED,
                title = "Opened brief",
                detail = "Local viewer",
                timestampEpochMs = now
            )
        )

        val initialBreakdown = container.documentAccessManager.measureStorageBreakdown()
        assertTrue("Expected temp cache >= 4096 bytes, got ${initialBreakdown.tempCacheBytes}", initialBreakdown.tempCacheBytes >= 4096L)

        val vm = WorkspaceViewModel(container)

        // 1. Clean temporary cache
        vm.cleanTemporaryCache()
        waitUntil { !scratchFile.exists() }
        assertTrue("Original user file must NEVER be deleted by cache cleanup", originalPdf.exists())

        // 2. Clear completed jobs
        vm.clearCompletedJobs()
        waitUntil { container.processingJobRepository.observeJobs().first().isEmpty() }
        assertTrue(container.processingJobRepository.observeJobs().first().isEmpty())

        // 3. Clear recent activity
        vm.clearRecentActivity()
        waitUntil { container.activityRepository.observeRecentActivity(20).first().isEmpty() }
        assertTrue(container.activityRepository.observeRecentActivity(20).first().isEmpty())

        // 4. Clear Library references — originals MUST stay untouched on disk
        vm.clearLibraryReferences()
        waitUntil { container.documentRepository.observeDocuments().first().isEmpty() }
        assertTrue(container.documentRepository.observeDocuments().first().isEmpty())
        assertTrue("Original user file must NEVER be deleted by clearing Library references", originalPdf.exists())
    }

    @Test
    fun resetSettingsRestoresDefaultsWhilePreservingDocumentsOcrPacksWorkflowsAndPrivacyAck() = runBlocking {
        // Configure non-default preferences
        container.preferencesRepository.updateThemeMode(AppThemeMode.DARK)
        container.preferencesRepository.updateCompactDensity(true)
        container.preferencesRepository.updateToolLayoutMode(ToolLayoutMode.GRID)
        container.preferencesRepository.updatePdfPageLayoutMode(PdfPageLayoutMode.TWO_PAGE_SPREAD)
        container.preferencesRepository.updateDefaultPdfFitMode(PdfFitMode.FIT_WIDTH)

        // Seed document, workflow blueprint, and fake OCR pack file
        val now = System.currentTimeMillis()
        val keptOriginal = File(externalOriginalsDir, "kept_doc.pdf").apply { writeBytes("%PDF-1.4\n%%EOF\n".toByteArray()) }
        val keptOcrFile = File(File(context.filesDir, "tesseract/tessdata").apply { mkdirs() }, "test_keep.traineddata").apply {
            writeBytes(ByteArray(1024) { 0x11 })
        }
        container.documentRepository.upsertDocument(
            DocumentItem(
                id = "doc_keep_1",
                uriReference = Uri.fromFile(keptOriginal).toString(),
                metadata = DocumentMetadata(
                    fileName = keptOriginal.name,
                    sizeBytes = keptOriginal.length(),
                    mimeType = "application/pdf",
                    type = DocumentType.PDF,
                    lastModifiedEpochMs = now,
                    pageCount = 1
                ),
                source = DocumentSource.LOCAL_SAF,
                isFavorite = true,
                lastOpenedEpochMs = now,
                addedEpochMs = now,
                hasPersistedAccess = true
            )
        )
        container.workflowRepository.saveWorkflow(
            WorkflowDefinition(
                id = "wf_keep_1",
                name = "Invoice Prep",
                description = "Saved blueprint",
                steps = listOf(WorkflowStep(0, Phase1ToolCatalog.TOOL_MERGE_PDF)),
                status = WorkflowStatus.READY,
                createdEpochMs = now,
                updatedEpochMs = now
            )
        )

        val vm = WorkspaceViewModel(container)
        vm.resetSettingsToDefaults()
        waitUntil {
            val p = container.preferencesRepository.observePreferences().first()
            p.themeMode == AppThemeMode.SYSTEM &&
                !p.compactDensity &&
                p.toolLayoutMode == ToolLayoutMode.LIST &&
                p.pdfPageLayoutMode == PdfPageLayoutMode.CONTINUOUS_VERTICAL &&
                p.defaultPdfFitMode == PdfFitMode.FIT_PAGE
        }

        val resetPrefs = container.preferencesRepository.observePreferences().first()
        assertEquals(AppThemeMode.SYSTEM, resetPrefs.themeMode)
        assertEquals(false, resetPrefs.compactDensity)
        assertEquals(ToolLayoutMode.LIST, resetPrefs.toolLayoutMode)
        assertEquals(PdfPageLayoutMode.CONTINUOUS_VERTICAL, resetPrefs.pdfPageLayoutMode)
        assertEquals(PdfFitMode.FIT_PAGE, resetPrefs.defaultPdfFitMode)
        // Privacy acknowledgement must remain preserved across settings reset
        assertEquals(BrandIdentity.PRIVACY_POLICY_VERSION, resetPrefs.acknowledgedPrivacyPolicyVersion)

        // Documents, workflows, and OCR pack files must remain completely preserved
        assertTrue(container.documentRepository.observeDocuments().first().any { it.id == "doc_keep_1" })
        assertTrue(container.workflowRepository.observeWorkflows().first().any { it.id == "wf_keep_1" })
        assertTrue(keptOriginal.exists())
        assertTrue(keptOcrFile.exists())

        keptOcrFile.delete()
        Unit
    }

    private suspend fun waitUntil(timeoutMs: Long = 5_000L, predicate: suspend () -> Boolean) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            if (predicate()) return
            delay(40)
        }
        org.robolectric.shadows.ShadowLooper.idleMainLooper()
        assertTrue("Condition timed out after ${timeoutMs}ms", predicate())
    }
}
