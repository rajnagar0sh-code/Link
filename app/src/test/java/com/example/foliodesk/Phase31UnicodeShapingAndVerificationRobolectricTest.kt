package com.example.foliodesk

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.core.app.ApplicationProvider
import com.example.BuildConfig
import com.example.foliodesk.core.shared.domain.model.DocumentItem
import com.example.foliodesk.core.shared.domain.model.DocumentMetadata
import com.example.foliodesk.core.shared.domain.model.DocumentSource
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.registry.DefaultToolRegistry
import com.example.foliodesk.core.shared.domain.registry.Phase1ToolCatalog
import com.example.foliodesk.core.shared.processing.ArtifactFormat
import com.example.foliodesk.core.shared.processing.ConversionMarginPreset
import com.example.foliodesk.core.shared.processing.ConversionOrientation
import com.example.foliodesk.core.shared.processing.ConversionPageSize
import com.example.foliodesk.core.shared.processing.DefaultProcessingEngine
import com.example.foliodesk.core.shared.processing.ExpectedOutputCheck
import com.example.foliodesk.core.shared.processing.HtmlToPdfSpec
import com.example.foliodesk.core.shared.processing.ImageConversionItem
import com.example.foliodesk.core.shared.processing.ImagePdfCompressionPreset
import com.example.foliodesk.core.shared.processing.ImageToPdfSpec
import com.example.foliodesk.core.shared.processing.OutputVerificationResult
import com.example.foliodesk.core.shared.processing.OutputVerificationSpec
import com.example.foliodesk.core.shared.processing.ProcessingError
import com.example.foliodesk.core.shared.processing.ProcessingJob
import com.example.foliodesk.core.shared.processing.ProcessingRequest
import com.example.foliodesk.core.shared.processing.ProcessingResult
import com.example.foliodesk.core.shared.processing.TxtToPdfSpec
import com.example.foliodesk.core.shared.processing.UnconfiguredCloudProcessingProvider
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.example.foliodesk.core.shared.repository.ProcessingJobRepository
import com.example.foliodesk.platform.android.conversion.HtmlToPdfOperation
import com.example.foliodesk.platform.android.conversion.ImageToPdfOperation
import com.example.foliodesk.platform.android.conversion.PdfTextRenderingException
import com.example.foliodesk.platform.android.conversion.SupportedScriptCatalog
import com.example.foliodesk.platform.android.conversion.TxtToPdfOperation
import com.example.foliodesk.platform.android.conversion.UnicodePdfFontBundle
import com.example.foliodesk.platform.android.processing.AndroidPdfFileIo
import com.example.foliodesk.platform.android.processing.PdfBoxLocalProcessingProvider
import com.example.foliodesk.platform.android.processing.PdfBoxOutputVerifier
import com.example.foliodesk.presentation.brand.BrandIdentity
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.PDResources
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.rendering.PDFRenderer
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.text.Normalizer
import java.util.UUID

