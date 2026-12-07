package com.example.foliodesk.platform.android.conversion

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.model.ExecutionMode
import com.example.foliodesk.core.shared.domain.registry.Phase1ToolCatalog
import com.example.foliodesk.core.shared.ocr.OcrAutoDetectionPipeline
import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import com.example.foliodesk.core.shared.ocr.OcrCandidateRegion
import com.example.foliodesk.core.shared.ocr.OcrDetectedScript
import com.example.foliodesk.core.shared.ocr.OcrJobSummary
import com.example.foliodesk.core.shared.ocr.OcrLanguageCatalog
import com.example.foliodesk.core.shared.ocr.OcrLanguageMode
import com.example.foliodesk.core.shared.ocr.OcrMixedContentMerger
import com.example.foliodesk.core.shared.ocr.OcrModelDefinition
import com.example.foliodesk.core.shared.ocr.OcrModelManager
import com.example.foliodesk.core.shared.ocr.OcrPageContentClassification
import com.example.foliodesk.core.shared.ocr.OcrProcessingEngine
import com.example.foliodesk.core.shared.ocr.OcrProcessingRequest
import com.example.foliodesk.core.shared.ocr.OcrProcessingResult
import com.example.foliodesk.core.shared.ocr.OcrScriptDetectionRequest
import com.example.foliodesk.core.shared.ocr.OcrTextWord
import com.example.foliodesk.core.shared.processing.ArtifactFormat
import com.example.foliodesk.core.shared.processing.ConversionSummary
import com.example.foliodesk.core.shared.processing.ExpectedOutputCheck
import com.example.foliodesk.core.shared.processing.OperationSpecValidator
import com.example.foliodesk.core.shared.processing.OutputVerificationSpec
import com.example.foliodesk.core.shared.processing.PdfOperation
import com.example.foliodesk.core.shared.processing.PdfToTxtSpec
import com.example.foliodesk.core.shared.processing.ProcessingError
import com.example.foliodesk.core.shared.processing.ProcessingProgress
import com.example.foliodesk.core.shared.processing.ProcessingRequest
import com.example.foliodesk.core.shared.processing.ProducedArtifactCandidate
import com.example.foliodesk.core.shared.processing.RawOperationOutput
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.example.foliodesk.platform.android.ocr.AndroidBitmapOcrImageHandle
import com.example.foliodesk.platform.android.ocr.OcrPdfOperation
import com.example.foliodesk.platform.android.ocr.PdfPageOcrAnalysis
import com.example.foliodesk.platform.android.ocr.PdfPageRegionAnalyzer
import com.example.foliodesk.platform.android.processing.AndroidPdfFileIo
import com.example.foliodesk.platform.android.processing.PdfFileIo
import com.example.foliodesk.platform.android.processing.ProcessingException
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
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
import java.nio.charset.StandardCharsets
import kotlin.math.ceil
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Offline PDF-to-TXT extraction engine.
 *
 * - Extracts embedded Unicode text directly from digital PDFs and searchable OCR PDFs without duplication.
 * - Reuses [PdfPageRegionAnalyzer] and [OcrMixedContentMerger] to detect BOTH fully scanned pages
 *   AND mixed-content pages (digital text + text-bearing images, screenshots, or visual-ink regions),
 *   extracting every valid candidate region (no `.take(4)` cap) and merging with embedded digital text
 *   in natural visual reading order without duplicating existing digital text.
 * - Skips decorative-only images/vectors cleanly so digital PDFs with logos or borders do not
 *   spuriously require OCR models.
 * - Preserves exact page order and full UTF-8 Unicode scripts (Bengali, Hindi, English, etc.).
 */
