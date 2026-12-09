package com.example.foliodesk.di

import android.content.Context
import com.example.foliodesk.core.shared.backend.BackendEnvironmentConfig
import com.example.foliodesk.core.shared.backend.BackendGateway
import com.example.foliodesk.core.shared.backend.EnvironmentTier
import com.example.foliodesk.core.shared.backend.UnconfiguredBackendGateway
import com.example.foliodesk.core.shared.domain.registry.DefaultToolRegistry
import com.example.foliodesk.core.shared.domain.registry.ToolRegistry
import com.example.foliodesk.core.shared.processing.DefaultProcessingEngine
import com.example.foliodesk.core.shared.processing.LocalProcessingProvider
import com.example.foliodesk.core.shared.processing.OutputVerifier
import com.example.foliodesk.core.shared.processing.ProcessingEngine
import com.example.foliodesk.core.shared.processing.UnconfiguredCloudProcessingProvider
import com.example.foliodesk.core.shared.repository.ActivityRepository
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.example.foliodesk.core.shared.repository.DocumentRepository
import com.example.foliodesk.core.shared.repository.FavoriteToolRepository
import com.example.foliodesk.core.shared.repository.PreferencesRepository
import com.example.foliodesk.core.shared.repository.ProcessingJobRepository
import com.example.foliodesk.core.shared.repository.ToolSettingsRepository
import com.example.foliodesk.core.shared.repository.WorkflowRepository
import com.example.foliodesk.data.local.db.FolioDeskDatabase
import com.example.foliodesk.data.local.prefs.DataStorePreferencesRepository
import com.example.foliodesk.data.repository.LocalActivityRepository
import com.example.foliodesk.data.repository.LocalDocumentRepository
import com.example.foliodesk.data.repository.LocalFavoriteToolRepository
import com.example.foliodesk.data.repository.LocalProcessingJobRepository
import com.example.foliodesk.data.repository.LocalToolSettingsRepository
import com.example.foliodesk.data.repository.LocalWorkflowRepository
import com.example.foliodesk.platform.android.AndroidDiagnosticLogger
import com.example.foliodesk.platform.android.AndroidDocumentAccessManager
import com.example.foliodesk.platform.android.pdf.AndroidPdfRendererEngine
import com.example.foliodesk.platform.android.pdf.PdfDocumentWorkspaceActions
import com.example.foliodesk.platform.android.pdf.PdfThumbnailProvider
import com.example.foliodesk.platform.android.pdf.PdfViewerEngine
import com.example.foliodesk.core.shared.ocr.HandwritingOcrProvider
import com.example.foliodesk.core.shared.ocr.OcrModelManager
import com.example.foliodesk.core.shared.ocr.OcrProcessingEngine
import com.example.foliodesk.core.shared.ocr.TextLanguageIdentifier
import com.example.foliodesk.core.shared.ocr.UnavailableHandwritingOcrProvider
import com.example.foliodesk.platform.android.ocr.AndroidOcrModelManager
import com.example.foliodesk.platform.android.ocr.MlKitTextLanguageIdentifier
import com.example.foliodesk.platform.android.ocr.OcrPdfOperation
import com.example.foliodesk.platform.android.ocr.PdfPageRegionAnalyzer
import com.example.foliodesk.platform.android.ocr.SearchablePdfTextLayerWriter
import com.example.foliodesk.platform.android.ocr.TesseractAndroidOcrEngine
import com.example.foliodesk.core.shared.domain.registry.Phase1ToolCatalog
import com.example.foliodesk.core.shared.processing.ArtifactFormat
import com.example.foliodesk.platform.android.conversion.HtmlToPdfOperation
import com.example.foliodesk.platform.android.conversion.ImageToPdfOperation
import com.example.foliodesk.platform.android.conversion.PdfToImageOperation
import com.example.foliodesk.platform.android.conversion.PdfToTxtOperation
import com.example.foliodesk.platform.android.conversion.TxtToPdfOperation
import com.example.foliodesk.platform.android.processing.AndroidPdfFileIo
import com.example.foliodesk.platform.android.processing.PdfBoxLocalProcessingProvider
import com.example.foliodesk.platform.android.processing.PdfBoxOutputVerifier
import com.example.foliodesk.platform.android.processing.PdfFileIo

/**
 * Clean constructor-injection composition root.
 * Wires the Phase 2 / 2.2 local PDFBox + Tesseract4Android OCR processing engine behind replaceable shared interfaces.
 */
