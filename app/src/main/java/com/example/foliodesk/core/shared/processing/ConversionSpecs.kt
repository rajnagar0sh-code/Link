package com.example.foliodesk.core.shared.processing

import com.example.foliodesk.core.shared.ocr.OcrLanguageCatalog
import com.example.foliodesk.core.shared.ocr.OcrLanguageMode
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Pure Kotlin conversion specifications, layout math, and validation for Phase 3
 * offline file conversion tools. Contains zero Android imports for KMP portability.
 */
enum class ConversionPageSize(
    val displayLabel: String,
    val widthPts: Float?,
    val heightPts: Float?
) {
    A4("A4", 595.28f, 841.89f),
    LETTER("Letter", 612f, 792f),
    ORIGINAL_IMAGE("Original Image", null, null),
    FIT_TO_IMAGE("Fit to Image", null, null)
}

enum class ConversionOrientation(val displayLabel: String) {
    AUTO("Auto"),
    PORTRAIT("Portrait"),
    LANDSCAPE("Landscape")
}

enum class ConversionMarginPreset(val displayLabel: String, val marginPts: Float) {
    NONE("None", 0f),
    SMALL("Small", 24f),
    NORMAL("Normal", 48f),
    LARGE("Large", 72f)
}

enum class ImagePlacementMode(val displayLabel: String) {
    FIT_INSIDE("Fit Inside"),
    FILL_CROP("Fill / Crop"),
    PRESERVE_ASPECT("Preserve Aspect")
}

enum class ImagePdfCompressionPreset(
    val displayLabel: String,
    val jpegQuality: Int?,
    val maxPixelEdge: Int
) {
    ORIGINAL_QUALITY("Original Quality", null, 4096),
    HIGH("High", 90, 2800),
    BALANCED("Balanced", 78, 2000)
}

data class ImageConversionItem(
    val itemId: String,
    val uriReference: String,
    val fileName: String,
    val extraRotationDegrees: Int = 0
) {
    val normalizedExtraRotation: Int
        get() = ((extraRotationDegrees % 360) + 360) % 360
}

enum class PdfToImageSelectionMode(val displayLabel: String) {
    ALL_PAGES("All Pages"),
    CURRENT_PAGE("Current Page"),
    CUSTOM_RANGE("Custom Range"),
    INDIVIDUAL_PAGES("Individual Pages")
}

enum class JpegExportQuality(val displayLabel: String, val qualityPercent: Int) {
    HIGH("High (92%)", 92),
    BALANCED("Balanced (82%)", 82),
    SMALLER_FILE("Smaller File (68%)", 68)
}

enum class TextAlignmentOption(val displayLabel: String) {
    LEFT("Left"),
    CENTER("Center"),
    RIGHT("Right")
}

data class ImageToPdfSpec(
    val orderedItems: List<ImageConversionItem>,
    val sourceFormatFilter: ArtifactFormat? = null,
    val pageSize: ConversionPageSize = ConversionPageSize.A4,
    val orientation: ConversionOrientation = ConversionOrientation.AUTO,
    val margins: ConversionMarginPreset = ConversionMarginPreset.SMALL,
    val placement: ImagePlacementMode = ImagePlacementMode.FIT_INSIDE,
    val compression: ImagePdfCompressionPreset = ImagePdfCompressionPreset.HIGH,
    override val outputBaseName: String = "images_to_pdf"
) : PdfOperationSpec

data class PdfToImageSpec(
    val outputFormat: ArtifactFormat = ArtifactFormat.JPG,
    val selectionMode: PdfToImageSelectionMode = PdfToImageSelectionMode.ALL_PAGES,
    val currentZeroBasedPage: Int = 0,
    val customRangeExpression: String = "",
    val selectedZeroBasedPages: Set<Int> = emptySet(),
    val dpi: Int = 150,
    val jpegQuality: JpegExportQuality = JpegExportQuality.BALANCED,
    override val outputBaseName: String = "document"
) : PdfOperationSpec

data class PdfToTxtSpec(
    val includePageSeparators: Boolean = true,
    val enableOcrForScannedPages: Boolean = true,
    val ocrLanguageMode: OcrLanguageMode = OcrLanguageMode.AUTO_DETECT,
    val manualLanguageCodes: List<String> = emptyList(),
    val targetDpi: Int = 220,
    override val outputBaseName: String = "extracted_text"
) : PdfOperationSpec

