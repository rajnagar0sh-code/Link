package com.example.foliodesk.platform.android.ocr

import android.graphics.Bitmap
import com.example.foliodesk.core.shared.ocr.OcrAutoDetectionPipeline
import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import com.example.foliodesk.core.shared.ocr.OcrDetectedScript
import com.example.foliodesk.core.shared.ocr.OcrLanguageCatalog
import com.example.foliodesk.core.shared.ocr.OcrPageImageHandle
import com.example.foliodesk.core.shared.ocr.OcrPageResult
import com.example.foliodesk.core.shared.ocr.OcrPageScriptDetection
import com.example.foliodesk.core.shared.ocr.OcrProcessingEngine
import com.example.foliodesk.core.shared.ocr.OcrProcessingRequest
import com.example.foliodesk.core.shared.ocr.OcrProcessingResult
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
                if (!osdFile.exists() || osdFile.length() <= 0L) {
                    return@withContext OcrPageScriptDetection(
                        pageIndex = request.pageIndex,
                        detectedScripts = emptyList(),
                        isUncertain = true,
                        uncertaintyReason = "Automatic script detection pack is not installed."
                    )
                }

                val argbBitmap = if (bitmap.config == Bitmap.Config.ARGB_8888) {
                    bitmap
                } else {
                    bitmap.copy(Bitmap.Config.ARGB_8888, false)
                }

                val collected = mutableListOf<OcrDetectedScript>()
                var detectedOrientation = 0
                var detectedRotate = 0
                var detectedOrientationConf = 0f
                var hadUncertainSubregion = false

                try {
                    val colorProfile = OcrImagePreprocessor.analyzeColorProfile(argbBitmap)
                    // 1. Run Tesseract OSD on bounded multi-region crops (full page + horizontal bands
                    //    + vertical columns + overlapping tiles) so mixed-script layouts surface all scripts.
                    val regions = buildDetectionRegions(argbBitmap)
                    var tess: TessBaseAPI? = null
                    try {
                        tess = TessBaseAPI()
                        if (tess.init(request.tessdataParentPath, OcrLanguageCatalog.OSD_MODEL.tesseractInitCode)) {
                            tess.pageSegMode = TessBaseAPI.PageSegMode.PSM_OSD_ONLY
                            for ((label, regionBmp, _) in regions) {
                                currentCoroutineContext().ensureActive()
                                val osdRaw = runCatching {
                                    tess.setImage(regionBmp)
                                    extractOsdOutput(tess)
                                }.getOrDefault("")
                                val detailed = OcrAutoDetectionPipeline.parseTesseractOsdDetailed(
                                    osdText = osdRaw,
                                    regionLabel = label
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
                                    tess.setImage(enhanced.bitmap)
                                    val enhancedOsd = extractOsdOutput(tess)
                                    val detailed = OcrAutoDetectionPipeline.parseTesseractOsdDetailed(
                                        osdText = enhancedOsd,
                                        regionLabel = "enhanced_${osdVariant.name.lowercase()}"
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
                    } catch (t: Throwable) {
                        logger.warn(
                            "TesseractOcrEngine",
                            "OSD probe error on page ${request.pageIndex + 1}: ${t::class.simpleName}"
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

                    // 2. Bounded installed-model probing (never downloads models silently, never truncates with .take(4)):
                    //    Runs when OSD yielded no confident script OR when only 1 script was detected with
                    //    uncertain sub-regions and the user already has other-script models installed locally.
                    val detectedCanonicalScripts = collected.map { it.scriptName.lowercase() }.toSet()
                    val shouldProbeInstalled = request.installedModelCodes.isNotEmpty() &&
                        (collected.isEmpty() || (detectedCanonicalScripts.size == 1 && hadUncertainSubregion))

                    if (shouldProbeInstalled) {
                        // Pick at most one installed recognition model per distinct unfound script
                        val probeModelsByScript = LinkedHashMap<String, com.example.foliodesk.core.shared.ocr.OcrModelDefinition>()
                        for (code in request.installedModelCodes) {
                            val def = OcrLanguageCatalog.findModel(code) ?: continue
                            if (!def.isUserSelectableLanguage && !def.code.startsWith("script/")) continue
                            val canonical = OcrLanguageCatalog.findScript(def.scriptName)?.scriptName ?: def.scriptName
                            if (canonical.lowercase() in detectedCanonicalScripts) continue
                            if (canonical !in probeModelsByScript) {
                                probeModelsByScript[canonical] = def
                            }
                        }

                        for (candidateModel in probeModelsByScript.values) {
                            currentCoroutineContext().ensureActive()
                            val modelFile = File(tessdataDir, candidateModel.relativePathInTessdata)
                            if (!modelFile.exists() || modelFile.length() <= 0L) continue

                            val probeResult = runSingleModelProbe(
                                tessdataParentPath = request.tessdataParentPath,
                                modelSpec = candidateModel.tesseractInitCode,
                                bitmap = argbBitmap
                            )
                            if (probeResult != null && probeResult.second >= 55f) {
                                val unicodeScripts = OcrAutoDetectionPipeline.detectScriptsFromUnicodeText(
                                    text = probeResult.first,
                                    regionLabel = "probe_${candidateModel.code}"
                                )
                                collected.addAll(unicodeScripts)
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
                        OcrPageScriptDetection(
                            pageIndex = request.pageIndex,
                            detectedScripts = emptyList(),
                            orientationDegrees = detectedOrientation,
                            rotateDegrees = detectedRotate,
                            orientationConfidence = detectedOrientationConf,
                            isUncertain = true,
                            uncertaintyReason = "Could not confidently identify the writing script on page ${request.pageIndex + 1}. Choose languages manually for best accuracy."
                        )
                    } else {
                        OcrPageScriptDetection(
                            pageIndex = request.pageIndex,
                            detectedScripts = merged,
                            orientationDegrees = detectedOrientation,
                            rotateDegrees = detectedRotate,
                            orientationConfidence = detectedOrientationConf,
                            isUncertain = false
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
                    File(tessdataDir, model.relativePathInTessdata).let { it.exists() && it.length() > 0L }
                }
                if (missing.isNotEmpty()) {
                    val names = missing.joinToString(", ") { it.displayName }
                    return@withContext OcrProcessingResult.Failure(
                        reason = "Missing OCR language pack(s): $names. Download them before running OCR.",
                        recoverable = true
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
                    var totalVariantsAttempted = 0

                    for (batch in modelBatches) {
                        currentCoroutineContext().ensureActive()
                        val langSpec = OcrLanguageCatalog.formatTesseractSpec(batch)
                        var tess: TessBaseAPI? = null
                        try {
                            tess = TessBaseAPI()
                            val initialized = tess.init(request.tessdataParentPath, langSpec)
                            if (!initialized) {
                                return@withContext OcrProcessingResult.Failure(
                                    reason = "Tesseract failed to initialize language data ($langSpec). Re-download the pack if corrupted.",
                                    recoverable = true
                                )
                            }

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
                                tess.pageSegMode = primaryPsm
                                tess.setImage(originalPrepared.bitmap)
                                val rawText = tess.utF8Text.orEmpty()
                                if (rawText.isNotBlank()) fallbackTextPieces.add(rawText.trim())
                                currentCoroutineContext().ensureActive()

                                origWords = extractWordsFromIterator(
                                    tess = tess,
                                    imageWidthPx = originalPrepared.bitmap.width,
                                    imageHeightPx = originalPrepared.bitmap.height
                                )
                                origMeanConf = origWords.mapNotNull { it.confidence }
                                    .takeIf { it.isNotEmpty() }
                                    ?.average()
                                    ?.toFloat() ?: 0f

                                // Bounded PSM fallback on the already-loaded image when sparse/UI text yielded <= 2 words
                                if (origWords.size <= 2) {
                                    currentCoroutineContext().ensureActive()
                                    val fallbackPsm = if (primaryPsm == TessBaseAPI.PageSegMode.PSM_SINGLE_BLOCK) {
                                        TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT
                                    } else {
                                        TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT
                                    }
                                    tess.pageSegMode = fallbackPsm
                                    tess.utF8Text // triggers layout/recognition under updated PSM
                                    val sparseWords = extractWordsFromIterator(
                                        tess = tess,
                                        imageWidthPx = originalPrepared.bitmap.width,
                                        imageHeightPx = originalPrepared.bitmap.height
                                    )
                                    if (sparseWords.isNotEmpty()) {
                                        allPassWordLists.add(sparseWords)
                                    }
                                }
                                if (origWords.isNotEmpty()) {
                                    allPassWordLists.add(origWords)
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
                                        tess.pageSegMode = variantPsm
                                        tess.setImage(prepared.bitmap)
                                        val variantText = tess.utF8Text.orEmpty()
                                        if (variantText.isNotBlank() && fallbackTextPieces.isEmpty()) {
                                            fallbackTextPieces.add(variantText.trim())
                                        }
                                        currentCoroutineContext().ensureActive()

                                        var variantWords = extractWordsFromIterator(
                                            tess = tess,
                                            imageWidthPx = prepared.bitmap.width,
                                            imageHeightPx = prepared.bitmap.height
                                        )
                                        if (variantWords.isEmpty() &&
                                            (variant == OcrPreprocessVariant.CHROMA_BACKGROUND_DISTANCE ||
                                                variant == OcrPreprocessVariant.INVERTED_LIGHT_ON_DARK)
                                        ) {
                                            tess.pageSegMode = TessBaseAPI.PageSegMode.PSM_SPARSE_TEXT
                                            tess.utF8Text
                                            variantWords = extractWordsFromIterator(
                                                tess = tess,
                                                imageWidthPx = prepared.bitmap.width,
                                                imageHeightPx = prepared.bitmap.height
                                            )
                                        }
                                        if (variantWords.isNotEmpty()) {
                                            allPassWordLists.add(variantWords)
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
                                recoverable = false
                            )
                        } catch (t: Throwable) {
                            logger.error("TesseractOcrEngine", "OCR recognition failed on page ${request.pageIndex + 1}: ${t::class.simpleName}")
                            return@withContext OcrProcessingResult.Failure(
                                reason = "OCR recognition failed on page ${request.pageIndex + 1}: ${t.message ?: t::class.simpleName}",
                                recoverable = false
                            )
                        } finally {
                            runCatching { tess?.recycle() }
                        }
                    }

                    val structured = if (allPassWordLists.isNotEmpty()) {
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

                    logger.info(
                        "TesseractOcrEngine",
                        "Page ${request.pageIndex + 1} recognized (${models.joinToString("+") { it.code }}, ${modelBatches.size} batch(es), $totalVariantsAttempted pass(es)): ${structured.words.size} words"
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

    private fun runSingleModelProbe(
        tessdataParentPath: String,
        modelSpec: String,
        bitmap: Bitmap
    ): Pair<String, Float>? {
        var tess: TessBaseAPI? = null
        return try {
            tess = TessBaseAPI()
            if (!tess.init(tessdataParentPath, modelSpec)) return null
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
