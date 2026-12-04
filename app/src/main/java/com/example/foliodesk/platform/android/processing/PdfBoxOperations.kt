package com.example.foliodesk.platform.android.processing

import android.graphics.Bitmap
import com.example.foliodesk.core.shared.domain.model.DocumentItem
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.model.ExecutionMode
import com.example.foliodesk.core.shared.domain.registry.Phase1ToolCatalog
import com.example.foliodesk.core.shared.domain.validation.DocumentValidator
import com.example.foliodesk.core.shared.processing.CompressionSummary
import com.example.foliodesk.core.shared.processing.ExpectedOutputCheck
import com.example.foliodesk.core.shared.processing.OperationSpecValidator
import com.example.foliodesk.core.shared.processing.OutputVerificationSpec
import com.example.foliodesk.core.shared.processing.PageDimensionsPts
import com.example.foliodesk.core.shared.processing.PdfOperation
import com.example.foliodesk.core.shared.processing.PdfOperationSpec
import com.example.foliodesk.core.shared.processing.ProcessingError
import com.example.foliodesk.core.shared.processing.ProcessingProgress
import com.example.foliodesk.core.shared.processing.ProcessingRequest
import com.example.foliodesk.core.shared.processing.ProducedArtifactCandidate
import com.example.foliodesk.core.shared.processing.RawOperationOutput
import com.example.foliodesk.core.shared.processing.SplitOutputPlanner
import com.example.foliodesk.core.shared.processing.SplitPlanResult
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.cos.COSStream
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.multipdf.PDFMergerUtility
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Shared safe loader utilities for PDFBox operations.
 */
internal object PdfBoxLoadHelper {
    fun loadVerifiedSourceDocument(
        file: File,
        displayNameForError: String
    ): Result<PDDocument> {
        val header = runCatching {
            FileInputStream(file).use { stream ->
                val buf = ByteArray(1024)
                val read = stream.read(buf)
                if (read <= 0) ByteArray(0) else buf.copyOf(read)
            }
        }.getOrDefault(ByteArray(0))

        if (!DocumentValidator.hasValidPdfHeader(header)) {
            return Result.failure(
                ProcessingException(
                    ProcessingError.InvalidPdf("'$displayNameForError' is not a valid PDF document.")
                )
            )
        }

        return try {
            val doc = PDDocument.load(file, MemoryUsageSetting.setupTempFileOnly())
            if (doc.numberOfPages <= 0) {
                runCatching { doc.close() }
                Result.failure(
                    ProcessingException(
                        ProcessingError.InvalidPdf("'$displayNameForError' contains zero readable pages.")
                    )
                )
            } else {
                Result.success(doc)
            }
        } catch (_: InvalidPasswordException) {
            Result.failure(
                ProcessingException(
                    ProcessingError.PasswordProtected("'$displayNameForError' is password-protected and cannot be opened.")
                )
            )
        } catch (_: IOException) {
            Result.failure(
                ProcessingException(
                    ProcessingError.CorruptedPdf("'$displayNameForError' appears corrupted or structurally invalid.")
                )
            )
        } catch (t: Throwable) {
            Result.failure(
                ProcessingException(
                    ProcessingError.UnsupportedFeature("'$displayNameForError' could not be loaded: ${t.message ?: t::class.simpleName}")
                )
            )
        }
    }

    fun pageDimensions(page: PDPage): PageDimensionsPts {
        val box = page.cropBox ?: page.mediaBox
        return PageDimensionsPts(
            widthPts = box.width.roundToInt(),
            heightPts = box.height.roundToInt()
        )
    }

    fun mapThrowable(t: Throwable, fallbackMessage: String): ProcessingError {
        if (t is ProcessingException) return t.processingError
        if (t is InvalidPasswordException) return ProcessingError.PasswordProtected()
        if (t is SecurityException) return ProcessingError.FileAccessDenied()
        if (t is IOException && (t.message?.contains("ENOSPC", true) == true || t.message?.contains("No space", true) == true)) {
            return ProcessingError.InsufficientStorage()
        }
        return ProcessingError.ExecutionFailure("$fallbackMessage (${t.message ?: t::class.simpleName})")
    }

    fun copyPagePreservingGeometry(sourcePage: PDPage, targetDoc: PDDocument, targetRotationDegrees: Int): PDPage {
        val imported = targetDoc.importPage(sourcePage)
        imported.mediaBox = sourcePage.mediaBox
        if (sourcePage.cropBox != null) {
            imported.cropBox = sourcePage.cropBox
        }
        imported.rotation = AndroidPdfFileIo.normalizeRotation(targetRotationDegrees)
        return imported
    }
}

/**
 * 1. MERGE_PDF — Combines >= 2 PDFs in selected order, preserving content & page orientations.
 */