data class TxtToPdfSpec(
    val inlineText: String? = null,
    val pageSize: ConversionPageSize = ConversionPageSize.A4,
    val orientation: ConversionOrientation = ConversionOrientation.PORTRAIT,
    val margins: ConversionMarginPreset = ConversionMarginPreset.NORMAL,
    val fontSizePt: Float = 11.5f,
    val lineSpacingMultiplier: Float = 1.35f,
    val textAlignment: TextAlignmentOption = TextAlignmentOption.LEFT,
    val includePageNumbers: Boolean = true,
    override val outputBaseName: String = "text_document"
) : PdfOperationSpec

data class HtmlToPdfSpec(
    val inlineHtml: String? = null,
    val pageSize: ConversionPageSize = ConversionPageSize.A4,
    val orientation: ConversionOrientation = ConversionOrientation.PORTRAIT,
    val margins: ConversionMarginPreset = ConversionMarginPreset.NORMAL,
    val includeBackgroundGraphics: Boolean = true,
    val allowSafeLocalResources: Boolean = true,
    override val outputBaseName: String = "html_document"
) : PdfOperationSpec

data class PageBoxPts(
    val widthPts: Float,
    val heightPts: Float
)

data class ImagePlacementBox(
    val drawX: Float,
    val drawY: Float,
    val drawWidth: Float,
    val drawHeight: Float,
    val requiresCenterCrop: Boolean,
    val cropWidthFraction: Float = 1f,
    val cropHeightFraction: Float = 1f
)

data class EffectiveRenderDimensions(
    val widthPx: Int,
    val heightPx: Int,
    val effectiveDpi: Int,
    val wasClampedForMemory: Boolean
)

/**
 * Pure-Kotlin geometry and resource-budget math shared across conversion UI and engines.
 */
object ConversionLayoutMath {
    const val MIN_DPI = 72
    const val MAX_DPI = 300
    const val STANDARD_DPI_PRESETS_MIN = 96
    const val MAX_SAFE_EXPORT_PIXELS = 12_000_000L // ~48 MB ARGB_8888 max single-page bitmap
    const val MAX_SAFE_EXPORT_EDGE_PX = 4096
    const val LARGE_EXPORT_PAGE_WARNING_THRESHOLD = 20

    val DPI_PRESETS = listOf(96, 150, 200, 300)

    fun resolveDocumentPageBox(
        pageSize: ConversionPageSize,
        orientation: ConversionOrientation
    ): PageBoxPts {
        val baseW = pageSize.widthPts ?: ConversionPageSize.A4.widthPts!!
        val baseH = pageSize.heightPts ?: ConversionPageSize.A4.heightPts!!
        return when (orientation) {
            ConversionOrientation.LANDSCAPE -> PageBoxPts(max(baseW, baseH), min(baseW, baseH))
            ConversionOrientation.PORTRAIT, ConversionOrientation.AUTO -> PageBoxPts(min(baseW, baseH), max(baseW, baseH))
        }
    }

    fun resolveImagePageBox(
        imageWidthPx: Int,
        imageHeightPx: Int,
        pageSize: ConversionPageSize,
        orientation: ConversionOrientation,
        margins: ConversionMarginPreset
    ): PageBoxPts {
        val safeW = imageWidthPx.coerceAtLeast(1).toFloat()
        val safeH = imageHeightPx.coerceAtLeast(1).toFloat()
        val margin = margins.marginPts

        if (pageSize == ConversionPageSize.ORIGINAL_IMAGE || pageSize == ConversionPageSize.FIT_TO_IMAGE) {
            // Convert pixels at 96 DPI -> 72 PDF points (scale 0.75), bounded within PDF spec sensible range
            val rawW = (safeW * 72f / 96f).coerceIn(72f, 2400f)
            val rawH = rawW * (safeH / safeW)
            val maxDim = max(rawW, rawH)
            val scaleDown = if (maxDim > 2400f) 2400f / maxDim else 1f
            val contentW = (rawW * scaleDown).coerceAtLeast(72f)
            val contentH = (rawH * scaleDown).coerceAtLeast(72f)
            val pad = if (pageSize == ConversionPageSize.FIT_TO_IMAGE) margin * 2f else 0f
            return PageBoxPts(widthPts = contentW + pad, heightPts = contentH + pad)
        }

        val baseW = pageSize.widthPts ?: ConversionPageSize.A4.widthPts!!
        val baseH = pageSize.heightPts ?: ConversionPageSize.A4.heightPts!!
        val useLandscape = when (orientation) {
            ConversionOrientation.LANDSCAPE -> true
            ConversionOrientation.PORTRAIT -> false
            ConversionOrientation.AUTO -> safeW > safeH
        }
        return if (useLandscape) {
            PageBoxPts(max(baseW, baseH), min(baseW, baseH))
        } else {
            PageBoxPts(min(baseW, baseH), max(baseW, baseH))
        }
    }

