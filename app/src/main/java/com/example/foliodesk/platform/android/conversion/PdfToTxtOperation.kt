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
import com.example.foliodesk.core.shared.ocr.OcrDetectedScript
import com.example.foliodesk.core.shared.ocr.OcrJobSummary
import com.example.foliodesk.core.shared.ocr.OcrLanguageCatalog
import com.example.foliodesk.core.shared.ocr.OcrLanguageMode
import com.example.foliodesk.core.shared.ocr.OcrModelDefinition
import com.example.foliodesk.core.shared.ocr.OcrModelManager
import com.example.foliodesk.core.shared.ocr.OcrProcessingEngine
import com.example.foliodesk.core.shared.ocr.OcrProcessingRequest
import com.example.foliodesk.core.shared.ocr.OcrProcessingResult
import com.example.foliodesk.core.shared.ocr.OcrScriptDetectionRequest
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
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Offline PDF-to-TXT extraction engine.
 *
 * - Extracts embedded Unicode text directly from digital PDFs and searchable OCR PDFs without duplication.
 * - Detects scanned pages lacking embedded text and runs the existing OCR pipeline on those pages only
 *   (honoring Auto-Detect / Manual language selection and explicit model-download consent).
 * - Handles mixed digital/scanned PDFs, blank pages, Unicode scripts (Bengali, Hindi, English, etc.),
 *   and produces verified UTF-8 `.txt` output with optional readable page separators.
 */
