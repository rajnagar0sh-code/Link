package com.example.foliodesk

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.os.Looper
import android.util.Base64
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import org.robolectric.Shadows
import com.example.MainActivity
import com.example.foliodesk.core.shared.domain.model.DocumentItem
import com.example.foliodesk.core.shared.domain.model.DocumentMetadata
import com.example.foliodesk.core.shared.domain.model.DocumentSource
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.model.ToolAvailability
import com.example.foliodesk.core.shared.domain.registry.DefaultToolRegistry
import com.example.foliodesk.core.shared.domain.registry.Phase1ToolCatalog
import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import com.example.foliodesk.core.shared.ocr.OcrDetectedScript
import com.example.foliodesk.core.shared.ocr.OcrLanguageCatalog
import com.example.foliodesk.core.shared.ocr.OcrLanguageMode
import com.example.foliodesk.core.shared.ocr.OcrModelDefinition
import com.example.foliodesk.core.shared.ocr.OcrModelDownloadResult
import com.example.foliodesk.core.shared.ocr.OcrModelInfo
import com.example.foliodesk.core.shared.ocr.OcrModelInstallState
import com.example.foliodesk.core.shared.ocr.OcrModelManager
import com.example.foliodesk.core.shared.ocr.OcrPageResult
import com.example.foliodesk.core.shared.ocr.OcrPageScriptDetection
import com.example.foliodesk.core.shared.ocr.OcrProcessingEngine
import com.example.foliodesk.core.shared.ocr.OcrProcessingRequest
import com.example.foliodesk.core.shared.ocr.OcrProcessingResult
import com.example.foliodesk.core.shared.ocr.OcrScriptDetectionRequest
import com.example.foliodesk.core.shared.ocr.OcrTextLine
import com.example.foliodesk.core.shared.ocr.OcrTextWord
import com.example.foliodesk.core.shared.processing.ArtifactFormat
import com.example.foliodesk.core.shared.processing.ConversionMarginPreset
import com.example.foliodesk.core.shared.processing.ConversionOrientation
import com.example.foliodesk.core.shared.processing.ConversionPageSize
import com.example.foliodesk.core.shared.processing.DefaultProcessingEngine
import com.example.foliodesk.core.shared.processing.HtmlToPdfSpec
import com.example.foliodesk.core.shared.processing.PdfToTxtSpec
import com.example.foliodesk.core.shared.processing.ProcessingError
import com.example.foliodesk.core.shared.processing.ProcessingJob
import com.example.foliodesk.core.shared.processing.ProcessingRequest
import com.example.foliodesk.core.shared.processing.ProcessingResult
import com.example.foliodesk.core.shared.processing.TextAlignmentOption
import com.example.foliodesk.core.shared.processing.TxtToPdfSpec
import com.example.foliodesk.core.shared.processing.UnconfiguredCloudProcessingProvider
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.example.foliodesk.core.shared.repository.ProcessingJobRepository
import com.example.foliodesk.di.WorkspaceContainer
import com.example.foliodesk.platform.android.conversion.HtmlSecuritySanitizer
import com.example.foliodesk.platform.android.conversion.HtmlToPdfOperation
import com.example.foliodesk.platform.android.conversion.PdfToTxtOperation
import com.example.foliodesk.platform.android.conversion.TxtToPdfOperation
import com.example.foliodesk.platform.android.processing.AndroidPdfFileIo
import com.example.foliodesk.platform.android.processing.PdfBoxLocalProcessingProvider
import com.example.foliodesk.platform.android.processing.PdfBoxOutputVerifier
import com.example.foliodesk.presentation.brand.BrandIdentity
import com.example.foliodesk.presentation.state.OperationExecutionPhase
import com.example.foliodesk.presentation.state.PdfOperationViewModel
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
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
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.nio.charset.StandardCharsets
import java.util.UUID

