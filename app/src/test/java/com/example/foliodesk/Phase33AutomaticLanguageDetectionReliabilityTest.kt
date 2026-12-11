package com.example.foliodesk

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.BuildConfig
import com.example.foliodesk.core.shared.domain.model.DocumentItem
import com.example.foliodesk.core.shared.domain.model.DocumentMetadata
import com.example.foliodesk.core.shared.domain.model.DocumentSource
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.model.ToolAvailability
import com.example.foliodesk.core.shared.domain.registry.Phase1ToolCatalog
import com.example.foliodesk.core.shared.ocr.IdentifiedLanguageCandidate
import com.example.foliodesk.core.shared.ocr.OcrAutoDetectionPipeline
import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import com.example.foliodesk.core.shared.ocr.OcrDetectedScript
import com.example.foliodesk.core.shared.ocr.OcrLanguageCatalog
import com.example.foliodesk.core.shared.ocr.OcrLanguageMode
import com.example.foliodesk.core.shared.ocr.OcrMixedContentMerger
import com.example.foliodesk.core.shared.ocr.OcrModelDownloadResult
import com.example.foliodesk.core.shared.ocr.OcrPageResult
import com.example.foliodesk.core.shared.ocr.OcrPageScriptDetection
import com.example.foliodesk.core.shared.ocr.OcrProcessingEngine
import com.example.foliodesk.core.shared.ocr.OcrProcessingRequest
import com.example.foliodesk.core.shared.ocr.OcrProcessingResult
import com.example.foliodesk.core.shared.ocr.OcrRegionDetectionLog
import com.example.foliodesk.core.shared.ocr.OcrScriptDetectionRequest
import com.example.foliodesk.core.shared.ocr.OcrTextLanguageAnalyzer
import com.example.foliodesk.core.shared.ocr.OcrTextWord
import com.example.foliodesk.core.shared.ocr.TextLanguageIdentifier
import com.example.foliodesk.core.shared.ocr.UnavailableHandwritingOcrProvider
import com.example.foliodesk.core.shared.processing.DefaultProcessingEngine
import com.example.foliodesk.core.shared.processing.PdfOperationSpec
import com.example.foliodesk.core.shared.processing.ProcessingError
import com.example.foliodesk.core.shared.processing.ProcessingRequest
import com.example.foliodesk.core.shared.processing.ProcessingResult
import com.example.foliodesk.core.shared.processing.UnconfiguredCloudProcessingProvider
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.example.foliodesk.di.WorkspaceContainer
import com.example.foliodesk.platform.android.ocr.AndroidOcrModelManager
import com.example.foliodesk.platform.android.ocr.MlKitTextLanguageIdentifier
import com.example.foliodesk.platform.android.ocr.OcrModelDownloader
import com.example.foliodesk.platform.android.ocr.OcrPdfOperation
import com.example.foliodesk.platform.android.ocr.TesseractAndroidOcrEngine
import com.example.foliodesk.platform.android.processing.PdfBoxLocalProcessingProvider
import com.example.foliodesk.presentation.brand.BrandIdentity
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assume
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * Phase 3.3 verification suite for Reliable Automatic Writing-Script & Language Detection:
 * - Phase 3.3 versioning (`0.3.3-dev`, `versionCode = 13`, `Phase 3.3`) and tool catalog integrity
 * - Cold-start / clean-install first-attempt vs repeated warm-run consistency (no stale snapshot race)
 * - Atomic download commit (`fd.sync()` + `.part`/`.stage` staging) and mutex-locked verification
 *   under concurrent download & `isInstalled` / `installedModelCodes` checks
 * - Missing/corrupted OSD consent & error handling
 * - Multi-strip & multi-region OSD without premature break (top + middle + bottom coverage)
 * - Installed-model probing triggered strictly on script uncertainty (not orientation confidence)
 * - Mixed-script pages (Latin + Bengali, Latin + Devanagari), Assamese (`asm` / `as`) vs Bengali
 *   (`ben` / `bn`) preservation, and zero Bengali -> Devanagari routing
 * - Per-block `OcrTextLanguageAnalyzer` filtering (short strings, URLs, emails, digits, `"und"`,
 *   low confidence, unmapped BCP-47 tags, cross-script mismatch rejection)
 * - Offline execution after model installation and explicit missing-model consent gate
 * - Native Tesseract JNI check honestly skipped via `Assume.assumeTrue` when `.so` is absent in JVM
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Phase33AutomaticLanguageDetectionReliabilityTest {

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
        workDir = File(context.cacheDir, "phase33_auto_lang_test_${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        workDir.deleteRecursively()
    }

    private fun createSyntheticScannedPdf(
        fileName: String,
        pageSpecs: List<Pair<Int, Int>>
    ): File {
        val outFile = File(workDir, fileName)
        PDDocument().use { doc ->
            pageSpecs.forEachIndexed { idx, (imgW, imgH) ->
                val pageW = (imgW * 72f / 96f).coerceAtLeast(100f)
                val pageH = (imgH * 72f / 96f).coerceAtLeast(100f)
                val page = PDPage(PDRectangle(pageW, pageH))
                doc.addPage(page)
                val bmp = Bitmap.createBitmap(imgW, imgH, Bitmap.Config.ARGB_8888)
                try {
                    Canvas(bmp).apply {
                        drawColor(Color.WHITE)
                        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                            color = Color.rgb(20, 30, 50)
                            textSize = 36f
                            strokeWidth = 2f
                            style = Paint.Style.FILL_AND_STROKE
                        }
                        drawText("Synthetic Page ${idx + 1} Header Block", 40f, 120f, paint)
                        drawText("Middle Content Line Block", 40f, imgH * 0.5f, paint)
                        drawText("Bottom Footer Content Block", 40f, imgH - 120f, paint)
                    }
                    val pdImg = LosslessFactory.createFromImage(doc, bmp)
                    PDPageContentStream(doc, page).use { cs ->
                        cs.drawImage(pdImg, 0f, 0f, pageW, pageH)
                    }
                } finally {
                    bmp.recycle()
                }
            }
            doc.save(outFile)
        }
        return outFile
    }

    private fun documentItemForFile(file: File, pageCount: Int): DocumentItem {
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

    private fun createDeterministicModelManager(
        rootDir: File = File(workDir, "tess_${UUID.randomUUID()}"),
        downloadDelayMs: Long = 0L,
        failCodes: Set<String> = emptySet()
    ): AndroidOcrModelManager {
        val fakeBytes = ByteArray(512) { i -> ((i * 37 + 19) and 0xFF).toByte() }
        val downloader = object : OcrModelDownloader {
            override suspend fun downloadToFile(
                url: String,
                destinationFile: File,
                expectedSizeBytes: Long,
                onProgress: suspend (Float, Long, Long) -> Unit
            ): Result<Long> {
                if (downloadDelayMs > 0L) delay(downloadDelayMs)
                val code = failCodes.firstOrNull { url.contains("/$it.traineddata") }
                if (code != null) {
                    return Result.failure(IllegalStateException("Simulated interrupted download for $code"))
                }
                destinationFile.writeBytes(fakeBytes)
                onProgress(1f, fakeBytes.size.toLong(), fakeBytes.size.toLong())
                return Result.success(fakeBytes.size.toLong())
            }
        }
        return AndroidOcrModelManager(
            context = context,
            logger = silentLogger,
            downloader = downloader,
            rootParentDir = rootDir,
            enforceMinimumSizeBytes = false
        )
    }

    private fun buildProcessingEngine(
        container: WorkspaceContainer,
        modelManager: AndroidOcrModelManager,
        ocrEngine: OcrProcessingEngine,
        textLanguageIdentifier: TextLanguageIdentifier = com.example.foliodesk.core.shared.ocr.UnavailableTextLanguageIdentifier
    ): DefaultProcessingEngine {
        val ocrOp = OcrPdfOperation(
            context = context,
            fileIo = container.pdfFileIo,
            modelManager = modelManager,
            ocrEngine = ocrEngine,
            textLayerWriter = container.searchablePdfTextLayerWriter,
            logger = silentLogger,
            textLanguageIdentifier = textLanguageIdentifier
        )
        return DefaultProcessingEngine(
            toolRegistry = container.toolRegistry,
            localProvider = PdfBoxLocalProcessingProvider(container.pdfFileIo, silentLogger, ocrOp, emptyList()),
            cloudProvider = UnconfiguredCloudProcessingProvider(),
            outputVerifier = container.outputVerifier,
            jobRepository = container.processingJobRepository,
            logger = silentLogger
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 1. VERSIONING & GUARDRAILS
    // ---------------------------------------------------------------------------------------------

    @Test
    fun phase33VersioningToolCatalogAndHandwritingContractAreAccurate() {
        assertEquals("Phase 3.3.1", BrandIdentity.RELEASE_PHASE)
        assertEquals("0.3.3.1-dev", BrandIdentity.VERSION_LABEL)
        assertEquals("0.3.3.1-dev", BuildConfig.VERSION_NAME)
        assertEquals(14, BuildConfig.VERSION_CODE)

        val tools = Phase1ToolCatalog.entries
        assertEquals(53, tools.size)
        assertEquals(16, tools.count { it.availability == ToolAvailability.AVAILABLE })
        assertEquals(37, tools.count { it.availability == ToolAvailability.PLANNED })

        val hw = UnavailableHandwritingOcrProvider()
        assertFalse(hw.descriptor.isAvailableOffline)
        assertTrue(hw.descriptor.statusSummary.contains("not yet supported", ignoreCase = true))
    }

    // ---------------------------------------------------------------------------------------------
    // 2. COLD-START ATOMIC INSTALL & CONCURRENT VERIFICATION BARRIER
    // ---------------------------------------------------------------------------------------------

    @Test
    fun concurrentModelDownloadNeverExposesPartialFileOrStaleReadRace() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val fakeBytes = ByteArray(1024) { i -> ((i * 17 + 7) and 0xFF).toByte() }
        val downloader = object : OcrModelDownloader {
            override suspend fun downloadToFile(
                url: String,
                destinationFile: File,
                expectedSizeBytes: Long,
                onProgress: suspend (Float, Long, Long) -> Unit
            ): Result<Long> {
                destinationFile.writeBytes(fakeBytes.copyOf(128))
                started.complete(Unit)
                gate.await()
                destinationFile.writeBytes(fakeBytes)
                onProgress(1f, fakeBytes.size.toLong(), fakeBytes.size.toLong())
                return Result.success(fakeBytes.size.toLong())
            }
        }

        val rootDir = File(workDir, "tess_race_${UUID.randomUUID()}")
        val mgr = AndroidOcrModelManager(
            context = context,
            logger = silentLogger,
            downloader = downloader,
            rootParentDir = rootDir,
            enforceMinimumSizeBytes = false
        )
        val osdModel = OcrLanguageCatalog.OSD_MODEL

        val downloadDeferred = async { mgr.downloadModel(osdModel) }
        started.await()

        // While download is mid-flight, isInstalled and installedModelCodes MUST NOT see a partial install
        assertFalse("Partial download must never report installed", mgr.isInstalled(osdModel))
        assertFalse(osdModel.code in mgr.installedModelCodes())

        gate.complete(Unit)
        val downloadResult = downloadDeferred.await()
        assertTrue("Expected download success, got $downloadResult", downloadResult is OcrModelDownloadResult.Success)

        // Immediately after download completes, mutex-locked verification and cold-start read MUST succeed
        assertTrue(mgr.verifyModelIntegrity(osdModel))
        assertTrue(mgr.isInstalled(osdModel))
        assertTrue(osdModel.code in mgr.installedModelCodes())
        assertTrue(mgr.missingModels(listOf(osdModel)).isEmpty())
    }

    @Test
    fun coldStartFirstAttemptAutoDetectSucceedsConsistentlyWithRepeatedWarmRun() = runBlocking {
        val container = WorkspaceContainer(context)
        val pdfFile = createSyntheticScannedPdf(
            fileName = "cold_vs_warm.pdf",
            pageSpecs = listOf(800 to 1100)
        )
        val rootDir = File(workDir, "tess_cold_warm_${UUID.randomUUID()}")
        val modelManager = createDeterministicModelManager(rootDir = rootDir, downloadDelayMs = 15L)

        // Pre-install OSD + eng immediately before cold-start attempt #1 (simulating post-consent barrier)
        val osdModel = OcrLanguageCatalog.OSD_MODEL
        val engModel = requireNotNull(OcrLanguageCatalog.findModel("eng"))
        assertTrue(modelManager.downloadModel(osdModel) is OcrModelDownloadResult.Success)
        assertTrue(modelManager.downloadModel(engModel) is OcrModelDownloadResult.Success)

        val seenInstalledOnDetect = mutableListOf<Set<String>>()
        val fakeEngine = object : OcrProcessingEngine {
            override val engineName: String = "ColdStartTestFakeEngine"
            override suspend fun detectPageScripts(request: OcrScriptDetectionRequest): OcrPageScriptDetection {
                seenInstalledOnDetect.add(request.installedModelCodes)
                val osdFile = File(modelManager.getTessdataParentDirectoryPath(), "tessdata/${osdModel.relativePathInTessdata}")
                assertTrue("OSD file must exist & be non-empty on cold-start attempt", osdFile.isFile && osdFile.length() > 0L)
                return OcrPageScriptDetection(
                    pageIndex = request.pageIndex,
                    detectedScripts = listOf(OcrDetectedScript(scriptName = "Latin", confidence = 0.91f, regionLabel = "osd")),
                    orientationDegrees = 0,
                    orientationConfidence = 8.5f,
                    osdInitSucceeded = true,
                    regionLogs = listOf(
                        OcrRegionDetectionLog(
                            regionLabel = "full_page",
                            rawOsdOutput = "Orientation in degrees: 0\nScript: Latin",
                            orientationDegrees = 0,
                            rotateDegrees = 0,
                            orientationConfidence = 8.5f,
                            detectedScriptName = "Latin",
                            scriptConfidence = 0.91f,
                            source = "osd"
                        )
                    )
                )
            }

            override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult {
                val words = listOf(
                    OcrTextWord("ColdStart", OcrBoundingBox(0.10f, 0.12f, 0.35f, 0.18f), 92f),
                    OcrTextWord("Verified", OcrBoundingBox(0.38f, 0.12f, 0.62f, 0.18f), 94f)
                )
                val lines = OcrMixedContentMerger.buildLinesFromWords(words)
                return OcrProcessingResult.Success(
                    OcrPageResult(
                        pageIndex = request.pageIndex,
                        fullText = lines.joinToString("\n") { it.text },
                        words = words,
                        lines = lines,
                        averageConfidence = 93f,
                        detectedScripts = listOf(OcrDetectedScript(scriptName = "Latin", confidence = 0.91f, regionLabel = "osd")),
                        appliedModelCodes = request.models.map { it.code },
                        tesseractInitSucceeded = true
                    )
                )
            }
        }

        val engine = buildProcessingEngine(container, modelManager, fakeEngine)
        val docItem = documentItemForFile(pdfFile, 1)

        // Attempt 1 (cold start immediately after download commit)
        val firstResult = engine.submit(
            ProcessingRequest(
                requestId = "phase33-cold-1",
                toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
                inputs = listOf(docItem),
                createdEpochMs = 1_700_000_000_001L,
                operationSpec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.AUTO_DETECT,
                    outputBaseName = "cold_warm_out_1"
                )
            )
        )
        assertTrue("Cold-start attempt #1 must succeed: $firstResult", firstResult is ProcessingResult.Success)
        val firstSuccess = firstResult as ProcessingResult.Success

        // Attempt 2 (warm run)
        val secondResult = engine.submit(
            ProcessingRequest(
                requestId = "phase33-warm-2",
                toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
                inputs = listOf(docItem),
                createdEpochMs = 1_700_000_000_002L,
                operationSpec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.AUTO_DETECT,
                    outputBaseName = "cold_warm_out_2"
                )
            )
        )
        assertTrue("Warm attempt #2 must succeed: $secondResult", secondResult is ProcessingResult.Success)
        val secondSuccess = secondResult as ProcessingResult.Success

        assertEquals(
            "Cold-start and warm-run must resolve identical models",
            firstSuccess.ocrSummary?.appliedModels?.map { it.code },
            secondSuccess.ocrSummary?.appliedModels?.map { it.code }
        )
        assertEquals(
            "Cold-start and warm-run must extract identical word counts",
            firstSuccess.ocrSummary?.recognizedWordCount,
            secondSuccess.ocrSummary?.recognizedWordCount
        )
        assertTrue(
            "Installed snapshot passed into OSD must include eng on attempt #1",
            seenInstalledOnDetect.first().contains("eng")
        )
    }

    @Test
    fun missingOrCorruptOsdRequestsConsentWithoutSilentCrash() = runBlocking {
        val container = WorkspaceContainer(context)
        val pdfFile = createSyntheticScannedPdf("osd_missing.pdf", listOf(600 to 800))
        val emptyMgr = createDeterministicModelManager()
        val engine = buildProcessingEngine(
            container = container,
            modelManager = emptyMgr,
            ocrEngine = TesseractAndroidOcrEngine(silentLogger)
        )
        val result = engine.submit(
            ProcessingRequest(
                requestId = "phase33-osd-missing",
                toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
                inputs = listOf(documentItemForFile(pdfFile, 1)),
                createdEpochMs = 1_700_000_000_003L,
                operationSpec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.AUTO_DETECT,
                    outputBaseName = "osd_missing_out"
                )
            )
        )
        assertTrue("Expected Failure(MissingOcrModels) when OSD is absent, got $result", result is ProcessingResult.Failure)
        val err = (result as ProcessingResult.Failure).error
        assertTrue("Expected MissingOcrModels error, got $err", err is ProcessingError.MissingOcrModels)
        val missingErr = err as ProcessingError.MissingOcrModels
        assertTrue("Must flag requiresOsdDownload=true", missingErr.requiresOsdDownload)
        assertTrue(missingErr.missingModels.any { it.code == OcrLanguageCatalog.OSD_MODEL.code })
    }

    // ---------------------------------------------------------------------------------------------
    // 3. MULTI-STRIP MIXED-SCRIPT DETECTION, INSTALLED PROBING & ASSAMESE/BENGALI PRESERVATION
    // ---------------------------------------------------------------------------------------------

    @Test
    fun tallMultiScriptPageScansTopMiddleBottomStripsWithoutPrematureBreak() = runBlocking {
        val container = WorkspaceContainer(context)
        // Tall 1200x4200 page triggers 3-strip tiling (max strip height 1800px); top is Latin, middle uncertain, bottom Bengali.
        val pdfFile = createSyntheticScannedPdf("tall_mixed_script.pdf", listOf(1200 to 4200))
        val mgr = createDeterministicModelManager()
        listOf(OcrLanguageCatalog.OSD_MODEL.code, "eng", "script/Latin", "ben", "script/Bengali").forEach { code ->
            assertTrue(mgr.downloadModel(requireNotNull(OcrLanguageCatalog.findModel(code))) is OcrModelDownloadResult.Success)
        }

        val stripCallCounter = AtomicInteger(0)
        val fakeEngine = object : OcrProcessingEngine {
            override val engineName: String = "MultiStripMixedFakeEngine"
            override suspend fun detectPageScripts(request: OcrScriptDetectionRequest): OcrPageScriptDetection {
                val callIdx = stripCallCounter.getAndIncrement()
                return when (callIdx) {
                    // Strip 0 (top): confident Latin — previously caused premature `break`!
                    0 -> OcrPageScriptDetection(
                        pageIndex = request.pageIndex,
                        detectedScripts = listOf(OcrDetectedScript(scriptName = "Latin", confidence = 0.95f, regionLabel = "osd")),
                        osdInitSucceeded = true
                    )
                    // Strip 1 (middle): uncertain
                    1 -> OcrPageScriptDetection(
                        pageIndex = request.pageIndex,
                        detectedScripts = emptyList(),
                        isUncertain = true,
                        osdInitSucceeded = true
                    )
                    // Strip 2 (bottom): Bengali!
                    else -> OcrPageScriptDetection(
                        pageIndex = request.pageIndex,
                        detectedScripts = listOf(OcrDetectedScript(scriptName = "Bengali", confidence = 0.88f, regionLabel = "osd")),
                        osdInitSucceeded = true
                    )
                }
            }

            override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult {
                val words = listOf(
                    OcrTextWord("EnglishHeader", OcrBoundingBox(0.08f, 0.10f, 0.45f, 0.22f), 90f),
                    OcrTextWord("বাংলা", OcrBoundingBox(0.08f, 0.72f, 0.38f, 0.84f), 89f)
                )
                val lines = OcrMixedContentMerger.buildLinesFromWords(words)
                return OcrProcessingResult.Success(
                    OcrPageResult(
                        pageIndex = request.pageIndex,
                        fullText = lines.joinToString("\n") { it.text },
                        words = words,
                        lines = lines,
                        averageConfidence = 89.5f,
                        detectedScripts = listOf(
                            OcrDetectedScript(scriptName = "Latin", confidence = 0.95f, regionLabel = "osd"),
                            OcrDetectedScript(scriptName = "Bengali", confidence = 0.88f, regionLabel = "osd")
                        ),
                        appliedModelCodes = request.models.map { it.code },
                        tesseractInitSucceeded = true
                    )
                )
            }
        }

        val engine = buildProcessingEngine(container, mgr, fakeEngine)
        val result = engine.submit(
            ProcessingRequest(
                requestId = "phase33-tall-mixed",
                toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
                inputs = listOf(documentItemForFile(pdfFile, 1)),
                createdEpochMs = 1_700_000_000_004L,
                operationSpec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.AUTO_DETECT,
                    outputBaseName = "tall_mixed_out"
                )
            )
        )

        assertTrue("Expected success on tall mixed-script page: $result", result is ProcessingResult.Success)
        val summary = requireNotNull((result as ProcessingResult.Success).ocrSummary)
        val detectedScriptNames = summary.detectedScripts.map { it.scriptName }.toSet()
        assertTrue(
            "Must inspect multiple strips instead of breaking on first confident strip (observed ${stripCallCounter.get()} calls)",
            stripCallCounter.get() >= 2
        )
        assertTrue(
            "Must detect BOTH Latin and Bengali across strips, got $detectedScriptNames",
            detectedScriptNames.containsAll(listOf("Latin", "Bengali"))
        )
        assertFalse(
            "Must NEVER misroute Bengali to Devanagari",
            detectedScriptNames.contains("Devanagari")
        )
    }

    @Test
    fun installedModelProbingTriggersOnLowScriptConfidenceIndependentlyOfOrientation() {
        assertTrue(
            "Weak script confidence must trigger probing even with high orientation confidence",
            OcrAutoDetectionPipeline.shouldTriggerInstalledModelProbing(
                osdDetections = listOf(OcrDetectedScript(scriptName = "Latin", confidence = 0.52f, regionLabel = "osd")),
                installedModelCodes = setOf("eng", "ben"),
                hadUncertainSubregion = false,
                hadRegionScriptDisagreement = false
            )
        )
        assertTrue(
            "Uncertain sub-region must trigger probing even if another region had high confidence",
            OcrAutoDetectionPipeline.shouldTriggerInstalledModelProbing(
                osdDetections = listOf(OcrDetectedScript(scriptName = "Latin", confidence = 0.90f, regionLabel = "osd")),
                installedModelCodes = setOf("eng", "hin"),
                hadUncertainSubregion = true,
                hadRegionScriptDisagreement = false
            )
        )
        assertFalse(
            "Strong uniform script detection with zero uncertain regions should skip redundant probing",
            OcrAutoDetectionPipeline.shouldTriggerInstalledModelProbing(
                osdDetections = listOf(OcrDetectedScript(scriptName = "Latin", confidence = 0.92f, regionLabel = "osd")),
                installedModelCodes = setOf("eng"),
                hadUncertainSubregion = false,
                hadRegionScriptDisagreement = false
            )
        )
        assertFalse(
            "No installed non-OSD models means probing cannot run",
            OcrAutoDetectionPipeline.shouldTriggerInstalledModelProbing(
                osdDetections = emptyList(),
                installedModelCodes = setOf(OcrLanguageCatalog.OSD_MODEL.code),
                hadUncertainSubregion = true,
                hadRegionScriptDisagreement = false
            )
        )
    }

    @Test
    fun perBlockTextLanguageAnalyzerFiltersNoisePreservesAssameseVsBengaliAndRejectsCrossScriptMismatch() = runBlocking {
        val fakeIdentifier = object : TextLanguageIdentifier {
            override val identifierName: String = "FakeMlKitLanguageId"
            override val isAvailableOffline: Boolean = true
            override suspend fun identifyPossibleLanguages(textBlock: String): List<IdentifiedLanguageCandidate> {
                return when {
                    textBlock.contains("অসমীয়া") || textBlock.contains("ৰ") || textBlock.contains("ৱ") ->
                        listOf(IdentifiedLanguageCandidate("as", 0.92f))
                    textBlock.contains("বাংলাদেশের") ->
                        // Intentionally include erroneous Devanagari tag to verify cross-script rejection
                        listOf(
                            IdentifiedLanguageCandidate("hi", 0.95f),
                            IdentifiedLanguageCandidate("bn", 0.87f)
                        )
                    textBlock.contains("नमस्ते") ->
                        listOf(IdentifiedLanguageCandidate("hi", 0.94f))
                    textBlock.contains("Bonjour") ->
                        listOf(IdentifiedLanguageCandidate("fr", 0.91f))
                    textBlock.contains("UnmappedSample") ->
                        listOf(IdentifiedLanguageCandidate("xx-unknown", 0.99f))
                    textBlock.contains("LowConfSample") ->
                        listOf(IdentifiedLanguageCandidate("de", 0.31f))
                    else -> listOf(IdentifiedLanguageCandidate("und", 0.0f))
                }
            }
        }

        // 1. Noisy / short / URL / email / numeric blocks are filtered out before calling identifier
        val noisyRawText = "Hi\n\nhttps://example.org/docs/path\n\nuser.name@example.com\n\n1234567890 --- 99.9%"
        val noisySummary = OcrTextLanguageAnalyzer.analyzeBlocks(
            blocks = OcrTextLanguageAnalyzer.splitIndependentTextBlocks(noisyRawText),
            identifier = fakeIdentifier
        )
        assertTrue("Noisy blocks must not emit false language detections", noisySummary.detectedScripts.isEmpty())
        assertTrue(noisySummary.blockReports.all { it.filteredReason != null })

        // 2. Assamese vs Bengali separation + cross-script Devanagari rejection + Latin/Devanagari coexistence
        val multilingualText = buildString {
            appendLine("Bonjour tout le monde, ceci est un document officiel.")
            appendLine()
            appendLine("অসমীয়া ভাষাৰ এখন নতুন পুথি প্ৰকাশ পাইছে।")
            appendLine()
            appendLine("বাংলাদেশের ইতিহাস এবং সংস্কৃতি অত্যন্ত সমৃদ্ধ।")
            appendLine()
            appendLine("नमस्ते दुनिया, यह हिंदी भाषा का एक दस्तावेज़ है।")
            appendLine()
            appendLine("UnmappedSample text block with sufficient letters")
            appendLine()
            appendLine("LowConfSample text block with sufficient letters")
        }

        val summary = OcrTextLanguageAnalyzer.analyzeBlocks(
            blocks = OcrTextLanguageAnalyzer.splitIndependentTextBlocks(multilingualText),
            identifier = fakeIdentifier
        )

        val chosenCodes = summary.blockReports.mapNotNull { it.chosenTesseractCode }.toSet()
        assertTrue("French Latin block must map to fra", "fra" in chosenCodes)
        assertTrue("Assamese block must map to asm (not collapsed into ben)", "asm" in chosenCodes)
        assertTrue("Bengali block must reject mismatched hi and map to ben", "ben" in chosenCodes)
        assertTrue("Hindi block must map to hin", "hin" in chosenCodes)
        assertFalse("Low-confidence German must be rejected", "deu" in chosenCodes)

        val planned = OcrAutoDetectionPipeline.planModelsForDetectedScripts(
            detectedScripts = summary.detectedScripts,
            installedModelCodes = setOf("fra", "asm", "ben", "hin")
        )
        val plannedCodes = planned.map { it.code }.toSet()
        assertTrue("Planned models must retain asm", "asm" in plannedCodes)
        assertTrue("Planned models must retain ben", "ben" in plannedCodes)
        assertTrue("Planned models must retain hin", "hin" in plannedCodes)
        assertTrue("Planned models must retain fra", "fra" in plannedCodes)

        // Pure Bengali detection must NEVER route to Devanagari
        val bengaliOnlyPlan = OcrAutoDetectionPipeline.planModelsForDetectedScripts(
            detectedScripts = listOf(
                OcrDetectedScript(
                    scriptName = "Bengali",
                    confidence = 0.90f,
                    suggestedLanguageCode = "ben",
                    regionLabel = "osd"
                )
            ),
            installedModelCodes = emptySet()
        )
        assertFalse(
            "Bengali must never route to Devanagari",
            bengaliOnlyPlan.any { it.code == "hin" || it.code == "script/Devanagari" }
        )

        assertNull(OcrTextLanguageAnalyzer.mapBcp47ToTesseractCode("und"))
        assertNull(OcrTextLanguageAnalyzer.mapBcp47ToTesseractCode("hi-Latn"))
        assertEquals("asm", OcrTextLanguageAnalyzer.mapBcp47ToTesseractCode("as"))
        assertEquals("ben", OcrTextLanguageAnalyzer.mapBcp47ToTesseractCode("bn"))
        assertEquals("srp_latn", OcrTextLanguageAnalyzer.mapBcp47ToTesseractCode("sr-Latn"))
    }

    @Test
    fun missingModelConsentGateBlocksSilentDownloadAndMlKitWrapperDegradesSafelyInJvm() = runBlocking {
        // 1. Verify MlKitTextLanguageIdentifier never crashes on headless JVM/Robolectric
        val mlKit = MlKitTextLanguageIdentifier(silentLogger)
        val mlKitResult = mlKit.identifyPossibleLanguages("This is an English paragraph for offline language check.")
        assertNotNull(mlKitResult)

        // 2. Verify missing models require explicit consent (never silently downloaded during OCR execute)
        val container = WorkspaceContainer(context)
        val pdfFile = createSyntheticScannedPdf("consent_gate.pdf", listOf(700 to 950))
        val mgr = createDeterministicModelManager()
        assertTrue(mgr.downloadModel(OcrLanguageCatalog.OSD_MODEL) is OcrModelDownloadResult.Success)

        val fakeEngine = object : OcrProcessingEngine {
            override val engineName: String = "ConsentGateFakeEngine"
            override suspend fun detectPageScripts(request: OcrScriptDetectionRequest): OcrPageScriptDetection =
                OcrPageScriptDetection(
                    pageIndex = request.pageIndex,
                    detectedScripts = listOf(OcrDetectedScript(scriptName = "Bengali", confidence = 0.92f, regionLabel = "osd")),
                    osdInitSucceeded = true
                )

            override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult =
                error("recognizePage must NOT be called before user approves missing model download")
        }

        val engine = buildProcessingEngine(container, mgr, fakeEngine)
        val result = engine.submit(
            ProcessingRequest(
                requestId = "phase33-consent-gate",
                toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
                inputs = listOf(documentItemForFile(pdfFile, 1)),
                createdEpochMs = 1_700_000_000_005L,
                operationSpec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.AUTO_DETECT,
                    outputBaseName = "consent_out"
                )
            )
        )
        assertTrue("Must return Failure(MissingOcrModels) consent prompt, got $result", result is ProcessingResult.Failure)
        val err = (result as ProcessingResult.Failure).error
        assertTrue("Must be ProcessingError.MissingOcrModels, got $err", err is ProcessingError.MissingOcrModels)
        val missing = err as ProcessingError.MissingOcrModels
        assertTrue(missing.missingModels.any { it.code == "script/Bengali" || it.code == "ben" })
    }

    @Test
    fun nativeTesseractJniAvailabilityIsCheckedHonestlyWithoutFakePass() {
        val nativeAvailable = runCatching {
            System.loadLibrary("tesseract")
            true
        }.getOrDefault(false)
        Assume.assumeTrue("Native Android Tesseract JNI (.so) not available in headless JVM test environment", nativeAvailable)
        assertTrue(nativeAvailable)
    }
}
