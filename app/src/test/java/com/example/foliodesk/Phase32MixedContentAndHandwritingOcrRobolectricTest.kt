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
import com.example.foliodesk.core.shared.ocr.EmbeddedWordBox
import com.example.foliodesk.core.shared.ocr.HandwritingOcrProvider
import com.example.foliodesk.core.shared.ocr.HandwritingRecognitionRequest
import com.example.foliodesk.core.shared.ocr.HandwritingRecognitionResult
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
import com.example.foliodesk.core.shared.ocr.OcrProviderDescriptor
import com.example.foliodesk.core.shared.ocr.OcrRecognitionCapability
import com.example.foliodesk.core.shared.ocr.OcrScriptDetectionRequest
import com.example.foliodesk.core.shared.ocr.OcrTextSource
import com.example.foliodesk.core.shared.ocr.OcrTextWord
import com.example.foliodesk.core.shared.ocr.UnavailableHandwritingOcrProvider
import com.example.foliodesk.core.shared.processing.PdfOperationSpec
import com.example.foliodesk.core.shared.processing.ProcessingError
import com.example.foliodesk.core.shared.processing.ProcessingRequest
import com.example.foliodesk.core.shared.processing.ProcessingResult
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.example.foliodesk.di.WorkspaceContainer
import com.example.foliodesk.platform.android.ocr.AndroidOcrModelManager
import com.example.foliodesk.platform.android.ocr.OcrModelDownloader
import com.example.foliodesk.platform.android.ocr.PdfPageRegionAnalyzer
import com.example.foliodesk.presentation.brand.BrandIdentity
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.rendering.ImageType
import com.tom_roush.pdfbox.rendering.PDFRenderer
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.UUID

