package com.example.foliodesk.core.shared.processing

import com.example.foliodesk.core.shared.domain.registry.Phase1ToolCatalog
import com.example.foliodesk.core.shared.ocr.OcrLanguageCatalog
import com.example.foliodesk.core.shared.ocr.OcrLanguageMode

/**
 * Pure Kotlin operation specifications, page-range parsing, split planning,
 * and pre-execution validation shared across platforms.
 */
enum class PdfOperationType(val toolId: String) {
    MERGE_PDF(Phase1ToolCatalog.TOOL_MERGE_PDF),
    SPLIT_PDF(Phase1ToolCatalog.TOOL_SPLIT_PDF),
    REMOVE_PAGES(Phase1ToolCatalog.TOOL_REMOVE_PAGES),
    EXTRACT_PAGES(Phase1ToolCatalog.TOOL_EXTRACT_PAGES),
    ORGANIZE_PDF(Phase1ToolCatalog.TOOL_ORGANIZE_PAGES),
    ROTATE_PDF(Phase1ToolCatalog.TOOL_ROTATE_PDF),
    COMPRESS_PDF(Phase1ToolCatalog.TOOL_COMPRESS_PDF),
    OCR_PDF(Phase1ToolCatalog.TOOL_OCR_PDF),
    JPG_TO_PDF(Phase1ToolCatalog.TOOL_JPG_TO_PDF),
    PNG_TO_PDF(Phase1ToolCatalog.TOOL_PNG_TO_PDF),
    PDF_TO_JPG(Phase1ToolCatalog.TOOL_PDF_TO_JPG),
    PDF_TO_PNG(Phase1ToolCatalog.TOOL_PDF_TO_PNG),
    PDF_TO_TXT(Phase1ToolCatalog.TOOL_PDF_TO_TXT),
    TXT_TO_PDF(Phase1ToolCatalog.TOOL_TXT_TO_PDF),
    HTML_TO_PDF(Phase1ToolCatalog.TOOL_HTML_TO_PDF);

    val isConversionTool: Boolean
        get() = when (this) {
            JPG_TO_PDF, PNG_TO_PDF, PDF_TO_JPG, PDF_TO_PNG, PDF_TO_TXT, TXT_TO_PDF, HTML_TO_PDF -> true
            else -> false
        }

    companion object {
        fun fromToolId(toolId: String): PdfOperationType? =
            entries.firstOrNull { it.toolId == toolId }
    }
}

/** 1-based inclusive page range for user-facing split & extract controls. */
data class PageRange(
    val startPage: Int,
    val endPage: Int
) {
    val pageCount: Int get() = (endPage - startPage + 1).coerceAtLeast(0)
    fun toZeroBasedIndices(): List<Int> = (startPage..endPage).map { it - 1 }
}

sealed interface SplitMode {
    data object IndividualPages : SplitMode

    data class CustomRanges(
        val ranges: List<PageRange>,
        val allowOverlapping: Boolean = false
    ) : SplitMode

    /** Splits after each 1-based page number (e.g., [2, 4] on a 6-page PDF -> 1-2, 3-4, 5-6). */
    data class AtPositions(
        val splitAfterOneBasedPages: Set<Int>
    ) : SplitMode
}

enum class RotationAngle(val degrees: Int, val label: String) {
    DEG_90(90, "90° CW"),
    DEG_180(180, "180°"),
    DEG_270(270, "270° (90° CCW)")
}

data class OrganizePageAction(
    val sourcePageIndex: Int,
    val additionalRotationDegrees: Int = 0
) {
    val normalizedRotationDelta: Int
        get() = ((additionalRotationDegrees % 360) + 360) % 360
}

enum class CompressionLevel(
    val id: String,
    val displayName: String,
    val description: String,
    val maxImageDimensionPx: Int,
    val jpegQuality: Float
) {
    RECOMMENDED(
        id = "recommended",
        displayName = "Recommended",
        description = "Balanced image optimization while preserving crisp text and vectors.",
        maxImageDimensionPx = 1800,
        jpegQuality = 0.80f
    ),
    STRONG(
        id = "strong",
        displayName = "Strong",
        description = "Moderate image downscaling and tighter JPEG compression for smaller files.",
        maxImageDimensionPx = 1300,
        jpegQuality = 0.65f
    ),
    MAXIMUM(
        id = "maximum",
        displayName = "Maximum",
        description = "Aggressive image compaction for scanned or image-heavy documents.",
        maxImageDimensionPx = 950,
        jpegQuality = 0.48f
    );

    companion object {
        fun fromId(id: String?): CompressionLevel =
            entries.firstOrNull { it.id.equals(id, ignoreCase = true) } ?: RECOMMENDED
    }
}

