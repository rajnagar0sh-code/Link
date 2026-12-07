package com.example.foliodesk.core.shared.ocr

/**
 * Capability flags distinguishing printed-text OCR from offline raster handwriting recognition (HTR).
 */
enum class OcrRecognitionCapability {
    PRINTED_TEXT,
    HANDWRITING
}

/**
 * Self-describing metadata for any pluggable OCR / handwriting recognition provider.
 * Ensures UI and summaries report capabilities, offline availability, and model requirements honestly.
 */
data class OcrProviderDescriptor(
    val providerId: String,
    val displayName: String,
    val capabilities: Set<OcrRecognitionCapability>,
    val supportedLanguageCodes: List<String>,
    val isAvailableOffline: Boolean,
    val statusSummary: String,
    val unavailabilityReason: String? = null,
    val requiresModelDownload: Boolean = false,
    val estimatedModelSizeBytes: Long = 0L
)

/**
 * Input request for an offline handwriting recognition provider operating on a page or cropped region.
 */
data class HandwritingRecognitionRequest(
    val pageIndex: Int,
    val regionBoundingBox: OcrBoundingBox,
    val regionBitmap: Any,
    val imageWidthPx: Int,
    val imageHeightPx: Int,
    val preferredLanguageCodes: List<String> = emptyList()
)

/**
 * Explicit outcome returned by a [HandwritingOcrProvider]. Never disguises an unsupported provider
 * as a silent no-op success.
 */
sealed interface HandwritingRecognitionResult {
    data class Recognized(
        val words: List<OcrTextWord>,
        val averageConfidence: Float?,
        val languageCodesUsed: List<String>,
        val providerId: String
    ) : HandwritingRecognitionResult

    data class Unsupported(
        val reason: String,
        val providerId: String
    ) : HandwritingRecognitionResult

    data class MissingModels(
        val requiredModels: List<OcrModelDefinition>,
        val reason: String,
        val providerId: String
    ) : HandwritingRecognitionResult

    data class Failed(
        val reason: String,
        val providerId: String
    ) : HandwritingRecognitionResult
}

/**
 * Independently replaceable provider abstraction for offline raster handwriting recognition (HTR).
 *
 * Architectural rule:
 * - Printed-text OCR (e.g., Tesseract LSTM) MUST NOT impersonate a handwriting recognizer.
 * - Any future offline HTR model (such as a compact quantized ONNX/TFLite HTR model with explicit
 *   model-download consent) implements this interface without modifying PDF/OCR pipeline logic.
 */
interface HandwritingOcrProvider {
    val descriptor: OcrProviderDescriptor

    /**
     * Returns whether this provider can currently execute offline handwriting recognition for
     * [languageCodes] (all required native runtimes & model packs present).
     */
    suspend fun isReadyForLanguages(languageCodes: List<String>): Boolean

    /**
     * Lists downloadable handwriting models required before recognizing [languageCodes], if any.
     */
    suspend fun missingModelsForLanguages(languageCodes: List<String>): List<OcrModelDefinition> = emptyList()

    /**
     * Attempts handwriting recognition on [request].
     */
    suspend fun recognizeHandwritingRegion(request: HandwritingRecognitionRequest): HandwritingRecognitionResult
}

/**
 * Honest default [HandwritingOcrProvider] shipped in Phase 3.2.
 *
 * Explicitly reports that offline raster handwriting recognition is not yet supported so users
 * and automated tests are never misled into believing Tesseract provides reliable handwriting OCR.
 */
class UnavailableHandwritingOcrProvider(
    private val reason: String = DEFAULT_UNAVAILABLE_REASON
) : HandwritingOcrProvider {

    override val descriptor: OcrProviderDescriptor = OcrProviderDescriptor(
        providerId = PROVIDER_ID,
        displayName = "Offline Handwriting Recognition",
        capabilities = setOf(OcrRecognitionCapability.HANDWRITING),
        supportedLanguageCodes = emptyList(),
        isAvailableOffline = false,
        statusSummary = "Not yet supported offline (printed text OCR remains active).",
        unavailabilityReason = reason,
        requiresModelDownload = false,
        estimatedModelSizeBytes = 0L
    )

    override suspend fun isReadyForLanguages(languageCodes: List<String>): Boolean = false

    override suspend fun recognizeHandwritingRegion(
        request: HandwritingRecognitionRequest
    ): HandwritingRecognitionResult = HandwritingRecognitionResult.Unsupported(
        reason = reason,
        providerId = PROVIDER_ID
    )

    companion object {
        const val PROVIDER_ID = "foliodesk_handwriting_unavailable"
        const val DEFAULT_UNAVAILABLE_REASON =
            "Offline handwriting recognition is not yet supported in this version. " +
                "Printed text OCR uses Tesseract LSTM, which does not reliably recognize handwriting."
    }
}