class MergePdfOperation(
    private val fileIo: PdfFileIo,
    private val logger: DiagnosticLogger
) : PdfOperation {
    override val toolId: String = Phase1ToolCatalog.TOOL_MERGE_PDF
    override val supportedExecutionModes: Set<ExecutionMode> = setOf(ExecutionMode.LOCAL)

    override suspend fun execute(
        request: ProcessingRequest,
        onProgress: suspend (ProcessingProgress) -> Unit
    ): RawOperationOutput = withContext(Dispatchers.IO) {
        fileIo.ensureInitialized()
        val spec = request.operationSpec as? PdfOperationSpec.MergeSpec
            ?: PdfOperationSpec.MergeSpec(orderedInputUris = request.inputs.map { it.uriReference })

        if (request.inputs.size < 2) {
            return@withContext RawOperationOutput.Failed(
                ProcessingError.EmptySelection("Select at least two PDF documents to merge.")
            )
        }

        val inputByUri = request.inputs.associateBy { it.uriReference }
        val orderedInputs: List<DocumentItem> = spec.orderedInputUris
            .mapNotNull { inputByUri[it] }
            .ifEmpty { request.inputs }

        if (orderedInputs.size < 2) {
            return@withContext RawOperationOutput.Failed(
                ProcessingError.EmptySelection("Select at least two PDF documents to merge.")
            )
        }

        val workDir = fileIo.createWorkDirectory(request.requestId)
        val openDocs = mutableListOf<PDDocument>()
        var outputTarget: OutputFileTarget? = null
        var mergedDoc: PDDocument? = null

        try {
            val expectedRotations = mutableListOf<Int>()
            val expectedDimensions = mutableListOf<PageDimensionsPts>()
            var totalExpectedPages = 0

            val destDoc = PDDocument(MemoryUsageSetting.setupTempFileOnly())
            mergedDoc = destDoc
            val merger = PDFMergerUtility()

            orderedInputs.forEachIndexed { idx, docItem ->
                currentCoroutineContext().ensureActive()
                onProgress(
                    ProcessingProgress(
                        fraction = idx.toFloat() / orderedInputs.size.toFloat(),
                        stageLabel = "Merging document ${idx + 1} of ${orderedInputs.size}",
                        processedUnits = idx,
                        totalUnits = orderedInputs.size
                    )
                )

                val localFile = fileIo.materializeInput(docItem.uriReference, workDir, "merge_$idx")
                    .getOrElse { ex ->
                        val baseErr = PdfBoxLoadHelper.mapThrowable(ex, "Could not access '${docItem.metadata.fileName}'")
                        return@withContext RawOperationOutput.Failed(
                            ProcessingError.FileAccessDenied("Failed on '${docItem.metadata.fileName}': ${baseErr.userMessage}")
                        )
                    }

                val srcDoc = PdfBoxLoadHelper.loadVerifiedSourceDocument(localFile, docItem.metadata.fileName)
                    .getOrElse { ex ->
                        return@withContext RawOperationOutput.Failed(
                            PdfBoxLoadHelper.mapThrowable(ex, "Invalid input '${docItem.metadata.fileName}'")
                        )
                    }
                openDocs.add(srcDoc)

                for (p in 0 until srcDoc.numberOfPages) {
                    val page = srcDoc.getPage(p)
                    expectedRotations.add(AndroidPdfFileIo.normalizeRotation(page.rotation))
                    expectedDimensions.add(PdfBoxLoadHelper.pageDimensions(page))
                }
                totalExpectedPages += srcDoc.numberOfPages
                merger.appendDocument(destDoc, srcDoc)
            }

            currentCoroutineContext().ensureActive()
            onProgress(ProcessingProgress(0.92f, "Writing merged PDF", orderedInputs.size, orderedInputs.size))

            val target = fileIo.allocateUniqueOutput(spec.outputBaseName, "merged")
                .getOrElse { ex ->
                    return@withContext RawOperationOutput.Failed(PdfBoxLoadHelper.mapThrowable(ex, "Output allocation failed"))
                }
            outputTarget = target

            destDoc.save(target.file)
            logger.info("MergePdfOperation", "Saved merged PDF: docs=${orderedInputs.size}, pages=$totalExpectedPages")

            val verificationSpec = OutputVerificationSpec(
                expectedDocumentType = DocumentType.PDF,
                minOutputBytes = 1L,
                requireReadableHeader = true,
                expectedMinPageCount = totalExpectedPages,
                expectedOutputFileCount = 1,
                perOutputChecks = listOf(
                    ExpectedOutputCheck(
                        expectedPageCount = totalExpectedPages,
                        expectedPageRotations = expectedRotations,
                        expectedPageDimensions = expectedDimensions
                    )
                )
            )

            RawOperationOutput.Produced(
                outputUriReferences = listOf(target.uriReference),
                candidates = listOf(ProducedArtifactCandidate(target.uriReference, target.fileName)),
                resolvedVerificationSpec = verificationSpec,
                cleanupOnVerificationFailure = { fileIo.deleteSafely(target.file) }
            )
        } catch (ce: CancellationException) {
            fileIo.deleteSafely(outputTarget?.file)
            throw ce
        } catch (t: Throwable) {
            fileIo.deleteSafely(outputTarget?.file)
            RawOperationOutput.Failed(PdfBoxLoadHelper.mapThrowable(t, "Failed to merge PDF documents"))
        } finally {
            runCatching { mergedDoc?.close() }
            openDocs.forEach { runCatching { it.close() } }
            fileIo.deleteSafely(workDir)
        }
    }
}

/**
 * 2. SPLIT_PDF — Splits by individual pages, custom ranges, or selected split positions into multiple verified PDFs.
 */
