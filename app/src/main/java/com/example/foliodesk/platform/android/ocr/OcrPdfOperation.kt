package com.example.foliodesk.platform.android.ocr

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.model.ExecutionMode
import com.example.foliodesk.core.shared.domain.registry.Phase1ToolCatalog
import com.example.foliodesk.core.shared.ocr.OcrAutoDetectionPipeline
import com.example.foliodesk.core.shared.ocr.OcrDetectedScript
import com.example.foliodesk.core.shared.ocr.OcrDocumentInspection
import com.example.foliodesk.core.shared.ocr.OcrJobSummary
import com.example.foliodesk.core.shared.ocr.OcrLanguageCatalog
import com.example.foliodesk.core.shared.ocr.OcrLanguageMode
import com.example.foliodesk.core.shared.ocr.OcrModelDefinition
import com.example.foliodesk.core.shared.ocr.OcrModelManager
import com.example.foliodesk.core.shared.ocr.OcrPageResult
import com.example.foliodesk.core.shared.ocr.OcrProcessingEngine
import com.example.foliodesk.core.shared.ocr.OcrProcessingRequest
import com.example.foliodesk.core.shared.ocr.OcrProcessingResult
import com.example.foliodesk.core.shared.ocr.OcrScriptDetectionRequest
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
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.example.foliodesk.platform.android.processing.AndroidPdfFileIo
import com.example.foliodesk.platform.android.processing.PdfFileIo
import com.example.foliodesk.platform.android.processing.ProcessingException
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.rendering.ImageType
import com.tom_roush.pdfbox.rendering.PDFRenderer
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Real OCR PDF processing operation wired into the shared `DefaultProcessingEngine`.
 *
 * Supports both:
 * - [OcrLanguageMode.AUTO_DETECT] (default): inspects embedded text + runs per-page / multi-region
 *   script detection, plans the minimal set of script/language models per page (including mixed-script
 *   pages), requests explicit user consent before downloading any missing models, deduplicates
 *   overlapping multi-script detections in visual reading order, and reports genuine uncertainty honestly.
 * - [OcrLanguageMode.MANUAL]: runs OCR with one or more user-selected languages from the full
 *   `tessdata_fast` 4.1.0 catalogue.
 *
 * Preserves original PDF visuals, page count, order, dimensions, cropBox, and page rotations,
 * locks required models against deletion during active execution, and never overwrites source files.
 */
