package com.example.foliodesk.platform.android.ocr

import android.graphics.Bitmap
import com.example.foliodesk.core.shared.ocr.OcrAutoDetectionPipeline
import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import com.example.foliodesk.core.shared.ocr.OcrDetectedScript
import com.example.foliodesk.core.shared.ocr.OcrFailureCategory
import com.example.foliodesk.core.shared.ocr.OcrLanguageCatalog
import com.example.foliodesk.core.shared.ocr.OcrPageImageHandle
import com.example.foliodesk.core.shared.ocr.OcrPageResult
import com.example.foliodesk.core.shared.ocr.OcrPageScriptDetection
import com.example.foliodesk.core.shared.ocr.OcrProcessingEngine
import com.example.foliodesk.core.shared.ocr.OcrProcessingRequest
import com.example.foliodesk.core.shared.ocr.OcrProcessingResult
import com.example.foliodesk.core.shared.ocr.OcrRegionDetectionLog
import com.example.foliodesk.core.shared.ocr.OcrScriptDetectionRequest
import com.example.foliodesk.core.shared.ocr.OcrTextWord
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.googlecode.tesseract.android.TessBaseAPI
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * Android-side [OcrPageImageHandle] wrapping an ARGB_8888 [Bitmap] without leaking Android types
 * into the pure-Kotlin `core/shared` layer.
 */
class AndroidBitmapOcrImageHandle(
    val bitmap: Bitmap
) : OcrPageImageHandle {
    override val widthPx: Int get() = bitmap.width
    override val heightPx: Int get() = bitmap.height
}

/**
 * Production on-device OCR engine backed by Tesseract4Android 4.9.0 (Apache-2.0, Tesseract 5 LSTM).
 *
 * Concurrency & native memory guarantees:
 * - Strictly serialized via [engineMutex] so a native [TessBaseAPI] instance is never shared concurrently.
 * - Releases native resources deterministically via `tess.recycle()` in `finally`.
 * - Respects coroutine cancellation via `tess.stop()`.
 * - Supports full language & script model specs (`eng`, `ben`, `script/Devanagari`, `eng+ben`, etc.).
 * - Supports page & sub-region Orientation and Script Detection (`osd.traineddata`, `PSM_OSD_ONLY`)
 *   for automatic multilingual and mixed-script detection.
 */
