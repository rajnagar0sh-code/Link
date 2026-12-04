package com.example.foliodesk

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.foliodesk.core.shared.domain.model.DocumentItem
import com.example.foliodesk.core.shared.domain.model.DocumentMetadata
import com.example.foliodesk.core.shared.domain.model.DocumentSource
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.registry.DefaultToolRegistry
import com.example.foliodesk.core.shared.domain.registry.Phase1ToolCatalog
import com.example.foliodesk.core.shared.processing.CompressionLevel
import com.example.foliodesk.core.shared.processing.DefaultProcessingEngine
import com.example.foliodesk.core.shared.processing.OrganizePageAction
import com.example.foliodesk.core.shared.processing.PageRange
import com.example.foliodesk.core.shared.processing.PdfOperationSpec
import com.example.foliodesk.core.shared.processing.ProcessingError
import com.example.foliodesk.core.shared.processing.ProcessingJob
import com.example.foliodesk.core.shared.processing.ProcessingRequest
import com.example.foliodesk.core.shared.processing.ProcessingResult
import com.example.foliodesk.core.shared.processing.ProcessingState
import com.example.foliodesk.core.shared.processing.RotationAngle
import com.example.foliodesk.core.shared.processing.SplitMode
import com.example.foliodesk.core.shared.processing.UnconfiguredCloudProcessingProvider
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.example.foliodesk.core.shared.repository.ProcessingJobRepository
import com.example.foliodesk.platform.android.processing.AndroidPdfFileIo
import com.example.foliodesk.platform.android.processing.PdfBoxLocalProcessingProvider
import com.example.foliodesk.platform.android.processing.PdfBoxOutputVerifier
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.encryption.AccessPermission
import com.tom_roush.pdfbox.pdmodel.encryption.StandardProtectionPolicy
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

