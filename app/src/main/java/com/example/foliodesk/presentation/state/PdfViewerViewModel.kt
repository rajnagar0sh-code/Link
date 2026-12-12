package com.example.foliodesk.presentation.state

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.foliodesk.core.shared.domain.model.ActivityType
import com.example.foliodesk.core.shared.domain.model.DocumentItem
import com.example.foliodesk.core.shared.domain.model.DocumentMetadata
import com.example.foliodesk.core.shared.domain.model.DocumentSource
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.model.PdfPageLayoutMode
import com.example.foliodesk.core.shared.domain.model.ToolDefinition
import com.example.foliodesk.core.shared.domain.model.WorkspaceActivity
import com.example.foliodesk.core.shared.domain.registry.Phase1ToolCatalog
import com.example.foliodesk.core.shared.domain.viewer.PdfFitMode
import com.example.foliodesk.core.shared.domain.viewer.PdfFocalScrollTarget
import com.example.foliodesk.core.shared.domain.viewer.PdfFocalZoomMath
import com.example.foliodesk.core.shared.domain.viewer.PdfLayoutMetrics
import com.example.foliodesk.core.shared.domain.viewer.PdfPageGeometry
import com.example.foliodesk.core.shared.domain.viewer.PdfPageLayoutMath
import com.example.foliodesk.core.shared.domain.viewer.PdfPageTextLayer
import com.example.foliodesk.core.shared.domain.viewer.PdfPanBounds
import com.example.foliodesk.core.shared.domain.viewer.PdfPanOffset
import com.example.foliodesk.core.shared.domain.viewer.PdfPrimaryScrollPosition
import com.example.foliodesk.core.shared.domain.viewer.PdfScrollToPageRequest
import com.example.foliodesk.core.shared.domain.viewer.PdfTextSelectionHelper
import com.example.foliodesk.core.shared.domain.viewer.PdfTextSelectionState
import com.example.foliodesk.core.shared.domain.viewer.PdfTilePlan
import com.example.foliodesk.core.shared.domain.viewer.PdfViewportCalculator
import com.example.foliodesk.core.shared.domain.viewer.PdfZoomGestureCoordinator
import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import com.example.foliodesk.di.WorkspaceContainer
import com.example.foliodesk.platform.android.pdf.PdfOpenResult
import com.example.foliodesk.platform.android.pdf.PdfPagePreviewCache
import com.example.foliodesk.platform.android.pdf.PdfRenameResult
import com.example.foliodesk.platform.android.pdf.PdfRenderedPage
import com.example.foliodesk.platform.android.pdf.PdfRenderedTile
import com.example.foliodesk.platform.android.pdf.PdfSearchState
import com.example.foliodesk.platform.android.pdf.PdfTextExtractionResult
import com.example.foliodesk.platform.android.pdf.PdfTextMatch
import com.example.foliodesk.platform.android.pdf.PdfThumbnailProvider
import com.example.foliodesk.platform.android.pdf.PdfTileCache
import com.example.foliodesk.platform.android.pdf.PdfTileCacheStats
import com.example.foliodesk.platform.android.pdf.PdfTileKey
import com.example.foliodesk.platform.android.pdf.PdfViewerEngine
import com.example.foliodesk.platform.android.pdf.PdfViewerError
import com.example.foliodesk.platform.android.pdf.PdfViewerRenderDiagnostics
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.UUID
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs

sealed interface PdfViewerUiState {
    data object Loading : PdfViewerUiState

    data class Ready(
        val document: DocumentItem?,
        val uriReference: String,
        val currentPageIndex: Int,
        val pageCount: Int,
        val pageLayoutMode: PdfPageLayoutMode = PdfPageLayoutMode.CONTINUOUS_VERTICAL,
        val pageGeometries: List<PdfPageGeometry> = emptyList(),
        val pagePreviews: Map<Int, PdfRenderedPage> = emptyMap(),
        val renderingPageIndices: Set<Int> = emptySet(),
        val pageRenderErrors: Map<Int, String> = emptyMap(),
        val renderedBitmap: Bitmap?,
        val renderedBitmapPageIndex: Int,
        val renderedWidthPx: Int,
        val renderGeneration: Long,
        val isRenderingPage: Boolean,
        val isRenderingHighRes: Boolean,
        val pageWidthPoints: Int,
        val pageHeightPoints: Int,
        val pageRotationDegrees: Int = 0,
        val pageCropSignature: Int = 0,
        val zoomScale: Float,
        val displayZoomScale: Float = zoomScale,
        val fitMode: PdfFitMode,
        val panOffset: PdfPanOffset,
        val displayPanOffset: PdfPanOffset = panOffset,
        val panBounds: PdfPanBounds,
        val viewportWidthPx: Float,
        val viewportHeightPx: Float,
        val isPinchActive: Boolean = false,
        val animateNextTransform: Boolean = false,
        val visibleTiles: List<PdfRenderedTile> = emptyList(),
        val pageTiles: Map<Int, List<PdfRenderedTile>> = emptyMap(),
        val tileQualityBucket: Int = 0,
        val tileEffectiveFullWidthPx: Int = 0,
        val isRenderingTiles: Boolean = false,
        val isSearchVisible: Boolean = false,
        val searchQuery: String = "",
        val searchState: PdfSearchState = PdfSearchState.Idle,
        val isThumbnailsVisible: Boolean = false,
        val isMarkupPanelVisible: Boolean = false,
        val annotateToolDefinition: ToolDefinition? = null,
        val isRenameDialogVisible: Boolean = false,
        val renameFallbackPrompt: PdfRenameResult.UnsupportedByProvider? = null,
        val feedbackMessage: String? = null,
        val isFeedbackError: Boolean = false,
        val pageTextLayers: Map<Int, PdfPageTextLayer> = emptyMap(),
        val isTextLayerLoaded: Boolean = false,
        val hasSearchableText: Boolean = true,
        val textSelection: PdfTextSelectionState? = null,
        val selectionClearGeneration: Long = 0L,
        val scrollRequest: PdfScrollToPageRequest? = null,
        val focalScrollTarget: PdfFocalScrollTarget? = null,
        val layoutDensity: Float = 1f
    ) : PdfViewerUiState {
        val currentPageTextLayer: PdfPageTextLayer?
            get() = pageTextLayers[currentPageIndex]

        fun geometryForPage(pageIndex: Int): PdfPageGeometry =
            pageGeometries.getOrNull(pageIndex) ?: PdfPageGeometry(
                pageIndex = pageIndex,
                widthPoints = pageWidthPoints.coerceAtLeast(72),
                heightPoints = pageHeightPoints.coerceAtLeast(72),
                rotationDegrees = pageRotationDegrees,
                cropSignature = pageCropSignature
            )

        fun activeSearchMatchBoxesForPage(pageIndex: Int): List<OcrBoundingBox> {
            val results = searchState as? PdfSearchState.Results ?: return emptyList()
            val active = results.matches.getOrNull(results.activeMatchIndex) ?: return emptyList()
            return if (active.pageIndex == pageIndex) active.boundingBoxes else emptyList()
        }

        fun otherSearchMatchBoxesForPage(pageIndex: Int): List<OcrBoundingBox> {
            val results = searchState as? PdfSearchState.Results ?: return emptyList()
            return results.matches
                .filterIndexed { idx, match ->
                    idx != results.activeMatchIndex && match.pageIndex == pageIndex
                }
                .flatMap { it.boundingBoxes }
        }

        val activeSearchMatchBoxesOnCurrentPage: List<OcrBoundingBox>
            get() = activeSearchMatchBoxesForPage(currentPageIndex)

        val otherSearchMatchBoxesOnCurrentPage: List<OcrBoundingBox>
            get() = otherSearchMatchBoxesForPage(currentPageIndex)

        fun tilesForPage(pageIndex: Int): List<PdfRenderedTile> =
            pageTiles[pageIndex] ?: if (pageIndex == currentPageIndex) visibleTiles else emptyList()
    }

    data class Error(
        val error: PdfViewerError,
        val uriReference: String
    ) : PdfViewerUiState
}

/**
 * Isolated floating thumbnail + page-counter preview state for the interactive PDF page scrubber.
 * Kept in its own `StateFlow` so thumbnail fetches never recompose the main PDF page canvas.
 */
data class PdfScrubberPreviewState(
    val isDragging: Boolean = false,
    val targetPageIndex: Int = 0,
    val bitmap: Bitmap? = null,
    val bitmapPageIndex: Int? = null,
    val isLoadingThumbnail: Boolean = false
)