class SplitPdfOperation(
    private val fileIo: PdfFileIo,
    private val logger: DiagnosticLogger
) : PdfOperation {
    override val toolId: String = Phase1ToolCatalog.TOOL_SPLIT_PDF
    override val supportedExecutionModes: Set<ExecutionMode> = setOf(ExecutionMode.LOCAL)

    override suspend fun execute(
        request: ProcessingRequest,
        onProgress: suspend (ProcessingProgress) -> Unit
    ): RawOperationOutput = withContext(Dispatchers.IO) {
        fileIo.ensureInitialized()
        val input = request.inputs.firstOrNull()
            ?: return@withContext RawOperationOutput.Failed(ProcessingError.EmptySelection("Select a PDF to split."))
        val spec = request.operationSpec as? PdfOperationSpec.SplitSpec
            ?: return@withContext RawOperationOutput.Failed(ProcessingError.ValidationFailed("Split configuration is missing."))

        val workDir = fileIo.createWorkDirectory(request.requestId)
        val createdFiles = mutableListOf<File>()
        var sourceDoc: PDDocument? = null

        try {
            val localFile = fileIo.materializeInput(input.uriReference, workDir, "split_src")
                .getOrElse { ex -> return@withContext RawOperationOutput.Failed(PdfBoxLoadHelper.mapThrowable(ex, "Could not read PDF")) }

            val src = PdfBoxLoadHelper.loadVerifiedSourceDocument(localFile, input.metadata.fileName)
                .getOrElse { ex -> return@withContext RawOperationOutput.Failed(PdfBoxLoadHelper.mapThrowable(ex, "Invalid PDF")) }
            sourceDoc = src

            val plan = when (val planned = SplitOutputPlanner.plan(spec.mode, src.numberOfPages)) {
                is SplitPlanResult.Invalid -> return@withContext RawOperationOutput.Failed(planned.error)
                is SplitPlanResult.Planned -> planned.parts
            }

            val candidates = mutableListOf<ProducedArtifactCandidate>()
            val checks = mutableListOf<ExpectedOutputCheck>()
            val baseStem = spec.outputBaseName.ifBlank { input.metadata.fileName.substringBeforeLast('.') }

            plan.forEachIndexed { idx, part ->
                currentCoroutineContext().ensureActive()
                onProgress(
                    ProcessingProgress(
                        fraction = idx.toFloat() / plan.size.toFloat(),
                        stageLabel = "Creating split file ${idx + 1} of ${plan.size}",
                        processedUnits = idx,
                        totalUnits = plan.size
                    )
                )

                val target = fileIo.allocateUniqueOutput(baseStem, part.label)
                    .getOrElse { ex ->
                        createdFiles.forEach { fileIo.deleteSafely(it) }
                        return@withContext RawOperationOutput.Failed(PdfBoxLoadHelper.mapThrowable(ex, "Output allocation failed"))
                    }
                createdFiles.add(target.file)

                val partRots = mutableListOf<Int>()
                val partDims = mutableListOf<PageDimensionsPts>()

                PDDocument(MemoryUsageSetting.setupTempFileOnly()).use { outDoc ->
                    for (pageIndex in part.zeroBasedPageIndices) {
                        currentCoroutineContext().ensureActive()
                        val srcPage = src.getPage(pageIndex)
                        val rot = AndroidPdfFileIo.normalizeRotation(srcPage.rotation)
                        PdfBoxLoadHelper.copyPagePreservingGeometry(srcPage, outDoc, rot)
                        partRots.add(rot)
                        partDims.add(PdfBoxLoadHelper.pageDimensions(srcPage))
                    }
                    outDoc.save(target.file)
                }

                candidates.add(ProducedArtifactCandidate(target.uriReference, target.fileName))
                checks.add(
                    ExpectedOutputCheck(
                        expectedPageCount = part.zeroBasedPageIndices.size,
                        expectedPageRotations = partRots,
                        expectedPageDimensions = partDims
                    )
                )
            }

            logger.info("SplitPdfOperation", "Split PDF into ${candidates.size} output file(s)")
            val verificationSpec = OutputVerificationSpec(
                expectedDocumentType = DocumentType.PDF,
                minOutputBytes = 1L,
                requireReadableHeader = true,
                expectedOutputFileCount = candidates.size,
                perOutputChecks = checks
            )

            RawOperationOutput.Produced(
                outputUriReferences = candidates.map { it.uriReference },
                candidates = candidates,
                resolvedVerificationSpec = verificationSpec,
                cleanupOnVerificationFailure = { createdFiles.forEach { fileIo.deleteSafely(it) } }
            )
        } catch (ce: CancellationException) {
            createdFiles.forEach { fileIo.deleteSafely(it) }
            throw ce
        } catch (t: Throwable) {
            createdFiles.forEach { fileIo.deleteSafely(it) }
            RawOperationOutput.Failed(PdfBoxLoadHelper.mapThrowable(t, "Failed to split PDF"))
        } finally {
            runCatching { sourceDoc?.close() }
            fileIo.deleteSafely(workDir)
        }
    }
}

/**
 * 3. REMOVE_PAGES — Produces a separate PDF omitting selected pages; never modifies the original.
 */