    /**
     * Computes exact aspect-ratio-preserving placement inside a PDF page (origin bottom-left).
     * Never stretches an image non-uniformly.
     */
    fun computeImagePlacement(
        imageWidthPx: Int,
        imageHeightPx: Int,
        pageBox: PageBoxPts,
        margins: ConversionMarginPreset,
        placement: ImagePlacementMode
    ): ImagePlacementBox {
        val margin = margins.marginPts.coerceAtMost(min(pageBox.widthPts, pageBox.heightPts) * 0.25f)
        val availW = (pageBox.widthPts - margin * 2f).coerceAtLeast(1f)
        val availH = (pageBox.heightPts - margin * 2f).coerceAtLeast(1f)
        val imgAspect = imageWidthPx.coerceAtLeast(1).toFloat() / imageHeightPx.coerceAtLeast(1).toFloat()
        val boxAspect = availW / availH

        return when (placement) {
            ImagePlacementMode.FIT_INSIDE, ImagePlacementMode.PRESERVE_ASPECT -> {
                val drawW: Float
                val drawH: Float
                if (imgAspect >= boxAspect) {
                    drawW = availW
                    drawH = availW / imgAspect
                } else {
                    drawH = availH
                    drawW = availH * imgAspect
                }
                val x = margin + (availW - drawW) / 2f
                val y = margin + (availH - drawH) / 2f
                ImagePlacementBox(
                    drawX = x,
                    drawY = y,
                    drawWidth = drawW,
                    drawHeight = drawH,
                    requiresCenterCrop = false
                )
            }

            ImagePlacementMode.FILL_CROP -> {
                // Center-crop the source bitmap to match target boxAspect so zero distortion occurs.
                val cropWFrac: Float
                val cropHFrac: Float
                if (imgAspect > boxAspect) {
                    cropWFrac = (boxAspect / imgAspect).coerceIn(0.05f, 1f)
                    cropHFrac = 1f
                } else {
                    cropWFrac = 1f
                    cropHFrac = (imgAspect / boxAspect).coerceIn(0.05f, 1f)
                }
                ImagePlacementBox(
                    drawX = margin,
                    drawY = margin,
                    drawWidth = availW,
                    drawHeight = availH,
                    requiresCenterCrop = cropWFrac < 0.999f || cropHFrac < 0.999f,
                    cropWidthFraction = cropWFrac,
                    cropHeightFraction = cropHFrac
                )
            }
        }
    }

    /**
     * Resolves safe bitmap export dimensions from PDF page points and target DPI,
     * clamping smoothly if memory budget would be exceeded.
     */
    fun resolveSafeRenderDimensions(
        pageWidthPts: Float,
        pageHeightPts: Float,
        requestedDpi: Int,
        maxPixels: Long = MAX_SAFE_EXPORT_PIXELS,
        maxEdgePx: Int = MAX_SAFE_EXPORT_EDGE_PX
    ): EffectiveRenderDimensions {
        val clampedDpi = requestedDpi.coerceIn(MIN_DPI, MAX_DPI)
        val safeW = pageWidthPts.coerceAtLeast(1f)
        val safeH = pageHeightPts.coerceAtLeast(1f)
        var scale = clampedDpi / 72.0
        var w = (safeW * scale).roundToInt().coerceAtLeast(1)
        var h = (safeH * scale).roundToInt().coerceAtLeast(1)
        var clamped = false

        val maxSide = max(w, h)
        if (maxSide > maxEdgePx) {
            val edgeFactor = maxEdgePx.toDouble() / maxSide.toDouble()
            scale *= edgeFactor
            w = (safeW * scale).roundToInt().coerceAtLeast(1)
            h = (safeH * scale).roundToInt().coerceAtLeast(1)
            clamped = true
        }

        val pixels = w.toLong() * h.toLong()
        if (pixels > maxPixels) {
            val areaFactor = sqrt(maxPixels.toDouble() / pixels.toDouble())
            scale *= areaFactor
            w = (safeW * scale).roundToInt().coerceAtLeast(1)
            h = (safeH * scale).roundToInt().coerceAtLeast(1)
            clamped = true
        }

        val effectiveDpi = (scale * 72.0).roundToInt().coerceAtLeast(36)
        return EffectiveRenderDimensions(
            widthPx = w,
            heightPx = h,
            effectiveDpi = effectiveDpi,
            wasClampedForMemory = clamped
        )
    }