class PdfViewerViewModel(
    private val container: WorkspaceContainer,
    initialDocumentId: String?,
    initialUriReference: String,
    private val highResDebounceMs: Long = DEFAULT_HIGH_RES_DEBOUNCE_MS,
    private val tileCache: PdfTileCache = PdfTileCache(),
    private val previewCache: PdfPagePreviewCache = PdfPagePreviewCache(),
    viewerEngineOverride: PdfViewerEngine? = null
) : ViewModel() {

    private val engine: PdfViewerEngine = viewerEngineOverride ?: container.createPdfViewerEngine()
    val thumbnailProvider: PdfThumbnailProvider = container.createThumbnailProvider()

    /** Single authoritative gesture zoom/pan coordinator operating in stable viewport coordinates. */
    val zoomCoordinator: PdfZoomGestureCoordinator = PdfZoomGestureCoordinator()

    private val _uiState = MutableStateFlow<PdfViewerUiState>(PdfViewerUiState.Loading)
    val uiState: StateFlow<PdfViewerUiState> = _uiState.asStateFlow()

    private val _scrubberPreviewState = MutableStateFlow(PdfScrubberPreviewState())
    val scrubberPreviewState: StateFlow<PdfScrubberPreviewState> = _scrubberPreviewState.asStateFlow()

    private var activeDocumentId: String? = initialDocumentId
    private var activeUriReference: String = initialUriReference
    private var activeLayoutMode: PdfPageLayoutMode = PdfPageLayoutMode.CONTINUOUS_VERTICAL

    private var previewRenderJob: Job? = null
    private var tileRenderJob: Job? = null
    private var searchJob: Job? = null
    private var scrubberThumbnailJob: Job? = null
    private var latestScrubberPageIndex: Int = 0
    private val documentSessionCounter = AtomicLong(0L)
    private val previewWorkerGenerationCounter = AtomicLong(0L)
    private val renderGenerationCounter = AtomicLong(0L)
    private val tileGenerationCounter = AtomicLong(0L)
    private val scrollRequestCounter = AtomicLong(0L)
    private val focalScrollNonceCounter = AtomicLong(0L)
    private var observedPrimaryScrollPosition: PdfPrimaryScrollPosition = PdfPrimaryScrollPosition()

    // Coalescing prioritized single-worker preview queue state (Phase 2.8.1 owner-guarded state machine)
    private val previewQueueLock = Any()
    private val pendingPreviewTargets = LinkedHashMap<Int, Int>() // pageIndex -> desiredWidthPx
    private val forcedRetryPages = HashSet<Int>()
    private var inFlightPreviewPage: Int? = null
    private var inFlightPreviewWidthPx: Int = 0
    private var isPreviewWorkerRunning: Boolean = false
    private var activeWorkerSessionId: Long = 0L
    private var activeWorkerGeneration: Long = 0L
    private var activeTileRenderCount: Int = 0
    private var scrollDirectionHint: Int = 1 // +1 forward, -1 backward
    private var lastDominantPageIndex: Int = 0

    internal data class PreviewWorkerOwnershipSnapshot(
        val documentSessionId: Long,
        val activeWorkerSessionId: Long,
        val activeWorkerGeneration: Long,
        val isPreviewWorkerRunning: Boolean,
        val inFlightPreviewPage: Int?,
        val pendingCount: Int,
        val hasActiveJob: Boolean,
        val previewJobIdentityHash: Int
    )

    private sealed interface PreviewWorkerPollResult {
        data class Task(val pageIndex: Int, val desiredWidthPx: Int, val isForced: Boolean) : PreviewWorkerPollResult
        data object QueueEmpty : PreviewWorkerPollResult
        data class Stop(val relinquishedCleanly: Boolean) : PreviewWorkerPollResult
    }

    /**
     * Deterministic concurrency test hook invoked when the preview worker observes an empty queue
     * and begins preparing to exit, before acquiring [previewQueueLock] to finalize termination.
     */
    internal var onPreviewWorkerPreparingToExitForTest: (() -> Unit)? = null

    /**
     * Deterministic concurrency test hook invoked after a worker atomically relinquishes ownership
     * on an empty queue and exits its loop, strictly before its `finally` block executes.
     */
    internal var onPreviewWorkerAfterOwnershipReleasedBeforeFinallyForTest:
        (suspend (sessionId: Long, workerGeneration: Long) -> Unit)? = null

    /**
     * Deterministic concurrency test hook invoked once a worker's `finally` block finishes cleanup.
     */
    internal var onPreviewWorkerFinallyCompletedForTest:
        ((sessionId: Long, workerGeneration: Long) -> Unit)? = null

    internal fun previewWorkerOwnershipSnapshotForTest(): PreviewWorkerOwnershipSnapshot =
        synchronized(previewQueueLock) {
            PreviewWorkerOwnershipSnapshot(
                documentSessionId = documentSessionCounter.get(),
                activeWorkerSessionId = activeWorkerSessionId,
                activeWorkerGeneration = activeWorkerGeneration,
                isPreviewWorkerRunning = isPreviewWorkerRunning,
                inFlightPreviewPage = inFlightPreviewPage,
                pendingCount = pendingPreviewTargets.size,
                hasActiveJob = previewRenderJob?.isActive == true,
                previewJobIdentityHash = System.identityHashCode(previewRenderJob)
            )
        }

    private var visiblePageIndices: Set<Int> = setOf(0)
    private var visiblePageNormalizedRects: Map<Int, OcrBoundingBox> = emptyMap()
    private var cachedPageTexts: List<String>? = null
    private var cachedPageLayers: List<PdfPageTextLayer>? = null
    private var cachedTotalTextChars: Int = 0
    private var isExtractingText: Boolean = false
    private var pendingFocusBoxForPage: Pair<Int, OcrBoundingBox>? = null
    private var lastReportedRenderCount: Int = 0
    private var totalTileRendersPerformedCount: Int = 0
    private var lastHighQualityUpgradeRequested: Boolean = false
    private var lastUpgradeDeferredReason: String? = null

    init {
        observePageLayoutPreference()
        loadDocument()
    }

    fun tileCacheStats(): PdfTileCacheStats = tileCache.stats()
    fun previewCacheStats(): PdfTileCacheStats = previewCache.stats()
    fun totalPreviewRendersPerformed(): Int = lastReportedRenderCount
    fun totalTileRendersPerformed(): Int = totalTileRendersPerformedCount

    /**
     * Exposes live bounded-cache and rendering-queue telemetry for debugging and automated tests.
     * Kept strictly out of ordinary user-facing UI.
     */
    fun renderDiagnostics(): PdfViewerRenderDiagnostics {
        val pStats = previewCache.stats()
        val tStats = tileCache.stats()
        val ready = _uiState.value as? PdfViewerUiState.Ready
        val (activePreview, pendingCount) = synchronized(previewQueueLock) {
            (if (inFlightPreviewPage != null) 1 else 0) to pendingPreviewTargets.size
        }
        val missingVisible = if (ready != null) {
            visiblePageIndices.count { idx ->
                idx in 0 until ready.pageCount &&
                    previewCache.get(ready.uriReference, idx) == null &&
                    ready.pagePreviews[idx]?.bitmap?.takeIf { !it.isRecycled } == null
            }
        } else {
            0
        }

        val domIndex = ready?.currentPageIndex ?: 0
        val domPreview = ready?.let {
            previewCache.get(it.uriReference, domIndex) ?: it.pagePreviews[domIndex]
        }?.takeIf { !it.bitmap.isRecycled }
        val domPrevW = domPreview?.bitmap?.width ?: 0
        val domPrevH = domPreview?.bitmap?.height ?: 0
        val domDownsampled = ready != null && previewCache.isFallbackResolution(ready.uriReference, domIndex)

        val (reqW, reqH) = if (ready != null) {
            val geom = ready.geometryForPage(domIndex)
            PdfViewportCalculator.computeDisplayedPageSizePx(
                layoutMode = ready.pageLayoutMode,
                viewportWidthPx = ready.viewportWidthPx,
                viewportHeightPx = ready.viewportHeightPx,
                pageWidthPts = geom.widthPoints,
                pageHeightPts = geom.heightPoints,
                zoomScale = ready.zoomScale,
                layoutDensity = ready.layoutDensity
            )
        } else {
            0f to 0f
        }

        val prevDensityRatio = PdfViewportCalculator.computePreviewPixelDensityRatio(
            previewWidthPx = domPrevW,
            previewHeightPx = domPrevH,
            requiredWidthPx = reqW,
            requiredHeightPx = reqH
        )

        val domTiles = ready?.tilesForPage(domIndex).orEmpty().filter { !it.bitmap.isRecycled }
        val domTileMaxW = domTiles.maxOfOrNull { it.bitmap.width } ?: 0
        val domTileMaxH = domTiles.maxOfOrNull { it.bitmap.height } ?: 0
        val domTileEffRatio = if (domTiles.isNotEmpty() && reqW > 1f && reqH > 1f) {
            domTiles.mapNotNull { tile ->
                val nr = tile.normalizedRect
                if (nr.width > 0.001f && nr.height > 0.001f) {
                    val estFullW = tile.bitmap.width.toFloat() / nr.width
                    val estFullH = tile.bitmap.height.toFloat() / nr.height
                    minOf(estFullW / reqW, estFullH / reqH)
                } else null
            }.minOrNull() ?: 0f
        } else {
            0f
        }

        return PdfViewerRenderDiagnostics(
            previewEntryCount = pStats.entryCount,
            previewMemoryBytes = pStats.currentBytes,
            pinnedPreviewCount = pStats.pinnedCount,
            tileEntryCount = tStats.entryCount,
            tileMemoryBytes = tStats.currentBytes,
            pinnedTileCount = tStats.pinnedCount,
            previewEvictionCount = pStats.evictionCount,
            tileEvictionCount = tStats.evictionCount,
            activeRenderCount = activePreview + activeTileRenderCount,
            pendingRenderCount = pendingCount,
            missingVisiblePageCount = missingVisible,
            previewDownsampledCount = pStats.downsampledCount,
            tileDownsampledCount = tStats.downsampledCount,
            dominantPageIndex = domIndex,
            dominantPreviewWidthPx = domPrevW,
            dominantPreviewHeightPx = domPrevH,
            dominantRequiredFullWidthPx = reqW.toInt(),
            dominantRequiredFullHeightPx = reqH.toInt(),
            dominantPreviewPixelDensityRatio = prevDensityRatio,
            zoomScale = ready?.zoomScale ?: 1f,
            displayDensity = ready?.layoutDensity ?: 1f,
            dominantVisibleTileCount = domTiles.size,
            dominantVisibleTileMaxWidthPx = domTileMaxW,
            dominantVisibleTileMaxHeightPx = domTileMaxH,
            dominantVisibleTileEffectiveDensityRatio = domTileEffRatio,
            isDominantPreviewDownsampled = domDownsampled,
            highQualityUpgradeRequested = lastHighQualityUpgradeRequested,
            upgradeDeferredOrRejectedReason = lastUpgradeDeferredReason
        )
    }

    private fun observePageLayoutPreference() {
        viewModelScope.launch {
            container.preferencesRepository
                .observePreferences()
                .map { it.pdfPageLayoutMode }
                .distinctUntilChanged()
                .collect { persistedMode ->
                    activeLayoutMode = persistedMode
                    val current = _uiState.value as? PdfViewerUiState.Ready ?: return@collect
                    if (current.pageLayoutMode != persistedMode) {
                        applyLayoutModeToReadyState(current, persistedMode)
                    }
                }
        }
    }

    fun setPageLayoutMode(mode: PdfPageLayoutMode) {
        activeLayoutMode = mode
        val current = _uiState.value as? PdfViewerUiState.Ready
        if (current != null && current.pageLayoutMode != mode) {
            applyLayoutModeToReadyState(current, mode)
        }
        viewModelScope.launch {
            container.preferencesRepository.updatePdfPageLayoutMode(mode)
        }
    }

    private fun applyLayoutModeToReadyState(
        current: PdfViewerUiState.Ready,
        newMode: PdfPageLayoutMode
    ) {
        val targetReady = current.copy(pageLayoutMode = newMode)
        val layoutMetrics = buildLayoutMetrics(targetReady)
        zoomCoordinator.updateLayoutMetrics(layoutMetrics)
        val initialScrollItem = when (newMode) {
            PdfPageLayoutMode.TWO_PAGE_SPREAD ->
                PdfPageLayoutMath.spreadRowIndexForPage(current.currentPageIndex, current.pageCount)
            else -> current.currentPageIndex
        }
        observedPrimaryScrollPosition = PdfPrimaryScrollPosition(initialScrollItem, 0)
        zoomCoordinator.syncObservedPrimaryScroll(observedPrimaryScrollPosition)

        if (current.fitMode == PdfFitMode.FIT_WIDTH) {
            val fitTarget = PdfViewportCalculator.calculateFitWidthTarget(
                metrics = layoutMetrics,
                focusPageIndex = current.currentPageIndex
            )
            zoomCoordinator.syncImmediate(fitTarget.zoomScale, fitTarget.panOffset)
        } else {
            val clampedBounds = PdfFocalZoomMath.computeCrossAxisPanBounds(
                metrics = layoutMetrics,
                zoomScale = zoomCoordinator.targetZoom,
                focusPageIndex = current.currentPageIndex
            )
            val clampedPan = PdfPanOffset(
                x = zoomCoordinator.targetPan.x.coerceIn(-clampedBounds.maxPanX, clampedBounds.maxPanX),
                y = zoomCoordinator.targetPan.y.coerceIn(-clampedBounds.maxPanY, clampedBounds.maxPanY)
            )
            zoomCoordinator.syncImmediate(zoomCoordinator.targetZoom, clampedPan)
        }

        val snap = zoomCoordinator.snapshot()
        if (abs(snap.targetZoom - current.zoomScale) > 0.005f) {
            visiblePageNormalizedRects = emptyMap()
        }
        val scrollReq = PdfScrollToPageRequest(
            nonce = scrollRequestCounter.incrementAndGet(),
            pageIndex = current.currentPageIndex,
            animate = false
        )
        val updated = current.copy(
            pageLayoutMode = newMode,
            zoomScale = snap.targetZoom,
            displayZoomScale = snap.displayZoom,
            panOffset = snap.targetPan,
            displayPanOffset = snap.displayPan,
            panBounds = PdfFocalZoomMath.computeCrossAxisPanBounds(
                metrics = layoutMetrics,
                zoomScale = snap.targetZoom,
                focusPageIndex = current.currentPageIndex
            ),
            visibleTiles = if (abs(snap.targetZoom - current.zoomScale) > 0.005f) emptyList() else current.visibleTiles,
            pageTiles = if (abs(snap.targetZoom - current.zoomScale) > 0.005f) emptyMap() else current.pageTiles,
            scrollRequest = scrollReq,
            focalScrollTarget = null
        )
        _uiState.value = updated
        val visibleForMode = computeExpectedVisiblePagesForLayout(
            mode = newMode,
            anchorPageIndex = updated.currentPageIndex,
            pageCount = updated.pageCount
        )
        visiblePageIndices = visibleForMode
        val adjacentWindow = PdfPageLayoutMath.computePrefetchWindow(
            visiblePages = visibleForMode,
            pageCount = updated.pageCount,
            radius = if (newMode == PdfPageLayoutMode.SINGLE_PAGE) 0 else 1
        )
        requestPagesForWindow(
            targetPages = adjacentWindow,
            explicitVisiblePages = visibleForMode
        )
        if (shouldScheduleTilesForState(updated)) {
            scheduleProgressiveTiles(updated, debounceMs = 40L)
        }
    }

    fun switchDocument(newDocumentId: String?, newUriReference: String) {
        if (newUriReference == activeUriReference && _uiState.value is PdfViewerUiState.Ready) return
        val previousUri = activeUriReference
        cancelAllDocumentWorkersLocked()
        tileCache.evictDocument(previousUri)
        previewCache.evictDocument(previousUri)
        cachedPageTexts = null
        cachedPageLayers = null
        cachedTotalTextChars = 0
        isExtractingText = false
        pendingFocusBoxForPage = null
        visiblePageIndices = setOf(0)
        visiblePageNormalizedRects = emptyMap()
        lastDominantPageIndex = 0
        scrollDirectionHint = 1
        activeDocumentId = newDocumentId
        activeUriReference = newUriReference
        loadDocument()
    }

    fun loadDocument() {
        val sessionId = cancelAllDocumentWorkersLocked()
        val generation = renderGenerationCounter.incrementAndGet()
        tileCache.setPinnedKeys(emptySet())
        previewCache.evictDocument(activeUriReference)
        cachedPageTexts = null
        cachedPageLayers = null
        cachedTotalTextChars = 0
        isExtractingText = false
        pendingFocusBoxForPage = null
        visiblePageIndices = setOf(0)
        visiblePageNormalizedRects = emptyMap()
        lastDominantPageIndex = 0
        scrollDirectionHint = 1

        viewModelScope.launch {
            _uiState.value = PdfViewerUiState.Loading
            val loadedDoc = activeDocumentId?.let { container.documentRepository.getById(it) }
                ?: container.documentRepository.getByUri(activeUriReference)

            when (val result = engine.open(activeUriReference)) {
                is PdfOpenResult.Failed -> {
                    if (sessionId != documentSessionCounter.get()) return@launch
                    _uiState.value = PdfViewerUiState.Error(
                        error = result.error,
                        uriReference = activeUriReference
                    )
                }

                is PdfOpenResult.Opened -> {
                    if (sessionId != documentSessionCounter.get()) return@launch
                    val pageCount = result.info.pageCount
                    val now = System.currentTimeMillis()
                    val updatedDoc = if (loadedDoc != null) {
                        container.documentRepository.markOpened(
                            id = loadedDoc.id,
                            openedAtEpochMs = now,
                            pageCount = pageCount
                        )
                        loadedDoc.copy(
                            lastOpenedEpochMs = now,
                            metadata = loadedDoc.metadata.copy(pageCount = pageCount)
                        )
                    } else {
                        null
                    }

                    // Query lightweight page geometries without allocating any bitmaps
                    val geometries = engine.getPageGeometries()
                        .getOrNull()
                        ?.takeIf { it.size == pageCount }
                        ?: List(pageCount) { idx ->
                            PdfPageGeometry(pageIndex = idx, widthPoints = 595, heightPoints = 842)
                        }

                    val firstGeom = geometries.firstOrNull()
                        ?: PdfPageGeometry(pageIndex = 0, widthPoints = 595, heightPoints = 842)
                    val annotateTool = container.toolRegistry.getById(Phase1ToolCatalog.TOOL_ANNOTATE_PDF)
                    val savedPrefs = runCatching {
                        container.preferencesRepository.observePreferences().first()
                    }.getOrNull()
                    val initialFitMode = if (savedPrefs?.defaultPdfFitMode == PdfFitMode.FIT_WIDTH) {
                        PdfFitMode.FIT_WIDTH
                    } else {
                        PdfFitMode.FIT_PAGE
                    }

                    val draftReady = PdfViewerUiState.Ready(
                        document = updatedDoc,
                        uriReference = activeUriReference,
                        currentPageIndex = 0,
                        pageCount = pageCount,
                        pageLayoutMode = activeLayoutMode,
                        pageGeometries = geometries,
                        pagePreviews = emptyMap(),
                        renderingPageIndices = setOf(0),
                        renderedBitmap = null,
                        renderedBitmapPageIndex = -1,
                        renderedWidthPx = 0,
                        renderGeneration = generation,
                        isRenderingPage = true,
                        isRenderingHighRes = false,
                        pageWidthPoints = firstGeom.widthPoints,
                        pageHeightPoints = firstGeom.heightPoints,
                        pageRotationDegrees = firstGeom.rotationDegrees,
                        pageCropSignature = firstGeom.cropSignature,
                        zoomScale = PdfViewportCalculator.DEFAULT_ZOOM,
                        displayZoomScale = PdfViewportCalculator.DEFAULT_ZOOM,
                        fitMode = initialFitMode,
                        panOffset = PdfPanOffset.Zero,
                        displayPanOffset = PdfPanOffset.Zero,
                        panBounds = PdfPanBounds(0f, 0f, 0f, 0f, 0f, 0f),
                        viewportWidthPx = DEFAULT_VIEWPORT_W,
                        viewportHeightPx = DEFAULT_VIEWPORT_H,
                        annotateToolDefinition = annotateTool
                    )
                    val initialMetrics = buildLayoutMetrics(draftReady)
                    zoomCoordinator.updateLayoutMetrics(initialMetrics)
                    val (initialZoom, initialPan) = if (initialFitMode == PdfFitMode.FIT_WIDTH) {
                        val fitTarget = PdfViewportCalculator.calculateFitWidthTarget(
                            metrics = initialMetrics,
                            focusPageIndex = 0
                        )
                        fitTarget.zoomScale to fitTarget.panOffset
                    } else {
                        PdfViewportCalculator.DEFAULT_ZOOM to PdfPanOffset.Zero
                    }
                    zoomCoordinator.syncImmediate(initialZoom, initialPan)
                    val initialBounds = PdfFocalZoomMath.computeCrossAxisPanBounds(
                        metrics = initialMetrics,
                        zoomScale = initialZoom,
                        focusPageIndex = 0
                    )

                    _uiState.value = draftReady.copy(
                        zoomScale = initialZoom,
                        displayZoomScale = initialZoom,
                        panOffset = initialPan,
                        displayPanOffset = initialPan,
                        panBounds = initialBounds
                    )

                    val initialVisible = computeExpectedVisiblePagesForLayout(
                        mode = activeLayoutMode,
                        anchorPageIndex = 0,
                        pageCount = pageCount
                    )
                    visiblePageIndices = initialVisible
                    val initialPages = PdfPageLayoutMath.computePrefetchWindow(
                        visiblePages = initialVisible,
                        pageCount = pageCount,
                        radius = if (activeLayoutMode == PdfPageLayoutMode.SINGLE_PAGE) 0 else 1
                    )
                    requestPagesForWindow(
                        targetPages = initialPages,
                        explicitVisiblePages = initialVisible
                    )
                    prepareTextExtractionAndSearch(query = "")
                }
            }
        }
    }

    fun updateViewportSize(widthPx: Float, heightPx: Float, density: Float = Float.NaN) {
        if (widthPx <= 0f || heightPx <= 0f) return
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        val effectiveDensity = if (density.isFinite() && density > 0.25f) density else current.layoutDensity
        if (abs(current.viewportWidthPx - widthPx) < 1f &&
            abs(current.viewportHeightPx - heightPx) < 1f &&
            abs(current.layoutDensity - effectiveDensity) < 0.01f
        ) return

        val metrics = buildLayoutMetrics(
            current.copy(
                viewportWidthPx = widthPx,
                viewportHeightPx = heightPx,
                layoutDensity = effectiveDensity
            )
        )
        zoomCoordinator.updateLayoutMetrics(metrics)

        if (current.fitMode == PdfFitMode.FIT_WIDTH) {
            val fitTarget = PdfViewportCalculator.calculateFitWidthTarget(
                metrics = metrics,
                focusPageIndex = current.currentPageIndex
            )
            zoomCoordinator.syncImmediate(fitTarget.zoomScale, fitTarget.panOffset)
        } else {
            val boundsForZoom = PdfFocalZoomMath.computeCrossAxisPanBounds(
                metrics = metrics,
                zoomScale = zoomCoordinator.targetZoom,
                focusPageIndex = current.currentPageIndex
            )
            val clampedPan = PdfPanOffset(
                x = zoomCoordinator.targetPan.x.coerceIn(-boundsForZoom.maxPanX, boundsForZoom.maxPanX),
                y = zoomCoordinator.targetPan.y.coerceIn(-boundsForZoom.maxPanY, boundsForZoom.maxPanY)
            )
            zoomCoordinator.syncImmediate(zoomCoordinator.targetZoom, clampedPan)
        }

        val snap = zoomCoordinator.snapshot()
        val zoomChanged = abs(snap.targetZoom - current.zoomScale) > 0.005f
        visiblePageNormalizedRects = emptyMap()

        val bounds = PdfFocalZoomMath.computeCrossAxisPanBounds(
            metrics = metrics,
            zoomScale = snap.targetZoom,
            focusPageIndex = current.currentPageIndex
        )
        val updated = current.copy(
            viewportWidthPx = widthPx,
            viewportHeightPx = heightPx,
            layoutDensity = effectiveDensity,
            zoomScale = snap.targetZoom,
            displayZoomScale = snap.displayZoom,
            panBounds = bounds,
            panOffset = snap.targetPan,
            displayPanOffset = snap.displayPan,
            visibleTiles = if (zoomChanged) emptyList() else current.visibleTiles,
            pageTiles = if (zoomChanged) emptyMap() else current.pageTiles,
            animateNextTransform = false
        )
        _uiState.value = updated

        if (shouldScheduleTilesForState(updated)) {
            scheduleProgressiveTiles(updated, debounceMs = highResDebounceMs)
        }
    }

    /**
     * Records live primary-axis LazyList scroll position from continuous/spread layouts so
     * subsequent pinch-to-zoom and double-tap gestures anchor to the exact document coordinate.
     */
    fun onPrimaryScrollPositionChanged(
        firstVisibleItemIndex: Int,
        firstVisibleItemScrollOffsetPx: Int
    ) {
        val pos = PdfPrimaryScrollPosition(
            firstVisibleItemIndex = firstVisibleItemIndex.coerceAtLeast(0),
            firstVisibleItemScrollOffsetPx = firstVisibleItemScrollOffsetPx.coerceAtLeast(0)
        )
        observedPrimaryScrollPosition = pos
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        if (!current.isPinchActive) {
            zoomCoordinator.updateLayoutMetrics(buildLayoutMetrics(current))
            zoomCoordinator.syncObservedPrimaryScroll(pos)
        }
    }

    internal fun buildLayoutMetrics(state: PdfViewerUiState.Ready): PdfLayoutMetrics {
        val d = state.layoutDensity.coerceAtLeast(0.5f)
        val geoms = if (state.pageGeometries.size == state.pageCount && state.pageGeometries.isNotEmpty()) {
            state.pageGeometries
        } else {
            List(state.pageCount.coerceAtLeast(1)) { idx -> state.geometryForPage(idx) }
        }
        return PdfLayoutMetrics(
            layoutMode = state.pageLayoutMode,
            viewportWidthPx = state.viewportWidthPx,
            viewportHeightPx = state.viewportHeightPx,
            pageGeometries = geoms,
            currentPageIndex = state.currentPageIndex,
            singlePagePaddingPx = 16f * d,
            verticalPaddingPx = 12f * d,
            verticalSpacingPx = 12f * d,
            spreadHorizontalPaddingPx = 12f * d,
            spreadVerticalPaddingPx = 12f * d,
            spreadRowSpacingPx = 12f * d,
            spreadBaseGapPx = 8f * d,
            horizontalPaddingPx = 14f * d,
            horizontalSpacingPx = 14f * d
        )
    }

    /**
     * Begins an interactive scrubber drag session, updating the floating preview bubble and
     * scheduling a low-cost thumbnail fetch for [pageIndex] without evicting active page caches.
     */
    fun onScrubberDragStart(pageIndex: Int) {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        val clamped = pageIndex.coerceIn(0, (current.pageCount - 1).coerceAtLeast(0))
        latestScrubberPageIndex = clamped
        syncScrubberCurrentPageIfNeeded(clamped)
        requestScrubberThumbnailForPage(current.uriReference, clamped)
    }

    /**
     * Updates the active scrubber target page during continuous drag. Cancels any stale in-flight
     * thumbnail load immediately so rapid scrubbing across 20–50+ pages never creates a backlog.
     */
    fun onScrubberDragPageChanged(pageIndex: Int) {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        val clamped = pageIndex.coerceIn(0, (current.pageCount - 1).coerceAtLeast(0))
        syncScrubberCurrentPageIfNeeded(clamped)
        val prev = _scrubberPreviewState.value
        if (prev.isDragging && prev.targetPageIndex == clamped && prev.bitmapPageIndex == clamped) {
            return
        }
        latestScrubberPageIndex = clamped
        requestScrubberThumbnailForPage(current.uriReference, clamped)
    }

    /**
     * Ends the interactive scrubber drag session, canceling any pending thumbnail fetch and
     * hiding the floating preview card.
     */
    fun onScrubberDragEnd() {
        scrubberThumbnailJob?.cancel()
        scrubberThumbnailJob = null
        val prev = _scrubberPreviewState.value
        if (prev.isDragging || prev.isLoadingThumbnail) {
            _scrubberPreviewState.value = prev.copy(
                isDragging = false,
                isLoadingThumbnail = false
            )
        }
    }

    private fun syncScrubberCurrentPageIfNeeded(targetPageIndex: Int) {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        val clamped = targetPageIndex.coerceIn(0, (current.pageCount - 1).coerceAtLeast(0))
        if (clamped == current.currentPageIndex) return
        val geom = current.geometryForPage(clamped)
        val cachedPreview = previewCache.get(current.uriReference, clamped)
        val updated = current.copy(
            currentPageIndex = clamped,
            renderedBitmap = cachedPreview?.bitmap ?: current.renderedBitmap,
            renderedBitmapPageIndex = if (cachedPreview != null) clamped else current.renderedBitmapPageIndex,
            renderedWidthPx = cachedPreview?.bitmap?.width ?: current.renderedWidthPx,
            pageWidthPoints = geom.widthPoints,
            pageHeightPoints = geom.heightPoints,
            pageRotationDegrees = geom.rotationDegrees,
            pageCropSignature = geom.cropSignature,
            visibleTiles = current.pageTiles[clamped].orEmpty()
        )
        val metrics = buildLayoutMetrics(updated)
        zoomCoordinator.updateLayoutMetrics(metrics)
        _uiState.value = updated.copy(
            panBounds = PdfFocalZoomMath.computeCrossAxisPanBounds(
                metrics = metrics,
                zoomScale = updated.zoomScale,
                focusPageIndex = clamped
            )
        )
    }

    private fun requestScrubberThumbnailForPage(uri: String, pageIndex: Int) {
        val instantHit = previewCache.get(uri, pageIndex)?.bitmap?.takeIf { !it.isRecycled }
        if (instantHit != null) {
            scrubberThumbnailJob?.cancel()
            scrubberThumbnailJob = null
            _scrubberPreviewState.value = PdfScrubberPreviewState(
                isDragging = true,
                targetPageIndex = pageIndex,
                bitmap = instantHit,
                bitmapPageIndex = pageIndex,
                isLoadingThumbnail = false
            )
            return
        }

        val currentPrev = _scrubberPreviewState.value
        val reusableBitmap = currentPrev.bitmap?.takeIf { !it.isRecycled && currentPrev.bitmapPageIndex == pageIndex }
        _scrubberPreviewState.value = PdfScrubberPreviewState(
            isDragging = true,
            targetPageIndex = pageIndex,
            bitmap = reusableBitmap,
            bitmapPageIndex = if (reusableBitmap != null) pageIndex else null,
            isLoadingThumbnail = reusableBitmap == null
        )

        scrubberThumbnailJob?.cancel()
        val sessionId = documentSessionCounter.get()
        scrubberThumbnailJob = viewModelScope.launch {
            val loaded = runCatching {
                thumbnailProvider.loadThumbnail(
                    uriReference = uri,
                    pageIndex = pageIndex,
                    widthPx = SCRUBBER_THUMBNAIL_WIDTH_PX
                )
            }.getOrNull()?.takeIf { !it.isRecycled }

            if (!isActive ||
                sessionId != documentSessionCounter.get() ||
                uri != activeUriReference ||
                pageIndex != latestScrubberPageIndex ||
                !_scrubberPreviewState.value.isDragging
            ) {
                return@launch
            }
            _scrubberPreviewState.value = PdfScrubberPreviewState(
                isDragging = true,
                targetPageIndex = pageIndex,
                bitmap = loaded,
                bitmapPageIndex = if (loaded != null) pageIndex else null,
                isLoadingThumbnail = false
            )
        }
    }

    /**
     * Called by continuous / spread / horizontal layouts as the user scrolls through pages.
     * Updates current dominant page for the counter & slider and triggers bounded lazy rendering.
     */
    fun onVisiblePagesChanged(
        visiblePages: Set<Int>,
        dominantPageIndex: Int?
    ) {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        val clampedVisible = visiblePages.filterTo(LinkedHashSet()) { it in 0 until current.pageCount }
        if (clampedVisible.isEmpty()) return

        val visibleChanged = clampedVisible != visiblePageIndices
        visiblePageIndices = clampedVisible

        val activeScrubber = _scrubberPreviewState.value
        val nextPageIndex = if (activeScrubber.isDragging) {
            activeScrubber.targetPageIndex.coerceIn(0, (current.pageCount - 1).coerceAtLeast(0))
        } else {
            dominantPageIndex?.coerceIn(0, (current.pageCount - 1).coerceAtLeast(0))
                ?: current.currentPageIndex
        }
        if (nextPageIndex != lastDominantPageIndex) {
            scrollDirectionHint = if (nextPageIndex > lastDominantPageIndex) 1 else -1
            lastDominantPageIndex = nextPageIndex
        }

        var latest = current
        if (nextPageIndex != current.currentPageIndex) {
            val geom = current.geometryForPage(nextPageIndex)
            val cachedPreview = previewCache.get(current.uriReference, nextPageIndex)
            val pageUpdated = current.copy(
                currentPageIndex = nextPageIndex,
                renderedBitmap = cachedPreview?.bitmap ?: current.renderedBitmap,
                renderedBitmapPageIndex = if (cachedPreview != null) nextPageIndex else current.renderedBitmapPageIndex,
                renderedWidthPx = cachedPreview?.bitmap?.width ?: current.renderedWidthPx,
                pageWidthPoints = geom.widthPoints,
                pageHeightPoints = geom.heightPoints,
                pageRotationDegrees = geom.rotationDegrees,
                pageCropSignature = geom.cropSignature,
                visibleTiles = current.pageTiles[nextPageIndex].orEmpty()
            )
            val metrics = buildLayoutMetrics(pageUpdated)
            zoomCoordinator.updateLayoutMetrics(metrics)
            var nextZoom = pageUpdated.zoomScale
            var nextDisplayZoom = pageUpdated.displayZoomScale
            var nextPan = pageUpdated.panOffset
            var nextDisplayPan = pageUpdated.displayPanOffset
            var tilesCleared = false

            if (pageUpdated.fitMode == PdfFitMode.FIT_WIDTH &&
                !pageUpdated.isPinchActive &&
                !activeScrubber.isDragging
            ) {
                val fitTarget = PdfViewportCalculator.calculateFitWidthTarget(
                    metrics = metrics,
                    focusPageIndex = nextPageIndex
                )
                if (abs(fitTarget.zoomScale - pageUpdated.zoomScale) > 0.02f ||
                    abs(fitTarget.panOffset.x - pageUpdated.panOffset.x) > 1f ||
                    abs(fitTarget.panOffset.y - pageUpdated.panOffset.y) > 1f
                ) {
                    zoomCoordinator.syncImmediate(fitTarget.zoomScale, fitTarget.panOffset)
                    val snap = zoomCoordinator.snapshot()
                    nextZoom = snap.targetZoom
                    nextDisplayZoom = snap.displayZoom
                    nextPan = snap.targetPan
                    nextDisplayPan = snap.displayPan
                    if (abs(nextZoom - pageUpdated.zoomScale) > 0.005f) {
                        visiblePageNormalizedRects = emptyMap()
                        tilesCleared = true
                    }
                }
            }

            val updatedBounds = PdfFocalZoomMath.computeCrossAxisPanBounds(
                metrics = metrics,
                zoomScale = nextZoom,
                focusPageIndex = nextPageIndex
            )
            latest = pageUpdated.copy(
                zoomScale = nextZoom,
                displayZoomScale = nextDisplayZoom,
                panOffset = nextPan,
                displayPanOffset = nextDisplayPan,
                panBounds = updatedBounds,
                visibleTiles = if (tilesCleared) emptyList() else pageUpdated.visibleTiles,
                pageTiles = if (tilesCleared) emptyMap() else pageUpdated.pageTiles
            )
            _uiState.value = latest
        }

        val hasMissingVisible = clampedVisible.any { idx ->
            previewCache.get(latest.uriReference, idx) == null &&
                idx !in latest.pageRenderErrors
        }
        val dominantNeedsUpgrade = previewCache.get(latest.uriReference, nextPageIndex)?.let { existing ->
            val geom = latest.geometryForPage(nextPageIndex)
            val desired = PdfViewportCalculator.targetPreviewWidthPx(
                viewportWidthPx = latest.viewportWidthPx,
                viewportHeightPx = latest.viewportHeightPx,
                pageWidthPts = geom.widthPoints,
                pageHeightPts = geom.heightPoints,
                visiblePageCount = clampedVisible.size,
                isDominantPage = true,
                isVisiblePage = true,
                availablePreviewBudgetBytes = previewCache.reservedVisibleBudgetBytes(),
                layoutMode = latest.pageLayoutMode,
                layoutDensity = latest.layoutDensity
            )
            val expectedOutputW = PdfViewportCalculator.expectedPreviewOutputWidthPx(
                targetWidthPx = desired,
                pageWidthPts = geom.widthPoints,
                pageHeightPts = geom.heightPoints
            )
            previewCache.isFallbackResolution(latest.uriReference, nextPageIndex) ||
                existing.bitmap.width + PREVIEW_UPGRADE_THRESHOLD_PX < expectedOutputW
        } ?: false

        if (visibleChanged || hasMissingVisible || dominantNeedsUpgrade) {
            val prefetchWindow = PdfPageLayoutMath.computePrefetchWindow(
                visiblePages = clampedVisible,
                pageCount = latest.pageCount,
                radius = 1
            )
            requestPagesForWindow(
                targetPages = prefetchWindow,
                explicitVisiblePages = clampedVisible
            )
            if (shouldScheduleTilesForState(latest)) {
                scheduleProgressiveTiles(latest, debounceMs = highResDebounceMs)
            }
        }
    }

    fun nextPage() {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        if (current.currentPageIndex < current.pageCount - 1) {
            goToPage(current.currentPageIndex + 1)
        }
    }

    fun previousPage() {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        if (current.currentPageIndex > 0) {
            goToPage(current.currentPageIndex - 1)
        }
    }

    fun goToPage(pageIndex: Int, focusBox: OcrBoundingBox? = null, animateScroll: Boolean = false) {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        val clamped = pageIndex.coerceIn(0, (current.pageCount - 1).coerceAtLeast(0))
        val cachedPreview = previewCache.get(current.uriReference, clamped)
        val geom = current.geometryForPage(clamped)

        val isSamePage = clamped == current.currentPageIndex && cachedPreview != null && focusBox == null
        if (isSamePage && current.pageLayoutMode == PdfPageLayoutMode.SINGLE_PAGE) return

        if (current.pageLayoutMode == PdfPageLayoutMode.SINGLE_PAGE) {
            cancelTileRenderingLocked()
        }

        val pageDraft = current.copy(
            currentPageIndex = clamped,
            pageWidthPoints = geom.widthPoints,
            pageHeightPoints = geom.heightPoints,
            pageRotationDegrees = geom.rotationDegrees,
            pageCropSignature = geom.cropSignature
        )
        val metrics = buildLayoutMetrics(pageDraft)
        zoomCoordinator.updateLayoutMetrics(metrics)

        if (current.fitMode == PdfFitMode.FIT_WIDTH && focusBox == null) {
            val fitTarget = PdfViewportCalculator.calculateFitWidthTarget(
                metrics = metrics,
                focusPageIndex = clamped
            )
            zoomCoordinator.syncImmediate(fitTarget.zoomScale, fitTarget.panOffset)
        } else if (current.pageLayoutMode == PdfPageLayoutMode.SINGLE_PAGE && focusBox == null) {
            zoomCoordinator.syncImmediate(current.zoomScale, PdfPanOffset.Zero)
        } else {
            val boundsForZoom = PdfFocalZoomMath.computeCrossAxisPanBounds(
                metrics = metrics,
                zoomScale = zoomCoordinator.targetZoom,
                focusPageIndex = clamped
            )
            val clampedPan = PdfPanOffset(
                x = zoomCoordinator.targetPan.x.coerceIn(-boundsForZoom.maxPanX, boundsForZoom.maxPanX),
                y = zoomCoordinator.targetPan.y.coerceIn(-boundsForZoom.maxPanY, boundsForZoom.maxPanY)
            )
            zoomCoordinator.syncImmediate(zoomCoordinator.targetZoom, clampedPan)
        }

        val snap = zoomCoordinator.snapshot()
        val zoomChanged = abs(snap.targetZoom - current.zoomScale) > 0.005f
        if (zoomChanged) {
            visiblePageNormalizedRects = emptyMap()
        }
        val bounds = PdfFocalZoomMath.computeCrossAxisPanBounds(
            metrics = metrics,
            zoomScale = snap.targetZoom,
            focusPageIndex = clamped
        )

        // Clear stale selection belonging to another page when explicitly jumping pages
        val nextSelection = if (current.textSelection != null &&
            current.textSelection.pageIndex != clamped
        ) {
            null
        } else {
            current.textSelection
        }

        val scrollReq = PdfScrollToPageRequest(
            nonce = scrollRequestCounter.incrementAndGet(),
            pageIndex = clamped,
            focusBox = focusBox,
            animate = animateScroll
        )
        if (clamped != lastDominantPageIndex) {
            scrollDirectionHint = if (clamped > lastDominantPageIndex) 1 else -1
            lastDominantPageIndex = clamped
        }
        val expectedVisible = computeExpectedVisiblePagesForLayout(
            mode = current.pageLayoutMode,
            anchorPageIndex = clamped,
            pageCount = current.pageCount
        )
        visiblePageIndices = expectedVisible

        val updated = current.copy(
            currentPageIndex = clamped,
            renderedBitmap = cachedPreview?.bitmap ?: current.renderedBitmap,
            renderedBitmapPageIndex = if (cachedPreview != null) clamped else current.renderedBitmapPageIndex,
            renderedWidthPx = cachedPreview?.bitmap?.width ?: current.renderedWidthPx,
            pageWidthPoints = geom.widthPoints,
            pageHeightPoints = geom.heightPoints,
            pageRotationDegrees = geom.rotationDegrees,
            pageCropSignature = geom.cropSignature,
            zoomScale = snap.targetZoom,
            displayZoomScale = snap.displayZoom,
            panOffset = snap.targetPan,
            displayPanOffset = snap.displayPan,
            panBounds = bounds,
            animateNextTransform = false,
            visibleTiles = if (current.pageLayoutMode == PdfPageLayoutMode.SINGLE_PAGE || zoomChanged) {
                emptyList()
            } else {
                current.pageTiles[clamped].orEmpty()
            },
            pageTiles = if (zoomChanged) emptyMap() else current.pageTiles,
            tileQualityBucket = if (current.pageLayoutMode == PdfPageLayoutMode.SINGLE_PAGE || zoomChanged) 0 else current.tileQualityBucket,
            tileEffectiveFullWidthPx = if (current.pageLayoutMode == PdfPageLayoutMode.SINGLE_PAGE || zoomChanged) 0 else current.tileEffectiveFullWidthPx,
            isRenderingTiles = false,
            isRenderingHighRes = cachedPreview == null && current.renderedBitmap != null,
            isRenderingPage = cachedPreview == null && current.renderedBitmap == null,
            textSelection = nextSelection,
            selectionClearGeneration = if (nextSelection == null && current.textSelection != null) {
                current.selectionClearGeneration + 1L
            } else {
                current.selectionClearGeneration
            },
            scrollRequest = scrollReq
        )
        _uiState.value = updated

        val window = PdfPageLayoutMath.computePrefetchWindow(
            visiblePages = expectedVisible,
            pageCount = updated.pageCount,
            radius = if (updated.pageLayoutMode == PdfPageLayoutMode.SINGLE_PAGE) 0 else 1
        )
        requestPagesForWindow(
            targetPages = window,
            explicitVisiblePages = expectedVisible
        )

        if (focusBox != null && updated.pageLayoutMode == PdfPageLayoutMode.SINGLE_PAGE && cachedPreview != null) {
            applyFocusBoxInSinglePage(updated, focusBox)
        } else if (cachedPreview != null && shouldScheduleTilesForState(updated)) {
            scheduleProgressiveTiles(updated, debounceMs = 20L)
        }
    }

    // --- Authoritative Pinch, Pan & Zoom Controls ---

    fun beginPinchSession(
        pointerIdA: Long,
        ax: Float,
        ay: Float,
        pointerIdB: Long,
        bx: Float,
        by: Float,
        currentPrimaryScrollPosition: PdfPrimaryScrollPosition? = null
    ) {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        val metrics = buildLayoutMetrics(current)
        zoomCoordinator.updateLayoutMetrics(metrics)
        val scrollPos = currentPrimaryScrollPosition ?: observedPrimaryScrollPosition
        observedPrimaryScrollPosition = scrollPos
        zoomCoordinator.beginPinchSession(
            pointerIdA = pointerIdA,
            ax = ax,
            ay = ay,
            pointerIdB = pointerIdB,
            bx = bx,
            by = by,
            currentPrimaryScrollPosition = scrollPos
        )
        val snap = zoomCoordinator.snapshot()
        _uiState.value = current.copy(
            isPinchActive = true,
            zoomScale = snap.targetZoom,
            displayZoomScale = snap.displayZoom,
            panOffset = snap.targetPan,
            displayPanOffset = snap.displayPan,
            animateNextTransform = false
        )
    }

    fun updatePinchSession(
        pointerIdA: Long,
        ax: Float,
        ay: Float,
        pointerIdB: Long,
        bx: Float,
        by: Float
    ) {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        val metrics = buildLayoutMetrics(current)
        zoomCoordinator.updateLayoutMetrics(metrics)
        val snap = zoomCoordinator.updatePinchSession(pointerIdA, ax, ay, pointerIdB, bx, by)
        val nextFitMode = if (abs(snap.targetZoom - PdfViewportCalculator.DEFAULT_ZOOM) < 0.005f) {
            PdfFitMode.FIT_PAGE
        } else {
            PdfFitMode.CUSTOM
        }
        val bounds = PdfFocalZoomMath.computeCrossAxisPanBounds(
            metrics = metrics,
            zoomScale = snap.targetZoom,
            focusPageIndex = current.currentPageIndex
        )
        // NOTE: Never clears textSelection during pinch zoom!
        val updated = current.copy(
            isPinchActive = true,
            zoomScale = snap.targetZoom,
            displayZoomScale = snap.displayZoom,
            fitMode = nextFitMode,
            panOffset = snap.targetPan,
            displayPanOffset = snap.displayPan,
            panBounds = bounds,
            animateNextTransform = false
        )
        _uiState.value = updated
    }

    fun endPinchSession() {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        val snap = zoomCoordinator.endPinchSession()
        val updated = current.copy(
            isPinchActive = false,
            zoomScale = snap.targetZoom,
            displayZoomScale = snap.displayZoom,
            panOffset = snap.targetPan,
            displayPanOffset = snap.displayPan,
            animateNextTransform = false
        )
        applyViewportChangeAndScheduleTiles(updated, debounceMs = highResDebounceMs)
    }

    /**
     * Advances the smooth display zoom/pan/scroll interpolation by [dtSeconds] toward the
     * authoritative target without overshoot or oscillation. Called from Compose's `withFrameNanos` loop.
     */
    fun stepZoomFrame(dtSeconds: Float): Boolean {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return false
        val prevZoom = zoomCoordinator.displayZoom
        val prevPan = zoomCoordinator.displayPan
        val prevScrollPos = zoomCoordinator.displayPrimaryScrollPosition
        val stillMoving = zoomCoordinator.stepFrame(dtSeconds)
        val snap = zoomCoordinator.snapshot()

        val scrollChanged = snap.hasPrimaryScrollUpdate &&
            current.pageLayoutMode != PdfPageLayoutMode.SINGLE_PAGE &&
            (snap.displayPrimaryScrollPosition != prevScrollPos ||
                abs(snap.displayZoom - prevZoom) > 0.0001f)

        if (abs(snap.displayZoom - prevZoom) > 0.0001f ||
            abs(snap.displayPan.x - prevPan.x) > 0.05f ||
            abs(snap.displayPan.y - prevPan.y) > 0.05f ||
            abs(current.displayZoomScale - snap.displayZoom) > 0.0001f ||
            current.displayPanOffset != snap.displayPan ||
            scrollChanged
        ) {
            val nextScrollTarget = if (scrollChanged) {
                observedPrimaryScrollPosition = snap.displayPrimaryScrollPosition
                PdfFocalScrollTarget(
                    itemIndex = snap.displayPrimaryScrollPosition.firstVisibleItemIndex,
                    itemScrollOffsetPx = snap.displayPrimaryScrollPosition.firstVisibleItemScrollOffsetPx,
                    nonce = focalScrollNonceCounter.incrementAndGet()
                )
            } else {
                current.focalScrollTarget
            }
            _uiState.value = current.copy(
                displayZoomScale = snap.displayZoom,
                displayPanOffset = snap.displayPan,
                isPinchActive = snap.isPinchActive,
                focalScrollTarget = nextScrollTarget
            )
        }
        return stillMoving
    }

    /**
     * Applies single-finger panning in viewport-local pixels. Returns the consumed `(dx, dy)` so
     * continuous scroll layouts can pass unconsumed cross-page deltas to LazyColumn/LazyRow.
     * Never clears active text selection.
     */
    fun onSingleFingerPan(deltaX: Float, deltaY: Float): Pair<Float, Float> {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return 0f to 0f
        if (current.isPinchActive) return 0f to 0f

        zoomCoordinator.updateLayoutMetrics(buildLayoutMetrics(current))
        val (consumedX, consumedY) = zoomCoordinator.applySingleFingerPan(deltaX, deltaY)
        if (abs(consumedX) > 0.05f || abs(consumedY) > 0.05f) {
            val snap = zoomCoordinator.snapshot()
            val updated = current.copy(
                panOffset = snap.targetPan,
                displayPanOffset = snap.displayPan,
                animateNextTransform = false
            )
            applyViewportChangeAndScheduleTiles(updated, debounceMs = highResDebounceMs)
        }
        return consumedX to consumedY
    }

    fun zoomIn() {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        val nextZoom = PdfViewportCalculator.nextZoomInScale(current.zoomScale)
        setZoom(scale = nextZoom, fitMode = PdfFitMode.CUSTOM, animate = true)
    }

    fun zoomOut() {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        val nextZoom = PdfViewportCalculator.nextZoomOutScale(current.zoomScale)
        setZoom(
            scale = nextZoom,
            fitMode = if (abs(nextZoom - PdfViewportCalculator.DEFAULT_ZOOM) < 0.005f) {
                PdfFitMode.FIT_PAGE
            } else {
                PdfFitMode.CUSTOM
            },
            animate = true
        )
    }

    fun resetZoom() = fitToPage()

    fun fitToPage() {
        setZoom(
            scale = PdfViewportCalculator.DEFAULT_ZOOM,
            fitMode = PdfFitMode.FIT_PAGE,
            panOverride = PdfPanOffset.Zero,
            animate = true
        )
    }

    fun fitToWidth() {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        val metrics = buildLayoutMetrics(current)
        val fitTarget = PdfViewportCalculator.calculateFitWidthTarget(
            metrics = metrics,
            focusPageIndex = current.currentPageIndex
        )
        setZoom(
            scale = fitTarget.zoomScale,
            fitMode = PdfFitMode.FIT_WIDTH,
            panOverride = fitTarget.panOffset,
            animate = true
        )
    }

    fun onDoubleTap(
        tapX: Float,
        tapY: Float,
        currentPrimaryScrollPosition: PdfPrimaryScrollPosition? = null
    ) {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        val isCurrentlyZoomed = current.zoomScale > PdfViewportCalculator.DEFAULT_ZOOM + 0.08f
        val targetZoom = if (isCurrentlyZoomed) {
            PdfViewportCalculator.DEFAULT_ZOOM
        } else {
            PdfViewportCalculator.DOUBLE_TAP_ZOOM
        }
        val mode = if (targetZoom == PdfViewportCalculator.DEFAULT_ZOOM) {
            PdfFitMode.FIT_PAGE
        } else {
            PdfFitMode.CUSTOM
        }
        val metrics = buildLayoutMetrics(current)
        zoomCoordinator.updateLayoutMetrics(metrics)
        val scrollPos = currentPrimaryScrollPosition ?: observedPrimaryScrollPosition
        observedPrimaryScrollPosition = scrollPos

        val snap = if (isCurrentlyZoomed && current.pageLayoutMode == PdfPageLayoutMode.SINGLE_PAGE) {
            zoomCoordinator.setDiscreteTarget(targetZoom, PdfPanOffset.Zero)
        } else {
            zoomCoordinator.setDiscreteFocalTarget(
                zoom = targetZoom,
                focalX = tapX,
                focalY = tapY,
                currentPrimaryScrollPosition = scrollPos,
                animate = true
            )
        }
        val bounds = PdfFocalZoomMath.computeCrossAxisPanBounds(
            metrics = metrics,
            zoomScale = snap.targetZoom,
            focusPageIndex = current.currentPageIndex
        )
        val updated = current.copy(
            zoomScale = snap.targetZoom,
            displayZoomScale = snap.displayZoom,
            fitMode = mode,
            panOffset = snap.targetPan,
            displayPanOffset = snap.displayPan,
            panBounds = bounds,
            animateNextTransform = true
        )
        applyViewportChangeAndScheduleTiles(updated, debounceMs = highResDebounceMs)
    }

    /**
     * Legacy programmatic transform entry point retained for existing unit/Robolectric callers.
     * Routes cleanly through [zoomCoordinator] with focal-point preservation.
     */
    fun onGestureTransform(
        panDeltaX: Float,
        panDeltaY: Float,
        zoomFactor: Float,
        focalXInViewport: Float = Float.NaN,
        focalYInViewport: Float = Float.NaN
    ) {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        val hasZoomChange = zoomFactor > 0f && abs(zoomFactor - 1f) > 0.0005f
        val requestedZoom = if (hasZoomChange) {
            PdfViewportCalculator.clampZoom(current.zoomScale * zoomFactor)
        } else {
            current.zoomScale
        }
        val (nextZoom, nextPan) = if (hasZoomChange) {
            val focalX = if (focalXInViewport.isFinite()) focalXInViewport else current.viewportWidthPx * 0.5f
            val focalY = if (focalYInViewport.isFinite()) focalYInViewport else current.viewportHeightPx * 0.5f
            PdfViewportCalculator.computeFocalPointZoomPan(
                currentZoom = current.zoomScale,
                targetZoom = requestedZoom,
                currentPan = current.panOffset,
                panDeltaX = panDeltaX,
                panDeltaY = panDeltaY,
                focalXInViewport = focalX,
                focalYInViewport = focalY,
                viewportWidthPx = current.viewportWidthPx,
                viewportHeightPx = current.viewportHeightPx,
                pageWidthPts = current.pageWidthPoints,
                pageHeightPts = current.pageHeightPoints
            )
        } else {
            current.zoomScale to PdfPanOffset(
                x = current.panOffset.x + panDeltaX,
                y = current.panOffset.y + panDeltaY
            )
        }

        val metrics = buildLayoutMetrics(current)
        zoomCoordinator.updateLayoutMetrics(metrics)
        zoomCoordinator.syncImmediate(nextZoom, nextPan)
        val snap = zoomCoordinator.snapshot()

        val nextFitMode = if (snap.targetZoom != current.zoomScale) {
            if (abs(snap.targetZoom - PdfViewportCalculator.DEFAULT_ZOOM) < 0.005f) {
                PdfFitMode.FIT_PAGE
            } else {
                PdfFitMode.CUSTOM
            }
        } else {
            current.fitMode
        }

        val bounds = PdfFocalZoomMath.computeCrossAxisPanBounds(
            metrics = metrics,
            zoomScale = snap.targetZoom,
            focusPageIndex = current.currentPageIndex
        )

        if (snap.targetZoom == current.zoomScale && snap.targetPan == current.panOffset) return
        if (abs(snap.targetZoom - current.zoomScale) > 0.005f) {
            visiblePageNormalizedRects = emptyMap()
        }

        val updated = current.copy(
            zoomScale = snap.targetZoom,
            displayZoomScale = snap.displayZoom,
            fitMode = nextFitMode,
            panOffset = snap.targetPan,
            displayPanOffset = snap.displayPan,
            panBounds = bounds,
            animateNextTransform = false
        )
        applyViewportChangeAndScheduleTiles(updated, debounceMs = highResDebounceMs)
    }

    fun panBy(deltaX: Float, deltaY: Float) {
        onGestureTransform(panDeltaX = deltaX, panDeltaY = deltaY, zoomFactor = 1f)
    }

    fun setZoom(
        scale: Float,
        fitMode: PdfFitMode = PdfFitMode.CUSTOM,
        panOverride: PdfPanOffset? = null,
        animate: Boolean = false
    ) {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        val clampedZoom = PdfViewportCalculator.clampZoom(scale)
        val metrics = buildLayoutMetrics(current)
        zoomCoordinator.updateLayoutMetrics(metrics)

        val snap = if (panOverride != null) {
            if (animate) {
                zoomCoordinator.setDiscreteTarget(clampedZoom, panOverride)
            } else {
                zoomCoordinator.syncImmediate(clampedZoom, panOverride)
                zoomCoordinator.snapshot()
            }
        } else {
            zoomCoordinator.setDiscreteFocalTarget(
                zoom = clampedZoom,
                focalX = current.viewportWidthPx * 0.5f,
                focalY = current.viewportHeightPx * 0.5f,
                currentPrimaryScrollPosition = observedPrimaryScrollPosition,
                animate = animate
            )
        }
        val bounds = PdfFocalZoomMath.computeCrossAxisPanBounds(
            metrics = metrics,
            zoomScale = snap.targetZoom,
            focusPageIndex = current.currentPageIndex
        )
        if (abs(snap.targetZoom - current.zoomScale) > 0.005f) {
            visiblePageNormalizedRects = emptyMap()
        }

        val immediateScrollTarget = if (!animate &&
            snap.hasPrimaryScrollUpdate &&
            current.pageLayoutMode != PdfPageLayoutMode.SINGLE_PAGE
        ) {
            observedPrimaryScrollPosition = snap.displayPrimaryScrollPosition
            PdfFocalScrollTarget(
                itemIndex = snap.displayPrimaryScrollPosition.firstVisibleItemIndex,
                itemScrollOffsetPx = snap.displayPrimaryScrollPosition.firstVisibleItemScrollOffsetPx,
                nonce = focalScrollNonceCounter.incrementAndGet()
            )
        } else {
            current.focalScrollTarget
        }

        val updated = current.copy(
            zoomScale = snap.targetZoom,
            displayZoomScale = snap.displayZoom,
            fitMode = fitMode,
            panOffset = snap.targetPan,
            displayPanOffset = snap.displayPan,
            panBounds = bounds,
            animateNextTransform = animate,
            focalScrollTarget = immediateScrollTarget
        )
        applyViewportChangeAndScheduleTiles(updated, debounceMs = highResDebounceMs)
    }

    // --- Geometry-Accurate Custom Text Selection ---

    fun selectWordAt(pageIndex: Int, normX: Float, normY: Float): Boolean {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return false
        val layer = current.pageTextLayers[pageIndex] ?: return false
        val selection = PdfTextSelectionHelper.selectWordAt(layer, normX, normY) ?: return false
        _uiState.value = current.copy(textSelection = selection)
        return true
    }

    fun updateSelectionHandle(
        isStartHandle: Boolean,
        pageIndex: Int,
        normX: Float,
        normY: Float,
        fixedAnchorUnitIndex: Int? = null
    ) {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        val active = current.textSelection ?: return
        if (active.pageIndex != pageIndex) return
        val layer = current.pageTextLayers[pageIndex] ?: return
        val hitUnit = PdfTextSelectionHelper.hitTestSelectionUnit(layer, normX, normY) ?: return

        val (newAnchor, newFocus) = if (fixedAnchorUnitIndex != null) {
            fixedAnchorUnitIndex to hitUnit.unitIndex
        } else if (isStartHandle) {
            // Dragging start handle keeps the current end unit anchored
            active.range.endUnitIndex to hitUnit.unitIndex
        } else {
            // Dragging end handle keeps the current start unit anchored
            active.range.startUnitIndex to hitUnit.unitIndex
        }
        val updatedSelection = PdfTextSelectionHelper.buildSelectionForUnitRange(
            layer = layer,
            anchorUnitIndex = newAnchor,
            focusUnitIndex = newFocus
        ) ?: return
        if (updatedSelection != active) {
            _uiState.value = current.copy(textSelection = updatedSelection)
        }
    }

    /**
     * Records live normalized visible sub-rects `[0..1]` for pages currently positioned inside the
     * viewport so continuous vertical/horizontal/spread layouts sharpen the exact scrolled region
     * at high zoom levels.
     */
    fun onVisiblePageRectsUpdated(
        rects: Map<Int, OcrBoundingBox>
    ) {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        val prevCurrent = visiblePageNormalizedRects[current.currentPageIndex]
        visiblePageNormalizedRects = rects
        if (current.pageLayoutMode == PdfPageLayoutMode.SINGLE_PAGE) return
        if (current.isPinchActive || !shouldScheduleTilesForState(current)) return
        // Never cancel an active tile render job from an automatic layout positioning callback!
        if (tileRenderJob?.isActive == true) return

        val nextCurrent = rects[current.currentPageIndex] ?: return
        val shifted = prevCurrent == null ||
            abs(nextCurrent.left - prevCurrent.left) > 0.12f ||
            abs(nextCurrent.top - prevCurrent.top) > 0.12f ||
            abs(nextCurrent.right - prevCurrent.right) > 0.12f ||
            abs(nextCurrent.bottom - prevCurrent.bottom) > 0.12f
        if (shifted) {
            applyViewportChangeAndScheduleTiles(current, debounceMs = highResDebounceMs)
        }
    }

    fun selectAllTextOnPage(pageIndex: Int? = null): Boolean {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return false
        val targetPage = pageIndex ?: current.textSelection?.pageIndex ?: current.currentPageIndex
        val layer = current.pageTextLayers[targetPage] ?: return false
        val selection = PdfTextSelectionHelper.selectAllOnPage(layer) ?: return false
        _uiState.value = current.copy(textSelection = selection)
        return true
    }

    fun clearTextSelection() {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        if (current.textSelection == null) return
        _uiState.value = current.copy(
            textSelection = null,
            selectionClearGeneration = current.selectionClearGeneration + 1L
        )
    }

    /** Alias retained for backward compatibility. */
    fun clearNativeTextSelection() = clearTextSelection()

    fun copySelectedTextToClipboard(context: Context): Boolean {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return false
        val text = current.textSelection?.selectedText?.takeIf { it.isNotEmpty() } ?: return false
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager ?: return false
        clipboard.setPrimaryClip(ClipData.newPlainText("Selected PDF text", text))
        _uiState.value = current.copy(
            feedbackMessage = "Copied ${text.length} characters",
            isFeedbackError = false
        )
        return true
    }

    fun searchSelectedText() {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        val selected = current.textSelection?.selectedText?.trim().orEmpty()
        if (selected.isEmpty()) return
        val query = selected.replace(Regex("\\s+"), " ").take(120)
        _uiState.value = current.copy(
            isSearchVisible = true,
            isThumbnailsVisible = false,
            isMarkupPanelVisible = false,
            searchQuery = query
        )
        if (cachedPageTexts != null || cachedPageLayers != null) {
            applySearchOnCachedText(query)
        } else {
            prepareTextExtractionAndSearch(query)
        }
    }

    fun shareSelectedText(context: Context): Boolean {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return false
        val text = current.textSelection?.selectedText?.takeIf { it.isNotEmpty() } ?: return false
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, text)
        }
        val chooser = Intent.createChooser(sendIntent, "Share selected text").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        return runCatching {
            context.startActivity(chooser)
            true
        }.getOrDefault(false)
    }

    // --- Toolbar Panels: Search, Thumbnails, Markup ---

    fun toggleSearchPanel(visible: Boolean? = null) {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        val nextVisible = visible ?: !current.isSearchVisible
        _uiState.value = current.copy(
            isSearchVisible = nextVisible,
            isThumbnailsVisible = if (nextVisible) false else current.isThumbnailsVisible,
            isMarkupPanelVisible = if (nextVisible) false else current.isMarkupPanelVisible
        )
        if (nextVisible && cachedPageTexts == null && !isExtractingText) {
            prepareTextExtractionAndSearch(current.searchQuery)
        }
    }

    fun updateSearchQuery(query: String) {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        _uiState.value = current.copy(
            searchQuery = query,
            isSearchVisible = true
        )
        if (cachedPageTexts != null || cachedPageLayers != null) {
            applySearchOnCachedText(query)
        } else {
            prepareTextExtractionAndSearch(query)
        }
    }

    fun nextSearchMatch() {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        val results = current.searchState as? PdfSearchState.Results ?: return
        if (results.matches.isEmpty()) return
        val nextIdx = (results.activeMatchIndex + 1) % results.matches.size
        selectSearchMatch(nextIdx)
    }

    fun previousSearchMatch() {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        val results = current.searchState as? PdfSearchState.Results ?: return
        if (results.matches.isEmpty()) return
        val prevIdx = (results.activeMatchIndex - 1 + results.matches.size) % results.matches.size
        selectSearchMatch(prevIdx)
    }

    fun selectSearchMatch(matchIndex: Int) {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        val results = current.searchState as? PdfSearchState.Results ?: return
        val match = results.matches.getOrNull(matchIndex) ?: return
        _uiState.value = current.copy(
            searchState = results.copy(activeMatchIndex = matchIndex)
        )
        focusOnSearchMatch(match)
    }

    /**
     * Called by Compose once preview bitmaps are committed so evicted bitmaps are recycled strictly
     * after Compose stops referencing them.
     */
    fun onBitmapCommittedInUi(activeBitmap: Bitmap?) {
        val set = if (activeBitmap != null) setOf(activeBitmap) else emptySet()
        previewCache.onPreviewsCommittedInUi(set)
    }

    fun onPreviewsCommittedInUi(activeBitmaps: Set<Bitmap>) {
        previewCache.onPreviewsCommittedInUi(activeBitmaps)
    }

    fun onTilesCommittedInUi(activeTileBitmaps: Set<Bitmap>) {
        tileCache.onTilesCommittedInUi(activeTileBitmaps)
    }

    private fun focusOnSearchMatch(match: PdfTextMatch) {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        val targetBox = match.primaryBoundingBox

        if (current.pageLayoutMode != PdfPageLayoutMode.SINGLE_PAGE) {
            // In continuous/spread/horizontal modes, scroll directly to the match's page & box
            goToPage(
                pageIndex = match.pageIndex,
                focusBox = targetBox,
                animateScroll = true
            )
            return
        }

        if (match.pageIndex != current.currentPageIndex) {
            pendingFocusBoxForPage = targetBox?.let { match.pageIndex to it }
            goToPage(match.pageIndex, focusBox = targetBox)
            return
        }

        if (targetBox != null) {
            applyFocusBoxInSinglePage(current, targetBox)
        }
    }

    private fun applyFocusBoxInSinglePage(
        current: PdfViewerUiState.Ready,
        targetBox: OcrBoundingBox
    ) {
        val (targetZoom, targetPan) = PdfViewportCalculator.computeFocusTargetForBox(
            targetBox = targetBox,
            currentZoom = current.zoomScale,
            viewportWidthPx = current.viewportWidthPx,
            viewportHeightPx = current.viewportHeightPx,
            pageWidthPts = current.pageWidthPoints,
            pageHeightPts = current.pageHeightPoints
        )
        setZoom(
            scale = targetZoom,
            fitMode = PdfFitMode.CUSTOM,
            panOverride = targetPan,
            animate = true
        )
    }

    fun toggleThumbnailsSheet(visible: Boolean? = null) {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        val nextVisible = visible ?: !current.isThumbnailsVisible
        _uiState.value = current.copy(
            isThumbnailsVisible = nextVisible,
            isMarkupPanelVisible = if (nextVisible) false else current.isMarkupPanelVisible
        )
    }

    fun toggleMarkupPanel(visible: Boolean? = null) {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        val nextVisible = visible ?: !current.isMarkupPanelVisible
        val latestTool = container.toolRegistry.getById(Phase1ToolCatalog.TOOL_ANNOTATE_PDF)
        _uiState.value = current.copy(
            isMarkupPanelVisible = nextVisible,
            annotateToolDefinition = latestTool,
            isThumbnailsVisible = if (nextVisible) false else current.isThumbnailsVisible
        )
    }

    // --- Three-Dot More Menu Actions ---

    fun toggleFavorite() {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        val doc = current.document ?: return
        val nextFavorite = !doc.isFavorite
        viewModelScope.launch {
            container.documentRepository.setFavorite(doc.id, nextFavorite)
            val latest = _uiState.value as? PdfViewerUiState.Ready ?: return@launch
            _uiState.value = latest.copy(
                document = doc.copy(isFavorite = nextFavorite),
                feedbackMessage = if (nextFavorite) "Added to favourites" else "Removed from favourites",
                isFeedbackError = false
            )
        }
    }

    fun openRenameDialog() {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        _uiState.value = current.copy(
            isRenameDialogVisible = true,
            renameFallbackPrompt = null
        )
    }

    fun dismissRenameDialog() {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        _uiState.value = current.copy(isRenameDialogVisible = false)
    }

    fun dismissRenameFallbackPrompt() {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        _uiState.value = current.copy(renameFallbackPrompt = null)
    }

    fun renameCurrentDocument(requestedName: String) {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        viewModelScope.launch {
            when (val renameResult = container.pdfWorkspaceActions.renameDocument(current.uriReference, requestedName)) {
                is PdfRenameResult.Renamed -> {
                    val now = System.currentTimeMillis()
                    val newUri = renameResult.newUriReference
                    val newName = renameResult.newFileName

                    if (newUri != activeUriReference) {
                        tileCache.evictDocument(activeUriReference)
                        previewCache.evictDocument(activeUriReference)
                        engine.open(newUri)
                        activeUriReference = newUri
                    }

                    val existingDoc = current.document
                    val updatedDoc = if (existingDoc != null) {
                        container.documentRepository.updateDocumentNameAndUri(
                            id = existingDoc.id,
                            newFileName = newName,
                            newUriReference = newUri,
                            modifiedAtEpochMs = now
                        )
                        existingDoc.copy(
                            uriReference = newUri,
                            metadata = existingDoc.metadata.copy(
                                fileName = newName,
                                lastModifiedEpochMs = now
                            )
                        )
                    } else {
                        val created = DocumentItem(
                            id = UUID.nameUUIDFromBytes(newUri.toByteArray()).toString(),
                            uriReference = newUri,
                            metadata = DocumentMetadata(
                                fileName = newName,
                                sizeBytes = 0L,
                                mimeType = "application/pdf",
                                type = DocumentType.PDF,
                                lastModifiedEpochMs = now,
                                pageCount = current.pageCount
                            ),
                            source = DocumentSource.LOCAL_SAF,
                            isFavorite = false,
                            lastOpenedEpochMs = now,
                            addedEpochMs = now,
                            hasPersistedAccess = true
                        )
                        container.documentRepository.upsertDocument(created)
                        activeDocumentId = created.id
                        created
                    }

                    container.activityRepository.recordActivity(
                        WorkspaceActivity(
                            id = UUID.randomUUID().toString(),
                            type = ActivityType.DOCUMENT_RENAMED,
                            title = "Renamed PDF to $newName",
                            detail = "${current.pageCount} pages",
                            timestampEpochMs = now
                        )
                    )

                    val latest = _uiState.value as? PdfViewerUiState.Ready ?: return@launch
                    _uiState.value = latest.copy(
                        document = updatedDoc,
                        uriReference = newUri,
                        isRenameDialogVisible = false,
                        renameFallbackPrompt = null,
                        feedbackMessage = "Renamed to $newName",
                        isFeedbackError = false
                    )
                }

                is PdfRenameResult.UnsupportedByProvider -> {
                    val latest = _uiState.value as? PdfViewerUiState.Ready ?: return@launch
                    _uiState.value = latest.copy(
                        isRenameDialogVisible = false,
                        renameFallbackPrompt = renameResult
                    )
                }

                is PdfRenameResult.Failed -> {
                    val latest = _uiState.value as? PdfViewerUiState.Ready ?: return@launch
                    _uiState.value = latest.copy(
                        feedbackMessage = renameResult.message,
                        isFeedbackError = true
                    )
                }
            }
        }
    }

    fun saveCopyToUri(destinationUri: Uri, targetDisplayName: String? = null) {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        viewModelScope.launch {
            val exportResult = container.pdfWorkspaceActions.saveCopyToDestinationUri(
                sourceUriReference = current.uriReference,
                destinationUri = destinationUri
            )
            val latest = _uiState.value as? PdfViewerUiState.Ready ?: return@launch
            exportResult.onSuccess { bytesWritten ->
                val now = System.currentTimeMillis()
                val label = targetDisplayName ?: latest.document?.metadata?.fileName ?: "PDF Copy"
                container.activityRepository.recordActivity(
                    WorkspaceActivity(
                        id = UUID.randomUUID().toString(),
                        type = ActivityType.DOCUMENT_COPIED,
                        title = "Saved PDF copy: $label",
                        detail = "$bytesWritten bytes verified",
                        timestampEpochMs = now
                    )
                )
                _uiState.value = latest.copy(
                    renameFallbackPrompt = null,
                    feedbackMessage = "Saved a copy ($bytesWritten bytes)",
                    isFeedbackError = false
                )
            }.onFailure { err ->
                _uiState.value = latest.copy(
                    feedbackMessage = err.message ?: "Failed to save a copy.",
                    isFeedbackError = true
                )
            }
        }
    }

    fun printDocument(activityContext: Context) {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        val docName = current.document?.metadata?.fileName ?: "PageOrbit_Document.pdf"
        val printResult = container.pdfWorkspaceActions.printPdfDocument(
            activityContext = activityContext,
            uriReference = current.uriReference,
            documentName = docName,
            pageCount = current.pageCount
        )
        viewModelScope.launch {
            val latest = _uiState.value as? PdfViewerUiState.Ready ?: return@launch
            printResult.onSuccess {
                container.activityRepository.recordActivity(
                    WorkspaceActivity(
                        id = UUID.randomUUID().toString(),
                        type = ActivityType.DOCUMENT_PRINTED,
                        title = "Sent $docName to Android Print spooler",
                        detail = "${latest.pageCount} pages",
                        timestampEpochMs = System.currentTimeMillis()
                    )
                )
                _uiState.value = latest.copy(
                    feedbackMessage = "Print dialog opened for $docName",
                    isFeedbackError = false
                )
            }.onFailure { err ->
                _uiState.value = latest.copy(
                    feedbackMessage = err.message ?: "Unable to start print job.",
                    isFeedbackError = true
                )
            }
        }
    }

    fun dismissFeedback() {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        if (current.feedbackMessage != null) {
            _uiState.value = current.copy(feedbackMessage = null, isFeedbackError = false)
        }
    }

    // --- Coalescing Prioritized Multi-Page Preview Rendering Queue (Phase 2.8) ---

    /**
     * Retries rendering a specific page that previously reported a per-page render error.
     */
    fun retryPageRender(pageIndex: Int) {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        if (pageIndex !in 0 until current.pageCount) return
        val clearedErrors = current.pageRenderErrors - pageIndex
        _uiState.value = current.copy(pageRenderErrors = clearedErrors)
        val visible = (visiblePageIndices + pageIndex).filterTo(LinkedHashSet()) { it in 0 until current.pageCount }
        requestPagesForWindow(
            targetPages = listOf(pageIndex) + visible.filter { it != pageIndex },
            explicitVisiblePages = visible,
            forceRetryPages = setOf(pageIndex)
        )
    }

    private fun computeExpectedVisiblePagesForLayout(
        mode: PdfPageLayoutMode,
        anchorPageIndex: Int,
        pageCount: Int
    ): Set<Int> {
        if (pageCount <= 0) return emptySet()
        val clamped = anchorPageIndex.coerceIn(0, pageCount - 1)
        return when (mode) {
            PdfPageLayoutMode.SINGLE_PAGE -> setOf(clamped)
            PdfPageLayoutMode.TWO_PAGE_SPREAD -> {
                val rows = PdfPageLayoutMath.computeSpreadRows(pageCount)
                val rowIdx = PdfPageLayoutMath.spreadRowIndexForPage(clamped, pageCount)
                val out = LinkedHashSet<Int>()
                rows.getOrNull(rowIdx)?.pageIndices?.let { out.addAll(it) }
                // On short documents / top of Two-Page Spread, cover page 0 and spread pair (1, 2)
                // are commonly visible simultaneously in the viewport.
                if (rowIdx == 0 && rows.size > 1) {
                    out.addAll(rows[1].pageIndices)
                }
                out
            }
            else -> setOf(clamped)
        }
    }

    private fun isWorkerOwnerLocked(sessionId: Long, workerGeneration: Long): Boolean =
        workerGeneration > 0L &&
            activeWorkerGeneration == workerGeneration &&
            activeWorkerSessionId == sessionId

    private fun releaseWorkerOwnershipLocked(sessionId: Long, workerGeneration: Long): Boolean {
        if (!isWorkerOwnerLocked(sessionId, workerGeneration)) return false
        inFlightPreviewPage = null
        inFlightPreviewWidthPx = 0
        isPreviewWorkerRunning = false
        activeWorkerGeneration = 0L
        previewRenderJob = null
        return true
    }

    private fun cancelAllDocumentWorkersLocked(): Long {
        val newSession = documentSessionCounter.incrementAndGet()
        val oldPreviewJob: Job?
        synchronized(previewQueueLock) {
            oldPreviewJob = previewRenderJob
            previewRenderJob = null
            isPreviewWorkerRunning = false
            activeWorkerSessionId = newSession
            activeWorkerGeneration = 0L
            pendingPreviewTargets.clear()
            forcedRetryPages.clear()
            inFlightPreviewPage = null
            inFlightPreviewWidthPx = 0
        }
        oldPreviewJob?.cancel()
        tileRenderJob?.cancel()
        tileRenderJob = null
        searchJob?.cancel()
        searchJob = null
        scrubberThumbnailJob?.cancel()
        scrubberThumbnailJob = null
        _scrubberPreviewState.value = PdfScrubberPreviewState()
        tileGenerationCounter.incrementAndGet()
        activeTileRenderCount = 0
        return newSession
    }

    private fun mergePreviewsWithVisibleFallbacks(
        uri: String,
        previousPreviews: Map<Int, PdfRenderedPage>,
        visiblePages: Set<Int>
    ): Map<Int, PdfRenderedPage> {
        val merged = LinkedHashMap(previewCache.snapshotForDocument(uri))
        for (visIdx in visiblePages) {
            val currentSnap = merged[visIdx]
            if (currentSnap == null || currentSnap.bitmap.isRecycled) {
                val fallback = previewCache.get(uri, visIdx)?.takeIf { !it.bitmap.isRecycled }
                    ?: previousPreviews[visIdx]?.takeIf { !it.bitmap.isRecycled }
                if (fallback != null) {
                    merged[visIdx] = fallback
                }
            }
        }
        return merged
    }

    /**
     * Merges incoming visible + adjacent + near-future page requests into the single per-document
     * coalescing worker queue without cancelling active visible-page renders.
     *
     * Priority order:
     * 1. Currently visible pages (dominant page first, then closest visible pages)
     * 2. Immediately adjacent pages (scroll-direction page first)
     * 3. Near-future scroll-direction pages
     * 4. Explicitly requested / retried pages
     */
    private fun requestPagesForWindow(
        targetPages: List<Int>,
        explicitVisiblePages: Set<Int> = visiblePageIndices,
        forceRetryPages: Set<Int> = emptySet()
    ) {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        if (targetPages.isEmpty() && explicitVisiblePages.isEmpty() && forceRetryPages.isEmpty()) return

        val uri = current.uriReference
        val sessionId = documentSessionCounter.get()
        val clampedVisible = explicitVisiblePages
            .filterTo(LinkedHashSet()) { it in 0 until current.pageCount }
            .ifEmpty { setOf(current.currentPageIndex.coerceIn(0, (current.pageCount - 1).coerceAtLeast(0))) }
        val clampedAdjacent = targetPages
            .filterTo(LinkedHashSet()) { it in 0 until current.pageCount && it !in clampedVisible }

        // Near-future scroll-direction page (1 step further ahead in scroll direction if available)
        val nearFuturePage = if (current.pageLayoutMode != PdfPageLayoutMode.SINGLE_PAGE) {
            val frontier = if (scrollDirectionHint >= 0) {
                (clampedVisible.maxOrNull() ?: current.currentPageIndex) + 2
            } else {
                (clampedVisible.minOrNull() ?: current.currentPageIndex) - 2
            }
            frontier.takeIf { it in 0 until current.pageCount && it !in clampedVisible && it !in clampedAdjacent }
        } else {
            null
        }
        val optionalPrefetchSet = if (nearFuturePage != null) setOf(nearFuturePage) else emptySet()

        // Pin strictly visible pages separately from adjacent and optional prefetch pages
        previewCache.setPinnedAndAdjacentPages(
            uriReference = uri,
            visiblePages = clampedVisible,
            adjacentPages = clampedAdjacent,
            dominantPageIndex = current.currentPageIndex,
            optionalPrefetchPages = optionalPrefetchSet
        )

        val candidatePages = LinkedHashSet<Int>().apply {
            addAll(clampedVisible)
            addAll(clampedAdjacent)
            if (nearFuturePage != null) add(nearFuturePage)
            addAll(forceRetryPages.filter { it in 0 until current.pageCount })
        }

        val reservedBudget = previewCache.reservedVisibleBudgetBytes()
        val currentPreviewBytes = previewCache.stats().currentBytes
        var upgradeRequestedThisPass = false
        var upgradeRejectedReason: String? = null
        val neededTargets = LinkedHashMap<Int, Int>()
        for (pageIdx in candidatePages) {
            val isVisible = pageIdx in clampedVisible
            val isDominant = pageIdx == current.currentPageIndex
            val geom = current.geometryForPage(pageIdx)
            val desiredWidth = PdfViewportCalculator.targetPreviewWidthPx(
                viewportWidthPx = current.viewportWidthPx,
                viewportHeightPx = current.viewportHeightPx,
                pageWidthPts = geom.widthPoints,
                pageHeightPts = geom.heightPoints,
                visiblePageCount = clampedVisible.size,
                isDominantPage = isDominant,
                isVisiblePage = isVisible,
                availablePreviewBudgetBytes = reservedBudget,
                layoutMode = current.pageLayoutMode,
                layoutDensity = current.layoutDensity
            )
            val expectedOutputW = PdfViewportCalculator.expectedPreviewOutputWidthPx(
                targetWidthPx = desiredWidth,
                pageWidthPts = geom.widthPoints,
                pageHeightPts = geom.heightPoints
            )
            val cached = previewCache.get(uri, pageIdx)
            val isForced = pageIdx in forceRetryPages
            val wasDownsampledUnderPressure = previewCache.isFallbackResolution(uri, pageIdx)
            val estUpgradeBytes = PdfViewportCalculator.estimatePreviewMemoryBytes(
                desiredWidth,
                geom.widthPoints,
                geom.heightPoints
            )
            val hasBudgetForUpgrade = !wasDownsampledUnderPressure ||
                (currentPreviewBytes + estUpgradeBytes <= reservedBudget) ||
                (isDominant && estUpgradeBytes <= reservedBudget)
            val widthBelowTarget = cached != null &&
                (cached.bitmap.width + PREVIEW_UPGRADE_THRESHOLD_PX < expectedOutputW)
            val wantsUpgrade = cached != null && isVisible && (widthBelowTarget || wasDownsampledUnderPressure)
            val needsUpgrade = wantsUpgrade && hasBudgetForUpgrade
            if (isDominant && wantsUpgrade) {
                if (hasBudgetForUpgrade) {
                    upgradeRequestedThisPass = true
                } else {
                    upgradeRejectedReason = "preview_budget_pressure_fallback_to_tiles"
                }
            }
            val hasUnresolvedError = pageIdx in current.pageRenderErrors && !isForced
            if ((cached == null && !hasUnresolvedError) || isForced || needsUpgrade) {
                neededTargets[pageIdx] = desiredWidth
            }
        }
        lastHighQualityUpgradeRequested = upgradeRequestedThisPass
        lastUpgradeDeferredReason = upgradeRejectedReason

        var queuedSnapshot: Set<Int> = emptySet()
        var workerJobToStart: Job? = null
        var sessionStillValid = true
        synchronized(previewQueueLock) {
            if (sessionId != documentSessionCounter.get()) {
                sessionStillValid = false
            } else {
                // Prune stale off-screen queued pages that are no longer visible, adjacent, or near-future
                val iter = pendingPreviewTargets.entries.iterator()
                while (iter.hasNext()) {
                    val entry = iter.next()
                    if (entry.key !in candidatePages && entry.key !in forcedRetryPages) {
                        iter.remove()
                    }
                }
                for ((pageIdx, desiredWidth) in neededTargets) {
                    if (pageIdx in forceRetryPages) {
                        forcedRetryPages.add(pageIdx)
                    }
                    // Coalesce with in-flight render only if in-flight render already satisfies desiredWidth
                    // and is not a forced retry; otherwise enqueue so the worker processes the upgrade/retry next.
                    if (inFlightPreviewPage == pageIdx &&
                        pageIdx !in forceRetryPages &&
                        desiredWidth <= inFlightPreviewWidthPx + PREVIEW_UPGRADE_THRESHOLD_PX
                    ) {
                        continue
                    }
                    val existingWidth = pendingPreviewTargets[pageIdx]
                    pendingPreviewTargets[pageIdx] = if (existingWidth != null) {
                        maxOf(existingWidth, desiredWidth)
                    } else {
                        desiredWidth
                    }
                }
                queuedSnapshot = buildSet {
                    inFlightPreviewPage?.let { add(it) }
                    addAll(pendingPreviewTargets.keys)
                }
                // Synchronized worker startup: allocate a unique workerGeneration, set active owner,
                // mark isPreviewWorkerRunning = true, and bind previewRenderJob atomically under
                // previewQueueLock before starting the LAZY coroutine outside the lock.
                if (pendingPreviewTargets.isNotEmpty() && !isPreviewWorkerRunning) {
                    workerJobToStart = preparePreviewWorkerLocked(uri = uri, sessionId = sessionId)
                }
            }
        }
        if (!sessionStillValid) return

        previewCache.setActivelyRenderingPages(uriReference = uri, renderingPages = queuedSnapshot)
        val cacheSnapshot = mergePreviewsWithVisibleFallbacks(
            uri = uri,
            previousPreviews = current.pagePreviews,
            visiblePages = clampedVisible
        )
        val activePreview = cacheSnapshot[current.currentPageIndex]
        _uiState.value = current.copy(
            pagePreviews = cacheSnapshot,
            renderingPageIndices = queuedSnapshot,
            renderedBitmap = activePreview?.bitmap ?: current.renderedBitmap,
            renderedBitmapPageIndex = if (activePreview != null) current.currentPageIndex else current.renderedBitmapPageIndex,
            renderedWidthPx = activePreview?.bitmap?.width ?: current.renderedWidthPx,
            isRenderingPage = current.renderedBitmap == null && current.currentPageIndex in queuedSnapshot,
            isRenderingHighRes = false
        )
        workerJobToStart?.start()
    }

    /**
     * Prepares a single per-document preview worker while holding [previewQueueLock].
     *
     * Ownership & concurrency invariants (Phase 2.8.1):
     * - Allocates a strictly monotonic unique [workerGeneration] distinct from [sessionId].
     * - Assigns [activeWorkerSessionId], [activeWorkerGeneration], [isPreviewWorkerRunning], and
     *   [previewRenderJob] atomically under [previewQueueLock] using [CoroutineStart.LAZY] so the
     *   caller starts the job immediately after releasing the lock.
     * - Every shared-state mutation and cleanup inside [runPreviewWorker] verifies ownership via
     *   [isWorkerOwnerLocked] under [previewQueueLock], ensuring a retired or stale worker can
     *   never interfere with a replacement worker or a new document session.
     */
    private fun preparePreviewWorkerLocked(uri: String, sessionId: Long): Job? {
        if (sessionId != documentSessionCounter.get()) return null
        val workerGeneration = previewWorkerGenerationCounter.incrementAndGet()
        activeWorkerSessionId = sessionId
        activeWorkerGeneration = workerGeneration
        isPreviewWorkerRunning = true
        val job = viewModelScope.launch(start = CoroutineStart.LAZY) {
            runPreviewWorker(
                uri = uri,
                sessionId = sessionId,
                workerGeneration = workerGeneration
            )
        }
        previewRenderJob = job
        return job
    }

    private suspend fun CoroutineScope.runPreviewWorker(
        uri: String,
        sessionId: Long,
        workerGeneration: Long
    ) {
        var relinquishedCleanly = false
        try {
            while (isActive && sessionId == documentSessionCounter.get()) {
                val live = _uiState.value as? PdfViewerUiState.Ready
                if (live == null || live.uriReference != uri) {
                    synchronized(previewQueueLock) {
                        releaseWorkerOwnershipLocked(sessionId, workerGeneration)
                    }
                    break
                }

                // Phase 1 poll under previewQueueLock: verify worker ownership first before touching any state.
                val initialPoll: PreviewWorkerPollResult = synchronized(previewQueueLock) {
                    when {
                        !isWorkerOwnerLocked(sessionId, workerGeneration) ->
                            PreviewWorkerPollResult.Stop(relinquishedCleanly = false)

                        sessionId != documentSessionCounter.get() -> {
                            releaseWorkerOwnershipLocked(sessionId, workerGeneration)
                            PreviewWorkerPollResult.Stop(relinquishedCleanly = false)
                        }

                        pendingPreviewTargets.isEmpty() -> {
                            inFlightPreviewPage = null
                            inFlightPreviewWidthPx = 0
                            PreviewWorkerPollResult.QueueEmpty
                        }

                        else -> {
                            val (pickedPage, width, isForced) = popNextPreviewTaskLocked(live.currentPageIndex)
                            PreviewWorkerPollResult.Task(pickedPage, width, isForced)
                        }
                    }
                }

                val task: PreviewWorkerPollResult.Task? = when (initialPoll) {
                    is PreviewWorkerPollResult.Task -> initialPoll
                    is PreviewWorkerPollResult.Stop -> {
                        relinquishedCleanly = initialPoll.relinquishedCleanly
                        null
                    }
                    PreviewWorkerPollResult.QueueEmpty -> {
                        // Queue was observed empty -> allow test hook to simulate a concurrent
                        // request arriving right as the worker prepares to terminate.
                        onPreviewWorkerPreparingToExitForTest?.invoke()

                        // Phase 2 atomic re-check under previewQueueLock before releasing ownership:
                        // claim newly arrived work if still owner; otherwise release ownership atomically.
                        val recheckPoll = synchronized(previewQueueLock) {
                            val latestLive = _uiState.value as? PdfViewerUiState.Ready
                            when {
                                !isWorkerOwnerLocked(sessionId, workerGeneration) ->
                                    PreviewWorkerPollResult.Stop(relinquishedCleanly = false)

                                !isActive ||
                                    sessionId != documentSessionCounter.get() ||
                                    latestLive == null ||
                                    latestLive.uriReference != uri -> {
                                    releaseWorkerOwnershipLocked(sessionId, workerGeneration)
                                    PreviewWorkerPollResult.Stop(relinquishedCleanly = false)
                                }

                                pendingPreviewTargets.isEmpty() -> {
                                    val released = releaseWorkerOwnershipLocked(sessionId, workerGeneration)
                                    PreviewWorkerPollResult.Stop(relinquishedCleanly = released)
                                }

                                else -> {
                                    val (pickedPage, width, isForced) = popNextPreviewTaskLocked(latestLive.currentPageIndex)
                                    PreviewWorkerPollResult.Task(pickedPage, width, isForced)
                                }
                            }
                        }
                        when (recheckPoll) {
                            is PreviewWorkerPollResult.Task -> recheckPoll
                            is PreviewWorkerPollResult.Stop -> {
                                relinquishedCleanly = recheckPoll.relinquishedCleanly
                                null
                            }
                            PreviewWorkerPollResult.QueueEmpty -> null
                        }
                    }
                }

                if (task == null) {
                    if (relinquishedCleanly) {
                        onPreviewWorkerAfterOwnershipReleasedBeforeFinallyForTest?.invoke(sessionId, workerGeneration)
                    }
                    break
                }

                val pageIdx = task.pageIndex
                val desiredWidthPx = task.desiredWidthPx
                val isForced = task.isForced

                val currentActiveSet: Set<Int>? = synchronized(previewQueueLock) {
                    if (!isWorkerOwnerLocked(sessionId, workerGeneration)) {
                        null
                    } else {
                        buildSet {
                            inFlightPreviewPage?.let { add(it) }
                            addAll(pendingPreviewTargets.keys)
                        }
                    }
                }
                if (currentActiveSet == null) break
                previewCache.setActivelyRenderingPages(uriReference = uri, renderingPages = currentActiveSet)

                // Skip duplicate render if cache already holds a valid preview matching requested quality
                val existingCached = previewCache.get(uri, pageIdx)
                val geomForCheck = live.geometryForPage(pageIdx)
                val expectedOutputW = PdfViewportCalculator.expectedPreviewOutputWidthPx(
                    targetWidthPx = desiredWidthPx,
                    pageWidthPts = geomForCheck.widthPoints,
                    pageHeightPts = geomForCheck.heightPoints
                )
                if (!isForced && existingCached != null &&
                    existingCached.bitmap.width + PREVIEW_UPGRADE_THRESHOLD_PX >= expectedOutputW
                ) {
                    val stillOwner = synchronized(previewQueueLock) {
                        if (isWorkerOwnerLocked(sessionId, workerGeneration)) {
                            if (inFlightPreviewPage == pageIdx) {
                                inFlightPreviewPage = null
                                inFlightPreviewWidthPx = 0
                            }
                            true
                        } else {
                            false
                        }
                    }
                    if (!stillOwner) break
                    publishPreviewQueueProgress(uri = uri, expectedSessionId = sessionId)
                    continue
                }

                val result = engine.renderPage(pageIdx, desiredWidthPx)
                val stillOwnerAfterRender = synchronized(previewQueueLock) {
                    if (isWorkerOwnerLocked(sessionId, workerGeneration)) {
                        if (inFlightPreviewPage == pageIdx) {
                            inFlightPreviewPage = null
                            inFlightPreviewWidthPx = 0
                        }
                        sessionId == documentSessionCounter.get()
                    } else {
                        false
                    }
                }
                if (!isActive || !stillOwnerAfterRender) {
                    result.getOrNull()?.bitmap?.let { stale ->
                        if (!stale.isRecycled) runCatching { stale.recycle() }
                    }
                    return
                }

                val gen = renderGenerationCounter.incrementAndGet()
                result.onSuccess { rendered ->
                    val activeQueued: Set<Int>? = synchronized(previewQueueLock) {
                        if (!isWorkerOwnerLocked(sessionId, workerGeneration) ||
                            sessionId != documentSessionCounter.get()
                        ) {
                            null
                        } else {
                            buildSet {
                                inFlightPreviewPage?.let { add(it) }
                                addAll(pendingPreviewTargets.keys)
                            }
                        }
                    }
                    val latest = _uiState.value as? PdfViewerUiState.Ready
                    if (activeQueued == null ||
                        latest == null ||
                        latest.uriReference != uri ||
                        sessionId != documentSessionCounter.get()
                    ) {
                        if (!rendered.bitmap.isRecycled) runCatching { rendered.bitmap.recycle() }
                        return@onSuccess
                    }

                    lastReportedRenderCount++
                    previewCache.put(uri, rendered)

                    val updatedGeoms = if (pageIdx in latest.pageGeometries.indices) {
                        latest.pageGeometries.toMutableList().apply {
                            this[pageIdx] = PdfPageGeometry(
                                pageIndex = pageIdx,
                                widthPoints = rendered.pageWidthPoints,
                                heightPoints = rendered.pageHeightPoints,
                                rotationDegrees = rendered.rotationDegrees,
                                cropSignature = rendered.cropSignature
                            )
                        }
                    } else {
                        latest.pageGeometries
                    }

                    previewCache.setActivelyRenderingPages(uriReference = uri, renderingPages = activeQueued)

                    val snapshot = mergePreviewsWithVisibleFallbacks(
                        uri = uri,
                        previousPreviews = latest.pagePreviews,
                        visiblePages = visiblePageIndices
                    )
                    val isCurrentPage = pageIdx == latest.currentPageIndex
                    val pendingFocus = if (isCurrentPage) {
                        pendingFocusBoxForPage?.takeIf { it.first == pageIdx }?.second
                    } else null
                    if (pendingFocus != null) {
                        pendingFocusBoxForPage = null
                    }

                    val currentPagePreview = snapshot[latest.currentPageIndex]
                    val nextState = latest.copy(
                        pageGeometries = updatedGeoms,
                        pagePreviews = snapshot,
                        renderingPageIndices = activeQueued,
                        pageRenderErrors = latest.pageRenderErrors - pageIdx,
                        renderedBitmap = currentPagePreview?.bitmap
                            ?: if (isCurrentPage) rendered.bitmap else latest.renderedBitmap,
                        renderedBitmapPageIndex = if (currentPagePreview != null || isCurrentPage) {
                            latest.currentPageIndex
                        } else {
                            latest.renderedBitmapPageIndex
                        },
                        renderedWidthPx = currentPagePreview?.bitmap?.width
                            ?: if (isCurrentPage) rendered.bitmap.width else latest.renderedWidthPx,
                        renderGeneration = gen,
                        isRenderingPage = false,
                        isRenderingHighRes = false,
                        pageWidthPoints = if (isCurrentPage) rendered.pageWidthPoints else latest.pageWidthPoints,
                        pageHeightPoints = if (isCurrentPage) rendered.pageHeightPoints else latest.pageHeightPoints,
                        pageRotationDegrees = if (isCurrentPage) rendered.rotationDegrees else latest.pageRotationDegrees,
                        pageCropSignature = if (isCurrentPage) rendered.cropSignature else latest.pageCropSignature
                    )
                    _uiState.value = nextState

                    if (pendingFocus != null && nextState.pageLayoutMode == PdfPageLayoutMode.SINGLE_PAGE) {
                        applyFocusBoxInSinglePage(nextState, pendingFocus)
                    } else if (pageIdx in visiblePageIndices && shouldScheduleTilesForState(nextState)) {
                        applyViewportChangeAndScheduleTiles(nextState, debounceMs = 0L)
                    }
                }.onFailure { err ->
                    val activeQueued: Set<Int>? = synchronized(previewQueueLock) {
                        if (!isWorkerOwnerLocked(sessionId, workerGeneration) ||
                            sessionId != documentSessionCounter.get()
                        ) {
                            null
                        } else {
                            buildSet {
                                inFlightPreviewPage?.let { add(it) }
                                addAll(pendingPreviewTargets.keys)
                            }
                        }
                    }
                    val latest = _uiState.value as? PdfViewerUiState.Ready
                    if (activeQueued == null ||
                        latest == null ||
                        latest.uriReference != uri ||
                        sessionId != documentSessionCounter.get()
                    ) {
                        return@onFailure
                    }
                    previewCache.setActivelyRenderingPages(uriReference = uri, renderingPages = activeQueued)
                    val errorMsg = err.message?.takeIf { it.isNotBlank() }
                        ?: "Unable to render page ${pageIdx + 1}."
                    _uiState.value = latest.copy(
                        renderingPageIndices = activeQueued,
                        pageRenderErrors = latest.pageRenderErrors + (pageIdx to errorMsg),
                        isRenderingPage = false,
                        isRenderingHighRes = false
                    )
                }
            }
        } finally {
            // Strictly owner-guarded finalization: only the worker that still owns
            // activeWorkerGeneration may mutate shared worker state or spawn a replacement.
            var shouldPublishFinal = false
            var replacementJobToStart: Job? = null
            synchronized(previewQueueLock) {
                if (isWorkerOwnerLocked(sessionId, workerGeneration)) {
                    inFlightPreviewPage = null
                    inFlightPreviewWidthPx = 0
                    val sessionStillValid = sessionId == documentSessionCounter.get() &&
                        (_uiState.value as? PdfViewerUiState.Ready)?.uriReference == uri
                    if (sessionStillValid && pendingPreviewTargets.isNotEmpty()) {
                        replacementJobToStart = preparePreviewWorkerLocked(uri = uri, sessionId = sessionId)
                    } else {
                        releaseWorkerOwnershipLocked(sessionId, workerGeneration)
                        shouldPublishFinal = sessionStillValid
                    }
                } else if (relinquishedCleanly &&
                    sessionId == documentSessionCounter.get() &&
                    activeWorkerGeneration == 0L &&
                    !isPreviewWorkerRunning &&
                    pendingPreviewTargets.isEmpty() &&
                    (_uiState.value as? PdfViewerUiState.Ready)?.uriReference == uri
                ) {
                    shouldPublishFinal = true
                }
            }
            replacementJobToStart?.start()
            if (shouldPublishFinal) {
                val stillIdle = synchronized(previewQueueLock) {
                    sessionId == documentSessionCounter.get() &&
                        activeWorkerGeneration == 0L &&
                        !isPreviewWorkerRunning &&
                        pendingPreviewTargets.isEmpty()
                }
                if (stillIdle) {
                    previewCache.setActivelyRenderingPages(uriReference = uri, renderingPages = emptySet())
                    publishPreviewQueueProgress(uri = uri, expectedSessionId = sessionId)
                }
            }
            onPreviewWorkerFinallyCompletedForTest?.invoke(sessionId, workerGeneration)
        }
    }

    private fun popNextPreviewTaskLocked(dominantPageIndex: Int): Triple<Int, Int, Boolean> {
        val pickedPage = selectNextPriorityPageLocked(
            pending = pendingPreviewTargets.keys,
            visible = visiblePageIndices,
            dominant = dominantPageIndex,
            direction = scrollDirectionHint
        )
        val width = pendingPreviewTargets.remove(pickedPage)
            ?: PdfViewportCalculator.MIN_VISIBLE_PREVIEW_WIDTH_PX
        val isForced = forcedRetryPages.remove(pickedPage)
        inFlightPreviewPage = pickedPage
        inFlightPreviewWidthPx = width
        return Triple(pickedPage, width, isForced)
    }

    private fun selectNextPriorityPageLocked(
        pending: Set<Int>,
        visible: Set<Int>,
        dominant: Int,
        direction: Int
    ): Int {
        // Tier 1: Currently visible pages (dominant page first, then closest to dominant)
        val visiblePending = pending.filter { it in visible }
        if (visiblePending.isNotEmpty()) {
            if (dominant in visiblePending) return dominant
            return visiblePending.minWith(
                compareBy<Int> { abs(it - dominant) }.thenBy { it }
            )
        }

        // Tier 2 & 3: Adjacent & near-future pages favoring scroll direction first
        return pending.minWith(
            compareBy<Int> { candidate ->
                val delta = candidate - dominant
                val matchesDirection = (direction >= 0 && delta > 0) || (direction < 0 && delta < 0)
                val distance = abs(delta)
                when {
                    distance <= 1 && matchesDirection -> 0
                    distance <= 1 -> 1
                    matchesDirection -> 2
                    else -> 3
                }
            }.thenBy { abs(it - dominant) }.thenBy { it }
        )
    }

    private fun publishPreviewQueueProgress(uri: String, expectedSessionId: Long) {
        if (expectedSessionId != documentSessionCounter.get()) return
        val latest = _uiState.value as? PdfViewerUiState.Ready ?: return
        if (latest.uriReference != uri) return
        val activeQueued = synchronized(previewQueueLock) {
            if (expectedSessionId != documentSessionCounter.get()) return
            buildSet {
                inFlightPreviewPage?.let { add(it) }
                addAll(pendingPreviewTargets.keys)
            }
        }
        val snapshot = mergePreviewsWithVisibleFallbacks(
            uri = uri,
            previousPreviews = latest.pagePreviews,
            visiblePages = visiblePageIndices
        )
        val activePreview = snapshot[latest.currentPageIndex]
        _uiState.value = latest.copy(
            pagePreviews = snapshot,
            renderingPageIndices = activeQueued,
            renderedBitmap = activePreview?.bitmap ?: latest.renderedBitmap,
            renderedBitmapPageIndex = if (activePreview != null) latest.currentPageIndex else latest.renderedBitmapPageIndex,
            renderedWidthPx = activePreview?.bitmap?.width ?: latest.renderedWidthPx,
            isRenderingPage = latest.renderedBitmap == null && latest.currentPageIndex in activeQueued
        )
    }

    // --- Progressive High-Resolution Tile Pipeline (All Visible Pages, Batched, Unbounded Visible) ---

    private fun applyViewportChangeAndScheduleTiles(
        updated: PdfViewerUiState.Ready,
        debounceMs: Long
    ) {
        if (!shouldScheduleTilesForState(updated)) {
            cancelTileRenderingLocked()
            _uiState.value = updated.copy(
                visibleTiles = emptyList(),
                pageTiles = emptyMap(),
                tileQualityBucket = 0,
                tileEffectiveFullWidthPx = 0,
                isRenderingTiles = false,
                isRenderingHighRes = false
            )
            return
        }

        val orderedVisiblePages = orderedPagesNeedingTiles(updated)
        val plansByPage = LinkedHashMap<Int, PdfTilePlan>()
        for (pIdx in orderedVisiblePages) {
            buildTilePlanForPage(updated, pIdx)?.let { plansByPage[pIdx] = it }
        }
        val primaryPlan = plansByPage[updated.currentPageIndex] ?: plansByPage.values.firstOrNull()
        if (primaryPlan == null) {
            cancelTileRenderingLocked()
            _uiState.value = updated.copy(
                visibleTiles = emptyList(),
                pageTiles = emptyMap(),
                tileQualityBucket = 0,
                tileEffectiveFullWidthPx = 0,
                isRenderingTiles = false,
                isRenderingHighRes = false
            )
            return
        }

        val nextPageTiles = LinkedHashMap<Int, List<PdfRenderedTile>>()
        val pinnedVisibleKeys = HashSet<PdfTileKey>()
        val prefetchRingKeys = HashSet<PdfTileKey>()
        var allVisibleHit = true
        var anyMissingPrefetch = false

        for ((pIdx, plan) in plansByPage) {
            for (spec in plan.tiles) {
                val k = buildTileKey(updated, pIdx, spec)
                if (spec.isVisible) {
                    pinnedVisibleKeys.add(k)
                } else {
                    prefetchRingKeys.add(k)
                }
            }
            val hits = collectCachedTiles(updated, pIdx, plan)
            val pageVisibleComplete = plan.tiles.filter { it.isVisible }.all { spec ->
                val key = buildTileKey(updated, pIdx, spec)
                hits.any { it.key == key }
            }
            if (!pageVisibleComplete) allVisibleHit = false
            if (plan.tiles.any { spec -> hits.none { it.key == buildTileKey(updated, pIdx, spec) } }) {
                anyMissingPrefetch = true
            }
            // Retain previous-bucket or cached fallback tiles until the new visible tile set is complete
            // so switching zoom levels never flickers or blanks out the page.
            val previousTiles = updated.tilesForPage(pIdx)
                .filter { it.key.pageIndex == pIdx && !it.bitmap.isRecycled }
                .ifEmpty { tileCache.findFallbackTilesForPage(updated.uriReference, pIdx) }
            val retainedForPage = when {
                pageVisibleComplete -> hits
                hits.isNotEmpty() && previousTiles.isNotEmpty() -> {
                    // Draw previous fallback tiles underneath partial new-bucket hits until complete
                    val hitKeys = hits.mapTo(HashSet()) { it.key }
                    previousTiles.filter { it.key !in hitKeys } + hits
                }
                hits.isNotEmpty() -> hits
                else -> previousTiles
            }
            nextPageTiles[pIdx] = retainedForPage
            retainedForPage.forEach { pinnedVisibleKeys.add(it.key) }
        }

        tileCache.setPinnedAndPrefetchKeys(
            visibleKeys = pinnedVisibleKeys,
            prefetchKeys = prefetchRingKeys
        )

        val primaryTiles = nextPageTiles[updated.currentPageIndex].orEmpty()
        val stateToEmit = updated.copy(
            visibleTiles = primaryTiles,
            pageTiles = nextPageTiles,
            tileQualityBucket = if (primaryTiles.isNotEmpty()) primaryPlan.qualityBucket else updated.tileQualityBucket,
            tileEffectiveFullWidthPx = if (primaryTiles.isNotEmpty()) primaryPlan.fullPageWidthPx else updated.tileEffectiveFullWidthPx,
            isRenderingTiles = !allVisibleHit,
            isRenderingHighRes = !allVisibleHit
        )
        _uiState.value = stateToEmit

        val shouldRunPrefetch = anyMissingPrefetch && !tileCache.shouldDeferOptionalPrefetch()
        if (!allVisibleHit || shouldRunPrefetch) {
            scheduleProgressiveTiles(stateToEmit, debounceMs = debounceMs)
        } else {
            tileRenderJob?.cancel()
        }
    }

    private fun orderedPagesNeedingTiles(state: PdfViewerUiState.Ready): List<Int> {
        return if (state.pageLayoutMode == PdfPageLayoutMode.SINGLE_PAGE) {
            listOf(state.currentPageIndex.coerceIn(0, (state.pageCount - 1).coerceAtLeast(0)))
        } else {
            val ordered = LinkedHashSet<Int>()
            if (state.currentPageIndex in 0 until state.pageCount) {
                ordered.add(state.currentPageIndex)
            }
            visiblePageIndices
                .filter { it in 0 until state.pageCount && it != state.currentPageIndex }
                .sortedBy { abs(it - state.currentPageIndex) }
                .forEach { ordered.add(it) }
            ordered.toList()
        }
    }

    private fun scheduleProgressiveTiles(
        snapshot: PdfViewerUiState.Ready,
        debounceMs: Long
    ) {
        if (!engine.supportsRegionTileRendering) return
        if (!shouldScheduleTilesForState(snapshot)) return

        tileRenderJob?.cancel()
        val generation = tileGenerationCounter.incrementAndGet()
        val sessionId = documentSessionCounter.get()
        val targetPage = snapshot.currentPageIndex
        val targetUri = snapshot.uriReference

        tileRenderJob = viewModelScope.launch {
            if (debounceMs > 0L) {
                delay(debounceMs)
            }
            if (!isActive || generation != tileGenerationCounter.get() || sessionId != documentSessionCounter.get()) {
                return@launch
            }

            val live = _uiState.value as? PdfViewerUiState.Ready ?: return@launch
            if (live.uriReference != targetUri || !shouldScheduleTilesForState(live)) {
                return@launch
            }

            val pagesToTile = orderedPagesNeedingTiles(live)
            val plansByPage = LinkedHashMap<Int, PdfTilePlan>()
            val assembledByPage = LinkedHashMap<Int, LinkedHashMap<PdfTileKey, PdfRenderedTile>>()
            val allVisiblePinnedKeys = HashSet<PdfTileKey>()
            val allPrefetchKeys = HashSet<PdfTileKey>()

            // Pre-populate cache hits across ALL visible pages so displayed tiles remain intact
            for (pageIdx in pagesToTile) {
                val plan = buildTilePlanForPage(live, pageIdx) ?: continue
                plansByPage[pageIdx] = plan
                val pageMap = LinkedHashMap<PdfTileKey, PdfRenderedTile>()
                for (spec in plan.tiles) {
                    val key = buildTileKey(live, pageIdx, spec)
                    if (spec.isVisible) {
                        allVisiblePinnedKeys.add(key)
                    } else {
                        allPrefetchKeys.add(key)
                    }
                    val cached = tileCache.get(key)
                    if (cached != null) {
                        pageMap[key] = cached
                    }
                }
                assembledByPage[pageIdx] = pageMap
            }

            // Two-phase work queues across ALL visible pages:
            // Phase 1: ALL required visible tiles (dominant page first, then every other visible page)
            // Phase 2: Bounded optional prefetch tiles ONLY after all required visible tiles finish
            //          and ONLY if tileCache memory is not already under soft/reserved budget pressure.
            val visibleWork = mutableListOf<Triple<Int, PdfTilePlan, com.example.foliodesk.core.shared.domain.viewer.PdfTileSpec>>()
            val prefetchWork = mutableListOf<Triple<Int, PdfTilePlan, com.example.foliodesk.core.shared.domain.viewer.PdfTileSpec>>()
            val renderingTileKeys = HashSet<PdfTileKey>()
            for ((pageIdx, plan) in plansByPage) {
                val assembled = assembledByPage[pageIdx] ?: continue
                for (spec in plan.tiles) {
                    val key = buildTileKey(live, pageIdx, spec)
                    if (assembled.containsKey(key)) continue
                    if (spec.isVisible) {
                        visibleWork.add(Triple(pageIdx, plan, spec))
                        renderingTileKeys.add(key)
                    } else {
                        prefetchWork.add(Triple(pageIdx, plan, spec))
                    }
                }
            }
            tileCache.setPinnedAndPrefetchKeys(
                visibleKeys = allVisiblePinnedKeys,
                prefetchKeys = allPrefetchKeys,
                activelyRenderingKeys = renderingTileKeys
            )

            var hadFailure = false
            var renderedSinceFlush = 0

            suspend fun renderTileQueue(
                queue: List<Triple<Int, PdfTilePlan, com.example.foliodesk.core.shared.domain.viewer.PdfTileSpec>>,
                isVisiblePhase: Boolean
            ): Boolean {
                for (index in queue.indices) {
                    if (!isActive || generation != tileGenerationCounter.get() || sessionId != documentSessionCounter.get()) {
                        return false
                    }
                    // Defer optional prefetch tiles when tileCache is under memory pressure
                    if (!isVisiblePhase && tileCache.shouldDeferOptionalPrefetch()) {
                        return true
                    }
                    val (pageIdx, plan, spec) = queue[index]
                    val key = buildTileKey(live, pageIdx, spec)
                    val assembled = assembledByPage[pageIdx] ?: continue
                    if (assembled.containsKey(key)) continue

                    activeTileRenderCount = 1
                    val rendered = try {
                        engine.renderTile(
                            pageIndex = pageIdx,
                            normalizedRect = spec.normalizedRect,
                            tileWidthPx = spec.tileWidthPx,
                            tileHeightPx = spec.tileHeightPx,
                            fullPageWidthPx = spec.fullPageWidthPx,
                            fullPageHeightPx = spec.fullPageHeightPx
                        )
                    } finally {
                        activeTileRenderCount = 0
                    }

                    if (!isActive || generation != tileGenerationCounter.get() || sessionId != documentSessionCounter.get()) {
                        rendered.getOrNull()?.let { stale ->
                            if (!stale.isRecycled) runCatching { stale.recycle() }
                        }
                        return false
                    }

                    rendered.onSuccess { bmp ->
                        totalTileRendersPerformedCount++
                        val tile = PdfRenderedTile(
                            key = key,
                            normalizedRect = spec.normalizedRect,
                            bitmap = bmp
                        )
                        if (isVisiblePhase) {
                            allVisiblePinnedKeys.add(key)
                        } else {
                            allPrefetchKeys.add(key)
                        }
                        renderingTileKeys.remove(key)
                        tileCache.setPinnedAndPrefetchKeys(
                            visibleKeys = allVisiblePinnedKeys,
                            prefetchKeys = allPrefetchKeys,
                            activelyRenderingKeys = renderingTileKeys
                        )
                        tileCache.put(tile)
                        // Read back from tileCache in case in-place fallback downsampling occurred under hard ceiling
                        val storedTile = tileCache.get(key) ?: tile
                        assembled[key] = storedTile
                        renderedSinceFlush++

                        val shouldFlushBatch = isVisiblePhase &&
                            (index == 0 || renderedSinceFlush >= TILE_PROGRESS_BATCH_SIZE || index == queue.lastIndex)
                        if (shouldFlushBatch) {
                            renderedSinceFlush = 0
                            val latest = _uiState.value as? PdfViewerUiState.Ready ?: return@onSuccess
                            if (latest.uriReference == targetUri && generation == tileGenerationCounter.get()) {
                                val publishedMap = assembledByPage.mapValues { (pIdx, map) ->
                                    val newTiles = map.values.toList()
                                    val pPlan = plansByPage[pIdx]
                                    val visibleComplete = pPlan?.tiles?.filter { it.isVisible }?.all { s ->
                                        map.containsKey(buildTileKey(latest, pIdx, s))
                                    } ?: true
                                    if (visibleComplete) {
                                        newTiles
                                    } else {
                                        val prev = latest.tilesForPage(pIdx).filter { !it.bitmap.isRecycled && it.key !in map }
                                        prev + newTiles
                                    }
                                }
                                val primaryTiles = publishedMap[latest.currentPageIndex] ?: latest.visibleTiles
                                val hasMoreVisible = index < queue.lastIndex
                                _uiState.value = latest.copy(
                                    visibleTiles = primaryTiles,
                                    pageTiles = publishedMap,
                                    tileQualityBucket = plansByPage[latest.currentPageIndex]?.qualityBucket ?: plan.qualityBucket,
                                    tileEffectiveFullWidthPx = plansByPage[latest.currentPageIndex]?.fullPageWidthPx ?: plan.fullPageWidthPx,
                                    isRenderingTiles = hasMoreVisible,
                                    isRenderingHighRes = hasMoreVisible
                                )
                            }
                        }
                    }.onFailure {
                        renderingTileKeys.remove(key)
                        hadFailure = true
                    }
                }
                return true
            }

            if (!renderTileQueue(visibleWork, isVisiblePhase = true)) return@launch
            if (!tileCache.shouldDeferOptionalPrefetch()) {
                if (!renderTileQueue(prefetchWork, isVisiblePhase = false)) return@launch
            }

            if (!isActive || generation != tileGenerationCounter.get() || sessionId != documentSessionCounter.get()) {
                return@launch
            }
            val finalState = _uiState.value as? PdfViewerUiState.Ready ?: return@launch
            if (finalState.uriReference != targetUri) return@launch

            tileCache.setPinnedAndPrefetchKeys(
                visibleKeys = allVisiblePinnedKeys,
                prefetchKeys = allPrefetchKeys,
                activelyRenderingKeys = emptySet()
            )
            val finalPageTiles = assembledByPage.mapValues { (pIdx, map) ->
                map.values.filter { !it.bitmap.isRecycled }.ifEmpty {
                    finalState.tilesForPage(pIdx).filter { !it.bitmap.isRecycled }
                }
            }
            val currentTiles = finalPageTiles[finalState.currentPageIndex] ?: finalState.visibleTiles
            val currentPlan = plansByPage[finalState.currentPageIndex] ?: buildTilePlanForPage(finalState, finalState.currentPageIndex)
            _uiState.value = finalState.copy(
                visibleTiles = currentTiles,
                pageTiles = finalPageTiles,
                tileQualityBucket = currentPlan?.qualityBucket ?: finalState.tileQualityBucket,
                tileEffectiveFullWidthPx = currentPlan?.fullPageWidthPx ?: finalState.tileEffectiveFullWidthPx,
                isRenderingTiles = false,
                isRenderingHighRes = false,
                feedbackMessage = if (hadFailure && currentTiles.isEmpty() && targetPage == finalState.currentPageIndex) {
                    "High-resolution refresh failed; showing preview page."
                } else {
                    finalState.feedbackMessage
                },
                isFeedbackError = if (hadFailure && currentTiles.isEmpty()) true else finalState.isFeedbackError
            )
        }
    }

    private fun shouldScheduleTilesForState(state: PdfViewerUiState.Ready): Boolean {
        if (!engine.supportsRegionTileRendering) return false
        if (state.zoomScale > PdfViewportCalculator.TILE_TRIGGER_ZOOM) return true
        val pages = orderedPagesNeedingTiles(state)
        return pages.any { pageIdx -> buildTilePlanForPage(state, pageIdx) != null }
    }

    private fun buildTilePlanForPage(
        state: PdfViewerUiState.Ready,
        pageIndex: Int
    ): PdfTilePlan? {
        val geom = state.geometryForPage(pageIndex)
        val visibleOverride = if (state.pageLayoutMode == PdfPageLayoutMode.SINGLE_PAGE) {
            null
        } else {
            visiblePageNormalizedRects[pageIndex]
        }
        val preview = (previewCache.get(state.uriReference, pageIndex) ?: state.pagePreviews[pageIndex])
            ?.takeIf { !it.bitmap.isRecycled }
        val isDownsampled = previewCache.isFallbackResolution(state.uriReference, pageIndex)
        return PdfViewportCalculator.computeTilePlan(
            viewportWidthPx = state.viewportWidthPx,
            viewportHeightPx = state.viewportHeightPx,
            pageWidthPts = geom.widthPoints,
            pageHeightPts = geom.heightPoints,
            zoomScale = state.zoomScale,
            panOffset = state.panOffset,
            visibleNormalizedRectOverride = visibleOverride,
            layoutMode = state.pageLayoutMode,
            layoutDensity = state.layoutDensity,
            currentPreviewWidthPx = preview?.bitmap?.width,
            currentPreviewHeightPx = preview?.bitmap?.height,
            isPreviewDownsampled = isDownsampled
        )
    }

    private fun buildTileKey(
        state: PdfViewerUiState.Ready,
        pageIndex: Int,
        spec: com.example.foliodesk.core.shared.domain.viewer.PdfTileSpec
    ): PdfTileKey {
        val geom = state.geometryForPage(pageIndex)
        return PdfTileKey(
            uriReference = state.uriReference,
            pageIndex = pageIndex,
            col = spec.col,
            row = spec.row,
            gridCols = spec.gridCols,
            gridRows = spec.gridRows,
            qualityBucket = spec.qualityBucket,
            rotationDegrees = geom.rotationDegrees,
            cropSignature = geom.cropSignature
        )
    }

    private fun collectCachedTiles(
        state: PdfViewerUiState.Ready,
        pageIndex: Int,
        plan: PdfTilePlan
    ): List<PdfRenderedTile> {
        val hits = mutableListOf<PdfRenderedTile>()
        for (spec in plan.tiles) {
            val key = buildTileKey(state, pageIndex, spec)
            val cached = tileCache.get(key)
            if (cached != null) {
                hits.add(cached)
            }
        }
        return hits
    }

    private fun cancelTileRenderingLocked() {
        tileRenderJob?.cancel()
        tileRenderJob = null
        tileGenerationCounter.incrementAndGet()
        activeTileRenderCount = 0
        tileCache.setPinnedKeys(emptySet())
    }

    // --- Text Layer Extraction & Search Helpers ---

    private fun prepareTextExtractionAndSearch(query: String) {
        searchJob?.cancel()
        searchJob = viewModelScope.launch {
            isExtractingText = true
            val current = _uiState.value as? PdfViewerUiState.Ready
            if (current != null && query.isNotBlank()) {
                _uiState.value = current.copy(searchState = PdfSearchState.Searching(query))
            }

            val extraction = container.pdfWorkspaceActions.extractPageTexts(activeUriReference)
            isExtractingText = false

            when (extraction) {
                is PdfTextExtractionResult.Extracted -> {
                    cachedPageTexts = extraction.pageTexts
                    cachedPageLayers = extraction.pageLayers
                    cachedTotalTextChars = extraction.totalCharacterCount
                    val layersMap = extraction.pageLayers.associateBy { it.pageIndex }
                    val hasText = extraction.totalCharacterCount > 0 &&
                        extraction.pageLayers.any { it.hasSelectableText }

                    val latest = _uiState.value as? PdfViewerUiState.Ready ?: return@launch
                    _uiState.value = latest.copy(
                        pageTextLayers = layersMap,
                        isTextLayerLoaded = true,
                        hasSearchableText = hasText
                    )
                    if (!hasText) {
                        if (latest.isSearchVisible || latest.searchQuery.isNotBlank()) {
                            _uiState.value = (_uiState.value as PdfViewerUiState.Ready).copy(
                                searchState = PdfSearchState.NoSearchableText()
                            )
                        }
                    } else if (latest.searchQuery.isNotBlank()) {
                        applySearchOnCachedText(latest.searchQuery)
                    }
                }

                is PdfTextExtractionResult.Failed -> {
                    val latest = _uiState.value as? PdfViewerUiState.Ready ?: return@launch
                    _uiState.value = latest.copy(
                        isTextLayerLoaded = true,
                        hasSearchableText = false,
                        searchState = if (latest.isSearchVisible || latest.searchQuery.isNotBlank()) {
                            PdfSearchState.NoSearchableText(extraction.reason)
                        } else {
                            latest.searchState
                        }
                    )
                }
            }
        }
    }

    private fun applySearchOnCachedText(rawQuery: String) {
        val current = _uiState.value as? PdfViewerUiState.Ready ?: return
        val layers = cachedPageLayers
        val nextSearchState = if (!layers.isNullOrEmpty()) {
            container.pdfWorkspaceActions.searchPageLayers(
                pageLayers = layers,
                rawQuery = rawQuery
            )
        } else {
            val pages = cachedPageTexts ?: return
            container.pdfWorkspaceActions.searchExtractedPages(
                pageTexts = pages,
                totalCharacterCount = cachedTotalTextChars,
                rawQuery = rawQuery
            )
        }
        _uiState.value = current.copy(searchState = nextSearchState)
        if (nextSearchState is PdfSearchState.Results && nextSearchState.matches.isNotEmpty()) {
            focusOnSearchMatch(nextSearchState.matches.first())
        }
    }

    override fun onCleared() {
        cancelAllDocumentWorkersLocked()
        renderGenerationCounter.incrementAndGet()
        previewCache.clearAllAndRecycle()
        tileCache.clearAllAndRecycle()
        kotlinx.coroutines.CoroutineScope(kotlinx.coroutines.Dispatchers.IO).launch {
            runCatching { engine.close() }
            runCatching { thumbnailProvider.close() }
        }
        super.onCleared()
    }

    internal fun releaseForTest() {
        onCleared()
    }

    class Factory(
        private val container: WorkspaceContainer,
        private val documentId: String?,
        private val uriReference: String
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return PdfViewerViewModel(container, documentId, uriReference) as T
        }
    }

    companion object {
        private const val DEFAULT_VIEWPORT_W = 1080f
        private const val DEFAULT_VIEWPORT_H = 1600f
        private const val PREVIEW_UPGRADE_THRESHOLD_PX = 48
        private const val TILE_PROGRESS_BATCH_SIZE = 4
        private const val SCRUBBER_THUMBNAIL_WIDTH_PX = 168
        const val DEFAULT_HIGH_RES_DEBOUNCE_MS = 140L
    }
}