/**
 * End-to-end real PDF engine test suite exercising PDFBox-Android, AndroidPdfFileIo,
 * PdfBoxOutputVerifier, and DefaultProcessingEngine across all 7 Phase 2 operations and failure cases.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class PdfBoxEngineRobolectricTest {

    private lateinit var context: Context
    private lateinit var fixtureDir: File
    private lateinit var fileIo: AndroidPdfFileIo
    private lateinit var jobRepo: InMemoryJobRepo
    private lateinit var engine: DefaultProcessingEngine

    private val silentLogger = object : DiagnosticLogger {
        override fun info(tag: String, message: String) = Unit
        override fun warn(tag: String, message: String) = Unit
        override fun error(tag: String, message: String) = Unit
    }

    private class InMemoryJobRepo : ProcessingJobRepository {
        val history = mutableListOf<ProcessingState>()
        private val map = LinkedHashMap<String, ProcessingJob>()
        private val flow = MutableStateFlow<List<ProcessingJob>>(emptyList())

        override fun observeJobs(): Flow<List<ProcessingJob>> = flow.asStateFlow()
        override suspend fun getJob(jobId: String): ProcessingJob? = map[jobId]
        override suspend fun upsertJob(job: ProcessingJob) {
            history.add(job.state)
            map[job.jobId] = job
            flow.value = map.values.toList()
        }

        override suspend fun clearTerminalJobs() {
            map.entries.removeIf { it.value.state.isTerminal }
            flow.value = map.values.toList()
        }
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)
        fixtureDir = File(context.cacheDir, "pdf_test_fixtures_${System.nanoTime()}").apply { mkdirs() }
        fileIo = AndroidPdfFileIo(context, silentLogger)
        jobRepo = InMemoryJobRepo()
        engine = DefaultProcessingEngine(
            toolRegistry = DefaultToolRegistry(),
            localProvider = PdfBoxLocalProcessingProvider(fileIo, silentLogger),
            cloudProvider = UnconfiguredCloudProcessingProvider(),
            outputVerifier = PdfBoxOutputVerifier(fileIo),
            jobRepository = jobRepo,
            logger = silentLogger
        )
    }

    @After
    fun tearDown() {
        fixtureDir.deleteRecursively()
        File(context.filesDir, "processed_pdfs").deleteRecursively()
    }

    private fun createLabeledPdf(
        name: String,
        pageSpecs: List<Triple<String, PDRectangle, Int>>
    ): File {
        val file = File(fixtureDir, name)
        PDDocument().use { doc ->
            for ((label, rect, rotation) in pageSpecs) {
                val page = PDPage(rect)
                page.rotation = rotation
                doc.addPage(page)
                PDPageContentStream(doc, page).use { cs ->
                    cs.beginText()
                    cs.setFont(PDType1Font.HELVETICA, 14f)
                    cs.newLineAtOffset(48f, 100f)
                    cs.showText(label)
                    cs.endText()
                }
            }
            doc.save(file)
        }
        return file
    }

    private fun createImageHeavyPdf(name: String, width: Int = 1200, height: Int = 1200): File {
        val file = File(fixtureDir, name)
        // Use opaque RGB_565 with photographic-style textured pixels (no synthetic ARGB alpha softMask)
        val bmp = Bitmap.createBitmap(width, height, Bitmap.Config.RGB_565)
        val pixels = IntArray(width * height)
        var seed = 123456789
        for (y in 0 until height) {
            for (x in 0 until width) {
                seed = seed * 1664525 + 1013904223
                val noise = (seed ushr 24) and 0x3F
                val r = ((x * 255) / width + noise).coerceAtMost(255)
                val g = ((y * 255) / height + (noise / 2)).coerceAtMost(255)
                val b = (((x + y) * 127) / width + noise).coerceAtMost(255)
                pixels[y * width + x] = Color.rgb(r, g, b)
            }
        }
        bmp.setPixels(pixels, 0, width, 0, 0, width, height)

        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.A4)
            doc.addPage(page)
            val img = LosslessFactory.createFromImage(doc, bmp)
            PDPageContentStream(doc, page).use { cs ->
                cs.drawImage(img, 20f, 20f, 550f, 550f)
            }
            doc.save(file)
        }
        bmp.recycle()
        return file
    }

    private fun createPasswordProtectedPdf(name: String): File {
        val file = File(fixtureDir, name)
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.A4)
            doc.addPage(page)
            val policy = StandardProtectionPolicy("owner123", "user123", AccessPermission())
            policy.encryptionKeyLength = 128
            doc.protect(policy)
            doc.save(file)
        }
        return file
    }

    private fun docItemFor(file: File): DocumentItem = DocumentItem(
        id = file.name,
        uriReference = Uri.fromFile(file).toString(),
        metadata = DocumentMetadata(
            fileName = file.name,
            sizeBytes = file.length(),
            mimeType = "application/pdf",
            type = DocumentType.PDF,
            lastModifiedEpochMs = file.lastModified()
        ),
        source = DocumentSource.LOCAL_SAF
    )

    private fun extractPageTexts(uriReference: String): List<String> {
        val file = fileIo.resolveLocalFile(uriReference)
        assertNotNull("Expected output file to exist on disk", file)
        return PDDocument.load(file!!).use { doc ->
            val stripper = PDFTextStripper()
            (1..doc.numberOfPages).map { p ->
                stripper.startPage = p
                stripper.endPage = p
                stripper.getText(doc).replace(Regex("\\s+"), "")
            }
        }
    }

    @Test
    fun `MERGE_PDF combines multiple PDFs in chosen order preserving mixed sizes and rotations`() = runTest {
        val pdfA = createLabeledPdf(
            "a.pdf",
            listOf(
                Triple("DOC_A_P1", PDRectangle.LETTER, 0),
                Triple("DOC_A_P2", PDRectangle.A4, 90)
            )
        )
        val pdfB = createLabeledPdf(
            "b.pdf",
            listOf(Triple("DOC_B_P1", PDRectangle(400f, 600f), 180))
        )
        val origBytesA = pdfA.readBytes()
        val origBytesB = pdfB.readBytes()

        val itemA = docItemFor(pdfA)
        val itemB = docItemFor(pdfB)

        // Merge in B -> A order explicitly
        val result = engine.submit(
            ProcessingRequest(
                requestId = "test-merge-1",
                toolId = Phase1ToolCatalog.TOOL_MERGE_PDF,
                inputs = listOf(itemA, itemB),
                createdEpochMs = 1L,
                operationSpec = PdfOperationSpec.MergeSpec(
                    orderedInputUris = listOf(itemB.uriReference, itemA.uriReference),
                    outputBaseName = "merged_ba"
                )
            )
        )

        assertTrue("Expected Success, got $result", result is ProcessingResult.Success)
        val success = result as ProcessingResult.Success
        assertEquals(3, success.verifiedPageCount)
        assertEquals(1, success.artifacts.size)
        assertEquals(listOf(180, 0, 90), success.artifacts.first().pageRotations)
        assertEquals(listOf("DOC_B_P1", "DOC_A_P1", "DOC_A_P2"), extractPageTexts(success.artifacts.first().uriReference))

        // Original files must remain completely untouched
        assertArrayEquals(origBytesA, pdfA.readBytes())
        assertArrayEquals(origBytesB, pdfB.readBytes())
    }

    @Test
    fun `MERGE_PDF rejects invalid input and identifies offending document name`() = runTest {
        val valid = createLabeledPdf("good.pdf", listOf(Triple("GOOD", PDRectangle.A4, 0)))
        val corrupt = File(fixtureDir, "broken_report.pdf").apply { writeText("NOT_PDF_CORRUPTED") }

        val result = engine.submit(
            ProcessingRequest(
                requestId = "test-merge-corrupt",
                toolId = Phase1ToolCatalog.TOOL_MERGE_PDF,
                inputs = listOf(docItemFor(valid), docItemFor(corrupt)),
                createdEpochMs = 1L,
                operationSpec = PdfOperationSpec.MergeSpec(
                    orderedInputUris = listOf(Uri.fromFile(valid).toString(), Uri.fromFile(corrupt).toString())
                )
            )
        )

        assertTrue(result is ProcessingResult.Failure)
        val failure = result as ProcessingResult.Failure
        assertTrue(failure.error is ProcessingError.InvalidPdf)
        assertTrue(failure.error.userMessage.contains("broken_report.pdf"))
    }

    @Test
    fun `SPLIT_PDF supports individual pages, custom ranges, and split positions`() = runTest {
        val src = createLabeledPdf(
            "four_pages.pdf",
            listOf(
                Triple("P1", PDRectangle.A4, 0),
                Triple("P2", PDRectangle.A4, 0),
                Triple("P3", PDRectangle.A4, 0),
                Triple("P4", PDRectangle.A4, 0)
            )
        )
        val item = docItemFor(src)

        // 1. Individual pages -> 4 files of 1 page each
        val individual = engine.submit(
            ProcessingRequest(
                requestId = "test-split-ind",
                toolId = Phase1ToolCatalog.TOOL_SPLIT_PDF,
                inputs = listOf(item),
                createdEpochMs = 1L,
                operationSpec = PdfOperationSpec.SplitSpec(SplitMode.IndividualPages)
            )
        ) as ProcessingResult.Success
        assertEquals(4, individual.artifacts.size)
        assertEquals(listOf("P1"), extractPageTexts(individual.artifacts[0].uriReference))
        assertEquals(listOf("P4"), extractPageTexts(individual.artifacts[3].uriReference))

        // 2. Custom ranges (1-2, 4-4) -> 2 files
        val ranged = engine.submit(
            ProcessingRequest(
                requestId = "test-split-ranges",
                toolId = Phase1ToolCatalog.TOOL_SPLIT_PDF,
                inputs = listOf(item),
                createdEpochMs = 1L,
                operationSpec = PdfOperationSpec.SplitSpec(
                    SplitMode.CustomRanges(listOf(PageRange(1, 2), PageRange(4, 4)))
                )
            )
        ) as ProcessingResult.Success
        assertEquals(2, ranged.artifacts.size)
        assertEquals(listOf("P1", "P2"), extractPageTexts(ranged.artifacts[0].uriReference))
        assertEquals(listOf("P4"), extractPageTexts(ranged.artifacts[1].uriReference))

        // 3. Split at position after page 1 and page 3 -> [1], [2,3], [4]
        val byPos = engine.submit(
            ProcessingRequest(
                requestId = "test-split-pos",
                toolId = Phase1ToolCatalog.TOOL_SPLIT_PDF,
                inputs = listOf(item),
                createdEpochMs = 1L,
                operationSpec = PdfOperationSpec.SplitSpec(SplitMode.AtPositions(setOf(1, 3)))
            )
        ) as ProcessingResult.Success
        assertEquals(3, byPos.artifacts.size)
        assertEquals(listOf("P1"), extractPageTexts(byPos.artifacts[0].uriReference))
        assertEquals(listOf("P2", "P3"), extractPageTexts(byPos.artifacts[1].uriReference))
        assertEquals(listOf("P4"), extractPageTexts(byPos.artifacts[2].uriReference))
    }

    @Test
    fun `REMOVE_PAGES drops selected pages, preserves remaining order, and blocks removing all pages`() = runTest {
        val src = createLabeledPdf(
            "remove_src.pdf",
            listOf(
                Triple("KEEP_1", PDRectangle.A4, 0),
                Triple("DROP_2", PDRectangle.A4, 0),
                Triple("KEEP_3", PDRectangle.LETTER, 0),
                Triple("DROP_4", PDRectangle.A4, 0)
            )
        )
        val origBytes = src.readBytes()
        val item = docItemFor(src)

        val success = engine.submit(
            ProcessingRequest(
                requestId = "test-remove-ok",
                toolId = Phase1ToolCatalog.TOOL_REMOVE_PAGES,
                inputs = listOf(item),
                createdEpochMs = 1L,
                operationSpec = PdfOperationSpec.RemovePagesSpec(setOf(1, 3))
            )
        ) as ProcessingResult.Success

        assertEquals(2, success.verifiedPageCount)
        assertEquals(listOf("KEEP_1", "KEEP_3"), extractPageTexts(success.artifacts.first().uriReference))
        assertArrayEquals(origBytes, src.readBytes())

        // Attempting to remove all 4 pages must fail cleanly
        val failAll = engine.submit(
            ProcessingRequest(
                requestId = "test-remove-all",
                toolId = Phase1ToolCatalog.TOOL_REMOVE_PAGES,
                inputs = listOf(item),
                createdEpochMs = 1L,
                operationSpec = PdfOperationSpec.RemovePagesSpec(setOf(0, 1, 2, 3))
            )
        )
        assertTrue(failAll is ProcessingResult.Failure)
        assertTrue((failAll as ProcessingResult.Failure).error is ProcessingError.InvalidPageRange)
    }

    @Test
    fun `EXTRACT_PAGES extracts non-contiguous pages in exact chosen order`() = runTest {
        val src = createLabeledPdf(
            "extract_src.pdf",
            listOf(
                Triple("ONE", PDRectangle.A4, 0),
                Triple("TWO", PDRectangle.A4, 0),
                Triple("THREE", PDRectangle.A4, 0),
                Triple("FOUR", PDRectangle.A4, 0)
            )
        )
        val result = engine.submit(
            ProcessingRequest(
                requestId = "test-extract-order",
                toolId = Phase1ToolCatalog.TOOL_EXTRACT_PAGES,
                inputs = listOf(docItemFor(src)),
                createdEpochMs = 1L,
                operationSpec = PdfOperationSpec.ExtractPagesSpec(listOf(3, 0, 2))
            )
        ) as ProcessingResult.Success

        assertEquals(3, result.verifiedPageCount)
        assertEquals(listOf("FOUR", "ONE", "THREE"), extractPageTexts(result.artifacts.first().uriReference))
    }

    @Test
    fun `ORGANIZE_PDF reorders, rotates, and deletes pages in one verified pass`() = runTest {
        val src = createLabeledPdf(
            "org_src.pdf",
            listOf(
                Triple("ALPHA", PDRectangle.A4, 0),
                Triple("BETA", PDRectangle.A4, 90),
                Triple("GAMMA", PDRectangle.LETTER, 0)
            )
        )

        // Move GAMMA first with +90 deg, keep BETA second with +90 deg (90+90=180), delete ALPHA
        val result = engine.submit(
            ProcessingRequest(
                requestId = "test-organize",
                toolId = Phase1ToolCatalog.TOOL_ORGANIZE_PAGES,
                inputs = listOf(docItemFor(src)),
                createdEpochMs = 1L,
                operationSpec = PdfOperationSpec.OrganizePagesSpec(
                    finalPages = listOf(
                        OrganizePageAction(sourcePageIndex = 2, additionalRotationDegrees = 90),
                        OrganizePageAction(sourcePageIndex = 1, additionalRotationDegrees = 90)
                    )
                )
            )
        ) as ProcessingResult.Success

        assertEquals(2, result.verifiedPageCount)
        assertEquals(listOf(90, 180), result.artifacts.first().pageRotations)
        assertEquals(listOf("GAMMA", "BETA"), extractPageTexts(result.artifacts.first().uriReference))
    }

    @Test
    fun `ROTATE_PDF rotates selected pages respecting existing rotation metadata without double applying`() = runTest {
        val src = createLabeledPdf(
            "rot_src.pdf",
            listOf(
                Triple("P1_ROT0", PDRectangle.A4, 0),
                Triple("P2_ROT90", PDRectangle.A4, 90),
                Triple("P3_ROT270", PDRectangle.A4, 270)
            )
        )

        // Rotate pages 1 & 2 (0-based indices 1, 2) by 180° -> expected rotations: [0, 270, 90]
        val result = engine.submit(
            ProcessingRequest(
                requestId = "test-rotate-selected",
                toolId = Phase1ToolCatalog.TOOL_ROTATE_PDF,
                inputs = listOf(docItemFor(src)),
                createdEpochMs = 1L,
                operationSpec = PdfOperationSpec.RotatePdfSpec(
                    angle = RotationAngle.DEG_180,
                    targetZeroBasedPages = setOf(1, 2),
                    applyToAllPages = false
                )
            )
        ) as ProcessingResult.Success

        assertEquals(3, result.verifiedPageCount)
        assertEquals(listOf(0, 270, 90), result.artifacts.first().pageRotations)
    }

    @Test
    fun `COMPRESS_PDF shrinks uncompressed image-heavy PDF and honestly reports already-tiny text PDF`() = runTest {
        // 1. Scanned / image-heavy uncompressed PDF -> should actually shrink substantially
        val heavyPdf = createImageHeavyPdf("heavy_scan.pdf", width = 1400, height = 1400)
        val heavyResult = engine.submit(
            ProcessingRequest(
                requestId = "test-compress-heavy",
                toolId = Phase1ToolCatalog.TOOL_COMPRESS_PDF,
                inputs = listOf(docItemFor(heavyPdf)),
                createdEpochMs = 1L,
                operationSpec = PdfOperationSpec.CompressPdfSpec(CompressionLevel.MAXIMUM)
            )
        ) as ProcessingResult.Success

        val heavySummary = heavyResult.compressionSummary!!
        assertEquals(heavyPdf.length(), heavySummary.originalBytes)
        assertEquals(heavyResult.verifiedBytes, heavySummary.compressedBytes)
        assertTrue("Expected image inspection >= 1", heavySummary.imagesInspected >= 1)
        assertTrue(
            "Expected image-heavy PDF (${heavySummary.originalBytes}B) to shrink, got ${heavySummary.compressedBytes}B",
            heavySummary.compressedBytes < heavySummary.originalBytes
        )
        assertFalse(heavySummary.sizeIncreased)

        // 2. Tiny already-minimal text PDF -> must still verify and report honest exact sizes without fake savings
        val tinyPdf = createLabeledPdf("tiny_text.pdf", listOf(Triple("SHORT", PDRectangle.A4, 0)))
        val tinyResult = engine.submit(
            ProcessingRequest(
                requestId = "test-compress-tiny",
                toolId = Phase1ToolCatalog.TOOL_COMPRESS_PDF,
                inputs = listOf(docItemFor(tinyPdf)),
                createdEpochMs = 1L,
                operationSpec = PdfOperationSpec.CompressPdfSpec(CompressionLevel.RECOMMENDED)
            )
        ) as ProcessingResult.Success

        val tinySummary = tinyResult.compressionSummary!!
        assertEquals(tinyPdf.length(), tinySummary.originalBytes)
        assertEquals(tinyResult.verifiedBytes, tinySummary.compressedBytes)
        assertEquals(listOf("SHORT"), extractPageTexts(tinyResult.artifacts.first().uriReference))
    }

    @Test
    fun `password-protected PDF is cleanly rejected with PasswordProtected error`() = runTest {
        val locked = createPasswordProtectedPdf("locked.pdf")
        val result = engine.submit(
            ProcessingRequest(
                requestId = "test-locked-pdf",
                toolId = Phase1ToolCatalog.TOOL_ROTATE_PDF,
                inputs = listOf(docItemFor(locked)),
                createdEpochMs = 1L,
                operationSpec = PdfOperationSpec.RotatePdfSpec(RotationAngle.DEG_90)
            )
        )

        assertTrue("Expected Failure, got $result", result is ProcessingResult.Failure)
        assertTrue((result as ProcessingResult.Failure).error is ProcessingError.PasswordProtected)
    }

    @Test
    fun `large 40-page PDF processes and verifies reliably`() = runTest {
        val pages = (1..40).map { i -> Triple("LARGE_PAGE_$i", PDRectangle.A4, 0) }
        val largePdf = createLabeledPdf("large_40.pdf", pages)

        val result = engine.submit(
            ProcessingRequest(
                requestId = "test-large-40",
                toolId = Phase1ToolCatalog.TOOL_REMOVE_PAGES,
                inputs = listOf(docItemFor(largePdf)),
                createdEpochMs = 1L,
                operationSpec = PdfOperationSpec.RemovePagesSpec((0 until 10).toSet())
            )
        ) as ProcessingResult.Success

        assertEquals(30, result.verifiedPageCount)
        val texts = extractPageTexts(result.artifacts.first().uriReference)
        assertEquals("LARGE_PAGE_11", texts.first())
        assertEquals("LARGE_PAGE_40", texts.last())
    }

    @Test
    fun `cancellation before execution transitions cleanly to CANCELLED`() = runTest {
        val src = createLabeledPdf("cancel_src.pdf", listOf(Triple("C1", PDRectangle.A4, 0)))
        engine.cancel("test-cancel-job")

        val result = engine.submit(
            ProcessingRequest(
                requestId = "test-cancel-job",
                toolId = Phase1ToolCatalog.TOOL_ROTATE_PDF,
                inputs = listOf(docItemFor(src)),
                createdEpochMs = 1L,
                operationSpec = PdfOperationSpec.RotatePdfSpec(RotationAngle.DEG_90)
            )
        )

        assertTrue(result is ProcessingResult.Failure)
        assertTrue((result as ProcessingResult.Failure).error is ProcessingError.Cancelled)
        assertEquals(ProcessingState.CANCELLED, jobRepo.getJob("test-cancel-job")?.state)
    }
}
