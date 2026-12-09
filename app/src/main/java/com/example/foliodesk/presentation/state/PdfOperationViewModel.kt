package com.example.foliodesk.presentation.state

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.foliodesk.core.shared.domain.model.ActivityType
import com.example.foliodesk.core.shared.domain.model.DocumentItem
import com.example.foliodesk.core.shared.domain.model.DocumentMetadata
import com.example.foliodesk.core.shared.domain.model.DocumentSource
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.model.ToolDefinition
import com.example.foliodesk.core.shared.domain.model.WorkspaceActivity
import com.example.foliodesk.core.shared.ocr.OcrDocumentInspection
import com.example.foliodesk.core.shared.ocr.OcrLanguageCatalog
import com.example.foliodesk.core.shared.ocr.OcrLanguageMode
import com.example.foliodesk.core.shared.ocr.OcrModelDefinition
import com.example.foliodesk.core.shared.ocr.OcrModelDownloadResult
import com.example.foliodesk.core.shared.ocr.OcrModelInfo
import com.example.foliodesk.core.shared.ocr.OcrProviderDescriptor
import com.example.foliodesk.core.shared.ocr.UnavailableHandwritingOcrProvider
import com.example.foliodesk.core.shared.processing.ArtifactFormat
import com.example.foliodesk.core.shared.processing.CompressionLevel
import com.example.foliodesk.core.shared.processing.ConversionLayoutMath
import com.example.foliodesk.core.shared.processing.ConversionMarginPreset
import com.example.foliodesk.core.shared.processing.ConversionOrientation
import com.example.foliodesk.core.shared.processing.ConversionPageSize
import com.example.foliodesk.core.shared.processing.ExpectedOutputCheck
import com.example.foliodesk.core.shared.processing.HtmlToPdfSpec
import com.example.foliodesk.core.shared.processing.ImageConversionItem
import com.example.foliodesk.core.shared.processing.ImagePdfCompressionPreset
import com.example.foliodesk.core.shared.processing.ImagePlacementMode
import com.example.foliodesk.core.shared.processing.ImageToPdfSpec
import com.example.foliodesk.core.shared.processing.JpegExportQuality
import com.example.foliodesk.core.shared.processing.OperationSpecValidator
import com.example.foliodesk.core.shared.processing.OrganizePageAction
import com.example.foliodesk.core.shared.processing.OutputVerificationResult
import com.example.foliodesk.core.shared.processing.OutputVerificationSpec
import com.example.foliodesk.core.shared.processing.PageRangeParseResult
import com.example.foliodesk.core.shared.processing.PageRangeParser
import com.example.foliodesk.core.shared.processing.PdfOperationSpec
import com.example.foliodesk.core.shared.processing.PdfOperationType
import com.example.foliodesk.core.shared.processing.PdfToImageSelectionMode
import com.example.foliodesk.core.shared.processing.PdfToImageSpec
import com.example.foliodesk.core.shared.processing.PdfToTxtSpec
import com.example.foliodesk.core.shared.processing.ProcessingArtifact
import com.example.foliodesk.core.shared.processing.ProcessingError
import com.example.foliodesk.core.shared.processing.ProcessingProgress
import com.example.foliodesk.core.shared.processing.ProcessingRequest
import com.example.foliodesk.core.shared.processing.ProcessingResult
import com.example.foliodesk.core.shared.processing.ProcessingState
import com.example.foliodesk.core.shared.processing.ProducedArtifactCandidate
import com.example.foliodesk.core.shared.processing.RotationAngle
import com.example.foliodesk.core.shared.processing.SplitMode
import com.example.foliodesk.core.shared.processing.SplitOutputPlanner
import com.example.foliodesk.core.shared.processing.SplitPlanResult
import com.example.foliodesk.core.shared.processing.TextAlignmentOption
import com.example.foliodesk.core.shared.processing.TxtToPdfSpec
import com.example.foliodesk.di.WorkspaceContainer
import com.example.foliodesk.platform.android.DocumentImportResult
import com.example.foliodesk.platform.android.processing.InspectedPdfInfo
import com.example.foliodesk.platform.android.processing.PdfInspectionResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.nio.charset.StandardCharsets
import java.util.UUID

enum class SplitUiTab(val label: String) {
    INDIVIDUAL("Every Page"),
    RANGES("Custom Ranges"),
    POSITIONS("Split Points")
}

data class OrganizePageItem(
    val uid: String,
    val sourcePageIndex: Int,
    val baseRotationDegrees: Int,
    val addedRotationDegrees: Int = 0
) {
    val effectiveRotationDegrees: Int
        get() = ((baseRotationDegrees + addedRotationDegrees) % 360 + 360) % 360
}

sealed interface OperationExecutionPhase {
    data object Idle : OperationExecutionPhase
    data class Running(
        val jobId: String,
        val state: ProcessingState,
        val progress: ProcessingProgress
    ) : OperationExecutionPhase

    data class VerifiedSuccess(
        val result: ProcessingResult.Success,
        val indexedOutputDocs: List<DocumentItem>
    ) : OperationExecutionPhase

    data class Failed(
        val error: ProcessingError
    ) : OperationExecutionPhase
}

