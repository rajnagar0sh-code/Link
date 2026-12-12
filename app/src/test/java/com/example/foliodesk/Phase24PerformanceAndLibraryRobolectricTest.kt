package com.example.foliodesk

import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.example.foliodesk.core.shared.domain.model.DocumentItem
import com.example.foliodesk.core.shared.domain.model.DocumentMetadata
import com.example.foliodesk.core.shared.domain.model.DocumentSource
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.model.LibraryFilter
import com.example.foliodesk.core.shared.domain.viewer.PdfPanOffset
import com.example.foliodesk.core.shared.domain.viewer.PdfTextLineBox
import com.example.foliodesk.core.shared.domain.viewer.PdfTextSelectionHelper
import com.example.foliodesk.core.shared.domain.viewer.PdfViewportCalculator
import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import com.example.foliodesk.di.WorkspaceContainer
import com.example.foliodesk.platform.android.AndroidDiagnosticLogger
import com.example.foliodesk.platform.android.pdf.AndroidPdfRendererEngine
import com.example.foliodesk.platform.android.pdf.PdfOpenResult
import com.example.foliodesk.platform.android.pdf.PdfRenderedTile
import com.example.foliodesk.platform.android.pdf.PdfTileCache
import com.example.foliodesk.platform.android.pdf.PdfTileKey
import com.example.foliodesk.presentation.brand.BrandIdentity
import com.example.foliodesk.presentation.navigation.FolioDeskApp
import com.example.foliodesk.presentation.screens.PdfViewerScreen
import com.example.foliodesk.presentation.state.PdfViewerUiState
import com.example.foliodesk.presentation.state.PdfViewerViewModel
import com.example.foliodesk.presentation.theme.FolioDeskTheme
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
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
class Phase24PerformanceAndLibraryRobolectricTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)
    }

    private fun createVectorTextPdf(fileName: String, lines: List<Pair<String, Pair<Float, Float>>>): File {
        val file = File(context.cacheDir, "p24_${System.nanoTime()}_$fileName")
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.A4)
            doc.addPage(page)
            PDPageContentStream(doc, page).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA_BOLD, 16f)
                var prevX = 0f
                var prevY = 0f
                lines.forEachIndexed { idx, (text, pos) ->
                    val (x, y) = pos
                    if (idx == 0) {
                        cs.newLineAtOffset(x, y)
                    } else {
                        cs.newLineAtOffset(x - prevX, y - prevY)
                    }
                    cs.showText(text)
                    prevX = x
                    prevY = y
                }
                cs.endText()
            }
            doc.save(file)
        }
        return file
    }

    @Test
    fun `viewport supports 8x zoom with focal-point anchoring and progressive visible tile grid`() {
        assertEquals("Phase 4", BrandIdentity.RELEASE_PHASE)
        assertEquals(8.0f, PdfViewportCalculator.MAX_ZOOM, 0.001f)
        assertEquals(800, PdfViewportCalculator.zoomPercentage(PdfViewportCalculator.MAX_ZOOM))

        val viewportW = 1080f
        val viewportH = 1600f
        val pageW = 595
        val pageH = 842

        // Focal-point zoom from 1x -> 4x around an off-center focal point keeps that page coordinate anchored
        val focalX = 320f
        val focalY = 480f
        val beforePt = requireNotNull(
            PdfViewportCalculator.viewportPointToNormalizedPage(
                viewportX = focalX,
                viewportY = focalY,
                viewportWidthPx = viewportW,
                viewportHeightPx = viewportH,
                pageWidthPts = pageW,
                pageHeightPts = pageH,
                zoomScale = 1.0f,
                panOffset = PdfPanOffset.Zero
            )
        )
        val (newZoom, newPan) = PdfViewportCalculator.computeFocalPointZoomPan(
            currentZoom = 1.0f,
            targetZoom = 4.0f,
            currentPan = PdfPanOffset.Zero,
            panDeltaX = 0f,
            panDeltaY = 0f,
            focalXInViewport = focalX,
            focalYInViewport = focalY,
            viewportWidthPx = viewportW,
            viewportHeightPx = viewportH,
            pageWidthPts = pageW,
            pageHeightPts = pageH
        )
        assertEquals(4.0f, newZoom, 0.001f)

        val afterPt = requireNotNull(
            PdfViewportCalculator.viewportPointToNormalizedPage(
                viewportX = focalX,
                viewportY = focalY,
                viewportWidthPx = viewportW,
                viewportHeightPx = viewportH,
                pageWidthPts = pageW,
                pageHeightPts = pageH,
                zoomScale = newZoom,
                panOffset = newPan
            )
        )
        assertEquals("Focal X must remain anchored under zoom", beforePt.first, afterPt.first, 0.015f)
        assertEquals("Focal Y must remain anchored under zoom", beforePt.second, afterPt.second, 0.015f)

        // Progressive high-res tile plan stays null at 1x and activates with bounded visible tiles at 6x
        val planAt1x = PdfViewportCalculator.computeTilePlan(
            viewportWidthPx = viewportW,
            viewportHeightPx = viewportH,
            pageWidthPts = pageW,
            pageHeightPts = pageH,
            zoomScale = 1.0f,
            panOffset = PdfPanOffset.Zero
        )
        assertNull("1x zoom should rely on crisp full-page preview with no extra tiles", planAt1x)

        val planAt6x = PdfViewportCalculator.computeTilePlan(
            viewportWidthPx = viewportW,
            viewportHeightPx = viewportH,
            pageWidthPts = pageW,
            pageHeightPts = pageH,
            zoomScale = 6.0f,
            panOffset = PdfPanOffset.Zero
        )
        assertNotNull("6x zoom must schedule progressive high-resolution visible tiles", planAt6x)
        val tilesAt6x = planAt6x!!.tiles
        assertTrue("6x zoom tile list must be non-empty", tilesAt6x.isNotEmpty())
        assertTrue(
            "Visible tile count at 6x must be strictly bounded to viewport rather than whole page",
            tilesAt6x.size <= PdfViewportCalculator.MAX_TILES_PER_PLAN
        )
        tilesAt6x.forEach { tile ->
            assertTrue("Tile width bounded", tile.tileWidthPx in 1..PdfViewportCalculator.MAX_TILE_DIMENSION_PX)
            assertTrue("Tile height bounded", tile.tileHeightPx in 1..PdfViewportCalculator.MAX_TILE_DIMENSION_PX)
            assertTrue("Tile normalized box valid", tile.normalizedRect.width > 0f && tile.normalizedRect.height > 0f)
        }
    }

    @Test
    fun `pdf tile LRU cache enforces memory budget and safely defers recycling of displayed bitmaps`() {
        val cache = PdfTileCache(maxBytes = 1024L * 1024L) // 1 MB budget
        val bitmaps = mutableListOf<Bitmap>()

        // Each 256x256 ARGB_8888 bitmap = 256 KB; inserting 6 forces LRU eviction
        for (i in 0 until 6) {
            val bmp = Bitmap.createBitmap(256, 256, Bitmap.Config.ARGB_8888)
            bitmaps.add(bmp)
            val key = PdfTileKey(
                uriReference = "file:///sample.pdf",
                pageIndex = 0,
                col = i,
                row = 0,
                gridCols = 6,
                gridRows = 1,
                qualityBucket = 3
            )
            cache.put(
                PdfRenderedTile(
                    key = key,
                    normalizedRect = OcrBoundingBox(0f, 0f, 0.25f, 0.25f),
                    bitmap = bmp
                )
            )
        }

        val stats = cache.stats()
        assertTrue("Cache memory must stay within 1MB budget", stats.currentBytes <= 1024L * 1024L)
        assertTrue("LRU cache must evict older entries under budget pressure", stats.evictionCount >= 2L)

        // Displayed bitmap is never recycled while actively referenced by Compose
        val pinned = bitmaps.last()
        cache.evictDocument("file:///sample.pdf")
        cache.onTilesCommittedInUi(activeBitmaps = setOf(pinned))
        assertFalse("Active bitmap must not be recycled while displayed", pinned.isRecycled)

        // Once Compose commits a replacement set without `pinned`, flushing recycles it cleanly
        cache.onTilesCommittedInUi(activeBitmaps = emptySet())
        assertTrue("Retired bitmap must be recycled once no longer displayed", pinned.isRecycled)
    }

    @Test
    fun `viewer engine renders high-res region tiles directly from PDF source at 6x zoom and keeps text layer aligned`() {
        val pdfFile = createVectorTextPdf(
            fileName = "highres_zoom_test.pdf",
            lines = listOf(
                "Heading Left Column" to (72f to 740f),
                "Indented Subpoint" to (160f to 718f),
                "Right Column Block" to (360f to 740f)
            )
        )
        val uri = Uri.fromFile(pdfFile).toString()

        // Direct engine tile rendering verification
        runBlocking {
            val engine = AndroidPdfRendererEngine(context, AndroidDiagnosticLogger())
            val openResult = engine.open(uri)
            assertTrue(openResult is PdfOpenResult.Opened)
            val tileResult = engine.renderTile(
                pageIndex = 0,
                normalizedRect = OcrBoundingBox(0.10f, 0.08f, 0.45f, 0.30f),
                tileWidthPx = 512,
                tileHeightPx = 512,
                fullPageWidthPx = 6400,
                fullPageHeightPx = 9050
            )
            assertTrue("Engine must render sharp vector region tile", tileResult.isSuccess)
            val tileBitmap = tileResult.getOrThrow()
            assertEquals(512, tileBitmap.width)
            assertEquals(512, tileBitmap.height)
            tileBitmap.recycle()
            engine.close()
        }

        // Strict block grouping must NOT merge indented or multi-column lines into oversized boxes
        val line1 = PdfTextLineBox(
            lineIndex = 0,
            text = "Heading Left Column",
            charStart = 0,
            charEnd = 19,
            boundingBox = OcrBoundingBox(0.12f, 0.10f, 0.42f, 0.13f),
            wordIndices = listOf(0, 1, 2)
        )
        val indentedLine = PdfTextLineBox(
            lineIndex = 1,
            text = "Indented Subpoint",
            charStart = 20,
            charEnd = 37,
            boundingBox = OcrBoundingBox(0.27f, 0.135f, 0.55f, 0.165f),
            wordIndices = listOf(3, 4)
        )
        val rightColumnLine = PdfTextLineBox(
            lineIndex = 2,
            text = "Right Column Block",
            charStart = 38,
            charEnd = 56,
            boundingBox = OcrBoundingBox(0.60f, 0.10f, 0.88f, 0.13f),
            wordIndices = listOf(5, 6, 7)
        )
        val blocks = PdfTextSelectionHelper.groupLinesIntoBlocks(listOf(line1, indentedLine, rightColumnLine))
        assertEquals(
            "Indented and multi-column lines must remain separate tight blocks for exact native selection alignment",
            3,
            blocks.size
        )

        // ViewModel renders visible high-res tiles when zoomed to 6x inside shared container
        val container = WorkspaceContainer(context)
        val viewerVm = PdfViewerViewModel(
            container = container,
            initialDocumentId = null,
            initialUriReference = uri,
            highResDebounceMs = 15L
        )
        composeRule.setContent {
            FolioDeskTheme {
                PdfViewerScreen(
                    viewModel = viewerVm,
                    onNavigateBack = {},
                    onShareDocument = {},
                    onPickAnotherPdf = {}
                )
            }
        }
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            val s = viewerVm.uiState.value as? PdfViewerUiState.Ready
            s != null && s.renderedBitmap != null && s.isTextLayerLoaded
        }

        composeRule.waitForIdle()

        // Zoom cleanly past old 4x limit to 6x
        viewerVm.updateViewportSize(1080f, 1600f)
        viewerVm.onGestureTransform(
            panDeltaX = 0f,
            panDeltaY = 0f,
            zoomFactor = 6.0f,
            focalXInViewport = 540f,
            focalYInViewport = 800f
        )
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            val s = viewerVm.uiState.value as? PdfViewerUiState.Ready
            s != null && s.zoomScale >= 5.9f && s.visibleTiles.isNotEmpty()
        }
        composeRule.waitForIdle()
        val zoomedState = viewerVm.uiState.value as PdfViewerUiState.Ready
        assertEquals(6.0f, zoomedState.zoomScale, 0.05f)
        assertTrue("High-res vector tiles must populate at 6x zoom", zoomedState.visibleTiles.isNotEmpty())
        composeRule.onNodeWithTag("viewer_shared_page_container").assertIsDisplayed()
        composeRule.onNodeWithTag("viewer_highres_tile_layer").assertIsDisplayed()
        val firstWord = zoomedState.currentPageTextLayer!!.words.first()
        assertTrue(
            viewerVm.selectWordAt(
                pageIndex = 0,
                normX = (firstWord.boundingBox.left + firstWord.boundingBox.right) / 2f,
                normY = (firstWord.boundingBox.top + firstWord.boundingBox.bottom) / 2f
            )
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("viewer_custom_text_selection_overlay").assertIsDisplayed()

        pdfFile.delete()
    }

    @Test
    fun `home removes quick actions panel and consolidates recent plus files into unified library`() {
        val container = WorkspaceContainer(context)
        val pdfFile = createVectorTextPdf("library_report.pdf", listOf("Quarterly Report" to (72f to 740f)))
        val processedFile = createVectorTextPdf("merged_pack.pdf", listOf("Merged Pack" to (72f to 740f)))
        val now = System.currentTimeMillis()

        runBlocking {
            container.documentRepository.observeDocuments().first().forEach { existing ->
                container.documentRepository.removeDocumentReference(existing.id)
            }
            container.documentRepository.upsertDocument(
                DocumentItem(
                    id = "lib-viewed-1",
                    uriReference = Uri.fromFile(pdfFile).toString(),
                    metadata = DocumentMetadata(
                        fileName = "library_report.pdf",
                        sizeBytes = pdfFile.length(),
                        mimeType = "application/pdf",
                        type = DocumentType.PDF,
                        lastModifiedEpochMs = now - 5_000L,
                        pageCount = 1
                    ),
                    source = DocumentSource.LOCAL_SAF,
                    isFavorite = true,
                    lastOpenedEpochMs = now - 2_000L,
                    addedEpochMs = now - 5_000L,
                    hasPersistedAccess = true
                )
            )
            container.documentRepository.upsertDocument(
                DocumentItem(
                    id = "lib-processed-1",
                    uriReference = Uri.fromFile(processedFile).toString(),
                    metadata = DocumentMetadata(
                        fileName = "merged_pack.pdf",
                        sizeBytes = processedFile.length(),
                        mimeType = "application/pdf",
                        type = DocumentType.PDF,
                        lastModifiedEpochMs = now,
                        pageCount = 1
                    ),
                    source = DocumentSource.APP_EXPORT,
                    isFavorite = false,
                    lastOpenedEpochMs = 0L,
                    addedEpochMs = now,
                    hasPersistedAccess = true
                )
            )
        }

        runBlocking {
            container.preferencesRepository.acknowledgePrivacyPolicy(
                BrandIdentity.PRIVACY_POLICY_VERSION,
                System.currentTimeMillis()
            )
        }
        composeRule.setContent {
            FolioDeskApp(container = container)
        }
        composeRule.waitForIdle()

        // 1. Home must NOT contain the removed three-option Quick Actions panel
        assertTrue(composeRule.onAllNodesWithTag("quick_action_open_pdf").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithTag("quick_action_import_images").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithTag("quick_action_multi_files").fetchSemanticsNodes().isEmpty())

        // 2. Navigation must have consolidated Library tab and NO separate Recent/Files tabs
        composeRule.onNodeWithTag("nav_tab_home").assertIsDisplayed()
        composeRule.onNodeWithTag("nav_tab_library").assertIsDisplayed()
        composeRule.onNodeWithTag("nav_tab_workflows").assertIsDisplayed()
        composeRule.onNodeWithTag("nav_tab_settings").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithTag("nav_tab_recent").fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithTag("nav_tab_files").fetchSemanticsNodes().isEmpty())

        // 3. Open Library and verify unified import bar, filter chips, sort button, and documents
        composeRule.onNodeWithTag("nav_tab_library").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("library_screen_root").assertIsDisplayed()
        composeRule.onNodeWithTag("library_open_pdf_button").assertIsDisplayed()
        composeRule.onNodeWithTag("library_sort_button").assertIsDisplayed()

        composeRule.waitUntil(timeoutMillis = 8_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            runCatching {
                composeRule.onNodeWithText("library_report.pdf").assertIsDisplayed()
                composeRule.onNodeWithText("merged_pack.pdf").assertIsDisplayed()
                true
            }.getOrDefault(false)
        }

        // Filter: Processed -> shows only tool-generated output
        composeRule.onNodeWithTag("library_filter_${LibraryFilter.PROCESSED.name.lowercase()}").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("merged_pack.pdf").assertIsDisplayed()

        // Filter: Favorites -> scroll chip into view on compact width, then click
        composeRule.onNodeWithTag("library_filter_strip")
            .performScrollToNode(hasTestTag("library_filter_${LibraryFilter.FAVORITES.name.lowercase()}"))
        composeRule.onNodeWithTag("library_filter_${LibraryFilter.FAVORITES.name.lowercase()}").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("library_report.pdf").assertIsDisplayed()

        // Cycle sort order smoothly
        composeRule.onNodeWithTag("library_sort_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Name").assertIsDisplayed()

        pdfFile.delete()
        processedFile.delete()
    }
}