class RemovePagesOperation(
    private val fileIo: PdfFileIo,
    private val logger: DiagnosticLogger
) : PdfOperation {
    override val toolId: String = Phase1ToolCatalog.TOOL_REMOVE_PAGES
    override val supportedExecutionModes: Set<ExecutionMode> = setOf(ExecutionMode.LOCAL)

    override suspend fun execute(
        request: ProcessingRequest,
        onProgress: suspend (ProcessingProgress) -> Unit
    ): RawOperationOutput = withContext(Dispatchers.IO) {
        fileIo.ensureInitialized()
        val input = request.inputs.firstOrNull()
            ?: return@withContext RawOperationOutput.Failed(ProcessingError.EmptySelection("Select a PDF document."))
        val spec = request.operationSpec as? PdfOperationSpec.RemovePagesSpec
            ?: return@withContext RawOperationOutput.Failed(ProcessingError.EmptySelection("Select pages to remove."))

        val workDir = fileIo.createWorkDirectory(request.requestId)
        var outputFile: File? = null
        var sourceDoc: PDDocument? = null

        try {
            val localFile = fileIo.materializeInput(input.uriReference, workDir, "remove_src")
                .getOrElse { ex -> return@withContext RawOperationOutput.Failed(PdfBoxLoadHelper.mapThrowable(ex, "Could not read PDF")) }

            val src = PdfBoxLoadHelper.loadVerifiedSourceDocument(localFile, input.metadata.fileName)
                .getOrElse { ex -> return@withContext RawOperationOutput.Failed(PdfBoxLoadHelper.mapThrowable(ex, "Invalid PDF")) }
            sourceDoc = src

            OperationSpecValidator.validateForSourcePageCount(spec, src.numberOfPages)?.let { err ->
                return@withContext RawOperationOutput.Failed(err)
            }

            val retainedIndices = (0 until src.numberOfPages).filter { it !in spec.zeroBasedPagesToRemove }
            val target = fileIo.allocateUniqueOutput(
                spec.outputBaseName.ifBlank { input.metadata.fileName.substringBeforeLast('.') },
                "removed"
            ).getOrElse { ex -> return@withContext RawOperationOutput.Failed(PdfBoxLoadHelper.mapThrowable(ex, "Output allocation failed")) }
            outputFile = target.file

            val expectedRots = mutableListOf<Int>()
            val expectedDims = mutableListOf<PageDimensionsPts>()

            PDDocument(MemoryUsageSetting.setupTempFileOnly()).use { outDoc ->
                retainedIndices.forEachIndexed { outIdx, srcIdx ->
                    currentCoroutineContext().ensureActive()
                    onProgress(
                        ProcessingProgress(
                            fraction = outIdx.toFloat() / retainedIndices.size.toFloat(),
                            stageLabel = "Retaining page ${outIdx + 1} of ${retainedIndices.size}",
                            processedUnits = outIdx,
                            totalUnits = retainedIndices.size
                        )
                    )
                    val srcPage = src.getPage(srcIdx)
                    val rot = AndroidPdfFileIo.normalizeRotation(srcPage.rotation)
                    PdfBoxLoadHelper.copyPagePreservingGeometry(srcPage, outDoc, rot)
                    expectedRots.add(rot)
                    expectedDims.add(PdfBoxLoadHelper.pageDimensions(srcPage))
                }
                outDoc.save(target.file)
            }

            logger.info("RemovePagesOperation", "Removed ${spec.zeroBasedPagesToRemove.size} page(s); retained ${retainedIndices.size}")
            val verificationSpec = OutputVerificationSpec(
                expectedDocumentType = DocumentType.PDF,
                minOutputBytes = 1L,
                requireReadableHeader = true,
                expectedOutputFileCount = 1,
                perOutputChecks = listOf(
                    ExpectedOutputCheck(
                        expectedPageCount = retainedIndices.size,
                        expectedPageRotations = expectedRots,
                        expectedPageDimensions = expectedDims
                    )
                )
            )

            RawOperationOutput.Produced(
                outputUriReferences = listOf(target.uriReference),
                candidates = listOf(ProducedArtifactCandidate(target.uriReference, target.fileName)),
                resolvedVerificationSpec = verificationSpec,
                cleanupOnVerificationFailure = { fileIo.deleteSafely(target.file) }
            )
        } catch (ce: CancellationException) {
            fileIo.deleteSafely(outputFile)
            throw ce
        } catch (t: Throwable) {
            fileIo.deleteSafely(outputFile)
            RawOperationOutput.Failed(PdfBoxLoadHelper.mapThrowable(t, "Failed to remove pages"))
        } finally {
            runCatching { sourceDoc?.close() }
            fileIo.deleteSafely(workDir)
        }
    }
}

/**
 * 4. EXTRACT_PAGES — Extracts individual/non-contiguous pages in exact user-selected order.
 */