data class PdfOperationUiState(
    val tool: ToolDefinition?,
    val operationType: PdfOperationType?,
    val selectedDocuments: List<DocumentItem> = emptyList(),
    val docPageCountsByUri: Map<String, Int> = emptyMap(),
    val inspectedSource: InspectedPdfInfo? = null,
    val isInspecting: Boolean = false,
    val inspectionError: ProcessingError? = null,
    val thumbnails: Map<Int, Bitmap> = emptyMap(),
    // Split state
    val splitTab: SplitUiTab = SplitUiTab.INDIVIDUAL,
    val splitRangeInput: String = "",
    val splitAllowOverlapping: Boolean = false,
    val splitAfterOneBasedPages: Set<Int> = emptySet(),
    // Remove Pages state
    val pagesToRemove: Set<Int> = emptySet(),
    // Extract Pages state
    val extractRangeInput: String = "",
    val orderedPagesToExtract: List<Int> = emptyList(),
    // Organize PDF state
    val organizePages: List<OrganizePageItem> = emptyList(),
    // Rotate PDF state
    val rotationAngle: RotationAngle = RotationAngle.DEG_90,
    val rotateAllPages: Boolean = true,
    val pagesToRotate: Set<Int> = emptySet(),
    // Compress PDF state
    val compressionLevel: CompressionLevel = CompressionLevel.RECOMMENDED,
    // OCR PDF state (AUTO_DETECT by default)
    val ocrLanguageMode: OcrLanguageMode = OcrLanguageMode.AUTO_DETECT,
    val selectedManualLanguageCodes: List<String> = emptyList(),
    val forceReOcrEmbeddedPages: Boolean = false,
    val ocrModels: List<OcrModelInfo> = emptyList(),
    val ocrInspection: OcrDocumentInspection? = null,
    val pendingOcrModelConsent: ProcessingError.MissingOcrModels? = null,
    val isDownloadingConsentModels: Boolean = false,
    val ocrActionMessage: String? = null,
    val handwritingDescriptor: OcrProviderDescriptor = UnavailableHandwritingOcrProvider().descriptor,
    // Conversion state (Phase 3)
    val conversion: ConversionUiState = ConversionUiState(),
    // Execution & Export feedback
    val executionPhase: OperationExecutionPhase = OperationExecutionPhase.Idle,
    val exportMessage: String? = null
) {
    val isRunning: Boolean get() = executionPhase is OperationExecutionPhase.Running

    fun computeSplitPlan(): SplitPlanResult? {
        val total = inspectedSource?.pageCount ?: return null
        val mode = buildSplitMode(total) ?: return null
        return SplitOutputPlanner.plan(mode, total)
    }

    fun buildSplitMode(totalPages: Int): SplitMode? = when (splitTab) {
        SplitUiTab.INDIVIDUAL -> SplitMode.IndividualPages
        SplitUiTab.RANGES -> {
            when (val parsed = PageRangeParser.parse(splitRangeInput, totalPages, splitAllowOverlapping)) {
                is PageRangeParseResult.Parsed -> SplitMode.CustomRanges(parsed.ranges, splitAllowOverlapping)
                is PageRangeParseResult.Invalid -> null
            }
        }

        SplitUiTab.POSITIONS -> SplitMode.AtPositions(splitAfterOneBasedPages)
    }

    fun estimatedPdfToImageCount(): Int {
        val total = inspectedSource?.pageCount ?: return 0
        val spec = PdfToImageSpec(
            outputFormat = if (operationType == PdfOperationType.PDF_TO_PNG) ArtifactFormat.PNG else ArtifactFormat.JPG,
            selectionMode = conversion.pdfToImageSelectionMode,
            currentZeroBasedPage = conversion.pdfToImageCurrentPage,
            customRangeExpression = conversion.pdfToImageCustomRange,
            selectedZeroBasedPages = conversion.pdfToImageSelectedPages,
            dpi = conversion.pdfToImageDpi,
            jpegQuality = conversion.pdfToImageJpegQuality
        )
        return ConversionLayoutMath.resolvePdfToImagePages(spec, total).getOrNull()?.size ?: 0
    }

    fun currentValidationMessage(): String? {
        if (inspectionError != null) return inspectionError.userMessage
        val opType = operationType ?: return "Unsupported operation."
        when (opType) {
            PdfOperationType.MERGE_PDF -> {
                return if (selectedDocuments.size < 2) "Select at least 2 PDF documents to merge." else null
            }
            PdfOperationType.JPG_TO_PDF, PdfOperationType.PNG_TO_PDF -> {
                return if (conversion.selectedImages.isEmpty()) {
                    "Select at least one image to convert to PDF."
                } else null
            }
            PdfOperationType.TXT_TO_PDF -> {
                if (selectedDocuments.isEmpty() && conversion.txtInlineContent.isBlank()) {
                    return "Import a TXT file or enter text to convert to PDF."
                }
                return OperationSpecValidator.validateForSourcePageCount(
                    TxtToPdfSpec(
                        inlineText = if (selectedDocuments.isEmpty()) conversion.txtInlineContent else null,
                        pageSize = conversion.txtPageSize,
                        orientation = conversion.txtOrientation,
                        margins = conversion.txtMargins,
                        fontSizePt = conversion.txtFontSizePt,
                        lineSpacingMultiplier = conversion.txtLineSpacing,
                        textAlignment = conversion.txtAlignment,
                        includePageNumbers = conversion.txtIncludePageNumbers
                    ),
                    sourcePageCount = 1
                )?.userMessage
            }
            PdfOperationType.HTML_TO_PDF -> {
                if (selectedDocuments.isEmpty() && conversion.htmlInlineContent.isBlank()) {
                    return "Import an HTML file or paste HTML markup to convert to PDF."
                }
                return OperationSpecValidator.validateForSourcePageCount(
                    HtmlToPdfSpec(
                        inlineHtml = if (selectedDocuments.isEmpty()) conversion.htmlInlineContent else null,
                        pageSize = conversion.htmlPageSize,
                        orientation = conversion.htmlOrientation,
                        margins = conversion.htmlMargins,
                        includeBackgroundGraphics = conversion.htmlIncludeBackgrounds,
                        allowSafeLocalResources = conversion.htmlAllowSafeLocalResources
                    ),
                    sourcePageCount = 1
                )?.userMessage
            }
            else -> Unit
        }

        val source = inspectedSource ?: return "Select a valid PDF document to begin."
        val total = source.pageCount

        return when (opType) {
            PdfOperationType.SPLIT_PDF -> when (splitTab) {
                SplitUiTab.INDIVIDUAL -> null
                SplitUiTab.RANGES -> {
                    when (val parsed = PageRangeParser.parse(splitRangeInput, total, splitAllowOverlapping)) {
                        is PageRangeParseResult.Invalid -> parsed.message
                        is PageRangeParseResult.Parsed -> null
                    }
                }

                SplitUiTab.POSITIONS -> {
                    when (val plan = SplitOutputPlanner.plan(SplitMode.AtPositions(splitAfterOneBasedPages), total)) {
                        is SplitPlanResult.Invalid -> plan.error.userMessage
                        is SplitPlanResult.Planned -> null
                    }
                }
            }

            PdfOperationType.REMOVE_PAGES -> OperationSpecValidator.validateForSourcePageCount(
                PdfOperationSpec.RemovePagesSpec(pagesToRemove),
                total
            )?.userMessage

            PdfOperationType.EXTRACT_PAGES -> OperationSpecValidator.validateForSourcePageCount(
                PdfOperationSpec.ExtractPagesSpec(orderedPagesToExtract),
                total
            )?.userMessage

            PdfOperationType.ORGANIZE_PDF -> OperationSpecValidator.validateForSourcePageCount(
                PdfOperationSpec.OrganizePagesSpec(
                    organizePages.map { OrganizePageAction(it.sourcePageIndex, it.addedRotationDegrees) }
                ),
                total
            )?.userMessage

            PdfOperationType.ROTATE_PDF -> OperationSpecValidator.validateForSourcePageCount(
                PdfOperationSpec.RotatePdfSpec(rotationAngle, pagesToRotate, rotateAllPages),
                total
            )?.userMessage

            PdfOperationType.COMPRESS_PDF,
            PdfOperationType.MERGE_PDF,
            PdfOperationType.JPG_TO_PDF,
            PdfOperationType.PNG_TO_PDF,
            PdfOperationType.TXT_TO_PDF,
            PdfOperationType.HTML_TO_PDF -> null

            PdfOperationType.PDF_TO_JPG, PdfOperationType.PDF_TO_PNG -> {
                val fmt = if (opType == PdfOperationType.PDF_TO_PNG) ArtifactFormat.PNG else ArtifactFormat.JPG
                OperationSpecValidator.validateForSourcePageCount(
                    PdfToImageSpec(
                        outputFormat = fmt,
                        selectionMode = conversion.pdfToImageSelectionMode,
                        currentZeroBasedPage = conversion.pdfToImageCurrentPage,
                        customRangeExpression = conversion.pdfToImageCustomRange,
                        selectedZeroBasedPages = conversion.pdfToImageSelectedPages,
                        dpi = conversion.pdfToImageDpi,
                        jpegQuality = conversion.pdfToImageJpegQuality
                    ),
                    total
                )?.userMessage
            }

            PdfOperationType.PDF_TO_TXT -> OperationSpecValidator.validateForSourcePageCount(
                PdfToTxtSpec(
                    includePageSeparators = conversion.pdfToTxtIncludeSeparators,
                    enableOcrForScannedPages = conversion.pdfToTxtEnableOcr,
                    ocrLanguageMode = ocrLanguageMode,
                    manualLanguageCodes = selectedManualLanguageCodes
                ),
                total
            )?.userMessage

            PdfOperationType.OCR_PDF -> {
                if (ocrLanguageMode == OcrLanguageMode.MANUAL) {
                    val resolved = OcrLanguageCatalog.resolveRecognitionModels(selectedManualLanguageCodes)
                    if (resolved.isEmpty()) {
                        "Choose at least one language before starting OCR."
                    } else {
                        OperationSpecValidator.validateForSourcePageCount(
                            PdfOperationSpec.OcrPdfSpec(
                                languageMode = OcrLanguageMode.MANUAL,
                                manualLanguageCodes = selectedManualLanguageCodes,
                                forceReOcrEmbeddedPages = forceReOcrEmbeddedPages
                            ),
                            total
                        )?.userMessage
                    }
                } else {
                    OperationSpecValidator.validateForSourcePageCount(
                        PdfOperationSpec.OcrPdfSpec(
                            languageMode = OcrLanguageMode.AUTO_DETECT,
                            forceReOcrEmbeddedPages = forceReOcrEmbeddedPages
                        ),
                        total
                    )?.userMessage
                }
            }
        }
    }
}