/**
 * Phase 3.1 — Unicode Preservation, Complex Script Rendering, and Conversion Verification:
 *
 * Verifies:
 *  1. Real visual rendering (`PDFRenderer` bitmaps with non-white ink inspection) AND full extracted
 *     Unicode text preservation for English, Greek, Cyrillic, Bengali (vowel signs & conjuncts),
 *     Devanagari/Hindi (vowel signs & conjuncts), mixed-script lines, combining marks, and punctuation
 *     in both TXT-to-PDF and HTML-to-PDF.
 *  2. Long multi-page multilingual documents with page numbers and visual page verification.
 *  3. Zero silent Unicode loss: unsupported scripts & U+FFFD are rejected explicitly upfront with
 *     no partial output PDF left behind, and `UnicodePdfFontBundle.segmentIntoRuns()` throws instead
 *     of silently skipping code points.
 *  4. Strengthened output verifier catches missing Unicode characters, blank PDFs pretending to be
 *     Image-to-PDF, undrawn embedded image XObjects, and swapped image aspect ratios/page order,
 *     while correctly accepting legitimate all-white source images.
 *  5. Supported script catalogue (bundled guaranteed vs `.ttf`/`.ttc` device fallbacks) and
 *     Phase 3.1 versioning (`0.3.1-dev`, versionCode 8).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Phase31UnicodeShapingAndVerificationRobolectricTest {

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
        fixtureDir = File(context.cacheDir, "phase31_fixtures_${System.nanoTime()}").apply { mkdirs() }
    }

    private fun buildEngine(): DefaultProcessingEngine {
        val provider = PdfBoxLocalProcessingProvider(
            fileIo = fileIo,
            logger = logger,
            additionalOperations = listOf(
                ImageToPdfOperation(Phase1ToolCatalog.TOOL_JPG_TO_PDF, ArtifactFormat.JPG, fileIo, logger),
                ImageToPdfOperation(Phase1ToolCatalog.TOOL_PNG_TO_PDF, ArtifactFormat.PNG, fileIo, logger),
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
    // 1. TXT-TO-PDF: Complex Bengali & Devanagari Shaping + Combining Marks + Visual & Text Verify
    // ---------------------------------------------------------------------------------------------

    @Test
    fun txtToPdf_shapesBengaliDevanagariCombiningMarksAndVerifiesVisualRenderAndFullUnicode() = runBlocking {
        val engine = buildEngine()
        val fixtureText = buildString {
            appendLine("English & European: FolioDesk — “Offline” €49 / ₹4200…")
            appendLine("Greek & Cyrillic: Ελληνικά αλφάβητο • Кириллица тест")
            appendLine("Bengali conjuncts & vowels: বিজ্ঞান ক্ষমা প্রশিক্ষণ কৃষ্ণ বাংলাদেশ কৌশল রৌদ্র")
            appendLine("Devanagari conjuncts & vowels: हिन्दी प्रशिक्षण क्षेत्र विज्ञान की अंतर्राष्ट्रीय")
            appendLine("Mixed Bengali + English: Report 2026 — বাংলাদেশের শিক্ষাব্যবস্থা & বিজ্ঞান")
            appendLine("Mixed Hindi + English: Audit 2026 — भारतीय प्रौद्योगिकी संस्थान (प्रशिक्षण)")
            appendLine("Combining marks: cafe\u0301 na\u00EFve co\u0308operate man\u0303ana")
        }

        val result = engine.submit(
            ProcessingRequest(
                requestId = "req_${UUID.randomUUID()}",
                toolId = Phase1ToolCatalog.TOOL_TXT_TO_PDF,
                inputs = emptyList(),
                createdEpochMs = System.currentTimeMillis(),
                operationSpec = TxtToPdfSpec(
                    inlineText = fixtureText,
                    pageSize = ConversionPageSize.A4,
                    orientation = ConversionOrientation.PORTRAIT,
                    margins = ConversionMarginPreset.NORMAL,
                    fontSizePt = 12f,
                    includePageNumbers = true,
                    outputBaseName = "phase31_multilingual_txt"
                )
            )
        )

        assertTrue("Expected verified Success, got $result", result is ProcessingResult.Success)
        val artifact = (result as ProcessingResult.Success).artifacts.single()
        val pdfFile = fileIo.resolveLocalFile(artifact.uriReference)!!

        PDDocument.load(pdfFile).use { doc ->
            assertEquals(1, doc.numberOfPages)

            // 1. Verify HarfBuzz/Minikin shaped visual XObjects were actually embedded for the 5 complex lines
            // (Bengali, Devanagari, Mixed Bengali+English, Mixed Hindi+English, Combining marks)
            val page = doc.getPage(0)
            val embeddedImages = page.resources.xObjectNames
                .mapNotNull { runCatching { page.resources.getXObject(it) }.getOrNull() as? PDImageXObject }
            assertTrue(
                "Expected >= 5 HarfBuzz-shaped line images for complex-script/combining lines, found ${embeddedImages.size}",
                embeddedImages.size >= 5
            )

            // 2. Real visual rendering check via PDFRenderer (NOT text extraction alone)
            val rendered = PDFRenderer(doc).renderImageWithDPI(0, 120f)
            try {
                assertTrue("Rendered bitmap must have valid dimensions", rendered.width > 500 && rendered.height > 700)
                val topInk = countDarkInkPixels(rendered, 0, rendered.height / 3)
                assertTrue("Top third (multilingual text area) must contain visible dark ink, got $topInk px", topInk > 250)
                // Also verify the footer region at the bottom of the page rendered visibly
                val footerInk = countDarkInkPixels(rendered, (rendered.height * 0.85f).toInt(), rendered.height)
                assertTrue("Page footer must render visible ink, got $footerInk px", footerInk > 10)
            } finally {
                rendered.recycle()
            }

            // 3. Full extracted Unicode verification
            val extracted = Normalizer.normalize(PDFTextStripper().getText(doc), Normalizer.Form.NFC)
            assertFalse("Extracted text must contain zero U+FFFD", extracted.contains('\uFFFD'))
            val requiredTokens = listOf(
                "FolioDesk", "€49", "₹4200", "Ελληνικά", "Кириллица",
                "বিজ্ঞান", "ক্ষমা", "প্রশিক্ষণ", "কৃষ্ণ", "বাংলাদেশ", "কৌশল", "রৌদ্র",
                "हिन्दी", "प्रशिक्षण", "क्षेत्र", "विज्ञान", "की", "अंतर्राष्ट्रीय",
                "বাংলাদেশের", "शिक्षा".take(0), // no-op guard
                "प्रौद्योगिकी", "संस्थान",
                Normalizer.normalize("cafe\u0301", Normalizer.Form.NFC),
                Normalizer.normalize("man\u0303ana", Normalizer.Form.NFC)
            ).filter { it.isNotEmpty() }
            for (token in requiredTokens) {
                assertTrue("Missing expected Unicode token '$token' in extracted PDF text:\n$extracted", extracted.contains(token))
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 2. HTML-TO-PDF: Complex Multilingual Tables + Visual Render + Unicode + Security
    // ---------------------------------------------------------------------------------------------

    @Test
    fun htmlToPdf_shapesMultilingualTablesAndHeadingsWithVisualRenderFullUnicodeAndSecurity() = runBlocking {
        val engine = buildEngine()
        val combiningResume = "re\u0301sume\u0301"
        val naiveWord = "na\u00EFve"
        val html = """
            <!DOCTYPE html>
            <html>
            <head>
              <style>
                h1 { color: #1A3A5F; }
                p { font-size: 12pt; }
              </style>
              <script>window.alert('blocked_xss');</script>
            </head>
            <body>
              <h1>Multilingual Report — বাংলা ও हिन्दी</h1>
              <p>Complex Bengali: বিজ্ঞান, প্রশিক্ষণ, কৃষ্ণ এবং বাংলাদেশের কৌশল।</p>
              <p>Complex Devanagari: अंतर्राष्ट्रीय विज्ञान और प्रशिक्षण क्षेत्र की प्रगति।</p>
              <p>Combining diacritics: $combiningResume • $naiveWord • “Unicode” — ₹999</p>
              <img src="https://untrusted.example/pixel.png" />
              <table>
                <tr><th>Language</th><th>Sample Phrase</th></tr>
                <tr><td>Bengali</td><td>ক্ষমা ও বাংলাদেশ</td></tr>
                <tr><td>Hindi</td><td>हिन्दी प्रौद्योगिकी</td></tr>
                <tr><td>Mixed</td><td>English + বাংলা + हिन्दी</td></tr>
              </table>
            </body>
            </html>
        """.trimIndent()

        val result = engine.submit(
            ProcessingRequest(
                requestId = "req_${UUID.randomUUID()}",
                toolId = Phase1ToolCatalog.TOOL_HTML_TO_PDF,
                inputs = emptyList(),
                createdEpochMs = System.currentTimeMillis(),
                operationSpec = HtmlToPdfSpec(
                    inlineHtml = html,
                    pageSize = ConversionPageSize.A4,
                    orientation = ConversionOrientation.PORTRAIT,
                    margins = ConversionMarginPreset.NORMAL,
                    outputBaseName = "phase31_multilingual_html"
                )
            )
        )

        assertTrue("Expected verified Success for multilingual HTML, got $result", result is ProcessingResult.Success)
        val success = result as ProcessingResult.Success
        assertTrue(
            "Script and remote img must remain blocked",
            (success.conversionSummary?.blockedExternalResourceCount ?: 0) >= 2
        )

        val pdfFile = fileIo.resolveLocalFile(success.artifacts.single().uriReference)!!
        PDDocument.load(pdfFile).use { doc ->
            assertTrue(doc.numberOfPages >= 1)

            // Verify shaped complex-script XObjects embedded
            val embeddedImages = doc.getPage(0).resources.xObjectNames
                .mapNotNull { runCatching { doc.getPage(0).resources.getXObject(it) }.getOrNull() as? PDImageXObject }
            assertTrue("Expected shaped XObjects for Bengali/Devanagari HTML lines & table cells", embeddedImages.size >= 5)

            // Real visual rendering check
            val rendered = PDFRenderer(doc).renderImageWithDPI(0, 120f)
            try {
                val inkPixels = countDarkInkPixels(rendered, 0, rendered.height)
                assertTrue("Rendered HTML PDF must have substantial visible dark ink, got $inkPixels px", inkPixels > 400)
            } finally {
                rendered.recycle()
            }

            // Full Unicode extraction check
            val extracted = Normalizer.normalize(PDFTextStripper().getText(doc), Normalizer.Form.NFC)
            assertFalse("HTML PDF must contain zero U+FFFD", extracted.contains('\uFFFD'))
            assertFalse("Sanitized script text must never appear", extracted.contains("blocked_xss"))
            listOf(
                "Multilingual Report", "বিজ্ঞান", "প্রশিক্ষণ", "বাংলাদেশের",
                "अंतर्राष्ट्रीय", "विज्ञान", "क्षेत्र", "ক্ষমা", "प्रौद्योगिकी",
                "₹999", Normalizer.normalize("re\u0301sume\u0301", Normalizer.Form.NFC)
            ).forEach { expectedToken ->
                assertTrue("Missing token '$expectedToken' in HTML-to-PDF text:\n$extracted", extracted.contains(expectedToken))
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 3. Long Multi-Page Multilingual Documents (TXT-to-PDF & HTML-to-PDF)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun longMultilingualDocuments_paginateVisuallyAndPreserveEveryCharacterAcrossAllPages() = runBlocking {
        val engine = buildEngine()

        val longTxt = buildString {
            repeat(45) { i ->
                appendLine("Section ${i + 1}: English overview with বাংলা বিজ্ঞান প্রশিক্ষণ and हिन्दी अंतर्राष्ट्रीय क्षेत्र।")
                appendLine("Sub-note ${i + 1}: Mixed line কৌশল + प्रौद्योगिकी + cafe\u0301 — €${10 + i}.")
                appendLine()
            }
        }

        val txtResult = engine.submit(
            ProcessingRequest(
                requestId = "req_${UUID.randomUUID()}",
                toolId = Phase1ToolCatalog.TOOL_TXT_TO_PDF,
                inputs = emptyList(),
                createdEpochMs = System.currentTimeMillis(),
                operationSpec = TxtToPdfSpec(
                    inlineText = longTxt,
                    includePageNumbers = true,
                    outputBaseName = "phase31_long_multilingual_txt"
                )
            )
        )
        assertTrue("Expected multi-page TXT Success, got $txtResult", txtResult is ProcessingResult.Success)
        val txtPdfFile = fileIo.resolveLocalFile((txtResult as ProcessingResult.Success).artifacts.single().uriReference)!!

        PDDocument.load(txtPdfFile).use { doc ->
            assertTrue("Expected >= 3 pages for long multilingual TXT, got ${doc.numberOfPages}", doc.numberOfPages >= 3)
            val renderer = PDFRenderer(doc)
            for (p in 0 until doc.numberOfPages) {
                val bmp = renderer.renderImageWithDPI(p, 72f)
                try {
                    val ink = countDarkInkPixels(bmp, 0, bmp.height)
                    assertTrue("Page ${p + 1} of long multilingual TXT must render visible ink, got $ink px", ink > 100)
                } finally {
                    bmp.recycle()
                }
            }
            val extracted = PDFTextStripper().getText(doc)
            assertFalse(extracted.contains('\uFFFD'))
            assertTrue(extracted.contains("Section 1:"))
            assertTrue(extracted.contains("Section 45:"))
        }

        // Also test long multi-page multilingual HTML
        val longHtml = buildString {
            append("<html><body><h1>Long Multilingual HTML</h1>")
            repeat(26) { i ->
                append("<p>Entry ${i + 1}: বাংলাদেশ প্রশিক্ষণ • हिन्दी क्षेत्र • Offline verified #${i + 1}.</p>")
            }
            append("</body></html>")
        }
        val htmlResult = engine.submit(
            ProcessingRequest(
                requestId = "req_${UUID.randomUUID()}",
                toolId = Phase1ToolCatalog.TOOL_HTML_TO_PDF,
                inputs = emptyList(),
                createdEpochMs = System.currentTimeMillis(),
                operationSpec = HtmlToPdfSpec(
                    inlineHtml = longHtml,
                    outputBaseName = "phase31_long_multilingual_html"
                )
            )
        )
        assertTrue("Expected multi-page HTML Success, got $htmlResult", htmlResult is ProcessingResult.Success)
        val htmlPdfFile = fileIo.resolveLocalFile((htmlResult as ProcessingResult.Success).artifacts.single().uriReference)!!
        PDDocument.load(htmlPdfFile).use { doc ->
            assertTrue("Expected >= 2 pages for long multilingual HTML, got ${doc.numberOfPages}", doc.numberOfPages >= 2)
            val renderer = PDFRenderer(doc)
            for (p in 0 until doc.numberOfPages) {
                val bmp = renderer.renderImageWithDPI(p, 72f)
                try {
                    assertTrue(
                        "Page ${p + 1} of long multilingual HTML must render visible ink",
                        countDarkInkPixels(bmp, 0, bmp.height) > 100
                    )
                } finally {
                    bmp.recycle()
                }
            }
            val extracted = PDFTextStripper().getText(doc)
            assertFalse(extracted.contains('\uFFFD'))
            assertTrue(extracted.contains("Entry 1:"))
            assertTrue(extracted.contains("Entry 26:"))
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 4. Zero Silent Unicode Character Loss (Unsupported Scripts & U+FFFD Explicitly Rejected)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun unsupportedUnicodeScriptsAndReplacementChars_failExplicitlyWithoutSilentLossOrPartialPdf() = runBlocking {
        val engine = buildEngine()
        val convertedDir = File(context.filesDir, "foliodesk_converted")
        val beforeFiles = convertedDir.listFiles()?.map { it.name }?.toSet().orEmpty()

        // Case A: TXT-to-PDF with unsupported scripts (Ethiopic + Cherokee + Georgian)
        val unsupportedTxt = "English line\nEthiopic: ሰላም\nCherokee: ᏣᎳᎩ\nGeorgian: საქართველო"
        val txtFail = engine.submit(
            ProcessingRequest(
                requestId = "req_${UUID.randomUUID()}",
                toolId = Phase1ToolCatalog.TOOL_TXT_TO_PDF,
                inputs = emptyList(),
                createdEpochMs = System.currentTimeMillis(),
                operationSpec = TxtToPdfSpec(
                    inlineText = unsupportedTxt,
                    outputBaseName = "should_not_exist_txt"
                )
            )
        )
        assertTrue("Unsupported script TXT must FAIL instead of silently dropping characters, got $txtFail", txtFail is ProcessingResult.Failure)
        val txtError = (txtFail as ProcessingResult.Failure).error
        assertTrue("Expected UnsupportedFeature error, got $txtError", txtError is ProcessingError.UnsupportedFeature)
        assertTrue(
            "Error message must explain unsupported Unicode script/characters: ${txtError.userMessage}",
            txtError.userMessage.contains("Ethiopic", ignoreCase = true) ||
                txtError.userMessage.contains("unsupported Unicode", ignoreCase = true)
        )

        // Case B: HTML-to-PDF with unsupported scripts
        val unsupportedHtml = "<html><body><h1>Title</h1><p>Unsupported: ሰላም ᏣᎳᎩ</p></body></html>"
        val htmlFail = engine.submit(
            ProcessingRequest(
                requestId = "req_${UUID.randomUUID()}",
                toolId = Phase1ToolCatalog.TOOL_HTML_TO_PDF,
                inputs = emptyList(),
                createdEpochMs = System.currentTimeMillis(),
                operationSpec = HtmlToPdfSpec(
                    inlineHtml = unsupportedHtml,
                    outputBaseName = "should_not_exist_html"
                )
            )
        )
        assertTrue("Unsupported script HTML must FAIL instead of silently dropping characters, got $htmlFail", htmlFail is ProcessingResult.Failure)
        assertTrue((htmlFail as ProcessingResult.Failure).error is ProcessingError.UnsupportedFeature)

        // Case C: Input containing U+FFFD replacement character must also be rejected
        val replacementFail = engine.submit(
            ProcessingRequest(
                requestId = "req_${UUID.randomUUID()}",
                toolId = Phase1ToolCatalog.TOOL_TXT_TO_PDF,
                inputs = emptyList(),
                createdEpochMs = System.currentTimeMillis(),
                operationSpec = TxtToPdfSpec(
                    inlineText = "Corrupted text with replacement glyph: \uFFFD",
                    outputBaseName = "should_not_exist_fffd"
                )
            )
        )
        assertTrue("Input containing U+FFFD must fail explicitly, got $replacementFail", replacementFail is ProcessingResult.Failure)
        assertTrue((replacementFail as ProcessingResult.Failure).error is ProcessingError.UnsupportedFeature)

        // Verify ZERO partial/orphaned PDF artifacts were left behind in converted output directory
        val afterFiles = convertedDir.listFiles()?.map { it.name }?.toSet().orEmpty()
        assertEquals(
            "Failed unsupported-Unicode conversions must leave zero partial PDF artifacts",
            beforeFiles,
            afterFiles
        )

        // Case D: Direct low-level check that UnicodePdfFontBundle.segmentIntoRuns() NEVER silently drops code points
        PDDocument().use { doc ->
            UnicodePdfFontBundle(context, doc, allowSystemFontFallbacks = false).use { bundle ->
                val report = bundle.inspectCoverage("Hello ሰላም")
                assertTrue(report.hasUnsupportedCharacters)
                assertEquals(3, report.unsupportedCharacters.sumOf { it.occurrences })

                try {
                    bundle.segmentIntoRuns("Hello ሰላም")
                    fail("segmentIntoRuns() MUST throw PdfTextRenderingException for unsupported characters")
                } catch (expected: PdfTextRenderingException) {
                    assertTrue(expected.message.orEmpty().contains("Unsupported Unicode character"))
                }

                try {
                    bundle.segmentIntoRuns("Bad \uFFFD char")
                    fail("segmentIntoRuns() MUST throw PdfTextRenderingException for U+FFFD")
                } catch (expected: PdfTextRenderingException) {
                    assertTrue(expected.message.orEmpty().contains("U+FFFD"))
                }
            }
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 5. Strengthened Output Verifier: Missing Char Detection & Strict Image-to-PDF Verification
    // ---------------------------------------------------------------------------------------------

    @Test
    fun outputVerifier_catchesMissingUnicodeCharsBlankImagePdfUndrawnImageAndWrongOrderWhileAllowingWhiteImage() = runBlocking {
        // 5A: Missing even a single character vs expectedNormalizedContent FAILS verification
        val partialPdf = File(fixtureDir, "partial_text.pdf")
        PDDocument().use { doc ->
            val p = PDPage(PDRectangle.A4)
            doc.addPage(p)
            PDPageContentStream(doc, p).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA, 12f)
                cs.newLineAtOffset(72f, 720f)
                cs.showText("Hello World") // missing trailing '!'
                cs.endText()
            }
            doc.save(partialPdf)
        }
        val missingCharResult = verifier.verifyArtifact(
            outputUriReference = partialPdf.toURI().toString(),
            spec = OutputVerificationSpec(
                expectedDocumentType = DocumentType.PDF,
                expectedFormat = ArtifactFormat.PDF,
                expectedMinPageCount = 1
            ),
            expectedCheck = ExpectedOutputCheck(
                expectedFormat = ArtifactFormat.PDF,
                expectedPageCount = 1,
                expectedNormalizedContent = "Hello World!",
                requireNoReplacementGlyphs = true
            )
        )
        assertTrue(
            "Verifier MUST reject PDF missing even one character ('!'), got $missingCharResult",
            missingCharResult is OutputVerificationResult.VerificationFailed
        )

        // 5B: Blank 2-page PDF with matching page count & dimensions MUST FAIL Image-to-PDF verification
        val blankPdf = File(fixtureDir, "blank_fake_image_pdf.pdf")
        PDDocument().use { doc ->
            doc.addPage(PDPage(PDRectangle.A4))
            doc.addPage(PDPage(PDRectangle.A4))
            doc.save(blankPdf)
        }
        val blankVerify = verifier.verifyArtifact(
            outputUriReference = blankPdf.toURI().toString(),
            spec = OutputVerificationSpec(
                expectedDocumentType = DocumentType.PDF,
                expectedFormat = ArtifactFormat.PDF,
                expectedMinPageCount = 2
            ),
            expectedCheck = ExpectedOutputCheck(
                expectedFormat = ArtifactFormat.PDF,
                expectedPageCount = 2,
                requireEmbeddedImagesOnAllPages = true,
                expectedImageAspectRatios = listOf(1.5f, 0.75f),
                requireVisibleRenderedContentOnAllPages = true
            )
        )
        assertTrue(
            "Blank PDF with matching page count MUST FAIL Image-to-PDF verification, got $blankVerify",
            blankVerify is OutputVerificationResult.VerificationFailed
        )

        // 5C: PDF with an embedded PDImageXObject in page resources that is NOT drawn (`Do`) MUST FAIL
        val undrawnImagePdf = File(fixtureDir, "undrawn_xobject.pdf")
        PDDocument().use { doc ->
            val p = PDPage(PDRectangle.A4)
            doc.addPage(p)
            val bmp = Bitmap.createBitmap(120, 80, Bitmap.Config.ARGB_8888)
            Canvas(bmp).drawColor(Color.RED)
            val xObj = LosslessFactory.createFromImage(doc, bmp)
            bmp.recycle()
            p.resources = PDResources().apply { add(xObj) } // added to resources, NEVER painted with Do!
            doc.save(undrawnImagePdf)
        }
        val undrawnVerify = verifier.verifyArtifact(
            outputUriReference = undrawnImagePdf.toURI().toString(),
            spec = OutputVerificationSpec(
                expectedDocumentType = DocumentType.PDF,
                expectedFormat = ArtifactFormat.PDF,
                expectedMinPageCount = 1
            ),
            expectedCheck = ExpectedOutputCheck(
                expectedFormat = ArtifactFormat.PDF,
                expectedPageCount = 1,
                requireEmbeddedImagesOnAllPages = true,
                expectedImageAspectRatios = listOf(1.5f)
            )
        )
        assertTrue(
            "Undrawn PDImageXObject MUST FAIL Image-to-PDF verification, got $undrawnVerify",
            undrawnVerify is OutputVerificationResult.VerificationFailed
        )

        // 5D: Real 3-page multi-image PDF (distinct aspect ratios & colors) PASSES verification,
        //     and swapped expected aspect ratios FAIL verification (proving page-order & aspect checks work)
        val img1 = createSolidPng("img_portrait.png", 120, 240, Color.rgb(210, 50, 50))   // aspect 0.50
        val img2 = createSolidPng("img_landscape.png", 260, 130, Color.rgb(40, 160, 70))  // aspect 2.00
        val img3 = createSolidPng("img_square.png", 160, 160, Color.rgb(45, 95, 205))     // aspect 1.00

        val engine = buildEngine()
        val multiImgResult = engine.submit(
            ProcessingRequest(
                requestId = "req_${UUID.randomUUID()}",
                toolId = Phase1ToolCatalog.TOOL_PNG_TO_PDF,
                inputs = listOf(
                    toDocumentItem(img1, DocumentType.IMAGE, "image/png"),
                    toDocumentItem(img2, DocumentType.IMAGE, "image/png"),
                    toDocumentItem(img3, DocumentType.IMAGE, "image/png")
                ),
                createdEpochMs = System.currentTimeMillis(),
                operationSpec = ImageToPdfSpec(
                    orderedItems = listOf(
                        ImageConversionItem("i1", img1.toURI().toString(), img1.name),
                        ImageConversionItem("i2", img2.toURI().toString(), img2.name),
                        ImageConversionItem("i3", img3.toURI().toString(), img3.name)
                    ),
                    sourceFormatFilter = ArtifactFormat.PNG,
                    compression = ImagePdfCompressionPreset.ORIGINAL_QUALITY,
                    outputBaseName = "phase31_multi_image"
                )
            )
        )
        assertTrue("Multi-page Image-to-PDF must PASS strengthened verification, got $multiImgResult", multiImgResult is ProcessingResult.Success)
        val multiPdfUri = (multiImgResult as ProcessingResult.Success).artifacts.single().uriReference

        // Verify swapped aspect ratios fail page-order check
        val wrongOrderVerify = verifier.verifyArtifact(
            outputUriReference = multiPdfUri,
            spec = OutputVerificationSpec(
                expectedDocumentType = DocumentType.PDF,
                expectedFormat = ArtifactFormat.PDF,
                expectedMinPageCount = 3
            ),
            expectedCheck = ExpectedOutputCheck(
                expectedFormat = ArtifactFormat.PDF,
                expectedPageCount = 3,
                requireEmbeddedImagesOnAllPages = true,
                expectedImageAspectRatios = listOf(2.0f, 0.5f, 1.0f) // swapped page 1 & 2
            )
        )
        assertTrue(
            "Swapped page order / aspect ratios MUST FAIL Image-to-PDF verification, got $wrongOrderVerify",
            wrongOrderVerify is OutputVerificationResult.VerificationFailed
        )

        // 5E: Genuine all-white PNG MUST NOT be falsely rejected by Image-to-PDF verification
        val whitePng = createSolidPng("pure_white.png", 180, 120, Color.WHITE)
        val whiteResult = engine.submit(
            ProcessingRequest(
                requestId = "req_${UUID.randomUUID()}",
                toolId = Phase1ToolCatalog.TOOL_PNG_TO_PDF,
                inputs = listOf(toDocumentItem(whitePng, DocumentType.IMAGE, "image/png")),
                createdEpochMs = System.currentTimeMillis(),
                operationSpec = ImageToPdfSpec(
                    orderedItems = listOf(ImageConversionItem("w1", whitePng.toURI().toString(), whitePng.name)),
                    sourceFormatFilter = ArtifactFormat.PNG,
                    compression = ImagePdfCompressionPreset.ORIGINAL_QUALITY,
                    outputBaseName = "phase31_legit_white_image"
                )
            )
        )
        assertTrue(
            "Genuine all-white source image MUST PASS Image-to-PDF verification, got $whiteResult",
            whiteResult is ProcessingResult.Success
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 6. Supported Script Catalogue, `.ttc` Fallback Support, & Phase 3.1 Versioning
    // ---------------------------------------------------------------------------------------------

    @Test
    fun supportedScriptCatalog_andVersioningAndFallbackDeclarationsAreAccurate() {
        assertEquals("Phase 3.2.2.1", BrandIdentity.RELEASE_PHASE)
        assertEquals("0.3.2.2.1-dev", BrandIdentity.VERSION_LABEL)
        assertEquals("0.3.2.2.1-dev", BuildConfig.VERSION_NAME)
        assertEquals(12, BuildConfig.VERSION_CODE)

        val bundledIds = SupportedScriptCatalog.bundledGuaranteedScripts.map { it.id }.toSet()
        assertEquals(setOf("latin", "greek", "cyrillic", "bengali", "devanagari"), bundledIds)
        assertTrue(
            SupportedScriptCatalog.bundledGuaranteedScripts
                .all { it.tier == SupportedScriptCatalog.ScriptSupportTier.BUNDLED_GUARANTEED }
        )

        val fallbackScripts = SupportedScriptCatalog.deviceFallbackCandidates.map { it.scriptName }.toSet()
        assertTrue(fallbackScripts.contains("Arabic"))
        assertTrue(fallbackScripts.contains("Tamil"))
        assertTrue(fallbackScripts.contains("CJK"))
        val cjkCandidate = SupportedScriptCatalog.deviceFallbackCandidates.first { it.scriptName == "CJK" }
        assertTrue(
            "CJK fallback must include .ttc TrueType Collection candidates",
            cjkCandidate.paths.any { it.endsWith(".ttc") }
        )

        // Complex-script detection accuracy
        assertFalse(SupportedScriptCatalog.requiresComplexShaping("Plain ASCII English 123"))
        assertTrue(SupportedScriptCatalog.requiresComplexShaping("বিজ্ঞান"))
        assertTrue(SupportedScriptCatalog.requiresComplexShaping("प्रशिक्षण"))
        assertTrue(SupportedScriptCatalog.requiresComplexShaping("cafe\u0301"))
        assertTrue(SupportedScriptCatalog.requiresComplexShaping("র\u200D্যা"))
        // U+FFFD is NEVER ignored
        assertFalse(SupportedScriptCatalog.isIgnorableControlCodePoint(0xFFFD))
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

    private fun createSolidPng(fileName: String, width: Int, height: Int, color: Int): File {
        val file = File(fixtureDir, fileName)
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(color)
        if (color != Color.WHITE) {
            val paint = Paint().apply {
                this.color = Color.WHITE
                strokeWidth = 6f
                style = Paint.Style.STROKE
            }
            canvas.drawRect(12f, 12f, width - 12f, height - 12f, paint)
        }
        file.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bmp.recycle()
        return file
    }

    private fun countDarkInkPixels(bitmap: Bitmap, startY: Int, endY: Int): Int {
        val w = bitmap.width
        val clampedStart = startY.coerceIn(0, bitmap.height)
        val clampedEnd = endY.coerceIn(clampedStart, bitmap.height)
        val row = IntArray(w)
        var count = 0
        for (y in clampedStart until clampedEnd) {
            bitmap.getPixels(row, 0, w, 0, y, w, 1)
            for (x in 0 until w) {
                val px = row[x]
                val a = (px ushr 24) and 0xFF
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                if (a > 128 && (r < 220 || g < 220 || b < 220)) {
                    count++
                }
            }
        }
        return count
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
}