class ExtractPagesOperation(
    private val fileIo: PdfFileIo,
    private val logger: DiagnosticLogger
) : PdfOperation {
    override val toolId: String = Phase1ToolCatalog.TOOL_EXTRACT_PAGES
    override val supportedExecutionModes: Set<ExecutionMode> = setOf(ExecutionMode.LOCAL)

    override suspend fun execute(
        request: ProcessingRequest,
        onProgress: suspend (ProcessingProgress) -> Unit
    ): RawOperationOutput = withContext(Dispatchers.IO) {
        fileIo.ensureInitialized()
        val input = request.inputs.firstOrNull()
            ?: return@withContext RawOperationOutput.Failed(ProcessingError.EmptySelection("Select a PDF document."))
        val spec = request.operationSpec as? PdfOperationSpec.ExtractPagesSpec
            ?: return@withContext RawOperationOutput.Failed(ProcessingError.EmptySelection("Select pages to extract."))

        val workDir = fileIo.createWorkDirectory(request.requestId)
        var outputFile: File? = null
        var sourceDoc: PDDocument? = null

        try {
            val localFile = fileIo.materializeInput(input.uriReference, workDir, "extract_src")
                .getOrElse { ex -> return@withContext RawOperationOutput.Failed(PdfBoxLoadHelper.mapThrowable(ex, "Could not read PDF")) }

            val src = PdfBoxLoadHelper.loadVerifiedSourceDocument(localFile, input.metadata.fileName)
                .getOrElse { ex -> return@withContext RawOperationOutput.Failed(PdfBoxLoadHelper.mapThrowable(ex, "Invalid PDF")) }
            sourceDoc = src

            OperationSpecValidator.validateForSourcePageCount(spec, src.numberOfPages)?.let { err ->
                return@withContext RawOperationOutput.Failed(err)
            }

            val target = fileIo.allocateUniqueOutput(
                spec.outputBaseName.ifBlank { input.metadata.fileName.substringBeforeLast('.') },
                "extracted"
            ).getOrElse { ex -> return@withContext RawOperationOutput.Failed(PdfBoxLoadHelper.mapThrowable(ex, "Output allocation failed")) }
            outputFile = target.file

            val expectedRots = mutableListOf<Int>()
            val expectedDims = mutableListOf<PageDimensionsPts>()

            PDDocument(MemoryUsageSetting.setupTempFileOnly()).use { outDoc ->
                spec.zeroBasedOrderedPages.forEachIndexed { outIdx, srcIdx ->
                    currentCoroutineContext().ensureActive()
                    onProgress(
                        ProcessingProgress(
                            fraction = outIdx.toFloat() / spec.zeroBasedOrderedPages.size.toFloat(),
                            stageLabel = "Extracting page ${outIdx + 1} of ${spec.zeroBasedOrderedPages.size}",
                            processedUnits = outIdx,
                            totalUnits = spec.zeroBasedOrderedPages.size
                        )
                    )
                    val srcPage = src.getPage(srcIdx)
                    val rot = AndroidPdfFileIo.normalizeRotation(srcPage.rotation)
                    PdfBoxLoadHelper.copyPagePreservingGeometry(srcPage, outDoc, rot)
                    expectedRots.add(rot)
                    expectedDims.add(PdfBoxLoadHelper.pageDimensions(srcPage))
                }
                outDoc.save(target.file)
            }

            logger.info("ExtractPagesOperation", "Extracted ${spec.zeroBasedOrderedPages.size} page(s)")
            val verificationSpec = OutputVerificationSpec(
                expectedDocumentType = DocumentType.PDF,
                minOutputBytes = 1L,
                requireReadableHeader = true,
                expectedOutputFileCount = 1,
                perOutputChecks = listOf(
                    ExpectedOutputCheck(
                        expectedPageCount = spec.zeroBasedOrderedPages.size,
                        expectedPageRotations = expectedRots,
                        expectedPageDimensions = expectedDims
                    )
                )
            )

            RawOperationOutput.Produced(
                outputUriReferences = listOf(target.uriReference),
                candidates = listOf(ProducedArtifactCandidate(target.uriReference, target.fileName)),
                resolvedVerificationSpec = verificationSpec,
                cleanupOnVerificationFailure = { fileIo.deleteSafely(target.file) }
            )
        } catch (ce: CancellationException) {
            fileIo.deleteSafely(outputFile)
            throw ce
        } catch (t: Throwable) {
            fileIo.deleteSafely(outputFile)
            RawOperationOutput.Failed(PdfBoxLoadHelper.mapThrowable(t, "Failed to extract pages"))
        } finally {
            runCatching { sourceDoc?.close() }
            fileIo.deleteSafely(workDir)
        }
    }
}

/**
 * 5. ORGANIZE_PDF — Reorders, rotates, and deletes pages in a single verified pass.
 */