sealed interface PdfOperationSpec {
    val outputBaseName: String

    data class MergeSpec(
        val orderedInputUris: List<String>,
        override val outputBaseName: String = "merged_document"
    ) : PdfOperationSpec

    data class SplitSpec(
        val mode: SplitMode,
        override val outputBaseName: String = "split_document"
    ) : PdfOperationSpec

    data class RemovePagesSpec(
        val zeroBasedPagesToRemove: Set<Int>,
        override val outputBaseName: String = "trimmed_document"
    ) : PdfOperationSpec

    data class ExtractPagesSpec(
        val zeroBasedOrderedPages: List<Int>,
        override val outputBaseName: String = "extracted_pages"
    ) : PdfOperationSpec

    data class OrganizePagesSpec(
        val finalPages: List<OrganizePageAction>,
        override val outputBaseName: String = "organized_document"
    ) : PdfOperationSpec

    data class RotatePdfSpec(
        val angle: RotationAngle,
        /** Null or empty when [applyToAllPages] is true; otherwise 0-based page indices to rotate. */
        val targetZeroBasedPages: Set<Int> = emptySet(),
        val applyToAllPages: Boolean = true,
        override val outputBaseName: String = "rotated_document"
    ) : PdfOperationSpec

    data class CompressPdfSpec(
        val level: CompressionLevel = CompressionLevel.RECOMMENDED,
        override val outputBaseName: String = "compressed_document"
    ) : PdfOperationSpec

    data class OcrPdfSpec(
        val languageMode: OcrLanguageMode = OcrLanguageMode.AUTO_DETECT,
        val manualLanguageCodes: List<String> = emptyList(),
        val forceReOcrEmbeddedPages: Boolean = false,
        val targetDpi: Int = 220,
        override val outputBaseName: String = "ocr_searchable"
    ) : PdfOperationSpec
}

sealed interface PageRangeParseResult {
    data class Parsed(val ranges: List<PageRange>) : PageRangeParseResult
    data class Invalid(val message: String) : PageRangeParseResult
}

object PageRangeParser {
    /**
     * Parses comma-separated 1-based page tokens such as `"1-3, 5, 7-9"`.
     */
    fun parse(
        expression: String,
        totalPages: Int,
        allowOverlapping: Boolean = false
    ): PageRangeParseResult {
        if (totalPages <= 0) {
            return PageRangeParseResult.Invalid("Document contains no readable pages.")
        }
        val cleaned = expression.trim()
        if (cleaned.isEmpty()) {
            return PageRangeParseResult.Invalid("Enter at least one page or range (e.g., 1-3, 5).")
        }

        val tokens = cleaned.split(",").map { it.trim() }
        if (tokens.any { it.isEmpty() }) {
            return PageRangeParseResult.Invalid("Remove empty entries between commas.")
        }

        val parsed = mutableListOf<PageRange>()
        val seenPages = mutableSetOf<Int>()

        for (token in tokens) {
            val range = if ('-' in token) {
                val parts = token.split("-")
                if (parts.size != 2) {
                    return PageRangeParseResult.Invalid("Invalid range syntax: '$token'.")
                }
                val start = parts[0].trim().toIntOrNull()
                    ?: return PageRangeParseResult.Invalid("Invalid start page in '$token'.")
                val end = parts[1].trim().toIntOrNull()
                    ?: return PageRangeParseResult.Invalid("Invalid end page in '$token'.")
                if (start > end) {
                    return PageRangeParseResult.Invalid("Range '$token' starts after its end page.")
                }
                PageRange(start, end)
            } else {
                val single = token.toIntOrNull()
                    ?: return PageRangeParseResult.Invalid("Invalid page number: '$token'.")
                PageRange(single, single)
            }

            if (range.startPage < 1 || range.endPage > totalPages) {
                return PageRangeParseResult.Invalid(
                    "Page range ${range.startPage}-${range.endPage} is outside 1..$totalPages."
                )
            }

            if (!allowOverlapping) {
                for (p in range.startPage..range.endPage) {
                    if (!seenPages.add(p)) {
                        return PageRangeParseResult.Invalid(
                            "Page $p appears in overlapping ranges. Enable overlapping or adjust ranges."
                        )
                    }
                }
            }
            parsed.add(range)
        }

        return PageRangeParseResult.Parsed(parsed)
    }

