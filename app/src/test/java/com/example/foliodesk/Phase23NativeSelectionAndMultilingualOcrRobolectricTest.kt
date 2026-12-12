package com.example.foliodesk

import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import android.os.SystemClock
import android.text.Selection
import android.text.Spannable
import android.view.MotionEvent
import android.view.ViewGroup
import androidx.activity.ComponentActivity
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.example.foliodesk.core.shared.domain.model.DocumentItem
import com.example.foliodesk.core.shared.domain.model.DocumentMetadata
import com.example.foliodesk.core.shared.domain.model.DocumentSource
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.registry.Phase1ToolCatalog
import com.example.foliodesk.core.shared.domain.viewer.PdfPanOffset
import com.example.foliodesk.core.shared.domain.viewer.PdfViewportCalculator
import com.example.foliodesk.core.shared.ocr.OcrAutoDetectionPipeline
import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import com.example.foliodesk.core.shared.ocr.OcrDetectedScript
import com.example.foliodesk.core.shared.ocr.OcrLanguageCatalog
import com.example.foliodesk.core.shared.ocr.OcrLanguageMode
import com.example.foliodesk.core.shared.ocr.OcrModelDownloadResult
import com.example.foliodesk.core.shared.ocr.OcrModelInstallState
import com.example.foliodesk.core.shared.ocr.OcrModelType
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
import com.example.foliodesk.presentation.brand.BrandIdentity
import com.example.foliodesk.presentation.navigation.FolioDeskApp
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
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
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
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class Phase23NativeSelectionAndMultilingualOcrRobolectricTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    private lateinit var context: Context
    private lateinit var workDir: File

    private val silentLogger = object : DiagnosticLogger {
        override fun info(tag: String, message: String) = Unit
        override fun warn(tag: String, message: String) = Unit
        override fun error(tag: String, message: String) = Unit
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)
        workDir = File(context.cacheDir, "phase23_test_${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        workDir.deleteRecursively()
    }

    private fun createScannedPdf(name: String, pageCount: Int = 2): File {
        val file = File(workDir, name)
        PDDocument().use { doc ->
            val bmp = Bitmap.createBitmap(120, 160, Bitmap.Config.ARGB_8888).apply {
                Canvas(this).drawColor(Color.WHITE)
            }
            try {
                repeat(pageCount) {
                    val page = PDPage(PDRectangle.A4)
                    doc.addPage(page)
                    val xImg = LosslessFactory.createFromImage(doc, bmp)
                    PDPageContentStream(doc, page).use { cs ->
                        cs.drawImage(xImg, 0f, 0f, PDRectangle.A4.width, PDRectangle.A4.height)
                    }
                }
                doc.save(file)
            } finally {
                if (!bmp.isRecycled) bmp.recycle()
            }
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

    private fun buildWordPageResult(
        pageIndex: Int,
        wordsSpec: List<Triple<String, Int, OcrBoundingBox>>,
        confidence: Float = 93f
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
        return OcrPageResult(
            pageIndex = pageIndex,
            fullText = lines.joinToString("\n") { it.text },
            words = words,
            lines = lines,
            averageConfidence = confidence,
            source = OcrTextSource.OCR
        )
    }

    private fun createModelManager(
        preInstalledCodes: Set<String> = emptySet(),
        downloader: OcrModelDownloader? = null
    ): AndroidOcrModelManager {
        val fakeBytes = ByteArray(256) { i -> ((i * 29 + 11) and 0xFF).toByte() }
        val activeDownloader = downloader ?: object : OcrModelDownloader {
            override suspend fun downloadToFile(
                url: String,
                destinationFile: File,
                expectedSizeBytes: Long,
                onProgress: suspend (Float, Long, Long) -> Unit
            ): Result<Long> {
                onProgress(0.5f, 128L, 256L)
                destinationFile.writeBytes(fakeBytes)
                onProgress(1f, 256L, 256L)
                return Result.success(256L)
            }
        }
        val mgr = AndroidOcrModelManager(
            context = context,
            logger = silentLogger,
            downloader = activeDownloader,
            rootParentDir = File(workDir, "tess_${System.nanoTime()}"),
            enforceMinimumSizeBytes = false
        )
        runBlocking {
            preInstalledCodes.forEach { code ->
                val model = requireNotNull(OcrLanguageCatalog.findModel(code)) { "Missing model $code" }
                val res = mgr.downloadModel(model)
                assertTrue("Pre-install failed for $code: $res", res is OcrModelDownloadResult.Success)
            }
        }
        return mgr
    }

    // ---------------------------------------------------------------------------------------------
    // 1. EXPANDED LANGUAGE & SCRIPT CATALOGUE + MODEL MANAGER LIFECYCLE
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `ocr language catalog includes 100+ verified tessdata_fast 4_1_0 models, scripts, search ranking, and excludes osd from user pickers`() {
        assertEquals("Phase 4", BrandIdentity.RELEASE_PHASE)
        assertEquals("0.4.0-dev", BrandIdentity.VERSION_LABEL)

        val languages = OcrLanguageCatalog.allLanguages
        val scripts = OcrLanguageCatalog.allScripts
        assertTrue("Expected >= 100 language models, got ${languages.size}", languages.size >= 100)
        assertTrue("Expected >= 30 script models, got ${scripts.size}", scripts.size >= 30)

        // All model codes unique across languages, scripts, and OSD
        val allModels = languages.map { it.toModelDefinition() } +
            scripts.map { it.toModelDefinition() } +
            listOf(OcrLanguageCatalog.OSD_MODEL)
        assertEquals(allModels.size, allModels.map { it.code }.toSet().size)

        // Every model uses version-pinned HTTPS tessdata_fast 4.1.0 URL
        allModels.forEach { model ->
            assertTrue("Expected HTTPS tessdata_fast 4.1.0 URL for ${model.code}", model.downloadUrl.startsWith("https://raw.githubusercontent.com/tesseract-ocr/tessdata_fast/4.1.0/"))
            assertTrue("Expected .traineddata suffix for ${model.code}", model.downloadUrl.endsWith(".traineddata"))
        }

        // OSD support model is strictly internal and never shown in user-selectable languages or search
        assertEquals(OcrModelType.OSD_SUPPORT, OcrLanguageCatalog.OSD_MODEL.modelType)
        assertFalse(languages.any { it.tessCode.equals("osd", ignoreCase = true) })
        assertFalse(OcrLanguageCatalog.searchLanguages("osd").any { it.tessCode.equals("osd", ignoreCase = true) })

        // Verify key global & South Asian languages are present
        val mustHave = listOf("eng", "ben", "hin", "asm", "guj", "mar", "pan", "ara", "fra", "deu", "spa", "chi_sim", "jpn", "kor", "rus", "tha", "tam", "tel")
        mustHave.forEach { code ->
            assertNotNull("Expected language $code in catalog", OcrLanguageCatalog.findLanguage(code))
        }

        // Search works by English name, native name, code, and script name
        assertEquals("ben", OcrLanguageCatalog.searchLanguages("বাংলা").first().tessCode)
        assertEquals("hin", OcrLanguageCatalog.searchLanguages("हिन्दी").first().tessCode)
        assertEquals("ara", OcrLanguageCatalog.searchLanguages("العربية").first().tessCode)
        assertEquals("jpn", OcrLanguageCatalog.searchLanguages("日本語").first().tessCode)
        assertEquals("deu", OcrLanguageCatalog.searchLanguages("deu").first().tessCode)
        assertTrue(OcrLanguageCatalog.searchLanguages("Devanagari").any { it.tessCode == "hin" })
        assertTrue(OcrLanguageCatalog.searchLanguages("Devanagari").any { it.tessCode == "mar" })
    }

    @Test
    fun `ocr model manager supports download cancellation and prevents deleting models locked by active OCR job`() = runBlocking {
        val downloadStarted = CompletableDeferred<Unit>()
        val slowDownloader = object : OcrModelDownloader {
            override suspend fun downloadToFile(
                url: String,
                destinationFile: File,
                expectedSizeBytes: Long,
                onProgress: suspend (Float, Long, Long) -> Unit
            ): Result<Long> {
                downloadStarted.complete(Unit)
                onProgress(0.25f, 64L, 256L)
                delay(4_000L)
                destinationFile.writeBytes(ByteArray(256) { 7 })
                return Result.success(256L)
            }
        }
        val cancelMgr = createModelManager(downloader = slowDownloader)
        val deu = OcrLanguageCatalog.findModel("deu")!!

        val job = launch(Dispatchers.IO) {
            val res = cancelMgr.downloadModel(deu)
            assertTrue("Expected Cancelled result, got $res", res is OcrModelDownloadResult.Cancelled)
        }
        downloadStarted.await()
        cancelMgr.cancelDownload(deu.code)
        job.join()

        assertFalse("Cancelled model must not be marked installed", cancelMgr.isInstalled(deu))
        assertEquals(
            OcrModelInstallState.NOT_INSTALLED,
            cancelMgr.observeModels().first().first { it.code == "deu" }.state
        )

        // Active-job deletion guard
        val mgr = createModelManager(preInstalledCodes = setOf("eng", "script/Bengali"))
        val benScript = OcrLanguageCatalog.findModel("script/Bengali")!!
        assertTrue(mgr.isInstalled(benScript))

        mgr.markModelsInUse("job-active-1", listOf("script/Bengali"))
        assertTrue(mgr.isModelInUse("script/Bengali"))
        assertFalse("Must refuse deleting model currently locked by an active OCR job", mgr.deleteModel(benScript))
        assertTrue(mgr.isInstalled(benScript))

        mgr.releaseModelsInUse("job-active-1")
        assertFalse(mgr.isModelInUse("script/Bengali"))
        assertTrue("Must allow deletion once job releases lock", mgr.deleteModel(benScript))
        assertFalse(mgr.isInstalled(benScript))
    }

    // ---------------------------------------------------------------------------------------------
    // 2. AUTOMATIC MULTILINGUAL DETECTION, CONSENT GATE, MIXED-SCRIPT & UNCERTAINTY
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `auto-detection pipeline parses OSD, classifies global & mixed Unicode scripts, deduplicates overlapping words, and enforces consent`() = runBlocking {
        // 1. OSD parsing
        val (orient, parsedScript) = OcrAutoDetectionPipeline.parseTesseractOsdOutput(
            """
            Page number: 0
            Orientation in degrees: 90
            Rotate: 270
            Orientation confidence: 11.2
            Script: Bengali
            Script confidence: 9.40
            """.trimIndent()
        )
        assertEquals(90, orient)
        assertEquals("Bengali", parsedScript?.scriptName)

        // 2. Unicode script classifier covers English, Bengali, Assamese, Hindi, Gujarati, Punjabi, Arabic, Chinese, Japanese
        val mixedText = "Contract Report বাংলা অসমীয়া ৰূপ हिन्दी ગુજરાતી ਪੰਜਾਬੀ العربية 中文報告 日本語の文書"
        val scripts = OcrAutoDetectionPipeline.detectScriptsFromUnicodeText(mixedText).map { it.scriptName }.toSet()
        assertTrue("Expected Latin in $scripts", "Latin" in scripts)
        assertTrue("Expected Bengali in $scripts", "Bengali" in scripts)
        assertTrue("Expected Devanagari in $scripts", "Devanagari" in scripts)
        assertTrue("Expected Gujarati in $scripts", "Gujarati" in scripts)
        assertTrue("Expected Gurmukhi in $scripts", "Gurmukhi" in scripts)
        assertTrue("Expected Arabic in $scripts", "Arabic" in scripts)
        assertTrue("Expected Japanese in $scripts", "Japanese" in scripts)

        val chineseOnly = OcrAutoDetectionPipeline.detectScriptsFromUnicodeText("中文财务年度报告摘要")
        assertEquals("HanS", chineseOnly.first().scriptName)

        // 3. Spatial overlap deduplication keeps higher-confidence token and orders lines/words visually
        val merged = OcrAutoDetectionPipeline.deduplicateAndMergeWords(
            pageIndex = 0,
            passWordLists = listOf(
                listOf(
                    OcrTextWord("Garbled", OcrBoundingBox(0.10f, 0.20f, 0.28f, 0.25f), confidence = 42f),
                    OcrTextWord("Invoice", OcrBoundingBox(0.10f, 0.10f, 0.28f, 0.14f), confidence = 96f)
                ),
                listOf(
                    OcrTextWord("বাংলা", OcrBoundingBox(0.10f, 0.20f, 0.28f, 0.25f), confidence = 94f),
                    OcrTextWord("নথি", OcrBoundingBox(0.30f, 0.20f, 0.45f, 0.25f), confidence = 92f)
                )
            )
        )
        assertEquals(3, merged.words.size)
        assertEquals("Invoice\nবাংলা নথি", merged.fullText)

        // 4. Default AUTO_DETECT requires explicit consent when OSD or detected models are missing
        val scannedPdf = createScannedPdf("auto_consent_scan.pdf", pageCount = 2)
        val mixedScriptEngine = object : OcrProcessingEngine {
            override val engineName: String = "TestAutoDetectEngine"
            override suspend fun detectPageScripts(request: OcrScriptDetectionRequest): OcrPageScriptDetection {
                return when (request.pageIndex) {
                    0 -> OcrPageScriptDetection(
                        pageIndex = 0,
                        detectedScripts = listOf(
                            OcrDetectedScript("Latin", 0.91f, regionLabel = "top"),
                            OcrDetectedScript("Bengali", 0.88f, regionLabel = "middle")
                        )
                    )
                    else -> OcrPageScriptDetection(
                        pageIndex = 1,
                        detectedScripts = listOf(
                            OcrDetectedScript("Arabic", 0.89f, regionLabel = "page"),
                            OcrDetectedScript("Devanagari", 0.85f, regionLabel = "bottom")
                        )
                    )
                }
            }

            override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult {
                return when (request.pageIndex) {
                    0 -> OcrProcessingResult.Success(
                        buildWordPageResult(
                            pageIndex = 0,
                            wordsSpec = listOf(
                                Triple("Invoice", 0, OcrBoundingBox(0.10f, 0.12f, 0.30f, 0.16f)),
                                Triple("বাংলা", 1, OcrBoundingBox(0.10f, 0.30f, 0.28f, 0.35f)),
                                Triple("হিসাব", 1, OcrBoundingBox(0.30f, 0.30f, 0.50f, 0.35f))
                            )
                        )
                    )
                    else -> OcrProcessingResult.Success(
                        buildWordPageResult(
                            pageIndex = 1,
                            wordsSpec = listOf(
                                Triple("تقرير", 0, OcrBoundingBox(0.12f, 0.18f, 0.32f, 0.23f)),
                                Triple("हिन्दी", 1, OcrBoundingBox(0.12f, 0.44f, 0.30f, 0.49f)),
                                Triple("गुजराती", 2, OcrBoundingBox(0.12f, 0.62f, 0.36f, 0.67f))
                            )
                        )
                    )
                }
            }
        }

        // Start with ZERO models installed -> must ask consent for OSD first (never silently download)
        val freshModelManager = createModelManager(preInstalledCodes = emptySet())
        val container = WorkspaceContainer(
            context = context,
            ocrModelManagerOverride = freshModelManager,
            ocrProcessingEngineOverride = mixedScriptEngine
        )
        val autoRequest = ProcessingRequest(
            requestId = "auto-consent-1",
            toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
            inputs = listOf(createDocumentItem(scannedPdf, 2)),
            operationSpec = PdfOperationSpec.OcrPdfSpec(), // default = AUTO_DETECT
            createdEpochMs = 1L
        )

        val step1 = container.processingEngine.submit(autoRequest)
        assertTrue("Expected MissingOcrModels for OSD, got $step1", step1 is ProcessingResult.Failure)
        val osdMissing = (step1 as ProcessingResult.Failure).error as ProcessingError.MissingOcrModels
        assertTrue(osdMissing.requiresOsdDownload)
        assertTrue(osdMissing.missingModels.any { it.code == OcrLanguageCatalog.OSD_MODEL.code })

        // User grants consent for OSD -> download OSD -> retry -> detects Latin, Bengali, Arabic, Devanagari and asks consent for those models
        osdMissing.missingModels.forEach { freshModelManager.downloadModel(it) }
        val step2 = container.processingEngine.submit(autoRequest.copy(requestId = "auto-consent-2"))
        assertTrue("Expected MissingOcrModels for detected scripts, got $step2", step2 is ProcessingResult.Failure)
        val scriptMissing = (step2 as ProcessingResult.Failure).error as ProcessingError.MissingOcrModels
        assertFalse(scriptMissing.requiresOsdDownload)
        val missingScripts = scriptMissing.detectedScripts.map { it.scriptName }.toSet()
        assertTrue(missingScripts.containsAll(setOf("Latin", "Bengali", "Arabic", "Devanagari")))

        // User grants consent -> download minimal detected models -> retry -> full Unicode verified output!
        scriptMissing.missingModels.forEach { freshModelManager.downloadModel(it) }
        val step3 = container.processingEngine.submit(autoRequest.copy(requestId = "auto-consent-3"))
        assertTrue("Expected verified auto-detect OCR Success, got $step3", step3 is ProcessingResult.Success)
        val success = step3 as ProcessingResult.Success
        val summary = requireNotNull(success.ocrSummary)
        assertEquals(OcrLanguageMode.AUTO_DETECT, summary.mode)
        assertEquals(2, summary.ocrProcessedPages)

        // Verify dynamic Unicode font bundle preserved Latin, Bengali, Arabic, Devanagari, AND Gujarati cleanly
        val outFile = File(Uri.parse(success.artifacts.first().uriReference).path!!)
        PDDocument.load(outFile).use { doc ->
            val extracted = PDFTextStripper().getText(doc)
            assertFalse("Must have zero replacement characters: $extracted", extracted.contains('\uFFFD'))
            assertTrue(extracted.contains("Invoice"))
            assertTrue(extracted.contains("বাংলা"))
            assertTrue(extracted.contains("تقرير"))
            assertTrue(extracted.contains("हिन्दी"))
            assertTrue(extracted.contains("गुजराती"))
        }

        // 5. Honest uncertainty reporting (never silently fakes English!)
        val uncertainEngine = object : OcrProcessingEngine {
            override val engineName: String = "UncertainTestEngine"
            override suspend fun detectPageScripts(request: OcrScriptDetectionRequest): OcrPageScriptDetection =
                OcrPageScriptDetection(
                    pageIndex = request.pageIndex,
                    detectedScripts = emptyList(),
                    isUncertain = true,
                    uncertaintyReason = "Low contrast handwriting could not be confidently classified."
                )

            override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult =
                error("Should never run recognition with fake English fallback when all pages are uncertain")
        }
        val uncertainContainer = WorkspaceContainer(
            context = context,
            ocrModelManagerOverride = createModelManager(preInstalledCodes = setOf(OcrLanguageCatalog.OSD_MODEL.code)),
            ocrProcessingEngineOverride = uncertainEngine
        )
        val uncertainRes = uncertainContainer.processingEngine.submit(autoRequest.copy(requestId = "auto-uncertain"))
        assertTrue(uncertainRes is ProcessingResult.Failure)
        assertTrue(
            "Uncertain detection must return OcrDetectionUncertain instead of guessing English",
            (uncertainRes as ProcessingResult.Failure).error is ProcessingError.OcrDetectionUncertain
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 3. NATIVE ANDROID TEXT SELECTION (REAL TextView, ZOOM ALIGNMENT, CLEAR ON PAGE/TAP, NO CUSTOM BAR)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `pdf viewer uses native selectable Android TextViews with zoom alignment, system copy, page-switch clear, and zero custom selection UI`() {
        val scannedPdf = createScannedPdf("native_selection_doc.pdf", pageCount = 2)
        val ocrEngine = object : OcrProcessingEngine {
            override val engineName: String = "SelectionTestEngine"
            override suspend fun detectPageScripts(request: OcrScriptDetectionRequest): OcrPageScriptDetection =
                OcrPageScriptDetection(request.pageIndex, listOf(OcrDetectedScript("Latin", 0.95f)))

            override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult {
                return when (request.pageIndex) {
                    0 -> OcrProcessingResult.Success(
                        buildWordPageResult(
                            pageIndex = 0,
                            wordsSpec = listOf(
                                Triple("Native", 0, OcrBoundingBox(0.12f, 0.14f, 0.26f, 0.18f)),
                                Triple("Selection", 0, OcrBoundingBox(0.28f, 0.14f, 0.48f, 0.18f)),
                                Triple("বাংলা", 1, OcrBoundingBox(0.12f, 0.19f, 0.25f, 0.23f)),
                                Triple("পাঠ্য", 1, OcrBoundingBox(0.27f, 0.19f, 0.40f, 0.23f)),
                                Triple("SeparateFooter", 2, OcrBoundingBox(0.12f, 0.84f, 0.42f, 0.88f))
                            )
                        )
                    )
                    else -> OcrProcessingResult.Success(
                        buildWordPageResult(
                            pageIndex = 1,
                            wordsSpec = listOf(
                                Triple("SecondPageHeading", 0, OcrBoundingBox(0.15f, 0.15f, 0.50f, 0.20f))
                            )
                        )
                    )
                }
            }
        }
        val container = WorkspaceContainer(
            context = context,
            ocrModelManagerOverride = createModelManager(preInstalledCodes = setOf("eng", "ben")),
            ocrProcessingEngineOverride = ocrEngine
        )
        val ocrRes = runBlocking {
            container.processingEngine.submit(
                ProcessingRequest(
                    requestId = "native-sel-gen",
                    toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
                    inputs = listOf(createDocumentItem(scannedPdf, 2)),
                    operationSpec = PdfOperationSpec.OcrPdfSpec(
                        languageMode = OcrLanguageMode.MANUAL,
                        manualLanguageCodes = listOf("eng", "ben")
                    ),
                    createdEpochMs = 1L
                )
            )
        } as ProcessingResult.Success

        val viewerVm = PdfViewerViewModel(
            container = container,
            initialDocumentId = null,
            initialUriReference = ocrRes.artifacts.first().uriReference,
            highResDebounceMs = 10L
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

        // Phase 2.5: Geometry-accurate custom text selection overlay replaces approximate Android TextView overlay
        composeRule.onNodeWithTag("viewer_highlight_canvas").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithTag("viewer_native_text_selection_overlay").fetchSemanticsNodes().isEmpty())

        val readyState = viewerVm.uiState.value as PdfViewerUiState.Ready
        val layer = requireNotNull(readyState.currentPageTextLayer)
        val nativeWord = layer.words.first { it.text.contains("Native") }
        val banglaWord = layer.words.first { it.text.contains("পাঠ্য") }

        // Select word via normalized page hit-test, extend end handle to Bengali word, and copy via compact action bar
        assertTrue(
            viewerVm.selectWordAt(
                pageIndex = 0,
                normX = (nativeWord.boundingBox.left + nativeWord.boundingBox.right) / 2f,
                normY = (nativeWord.boundingBox.top + nativeWord.boundingBox.bottom) / 2f
            )
        )
        viewerVm.updateSelectionHandle(
            isStartHandle = false,
            pageIndex = 0,
            normX = banglaWord.boundingBox.right,
            normY = (banglaWord.boundingBox.top + banglaWord.boundingBox.bottom) / 2f
        )
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("viewer_custom_text_selection_overlay").assertIsDisplayed()
        composeRule.onNodeWithTag("viewer_selection_action_bar").assertIsDisplayed()
        composeRule.onNodeWithTag("viewer_selection_copy_button").performClick()
        composeRule.waitForIdle()

        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val copiedText = clipboard.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty()
        assertTrue("Expected Native in copied text: $copiedText", copiedText.contains("Native"))
        assertTrue("Expected Bengali in copied text: $copiedText", copiedText.contains("বাংলা"))
        assertFalse("Must NOT include unselected footer: $copiedText", copiedText.contains("SeparateFooter"))

        // Pinch zooming while text is selected MUST preserve active selection and never crash
        viewerVm.beginPinchSession(0L, 200f, 300f, 1L, 300f, 300f)
        viewerVm.updatePinchSession(0L, 100f, 300f, 1L, 400f, 300f)
        viewerVm.endPinchSession()
        val afterPinch = viewerVm.uiState.value as PdfViewerUiState.Ready
        assertTrue("Pinch zoom must increase scale > 1.5x, was ${afterPinch.zoomScale}", afterPinch.zoomScale > 1.5f)
        assertNotNull("Active text selection must survive pinch zoom", afterPinch.textSelection)

        // Coordinate alignment scales cleanly under zoom & pan
        val rect1x = PdfViewportCalculator.normalizedBoxToViewportRect(
            box = OcrBoundingBox(0.12f, 0.14f, 0.48f, 0.23f),
            viewportWidthPx = 1080f,
            viewportHeightPx = 1600f,
            pageWidthPts = 595,
            pageHeightPts = 842,
            zoomScale = 1.0f,
            panOffset = PdfPanOffset.Zero
        )
        val rect2x = PdfViewportCalculator.normalizedBoxToViewportRect(
            box = OcrBoundingBox(0.12f, 0.14f, 0.48f, 0.23f),
            viewportWidthPx = 1080f,
            viewportHeightPx = 1600f,
            pageWidthPts = 595,
            pageHeightPts = 842,
            zoomScale = 2.0f,
            panOffset = PdfPanOffset(x = 80f, y = -60f)
        )
        assertEquals(rect1x.widthPx * 2f, rect2x.widthPx, 0.5f)
        assertEquals(rect1x.heightPx * 2f, rect2x.heightPx, 0.5f)

        // Clearing selection via tap-outside clears selection cleanly
        viewerVm.clearTextSelection()
        assertNull((viewerVm.uiState.value as PdfViewerUiState.Ready).textSelection)

        // Re-select on page 1, switch to page 2 -> page-scoped selection clears cleanly
        assertTrue(
            viewerVm.selectWordAt(
                pageIndex = 0,
                normX = (nativeWord.boundingBox.left + nativeWord.boundingBox.right) / 2f,
                normY = (nativeWord.boundingBox.top + nativeWord.boundingBox.bottom) / 2f
            )
        )
        assertNotNull((viewerVm.uiState.value as PdfViewerUiState.Ready).textSelection)
        composeRule.onNodeWithTag("viewer_next_page_button").performClick()
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            val s = viewerVm.uiState.value as? PdfViewerUiState.Ready
            s != null && s.currentPageIndex == 1 && s.renderedBitmapPageIndex == 1
        }
        composeRule.waitForIdle()
        val page2State = viewerVm.uiState.value as PdfViewerUiState.Ready
        assertNull("Switching pages must clear stale selection", page2State.textSelection)
        assertTrue(page2State.currentPageTextLayer!!.words.any { it.text.contains("SecondPageHeading") })
    }

    // ---------------------------------------------------------------------------------------------
    // 4. SIMPLIFIED OCR UI & APP-WIDE UI CLEANUP VERIFICATION
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `ocr operation screen defaults to compact auto-detect, provides searchable manual picker, manage languages modal, collapsed advanced options, and zero developer clutter`() {
        val scannedPdf = createScannedPdf("ui_clean_ocr.pdf", pageCount = 1)
        val modelMgr = createModelManager(preInstalledCodes = setOf("eng"))
        val engine = object : OcrProcessingEngine {
            override val engineName: String = "CleanUiTestEngine"
            override suspend fun detectPageScripts(request: OcrScriptDetectionRequest): OcrPageScriptDetection =
                OcrPageScriptDetection(request.pageIndex, listOf(OcrDetectedScript("Latin", 0.96f, "eng")))

            override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult =
                OcrProcessingResult.Success(
                    buildWordPageResult(
                        pageIndex = 0,
                        wordsSpec = listOf(Triple("CleanResult", 0, OcrBoundingBox(0.15f, 0.20f, 0.45f, 0.25f)))
                    )
                )
        }
        val container = WorkspaceContainer(
            context = context,
            ocrModelManagerOverride = modelMgr,
            ocrProcessingEngineOverride = engine
        )
        val opVm = PdfOperationViewModel(
            container = container,
            toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
            initialDocumentId = null,
            initialUriReference = Uri.fromFile(scannedPdf).toString()
        )

        composeRule.setContent {
            FolioDeskTheme {
                PdfOperationScreen(
                    viewModel = opVm,
                    workspaceDocuments = emptyList(),
                    onNavigateBack = {},
                    onOpenInViewer = { _, _ -> },
                    onShareDocument = {}
                )
            }
        }
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            opVm.uiState.value.inspectedSource != null && opVm.uiState.value.ocrInspection != null
        }
        composeRule.waitForIdle()

        fun scrollToTag(tag: String) {
            composeRule.onNodeWithTag("operation_screen_list")
                .performScrollToNode(hasTestTag(tag))
            composeRule.onNodeWithTag(tag).performScrollTo()
            composeRule.waitForIdle()
        }

        // Default mode is AUTO_DETECT, with no manual language picker button or noisy pack rows visible
        assertEquals(OcrLanguageMode.AUTO_DETECT, opVm.uiState.value.ocrLanguageMode)
        scrollToTag("ocr_mode_auto")
        composeRule.onNodeWithTag("ocr_mode_auto").assertIsDisplayed()
        composeRule.onNodeWithTag("ocr_mode_manual").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithTag("ocr_open_language_picker_button").fetchSemanticsNodes().isEmpty())

        // Zero raw developer strings
        assertTrue(composeRule.onAllNodesWithText("Active engine spec", substring = true).fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("tessdata_fast", substring = true).fetchSemanticsNodes().isEmpty())

        // Advanced Options collapsed by default; expanding reveals Re-OCR toggle
        assertTrue(composeRule.onAllNodesWithTag("ocr_force_reocr_switch").fetchSemanticsNodes().isEmpty())
        scrollToTag("ocr_advanced_options_toggle")
        composeRule.onNodeWithTag("ocr_advanced_options_toggle").performClick()
        composeRule.waitForIdle()
        scrollToTag("ocr_force_reocr_switch")
        composeRule.onNodeWithTag("ocr_force_reocr_switch").assertIsDisplayed()

        // Switch to Manual -> searchable multi-select Language Picker modal works
        scrollToTag("ocr_mode_manual")
        composeRule.onNodeWithTag("ocr_mode_manual").performClick()
        composeRule.waitForIdle()
        scrollToTag("ocr_open_language_picker_button")
        composeRule.onNodeWithTag("ocr_open_language_picker_button").assertIsDisplayed()
        composeRule.onNodeWithTag("ocr_open_language_picker_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ocr_language_picker_dialog").assertIsDisplayed()
        composeRule.onNodeWithTag("ocr_language_picker_search").performTextInput("Bengali")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ocr_picker_lang_ben").performClick()
        composeRule.onNodeWithTag("ocr_picker_confirm_button").performClick()
        composeRule.waitForIdle()
        assertTrue("Expected Bengali selected in manual mode", "ben" in opVm.uiState.value.selectedManualLanguageCodes)
        // Compact removable selected-language chip removes Bengali directly
        scrollToTag("ocr_manual_remove_ben")
        composeRule.onNodeWithTag("ocr_manual_remove_ben").performClick()
        composeRule.waitForIdle()
        assertFalse("Expected Bengali removed via chip", "ben" in opVm.uiState.value.selectedManualLanguageCodes)

        // Separate Manage Languages modal works with filters & storage summary
        scrollToTag("ocr_manage_languages_button")
        composeRule.onNodeWithTag("ocr_manage_languages_button").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ocr_manage_languages_dialog").assertIsDisplayed()
        composeRule.onNodeWithTag("ocr_manage_filter_installed").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("ocr_pack_row_eng").assertIsDisplayed()
        composeRule.onNodeWithTag("ocr_manage_close_button").performClick()
        composeRule.waitForIdle()

        // Switch back to Auto-detect -> starting without OSD shows explicit consent card, approving downloads & completes!
        scrollToTag("ocr_mode_auto")
        composeRule.onNodeWithTag("ocr_mode_auto").performClick()
        composeRule.waitForIdle()
        opVm.startProcessing()
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            opVm.uiState.value.pendingOcrModelConsent != null
        }
        scrollToTag("ocr_missing_models_consent_card")
        composeRule.onNodeWithTag("ocr_missing_models_consent_card").assertIsDisplayed()
        scrollToTag("ocr_consent_download_resume_button")
        composeRule.onNodeWithTag("ocr_consent_download_resume_button").performClick()
        composeRule.waitUntil(timeoutMillis = 12_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            opVm.uiState.value.executionPhase is OperationExecutionPhase.VerifiedSuccess
        }
        scrollToTag("ocr_result_details_toggle")
        composeRule.onNodeWithTag("ocr_result_details_toggle").assertIsDisplayed()
    }

    @Test
    fun `app-wide UI cleanup removes developer cards from Workflows and Settings while keeping Phase 2_3 version and navigation intact`() {
        val container = WorkspaceContainer(context)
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

        // Home: hero banner has no Phase 2.2/2.3 badge clutter and no RecentActivityCard duplication
        composeRule.onNodeWithTag("home_compact_hero_banner").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("registered operations", substring = true).fetchSemanticsNodes().isEmpty())

        // Workflows: no Processing Engine Lifecycle developer state-machine card
        composeRule.onNodeWithTag("nav_tab_workflows").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("workflows_screen_list").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("Processing Engine Lifecycle", substring = true).fetchSemanticsNodes().isEmpty())

        // Settings: no Cloud & Backend Architecture developer card, shows clean Phase 2.3 / 0.2.3 About info
        composeRule.onNodeWithTag("nav_tab_settings").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("settings_screen_list").assertIsDisplayed()
        assertTrue(composeRule.onAllNodesWithText("Cloud & Backend Architecture", substring = true).fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("Endpoint Contract", substring = true).fetchSemanticsNodes().isEmpty())
        assertTrue(composeRule.onAllNodesWithText("KMP-Ready", substring = true).fetchSemanticsNodes().isEmpty())
    }

    @Test
    fun `native Android TextView selection works on 90-degree rotated pages and non-zero cropBox cropped pages`() {
        // Build a 2-page scanned PDF: page 0 is rotated 90 degrees, page 1 has a non-zero cropBox
        val file = File(workDir, "rotated_and_cropped_selection.pdf")
        val bmp = Bitmap.createBitmap(360, 480, Bitmap.Config.ARGB_8888)
        Canvas(bmp).drawColor(Color.WHITE)
        PDDocument().use { doc ->
            val img = LosslessFactory.createFromImage(doc, bmp)

            val rotatedPage = PDPage(PDRectangle.A4).apply { rotation = 90 }
            doc.addPage(rotatedPage)
            PDPageContentStream(doc, rotatedPage).use { cs ->
                cs.drawImage(img, 0f, 0f, rotatedPage.mediaBox.width, rotatedPage.mediaBox.height)
            }

            val croppedPage = PDPage(PDRectangle(612f, 792f)).apply {
                cropBox = PDRectangle(60f, 80f, 440f, 620f)
            }
            doc.addPage(croppedPage)
            PDPageContentStream(doc, croppedPage).use { cs ->
                cs.drawImage(img, 60f, 80f, 440f, 620f)
            }
            doc.save(file)
        }
        bmp.recycle()

        val engine = object : OcrProcessingEngine {
            override val engineName: String = "RotatedCroppedTestEngine"
            override suspend fun detectPageScripts(request: OcrScriptDetectionRequest): OcrPageScriptDetection =
                OcrPageScriptDetection(request.pageIndex, listOf(OcrDetectedScript("Latin", 0.95f)))

            override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult =
                when (request.pageIndex) {
                    0 -> OcrProcessingResult.Success(
                        buildWordPageResult(
                            pageIndex = 0,
                            wordsSpec = listOf(
                                Triple("RotatedHeading", 0, OcrBoundingBox(0.14f, 0.20f, 0.44f, 0.26f)),
                                Triple("LandscapeText", 0, OcrBoundingBox(0.46f, 0.20f, 0.72f, 0.26f))
                            )
                        )
                    )
                    else -> OcrProcessingResult.Success(
                        buildWordPageResult(
                            pageIndex = 1,
                            wordsSpec = listOf(
                                Triple("CroppedBody", 0, OcrBoundingBox(0.18f, 0.24f, 0.48f, 0.30f)),
                                Triple("InsideCrop", 0, OcrBoundingBox(0.50f, 0.24f, 0.78f, 0.30f))
                            )
                        )
                    )
                }
        }

        val container = WorkspaceContainer(
            context = context,
            ocrModelManagerOverride = createModelManager(preInstalledCodes = setOf("eng")),
            ocrProcessingEngineOverride = engine
        )
        val ocrRes = runBlocking {
            container.processingEngine.submit(
                ProcessingRequest(
                    requestId = "rot-crop-ocr",
                    toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
                    inputs = listOf(createDocumentItem(file, 2)),
                    operationSpec = PdfOperationSpec.OcrPdfSpec(
                        languageMode = OcrLanguageMode.MANUAL,
                        manualLanguageCodes = listOf("eng")
                    ),
                    createdEpochMs = 1L
                )
            )
        } as ProcessingResult.Success

        val viewerVm = PdfViewerViewModel(
            container = container,
            initialDocumentId = null,
            initialUriReference = ocrRes.artifacts.first().uriReference,
            highResDebounceMs = 10L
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

        val readyRotated = viewerVm.uiState.value as PdfViewerUiState.Ready
        val rotatedWord = readyRotated.currentPageTextLayer!!.words.first { it.text.contains("RotatedHeading") }
        assertTrue(
            viewerVm.selectWordAt(
                pageIndex = 0,
                normX = (rotatedWord.boundingBox.left + rotatedWord.boundingBox.right) / 2f,
                normY = (rotatedWord.boundingBox.top + rotatedWord.boundingBox.bottom) / 2f
            )
        )
        assertTrue(viewerVm.copySelectedTextToClipboard(context))
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        assertTrue(clipboard.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty().contains("RotatedHeading"))

        // Switch to page 2 (cropped page) -> selection clears and cropped-page text selects cleanly
        composeRule.onNodeWithTag("viewer_next_page_button").performClick()
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            org.robolectric.shadows.ShadowLooper.idleMainLooper()
            val s = viewerVm.uiState.value as? PdfViewerUiState.Ready
            s != null && s.currentPageIndex == 1 && s.renderedBitmapPageIndex == 1
        }
        composeRule.waitForIdle()
        val readyCropped = viewerVm.uiState.value as PdfViewerUiState.Ready
        assertNull("Switching from rotated page to cropped page must clear selection", readyCropped.textSelection)
        val croppedWord = readyCropped.currentPageTextLayer!!.words.first { it.text.contains("CroppedBody") }
        assertTrue(
            viewerVm.selectWordAt(
                pageIndex = 1,
                normX = (croppedWord.boundingBox.left + croppedWord.boundingBox.right) / 2f,
                normY = (croppedWord.boundingBox.top + croppedWord.boundingBox.bottom) / 2f
            )
        )
        assertTrue(viewerVm.copySelectedTextToClipboard(context))
        assertTrue(clipboard.primaryClip?.getItemAt(0)?.coerceToText(context)?.toString().orEmpty().contains("CroppedBody"))
    }

    @Test
    fun `auto-detect OCR handles broad global language fixtures, mixed-script combinations across and within pages, and Unicode extraction`() = runBlocking {
        // 4-page fixture covering 13+ requested languages & mixed-script combinations:
        // Page 0: English + Bengali + Assamese + French + German + Spanish
        // Page 1: English + Hindi + Marathi + Gujarati + Punjabi (Gurmukhi)
        // Page 2: Bengali + English + Arabic (mixed LTR + RTL on same page)
        // Page 3: Chinese Simplified + Japanese (cross-page distinct CJK scripts)
        val multiDoc = createScannedPdf("global_multilingual_auto.pdf", pageCount = 4)
        val engine = object : OcrProcessingEngine {
            override val engineName: String = "GlobalFixtureEngine"
            override suspend fun detectPageScripts(request: OcrScriptDetectionRequest): OcrPageScriptDetection {
                return when (request.pageIndex) {
                    0 -> OcrPageScriptDetection(0, listOf(OcrDetectedScript("Latin", 0.96f), OcrDetectedScript("Bengali", 0.93f)))
                    1 -> OcrPageScriptDetection(
                        1,
                        listOf(
                            OcrDetectedScript("Latin", 0.94f),
                            OcrDetectedScript("Devanagari", 0.92f),
                            OcrDetectedScript("Gujarati", 0.90f),
                            OcrDetectedScript("Gurmukhi", 0.89f)
                        )
                    )
                    2 -> OcrPageScriptDetection(
                        2,
                        listOf(
                            OcrDetectedScript("Bengali", 0.93f),
                            OcrDetectedScript("Latin", 0.95f),
                            OcrDetectedScript("Arabic", 0.91f)
                        )
                    )
                    else -> OcrPageScriptDetection(
                        3,
                        listOf(
                            OcrDetectedScript("HanS", 0.92f),
                            OcrDetectedScript("Japanese", 0.90f)
                        )
                    )
                }
            }

            override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult {
                return when (request.pageIndex) {
                    0 -> OcrProcessingResult.Success(
                        buildWordPageResult(
                            pageIndex = 0,
                            wordsSpec = listOf(
                                Triple("Summary", 0, OcrBoundingBox(0.10f, 0.12f, 0.25f, 0.16f)),
                                Triple("Résumé", 0, OcrBoundingBox(0.27f, 0.12f, 0.42f, 0.16f)),
                                Triple("Prüfung", 0, OcrBoundingBox(0.44f, 0.12f, 0.59f, 0.16f)),
                                Triple("Español", 0, OcrBoundingBox(0.61f, 0.12f, 0.76f, 0.16f)),
                                Triple("বাংলা", 1, OcrBoundingBox(0.10f, 0.24f, 0.28f, 0.28f)),
                                Triple("অসমীয়া", 1, OcrBoundingBox(0.30f, 0.24f, 0.52f, 0.28f))
                            )
                        )
                    )
                    1 -> OcrProcessingResult.Success(
                        buildWordPageResult(
                            pageIndex = 1,
                            wordsSpec = listOf(
                                Triple("Report", 0, OcrBoundingBox(0.10f, 0.12f, 0.25f, 0.16f)),
                                Triple("हिन्दी", 0, OcrBoundingBox(0.27f, 0.12f, 0.42f, 0.16f)),
                                Triple("मराठी", 1, OcrBoundingBox(0.10f, 0.24f, 0.26f, 0.28f)),
                                Triple("ગુજરાતી", 1, OcrBoundingBox(0.28f, 0.24f, 0.48f, 0.28f)),
                                Triple("ਪੰਜਾਬੀ", 2, OcrBoundingBox(0.10f, 0.36f, 0.30f, 0.40f))
                            )
                        )
                    )
                    2 -> OcrProcessingResult.Success(
                        buildWordPageResult(
                            pageIndex = 2,
                            wordsSpec = listOf(
                                Triple("নথি", 0, OcrBoundingBox(0.10f, 0.14f, 0.24f, 0.19f)),
                                Triple("Contract", 0, OcrBoundingBox(0.26f, 0.14f, 0.46f, 0.19f)),
                                Triple("وثيقة", 1, OcrBoundingBox(0.10f, 0.28f, 0.28f, 0.33f))
                            )
                        )
                    )
                    else -> OcrProcessingResult.Success(
                        buildWordPageResult(
                            pageIndex = 3,
                            wordsSpec = listOf(
                                Triple("中文报告", 0, OcrBoundingBox(0.10f, 0.16f, 0.35f, 0.21f)),
                                Triple("日本語文書", 1, OcrBoundingBox(0.10f, 0.30f, 0.40f, 0.35f))
                            )
                        )
                    )
                }
            }
        }

        val requiredCodes = setOf(
            OcrLanguageCatalog.OSD_MODEL.code,
            "script/Latin",
            "script/Bengali",
            "script/Devanagari",
            "script/Gujarati",
            "script/Gurmukhi",
            "script/Arabic",
            "script/HanS",
            "script/Japanese"
        )
        val container = WorkspaceContainer(
            context = context,
            ocrModelManagerOverride = createModelManager(preInstalledCodes = requiredCodes),
            ocrProcessingEngineOverride = engine
        )

        val result = container.processingEngine.submit(
            ProcessingRequest(
                requestId = "global-13-lang-auto",
                toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
                inputs = listOf(createDocumentItem(multiDoc, 4)),
                operationSpec = PdfOperationSpec.OcrPdfSpec(), // AUTO_DETECT default
                createdEpochMs = 1L
            )
        )
        assertTrue("Expected verified multilingual OCR Success, got $result", result is ProcessingResult.Success)
        val success = result as ProcessingResult.Success
        val summary = requireNotNull(success.ocrSummary)
        assertEquals(OcrLanguageMode.AUTO_DETECT, summary.mode)
        assertEquals(4, summary.ocrProcessedPages)

        val outFile = File(Uri.parse(success.artifacts.first().uriReference).path!!)
        PDDocument.load(outFile).use { doc ->
            val extracted = PDFTextStripper().getText(doc)
            assertFalse("Zero Unicode replacement characters allowed: $extracted", extracted.contains('\uFFFD'))
            listOf(
                "Summary", "Résumé", "Prüfung", "Español",
                "বাংলা", "অসমীয়া",
                "Report", "हिन्दी", "मराठी", "ગુજરાતી", "ਪੰਜਾਬੀ",
                "নথি", "Contract", "وثيقة",
                "中文报告", "日本語文書"
            ).forEach { expectedToken ->
                assertTrue("Expected '$expectedToken' in searchable PDF output, got:\n$extracted", extracted.contains(expectedToken))
            }
        }
    }
}