class OrganizePdfOperation(
    private val fileIo: PdfFileIo,
    private val logger: DiagnosticLogger
) : PdfOperation {
    override val toolId: String = Phase1ToolCatalog.TOOL_ORGANIZE_PAGES
    override val supportedExecutionModes: Set<ExecutionMode> = setOf(ExecutionMode.LOCAL)

    override suspend fun execute(
        request: ProcessingRequest,
        onProgress: suspend (ProcessingProgress) -> Unit
    ): RawOperationOutput = withContext(Dispatchers.IO) {
        fileIo.ensureInitialized()
        val input = request.inputs.firstOrNull()
            ?: return@withContext RawOperationOutput.Failed(ProcessingError.EmptySelection("Select a PDF document."))
        val spec = request.operationSpec as? PdfOperationSpec.OrganizePagesSpec
            ?: return@withContext RawOperationOutput.Failed(ProcessingError.ValidationFailed("Page organization order is missing."))

        val workDir = fileIo.createWorkDirectory(request.requestId)
        var outputFile: File? = null
        var sourceDoc: PDDocument? = null

        try {
            val localFile = fileIo.materializeInput(input.uriReference, workDir, "organize_src")
                .getOrElse { ex -> return@withContext RawOperationOutput.Failed(PdfBoxLoadHelper.mapThrowable(ex, "Could not read PDF")) }

            val src = PdfBoxLoadHelper.loadVerifiedSourceDocument(localFile, input.metadata.fileName)
                .getOrElse { ex -> return@withContext RawOperationOutput.Failed(PdfBoxLoadHelper.mapThrowable(ex, "Invalid PDF")) }
            sourceDoc = src

            OperationSpecValidator.validateForSourcePageCount(spec, src.numberOfPages)?.let { err ->
                return@withContext RawOperationOutput.Failed(err)
            }

            val target = fileIo.allocateUniqueOutput(
                spec.outputBaseName.ifBlank { input.metadata.fileName.substringBeforeLast('.') },
                "organized"
            ).getOrElse { ex -> return@withContext RawOperationOutput.Failed(PdfBoxLoadHelper.mapThrowable(ex, "Output allocation failed")) }
            outputFile = target.file

            val expectedRots = mutableListOf<Int>()
            val expectedDims = mutableListOf<PageDimensionsPts>()

            PDDocument(MemoryUsageSetting.setupTempFileOnly()).use { outDoc ->
                spec.finalPages.forEachIndexed { outIdx, action ->
                    currentCoroutineContext().ensureActive()
                    onProgress(
                        ProcessingProgress(
                            fraction = outIdx.toFloat() / spec.finalPages.size.toFloat(),
                            stageLabel = "Organizing page ${outIdx + 1} of ${spec.finalPages.size}",
                            processedUnits = outIdx,
                            totalUnits = spec.finalPages.size
                        )
                    )
                    val srcPage = src.getPage(action.sourcePageIndex)
                    val baseRot = AndroidPdfFileIo.normalizeRotation(srcPage.rotation)
                    val finalRot = AndroidPdfFileIo.normalizeRotation(baseRot + action.normalizedRotationDelta)
                    PdfBoxLoadHelper.copyPagePreservingGeometry(srcPage, outDoc, finalRot)
                    expectedRots.add(finalRot)
                    expectedDims.add(PdfBoxLoadHelper.pageDimensions(srcPage))
                }
                outDoc.save(target.file)
            }

            logger.info("OrganizePdfOperation", "Organized PDF with ${spec.finalPages.size} page(s)")
            val verificationSpec = OutputVerificationSpec(
                expectedDocumentType = DocumentType.PDF,
                minOutputBytes = 1L,
                requireReadableHeader = true,
                expectedOutputFileCount = 1,
                perOutputChecks = listOf(
                    ExpectedOutputCheck(
                        expectedPageCount = spec.finalPages.size,
                        expectedPageRotations = expectedRots,
                        expectedPageDimensions = expectedDims
                    )
                )
            )

            RawOperationOutput.Produced(
                outputUriReferences = listOf(target.uriReference),
                candidates = listOf(ProducedArtifactCandidate(target.uriReference, target.fileName)),
                resolvedVerificationSpec = verificationSpec,
                cleanupOnVerificationFailure = { fileIo.deleteSafely(target.file) }
            )
        } catch (ce: CancellationException) {
            fileIo.deleteSafely(outputFile)
            throw ce
        } catch (t: Throwable) {
            fileIo.deleteSafely(outputFile)
            RawOperationOutput.Failed(PdfBoxLoadHelper.mapThrowable(t, "Failed to organize PDF"))
        } finally {
            runCatching { sourceDoc?.close() }
            fileIo.deleteSafely(workDir)
        }
    }
}

/**
 * 6. ROTATE_PDF — Rotates entire PDF or selected pages by 90°, 180°, or 270°
 * safely respecting pre-existing page rotation metadata without double-applying.
 */
class RotatePdfOperation(
    private val fileIo: PdfFileIo,
    private val logger: DiagnosticLogger
) : PdfOperation {
    override val toolId: String = Phase1ToolCatalog.TOOL_ROTATE_PDF
    override val supportedExecutionModes: Set<ExecutionMode> = setOf(ExecutionMode.LOCAL)

    override suspend fun execute(
        request: ProcessingRequest,
        onProgress: suspend (ProcessingProgress) -> Unit
    ): RawOperationOutput = withContext(Dispatchers.IO) {
        fileIo.ensureInitialized()
        val input = request.inputs.firstOrNull()
            ?: return@withContext RawOperationOutput.Failed(ProcessingError.EmptySelection("Select a PDF document."))
        val spec = request.operationSpec as? PdfOperationSpec.RotatePdfSpec
            ?: return@withContext RawOperationOutput.Failed(ProcessingError.ValidationFailed("Rotation settings are missing."))

        val workDir = fileIo.createWorkDirectory(request.requestId)
        var outputFile: File? = null
        var sourceDoc: PDDocument? = null

        try {
            val localFile = fileIo.materializeInput(input.uriReference, workDir, "rotate_src")
                .getOrElse { ex -> return@withContext RawOperationOutput.Failed(PdfBoxLoadHelper.mapThrowable(ex, "Could not read PDF")) }

            val src = PdfBoxLoadHelper.loadVerifiedSourceDocument(localFile, input.metadata.fileName)
                .getOrElse { ex -> return@withContext RawOperationOutput.Failed(PdfBoxLoadHelper.mapThrowable(ex, "Invalid PDF")) }
            sourceDoc = src

            OperationSpecValidator.validateForSourcePageCount(spec, src.numberOfPages)?.let { err ->
                return@withContext RawOperationOutput.Failed(err)
            }

            val totalPages = src.numberOfPages
            val target = fileIo.allocateUniqueOutput(
                spec.outputBaseName.ifBlank { input.metadata.fileName.substringBeforeLast('.') },
                "rotated_${spec.angle.degrees}"
            ).getOrElse { ex -> return@withContext RawOperationOutput.Failed(PdfBoxLoadHelper.mapThrowable(ex, "Output allocation failed")) }
            outputFile = target.file

            val expectedRots = mutableListOf<Int>()
            val expectedDims = mutableListOf<PageDimensionsPts>()

            PDDocument(MemoryUsageSetting.setupTempFileOnly()).use { outDoc ->
                for (i in 0 until totalPages) {
                    currentCoroutineContext().ensureActive()
                    onProgress(
                        ProcessingProgress(
                            fraction = i.toFloat() / totalPages.toFloat(),
                            stageLabel = "Rotating page ${i + 1} of $totalPages",
                            processedUnits = i,
                            totalUnits = totalPages
                        )
                    )
                    val srcPage = src.getPage(i)
                    val origRot = AndroidPdfFileIo.normalizeRotation(srcPage.rotation)
                    val shouldRotate = spec.applyToAllPages || (i in spec.targetZeroBasedPages)
                    val finalRot = if (shouldRotate) {
                        AndroidPdfFileIo.normalizeRotation(origRot + spec.angle.degrees)
                    } else {
                        origRot
                    }
                    PdfBoxLoadHelper.copyPagePreservingGeometry(srcPage, outDoc, finalRot)
                    expectedRots.add(finalRot)
                    expectedDims.add(PdfBoxLoadHelper.pageDimensions(srcPage))
                }
                outDoc.save(target.file)
            }

            logger.info("RotatePdfOperation", "Rotated PDF pages=$totalPages, delta=${spec.angle.degrees}")
            val verificationSpec = OutputVerificationSpec(
                expectedDocumentType = DocumentType.PDF,
                minOutputBytes = 1L,
                requireReadableHeader = true,
                expectedOutputFileCount = 1,
                perOutputChecks = listOf(
                    ExpectedOutputCheck(
                        expectedPageCount = totalPages,
                        expectedPageRotations = expectedRots,
                        expectedPageDimensions = expectedDims
                    )
                )
            )

            RawOperationOutput.Produced(
                outputUriReferences = listOf(target.uriReference),
                candidates = listOf(ProducedArtifactCandidate(target.uriReference, target.fileName)),
                resolvedVerificationSpec = verificationSpec,
                cleanupOnVerificationFailure = { fileIo.deleteSafely(target.file) }
            )
        } catch (ce: CancellationException) {
            fileIo.deleteSafely(outputFile)
            throw ce
        } catch (t: Throwable) {
            fileIo.deleteSafely(outputFile)
            RawOperationOutput.Failed(PdfBoxLoadHelper.mapThrowable(t, "Failed to rotate PDF"))
        } finally {
            runCatching { sourceDoc?.close() }
            fileIo.deleteSafely(workDir)
        }
    }
}