    /** Parses non-contiguous page selections into an ordered list of 0-based page indices. */
    fun parseOrderedZeroBasedPages(
        expression: String,
        totalPages: Int,
        allowDuplicates: Boolean = false
    ): Result<List<Int>> {
        val parseResult = parse(expression, totalPages, allowOverlapping = allowDuplicates)
        return when (parseResult) {
            is PageRangeParseResult.Invalid -> Result.failure(IllegalArgumentException(parseResult.message))
            is PageRangeParseResult.Parsed -> Result.success(parseResult.ranges.flatMap { it.toZeroBasedIndices() })
        }
    }
}

data class PlannedSplitPart(
    val partNumber: Int,
    val label: String,
    val zeroBasedPageIndices: List<Int>
)

sealed interface SplitPlanResult {
    data class Planned(val parts: List<PlannedSplitPart>) : SplitPlanResult
    data class Invalid(val error: ProcessingError) : SplitPlanResult
}

/**
 * Computes the exact output files a Split PDF request will generate.
 * Shared by both UI preview and the PDF processing engine so counts never diverge.
 */
object SplitOutputPlanner {
    fun plan(mode: SplitMode, totalPages: Int): SplitPlanResult {
        if (totalPages <= 0) {
            return SplitPlanResult.Invalid(
                ProcessingError.InvalidPdf("Document has no pages to split.")
            )
        }

        return when (mode) {
            SplitMode.IndividualPages -> {
                val parts = (0 until totalPages).map { idx ->
                    PlannedSplitPart(
                        partNumber = idx + 1,
                        label = "page_${idx + 1}",
                        zeroBasedPageIndices = listOf(idx)
                    )
                }
                SplitPlanResult.Planned(parts)
            }

            is SplitMode.CustomRanges -> {
                if (mode.ranges.isEmpty()) {
                    return SplitPlanResult.Invalid(
                        ProcessingError.EmptySelection("Define at least one page range to split.")
                    )
                }
                val seen = mutableSetOf<Int>()
                for (range in mode.ranges) {
                    if (range.startPage < 1 || range.endPage > totalPages || range.startPage > range.endPage) {
                        return SplitPlanResult.Invalid(
                            ProcessingError.InvalidPageRange(
                                "Range ${range.startPage}-${range.endPage} is invalid for a $totalPages-page PDF."
                            )
                        )
                    }
                    if (!mode.allowOverlapping) {
                        for (p in range.startPage..range.endPage) {
                            if (!seen.add(p)) {
                                return SplitPlanResult.Invalid(
                                    ProcessingError.InvalidPageRange(
                                        "Overlapping page $p is not permitted in non-overlapping split mode."
                                    )
                                )
                            }
                        }
                    }
                }
                val parts = mode.ranges.mapIndexed { idx, range ->
                    val label = if (range.startPage == range.endPage) {
                        "p${range.startPage}"
                    } else {
                        "p${range.startPage}-${range.endPage}"
                    }
                    PlannedSplitPart(
                        partNumber = idx + 1,
                        label = label,
                        zeroBasedPageIndices = range.toZeroBasedIndices()
                    )
                }
                SplitPlanResult.Planned(parts)
            }

            is SplitMode.AtPositions -> {
                if (totalPages < 2) {
                    return SplitPlanResult.Invalid(
                        ProcessingError.InvalidPageRange("A single-page PDF cannot be split at page boundaries.")
                    )
                }
                val validPositions = mode.splitAfterOneBasedPages.sorted()
                if (validPositions.isEmpty()) {
                    return SplitPlanResult.Invalid(
                        ProcessingError.EmptySelection("Select at least one split point between pages.")
                    )
                }
                val outOfRange = validPositions.firstOrNull { it < 1 || it >= totalPages }
                if (outOfRange != null) {
                    return SplitPlanResult.Invalid(
                        ProcessingError.InvalidPageRange(
                            "Split point after page $outOfRange is outside valid boundaries (1..${totalPages - 1})."
                        )
                    )
                }
                val parts = mutableListOf<PlannedSplitPart>()
                var startZeroBased = 0
                var partNum = 1
                for (splitAfterOneBased in validPositions) {
                    val endZeroBased = splitAfterOneBased - 1
                    val indices = (startZeroBased..endZeroBased).toList()
                    parts.add(
                        PlannedSplitPart(
                            partNumber = partNum++,
                            label = "part_${partNum - 1}_p${startZeroBased + 1}-${endZeroBased + 1}",
                            zeroBasedPageIndices = indices
                        )
                    )
                    startZeroBased = endZeroBased + 1
                }
                if (startZeroBased < totalPages) {
                    val indices = (startZeroBased until totalPages).toList()
                    parts.add(
                        PlannedSplitPart(
                            partNumber = partNum,
                            label = "part_${partNum}_p${startZeroBased + 1}-$totalPages",
                            zeroBasedPageIndices = indices
                        )
                    )
                }
                SplitPlanResult.Planned(parts)
            }
        }
    }
}

