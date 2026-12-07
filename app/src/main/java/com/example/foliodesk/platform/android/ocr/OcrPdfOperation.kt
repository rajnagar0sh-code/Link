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
import com.example.foliodesk.core.shared.ocr.HandwritingOcrProvider
import com.example.foliodesk.core.shared.ocr.HandwritingRecognitionRequest
import com.example.foliodesk.core.shared.ocr.HandwritingRecognitionResult
import com.example.foliodesk.core.shared.ocr.OcrAutoDetectionPipeline
import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import com.example.foliodesk.core.shared.ocr.OcrDetectedScript
import com.example.foliodesk.core.shared.ocr.OcrDocumentInspection
import com.example.foliodesk.core.shared.ocr.OcrJobSummary
import com.example.foliodesk.core.shared.ocr.OcrLanguageCatalog
import com.example.foliodesk.core.shared.ocr.OcrLanguageMode
import com.example.foliodesk.core.shared.ocr.OcrMixedContentMerger
import com.example.foliodesk.core.shared.ocr.OcrModelDefinition
import com.example.foliodesk.core.shared.ocr.OcrModelManager
import com.example.foliodesk.core.shared.ocr.OcrPageContentClassification
import com.example.foliodesk.core.shared.ocr.OcrPageResult
import com.example.foliodesk.core.shared.ocr.OcrProcessingEngine
import com.example.foliodesk.core.shared.ocr.OcrProcessingRequest
import com.example.foliodesk.core.shared.ocr.OcrProcessingResult
import com.example.foliodesk.core.shared.ocr.OcrScriptDetectionRequest
import com.example.foliodesk.core.shared.ocr.OcrTextWord
import com.example.foliodesk.core.shared.ocr.UnavailableHandwritingOcrProvider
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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Full-page, mixed-content, region-aware OCR PDF processing operation wired into the shared
 * `DefaultProcessingEngine`.
 *
 * Phase 3.2 capabilities:
 * - Inspects EVERY page for BOTH embedded digital text (with upright normalized bounding boxes)
 *   AND embedded image / non-searchable visual regions (screenshots, scanned insets, photos,
 *   form-XObject images, inline images).
 * - Never skips an image-based text region just because the same page also has selectable digital text.
 * - Runs region-level OCR on candidate image regions (with decorative-image filtering and clean
 *   full-page fallback when tight bounds cannot be isolated), geometrically deduplicates OCR words
 *   against existing embedded digital text via [OcrMixedContentMerger], preserves all original
 *   digital text untouched, and embeds ONLY newly recognized non-overlapping OCR words.
 * - Integrates a replaceable [HandwritingOcrProvider] contract (defaulting honestly to
 *   [UnavailableHandwritingOcrProvider] so Tesseract is never misrepresented as a handwriting engine).
 * - Preserves original PDF visuals, page count, dimensions, cropBox, and rotations; recycles
 *   all bitmaps deterministically; cleans up temporary/partial files on error or cancellation.
 */
