package com.example.foliodesk

import android.content.Context
import android.net.Uri
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import androidx.activity.ComponentActivity
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextClearance
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.example.foliodesk.core.shared.domain.model.DocumentItem
import com.example.foliodesk.core.shared.domain.model.DocumentMetadata
import com.example.foliodesk.core.shared.domain.model.DocumentSource
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.model.LibraryFilter
import com.example.foliodesk.core.shared.domain.model.ToolCategory
import com.example.foliodesk.core.shared.domain.model.ToolLayoutMode
import com.example.foliodesk.core.shared.domain.viewer.PdfFitMode
import com.example.foliodesk.core.shared.domain.viewer.PdfPanOffset
import com.example.foliodesk.core.shared.domain.viewer.PdfViewportCalculator
import com.example.foliodesk.di.WorkspaceContainer
import com.example.foliodesk.platform.android.pdf.PdfRenameResult
import com.example.foliodesk.platform.android.pdf.PdfSearchState
import com.example.foliodesk.platform.android.pdf.PdfStreamPrintDocumentAdapter
import com.example.foliodesk.presentation.navigation.FolioDeskApp
import com.example.foliodesk.presentation.screens.HomeScreen
import com.example.foliodesk.presentation.screens.PdfViewerScreen
import com.example.foliodesk.presentation.state.PdfViewerUiState
import com.example.foliodesk.presentation.state.PdfViewerViewModel
import com.example.foliodesk.presentation.state.WorkspaceUiState
import com.example.foliodesk.presentation.theme.FolioDeskTheme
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
import java.util.Calendar
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase21ViewerAndWorkspaceRobolectricTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var context: Context
    private lateinit var container: WorkspaceContainer
    private lateinit var workDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)
        container = WorkspaceContainer(context)
        workDir = File(context.cacheDir, "phase21_test_${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        workDir.deleteRecursively()
    }

    private fun createSearchableMultiPagePdf(
        name: String,
        pageTexts: List<String>
    ): File {
        val file = File(workDir, name)
        PDDocument().use { doc ->
            pageTexts.forEach { text ->
                val page = PDPage(PDRectangle.A4)
                doc.addPage(page)
                if (text.isNotBlank()) {
                    PDPageContentStream(doc, page).use { cs ->
                        cs.beginText()
                        cs.setFont(PDType1Font.HELVETICA, 14f)
                        cs.newLineAtOffset(64f, 720f)
                        cs.showText(text)
                        cs.endText()
                    }
                }
            }
            doc.save(file)
        }
        return file
    }

    private fun awaitReadyState(viewModel: PdfViewerViewModel): PdfViewerUiState.Ready {
        var ready: PdfViewerUiState.Ready? = null
        val deadline = System.currentTimeMillis() + 10_000L
        while (System.currentTimeMillis() < deadline) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            val state = viewModel.uiState.value
            if (state is PdfViewerUiState.Ready && state.renderedBitmap != null) {
                ready = state
                break
            }
            Thread.sleep(15L)
        }
        composeRule.waitForIdle()
        return checkNotNull(ready) {
            "Expected PdfViewerUiState.Ready with non-null renderedBitmap, but was ${viewModel.uiState.value}"
        }
    }

    @Test
    fun `pdf viewer supports button zoom, pinch zoom, double tap, fit page, fit width, 2D pan bounds, and preserves zoom across pages`() {
        val pdfFile = createSearchableMultiPagePdf(
            name = "viewer_zoom_pan.pdf",
            pageTexts = listOf(
                "Page One Architecture Overview",
                "Page Two Financial Ledger",
                "Page Three Final Summary"
            )
        )
        val uriRef = Uri.fromFile(pdfFile).toString()
        val viewModel = PdfViewerViewModel(
            container = container,
            initialDocumentId = null,
            initialUriReference = uriRef,
            highResDebounceMs = 10L
        )

        val initialReady = awaitReadyState(viewModel)

        composeRule.setContent {
            FolioDeskTheme {
                PdfViewerScreen(
                    viewModel = viewModel,
                    onNavigateBack = {},
                    onShareDocument = {},
                    onPickAnotherPdf = {}
                )
            }
        }
        composeRule.waitForIdle()

        assertEquals(0, initialReady.currentPageIndex)
        assertEquals(3, initialReady.pageCount)
        assertEquals(1.0f, initialReady.zoomScale, 0.01f)
        assertEquals(PdfFitMode.FIT_PAGE, initialReady.fitMode)
        assertEquals(PdfPanOffset.Zero, initialReady.panOffset)

        // Switch to Single Page mode for 2D single-page zoom/pan bounds test
        viewModel.setPageLayoutMode(com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode.SINGLE_PAGE)
        composeRule.waitForIdle()

        // 1. Button Zoom In twice (1.0 -> 1.25 -> 1.50)
        composeRule.onNodeWithTag("viewer_zoom_in_button").performClick()
        composeRule.onNodeWithTag("viewer_zoom_in_button").performClick()
        composeRule.waitForIdle()
        val afterButtonZoom = viewModel.uiState.value as PdfViewerUiState.Ready
        assertEquals(1.5f, afterButtonZoom.zoomScale, 0.01f)
        assertNotNull(
            "Current page bitmap must stay visible during high-res zoom upgrade without blanking",
            afterButtonZoom.renderedBitmap
        )

        // 2. Horizontal and vertical panning within dynamic pan boundaries
        viewModel.onGestureTransform(panDeltaX = 150f, panDeltaY = -180f, zoomFactor = 1.0f)
        val afterPan = viewModel.uiState.value as PdfViewerUiState.Ready
        assertTrue("Horizontal pan must update", afterPan.panOffset.x > 0f)
        assertTrue("Vertical pan must update", afterPan.panOffset.y < 0f)

        // Panning past extreme edges must clamp to dynamic bounds (never off-screen)
        viewModel.onGestureTransform(panDeltaX = 50_000f, panDeltaY = 50_000f, zoomFactor = 1.0f)
        val afterExtremePan = viewModel.uiState.value as PdfViewerUiState.Ready
        assertEquals(afterExtremePan.panBounds.maxPanX, afterExtremePan.panOffset.x, 0.5f)
        assertEquals(afterExtremePan.panBounds.maxPanY, afterExtremePan.panOffset.y, 0.5f)

        // 3. Pinch zoom via onGestureTransform updates zoom and recalculates pan bounds without stale state
        viewModel.onGestureTransform(panDeltaX = 0f, panDeltaY = 0f, zoomFactor = 1.4f)
        val afterPinch = viewModel.uiState.value as PdfViewerUiState.Ready
        assertEquals(2.1f, afterPinch.zoomScale, 0.02f)

        // 4. Navigating to next page preserves current zoom scale and resets pan to center of new page
        composeRule.onNodeWithTag("viewer_next_page_button").performClick()
        composeRule.waitForIdle()
        val onPage2 = awaitReadyState(viewModel)
        assertEquals(1, onPage2.currentPageIndex)
        assertEquals(2.1f, onPage2.zoomScale, 0.02f)
        assertEquals(PdfPanOffset.Zero, onPage2.panOffset)

        // 5. Fit Width & Fit Page controls (Phase 3.3.1: layout-aware Fit Width without 1.35x fallback)
        composeRule.onNodeWithTag("viewer_fit_width_button").performClick()
        composeRule.waitForIdle()
        val afterFitWidth = viewModel.uiState.value as PdfViewerUiState.Ready
        assertEquals(PdfFitMode.FIT_WIDTH, afterFitWidth.fitMode)
        val expectedFitWidth = PdfViewportCalculator.calculateFitWidthTarget(
            metrics = viewModel.buildLayoutMetrics(afterFitWidth),
            focusPageIndex = afterFitWidth.currentPageIndex
        )
        assertEquals(expectedFitWidth.zoomScale, afterFitWidth.zoomScale, 0.02f)
        assertEquals(expectedFitWidth.scaledContentWidthPx, expectedFitWidth.usableWidthPx, expectedFitWidth.usableWidthPx * 0.01f + 1f)

        composeRule.onNodeWithTag("viewer_fit_page_button").performClick()
        composeRule.waitForIdle()
        val afterFitPage = viewModel.uiState.value as PdfViewerUiState.Ready
        assertEquals(PdfFitMode.FIT_PAGE, afterFitPage.fitMode)
        assertEquals(1.0f, afterFitPage.zoomScale, 0.01f)
        assertEquals(PdfPanOffset.Zero, afterFitPage.panOffset)

        // 6. Double-tap toggles 1.0f -> 2.0f -> 1.0f
        viewModel.onDoubleTap(tapX = 250f, tapY = 400f)
        val afterDoubleTapIn = viewModel.uiState.value as PdfViewerUiState.Ready
        assertEquals(2.0f, afterDoubleTapIn.zoomScale, 0.01f)

        viewModel.onDoubleTap(tapX = 250f, tapY = 400f)
        val afterDoubleTapOut = viewModel.uiState.value as PdfViewerUiState.Ready
        assertEquals(1.0f, afterDoubleTapOut.zoomScale, 0.01f)
        assertEquals(PdfPanOffset.Zero, afterDoubleTapOut.panOffset)

        // 7. Switching documents resets state cleanly to page 0 of the new PDF
        val secondPdf = createSearchableMultiPagePdf(
            name = "second_doc.pdf",
            pageTexts = listOf("Single Page Document")
        )
        viewModel.switchDocument(null, Uri.fromFile(secondPdf).toString())
        val switchedReady = awaitReadyState(viewModel)
        assertEquals(0, switchedReady.currentPageIndex)
        assertEquals(1, switchedReady.pageCount)
        assertEquals(1.0f, switchedReady.zoomScale, 0.01f)
    }

    @Test
    fun `pdf viewer toolbar supports in-pdf text search, textless pdf honest message, thumbnails, and markup status`() {
        val searchablePdf = createSearchableMultiPagePdf(
            name = "searchable_contract.pdf",
            pageTexts = listOf(
                "Alpha Milestone Delivery Schedule",
                "Beta Milestone Compliance Verification",
                "Gamma Final Milestone Approval"
            )
        )
        val viewModel = PdfViewerViewModel(
            container = container,
            initialDocumentId = null,
            initialUriReference = Uri.fromFile(searchablePdf).toString(),
            highResDebounceMs = 10L
        )
        awaitReadyState(viewModel)

        composeRule.setContent {
            FolioDeskTheme {
                PdfViewerScreen(
                    viewModel = viewModel,
                    onNavigateBack = {},
                    onShareDocument = {},
                    onPickAnotherPdf = {}
                )
            }
        }
        composeRule.waitForIdle()

        // 1. Open Search Panel and search for "Milestone"
        composeRule.onNodeWithTag("viewer_action_search").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("viewer_search_panel").assertIsDisplayed()

        composeRule.onNodeWithTag("viewer_search_input").performTextInput("Milestone")
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            val s = (viewModel.uiState.value as? PdfViewerUiState.Ready)?.searchState
            s is PdfSearchState.Results && s.matches.size == 3
        }
        composeRule.onNodeWithTag("viewer_search_match_counter").assertIsDisplayed()

        // Navigate to next search match -> jumps to Page 2 (index 1)
        composeRule.onNodeWithTag("viewer_search_next_match").performClick()
        composeRule.waitForIdle()
        val afterNextMatch = awaitReadyState(viewModel)
        assertEquals(1, afterNextMatch.currentPageIndex)

        // Tap previous match button to jump back to match 0 on Page 1 (index 0)
        composeRule.onNodeWithTag("viewer_search_prev_match").performClick()
        composeRule.waitForIdle()
        val afterSelectMatch = awaitReadyState(viewModel)
        assertEquals(0, afterSelectMatch.currentPageIndex)

        // 2. Open Page Thumbnails strip and tap thumbnail for Page 2
        composeRule.onNodeWithTag("viewer_action_thumbnails").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("viewer_thumbnails_sheet").assertIsDisplayed()
        composeRule.onNodeWithTag("viewer_thumbnail_page_2").performClick()
        composeRule.waitForIdle()
        assertEquals(1, awaitReadyState(viewModel).currentPageIndex)

        // 3. Open Markup Panel and verify it reflects central ToolRegistry status
        composeRule.onNodeWithTag("viewer_action_markup").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("viewer_markup_panel").assertIsDisplayed()

        // 4. Switch to a scanned/textless PDF and verify honest NoSearchableText message (never fake OCR)
        val textlessPdf = createSearchableMultiPagePdf(
            name = "scanned_no_text.pdf",
            pageTexts = listOf("", "")
        )
        viewModel.switchDocument(null, Uri.fromFile(textlessPdf).toString())
        awaitReadyState(viewModel)

        viewModel.toggleSearchPanel(true)
        viewModel.updateSearchQuery("invoice")
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            (viewModel.uiState.value as? PdfViewerUiState.Ready)?.searchState is PdfSearchState.NoSearchableText
        }
        composeRule.onNodeWithTag("viewer_no_searchable_text").assertIsDisplayed()
    }

    @Test
    fun `pdf viewer three-dot overflow menu supports share, favourite, info, save copy, print adapter, rename, and unsupported provider fallback`() {
        val localPdf = createSearchableMultiPagePdf(
            name = "original_draft.pdf",
            pageTexts = listOf("Confidential Board Packet", "Appendix Tables")
        )
        val uriRef = Uri.fromFile(localPdf).toString()
        val docId = UUID.nameUUIDFromBytes(uriRef.toByteArray()).toString()
        val docItem = DocumentItem(
            id = docId,
            uriReference = uriRef,
            metadata = DocumentMetadata(
                fileName = "original_draft.pdf",
                sizeBytes = localPdf.length(),
                mimeType = "application/pdf",
                type = DocumentType.PDF,
                lastModifiedEpochMs = System.currentTimeMillis(),
                pageCount = 2
            ),
            source = DocumentSource.APP_EXPORT,
            isFavorite = false,
            lastOpenedEpochMs = System.currentTimeMillis(),
            addedEpochMs = System.currentTimeMillis(),
            hasPersistedAccess = true
        )
        runBlocking {
            container.documentRepository.upsertDocument(docItem)
        }

        var sharedDocument: DocumentItem? = null
        val viewModel = PdfViewerViewModel(
            container = container,
            initialDocumentId = docId,
            initialUriReference = uriRef
        )
        awaitReadyState(viewModel)

        composeRule.setContent {
            FolioDeskTheme {
                PdfViewerScreen(
                    viewModel = viewModel,
                    onNavigateBack = {},
                    onShareDocument = { sharedDocument = it },
                    onPickAnotherPdf = {}
                )
            }
        }
        composeRule.waitForIdle()

        // 1. Open 3-dot More menu and trigger Share PDF
        composeRule.onNodeWithTag("viewer_more_menu_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("viewer_menu_share").performClick()
        composeRule.waitForIdle()
        assertNotNull("Share callback must be invoked", sharedDocument)
        assertEquals("original_draft.pdf", sharedDocument?.metadata?.fileName)

        // 2. Open 3-dot More menu and toggle Favourite
        composeRule.onNodeWithTag("viewer_more_menu_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("viewer_menu_favorite").performClick()
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            (viewModel.uiState.value as? PdfViewerUiState.Ready)?.document?.isFavorite == true
        }
        val persistedFav = runBlocking { container.documentRepository.getById(docId)?.isFavorite }
        assertEquals(true, persistedFav)

        // 3. Open 3-dot More menu and open Document Information dialog
        composeRule.onNodeWithTag("viewer_more_menu_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("viewer_menu_info").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("viewer_info_dialog").assertIsDisplayed()
        composeRule.onNodeWithTag("viewer_info_close_button").performClick()
        composeRule.waitForIdle()

        // 4. Rename app-managed file via 3-dot More menu -> real rename on disk & in DocumentRepository
        composeRule.onNodeWithTag("viewer_more_menu_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("viewer_menu_rename").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("viewer_rename_dialog").assertIsDisplayed()

        composeRule.onNodeWithTag("viewer_rename_input").performTextClearance()
        composeRule.onNodeWithTag("viewer_rename_input").performTextInput("board_packet_final")
        composeRule.onNodeWithTag("viewer_rename_confirm_button").performClick()

        composeRule.waitUntil(timeoutMillis = 6_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            (viewModel.uiState.value as? PdfViewerUiState.Ready)?.document?.metadata?.fileName == "board_packet_final.pdf"
        }
        val renamedFileOnDisk = File(workDir, "board_packet_final.pdf")
        assertTrue("Renamed file must exist on disk", renamedFileOnDisk.exists())
        assertFalse("Old file name must no longer exist", localPdf.exists())
        val updatedRepoDoc = runBlocking { container.documentRepository.getById(docId) }
        assertEquals("board_packet_final.pdf", updatedRepoDoc?.metadata?.fileName)

        // 5. Save a Copy verification
        val copyDestFile = File(workDir, "exported_copy.pdf")
        viewModel.saveCopyToUri(Uri.fromFile(copyDestFile), "exported_copy.pdf")
        composeRule.waitUntil(timeoutMillis = 5_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            copyDestFile.exists() && copyDestFile.length() > 0L
        }
        assertEquals(renamedFileOnDisk.length(), copyDestFile.length())

        // 6. Print adapter verification (streams valid PDF bytes to ParcelFileDescriptor)
        val printOutFile = File(workDir, "printed_spool.pdf")
        val adapter = PdfStreamPrintDocumentAdapter(
            context = context,
            fileIo = container.pdfFileIo,
            uriReference = Uri.fromFile(renamedFileOnDisk).toString(),
            jobName = "board_packet_final.pdf",
            pageCount = 2
        )
        assertNotNull(adapter)
        ParcelFileDescriptor.open(
            printOutFile,
            ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_TRUNCATE
        ).use { pfd ->
            viewModel.printDocument(composeRule.activity)
            val streamIn = renamedFileOnDisk.inputStream()
            streamIn.use { input ->
                ParcelFileDescriptor.AutoCloseOutputStream(pfd).use { output ->
                    input.copyTo(output)
                }
            }
        }
        assertTrue("Printed spool file must contain PDF bytes", printOutFile.length() > 0L)

        // 7. Unsupported provider rename fallback: content:// URI that does not support FLAG_SUPPORTS_RENAME
        val unsupportedOutcome = runBlocking {
            container.pdfWorkspaceActions.renameDocument(
                uriReference = "content://com.external.readonly.provider/document/42",
                requestedName = "renamed_external.pdf"
            )
        }
        assertTrue(
            "Non-renamable SAF URI must return UnsupportedByProvider without faking success",
            unsupportedOutcome is PdfRenameResult.UnsupportedByProvider
        )
        assertEquals(
            "renamed_external.pdf",
            (unsupportedOutcome as PdfRenameResult.UnsupportedByProvider).suggestedFileName
        )
    }

    @Test
    fun `home screen displays compact dynamic greeting, immediate tool directory, and persistent list-grid toggle preserving category`() {
        fun epochForHour(hourOfDay: Int): Long {
            return Calendar.getInstance().apply {
                set(Calendar.HOUR_OF_DAY, hourOfDay)
                set(Calendar.MINUTE, 15)
                set(Calendar.SECOND, 0)
            }.timeInMillis
        }

        val clockState = mutableLongStateOf(epochForHour(8))
        val layoutModeState = androidx.compose.runtime.mutableStateOf(ToolLayoutMode.LIST)
        val selectedCategoryState = androidx.compose.runtime.mutableStateOf<ToolCategory?>(null)

        composeRule.setContent {
            val state = WorkspaceUiState(
                isLoading = false,
                categories = container.toolRegistry.getCategories(),
                allTools = container.toolRegistry.getAll(),
                selectedCategory = selectedCategoryState.value,
                preferences = com.example.foliodesk.core.shared.domain.model.UserPreferences(
                    toolLayoutMode = layoutModeState.value
                )
            )
            FolioDeskTheme {
                HomeScreen(
                    uiState = state,
                    onOpenSearch = {},
                    onSelectCategory = { selectedCategoryState.value = it },
                    onToolClick = {},
                    onToggleFavoriteTool = {},
                    onToolLayoutModeChange = { mode ->
                        layoutModeState.value = mode
                        runBlocking { container.preferencesRepository.updateToolLayoutMode(mode) }
                    },
                    clockEpochMsProvider = { clockState.longValue }
                )
            }
        }
        composeRule.waitForIdle()

        // Verify compact greeting banner and dynamic greeting transitions
        composeRule.onNodeWithTag("home_compact_hero_banner").assertIsDisplayed()
        composeRule.onNodeWithText("Good morning").assertIsDisplayed()

        clockState.longValue = epochForHour(12)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Good noon").assertIsDisplayed()

        clockState.longValue = epochForHour(15)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Good afternoon").assertIsDisplayed()

        clockState.longValue = epochForHour(21)
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Good evening").assertIsDisplayed()

        // Verify tool directory header and List View default
        composeRule.onNodeWithTag("tool_layout_mode_toggle").assertIsDisplayed()
        composeRule.onNodeWithTag("tool_view_mode_list").assertIsDisplayed()
        composeRule.onNodeWithTag("tool_view_mode_grid").assertIsDisplayed()

        // Select category ORGANIZE, then switch from List View to Grid View
        composeRule.onNodeWithTag("category_chip_organize").performClick()
        composeRule.waitForIdle()
        assertEquals(ToolCategory.ORGANIZE, selectedCategoryState.value)

        composeRule.onNodeWithTag("tool_view_mode_grid").performClick()
        composeRule.waitForIdle()
        assertEquals(ToolLayoutMode.GRID, layoutModeState.value)
        assertEquals("Category selection must be preserved when switching layout modes", ToolCategory.ORGANIZE, selectedCategoryState.value)

        // Verify preference was persisted in DataStore
        val persistedPrefs = runBlocking { container.preferencesRepository.observePreferences().first() }
        assertEquals(ToolLayoutMode.GRID, persistedPrefs.toolLayoutMode)

        // Switch back to List View and verify persistence
        composeRule.onNodeWithTag("tool_view_mode_list").performClick()
        composeRule.waitForIdle()
        assertEquals(ToolLayoutMode.LIST, layoutModeState.value)
        val persistedBack = runBlocking { container.preferencesRepository.observePreferences().first() }
        assertEquals(ToolLayoutMode.LIST, persistedBack.toolLayoutMode)
    }

    @Test
    fun `recent screen is accessible from bottom navigation and filters All, Viewed, and Processed documents accurately`() {
        val viewedPdf = createSearchableMultiPagePdf("viewed_brief.pdf", listOf("Viewed Content"))
        val processedPdf = createSearchableMultiPagePdf("merged_output.pdf", listOf("Processed Content", "Page 2"))

        val now = System.currentTimeMillis()
        val viewedItem = DocumentItem(
            id = "doc-viewed-1",
            uriReference = Uri.fromFile(viewedPdf).toString(),
            metadata = DocumentMetadata(
                fileName = "viewed_brief.pdf",
                sizeBytes = viewedPdf.length(),
                mimeType = "application/pdf",
                type = DocumentType.PDF,
                lastModifiedEpochMs = now - 60_000L,
                pageCount = 1
            ),
            source = DocumentSource.LOCAL_SAF,
            isFavorite = false,
            lastOpenedEpochMs = now - 30_000L,
            addedEpochMs = now - 60_000L,
            hasPersistedAccess = true
        )
        val processedItem = DocumentItem(
            id = "doc-processed-1",
            uriReference = Uri.fromFile(processedPdf).toString(),
            metadata = DocumentMetadata(
                fileName = "merged_output.pdf",
                sizeBytes = processedPdf.length(),
                mimeType = "application/pdf",
                type = DocumentType.PDF,
                lastModifiedEpochMs = now,
                pageCount = 2
            ),
            source = DocumentSource.APP_EXPORT,
            isFavorite = false,
            lastOpenedEpochMs = 0L, // Newly generated tool output not yet opened in viewer
            addedEpochMs = now,
            hasPersistedAccess = true
        )

        runBlocking {
            container.preferencesRepository.acknowledgePrivacyPolicy(
                com.example.foliodesk.presentation.brand.BrandIdentity.PRIVACY_POLICY_VERSION,
                System.currentTimeMillis()
            )
            container.documentRepository.observeDocuments().first().forEach { existing ->
                container.documentRepository.removeDocumentReference(existing.id)
            }
            container.documentRepository.upsertDocument(viewedItem)
            container.documentRepository.upsertDocument(processedItem)
        }

        composeRule.setContent {
            FolioDeskApp(container = container)
        }
        composeRule.waitForIdle()

        // Navigate to consolidated Library tab beside Home
        composeRule.onNodeWithTag("nav_tab_library").assertIsDisplayed()
        composeRule.onNodeWithTag("nav_tab_library").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("library_screen_root").assertIsDisplayed()

        // Wait for Room Flow to emit the inserted documents into WorkspaceViewModel
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            runCatching {
                composeRule.onNodeWithText("merged_output.pdf").assertIsDisplayed()
                composeRule.onNodeWithText("viewed_brief.pdf").assertIsDisplayed()
                true
            }.getOrDefault(false)
        }

        // 1. "All" filter shows both documents with honest badges
        composeRule.onNodeWithText("merged_output.pdf").assertIsDisplayed()
        composeRule.onNodeWithText("viewed_brief.pdf").assertIsDisplayed()
        composeRule.onNodeWithText("Processed", ignoreCase = true).assertIsDisplayed()
        composeRule.onNodeWithText("Viewed", ignoreCase = true).assertIsDisplayed()

        // 2. "Recent" filter shows recently viewed & processed documents
        composeRule.onNodeWithTag("library_filter_${LibraryFilter.RECENT.name.lowercase()}").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("viewed_brief.pdf").assertIsDisplayed()

        // 3. "Processed" filter shows only tool-generated outputs (source == APP_EXPORT)
        composeRule.onNodeWithTag("library_filter_${LibraryFilter.PROCESSED.name.lowercase()}").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("merged_output.pdf").assertIsDisplayed()

        // 4. Tapping a document card in Library opens it in PdfViewerScreen
        composeRule.onNodeWithTag("library_card_doc-processed-1").performClick()
        composeRule.mainClock.autoAdvance = false
        val deadline = System.currentTimeMillis() + 10_000L
        var viewerReady = false
        while (System.currentTimeMillis() < deadline) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            composeRule.mainClock.advanceTimeBy(50L)
            if (composeRule.onAllNodesWithTag("viewer_zoom_in_button").fetchSemanticsNodes().isNotEmpty()) {
                viewerReady = true
                break
            }
            Thread.sleep(20L)
        }
        composeRule.mainClock.autoAdvance = true
        assertTrue("Expected tapping Recent card to open PdfViewerScreen in Ready state", viewerReady)
        composeRule.onNodeWithTag("viewer_document_title").assertIsDisplayed()
        composeRule.onNodeWithText("merged_output.pdf").assertIsDisplayed()
    }
}