class PdfOperationViewModel(
    private val container: WorkspaceContainer,
    private val toolId: String,
    initialDocumentId: String? = null,
    initialUriReference: String? = null
) : ViewModel() {

    private val thumbnailProvider = container.createThumbnailProvider()
    private val tool = container.toolRegistry.getById(toolId)
    private val operationType = PdfOperationType.fromToolId(toolId)

    private val _uiState = MutableStateFlow(
        PdfOperationUiState(
            tool = tool,
            operationType = operationType,
            handwritingDescriptor = container.handwritingOcrProvider.descriptor
        )
    )
    val uiState: StateFlow<PdfOperationUiState> = _uiState.asStateFlow()

    private var activeExecutionJob: Job? = null
    private var activeJobObserver: Job? = null
    private var pendingExportArtifact: ProcessingArtifact? = null

    init {
        if (operationType == PdfOperationType.OCR_PDF || operationType == PdfOperationType.PDF_TO_TXT) {
            viewModelScope.launch {
                container.ocrModelManager.refreshModelStates()
            }
            viewModelScope.launch {
                container.ocrModelManager.observeModels().collect { models ->
                    _uiState.update { it.copy(ocrModels = models) }
                }
            }
        }

        if (!initialUriReference.isNullOrBlank()) {
            viewModelScope.launch {
                val existing = initialDocumentId?.takeIf { it.isNotBlank() }?.let {
                    container.documentRepository.getById(it)
                } ?: container.documentRepository.getByUri(initialUriReference)

                val docToSelect = existing ?: DocumentItem(
                    id = UUID.nameUUIDFromBytes(initialUriReference.toByteArray()).toString(),
                    uriReference = initialUriReference,
                    metadata = DocumentMetadata(
                        fileName = Uri.parse(initialUriReference).lastPathSegment?.substringAfterLast('/')
                            ?.takeIf { it.isNotBlank() } ?: "Document.pdf",
                        sizeBytes = 0L,
                        mimeType = "application/pdf",
                        type = DocumentType.PDF,
                        lastModifiedEpochMs = System.currentTimeMillis()
                    ),
                    source = DocumentSource.LOCAL_SAF,
                    isFavorite = false,
                    lastOpenedEpochMs = System.currentTimeMillis(),
                    addedEpochMs = System.currentTimeMillis(),
                    hasPersistedAccess = true
                )
                selectExistingDocument(docToSelect)
            }
        }
    }

    fun onImportUrisFromPicker(
        uris: List<Uri>,
        source: DocumentSource = DocumentSource.LOCAL_SAF
    ) {
        if (uris.isEmpty()) return
        val requiresPdf = when (operationType) {
            PdfOperationType.JPG_TO_PDF,
            PdfOperationType.PNG_TO_PDF,
            PdfOperationType.TXT_TO_PDF,
            PdfOperationType.HTML_TO_PDF -> false
            else -> true
        }
        viewModelScope.launch {
            val imported = mutableListOf<DocumentItem>()
            var firstRejection: String? = null

            for (uri in uris) {
                when (
                    val res = container.documentAccessManager.inspectAndBuildDocument(
                        uri = uri,
                        source = source,
                        requireValidPdf = requiresPdf
                    )
                ) {
                    is DocumentImportResult.Imported -> {
                        container.documentRepository.upsertDocument(res.document)
                        imported.add(res.document)
                    }

                    is DocumentImportResult.Rejected -> {
                        if (firstRejection == null) firstRejection = res.reason
                    }
                }
            }

            if (imported.isEmpty() && firstRejection != null) {
                _uiState.update {
                    it.copy(
                        inspectionError = ProcessingError.ValidationFailed(firstRejection),
                        executionPhase = OperationExecutionPhase.Idle
                    )
                }
                return@launch
            }

            when (operationType) {
                PdfOperationType.MERGE_PDF -> addMergeDocuments(imported)
                PdfOperationType.JPG_TO_PDF, PdfOperationType.PNG_TO_PDF -> addImageDocuments(imported)
                PdfOperationType.TXT_TO_PDF, PdfOperationType.HTML_TO_PDF -> selectNonPdfSourceDocument(imported.first())
                else -> selectSingleDocument(imported.first())
            }
        }
    }

    fun selectExistingDocument(doc: DocumentItem) {
        when (operationType) {
            PdfOperationType.MERGE_PDF -> addMergeDocuments(listOf(doc))
            PdfOperationType.JPG_TO_PDF, PdfOperationType.PNG_TO_PDF -> addImageDocuments(listOf(doc))
            PdfOperationType.TXT_TO_PDF, PdfOperationType.HTML_TO_PDF -> selectNonPdfSourceDocument(doc)
            else -> selectSingleDocument(doc)
        }
    }

    private fun selectNonPdfSourceDocument(doc: DocumentItem) {
        _uiState.update {
            it.copy(
                selectedDocuments = listOf(doc),
                inspectedSource = null,
                isInspecting = false,
                inspectionError = null,
                executionPhase = OperationExecutionPhase.Idle
            )
        }
    }

    fun clearSelectedInputFile() {
        _uiState.update {
            it.copy(
                selectedDocuments = emptyList(),
                inspectionError = null,
                executionPhase = OperationExecutionPhase.Idle
            )
        }
    }

    private fun addImageDocuments(docs: List<DocumentItem>) {
        viewModelScope.launch {
            _uiState.update {
                it.copy(isInspecting = true, inspectionError = null, executionPhase = OperationExecutionPhase.Idle)
            }
            val currentImages = _uiState.value.conversion.selectedImages.toMutableList()
            val currentDocs = _uiState.value.selectedDocuments.toMutableList()
            var errorFound: ProcessingError? = null

            withContext(Dispatchers.IO) {
                val tmpDir = container.pdfFileIo.createWorkDirectory("img_meta_${System.nanoTime()}")
                try {
                    for (doc in docs) {
                        if (doc.metadata.type != DocumentType.IMAGE) {
                            errorFound = ProcessingError.ValidationFailed(
                                "'${doc.metadata.fileName}' is not a supported image (JPG, PNG, WebP)."
                            )
                            continue
                        }
                        val ext = doc.metadata.fileName.substringAfterLast('.', "jpg")
                        val local = container.pdfFileIo.resolveLocalFile(doc.uriReference)
                            ?: container.pdfFileIo.materializeInput(doc.uriReference, tmpDir, "img", ext).getOrNull()
                        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                        if (local != null) {
                            BitmapFactory.decodeFile(local.absolutePath, bounds)
                        }
                        currentImages.add(
                            SelectedImageEntry(
                                itemId = "img_${UUID.randomUUID().toString().take(8)}",
                                uriReference = doc.uriReference,
                                fileName = doc.metadata.fileName,
                                sizeBytes = doc.metadata.sizeBytes.takeIf { it > 0L } ?: (local?.length() ?: 0L),
                                widthPx = bounds.outWidth.coerceAtLeast(0),
                                heightPx = bounds.outHeight.coerceAtLeast(0)
                            )
                        )
                        if (currentDocs.none { it.uriReference == doc.uriReference }) {
                            currentDocs.add(doc)
                        }
                    }
                } finally {
                    container.pdfFileIo.deleteSafely(tmpDir)
                }
            }

            _uiState.update { state ->
                state.copy(
                    selectedDocuments = currentDocs,
                    isInspecting = false,
                    inspectionError = errorFound,
                    conversion = state.conversion.copy(selectedImages = currentImages)
                )
            }
        }
    }

    private fun addMergeDocuments(docs: List<DocumentItem>) {
        viewModelScope.launch {
            _uiState.update { it.copy(isInspecting = true, inspectionError = null, executionPhase = OperationExecutionPhase.Idle) }
            val currentList = _uiState.value.selectedDocuments.toMutableList()
            val pageCounts = _uiState.value.docPageCountsByUri.toMutableMap()
            var errorFound: ProcessingError? = null

            for (doc in docs) {
                when (val inspected = container.pdfFileIo.inspectPdf(doc.uriReference)) {
                    is PdfInspectionResult.Valid -> {
                        pageCounts[doc.uriReference] = inspected.info.pageCount
                        if (currentList.none { it.uriReference == doc.uriReference }) {
                            currentList.add(doc.copy(metadata = doc.metadata.copy(pageCount = inspected.info.pageCount)))
                        }
                    }

                    is PdfInspectionResult.Failed -> {
                        errorFound = ProcessingError.InvalidPdf(
                            "'${doc.metadata.fileName}': ${inspected.error.userMessage}"
                        )
                    }
                }
            }

            _uiState.update {
                it.copy(
                    selectedDocuments = currentList,
                    docPageCountsByUri = pageCounts,
                    isInspecting = false,
                    inspectionError = errorFound
                )
            }
        }
    }

    private fun selectSingleDocument(doc: DocumentItem) {
        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    selectedDocuments = listOf(doc),
                    inspectedSource = null,
                    isInspecting = true,
                    inspectionError = null,
                    thumbnails = emptyMap(),
                    pagesToRemove = emptySet(),
                    orderedPagesToExtract = emptyList(),
                    extractRangeInput = "",
                    splitRangeInput = "",
                    splitAfterOneBasedPages = emptySet(),
                    pagesToRotate = emptySet(),
                    organizePages = emptyList(),
                    ocrInspection = null,
                    pendingOcrModelConsent = null,
                    ocrActionMessage = null,
                    executionPhase = OperationExecutionPhase.Idle
                )
            }

            when (val inspection = container.pdfFileIo.inspectPdf(doc.uriReference)) {
                is PdfInspectionResult.Failed -> {
                    _uiState.update {
                        it.copy(
                            isInspecting = false,
                            inspectionError = inspection.error
                        )
                    }
                }

                is PdfInspectionResult.Valid -> {
                    val info = inspection.info
                    val updatedDoc = doc.copy(
                        metadata = doc.metadata.copy(
                            pageCount = info.pageCount,
                            sizeBytes = if (doc.metadata.sizeBytes > 0L) doc.metadata.sizeBytes else info.sizeBytes
                        )
                    )
                    container.documentRepository.markOpened(updatedDoc.id, System.currentTimeMillis(), info.pageCount)

                    val organizeList = (0 until info.pageCount).map { idx ->
                        OrganizePageItem(
                            uid = "pg_${idx}_${System.nanoTime()}",
                            sourcePageIndex = idx,
                            baseRotationDegrees = info.pageRotations.getOrElse(idx) { 0 }
                        )
                    }

                    val defaultSplitRange = if (info.pageCount >= 2) {
                        val mid = info.pageCount / 2
                        "1-$mid, ${mid + 1}-${info.pageCount}"
                    } else {
                        "1"
                    }

                    _uiState.update {
                        it.copy(
                            selectedDocuments = listOf(updatedDoc),
                            inspectedSource = info,
                            isInspecting = false,
                            inspectionError = null,
                            organizePages = organizeList,
                            splitRangeInput = defaultSplitRange,
                            conversion = it.conversion.copy(
                                pdfToImageCurrentPage = 0,
                                pdfToImageCustomRange = if (info.pageCount >= 2) "1-${minOf(3, info.pageCount)}" else "1",
                                pdfToImageSelectedPages = emptySet(),
                                zipBundleArtifact = null,
                                zipBundleDocument = null
                            )
                        )
                    }
                    preloadThumbnails(updatedDoc.uriReference, info.pageCount)
                    if (operationType == PdfOperationType.OCR_PDF || operationType == PdfOperationType.PDF_TO_TXT) {
                        inspectDocumentForOcr(updatedDoc.uriReference)
                    }
                }
            }
        }
    }

    private fun inspectDocumentForOcr(uriReference: String) {
        viewModelScope.launch {
            val inspection = container.ocrPdfOperation.inspectDocument(uriReference).getOrNull()
            _uiState.update { state ->
                if (state.selectedDocuments.firstOrNull()?.uriReference == uriReference) {
                    state.copy(ocrInspection = inspection)
                } else state
            }
        }
    }

    private fun preloadThumbnails(uriReference: String, pageCount: Int) {
        // Preload first 12 thumbnails asynchronously without blocking UI
        val limit = minOf(pageCount, 12)
        viewModelScope.launch {
            for (idx in 0 until limit) {
                val bmp = thumbnailProvider.loadThumbnail(uriReference, idx, widthPx = 220)
                if (bmp != null) {
                    _uiState.update { state ->
                        if (state.selectedDocuments.firstOrNull()?.uriReference == uriReference) {
                            state.copy(thumbnails = state.thumbnails + (idx to bmp))
                        } else state
                    }
                }
            }
        }
    }

    fun requestThumbnail(pageIndex: Int) {
        val uri = _uiState.value.selectedDocuments.firstOrNull()?.uriReference ?: return
        if (_uiState.value.thumbnails.containsKey(pageIndex)) return
        viewModelScope.launch {
            val bmp = thumbnailProvider.loadThumbnail(uri, pageIndex, widthPx = 220) ?: return@launch
            _uiState.update { state ->
                if (state.selectedDocuments.firstOrNull()?.uriReference == uri) {
                    state.copy(thumbnails = state.thumbnails + (pageIndex to bmp))
                } else state
            }
        }
    }

    // --- Merge Controls ---
    fun moveMergeDocumentUp(index: Int) {
        _uiState.update { state ->
            if (index <= 0 || index >= state.selectedDocuments.size) return@update state
            val list = state.selectedDocuments.toMutableList()
            val item = list.removeAt(index)
            list.add(index - 1, item)
            state.copy(selectedDocuments = list)
        }
    }

    fun moveMergeDocumentDown(index: Int) {
        _uiState.update { state ->
            if (index < 0 || index >= state.selectedDocuments.lastIndex) return@update state
            val list = state.selectedDocuments.toMutableList()
            val item = list.removeAt(index)
            list.add(index + 1, item)
            state.copy(selectedDocuments = list)
        }
    }

    fun removeMergeDocument(index: Int) {
        _uiState.update { state ->
            if (index !in state.selectedDocuments.indices) return@update state
            val list = state.selectedDocuments.toMutableList().apply { removeAt(index) }
            state.copy(selectedDocuments = list, inspectionError = null)
        }
    }

    // --- Split Controls ---
    fun selectSplitTab(tab: SplitUiTab) = _uiState.update { it.copy(splitTab = tab) }
    fun updateSplitRangeInput(value: String) = _uiState.update { it.copy(splitRangeInput = value) }
    fun toggleSplitAllowOverlapping(allow: Boolean) = _uiState.update { it.copy(splitAllowOverlapping = allow) }
    fun toggleSplitAfterPage(oneBasedPage: Int) {
        _uiState.update { state ->
            val next = if (oneBasedPage in state.splitAfterOneBasedPages) {
                state.splitAfterOneBasedPages - oneBasedPage
            } else {
                state.splitAfterOneBasedPages + oneBasedPage
            }
            state.copy(splitAfterOneBasedPages = next)
        }
    }

    // --- Remove Pages Controls ---
    fun togglePageToRemove(pageIndex: Int) {
        _uiState.update { state ->
            val next = if (pageIndex in state.pagesToRemove) {
                state.pagesToRemove - pageIndex
            } else {
                state.pagesToRemove + pageIndex
            }
            state.copy(pagesToRemove = next)
        }
    }

    // --- Extract Pages Controls ---
    fun togglePageToExtract(pageIndex: Int) {
        _uiState.update { state ->
            val next = if (pageIndex in state.orderedPagesToExtract) {
                state.orderedPagesToExtract - pageIndex
            } else {
                state.orderedPagesToExtract + pageIndex
            }
            val expr = next.joinToString(", ") { "${it + 1}" }
            state.copy(orderedPagesToExtract = next, extractRangeInput = expr)
        }
    }

    fun updateExtractRangeInput(expression: String) {
        val total = _uiState.value.inspectedSource?.pageCount ?: 0
        val parsed = if (total > 0) {
            PageRangeParser.parseOrderedZeroBasedPages(expression, total, allowDuplicates = false).getOrNull()
        } else null
        _uiState.update { state ->
            state.copy(
                extractRangeInput = expression,
                orderedPagesToExtract = parsed ?: state.orderedPagesToExtract
            )
        }
    }

    // --- Organize PDF Controls ---
    fun moveOrganizePage(fromIndex: Int, toIndex: Int) {
        _uiState.update { state ->
            if (fromIndex !in state.organizePages.indices || toIndex !in state.organizePages.indices) {
                return@update state
            }
            val list = state.organizePages.toMutableList()
            val item = list.removeAt(fromIndex)
            list.add(toIndex, item)
            state.copy(organizePages = list)
        }
    }

    fun rotateOrganizePage(index: Int) {
        _uiState.update { state ->
            if (index !in state.organizePages.indices) return@update state
            val list = state.organizePages.toMutableList()
            val item = list[index]
            list[index] = item.copy(addedRotationDegrees = (item.addedRotationDegrees + 90) % 360)
            state.copy(organizePages = list)
        }
    }

    fun deleteOrganizePage(index: Int) {
        _uiState.update { state ->
            if (index !in state.organizePages.indices || state.organizePages.size <= 1) return@update state
            val list = state.organizePages.toMutableList().apply { removeAt(index) }
            state.copy(organizePages = list)
        }
    }

    fun resetOrganizePages() {
        val info = _uiState.value.inspectedSource ?: return
        val reset = (0 until info.pageCount).map { idx ->
            OrganizePageItem(
                uid = "pg_${idx}_${System.nanoTime()}",
                sourcePageIndex = idx,
                baseRotationDegrees = info.pageRotations.getOrElse(idx) { 0 }
            )
        }
        _uiState.update { it.copy(organizePages = reset) }
    }

    // --- Rotate PDF Controls ---
    fun selectRotationAngle(angle: RotationAngle) = _uiState.update { it.copy(rotationAngle = angle) }
    fun setRotateAllPages(all: Boolean) = _uiState.update { it.copy(rotateAllPages = all) }
    fun togglePageToRotate(pageIndex: Int) {
        _uiState.update { state ->
            val next = if (pageIndex in state.pagesToRotate) {
                state.pagesToRotate - pageIndex
            } else {
                state.pagesToRotate + pageIndex
            }
            state.copy(pagesToRotate = next, rotateAllPages = false)
        }
    }

    // --- Compress PDF Controls ---
    fun selectCompressionLevel(level: CompressionLevel) = _uiState.update { it.copy(compressionLevel = level) }

    // --- OCR PDF Controls ---
    fun setOcrLanguageMode(mode: OcrLanguageMode) {
        _uiState.update {
            it.copy(
                ocrLanguageMode = mode,
                pendingOcrModelConsent = null,
                ocrActionMessage = null,
                executionPhase = if (it.executionPhase is OperationExecutionPhase.Failed) {
                    OperationExecutionPhase.Idle
                } else {
                    it.executionPhase
                }
            )
        }
    }

    fun setSelectedManualLanguageCodes(codes: List<String>) {
        val valid = OcrLanguageCatalog.resolveRecognitionModels(codes)
            .filter { it.isUserSelectableLanguage }
            .map { it.code }
        _uiState.update {
            it.copy(
                selectedManualLanguageCodes = valid,
                pendingOcrModelConsent = null,
                ocrActionMessage = null
            )
        }
    }

    fun toggleManualOcrLanguageCode(code: String) {
        val model = OcrLanguageCatalog.findModel(code)?.takeIf { it.isUserSelectableLanguage } ?: return
        _uiState.update { state ->
            val next = if (model.code in state.selectedManualLanguageCodes) {
                state.selectedManualLanguageCodes - model.code
            } else {
                state.selectedManualLanguageCodes + model.code
            }
            state.copy(
                selectedManualLanguageCodes = next,
                pendingOcrModelConsent = null
            )
        }
    }

    fun setForceReOcrEmbeddedPages(enabled: Boolean) {
        _uiState.update { it.copy(forceReOcrEmbeddedPages = enabled) }
    }

    fun downloadOcrModel(model: OcrModelDefinition) {
        viewModelScope.launch {
            _uiState.update { it.copy(ocrActionMessage = null) }
            when (val res = container.ocrModelManager.downloadModel(model)) {
                is OcrModelDownloadResult.Failure -> {
                    _uiState.update { it.copy(ocrActionMessage = res.message) }
                }
                is OcrModelDownloadResult.Success -> {
                    _uiState.update { it.copy(ocrActionMessage = null) }
                }
                OcrModelDownloadResult.Cancelled -> {
                    _uiState.update { it.copy(ocrActionMessage = "Download cancelled.") }
                }
            }
        }
    }

    fun cancelOcrModelDownload(modelCode: String) {
        container.ocrModelManager.cancelDownload(modelCode)
    }

    fun deleteOcrModel(model: OcrModelDefinition) {
        viewModelScope.launch {
            if (container.ocrModelManager.isModelInUse(model.code)) {
                _uiState.update {
                    it.copy(ocrActionMessage = "${model.displayName} is currently in use and cannot be deleted.")
                }
                return@launch
            }
            val deleted = container.ocrModelManager.deleteModel(model)
            if (!deleted) {
                _uiState.update {
                    it.copy(ocrActionMessage = "Could not delete ${model.displayName} right now.")
                }
            }
        }
    }

    fun isOcrModelInUse(modelCode: String): Boolean =
        container.ocrModelManager.isModelInUse(modelCode)

    fun dismissOcrModelConsent() {
        _uiState.update { it.copy(pendingOcrModelConsent = null) }
    }

    /**
     * Downloads the user-approved missing OCR models and automatically resumes OCR once all succeed.
     */
    fun approveAndDownloadMissingModelsThenResume() {
        val consent = _uiState.value.pendingOcrModelConsent ?: return
        if (_uiState.value.isDownloadingConsentModels) return

        viewModelScope.launch {
            _uiState.update { it.copy(isDownloadingConsentModels = true, ocrActionMessage = null) }
            var firstFailure: String? = null

            for (model in consent.missingModels) {
                when (val result = container.ocrModelManager.downloadModel(model)) {
                    is OcrModelDownloadResult.Success -> Unit
                    OcrModelDownloadResult.Cancelled -> {
                        firstFailure = "Download cancelled before OCR could resume."
                        break
                    }
                    is OcrModelDownloadResult.Failure -> {
                        firstFailure = result.message
                        break
                    }
                }
            }

            if (firstFailure != null) {
                _uiState.update {
                    it.copy(
                        isDownloadingConsentModels = false,
                        ocrActionMessage = firstFailure
                    )
                }
            } else {
                container.ocrModelManager.refreshModelStates()
                val stillMissing = container.ocrModelManager.missingModels(consent.missingModels)
                if (stillMissing.isNotEmpty()) {
                    val missingNames = stillMissing.joinToString(", ") { it.displayName }
                    _uiState.update {
                        it.copy(
                            isDownloadingConsentModels = false,
                            ocrActionMessage = "Verification failed for $missingNames after download. Tap Download & Continue to retry."
                        )
                    }
                } else {
                    _uiState.update {
                        it.copy(
                            isDownloadingConsentModels = false,
                            pendingOcrModelConsent = null,
                            executionPhase = OperationExecutionPhase.Idle
                        )
                    }
                    startProcessing()
                }
            }
        }
    }

    // --- Execute & Cancel ---
    fun startProcessing() {
        val current = _uiState.value
        if (current.isRunning) return // Prevent duplicate taps

        val opType = current.operationType ?: return
        val validationMsg = current.currentValidationMessage()
        if (validationMsg != null) {
            _uiState.update {
                it.copy(executionPhase = OperationExecutionPhase.Failed(ProcessingError.ValidationFailed(validationMsg)))
            }
            return
        }

        val spec = buildSpec(current, opType) ?: return
        val jobId = "job_${opType.name.lowercase()}_${UUID.randomUUID().toString().take(8)}"
        val request = ProcessingRequest(
            requestId = jobId,
            toolId = toolId,
            inputs = current.selectedDocuments,
            createdEpochMs = System.currentTimeMillis(),
            operationSpec = spec
        )

        _uiState.update {
            it.copy(
                pendingOcrModelConsent = null,
                ocrActionMessage = null,
                executionPhase = OperationExecutionPhase.Running(
                    jobId = jobId,
                    state = ProcessingState.QUEUED,
                    progress = ProcessingProgress(0f, ProcessingState.QUEUED.displayLabel)
                ),
                exportMessage = null
            )
        }

        activeJobObserver?.cancel()
        activeJobObserver = viewModelScope.launch {
            container.processingEngine.observeJobs().collect { jobs ->
                val active = jobs.firstOrNull { it.jobId == jobId } ?: return@collect
                if (!active.state.isTerminal) {
                    _uiState.update { state ->
                        if (state.executionPhase is OperationExecutionPhase.Running) {
                            state.copy(
                                executionPhase = OperationExecutionPhase.Running(
                                    jobId = jobId,
                                    state = active.state,
                                    progress = active.progress
                                )
                            )
                        } else state
                    }
                }
            }
        }

        activeExecutionJob = viewModelScope.launch {
            val result = container.processingEngine.submit(request)
            activeJobObserver?.cancel()

            when (result) {
                is ProcessingResult.Failure -> {
                    val missingConsent = result.error as? ProcessingError.MissingOcrModels
                    if (missingConsent != null) {
                        _uiState.update {
                            it.copy(
                                pendingOcrModelConsent = missingConsent,
                                executionPhase = OperationExecutionPhase.Idle
                            )
                        }
                    } else {
                        _uiState.update {
                            it.copy(executionPhase = OperationExecutionPhase.Failed(result.error))
                        }
                    }
                }

                is ProcessingResult.Success -> {
                    val indexedDocs = registerVerifiedOutputsInWorkspace(result.artifacts)
                    container.activityRepository.recordActivity(
                        WorkspaceActivity(
                            id = UUID.randomUUID().toString(),
                            type = ActivityType.JOB_RECORDED,
                            title = "${current.tool?.displayName ?: opType.name} completed",
                            detail = result.verificationSummary,
                            timestampEpochMs = System.currentTimeMillis()
                        )
                    )
                    _uiState.update {
                        it.copy(
                            pendingOcrModelConsent = null,
                            executionPhase = OperationExecutionPhase.VerifiedSuccess(
                                result = result,
                                indexedOutputDocs = indexedDocs
                            )
                        )
                    }
                }
            }
        }
    }

    fun cancelProcessing() {
        val running = _uiState.value.executionPhase as? OperationExecutionPhase.Running ?: return
        viewModelScope.launch {
            container.processingEngine.cancel(running.jobId)
            activeExecutionJob?.cancel()
        }
    }

    // --- Phase 3 Conversion Controls ---
    fun moveImageUp(index: Int) {
        _uiState.update { state ->
            val list = state.conversion.selectedImages.toMutableList()
            if (index <= 0 || index >= list.size) return@update state
            val item = list.removeAt(index)
            list.add(index - 1, item)
            state.copy(conversion = state.conversion.copy(selectedImages = list))
        }
    }

    fun moveImageDown(index: Int) {
        _uiState.update { state ->
            val list = state.conversion.selectedImages.toMutableList()
            if (index < 0 || index >= list.lastIndex) return@update state
            val item = list.removeAt(index)
            list.add(index + 1, item)
            state.copy(conversion = state.conversion.copy(selectedImages = list))
        }
    }

    fun rotateImage90(index: Int) {
        _uiState.update { state ->
            val list = state.conversion.selectedImages.toMutableList()
            if (index !in list.indices) return@update state
            val item = list[index]
            list[index] = item.copy(extraRotationDegrees = (item.extraRotationDegrees + 90) % 360)
            state.copy(conversion = state.conversion.copy(selectedImages = list))
        }
    }

    fun removeImage(index: Int) {
        _uiState.update { state ->
            val list = state.conversion.selectedImages.toMutableList()
            if (index !in list.indices) return@update state
            list.removeAt(index)
            val remainingUris = list.map { it.uriReference }.toSet()
            state.copy(
                selectedDocuments = state.selectedDocuments.filter { it.uriReference in remainingUris },
                inspectionError = null,
                conversion = state.conversion.copy(selectedImages = list)
            )
        }
    }

    fun setImagePageSize(size: ConversionPageSize) =
        _uiState.update { it.copy(conversion = it.conversion.copy(imagePageSize = size)) }

    fun setImageOrientation(orientation: ConversionOrientation) =
        _uiState.update { it.copy(conversion = it.conversion.copy(imageOrientation = orientation)) }

    fun setImageMargins(margins: ConversionMarginPreset) =
        _uiState.update { it.copy(conversion = it.conversion.copy(imageMargins = margins)) }

    fun setImagePlacement(placement: ImagePlacementMode) =
        _uiState.update { it.copy(conversion = it.conversion.copy(imagePlacement = placement)) }

    fun setImageCompression(compression: ImagePdfCompressionPreset) =
        _uiState.update { it.copy(conversion = it.conversion.copy(imageCompression = compression)) }

    fun setPdfToImageSelectionMode(mode: PdfToImageSelectionMode) =
        _uiState.update { it.copy(conversion = it.conversion.copy(pdfToImageSelectionMode = mode)) }

    fun setPdfToImageCurrentPage(zeroBasedPage: Int) =
        _uiState.update { it.copy(conversion = it.conversion.copy(pdfToImageCurrentPage = zeroBasedPage.coerceAtLeast(0))) }

    fun setPdfToImageCustomRange(expr: String) =
        _uiState.update { it.copy(conversion = it.conversion.copy(pdfToImageCustomRange = expr)) }

    fun togglePdfToImagePage(zeroBasedPage: Int) {
        _uiState.update { state ->
            val next = if (zeroBasedPage in state.conversion.pdfToImageSelectedPages) {
                state.conversion.pdfToImageSelectedPages - zeroBasedPage
            } else {
                state.conversion.pdfToImageSelectedPages + zeroBasedPage
            }
            state.copy(conversion = state.conversion.copy(pdfToImageSelectedPages = next))
        }
    }

    fun setPdfToImageDpi(dpi: Int) =
        _uiState.update {
            it.copy(
                conversion = it.conversion.copy(
                    pdfToImageDpi = dpi.coerceIn(ConversionLayoutMath.MIN_DPI, ConversionLayoutMath.MAX_DPI),
                    pdfToImageCustomDpiInput = ""
                )
            )
        }

    fun updatePdfToImageCustomDpi(raw: String) {
        val parsed = raw.trim().toIntOrNull()
        _uiState.update { state ->
            state.copy(
                conversion = state.conversion.copy(
                    pdfToImageCustomDpiInput = raw,
                    pdfToImageDpi = parsed?.coerceIn(ConversionLayoutMath.MIN_DPI, ConversionLayoutMath.MAX_DPI)
                        ?: state.conversion.pdfToImageDpi
                )
            )
        }
    }

    fun setPdfToImageJpegQuality(quality: JpegExportQuality) =
        _uiState.update { it.copy(conversion = it.conversion.copy(pdfToImageJpegQuality = quality)) }

    fun setPdfToTxtIncludeSeparators(include: Boolean) =
        _uiState.update { it.copy(conversion = it.conversion.copy(pdfToTxtIncludeSeparators = include)) }

    fun setPdfToTxtEnableOcr(enable: Boolean) =
        _uiState.update { it.copy(conversion = it.conversion.copy(pdfToTxtEnableOcr = enable)) }

    fun updateTxtInlineContent(text: String) =
        _uiState.update { it.copy(conversion = it.conversion.copy(txtInlineContent = text)) }

    fun setTxtPageSize(size: ConversionPageSize) =
        _uiState.update { it.copy(conversion = it.conversion.copy(txtPageSize = size)) }

    fun setTxtOrientation(orientation: ConversionOrientation) =
        _uiState.update { it.copy(conversion = it.conversion.copy(txtOrientation = orientation)) }

    fun setTxtMargins(margins: ConversionMarginPreset) =
        _uiState.update { it.copy(conversion = it.conversion.copy(txtMargins = margins)) }

    fun setTxtFontSizePt(sizePt: Float) =
        _uiState.update { it.copy(conversion = it.conversion.copy(txtFontSizePt = sizePt.coerceIn(8f, 24f))) }

    fun setTxtLineSpacing(multiplier: Float) =
        _uiState.update { it.copy(conversion = it.conversion.copy(txtLineSpacing = multiplier.coerceIn(1.0f, 2.2f))) }

    fun setTxtAlignment(alignment: TextAlignmentOption) =
        _uiState.update { it.copy(conversion = it.conversion.copy(txtAlignment = alignment)) }

    fun setTxtIncludePageNumbers(include: Boolean) =
        _uiState.update { it.copy(conversion = it.conversion.copy(txtIncludePageNumbers = include)) }

    fun updateHtmlInlineContent(html: String) =
        _uiState.update { it.copy(conversion = it.conversion.copy(htmlInlineContent = html)) }

    fun setHtmlPageSize(size: ConversionPageSize) =
        _uiState.update { it.copy(conversion = it.conversion.copy(htmlPageSize = size)) }

    fun setHtmlOrientation(orientation: ConversionOrientation) =
        _uiState.update { it.copy(conversion = it.conversion.copy(htmlOrientation = orientation)) }

    fun setHtmlMargins(margins: ConversionMarginPreset) =
        _uiState.update { it.copy(conversion = it.conversion.copy(htmlMargins = margins)) }

    fun setHtmlIncludeBackgrounds(include: Boolean) =
        _uiState.update { it.copy(conversion = it.conversion.copy(htmlIncludeBackgrounds = include)) }

    fun setHtmlAllowSafeLocalResources(allow: Boolean) =
        _uiState.update { it.copy(conversion = it.conversion.copy(htmlAllowSafeLocalResources = allow)) }

    suspend fun loadTextArtifactContent(uriReference: String): String? = withContext(Dispatchers.IO) {
        val localFile = container.pdfFileIo.resolveLocalFile(uriReference) ?: return@withContext null
        runCatching { localFile.readText(StandardCharsets.UTF_8) }.getOrNull()
    }

    /**
     * Packages all verified image outputs from the current PDF-to-JPG/PNG result into a verified
     * ZIP archive and registers it in the Workspace Library.
     */
    fun packageImageResultsAsZip() {
        val successPhase = _uiState.value.executionPhase as? OperationExecutionPhase.VerifiedSuccess ?: return
        val imageArtifacts = successPhase.result.artifacts.filter {
            it.format == ArtifactFormat.JPG || it.format == ArtifactFormat.PNG
        }
        if (imageArtifacts.isEmpty() || _uiState.value.conversion.isCreatingZipBundle) return

        viewModelScope.launch {
            _uiState.update {
                it.copy(
                    conversion = it.conversion.copy(isCreatingZipBundle = true),
                    exportMessage = null
                )
            }
            val filesToZip = imageArtifacts.mapNotNull { art ->
                container.pdfFileIo.resolveLocalFile(art.uriReference)?.let { art.fileName to it }
            }
            val baseName = _uiState.value.selectedDocuments.firstOrNull()?.metadata?.fileName
                ?.substringBeforeLast('.')
                ?.ifBlank { "exported_images" }
                ?: "exported_images"

            val zipTarget = container.pdfFileIo.createZipArchive(
                sourceFiles = filesToZip,
                baseName = baseName,
                suffix = "images"
            ).getOrElse { err ->
                _uiState.update {
                    it.copy(
                        conversion = it.conversion.copy(isCreatingZipBundle = false),
                        exportMessage = err.message ?: "Failed to create ZIP archive."
                    )
                }
                return@launch
            }

            val candidate = ProducedArtifactCandidate(
                uriReference = zipTarget.uriReference,
                fileName = zipTarget.fileName,
                extension = ArtifactFormat.ZIP.extension,
                format = ArtifactFormat.ZIP,
                mimeType = ArtifactFormat.ZIP.mimeType
            )
            val verifySpec = OutputVerificationSpec(
                expectedDocumentType = DocumentType.ARCHIVE,
                expectedFormat = ArtifactFormat.ZIP,
                minOutputBytes = 22L,
                requireReadableHeader = true
            )
            val verifyCheck = ExpectedOutputCheck(
                expectedFormat = ArtifactFormat.ZIP,
                expectedZipEntryCount = filesToZip.size,
                expectedZipEntryExtensions = imageArtifacts.map { it.extension }.toSet()
            )
            when (val verified = container.outputVerifier.verifyCandidate(candidate, verifySpec, verifyCheck)) {
                is OutputVerificationResult.VerificationFailed -> {
                    container.pdfFileIo.deleteSafely(zipTarget.file)
                    _uiState.update {
                        it.copy(
                            conversion = it.conversion.copy(isCreatingZipBundle = false),
                            exportMessage = "ZIP verification failed: ${verified.reason}"
                        )
                    }
                }
                is OutputVerificationResult.Verified -> {
                    val zipArtifact = ProcessingArtifact(
                        uriReference = verified.outputUriReference,
                        fileName = zipTarget.fileName,
                        sizeBytes = verified.outputBytes,
                        pageCount = null,
                        extension = ArtifactFormat.ZIP.extension,
                        mimeType = ArtifactFormat.ZIP.mimeType,
                        format = ArtifactFormat.ZIP,
                        sourceDocumentUri = _uiState.value.selectedDocuments.firstOrNull()?.uriReference,
                        createdEpochMs = System.currentTimeMillis()
                    )
                    val registered = registerVerifiedOutputsInWorkspace(listOf(zipArtifact)).firstOrNull()
                    _uiState.update {
                        it.copy(
                            conversion = it.conversion.copy(
                                isCreatingZipBundle = false,
                                zipBundleArtifact = zipArtifact,
                                zipBundleDocument = registered
                            ),
                            exportMessage = "Verified ZIP archive ready (${filesToZip.size} image(s))."
                        )
                    }
                }
            }
        }
    }

    fun prepareExportArtifact(artifact: ProcessingArtifact): String {
        pendingExportArtifact = artifact
        return artifact.fileName
    }

    fun prepareExportArtifactWithMime(artifact: ProcessingArtifact): Pair<String, String> {
        pendingExportArtifact = artifact
        return artifact.fileName to artifact.mimeType
    }

    fun completeExportToUri(destinationUri: Uri) {
        val artifact = pendingExportArtifact ?: return
        pendingExportArtifact = null
        viewModelScope.launch {
            val result = container.pdfFileIo.exportToDestinationUri(artifact.uriReference, destinationUri)
            result.onSuccess { bytes ->
                _uiState.update { it.copy(exportMessage = "Saved '${artifact.fileName}' ($bytes bytes) to chosen folder.") }
            }.onFailure { err ->
                _uiState.update { it.copy(exportMessage = err.message ?: "Export failed.") }
            }
        }
    }

    fun clearExportMessage() {
        _uiState.update { it.copy(exportMessage = null) }
    }

    private suspend fun registerVerifiedOutputsInWorkspace(
        artifacts: List<ProcessingArtifact>
    ): List<DocumentItem> {
        val now = System.currentTimeMillis()
        val items = mutableListOf<DocumentItem>()
        for (artifact in artifacts) {
            val item = DocumentItem(
                id = UUID.nameUUIDFromBytes(artifact.uriReference.toByteArray()).toString(),
                uriReference = artifact.uriReference,
                metadata = DocumentMetadata(
                    fileName = artifact.fileName,
                    sizeBytes = artifact.sizeBytes,
                    mimeType = artifact.mimeType,
                    type = artifact.format.documentType,
                    lastModifiedEpochMs = now,
                    pageCount = artifact.pageCount
                ),
                source = DocumentSource.APP_EXPORT,
                isFavorite = false,
                lastOpenedEpochMs = 0L,
                addedEpochMs = now,
                hasPersistedAccess = true
            )
            container.documentRepository.upsertDocument(item)
            items.add(item)
        }
        return items
    }

    private fun buildSpec(state: PdfOperationUiState, opType: PdfOperationType): PdfOperationSpec? {
        val baseName = state.selectedDocuments.firstOrNull()?.metadata?.fileName
            ?.substringBeforeLast('.')
            ?.ifBlank { "document" }
            ?: when (opType) {
                PdfOperationType.JPG_TO_PDF -> "jpg_images"
                PdfOperationType.PNG_TO_PDF -> "png_images"
                PdfOperationType.TXT_TO_PDF -> "text_document"
                PdfOperationType.HTML_TO_PDF -> "html_document"
                else -> "document"
            }

        return when (opType) {
            PdfOperationType.MERGE_PDF -> PdfOperationSpec.MergeSpec(
                orderedInputUris = state.selectedDocuments.map { it.uriReference },
                outputBaseName = "${baseName}_bundle"
            )

            PdfOperationType.SPLIT_PDF -> {
                val total = state.inspectedSource?.pageCount ?: return null
                val mode = state.buildSplitMode(total) ?: return null
                PdfOperationSpec.SplitSpec(mode = mode, outputBaseName = baseName)
            }

            PdfOperationType.REMOVE_PAGES -> PdfOperationSpec.RemovePagesSpec(
                zeroBasedPagesToRemove = state.pagesToRemove,
                outputBaseName = baseName
            )

            PdfOperationType.EXTRACT_PAGES -> PdfOperationSpec.ExtractPagesSpec(
                zeroBasedOrderedPages = state.orderedPagesToExtract,
                outputBaseName = baseName
            )

            PdfOperationType.ORGANIZE_PDF -> PdfOperationSpec.OrganizePagesSpec(
                finalPages = state.organizePages.map {
                    OrganizePageAction(it.sourcePageIndex, it.addedRotationDegrees)
                },
                outputBaseName = baseName
            )

            PdfOperationType.ROTATE_PDF -> PdfOperationSpec.RotatePdfSpec(
                angle = state.rotationAngle,
                targetZeroBasedPages = state.pagesToRotate,
                applyToAllPages = state.rotateAllPages,
                outputBaseName = baseName
            )

            PdfOperationType.COMPRESS_PDF -> PdfOperationSpec.CompressPdfSpec(
                level = state.compressionLevel,
                outputBaseName = baseName
            )

            PdfOperationType.OCR_PDF -> PdfOperationSpec.OcrPdfSpec(
                languageMode = state.ocrLanguageMode,
                manualLanguageCodes = state.selectedManualLanguageCodes,
                forceReOcrEmbeddedPages = state.forceReOcrEmbeddedPages,
                outputBaseName = "${baseName}_searchable"
            )

            PdfOperationType.JPG_TO_PDF, PdfOperationType.PNG_TO_PDF -> ImageToPdfSpec(
                orderedItems = state.conversion.selectedImages.map {
                    ImageConversionItem(
                        itemId = it.itemId,
                        uriReference = it.uriReference,
                        fileName = it.fileName,
                        extraRotationDegrees = it.extraRotationDegrees
                    )
                },
                sourceFormatFilter = if (opType == PdfOperationType.PNG_TO_PDF) ArtifactFormat.PNG else ArtifactFormat.JPG,
                pageSize = state.conversion.imagePageSize,
                orientation = state.conversion.imageOrientation,
                margins = state.conversion.imageMargins,
                placement = state.conversion.imagePlacement,
                compression = state.conversion.imageCompression,
                outputBaseName = baseName
            )

            PdfOperationType.PDF_TO_JPG, PdfOperationType.PDF_TO_PNG -> PdfToImageSpec(
                outputFormat = if (opType == PdfOperationType.PDF_TO_PNG) ArtifactFormat.PNG else ArtifactFormat.JPG,
                selectionMode = state.conversion.pdfToImageSelectionMode,
                currentZeroBasedPage = state.conversion.pdfToImageCurrentPage,
                customRangeExpression = state.conversion.pdfToImageCustomRange,
                selectedZeroBasedPages = state.conversion.pdfToImageSelectedPages,
                dpi = state.conversion.pdfToImageDpi,
                jpegQuality = state.conversion.pdfToImageJpegQuality,
                outputBaseName = baseName
            )

            PdfOperationType.PDF_TO_TXT -> PdfToTxtSpec(
                includePageSeparators = state.conversion.pdfToTxtIncludeSeparators,
                enableOcrForScannedPages = state.conversion.pdfToTxtEnableOcr,
                ocrLanguageMode = state.ocrLanguageMode,
                manualLanguageCodes = state.selectedManualLanguageCodes,
                outputBaseName = "${baseName}_text"
            )

            PdfOperationType.TXT_TO_PDF -> TxtToPdfSpec(
                inlineText = if (state.selectedDocuments.isEmpty()) state.conversion.txtInlineContent else null,
                pageSize = state.conversion.txtPageSize,
                orientation = state.conversion.txtOrientation,
                margins = state.conversion.txtMargins,
                fontSizePt = state.conversion.txtFontSizePt,
                lineSpacingMultiplier = state.conversion.txtLineSpacing,
                textAlignment = state.conversion.txtAlignment,
                includePageNumbers = state.conversion.txtIncludePageNumbers,
                outputBaseName = baseName
            )

            PdfOperationType.HTML_TO_PDF -> HtmlToPdfSpec(
                inlineHtml = if (state.selectedDocuments.isEmpty()) state.conversion.htmlInlineContent else null,
                pageSize = state.conversion.htmlPageSize,
                orientation = state.conversion.htmlOrientation,
                margins = state.conversion.htmlMargins,
                includeBackgroundGraphics = state.conversion.htmlIncludeBackgrounds,
                allowSafeLocalResources = state.conversion.htmlAllowSafeLocalResources,
                outputBaseName = baseName
            )
        }
    }

    override fun onCleared() {
        super.onCleared()
        activeJobObserver?.cancel()
        viewModelScope.launch {
            thumbnailProvider.close()
        }
    }

    class Factory(
        private val container: WorkspaceContainer,
        private val toolId: String,
        private val initialDocumentId: String? = null,
        private val initialUriReference: String? = null
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return PdfOperationViewModel(
                container = container,
                toolId = toolId,
                initialDocumentId = initialDocumentId,
                initialUriReference = initialUriReference
            ) as T
        }
    }
}