object OperationSpecValidator {
    fun validateForSourcePageCount(spec: PdfOperationSpec, sourcePageCount: Int): ProcessingError? {
        val doesNotRequirePdfPages = spec is PdfOperationSpec.MergeSpec ||
            spec is ImageToPdfSpec ||
            spec is TxtToPdfSpec ||
            spec is HtmlToPdfSpec
        if (sourcePageCount <= 0 && !doesNotRequirePdfPages) {
            return ProcessingError.InvalidPdf("Document has zero readable pages.")
        }
        return when (spec) {
            is ImageToPdfSpec,
            is PdfToImageSpec,
            is PdfToTxtSpec,
            is TxtToPdfSpec,
            is HtmlToPdfSpec -> ConversionSpecValidator.validate(spec, sourcePageCount)

            is PdfOperationSpec.MergeSpec -> {
                if (spec.orderedInputUris.size < 2) {
                    ProcessingError.EmptySelection("Select at least two PDF documents to merge.")
                } else null
            }

            is PdfOperationSpec.SplitSpec -> {
                when (val plan = SplitOutputPlanner.plan(spec.mode, sourcePageCount)) {
                    is SplitPlanResult.Invalid -> plan.error
                    is SplitPlanResult.Planned -> null
                }
            }

            is PdfOperationSpec.RemovePagesSpec -> {
                if (spec.zeroBasedPagesToRemove.isEmpty()) {
                    ProcessingError.EmptySelection("Select at least one page to remove.")
                } else if (spec.zeroBasedPagesToRemove.any { it < 0 || it >= sourcePageCount }) {
                    ProcessingError.InvalidPageRange("One or more selected pages are outside 1..$sourcePageCount.")
                } else if (spec.zeroBasedPagesToRemove.size >= sourcePageCount) {
                    ProcessingError.InvalidPageRange("Cannot remove all pages — at least 1 page must remain.")
                } else null
            }

            is PdfOperationSpec.ExtractPagesSpec -> {
                if (spec.zeroBasedOrderedPages.isEmpty()) {
                    ProcessingError.EmptySelection("Select at least one page to extract.")
                } else if (spec.zeroBasedOrderedPages.any { it < 0 || it >= sourcePageCount }) {
                    ProcessingError.InvalidPageRange("One or more selected pages are outside 1..$sourcePageCount.")
                } else null
            }

            is PdfOperationSpec.OrganizePagesSpec -> {
                if (spec.finalPages.isEmpty()) {
                    ProcessingError.EmptySelection("An organized document must retain at least 1 page.")
                } else if (spec.finalPages.any { it.sourcePageIndex < 0 || it.sourcePageIndex >= sourcePageCount }) {
                    ProcessingError.InvalidPageRange("Organized page list references an out-of-bounds page.")
                } else null
            }

            is PdfOperationSpec.RotatePdfSpec -> {
                if (!spec.applyToAllPages && spec.targetZeroBasedPages.isEmpty()) {
                    ProcessingError.EmptySelection("Select at least one page to rotate or choose All Pages.")
                } else if (!spec.applyToAllPages && spec.targetZeroBasedPages.any { it < 0 || it >= sourcePageCount }) {
                    ProcessingError.InvalidPageRange("Selected rotation pages are outside 1..$sourcePageCount.")
                } else null
            }

            is PdfOperationSpec.CompressPdfSpec -> null

            is PdfOperationSpec.OcrPdfSpec -> {
                if (spec.languageMode == OcrLanguageMode.MANUAL) {
                    val resolved = OcrLanguageCatalog.resolveRecognitionModels(spec.manualLanguageCodes)
                    if (resolved.isEmpty()) {
                        return ProcessingError.EmptySelection("Choose at least one OCR language before running recognition.")
                    }
                }
                if (spec.targetDpi !in 120..360) {
                    ProcessingError.ValidationFailed("OCR render DPI must be between 120 and 360.")
                } else null
            }
        }
    }
}
