package com.example.foliodesk.core.shared.ocr

import kotlinx.coroutines.flow.Flow
import kotlin.math.max
import kotlin.math.min

/**
 * Pure Kotlin OCR domain models and platform-agnostic contracts.
 * Zero Android or JVM-UI imports so iOS, Desktop, and Web clients can share this layer directly.
 */
enum class OcrTextSource {
    EMBEDDED,
    OCR
}

/**
 * Normalized visual-page bounding box in [0f..1f] coordinates where (0, 0) is the
 * top-left of the upright rendered page (after cropBox and page rotation) and (1, 1) is bottom-right.
 */
data class OcrBoundingBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)
    val centerX: Float get() = (left + right) / 2f
    val centerY: Float get() = (top + bottom) / 2f
    val area: Float get() = width * height
    val isValid: Boolean
        get() = left.isFinite() && top.isFinite() && right.isFinite() && bottom.isFinite() &&
            left in 0f..1f && top in 0f..1f && right in 0f..1f && bottom in 0f..1f &&
            right > left && bottom > top

    fun clamped(): OcrBoundingBox {
        val l = left.coerceIn(0f, 1f)
        val t = top.coerceIn(0f, 1f)
        val r = right.coerceIn(l, 1f)
        val b = bottom.coerceIn(t, 1f)
        return OcrBoundingBox(l, t, r, b)
    }

    fun contains(normX: Float, normY: Float, padding: Float = 0f): Boolean =
        normX in (left - padding)..(right + padding) &&
            normY in (top - padding)..(bottom + padding)

    fun intersectionOverUnion(other: OcrBoundingBox): Float {
        val interL = max(left, other.left)
        val interT = max(top, other.top)
        val interR = min(right, other.right)
        val interB = min(bottom, other.bottom)
        if (interR <= interL || interB <= interT) return 0f
        val interArea = (interR - interL) * (interB - interT)
        val unionArea = area + other.area - interArea
        return if (unionArea > 0f) interArea / unionArea else 0f
    }

    companion object {
        fun fromPixelRect(
            leftPx: Int,
            topPx: Int,
            rightPx: Int,
            bottomPx: Int,
            imageWidthPx: Int,
            imageHeightPx: Int
        ): OcrBoundingBox? {
            if (imageWidthPx <= 0 || imageHeightPx <= 0) return null
            if (rightPx <= leftPx || bottomPx <= topPx) return null
            val box = OcrBoundingBox(
                left = (leftPx.toFloat() / imageWidthPx.toFloat()).coerceIn(0f, 1f),
                top = (topPx.toFloat() / imageHeightPx.toFloat()).coerceIn(0f, 1f),
                right = (rightPx.toFloat() / imageWidthPx.toFloat()).coerceIn(0f, 1f),
                bottom = (bottomPx.toFloat() / imageHeightPx.toFloat()).coerceIn(0f, 1f)
            )
            return if (box.width > 0.0001f && box.height > 0.0001f) box else null
        }

        fun merge(boxes: List<OcrBoundingBox>): OcrBoundingBox? {
            if (boxes.isEmpty()) return null
            var minL = Float.POSITIVE_INFINITY
            var minT = Float.POSITIVE_INFINITY
            var maxR = Float.NEGATIVE_INFINITY
            var maxB = Float.NEGATIVE_INFINITY
            for (box in boxes) {
                minL = min(minL, box.left)
                minT = min(minT, box.top)
                maxR = max(maxR, box.right)
                maxB = max(maxB, box.bottom)
            }
            return OcrBoundingBox(minL, minT, maxR, maxB).clamped()
        }
    }
}

data class OcrTextSymbol(
    val text: String,
    val boundingBox: OcrBoundingBox,
    val confidence: Float? = null
)

data class OcrTextWord(
    val text: String,
    val boundingBox: OcrBoundingBox,
    val confidence: Float? = null,
    val lineIndex: Int = 0,
    val symbols: List<OcrTextSymbol> = emptyList()
)

data class OcrTextLine(
    val lineIndex: Int,
    val text: String,
    val boundingBox: OcrBoundingBox,
    val words: List<OcrTextWord>
)

