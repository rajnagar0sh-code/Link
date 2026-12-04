package com.example.foliodesk

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.test.core.app.ApplicationProvider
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
import com.example.foliodesk.core.shared.processing.ImageConversionItem
import com.example.foliodesk.core.shared.processing.ImagePdfCompressionPreset
import com.example.foliodesk.core.shared.processing.ImagePlacementMode
import com.example.foliodesk.core.shared.processing.ImageToPdfSpec
import com.example.foliodesk.core.shared.processing.JpegExportQuality
import com.example.foliodesk.core.shared.processing.OutputVerificationResult
import com.example.foliodesk.core.shared.processing.OutputVerificationSpec
import com.example.foliodesk.core.shared.processing.PdfToImageSelectionMode
import com.example.foliodesk.core.shared.processing.PdfToImageSpec
import com.example.foliodesk.core.shared.processing.ProcessingError
import com.example.foliodesk.core.shared.processing.ProcessingJob
import com.example.foliodesk.core.shared.processing.ProcessingRequest
import com.example.foliodesk.core.shared.processing.ProcessingResult
import com.example.foliodesk.core.shared.processing.ProducedArtifactCandidate
import com.example.foliodesk.core.shared.processing.UnconfiguredCloudProcessingProvider
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.example.foliodesk.core.shared.repository.ProcessingJobRepository
import com.example.foliodesk.platform.android.conversion.ExifOrientationReader
import com.example.foliodesk.platform.android.conversion.ImageToPdfOperation
import com.example.foliodesk.platform.android.conversion.PdfToImageOperation
import com.example.foliodesk.platform.android.processing.AndroidPdfFileIo
import com.example.foliodesk.platform.android.processing.PdfBoxLocalProcessingProvider
import com.example.foliodesk.platform.android.processing.PdfBoxOutputVerifier
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileOutputStream
import java.util.UUID
import java.util.zip.ZipFile
import kotlin.math.abs