class PdfToTxtOperation(
    private val fileIo: PdfFileIo,
    private val modelManager: OcrModelManager?,
    private val ocrEngine: OcrProcessingEngine?,
    private val logger: DiagnosticLogger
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
                val embeddedTexts = ArrayList<String>(pageCount)
                val scannedPageIndices = mutableListOf<Int>()
                val digitalPageIndices = mutableSetOf<Int>()
                val embeddedSample = StringBuilder()

                // Pass 1: Extract embedded text page by page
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
                    if (OcrPdfOperation.hasMeaningfulEmbeddedText(cleaned)) {
                        digitalPageIndices.add(i)
                        if (embeddedSample.length < 4000) {
                            embeddedSample.append(cleaned).append('\n')
                        }
                    } else if (cleaned.isNotBlank()) {
                        // Short meaningful digital text (e.g., short title/number) without OCR duplication
                        digitalPageIndices.add(i)
                    } else {
                        scannedPageIndices.add(i)
                    }
                }

                val finalPageTexts = embeddedTexts.toMutableList()
                val warnings = mutableListOf<String>()
                var ocrPagesExtracted = 0
                var blankPages = 0
                var ocrSummary: OcrJobSummary? = null

                // Pass 2: Run OCR on scanned pages only when enabled and engine/modelManager available
                if (scannedPageIndices.isNotEmpty() && spec.enableOcrForScannedPages &&
                    modelManager != null && ocrEngine != null
                ) {
                    val pdfBoxRenderer = PDFRenderer(doc)
                    val tessdataParentPath = modelManager.getTessdataParentDirectoryPath()
                    val perPagePlannedModels = LinkedHashMap<Int, List<OcrModelDefinition>>()
                    val detectedScriptsAll = mutableListOf<OcrDetectedScript>()
                    val uncertainPages = mutableListOf<Int>()
                    val usedModels = LinkedHashMap<String, OcrModelDefinition>()
                    val pageConfidences = mutableListOf<Float>()
                    var totalRecognizedWords = 0

                    if (spec.ocrLanguageMode == OcrLanguageMode.MANUAL) {
                        val manualModels = OcrLanguageCatalog.resolveRecognitionModels(spec.manualLanguageCodes)
                        val missing = modelManager.missingModels(manualModels)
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
                        modelManager.markModelsInUse(request.requestId, lockedModelCodes)
                        scannedPageIndices.forEach { perPagePlannedModels[it] = manualModels }
                    } else {
                        if (ocrEngine.requiresOsdModelForAutoDetect && !modelManager.isInstalled(OcrLanguageCatalog.OSD_MODEL)) {
                            return@withContext RawOperationOutput.Failed(
                                ProcessingError.MissingOcrModels(
                                    missingModels = listOf(OcrLanguageCatalog.OSD_MODEL),
                                    requiresOsdDownload = true,
                                    userMessage = "Scanned page(s) detected. Download the script-detection pack to automatically extract text."
                                )
                            )
                        }
                        lockedModelCodes.add(OcrLanguageCatalog.OSD_MODEL.code)
                        modelManager.markModelsInUse(request.requestId, lockedModelCodes)

                        val installedCodes = modelManager.installedModelCodes()
                        val perPageDetected = LinkedHashMap<Int, List<OcrDetectedScript>>()
                        val docEmbeddedScripts = if (embeddedSample.isNotBlank()) {
                            OcrAutoDetectionPipeline.detectScriptsFromUnicodeText(embeddedSample.toString(), "embedded")
                        } else emptyList()

                        scannedPageIndices.forEachIndexed { idx, pageIndex ->
                            currentCoroutineContext().ensureActive()
                            onProgress(
                                ProcessingProgress(
                                    fraction = (0.36f + (idx.toFloat() / scannedPageIndices.size.toFloat()) * 0.16f)
                                        .coerceIn(0.36f, 0.52f),
                                    stageLabel = "Detecting script on scanned page ${pageIndex + 1} of $pageCount",
                                    processedUnits = idx,
                                    totalUnits = scannedPageIndices.size
                                )
                            )
                            val bmp = renderPageForOcr(inputFile, pdfBoxRenderer, doc.getPage(pageIndex), pageIndex, minOf(spec.targetDpi, 180))
                            if (bmp != null) {
                                val det = try {
                                    ocrEngine.detectPageScripts(
                                        OcrScriptDetectionRequest(
                                            pageIndex = pageIndex,
                                            tessdataParentPath = tessdataParentPath,
                                            imageHandle = AndroidBitmapOcrImageHandle(bmp),
                                            installedModelCodes = installedCodes
                                        )
                                    )
                                } finally {
                                    if (!bmp.isRecycled) bmp.recycle()
                                }
                                if (det.detectedScripts.isNotEmpty()) {
                                    perPageDetected[pageIndex] = det.detectedScripts
                                    detectedScriptsAll.addAll(det.detectedScripts)
                                } else {
                                    uncertainPages.add(pageIndex)
                                }
                            }
                        }

                        val mergedScripts = (detectedScriptsAll + docEmbeddedScripts)
                            .groupBy { it.scriptName }
                            .values
                            .map { g -> g.maxBy { it.confidence } }
                            .sortedByDescending { it.confidence }

                        if (mergedScripts.isEmpty()) {
                            // If all scanned pages are genuinely blank (no scripts detected & no digital text)
                            if (digitalPageIndices.isEmpty()) {
                                warnings.add("No recognizable text was detected on scanned pages (pages may be blank).")
                                blankPages = scannedPageIndices.size
                            }
                        } else {
                            val fallbackModels = OcrAutoDetectionPipeline.planModelsForDetectedScripts(mergedScripts, installedCodes)
                            val allRequired = LinkedHashMap<String, OcrModelDefinition>()
                            for (p in scannedPageIndices) {
                                val pageScripts = perPageDetected[p]
                                val planned = if (!pageScripts.isNullOrEmpty()) {
                                    OcrAutoDetectionPipeline.planModelsForDetectedScripts(pageScripts, installedCodes)
                                } else fallbackModels
                                perPagePlannedModels[p] = planned
                                planned.forEach { allRequired[it.code] = it }
                            }
                            val missing = modelManager.missingModels(allRequired.values.toList())
                            if (missing.isNotEmpty()) {
                                return@withContext RawOperationOutput.Failed(
                                    ProcessingError.MissingOcrModels(
                                        missingModels = missing,
                                        detectedScripts = mergedScripts,
                                        userMessage = "Detected ${mergedScripts.joinToString(", ") { it.scriptName }} on scanned page(s). Download ${
                                            missing.joinToString(", ") { it.displayName }
                                        } to continue."
                                    )
                                )
                            }
                            lockedModelCodes.addAll(allRequired.keys)
                            modelManager.markModelsInUse(request.requestId, lockedModelCodes)
                        }
                    }

                    // Run OCR on planned scanned pages
                    val ocrTargets = scannedPageIndices.filter { !perPagePlannedModels[it].isNullOrEmpty() }
                    ocrTargets.forEachIndexed { idx, pageIndex ->
                        currentCoroutineContext().ensureActive()
                        val modelsForPage = perPagePlannedModels[pageIndex].orEmpty()
                        modelsForPage.forEach { usedModels[it.code] = it }
                        onProgress(
                            ProcessingProgress(
                                fraction = (0.54f + (idx.toFloat() / maxOf(1, ocrTargets.size).toFloat()) * 0.36f)
                                    .coerceIn(0.54f, 0.90f),
                                stageLabel = "Running OCR on page ${pageIndex + 1} of $pageCount",
                                processedUnits = idx,
                                totalUnits = ocrTargets.size
                            )
                        )
                        val bmp = renderPageForOcr(inputFile, pdfBoxRenderer, doc.getPage(pageIndex), pageIndex, spec.targetDpi)
                        if (bmp != null) {
                            val ocrRes = try {
                                ocrEngine.recognizePage(
                                    OcrProcessingRequest(
                                        pageIndex = pageIndex,
                                        models = modelsForPage,
                                        tessdataParentPath = tessdataParentPath,
                                        imageHandle = AndroidBitmapOcrImageHandle(bmp)
                                    )
                                )
                            } finally {
                                if (!bmp.isRecycled) bmp.recycle()
                            }
                            when (ocrRes) {
                                is OcrProcessingResult.Failure -> {
                                    return@withContext RawOperationOutput.Failed(
                                        ProcessingError.ExecutionFailure("OCR failed on page ${pageIndex + 1}: ${ocrRes.reason}")
                                    )
                                }
                                is OcrProcessingResult.Success -> {
                                    val deduped = OcrAutoDetectionPipeline.deduplicateAndMergeWords(
                                        pageIndex = pageIndex,
                                        passWordLists = listOf(ocrRes.pageResult.words),
                                        detectedScripts = ocrRes.pageResult.detectedScripts,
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
                            averageConfidence = if (pageConfidences.isNotEmpty()) pageConfidences.average().toFloat() else null
                        )
                    }
                } else if (scannedPageIndices.isNotEmpty()) {
                    blankPages = scannedPageIndices.size
                    if (!spec.enableOcrForScannedPages) {
                        warnings.add("${scannedPageIndices.size} page(s) had no embedded text (OCR fallback disabled).")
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

    private fun reconstructReadingOrderText(words: List<com.example.foliodesk.core.shared.ocr.OcrTextWord>): String {
        if (words.isEmpty()) return ""
        val lines = mutableListOf<MutableList<com.example.foliodesk.core.shared.ocr.OcrTextWord>>()
        val sorted = words.sortedWith(
            compareBy<com.example.foliodesk.core.shared.ocr.OcrTextWord> { it.boundingBox.top }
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