class PdfToTxtOperation(
    private val fileIo: PdfFileIo,
    private val modelManager: OcrModelManager?,
    private val ocrEngine: OcrProcessingEngine?,
    private val logger: DiagnosticLogger,
    private val regionAnalyzer: PdfPageRegionAnalyzer = PdfPageRegionAnalyzer()
) : PdfOperation {

    override val toolId: String = Phase1ToolCatalog.TOOL_PDF_TO_TXT
    override val supportedExecutionModes: Set<ExecutionMode> = setOf(ExecutionMode.LOCAL)

    override suspend fun execute(
        request: ProcessingRequest,
        onProgress: suspend (ProcessingProgress) -> Unit
    ): RawOperationOutput = withContext(Dispatchers.IO) {
        fileIo.ensureInitialized()

        val input = request.inputs.firstOrNull()
            ?: return@withContext RawOperationOutput.Failed(
                ProcessingError.EmptySelection("Select a PDF document to extract text.")
            )

        val spec = (request.operationSpec as? PdfToTxtSpec) ?: PdfToTxtSpec(
            outputBaseName = request.configuration.outputFileNameHint
                ?: "${input.metadata.fileName.substringBeforeLast('.')}_text"
        )

        val workDir = fileIo.createWorkDirectory(request.requestId)
        var outputFile: File? = null
        val lockedModelCodes = mutableSetOf<String>()

        try {
            onProgress(ProcessingProgress(0.03f, "Opening source PDF"))
            val inputFile = fileIo.materializeInput(input.uriReference, workDir, "pdf_txt_src", "pdf").getOrElse { ex ->
                val err = (ex as? ProcessingException)?.processingError ?: ProcessingError.FileAccessDenied()
                return@withContext RawOperationOutput.Failed(err)
            }

            PDDocument.load(inputFile, MemoryUsageSetting.setupTempFileOnly()).use { doc ->
                val pageCount = doc.numberOfPages
                val validationError = OperationSpecValidator.validateForSourcePageCount(spec, pageCount)
                if (validationError != null) {
                    return@withContext RawOperationOutput.Failed(validationError)
                }

                val stripper = PDFTextStripper().apply { sortByPosition = true }
                val pdfBoxRenderer = PDFRenderer(doc)
                val embeddedTexts = ArrayList<String>(pageCount)
                val pageAnalyses = ArrayList<PdfPageOcrAnalysis>(pageCount)
                val ocrTargetPageIndices = mutableListOf<Int>()
                val digitalPageIndices = mutableSetOf<Int>()
                val mixedContentPageIndices = mutableSetOf<Int>()
                val embeddedSample = StringBuilder()

                val ocrAvailable = spec.enableOcrForScannedPages && modelManager != null && ocrEngine != null

                // Pass 1: Extract embedded text AND inspect each page for scanned / mixed-content regions
                for (i in 0 until pageCount) {
                    currentCoroutineContext().ensureActive()
                    onProgress(
                        ProcessingProgress(
                            fraction = (0.05f + (i.toFloat() / pageCount.toFloat()) * 0.30f).coerceIn(0.05f, 0.35f),
                            stageLabel = "Inspecting page ${i + 1} of $pageCount",
                            processedUnits = i,
                            totalUnits = pageCount
                        )
                    )

                    stripper.startPage = i + 1
                    stripper.endPage = i + 1
                    val raw = runCatching { stripper.getText(doc) }.getOrDefault("")
                    val cleaned = normalizeExtractedText(raw)
                    embeddedTexts.add(cleaned)

                    var analysis = regionAnalyzer.analyzePage(
                        document = doc,
                        pageIndex = i,
                        meaningfulTextCharThreshold = OcrPdfOperation.MIN_EMBEDDED_NON_WHITESPACE_CHARS
                    )

                    // Preserve short meaningful digital text (e.g., short title/number) without false OCR
                    // unless structural image/visual signals indicate mixed content
                    val hasAnyDigitalText = cleaned.isNotBlank()
                    if (hasAnyDigitalText &&
                        analysis.classification == OcrPageContentClassification.FULL_SCANNED &&
                        !analysis.hasEmbeddedImageResources &&
                        !analysis.requiresVisualInkInspection
                    ) {
                        analysis = analysis.copy(
                            classification = OcrPageContentClassification.PURE_DIGITAL,
                            hasMeaningfulEmbeddedText = true
                        )
                    } else if (hasAnyDigitalText &&
                        analysis.classification == OcrPageContentClassification.FULL_SCANNED &&
                        (analysis.hasEmbeddedImageResources || analysis.requiresVisualInkInspection)
                    ) {
                        analysis = analysis.copy(
                            classification = OcrPageContentClassification.MIXED_CONTENT,
                            hasMeaningfulEmbeddedText = true
                        )
                    }

                    // For mixed-content or visually-signalled pages, inspect the rendered page once
                    // so decorative-only images/vectors are skipped without spuriously requesting OCR models.
                    if (ocrAvailable && hasAnyDigitalText &&
                        (analysis.requiresVisualInkInspection || analysis.classification == OcrPageContentClassification.MIXED_CONTENT)
                    ) {
                        val inspectBmp = renderPageForOcr(
                            inputFile = inputFile,
                            pdfBoxRenderer = pdfBoxRenderer,
                            page = doc.getPage(i),
                            pageIndex = i,
                            targetDpi = minOf(spec.targetDpi, 160)
                        )
                        if (inspectBmp != null) {
                            try {
                                if (analysis.requiresVisualInkInspection) {
                                    analysis = regionAnalyzer.refineAnalysisWithRenderedPage(analysis, inspectBmp)
                                }
                                if (analysis.classification == OcrPageContentClassification.MIXED_CONTENT &&
                                    !analysis.requiresFullPageFallback &&
                                    analysis.candidateImageRegions.isNotEmpty()
                                ) {
                                    val textBearingRegions = filterTextBearingRegions(
                                        pageBitmap = inspectBmp,
                                        regions = analysis.candidateImageRegions
                                    )
                                    analysis = if (textBearingRegions.isEmpty()) {
                                        analysis.copy(
                                            classification = OcrPageContentClassification.PURE_DIGITAL,
                                            candidateImageRegions = emptyList(),
                                            requiresFullPageFallback = false,
                                            requiresVisualInkInspection = false
                                        )
                                    } else {
                                        analysis.copy(candidateImageRegions = textBearingRegions)
                                    }
                                }
                            } finally {
                                if (!inspectBmp.isRecycled) {
                                    inspectBmp.recycle()
                                }
                            }
                        }
                    }

                    pageAnalyses.add(analysis)

                    if (hasAnyDigitalText) {
                        digitalPageIndices.add(i)
                        if (embeddedSample.length < 4000) {
                            embeddedSample.append(cleaned).append('\n')
                        }
                    }

                    when (analysis.classification) {
                        OcrPageContentClassification.FULL_SCANNED -> {
                            ocrTargetPageIndices.add(i)
                        }
                        OcrPageContentClassification.MIXED_CONTENT -> {
                            mixedContentPageIndices.add(i)
                            ocrTargetPageIndices.add(i)
                        }
                        OcrPageContentClassification.PURE_DIGITAL,
                        OcrPageContentClassification.BLANK_OR_IMAGE_ONLY -> Unit
                    }
                }

                val finalPageTexts = embeddedTexts.toMutableList()
                val warnings = mutableListOf<String>()
                var ocrPagesExtracted = 0
                var regionsOcrProcessed = 0
                var duplicateEmbeddedWordsSkipped = 0
                var blankPages = 0
                var ocrSummary: OcrJobSummary? = null

                // Pass 2: Run OCR on scanned & mixed-content pages when enabled and engine/modelManager available
                if (ocrTargetPageIndices.isNotEmpty() && ocrAvailable) {
                    val activeModelManager = modelManager!!
                    val activeOcrEngine = ocrEngine!!
                    val tessdataParentPath = activeModelManager.getTessdataParentDirectoryPath()
                    val perPagePlannedModels = LinkedHashMap<Int, List<OcrModelDefinition>>()
                    val detectedScriptsAll = mutableListOf<OcrDetectedScript>()
                    val uncertainPages = mutableListOf<Int>()
                    val usedModels = LinkedHashMap<String, OcrModelDefinition>()
                    val pageConfidences = mutableListOf<Float>()
                    var totalRecognizedWords = 0

                    if (spec.ocrLanguageMode == OcrLanguageMode.MANUAL) {
                        val manualModels = OcrLanguageCatalog.resolveRecognitionModels(spec.manualLanguageCodes)
                        val missing = activeModelManager.missingModels(manualModels)
                        if (missing.isNotEmpty()) {
                            return@withContext RawOperationOutput.Failed(
                                ProcessingError.MissingOcrModels(
                                    missingModels = missing,
                                    userMessage = "Download required OCR language pack(s) to extract scanned text: ${
                                        missing.joinToString(", ") { it.displayName }
                                    }."
                                )
                            )
                        }
                        lockedModelCodes.addAll(manualModels.map { it.code })
                        activeModelManager.markModelsInUse(request.requestId, lockedModelCodes)
                        ocrTargetPageIndices.forEach { perPagePlannedModels[it] = manualModels }
                    } else {
                        if (activeOcrEngine.requiresOsdModelForAutoDetect && !activeModelManager.isInstalled(OcrLanguageCatalog.OSD_MODEL)) {
                            return@withContext RawOperationOutput.Failed(
                                ProcessingError.MissingOcrModels(
                                    missingModels = listOf(OcrLanguageCatalog.OSD_MODEL),
                                    requiresOsdDownload = true,
                                    userMessage = "Scanned or image-based text detected. Download the script-detection pack to automatically extract text."
                                )
                            )
                        }
                        lockedModelCodes.add(OcrLanguageCatalog.OSD_MODEL.code)
                        activeModelManager.markModelsInUse(request.requestId, lockedModelCodes)

                        val installedCodes = activeModelManager.installedModelCodes()
                        val perPageDetected = LinkedHashMap<Int, List<OcrDetectedScript>>()
                        val docEmbeddedScripts = if (embeddedSample.isNotBlank()) {
                            OcrAutoDetectionPipeline.detectScriptsFromUnicodeText(embeddedSample.toString(), "embedded")
                        } else emptyList()

                        ocrTargetPageIndices.forEachIndexed { idx, pageIndex ->
                            currentCoroutineContext().ensureActive()
                            onProgress(
                                ProcessingProgress(
                                    fraction = (0.36f + (idx.toFloat() / ocrTargetPageIndices.size.toFloat()) * 0.16f)
                                        .coerceIn(0.36f, 0.52f),
                                    stageLabel = "Detecting script on page ${pageIndex + 1} of $pageCount",
                                    processedUnits = idx,
                                    totalUnits = ocrTargetPageIndices.size
                                )
                            )
                            val analysis = pageAnalyses[pageIndex]
                            val pageEmbeddedScripts = if (analysis.embeddedFullText.isNotBlank()) {
                                OcrAutoDetectionPipeline.detectScriptsFromUnicodeText(
                                    analysis.embeddedFullText,
                                    "page_${pageIndex + 1}_embedded"
                                )
                            } else emptyList()

                            val bmp = renderPageForOcr(
                                inputFile = inputFile,
                                pdfBoxRenderer = pdfBoxRenderer,
                                page = doc.getPage(pageIndex),
                                pageIndex = pageIndex,
                                targetDpi = minOf(spec.targetDpi, 180)
                            )
                            val detectedFromImage = mutableListOf<OcrDetectedScript>()
                            if (bmp != null) {
                                try {
                                    val useRegions = analysis.classification == OcrPageContentClassification.MIXED_CONTENT &&
                                        !analysis.requiresFullPageFallback &&
                                        analysis.candidateImageRegions.isNotEmpty()
                                    if (useRegions) {
                                        for (region in analysis.candidateImageRegions) {
                                            currentCoroutineContext().ensureActive()
                                            val cropInfo = cropBitmapRegion(bmp, region.boundingBox) ?: continue
                                            try {
                                                if (!regionAnalyzer.hasLikelyTextContent(cropInfo.bitmap)) {
                                                    continue
                                                }
                                                val det = activeOcrEngine.detectPageScripts(
                                                    OcrScriptDetectionRequest(
                                                        pageIndex = pageIndex,
                                                        tessdataParentPath = tessdataParentPath,
                                                        imageHandle = AndroidBitmapOcrImageHandle(cropInfo.bitmap),
                                                        installedModelCodes = installedCodes
                                                    )
                                                )
                                                detectedFromImage.addAll(det.detectedScripts)
                                            } finally {
                                                if (!cropInfo.bitmap.isRecycled) cropInfo.bitmap.recycle()
                                            }
                                        }
                                    } else {
                                        val det = activeOcrEngine.detectPageScripts(
                                            OcrScriptDetectionRequest(
                                                pageIndex = pageIndex,
                                                tessdataParentPath = tessdataParentPath,
                                                imageHandle = AndroidBitmapOcrImageHandle(bmp),
                                                installedModelCodes = installedCodes
                                            )
                                        )
                                        detectedFromImage.addAll(det.detectedScripts)
                                    }
                                } finally {
                                    if (!bmp.isRecycled) bmp.recycle()
                                }
                            }

                            val combinedPageScripts = (detectedFromImage + pageEmbeddedScripts)
                                .groupBy { it.scriptName }
                                .values
                                .map { g -> g.maxBy { it.confidence } }
                                .sortedByDescending { it.confidence }

                            if (combinedPageScripts.isNotEmpty()) {
                                perPageDetected[pageIndex] = combinedPageScripts
                                detectedScriptsAll.addAll(combinedPageScripts)
                            } else {
                                uncertainPages.add(pageIndex)
                            }
                        }

                        val mergedScripts = (detectedScriptsAll + docEmbeddedScripts)
                            .groupBy { it.scriptName }
                            .values
                            .map { g -> g.maxBy { it.confidence } }
                            .sortedByDescending { it.confidence }

                        if (mergedScripts.isEmpty()) {
                            if (digitalPageIndices.isEmpty()) {
                                warnings.add("No recognizable text was detected on scanned pages (pages may be blank).")
                                blankPages = ocrTargetPageIndices.size
                            }
                        } else {
                            val fallbackModels = OcrAutoDetectionPipeline.planModelsForDetectedScripts(mergedScripts, installedCodes)
                            val allRequired = LinkedHashMap<String, OcrModelDefinition>()
                            for (p in ocrTargetPageIndices) {
                                val pageScripts = perPageDetected[p]
                                val planned = if (!pageScripts.isNullOrEmpty()) {
                                    OcrAutoDetectionPipeline.planModelsForDetectedScripts(pageScripts, installedCodes)
                                } else fallbackModels
                                perPagePlannedModels[p] = planned
                                planned.forEach { allRequired[it.code] = it }
                            }
                            val missing = activeModelManager.missingModels(allRequired.values.toList())
                            if (missing.isNotEmpty()) {
                                return@withContext RawOperationOutput.Failed(
                                    ProcessingError.MissingOcrModels(
                                        missingModels = missing,
                                        detectedScripts = mergedScripts,
                                        userMessage = "Detected ${mergedScripts.joinToString(", ") { it.scriptName }} on page(s). Download ${
                                            missing.joinToString(", ") { it.displayName }
                                        } to continue."
                                    )
                                )
                            }
                            lockedModelCodes.addAll(allRequired.keys)
                            activeModelManager.markModelsInUse(request.requestId, lockedModelCodes)
                        }
                    }

                    // Pass 3: Run OCR on planned scanned & mixed-content pages
                    val ocrTargets = ocrTargetPageIndices.filter { !perPagePlannedModels[it].isNullOrEmpty() }
                    ocrTargets.forEachIndexed { idx, pageIndex ->
                        currentCoroutineContext().ensureActive()
                        val analysis = pageAnalyses[pageIndex]
                        val isMixed = analysis.classification == OcrPageContentClassification.MIXED_CONTENT
                        val modelsForPage = perPagePlannedModels[pageIndex].orEmpty()
                        modelsForPage.forEach { usedModels[it.code] = it }

                        onProgress(
                            ProcessingProgress(
                                fraction = (0.54f + (idx.toFloat() / maxOf(1, ocrTargets.size).toFloat()) * 0.36f)
                                    .coerceIn(0.54f, 0.90f),
                                stageLabel = if (isMixed) {
                                    "Extracting image text on page ${pageIndex + 1} of $pageCount"
                                } else {
                                    "Running OCR on page ${pageIndex + 1} of $pageCount"
                                },
                                processedUnits = idx,
                                totalUnits = ocrTargets.size
                            )
                        )

                        val bmp = renderPageForOcr(inputFile, pdfBoxRenderer, doc.getPage(pageIndex), pageIndex, spec.targetDpi)
                        if (bmp != null) {
                            val rawOcrWords = mutableListOf<OcrTextWord>()
                            val regionConfs = mutableListOf<Float>()
                            var failureReason: String? = null

                            try {
                                val useTightRegions = isMixed &&
                                    !analysis.requiresFullPageFallback &&
                                    analysis.candidateImageRegions.isNotEmpty()

                                if (useTightRegions) {
                                    for (region in analysis.candidateImageRegions) {
                                        currentCoroutineContext().ensureActive()
                                        val cropInfo = cropBitmapRegion(bmp, region.boundingBox) ?: continue
                                        try {
                                            if (!regionAnalyzer.hasLikelyTextContent(cropInfo.bitmap)) {
                                                continue
                                            }
                                            regionsOcrProcessed++
                                            when (
                                                val regionRes = activeOcrEngine.recognizePage(
                                                    OcrProcessingRequest(
                                                        pageIndex = pageIndex,
                                                        models = modelsForPage,
                                                        tessdataParentPath = tessdataParentPath,
                                                        imageHandle = AndroidBitmapOcrImageHandle(cropInfo.bitmap)
                                                    )
                                                )
                                            ) {
                                                is OcrProcessingResult.Failure -> {
                                                    failureReason = regionRes.reason
                                                    break
                                                }
                                                is OcrProcessingResult.Success -> {
                                                    val remapped = OcrMixedContentMerger.remapRegionWordsToPage(
                                                        regionWords = regionRes.pageResult.words,
                                                        regionBox = cropInfo.paddedNormalizedBox
                                                    )
                                                    rawOcrWords.addAll(remapped)
                                                    regionRes.pageResult.averageConfidence?.let { regionConfs.add(it) }
                                                }
                                            }
                                        } finally {
                                            if (!cropInfo.bitmap.isRecycled) cropInfo.bitmap.recycle()
                                        }
                                    }
                                } else {
                                    regionsOcrProcessed++
                                    when (
                                        val fullRes = activeOcrEngine.recognizePage(
                                            OcrProcessingRequest(
                                                pageIndex = pageIndex,
                                                models = modelsForPage,
                                                tessdataParentPath = tessdataParentPath,
                                                imageHandle = AndroidBitmapOcrImageHandle(bmp)
                                            )
                                        )
                                    ) {
                                        is OcrProcessingResult.Failure -> {
                                            failureReason = fullRes.reason
                                        }
                                        is OcrProcessingResult.Success -> {
                                            rawOcrWords.addAll(fullRes.pageResult.words)
                                            fullRes.pageResult.averageConfidence?.let { regionConfs.add(it) }
                                        }
                                    }
                                }
                            } finally {
                                if (!bmp.isRecycled) bmp.recycle()
                            }

                            if (failureReason != null) {
                                return@withContext RawOperationOutput.Failed(
                                    ProcessingError.ExecutionFailure("OCR failed on page ${pageIndex + 1}: $failureReason")
                                )
                            }

                            if (isMixed) {
                                val merged = OcrMixedContentMerger.mergeAndDeduplicate(
                                    ocrWords = rawOcrWords,
                                    embeddedWords = analysis.embeddedWordBoxes,
                                    allowReplaceEmbedded = false
                                )
                                duplicateEmbeddedWordsSkipped += merged.duplicateEmbeddedWordsSkipped
                                if (merged.newOcrWordsToEmbed.isNotEmpty()) {
                                    val combined = normalizeExtractedText(merged.combinedReadingOrderText)
                                    if (combined.isNotBlank()) {
                                        finalPageTexts[pageIndex] = combined
                                    }
                                    ocrPagesExtracted++
                                    totalRecognizedWords += merged.newOcrWordsToEmbed.size
                                    if (regionConfs.isNotEmpty()) {
                                        pageConfidences.add(regionConfs.average().toFloat())
                                    }
                                }
                            } else {
                                val deduped = OcrAutoDetectionPipeline.deduplicateAndMergeWords(
                                    pageIndex = pageIndex,
                                    passWordLists = listOf(rawOcrWords),
                                    detectedScripts = detectedScriptsAll.distinctBy { it.scriptName },
                                    appliedModelCodes = modelsForPage.map { it.code }
                                )
                                val reconstructed = reconstructReadingOrderText(deduped.words)
                                if (reconstructed.isBlank()) {
                                    blankPages++
                                } else {
                                    finalPageTexts[pageIndex] = reconstructed
                                    ocrPagesExtracted++
                                    totalRecognizedWords += deduped.words.size
                                    deduped.averageConfidence?.let { pageConfidences.add(it) }
                                }
                            }
                        }
                    }

                    if (ocrPagesExtracted > 0 || usedModels.isNotEmpty()) {
                        ocrSummary = OcrJobSummary(
                            mode = spec.ocrLanguageMode,
                            appliedModels = usedModels.values.toList(),
                            detectedScripts = detectedScriptsAll.distinctBy { it.scriptName },
                            uncertainPages = uncertainPages,
                            totalPages = pageCount,
                            ocrProcessedPages = ocrPagesExtracted,
                            embeddedTextPreservedPages = digitalPageIndices.size,
                            blankOrEmptyPages = blankPages,
                            recognizedWordCount = totalRecognizedWords,
                            averageConfidence = if (pageConfidences.isNotEmpty()) pageConfidences.average().toFloat() else null,
                            mixedContentPagesProcessed = mixedContentPageIndices.size,
                            regionsOcrProcessed = regionsOcrProcessed,
                            duplicateEmbeddedWordsSkipped = duplicateEmbeddedWordsSkipped
                        )
                    }
                } else if (ocrTargetPageIndices.isNotEmpty()) {
                    val scannedOnlyCount = ocrTargetPageIndices.count { it !in mixedContentPageIndices }
                    blankPages = scannedOnlyCount
                    if (!spec.enableOcrForScannedPages && scannedOnlyCount > 0) {
                        warnings.add("$scannedOnlyCount page(s) had no embedded text (OCR fallback disabled).")
                    }
                }

                // Assemble clean UTF-8 text document in exact page order
                val assembled = buildString {
                    for (i in 0 until pageCount) {
                        val pageBody = finalPageTexts[i].trim()
                        if (spec.includePageSeparators) {
                            if (isNotEmpty()) append("\n\n")
                            append("--- Page ${i + 1} ---")
                            if (pageBody.isNotEmpty()) {
                                append('\n')
                                append(pageBody)
                            }
                        } else if (pageBody.isNotEmpty()) {
                            if (isNotEmpty()) append("\n\n")
                            append(pageBody)
                        }
                    }
                    if (isEmpty()) {
                        append("[No extractable text found in $pageCount-page PDF]")
                    }
                }

                onProgress(ProcessingProgress(0.94f, "Writing UTF-8 text file", pageCount, pageCount))
                val outputTarget = fileIo.allocateUniqueArtifactOutput(
                    baseName = spec.outputBaseName,
                    extension = ArtifactFormat.TXT.extension,
                    suffix = "",
                    useConvertedDirectory = true
                ).getOrElse { ex ->
                    val err = (ex as? ProcessingException)?.processingError ?: ProcessingError.InsufficientStorage()
                    return@withContext RawOperationOutput.Failed(err)
                }
                outputFile = outputTarget.file
                outputTarget.file.writeText(assembled, StandardCharsets.UTF_8)

                val sampleTokens = assembled
                    .split(Regex("\\s+"))
                    .map { it.trim() }
                    .filter { it.length >= 3 && it != "---" && it != "Page" && it.any { c -> c.isLetterOrDigit() } }
                    .distinct()
                    .take(4)

                val verificationSpec = OutputVerificationSpec(
                    expectedDocumentType = DocumentType.TEXT,
                    expectedFormat = ArtifactFormat.TXT,
                    minOutputBytes = 1L,
                    requireReadableHeader = false,
                    expectedOutputFileCount = 1,
                    perOutputChecks = listOf(
                        ExpectedOutputCheck(
                            expectedFormat = ArtifactFormat.TXT,
                            requireNonEmptyText = true,
                            expectedTextTokens = sampleTokens,
                            requireNoReplacementGlyphs = true
                        )
                    )
                )

                RawOperationOutput.Produced(
                    outputUriReferences = listOf(outputTarget.uriReference),
                    candidates = listOf(
                        ProducedArtifactCandidate(
                            uriReference = outputTarget.uriReference,
                            fileName = outputTarget.fileName,
                            extension = ArtifactFormat.TXT.extension,
                            format = ArtifactFormat.TXT,
                            mimeType = ArtifactFormat.TXT.mimeType,
                            sourceDocumentUri = input.uriReference
                        )
                    ),
                    resolvedVerificationSpec = verificationSpec,
                    ocrSummary = ocrSummary,
                    conversionSummary = ConversionSummary(
                        outputFormat = ArtifactFormat.TXT,
                        sourcePageCount = pageCount,
                        exportedItemCount = 1,
                        digitalPagesExtracted = digitalPageIndices.size,
                        ocrPagesExtracted = ocrPagesExtracted,
                        blankPagesEncountered = blankPages,
                        warnings = warnings,
                        extractedTextPreview = assembled.take(2400)
                    ),
                    cleanupOnVerificationFailure = { fileIo.deleteSafely(outputTarget.file) }
                )
            }
        } catch (ce: CancellationException) {
            fileIo.deleteSafely(outputFile)
            throw ce
        } catch (_: InvalidPasswordException) {
            fileIo.deleteSafely(outputFile)
            RawOperationOutput.Failed(ProcessingError.PasswordProtected())
        } catch (_: IOException) {
            fileIo.deleteSafely(outputFile)
            RawOperationOutput.Failed(
                ProcessingError.CorruptedPdf("The selected PDF is corrupted or could not be opened for text extraction.")
            )
        } catch (t: Throwable) {
            fileIo.deleteSafely(outputFile)
            logger.error("PdfToTxtOperation", "PDF to TXT failed: ${t::class.simpleName}")
            RawOperationOutput.Failed(
                ProcessingError.ExecutionFailure("PDF text extraction failed: ${t.message ?: t::class.simpleName}")
            )
        } finally {
            modelManager?.releaseModelsInUse(request.requestId)
            fileIo.deleteSafely(workDir)
        }
    }

    private fun filterTextBearingRegions(
        pageBitmap: Bitmap,
        regions: List<OcrCandidateRegion>
    ): List<OcrCandidateRegion> {
        val result = mutableListOf<OcrCandidateRegion>()
        for (region in regions) {
            val cropInfo = cropBitmapRegion(pageBitmap, region.boundingBox) ?: continue
            try {
                if (regionAnalyzer.hasLikelyTextContent(cropInfo.bitmap)) {
                    result.add(region)
                }
            } finally {
                if (!cropInfo.bitmap.isRecycled) {
                    cropInfo.bitmap.recycle()
                }
            }
        }
        return result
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

    private fun normalizeExtractedText(raw: String): String {
        return raw
            .replace("\r\n", "\n")
            .replace('\r', '\n')
            .replace("\u0000", "")
            .lines()
            .joinToString("\n") { it.trimEnd() }
            .replace(Regex("\n{3,}"), "\n\n")
            .trim()
    }

    private fun reconstructReadingOrderText(words: List<OcrTextWord>): String {
        if (words.isEmpty()) return ""
        val lines = mutableListOf<MutableList<OcrTextWord>>()
        val sorted = words.sortedWith(
            compareBy<OcrTextWord> { it.boundingBox.top }
                .thenBy { it.boundingBox.left }
        )
        for (word in sorted) {
            val matchingLine = lines.lastOrNull()?.takeIf { line ->
                val ref = line.first().boundingBox
                val cur = word.boundingBox
                val refMid = (ref.top + ref.bottom) / 2f
                val wMid = (cur.top + cur.bottom) / 2f
                val threshold = maxOf(ref.height, cur.height) * 0.65f
                kotlin.math.abs(wMid - refMid) <= threshold.coerceAtLeast(0.012f)
            }
            if (matchingLine != null) {
                matchingLine.add(word)
            } else {
                lines.add(mutableListOf(word))
            }
        }
        return lines.joinToString("\n") { line ->
            line.sortedBy { it.boundingBox.left }.joinToString(" ") { it.text.trim() }.trim()
        }.trim()
    }

    private fun renderPageForOcr(
        inputFile: File,
        pdfBoxRenderer: PDFRenderer,
        page: PDPage,
        pageIndex: Int,
        targetDpi: Int
    ): Bitmap? {
        val box = page.cropBox ?: page.mediaBox
        val rot = AndroidPdfFileIo.normalizeRotation(page.rotation)
        val visualW = if (rot == 90 || rot == 270) box.height else box.width
        val visualH = if (rot == 90 || rot == 270) box.width else box.height
        val scale = (targetDpi.toFloat() / 72f).coerceIn(1.25f, 3.5f)
        val longest = max(visualW, visualH) * scale
        val boundedScale = if (longest > 2000f) scale * (2000f / longest) else scale

        val nativeBmp = runCatching {
            ParcelFileDescriptor.open(inputFile, ParcelFileDescriptor.MODE_READ_ONLY).use { pfd ->
                PdfRenderer(pfd).use { renderer ->
                    if (pageIndex !in 0 until renderer.pageCount) return@runCatching null
                    renderer.openPage(pageIndex).use { rPage ->
                        val w = (rPage.width * boundedScale).roundToInt().coerceIn(320, 2000)
                        val h = (rPage.height * boundedScale).roundToInt().coerceIn(320, 2000)
                        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                        Canvas(bmp).drawColor(Color.WHITE)
                        rPage.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                        bmp
                    }
                }
            }
        }.getOrNull()
        if (nativeBmp != null) return nativeBmp

        return runCatching {
            val effectiveDpi = (boundedScale * 72f).coerceIn(96f, 240f)
            pdfBoxRenderer.renderImageWithDPI(pageIndex, effectiveDpi, ImageType.ARGB)
        }.getOrNull()
    }
}
