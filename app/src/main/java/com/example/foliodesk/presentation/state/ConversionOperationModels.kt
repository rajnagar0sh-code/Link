package com.example.foliodesk.presentation.state

import com.example.foliodesk.core.shared.processing.ConversionMarginPreset
import com.example.foliodesk.core.shared.processing.ConversionOrientation
import com.example.foliodesk.core.shared.processing.ConversionPageSize
import com.example.foliodesk.core.shared.processing.ImagePdfCompressionPreset
import com.example.foliodesk.core.shared.processing.ImagePlacementMode
import com.example.foliodesk.core.shared.processing.JpegExportQuality
import com.example.foliodesk.core.shared.processing.PdfToImageSelectionMode
import com.example.foliodesk.core.shared.processing.ProcessingArtifact
import com.example.foliodesk.core.shared.processing.TextAlignmentOption
import com.example.foliodesk.core.shared.domain.model.DocumentItem

/**
 * UI state models for Phase 3 offline conversion controls and result packaging.
 */
data class SelectedImageEntry(
    val itemId: String,
    val uriReference: String,
    val fileName: String,
    val sizeBytes: Long,
    val widthPx: Int = 0,
    val heightPx: Int = 0,
    val extraRotationDegrees: Int = 0
)

data class ConversionUiState(
    // Image -> PDF
    val selectedImages: List<SelectedImageEntry> = emptyList(),
    val imagePageSize: ConversionPageSize = ConversionPageSize.A4,
    val imageOrientation: ConversionOrientation = ConversionOrientation.AUTO,
    val imageMargins: ConversionMarginPreset = ConversionMarginPreset.SMALL,
    val imagePlacement: ImagePlacementMode = ImagePlacementMode.FIT_INSIDE,
    val imageCompression: ImagePdfCompressionPreset = ImagePdfCompressionPreset.HIGH,
    // PDF -> Image
    val pdfToImageSelectionMode: PdfToImageSelectionMode = PdfToImageSelectionMode.ALL_PAGES,
    val pdfToImageCurrentPage: Int = 0,
    val pdfToImageCustomRange: String = "",
    val pdfToImageSelectedPages: Set<Int> = emptySet(),
    val pdfToImageDpi: Int = 150,
    val pdfToImageCustomDpiInput: String = "",
    val pdfToImageJpegQuality: JpegExportQuality = JpegExportQuality.BALANCED,
    val isCreatingZipBundle: Boolean = false,
    val zipBundleArtifact: ProcessingArtifact? = null,
    val zipBundleDocument: DocumentItem? = null,
    // PDF -> TXT
    val pdfToTxtIncludeSeparators: Boolean = true,
    val pdfToTxtEnableOcr: Boolean = true,
    // TXT -> PDF
    val txtInlineContent: String = "",
    val txtPageSize: ConversionPageSize = ConversionPageSize.A4,
    val txtOrientation: ConversionOrientation = ConversionOrientation.PORTRAIT,
    val txtMargins: ConversionMarginPreset = ConversionMarginPreset.NORMAL,
    val txtFontSizePt: Float = 11.5f,
    val txtLineSpacing: Float = 1.35f,
    val txtAlignment: TextAlignmentOption = TextAlignmentOption.LEFT,
    val txtIncludePageNumbers: Boolean = true,
    // HTML -> PDF
    val htmlInlineContent: String = "",
    val htmlPageSize: ConversionPageSize = ConversionPageSize.A4,
    val htmlOrientation: ConversionOrientation = ConversionOrientation.PORTRAIT,
    val htmlMargins: ConversionMarginPreset = ConversionMarginPreset.NORMAL,
    val htmlIncludeBackgrounds: Boolean = true,
    val htmlAllowSafeLocalResources: Boolean = true
)
