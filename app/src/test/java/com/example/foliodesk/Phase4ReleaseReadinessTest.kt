package com.example.foliodesk

import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.BuildConfig
import com.example.R
import com.example.foliodesk.core.shared.domain.model.DocumentItem
import com.example.foliodesk.core.shared.domain.model.DocumentMetadata
import com.example.foliodesk.core.shared.domain.model.DocumentSource
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.model.ToolAvailability
import com.example.foliodesk.core.shared.domain.registry.DefaultToolRegistry
import com.example.foliodesk.core.shared.domain.registry.Phase1ToolCatalog
import com.example.foliodesk.core.shared.legal.LegalDocumentContent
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
import com.example.foliodesk.core.shared.ocr.UnavailableHandwritingOcrProvider
import com.example.foliodesk.core.shared.processing.ArtifactFormat
import com.example.foliodesk.core.shared.processing.CompressionLevel
import com.example.foliodesk.core.shared.processing.HtmlToPdfSpec
import com.example.foliodesk.core.shared.processing.ImageConversionItem
import com.example.foliodesk.core.shared.processing.ImageToPdfSpec
import com.example.foliodesk.core.shared.processing.OrganizePageAction
import com.example.foliodesk.core.shared.processing.PdfOperationSpec
import com.example.foliodesk.core.shared.processing.PdfToImageSpec
import com.example.foliodesk.core.shared.processing.PdfToTxtSpec
import com.example.foliodesk.core.shared.processing.ProcessingRequest
import com.example.foliodesk.core.shared.processing.ProcessingResult
import com.example.foliodesk.core.shared.processing.RotationAngle
import com.example.foliodesk.core.shared.processing.SplitMode
import com.example.foliodesk.core.shared.processing.TxtToPdfSpec
import com.example.foliodesk.di.WorkspaceContainer
import com.example.foliodesk.platform.android.AndroidDiagnosticLogger
import com.example.foliodesk.platform.android.pdf.AndroidPdfRendererEngine
import com.example.foliodesk.platform.android.pdf.PdfOpenResult
import com.example.foliodesk.presentation.brand.BrandIdentity
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertArrayEquals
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
import java.io.FileOutputStream
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Phase4ReleaseReadinessTest {

    private lateinit var context: Context
    private lateinit var workDir: File

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)
        workDir = File(context.cacheDir, "phase4_readiness_${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        workDir.deleteRecursively()
    }

    @Test
    fun brandingVersioningToolCountsHandwritingAndPermissionsMeetPhase4Gate() {
        // Unified PageOrbit branding & Phase 4 versioning while preserving applicationId
        assertEquals("PageOrbit", BrandIdentity.PRODUCT_NAME)
        assertEquals("PageOrbit", context.getString(R.string.app_name))
        assertEquals("PDF & Document Studio", BrandIdentity.PRODUCT_SUBTITLE)
        assertEquals("Phase 4", BrandIdentity.RELEASE_PHASE)
        assertEquals("0.4.0-dev", BrandIdentity.VERSION_LABEL)
        assertEquals("0.4.0-dev", BuildConfig.VERSION_NAME)
        assertEquals(15, BuildConfig.VERSION_CODE)
        assertEquals("com.aistudio.foliodesk.vkmqrx", BuildConfig.APPLICATION_ID)

        // Tool catalog: 53 total, 16 AVAILABLE, 37 PLANNED
        val registry = DefaultToolRegistry()
        val all = registry.getAll()
        assertEquals(53, all.size)
        assertEquals(16, all.count { it.availability == ToolAvailability.AVAILABLE })
        assertEquals(37, all.count { it.availability == ToolAvailability.PLANNED })

        // Honest handwriting provider status
        val handwriting = UnavailableHandwritingOcrProvider()
        assertFalse(handwriting.descriptor.isAvailableOffline)

        // Legal content covers all required sections and attributions
        assertTrue(LegalDocumentContent.privacyPolicySections().size >= 12)
        assertTrue(LegalDocumentContent.dataHandlingSummaryRows().size >= 6)
        assertTrue(LegalDocumentContent.openSourceAttributions().size >= 7)

        // Minimal manifest permissions: only INTERNET + ACCESS_NETWORK_STATE (zero dangerous/broad storage perms)
        val pkgInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS
        )
        val requested = pkgInfo.requestedPermissions?.toSet().orEmpty()
        assertTrue("INTERNET permission required for opt-in OCR downloads", "android.permission.INTERNET" in requested)
        assertFalse("READ_EXTERNAL_STORAGE must NOT be requested", "android.permission.READ_EXTERNAL_STORAGE" in requested)
        assertFalse("WRITE_EXTERNAL_STORAGE must NOT be requested", "android.permission.WRITE_EXTERNAL_STORAGE" in requested)
        assertFalse("MANAGE_EXTERNAL_STORAGE must NOT be requested", "android.permission.MANAGE_EXTERNAL_STORAGE" in requested)
        assertFalse("READ_MEDIA_IMAGES must NOT be requested", "android.permission.READ_MEDIA_IMAGES" in requested)
        assertFalse("CAMERA must NOT be requested", "android.permission.CAMERA" in requested)

        // Dev build honestly detects missing external Play Store publisher configuration
        val missingReleaseFields = BrandIdentity.missingReleaseConfigurationFields()
        assertTrue(
            "Dev build without external publisher properties should report missing release config fields",
            missingReleaseFields.isNotEmpty()
        )
    }

    @Test
    fun backupRulesAndPublicPrivacyPolicyWebpageExistAndMatchPrivacyDisclosures() {
        val projectRoot = findProjectRoot()
        val backupXml = File(projectRoot, "app/src/main/res/xml/backup_rules.xml").readText()
        val extractionXml = File(projectRoot, "app/src/main/res/xml/data_extraction_rules.xml").readText()

        // Must operate in strict allowlist mode: ONLY lightweight DataStore preferences included,
        // so Room database, processed_pdfs, converted_files, and tesseract models are excluded.
        assertTrue(backupXml.contains("""<include domain="file" path="datastore/foliodesk_user_preferences.preferences_pb" />"""))
        assertFalse(backupXml.contains("""<include domain="database""""))
        assertFalse(backupXml.contains("""<include domain="root""""))
        assertFalse(backupXml.contains("""<include domain="file" path="." """))
        assertFalse(backupXml.contains("""<include domain="file" path="processed_pdfs""""))
        assertFalse(backupXml.contains("""<include domain="file" path="converted_files""""))
        assertFalse(backupXml.contains("""<include domain="file" path="tesseract""""))

        assertTrue(extractionXml.contains("""<cloud-backup>"""))
        assertTrue(extractionXml.contains("""<device-transfer>"""))
        assertEquals(
            "Both cloud-backup and device-transfer must strictly allowlist only DataStore preferences",
            2,
            Regex("""<include domain="file" path="datastore/foliodesk_user_preferences\.preferences_pb" />""")
                .findAll(extractionXml)
                .count()
        )
        assertFalse(extractionXml.contains("""<include domain="database""""))
        assertFalse(extractionXml.contains("""<include domain="root""""))
        assertFalse(extractionXml.contains("""<include domain="file" path="." """))

        // Standalone mobile-first public Privacy Policy HTML exists with zero JavaScript
        val policyHtmlFile = File(projectRoot, "docs/privacy-policy.html")
        assertTrue("docs/privacy-policy.html must exist", policyHtmlFile.exists())
        val policyHtml = policyHtmlFile.readText()
        assertTrue(policyHtml.contains("PageOrbit Privacy Policy"))
        assertTrue(policyHtml.contains("com.aistudio.foliodesk.vkmqrx"))
        assertFalse("Public policy HTML must not depend on JavaScript", policyHtml.contains("<script", ignoreCase = true))

        // metadata.json synced to PageOrbit and preserves server-side capability
        val metadataJson = File(projectRoot, "metadata.json").readText()
        assertTrue(metadataJson.contains(""""name": "PageOrbit""""))
        assertTrue(metadataJson.contains("MAJOR_CAPABILITY_SERVER_SIDE_GEMINI_API"))
    }

    @Test
    fun allSixteenAvailableToolsExecuteSuccessfullyAndPreserveOriginalFiles() = runBlocking {
        // Fixtures
        val pdfA = createDigitalPdf("orig_a.pdf", listOf("Alpha Page One", "Alpha Page Two", "Alpha Page Three"))
        val pdfB = createDigitalPdf("orig_b.pdf", listOf("Beta Page One", "Beta Page Two"))
        val scannedPdf = createScannedImagePdf("orig_scan.pdf")
        val jpgFile = createTestImage("orig_photo.jpg", Bitmap.CompressFormat.JPEG)
        val pngFile = createTestImage("orig_graphic.png", Bitmap.CompressFormat.PNG)
        val txtFile = File(workDir, "orig_note.txt").apply { writeText("PageOrbit UTF-8 verification text.\nLine two.") }
        val htmlFile = File(workDir, "orig_page.html").apply {
            writeText("<html><body><h1>PageOrbit Report</h1><p>Safe offline HTML.</p><script>bad()</script></body></html>")
        }

        // Snapshot original byte arrays to guarantee non-destructive handling
        val origSnapshots = listOf(pdfA, pdfB, scannedPdf, jpgFile, pngFile, txtFile, htmlFile)
            .associateWith { it.readBytes() }

        // 1. Inspect & Read PDF
        val viewerEngine = AndroidPdfRendererEngine(context, AndroidDiagnosticLogger())
        val openRes = viewerEngine.open(Uri.fromFile(pdfA).toString())
        assertTrue("1. Inspect & Read PDF must open valid PDF, got $openRes", openRes is PdfOpenResult.Opened)
        viewerEngine.close()

        // Use real production WorkspaceContainer with injectable offline OCR stub for host JVM
        val container = buildContainerWithFakeOcr()
        val engine = container.processingEngine

        val itemA = doc(pdfA, DocumentType.PDF, "application/pdf")
        val itemB = doc(pdfB, DocumentType.PDF, "application/pdf")
        val itemScan = doc(scannedPdf, DocumentType.PDF, "application/pdf")
        val itemJpg = doc(jpgFile, DocumentType.IMAGE, "image/jpeg")
        val itemPng = doc(pngFile, DocumentType.IMAGE, "image/png")
        val itemTxt = doc(txtFile, DocumentType.TEXT, "text/plain")
        val itemHtml = doc(htmlFile, DocumentType.HTML, "text/html")

        // 2. Merge PDF
        assertSuccess(container, "2. Merge PDF", engine.submit(req(Phase1ToolCatalog.TOOL_MERGE_PDF, listOf(itemA, itemB), PdfOperationSpec.MergeSpec(listOf(itemA.uriReference, itemB.uriReference), "p4_merged"))))
        // 3. Split PDF
        assertSuccess(container, "3. Split PDF", engine.submit(req(Phase1ToolCatalog.TOOL_SPLIT_PDF, listOf(itemA), PdfOperationSpec.SplitSpec(SplitMode.IndividualPages, "p4_split"))))
        // 4. Remove Pages
        assertSuccess(container, "4. Remove Pages", engine.submit(req(Phase1ToolCatalog.TOOL_REMOVE_PAGES, listOf(itemA), PdfOperationSpec.RemovePagesSpec(setOf(1), "p4_removed"))))
        // 5. Extract Pages
        assertSuccess(container, "5. Extract Pages", engine.submit(req(Phase1ToolCatalog.TOOL_EXTRACT_PAGES, listOf(itemA), PdfOperationSpec.ExtractPagesSpec(listOf(0, 2), "p4_extracted"))))
        // 6. Organize PDF
        assertSuccess(container, "6. Organize PDF", engine.submit(req(Phase1ToolCatalog.TOOL_ORGANIZE_PAGES, listOf(itemA), PdfOperationSpec.OrganizePagesSpec(listOf(OrganizePageAction(2, 90), OrganizePageAction(0, 0)), "p4_organized"))))
        // 7. Rotate PDF
        assertSuccess(container, "7. Rotate PDF", engine.submit(req(Phase1ToolCatalog.TOOL_ROTATE_PDF, listOf(itemA), PdfOperationSpec.RotatePdfSpec(RotationAngle.DEG_90, applyToAllPages = true, outputBaseName = "p4_rotated"))))
        // 8. Compress PDF
        assertSuccess(container, "8. Compress PDF", engine.submit(req(Phase1ToolCatalog.TOOL_COMPRESS_PDF, listOf(itemA), PdfOperationSpec.CompressPdfSpec(CompressionLevel.RECOMMENDED, "p4_compressed"))))
        // 9. OCR PDF (pipeline + invisible text-layer embedding; native Tesseract JNI is verified separately on Android hardware)
        assertSuccess(
            container,
            "9. OCR PDF",
            engine.submit(
                req(
                    Phase1ToolCatalog.TOOL_OCR_PDF,
                    listOf(itemScan),
                    PdfOperationSpec.OcrPdfSpec(
                        languageMode = OcrLanguageMode.MANUAL,
                        manualLanguageCodes = listOf("eng"),
                        outputBaseName = "p4_ocr"
                    )
                )
            )
        )
        // 10. JPG to PDF
        assertSuccess(
            container,
            "10. JPG to PDF",
            engine.submit(
                req(
                    Phase1ToolCatalog.TOOL_JPG_TO_PDF,
                    listOf(itemJpg),
                    ImageToPdfSpec(
                        orderedItems = listOf(ImageConversionItem("img_jpg_1", itemJpg.uriReference, itemJpg.metadata.fileName)),
                        outputBaseName = "p4_jpg2pdf"
                    )
                )
            )
        )
        // 11. PNG to PDF
        assertSuccess(
            container,
            "11. PNG to PDF",
            engine.submit(
                req(
                    Phase1ToolCatalog.TOOL_PNG_TO_PDF,
                    listOf(itemPng),
                    ImageToPdfSpec(
                        orderedItems = listOf(ImageConversionItem("img_png_1", itemPng.uriReference, itemPng.metadata.fileName)),
                        outputBaseName = "p4_png2pdf"
                    )
                )
            )
        )
        // 12. PDF to JPG
        assertSuccess(container, "12. PDF to JPG", engine.submit(req(Phase1ToolCatalog.TOOL_PDF_TO_JPG, listOf(itemA), PdfToImageSpec(outputFormat = ArtifactFormat.JPG, outputBaseName = "p4_pdf2jpg"))))
        // 13. PDF to PNG
        assertSuccess(container, "13. PDF to PNG", engine.submit(req(Phase1ToolCatalog.TOOL_PDF_TO_PNG, listOf(itemA), PdfToImageSpec(outputFormat = ArtifactFormat.PNG, outputBaseName = "p4_pdf2png"))))
        // 14. PDF to TXT
        assertSuccess(container, "14. PDF to TXT", engine.submit(req(Phase1ToolCatalog.TOOL_PDF_TO_TXT, listOf(itemA), PdfToTxtSpec(outputBaseName = "p4_pdf2txt"))))
        // 15. TXT to PDF
        assertSuccess(container, "15. TXT to PDF", engine.submit(req(Phase1ToolCatalog.TOOL_TXT_TO_PDF, listOf(itemTxt), TxtToPdfSpec(outputBaseName = "p4_txt2pdf"))))
        // 16. HTML to PDF
        assertSuccess(container, "16. HTML to PDF", engine.submit(req(Phase1ToolCatalog.TOOL_HTML_TO_PDF, listOf(itemHtml), HtmlToPdfSpec(outputBaseName = "p4_html2pdf"))))

        // Verify ZERO original files were altered or deleted across all 16 tools
        origSnapshots.forEach { (file, expectedBytes) ->
            assertTrue("Original file ${file.name} must still exist", file.exists())
            assertArrayEquals("Original file ${file.name} must remain bit-for-bit untouched", expectedBytes, file.readBytes())
        }
    }

    private fun assertSuccess(container: WorkspaceContainer, label: String, result: ProcessingResult) {
        assertTrue("$label must succeed, got $result", result is ProcessingResult.Success)
        val success = result as ProcessingResult.Success
        val uris = success.outputUriReferences.ifEmpty { success.artifacts.map { it.uriReference } }
        assertTrue("$label must produce at least 1 verified artifact", uris.isNotEmpty())
        uris.forEach { uriRef ->
            val outFile = container.pdfFileIo.resolveLocalFile(uriRef)
            assertTrue("$label output file must exist and be non-empty", outFile != null && outFile.exists() && outFile.length() > 0L)
        }
    }

    private fun req(
        toolId: String,
        inputs: List<DocumentItem>,
        spec: PdfOperationSpec
    ) = ProcessingRequest(
        requestId = "p4_${UUID.randomUUID()}",
        toolId = toolId,
        inputs = inputs,
        createdEpochMs = System.currentTimeMillis(),
        operationSpec = spec
    )

    private fun doc(file: File, type: DocumentType, mime: String): DocumentItem {
        val now = System.currentTimeMillis()
        return DocumentItem(
            id = "doc_${file.name}_${UUID.randomUUID()}",
            uriReference = Uri.fromFile(file).toString(),
            metadata = DocumentMetadata(
                fileName = file.name,
                sizeBytes = file.length(),
                mimeType = mime,
                type = type,
                lastModifiedEpochMs = now,
                pageCount = null
            ),
            source = DocumentSource.LOCAL_SAF,
            isFavorite = false,
            lastOpenedEpochMs = now,
            addedEpochMs = now,
            hasPersistedAccess = true
        )
    }

    private fun createDigitalPdf(fileName: String, pageTexts: List<String>): File {
        val file = File(workDir, fileName)
        PDDocument().use { doc ->
            pageTexts.forEach { text ->
                val page = PDPage(PDRectangle.A4)
                doc.addPage(page)
                PDPageContentStream(doc, page).use { cs ->
                    cs.beginText()
                    cs.setFont(PDType1Font.HELVETICA_BOLD, 14f)
                    cs.newLineAtOffset(72f, 740f)
                    cs.showText(text)
                    cs.endText()
                }
            }
            doc.save(file)
        }
        return file
    }

    private fun createScannedImagePdf(fileName: String): File {
        val file = File(workDir, fileName)
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.A4)
            doc.addPage(page)
            val bmp = Bitmap.createBitmap(240, 320, Bitmap.Config.ARGB_8888)
            Canvas(bmp).drawColor(Color.WHITE)
            val pdImg = LosslessFactory.createFromImage(doc, bmp)
            PDPageContentStream(doc, page).use { cs ->
                cs.drawImage(pdImg, 0f, 0f, page.mediaBox.width, page.mediaBox.height)
            }
            bmp.recycle()
            doc.save(file)
        }
        return file
    }

    private fun createTestImage(fileName: String, format: Bitmap.CompressFormat): File {
        val file = File(workDir, fileName)
        val bmp = Bitmap.createBitmap(160, 120, Bitmap.Config.ARGB_8888)
        Canvas(bmp).drawColor(Color.rgb(42, 96, 150))
        FileOutputStream(file).use { out ->
            bmp.compress(format, 90, out)
        }
        bmp.recycle()
        return file
    }

    private fun findProjectRoot(): File {
        var dir: File? = File(System.getProperty("user.dir") ?: ".")
        while (dir != null) {
            if (File(dir, "metadata.json").exists() && File(dir, "app/src/main/AndroidManifest.xml").exists()) {
                return dir
            }
            dir = dir.parentFile
        }
        return File(".")
    }

    private fun buildContainerWithFakeOcr(): WorkspaceContainer {
        val fakeOcrManager = object : OcrModelManager {
            private val installed = setOf("eng", "osd")
            private val infos = OcrLanguageCatalog.allDownloadableModels.map { def ->
                OcrModelInfo(
                    model = def,
                    state = if (def.code in installed) OcrModelInstallState.INSTALLED else OcrModelInstallState.NOT_INSTALLED,
                    installedBytes = if (def.code in installed) def.approximateSizeBytes else 0L
                )
            }
            private val flow = MutableStateFlow(infos)
            override fun observeModels(): Flow<List<OcrModelInfo>> = flow
            override suspend fun refreshModelStates(): List<OcrModelInfo> = infos
            override suspend fun isInstalled(model: OcrModelDefinition): Boolean = model.code in installed
            override suspend fun isInstalledCode(modelCode: String): Boolean = modelCode in installed
            override suspend fun installedModelCodes(): Set<String> = installed
            override suspend fun missingModels(models: List<OcrModelDefinition>): List<OcrModelDefinition> =
                models.filterNot { it.code in installed }
            override fun getTessdataParentDirectoryPath(): String = workDir.absolutePath
            override suspend fun downloadModel(
                model: OcrModelDefinition,
                onProgress: suspend (Float, Long, Long) -> Unit
            ): OcrModelDownloadResult = OcrModelDownloadResult.Failure("Offline test stub")
            override fun cancelDownload(modelCode: String) = Unit
            override suspend fun deleteModel(model: OcrModelDefinition): Boolean = false
            override suspend fun verifyModelIntegrity(model: OcrModelDefinition): Boolean = model.code in installed
            override fun markModelsInUse(jobId: String, modelCodes: Collection<String>) = Unit
            override fun releaseModelsInUse(jobId: String) = Unit
            override fun isModelInUse(modelCode: String): Boolean = false
        }
        val fakeOcrEngine = object : OcrProcessingEngine {
            override val engineName: String = "Phase4ReadinessStubOcrEngine"
            override suspend fun detectPageScripts(request: OcrScriptDetectionRequest) = OcrPageScriptDetection(
                pageIndex = request.pageIndex,
                detectedScripts = listOf(OcrDetectedScript("Latin", 96f, "eng"))
            )
            override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult {
                val word = OcrTextWord(
                    text = "PageOrbitVerified",
                    boundingBox = OcrBoundingBox(0.12f, 0.12f, 0.45f, 0.18f),
                    confidence = 96f,
                    lineIndex = 0
                )
                return OcrProcessingResult.Success(
                    OcrPageResult(
                        pageIndex = request.pageIndex,
                        fullText = "PageOrbitVerified",
                        words = listOf(word),
                        lines = listOf(OcrTextLine(0, "PageOrbitVerified", word.boundingBox, listOf(word))),
                        averageConfidence = 96f,
                        detectedScripts = listOf(OcrDetectedScript("Latin", 96f, "eng")),
                        appliedModelCodes = request.models.map { it.code }
                    )
                )
            }
        }
        return WorkspaceContainer(
            context = context,
            ocrModelManagerOverride = fakeOcrManager,
            ocrProcessingEngineOverride = fakeOcrEngine
        )
    }
}
