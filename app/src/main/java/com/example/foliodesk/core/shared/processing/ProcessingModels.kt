package com.example.foliodesk.core.shared.processing

import com.example.foliodesk.core.shared.domain.model.DocumentItem
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.model.ExecutionMode
import com.example.foliodesk.core.shared.ocr.OcrDetectedScript
import com.example.foliodesk.core.shared.ocr.OcrJobSummary
import com.example.foliodesk.core.shared.ocr.OcrModelDefinition

/**
 * Pure Kotlin processing domain models.
 * Enforces explicit lifecycle transitions and mandatory post-execution output verification.
 */
enum class ProcessingState(val displayLabel: String, val isTerminal: Boolean) {
    QUEUED("Queued", false),
    VALIDATING("Validating", false),
    PROCESSING("Processing", false),
    VERIFYING("Verifying Output", false),
    COMPLETED("Completed", true),
    FAILED("Failed", true),
    CANCELLED("Cancelled", true)
}

data class ProcessingProgress(
    val fraction: Float,
    val stageLabel: String,
    val processedUnits: Int = 0,
    val totalUnits: Int = 0
) {
    init {
        require(fraction in 0f..1f) { "Progress fraction must be within 0.0..1.0" }
    }
}

data class ProcessingConfiguration(
    val preferredExecutionMode: ExecutionMode = ExecutionMode.LOCAL,
    val parameters: Map<String, String> = emptyMap(),
    val preserveOriginalFiles: Boolean = true,
    val outputFileNameHint: String? = null
)

data class PageDimensionsPts(
    val widthPts: Int,
    val heightPts: Int
)

enum class ArtifactFormat(
    val extension: String,
    val mimeType: String,
    val displayLabel: String,
    val documentType: DocumentType
) {
    PDF("pdf", "application/pdf", "PDF", DocumentType.PDF),
    JPG("jpg", "image/jpeg", "JPG", DocumentType.IMAGE),
    PNG("png", "image/png", "PNG", DocumentType.IMAGE),
    TXT("txt", "text/plain", "TXT", DocumentType.TEXT),
    HTML("html", "text/html", "HTML", DocumentType.HTML),
    ZIP("zip", "application/zip", "ZIP", DocumentType.ARCHIVE);

    companion object {
        fun fromExtensionOrMime(extension: String?, mimeType: String?): ArtifactFormat {
            val ext = extension?.lowercase()?.trimStart('.').orEmpty()
            val mime = mimeType?.lowercase().orEmpty()
            return when {
                ext == "pdf" || mime == "application/pdf" -> PDF
                ext == "jpg" || ext == "jpeg" || mime == "image/jpeg" -> JPG
                ext == "png" || mime == "image/png" -> PNG
                ext == "txt" || mime == "text/plain" -> TXT
                ext == "html" || ext == "htm" || mime == "text/html" -> HTML
                ext == "zip" || mime == "application/zip" || mime == "application/x-zip-compressed" -> ZIP
                else -> PDF
            }
        }
    }
}

/**
 * Operation-specific verification requirements checked against each generated artifact.
 */
data class ExpectedOutputCheck(
    val expectedPageCount: Int? = null,
    val expectedPageRotations: List<Int>? = null,
    val expectedPageDimensions: List<PageDimensionsPts>? = null,
    val requireSearchableTextLayer: Boolean = false,
    val expectedSearchableTokens: List<String> = emptyList(),
    val expectedPerPageSearchableTokens: Map<Int, List<String>> = emptyMap(),
    val expectedFormat: ArtifactFormat? = null,
    val expectedMinWidthPx: Int? = null,
    val expectedMinHeightPx: Int? = null,
    val expectedMaxWidthPx: Int? = null,
    val expectedMaxHeightPx: Int? = null,
    val requireNonEmptyText: Boolean = false,
    val expectedTextTokens: List<String> = emptyList(),
    val expectedNormalizedContent: String? = null,
    val ignorePageNumberFooters: Boolean = false,
    val requireNoReplacementGlyphs: Boolean = false,
    val requireEmbeddedImagesOnAllPages: Boolean = false,
    val expectedImageAspectRatios: List<Float>? = null,
    val requireVisibleRenderedContentOnAllPages: Boolean = false,
    val expectedZipEntryCount: Int? = null,
    val expectedZipEntryExtensions: Set<String> = emptySet()
)