/**
 * Comprehensive Phase 3.2 Robolectric verification suite covering:
 * - Versioning & tool catalog guardrails (0.3.2-dev, versionCode 9, 16 AVAILABLE / 37 PLANNED)
 * - Pure-Kotlin [OcrMixedContentMerger] coordinate remapping & geometric deduplication
 * - All 10 required OCR test fixtures:
 *   1. Pure digital PDF (preserved without redundant OCR)
 *   2. Fully scanned printed PDF
 *   3. Mixed digital + scanned image PDF (plus decorative solid-color banner skipping)
 *   4. Screenshot-with-text embedded inside digital PDF
 *   5. Photo-with-printed-text embedded inside PDF (visual fidelity preserved)
 *   6. Handwritten English fixture (tested SEPARATELY: honest unsupported default + pluggable provider)
 *   7. Handwritten Bengali/Hindi fixture (tested SEPARATELY: honest unsupported default + pluggable provider)
 *   8. Mixed-language scanned PDF (Latin + Bengali + Devanagari auto-detection)
 *   9. Multi-page mixed-content PDF (digital + mixed + scanned + blank)
 *   10. Blank / decorative-only PDF + cancellation temp-file cleanup + missing-model consent gate
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Phase32MixedContentAndHandwritingOcrRobolectricTest {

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
        workDir = File(context.cacheDir, "phase32_ocr_test_${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        workDir.deleteRecursively()
    }

    // ---------------------------------------------------------------------------------------------
    // TEST FIXTURE HELPERS
    // ---------------------------------------------------------------------------------------------

    private fun createHighContrastTextBitmap(
        width: Int = 360,
        height: Int = 140,
        bgColor: Int = Color.WHITE,
        inkColor: Int = Color.BLACK,
        textLines: List<String> = listOf("INVOICE #4821", "TOTAL DUE 950.00")
    ): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(bgColor)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = inkColor
            textSize = 28f
            strokeWidth = 2.5f
        }
        var y = 42f
        for (line in textLines) {
            canvas.drawText(line, 18f, y, paint)
            for (x in 20 until (width - 20) step 14) {
                canvas.drawLine(x.toFloat(), y - 18f, (x + 4).toFloat(), y + 2f, paint)
            }
            y += 44f
        }
        return bmp
    }

    private fun createSolidDecorativeBitmap(
        width: Int = 360,
        height: Int = 80,
        color: Int = Color.rgb(34, 96, 182)
    ): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        Canvas(bmp).drawColor(color)
        return bmp
    }

    private fun createPhotoTextBitmap(width: Int = 360, height: Int = 180): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.rgb(188, 180, 168))
        val signPaint = Paint().apply { color = Color.rgb(245, 245, 240) }
        canvas.drawRect(24f, 24f, width - 24f, height - 24f, signPaint)
        val inkPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(20, 24, 28)
            textSize = 30f
            strokeWidth = 3f
        }
        canvas.drawText("PHOTO SIGNAGE 2026", 40f, 84f, inkPaint)
        for (x in 42 until (width - 42) step 12) {
            canvas.drawLine(x.toFloat(), 98f, (x + 5).toFloat(), 126f, inkPaint)
        }
        return bmp
    }

    private fun createHandwritingStrokeBitmap(width: Int = 360, height: Int = 160): Bitmap {
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(Color.rgb(252, 250, 242))
        val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.rgb(18, 42, 120)
            strokeWidth = 4f
            style = Paint.Style.STROKE
        }
        var x = 28f
        while (x < width - 36f) {
            canvas.drawLine(x, 62f, x + 10f, 104f, pen)
            canvas.drawLine(x + 10f, 104f, x + 18f, 58f, pen)
            x += 18f
        }
        return bmp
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

    private fun createOcrRequest(
        id: String,
        file: File,
        pageCount: Int,
        spec: PdfOperationSpec.OcrPdfSpec
    ): ProcessingRequest = ProcessingRequest(
        requestId = id,
        toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
        inputs = listOf(createDocumentItem(file, pageCount)),
        operationSpec = spec,
        createdEpochMs = System.currentTimeMillis()
    )

    private fun createModelManager(preInstalledCodes: Set<String>): AndroidOcrModelManager {
        val fakeBytes = ByteArray(256) { i -> ((i * 31 + 7) and 0xFF).toByte() }
        val downloader = object : OcrModelDownloader {
            override suspend fun downloadToFile(
                url: String,
                destinationFile: File,
                expectedSizeBytes: Long,
                onProgress: suspend (Float, Long, Long) -> Unit
            ): Result<Long> {
                destinationFile.writeBytes(fakeBytes)
                onProgress(1f, 256L, 256L)
                return Result.success(256L)
            }
        }
        val mgr = AndroidOcrModelManager(
            context = context,
            logger = silentLogger,
            downloader = downloader,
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

    private fun makePageResult(
        pageIndex: Int,
        words: List<OcrTextWord>,
        confidence: Float = 92f
    ): OcrPageResult {
        val lines = OcrMixedContentMerger.buildLinesFromWords(words)
        return OcrPageResult(
            pageIndex = pageIndex,
            fullText = lines.joinToString("\n") { it.text },
            words = words,
            lines = lines,
            averageConfidence = if (words.isEmpty()) null else confidence,
            source = OcrTextSource.OCR
        )
    }

    private suspend fun resolveOutputFile(container: WorkspaceContainer, uriReference: String): File =
        container.pdfFileIo.materializeInput(
            uriReference = uriReference,
            workDir = workDir,
            label = "verify_${System.nanoTime()}"
        ).getOrThrow()

    private fun countOccurrences(haystack: String, needle: String): Int {
        if (needle.isEmpty()) return 0
        var count = 0
        var index = haystack.indexOf(needle, ignoreCase = true)
        while (index >= 0) {
            count++
            index = haystack.indexOf(needle, startIndex = index + needle.length, ignoreCase = true)
        }
        return count
    }

    // ---------------------------------------------------------------------------------------------
    // 1. VERSIONING & TOOL CATALOG GUARDRAILS
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `versioning matches Phase 3_2 dev release and keeps 16 available and 37 planned tools unchanged`() {
        assertEquals("Phase 3.2.2.1", BrandIdentity.RELEASE_PHASE)
        assertEquals("0.3.2.2.1-dev", BrandIdentity.VERSION_LABEL)
        assertEquals("0.3.2.2.1-dev", BuildConfig.VERSION_NAME)
        assertEquals(12, BuildConfig.VERSION_CODE)

        val tools = Phase1ToolCatalog.entries
        assertEquals(53, tools.size)
        assertEquals(16, tools.count { it.availability == ToolAvailability.AVAILABLE })
        assertEquals(37, tools.count { it.availability == ToolAvailability.PLANNED })
    }

    // ---------------------------------------------------------------------------------------------
    // 2. PURE MERGER: REGION REMAPPING + GEOMETRIC DEDUPLICATION + READING ORDER
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `mixed content merger remaps region boxes, deduplicates embedded digital words, and preserves new image text`() {
        val regionBox = OcrBoundingBox(left = 0.10f, top = 0.50f, right = 0.90f, bottom = 0.80f)
        val regionWords = listOf(
            OcrTextWord("Scanned", OcrBoundingBox(0.10f, 0.20f, 0.40f, 0.40f), confidence = 94f),
            OcrTextWord("Receipt", OcrBoundingBox(0.45f, 0.20f, 0.80f, 0.40f), confidence = 91f)
        )
        val remapped = OcrMixedContentMerger.remapRegionWordsToPage(regionWords, regionBox)
        assertEquals(2, remapped.size)
        assertEquals(0.18f, remapped[0].boundingBox.left, 0.002f)
        assertEquals(0.56f, remapped[0].boundingBox.top, 0.002f)
        assertEquals(0.74f, remapped[1].boundingBox.right, 0.002f)

        val embedded = listOf(
            EmbeddedWordBox("Digital", OcrBoundingBox(0.10f, 0.10f, 0.25f, 0.15f)),
            EmbeddedWordBox("Header", OcrBoundingBox(0.28f, 0.10f, 0.45f, 0.15f))
        )
        val duplicateOfDigital = OcrTextWord("Digital", OcrBoundingBox(0.105f, 0.102f, 0.248f, 0.149f), confidence = 88f)
        val lowConfidenceNoise = OcrTextWord("!", OcrBoundingBox(0.85f, 0.85f, 0.87f, 0.88f), confidence = 12f)
        val overlappingLowerConfDup = remapped[0].copy(confidence = 60f)

        val merged = OcrMixedContentMerger.mergeAndDeduplicate(
            ocrWords = remapped + listOf(duplicateOfDigital, lowConfidenceNoise, overlappingLowerConfDup),
            embeddedWords = embedded
        )
        assertEquals(2, merged.newOcrWordsToEmbed.size)
        assertEquals(listOf("Scanned", "Receipt"), merged.newOcrWordsToEmbed.map { it.text })
        assertEquals(1, merged.duplicateEmbeddedWordsSkipped)
        assertEquals(1, merged.duplicateRegionWordsSkipped)
        assertEquals(1, merged.lowConfidenceNoiseSkipped)
        assertTrue(merged.combinedReadingOrderText.contains("Digital Header"))
        assertTrue(merged.combinedReadingOrderText.contains("Scanned Receipt"))
    }

    // ---------------------------------------------------------------------------------------------
    // 3. FIXTURES 1 & 2: PURE DIGITAL PDF (SKIPPED) + FULLY SCANNED PRINTED PDF (OCR-ED)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `fixture 1 pure digital pdf is preserved untouched and fixture 2 fully scanned pdf becomes verified searchable pdf`() = runBlocking {
        // Fixture 1: Pure digital PDF
        val pureDigitalFile = File(workDir, "fixture1_pure_digital.pdf")
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.A4)
            doc.addPage(page)
            PDPageContentStream(doc, page).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA_BOLD, 16f)
                cs.newLineAtOffset(72f, 740f)
                cs.showText("Pure Digital Contract Clause Alpha 2026")
                cs.endText()
            }
            doc.save(pureDigitalFile)
        }

        // Fixture 2: Fully scanned printed PDF
        val scannedFile = File(workDir, "fixture2_scanned_printed.pdf")
        val scannedBmp = createHighContrastTextBitmap(textLines = listOf("SCANNED INVOICE", "ALPHA 9001"))
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.A4)
            doc.addPage(page)
            val xImg = LosslessFactory.createFromImage(doc, scannedBmp)
            PDPageContentStream(doc, page).use { cs ->
                cs.drawImage(xImg, 40f, 200f, 515f, 400f)
            }
            doc.save(scannedFile)
        }
        scannedBmp.recycle()

        var engineCalls = 0
        val fakeEngine = object : OcrProcessingEngine {
            override val engineName: String = "TestFixture12Engine"
            override suspend fun detectPageScripts(request: OcrScriptDetectionRequest) = OcrPageScriptDetection(
                pageIndex = request.pageIndex,
                detectedScripts = listOf(OcrDetectedScript("Latin", 95f, "eng"))
            )

            override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult {
                engineCalls++
                return OcrProcessingResult.Success(
                    makePageResult(
                        pageIndex = request.pageIndex,
                        words = listOf(
                            OcrTextWord("SCANNED", OcrBoundingBox(0.10f, 0.25f, 0.35f, 0.32f), 95f),
                            OcrTextWord("INVOICE", OcrBoundingBox(0.38f, 0.25f, 0.64f, 0.32f), 94f),
                            OcrTextWord("ALPHA9001", OcrBoundingBox(0.10f, 0.38f, 0.42f, 0.45f), 93f)
                        )
                    )
                )
            }
        }

        val modelMgr = createModelManager(setOf("eng"))
        val container = WorkspaceContainer(
            context = context,
            ocrModelManagerOverride = modelMgr,
            ocrProcessingEngineOverride = fakeEngine
        )

        // Inspect & run Fixture 1 (Pure digital)
        val digitalInspect = container.ocrPdfOperation.inspectDocument(Uri.fromFile(pureDigitalFile).toString()).getOrThrow()
        assertEquals(setOf(0), digitalInspect.embeddedTextPageIndices)
        assertTrue(digitalInspect.mixedContentPageIndices.isEmpty())
        assertTrue(digitalInspect.scannedPageIndices.isEmpty())

        val digitalRes = container.processingEngine.submit(
            createOcrRequest(
                id = "f1-digital",
                file = pureDigitalFile,
                pageCount = 1,
                spec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.MANUAL,
                    manualLanguageCodes = listOf("eng"),
                    outputBaseName = "pure_digital_out"
                )
            )
        )
        assertTrue("Expected Success for pure digital PDF, got $digitalRes", digitalRes is ProcessingResult.Success)
        val digitalSummary = requireNotNull((digitalRes as ProcessingResult.Success).ocrSummary)
        assertEquals(0, engineCalls)
        assertEquals(1, digitalSummary.embeddedTextPreservedPages)
        assertEquals(0, digitalSummary.ocrProcessedPages)

        // Inspect & run Fixture 2 (Fully scanned)
        val scannedInspect = container.ocrPdfOperation.inspectDocument(Uri.fromFile(scannedFile).toString()).getOrThrow()
        assertEquals(setOf(0), scannedInspect.scannedPageIndices)

        val scannedRes = container.processingEngine.submit(
            createOcrRequest(
                id = "f2-scanned",
                file = scannedFile,
                pageCount = 1,
                spec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.MANUAL,
                    manualLanguageCodes = listOf("eng"),
                    outputBaseName = "scanned_out"
                )
            )
        )
        assertTrue("Expected Success for scanned PDF, got $scannedRes", scannedRes is ProcessingResult.Success)
        val scannedSuccess = scannedRes as ProcessingResult.Success
        assertEquals(1, engineCalls)
        val scannedOutFile = resolveOutputFile(container, scannedSuccess.outputUriReferences.first())
        PDDocument.load(scannedOutFile).use { outDoc ->
            val extracted = PDFTextStripper().getText(outDoc)
            assertTrue("Expected OCR text in scanned PDF, got: $extracted", extracted.contains("SCANNED"))
            assertTrue("Expected ALPHA9001 in scanned PDF, got: $extracted", extracted.contains("ALPHA9001"))
            val rendered = PDFRenderer(outDoc).renderImageWithDPI(0, 72f, ImageType.ARGB)
            assertTrue(rendered.width > 100 && rendered.height > 100)
            rendered.recycle()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 4. FIXTURES 3, 4 & 5: MIXED DIGITAL + IMAGE + DECORATIVE BANNER + SCREENSHOT + PHOTO
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `fixtures 3 4 and 5 detect embedded images alongside digital text, skip decorative banners, and merge without duplicating digital text`() = runBlocking {
        val mixedFile = File(workDir, "fixture345_mixed_screenshot_photo.pdf")
        val decorativeBanner = createSolidDecorativeBitmap(width = 360, height = 70)
        val screenshotBmp = createHighContrastTextBitmap(textLines = listOf("SCREENSHOT CODE", "TICKET-774"))
        val photoBmp = createPhotoTextBitmap()

        val analyzer = PdfPageRegionAnalyzer()
        assertFalse("Flat solid banner must be rejected as non-text decorative", analyzer.hasLikelyTextContent(decorativeBanner))
        assertTrue("Screenshot bitmap must pass likely-text filter", analyzer.hasLikelyTextContent(screenshotBmp))
        assertTrue("Photo with signage must pass likely-text filter", analyzer.hasLikelyTextContent(photoBmp))

        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.A4)
            doc.addPage(page)
            val bannerImg = LosslessFactory.createFromImage(doc, decorativeBanner)
            val shotImg = LosslessFactory.createFromImage(doc, screenshotBmp)
            val photoImg = LosslessFactory.createFromImage(doc, photoBmp)

            PDPageContentStream(doc, page).use { cs ->
                // Selectable digital text at top
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA_BOLD, 16f)
                cs.newLineAtOffset(60f, 770f)
                cs.showText("Digital Summary Header FolioDesk")
                cs.endText()

                // Flat solid decorative banner (must be filtered out)
                cs.drawImage(bannerImg, 60f, 660f, 475f, 50f)

                // Screenshot image with text
                cs.drawImage(shotImg, 60f, 400f, 475f, 180f)

                // Photo with printed signage text
                cs.drawImage(photoImg, 60f, 120f, 475f, 200f)
            }
            doc.save(mixedFile)
        }
        decorativeBanner.recycle()
        screenshotBmp.recycle()
        photoBmp.recycle()

        var regionOcrCallCount = 0
        val regionEngine = object : OcrProcessingEngine {
            override val engineName: String = "TestMixedRegionEngine"
            override suspend fun detectPageScripts(request: OcrScriptDetectionRequest) = OcrPageScriptDetection(
                pageIndex = request.pageIndex,
                detectedScripts = listOf(OcrDetectedScript("Latin", 95f, "eng"))
            )

            override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult {
                regionOcrCallCount++
                val words = if (regionOcrCallCount == 1) {
                    listOf(
                        OcrTextWord("SCREENSHOT", OcrBoundingBox(0.10f, 0.25f, 0.50f, 0.45f), 94f),
                        OcrTextWord("TICKET774", OcrBoundingBox(0.55f, 0.25f, 0.88f, 0.45f), 92f)
                    )
                } else {
                    listOf(
                        OcrTextWord("PHOTOSIGN", OcrBoundingBox(0.12f, 0.30f, 0.52f, 0.52f), 91f),
                        OcrTextWord("YEAR2026", OcrBoundingBox(0.56f, 0.30f, 0.86f, 0.52f), 90f)
                    )
                }
                return OcrProcessingResult.Success(makePageResult(request.pageIndex, words))
            }
        }

        val container = WorkspaceContainer(
            context = context,
            ocrModelManagerOverride = createModelManager(setOf("eng")),
            ocrProcessingEngineOverride = regionEngine
        )

        val inspection = container.ocrPdfOperation.inspectDocument(Uri.fromFile(mixedFile).toString()).getOrThrow()
        assertEquals("Mixed page must appear in mixedContentPageIndices", setOf(0), inspection.mixedContentPageIndices)
        assertTrue("Pure embedded set must exclude mixed-content page", inspection.embeddedTextPageIndices.isEmpty())
        assertTrue("Expected >= 3 candidate image regions detected", inspection.detectedImageRegionCount >= 3)

        val result = container.processingEngine.submit(
            createOcrRequest(
                id = "f345-mixed",
                file = mixedFile,
                pageCount = 1,
                spec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.MANUAL,
                    manualLanguageCodes = listOf("eng"),
                    outputBaseName = "mixed_out"
                )
            )
        )
        assertTrue("Expected Success on mixed-content PDF, got $result", result is ProcessingResult.Success)
        val success = result as ProcessingResult.Success
        val summary = requireNotNull(success.ocrSummary)

        assertEquals("Exactly 2 text-bearing image regions (screenshot + photo) should run OCR (banner skipped)", 2, regionOcrCallCount)
        assertEquals(1, summary.mixedContentPagesProcessed)
        assertEquals(2, summary.regionsOcrProcessed)
        assertEquals(1, summary.embeddedTextPreservedPages)

        val outFile = resolveOutputFile(container, success.outputUriReferences.first())
        PDDocument.load(outFile).use { outDoc ->
            assertEquals(1, outDoc.numberOfPages)
            val fullText = PDFTextStripper().getText(outDoc)
            assertTrue("Original digital text must remain intact: $fullText", fullText.contains("Digital Summary Header FolioDesk"))
            assertEquals("Digital header must NOT be duplicated", 1, countOccurrences(fullText, "FolioDesk"))
            assertTrue("Screenshot text must be searchable: $fullText", fullText.contains("SCREENSHOT"))
            assertTrue("Screenshot ticket code must be searchable: $fullText", fullText.contains("TICKET774"))
            assertTrue("Photo signage text must be searchable: $fullText", fullText.contains("PHOTOSIGN"))
            assertTrue("Photo year must be searchable: $fullText", fullText.contains("YEAR2026"))

            val rendered = PDFRenderer(outDoc).renderImageWithDPI(0, 72f, ImageType.ARGB)
            var nonWhitePixels = 0
            for (y in 0 until rendered.height step 8) {
                for (x in 0 until rendered.width step 8) {
                    val p = rendered.getPixel(x, y)
                    if (Color.red(p) < 245 || Color.green(p) < 245 || Color.blue(p) < 245) {
                        nonWhitePixels++
                    }
                }
            }
            assertTrue("Rendered mixed PDF must retain embedded visual content", nonWhitePixels > 50)
            rendered.recycle()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 5. FIXTURES 6 & 7: HANDWRITING (ENGLISH + BENGALI/HINDI) TESTED SEPARATELY FROM PRINTED OCR
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `fixtures 6 and 7 report unsupported handwriting honestly by default and support pluggable English and Indic handwriting providers`() = runBlocking {
        val defaultProvider = UnavailableHandwritingOcrProvider()
        assertFalse(defaultProvider.descriptor.isAvailableOffline)
        assertFalse(defaultProvider.isReadyForLanguages(listOf("eng")))
        val dummyBmp = createHandwritingStrokeBitmap()
        val directResult = defaultProvider.recognizeHandwritingRegion(
            HandwritingRecognitionRequest(
                pageIndex = 0,
                regionBoundingBox = OcrBoundingBox(0f, 0f, 1f, 1f),
                regionBitmap = dummyBmp,
                imageWidthPx = dummyBmp.width,
                imageHeightPx = dummyBmp.height,
                preferredLanguageCodes = listOf("eng")
            )
        )
        assertTrue(
            "Default handwriting provider must return Unsupported, never silent success",
            directResult is HandwritingRecognitionResult.Unsupported
        )

        val hwEnglishFile = File(workDir, "fixture6_handwritten_en.pdf")
        val hwIndicFile = File(workDir, "fixture7_handwritten_indic.pdf")
        for (target in listOf(hwEnglishFile, hwIndicFile)) {
            PDDocument().use { doc ->
                val page = PDPage(PDRectangle.A4)
                doc.addPage(page)
                val xImg = LosslessFactory.createFromImage(doc, dummyBmp)
                PDPageContentStream(doc, page).use { cs ->
                    cs.drawImage(xImg, 60f, 320f, 475f, 220f)
                }
                doc.save(target)
            }
        }
        dummyBmp.recycle()

        val printedOnlyEngine = object : OcrProcessingEngine {
            override val engineName: String = "TestPrintedOnlyEngine"
            override suspend fun detectPageScripts(request: OcrScriptDetectionRequest) = OcrPageScriptDetection(
                pageIndex = request.pageIndex,
                detectedScripts = listOf(OcrDetectedScript("Latin", 90f, "eng"))
            )

            override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult =
                OcrProcessingResult.Success(makePageResult(request.pageIndex, emptyList()))
        }

        // Part A: Default UnavailableHandwritingOcrProvider -> honestly reports unsupported & 0 words
        val defaultContainer = WorkspaceContainer(
            context = context,
            ocrModelManagerOverride = createModelManager(setOf("eng")),
            ocrProcessingEngineOverride = printedOnlyEngine
        )
        val defaultRun = defaultContainer.processingEngine.submit(
            createOcrRequest(
                id = "f6-default",
                file = hwEnglishFile,
                pageCount = 1,
                spec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.MANUAL,
                    manualLanguageCodes = listOf("eng"),
                    outputBaseName = "hw_en_default"
                )
            )
        )
        assertTrue(defaultRun is ProcessingResult.Success)
        val defaultSummary = requireNotNull((defaultRun as ProcessingResult.Success).ocrSummary)
        assertFalse("Default build must honestly report handwritingSupported=false", defaultSummary.handwritingSupported)
        assertEquals("Unsupported handwriting must NOT be counted as recognized words", 0, defaultSummary.recognizedWordCount)
        assertTrue(defaultSummary.handwritingStatusNote.orEmpty().contains("Not yet supported", ignoreCase = true))

        // Part B: Pluggable HandwritingOcrProvider injected -> English & Bengali/Hindi handwriting embedded cleanly
        val pluggableHwProvider = object : HandwritingOcrProvider {
            override val descriptor = OcrProviderDescriptor(
                providerId = "test_htr_provider",
                displayName = "Test Offline HTR",
                capabilities = setOf(OcrRecognitionCapability.HANDWRITING),
                supportedLanguageCodes = listOf("eng", "ben", "hin"),
                isAvailableOffline = true,
                statusSummary = "Offline HTR ready"
            )

            override suspend fun isReadyForLanguages(languageCodes: List<String>): Boolean = true

            override suspend fun recognizeHandwritingRegion(
                request: HandwritingRecognitionRequest
            ): HandwritingRecognitionResult {
                val words = if (request.preferredLanguageCodes.contains("ben") || request.preferredLanguageCodes.contains("hin")) {
                    listOf(
                        OcrTextWord("বাংলা", OcrBoundingBox(0.12f, 0.35f, 0.38f, 0.45f), 89f),
                        OcrTextWord("नमस्ते", OcrBoundingBox(0.42f, 0.35f, 0.70f, 0.45f), 88f)
                    )
                } else {
                    listOf(
                        OcrTextWord("Handwritten", OcrBoundingBox(0.12f, 0.35f, 0.46f, 0.45f), 91f),
                        OcrTextWord("Memo", OcrBoundingBox(0.50f, 0.35f, 0.72f, 0.45f), 90f)
                    )
                }
                return HandwritingRecognitionResult.Recognized(
                    words = words,
                    averageConfidence = 90f,
                    languageCodesUsed = request.preferredLanguageCodes,
                    providerId = descriptor.providerId
                )
            }
        }

        val htrContainer = WorkspaceContainer(
            context = context,
            ocrModelManagerOverride = createModelManager(setOf("eng", "ben", "hin")),
            ocrProcessingEngineOverride = printedOnlyEngine,
            handwritingOcrProviderOverride = pluggableHwProvider
        )

        val hwEnRes = htrContainer.processingEngine.submit(
            createOcrRequest(
                id = "f6-htr-en",
                file = hwEnglishFile,
                pageCount = 1,
                spec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.MANUAL,
                    manualLanguageCodes = listOf("eng"),
                    outputBaseName = "hw_en_htr"
                )
            )
        ) as ProcessingResult.Success
        val hwEnSummary = requireNotNull(hwEnRes.ocrSummary)
        assertTrue(hwEnSummary.handwritingSupported)
        assertEquals(2, hwEnSummary.recognizedWordCount)
        PDDocument.load(resolveOutputFile(htrContainer, hwEnRes.outputUriReferences.first())).use { outDoc ->
            val txt = PDFTextStripper().getText(outDoc)
            assertTrue("Expected handwritten English text embedded: $txt", txt.contains("Handwritten"))
            assertTrue("Expected handwritten Memo embedded: $txt", txt.contains("Memo"))
        }

        val hwIndicRes = htrContainer.processingEngine.submit(
            createOcrRequest(
                id = "f7-htr-indic",
                file = hwIndicFile,
                pageCount = 1,
                spec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.MANUAL,
                    manualLanguageCodes = listOf("ben", "hin"),
                    outputBaseName = "hw_indic_htr"
                )
            )
        ) as ProcessingResult.Success
        val hwIndicSummary = requireNotNull(hwIndicRes.ocrSummary)
        assertTrue(hwIndicSummary.handwritingSupported)
        assertEquals(2, hwIndicSummary.recognizedWordCount)
        PDDocument.load(resolveOutputFile(htrContainer, hwIndicRes.outputUriReferences.first())).use { outDoc ->
            val txt = PDFTextStripper().getText(outDoc)
            assertTrue("Expected Bengali handwritten text preserved: $txt", txt.contains("বাংলা"))
            assertTrue("Expected Hindi handwritten text preserved: $txt", txt.contains("नमस्ते"))
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 6. FIXTURES 8 & 9: MIXED-LANGUAGE AUTO-DETECT + MULTI-PAGE MIXED DOCUMENT
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `fixtures 8 and 9 handle mixed-language auto-detection and multi-page digital plus mixed plus scanned plus blank document`() = runBlocking {
        val multiFile = File(workDir, "fixture89_multipage_mixed_multilang.pdf")
        val imgBmp = createHighContrastTextBitmap(textLines = listOf("MULTILANG REGION", "BEN HIN"))

        PDDocument().use { doc ->
            // Page 0: Pure digital
            val p0 = PDPage(PDRectangle.A4)
            doc.addPage(p0)
            PDPageContentStream(doc, p0).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA_BOLD, 15f)
                cs.newLineAtOffset(72f, 750f)
                cs.showText("Page One Pure Digital Specification")
                cs.endText()
            }

            // Page 1: Mixed digital + image
            val p1 = PDPage(PDRectangle.A4)
            doc.addPage(p1)
            val xImg1 = LosslessFactory.createFromImage(doc, imgBmp)
            PDPageContentStream(doc, p1).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA_BOLD, 15f)
                cs.newLineAtOffset(72f, 760f)
                cs.showText("Page Two Digital Caption Above Image")
                cs.endText()
                cs.drawImage(xImg1, 72f, 300f, 450f, 200f)
            }

            // Page 2: Fully scanned, rotated 90 degrees
            val p2 = PDPage(PDRectangle.A4).apply { rotation = 90 }
            doc.addPage(p2)
            val xImg2 = LosslessFactory.createFromImage(doc, imgBmp)
            PDPageContentStream(doc, p2).use { cs ->
                cs.drawImage(xImg2, 60f, 220f, 460f, 260f)
            }

            // Page 3: Completely blank
            doc.addPage(PDPage(PDRectangle.A4))
            doc.save(multiFile)
        }
        imgBmp.recycle()

        val multiLangEngine = object : OcrProcessingEngine {
            override val engineName: String = "TestMultiLangMixedEngine"
            override suspend fun detectPageScripts(request: OcrScriptDetectionRequest): OcrPageScriptDetection {
                return when (request.pageIndex) {
                    1 -> OcrPageScriptDetection(
                        pageIndex = 1,
                        detectedScripts = listOf(
                            OcrDetectedScript("Bengali", 88f, "ben"),
                            OcrDetectedScript("Devanagari", 84f, "hin")
                        )
                    )
                    2 -> OcrPageScriptDetection(
                        pageIndex = 2,
                        detectedScripts = listOf(OcrDetectedScript("Latin", 94f, "eng"))
                    )
                    else -> OcrPageScriptDetection(
                        pageIndex = request.pageIndex,
                        detectedScripts = listOf(OcrDetectedScript("Latin", 60f, "eng"))
                    )
                }
            }

            override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult {
                return when (request.pageIndex) {
                    1 -> OcrProcessingResult.Success(
                        makePageResult(
                            pageIndex = 1,
                            words = listOf(
                                OcrTextWord("অধ্যায়", OcrBoundingBox(0.10f, 0.30f, 0.42f, 0.50f), 93f),
                                OcrTextWord("अध्याय", OcrBoundingBox(0.48f, 0.30f, 0.80f, 0.50f), 91f)
                            )
                        )
                    )
                    2 -> OcrProcessingResult.Success(
                        makePageResult(
                            pageIndex = 2,
                            words = listOf(
                                OcrTextWord("ROTATEDSCAN", OcrBoundingBox(0.15f, 0.40f, 0.60f, 0.48f), 95f)
                            )
                        )
                    )
                    else -> OcrProcessingResult.Success(makePageResult(request.pageIndex, emptyList()))
                }
            }
        }

        // Missing-model explicit consent gate in AUTO_DETECT when OSD isn't installed
        val emptyModelContainer = WorkspaceContainer(
            context = context,
            ocrModelManagerOverride = createModelManager(emptySet()),
            ocrProcessingEngineOverride = multiLangEngine
        )
        val missingRes = emptyModelContainer.processingEngine.submit(
            createOcrRequest(
                id = "f8-missing",
                file = multiFile,
                pageCount = 4,
                spec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.AUTO_DETECT,
                    outputBaseName = "missing_models_test"
                )
            )
        )
        assertTrue("Missing models must require explicit user download consent", missingRes is ProcessingResult.Failure)
        assertTrue(
            "Expected ProcessingError.MissingOcrModels, got $missingRes",
            (missingRes as ProcessingResult.Failure).error is ProcessingError.MissingOcrModels
        )

        // Now run with OSD + eng + ben + hin pre-installed
        val readyContainer = WorkspaceContainer(
            context = context,
            ocrModelManagerOverride = createModelManager(setOf("osd", "eng", "ben", "hin")),
            ocrProcessingEngineOverride = multiLangEngine
        )
        val inspect = readyContainer.ocrPdfOperation.inspectDocument(Uri.fromFile(multiFile).toString()).getOrThrow()
        assertEquals(4, inspect.totalPages)
        assertEquals(setOf(0), inspect.embeddedTextPageIndices)
        assertEquals(setOf(1), inspect.mixedContentPageIndices)
        assertEquals(setOf(2, 3), inspect.scannedPageIndices)

        val res = readyContainer.processingEngine.submit(
            createOcrRequest(
                id = "f89-multi",
                file = multiFile,
                pageCount = 4,
                spec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.AUTO_DETECT,
                    outputBaseName = "multipage_mixed_out"
                )
            )
        )
        assertTrue("Expected Success on 4-page mixed document, got $res", res is ProcessingResult.Success)
        val success = res as ProcessingResult.Success
        val summary = requireNotNull(success.ocrSummary)
        assertEquals(4, summary.totalPages)
        assertEquals(1, summary.mixedContentPagesProcessed)
        assertEquals(2, summary.embeddedTextPreservedPages)
        assertEquals(3, summary.ocrProcessedPages)
        assertEquals(1, summary.blankOrEmptyPages)

        val outFile = resolveOutputFile(readyContainer, success.outputUriReferences.first())
        PDDocument.load(outFile).use { outDoc ->
            assertEquals(4, outDoc.numberOfPages)
            assertEquals(90, outDoc.getPage(2).rotation)
            val stripper = PDFTextStripper()

            stripper.startPage = 1; stripper.endPage = 1
            assertTrue(stripper.getText(outDoc).contains("Page One Pure Digital Specification"))

            stripper.startPage = 2; stripper.endPage = 2
            val p2Text = stripper.getText(outDoc)
            assertTrue("Page 2 digital caption preserved: $p2Text", p2Text.contains("Page Two Digital Caption Above Image"))
            assertTrue("Page 2 Bengali image text embedded: $p2Text", p2Text.contains("অধ্যায়"))
            assertTrue("Page 2 Hindi image text embedded: $p2Text", p2Text.contains("अध्याय"))

            stripper.startPage = 3; stripper.endPage = 3
            assertTrue(stripper.getText(outDoc).contains("ROTATEDSCAN"))
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 7. FIXTURE 10: BLANK / DECORATIVE-ONLY PDF + CANCELLATION TEMP-FILE CLEANUP
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `fixture 10 handles blank and decorative-only pdf gracefully and cleans up temp outputs on cancellation`() = runBlocking {
        val blankDecoFile = File(workDir, "fixture10_blank_and_deco.pdf")
        val solidBmp = createSolidDecorativeBitmap(width = 300, height = 200)
        PDDocument().use { doc ->
            val p0 = PDPage(PDRectangle.A4)
            doc.addPage(p0)
            val xImg = LosslessFactory.createFromImage(doc, solidBmp)
            PDPageContentStream(doc, p0).use { cs ->
                cs.drawImage(xImg, 100f, 300f, 350f, 200f)
            }
            doc.addPage(PDPage(PDRectangle.A4))
            doc.save(blankDecoFile)
        }
        solidBmp.recycle()

        val emptyEngine = object : OcrProcessingEngine {
            override val engineName: String = "TestBlankEngine"
            override suspend fun detectPageScripts(request: OcrScriptDetectionRequest) = OcrPageScriptDetection(
                pageIndex = request.pageIndex,
                detectedScripts = emptyList(),
                isUncertain = true
            )

            override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult =
                OcrProcessingResult.Success(makePageResult(request.pageIndex, emptyList()))
        }

        val container = WorkspaceContainer(
            context = context,
            ocrModelManagerOverride = createModelManager(setOf("eng")),
            ocrProcessingEngineOverride = emptyEngine
        )

        val blankRes = container.processingEngine.submit(
            createOcrRequest(
                id = "f10-blank",
                file = blankDecoFile,
                pageCount = 2,
                spec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.MANUAL,
                    manualLanguageCodes = listOf("eng"),
                    outputBaseName = "blank_deco_out"
                )
            )
        )
        assertTrue("Blank/decorative PDF must complete gracefully, got $blankRes", blankRes is ProcessingResult.Success)
        val blankSummary = requireNotNull((blankRes as ProcessingResult.Success).ocrSummary)
        assertEquals(2, blankSummary.blankOrEmptyPages)
        assertEquals(0, blankSummary.recognizedWordCount)

        // Cancellation cleanup test: suspend inside OCR engine, cancel job, confirm zero leftover partial output
        val enteredEngine = CompletableDeferred<Unit>()
        val releaseEngine = CompletableDeferred<Unit>()
        val suspendingEngine = object : OcrProcessingEngine {
            override val engineName: String = "TestCancelEngine"
            override suspend fun detectPageScripts(request: OcrScriptDetectionRequest) = OcrPageScriptDetection(
                pageIndex = request.pageIndex,
                detectedScripts = listOf(OcrDetectedScript("Latin", 90f, "eng"))
            )

            override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult {
                enteredEngine.complete(Unit)
                releaseEngine.await()
                return OcrProcessingResult.Success(makePageResult(request.pageIndex, emptyList()))
            }
        }

        val cancelContainer = WorkspaceContainer(
            context = context,
            ocrModelManagerOverride = createModelManager(setOf("eng")),
            ocrProcessingEngineOverride = suspendingEngine
        )
        val cancelOutBase = "cancelled_ocr_${System.nanoTime()}"
        val outputsDir = File(context.filesDir, "foliodesk_outputs")
        val beforeOutFiles = outputsDir.listFiles()?.map { it.name }?.toSet().orEmpty()

        var observedResult: ProcessingResult? = null
        val job = launch(Dispatchers.IO) {
            observedResult = cancelContainer.processingEngine.submit(
                createOcrRequest(
                    id = "f10-cancel",
                    file = blankDecoFile,
                    pageCount = 2,
                    spec = PdfOperationSpec.OcrPdfSpec(
                        languageMode = OcrLanguageMode.MANUAL,
                        manualLanguageCodes = listOf("eng"),
                        outputBaseName = cancelOutBase
                    )
                )
            )
        }
        enteredEngine.await()
        job.cancel()
        job.join()

        val afterOutFiles = outputsDir.listFiles()?.map { it.name }?.toSet().orEmpty()
        val leaked = (afterOutFiles - beforeOutFiles).filter { it.contains(cancelOutBase) }
        assertTrue("Cancelled OCR must not leave behind partial output files: $leaked", leaked.isEmpty())
        assertFalse(
            "Cancelled OCR job must never report Success",
            observedResult is ProcessingResult.Success
        )
    }
}