data class OcrTextBlock(
    val blockIndex: Int,
    val boundingBox: OcrBoundingBox,
    val lines: List<OcrTextLine>
)

data class OcrPageResult(
    val pageIndex: Int,
    val fullText: String,
    val words: List<OcrTextWord>,
    val lines: List<OcrTextLine>,
    val blocks: List<OcrTextBlock> = emptyList(),
    val averageConfidence: Float? = null,
    val source: OcrTextSource = OcrTextSource.OCR,
    val detectedScripts: List<OcrDetectedScript> = emptyList(),
    val appliedModelCodes: List<String> = emptyList(),
    val variantsAttempted: Int = 1,
    val appliedOrientationCorrectionDegrees: Int = 0,
    val psmModesAttempted: List<Int> = emptyList(),
    val perPassWordCounts: List<Int> = emptyList(),
    val perPassMeanConfidences: List<Float?> = emptyList(),
    val tesseractInitSucceeded: Boolean? = null
)

enum class OcrModelInstallState {
    NOT_INSTALLED,
    DOWNLOADING,
    INSTALLED,
    CORRUPTED,
    ERROR
}

data class OcrModelInfo(
    val model: OcrModelDefinition,
    val state: OcrModelInstallState,
    val installedBytes: Long = 0L,
    val expectedBytes: Long = model.approximateSizeBytes,
    val downloadProgress: Float = 0f,
    val errorMessage: String? = null,
    val sha256Hex: String? = null
) {
    val code: String get() = model.code
    val isReady: Boolean get() = state == OcrModelInstallState.INSTALLED
}

sealed interface OcrModelDownloadResult {
    data class Success(val modelInfo: OcrModelInfo) : OcrModelDownloadResult
    data class Failure(val message: String, val isRecoverable: Boolean = true) : OcrModelDownloadResult
    data object Cancelled : OcrModelDownloadResult
}

/**
 * Manages on-demand download, cancellation, integrity verification, active-job deletion safety,
 * and offline availability of all OCR language, script, and OSD support models.
 */
interface OcrModelManager {
    fun observeModels(): Flow<List<OcrModelInfo>>
    suspend fun refreshModelStates(): List<OcrModelInfo>
    suspend fun isInstalled(model: OcrModelDefinition): Boolean
    suspend fun isInstalledCode(modelCode: String): Boolean
    suspend fun installedModelCodes(): Set<String>
    suspend fun missingModels(models: List<OcrModelDefinition>): List<OcrModelDefinition>
    fun getTessdataParentDirectoryPath(): String
    suspend fun downloadModel(
        model: OcrModelDefinition,
        onProgress: suspend (fraction: Float, downloadedBytes: Long, totalBytes: Long) -> Unit = { _, _, _ -> }
    ): OcrModelDownloadResult
    fun cancelDownload(modelCode: String)
    suspend fun deleteModel(model: OcrModelDefinition): Boolean
    suspend fun verifyModelIntegrity(model: OcrModelDefinition): Boolean
    fun markModelsInUse(jobId: String, modelCodes: Collection<String>)
    fun releaseModelsInUse(jobId: String)
    fun isModelInUse(modelCode: String): Boolean
}

/**
 * Platform-opaque raster page image handle so the pure-Kotlin OCR contract never depends on android.graphics.Bitmap.
 */
interface OcrPageImageHandle {
    val widthPx: Int
    val heightPx: Int
}

/**
 * A writing script (and optional specific language code) detected on a document page or region.
 */
data class OcrDetectedScript(
    val scriptName: String,
    val confidence: Float,
    val suggestedLanguageCode: String? = null,
    val regionLabel: String = "page"
)

data class OcrScriptDetectionRequest(
    val pageIndex: Int,
    val tessdataParentPath: String,
    val imageHandle: OcrPageImageHandle,
    val installedModelCodes: Set<String> = emptySet()
)