data class OutputVerificationSpec(
    val expectedDocumentType: DocumentType = DocumentType.PDF,
    val expectedFormat: ArtifactFormat? = null,
    val minOutputBytes: Long = 1L,
    val requireReadableHeader: Boolean = true,
    val expectedMinPageCount: Int? = null,
    val expectedOutputFileCount: Int? = null,
    val perOutputChecks: List<ExpectedOutputCheck> = emptyList(),
    val originalInputBytes: Long? = null
)

data class ProcessingRequest(
    val requestId: String,
    val toolId: String,
    val inputs: List<DocumentItem>,
    val configuration: ProcessingConfiguration = ProcessingConfiguration(),
    val verificationSpec: OutputVerificationSpec = OutputVerificationSpec(),
    val createdEpochMs: Long,
    val operationSpec: PdfOperationSpec? = null
)

data class CompressionSummary(
    val originalBytes: Long,
    val compressedBytes: Long,
    val imagesInspected: Int,
    val imagesOptimized: Int,
    val streamsOptimized: Int
) {
    val deltaBytes: Long get() = originalBytes - compressedBytes
    val sizeIncreased: Boolean get() = compressedBytes > originalBytes
    val percentReduction: Double
        get() = if (originalBytes <= 0L) 0.0 else ((originalBytes - compressedBytes).toDouble() / originalBytes.toDouble()) * 100.0
}

data class ConversionSummary(
    val outputFormat: ArtifactFormat,
    val sourcePageCount: Int? = null,
    val exportedItemCount: Int = 1,
    val effectiveDpi: Int? = null,
    val digitalPagesExtracted: Int = 0,
    val ocrPagesExtracted: Int = 0,
    val blankPagesEncountered: Int = 0,
    val blockedExternalResourceCount: Int = 0,
    val rendererBackend: String? = null,
    val warnings: List<String> = emptyList(),
    val extractedTextPreview: String? = null
)

data class ProcessingArtifact(
    val uriReference: String,
    val fileName: String,
    val sizeBytes: Long,
    val pageCount: Int?,
    val pageRotations: List<Int> = emptyList(),
    val pageDimensions: List<PageDimensionsPts> = emptyList(),
    val extension: String = fileName.substringAfterLast('.', "pdf").lowercase(),
    val mimeType: String = ArtifactFormat.fromExtensionOrMime(
        fileName.substringAfterLast('.', "pdf"),
        null
    ).mimeType,
    val format: ArtifactFormat = ArtifactFormat.fromExtensionOrMime(
        fileName.substringAfterLast('.', "pdf"),
        null
    ),
    val pageNumber: Int? = null,
    val imageWidthPx: Int? = null,
    val imageHeightPx: Int? = null,
    val sourceDocumentUri: String? = null,
    val createdEpochMs: Long = 0L
)

sealed interface OutputVerificationResult {
    data class Verified(
        val outputUriReference: String,
        val outputBytes: Long,
        val verifiedPageCount: Int?,
        val verifiedRotations: List<Int> = emptyList(),
        val verifiedDimensions: List<PageDimensionsPts> = emptyList(),
        val verifiedFormat: ArtifactFormat = ArtifactFormat.PDF,
        val imageWidthPx: Int? = null,
        val imageHeightPx: Int? = null,
        val verifiedZipEntryCount: Int? = null
    ) : OutputVerificationResult

    data class VerificationFailed(
        val reason: String
    ) : OutputVerificationResult
}

