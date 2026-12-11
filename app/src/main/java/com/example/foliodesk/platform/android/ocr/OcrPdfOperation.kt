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
import com.example.foliodesk.core.shared.ocr.OcrFailureCategory
import com.example.foliodesk.core.shared.ocr.OcrJobSummary
import com.example.foliodesk.core.shared.ocr.OcrLanguageCatalog
import com.example.foliodesk.core.shared.ocr.OcrLanguageMode
import com.example.foliodesk.core.shared.ocr.OcrMixedContentMerger
import com.example.foliodesk.core.shared.ocr.OcrModelDefinition
import com.example.foliodesk.core.shared.ocr.OcrModelManager
import com.example.foliodesk.core.shared.ocr.OcrPageContentClassification
import com.example.foliodesk.core.shared.ocr.OcrPageDiagnostics
import com.example.foliodesk.core.shared.ocr.OcrPageResolutionPlan
import com.example.foliodesk.core.shared.ocr.OcrPageResult
import com.example.foliodesk.core.shared.ocr.OcrProcessingEngine
import com.example.foliodesk.core.shared.ocr.OcrProcessingRequest
import com.example.foliodesk.core.shared.ocr.OcrProcessingResult
import com.example.foliodesk.core.shared.ocr.OcrRegionDetectionLog
import com.example.foliodesk.core.shared.ocr.OcrScriptDetectionRequest
import com.example.foliodesk.core.shared.ocr.OcrSourceResolutionStrategy
import com.example.foliodesk.core.shared.ocr.OcrTextLanguageAnalyzer
import com.example.foliodesk.core.shared.ocr.OcrTextWord
import com.example.foliodesk.core.shared.ocr.PdfCanonicalPageGeometry
import com.example.foliodesk.core.shared.ocr.TextBlockLanguageReport
import com.example.foliodesk.core.shared.ocr.TextLanguageIdentifier
import com.example.foliodesk.core.shared.ocr.UnavailableHandwritingOcrProvider
import com.example.foliodesk.core.shared.ocr.UnavailableTextLanguageIdentifier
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
    private val handwritingProvider: HandwritingOcrProvider = UnavailableHandwritingOcrProvider(),
    private val sourceExtractor: PdfOcrPageSourceExtractor = PdfOcrPageSourceExtractor(logger),
    private val textLanguageIdentifier: TextLanguageIdentifier = UnavailableTextLanguageIdentifier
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
                var installedCodesSnapshot = modelManager.installedModelCodes()

                // Phase 1: Full structural analysis + canonical geometry + source-aware resolution plan
                // for EVERY page (preserving native scan detail and preventing 2000px full-page downscale).
                val pageAnalyses = ArrayList<PdfPageOcrAnalysis>(pageCount)
                val pageCanonicalGeometries = ArrayList<PdfCanonicalPageGeometry>(pageCount)
                val pageRasterInspections = ArrayList<FullPageRasterInspection>(pageCount)
                val pageResolutionPlans = ArrayList<OcrPageResolutionPlan>(pageCount)
                val pagesNeedingOcr = mutableListOf<Int>()
                val embeddedTextSample = StringBuilder()

                for (pageIndex in 0 until pageCount) {
                    currentCoroutineContext().ensureActive()
                    val pdPage = doc.getPage(pageIndex)
                    val canonical = sourceExtractor.extractCanonicalGeometry(pdPage, pageIndex)
                    pageCanonicalGeometries.add(canonical)

                    var analysis = regionAnalyzer.analyzePage(
                        document = doc,
                        pageIndex = pageIndex,
                        meaningfulTextCharThreshold = MIN_EMBEDDED_NON_WHITESPACE_CHARS
                    )
                    if (analysis.requiresVisualInkInspection && !spec.forceReOcrEmbeddedPages) {
                        val inspectBitmap = sourceExtractor.renderFullPageForMixedContent(
                            inputFile = inputFile,
                            pdfBoxRenderer = pdfBoxRenderer,
                            pageIndex = pageIndex,
                            canonical = canonical,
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

                    val rasterInspection = sourceExtractor.inspectFullPageRasterScan(
                        page = pdPage,
                        canonical = canonical,
                        hasMeaningfulEmbeddedText = analysis.hasMeaningfulEmbeddedText && !spec.forceReOcrEmbeddedPages
                    )
                    pageRasterInspections.add(rasterInspection)
                    val resPlan = sourceExtractor.planForPage(
                        canonical = canonical,
                        inspection = rasterInspection,
                        requestedTargetDpi = spec.targetDpi
                    )
                    pageResolutionPlans.add(resPlan)

                    if (analysis.embeddedFullText.isNotBlank() && embeddedTextSample.length < 4000) {
                        embeddedTextSample.append(analysis.embeddedFullText).append('\n')
                    }
                    if (analysis.needsOcr || spec.forceReOcrEmbeddedPages) {
                        pagesNeedingOcr.add(pageIndex)
                    }
                }

                // Phase 2: In AUTO_DETECT mode, detect scripts & embedded-image orientation per page/region
                //          and verify required models without silently truncating detected scripts past 4.
                val perPagePlannedModels = LinkedHashMap<Int, List<OcrModelDefinition>>()
                val perPageOrientationRotation = LinkedHashMap<Int, Int>()
                val perRegionOrientationRotation = LinkedHashMap<String, Int>()
                val perPageRegionLogs = LinkedHashMap<Int, MutableList<OcrRegionDetectionLog>>()
                val perPageProbeModels = LinkedHashMap<Int, MutableList<String>>()
                val perPageLangIdReports = LinkedHashMap<Int, MutableList<TextBlockLanguageReport>>()
                val perPageDetected = LinkedHashMap<Int, List<OcrDetectedScript>>()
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
                                userMessage = "Automatic script detection requires a one-time OSD pack download before scanning this document."
                            )
                        )
                    }

                    lockedModelCodes.add(OcrLanguageCatalog.OSD_MODEL.code)
                    modelManager.markModelsInUse(request.requestId, lockedModelCodes)

                    // Re-read verified installed models after OSD lock barrier so cold-start downloads are visible immediately
                    installedCodesSnapshot = modelManager.installedModelCodes()
                    val installedCodes = installedCodesSnapshot
                    val docEmbeddedScripts = if (embeddedTextSample.isNotBlank()) {
                        OcrAutoDetectionPipeline.detectScriptsFromUnicodeText(
                            text = embeddedTextSample.toString(),
                            regionLabel = "embedded_text"
                        )
                    } else {
                        emptyList()
                    }
                    val docEmbeddedLangId = if (embeddedTextSample.isNotBlank() && textLanguageIdentifier.isAvailableOffline) {
                        val blocks = OcrTextLanguageAnalyzer.splitIndependentTextBlocks(embeddedTextSample.toString())
                        OcrTextLanguageAnalyzer.analyzeBlocks(
                            blocks = blocks,
                            identifier = textLanguageIdentifier,
                            regionLabelPrefix = "langid_doc_embedded"
                        )
                    } else {
                        null
                    }

                    var fatalOsdEngineError: String? = null

                    pagesNeedingOcr.forEachIndexed { idx, pageIndex ->
                        currentCoroutineContext().ensureActive()
                        val detectFrac = 0.05f + (idx.toFloat() / pagesNeedingOcr.size.toFloat()) * 0.20f
                        onProgress(
                            ProcessingProgress(
                                fraction = detectFrac.coerceIn(0.05f, 0.25f),
                                stageLabel = "Detecting scripts on page ${pageIndex + 1} of $pageCount",
                                processedUnits = idx,
                                totalUnits = pagesNeedingOcr.size
                            )
                        )

                        val analysis = pageAnalyses[pageIndex]
                        val canonical = pageCanonicalGeometries[pageIndex]
                        val rasterInspection = pageRasterInspections[pageIndex]
                        val resPlan = pageResolutionPlans[pageIndex]
                        val pageEmbeddedScripts = if (analysis.hasMeaningfulEmbeddedText) {
                            OcrAutoDetectionPipeline.detectScriptsFromUnicodeText(
                                text = analysis.embeddedFullText,
                                regionLabel = "page_${pageIndex + 1}_embedded"
                            )
                        } else {
                            emptyList()
                        }
                        val pageEmbeddedLangId = if (analysis.hasMeaningfulEmbeddedText && textLanguageIdentifier.isAvailableOffline) {
                            val blocks = OcrTextLanguageAnalyzer.splitIndependentTextBlocks(analysis.embeddedFullText)
                            OcrTextLanguageAnalyzer.analyzeBlocks(
                                blocks = blocks,
                                identifier = textLanguageIdentifier,
                                regionLabelPrefix = "langid_p${pageIndex + 1}"
                            )
                        } else {
                            null
                        }
                        if (pageEmbeddedLangId != null && pageEmbeddedLangId.blockReports.isNotEmpty()) {
                            perPageLangIdReports.getOrPut(pageIndex) { mutableListOf() }
                                .addAll(pageEmbeddedLangId.blockReports)
                        }

                        val detectedFromImage = mutableListOf<OcrDetectedScript>()
                        var regionUncertaintyReason: String? = null

                        val runRegionDetection = analysis.classification == OcrPageContentClassification.MIXED_CONTENT &&
                            !spec.forceReOcrEmbeddedPages &&
                            !analysis.requiresFullPageFallback &&
                            analysis.candidateImageRegions.isNotEmpty()

                        if (runRegionDetection) {
                            val pageBitmap = sourceExtractor.renderFullPageForMixedContent(
                                inputFile = inputFile,
                                pdfBoxRenderer = pdfBoxRenderer,
                                pageIndex = pageIndex,
                                canonical = canonical,
                                targetDpi = minOf(spec.targetDpi, 180)
                            ) ?: return@withContext RawOperationOutput.Failed(
                                ProcessingError.ExecutionFailure(
                                    "Failed to render page ${pageIndex + 1} for script detection."
                                )
                            )
                            try {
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
                                        if (det.failureCategory == OcrFailureCategory.JNI_UNAVAILABLE ||
                                            det.failureCategory == OcrFailureCategory.MODEL_CORRUPTED
                                        ) {
                                            fatalOsdEngineError = det.uncertaintyReason
                                        }
                                        detectedFromImage.addAll(det.detectedScripts)
                                        if (det.regionLogs.isNotEmpty()) {
                                            perPageRegionLogs.getOrPut(pageIndex) { mutableListOf() }.addAll(det.regionLogs)
                                        }
                                        if (det.probeModelsAttempted.isNotEmpty()) {
                                            perPageProbeModels.getOrPut(pageIndex) { mutableListOf() }.addAll(det.probeModelsAttempted)
                                        }
                                        val recommendedRot = resolveRecommendedRotation(det)
                                        if (recommendedRot != 0) {
                                            perRegionOrientationRotation[region.regionId] = recommendedRot
                                        }
                                        if (det.detectedScripts.isEmpty() && regionUncertaintyReason == null) {
                                            regionUncertaintyReason = det.uncertaintyReason
                                        }
                                    } finally {
                                        if (!cropInfo.bitmap.isRecycled) {
                                            cropInfo.bitmap.recycle()
                                        }
                                    }
                                }
                            } finally {
                                if (!pageBitmap.isRecycled) {
                                    pageBitmap.recycle()
                                }
                            }
                        } else {
                            // Source-aware OSD: feed crisp full-source-detail strips (never crushed to 67 DPI!)
                            val directFullBmp = if (resPlan.strategy == OcrSourceResolutionStrategy.DIRECT_FULL_PAGE_IMAGE ||
                                resPlan.strategy == OcrSourceResolutionStrategy.STRIP_TILED_DIRECT_IMAGE
                            ) {
                                sourceExtractor.extractDirectFullPageBitmap(doc.getPage(pageIndex), rasterInspection)
                            } else {
                                null
                            }

                            try {
                                var bestOrientationDeg = 0
                                var bestOrientationConf = 0f
                                val osdStrips = selectOsdStrips(resPlan)
                                for (strip in osdStrips) {
                                    currentCoroutineContext().ensureActive()
                                    val stripBitmap = if (directFullBmp != null) {
                                        sourceExtractor.sliceStripFromBitmap(directFullBmp, strip)
                                    } else {
                                        sourceExtractor.renderStripFromPdf(
                                            inputFile = inputFile,
                                            pdfBoxRenderer = pdfBoxRenderer,
                                            pageIndex = pageIndex,
                                            canonical = canonical,
                                            plan = resPlan,
                                            strip = strip
                                        )
                                    } ?: continue
                                    val ownsStrip = stripBitmap !== directFullBmp
                                    try {
                                        val det = ocrEngine.detectPageScripts(
                                            OcrScriptDetectionRequest(
                                                pageIndex = pageIndex,
                                                tessdataParentPath = tessdataParentPath,
                                                imageHandle = AndroidBitmapOcrImageHandle(stripBitmap),
                                                installedModelCodes = installedCodes
                                            )
                                        )
                                        if (det.failureCategory == OcrFailureCategory.JNI_UNAVAILABLE ||
                                            det.failureCategory == OcrFailureCategory.MODEL_CORRUPTED
                                        ) {
                                            fatalOsdEngineError = det.uncertaintyReason
                                        }
                                        detectedFromImage.addAll(det.detectedScripts)
                                        if (det.regionLogs.isNotEmpty()) {
                                            perPageRegionLogs.getOrPut(pageIndex) { mutableListOf() }.addAll(det.regionLogs)
                                        }
                                        if (det.probeModelsAttempted.isNotEmpty()) {
                                            perPageProbeModels.getOrPut(pageIndex) { mutableListOf() }.addAll(det.probeModelsAttempted)
                                        }
                                        val recommendedRot = resolveRecommendedRotation(det)
                                        if (recommendedRot != 0 && det.orientationConfidence >= bestOrientationConf) {
                                            bestOrientationDeg = recommendedRot
                                            bestOrientationConf = det.orientationConfidence
                                        }
                                        if (det.detectedScripts.isEmpty() && regionUncertaintyReason == null) {
                                            regionUncertaintyReason = det.uncertaintyReason
                                        }
                                        // Do NOT break on the first confident strip: scan all selected strips
                                        // (top, middle, bottom) so mixed-script tall pages discover every script.
                                    } finally {
                                        if (ownsStrip && !stripBitmap.isRecycled) {
                                            stripBitmap.recycle()
                                        }
                                    }
                                }
                                if (bestOrientationDeg != 0) {
                                    perPageOrientationRotation[pageIndex] = bestOrientationDeg
                                }
                            } finally {
                                if (directFullBmp != null && !directFullBmp.isRecycled) {
                                    directFullBmp.recycle()
                                }
                            }
                        }

                        if (fatalOsdEngineError != null) {
                            return@withContext RawOperationOutput.Failed(
                                ProcessingError.ExecutionFailure(
                                    fatalOsdEngineError ?: "Tesseract native engine failed during automatic script detection."
                                )
                            )
                        }

                        val combinedForPage = OcrAutoDetectionPipeline.mergeScriptAndLanguageEvidence(
                            osdScripts = detectedFromImage,
                            unicodeScripts = pageEmbeddedScripts,
                            languageIdScripts = pageEmbeddedLangId?.detectedScripts.orEmpty()
                        )

                        if (combinedForPage.isNotEmpty()) {
                            perPageDetected[pageIndex] = combinedForPage
                            allDetectedScripts.addAll(combinedForPage)
                        } else {
                            uncertainPages.add(pageIndex)
                            regionUncertaintyReason?.let { uncertaintyReasons.add(it) }
                        }
                    }

                    // Aggregate confident document-level scripts (combining OSD + Unicode + per-block ML Kit language ID)
                    val mergedDocScripts = OcrAutoDetectionPipeline.mergeScriptAndLanguageEvidence(
                        osdScripts = allDetectedScripts,
                        unicodeScripts = docEmbeddedScripts,
                        languageIdScripts = docEmbeddedLangId?.detectedScripts.orEmpty()
                    )

                    if (mergedDocScripts.isEmpty()) {
                        logger.warn(
                            "OcrPdfOperation",
                            "Auto-detect uncertain across ${pagesNeedingOcr.size} page(s); installed=$installedCodes; " +
                                "reasons=${uncertaintyReasons.distinct()}"
                        )
                        return@withContext RawOperationOutput.Failed(
                            ProcessingError.OcrDetectionUncertain(
                                userMessage = uncertaintyReasons.firstOrNull()
                                    ?: "Could not reliably detect the writing script of this document automatically. Switch to manual selection to choose exact languages."
                            )
                        )
                    }

                    // Plan minimal models per page (preserves ALL detected scripts; native memory is
                    // protected via bounded sequential model batches during recognition)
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
                                userMessage = "Detected $scriptSummary script. Download $packNames to continue."
                            )
                        )
                    }

                    lockedModelCodes.addAll(allRequiredModels.keys)
                    modelManager.markModelsInUse(request.requestId, lockedModelCodes)
                } else {
                    for (pageIndex in pagesNeedingOcr) {
                        perPagePlannedModels[pageIndex] = manualModels
                    }
                    // Lightweight orientation safety probe in Manual mode when OSD is already available
                    // locally (never blocks or forces OSD download when absent).
                    val canProbeOrientationLocally = !ocrEngine.requiresOsdModelForAutoDetect ||
                        modelManager.isInstalled(OcrLanguageCatalog.OSD_MODEL)
                    if (canProbeOrientationLocally) {
                        val manualInstalledCodes = modelManager.installedModelCodes()
                        for (pageIndex in pagesNeedingOcr) {
                            currentCoroutineContext().ensureActive()
                            val analysis = pageAnalyses[pageIndex]
                            val canonical = pageCanonicalGeometries[pageIndex]
                            val rasterInspection = pageRasterInspections[pageIndex]
                            val resPlan = pageResolutionPlans[pageIndex]
                            val isMixedPage = analysis.classification == OcrPageContentClassification.MIXED_CONTENT &&
                                !spec.forceReOcrEmbeddedPages &&
                                !analysis.requiresFullPageFallback &&
                                analysis.candidateImageRegions.isNotEmpty()
                            if (isMixedPage) continue

                            val directFullBmp = if (resPlan.strategy == OcrSourceResolutionStrategy.DIRECT_FULL_PAGE_IMAGE ||
                                resPlan.strategy == OcrSourceResolutionStrategy.STRIP_TILED_DIRECT_IMAGE
                            ) {
                                sourceExtractor.extractDirectFullPageBitmap(doc.getPage(pageIndex), rasterInspection)
                            } else {
                                null
                            }
                            try {
                                var bestOrientationDeg = 0
                                var bestOrientationConf = 0f
                                val probeStrip = selectOsdStrips(resPlan).firstOrNull()
                                if (probeStrip != null) {
                                    val stripBitmap = if (directFullBmp != null) {
                                        sourceExtractor.sliceStripFromBitmap(directFullBmp, probeStrip)
                                    } else {
                                        sourceExtractor.renderStripFromPdf(
                                            inputFile = inputFile,
                                            pdfBoxRenderer = pdfBoxRenderer,
                                            pageIndex = pageIndex,
                                            canonical = canonical,
                                            plan = resPlan,
                                            strip = probeStrip
                                        )
                                    }
                                    if (stripBitmap != null) {
                                        val ownsStrip = stripBitmap !== directFullBmp
                                        try {
                                            val det = ocrEngine.detectPageScripts(
                                                OcrScriptDetectionRequest(
                                                    pageIndex = pageIndex,
                                                    tessdataParentPath = tessdataParentPath,
                                                    imageHandle = AndroidBitmapOcrImageHandle(stripBitmap),
                                                    installedModelCodes = manualInstalledCodes
                                                )
                                            )
                                            val recommendedRot = resolveRecommendedRotation(det)
                                            if (recommendedRot != 0 && det.orientationConfidence >= bestOrientationConf) {
                                                bestOrientationDeg = recommendedRot
                                                bestOrientationConf = det.orientationConfidence
                                            }
                                        } finally {
                                            if (ownsStrip && !stripBitmap.isRecycled) {
                                                stripBitmap.recycle()
                                            }
                                        }
                                    }
                                }
                                if (bestOrientationDeg != 0) {
                                    perPageOrientationRotation[pageIndex] = bestOrientationDeg
                                }
                            } finally {
                                if (directFullBmp != null && !directFullBmp.isRecycled) {
                                    directFullBmp.recycle()
                                }
                            }
                        }
                    }
                }

                // Sideways raster orientation safety gate (Phase 3.3.1):
                // Standard PDF /Rotate pages (where raster pixels are already upright after /Rotate)
                // have osdRotation == 0 and proceed normally. Sideways 90°/270° raster scans whose
                // OCR-to-PDF text-layer transform cannot be verified safely are refused honestly
                // without publishing a broken searchable PDF or modifying the original document.
                val firstSidewaysPage = pagesNeedingOcr.firstOrNull { pIdx ->
                    val pageRot = perPageOrientationRotation[pIdx] ?: 0
                    val regionSideways = pageAnalyses[pIdx].candidateImageRegions.any { reg ->
                        val rRot = perRegionOrientationRotation[reg.regionId] ?: 0
                        rRot == 90 || rRot == 270
                    }
                    pageRot == 90 || pageRot == 270 || regionSideways
                }
                if (firstSidewaysPage != null) {
                    val detectedSidewaysDeg = perPageOrientationRotation[firstSidewaysPage]
                        ?.takeIf { it == 90 || it == 270 }
                        ?: pageAnalyses[firstSidewaysPage].candidateImageRegions
                            .mapNotNull { perRegionOrientationRotation[it.regionId] }
                            .firstOrNull { it == 90 || it == 270 }
                        ?: 90
                    val pdfPageRot = pageCanonicalGeometries[firstSidewaysPage].normalizedRotation
                    logger.warn(
                        "OcrPdfOperation",
                        "OCR aborted at stage=orientation_safety_gate: " +
                            "category=${OcrFailureCategory.ROTATED_RASTER_COORDINATE_UNVERIFIED} " +
                            "page=${firstSidewaysPage + 1}/$pageCount " +
                            "detectedRasterOrientationDeg=$detectedSidewaysDeg pdfPageRotationDeg=$pdfPageRot"
                    )
                    fileIo.deleteSafely(outputTargetFile)
                    return@withContext RawOperationOutput.Failed(
                        ProcessingError.ExecutionFailure(
                            userMessage = "Sideways scanned text was detected on page ${firstSidewaysPage + 1}. " +
                                "OCR for this scan orientation could not be verified safely. " +
                                "Your original PDF has not been changed.",
                            code = OcrFailureCategory.ROTATED_RASTER_COORDINATE_UNVERIFIED.name
                        )
                    )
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
                var totalCandidateRegionsDetected = 0
                var totalCandidateRegionsRejected = 0
                var totalRecognitionVariantsAttempted = 0
                var duplicateEmbeddedWordsSkipped = 0
                var embeddedPreservedPages = 0
                var blankOrEmptyPages = 0
                var totalRecognizedWords = 0
                val pageConfidences = mutableListOf<Float>()
                val verificationSampleTokens = mutableListOf<String>()
                val perPageVerificationTokens = LinkedHashMap<Int, MutableList<String>>()
                val perPageDiagnostics = ArrayList<OcrPageDiagnostics>(pageCount)
                val zeroWordOcrPages = mutableListOf<Int>()
                val lowConfidencePages = mutableListOf<Int>()

                val recognitionProgressStart = if (spec.languageMode == OcrLanguageMode.AUTO_DETECT) 0.28f else 0.08f
                val recognitionProgressSpan = 0.92f - recognitionProgressStart

                for (pageIndex in 0 until pageCount) {
                    currentCoroutineContext().ensureActive()

                    val analysis = pageAnalyses[pageIndex]
                    val canonical = pageCanonicalGeometries[pageIndex]
                    val rasterInspection = pageRasterInspections[pageIndex]
                    val resPlan = pageResolutionPlans[pageIndex]
                    val pageProgress = recognitionProgressStart +
                        (pageIndex.toFloat() / pageCount.toFloat()) * recognitionProgressSpan

                    // Pure digital page with no candidate image regions (and force re-OCR off): preserve untouched
                    if (pageIndex !in pagesNeedingOcr) {
                        embeddedPreservedPages++
                        val token = extractVerificationToken(analysis.embeddedFullText)
                        if (token != null) {
                            if (verificationSampleTokens.size < 8) {
                                verificationSampleTokens.add(token)
                            }
                            perPageVerificationTokens.getOrPut(pageIndex) { mutableListOf() }.add(token)
                        }
                        perPageDiagnostics.add(
                            OcrPageDiagnostics(
                                pageIndex = pageIndex,
                                requiredOcr = false,
                                isBlankPage = false,
                                pdfPageRotationDegrees = canonical.normalizedRotation
                            )
                        )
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

                    val rawRecognizedWords = mutableListOf<OcrTextWord>()
                    val pageResultConfidences = mutableListOf<Float>()
                    val pagePsmModes = mutableListOf<Int>()
                    val pagePassWordCounts = mutableListOf<Int>()
                    val pagePassMeanConfs = mutableListOf<Float?>()
                    var pageInitSucceeded: Boolean? = null
                    var pageFailureReason: String? = null
                    var pageFailureCategory = OcrFailureCategory.NONE
                    var pageCandidateRegionsDetected = 0
                    var pageCandidateRegionsRejected = 0
                    var pageRegionsOcrProcessed = 0
                    var pageVariantsAttempted = 0
                    var pageHasVisibleTextContent = false
                    var pageAppliedRotationDeg = perPageOrientationRotation[pageIndex] ?: 0
                    var pageInputWidthPx = resPlan.fullTargetWidthPx
                    var pageInputHeightPx = resPlan.fullTargetHeightPx
                    var pageStripCount = resPlan.strips.size

                    val useTightRegions = isMixedRegionPage &&
                        !analysis.requiresFullPageFallback &&
                        analysis.candidateImageRegions.isNotEmpty()

                    if (useTightRegions) {
                        val pageBitmap = sourceExtractor.renderFullPageForMixedContent(
                            inputFile = inputFile,
                            pdfBoxRenderer = pdfBoxRenderer,
                            pageIndex = pageIndex,
                            canonical = canonical,
                            targetDpi = spec.targetDpi
                        ) ?: return@withContext RawOperationOutput.Failed(
                            ProcessingError.ExecutionFailure(
                                "Failed to render page ${pageIndex + 1} for OCR recognition."
                            )
                        )
                        pageInputWidthPx = pageBitmap.width
                        pageInputHeightPx = pageBitmap.height
                        pageStripCount = 1
                        try {
                            pageCandidateRegionsDetected = analysis.candidateImageRegions.size
                            totalCandidateRegionsDetected += pageCandidateRegionsDetected
                            for (region in analysis.candidateImageRegions) {
                                currentCoroutineContext().ensureActive()
                                val cropInfo = cropBitmapRegion(pageBitmap, region.boundingBox) ?: run {
                                    pageCandidateRegionsRejected++
                                    totalCandidateRegionsRejected++
                                    continue
                                }
                                try {
                                    // Avoid wasting OCR on flat decorative banners / blank rectangles
                                    if (!regionAnalyzer.hasLikelyTextContent(cropInfo.bitmap)) {
                                        pageCandidateRegionsRejected++
                                        totalCandidateRegionsRejected++
                                        continue
                                    }
                                    pageHasVisibleTextContent = true
                                    pageRegionsOcrProcessed++
                                    regionsOcrProcessed++

                                    val regionRotDeg = perRegionOrientationRotation[region.regionId] ?: 0
                                    if (regionRotDeg != 0 && pageAppliedRotationDeg == 0) {
                                        pageAppliedRotationDeg = regionRotDeg
                                    }
                                    when (
                                        val regionRes = recognizePageWithModels(
                                            pageIndex = pageIndex,
                                            models = modelsForPage,
                                            tessdataParentPath = tessdataParentPath,
                                            bitmap = cropInfo.bitmap,
                                            appliedClockwiseRotationDegrees = regionRotDeg
                                        )
                                    ) {
                                        is OcrProcessingResult.Failure -> {
                                            pageFailureReason = regionRes.reason
                                            pageFailureCategory = regionRes.failureCategory
                                            pageInitSucceeded = false
                                            break
                                        }
                                        is OcrProcessingResult.Success -> {
                                            pageVariantsAttempted += regionRes.pageResult.variantsAttempted
                                            totalRecognitionVariantsAttempted += regionRes.pageResult.variantsAttempted
                                            pagePsmModes.addAll(regionRes.pageResult.psmModesAttempted)
                                            pagePassWordCounts.addAll(regionRes.pageResult.perPassWordCounts)
                                            pagePassMeanConfs.addAll(regionRes.pageResult.perPassMeanConfidences)
                                            if (regionRes.pageResult.tesseractInitSucceeded != null) {
                                                pageInitSucceeded = regionRes.pageResult.tesseractInitSucceeded
                                            }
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
                        } finally {
                            if (!pageBitmap.isRecycled) {
                                pageBitmap.recycle()
                            }
                        }
                    } else {
                        // Source-aware full-page / bounded overlapping strip OCR
                        pageCandidateRegionsDetected = max(1, analysis.candidateImageRegions.size)
                        totalCandidateRegionsDetected += pageCandidateRegionsDetected

                        val directFullBmp = if (resPlan.strategy == OcrSourceResolutionStrategy.DIRECT_FULL_PAGE_IMAGE ||
                            resPlan.strategy == OcrSourceResolutionStrategy.STRIP_TILED_DIRECT_IMAGE
                        ) {
                            sourceExtractor.extractDirectFullPageBitmap(doc.getPage(pageIndex), rasterInspection)
                        } else {
                            null
                        }

                        if (directFullBmp != null) {
                            pageInputWidthPx = directFullBmp.width
                            pageInputHeightPx = directFullBmp.height
                        }

                        val stripWordLists = mutableListOf<List<OcrTextWord>>()
                        try {
                            for (strip in resPlan.strips) {
                                currentCoroutineContext().ensureActive()
                                val stripBitmap = if (directFullBmp != null) {
                                    sourceExtractor.sliceStripFromBitmap(directFullBmp, strip)
                                } else {
                                    sourceExtractor.renderStripFromPdf(
                                        inputFile = inputFile,
                                        pdfBoxRenderer = pdfBoxRenderer,
                                        pageIndex = pageIndex,
                                        canonical = canonical,
                                        plan = resPlan,
                                        strip = strip
                                    )
                                } ?: run {
                                    pageFailureReason = "Failed to render strip ${strip.stripIndex + 1} on page ${pageIndex + 1} for OCR."
                                    pageFailureCategory = OcrFailureCategory.RENDER_FAILED
                                    break
                                }

                                val ownsStrip = stripBitmap !== directFullBmp
                                try {
                                    if (regionAnalyzer.hasLikelyTextContent(stripBitmap)) {
                                        pageHasVisibleTextContent = true
                                    }
                                    pageRegionsOcrProcessed++
                                    regionsOcrProcessed++

                                    when (
                                        val stripRes = recognizePageWithModels(
                                            pageIndex = pageIndex,
                                            models = modelsForPage,
                                            tessdataParentPath = tessdataParentPath,
                                            bitmap = stripBitmap,
                                            appliedClockwiseRotationDegrees = pageAppliedRotationDeg
                                        )
                                    ) {
                                        is OcrProcessingResult.Failure -> {
                                            pageFailureReason = stripRes.reason
                                            pageFailureCategory = stripRes.failureCategory
                                            pageInitSucceeded = false
                                            break
                                        }
                                        is OcrProcessingResult.Success -> {
                                            pageVariantsAttempted += stripRes.pageResult.variantsAttempted
                                            totalRecognitionVariantsAttempted += stripRes.pageResult.variantsAttempted
                                            pagePsmModes.addAll(stripRes.pageResult.psmModesAttempted)
                                            pagePassWordCounts.addAll(stripRes.pageResult.perPassWordCounts)
                                            pagePassMeanConfs.addAll(stripRes.pageResult.perPassMeanConfidences)
                                            if (stripRes.pageResult.tesseractInitSucceeded != null) {
                                                pageInitSucceeded = stripRes.pageResult.tesseractInitSucceeded
                                            }
                                            val remappedStripWords = if (resPlan.isStripTiled) {
                                                OcrMixedContentMerger.remapRegionWordsToPage(
                                                    regionWords = stripRes.pageResult.words,
                                                    regionBox = strip.normalizedBox
                                                )
                                            } else {
                                                stripRes.pageResult.words
                                            }
                                            if (remappedStripWords.isNotEmpty()) {
                                                stripWordLists.add(remappedStripWords)
                                                stripRes.pageResult.averageConfidence?.let { pageResultConfidences.add(it) }
                                            } else {
                                                val hwWords = tryHandwritingFallback(
                                                    pageIndex = pageIndex,
                                                    bitmap = stripBitmap,
                                                    regionBox = strip.normalizedBox,
                                                    preferredLanguages = modelsForPage.map { it.code }
                                                )
                                                if (hwWords.isNotEmpty()) {
                                                    stripWordLists.add(hwWords)
                                                }
                                            }
                                        }
                                    }
                                } finally {
                                    if (ownsStrip && !stripBitmap.isRecycled) {
                                        stripBitmap.recycle()
                                    }
                                }
                            }
                        } finally {
                            if (directFullBmp != null && !directFullBmp.isRecycled) {
                                directFullBmp.recycle()
                            }
                        }

                        if (pageFailureReason == null && stripWordLists.isNotEmpty()) {
                            if (stripWordLists.size > 1) {
                                val mergedStrips = OcrAutoDetectionPipeline.deduplicateAndMergeWords(
                                    pageIndex = pageIndex,
                                    passWordLists = stripWordLists,
                                    detectedScripts = allDetectedScripts.distinctBy { it.scriptName },
                                    appliedModelCodes = modelsForPage.map { it.code },
                                    mergeVariantPasses = true,
                                    variantsAttempted = pageVariantsAttempted.coerceAtLeast(1)
                                )
                                rawRecognizedWords.addAll(mergedStrips.words)
                            } else {
                                rawRecognizedWords.addAll(stripWordLists.first())
                            }
                        }
                    }

                    currentCoroutineContext().ensureActive()

                    if (pageFailureReason != null) {
                        fileIo.deleteSafely(outputTargetFile)
                        val failureMessage = if (pageFailureCategory == OcrFailureCategory.TEXT_LAYER_EMBEDDING_FAILED) {
                            "$pageFailureReason Your original PDF has not been changed."
                        } else {
                            "OCR failed on page ${pageIndex + 1}: $pageFailureReason"
                        }
                        return@withContext RawOperationOutput.Failed(
                            ProcessingError.ExecutionFailure(
                                userMessage = failureMessage,
                                code = pageFailureCategory?.name ?: "EXECUTION_FAILURE"
                            )
                        )
                    }

                    // Text-aware + spatial deduplication against existing embedded digital text on mixed pages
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
                        extractVerificationToken(analysis.embeddedFullText)?.let { token ->
                            if (verificationSampleTokens.size < 8) {
                                verificationSampleTokens.add(token)
                            }
                            perPageVerificationTokens.getOrPut(pageIndex) { mutableListOf() }.add(token)
                        }
                    }

                    val wordsToEmbed = mergeResult.newOcrWordsToEmbed
                    var embeddedOnPage = 0
                    var pageEmbeddingReport: com.example.foliodesk.core.shared.ocr.TextLayerEmbeddingReport? = null
                    var pageAvgConf: Float? = null
                    var pageIsBlank = false
                    var pageHadZeroWordsDespiteContent = false
                    var pageLowConfWarning = false

                    if (wordsToEmbed.isEmpty()) {
                        val invalidGeometryRecognizedCount = rawRecognizedWords.count { !it.boundingBox.isValid }
                        if (rawRecognizedWords.isNotEmpty() && mergeResult.duplicateEmbeddedWordsSkipped == 0 && invalidGeometryRecognizedCount > 0) {
                            pageFailureCategory = OcrFailureCategory.TEXT_LAYER_EMBEDDING_FAILED
                            logger.warn(
                                "OcrPdfOperation",
                                "OCR aborted at stage=text_layer_embedding: " +
                                    "category=${OcrFailureCategory.TEXT_LAYER_EMBEDDING_FAILED} " +
                                    "page=${pageIndex + 1}/$pageCount " +
                                    "received=${rawRecognizedWords.size} " +
                                    "written=0 " +
                                    "skipped=0 " +
                                    "unsupportedGlyphs=0 " +
                                    "invalidGeometry=$invalidGeometryRecognizedCount " +
                                    "writeFailures=0"
                            )
                            fileIo.deleteSafely(outputTargetFile)
                            return@withContext RawOperationOutput.Failed(
                                ProcessingError.ExecutionFailure(
                                    userMessage = "Text-layer embedding failed on page ${pageIndex + 1}: recognized word coordinates were invalid ($invalidGeometryRecognizedCount word(s) rejected). Your original PDF has not been changed.",
                                    code = OcrFailureCategory.TEXT_LAYER_EMBEDDING_FAILED.name
                                )
                            )
                        }
                        if (!isMixedRegionPage) {
                            if (pageHasVisibleTextContent) {
                                pageHadZeroWordsDespiteContent = true
                                pageFailureCategory = OcrFailureCategory.ZERO_WORDS_RECOGNIZED
                                zeroWordOcrPages.add(pageIndex)
                            } else {
                                pageIsBlank = true
                                blankOrEmptyPages++
                            }
                        } else if (pageRegionsOcrProcessed > 0 && rawRecognizedWords.isEmpty()) {
                            // Mixed page had text-bearing image regions processed by OCR, yet OCR returned 0 words
                            pageHadZeroWordsDespiteContent = true
                            pageFailureCategory = OcrFailureCategory.ZERO_WORDS_RECOGNIZED
                            zeroWordOcrPages.add(pageIndex)
                        }
                    } else {
                        val builtLines = OcrMixedContentMerger.buildLinesFromWords(wordsToEmbed)
                        val wordConfs = wordsToEmbed.mapNotNull { it.confidence }
                        pageAvgConf = if (pageResultConfidences.isNotEmpty()) {
                            pageResultConfidences.average().toFloat()
                        } else if (wordConfs.isNotEmpty()) {
                            wordConfs.average().toFloat()
                        } else {
                            null
                        }
                        if (pageAvgConf != null && pageAvgConf < LOW_CONFIDENCE_WARNING_THRESHOLD) {
                            pageLowConfWarning = true
                            lowConfidencePages.add(pageIndex)
                        }

                        val pageResultToEmbed = OcrPageResult(
                            pageIndex = pageIndex,
                            fullText = builtLines.joinToString("\n") { it.text }.ifBlank {
                                wordsToEmbed.joinToString(" ") { it.text }
                            },
                            words = wordsToEmbed,
                            lines = builtLines,
                            averageConfidence = pageAvgConf,
                            detectedScripts = allDetectedScripts.distinctBy { it.scriptName },
                            appliedModelCodes = modelsForPage.map { it.code },
                            variantsAttempted = pageVariantsAttempted.coerceAtLeast(1),
                            appliedOrientationCorrectionDegrees = pageAppliedRotationDeg,
                            psmModesAttempted = pagePsmModes.distinct(),
                            perPassWordCounts = pagePassWordCounts,
                            perPassMeanConfidences = pagePassMeanConfs,
                            tesseractInitSucceeded = pageInitSucceeded
                        )
                        val embeddingReport = textLayerWriter.embedInvisibleTextLayerWithReport(
                            document = doc,
                            page = doc.getPage(pageIndex),
                            pageResult = pageResultToEmbed,
                            fontBundle = fontBundle
                        )
                        pageEmbeddingReport = embeddingReport
                        embeddedOnPage = embeddingReport.wordsSuccessfullyWritten

                        if (embeddingReport.hasSignificantEmbeddingFailure) {
                            pageFailureCategory = OcrFailureCategory.TEXT_LAYER_EMBEDDING_FAILED
                            logger.warn(
                                "OcrPdfOperation",
                                "OCR aborted at stage=text_layer_embedding: " +
                                    "category=${OcrFailureCategory.TEXT_LAYER_EMBEDDING_FAILED} " +
                                    "page=${pageIndex + 1}/$pageCount " +
                                    "received=${embeddingReport.candidateWordsReceived} " +
                                    "written=${embeddingReport.wordsSuccessfullyWritten} " +
                                    "skipped=${embeddingReport.wordsSkipped} " +
                                    "unsupportedGlyphs=${embeddingReport.wordsRejectedUnsupportedGlyphs} " +
                                    "invalidGeometry=${embeddingReport.wordsRejectedInvalidGeometry} " +
                                    "writeFailures=${embeddingReport.textMatrixOrWriteFailures}"
                            )
                            fileIo.deleteSafely(outputTargetFile)
                            val detailCause = when {
                                embeddingReport.textMatrixOrWriteFailures > 0 ->
                                    "PDF text-layer write errors occurred (${embeddingReport.textMatrixOrWriteFailures} word(s) failed)."
                                embeddingReport.wordsRejectedUnsupportedGlyphs > 0 ->
                                    "recognized glyphs could not be encoded into the searchable PDF font (${embeddingReport.wordsRejectedUnsupportedGlyphs} word(s) unsupported)."
                                embeddingReport.wordsRejectedInvalidGeometry > 0 ->
                                    "recognized word coordinates were invalid (${embeddingReport.wordsRejectedInvalidGeometry} word(s) rejected)."
                                else ->
                                    "recognized text could not be written (${embeddingReport.wordsSuccessfullyWritten} of ${embeddingReport.candidateWordsReceived} word(s) embedded)."
                            }
                            return@withContext RawOperationOutput.Failed(
                                ProcessingError.ExecutionFailure(
                                    userMessage = "Text-layer embedding failed on page ${pageIndex + 1}: $detailCause Your original PDF has not been changed.",
                                    code = OcrFailureCategory.TEXT_LAYER_EMBEDDING_FAILED.name
                                )
                            )
                        }

                        totalRecognizedWords += embeddedOnPage
                        pageResultToEmbed.averageConfidence?.let { pageConfidences.add(it) }

                        val pageOcrTokens = embeddingReport.embeddedVerificationTokens.ifEmpty {
                            wordsToEmbed
                                .map { it.text.trim() }
                                .filter { token -> token.length >= 2 && token.none { it.isISOControl() } && token.any { it.isLetterOrDigit() } }
                                .distinct()
                                .take(3)
                        }
                        if (pageOcrTokens.isNotEmpty()) {
                            if (verificationSampleTokens.size < 10) {
                                verificationSampleTokens.add(pageOcrTokens.first())
                            }
                            perPageVerificationTokens.getOrPut(pageIndex) { mutableListOf() }.addAll(pageOcrTokens)
                        }
                    }

                    logger.info(
                        "OcrPdfOperation",
                        "Page ${pageIndex + 1}/$pageCount: strategy=${resPlan.strategy} input=${pageInputWidthPx}x${pageInputHeightPx} " +
                            "dpi=${resPlan.effectiveDpi.roundToInt()} strips=$pageStripCount pdfRot=${canonical.normalizedRotation} " +
                            "osdRot=$pageAppliedRotationDeg models=${modelsForPage.map { it.code }} " +
                            "words=${rawRecognizedWords.size} embedded=$embeddedOnPage " +
                            "embedReport=[recv=${pageEmbeddingReport?.candidateWordsReceived ?: 0},written=${pageEmbeddingReport?.wordsSuccessfullyWritten ?: 0}," +
                            "skip=${pageEmbeddingReport?.wordsSkipped ?: 0},glyphRej=${pageEmbeddingReport?.wordsRejectedUnsupportedGlyphs ?: 0}," +
                            "geomRej=${pageEmbeddingReport?.wordsRejectedInvalidGeometry ?: 0},writeFail=${pageEmbeddingReport?.textMatrixOrWriteFailures ?: 0}," +
                            "validPos=${pageEmbeddingReport?.wordsWithValidEmbeddedPositions ?: 0}] conf=${pageAvgConf?.roundToInt()}"
                    )

                    if (wordsToEmbed.isNotEmpty() && textLanguageIdentifier.isAvailableOffline) {
                        val recognizedBlocks = OcrTextLanguageAnalyzer.splitIndependentTextBlocks(
                            OcrMixedContentMerger.buildLinesFromWords(wordsToEmbed).joinToString("\n") { it.text }
                        )
                        val recLangSummary = OcrTextLanguageAnalyzer.analyzeBlocks(
                            blocks = recognizedBlocks,
                            identifier = textLanguageIdentifier,
                            regionLabelPrefix = "langid_ocr_p${pageIndex + 1}"
                        )
                        if (recLangSummary.blockReports.isNotEmpty()) {
                            perPageLangIdReports.getOrPut(pageIndex) { mutableListOf() }
                                .addAll(recLangSummary.blockReports)
                        }
                    }

                    perPageDiagnostics.add(
                        OcrPageDiagnostics(
                            pageIndex = pageIndex,
                            requiredOcr = true,
                            isBlankPage = pageIsBlank,
                            candidateRegionsDetected = pageCandidateRegionsDetected,
                            candidateRegionsRejected = pageCandidateRegionsRejected,
                            regionsOcrProcessed = pageRegionsOcrProcessed,
                            recognitionVariantsAttempted = pageVariantsAttempted,
                            wordsRecognizedCount = rawRecognizedWords.size,
                            wordsEmbeddedCount = embeddedOnPage,
                            duplicateEmbeddedWordsSkipped = mergeResult.duplicateEmbeddedWordsSkipped,
                            averageConfidence = pageAvgConf,
                            appliedOrientationCorrectionDegrees = pageAppliedRotationDeg,
                            detectedRasterOrientationDegrees = pageAppliedRotationDeg,
                            hadZeroWordsDespiteVisibleContent = pageHadZeroWordsDespiteContent,
                            lowConfidenceWarning = pageLowConfWarning,
                            pdfPageRotationDegrees = canonical.normalizedRotation,
                            sourceResolutionStrategy = resPlan.strategy,
                            effectiveRenderDpi = resPlan.effectiveDpi,
                            inputImageWidthPx = pageInputWidthPx,
                            inputImageHeightPx = pageInputHeightPx,
                            stripCount = pageStripCount,
                            resolvedModelCodes = modelsForPage.map { it.code },
                            psmModesAttempted = pagePsmModes.distinct(),
                            perPassWordCounts = pagePassWordCounts,
                            perPassMeanConfidences = pagePassMeanConfs,
                            tesseractInitSucceeded = pageInitSucceeded,
                            failureCategory = pageFailureCategory,
                            autoDetectionRegionLogs = perPageRegionLogs[pageIndex].orEmpty(),
                            textLanguageBlockReports = perPageLangIdReports[pageIndex].orEmpty(),
                            probeModelsAttempted = perPageProbeModels[pageIndex].orEmpty().distinct(),
                            detectedScriptsSummary = perPageDetected[pageIndex].orEmpty().map { d ->
                                if (d.suggestedLanguageCode != null) "${d.scriptName}(${d.suggestedLanguageCode})" else d.scriptName
                            },
                            embeddingReport = pageEmbeddingReport,
                            failureReason = pageFailureReason
                        )
                    )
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

                val warningNotes = mutableListOf<String>()
                if (uncertainPages.isNotEmpty()) {
                    val pageNums = uncertainPages.map { it + 1 }.joinToString(", ")
                    warningNotes.add(
                        "Automatic script detection was uncertain on page(s) $pageNums; retry with manual language selection for best accuracy."
                    )
                }
                if (zeroWordOcrPages.isNotEmpty()) {
                    val pageNums = zeroWordOcrPages.map { it + 1 }.joinToString(", ")
                    warningNotes.add(
                        "OCR found no recognizable words despite visible content on page(s) $pageNums; check selected language(s) or try manual selection."
                    )
                }
                if (lowConfidencePages.isNotEmpty()) {
                    val pageNums = lowConfidencePages.map { it + 1 }.joinToString(", ")
                    warningNotes.add(
                        "Low OCR confidence on page(s) $pageNums; verify recognized text or retry with specific manual language packs."
                    )
                }
                val uncertaintyNote = warningNotes.takeIf { it.isNotEmpty() }?.joinToString(" ")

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
                    handwritingStatusNote = hwDesc.statusSummary,
                    pagesRequiringOcr = pagesNeedingOcr.size,
                    candidateRegionsDetected = totalCandidateRegionsDetected,
                    candidateRegionsRejected = totalCandidateRegionsRejected,
                    recognitionVariantsAttempted = totalRecognitionVariantsAttempted,
                    zeroWordOcrPages = zeroWordOcrPages,
                    lowConfidencePages = lowConfidencePages,
                    wordsEmbeddedCount = totalRecognizedWords,
                    perPageDiagnostics = perPageDiagnostics,
                    selectedLanguageCodes = spec.manualLanguageCodes,
                    installedModelCodes = installedCodesSnapshot,
                    tessdataDirectoryPath = tessdataParentPath,
                    textLanguageIdentifierUsed = if (textLanguageIdentifier.isAvailableOffline) {
                        textLanguageIdentifier.identifierName
                    } else {
                        null
                    },
                    autoDetectionDiagnosticsNote = if (spec.languageMode == OcrLanguageMode.AUTO_DETECT) {
                        val scriptSummary = mergedDetected.joinToString(", ") { d ->
                            if (d.suggestedLanguageCode != null) "${d.scriptName}/${d.suggestedLanguageCode}" else d.scriptName
                        }.ifBlank { "none" }
                        val probesUsed = perPageProbeModels.values.flatten().distinct()
                        "scripts=[$scriptSummary]; models=${finalModels.map { it.code }}; probes=$probesUsed"
                    } else {
                        null
                    }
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
                            expectedSearchableTokens = verificationSampleTokens.distinct(),
                            expectedPerPageSearchableTokens = perPageVerificationTokens.mapValues { (_, list) -> list.distinct() }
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

    private fun resolveRecommendedRotation(det: com.example.foliodesk.core.shared.ocr.OcrPageScriptDetection): Int {
        val normRot = OcrAutoDetectionPipeline.normalizeRightAngle(det.rotateDegrees)
        if (normRot == 0) return 0
        return if (det.orientationConfidence >= OcrAutoDetectionPipeline.MIN_OSD_ORIENTATION_CONFIDENCE) {
            normRot
        } else {
            0
        }
    }

    /**
     * Runs recognition for a page or region using the planned models (partitioned into memory-safe
     * sequential batches when > 3 models are requested), optionally rotating ONLY the recognition
     * bitmap for OSD orientation correction and remapping recognized coordinates back into the
     * original upright image space before text-aware deduplication.
     */
    private suspend fun recognizePageWithModels(
        pageIndex: Int,
        models: List<OcrModelDefinition>,
        tessdataParentPath: String,
        bitmap: Bitmap,
        appliedClockwiseRotationDegrees: Int = 0
    ): OcrProcessingResult {
        val normRot = OcrAutoDetectionPipeline.normalizeRightAngle(appliedClockwiseRotationDegrees)
        val rotatedPrepared = OcrImagePreprocessor.rotateBitmapClockwise(bitmap, normRot)
        return try {
            val batches = OcrAutoDetectionPipeline.partitionModelsIntoSafeBatches(
                models = models,
                maxConcurrentPerInit = OcrAutoDetectionPipeline.MAX_CONCURRENT_MODELS_PER_INIT
            )
            if (batches.isEmpty()) {
                return OcrProcessingResult.Failure("No OCR models provided for recognition.", recoverable = true)
            }

            val handle = AndroidBitmapOcrImageHandle(rotatedPrepared.bitmap)
            val passWordLists = mutableListOf<List<OcrTextWord>>()
            val collectedScripts = mutableListOf<OcrDetectedScript>()
            val collectedPsms = mutableListOf<Int>()
            val collectedPassWordCounts = mutableListOf<Int>()
            val collectedPassConfs = mutableListOf<Float?>()
            var initSucceeded: Boolean? = null
            var totalVariants = 0

            for (batch in batches) {
                currentCoroutineContext().ensureActive()
                when (
                    val res = ocrEngine.recognizePage(
                        OcrProcessingRequest(
                            pageIndex = pageIndex,
                            models = batch,
                            tessdataParentPath = tessdataParentPath,
                            imageHandle = handle
                        )
                    )
                ) {
                    is OcrProcessingResult.Failure -> return res
                    is OcrProcessingResult.Success -> {
                        totalVariants += res.pageResult.variantsAttempted
                        collectedScripts.addAll(res.pageResult.detectedScripts)
                        collectedPsms.addAll(res.pageResult.psmModesAttempted)
                        collectedPassWordCounts.addAll(res.pageResult.perPassWordCounts)
                        collectedPassConfs.addAll(res.pageResult.perPassMeanConfidences)
                        if (res.pageResult.tesseractInitSucceeded != null) {
                            initSucceeded = res.pageResult.tesseractInitSucceeded
                        }
                        val wordsInOriginalOrientation = if (normRot != 0) {
                            OcrAutoDetectionPipeline.remapWordsFromRotatedImage(
                                words = res.pageResult.words,
                                appliedClockwiseRotationDegrees = normRot
                            )
                        } else {
                            res.pageResult.words
                        }
                        passWordLists.add(wordsInOriginalOrientation)
                    }
                }
            }

            val rawNonBlankReturnedCount = passWordLists.sumOf { list -> list.count { it.text.isNotBlank() } }
            val invalidGeometryReturnedCount = passWordLists.sumOf { list ->
                list.count { it.text.isNotBlank() && !it.boundingBox.isValid }
            }
            val deduped: OcrPageResult = OcrAutoDetectionPipeline.deduplicateAndMergeWords(
                pageIndex = pageIndex,
                passWordLists = passWordLists,
                detectedScripts = collectedScripts.distinctBy { it.scriptName },
                appliedModelCodes = models.map { it.code },
                mergeVariantPasses = batches.size > 1,
                variantsAttempted = totalVariants.coerceAtLeast(1)
            ).copy(
                appliedOrientationCorrectionDegrees = normRot,
                psmModesAttempted = collectedPsms.distinct(),
                perPassWordCounts = collectedPassWordCounts,
                perPassMeanConfidences = collectedPassConfs,
                tesseractInitSucceeded = initSucceeded
            )
            if (deduped.words.isEmpty() && rawNonBlankReturnedCount > 0 && invalidGeometryReturnedCount > 0) {
                logger.warn(
                    "OcrPdfOperation",
                    "OCR aborted at stage=text_layer_embedding: " +
                        "category=${OcrFailureCategory.TEXT_LAYER_EMBEDDING_FAILED} " +
                        "page=${pageIndex + 1} " +
                        "received=$rawNonBlankReturnedCount " +
                        "written=0 " +
                        "invalidGeometry=$invalidGeometryReturnedCount"
                )
                return OcrProcessingResult.Failure(
                    reason = "Text-layer embedding failed on page ${pageIndex + 1}: recognized word coordinates were invalid ($invalidGeometryReturnedCount word(s) rejected).",
                    recoverable = false,
                    failureCategory = OcrFailureCategory.TEXT_LAYER_EMBEDDING_FAILED
                )
            }
            OcrProcessingResult.Success(deduped)
        } finally {
            rotatedPrepared.recycleIfOwned()
        }
    }

    private fun selectOsdStrips(plan: OcrPageResolutionPlan): List<com.example.foliodesk.core.shared.ocr.OcrStripTileSpec> {
        if (plan.strips.size <= 3) return plan.strips
        val midIdx = plan.strips.size / 2
        return listOf(plan.strips.first(), plan.strips[midIdx], plan.strips.last())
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

    private fun extractVerificationToken(text: String): String? {
        return text
            .split(Regex("\\s+"))
            .map { it.trim() }
            .firstOrNull { token -> token.length >= 2 && token.any { it.isLetterOrDigit() } }
    }

    companion object {
        const val MIN_EMBEDDED_NON_WHITESPACE_CHARS = 12
        const val LOW_CONFIDENCE_WARNING_THRESHOLD = 55f

        fun hasMeaningfulEmbeddedText(rawText: String): Boolean {
            val nonWhitespaceCount = rawText.count { !it.isWhitespace() && !it.isISOControl() }
            return nonWhitespaceCount >= MIN_EMBEDDED_NON_WHITESPACE_CHARS
        }
    }
}