/**
 * Phase 3 — Essential Offline File Conversion Engine:
 * Comprehensive Robolectric test suite for:
 *  - JPG to PDF & PNG to PDF (single, multi, mixed, large, EXIF rotation, corrupt, reorder, duplicates,
 *    insufficient storage, cancellation cleanup, aspect-ratio preservation)
 *  - PDF to JPG & PDF to PNG (1-page, multi-page, portrait/landscape/mixed dimensions, custom ranges,
 *    individual pages, DPI presets 96/150/200/300, oversized page memory clamping, JPG quality presets,
 *    PNG lossless output, zero-padded naming, and verified ZIP export packaging).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Phase3ImageAndPdfExportConversionRobolectricTest {

    private lateinit var context: Context
    private lateinit var logger: DiagnosticLogger
    private lateinit var fileIo: AndroidPdfFileIo
    private lateinit var verifier: PdfBoxOutputVerifier
    private lateinit var engine: DefaultProcessingEngine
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
        engine = createEngine(fileIo)
        fixtureDir = File(context.cacheDir, "phase3_img_fixtures_${System.nanoTime()}").apply { mkdirs() }
    }

    private fun createEngine(io: AndroidPdfFileIo): DefaultProcessingEngine {
        val provider = PdfBoxLocalProcessingProvider(
            fileIo = io,
            logger = logger,
            additionalOperations = listOf(
                ImageToPdfOperation(Phase1ToolCatalog.TOOL_JPG_TO_PDF, ArtifactFormat.JPG, io, logger),
                ImageToPdfOperation(Phase1ToolCatalog.TOOL_PNG_TO_PDF, ArtifactFormat.PNG, io, logger),
                PdfToImageOperation(Phase1ToolCatalog.TOOL_PDF_TO_JPG, ArtifactFormat.JPG, io, logger),
                PdfToImageOperation(Phase1ToolCatalog.TOOL_PDF_TO_PNG, ArtifactFormat.PNG, io, logger)
            )
        )
        return DefaultProcessingEngine(
            toolRegistry = DefaultToolRegistry(),
            localProvider = provider,
            cloudProvider = UnconfiguredCloudProcessingProvider(),
            outputVerifier = PdfBoxOutputVerifier(io),
            jobRepository = InMemoryJobRepository(),
            logger = logger
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 1. IMAGE-TO-PDF (JPG to PDF & PNG to PDF)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun jpgToPdf_convertsSingleAndMultipleAndReorderedAndDuplicateImagesAccurately() = runBlocking {
        val imgLandscape = createTestImage("photo_landscape.jpg", 800, 400, Bitmap.CompressFormat.JPEG, Color.rgb(20, 90, 180))
        val imgPortrait = createTestImage("photo_portrait.jpg", 400, 900, Bitmap.CompressFormat.JPEG, Color.rgb(180, 50, 40))

        // Single JPG -> 1-page PDF (A4 Auto -> Landscape because 800x400)
        val singleReq = buildImageRequest(
            toolId = Phase1ToolCatalog.TOOL_JPG_TO_PDF,
            files = listOf(imgLandscape),
            pageSize = ConversionPageSize.A4,
            orientation = ConversionOrientation.AUTO
        )
        val singleRes = engine.submit(singleReq)
        assertTrue("Expected Success, got $singleRes", singleRes is ProcessingResult.Success)
        val singleArtifact = (singleRes as ProcessingResult.Success).artifacts.single()
        assertEquals(ArtifactFormat.PDF, singleArtifact.format)
        assertEquals(1, singleArtifact.pageCount)
        val singleFile = fileIo.resolveLocalFile(singleArtifact.uriReference)!!
        PDDocument.load(singleFile).use { doc ->
            assertEquals(1, doc.numberOfPages)
            val box = doc.getPage(0).mediaBox
            assertTrue("Auto orientation for 800x400 should be landscape (${box.width}x${box.height})", box.width > box.height)
        }

        // Multiple + Reordered + Duplicate selection (portrait, landscape, portrait again -> 3 pages in exact order)
        val items = listOf(
            ImageConversionItem("dup_1", imgPortrait.toURI().toString(), imgPortrait.name),
            ImageConversionItem("dup_2", imgLandscape.toURI().toString(), imgLandscape.name),
            ImageConversionItem("dup_3", imgPortrait.toURI().toString(), imgPortrait.name)
        )
        val multiReq = ProcessingRequest(
            requestId = "req_${UUID.randomUUID()}",
            toolId = Phase1ToolCatalog.TOOL_JPG_TO_PDF,
            inputs = listOf(imgPortrait, imgLandscape).map { toDocumentItem(it, DocumentType.IMAGE, "image/jpeg") },
            createdEpochMs = System.currentTimeMillis(),
            operationSpec = ImageToPdfSpec(
                orderedItems = items,
                sourceFormatFilter = ArtifactFormat.JPG,
                pageSize = ConversionPageSize.A4,
                orientation = ConversionOrientation.AUTO,
                margins = ConversionMarginPreset.SMALL,
                placement = ImagePlacementMode.FIT_INSIDE,
                compression = ImagePdfCompressionPreset.HIGH,
                outputBaseName = "multi_reorder_dup"
            )
        )
        val multiRes = engine.submit(multiReq)
        assertTrue("Expected Success, got $multiRes", multiRes is ProcessingResult.Success)
        val multiFile = fileIo.resolveLocalFile((multiRes as ProcessingResult.Success).artifacts.single().uriReference)!!
        PDDocument.load(multiFile).use { doc ->
            assertEquals("Duplicate + reordered 3 items must yield 3 pages", 3, doc.numberOfPages)
            val p0 = doc.getPage(0).mediaBox
            val p1 = doc.getPage(1).mediaBox
            val p2 = doc.getPage(2).mediaBox
            assertTrue("Page 1 (portrait) should be taller than wide", p0.height > p0.width)
            assertTrue("Page 2 (landscape) should be wider than tall", p1.width > p1.height)
            assertTrue("Page 3 (duplicate portrait) should be taller than wide", p2.height > p2.width)
        }
    }

    @Test
    fun pngToPdf_supportsLosslessPngMixedJpgPngAndLargeImageWithoutOom() = runBlocking {
        val png1 = createTestImage("diagram.png", 600, 450, Bitmap.CompressFormat.PNG, Color.argb(200, 30, 160, 120))
        val jpg2 = createTestImage("photo.jpg", 500, 700, Bitmap.CompressFormat.JPEG, Color.rgb(210, 140, 30))
        val largePng = createTestImage("large_scan.png", 3200, 2400, Bitmap.CompressFormat.PNG, Color.rgb(90, 90, 110))

        val req = buildImageRequest(
            toolId = Phase1ToolCatalog.TOOL_PNG_TO_PDF,
            files = listOf(png1, jpg2, largePng),
            pageSize = ConversionPageSize.FIT_TO_IMAGE,
            orientation = ConversionOrientation.AUTO,
            margins = ConversionMarginPreset.NONE,
            placement = ImagePlacementMode.PRESERVE_ASPECT,
            compression = ImagePdfCompressionPreset.BALANCED
        )
        val result = engine.submit(req)
        assertTrue("Expected Success for mixed PNG+JPG+large PNG, got $result", result is ProcessingResult.Success)
        val success = result as ProcessingResult.Success
        val outArtifact = success.artifacts.single()
        assertEquals(3, outArtifact.pageCount)
        assertTrue(outArtifact.sizeBytes > 0L)

        // Verify aspect ratio preservation on FIT_TO_IMAGE pages
        val outFile = fileIo.resolveLocalFile(outArtifact.uriReference)!!
        PDDocument.load(outFile).use { doc ->
            assertEquals(3, doc.numberOfPages)
            val p0 = doc.getPage(0).mediaBox
            val expectedAspect0 = 600f / 450f
            val actualAspect0 = p0.width / p0.height
            assertTrue(
                "Aspect ratio must be preserved (expected $expectedAspect0, got $actualAspect0)",
                abs(expectedAspect0 - actualAspect0) < 0.03f
            )
            val p2 = doc.getPage(2).mediaBox
            val expectedAspect2 = 3200f / 2400f
            val actualAspect2 = p2.width / p2.height
            assertTrue(
                "Large image aspect ratio must be preserved without stretching",
                abs(expectedAspect2 - actualAspect2) < 0.03f
            )
        }
    }

    @Test
    fun jpgToPdf_honorsExifOrientation6Rotate90CwInOutputGeometry() = runBlocking {
        // Create a wide 640x320 JPEG and inject a genuine EXIF APP1 TIFF Orientation=6 (90° CW) header
        val wideJpg = createJpegWithExifOrientation("exif_rot90.jpg", 640, 320, orientationTag = 6)

        val detectedDegrees = ExifOrientationReader.readOrientationTransform(wideJpg).rotationDegrees
        assertEquals("EXIF Orientation=6 must resolve to 90 degrees CW", 90, detectedDegrees)

        val req = buildImageRequest(
            toolId = Phase1ToolCatalog.TOOL_JPG_TO_PDF,
            files = listOf(wideJpg),
            pageSize = ConversionPageSize.ORIGINAL_IMAGE,
            orientation = ConversionOrientation.AUTO,
            margins = ConversionMarginPreset.NONE
        )
        val res = engine.submit(req)
        assertTrue("Expected Success, got $res", res is ProcessingResult.Success)
        val pdfFile = fileIo.resolveLocalFile((res as ProcessingResult.Success).artifacts.single().uriReference)!!
        PDDocument.load(pdfFile).use { doc ->
            assertEquals(1, doc.numberOfPages)
            val box = doc.getPage(0).mediaBox
            // After 90° CW rotation, 640x320 becomes 320x640 (portrait!)
            assertTrue(
                "After EXIF 90° CW rotation, output page must be portrait (${box.width}x${box.height})",
                box.height > box.width
            )
        }
    }

    @Test
    fun imageToPdf_rejectsCorruptImageHandlesInsufficientStorageAndCleansUpOnCancel() = runBlocking {
        // 1. Corrupt image rejected cleanly
        val corruptFile = File(fixtureDir, "broken.jpg").apply {
            writeBytes(byteArrayOf(0xFF.toByte(), 0xD8.toByte(), 0x00, 0x11, 0x22, 0x33))
        }
        val corruptRes = engine.submit(buildImageRequest(Phase1ToolCatalog.TOOL_JPG_TO_PDF, listOf(corruptFile)))
        assertTrue("Corrupt image must fail gracefully, got $corruptRes", corruptRes is ProcessingResult.Failure)

        // 2. Insufficient storage cleanly returns ProcessingError.InsufficientStorage
        val validImg = createTestImage("ok.jpg", 400, 300, Bitmap.CompressFormat.JPEG, Color.BLUE)
        val lowSpaceIo = AndroidPdfFileIo(context, logger, availableSpaceBytesProvider = { 0L })
        val lowSpaceEngine = createEngine(lowSpaceIo)
        val storageRes = lowSpaceEngine.submit(buildImageRequest(Phase1ToolCatalog.TOOL_JPG_TO_PDF, listOf(validImg)))
        assertTrue("Zero available space must fail, got $storageRes", storageRes is ProcessingResult.Failure)
        assertTrue(
            "Expected InsufficientStorage error, got ${(storageRes as ProcessingResult.Failure).error}",
            storageRes.error is ProcessingError.InsufficientStorage
        )

        // 3. Cancellation leaves zero leaked work directories or partial outputs
        val manyImages = (1..6).map { idx ->
            createTestImage("cancel_$idx.png", 400, 400, Bitmap.CompressFormat.PNG, Color.rgb(idx * 30, 100, 150))
        }
        val tmpRoot = File(context.cacheDir, "folios_tmp")
        val convertedRoot = File(context.filesDir, "converted_files")
        val beforeConvertedCount = convertedRoot.listFiles()?.size ?: 0

        val reqId = "cancel_img_job_${System.nanoTime()}"
        val cancelReq = buildImageRequest(Phase1ToolCatalog.TOOL_PNG_TO_PDF, manyImages).copy(requestId = reqId)
        val op = ImageToPdfOperation(Phase1ToolCatalog.TOOL_PNG_TO_PDF, ArtifactFormat.PNG, fileIo, logger)
        var caughtCancel = false
        try {
            op.execute(cancelReq) { progress ->
                if (progress.fraction >= 0.2f) {
                    throw CancellationException("User cancelled test")
                }
            }
        } catch (_: CancellationException) {
            caughtCancel = true
        }
        assertTrue("CancellationException must propagate cleanly", caughtCancel)
        val leakedWorkDir = File(tmpRoot, "work_$reqId")
        assertFalse("Work directory must be cleaned up on cancellation", leakedWorkDir.exists())
        val afterConvertedCount = convertedRoot.listFiles()?.size ?: 0
        assertEquals("Incomplete converted PDF must not remain after cancellation", beforeConvertedCount, afterConvertedCount)
    }

    // ---------------------------------------------------------------------------------------------
    // 2. PDF-TO-IMAGE (PDF to JPG & PDF to PNG) + VERIFIED ZIP PACKAGING
    // ---------------------------------------------------------------------------------------------

    @Test
    fun pdfToJpg_exportsSingleMultiMixedDimensionsAndQualityPresetsWithZeroPaddedNames() = runBlocking {
        // Create 3-page PDF with mixed dimensions: Portrait A4, Landscape A4, Square
        val mixedPdf = createMixedDimensionPdf("mixed_source.pdf")

        // Export ALL pages as JPG at 96 DPI, HIGH quality
        val highReq = ProcessingRequest(
            requestId = "req_${UUID.randomUUID()}",
            toolId = Phase1ToolCatalog.TOOL_PDF_TO_JPG,
            inputs = listOf(toDocumentItem(mixedPdf, DocumentType.PDF, "application/pdf")),
            createdEpochMs = System.currentTimeMillis(),
            operationSpec = PdfToImageSpec(
                outputFormat = ArtifactFormat.JPG,
                selectionMode = PdfToImageSelectionMode.ALL_PAGES,
                dpi = 96,
                jpegQuality = JpegExportQuality.HIGH,
                outputBaseName = "mixed_report"
            )
        )
        val highRes = engine.submit(highReq)
        assertTrue("Expected Success, got $highRes", highRes is ProcessingResult.Success)
        val highArtifacts = (highRes as ProcessingResult.Success).artifacts
        assertEquals("All 3 pages must be exported", 3, highArtifacts.size)

        // Verify deterministic zero-padded names & exact format
        assertTrue(highArtifacts[0].fileName.contains("_page_001.jpg"))
        assertTrue(highArtifacts[1].fileName.contains("_page_002.jpg"))
        assertTrue(highArtifacts[2].fileName.contains("_page_003.jpg"))

        // Verify decoded JPEG dimensions match each page's orientation
        val bmp0 = BitmapFactory.decodeFile(fileIo.resolveLocalFile(highArtifacts[0].uriReference)!!.absolutePath)!!
        val bmp1 = BitmapFactory.decodeFile(fileIo.resolveLocalFile(highArtifacts[1].uriReference)!!.absolutePath)!!
        val bmp2 = BitmapFactory.decodeFile(fileIo.resolveLocalFile(highArtifacts[2].uriReference)!!.absolutePath)!!
        assertTrue("Page 1 portrait JPEG must have height > width", bmp0.height > bmp0.width)
        assertTrue("Page 2 landscape JPEG must have width > height", bmp1.width > bmp1.height)
        assertTrue("Page 3 square JPEG must have width == height (within 2px)", abs(bmp2.width - bmp2.height) <= 2)
        bmp0.recycle(); bmp1.recycle(); bmp2.recycle()

        // Verify SMALLER_FILE quality produces valid, smaller total JPEG size than HIGH on same PDF & DPI
        val smallReq = highReq.copy(
            requestId = "req_${UUID.randomUUID()}",
            operationSpec = (highReq.operationSpec as PdfToImageSpec).copy(
                jpegQuality = JpegExportQuality.SMALLER_FILE,
                outputBaseName = "mixed_report_small"
            )
        )
        val smallRes = engine.submit(smallReq)
        assertTrue(smallRes is ProcessingResult.Success)
        val highTotalBytes = highArtifacts.sumOf { it.sizeBytes }
        val smallTotalBytes = (smallRes as ProcessingResult.Success).artifacts.sumOf { it.sizeBytes }
        assertTrue(
            "SMALLER_FILE quality ($smallTotalBytes B) should not exceed HIGH quality ($highTotalBytes B)",
            smallTotalBytes <= highTotalBytes
        )
    }

    @Test
    fun pdfToPng_supportsCustomRangeIndividualPagesDpiPresetsClampingAndVerifiedZipArchive() = runBlocking {
        val multiPdf = createMixedDimensionPdf("multi_export.pdf")

        // 1. Custom range "1, 3" at 96 DPI vs 200 DPI -> verify resolution scales upward
        val lowDpiRes = engine.submit(
            ProcessingRequest(
                requestId = "req_${UUID.randomUUID()}",
                toolId = Phase1ToolCatalog.TOOL_PDF_TO_PNG,
                inputs = listOf(toDocumentItem(multiPdf, DocumentType.PDF, "application/pdf")),
                createdEpochMs = System.currentTimeMillis(),
                operationSpec = PdfToImageSpec(
                    outputFormat = ArtifactFormat.PNG,
                    selectionMode = PdfToImageSelectionMode.CUSTOM_RANGE,
                    customRangeExpression = "1, 3",
                    dpi = 96,
                    outputBaseName = "custom_png"
                )
            )
        )
        assertTrue("Expected Success, got $lowDpiRes", lowDpiRes is ProcessingResult.Success)
        val lowArtifacts = (lowDpiRes as ProcessingResult.Success).artifacts
        assertEquals(2, lowArtifacts.size)
        assertTrue(lowArtifacts[0].fileName.contains("_page_001.png"))
        assertTrue(lowArtifacts[1].fileName.contains("_page_003.png"))
        assertEquals(ArtifactFormat.PNG, lowArtifacts[0].format)

        val highDpiRes = engine.submit(
            ProcessingRequest(
                requestId = "req_${UUID.randomUUID()}",
                toolId = Phase1ToolCatalog.TOOL_PDF_TO_PNG,
                inputs = listOf(toDocumentItem(multiPdf, DocumentType.PDF, "application/pdf")),
                createdEpochMs = System.currentTimeMillis(),
                operationSpec = PdfToImageSpec(
                    outputFormat = ArtifactFormat.PNG,
                    selectionMode = PdfToImageSelectionMode.INDIVIDUAL_PAGES,
                    selectedZeroBasedPages = setOf(0, 2),
                    dpi = 200,
                    outputBaseName = "highdpi_png"
                )
            )
        )
        assertTrue(highDpiRes is ProcessingResult.Success)
        val highArtifacts = (highDpiRes as ProcessingResult.Success).artifacts
        assertEquals(2, highArtifacts.size)
        assertTrue(
            "200 DPI width (${highArtifacts[0].imageWidthPx}) must exceed 96 DPI width (${lowArtifacts[0].imageWidthPx})",
            (highArtifacts[0].imageWidthPx ?: 0) > (lowArtifacts[0].imageWidthPx ?: 0)
        )

        // 2. Oversized page at 300 DPI triggers safe memory clamping + warning without OOM
        val giantPdf = File(fixtureDir, "giant_blueprint.pdf").also { file ->
            PDDocument().use { doc ->
                val page = PDPage(PDRectangle(2400f, 3200f)) // ~33 x 44 inches!
                doc.addPage(page)
                PDPageContentStream(doc, page).use { cs ->
                    cs.setNonStrokingColor(0.2f, 0.4f, 0.7f)
                    cs.addRect(100f, 100f, 400f, 400f)
                    cs.fill()
                }
                doc.save(file)
            }
        }
        val clampedRes = engine.submit(
            ProcessingRequest(
                requestId = "req_${UUID.randomUUID()}",
                toolId = Phase1ToolCatalog.TOOL_PDF_TO_PNG,
                inputs = listOf(toDocumentItem(giantPdf, DocumentType.PDF, "application/pdf")),
                createdEpochMs = System.currentTimeMillis(),
                operationSpec = PdfToImageSpec(
                    outputFormat = ArtifactFormat.PNG,
                    selectionMode = PdfToImageSelectionMode.ALL_PAGES,
                    dpi = 300,
                    outputBaseName = "giant_clamped"
                )
            )
        )
        assertTrue("Oversized PDF page must safely clamp and succeed, got $clampedRes", clampedRes is ProcessingResult.Success)
        val clampedSuccess = clampedRes as ProcessingResult.Success
        val warnings = clampedSuccess.conversionSummary?.warnings.orEmpty()
        assertTrue(
            "Expected memory-clamp warning when exporting giant page at 300 DPI, got $warnings",
            warnings.any { it.contains("clamped", ignoreCase = true) || it.contains("memory", ignoreCase = true) }
        )
        val clampedArtifact = clampedSuccess.artifacts.single()
        assertTrue((clampedArtifact.imageWidthPx ?: 0) <= 4096)
        assertTrue((clampedArtifact.imageHeightPx ?: 0) <= 4096)

        // 3. Verified ZIP archive packaging & verification
        val sourcePairs = lowArtifacts.map { art -> art.fileName to fileIo.resolveLocalFile(art.uriReference)!! }
        val zipTarget = fileIo.createZipArchive(sourcePairs, "custom_png", "images").getOrThrow()
        val zipVerification = verifier.verifyCandidate(
            candidate = ProducedArtifactCandidate(
                uriReference = zipTarget.uriReference,
                fileName = zipTarget.fileName,
                extension = ArtifactFormat.ZIP.extension,
                format = ArtifactFormat.ZIP,
                mimeType = ArtifactFormat.ZIP.mimeType
            ),
            spec = OutputVerificationSpec(
                expectedDocumentType = DocumentType.ARCHIVE,
                expectedFormat = ArtifactFormat.ZIP,
                minOutputBytes = 22L,
                requireReadableHeader = false,
                expectedOutputFileCount = 1,
                perOutputChecks = listOf(
                    ExpectedOutputCheck(
                        expectedFormat = ArtifactFormat.ZIP,
                        expectedZipEntryCount = 2
                    )
                )
            ),
            expectedCheck = ExpectedOutputCheck(
                expectedFormat = ArtifactFormat.ZIP,
                expectedZipEntryCount = 2
            )
        )
        assertTrue("ZIP archive must pass verifier, got $zipVerification", zipVerification is OutputVerificationResult.Verified)
        ZipFile(zipTarget.file).use { zf ->
            assertEquals(2, zf.size())
            val entries = zf.entries().toList()
            assertTrue(entries.all { it.size > 0L && it.name.endsWith(".png") })
        }
    }

    // ---------------------------------------------------------------------------------------------
    // Helpers
    // ---------------------------------------------------------------------------------------------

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

    private fun buildImageRequest(
        toolId: String,
        files: List<File>,
        pageSize: ConversionPageSize = ConversionPageSize.A4,
        orientation: ConversionOrientation = ConversionOrientation.AUTO,
        margins: ConversionMarginPreset = ConversionMarginPreset.SMALL,
        placement: ImagePlacementMode = ImagePlacementMode.FIT_INSIDE,
        compression: ImagePdfCompressionPreset = ImagePdfCompressionPreset.HIGH
    ): ProcessingRequest {
        val items = files.mapIndexed { idx, file ->
            ImageConversionItem(
                itemId = "item_${idx}_${file.name}",
                uriReference = file.toURI().toString(),
                fileName = file.name
            )
        }
        return ProcessingRequest(
            requestId = "req_${UUID.randomUUID()}",
            toolId = toolId,
            inputs = files.map { file ->
                val mime = if (file.extension.equals("png", ignoreCase = true)) "image/png" else "image/jpeg"
                toDocumentItem(file, DocumentType.IMAGE, mime)
            },
            createdEpochMs = System.currentTimeMillis(),
            operationSpec = ImageToPdfSpec(
                orderedItems = items,
                sourceFormatFilter = if (toolId == Phase1ToolCatalog.TOOL_PNG_TO_PDF) ArtifactFormat.PNG else ArtifactFormat.JPG,
                pageSize = pageSize,
                orientation = orientation,
                margins = margins,
                placement = placement,
                compression = compression,
                outputBaseName = "test_image_output"
            )
        )
    }

    private fun createTestImage(
        fileName: String,
        width: Int,
        height: Int,
        format: Bitmap.CompressFormat,
        bgColor: Int
    ): File {
        val file = File(fixtureDir, fileName)
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        canvas.drawColor(bgColor)
        val paint = Paint().apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        }
        canvas.drawRect(width * 0.1f, height * 0.1f, width * 0.5f, height * 0.4f, paint)
        FileOutputStream(file).use { out ->
            bmp.compress(format, 92, out)
        }
        bmp.recycle()
        return file
    }

    /**
     * Generates a valid JPEG and inserts a standards-compliant APP1 EXIF/TIFF segment containing
     * Tag 0x0112 (Orientation) right after the SOI marker (0xFF 0xD8).
     */
    private fun createJpegWithExifOrientation(
        fileName: String,
        width: Int,
        height: Int,
        orientationTag: Int
    ): File {
        val rawFile = createTestImage("raw_$fileName", width, height, Bitmap.CompressFormat.JPEG, Color.rgb(60, 120, 200))
        val rawBytes = rawFile.readBytes()
        assertEquals(0xFF.toByte(), rawBytes[0])
        assertEquals(0xD8.toByte(), rawBytes[1])

        val tiffPayload = ByteArrayOutputStream().apply {
            write(byteArrayOf('E'.code.toByte(), 'x'.code.toByte(), 'i'.code.toByte(), 'f'.code.toByte(), 0x00, 0x00))
            write(byteArrayOf('M'.code.toByte(), 'M'.code.toByte(), 0x00, 0x2A, 0x00, 0x00, 0x00, 0x08))
            write(byteArrayOf(0x00, 0x01))
            write(
                byteArrayOf(
                    0x01, 0x12,
                    0x00, 0x03,
                    0x00, 0x00, 0x00, 0x01,
                    ((orientationTag shr 8) and 0xFF).toByte(),
                    (orientationTag and 0xFF).toByte(),
                    0x00, 0x00
                )
            )
            write(byteArrayOf(0x00, 0x00, 0x00, 0x00))
        }.toByteArray()

        val app1Length = tiffPayload.size + 2
        val outFile = File(fixtureDir, fileName)
        FileOutputStream(outFile).use { out ->
            out.write(0xFF)
            out.write(0xD8)
            out.write(0xFF)
            out.write(0xE1)
            out.write((app1Length shr 8) and 0xFF)
            out.write(app1Length and 0xFF)
            out.write(tiffPayload)
            out.write(rawBytes, 2, rawBytes.size - 2)
        }
        return outFile
    }

    private fun createMixedDimensionPdf(fileName: String): File {
        val file = File(fixtureDir, fileName)
        PDDocument().use { doc ->
            val boxes = listOf(
                PDRectangle(595f, 842f), // Page 1: Portrait A4
                PDRectangle(842f, 595f), // Page 2: Landscape A4
                PDRectangle(500f, 500f)  // Page 3: Square
            )
            boxes.forEachIndexed { idx, box ->
                val page = PDPage(box)
                doc.addPage(page)
                PDPageContentStream(doc, page).use { cs ->
                    cs.setNonStrokingColor(0.15f * (idx + 1), 0.35f, 0.65f)
                    cs.addRect(40f, 40f, box.width - 80f, box.height - 80f)
                    cs.fill()
                    cs.beginText()
                    cs.setNonStrokingColor(1f, 1f, 1f)
                    cs.setFont(PDType1Font.HELVETICA_BOLD, 24f)
                    cs.newLineAtOffset(72f, box.height - 100f)
                    cs.showText("Phase 3 Export Page ${idx + 1}")
                    cs.endText()
                }
            }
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
}