/**
 * 7. COMPRESS_PDF — Content-aware PDF compression pipeline:
 * - Inspects embedded images & uncompressed streams before applying optimizations.
 * - Preserves text and vector graphics without rasterization.
 * - Downscales & JPEG-recompresses large opaque embedded images ONLY when strictly smaller.
 * - Compresses uncompressed content streams with FlateDecode and strips optional XMP/thumbnail overhead.
 * - Computes exact honest before/after file sizes (never inventing savings).
 */
class CompressPdfOperation(
    private val fileIo: PdfFileIo,
    private val logger: DiagnosticLogger
) : PdfOperation {
    override val toolId: String = Phase1ToolCatalog.TOOL_COMPRESS_PDF
    override val supportedExecutionModes: Set<ExecutionMode> = setOf(ExecutionMode.LOCAL)

    override suspend fun execute(
        request: ProcessingRequest,
        onProgress: suspend (ProcessingProgress) -> Unit
    ): RawOperationOutput = withContext(Dispatchers.IO) {
        fileIo.ensureInitialized()
        val input = request.inputs.firstOrNull()
            ?: return@withContext RawOperationOutput.Failed(ProcessingError.EmptySelection("Select a PDF document to compress."))
        val spec = request.operationSpec as? PdfOperationSpec.CompressPdfSpec
            ?: PdfOperationSpec.CompressPdfSpec()

        val workDir = fileIo.createWorkDirectory(request.requestId)
        var outputFile: File? = null
        var workingDoc: PDDocument? = null

        try {
            val localFile = fileIo.materializeInput(input.uriReference, workDir, "compress_src")
                .getOrElse { ex -> return@withContext RawOperationOutput.Failed(PdfBoxLoadHelper.mapThrowable(ex, "Could not read PDF")) }

            val originalBytes = localFile.length()
            val doc = PdfBoxLoadHelper.loadVerifiedSourceDocument(localFile, input.metadata.fileName)
                .getOrElse { ex -> return@withContext RawOperationOutput.Failed(PdfBoxLoadHelper.mapThrowable(ex, "Invalid PDF")) }
            workingDoc = doc

            val totalPages = doc.numberOfPages
            val expectedDims = mutableListOf<PageDimensionsPts>()
            val expectedRots = mutableListOf<Int>()

            // Strip optional heavyweight XMP metadata blob (preserves document title/author info dictionary)
            runCatching { doc.documentCatalog.metadata = null }

            var imagesInspected = 0
            var imagesOptimized = 0
            var streamsOptimized = 0
            val level = spec.level

            for (pageIdx in 0 until totalPages) {
                currentCoroutineContext().ensureActive()
                onProgress(
                    ProcessingProgress(
                        fraction = pageIdx.toFloat() / totalPages.toFloat(),
                        stageLabel = "Inspecting & optimizing page ${pageIdx + 1} of $totalPages",
                        processedUnits = pageIdx,
                        totalUnits = totalPages
                    )
                )

                val page = doc.getPage(pageIdx)
                expectedDims.add(PdfBoxLoadHelper.pageDimensions(page))
                expectedRots.add(AndroidPdfFileIo.normalizeRotation(page.rotation))

                // Remove optional embedded page thumbnail dictionary entry to save bytes
                if (page.cosObject.containsKey(COSName.THUMB)) {
                    page.cosObject.removeItem(COSName.THUMB)
                }

                // Ensure uncompressed page content streams use FlateDecode without altering text/vectors
                val contentIter = page.contentStreams
                while (contentIter.hasNext()) {
                    val pdStream = contentIter.next()
                    val cosStream = pdStream.cosObject
                    if (cosStream.filters == null) {
                        val rawBytes = runCatching {
                            pdStream.createInputStream().use { it.readBytes() }
                        }.getOrNull()
                        if (rawBytes != null && rawBytes.size > 64) {
                            runCatching {
                                cosStream.createOutputStream(COSName.FLATE_DECODE).use { out ->
                                    out.write(rawBytes)
                                }
                                streamsOptimized++
                            }
                        }
                    }
                }

                // Inspect & selectively optimize opaque embedded images
                val resources = page.resources ?: continue
                val xObjectNames = resources.xObjectNames.toList()
                for (name in xObjectNames) {
                    currentCoroutineContext().ensureActive()
                    if (!resources.isImageXObject(name)) continue
                    val xObj = runCatching { resources.getXObject(name) }.getOrNull() as? PDImageXObject ?: continue
                    imagesInspected++

                    // Preserve transparent/masked/stencil graphics and tiny icons intact
                    val hasTransparency = xObj.softMask != null || xObj.mask != null || xObj.isStencil
                    if (hasTransparency || (xObj.width < 96 && xObj.height < 96)) {
                        continue
                    }

                    val originalStreamLen = xObj.cosObject.length
                    if (originalStreamLen <= 4 * 1024L) {
                        continue
                    }

                    val decodedBitmap = runCatching { xObj.image }.getOrNull() ?: continue
                    var scaledBitmap: Bitmap? = null
                    try {
                        val maxSide = max(decodedBitmap.width, decodedBitmap.height)
                        val targetBitmap = if (maxSide > level.maxImageDimensionPx) {
                            val scale = level.maxImageDimensionPx.toFloat() / maxSide.toFloat()
                            val newW = (decodedBitmap.width * scale).roundToInt().coerceAtLeast(1)
                            val newH = (decodedBitmap.height * scale).roundToInt().coerceAtLeast(1)
                            Bitmap.createScaledBitmap(decodedBitmap, newW, newH, true).also { scaledBitmap = it }
                        } else {
                            decodedBitmap
                        }

                        val candidate = runCatching {
                            JPEGFactory.createFromImage(doc, targetBitmap, level.jpegQuality)
                        }.getOrNull()

                        if (candidate != null && candidate.cosObject.length < (originalStreamLen * 0.95).toLong()) {
                            resources.put(name, candidate)
                            imagesOptimized++
                        }
                    } finally {
                        if (scaledBitmap != null && scaledBitmap !== decodedBitmap) {
                            runCatching { scaledBitmap?.recycle() }
                        }
                        runCatching { decodedBitmap.recycle() }
                    }
                }
            }

            currentCoroutineContext().ensureActive()
            onProgress(ProcessingProgress(0.92f, "Writing compressed PDF", totalPages, totalPages))

            val target = fileIo.allocateUniqueOutput(
                spec.outputBaseName.ifBlank { input.metadata.fileName.substringBeforeLast('.') },
                "compressed_${level.id}"
            ).getOrElse { ex -> return@withContext RawOperationOutput.Failed(PdfBoxLoadHelper.mapThrowable(ex, "Output allocation failed")) }
            outputFile = target.file

            doc.save(target.file)
            val compressedBytes = target.file.length()

            val summary = CompressionSummary(
                originalBytes = originalBytes,
                compressedBytes = compressedBytes,
                imagesInspected = imagesInspected,
                imagesOptimized = imagesOptimized,
                streamsOptimized = streamsOptimized
            )
            logger.info(
                "CompressPdfOperation",
                "Compressed PDF (${level.id}): orig=$originalBytes, out=$compressedBytes, imgs=$imagesOptimized/$imagesInspected"
            )

            val verificationSpec = OutputVerificationSpec(
                expectedDocumentType = DocumentType.PDF,
                minOutputBytes = 1L,
                requireReadableHeader = true,
                expectedOutputFileCount = 1,
                originalInputBytes = originalBytes,
                perOutputChecks = listOf(
                    ExpectedOutputCheck(
                        expectedPageCount = totalPages,
                        expectedPageRotations = expectedRots,
                        expectedPageDimensions = expectedDims
                    )
                )
            )

            RawOperationOutput.Produced(
                outputUriReferences = listOf(target.uriReference),
                candidates = listOf(ProducedArtifactCandidate(target.uriReference, target.fileName)),
                resolvedVerificationSpec = verificationSpec,
                compressionSummary = summary,
                cleanupOnVerificationFailure = { fileIo.deleteSafely(target.file) }
            )
        } catch (ce: CancellationException) {
            fileIo.deleteSafely(outputFile)
            throw ce
        } catch (t: Throwable) {
            fileIo.deleteSafely(outputFile)
            RawOperationOutput.Failed(PdfBoxLoadHelper.mapThrowable(t, "Failed to compress PDF"))
        } finally {
            runCatching { workingDoc?.close() }
            fileIo.deleteSafely(workDir)
        }
    }
}
