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

                try {
                    // 1. Run Tesseract OSD on full page and horizontal strips to detect mixed-script pages
                    val regions = buildDetectionRegions(argbBitmap)
                    var tess: TessBaseAPI? = null
                    try {
                        tess = TessBaseAPI()
                        if (tess.init(request.tessdataParentPath, OcrLanguageCatalog.OSD_MODEL.tesseractInitCode)) {
                            tess.pageSegMode = TessBaseAPI.PageSegMode.PSM_OSD_ONLY
                            for ((label, regionBmp, shouldRecycle) in regions) {
                                currentCoroutineContext().ensureActive()
                                try {
                                    tess.setImage(regionBmp)
                                    val osdRaw = extractOsdOutput(tess)
                                    val (orient, script) = OcrAutoDetectionPipeline.parseTesseractOsdOutput(
                                        osdText = osdRaw,
                                        regionLabel = label
                                    )
                                    if (label == "page") {
                                        detectedOrientation = orient
                                    }
                                    if (script != null) {
                                        collected.add(script)
                                    }
                                } finally {
                                    if (shouldRecycle && !regionBmp.isRecycled) {
                                        regionBmp.recycle()
                                    }
                                }
                            }
                        } else {
                            regions.forEach { (_, bmp, recycle) -> if (recycle && !bmp.isRecycled) bmp.recycle() }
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
                    }

                    // 2. If OSD yielded no confident script, probe already-installed recognition models
                    //    (if any) and classify their recognized Unicode characters with confidence gating.
                    if (collected.isEmpty() && request.installedModelCodes.isNotEmpty()) {
                        val probeModels = request.installedModelCodes
                            .mapNotNull { OcrLanguageCatalog.findModel(it) }
                            .filter { it.isUserSelectableLanguage || it.code.startsWith("script/") }
                            .take(4)

                        for (candidateModel in probeModels) {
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
                            isUncertain = true,
                            uncertaintyReason = "Could not confidently identify the writing script on page ${request.pageIndex + 1}. Choose languages manually for best accuracy."
                        )
                    } else {
                        OcrPageScriptDetection(
                            pageIndex = request.pageIndex,
                            detectedScripts = merged,
                            orientationDegrees = detectedOrientation,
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

                val langSpec = OcrLanguageCatalog.formatTesseractSpec(models)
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

                    tess.pageSegMode = TessBaseAPI.PageSegMode.PSM_AUTO
                    currentCoroutineContext().ensureActive()

                    val argbBitmap = if (bitmap.config == Bitmap.Config.ARGB_8888) {
                        bitmap
                    } else {
                        bitmap.copy(Bitmap.Config.ARGB_8888, false)
                    }

                    try {
                        tess.setImage(argbBitmap)
                        val rawFullText = tess.utF8Text.orEmpty()
                        currentCoroutineContext().ensureActive()

                        val extractedWords = extractWordsFromIterator(
                            tess = tess,
                            imageWidthPx = argbBitmap.width,
                            imageHeightPx = argbBitmap.height
                        )
                        val structured = OcrAutoDetectionPipeline.buildStructuredResult(
                            pageIndex = request.pageIndex,
                            words = extractedWords,
                            fallbackFullText = rawFullText,
                            appliedModelCodes = models.map { it.code }
                        )
                        logger.info(
                            "TesseractOcrEngine",
                            "Page ${request.pageIndex + 1} recognized ($langSpec): ${structured.words.size} words"
                        )
                        OcrProcessingResult.Success(structured)
                    } finally {
                        if (argbBitmap !== bitmap && !argbBitmap.isRecycled) {
                            argbBitmap.recycle()
                        }
                    }
                } catch (ce: CancellationException) {
                    runCatching { tess?.stop() }
                    throw ce
                } catch (ule: UnsatisfiedLinkError) {
                    logger.error("TesseractOcrEngine", "Native Tesseract JNI library unavailable: ${ule.message}")
                    OcrProcessingResult.Failure(
                        reason = "Native Tesseract OCR engine library is unavailable on this runtime ABI.",
                        recoverable = false
                    )
                } catch (t: Throwable) {
                    logger.error("TesseractOcrEngine", "OCR recognition failed on page ${request.pageIndex + 1}: ${t::class.simpleName}")
                    OcrProcessingResult.Failure(
                        reason = "OCR recognition failed on page ${request.pageIndex + 1}: ${t.message ?: t::class.simpleName}",
                        recoverable = false
                    )
                } finally {
                    runCatching { tess?.recycle() }
                }
            }
        }

    /**
     * Produces full-page + 3 horizontal bands (top, middle, bottom) so mixed-script pages
     * (e.g., English title + Bengali/Hindi/Arabic body) surface all present scripts during OSD.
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