data class OcrRegionDetectionLog(
    val regionLabel: String,
    val rawOsdOutput: String? = null,
    val orientationDegrees: Int = 0,
    val rotateDegrees: Int = 0,
    val orientationConfidence: Float = 0f,
    val detectedScriptName: String? = null,
    val scriptConfidence: Float? = null,
    val source: String = "osd"
)

data class OcrPageScriptDetection(
    val pageIndex: Int,
    val detectedScripts: List<OcrDetectedScript>,
    val orientationDegrees: Int = 0,
    val isUncertain: Boolean = false,
    val uncertaintyReason: String? = null,
    val rotateDegrees: Int = 0,
    val orientationConfidence: Float = 0f,
    val failureCategory: OcrFailureCategory = OcrFailureCategory.NONE,
    val rawOsdOutput: String? = null,
    val osdInitSucceeded: Boolean? = null,
    val regionLogs: List<OcrRegionDetectionLog> = emptyList(),
    val probeModelsAttempted: List<String> = emptyList(),
    val probeWordCounts: Map<String, Int> = emptyMap()
) {
    val hasConfidentDetection: Boolean
        get() = !isUncertain && detectedScripts.isNotEmpty()
}

data class OcrProcessingRequest(
    val pageIndex: Int,
    val models: List<OcrModelDefinition>,
    val tessdataParentPath: String,
    val imageHandle: OcrPageImageHandle
)

sealed interface OcrProcessingResult {
    data class Success(val pageResult: OcrPageResult) : OcrProcessingResult
    data class Failure(
        val reason: String,
        val recoverable: Boolean = false,
        val failureCategory: OcrFailureCategory = OcrFailureCategory.INIT_FAILED
    ) : OcrProcessingResult
}

/**
 * Platform-agnostic OCR recognition and script-detection engine contract.
 * On Android, backed by Tesseract4Android; in unit/Robolectric tests, injectable cleanly for deterministic pipelines.
 */
interface OcrProcessingEngine {
    val engineName: String
    val requiresOsdModelForAutoDetect: Boolean get() = true
    suspend fun detectPageScripts(request: OcrScriptDetectionRequest): OcrPageScriptDetection
    suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult
}

enum class OcrPageDisposition {
    PRESERVE_EMBEDDED_TEXT,
    RUN_OCR,
    MIXED_CONTENT_REGION_OCR
}

data class OcrDocumentInspection(
    val totalPages: Int,
    val embeddedTextPageIndices: Set<Int>,
    val scannedPageIndices: Set<Int>,
    val embeddedDetectedScripts: List<OcrDetectedScript> = emptyList(),
    val mixedContentPageIndices: Set<Int> = emptySet(),
    val detectedImageRegionCount: Int = 0
) {
    val isFullyDigital: Boolean
        get() = totalPages > 0 && scannedPageIndices.isEmpty() && mixedContentPageIndices.isEmpty()
    val isFullyScanned: Boolean
        get() = totalPages > 0 && embeddedTextPageIndices.isEmpty() && mixedContentPageIndices.isEmpty()
    val isMixedContent: Boolean
        get() = mixedContentPageIndices.isNotEmpty() ||
            (embeddedTextPageIndices.isNotEmpty() && scannedPageIndices.isNotEmpty())
}

/**
 * Structured per-page report returned by invisible searchable text-layer embedding.
 * Counts are privacy-safe for diagnostic logging; [embeddedVerificationTokens] is used strictly
 * for in-process post-save verification and must never be written to logs.
 */
data class TextLayerEmbeddingReport(
    val pageIndex: Int,
    val candidateWordsReceived: Int,
    val wordsSuccessfullyWritten: Int,
    val wordsSkipped: Int = 0,
    val wordsRejectedUnsupportedGlyphs: Int = 0,
    val wordsRejectedInvalidGeometry: Int = 0,
    val textMatrixOrWriteFailures: Int = 0,
    val wordsWithValidEmbeddedPositions: Int = wordsSuccessfullyWritten,
    val embeddedVerificationTokens: List<String> = emptyList()
) {
    val totalRejectedOrFailed: Int
        get() = wordsSkipped + wordsRejectedUnsupportedGlyphs + wordsRejectedInvalidGeometry + textMatrixOrWriteFailures

    val hasSignificantEmbeddingFailure: Boolean
        get() = candidateWordsReceived > 0 && (
            wordsSuccessfullyWritten == 0 ||
                (candidateWordsReceived >= 3 && wordsSuccessfullyWritten * 2 < candidateWordsReceived)
            )
}

