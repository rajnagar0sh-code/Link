package com.example.foliodesk

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.doubleClick
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.pinch
import androidx.test.core.app.ApplicationProvider
import com.example.foliodesk.core.shared.domain.model.DocumentItem
import com.example.foliodesk.core.shared.domain.model.DocumentMetadata
import com.example.foliodesk.core.shared.domain.model.DocumentSource
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.registry.Phase1ToolCatalog
import android.text.Selection
import android.text.Spannable
import android.view.ViewGroup
import android.widget.TextView
import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import com.example.foliodesk.core.shared.ocr.OcrDetectedScript
import com.example.foliodesk.core.shared.ocr.OcrLanguageCatalog
import com.example.foliodesk.core.shared.ocr.OcrLanguageMode
import com.example.foliodesk.core.shared.ocr.OcrModelDownloadResult
import com.example.foliodesk.core.shared.ocr.OcrModelInstallState
import com.example.foliodesk.core.shared.ocr.OcrPageResult
import com.example.foliodesk.core.shared.ocr.OcrPageScriptDetection
import com.example.foliodesk.core.shared.ocr.OcrProcessingEngine
import com.example.foliodesk.core.shared.ocr.OcrProcessingRequest
import com.example.foliodesk.core.shared.ocr.OcrProcessingResult
import com.example.foliodesk.core.shared.ocr.OcrScriptDetectionRequest
import com.example.foliodesk.core.shared.ocr.OcrTextLine
import com.example.foliodesk.core.shared.ocr.OcrTextSource
import com.example.foliodesk.core.shared.ocr.OcrTextWord
import com.example.foliodesk.core.shared.processing.PdfOperationSpec
import com.example.foliodesk.core.shared.processing.ProcessingError
import com.example.foliodesk.core.shared.processing.ProcessingRequest
import com.example.foliodesk.core.shared.processing.ProcessingResult
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.example.foliodesk.di.WorkspaceContainer
import com.example.foliodesk.platform.android.ocr.AndroidOcrModelManager
import com.example.foliodesk.platform.android.ocr.OcrModelDownloader
import com.example.foliodesk.platform.android.pdf.PdfSearchState
import com.example.foliodesk.platform.android.pdf.PositionedPdfTextExtractor
import com.example.foliodesk.presentation.screens.PdfOperationScreen
import com.example.foliodesk.presentation.screens.PdfViewerScreen
import com.example.foliodesk.presentation.state.OperationExecutionPhase
import com.example.foliodesk.presentation.state.PdfOperationViewModel
import com.example.foliodesk.presentation.state.PdfViewerUiState
import com.example.foliodesk.presentation.state.PdfViewerViewModel
import com.example.foliodesk.presentation.theme.FolioDeskTheme
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase22OcrAndSmartReaderRobolectricTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var context: Context
    private lateinit var workDir: File
    private lateinit var tessRootDir: File

    private val silentLogger = object : DiagnosticLogger {
        override fun info(tag: String, message: String) = Unit
        override fun warn(tag: String, message: String) = Unit
        override fun error(tag: String, message: String) = Unit
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)
        workDir = File(context.cacheDir, "phase22_test_${System.nanoTime()}").apply { mkdirs() }
        tessRootDir = File(workDir, "tesseract").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        workDir.deleteRecursively()
    }

    /**
     * Deterministic fake OcrProcessingEngine used strictly in JVM/Robolectric tests where
     * Android native JNI Tesseract `.so` libraries cannot execute on Linux JVM.
     * Exercises the entire real PDFBox rendering, OcrPdfOperation, SearchablePdfTextLayerWriter
     * (with real Noto Unicode TTF fonts), PdfBoxOutputVerifier, and PositionedPdfTextExtractor pipeline.
     */
    private class DeterministicOcrEngine(
        private val scriptProvider: suspend (OcrScriptDetectionRequest) -> OcrPageScriptDetection = { req ->
            OcrPageScriptDetection(
                pageIndex = req.pageIndex,
                detectedScripts = listOf(OcrDetectedScript("Latin", 0.92f, "eng"))
            )
        },
        private val provider: suspend (OcrProcessingRequest) -> OcrProcessingResult
    ) : OcrProcessingEngine {
        override val engineName: String = "DeterministicTestOcrEngine"
        val invokedPages = mutableListOf<Int>()
        override suspend fun detectPageScripts(request: OcrScriptDetectionRequest): OcrPageScriptDetection =
            scriptProvider(request)

        override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult {
            invokedPages.add(request.pageIndex)
            return provider(request)
        }
    }

    private fun buildWordPageResult(
        pageIndex: Int,
        wordsSpec: List<Triple<String, Int, OcrBoundingBox>>,
        confidence: Float = 94f
    ): OcrPageResult {
        val words = wordsSpec.map { (text, lineIdx, box) ->
            OcrTextWord(text = text, boundingBox = box, confidence = confidence, lineIndex = lineIdx)
        }
        val lines = words.groupBy { it.lineIndex }.toSortedMap().map { (lineIdx, lineWords) ->
            OcrTextLine(
                lineIndex = lineIdx,
                text = lineWords.joinToString(" ") { it.text },
                boundingBox = OcrBoundingBox.merge(lineWords.map { it.boundingBox })!!,
                words = lineWords
            )
        }
        val fullText = lines.joinToString("\n") { it.text }
        return OcrPageResult(
            pageIndex = pageIndex,
            fullText = fullText,
            words = words,
            lines = lines,
            averageConfidence = confidence,
            source = OcrTextSource.OCR
        )
    }

    private fun createScannedImagePagePdf(
        name: String,
        pageCount: Int = 1,
        rotations: List<Int> = List(pageCount) { 0 },
        cropBox: PDRectangle? = null
    ): File {
        val file = File(workDir, name)
        PDDocument().use { doc ->
            val sampleBmp = Bitmap.createBitmap(160, 220, Bitmap.Config.ARGB_8888).apply {
                Canvas(this).drawColor(Color.rgb(248, 246, 240))
            }
            try {
                repeat(pageCount) { idx ->
                    val page = PDPage(PDRectangle.A4)
                    page.rotation = rotations.getOrElse(idx) { 0 }
                    if (cropBox != null) {
                        page.cropBox = cropBox
                    }
                    doc.addPage(page)
                    val xImg = LosslessFactory.createFromImage(doc, sampleBmp)
                    PDPageContentStream(doc, page).use { cs ->
                        val box = page.cropBox ?: page.mediaBox
                        cs.drawImage(xImg, box.lowerLeftX, box.lowerLeftY, box.width, box.height)
                    }
                }
                doc.save(file)
            } finally {
                if (!sampleBmp.isRecycled) sampleBmp.recycle()
            }
        }
        return file
    }

    private fun createMixedDigitalAndScannedPdf(name: String): File {
        val file = File(workDir, name)
        PDDocument().use { doc ->
            // Page 0: digital embedded text page
            val digitalPage = PDPage(PDRectangle.A4)
            doc.addPage(digitalPage)
            PDPageContentStream(doc, digitalPage).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA, 14f)
                cs.newLineAtOffset(64f, 720f)
                cs.showText("Digital Embedded Ledger Summary Quarter Four Verified")
                cs.endText()
            }

            // Page 1: image-only scanned page (no text stream)
            val scannedPage = PDPage(PDRectangle.A4)
            doc.addPage(scannedPage)
            val bmp = Bitmap.createBitmap(120, 160, Bitmap.Config.ARGB_8888).apply {
                Canvas(this).drawColor(Color.WHITE)
            }
            try {
                val xImg = LosslessFactory.createFromImage(doc, bmp)
                PDPageContentStream(doc, scannedPage).use { cs ->
                    cs.drawImage(xImg, 0f, 0f, PDRectangle.A4.width, PDRectangle.A4.height)
                }
            } finally {
                if (!bmp.isRecycled) bmp.recycle()
            }
            doc.save(file)
        }
        return file
    }

    private fun createDocumentItem(file: File, pageCount: Int): DocumentItem {
        val uriRef = Uri.fromFile(file).toString()
        return DocumentItem(
            id = UUID.nameUUIDFromBytes(uriRef.toByteArray()).toString(),
            uriReference = uriRef,
            metadata = DocumentMetadata(
                fileName = file.name,
                sizeBytes = file.length(),
                mimeType = "application/pdf",
                type = DocumentType.PDF,
                lastModifiedEpochMs = file.lastModified(),
                pageCount = pageCount
            ),
            source = DocumentSource.LOCAL_SAF,
            hasPersistedAccess = true
        )
    }

    private fun createPreInstalledModelManager(
        installedCodes: Set<String> = setOf("eng", "hin", "ben", OcrLanguageCatalog.OSD_MODEL.code)
    ): AndroidOcrModelManager {
        val fakeBinaryBytes = ByteArray(256) { i -> ((i * 31 + 7) and 0xFF).toByte() }
        val downloader = object : OcrModelDownloader {
            override suspend fun downloadToFile(
                url: String,
                destinationFile: File,
                expectedSizeBytes: Long,
                onProgress: suspend (Float, Long, Long) -> Unit
            ): Result<Long> {
                onProgress(0.5f, 128L, 256L)
                destinationFile.writeBytes(fakeBinaryBytes)
                onProgress(1f, 256L, 256L)
                return Result.success(256L)
            }
        }
        val manager = AndroidOcrModelManager(
            context = context,
            logger = silentLogger,
            downloader = downloader,
            rootParentDir = File(tessRootDir, "mgr_${System.nanoTime()}"),
            enforceMinimumSizeBytes = false
        )
        runBlocking {
            installedCodes.forEach { code ->
                val model = requireNotNull(OcrLanguageCatalog.findModel(code)) { "Unknown model $code" }
                val res = manager.downloadModel(model)
                assertTrue("Pre-install failed for $code: $res", res is OcrModelDownloadResult.Success)
            }
        }
        return manager
    }

    private fun awaitViewerReady(viewModel: PdfViewerViewModel): PdfViewerUiState.Ready {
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
        return checkNotNull(ready) { "Expected Ready viewer state, got ${viewModel.uiState.value}" }
    }

    @Test
    fun `ocr model manager handles on-demand download, progress, offline persistence, corruption rejection, retry, tamper detection, and deletion`() = runBlocking {
        val downloadAttempts = AtomicInteger(0)
        var mode = "html_error"

        val downloader = object : OcrModelDownloader {
            override suspend fun downloadToFile(
                url: String,
                destinationFile: File,
                expectedSizeBytes: Long,
                onProgress: suspend (Float, Long, Long) -> Unit
            ): Result<Long> {
                downloadAttempts.incrementAndGet()
                return when (mode) {
                    "html_error" -> {
                        destinationFile.writeText("<!DOCTYPE html><html><body>404 Not Found</body></html>")
                        Result.success(destinationFile.length())
                    }

                    "network_drop" -> {
                        destinationFile.writeBytes(ByteArray(32) { 1 })
                        Result.failure(IOException("Connection reset by peer"))
                    }

                    else -> {
                        val payload = ByteArray(512) { idx -> ((idx * 17 + 3) and 0xFF).toByte() }
                        onProgress(0.4f, 200L, 512L)
                        destinationFile.writeBytes(payload)
                        onProgress(1f, 512L, 512L)
                        Result.success(payload.size.toLong())
                    }
                }
            }
        }

        val packRoot = File(tessRootDir, "lifecycle_${System.nanoTime()}")
        val manager = AndroidOcrModelManager(
            context = context,
            logger = silentLogger,
            downloader = downloader,
            rootParentDir = packRoot,
            enforceMinimumSizeBytes = false
        )

        val eng = OcrLanguageCatalog.findModel("eng")!!

        // 1. Initially not installed
        assertFalse(manager.isInstalled(eng))
        assertEquals(listOf(eng), manager.missingModels(listOf(eng)))

        // 2. HTML error page rejected as CORRUPTED and .part temp file cleaned up
        val htmlRes = manager.downloadModel(eng)
        assertTrue(htmlRes is OcrModelDownloadResult.Failure)
        assertFalse(manager.isInstalled(eng))
        val partFile = File(packRoot, "tessdata/eng.traineddata.part")
        assertFalse("Temp .part file must be cleaned on invalid download", partFile.exists())
        val corruptedInfo = manager.observeModels().first().first { it.code == "eng" }
        assertEquals(OcrModelInstallState.CORRUPTED, corruptedInfo.state)

        // 3. Interrupted network error enters ERROR state cleanly
        mode = "network_drop"
        val dropRes = manager.downloadModel(eng)
        assertTrue(dropRes is OcrModelDownloadResult.Failure)
        assertFalse(partFile.exists())
        val errorInfo = manager.observeModels().first().first { it.code == "eng" }
        assertEquals(OcrModelInstallState.ERROR, errorInfo.state)

        // 4. Retry succeeds with progress and SHA-256 checksum
        mode = "valid"
        val progressEvents = mutableListOf<Float>()
        val successRes = manager.downloadModel(eng) { frac, _, _ ->
            progressEvents.add(frac)
        }
        assertTrue(successRes is OcrModelDownloadResult.Success)
        assertTrue("Progress callbacks should be emitted", progressEvents.isNotEmpty())
        assertTrue(manager.isInstalled(eng))
        assertTrue(manager.missingModels(listOf(eng)).isEmpty())

        // 5. Re-calling downloadModel when already installed works offline without hitting downloader again
        val attemptsBeforeOfflineCheck = downloadAttempts.get()
        val offlineRes = manager.downloadModel(eng)
        assertTrue(offlineRes is OcrModelDownloadResult.Success)
        assertEquals(
            "Already-installed pack must not trigger a second network download",
            attemptsBeforeOfflineCheck,
            downloadAttempts.get()
        )

        // 6. Tampering with installed file is caught by SHA-256 sidecar integrity verification
        val installedFile = File(packRoot, "tessdata/eng.traineddata")
        assertTrue(installedFile.exists())
        installedFile.writeBytes(ByteArray(512) { 42 })
        assertFalse("Tampered file must fail SHA-256 integrity check", manager.verifyModelIntegrity(eng))
        manager.refreshModelStates()
        assertEquals(
            OcrModelInstallState.CORRUPTED,
            manager.observeModels().first().first { it.code == "eng" }.state
        )

        // 7. Deletion removes model and returns to NOT_INSTALLED
        assertTrue(manager.deleteModel(eng))
        assertFalse(installedFile.exists())
        assertEquals(
            OcrModelInstallState.NOT_INSTALLED,
            manager.observeModels().first().first { it.code == "eng" }.state
        )
    }

    @Test
    fun `end-to-end OCR embeds verified invisible Unicode text for English, Hindi, and Bengali without modifying source PDF`() = runBlocking {
        val scannedPdf = createScannedImagePagePdf("multilingual_scan.pdf", pageCount = 2)
        val originalBytes = scannedPdf.readBytes()

        val ocrEngine = DeterministicOcrEngine { req ->
            when (req.pageIndex) {
                0 -> OcrProcessingResult.Success(
                    buildWordPageResult(
                        pageIndex = 0,
                        wordsSpec = listOf(
                            Triple("Quarterly", 0, OcrBoundingBox(0.10f, 0.14f, 0.28f, 0.18f)),
                            Triple("Report", 0, OcrBoundingBox(0.30f, 0.14f, 0.44f, 0.18f)),
                            Triple("हिन्दी", 1, OcrBoundingBox(0.10f, 0.34f, 0.25f, 0.39f)),
                            Triple("दस्तावेज़", 1, OcrBoundingBox(0.27f, 0.34f, 0.48f, 0.39f)),
                            Triple("परीक्षण", 1, OcrBoundingBox(0.50f, 0.34f, 0.68f, 0.39f))
                        )
                    )
                )

                else -> OcrProcessingResult.Success(
                    buildWordPageResult(
                        pageIndex = 1,
                        wordsSpec = listOf(
                            Triple("বাংলা", 0, OcrBoundingBox(0.12f, 0.72f, 0.26f, 0.76f)),
                            Triple("নথি", 0, OcrBoundingBox(0.28f, 0.72f, 0.38f, 0.76f)),
                            Triple("অনুসন্ধান", 0, OcrBoundingBox(0.40f, 0.72f, 0.64f, 0.76f)),
                            Triple("Verified", 1, OcrBoundingBox(0.12f, 0.80f, 0.30f, 0.84f))
                        )
                    )
                )
            }
        }

        val container = WorkspaceContainer(
            context = context,
            ocrModelManagerOverride = createPreInstalledModelManager(),
            ocrProcessingEngineOverride = ocrEngine
        )

        val request = ProcessingRequest(
            requestId = "ocr-multilingual-1",
            toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
            inputs = listOf(createDocumentItem(scannedPdf, 2)),
            operationSpec = PdfOperationSpec.OcrPdfSpec(
                languageMode = OcrLanguageMode.MANUAL,
                manualLanguageCodes = listOf("eng", "hin", "ben"),
                forceReOcrEmbeddedPages = false,
                outputBaseName = "multilingual_ocr_out"
            ),
            createdEpochMs = System.currentTimeMillis()
        )

        // Verify GlyphlessUnicodeTtfBuilder loads cleanly in PDFBox and encodes English, Devanagari & Bengali
        PDDocument().use { fontCheckDoc ->
            val ttfBytes = com.example.foliodesk.platform.android.ocr.GlyphlessUnicodeTtfBuilder.defaultTtfBytes()
            val ocrFont = com.tom_roush.pdfbox.pdmodel.font.PDType0Font.load(fontCheckDoc, ttfBytes.inputStream(), true)
            assertTrue("Latin encode failed", runCatching { ocrFont.encode("Quarterly") }.isSuccess)
            assertTrue("Devanagari encode failed", runCatching { ocrFont.encode("हिन्दी दस्तावेज़") }.isSuccess)
            assertTrue("Bengali encode failed", runCatching { ocrFont.encode("বাংলা অনুসন্ধান") }.isSuccess)
        }

        val result = container.processingEngine.submit(request)
        assertTrue("Expected verified OCR Success, got $result", result is ProcessingResult.Success)
        val success = result as ProcessingResult.Success
        assertEquals(2, success.verifiedPageCount)
        val summary = requireNotNull(success.ocrSummary)
        assertEquals(2, summary.ocrProcessedPages)
        assertEquals(0, summary.embeddedTextPreservedPages)
        assertEquals(9, summary.recognizedWordCount)

        // Original PDF must remain byte-for-byte untouched
        assertTrue(
            "Source scanned PDF must never be modified or overwritten",
            originalBytes.contentEquals(scannedPdf.readBytes())
        )

        // Reopen generated PDF independently and confirm exact Unicode extractability with zero \uFFFD corruption
        val outputFile = File(Uri.parse(success.artifacts.first().uriReference).path!!)
        assertTrue(outputFile.exists())
        assertNotEquals(scannedPdf.absolutePath, outputFile.absolutePath)

        PDDocument.load(outputFile).use { outDoc ->
            assertEquals(2, outDoc.numberOfPages)
            val fullExtracted = PDFTextStripper().getText(outDoc)
            assertFalse("Extracted Unicode text must contain zero replacement characters", fullExtracted.contains('\uFFFD'))
            assertTrue("Missing English text in: $fullExtracted", fullExtracted.contains("Quarterly"))
            assertTrue("Missing Hindi Devanagari text in: $fullExtracted", fullExtracted.contains("हिन्दी"))
            assertTrue("Missing Hindi word in: $fullExtracted", fullExtracted.contains("दस्तावेज़"))
            assertTrue("Missing Bengali text in: $fullExtracted", fullExtracted.contains("বাংলা"))
            assertTrue("Missing Bengali word in: $fullExtracted", fullExtracted.contains("অনুসন্ধান"))

            // Extract structured coordinates via PositionedPdfTextExtractor
            val layers = PositionedPdfTextExtractor().extractAllPageLayers(outDoc)
            assertEquals(2, layers.size)
            val bengaliWord = layers[1].words.firstOrNull { it.text.contains("অনুসন্ধান") }
            assertNotNull("Bengali word must be extracted with bounding box", bengaliWord)
            assertTrue(
                "Lower-page Bengali word top coordinate should round-trip near 0.72, was ${bengaliWord!!.boundingBox}",
                bengaliWord.boundingBox.top in 0.62f..0.82f
            )
        }
    }

    @Test
    fun `mixed digital and scanned PDF preserves digital page by default and supports force re-OCR, rotations, cropBox, blank, missing pack, corrupt PDF, and cancellation`() = runBlocking {
        // 1. Mixed digital + scanned PDF
        val mixedPdf = createMixedDigitalAndScannedPdf("mixed_doc.pdf")
        val mixedEngine = DeterministicOcrEngine { req ->
            OcrProcessingResult.Success(
                buildWordPageResult(
                    pageIndex = req.pageIndex,
                    wordsSpec = listOf(
                        Triple("ScannedPageToken", 0, OcrBoundingBox(0.15f, 0.25f, 0.55f, 0.30f))
                    )
                )
            )
        }
        val container = WorkspaceContainer(
            context = context,
            ocrModelManagerOverride = createPreInstalledModelManager(setOf("eng")),
            ocrProcessingEngineOverride = mixedEngine
        )

        // Inspection classifies page 0 digital, page 1 scanned
        val inspection = container.ocrPdfOperation.inspectDocument(Uri.fromFile(mixedPdf).toString()).getOrThrow()
        assertTrue(inspection.isMixedContent)
        assertEquals(setOf(0), inspection.embeddedTextPageIndices)
        assertEquals(setOf(1), inspection.scannedPageIndices)

        val defaultMixedResult = container.processingEngine.submit(
            ProcessingRequest(
                requestId = "mixed-default",
                toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
                inputs = listOf(createDocumentItem(mixedPdf, 2)),
                operationSpec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.MANUAL,
                    manualLanguageCodes = listOf("eng"),
                    forceReOcrEmbeddedPages = false
                ),
                createdEpochMs = 1L
            )
        )
        assertTrue(defaultMixedResult is ProcessingResult.Success)
        val mixedSummary = (defaultMixedResult as ProcessingResult.Success).ocrSummary!!
        assertEquals(1, mixedSummary.embeddedTextPreservedPages)
        assertEquals(1, mixedSummary.ocrProcessedPages)
        assertEquals("Only scanned page index 1 should have been sent to OCR", listOf(1), mixedEngine.invokedPages)

        // Force re-OCR processes both pages
        mixedEngine.invokedPages.clear()
        val forceResult = container.processingEngine.submit(
            ProcessingRequest(
                requestId = "mixed-force",
                toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
                inputs = listOf(createDocumentItem(mixedPdf, 2)),
                operationSpec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.MANUAL,
                    manualLanguageCodes = listOf("eng"),
                    forceReOcrEmbeddedPages = true
                ),
                createdEpochMs = 2L
            )
        )
        assertTrue(forceResult is ProcessingResult.Success)
        assertEquals(listOf(0, 1), mixedEngine.invokedPages)

        // 2. Rotated (90, 180, 270) + non-zero cropBox coordinate round-trip + blank page
        val rotatedPdf = createScannedImagePagePdf(
            name = "rotated_cropbox.pdf",
            pageCount = 4,
            rotations = listOf(90, 180, 270, 0),
            cropBox = PDRectangle(40f, 60f, 480f, 680f)
        )
        val rotEngine = DeterministicOcrEngine { req ->
            if (req.pageIndex == 3) {
                // Blank page with zero recognized words
                OcrProcessingResult.Success(
                    OcrPageResult(pageIndex = 3, fullText = "", words = emptyList(), lines = emptyList())
                )
            } else {
                OcrProcessingResult.Success(
                    buildWordPageResult(
                        pageIndex = req.pageIndex,
                        wordsSpec = listOf(
                            Triple("RotatedMark${req.pageIndex}", 0, OcrBoundingBox(0.18f, 0.22f, 0.42f, 0.27f))
                        )
                    )
                )
            }
        }
        val rotContainer = WorkspaceContainer(
            context = context,
            ocrModelManagerOverride = createPreInstalledModelManager(setOf("eng")),
            ocrProcessingEngineOverride = rotEngine
        )
        val rotResult = rotContainer.processingEngine.submit(
            ProcessingRequest(
                requestId = "rot-crop-test",
                toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
                inputs = listOf(createDocumentItem(rotatedPdf, 4)),
                operationSpec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.MANUAL,
                    manualLanguageCodes = listOf("eng")
                ),
                createdEpochMs = 3L
            )
        )
        assertTrue("Rotated/cropBox/blank OCR should verify cleanly, got $rotResult", rotResult is ProcessingResult.Success)
        val rotSuccess = rotResult as ProcessingResult.Success
        assertEquals(1, rotSuccess.ocrSummary!!.blankOrEmptyPages)

        val rotOutFile = rotContainer.pdfFileIo.materializeInput(
            rotSuccess.artifacts.first().uriReference,
            workDir,
            "rot_crop_verify"
        ).getOrThrow()
        PDDocument.load(rotOutFile).use { doc ->
            assertEquals(listOf(90, 180, 270, 0), (0 until 4).map { doc.getPage(it).rotation })
            val layers = PositionedPdfTextExtractor().extractAllPageLayers(doc)
            for (p in 0..2) {
                val word = layers[p].words.firstOrNull { it.text.contains("RotatedMark$p") }
                assertNotNull("Expected RotatedMark$p on page $p", word)
                assertTrue(
                    "Page $p (rot=${doc.getPage(p).rotation}) upright left=${word!!.boundingBox.left} top=${word.boundingBox.top}",
                    word.boundingBox.left in 0.05f..0.45f && word.boundingBox.top in 0.08f..0.42f
                )
            }
        }

        // 3. Missing language pack fails honestly with MissingOcrModels consent error
        val missingPackRes = container.processingEngine.submit(
            ProcessingRequest(
                requestId = "missing-pack",
                toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
                inputs = listOf(createDocumentItem(mixedPdf, 2)),
                operationSpec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.MANUAL,
                    manualLanguageCodes = listOf("hin")
                ),
                createdEpochMs = 4L
            )
        )
        assertTrue(missingPackRes is ProcessingResult.Failure)
        assertTrue((missingPackRes as ProcessingResult.Failure).error is ProcessingError.MissingOcrModels)

        // 4. Corrupted PDF fails honestly
        val corruptFile = File(workDir, "corrupt_scan.pdf").apply { writeText("NOT A VALID PDF FILE") }
        val corruptRes = container.processingEngine.submit(
            ProcessingRequest(
                requestId = "corrupt-ocr",
                toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
                inputs = listOf(createDocumentItem(corruptFile, 1)),
                operationSpec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.MANUAL,
                    manualLanguageCodes = listOf("eng")
                ),
                createdEpochMs = 5L
            )
        )
        assertTrue(corruptRes is ProcessingResult.Failure)

        // 5. Mid-job cancellation stops cleanly without leaving partial output behind
        val startedFirstPage = CompletableDeferred<Unit>()
        val slowEngine = DeterministicOcrEngine { req ->
            startedFirstPage.complete(Unit)
            delay(5_000L)
            OcrProcessingResult.Success(OcrPageResult(req.pageIndex, "", emptyList(), emptyList()))
        }
        val cancelContainer = WorkspaceContainer(
            context = context,
            ocrModelManagerOverride = createPreInstalledModelManager(setOf("eng")),
            ocrProcessingEngineOverride = slowEngine
        )
        val exportsDir = File(context.filesDir, "exports")
        val beforeCancelFiles = exportsDir.listFiles()?.map { it.name }?.toSet().orEmpty()
        val cancelJob = launch(Dispatchers.IO) {
            try {
                cancelContainer.processingEngine.submit(
                    ProcessingRequest(
                        requestId = "cancel-ocr-job",
                        toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
                        inputs = listOf(createDocumentItem(rotatedPdf, 4)),
                        operationSpec = PdfOperationSpec.OcrPdfSpec(
                            languageMode = OcrLanguageMode.MANUAL,
                            manualLanguageCodes = listOf("eng"),
                            outputBaseName = "cancelled_partial_ocr"
                        ),
                        createdEpochMs = 6L
                    )
                )
            } catch (_: CancellationException) {
                // expected
            }
        }
        startedFirstPage.await()
        cancelJob.cancelAndJoin()
        val afterCancelFiles = exportsDir.listFiles()?.map { it.name }?.toSet().orEmpty()
        val newLeftovers = (afterCancelFiles - beforeCancelFiles).filter { it.contains("cancelled_partial_ocr") }
        assertTrue("Cancelled OCR must not leave partial output behind: $newLeftovers", newLeftovers.isEmpty())
    }

    @Test
    fun `smart reader supports selectable multilingual text copy to clipboard, exact lower-page search focus and highlighting, and Run OCR CTA on textless PDF`() {
        // Generate a real OCR-searchable 2-page PDF containing English, Hindi, and Bengali text
        val scannedPdf = createScannedImagePagePdf("reader_ocr_source.pdf", pageCount = 2)
        val ocrEngine = DeterministicOcrEngine { req ->
            when (req.pageIndex) {
                0 -> OcrProcessingResult.Success(
                    buildWordPageResult(
                        pageIndex = 0,
                        wordsSpec = listOf(
                            Triple("Executive", 0, OcrBoundingBox(0.10f, 0.14f, 0.28f, 0.18f)),
                            Triple("Briefing", 0, OcrBoundingBox(0.30f, 0.14f, 0.45f, 0.18f)),
                            Triple("हिन्दी", 1, OcrBoundingBox(0.10f, 0.28f, 0.24f, 0.33f)),
                            Triple("सारांश", 1, OcrBoundingBox(0.26f, 0.28f, 0.42f, 0.33f)),
                            Triple("UnselectedFooter", 2, OcrBoundingBox(0.10f, 0.86f, 0.38f, 0.90f))
                        )
                    )
                )

                else -> OcrProcessingResult.Success(
                    buildWordPageResult(
                        pageIndex = 1,
                        wordsSpec = listOf(
                            Triple("TopHeading", 0, OcrBoundingBox(0.10f, 0.10f, 0.32f, 0.14f)),
                            Triple("বাংলা", 1, OcrBoundingBox(0.55f, 0.78f, 0.70f, 0.83f)),
                            Triple("অনুসন্ধান", 1, OcrBoundingBox(0.72f, 0.78f, 0.92f, 0.83f)),
                            Triple("TargetMatch", 2, OcrBoundingBox(0.58f, 0.85f, 0.86f, 0.89f))
                        )
                    )
                )
            }
        }
        val container = WorkspaceContainer(
            context = context,
            ocrModelManagerOverride = createPreInstalledModelManager(),
            ocrProcessingEngineOverride = ocrEngine
        )
        val ocrRes = runBlocking {
            container.processingEngine.submit(
                ProcessingRequest(
                    requestId = "reader-ocr-gen",
                    toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
                    inputs = listOf(createDocumentItem(scannedPdf, 2)),
                    operationSpec = PdfOperationSpec.OcrPdfSpec(
                        languageMode = OcrLanguageMode.MANUAL,
                        manualLanguageCodes = listOf("eng", "hin", "ben")
                    ),
                    createdEpochMs = System.currentTimeMillis()
                )
            )
        } as ProcessingResult.Success
        val searchableUri = ocrRes.artifacts.first().uriReference

        var runOcrTriggeredUri: String? = null
        val viewerViewModel = PdfViewerViewModel(
            container = container,
            initialDocumentId = null,
            initialUriReference = searchableUri,
            highResDebounceMs = 10L
        )
        awaitViewerReady(viewerViewModel)

        composeRule.setContent {
            FolioDeskTheme {
                PdfViewerScreen(
                    viewModel = viewerViewModel,
                    onNavigateBack = {},
                    onShareDocument = {},
                    onPickAnotherPdf = {},
                    onRunOcrForCurrentDocument = { _, uri -> runOcrTriggeredUri = uri }
                )
            }
        }

        // Wait until positioned text layer is loaded
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            (viewerViewModel.uiState.value as? PdfViewerUiState.Ready)?.isTextLayerLoaded == true
        }
        val readyWithText = viewerViewModel.uiState.value as PdfViewerUiState.Ready
        assertTrue("OCR text layer must be loaded and selectable", readyWithText.hasSearchableText)
        assertTrue(readyWithText.currentPageTextLayer!!.words.size >= 4)

        // 1. Geometry-accurate custom text selection & system clipboard copy
        composeRule.waitForIdle()
        val executiveWord = readyWithText.currentPageTextLayer!!.words.first { it.text.contains("Executive") }
        val selected = viewerViewModel.selectWordAt(
            pageIndex = 0,
            normX = (executiveWord.boundingBox.left + executiveWord.boundingBox.right) / 2f,
            normY = (executiveWord.boundingBox.top + executiveWord.boundingBox.bottom) / 2f
        )
        assertTrue("Expected geometry-accurate word selection for Executive", selected)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("viewer_custom_text_selection_overlay").assertIsDisplayed()
        composeRule.onNodeWithTag("viewer_selection_action_bar").assertIsDisplayed()
        composeRule.onNodeWithTag("viewer_selection_copy_button").performClick()
        composeRule.waitForIdle()

        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val copied = clipboard.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
        assertTrue("Clipboard must contain English selected text: $copied", copied.contains("Executive"))
        assertFalse("Clipboard must NOT include unselected footer word: $copied", copied.contains("UnselectedFooter"))
        viewerViewModel.clearTextSelection()

        // 2. Search for Bengali term located in lower-right area of Page 2 in Single Page mode -> navigates, zooms, pans, highlights
        viewerViewModel.setPageLayoutMode(com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode.SINGLE_PAGE)
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("viewer_action_search").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("viewer_search_input").performTextInput("অনুসন্ধান")
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            val s = viewerViewModel.uiState.value as? PdfViewerUiState.Ready
            s != null &&
                s.searchState is PdfSearchState.Results &&
                s.currentPageIndex == 1 &&
                s.zoomScale >= 1.80f &&
                s.activeSearchMatchBoxesOnCurrentPage.isNotEmpty()
        }
        val focusedState = viewerViewModel.uiState.value as PdfViewerUiState.Ready
        assertEquals(1, focusedState.currentPageIndex)
        assertTrue("Search focus must zoom in to at least 1.8x, was ${focusedState.zoomScale}", focusedState.zoomScale >= 1.80f)
        assertTrue(
            "Search focus on lower-page Bengali box must pan vertically downward (panY < 0), was ${focusedState.panOffset.y}",
            focusedState.panOffset.y < 0f
        )
        assertTrue(focusedState.activeSearchMatchBoxesOnCurrentPage.isNotEmpty())

        // 3. Switch to scanned textless PDF -> verify NoSearchableText + one-tap "Run OCR" CTA
        val textlessPdf = createScannedImagePagePdf("unprocessed_scan.pdf", pageCount = 1)
        val textlessUri = Uri.fromFile(textlessPdf).toString()
        viewerViewModel.switchDocument(null, textlessUri)
        awaitViewerReady(viewerViewModel)
        viewerViewModel.toggleSearchPanel(true)
        viewerViewModel.updateSearchQuery("Invoice")

        composeRule.waitUntil(timeoutMillis = 8_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            (viewerViewModel.uiState.value as? PdfViewerUiState.Ready)?.searchState is PdfSearchState.NoSearchableText
        }
        composeRule.onNodeWithTag("viewer_no_searchable_text").assertIsDisplayed()
        composeRule.onNodeWithTag("viewer_no_searchable_text_run_ocr").assertIsDisplayed()
        composeRule.onNodeWithTag("viewer_no_searchable_text_run_ocr").performClick()
        composeRule.waitForIdle()
        assertEquals(textlessUri, runOcrTriggeredUri)
    }

    @Test
    fun `ocr operation screen supports language selection, pack download, mixed-content inspection, and verified execution`() {
        val mixedPdf = createMixedDigitalAndScannedPdf("ui_mixed_ocr.pdf")
        val fakeDownloader = object : OcrModelDownloader {
            override suspend fun downloadToFile(
                url: String,
                destinationFile: File,
                expectedSizeBytes: Long,
                onProgress: suspend (Float, Long, Long) -> Unit
            ): Result<Long> {
                destinationFile.writeBytes(ByteArray(256) { ((it * 13 + 5) and 0xFF).toByte() })
                onProgress(1f, 256L, 256L)
                return Result.success(256L)
            }
        }
        val modelManager = AndroidOcrModelManager(
            context = context,
            logger = silentLogger,
            downloader = fakeDownloader,
            rootParentDir = File(tessRootDir, "ui_pack_${System.nanoTime()}"),
            enforceMinimumSizeBytes = false
        )
        val ocrEngine = DeterministicOcrEngine { req ->
            OcrProcessingResult.Success(
                buildWordPageResult(
                    pageIndex = req.pageIndex,
                    wordsSpec = listOf(
                        Triple("RecognizedScan", 0, OcrBoundingBox(0.15f, 0.25f, 0.45f, 0.30f)),
                        Triple("हिन्दी", 0, OcrBoundingBox(0.47f, 0.25f, 0.65f, 0.30f))
                    )
                )
            )
        }
        val container = WorkspaceContainer(
            context = context,
            ocrModelManagerOverride = modelManager,
            ocrProcessingEngineOverride = ocrEngine
        )
        val opViewModel = PdfOperationViewModel(
            container = container,
            toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
            initialDocumentId = null,
            initialUriReference = Uri.fromFile(mixedPdf).toString()
        )

        composeRule.setContent {
            FolioDeskTheme {
                PdfOperationScreen(
                    viewModel = opViewModel,
                    workspaceDocuments = emptyList(),
                    onNavigateBack = {},
                    onOpenInViewer = { _, _ -> },
                    onShareDocument = {}
                )
            }
        }

        // Wait for PDF inspection + mixed-content analysis
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            opViewModel.uiState.value.ocrInspection != null
        }

        // Switch to Manual mode and select English + Hindi -> eng+hin
        opViewModel.setOcrLanguageMode(OcrLanguageMode.MANUAL)
        opViewModel.setSelectedManualLanguageCodes(listOf("eng", "hin"))
        assertEquals(listOf("eng", "hin"), opViewModel.uiState.value.selectedManualLanguageCodes)

        // Download both English & Hindi models via ViewModel
        opViewModel.downloadOcrModel(OcrLanguageCatalog.findModel("eng")!!)
        opViewModel.downloadOcrModel(OcrLanguageCatalog.findModel("hin")!!)
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            val models = opViewModel.uiState.value.ocrModels
            models.any { it.code == "eng" && it.isReady } && models.any { it.code == "hin" && it.isReady }
        }

        // Execute verified OCR job
        opViewModel.startProcessing()
        composeRule.waitUntil(timeoutMillis = 12_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            opViewModel.uiState.value.executionPhase is OperationExecutionPhase.VerifiedSuccess
        }
        val phase = opViewModel.uiState.value.executionPhase as OperationExecutionPhase.VerifiedSuccess
        val opSummary = requireNotNull(phase.result.ocrSummary)
        assertEquals(1, opSummary.embeddedTextPreservedPages)
        assertEquals(1, opSummary.ocrProcessedPages)
        assertEquals(2, opSummary.recognizedWordCount)
    }

    @Test
    fun `pdf viewer handles real Compose touch input pinch, doubleClick, zoom buttons, and safely retires superseded bitmaps`() {
        val pdfFile = createScannedImagePagePdf("gesture_lifecycle.pdf", pageCount = 2)
        val container = WorkspaceContainer(context)
        val viewModel = PdfViewerViewModel(
            container = container,
            initialDocumentId = null,
            initialUriReference = Uri.fromFile(pdfFile).toString(),
            highResDebounceMs = 15L
        )
        val initialReady = awaitViewerReady(viewModel)
        val firstBitmap = initialReady.renderedBitmap!!
        assertFalse("Active bitmap must never be recycled while displayed", firstBitmap.isRecycled)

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

        // 1. Real Compose pointerInput doubleClick on viewer_canvas_stage toggles zoom 1.0x -> 2.0x -> 1.0x
        composeRule.onNodeWithTag("viewer_canvas_stage").performTouchInput {
            doubleClick(Offset(width * 0.35f, height * 0.4f))
        }
        composeRule.waitForIdle()
        val afterDoubleClickZoom = viewModel.uiState.value as PdfViewerUiState.Ready
        assertEquals(2.0f, afterDoubleClickZoom.zoomScale, 0.05f)

        composeRule.onNodeWithTag("viewer_canvas_stage").performTouchInput {
            doubleClick(Offset(width * 0.35f, height * 0.4f))
        }
        composeRule.waitForIdle()
        val afterSecondDoubleClick = viewModel.uiState.value as PdfViewerUiState.Ready
        assertEquals(1.0f, afterSecondDoubleClick.zoomScale, 0.05f)

        // 2. Real Compose two-finger pinch gesture on viewer_canvas_stage zooms smoothly
        composeRule.onNodeWithTag("viewer_canvas_stage").performTouchInput {
            pinch(
                start0 = Offset(centerX - 60f, centerY),
                end0 = Offset(centerX - 180f, centerY),
                start1 = Offset(centerX + 60f, centerY),
                end1 = Offset(centerX + 180f, centerY)
            )
        }
        composeRule.waitForIdle()
        val afterPinch = viewModel.uiState.value as PdfViewerUiState.Ready
        assertTrue("Real pinch gesture must increase zoomScale > 1.2x, was ${afterPinch.zoomScale}", afterPinch.zoomScale > 1.2f)

        // 3. Navigate to page 2 -> page-2 bitmap renders live while LRU cache keeps page-1 ready until evicted on document switch
        composeRule.onNodeWithTag("viewer_next_page_button").performClick()
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            val s = viewModel.uiState.value as? PdfViewerUiState.Ready
            s != null && s.currentPageIndex == 1 && s.renderedBitmapPageIndex == 1 && s.renderedBitmap != null
        }
        composeRule.waitForIdle()
        val page2State = viewModel.uiState.value as PdfViewerUiState.Ready
        assertFalse("Current displayed page-2 bitmap must remain live (not recycled)", page2State.renderedBitmap!!.isRecycled)

        // Switching to a different PDF evicts the previous document's preview cache and safely recycles retired bitmaps after UI commit
        val secondPdf = createScannedImagePagePdf("gesture_lifecycle_other.pdf", pageCount = 1)
        viewModel.switchDocument(null, Uri.fromFile(secondPdf).toString())
        awaitViewerReady(viewModel)
        composeRule.waitForIdle()
        assertTrue(
            "Previous document page-1 bitmap should be retired safely once Compose commits replacement document",
            firstBitmap.isRecycled
        )
    }
}