class OcrPdfOperation(
    private val context: Context,
    private val fileIo: PdfFileIo,
    private val modelManager: OcrModelManager,
    private val ocrEngine: OcrProcessingEngine,
    private val textLayerWriter: SearchablePdfTextLayerWriter,
    private val logger: DiagnosticLogger,
    private val regionAnalyzer: PdfPageRegionAnalyzer = PdfPageRegionAnalyzer(),
    private val handwritingProvider: HandwritingOcrProvider = UnavailableHandwritingOcrProvider()
) : PdfOperation {

    override val toolId: String = Phase1ToolCatalog.TOOL_OCR_PDF
    override val supportedExecutionModes: Set<ExecutionMode> = setOf(ExecutionMode.LOCAL)

    val handwritingDescriptor
        get() = handwritingProvider.descriptor

    /**
     * Inspects a PDF before running OCR to report pure digital pages, fully scanned pages,
     * AND mixed-content pages (containing both embedded text and candidate image regions),
     * plus scripts observed in embedded text.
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
                    val embeddedOnlyPages = mutableSetOf<Int>()
                    val scannedPages = mutableSetOf<Int>()
                    val mixedContentPages = mutableSetOf<Int>()
                    var detectedRegions = 0
                    val embeddedTextAccumulator = StringBuilder()

                    for (i in 0 until pageCount) {
                        val analysis = regionAnalyzer.analyzePage(
                            document = doc,
                            pageIndex = i,
                            meaningfulTextCharThreshold = MIN_EMBEDDED_NON_WHITESPACE_CHARS
                        )
                        if (analysis.embeddedFullText.isNotBlank() && embeddedTextAccumulator.length < 4000) {
                            embeddedTextAccumulator.append(analysis.embeddedFullText).append('\n')
                        }
                        when (analysis.classification) {
                            OcrPageContentClassification.PURE_DIGITAL -> embeddedOnlyPages.add(i)
                            OcrPageContentClassification.MIXED_CONTENT -> {
                                mixedContentPages.add(i)
                                detectedRegions += max(1, analysis.candidateImageRegions.size)
                            }
                            OcrPageContentClassification.FULL_SCANNED,
                            OcrPageContentClassification.BLANK_OR_IMAGE_ONLY -> scannedPages.add(i)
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
                            embeddedTextPageIndices = embeddedOnlyPages,
                            scannedPageIndices = scannedPages,
                            embeddedDetectedScripts = detectedEmbeddedScripts,
                            mixedContentPageIndices = mixedContentPages,
                            detectedImageRegionCount = detectedRegions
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

        val spec = request.operationSpec as? PdfOperationSpec.OcrPdfSpec
            ?: buildFallbackSpec(request, input.metadata.fileName)

        // Manual mode upfront model validation (never triggers silent downloads)
        val manualModels = if (spec.languageMode == OcrLanguageMode.MANUAL) {
            OcrLanguageCatalog.resolveRecognitionModels(spec.manualLanguageCodes)
        } else {
            emptyList()
        }

        if (spec.languageMode == OcrLanguageMode.MANUAL) {
            if (manualModels.isEmpty()) {
                return@withContext RawOperationOutput.Failed(
                    ProcessingError.EmptySelection("Choose at least one OCR language before starting recognition.")
                )
            }
            val missing = modelManager.missingModels(manualModels)
            if (missing.isNotEmpty()) {
                val names = missing.joinToString(", ") { it.displayName }
                return@withContext RawOperationOutput.Failed(
                    ProcessingError.MissingOcrModels(
                        missingModels = missing,
                        requiresOsdDownload = false,
                        userMessage = "Download $names to recognize this document offline."
                    )
                )
            }
        }

        val workDir = fileIo.createWorkDirectory("ocr_${request.requestId}")
        var outputTargetFile: File? = null
        val lockedModelCodes = LinkedHashSet<String>()

        try {
            currentCoroutineContext().ensureActive()
            if (manualModels.isNotEmpty()) {
                lockedModelCodes.addAll(manualModels.map { it.code })
                modelManager.markModelsInUse(request.requestId, lockedModelCodes)
            }

            onProgress(
                ProcessingProgress(
                    fraction = 0.03f,
                    stageLabel = "Inspecting document pages & image regions"
                )
            )

            val inputFile = fileIo.materializeInput(input.uriReference, workDir, "ocr_input").getOrElse { ex ->
                val err = (ex as? ProcessingException)?.processingError
                    ?: ProcessingError.FileAccessDenied("Unable to read source PDF for OCR.")
                return@withContext RawOperationOutput.Failed(err)
            }

            PDDocument.load(inputFile, MemoryUsageSetting.setupTempFileOnly()).use { doc ->
                if (doc.isEncrypted) {
                    return@withContext RawOperationOutput.Failed(ProcessingError.PasswordProtected())
                }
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

                val pdfBoxRenderer = PDFRenderer(doc)
                val tessdataParentPath = modelManager.getTessdataParentDirectoryPath()

                // Phase 1: Full structural analysis of EVERY page (embedded text + embedded images +
                // supplementary vector/annotation signals), with bounded visual-ink refinement when signalled.
                val pageAnalyses = ArrayList<PdfPageOcrAnalysis>(pageCount)
                val pagesNeedingOcr = mutableListOf<Int>()
                val embeddedTextSample = StringBuilder()

                for (pageIndex in 0 until pageCount) {
                    currentCoroutineContext().ensureActive()
                    var analysis = regionAnalyzer.analyzePage(
                        document = doc,
                        pageIndex = pageIndex,
                        meaningfulTextCharThreshold = MIN_EMBEDDED_NON_WHITESPACE_CHARS
                    )
                    if (analysis.requiresVisualInkInspection && !spec.forceReOcrEmbeddedPages) {
                        val inspectBitmap = renderPageForOcr(
                            inputFile = inputFile,
                            pdfBoxRenderer = pdfBoxRenderer,
                            page = doc.getPage(pageIndex),
                            pageIndex = pageIndex,
                            targetDpi = minOf(spec.targetDpi, 160)
                        )
                        if (inspectBitmap != null) {
                            analysis = try {
                                regionAnalyzer.refineAnalysisWithRenderedPage(analysis, inspectBitmap)
                            } finally {
                                if (!inspectBitmap.isRecycled) {
                                    inspectBitmap.recycle()
                                }
                            }
                        }
                    }
                    pageAnalyses.add(analysis)
                    if (analysis.embeddedFullText.isNotBlank() && embeddedTextSample.length < 4000) {
                        embeddedTextSample.append(analysis.embeddedFullText).append('\n')
                    }
                    if (analysis.needsOcr || spec.forceReOcrEmbeddedPages) {
                        pagesNeedingOcr.add(pageIndex)
                    }
                }

                // Phase 2: In AUTO_DETECT mode, detect scripts per page/region and verify required models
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

                        val analysis = pageAnalyses[pageIndex]
                        val pageEmbeddedScripts = if (analysis.hasMeaningfulEmbeddedText) {
                            OcrAutoDetectionPipeline.detectScriptsFromUnicodeText(
                                text = analysis.embeddedFullText,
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

                        val detectedFromImage = mutableListOf<OcrDetectedScript>()
                        var regionUncertaintyReason: String? = null
                        try {
                            val runRegionDetection = analysis.classification == OcrPageContentClassification.MIXED_CONTENT &&
                                !spec.forceReOcrEmbeddedPages &&
                                !analysis.requiresFullPageFallback &&
                                analysis.candidateImageRegions.isNotEmpty()

                            if (runRegionDetection) {
                                for (region in analysis.candidateImageRegions) {
                                    currentCoroutineContext().ensureActive()
                                    val cropInfo = cropBitmapRegion(pageBitmap, region.boundingBox) ?: continue
                                    try {
                                        if (!regionAnalyzer.hasLikelyTextContent(cropInfo.bitmap)) {
                                            continue
                                        }
                                        val det = ocrEngine.detectPageScripts(
                                            OcrScriptDetectionRequest(
                                                pageIndex = pageIndex,
                                                tessdataParentPath = tessdataParentPath,
                                                imageHandle = AndroidBitmapOcrImageHandle(cropInfo.bitmap),
                                                installedModelCodes = installedCodes
                                            )
                                        )
                                        detectedFromImage.addAll(det.detectedScripts)
                                        if (det.detectedScripts.isEmpty() && regionUncertaintyReason == null) {
                                            regionUncertaintyReason = det.uncertaintyReason
                                        }
                                    } finally {
                                        if (!cropInfo.bitmap.isRecycled) {
                                            cropInfo.bitmap.recycle()
                                        }
                                    }
                                }
                            } else {
                                val det = ocrEngine.detectPageScripts(
                                    OcrScriptDetectionRequest(
                                        pageIndex = pageIndex,
                                        tessdataParentPath = tessdataParentPath,
                                        imageHandle = AndroidBitmapOcrImageHandle(pageBitmap),
                                        installedModelCodes = installedCodes
                                    )
                                )
                                detectedFromImage.addAll(det.detectedScripts)
                                regionUncertaintyReason = det.uncertaintyReason
                            }
                        } finally {
                            if (!pageBitmap.isRecycled) {
                                pageBitmap.recycle()
                            }
                        }

                        val combinedForPage = (detectedFromImage + pageEmbeddedScripts)
                            .groupBy { it.scriptName }
                            .values
                            .map { g -> g.maxBy { it.confidence } }
                            .sortedByDescending { it.confidence }

                        if (combinedForPage.isNotEmpty()) {
                            perPageDetected[pageIndex] = combinedForPage
                            allDetectedScripts.addAll(combinedForPage)
                        } else {
                            uncertainPages.add(pageIndex)
                            regionUncertaintyReason?.let { uncertaintyReasons.add(it) }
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
                var mixedContentPagesProcessed = 0
                var regionsOcrProcessed = 0
                var duplicateEmbeddedWordsSkipped = 0
                var embeddedPreservedPages = 0
                var blankOrEmptyPages = 0
                var totalRecognizedWords = 0
                val pageConfidences = mutableListOf<Float>()
                val verificationSampleTokens = mutableListOf<String>()

                val recognitionProgressStart = if (spec.languageMode == OcrLanguageMode.AUTO_DETECT) 0.28f else 0.08f
                val recognitionProgressSpan = 0.92f - recognitionProgressStart

                for (pageIndex in 0 until pageCount) {
                    currentCoroutineContext().ensureActive()

                    val analysis = pageAnalyses[pageIndex]
                    val pageProgress = recognitionProgressStart +
                        (pageIndex.toFloat() / pageCount.toFloat()) * recognitionProgressSpan

                    // Pure digital page with no candidate image regions (and force re-OCR off): preserve untouched
                    if (pageIndex !in pagesNeedingOcr) {
                        embeddedPreservedPages++
                        if (verificationSampleTokens.size < 8) {
                            extractVerificationToken(analysis.embeddedFullText)?.let {
                                verificationSampleTokens.add(it)
                            }
                        }
                        continue
                    }

                    val modelsForPage = perPagePlannedModels[pageIndex].orEmpty()
                    modelsForPage.forEach { usedModels[it.code] = it }
                    val modelLabel = modelsForPage.joinToString(" + ") { it.displayName }

                    val isMixedRegionPage = analysis.classification == OcrPageContentClassification.MIXED_CONTENT &&
                        !spec.forceReOcrEmbeddedPages

                    onProgress(
                        ProcessingProgress(
                            fraction = pageProgress.coerceIn(0f, 0.92f),
                            stageLabel = if (isMixedRegionPage) {
                                "Recognizing image regions on page ${pageIndex + 1} of $pageCount ($modelLabel)"
                            } else {
                                "Recognizing page ${pageIndex + 1} of $pageCount ($modelLabel)"
                            },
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

                    val rawRecognizedWords = mutableListOf<OcrTextWord>()
                    val pageResultConfidences = mutableListOf<Float>()
                    var pageFailureReason: String? = null

                    try {
                        val useTightRegions = isMixedRegionPage &&
                            !analysis.requiresFullPageFallback &&
                            analysis.candidateImageRegions.isNotEmpty()

                        if (useTightRegions) {
                            for (region in analysis.candidateImageRegions) {
                                currentCoroutineContext().ensureActive()
                                val cropInfo = cropBitmapRegion(pageBitmap, region.boundingBox) ?: continue
                                try {
                                    // Avoid wasting OCR on flat decorative banners / blank rectangles
                                    if (!regionAnalyzer.hasLikelyTextContent(cropInfo.bitmap)) {
                                        continue
                                    }
                                    regionsOcrProcessed++
                                    when (
                                        val regionRes = recognizePageWithModels(
                                            pageIndex = pageIndex,
                                            models = modelsForPage,
                                            tessdataParentPath = tessdataParentPath,
                                            imageHandle = AndroidBitmapOcrImageHandle(cropInfo.bitmap)
                                        )
                                    ) {
                                        is OcrProcessingResult.Failure -> {
                                            pageFailureReason = regionRes.reason
                                            break
                                        }
                                        is OcrProcessingResult.Success -> {
                                            val remapped = OcrMixedContentMerger.remapRegionWordsToPage(
                                                regionWords = regionRes.pageResult.words,
                                                regionBox = cropInfo.paddedNormalizedBox
                                            )
                                            if (remapped.isNotEmpty()) {
                                                rawRecognizedWords.addAll(remapped)
                                                regionRes.pageResult.averageConfidence?.let { pageResultConfidences.add(it) }
                                            } else {
                                                val hwWords = tryHandwritingFallback(
                                                    pageIndex = pageIndex,
                                                    bitmap = cropInfo.bitmap,
                                                    regionBox = cropInfo.paddedNormalizedBox,
                                                    preferredLanguages = modelsForPage.map { it.code }
                                                )
                                                if (hwWords.isNotEmpty()) {
                                                    rawRecognizedWords.addAll(hwWords)
                                                }
                                            }
                                        }
                                    }
                                } finally {
                                    if (!cropInfo.bitmap.isRecycled) {
                                        cropInfo.bitmap.recycle()
                                    }
                                }
                            }
                        } else {
                            // Full-page OCR (for scanned pages, force re-OCR, or mixed-content fallback)
                            regionsOcrProcessed++
                            when (
                                val fullRes = recognizePageWithModels(
                                    pageIndex = pageIndex,
                                    models = modelsForPage,
                                    tessdataParentPath = tessdataParentPath,
                                    imageHandle = AndroidBitmapOcrImageHandle(pageBitmap)
                                )
                            ) {
                                is OcrProcessingResult.Failure -> {
                                    pageFailureReason = fullRes.reason
                                }
                                is OcrProcessingResult.Success -> {
                                    if (fullRes.pageResult.words.isNotEmpty()) {
                                        rawRecognizedWords.addAll(fullRes.pageResult.words)
                                        fullRes.pageResult.averageConfidence?.let { pageResultConfidences.add(it) }
                                    } else {
                                        val hwWords = tryHandwritingFallback(
                                            pageIndex = pageIndex,
                                            bitmap = pageBitmap,
                                            regionBox = OcrBoundingBox(0f, 0f, 1f, 1f),
                                            preferredLanguages = modelsForPage.map { it.code }
                                        )
                                        if (hwWords.isNotEmpty()) {
                                            rawRecognizedWords.addAll(hwWords)
                                        }
                                    }
                                }
                            }
                        }
                    } finally {
                        if (!pageBitmap.isRecycled) {
                            pageBitmap.recycle()
                        }
                    }

                    currentCoroutineContext().ensureActive()

                    if (pageFailureReason != null) {
                        fileIo.deleteSafely(outputTargetFile)
                        return@withContext RawOperationOutput.Failed(
                            ProcessingError.ExecutionFailure(
                                "OCR failed on page ${pageIndex + 1}: $pageFailureReason"
                            )
                        )
                    }

                    // Geometrically deduplicate against existing embedded digital text on mixed pages
                    val mergeResult = OcrMixedContentMerger.mergeAndDeduplicate(
                        ocrWords = rawRecognizedWords,
                        embeddedWords = if (isMixedRegionPage) analysis.embeddedWordBoxes else emptyList(),
                        allowReplaceEmbedded = spec.forceReOcrEmbeddedPages
                    )
                    duplicateEmbeddedWordsSkipped += mergeResult.duplicateEmbeddedWordsSkipped

                    ocrProcessedPages++
                    if (isMixedRegionPage) {
                        mixedContentPagesProcessed++
                        embeddedPreservedPages++
                        if (verificationSampleTokens.size < 8) {
                            extractVerificationToken(analysis.embeddedFullText)?.let {
                                verificationSampleTokens.add(it)
                            }
                        }
                    }

                    val wordsToEmbed = mergeResult.newOcrWordsToEmbed
                    if (wordsToEmbed.isEmpty()) {
                        if (!isMixedRegionPage) {
                            blankOrEmptyPages++
                        }
                    } else {
                        val builtLines = OcrMixedContentMerger.buildLinesFromWords(wordsToEmbed)
                        val wordConfs = wordsToEmbed.mapNotNull { it.confidence }
                        val pageResultToEmbed = OcrPageResult(
                            pageIndex = pageIndex,
                            fullText = builtLines.joinToString("\n") { it.text }.ifBlank {
                                wordsToEmbed.joinToString(" ") { it.text }
                            },
                            words = wordsToEmbed,
                            lines = builtLines,
                            averageConfidence = if (pageResultConfidences.isNotEmpty()) {
                                pageResultConfidences.average().toFloat()
                            } else if (wordConfs.isNotEmpty()) {
                                wordConfs.average().toFloat()
                            } else {
                                null
                            },
                            detectedScripts = allDetectedScripts.distinctBy { it.scriptName },
                            appliedModelCodes = modelsForPage.map { it.code }
                        )
                        val embeddedCount = textLayerWriter.embedInvisibleTextLayer(
                            document = doc,
                            page = doc.getPage(pageIndex),
                            pageResult = pageResultToEmbed,
                            fontBundle = fontBundle
                        )
                        totalRecognizedWords += embeddedCount
                        pageResultToEmbed.averageConfidence?.let { pageConfidences.add(it) }
                        if (verificationSampleTokens.size < 10) {
                            wordsToEmbed
                                .map { it.text.trim() }
                                .firstOrNull { token -> token.length >= 2 && token.none { it.isISOControl() } }
                                ?.let { verificationSampleTokens.add(it) }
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

                val hwDesc = handwritingProvider.descriptor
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
                    averageConfidence = if (pageConfidences.isNotEmpty()) pageConfidences.average().toFloat() else null,
                    mixedContentPagesProcessed = mixedContentPagesProcessed,
                    regionsOcrProcessed = regionsOcrProcessed,
                    duplicateEmbeddedWordsSkipped = duplicateEmbeddedWordsSkipped,
                    handwritingSupported = hwDesc.isAvailableOffline,
                    handwritingStatusNote = hwDesc.statusSummary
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
     * Invokes the optional [handwritingProvider] only when a real offline handwriting engine is
     * installed and ready. Never pretends Tesseract supports handwriting recognition.
     */
    private suspend fun tryHandwritingFallback(
        pageIndex: Int,
        bitmap: Bitmap,
        regionBox: OcrBoundingBox,
        preferredLanguages: List<String>
    ): List<OcrTextWord> {
        if (!handwritingProvider.descriptor.isAvailableOffline) return emptyList()
        if (!handwritingProvider.isReadyForLanguages(preferredLanguages)) return emptyList()

        return when (
            val hwResult = handwritingProvider.recognizeHandwritingRegion(
                HandwritingRecognitionRequest(
                    pageIndex = pageIndex,
                    regionBoundingBox = regionBox,
                    regionBitmap = bitmap,
                    imageWidthPx = bitmap.width,
                    imageHeightPx = bitmap.height,
                    preferredLanguageCodes = preferredLanguages
                )
            )
        ) {
            is HandwritingRecognitionResult.Recognized -> {
                if (regionBox.left <= 0.001f && regionBox.top <= 0.001f &&
                    regionBox.right >= 0.999f && regionBox.bottom >= 0.999f
                ) {
                    hwResult.words
                } else {
                    OcrMixedContentMerger.remapRegionWordsToPage(hwResult.words, regionBox)
                }
            }
            is HandwritingRecognitionResult.Unsupported,
            is HandwritingRecognitionResult.MissingModels,
            is HandwritingRecognitionResult.Failed -> emptyList()
        }
    }

    private data class CroppedRegionBitmap(
        val bitmap: Bitmap,
        val paddedNormalizedBox: OcrBoundingBox
    )

    private fun cropBitmapRegion(
        pageBitmap: Bitmap,
        regionBox: OcrBoundingBox,
        paddingPx: Int = 6
    ): CroppedRegionBitmap? {
        val bw = pageBitmap.width
        val bh = pageBitmap.height
        if (bw <= 4 || bh <= 4) return null

        val clamped = regionBox.clamped()
        if (!clamped.isValid) return null

        val leftPx = (floor(clamped.left * bw).toInt() - paddingPx).coerceIn(0, bw - 1)
        val topPx = (floor(clamped.top * bh).toInt() - paddingPx).coerceIn(0, bh - 1)
        val rightPx = (ceil(clamped.right * bw).toInt() + paddingPx).coerceIn(leftPx + 1, bw)
        val bottomPx = (ceil(clamped.bottom * bh).toInt() + paddingPx).coerceIn(topPx + 1, bh)

        val cropW = rightPx - leftPx
        val cropH = bottomPx - topPx
        if (cropW < 16 || cropH < 12) return null

        val crop = runCatching {
            Bitmap.createBitmap(pageBitmap, leftPx, topPx, cropW, cropH)
        }.getOrNull() ?: return null

        val paddedNorm = OcrBoundingBox(
            left = leftPx.toFloat() / bw.toFloat(),
            top = topPx.toFloat() / bh.toFloat(),
            right = rightPx.toFloat() / bw.toFloat(),
            bottom = bottomPx.toFloat() / bh.toFloat()
        ).clamped()

        return CroppedRegionBitmap(bitmap = crop, paddedNormalizedBox = paddedNorm)
    }

    /**
     * Runs recognition for a page or region using the planned models and deduplicates any spatially
     * overlapping word detections in visual reading order.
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