/**
 * Per-page diagnostic telemetry distinguishing genuinely blank pages from OCR-required pages
 * that yielded zero recognized words, low-confidence output, resolution strategy, rotation
 * pipeline details, structured text-layer embedding counts, and Tesseract pass diagnostics.
 */
data class OcrPageDiagnostics(
    val pageIndex: Int,
    val requiredOcr: Boolean,
    val isBlankPage: Boolean = false,
    val candidateRegionsDetected: Int = 0,
    val candidateRegionsRejected: Int = 0,
    val regionsOcrProcessed: Int = 0,
    val recognitionVariantsAttempted: Int = 0,
    val wordsRecognizedCount: Int = 0,
    val wordsEmbeddedCount: Int = 0,
    val duplicateEmbeddedWordsSkipped: Int = 0,
    val averageConfidence: Float? = null,
    val appliedOrientationCorrectionDegrees: Int = 0,
    val detectedRasterOrientationDegrees: Int = 0,
    val hadZeroWordsDespiteVisibleContent: Boolean = false,
    val lowConfidenceWarning: Boolean = false,
    val pdfPageRotationDegrees: Int = 0,
    val sourceResolutionStrategy: OcrSourceResolutionStrategy? = null,
    val effectiveRenderDpi: Float? = null,
    val inputImageWidthPx: Int = 0,
    val inputImageHeightPx: Int = 0,
    val stripCount: Int = 1,
    val resolvedModelCodes: List<String> = emptyList(),
    val psmModesAttempted: List<Int> = emptyList(),
    val perPassWordCounts: List<Int> = emptyList(),
    val perPassMeanConfidences: List<Float?> = emptyList(),
    val tesseractInitSucceeded: Boolean? = null,
    val failureCategory: OcrFailureCategory = OcrFailureCategory.NONE,
    val autoDetectionRegionLogs: List<OcrRegionDetectionLog> = emptyList(),
    val textLanguageBlockReports: List<TextBlockLanguageReport> = emptyList(),
    val probeModelsAttempted: List<String> = emptyList(),
    val detectedScriptsSummary: List<String> = emptyList(),
    val embeddingReport: TextLayerEmbeddingReport? = null,
    val failureReason: String? = null
)

data class OcrJobSummary(
    val mode: OcrLanguageMode,
    val appliedModels: List<OcrModelDefinition>,
    val detectedScripts: List<OcrDetectedScript> = emptyList(),
    val uncertainPages: List<Int> = emptyList(),
    val uncertaintyNote: String? = null,
    val totalPages: Int,
    val ocrProcessedPages: Int,
    val embeddedTextPreservedPages: Int,
    val blankOrEmptyPages: Int,
    val recognizedWordCount: Int,
    val averageConfidence: Float?,
    val mixedContentPagesProcessed: Int = 0,
    val regionsOcrProcessed: Int = 0,
    val duplicateEmbeddedWordsSkipped: Int = 0,
    val handwritingSupported: Boolean = false,
    val handwritingStatusNote: String? = null,
    val pagesRequiringOcr: Int = ocrProcessedPages,
    val candidateRegionsDetected: Int = 0,
    val candidateRegionsRejected: Int = 0,
    val recognitionVariantsAttempted: Int = 0,
    val zeroWordOcrPages: List<Int> = emptyList(),
    val lowConfidencePages: List<Int> = emptyList(),
    val wordsEmbeddedCount: Int = recognizedWordCount,
    val perPageDiagnostics: List<OcrPageDiagnostics> = emptyList(),
    val selectedLanguageCodes: List<String> = emptyList(),
    val installedModelCodes: Set<String> = emptySet(),
    val tessdataDirectoryPath: String? = null,
    val textLanguageIdentifierUsed: String? = null,
    val autoDetectionDiagnosticsNote: String? = null
)