class WorkspaceContainer(
    context: Context,
    ocrModelManagerOverride: OcrModelManager? = null,
    ocrProcessingEngineOverride: OcrProcessingEngine? = null,
    handwritingOcrProviderOverride: HandwritingOcrProvider? = null,
    textLanguageIdentifierOverride: TextLanguageIdentifier? = null
) {
    private val appContext = context.applicationContext

    val logger: DiagnosticLogger = AndroidDiagnosticLogger()
    val toolRegistry: ToolRegistry = DefaultToolRegistry()

    private val database: FolioDeskDatabase = FolioDeskDatabase.getInstance(appContext)

    val documentRepository: DocumentRepository = LocalDocumentRepository(database.documentDao())
    val favoriteToolRepository: FavoriteToolRepository = LocalFavoriteToolRepository(database.favoriteToolDao())
    val toolSettingsRepository: ToolSettingsRepository = LocalToolSettingsRepository(database.toolSettingDao())
    val workflowRepository: WorkflowRepository = LocalWorkflowRepository(database.workflowDao())
    val processingJobRepository: ProcessingJobRepository = LocalProcessingJobRepository(database.processingJobDao())
    val activityRepository: ActivityRepository = LocalActivityRepository(database.activityDao())
    val preferencesRepository: PreferencesRepository = DataStorePreferencesRepository(appContext)

    val documentAccessManager: AndroidDocumentAccessManager = AndroidDocumentAccessManager(
        context = appContext,
        logger = logger
    )

    val pdfFileIo: PdfFileIo = AndroidPdfFileIo(
        context = appContext,
        logger = logger
    )

    val pdfWorkspaceActions: PdfDocumentWorkspaceActions = PdfDocumentWorkspaceActions(
        context = appContext,
        fileIo = pdfFileIo,
        logger = logger
    )

    val ocrModelManager: OcrModelManager = ocrModelManagerOverride ?: AndroidOcrModelManager(
        context = appContext,
        logger = logger
    )

    val ocrProcessingEngine: OcrProcessingEngine = ocrProcessingEngineOverride ?: TesseractAndroidOcrEngine(
        logger = logger
    )

    val searchablePdfTextLayerWriter: SearchablePdfTextLayerWriter = SearchablePdfTextLayerWriter(
        context = appContext,
        logger = logger
    )

    val handwritingOcrProvider: HandwritingOcrProvider =
        handwritingOcrProviderOverride ?: UnavailableHandwritingOcrProvider()

    val pdfPageRegionAnalyzer: PdfPageRegionAnalyzer = PdfPageRegionAnalyzer()

    val textLanguageIdentifier: TextLanguageIdentifier =
        textLanguageIdentifierOverride ?: MlKitTextLanguageIdentifier(logger = logger)

    val ocrPdfOperation: OcrPdfOperation = OcrPdfOperation(
        context = appContext,
        fileIo = pdfFileIo,
        modelManager = ocrModelManager,
        ocrEngine = ocrProcessingEngine,
        textLayerWriter = searchablePdfTextLayerWriter,
        logger = logger,
        regionAnalyzer = pdfPageRegionAnalyzer,
        handwritingProvider = handwritingOcrProvider,
        textLanguageIdentifier = textLanguageIdentifier
    )

    val conversionOperations = listOf(
        ImageToPdfOperation(
            toolId = Phase1ToolCatalog.TOOL_JPG_TO_PDF,
            defaultSourceFormat = ArtifactFormat.JPG,
            fileIo = pdfFileIo,
            logger = logger
        ),
        ImageToPdfOperation(
            toolId = Phase1ToolCatalog.TOOL_PNG_TO_PDF,
            defaultSourceFormat = ArtifactFormat.PNG,
            fileIo = pdfFileIo,
            logger = logger
        ),
        PdfToImageOperation(
            toolId = Phase1ToolCatalog.TOOL_PDF_TO_JPG,
            targetFormat = ArtifactFormat.JPG,
            fileIo = pdfFileIo,
            logger = logger
        ),
        PdfToImageOperation(
            toolId = Phase1ToolCatalog.TOOL_PDF_TO_PNG,
            targetFormat = ArtifactFormat.PNG,
            fileIo = pdfFileIo,
            logger = logger
        ),
        PdfToTxtOperation(
            fileIo = pdfFileIo,
            modelManager = ocrModelManager,
            ocrEngine = ocrProcessingEngine,
            logger = logger,
            regionAnalyzer = pdfPageRegionAnalyzer
        ),
        TxtToPdfOperation(
            context = appContext,
            fileIo = pdfFileIo,
            logger = logger
        ),
        HtmlToPdfOperation(
            context = appContext,
            fileIo = pdfFileIo,
            logger = logger
        )
    )

    val localProcessingProvider: LocalProcessingProvider = PdfBoxLocalProcessingProvider(
        fileIo = pdfFileIo,
        logger = logger,
        ocrOperation = ocrPdfOperation,
        additionalOperations = conversionOperations
    )

    val outputVerifier: OutputVerifier = PdfBoxOutputVerifier(pdfFileIo)

    val processingEngine: ProcessingEngine = DefaultProcessingEngine(
        toolRegistry = toolRegistry,
        localProvider = localProcessingProvider,
        cloudProvider = UnconfiguredCloudProcessingProvider(),
        outputVerifier = outputVerifier,
        jobRepository = processingJobRepository,
        logger = logger
    )

    fun backendGatewayFor(environmentId: String): BackendGateway {
        val tier = EnvironmentTier.fromId(environmentId)
        return UnconfiguredBackendGateway(
            BackendEnvironmentConfig(
                tier = tier,
                isProvisioned = false
            )
        )
    }

    fun createPdfViewerEngine(): PdfViewerEngine = AndroidPdfRendererEngine(
        context = appContext,
        logger = logger
    )

    fun createThumbnailProvider(): PdfThumbnailProvider = PdfThumbnailProvider(
        context = appContext,
        logger = logger
    )
}