class OcrPdfOperation(
    private val context: Context,
    private val fileIo: PdfFileIo,
    private val modelManager: OcrModelManager,
    private val ocrEngine: OcrProcessingEngine,
    private val textLayerWriter: SearchablePdfTextLayerWriter,
    private val logger: DiagnosticLogger
) : PdfOperation {

    override val toolId: String = Phase1ToolCatalog.TOOL_OCR_PDF
    override val supportedExecutionModes: Set<ExecutionMode> = setOf(ExecutionMode.LOCAL)

    /**
     * Inspects a PDF before running OCR to report how many pages already contain embedded
     * searchable text vs scanned pages needing OCR, plus scripts observed in any embedded text.
     */
    suspend fun inspectDocument(uriReference: String): Result<OcrDocumentInspection> =
        withContext(Dispatchers.IO) {
            fileIo.ensureInitialized()
            val workDir = fileIo.createWorkDirectory("ocr_inspect_${System.nanoTime()}")
            try {
                val localFile = fileIo.materializeInput(uriReference, workDir, "ocr_inspect").getOrElse { ex ->
                    return@withContext Result.failure(ex)
                }
                PDDocument.load(localFile, MemoryUsageSetting.setupTempFileOnly()).use { doc ->
                    val pageCount = doc.numberOfPages
                    val embeddedPages = mutableSetOf<Int>()
                    val scannedPages = mutableSetOf<Int>()
                    val embeddedTextAccumulator = StringBuilder()
                    val stripper = PDFTextStripper().apply { sortByPosition = true }

                    for (i in 0 until pageCount) {
                        stripper.startPage = i + 1
                        stripper.endPage = i + 1
                        val text = runCatching { stripper.getText(doc) }.getOrDefault("")
                        if (hasMeaningfulEmbeddedText(text)) {
                            embeddedPages.add(i)
                            if (embeddedTextAccumulator.length < 4000) {
                                embeddedTextAccumulator.append(text).append('\n')
                            }
                        } else {
                            scannedPages.add(i)
                        }
                    }

                    val detectedEmbeddedScripts = if (embeddedTextAccumulator.isNotBlank()) {
                        OcrAutoDetectionPipeline.detectScriptsFromUnicodeText(
                            text = embeddedTextAccumulator.toString(),
                            regionLabel = "embedded_text"
                        )
                    } else {
                        emptyList()
                    }

                    Result.success(
                        OcrDocumentInspection(
                            totalPages = pageCount,
                            embeddedTextPageIndices = embeddedPages,
                            scannedPageIndices = scannedPages,
                            embeddedDetectedScripts = detectedEmbeddedScripts
                        )
                    )
                }
            } catch (t: Throwable) {
                Result.failure(t)
            } finally {
                fileIo.deleteSafely(workDir)
            }
        }

    override suspend fun execute(
        request: ProcessingRequest,
        onProgress: suspend (ProcessingProgress) -> Unit
    ): RawOperationOutput = withContext(Dispatchers.IO) {
        fileIo.ensureInitialized()

        val input = request.inputs.firstOrNull()
            ?: return@withContext RawOperationOutput.Failed(
                ProcessingError.EmptySelection("Select a PDF document to run OCR.")
            )

        val spec = (request.operationSpec as? PdfOperationSpec.OcrPdfSpec)
            ?: buildFallbackSpec(request, input.metadata.fileName)

        val manualModels = if (spec.languageMode == OcrLanguageMode.MANUAL) {
            val resolved = OcrLanguageCatalog.resolveRecognitionModels(spec.manualLanguageCodes)
            if (resolved.isEmpty()) {
                return@withContext RawOperationOutput.Failed(
                    ProcessingError.EmptySelection("Choose at least one OCR language before starting.")
                )
            }
            val missing = modelManager.missingModels(resolved)
            if (missing.isNotEmpty()) {
                val names = missing.joinToString(", ") { it.displayName }
                return@withContext RawOperationOutput.Failed(
                    ProcessingError.MissingOcrModels(
                        missingModels = missing,
                        userMessage = "Download required language pack(s) to continue: $names."
                    )
                )
            }
            resolved
        } else {
            emptyList()
        }

        val workDir = fileIo.createWorkDirectory(request.requestId)
        var outputTargetFile: File? = null
        val lockedModelCodes = mutableSetOf<String>()

        try {
            if (manualModels.isNotEmpty()) {
                lockedModelCodes.addAll(manualModels.map { it.code })
                modelManager.markModelsInUse(request.requestId, lockedModelCodes)
            }

            onProgress(ProcessingProgress(0.03f, "Loading source PDF"))
            val inputFile = fileIo.materializeInput(input.uriReference, workDir, "ocr_src").getOrElse { ex ->
                val err = (ex as? ProcessingException)?.processingError ?: ProcessingError.FileAccessDenied()
                return@withContext RawOperationOutput.Failed(err)
            }

            PDDocument.load(inputFile, MemoryUsageSetting.setupTempFileOnly()).use { doc ->
                val pageCount = doc.numberOfPages
                val validationError = OperationSpecValidator.validateForSourcePageCount(spec, pageCount)
                if (validationError != null) {
                    return@withContext RawOperationOutput.Failed(validationError)
                }

                val expectedRotations = ArrayList<Int>(pageCount)
                val expectedDimensions = ArrayList<PageDimensionsPts>(pageCount)
                for (i in 0 until pageCount) {
                    val page = doc.getPage(i)
                    expectedRotations.add(AndroidPdfFileIo.normalizeRotation(page.rotation))
                    val box = page.cropBox ?: page.mediaBox
                    expectedDimensions.add(
                        PageDimensionsPts(
                            widthPts = box.width.roundToInt(),
                            heightPts = box.height.roundToInt()
                        )
                    )
                }

                val stripper = PDFTextStripper().apply { sortByPosition = true }
                val pdfBoxRenderer = PDFRenderer(doc)
                val tessdataParentPath = modelManager.getTessdataParentDirectoryPath()

                // Phase 1: Classify every page as embedded-text vs needing OCR
                val pageExistingTexts = ArrayList<String>(pageCount)
                val pagesNeedingOcr = mutableListOf<Int>()
                val embeddedTextPages = mutableSetOf<Int>()
                val embeddedTextSample = StringBuilder()

                for (pageIndex in 0 until pageCount) {
                    currentCoroutineContext().ensureActive()
                    stripper.startPage = pageIndex + 1
                    stripper.endPage = pageIndex + 1
                    val existing = runCatching { stripper.getText(doc) }.getOrDefault("")
                    pageExistingTexts.add(existing)
                    val hasExisting = hasMeaningfulEmbeddedText(existing)
                    if (hasExisting) {
                        embeddedTextPages.add(pageIndex)
                        if (embeddedTextSample.length < 4000) {
                            embeddedTextSample.append(existing).append('\n')
                        }
                    }
                    if (!hasExisting || spec.forceReOcrEmbeddedPages) {
                        pagesNeedingOcr.add(pageIndex)
                    }
                }

                // Phase 2: In AUTO_DETECT mode, detect scripts per page and verify required models
                val perPagePlannedModels = LinkedHashMap<Int, List<OcrModelDefinition>>()
                val allDetectedScripts = mutableListOf<OcrDetectedScript>()
                val uncertainPages = mutableListOf<Int>()
                val uncertaintyReasons = mutableListOf<String>()

                if (spec.languageMode == OcrLanguageMode.AUTO_DETECT && pagesNeedingOcr.isNotEmpty()) {
                    if (ocrEngine.requiresOsdModelForAutoDetect && !modelManager.isInstalled(OcrLanguageCatalog.OSD_MODEL)) {
                        return@withContext RawOperationOutput.Failed(
                            ProcessingError.MissingOcrModels(
                                missingModels = listOf(OcrLanguageCatalog.OSD_MODEL),
                                detectedScripts = emptyList(),
                                requiresOsdDownload = true,
                                userMessage = "Automatic language detection requires a one-time script-detection pack download before scanning this document."
                            )
                        )
                    }

                    lockedModelCodes.add(OcrLanguageCatalog.OSD_MODEL.code)
                    modelManager.markModelsInUse(request.requestId, lockedModelCodes)

                    val installedCodes = modelManager.installedModelCodes()
                    val docEmbeddedScripts = if (embeddedTextSample.isNotBlank()) {
                        OcrAutoDetectionPipeline.detectScriptsFromUnicodeText(
                            text = embeddedTextSample.toString(),
                            regionLabel = "embedded_text"
                        )
                    } else {
                        emptyList()
                    }

                    val perPageDetected = LinkedHashMap<Int, List<OcrDetectedScript>>()

                    pagesNeedingOcr.forEachIndexed { idx, pageIndex ->
                        currentCoroutineContext().ensureActive()
                        val detectFrac = 0.05f + (idx.toFloat() / pagesNeedingOcr.size.toFloat()) * 0.20f
                        onProgress(
                            ProcessingProgress(
                                fraction = detectFrac.coerceIn(0.05f, 0.25f),
                                stageLabel = "Detecting languages on page ${pageIndex + 1} of $pageCount",
                                processedUnits = idx,
                                totalUnits = pagesNeedingOcr.size
                            )
                        )

                        // If force re-OCR on a page that already had embedded text, inspect that text too
                        val pageEmbeddedScripts = if (pageIndex in embeddedTextPages) {
                            OcrAutoDetectionPipeline.detectScriptsFromUnicodeText(
                                text = pageExistingTexts[pageIndex],
                                regionLabel = "page_${pageIndex + 1}_embedded"
                            )
                        } else {
                            emptyList()
                        }

                        val pageBitmap = renderPageForOcr(
                            inputFile = inputFile,
                            pdfBoxRenderer = pdfBoxRenderer,
                            page = doc.getPage(pageIndex),
                            pageIndex = pageIndex,
                            targetDpi = minOf(spec.targetDpi, 180)
                        ) ?: return@withContext RawOperationOutput.Failed(
                            ProcessingError.ExecutionFailure(
                                "Failed to render page ${pageIndex + 1} for language detection."
                            )
                        )

                        val detection = try {
                            ocrEngine.detectPageScripts(
                                OcrScriptDetectionRequest(
                                    pageIndex = pageIndex,
                                    tessdataParentPath = tessdataParentPath,
                                    imageHandle = AndroidBitmapOcrImageHandle(pageBitmap),
                                    installedModelCodes = installedCodes
                                )
                            )
                        } finally {
                            if (!pageBitmap.isRecycled) {
                                pageBitmap.recycle()
                            }
                        }

                        val combinedForPage = (detection.detectedScripts + pageEmbeddedScripts)
                            .groupBy { it.scriptName }
                            .values
                            .map { g -> g.maxBy { it.confidence } }
                            .sortedByDescending { it.confidence }

                        if (combinedForPage.isNotEmpty()) {
                            perPageDetected[pageIndex] = combinedForPage
                            allDetectedScripts.addAll(combinedForPage)
                        } else {
                            uncertainPages.add(pageIndex)
                            detection.uncertaintyReason?.let { uncertaintyReasons.add(it) }
                        }
                    }

                    // Aggregate confident document-level scripts
                    val mergedDocScripts = (allDetectedScripts + docEmbeddedScripts)
                        .groupBy { it.scriptName }
                        .values
                        .map { g -> g.maxBy { it.confidence } }
                        .sortedByDescending { it.confidence }

                    if (mergedDocScripts.isEmpty()) {
                        return@withContext RawOperationOutput.Failed(
                            ProcessingError.OcrDetectionUncertain(
                                userMessage = uncertaintyReasons.firstOrNull()
                                    ?: "Could not reliably detect the language of this document automatically. Switch to manual selection to choose languages."
                            )
                        )
                    }

                    // Plan minimal models per page
                    val docFallbackModels = OcrAutoDetectionPipeline.planModelsForDetectedScripts(
                        detectedScripts = mergedDocScripts,
                        installedModelCodes = installedCodes
                    )

                    val allRequiredModels = LinkedHashMap<String, OcrModelDefinition>()
                    for (pageIndex in pagesNeedingOcr) {
                        val pageScripts = perPageDetected[pageIndex]
                        val plannedForPage = if (!pageScripts.isNullOrEmpty()) {
                            OcrAutoDetectionPipeline.planModelsForDetectedScripts(
                                detectedScripts = pageScripts,
                                installedModelCodes = installedCodes
                            )
                        } else {
                            docFallbackModels
                        }
                        perPagePlannedModels[pageIndex] = plannedForPage
                        plannedForPage.forEach { m -> allRequiredModels[m.code] = m }
                    }

                    val missingDetectedModels = modelManager.missingModels(allRequiredModels.values.toList())
                    if (missingDetectedModels.isNotEmpty()) {
                        val scriptSummary = mergedDocScripts.joinToString(", ") { it.scriptName }
                        val packNames = missingDetectedModels.joinToString(", ") { it.displayName }
                        return@withContext RawOperationOutput.Failed(
                            ProcessingError.MissingOcrModels(
                                missingModels = missingDetectedModels,
                                detectedScripts = mergedDocScripts,
                                requiresOsdDownload = false,
                                userMessage = "Detected $scriptSummary text. Download $packNames to continue."
                            )
                        )
                    }

                    lockedModelCodes.addAll(allRequiredModels.keys)
                    modelManager.markModelsInUse(request.requestId, lockedModelCodes)
                } else {
                    for (pageIndex in pagesNeedingOcr) {
                        perPagePlannedModels[pageIndex] = manualModels
                    }
                }

                // Allocate output target only once all pre-checks & model consents have passed
                val outputTarget = fileIo.allocateUniqueOutput(spec.outputBaseName, "ocr").getOrElse { ex ->
                    val err = (ex as? ProcessingException)?.processingError
                        ?: ProcessingError.ExecutionFailure("Unable to allocate output file.")
                    return@withContext RawOperationOutput.Failed(err)
                }
                outputTargetFile = outputTarget.file

                val fontBundle = textLayerWriter.createFontBundle(doc)
                val usedModels = LinkedHashMap<String, OcrModelDefinition>()

                var ocrProcessedPages = 0
                var embeddedPreservedPages = 0
                var blankOrEmptyPages = 0
                var totalRecognizedWords = 0
                val pageConfidences = mutableListOf<Float>()
                val verificationSampleTokens = mutableListOf<String>()

                val recognitionProgressStart = if (spec.languageMode == OcrLanguageMode.AUTO_DETECT) 0.28f else 0.08f
                val recognitionProgressSpan = 0.92f - recognitionProgressStart

                for (pageIndex in 0 until pageCount) {
                    currentCoroutineContext().ensureActive()

                    val pageProgress = recognitionProgressStart +
                        (pageIndex.toFloat() / pageCount.toFloat()) * recognitionProgressSpan

                    if (pageIndex !in pagesNeedingOcr) {
                        embeddedPreservedPages++
                        if (verificationSampleTokens.size < 4) {
                            extractVerificationToken(pageExistingTexts[pageIndex])?.let {
                                verificationSampleTokens.add(it)
                            }
                        }
                        continue
                    }

                    val modelsForPage = perPagePlannedModels[pageIndex].orEmpty()
                    modelsForPage.forEach { usedModels[it.code] = it }
                    val modelLabel = modelsForPage.joinToString(" + ") { it.displayName }

                    onProgress(
                        ProcessingProgress(
                            fraction = pageProgress.coerceIn(0f, 0.92f),
                            stageLabel = "Recognizing page ${pageIndex + 1} of $pageCount ($modelLabel)",
                            processedUnits = pageIndex,
                            totalUnits = pageCount
                        )
                    )

                    val pageBitmap = renderPageForOcr(
                        inputFile = inputFile,
                        pdfBoxRenderer = pdfBoxRenderer,
                        page = doc.getPage(pageIndex),
                        pageIndex = pageIndex,
                        targetDpi = spec.targetDpi
                    ) ?: return@withContext RawOperationOutput.Failed(
                        ProcessingError.ExecutionFailure(
                            "Failed to render page ${pageIndex + 1} for OCR recognition."
                        )
                    )

                    val ocrResult = try {
                        recognizePageWithModels(
                            pageIndex = pageIndex,
                            models = modelsForPage,
                            tessdataParentPath = tessdataParentPath,
                            imageHandle = AndroidBitmapOcrImageHandle(pageBitmap)
                        )
                    } finally {
                        if (!pageBitmap.isRecycled) {
                            pageBitmap.recycle()
                        }
                    }

                    currentCoroutineContext().ensureActive()

                    when (ocrResult) {
                        is OcrProcessingResult.Failure -> {
                            fileIo.deleteSafely(outputTargetFile)
                            return@withContext RawOperationOutput.Failed(
                                ProcessingError.ExecutionFailure(
                                    "OCR failed on page ${pageIndex + 1}: ${ocrResult.reason}"
                                )
                            )
                        }

                        is OcrProcessingResult.Success -> {
                            val pageResult = ocrResult.pageResult
                            ocrProcessedPages++
                            if (pageResult.words.isEmpty()) {
                                blankOrEmptyPages++
                            } else {
                                val embeddedCount = textLayerWriter.embedInvisibleTextLayer(
                                    document = doc,
                                    page = doc.getPage(pageIndex),
                                    pageResult = pageResult,
                                    fontBundle = fontBundle
                                )
                                totalRecognizedWords += embeddedCount
                                pageResult.averageConfidence?.let { pageConfidences.add(it) }
                                if (verificationSampleTokens.size < 6) {
                                    pageResult.words
                                        .map { it.text.trim() }
                                        .firstOrNull { token -> token.length >= 2 && token.none { it.isISOControl() } }
                                        ?.let { verificationSampleTokens.add(it) }
                                }
                            }
                        }
                    }
                }

                currentCoroutineContext().ensureActive()
                onProgress(
                    ProcessingProgress(
                        fraction = 0.94f,
                        stageLabel = "Saving searchable PDF",
                        processedUnits = pageCount,
                        totalUnits = pageCount
                    )
                )
                doc.save(outputTarget.file)

                val mergedDetected = allDetectedScripts
                    .groupBy { it.scriptName }
                    .values
                    .map { g -> g.maxBy { it.confidence } }
                    .sortedByDescending { it.confidence }

                val finalModels = if (usedModels.isNotEmpty()) {
                    usedModels.values.toList()
                } else {
                    manualModels
                }

                val uncertaintyNote = if (uncertainPages.isNotEmpty()) {
                    val pageNums = uncertainPages.map { it + 1 }.joinToString(", ")
                    "Automatic detection was uncertain on page(s) $pageNums; you can retry with manual language selection."
                } else {
                    null
                }

                val summary = OcrJobSummary(
                    mode = spec.languageMode,
                    appliedModels = finalModels,
                    detectedScripts = mergedDetected,
                    uncertainPages = uncertainPages,
                    uncertaintyNote = uncertaintyNote,
                    totalPages = pageCount,
                    ocrProcessedPages = ocrProcessedPages,
                    embeddedTextPreservedPages = embeddedPreservedPages,
                    blankOrEmptyPages = blankOrEmptyPages,
                    recognizedWordCount = totalRecognizedWords,
                    averageConfidence = if (pageConfidences.isNotEmpty()) pageConfidences.average().toFloat() else null
                )

                val requireSearchableText = totalRecognizedWords > 0 || embeddedPreservedPages > 0
                val verificationSpec = OutputVerificationSpec(
                    expectedDocumentType = DocumentType.PDF,
                    minOutputBytes = 100L,
                    requireReadableHeader = true,
                    expectedMinPageCount = pageCount,
                    expectedOutputFileCount = 1,
                    perOutputChecks = listOf(
                        ExpectedOutputCheck(
                            expectedPageCount = pageCount,
                            expectedPageRotations = expectedRotations,
                            expectedPageDimensions = expectedDimensions,
                            requireSearchableTextLayer = requireSearchableText,
                            expectedSearchableTokens = verificationSampleTokens.distinct()
                        )
                    )
                )

                RawOperationOutput.Produced(
                    outputUriReferences = listOf(outputTarget.uriReference),
                    candidates = listOf(
                        ProducedArtifactCandidate(
                            uriReference = outputTarget.uriReference,
                            fileName = outputTarget.fileName
                        )
                    ),
                    resolvedVerificationSpec = verificationSpec,
                    ocrSummary = summary,
                    cleanupOnVerificationFailure = { fileIo.deleteSafely(outputTarget.file) }
                )
            }
        } catch (ce: CancellationException) {
            fileIo.deleteSafely(outputTargetFile)
            throw ce
        } catch (_: InvalidPasswordException) {
            fileIo.deleteSafely(outputTargetFile)
            RawOperationOutput.Failed(ProcessingError.PasswordProtected())
        } catch (_: IOException) {
            fileIo.deleteSafely(outputTargetFile)
            RawOperationOutput.Failed(
                ProcessingError.CorruptedPdf("The selected PDF is corrupted or could not be opened for OCR.")
            )
        } catch (t: Throwable) {
            fileIo.deleteSafely(outputTargetFile)
            logger.error("OcrPdfOperation", "OCR failed unexpectedly: ${t::class.simpleName}")
            RawOperationOutput.Failed(
                ProcessingError.ExecutionFailure("OCR processing failed: ${t.message ?: t::class.simpleName}")
            )
        } finally {
            modelManager.releaseModelsInUse(request.requestId)
            fileIo.deleteSafely(workDir)
        }
    }

    /**
     * Runs recognition for a page using the planned models and deduplicates any spatially overlapping
     * word detections in visual reading order.
     */
    private suspend fun recognizePageWithModels(
        pageIndex: Int,
        models: List<OcrModelDefinition>,
        tessdataParentPath: String,
        imageHandle: AndroidBitmapOcrImageHandle
    ): OcrProcessingResult {
        val result = ocrEngine.recognizePage(
            OcrProcessingRequest(
                pageIndex = pageIndex,
                models = models,
                tessdataParentPath = tessdataParentPath,
                imageHandle = imageHandle
            )
        )
        return when (result) {
            is OcrProcessingResult.Failure -> result
            is OcrProcessingResult.Success -> {
                val deduped: OcrPageResult = OcrAutoDetectionPipeline.deduplicateAndMergeWords(
                    pageIndex = pageIndex,
                    passWordLists = listOf(result.pageResult.words),
                    detectedScripts = result.pageResult.detectedScripts,
                    appliedModelCodes = models.map { it.code }
                )
                OcrProcessingResult.Success(deduped)
            }
        }
    }

    private fun buildFallbackSpec(
        request: ProcessingRequest,
        fileName: String
    ): PdfOperationSpec.OcrPdfSpec {
        val rawLangs = request.configuration.parameters["languages"]
            ?.split("+", ",")
            ?.map { it.trim() }
            ?.filter { it.isNotEmpty() }
            .orEmpty()
        val mode = if (rawLangs.isNotEmpty()) OcrLanguageMode.MANUAL else OcrLanguageMode.AUTO_DETECT
        return PdfOperationSpec.OcrPdfSpec(
            languageMode = mode,
            manualLanguageCodes = rawLangs,
            forceReOcrEmbeddedPages = request.configuration.parameters["force_reocr"]
                ?.equals("true", ignoreCase = true) == true,
            outputBaseName = request.configuration.outputFileNameHint
                ?: "${fileName.substringBeforeLast('.')}_searchable"
        )
    }

    private fun renderPageForOcr(
        inputFile: File,
        pdfBoxRenderer: PDFRenderer,
        page: com.tom_roush.pdfbox.pdmodel.PDPage,
        pageIndex: Int,
        targetDpi: Int
    ): Bitmap? {
        val box = page.cropBox ?: page.mediaBox
        val rot = AndroidPdfFileIo.normalizeRotation(page.rotation)
        val visualW = if (rot == 90 || rot == 270) box.height else box.width
        val visualH = if (rot == 90 || rot == 270) box.width else box.height
        val scaleForDpi = (targetDpi.toFloat() / 72f).coerceIn(1.25f, 4.0f)
        val longestSideAtDpi = max(visualW, visualH) * scaleForDpi
        val boundedScale = if (longestSideAtDpi > MAX_OCR_DIMENSION_PX) {
            scaleForDpi * (MAX_OCR_DIMENSION_PX / longestSideAtDpi)
        } else {
            scaleForDpi
        }

        val nativeBitmap = runCatching {
            ParcelFileDescriptor.open(inputFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    if (pageIndex !in 0 until renderer.pageCount) return@runCatching null
                    renderer.openPage(pageIndex).use { rPage ->
                        val targetW = (rPage.width * boundedScale).roundToInt().coerceIn(320, MAX_OCR_DIMENSION_PX)
                        val targetH = (rPage.height * boundedScale).roundToInt().coerceIn(320, MAX_OCR_DIMENSION_PX)
                        val bmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
                        Canvas(bmp).drawColor(Color.WHITE)
                        rPage.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        bmp
                    }
                }
            }
        }.getOrNull()

        if (nativeBitmap != null) return nativeBitmap

        return runCatching {
            val effectiveDpi = (boundedScale * 72f).coerceIn(96f, 260f)
            pdfBoxRenderer.renderImageWithDPI(pageIndex, effectiveDpi, ImageType.ARGB)
        }.onFailure { t ->
            logger.warn("OcrPdfOperation", "Page render fallback failed on page ${pageIndex + 1}: ${t::class.simpleName}")
        }.getOrNull()
    }

    private fun extractVerificationToken(text: String): String? {
        return text
            .split(Regex("\\s+"))
            .map { it.trim() }
            .firstOrNull { token -> token.length >= 2 && token.any { it.isLetterOrDigit() } }
    }

    companion object {
        const val MIN_EMBEDDED_NON_WHITESPACE_CHARS = 12
        private const val MAX_OCR_DIMENSION_PX = 2000

        fun hasMeaningfulEmbeddedText(rawText: String): Boolean {
            val nonWhitespaceCount = rawText.count { !it.isWhitespace() && !it.isISOControl() }
            return nonWhitespaceCount >= MIN_EMBEDDED_NON_WHITESPACE_CHARS
        }
    }
}