    fun resolvePdfToImagePages(spec: PdfToImageSpec, totalPages: Int): Result<List<Int>> {
        if (totalPages <= 0) {
            return Result.failure(IllegalArgumentException("PDF has zero readable pages."))
        }
        return when (spec.selectionMode) {
            PdfToImageSelectionMode.ALL_PAGES -> Result.success((0 until totalPages).toList())
            PdfToImageSelectionMode.CURRENT_PAGE -> {
                if (spec.currentZeroBasedPage !in 0 until totalPages) {
                    Result.failure(IllegalArgumentException("Current page is outside 1..$totalPages."))
                } else {
                    Result.success(listOf(spec.currentZeroBasedPage))
                }
            }
            PdfToImageSelectionMode.CUSTOM_RANGE -> {
                PageRangeParser.parseOrderedZeroBasedPages(
                    expression = spec.customRangeExpression,
                    totalPages = totalPages,
                    allowDuplicates = false
                )
            }
            PdfToImageSelectionMode.INDIVIDUAL_PAGES -> {
                val sorted = spec.selectedZeroBasedPages.sorted()
                when {
                    sorted.isEmpty() -> Result.failure(IllegalArgumentException("Select at least one page to export."))
                    sorted.any { it !in 0 until totalPages } ->
                        Result.failure(IllegalArgumentException("Selected pages are outside 1..$totalPages."))
                    else -> Result.success(sorted)
                }
            }
        }
    }

    fun shouldWarnLargeImageExport(selectedPageCount: Int, dpi: Int): Boolean =
        selectedPageCount >= LARGE_EXPORT_PAGE_WARNING_THRESHOLD || (selectedPageCount >= 10 && dpi >= 250)
}

object ConversionSpecValidator {
    fun validate(spec: PdfOperationSpec, sourcePageCount: Int): ProcessingError? {
        return when (spec) {
            is ImageToPdfSpec -> {
                if (spec.orderedItems.isEmpty()) {
                    ProcessingError.EmptySelection("Select at least one image to convert to PDF.")
                } else null
            }

            is PdfToImageSpec -> {
                if (spec.outputFormat != ArtifactFormat.JPG && spec.outputFormat != ArtifactFormat.PNG) {
                    return ProcessingError.ValidationFailed("Unsupported image export format.")
                }
                if (spec.dpi !in ConversionLayoutMath.MIN_DPI..ConversionLayoutMath.MAX_DPI) {
                    return ProcessingError.ValidationFailed(
                        "Export DPI must be between ${ConversionLayoutMath.MIN_DPI} and ${ConversionLayoutMath.MAX_DPI}."
                    )
                }
                if (sourcePageCount <= 0) {
                    return ProcessingError.InvalidPdf("Document has zero readable pages.")
                }
                val pagesResult = ConversionLayoutMath.resolvePdfToImagePages(spec, sourcePageCount)
                if (pagesResult.isFailure) {
                    ProcessingError.InvalidPageRange(
                        pagesResult.exceptionOrNull()?.message ?: "Invalid page selection."
                    )
                } else null
            }

            is PdfToTxtSpec -> {
                if (sourcePageCount <= 0) {
                    return ProcessingError.InvalidPdf("Document has zero readable pages.")
                }
                if (spec.enableOcrForScannedPages && spec.ocrLanguageMode == OcrLanguageMode.MANUAL) {
                    val resolved = OcrLanguageCatalog.resolveRecognitionModels(spec.manualLanguageCodes)
                    if (resolved.isEmpty()) {
                        return ProcessingError.EmptySelection("Choose at least one OCR language for scanned pages.")
                    }
                }
                if (spec.targetDpi !in 120..360) {
                    ProcessingError.ValidationFailed("OCR render DPI must be between 120 and 360.")
                } else null
            }

            is TxtToPdfSpec -> {
                if (spec.pageSize != ConversionPageSize.A4 && spec.pageSize != ConversionPageSize.LETTER) {
                    return ProcessingError.ValidationFailed("TXT to PDF supports A4 and Letter page sizes.")
                }
                if (spec.orientation == ConversionOrientation.AUTO) {
                    return ProcessingError.ValidationFailed("Choose Portrait or Landscape orientation.")
                }
                if (spec.fontSizePt !in 7f..32f) {
                    return ProcessingError.ValidationFailed("Font size must be between 7 pt and 32 pt.")
                }
                if (spec.lineSpacingMultiplier !in 1.0f..2.5f) {
                    return ProcessingError.ValidationFailed("Line spacing must be between 1.0x and 2.5x.")
                }
                null
            }

            is HtmlToPdfSpec -> {
                if (spec.pageSize != ConversionPageSize.A4 && spec.pageSize != ConversionPageSize.LETTER) {
                    return ProcessingError.ValidationFailed("HTML to PDF supports A4 and Letter page sizes.")
                }
                if (spec.orientation == ConversionOrientation.AUTO) {
                    return ProcessingError.ValidationFailed("Choose Portrait or Landscape orientation.")
                }
                null
            }

            else -> null
        }
    }
}