class TesseractAndroidOcrEngine(
    private val logger: DiagnosticLogger
) : OcrProcessingEngine {

    override val engineName: String = "Tesseract4Android 4.9.0"
    override val requiresOsdModelForAutoDetect: Boolean = true

    private val engineMutex = Mutex()
    private val osdInitAttemptCounter = AtomicInteger(0)

    override suspend fun detectPageScripts(request: OcrScriptDetectionRequest): OcrPageScriptDetection =
        engineMutex.withLock {
            withContext(Dispatchers.Default) {
                currentCoroutineContext().ensureActive()

                val bitmapHandle = request.imageHandle as? AndroidBitmapOcrImageHandle
                    ?: return@withContext OcrPageScriptDetection(
                        pageIndex = request.pageIndex,
                        detectedScripts = emptyList(),
                        isUncertain = true,
                        uncertaintyReason = "Page image was unavailable for script detection."
                    )

                val bitmap = bitmapHandle.bitmap
                if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
                    return@withContext OcrPageScriptDetection(
                        pageIndex = request.pageIndex,
                        detectedScripts = emptyList(),
                        isUncertain = true,
                        uncertaintyReason = "Rendered page image was empty."
                    )
                }

                val tessdataDir = File(request.tessdataParentPath, "tessdata")
                val osdFile = File(tessdataDir, OcrLanguageCatalog.OSD_MODEL.relativePathInTessdata)
                if (!osdFile.exists() || !osdFile.isFile) {
                    return@withContext OcrPageScriptDetection(
                        pageIndex = request.pageIndex,
                        detectedScripts = emptyList(),
                        isUncertain = true,
                        uncertaintyReason = "Automatic script detection pack (osd.traineddata) is not installed.",
                        failureCategory = OcrFailureCategory.OSD_MISSING,
                        osdInitSucceeded = false
                    )
                }
                if (!osdFile.canRead() || osdFile.length() <= 0L) {
                    return@withContext OcrPageScriptDetection(
                        pageIndex = request.pageIndex,
                        detectedScripts = emptyList(),
                        isUncertain = true,
                        uncertaintyReason = "Automatic script detection pack (osd.traineddata) is unreadable or corrupted. Re-download to repair.",
                        failureCategory = OcrFailureCategory.MODEL_CORRUPTED,
                        osdInitSucceeded = false
                    )
                }

                val argbBitmap = if (bitmap.config == Bitmap.Config.ARGB_8888) {
                    bitmap
                } else {
                    bitmap.copy(Bitmap.Config.ARGB_8888, false)
                }

                val collected = mutableListOf<OcrDetectedScript>()
                val regionLogs = mutableListOf<OcrRegionDetectionLog>()
                val probeModelsAttempted = mutableListOf<String>()
                val probeWordCounts = LinkedHashMap<String, Int>()
                val uncertainSubregionLabels = mutableSetOf<String>()
                var detectedOrientation = 0
                var detectedRotate = 0
                var detectedOrientationConf = 0f
                var hadUncertainSubregion = false
                var osdInitOk: Boolean? = null
                var primaryRawOsd: String? = null
                val initAttemptNum = osdInitAttemptCounter.incrementAndGet()

                try {
                    val colorProfile = OcrImagePreprocessor.analyzeColorProfile(argbBitmap)
                    // 1. Run Tesseract OSD on bounded multi-region crops (full page + horizontal bands
                    //    + vertical columns + overlapping tiles) so mixed-script layouts surface all scripts.
                    val regions = buildDetectionRegions(argbBitmap)
                    var tess: TessBaseAPI? = null
                    try {
                        tess = TessBaseAPI()
                        val initOk = tess.init(request.tessdataParentPath, OcrLanguageCatalog.OSD_MODEL.tesseractInitCode)
                        osdInitOk = initOk
                        logger.info(
                            "TesseractOcrEngine",
                            "OSD init #$initAttemptNum (${if (initAttemptNum == 1) "cold" else "warm"}) on page ${request.pageIndex + 1}: " +
                                "ok=$initOk dir=${tessdataDir.absolutePath} osdBytes=${osdFile.length()}"
                        )
                        if (!initOk) {
                            logger.warn(
                                "TesseractOcrEngine",
                                "OSD TessBaseAPI.init failed on page ${request.pageIndex + 1} (dir=${tessdataDir.absolutePath}, size=${osdFile.length()})"
                            )
                        } else {
                            for ((label, regionBmp, _) in regions) {
                                currentCoroutineContext().ensureActive()
                                val osdRaw = runCatching {
                                    tess.clear()
                                    tess.pageSegMode = TessBaseAPI.PageSegMode.PSM_OSD_ONLY
                                    tess.setImage(regionBmp)
                                    extractOsdOutput(tess)
                                }.getOrDefault("")
                                if (label == "page" && osdRaw.isNotBlank()) {
                                    primaryRawOsd = osdRaw
                                }
                                val detailed = OcrAutoDetectionPipeline.parseTesseractOsdDetailed(
                                    osdText = osdRaw,
                                    regionLabel = label
                                )
                                regionLogs.add(
                                    OcrRegionDetectionLog(
                                        regionLabel = label,
                                        rawOsdOutput = osdRaw.take(240).ifBlank { null },
                                        orientationDegrees = detailed.orientationDegrees,
                                        rotateDegrees = detailed.rotateDegrees,
                                        orientationConfidence = detailed.orientationConfidence,
                                        detectedScriptName = detailed.detectedScript?.scriptName,
                                        scriptConfidence = detailed.detectedScript?.confidence,
                                        source = "osd"
                                    )
                                )
                                if (label == "page") {
                                    detectedOrientation = detailed.orientationDegrees
                                    detectedRotate = detailed.rotateDegrees
                                    detectedOrientationConf = detailed.orientationConfidence
                                }
                                if (detailed.detectedScript != null) {
                                    collected.add(detailed.detectedScript)
                                } else if (label != "page") {
                                    hadUncertainSubregion = true
                                    uncertainSubregionLabels.add(label)
                                }
                            }

                            // 1b. If raw OSD found no confident script on a coloured or dark-panel page,
                            //     retry OSD once on a high-contrast colour-separated variant.
                            val bestRawConf = collected.maxOfOrNull { it.confidence } ?: 0f
                            if ((collected.isEmpty() || bestRawConf < 0.50f) && colorProfile.warrantsProactiveColorRecovery) {
                                currentCoroutineContext().ensureActive()
                                val osdVariant = if (colorProfile.isDarkBackground || colorProfile.hasDarkPanelSubregion) {
                                    OcrPreprocessVariant.INVERTED_LIGHT_ON_DARK
                                } else {
                                    OcrPreprocessVariant.CHROMA_BACKGROUND_DISTANCE
                                }
                                val enhanced = OcrImagePreprocessor.renderVariant(
                                    source = argbBitmap,
                                    variant = osdVariant,
                                    profile = colorProfile,
                                    upscaleSmallText = colorProfile.isSmallOrTightRegion
                                )
                                try {
                                    tess.clear()
                                    tess.pageSegMode = TessBaseAPI.PageSegMode.PSM_OSD_ONLY
                                    tess.setImage(enhanced.bitmap)
                                    val enhancedOsd = extractOsdOutput(tess)
                                    if (primaryRawOsd.isNullOrBlank() && enhancedOsd.isNotBlank()) {
                                        primaryRawOsd = enhancedOsd
                                    }
                                    val detailed = OcrAutoDetectionPipeline.parseTesseractOsdDetailed(
                                        osdText = enhancedOsd,
                                        regionLabel = "enhanced_${osdVariant.name.lowercase()}"
                                    )
                                    regionLogs.add(
                                        OcrRegionDetectionLog(
                                            regionLabel = "enhanced_${osdVariant.name.lowercase()}",
                                            rawOsdOutput = enhancedOsd.take(240).ifBlank { null },
                                            orientationDegrees = detailed.orientationDegrees,
                                            rotateDegrees = detailed.rotateDegrees,
                                            orientationConfidence = detailed.orientationConfidence,
                                            detectedScriptName = detailed.detectedScript?.scriptName,
                                            scriptConfidence = detailed.detectedScript?.confidence,
                                            source = "osd_color_retry"
                                        )
                                    )
                                    if (detailed.orientationConfidence > detectedOrientationConf) {
                                        detectedOrientation = detailed.orientationDegrees
                                        detectedRotate = detailed.rotateDegrees
                                        detectedOrientationConf = detailed.orientationConfidence
                                    }
                                    detailed.detectedScript?.let { collected.add(it) }
                                } finally {
                                    enhanced.recycleIfOwned()
                                }
                            }
                        }
                    } catch (ce: CancellationException) {
                        runCatching { tess?.stop() }
                        throw ce
                    } catch (ule: UnsatisfiedLinkError) {
                        logger.error("TesseractOcrEngine", "Native Tesseract JNI library unavailable during OSD: ${ule.message}")
                        return@withContext OcrPageScriptDetection(
                            pageIndex = request.pageIndex,
                            detectedScripts = emptyList(),
                            isUncertain = true,
                            uncertaintyReason = "Native Tesseract OCR engine library is unavailable on this runtime ABI.",
                            failureCategory = OcrFailureCategory.JNI_UNAVAILABLE,
                            osdInitSucceeded = false,
                            regionLogs = regionLogs
                        )
                    } catch (t: Throwable) {
                        logger.warn(
                            "TesseractOcrEngine",
                            "OSD probe error on page ${request.pageIndex + 1}: ${t::class.simpleName}: ${t.message}"
                        )
                    } finally {
                        runCatching { tess?.recycle() }
                        // Guarantee EVERY temporary region crop bitmap is recycled even on partial failure/cancel
                        for ((_, bmp, shouldRecycle) in regions) {
                            if (shouldRecycle && !bmp.isRecycled) {
                                bmp.recycle()
                            }
                        }
                    }

                    // 2. Bounded installed-model probing (never downloads models silently):
                    //    Runs when OSD yielded no confident script, low script confidence (< 0.65),
                    //    region script disagreement, OR single-script OSD with uncertain sub-regions.
                    //    Strictly independent of orientation confidence.
                    val detectedCanonicalScripts = collected.map { it.scriptName.lowercase() }.toSet()
                    val regionScriptDisagreement = detectedCanonicalScripts.size > 1
                    val shouldProbeInstalled = OcrAutoDetectionPipeline.shouldTriggerInstalledModelProbing(
                        osdDetections = collected,
                        installedModelCodes = request.installedModelCodes,
                        hadUncertainSubregion = hadUncertainSubregion,
                        hadRegionScriptDisagreement = regionScriptDisagreement
                    )

                    if (shouldProbeInstalled) {
                        // Prioritize script/* packs first for broadest multilingual coverage per probe, then languages
                        val sortedInstalled = request.installedModelCodes
                            .mapNotNull { OcrLanguageCatalog.findModel(it) }
                            .filter { it.isUserSelectableLanguage || it.code.startsWith("script/") }
                            .sortedByDescending { it.code.startsWith("script/") }

                        val probeModelsByScript = LinkedHashMap<String, com.example.foliodesk.core.shared.ocr.OcrModelDefinition>()
                        for (def in sortedInstalled) {
                            val canonical = OcrLanguageCatalog.findScript(def.scriptName)?.scriptName ?: def.scriptName
                            // Skip scripts already confidently confirmed by OSD (> 0.72), unless OSD had no results
                            val existingConf = collected
                                .filter { it.scriptName.equals(canonical, ignoreCase = true) }
                                .maxOfOrNull { it.confidence } ?: 0f
                            if (existingConf >= 0.72f) continue
                            if (canonical !in probeModelsByScript) {
                                probeModelsByScript[canonical] = def
                            }
                            if (probeModelsByScript.size >= OcrAutoDetectionPipeline.MAX_INSTALLED_PROBE_MODELS) break
                        }

                        // Build bounded probe targets: full page plus up to 2 uncertain bands so secondary scripts
                        // in top/bottom bands are not drowned out by a dominant script elsewhere on the page.
                        val probeTargets = buildProbeTargets(argbBitmap, uncertainSubregionLabels)
                        try {
                            for (candidateModel in probeModelsByScript.values) {
                                currentCoroutineContext().ensureActive()
                                val modelFile = File(tessdataDir, candidateModel.relativePathInTessdata)
                                if (!modelFile.exists() || !modelFile.canRead() || modelFile.length() <= 0L) continue
                                probeModelsAttempted.add(candidateModel.code)

                                var bestProbeWordCount = 0
                                for ((targetLabel, targetBmp, _) in probeTargets) {
                                    currentCoroutineContext().ensureActive()
                                    val probeResult = runSingleModelProbe(
                                        tessdataParentPath = request.tessdataParentPath,
                                        modelSpec = candidateModel.tesseractInitCode,
                                        bitmap = targetBmp
                                    )
                                    val wordCount = probeResult?.first?.split(Regex("\\s+"))?.count { it.length >= 2 } ?: 0
                                    if (wordCount > bestProbeWordCount) bestProbeWordCount = wordCount
                                    if (probeResult != null && probeResult.second >= 55f) {
                                        val unicodeScripts = OcrAutoDetectionPipeline.detectScriptsFromUnicodeText(
                                            text = probeResult.first,
                                            regionLabel = "probe_${candidateModel.code}_$targetLabel"
                                        )
                                        if (unicodeScripts.isNotEmpty()) {
                                            collected.addAll(unicodeScripts)
                                            unicodeScripts.forEach { u ->
                                                regionLogs.add(
                                                    OcrRegionDetectionLog(
                                                        regionLabel = "probe_${candidateModel.code}_$targetLabel",
                                                        detectedScriptName = u.scriptName,
                                                        scriptConfidence = u.confidence,
                                                        source = "installed_model_probe"
                                                    )
                                                )
                                            }
                                            break
                                        }
                                    }
                                }
                                probeWordCounts[candidateModel.code] = bestProbeWordCount
                            }
                        } finally {
                            for ((_, bmp, shouldRecycle) in probeTargets) {
                                if (shouldRecycle && !bmp.isRecycled) bmp.recycle()
                            }
                        }
                    }

                    // Merge duplicates by canonical script name keeping highest confidence
                    val merged = collected
                        .groupBy { it.scriptName }
                        .values
                        .map { group -> group.maxBy { it.confidence } }
                        .sortedByDescending { it.confidence }

                    if (merged.isEmpty()) {
                        val cat = if (osdInitOk == false) OcrFailureCategory.INIT_FAILED else OcrFailureCategory.OSD_UNCERTAIN
                        val msg = if (osdInitOk == false) {
                            "Tesseract failed to initialize automatic script detection (osd.traineddata). Re-download OSD or choose languages manually."
                        } else {
                            "Could not confidently identify the writing script on page ${request.pageIndex + 1}. Choose languages manually for best accuracy."
                        }
                        OcrPageScriptDetection(
                            pageIndex = request.pageIndex,
                            detectedScripts = emptyList(),
                            orientationDegrees = detectedOrientation,
                            rotateDegrees = detectedRotate,
                            orientationConfidence = detectedOrientationConf,
                            isUncertain = true,
                            uncertaintyReason = msg,
                            failureCategory = cat,
                            rawOsdOutput = primaryRawOsd,
                            osdInitSucceeded = osdInitOk,
                            regionLogs = regionLogs,
                            probeModelsAttempted = probeModelsAttempted,
                            probeWordCounts = probeWordCounts
                        )
                    } else {
                        OcrPageScriptDetection(
                            pageIndex = request.pageIndex,
                            detectedScripts = merged,
                            orientationDegrees = detectedOrientation,
                            rotateDegrees = detectedRotate,
                            orientationConfidence = detectedOrientationConf,
                            isUncertain = false,
                            failureCategory = OcrFailureCategory.NONE,
                            rawOsdOutput = primaryRawOsd,
                            osdInitSucceeded = osdInitOk,
                            regionLogs = regionLogs,
                            probeModelsAttempted = probeModelsAttempted,
                            probeWordCounts = probeWordCounts
                        )
                    }
                } finally {
                    if (argbBitmap !== bitmap && !argbBitmap.isRecycled) {
                        argbBitmap.recycle()
                    }
                }
            }
        }

    override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult =
        engineMutex.withLock {
            withContext(Dispatchers.Default) {
                currentCoroutineContext().ensureActive()

                val bitmapHandle = request.imageHandle as? AndroidBitmapOcrImageHandle
                    ?: return@withContext OcrProcessingResult.Failure(
                        reason = "OCR engine received an incompatible image handle."
                    )

                val bitmap = bitmapHandle.bitmap
                if (bitmap.isRecycled || bitmap.width <= 0 || bitmap.height <= 0) {
                    return@withContext OcrProcessingResult.Failure(
                        reason = "Rendered page image is empty or recycled before OCR."
                    )
                }

                val models = request.models.distinctBy { it.code }
                if (models.isEmpty()) {
                    return@withContext OcrProcessingResult.Failure(
                        reason = "No OCR language or script models were provided.",
                        recoverable = true
                    )
                }

                val tessdataDir = File(request.tessdataParentPath, "tessdata")
                val missing = models.filterNot { model ->
                    File(tessdataDir, model.relativePathInTessdata).let { it.exists() && it.isFile }
                }
                if (missing.isNotEmpty()) {
                    val names = missing.joinToString(", ") { it.displayName }
                    return@withContext OcrProcessingResult.Failure(
                        reason = "Missing OCR language pack(s): $names. Download them before running OCR.",
                        recoverable = true,
                        failureCategory = OcrFailureCategory.MODEL_MISSING
                    )
                }
                val unreadableOrEmpty = models.filter { model ->
                    val f = File(tessdataDir, model.relativePathInTessdata)
                    !f.canRead() || f.length() <= 0L
                }
                if (unreadableOrEmpty.isNotEmpty()) {
                    val names = unreadableOrEmpty.joinToString(", ") { it.displayName }
                    return@withContext OcrProcessingResult.Failure(
                        reason = "OCR language pack(s) are unreadable or corrupted: $names. Re-download to repair.",
                        recoverable = true,
                        failureCategory = OcrFailureCategory.MODEL_CORRUPTED
                    )
                }

                // Partition into memory-safe sequential batches so 5+ scripts or 5+ manual languages
                // execute completely without native OOM and without dropping any selected model.
                val modelBatches = OcrAutoDetectionPipeline.partitionModelsIntoSafeBatches(
                    models = models,
                    maxConcurrentPerInit = OcrAutoDetectionPipeline.MAX_CONCURRENT_MODELS_PER_INIT
                )

                val argbBitmap = if (bitmap.config == Bitmap.Config.ARGB_8888) {
                    bitmap
                } else {
                    bitmap.copy(Bitmap.Config.ARGB_8888, false)
                }

                try {
                    val colorProfile = OcrImagePreprocessor.analyzeColorProfile(argbBitmap)
                    val allPassWordLists = mutableListOf<List<OcrTextWord>>()
                    val fallbackTextPieces = mutableListOf<String>()
                    val psmModesAttempted = mutableListOf<Int>()
                    val perPassWordCounts = mutableListOf<Int>()
                    val perPassMeanConfidences = mutableListOf<Float?>()
                    var anyInitSucceeded = false
                    var totalVariantsAttempted = 0

                    for (batch in modelBatches) {
                        currentCoroutineContext().ensureActive()
                        val langSpec = OcrLanguageCatalog.formatTesseractSpec(batch)
                        var tess: TessBaseAPI? = null
                        try {
                            tess = TessBaseAPI()
                            val initialized = tess.init(request.tessdataParentPath, langSpec)
                            if (!initialized) {
                                logger.warn(
                                    "TesseractOcrEngine",
                                    "TessBaseAPI.init failed for langSpec=$langSpec dir=${tessdataDir.absolutePath}"
                                )
                                return@withContext OcrProcessingResult.Failure(
                                    reason = "Tesseract failed to initialize language data ($langSpec). Re-download the pack if corrupted.",
                                    recoverable = true,
                                    failureCategory = OcrFailureCategory.INIT_FAILED
                                )
                            }
                            anyInitSucceeded = true

                            // Pass 0: Original (with bounded upscaling only for tiny tight region crops)
                            val originalPrepared = OcrImagePreprocessor.renderVariant(
                                source = argbBitmap,
                                variant = OcrPreprocessVariant.ORIGINAL,
                                profile = colorProfile,
                                upscaleSmallText = colorProfile.isSmallOrTightRegion
                            )
                            var origWords: List<OcrTextWord>
                            var origMeanConf = 0f
                            try {
                                totalVariantsAttempted++
                                val primaryPsm = if (colorProfile.isSmallOrTightRegion) {
                                    TessBaseAPI.PageSegMode.PSM_SINGLE_BLOCK
                                } else {
                                    TessBaseAPI.PageSegMode.PSM_AUTO
                                }
                                val pass0 = runSinglePsmPass(
                                    tess = tess,
                                    bitmap = originalPrepared.bitmap,
                                    psm = primaryPsm
                                )
                                psmModesAttempted.add(primaryPsm)
                                perPassWordCounts.add(pass0.words.size)
                                perPassMeanConfidences.add(pass0.meanConfidence)
                                if (pass0.rawText.isNotBlank()) fallbackTextPieces.add(pass0.rawText)
                                origWords = pass0.words
                                origMeanConf = pass0.meanConfidence ?: 0f

                                if (origWords.isNotEmpty()) {
                                    allPassWordLists.add(origWords)
                                }

                                // Bounded clean PSM fallback when sparse/UI text yielded <= 2 words:
                                // Always calls tess.clear() + tess.setImage(...) so Tesseract never reuses stale state
                                // and never discards Pass 0 words.
                                if (origWords.size <= 2) {
                                    currentCoroutineContext().ensureActive()
                                    val fallbackPsm = TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT
                                    val sparsePass = runSinglePsmPass(
                                        tess = tess,
                                        bitmap = originalPrepared.bitmap,
                                        psm = fallbackPsm
                                    )
                                    psmModesAttempted.add(fallbackPsm)
                                    perPassWordCounts.add(sparsePass.words.size)
                                    perPassMeanConfidences.add(sparsePass.meanConfidence)
                                    if (sparsePass.rawText.isNotBlank() && fallbackTextPieces.isEmpty()) {
                                        fallbackTextPieces.add(sparsePass.rawText)
                                    }
                                    if (sparsePass.words.isNotEmpty()) {
                                        allPassWordLists.add(sparsePass.words)
                                    }
                                }
                            } finally {
                                originalPrepared.recycleIfOwned()
                            }

                            // Controlled colour/contrast enhancement passes:
                            // Run proactively when coloured ink / dark panels / tinted cards are measured
                            // (NOT only when the original pass yielded 0 words — dark body text often
                            // succeeds while blue/purple links or dark-header text are missed on Pass 0!)
                            val originalWeak = origWords.isEmpty() || origMeanConf < 64f
                            if (colorProfile.warrantsProactiveColorRecovery || originalWeak) {
                                val extraVariants = OcrImagePreprocessor.selectEnhancementVariants(
                                    profile = colorProfile,
                                    originalYieldedLowOrZero = originalWeak,
                                    maxAdditionalVariants = OcrImagePreprocessor.DEFAULT_MAX_EXTRA_VARIANTS
                                )
                                for (variant in extraVariants) {
                                    currentCoroutineContext().ensureActive()
                                    val prepared = OcrImagePreprocessor.renderVariant(
                                        source = argbBitmap,
                                        variant = variant,
                                        profile = colorProfile,
                                        upscaleSmallText = colorProfile.isSmallOrTightRegion
                                    )
                                    try {
                                        totalVariantsAttempted++
                                        val variantPsm = if (colorProfile.isSmallOrTightRegion) {
                                            TessBaseAPI.PageSegMode.PSM_SINGLE_BLOCK
                                        } else {
                                            TessBaseAPI.PageSegMode.PSM_AUTO
                                        }
                                        val variantPass = runSinglePsmPass(
                                            tess = tess,
                                            bitmap = prepared.bitmap,
                                            psm = variantPsm
                                        )
                                        psmModesAttempted.add(variantPsm)
                                        perPassWordCounts.add(variantPass.words.size)
                                        perPassMeanConfidences.add(variantPass.meanConfidence)
                                        if (variantPass.rawText.isNotBlank() && fallbackTextPieces.isEmpty()) {
                                            fallbackTextPieces.add(variantPass.rawText)
                                        }
                                        if (variantPass.words.isNotEmpty()) {
                                            allPassWordLists.add(variantPass.words)
                                        } else if (variant == OcrPreprocessVariant.CHROMA_BACKGROUND_DISTANCE ||
                                            variant == OcrPreprocessVariant.INVERTED_LIGHT_ON_DARK
                                        ) {
                                            currentCoroutineContext().ensureActive()
                                            val sparseVariantPsm = TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT
                                            val sparseVariantPass = runSinglePsmPass(
                                                tess = tess,
                                                bitmap = prepared.bitmap,
                                                psm = sparseVariantPsm
                                            )
                                            psmModesAttempted.add(sparseVariantPsm)
                                            perPassWordCounts.add(sparseVariantPass.words.size)
                                            perPassMeanConfidences.add(sparseVariantPass.meanConfidence)
                                            if (sparseVariantPass.words.isNotEmpty()) {
                                                allPassWordLists.add(sparseVariantPass.words)
                                            }
                                        }
                                    } finally {
                                        prepared.recycleIfOwned()
                                    }
                                }
                            }
                        } catch (ce: CancellationException) {
                            runCatching { tess?.stop() }
                            throw ce
                        } catch (ule: UnsatisfiedLinkError) {
                            logger.error("TesseractOcrEngine", "Native Tesseract JNI library unavailable: ${ule.message}")
                            return@withContext OcrProcessingResult.Failure(
                                reason = "Native Tesseract OCR engine library is unavailable on this runtime ABI.",
                                recoverable = false,
                                failureCategory = OcrFailureCategory.JNI_UNAVAILABLE
                            )
                        } catch (t: Throwable) {
                            logger.error("TesseractOcrEngine", "OCR recognition failed on page ${request.pageIndex + 1}: ${t::class.simpleName}")
                            return@withContext OcrProcessingResult.Failure(
                                reason = "OCR recognition failed on page ${request.pageIndex + 1}: ${t.message ?: t::class.simpleName}",
                                recoverable = false,
                                failureCategory = OcrFailureCategory.INIT_FAILED
                            )
                        } finally {
                            runCatching { tess?.recycle() }
                        }
                    }

                    val baseStructured = if (allPassWordLists.isNotEmpty()) {
                        OcrAutoDetectionPipeline.deduplicateAndMergeWords(
                            pageIndex = request.pageIndex,
                            passWordLists = allPassWordLists,
                            appliedModelCodes = models.map { it.code },
                            mergeVariantPasses = true,
                            variantsAttempted = totalVariantsAttempted.coerceAtLeast(1)
                        )
                    } else {
                        OcrAutoDetectionPipeline.buildStructuredResult(
                            pageIndex = request.pageIndex,
                            words = emptyList(),
                            fallbackFullText = fallbackTextPieces.joinToString("\n"),
                            appliedModelCodes = models.map { it.code },
                            variantsAttempted = totalVariantsAttempted.coerceAtLeast(1)
                        )
                    }
                    val structured = baseStructured.copy(
                        psmModesAttempted = psmModesAttempted.distinct(),
                        perPassWordCounts = perPassWordCounts,
                        perPassMeanConfidences = perPassMeanConfidences,
                        tesseractInitSucceeded = anyInitSucceeded
                    )

                    logger.info(
                        "TesseractOcrEngine",
                        "Page ${request.pageIndex + 1} (${argbBitmap.width}x${argbBitmap.height}) recognized " +
                            "(models=${models.joinToString("+") { it.code }}, batches=${modelBatches.size}, " +
                            "psms=${psmModesAttempted.distinct()}, passWords=$perPassWordCounts): ${structured.words.size} merged words"
                    )
                    OcrProcessingResult.Success(structured)
                } finally {
                    if (argbBitmap !== bitmap && !argbBitmap.isRecycled) {
                        argbBitmap.recycle()
                    }
                }
            }
        }

    /**
     * Produces a bounded set (max 8) of detection crops:
     * - full page,
     * - 3 horizontal bands (top, middle, bottom),
     * - 2 vertical columns (left, right) for multi-column mixed-script documents,
     * - 2 quadrant tiles (top-left, bottom-right) when page dimensions are large enough.
     * Callers MUST recycle all crops with `shouldRecycle == true` in `finally`.
     */
    private fun buildDetectionRegions(fullBitmap: Bitmap): List<Triple<String, Bitmap, Boolean>> {
        val list = mutableListOf<Triple<String, Bitmap, Boolean>>()
        list.add(Triple("page", fullBitmap, false))
        val w = fullBitmap.width
        val h = fullBitmap.height
        if (w >= 240 && h >= 420) {
            val bandH = h / 3
            runCatching {
                list.add(Triple("top", Bitmap.createBitmap(fullBitmap, 0, 0, w, bandH), true))
                list.add(Triple("middle", Bitmap.createBitmap(fullBitmap, 0, bandH, w, bandH), true))
                list.add(Triple("bottom", Bitmap.createBitmap(fullBitmap, 0, bandH * 2, w, h - bandH * 2), true))
            }
        }
        if (w >= 420 && h >= 240) {
            val halfW = w / 2
            runCatching {
                list.add(Triple("left_col", Bitmap.createBitmap(fullBitmap, 0, 0, halfW, h), true))
                list.add(Triple("right_col", Bitmap.createBitmap(fullBitmap, halfW, 0, w - halfW, h), true))
            }
        }
        if (w >= 540 && h >= 540) {
            val tileW = (w * 0.58f).toInt().coerceIn(220, w)
            val tileH = (h * 0.58f).toInt().coerceIn(220, h)
            runCatching {
                list.add(Triple("tile_tl", Bitmap.createBitmap(fullBitmap, 0, 0, tileW, tileH), true))
                list.add(
                    Triple(
                        "tile_br",
                        Bitmap.createBitmap(fullBitmap, w - tileW, h - tileH, tileW, tileH),
                        true
                    )
                )
            }
        }
        return list
    }

    private fun buildProbeTargets(
        fullBitmap: Bitmap,
        uncertainLabels: Set<String>
    ): List<Triple<String, Bitmap, Boolean>> {
        val targets = mutableListOf<Triple<String, Bitmap, Boolean>>()
        targets.add(Triple("page", fullBitmap, false))
        val w = fullBitmap.width
        val h = fullBitmap.height
        if (w >= 240 && h >= 420 && uncertainLabels.isNotEmpty()) {
            val bandH = h / 3
            val selectedBands = listOf("top", "bottom", "middle").filter { it in uncertainLabels }.take(2)
            for (band in selectedBands) {
                runCatching {
                    val bmp = when (band) {
                        "top" -> Bitmap.createBitmap(fullBitmap, 0, 0, w, bandH)
                        "middle" -> Bitmap.createBitmap(fullBitmap, 0, bandH, w, bandH)
                        else -> Bitmap.createBitmap(fullBitmap, 0, bandH * 2, w, h - bandH * 2)
                    }
                    targets.add(Triple(band, bmp, true))
                }
            }
        }
        return targets
    }

    /**
     * Reads OSD output from Tesseract4Android safely across wrapper builds.
     */
    private fun extractOsdOutput(tess: TessBaseAPI): String {
        val reflectedOsd = runCatching {
            val method = tess.javaClass.methods.firstOrNull {
                it.name.equals("getOsdText", ignoreCase = true) && it.parameterCount == 1
            }
            method?.invoke(tess, 0) as? String
        }.getOrNull()
        if (!reflectedOsd.isNullOrBlank()) return reflectedOsd

        val utf8 = runCatching { tess.utF8Text }.getOrNull().orEmpty()
        if (utf8.contains("Script:", ignoreCase = true)) return utf8

        val hocr = runCatching { tess.getHOCRText(0) }.getOrNull().orEmpty()
        if (hocr.contains("Script:", ignoreCase = true)) return hocr
        return utf8
    }

    private data class PsmPassOutcome(
        val rawText: String,
        val words: List<OcrTextWord>,
        val meanConfidence: Float?
    )

    /**
     * Executes a single Tesseract recognition pass with deterministic lifecycle:
     * `clear()` -> `pageSegMode = psm` -> `setImage(bitmap)` -> `utF8Text` -> `resultIterator`.
     * Never reuses stale recognition state from a previous PSM or image variant.
     */
    private suspend fun runSinglePsmPass(
        tess: TessBaseAPI,
        bitmap: Bitmap,
        psm: Int
    ): PsmPassOutcome {
        currentCoroutineContext().ensureActive()
        runCatching { tess.clear() }
        tess.pageSegMode = psm
        tess.setImage(bitmap)
        val rawText = tess.utF8Text.orEmpty().trim()
        currentCoroutineContext().ensureActive()
        val words = extractWordsFromIterator(
            tess = tess,
            imageWidthPx = bitmap.width,
            imageHeightPx = bitmap.height
        )
        val meanConf = words.mapNotNull { it.confidence }
            .takeIf { it.isNotEmpty() }
            ?.average()
            ?.toFloat()
            ?: runCatching { tess.meanConfidence().toFloat() }
                .getOrNull()
                ?.takeIf { it > 0f }
        return PsmPassOutcome(
            rawText = rawText,
            words = words,
            meanConfidence = meanConf
        )
    }

    private fun runSingleModelProbe(
        tessdataParentPath: String,
        modelSpec: String,
        bitmap: Bitmap
    ): Pair<String, Float>? {
        var tess: TessBaseAPI? = null
        return try {
            tess = TessBaseAPI()
            if (!tess.init(tessdataParentPath, modelSpec)) return null
            runCatching { tess.clear() }
            tess.pageSegMode = TessBaseAPI.PageSegMode.PSM_AUTO
            tess.setImage(bitmap)
            val text = tess.utF8Text.orEmpty().trim()
            val conf = runCatching { tess.meanConfidence().toFloat() }.getOrDefault(0f)
            if (text.length >= 4) text to conf else null
        } catch (_: Throwable) {
            null
        } finally {
            runCatching { tess?.recycle() }
        }
    }

    private fun extractWordsFromIterator(
        tess: TessBaseAPI,
        imageWidthPx: Int,
        imageHeightPx: Int
    ): List<OcrTextWord> {
        val iterator = tess.resultIterator ?: return emptyList()
        val words = mutableListOf<OcrTextWord>()
        val isAtFinalMethod = runCatching {
            iterator.javaClass.getMethod("isAtFinalElement", Int::class.javaPrimitiveType, Int::class.javaPrimitiveType)
        }.getOrNull()

        try {
            iterator.begin()
            var hasMore = true
            while (hasMore) {
                val wordText = runCatching {
                    iterator.getUTF8Text(TessBaseAPI.PageIteratorLevel.RIL_WORD)
                }.getOrNull()?.trim().orEmpty()

                if (wordText.isNotEmpty()) {
                    val pixelBox = runCatching {
                        iterator.getBoundingBox(TessBaseAPI.PageIteratorLevel.RIL_WORD)
                    }.getOrNull()
                    val confidence = runCatching {
                        iterator.confidence(TessBaseAPI.PageIteratorLevel.RIL_WORD)
                    }.getOrNull()

                    if (pixelBox != null && pixelBox.size == 4) {
                        val normalized = OcrBoundingBox.fromPixelRect(
                            leftPx = pixelBox[0],
                            topPx = pixelBox[1],
                            rightPx = pixelBox[2],
                            bottomPx = pixelBox[3],
                            imageWidthPx = imageWidthPx,
                            imageHeightPx = imageHeightPx
                        )
                        if (normalized != null) {
                            val symbols = if (isAtFinalMethod != null) {
                                extractSymbolsForCurrentWord(
                                    iterator = iterator,
                                    isAtFinalMethod = isAtFinalMethod,
                                    imageWidthPx = imageWidthPx,
                                    imageHeightPx = imageHeightPx
                                )
                            } else {
                                emptyList()
                            }
                            words.add(
                                OcrTextWord(
                                    text = wordText,
                                    boundingBox = normalized,
                                    confidence = confidence,
                                    symbols = symbols
                                )
                            )
                        }
                    }
                }
                hasMore = iterator.next(TessBaseAPI.PageIteratorLevel.RIL_WORD)
            }
        } finally {
            runCatching { iterator.delete() }
        }
        return words
    }

    private fun extractSymbolsForCurrentWord(
        iterator: com.googlecode.tesseract.android.ResultIterator,
        isAtFinalMethod: java.lang.reflect.Method,
        imageWidthPx: Int,
        imageHeightPx: Int
    ): List<com.example.foliodesk.core.shared.ocr.OcrTextSymbol> {
        val symbols = mutableListOf<com.example.foliodesk.core.shared.ocr.OcrTextSymbol>()
        var guard = 0
        while (guard < 128) {
            guard++
            val symText = runCatching {
                iterator.getUTF8Text(TessBaseAPI.PageIteratorLevel.RIL_SYMBOL)
            }.getOrNull().orEmpty()
            val symRect = runCatching {
                iterator.getBoundingBox(TessBaseAPI.PageIteratorLevel.RIL_SYMBOL)
            }.getOrNull()
            val symConf = runCatching {
                iterator.confidence(TessBaseAPI.PageIteratorLevel.RIL_SYMBOL)
            }.getOrNull()

            if (symText.isNotEmpty() && symRect != null && symRect.size == 4) {
                val symBox = OcrBoundingBox.fromPixelRect(
                    leftPx = symRect[0],
                    topPx = symRect[1],
                    rightPx = symRect[2],
                    bottomPx = symRect[3],
                    imageWidthPx = imageWidthPx,
                    imageHeightPx = imageHeightPx
                )
                if (symBox != null) {
                    symbols.add(
                        com.example.foliodesk.core.shared.ocr.OcrTextSymbol(
                            text = symText,
                            boundingBox = symBox,
                            confidence = symConf
                        )
                    )
                }
            }

            val isFinal = runCatching {
                isAtFinalMethod.invoke(
                    iterator,
                    TessBaseAPI.PageIteratorLevel.RIL_WORD,
                    TessBaseAPI.PageIteratorLevel.RIL_SYMBOL
                ) as? Boolean
            }.getOrNull() ?: true

            if (isFinal) break
            val advanced = runCatching {
                iterator.next(TessBaseAPI.PageIteratorLevel.RIL_SYMBOL)
            }.getOrDefault(false)
            if (!advanced) break
        }
        return symbols
    }

    companion object {
        fun buildStructuredPageResult(
            pageIndex: Int,
            rawWords: List<OcrTextWord>,
            fallbackFullText: String = "",
            appliedModelCodes: List<String> = emptyList()
        ): OcrPageResult = OcrAutoDetectionPipeline.buildStructuredResult(
            pageIndex = pageIndex,
            words = rawWords,
            fallbackFullText = fallbackFullText,
            appliedModelCodes = appliedModelCodes
        )
    }
}
