package com.example.foliodesk.platform.android.processing

import com.example.foliodesk.core.shared.processing.LocalProcessingProvider
import com.example.foliodesk.core.shared.processing.PdfOperation
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.example.foliodesk.platform.android.ocr.OcrPdfOperation

/**
 * Concrete Phase 2 / 3 local PDF & file conversion processing provider backed by
 * PDFBox-Android, Tesseract4Android, and the offline conversion engine.
 * Easily replaceable by a native PDFium or server-side engine implementing the same contracts.
 */
class PdfBoxLocalProcessingProvider(
    fileIo: PdfFileIo,
    logger: DiagnosticLogger,
    ocrOperation: OcrPdfOperation? = null,
    additionalOperations: List<PdfOperation> = emptyList()
) : LocalProcessingProvider {

    private val operations: Map<String, PdfOperation> = buildList {
        add(MergePdfOperation(fileIo, logger))
        add(SplitPdfOperation(fileIo, logger))
        add(RemovePagesOperation(fileIo, logger))
        add(ExtractPagesOperation(fileIo, logger))
        add(OrganizePdfOperation(fileIo, logger))
        add(RotatePdfOperation(fileIo, logger))
        add(CompressPdfOperation(fileIo, logger))
        if (ocrOperation != null) {
            add(ocrOperation)
        }
        addAll(additionalOperations)
    }.associateBy { it.toolId }

    override fun supports(toolId: String): Boolean = operations.containsKey(toolId)

    override fun getOperation(toolId: String): PdfOperation? = operations[toolId]
}