/**
 * Phase 3 — Essential Offline File Conversion Engine:
 * Comprehensive Robolectric test suite for:
 *  - PDF to TXT (digital, searchable OCR without duplication, scanned-only with OCR fallback,
 *    missing-model consent error, mixed digital+scanned, multilingual Unicode Bengali/Hindi/English,
 *    blank pages, page ordering, corrupt PDF error)
 *  - TXT to PDF (file import, pasted inline text, multi-page pagination, preserved newlines,
 *    Bengali/Hindi/English Unicode round-trip with zero U+FFFD, long unbroken 120-char word wrapping,
 *    ISO-8859-1 fallback warning, A4/Letter & Portrait/Landscape, page numbers)
 *  - HTML to PDF (simple HTML, CSS styling, long multi-page, tables, base64 image, safe local image & CSS,
 *    CSS page breaks, malformed HTML recovery, security sanitization stripping scripts/iframes/remote URLs/path traversal,
 *    empty HTML rejection)
 *  - Registry (16 AVAILABLE / 37 PLANNED), Versioning (`0.3.0-dev` / `Phase 3`), Library registration,
 *    and Compose UI navigation for Phase 3 conversion screens.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Phase3TextAndHtmlConversionRobolectricTest {

    @get:Rule
    val composeRule = createAndroidComposeRule<MainActivity>()

    private lateinit var context: Context
    private lateinit var logger: DiagnosticLogger
    private lateinit var fileIo: AndroidPdfFileIo
    private lateinit var verifier: PdfBoxOutputVerifier
    private lateinit var fixtureDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)
        logger = object : DiagnosticLogger {
            override fun info(tag: String, message: String) = Unit
            override fun warn(tag: String, message: String) = Unit
            override fun error(tag: String, message: String) = Unit
        }
        fileIo = AndroidPdfFileIo(context, logger)
        verifier = PdfBoxOutputVerifier(fileIo)
        fixtureDir = File(context.cacheDir, "phase3_text_html_fixtures_${System.nanoTime()}").apply { mkdirs() }
    }

    private fun buildEngine(
        ocrModelManager: OcrModelManager? = null,
        ocrEngine: OcrProcessingEngine? = null
    ): DefaultProcessingEngine {
        val provider = PdfBoxLocalProcessingProvider(
            fileIo = fileIo,
            logger = logger,
            additionalOperations = listOf(
                PdfToTxtOperation(fileIo, ocrModelManager, ocrEngine, logger),
                TxtToPdfOperation(context, fileIo, logger),
                HtmlToPdfOperation(context, fileIo, logger)
            )
        )
        return DefaultProcessingEngine(
            toolRegistry = DefaultToolRegistry(),
            localProvider = provider,
            cloudProvider = UnconfiguredCloudProcessingProvider(),
            outputVerifier = verifier,
            jobRepository = InMemoryJobRepository(),
            logger = logger
        )
    }

    private fun toDocumentItem(file: File, type: DocumentType, mime: String): DocumentItem {
        val now = System.currentTimeMillis()
        return DocumentItem(
            id = UUID.randomUUID().toString(),
            uriReference = file.toURI().toString(),
            metadata = DocumentMetadata(
                fileName = file.name,
                sizeBytes = file.length(),
                mimeType = mime,
                type = type,
                lastModifiedEpochMs = now
            ),
            source = DocumentSource.LOCAL_SAF,
            isFavorite = false,
            lastOpenedEpochMs = now,
            addedEpochMs = now
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 1. TXT-TO-PDF (Unicode Bengali + Hindi + English, Multi-Page, Long Words, Fallback Encoding)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun txtToPdf_handlesUnicodeBengaliHindiEnglishLongWordsMultiPageAndRoundTripsCleanly() = runBlocking {
        val engine = buildEngine()
        val unbrokenToken = "X".repeat(120)
        val longParagraph = buildString {
            appendLine("FolioDesk Multilingual Report")
            appendLine()
            appendLine("বাংলা নথি পরীক্ষা — ইউনিকোড ফন্ট সাপোর্ট")
            appendLine("हिन्दी दस्तावेज़ परीक्षण — देवनागरी यूनिकोड")
            appendLine("Mixed script line: English + বাংলা + हिन्दी 2026")
            appendLine(unbrokenToken)
            appendLine()
            repeat(55) { idx ->
                appendLine("Paragraph line ${idx + 1}: Offline typesetting verifies automatic pagination and preserved newlines.")
            }
        }

        // Convert directly from pasted inline text (no file required!)
        val result = engine.submit(
            ProcessingRequest(
                requestId = "req_${UUID.randomUUID()}",
                toolId = Phase1ToolCatalog.TOOL_TXT_TO_PDF,
                inputs = emptyList(),
                createdEpochMs = System.currentTimeMillis(),
                operationSpec = TxtToPdfSpec(
                    inlineText = longParagraph,
                    pageSize = ConversionPageSize.A4,
                    orientation = ConversionOrientation.PORTRAIT,
                    margins = ConversionMarginPreset.NORMAL,
                    fontSizePt = 11.5f,
                    lineSpacingMultiplier = 1.35f,
                    textAlignment = TextAlignmentOption.LEFT,
                    includePageNumbers = true,
                    outputBaseName = "unicode_multipage"
                )
            )
        )
        assertTrue("Expected Success, got $result", result is ProcessingResult.Success)
        val artifact = (result as ProcessingResult.Success).artifacts.single()
        assertEquals(ArtifactFormat.PDF, artifact.format)
        assertTrue("Long text must paginate into >= 2 pages, got ${artifact.pageCount}", (artifact.pageCount ?: 0) >= 2)

        // Reopen with PDFBox and verify extracted text contains English, Bengali, Hindi & ZERO U+FFFD
        val pdfFile = fileIo.resolveLocalFile(artifact.uriReference)!!
        val extracted = PDDocument.load(pdfFile).use { doc ->
            assertTrue(doc.numberOfPages >= 2)
            PDFTextStripper().getText(doc)
        }
        assertFalse("Output PDF must contain zero replacement characters (U+FFFD)", extracted.contains('\uFFFD'))
        assertTrue("English text must survive round-trip", extracted.contains("FolioDesk Multilingual Report"))
        assertTrue("Bengali Unicode text must survive round-trip: $extracted", extracted.contains("বাংলা"))
        assertTrue("Hindi Unicode text must survive round-trip: $extracted", extracted.contains("हिन्दी"))
        assertTrue("Long unbroken word must be wrapped rather than dropped", extracted.contains("XXXXXXXXXX"))
    }

    @Test
    fun txtToPdf_importsFileAndWarnsOnIso8859FallbackAndHonorsLetterLandscape() = runBlocking {
        val engine = buildEngine()
        // Write ISO-8859-1 bytes (0xE9 = 'é' is invalid standalone UTF-8)
        val legacyFile = File(fixtureDir, "latin1_note.txt").apply {
            writeBytes("Caf\u00E9 menu item\nSecond line preserved".toByteArray(StandardCharsets.ISO_8859_1))
        }
        val result = engine.submit(
            ProcessingRequest(
                requestId = "req_${UUID.randomUUID()}",
                toolId = Phase1ToolCatalog.TOOL_TXT_TO_PDF,
                inputs = listOf(toDocumentItem(legacyFile, DocumentType.TEXT, "text/plain")),
                createdEpochMs = System.currentTimeMillis(),
                operationSpec = TxtToPdfSpec(
                    pageSize = ConversionPageSize.LETTER,
                    orientation = ConversionOrientation.LANDSCAPE,
                    margins = ConversionMarginPreset.LARGE,
                    fontSizePt = 13f,
                    textAlignment = TextAlignmentOption.CENTER,
                    includePageNumbers = false,
                    outputBaseName = "latin1_export"
                )
            )
        )
        assertTrue("Expected Success with encoding fallback warning, got $result", result is ProcessingResult.Success)
        val success = result as ProcessingResult.Success
        val warnings = success.conversionSummary?.warnings.orEmpty()
        assertTrue(
            "Expected encoding fallback warning, got $warnings",
            warnings.any { it.contains("ISO-8859-1", ignoreCase = true) || it.contains("UTF-8", ignoreCase = true) }
        )
        val outFile = fileIo.resolveLocalFile(success.artifacts.single().uriReference)!!
        PDDocument.load(outFile).use { doc ->
            val box = doc.getPage(0).mediaBox
            assertEquals(792f, box.width, 1.5f)
            assertEquals(612f, box.height, 1.5f)
            val text = PDFTextStripper().getText(doc)
            assertTrue("Decoded ISO-8859-1 text should contain 'Second line preserved'", text.contains("Second line preserved"))
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 2. PDF-TO-TXT (Digital, Searchable OCR, Scanned OCR Fallback, Missing Model Consent, Mixed, Blank, Corrupt)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun pdfToTxt_extractsDigitalMultilingualUnicodeAndBlankPagesInOrderWithoutDuplication() = runBlocking {
        // First generate a real multilingual Unicode PDF via TxtToPdfOperation (so it embeds Bengali+Hindi+English!)
        val engine = buildEngine()
        val txtRes = engine.submit(
            ProcessingRequest(
                requestId = "req_${UUID.randomUUID()}",
                toolId = Phase1ToolCatalog.TOOL_TXT_TO_PDF,
                inputs = emptyList(),
                createdEpochMs = System.currentTimeMillis(),
                operationSpec = TxtToPdfSpec(
                    inlineText = "English Header\nবাংলা পাঠ্য\nहिन्दी पाठ",
                    includePageNumbers = false,
                    outputBaseName = "source_unicode"
                )
            )
        ) as ProcessingResult.Success
        val unicodePdfFile = fileIo.resolveLocalFile(txtRes.artifacts.single().uriReference)!!

        // Append a genuinely blank page 2 and a digital page 3
        val multiPagePdf = File(fixtureDir, "digital_plus_blank.pdf")
        PDDocument.load(unicodePdfFile).use { doc ->
            doc.addPage(PDPage(PDRectangle.A4)) // blank page 2
            val page3 = PDPage(PDRectangle.A4)
            doc.addPage(page3)
            PDPageContentStream(doc, page3).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA, 14f)
                cs.newLineAtOffset(72f, 720f)
                cs.showText("Final Page Three Unique Token")
                cs.endText()
            }
            doc.save(multiPagePdf)
        }

        val extractRes = engine.submit(
            ProcessingRequest(
                requestId = "req_${UUID.randomUUID()}",
                toolId = Phase1ToolCatalog.TOOL_PDF_TO_TXT,
                inputs = listOf(toDocumentItem(multiPagePdf, DocumentType.PDF, "application/pdf")),
                createdEpochMs = System.currentTimeMillis(),
                operationSpec = PdfToTxtSpec(
                    includePageSeparators = true,
                    enableOcrForScannedPages = false,
                    outputBaseName = "extracted_unicode"
                )
            )
        )
        assertTrue("Expected Success, got $extractRes", extractRes is ProcessingResult.Success)
        val txtArtifact = (extractRes as ProcessingResult.Success).artifacts.single()
        assertEquals(ArtifactFormat.TXT, txtArtifact.format)
        val content = fileIo.resolveLocalFile(txtArtifact.uriReference)!!.readText(StandardCharsets.UTF_8)

        assertFalse("Extracted TXT must contain zero U+FFFD", content.contains('\uFFFD'))
        assertTrue(content.contains("--- Page 1 ---"))
        assertTrue(content.contains("--- Page 3 ---"))
        assertTrue(content.contains("English Header"))
        assertTrue(content.contains("বাংলা"))
        assertTrue(content.contains("हिन्दी"))
        assertTrue(content.contains("Final Page Three Unique Token"))
        assertTrue(
            "Page 1 text must appear strictly before Page 3 text",
            content.indexOf("English Header") < content.indexOf("Final Page Three Unique Token")
        )
        // Verify zero duplicate text extraction on already-searchable pages
        assertEquals(
            "Unique token must appear exactly once without duplication",
            1,
            Regex("Final Page Three Unique Token").findAll(content).count()
        )
    }

    @Test
    fun pdfToTxt_runsOcrFallbackOnMixedAndScannedPdfsAndReportsMissingModelConsent() = runBlocking {
        // Create a 2-page mixed PDF: Page 1 has digital text, Page 2 is an image-only scanned page
        val mixedPdf = createMixedDigitalAndScannedPdf("mixed_digital_scan.pdf")

        // Case A: Missing models -> explicit ProcessingError.MissingOcrModels consent flow (no silent download)
        val missingModelManager = FakeOcrModelManager(installedCodes = emptySet())
        val fakeOcrEngine = FakeOcrProcessingEngine(recognizedText = "Recognized Scanned Page Two")
        val missingEngine = buildEngine(missingModelManager, fakeOcrEngine)
        val missingRes = missingEngine.submit(
            ProcessingRequest(
                requestId = "req_${UUID.randomUUID()}",
                toolId = Phase1ToolCatalog.TOOL_PDF_TO_TXT,
                inputs = listOf(toDocumentItem(mixedPdf, DocumentType.PDF, "application/pdf")),
                createdEpochMs = System.currentTimeMillis(),
                operationSpec = PdfToTxtSpec(
                    includePageSeparators = true,
                    enableOcrForScannedPages = true,
                    ocrLanguageMode = OcrLanguageMode.MANUAL,
                    manualLanguageCodes = listOf("eng"),
                    outputBaseName = "mixed_missing_ocr"
                )
            )
        )
        assertTrue("Missing OCR model must pause for consent, got $missingRes", missingRes is ProcessingResult.Failure)
        assertTrue(
            "Expected MissingOcrModels, got ${(missingRes as ProcessingResult.Failure).error}",
            missingRes.error is ProcessingError.MissingOcrModels
        )

        // Case B: Model installed -> digital Page 1 extracted directly + scanned Page 2 OCR'd via stub engine
        val readyModelManager = FakeOcrModelManager(installedCodes = setOf("eng"))
        val readyEngine = buildEngine(readyModelManager, fakeOcrEngine)
        val successRes = readyEngine.submit(
            ProcessingRequest(
                requestId = "req_${UUID.randomUUID()}",
                toolId = Phase1ToolCatalog.TOOL_PDF_TO_TXT,
                inputs = listOf(toDocumentItem(mixedPdf, DocumentType.PDF, "application/pdf")),
                createdEpochMs = System.currentTimeMillis(),
                operationSpec = PdfToTxtSpec(
                    includePageSeparators = true,
                    enableOcrForScannedPages = true,
                    ocrLanguageMode = OcrLanguageMode.MANUAL,
                    manualLanguageCodes = listOf("eng"),
                    outputBaseName = "mixed_ocr_done"
                )
            )
        )
        assertTrue("Expected Success on mixed digital+scanned PDF, got $successRes", successRes is ProcessingResult.Success)
        val success = successRes as ProcessingResult.Success
        assertEquals(1, success.conversionSummary?.ocrPagesExtracted)
        val text = fileIo.resolveLocalFile(success.artifacts.single().uriReference)!!.readText(StandardCharsets.UTF_8)
        assertTrue("Digital page 1 text must be present", text.contains("Digital Page One Content"))
        assertTrue("OCR page 2 text must be present", text.contains("Recognized Scanned Page Two"))
        assertEquals("OCR engine should only run on the 1 scanned page, not digital page 1", 1, fakeOcrEngine.callCount)

        // Case C: Corrupt PDF fails cleanly
        val corruptPdf = File(fixtureDir, "corrupt_doc.pdf").apply { writeText("NOT A VALID PDF") }
        val corruptRes = readyEngine.submit(
            ProcessingRequest(
                requestId = "req_${UUID.randomUUID()}",
                toolId = Phase1ToolCatalog.TOOL_PDF_TO_TXT,
                inputs = listOf(toDocumentItem(corruptPdf, DocumentType.PDF, "application/pdf")),
                createdEpochMs = System.currentTimeMillis(),
                operationSpec = PdfToTxtSpec(outputBaseName = "corrupt_out")
            )
        )
        assertTrue("Corrupt PDF must return Failure, got $corruptRes", corruptRes is ProcessingResult.Failure)
    }

    // ---------------------------------------------------------------------------------------------
    // 3. HTML-TO-PDF (CSS, Tables, Base64 & Safe Local Assets, Page Breaks, Malformed HTML, Security)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun htmlToPdf_rendersStyledTablesBase64AndSafeLocalAssetsPageBreaksAndSanitizesUnsafePayloads() = runBlocking {
        val engine = buildEngine()

        // Create a real local folder with a safe relative PNG + local CSS + HTML file
        val htmlFolder = File(fixtureDir, "local_html_bundle").apply { mkdirs() }
        val localPng = File(htmlFolder, "badge.png").also { f ->
            val bmp = Bitmap.createBitmap(80, 40, Bitmap.Config.ARGB_8888)
            Canvas(bmp).drawColor(Color.rgb(40, 140, 210))
            f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            bmp.recycle()
        }
        File(htmlFolder, "local.css").writeText("h1 { color: #1A5276; } .highlight { background-color: #FEF9E7; }")

        // Generate a tiny base64 PNG data URI
        val base64Png = ByteArrayOutputStream().use { baos ->
            val b = Bitmap.createBitmap(32, 32, Bitmap.Config.ARGB_8888)
            Canvas(b).drawColor(Color.rgb(200, 70, 50))
            b.compress(Bitmap.CompressFormat.PNG, 100, baos)
            b.recycle()
            Base64.encodeToString(baos.toByteArray(), Base64.NO_WRAP)
        }

        val htmlFile = File(htmlFolder, "report.html")
        htmlFile.writeText(
            """
            <!DOCTYPE html>
            <html>
            <head>
              <title>Quarterly Audit</title>
              <link rel="stylesheet" href="local.css" />
              <style>
                @import url("https://evil.example/remote.css");
                body { font-size: 12pt; }
                .break-after { page-break-after: always; }
              </style>
              <script>alert("xss_must_never_run");</script>
              <meta http-equiv="refresh" content="0;url=https://evil.example" />
            </head>
            <body onload="stealData()">
              <h1>Quarterly Audit Report</h1>
              <p class="highlight">Summary paragraph with <strong>bold emphasis</strong> and Unicode বাংলা &amp; हिन्दी.</p>
              <iframe src="https://evil.example/frame"></iframe>
              <img src="https://evil.example/tracker.png" />
              <img src="../../../etc/passwd" />
              <img src="badge.png" />
              <img src="data:image/png;base64,$base64Png" />
              <table>
                <tr><th>Metric</th><th>Value</th></tr>
                <tr><td>Offline Mode</td><td>Verified 100%</td></tr>
                <tr><td>Security</td><td>Sanitized</td></tr>
              </table>
              <div class="break-after">End of Section One</div>
              <h2>Section Two After Page Break</h2>
              <ul>
                <li>First bullet item</li>
                <li>Second bullet item</li>
              </ul>
            </body>
            </html>
            """.trimIndent(),
            StandardCharsets.UTF_8
        )

        // Verify sanitizer directly first
        val sanitized = HtmlSecuritySanitizer.sanitize(htmlFile.readText(), allowSafeLocalResources = true)
        assertTrue("Unsafe elements must be blocked", sanitized.blockedCount >= 5)
        assertFalse(sanitized.sanitizedHtml.contains("<script", ignoreCase = true))
        assertFalse(sanitized.sanitizedHtml.contains("<iframe", ignoreCase = true))
        assertFalse(sanitized.sanitizedHtml.contains("onload=", ignoreCase = true))
        assertFalse(sanitized.sanitizedHtml.contains("evil.example", ignoreCase = true))
        assertFalse(sanitized.sanitizedHtml.contains("../../../etc/passwd"))
        assertTrue("Safe relative local image must be preserved", sanitized.sanitizedHtml.contains("badge.png"))
        assertTrue("Safe inline base64 image must be preserved", sanitized.sanitizedHtml.contains("data:image/png;base64,"))

        // Run full HTML-to-PDF conversion
        val result = engine.submit(
            ProcessingRequest(
                requestId = "req_${UUID.randomUUID()}",
                toolId = Phase1ToolCatalog.TOOL_HTML_TO_PDF,
                inputs = listOf(toDocumentItem(htmlFile, DocumentType.HTML, "text/html")),
                createdEpochMs = System.currentTimeMillis(),
                operationSpec = HtmlToPdfSpec(
                    pageSize = ConversionPageSize.A4,
                    orientation = ConversionOrientation.PORTRAIT,
                    margins = ConversionMarginPreset.NORMAL,
                    includeBackgroundGraphics = true,
                    allowSafeLocalResources = true,
                    outputBaseName = "sanitized_html_report"
                )
            )
        )
        assertTrue("Expected Success, got $result", result is ProcessingResult.Success)
        val success = result as ProcessingResult.Success
        assertTrue(
            "ConversionSummary must report blocked external/unsafe resources",
            (success.conversionSummary?.blockedExternalResourceCount ?: 0) >= 5
        )
        val pdfFile = fileIo.resolveLocalFile(success.artifacts.single().uriReference)!!
        PDDocument.load(pdfFile).use { doc ->
            assertTrue("CSS page-break-after must produce >= 2 pages, got ${doc.numberOfPages}", doc.numberOfPages >= 2)
            val fullText = PDFTextStripper().getText(doc)
            assertTrue(fullText.contains("Quarterly Audit Report"))
            assertTrue(fullText.contains("Offline Mode"))
            assertTrue(fullText.contains("Section Two After Page Break"))
            assertTrue(fullText.contains("First bullet item"))
            assertFalse("Script content must never appear in PDF", fullText.contains("xss_must_never_run"))
        }
        assertTrue(localPng.exists())
    }

    @Test
    fun htmlToPdf_recoversFromMalformedHtmlAndRejectsEmptyHtml() = runBlocking {
        val engine = buildEngine()

        // Malformed HTML (missing closing tags, unescaped symbols) recovers cleanly
        val malformedHtml = "<div><h1>Unclosed Heading<p>Paragraph with <b>unclosed bold & broken tags <table><tr><td>Cell A<td>Cell B"
        val okRes = engine.submit(
            ProcessingRequest(
                requestId = "req_${UUID.randomUUID()}",
                toolId = Phase1ToolCatalog.TOOL_HTML_TO_PDF,
                inputs = emptyList(),
                createdEpochMs = System.currentTimeMillis(),
                operationSpec = HtmlToPdfSpec(
                    inlineHtml = malformedHtml,
                    outputBaseName = "malformed_recovered"
                )
            )
        )
        assertTrue("Malformed HTML must recover cleanly, got $okRes", okRes is ProcessingResult.Success)
        val outFile = fileIo.resolveLocalFile((okRes as ProcessingResult.Success).artifacts.single().uriReference)!!
        PDDocument.load(outFile).use { doc ->
            assertTrue(doc.numberOfPages >= 1)
            val text = PDFTextStripper().getText(doc)
            assertTrue(text.contains("Unclosed Heading"))
            assertTrue(text.contains("Cell A"))
        }

        // Empty HTML rejected cleanly
        val emptyRes = engine.submit(
            ProcessingRequest(
                requestId = "req_${UUID.randomUUID()}",
                toolId = Phase1ToolCatalog.TOOL_HTML_TO_PDF,
                inputs = emptyList(),
                createdEpochMs = System.currentTimeMillis(),
                operationSpec = HtmlToPdfSpec(inlineHtml = "   \n  ", outputBaseName = "empty_html")
            )
        )
        assertTrue("Empty HTML must fail validation, got $emptyRes", emptyRes is ProcessingResult.Failure)
        val emptyErr = (emptyRes as ProcessingResult.Failure).error
        assertTrue(
            "Expected EmptySelection or ValidationFailed, got $emptyErr",
            emptyErr is ProcessingError.EmptySelection || emptyErr is ProcessingError.ValidationFailed
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 4. REGISTRY, VERSIONING, LIBRARY REGISTRATION & COMPOSE UI NAVIGATION
    // ---------------------------------------------------------------------------------------------

    @Test
    fun registryVersioningAndViewModelLibraryRegistrationMeetPhase3Requirements() = runBlocking {
        assertEquals("Phase 4", BrandIdentity.RELEASE_PHASE)
        assertEquals("0.4.0-dev", BrandIdentity.VERSION_LABEL)

        val registry = DefaultToolRegistry()
        val all = registry.getAll()
        assertEquals(53, all.size)
        val available = all.filter { it.availability == ToolAvailability.AVAILABLE }
        val planned = all.filter { it.availability == ToolAvailability.PLANNED }
        assertEquals(16, available.size)
        assertEquals(37, planned.size)

        // All 7 Phase 3 conversion tools are AVAILABLE
        val phase3Tools = listOf(
            Phase1ToolCatalog.TOOL_JPG_TO_PDF,
            Phase1ToolCatalog.TOOL_PNG_TO_PDF,
            Phase1ToolCatalog.TOOL_PDF_TO_JPG,
            Phase1ToolCatalog.TOOL_PDF_TO_PNG,
            Phase1ToolCatalog.TOOL_PDF_TO_TXT,
            Phase1ToolCatalog.TOOL_TXT_TO_PDF,
            Phase1ToolCatalog.TOOL_HTML_TO_PDF
        )
        phase3Tools.forEach { id ->
            val def = registry.getById(id)
            assertNotNull("Missing $id", def)
            assertEquals(ToolAvailability.AVAILABLE, def?.availability)
        }

        // Office, PDF/A, Markdown, Edit, Security, AI, Automation remain strictly PLANNED
        val mustStayPlanned = listOf(
            Phase1ToolCatalog.TOOL_WORD_TO_PDF,
            Phase1ToolCatalog.TOOL_POWERPOINT_TO_PDF,
            Phase1ToolCatalog.TOOL_EXCEL_TO_PDF,
            Phase1ToolCatalog.TOOL_PDF_TO_WORD,
            Phase1ToolCatalog.TOOL_PDF_TO_POWERPOINT,
            Phase1ToolCatalog.TOOL_PDF_TO_EXCEL,
            Phase1ToolCatalog.TOOL_PDF_TO_PDFA,
            Phase1ToolCatalog.TOOL_PDF_TO_HTML,
            Phase1ToolCatalog.TOOL_PDF_TO_MARKDOWN,
            Phase1ToolCatalog.TOOL_SCAN_TO_PDF,
            Phase1ToolCatalog.TOOL_WATERMARK_PDF,
            Phase1ToolCatalog.TOOL_PROTECT_PDF,
            Phase1ToolCatalog.TOOL_PDF_SUMMARIZER,
            Phase1ToolCatalog.TOOL_WORKFLOW_BUILDER
        )
        mustStayPlanned.forEach { id ->
            assertEquals("$id must stay PLANNED", ToolAvailability.PLANNED, registry.getById(id)?.availability)
        }

        // Verify PdfOperationViewModel executes TXT to PDF and registers the output in Workspace DocumentRepository
        val container = WorkspaceContainer(context)
        val vm = PdfOperationViewModel(
            toolId = Phase1ToolCatalog.TOOL_TXT_TO_PDF,
            container = container
        )
        vm.updateTxtInlineContent("Saved into FolioDesk Library via Phase 3 TXT to PDF.")
        vm.startProcessing()

        var attempts = 0
        while (vm.uiState.value.executionPhase !is OperationExecutionPhase.VerifiedSuccess &&
            vm.uiState.value.executionPhase !is OperationExecutionPhase.Failed &&
            attempts < 160
        ) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            delay(50)
            attempts++
        }
        Shadows.shadowOf(Looper.getMainLooper()).idle()
        val phase = vm.uiState.value.executionPhase
        assertTrue("Expected VerifiedSuccess from ViewModel, got $phase", phase is OperationExecutionPhase.VerifiedSuccess)
        val generatedName = (phase as OperationExecutionPhase.VerifiedSuccess).result.artifacts.single().fileName
        val registered = container.documentRepository.observeDocuments().first()
        assertTrue(
            "Converted output ($generatedName) must be registered in Library repository",
            registered.any { it.metadata.fileName == generatedName && it.metadata.type == DocumentType.PDF }
        )
    }

    @Test
    fun composeUiLaunchesPhase3ConversionToolsAndKeepsOfficeToolsPlanned() {
        composeRule.waitUntil(timeoutMillis = 8_000L) {
            Shadows.shadowOf(Looper.getMainLooper()).idle()
            composeRule.onAllNodesWithTag("first_launch_continue_button").fetchSemanticsNodes().isNotEmpty() ||
                composeRule.onAllNodesWithTag("home_universal_search_bar").fetchSemanticsNodes().isNotEmpty()
        }
        if (composeRule.onAllNodesWithTag("first_launch_continue_button").fetchSemanticsNodes().isNotEmpty()) {
            composeRule.onNodeWithTag("first_launch_continue_button").performClick()
            composeRule.waitUntil(timeoutMillis = 8_000L) {
                Shadows.shadowOf(Looper.getMainLooper()).idle()
                composeRule.onAllNodesWithTag("home_universal_search_bar").fetchSemanticsNodes().isNotEmpty()
            }
        }

        // Search "TXT to PDF" -> launches real conversion screen with inline text editor
        composeRule.onNodeWithTag("home_universal_search_bar").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("universal_search_input").performTextInput("TXT to PDF")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("tool_row_tool.create.txt_to_pdf").performClick()
        composeRule.waitForIdle()

        composeRule.onNodeWithTag("operation_screen_list").assertIsDisplayed()
        composeRule.onNodeWithTag("operation_screen_list")
            .performScrollToNode(hasTestTag("txt_to_pdf_inline_input"))
        composeRule.onNodeWithTag("txt_to_pdf_inline_input").assertIsDisplayed()
        composeRule.onNodeWithTag("operation_screen_list")
            .performScrollToNode(hasTestTag("operation_run_button"))
        composeRule.onNodeWithTag("operation_run_button").assertIsDisplayed()

        composeRule.onNodeWithTag("operation_back_button").performClick()
        composeRule.waitForIdle()

        // Search "Word to PDF" -> still opens honest ToolInspectorSheet (PLANNED)
        composeRule.onNodeWithTag("home_universal_search_bar").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("universal_search_input").performTextInput("Word to PDF")
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("tool_row_tool.create.word_to_pdf").performClick()
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("tool_inspector_sheet").assertIsDisplayed()
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers & Fakes
    // ---------------------------------------------------------------------------------------------

    private fun createMixedDigitalAndScannedPdf(fileName: String): File {
        val file = File(fixtureDir, fileName)
        PDDocument().use { doc ->
            // Page 1: Digital text page
            val p1 = PDPage(PDRectangle.A4)
            doc.addPage(p1)
            PDPageContentStream(doc, p1).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA_BOLD, 16f)
                cs.newLineAtOffset(72f, 740f)
                cs.showText("Digital Page One Content")
                cs.endText()
            }

            // Page 2: Image-only scanned page (no text stream!)
            val p2 = PDPage(PDRectangle.A4)
            doc.addPage(p2)
            val scanBmp = Bitmap.createBitmap(200, 280, Bitmap.Config.ARGB_8888)
            Canvas(scanBmp).drawColor(Color.WHITE)
            val pdImg = LosslessFactory.createFromImage(doc, scanBmp)
            PDPageContentStream(doc, p2).use { cs ->
                cs.drawImage(pdImg, 0f, 0f, p2.mediaBox.width, p2.mediaBox.height)
            }
            scanBmp.recycle()

            doc.save(file)
        }
        return file
    }

    private class InMemoryJobRepository : ProcessingJobRepository {
        private val jobs = LinkedHashMap<String, ProcessingJob>()
        private val flow = MutableStateFlow<List<ProcessingJob>>(emptyList())
        override fun observeJobs(): Flow<List<ProcessingJob>> = flow
        override suspend fun getJob(jobId: String): ProcessingJob? = jobs[jobId]
        override suspend fun upsertJob(job: ProcessingJob) {
            jobs[job.jobId] = job
            flow.value = jobs.values.toList()
        }
        override suspend fun clearTerminalJobs() = Unit
    }

    private class FakeOcrModelManager(
        private val installedCodes: Set<String>
    ) : OcrModelManager {
        private val infos: List<OcrModelInfo> = OcrLanguageCatalog.allDownloadableModels.map { def ->
            OcrModelInfo(
                model = def,
                state = if (def.code in installedCodes) OcrModelInstallState.INSTALLED else OcrModelInstallState.NOT_INSTALLED,
                installedBytes = if (def.code in installedCodes) def.approximateSizeBytes else 0L
            )
        }
        private val flow = MutableStateFlow(infos)

        override fun observeModels(): Flow<List<OcrModelInfo>> = flow
        override suspend fun refreshModelStates(): List<OcrModelInfo> = infos
        override suspend fun isInstalled(model: OcrModelDefinition): Boolean = model.code in installedCodes
        override suspend fun isInstalledCode(modelCode: String): Boolean = modelCode in installedCodes
        override suspend fun installedModelCodes(): Set<String> = installedCodes
        override suspend fun missingModels(models: List<OcrModelDefinition>): List<OcrModelDefinition> =
            models.filterNot { it.code in installedCodes }
        override fun getTessdataParentDirectoryPath(): String = "/tmp/fake_tessdata"
        override suspend fun downloadModel(
            model: OcrModelDefinition,
            onProgress: suspend (fraction: Float, downloadedBytes: Long, totalBytes: Long) -> Unit
        ): OcrModelDownloadResult = OcrModelDownloadResult.Failure("Offline test stub")
        override fun cancelDownload(modelCode: String) = Unit
        override suspend fun deleteModel(model: OcrModelDefinition): Boolean = false
        override suspend fun verifyModelIntegrity(model: OcrModelDefinition): Boolean = model.code in installedCodes
        override fun markModelsInUse(jobId: String, modelCodes: Collection<String>) = Unit
        override fun releaseModelsInUse(jobId: String) = Unit
        override fun isModelInUse(modelCode: String): Boolean = false
    }

    private class FakeOcrProcessingEngine(
        private val recognizedText: String
    ) : OcrProcessingEngine {
        var callCount: Int = 0
        override val engineName: String = "FakeTestOcrEngine"

        override suspend fun detectPageScripts(request: OcrScriptDetectionRequest): OcrPageScriptDetection {
            return OcrPageScriptDetection(
                pageIndex = request.pageIndex,
                detectedScripts = listOf(OcrDetectedScript("Latin", 95f, "eng")),
                orientationDegrees = 0
            )
        }

        override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult {
            callCount++
            val tokens = recognizedText.split(" ").filter { it.isNotBlank() }
            val step = 0.8f / tokens.size.coerceAtLeast(1)
            val words = tokens.mapIndexed { idx, w ->
                OcrTextWord(
                    text = w,
                    boundingBox = OcrBoundingBox(
                        left = 0.1f + idx * step,
                        top = 0.1f,
                        right = (0.1f + (idx + 0.85f) * step).coerceAtMost(0.95f),
                        bottom = 0.16f
                    ),
                    confidence = 95f,
                    lineIndex = 0
                )
            }
            val lineBox = OcrBoundingBox(0.1f, 0.1f, 0.95f, 0.16f)
            return OcrProcessingResult.Success(
                OcrPageResult(
                    pageIndex = request.pageIndex,
                    fullText = recognizedText,
                    words = words,
                    lines = listOf(OcrTextLine(0, recognizedText, lineBox, words)),
                    averageConfidence = 95f,
                    detectedScripts = listOf(OcrDetectedScript("Latin", 95f, "eng")),
                    appliedModelCodes = request.models.map { it.code }
                )
            )
        }
    }
}