sealed interface ProcessingError {
    val code: String
    val userMessage: String

    data class InvalidPdf(
        override val userMessage: String,
        override val code: String = "INVALID_PDF"
    ) : ProcessingError

    data class CorruptedPdf(
        override val userMessage: String,
        override val code: String = "CORRUPTED_PDF"
    ) : ProcessingError

    data class PasswordProtected(
        override val userMessage: String = "This PDF is password-protected and cannot be processed without unlocking it first.",
        override val code: String = "PASSWORD_PROTECTED"
    ) : ProcessingError

    data class UnsupportedFeature(
        override val userMessage: String,
        override val code: String = "UNSUPPORTED_FEATURE"
    ) : ProcessingError

    data class InvalidPageRange(
        override val userMessage: String,
        override val code: String = "INVALID_PAGE_RANGE"
    ) : ProcessingError

    data class EmptySelection(
        override val userMessage: String,
        override val code: String = "EMPTY_SELECTION"
    ) : ProcessingError

    data class InsufficientStorage(
        override val userMessage: String = "Insufficient device storage available to complete this operation.",
        override val code: String = "INSUFFICIENT_STORAGE"
    ) : ProcessingError

    data class FileAccessDenied(
        override val userMessage: String = "Unable to access one or more selected files. Re-select the document and try again.",
        override val code: String = "FILE_ACCESS_DENIED"
    ) : ProcessingError

    data class ValidationFailed(
        override val userMessage: String,
        override val code: String = "VALIDATION_FAILED"
    ) : ProcessingError

    data class NotImplementedInPhase(
        val toolId: String,
        override val userMessage: String = "This operation is registered in the product catalog and scheduled for a future phase.",
        override val code: String = "PHASE_DEFERRED"
    ) : ProcessingError

    data class ProviderUnavailable(
        val mode: ExecutionMode,
        override val userMessage: String,
        override val code: String = "PROVIDER_UNAVAILABLE"
    ) : ProcessingError

    data class OutputVerificationFailed(
        override val userMessage: String,
        override val code: String = "OUTPUT_VERIFICATION_FAILED"
    ) : ProcessingError

    data class ExecutionFailure(
        override val userMessage: String,
        override val code: String = "EXECUTION_FAILURE"
    ) : ProcessingError

    data class MissingOcrModels(
        val missingModels: List<OcrModelDefinition>,
        val detectedScripts: List<OcrDetectedScript> = emptyList(),
        val requiresOsdDownload: Boolean = false,
        override val userMessage: String,
        override val code: String = "MISSING_OCR_MODELS"
    ) : ProcessingError

    data class OcrDetectionUncertain(
        override val userMessage: String,
        override val code: String = "OCR_DETECTION_UNCERTAIN"
    ) : ProcessingError

    data class Cancelled(
        override val userMessage: String = "Operation was cancelled before completion.",
        override val code: String = "CANCELLED"
    ) : ProcessingError
}

sealed interface ProcessingResult {
    data class Success(
        val outputUriReferences: List<String>,
        val verifiedBytes: Long,
        val verifiedPageCount: Int?,
        val durationMs: Long,
        val artifacts: List<ProcessingArtifact> = emptyList(),
        val compressionSummary: CompressionSummary? = null,
        val ocrSummary: OcrJobSummary? = null,
        val conversionSummary: ConversionSummary? = null,
        val verificationSummary: String = "Output verified"
    ) : ProcessingResult

    data class Failure(
        val error: ProcessingError,
        val durationMs: Long
    ) : ProcessingResult
}

data class ProcessingJob(
    val jobId: String,
    val toolId: String,
    val toolDisplayName: String,
    val inputCount: Int,
    val executionMode: ExecutionMode,
    val state: ProcessingState,
    val progress: ProcessingProgress,
    val createdEpochMs: Long,
    val updatedEpochMs: Long,
    val outputUriReference: String? = null,
    val errorMessage: String? = null
)
