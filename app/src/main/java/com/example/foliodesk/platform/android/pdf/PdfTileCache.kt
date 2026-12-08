package com.example.foliodesk.platform.android.pdf

import android.graphics.Bitmap
import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import java.util.Collections
import java.util.IdentityHashMap
import kotlin.math.max
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Unique cache key for a rendered high-resolution PDF region tile.
 */
data class PdfTileKey(
    val uriReference: String,
    val pageIndex: Int,
    val col: Int,
    val row: Int,
    val gridCols: Int,
    val gridRows: Int,
    val qualityBucket: Int,
    val rotationDegrees: Int = 0,
    val cropSignature: Int = 0
)

/**
 * A rendered high-resolution bitmap tile covering [normalizedRect] in `[0..1]` visual page space.
 */
data class PdfRenderedTile(
    val key: PdfTileKey,
    val normalizedRect: OcrBoundingBox,
    val bitmap: Bitmap
)

/**
 * Cache telemetry snapshot for debug diagnostics and automated verification.
 * Never surfaced in ordinary user-facing UI.
 */
data class PdfTileCacheStats(
    val entryCount: Int,
    val currentBytes: Long,
    val maxBytes: Long,
    val hitCount: Long,
    val missCount: Long,
    val evictionCount: Long,
    val deferredRecycleCount: Int,
    val pinnedCount: Int = 0,
    val reservedVisibleBudgetBytes: Long = maxBytes,
    val hardCeilingBytes: Long = maxBytes,
    val awaitingUiCommitCount: Int = 0,
    val activelyRenderingCount: Int = 0,
    val adjacentPrefetchCount: Int = 0,
    val optionalPrefetchCount: Int = 0,
    val downsampledCount: Long = 0L,
    val fallbackRetainedCount: Int = 0
)

/**
 * Unified rendering and cache instrumentation snapshot exposed by [PdfViewerViewModel]
 * for debugging and automated verification (not rendered in ordinary user UI).
 */
data class PdfViewerRenderDiagnostics(
    val previewEntryCount: Int,
    val previewMemoryBytes: Long,
    val pinnedPreviewCount: Int,
    val tileEntryCount: Int,
    val tileMemoryBytes: Long,
    val pinnedTileCount: Int,
    val previewEvictionCount: Long,
    val tileEvictionCount: Long,
    val activeRenderCount: Int,
    val pendingRenderCount: Int,
    val missingVisiblePageCount: Int,
    val previewDownsampledCount: Long = 0L,
    val tileDownsampledCount: Long = 0L,
    val dominantPageIndex: Int = 0,
    val dominantPreviewWidthPx: Int = 0,
    val dominantPreviewHeightPx: Int = 0,
    val dominantRequiredFullWidthPx: Int = 0,
    val dominantRequiredFullHeightPx: Int = 0,
    val dominantPreviewPixelDensityRatio: Float = 0f,
    val zoomScale: Float = 1f,
    val displayDensity: Float = 1f,
    val dominantVisibleTileCount: Int = 0,
    val dominantVisibleTileMaxWidthPx: Int = 0,
    val dominantVisibleTileMaxHeightPx: Int = 0,
    val dominantVisibleTileEffectiveDensityRatio: Float = 0f,
    val isDominantPreviewDownsampled: Boolean = false,
    val highQualityUpgradeRequested: Boolean = false,
    val upgradeDeferredOrRejectedReason: String? = null
) {
    val totalEvictionCount: Long
        get() = previewEvictionCount + tileEvictionCount

    /** Effective displayed pixel density on the dominant visible page (best of preview or active tiles). */
    val dominantEffectiveDisplayDensityRatio: Float
        get() = max(dominantPreviewPixelDensityRatio, dominantVisibleTileEffectiveDensityRatio)
}

/**
 * Memory-aware bounded LRU cache for high-resolution PDF region tiles.
 *
 * Phase 2.8 multi-state visible-content protection & hard-ceiling fallback guarantees:
 * 1. Distinguishes:
 *    - Currently visible pinned tiles (`pinnedKeys`)
 *    - Tiles actively being rendered (`activelyRenderingKeys`)
 *    - Tiles rendered and awaiting Compose UI draw commit (`awaitingUiCommitKeys` / `awaitingUiCommitBitmaps`)
 *    - Tiles actively displayed in Compose (`activeUiBitmaps`)
 *    - Optional prefetch ring tiles (`prefetchKeys`)
 *    - Off-screen / previous-bucket cached tiles
 * 2. Strict eviction & fallback priority order:
 *    - Priority 1: Ordinary off-screen tiles (neither visible, awaiting-UI, rendering, nor prefetch).
 *    - Priority 2: Optional prefetch ring tiles when over `softBudgetBytes`.
 *    - Priority 3: Downsample non-displayed / awaiting-UI visible tiles in-place when memory exceeds
 *      `reservedVisibleBudgetBytes` or approaches `hardCeilingBytes`, retaining valid fallback tile
 *      content rather than leaving blank gaps.
 *    - Priority 4: Last-resort hard-ceiling trim only when genuinely required by `hardCeilingBytes`,
 *      while retaining compact fallback tiles in `fallbackEntries` whenever within ceiling and NEVER
 *      recycling any bitmap still referenced by Compose UI.
 */
class PdfTileCache(
    maxBytes: Long = defaultMemoryBudgetBytes(),
    reservedVisibleBytes: Long = defaultReservedVisibleBudgetBytes(maxBytes),
    hardCeilingBytes: Long = defaultHardCeilingBytes(maxBytes)
) {
    private data class StoredTile(
        val tile: PdfRenderedTile,
        val recordedBytes: Long,
        val isFallbackResolution: Boolean = false
    )

    private val softBudgetBytes: Long = maxBytes.coerceAtLeast(MIN_BUDGET_BYTES)
    private val reservedVisibleBudgetBytes: Long = reservedVisibleBytes.coerceAtLeast(softBudgetBytes)
    private val hardCeilingBytes: Long = hardCeilingBytes.coerceAtLeast(reservedVisibleBudgetBytes)

    private val lock = Any()
    private val entries = LinkedHashMap<PdfTileKey, StoredTile>(32, 0.75f, true)
    private val fallbackEntries = LinkedHashMap<PdfTileKey, StoredTile>(16, 0.75f, true)

    private var pinnedKeys: Set<PdfTileKey> = emptySet()
    private var prefetchKeys: Set<PdfTileKey> = emptySet()
    private var activelyRenderingKeys: Set<PdfTileKey> = emptySet()
    private val awaitingUiCommitKeys = HashSet<PdfTileKey>()
    private val awaitingUiCommitBitmaps: MutableSet<Bitmap> = newIdentityBitmapSet()
    private var activeUiBitmaps: MutableSet<Bitmap> = newIdentityBitmapSet()
    private val deferredRecycleQueue = ArrayDeque<Bitmap>()

    private var currentBytes: Long = 0L
    private var fallbackBytes: Long = 0L
    private var hitCount: Long = 0L
    private var missCount: Long = 0L
    private var evictionCount: Long = 0L
    private var downsampledCount: Long = 0L

    fun get(key: PdfTileKey): PdfRenderedTile? = synchronized(lock) {
        val found = entries[key]
        if (found != null && !found.tile.bitmap.isRecycled) {
            hitCount++
            return@synchronized found.tile
        }
        if (found != null) {
            entries.remove(key)
            recalculateBytesLocked()
        }
        val fallback = fallbackEntries[key]
        if (fallback != null && !fallback.tile.bitmap.isRecycled) {
            hitCount++
            return@synchronized fallback.tile
        }
        if (fallback != null) {
            fallbackEntries.remove(key)
            recalculateBytesLocked()
        }
        missCount++
        null
    }

    /**
     * Returns true if [key] is currently present at a reduced fallback resolution due to memory pressure.
     */
    fun isFallbackResolution(key: PdfTileKey): Boolean = synchronized(lock) {
        val primary = entries[key]
        if (primary != null && !primary.tile.bitmap.isRecycled) {
            return@synchronized primary.isFallbackResolution
        }
        val fb = fallbackEntries[key]
        fb != null && !fb.tile.bitmap.isRecycled
    }

    /**
     * Advises the tile scheduler whether optional prefetch ring tile generation should be deferred
     * because visible pinned tiles are already consuming the soft/reserved memory budget.
     */
    fun shouldDeferOptionalPrefetch(): Boolean = synchronized(lock) {
        val total = currentBytes + fallbackBytes
        val pinnedBytes = entries.entries
            .filter { (k, _) -> k in pinnedKeys || k in awaitingUiCommitKeys }
            .sumOf { it.value.recordedBytes }
        total >= reservedVisibleBudgetBytes || pinnedBytes >= softBudgetBytes
    }

    /**
     * Finds any non-recycled cached tiles (including from a previous zoom quality bucket) for
     * `(uriReference, pageIndex)` that can act as a visual bridge while new zoom tiles render.
     */
    fun findFallbackTilesForPage(uriReference: String, pageIndex: Int): List<PdfRenderedTile> =
        synchronized(lock) {
            val primary = entries.values
                .asSequence()
                .map { it.tile }
                .filter { it.key.uriReference == uriReference && it.key.pageIndex == pageIndex && !it.bitmap.isRecycled }
                .toList()
            if (primary.isNotEmpty()) return@synchronized primary
            fallbackEntries.values
                .asSequence()
                .map { it.tile }
                .filter { it.key.uriReference == uriReference && it.key.pageIndex == pageIndex && !it.bitmap.isRecycled }
                .toList()
        }

    fun put(tile: PdfRenderedTile) {
        if (tile.bitmap.isRecycled) return
        val tileBytes = bitmapSizeBytes(tile.bitmap)
        synchronized(lock) {
            val existing = entries.remove(tile.key)
            if (existing != null && existing.tile.bitmap !== tile.bitmap) {
                enqueueDeferredLocked(existing.tile.bitmap)
            }
            val oldFallback = fallbackEntries.remove(tile.key)
            if (oldFallback != null &&
                oldFallback.tile.bitmap !== tile.bitmap &&
                oldFallback.tile.bitmap !== existing?.tile?.bitmap
            ) {
                enqueueDeferredLocked(oldFallback.tile.bitmap)
            }

            entries[tile.key] = StoredTile(
                tile = tile,
                recordedBytes = tileBytes,
                isFallbackResolution = false
            )
            if (tile.key in pinnedKeys || tile.key in activelyRenderingKeys) {
                awaitingUiCommitKeys.add(tile.key)
                awaitingUiCommitBitmaps.add(tile.bitmap)
            }
            recalculateBytesLocked()
            trimToBudgetLocked(protectKey = tile.key)
        }
    }

    /**
     * Updates visible pinned tile keys, optional prefetch ring keys, and actively rendering tile keys.
     */
    fun setPinnedAndPrefetchKeys(
        visibleKeys: Set<PdfTileKey>,
        prefetchKeys: Set<PdfTileKey> = emptySet(),
        activelyRenderingKeys: Set<PdfTileKey> = emptySet()
    ) {
        synchronized(lock) {
            this.pinnedKeys = visibleKeys.toHashSet()
            this.prefetchKeys = prefetchKeys.filterTo(HashSet()) { it !in this.pinnedKeys }
            this.activelyRenderingKeys = activelyRenderingKeys.toHashSet()
            // Remove awaiting-UI protection for keys that are no longer visible or rendering
            awaitingUiCommitKeys.retainAll { it in this.pinnedKeys || it in this.activelyRenderingKeys }
            rebuildAwaitingUiBitmapsLocked()
            trimToBudgetLocked(protectKey = null)
        }
    }

    /**
     * Marks the tile keys currently attached to Compose UI state so visible tiles are strictly
     * protected from soft-budget eviction and never recycled while Compose draws them.
     */
    fun setPinnedKeys(keys: Set<PdfTileKey>) {
        synchronized(lock) {
            val nextPinned = keys.toHashSet()
            this.pinnedKeys = nextPinned
            this.prefetchKeys = this.prefetchKeys.filterTo(HashSet()) { it !in nextPinned }
            awaitingUiCommitKeys.retainAll { it in nextPinned || it in activelyRenderingKeys }
            rebuildAwaitingUiBitmapsLocked()
            trimToBudgetLocked(protectKey = null)
        }
    }

    fun setActivelyRenderingKeys(keys: Set<PdfTileKey>) {
        synchronized(lock) {
            this.activelyRenderingKeys = keys.toHashSet()
        }
    }

    /**
     * Called from Compose `DisposableEffect` once the active visible tile bitmaps have been
     * committed to composition, safely recycling evicted bitmaps no longer referenced by UI.
     */
    fun onTilesCommittedInUi(activeBitmaps: Set<Bitmap>) {
        val toRecycle = mutableListOf<Bitmap>()
        synchronized(lock) {
            val nextActive = newIdentityBitmapSet()
            activeBitmaps.forEach { if (!it.isRecycled) nextActive.add(it) }
            activeUiBitmaps = nextActive

            // Once Compose reports a commit snapshot, any tile whose bitmap is now in activeUiBitmaps
            // (or was superseded by the committed state) no longer needs pre-commit holding.
            awaitingUiCommitKeys.retainAll { key ->
                val bmp = entries[key]?.tile?.bitmap ?: fallbackEntries[key]?.tile?.bitmap
                bmp != null && bmp !in activeUiBitmaps && key in activelyRenderingKeys
            }
            rebuildAwaitingUiBitmapsLocked()
            drainDeferredRecycleQueueLocked(toRecycle)
        }
        recycleBitmapsSafely(toRecycle)
    }

    /**
     * Evicts all cached entries for a specific document URI (e.g., when switching documents),
     * deferring bitmap recycling safely until Compose detaches them.
     */
    fun evictDocument(uriReference: String) {
        synchronized(lock) {
            val iter = entries.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.key.uriReference == uriReference) {
                    enqueueDeferredLocked(entry.value.tile.bitmap)
                    iter.remove()
                    evictionCount++
                }
            }
            val fbIter = fallbackEntries.entries.iterator()
            while (fbIter.hasNext()) {
                val entry = fbIter.next()
                if (entry.key.uriReference == uriReference) {
                    enqueueDeferredLocked(entry.value.tile.bitmap)
                    fbIter.remove()
                }
            }
            pinnedKeys = pinnedKeys.filterTo(HashSet()) { it.uriReference != uriReference }
            prefetchKeys = prefetchKeys.filterTo(HashSet()) { it.uriReference != uriReference }
            activelyRenderingKeys = activelyRenderingKeys.filterTo(HashSet()) { it.uriReference != uriReference }
            awaitingUiCommitKeys.removeAll { it.uriReference == uriReference }
            rebuildAwaitingUiBitmapsLocked()
            recalculateBytesLocked()
        }
    }

    /**
     * Releases all cached and deferred bitmaps immediately (call only in `ViewModel.onCleared()`).
     */
    fun clearAllAndRecycle() {
        val toRecycle = mutableListOf<Bitmap>()
        synchronized(lock) {
            entries.values.forEach { toRecycle.add(it.tile.bitmap) }
            entries.clear()
            fallbackEntries.values.forEach { toRecycle.add(it.tile.bitmap) }
            fallbackEntries.clear()
            while (deferredRecycleQueue.isNotEmpty()) {
                toRecycle.add(deferredRecycleQueue.removeFirst())
            }
            pinnedKeys = emptySet()
            prefetchKeys = emptySet()
            activelyRenderingKeys = emptySet()
            awaitingUiCommitKeys.clear()
            awaitingUiCommitBitmaps.clear()
            activeUiBitmaps.clear()
            currentBytes = 0L
            fallbackBytes = 0L
        }
        recycleBitmapsSafely(toRecycle)
    }

    fun stats(): PdfTileCacheStats = synchronized(lock) {
        recalculateBytesLocked()
        val activePinned = entries.keys.count { it in pinnedKeys } +
            fallbackEntries.keys.count { it in pinnedKeys && it !in entries }
        PdfTileCacheStats(
            entryCount = entries.size,
            currentBytes = currentBytes + fallbackBytes,
            maxBytes = softBudgetBytes,
            hitCount = hitCount,
            missCount = missCount,
            evictionCount = evictionCount,
            deferredRecycleCount = deferredRecycleQueue.size,
            pinnedCount = activePinned,
            reservedVisibleBudgetBytes = reservedVisibleBudgetBytes,
            hardCeilingBytes = hardCeilingBytes,
            awaitingUiCommitCount = awaitingUiCommitKeys.size,
            activelyRenderingCount = activelyRenderingKeys.size,
            optionalPrefetchCount = entries.keys.count { it in prefetchKeys },
            downsampledCount = downsampledCount,
            fallbackRetainedCount = fallbackEntries.size + entries.values.count { it.isFallbackResolution }
        )
    }

    private fun recalculateBytesLocked() {
        var primarySum = 0L
        val deadPrimary = mutableListOf<PdfTileKey>()
        for ((k, v) in entries) {
            if (v.tile.bitmap.isRecycled) {
                deadPrimary.add(k)
            } else {
                primarySum += v.recordedBytes.coerceAtLeast(0L)
            }
        }
        deadPrimary.forEach { entries.remove(it) }

        var fbSum = 0L
        val deadFb = mutableListOf<PdfTileKey>()
        for ((k, v) in fallbackEntries) {
            if (v.tile.bitmap.isRecycled || k in entries) {
                deadFb.add(k)
            } else {
                fbSum += v.recordedBytes.coerceAtLeast(0L)
            }
        }
        deadFb.forEach { fallbackEntries.remove(it) }

        currentBytes = primarySum.coerceAtLeast(0L)
        fallbackBytes = fbSum.coerceAtLeast(0L)
    }

    private fun rebuildAwaitingUiBitmapsLocked() {
        awaitingUiCommitBitmaps.clear()
        for (key in awaitingUiCommitKeys) {
            entries[key]?.tile?.bitmap?.takeIf { !it.isRecycled }?.let { awaitingUiCommitBitmaps.add(it) }
            fallbackEntries[key]?.tile?.bitmap?.takeIf { !it.isRecycled }?.let { awaitingUiCommitBitmaps.add(it) }
        }
    }

    private fun isProtectedVisibleTileLocked(key: PdfTileKey, bitmap: Bitmap): Boolean {
        return key in pinnedKeys ||
            key in awaitingUiCommitKeys ||
            key in activelyRenderingKeys ||
            bitmap in activeUiBitmaps ||
            bitmap in awaitingUiCommitBitmaps
    }

    private fun trimToBudgetLocked(protectKey: PdfTileKey?) {
        recalculateBytesLocked()
        if (currentBytes + fallbackBytes <= softBudgetBytes) return

        // Priority 1: Evict oldest strictly off-screen tiles (neither visible, awaiting-UI, rendering, nor prefetch).
        val offscreenIter = entries.entries.iterator()
        while (currentBytes + fallbackBytes > softBudgetBytes && offscreenIter.hasNext()) {
            val entry = offscreenIter.next()
            if (isProtectedVisibleTileLocked(entry.key, entry.value.tile.bitmap) ||
                entry.key in prefetchKeys
            ) {
                continue
            }
            enqueueDeferredLocked(entry.value.tile.bitmap)
            offscreenIter.remove()
            evictionCount++
            recalculateBytesLocked()
        }

        // Also purge any stale off-screen fallback entries first
        if (currentBytes + fallbackBytes > softBudgetBytes && fallbackEntries.isNotEmpty()) {
            val fbIter = fallbackEntries.entries.iterator()
            while (currentBytes + fallbackBytes > softBudgetBytes && fbIter.hasNext()) {
                val entry = fbIter.next()
                if (isProtectedVisibleTileLocked(entry.key, entry.value.tile.bitmap)) continue
                enqueueDeferredLocked(entry.value.tile.bitmap)
                fbIter.remove()
                recalculateBytesLocked()
            }
        }

        // Priority 2: Evict optional prefetch ring tiles when still above softBudgetBytes.
        if (currentBytes + fallbackBytes > softBudgetBytes) {
            val prefetchIter = entries.entries.iterator()
            while (currentBytes + fallbackBytes > softBudgetBytes && prefetchIter.hasNext()) {
                val entry = prefetchIter.next()
                if (isProtectedVisibleTileLocked(entry.key, entry.value.tile.bitmap)) {
                    continue
                }
                enqueueDeferredLocked(entry.value.tile.bitmap)
                prefetchIter.remove()
                evictionCount++
                recalculateBytesLocked()
            }
        }

        // Priority 3: If visible/awaiting-UI tiles exceed reservedVisibleBudgetBytes or approach hardCeilingBytes,
        // downsample visible tile bitmaps in-place to retain valid lower-resolution fallback tile content
        // BEFORE ever evicting a visible tile.
        val downsampleThreshold = minOf(reservedVisibleBudgetBytes, (hardCeilingBytes * 9L) / 10L)
        if (currentBytes + fallbackBytes > downsampleThreshold) {
            downsampleVisibleTilesInPlaceLocked(
                targetBudgetBytes = reservedVisibleBudgetBytes.coerceAtMost(hardCeilingBytes),
                protectKey = protectKey,
                includeProtectKey = false
            )
        }
        if (currentBytes + fallbackBytes > hardCeilingBytes) {
            downsampleVisibleTilesInPlaceLocked(
                targetBudgetBytes = hardCeilingBytes,
                protectKey = protectKey,
                includeProtectKey = true
            )
        }

        // Priority 4 (Hard safety ceiling last resort): Only if total memory STILL exceeds hardCeilingBytes
        // after downsampling, retire oldest non-active-UI entries while preserving a tiny fallback tile
        // whenever it fits under hardCeilingBytes.
        if (currentBytes + fallbackBytes <= hardCeilingBytes) return
        val ceilingIter = entries.entries.iterator()
        while (currentBytes + fallbackBytes > hardCeilingBytes && entries.size > 1 && ceilingIter.hasNext()) {
            val entry = ceilingIter.next()
            val key = entry.key
            val bmp = entry.value.tile.bitmap
            if (key == protectKey || bmp in activeUiBitmaps) continue

            // Build a tiny emergency fallback tile (e.g. 96px) if this tile is visible/awaiting-UI
            if (key in pinnedKeys || key in awaitingUiCommitKeys) {
                createDownsampledTile(entry.value.tile, maxDimensionPx = MIN_EMERGENCY_TILE_DIMENSION_PX)?.let { tiny ->
                    val tinyBytes = bitmapSizeBytes(tiny.bitmap)
                    if ((currentBytes - entry.value.recordedBytes) + fallbackBytes + tinyBytes <= hardCeilingBytes) {
                        fallbackEntries[key] = StoredTile(tiny, tinyBytes, isFallbackResolution = true)
                        if (key in awaitingUiCommitKeys) {
                            awaitingUiCommitBitmaps.add(tiny.bitmap)
                        }
                    } else if (!tiny.bitmap.isRecycled && tiny.bitmap !== bmp) {
                        runCatching { tiny.bitmap.recycle() }
                    }
                }
            }
            enqueueDeferredLocked(bmp)
            ceilingIter.remove()
            evictionCount++
            recalculateBytesLocked()
        }
        rebuildAwaitingUiBitmapsLocked()
    }

    private fun downsampleVisibleTilesInPlaceLocked(
        targetBudgetBytes: Long,
        protectKey: PdfTileKey?,
        includeProtectKey: Boolean
    ) {
        val candidateKeys = entries.keys.toList()
        for (key in candidateKeys) {
            if (currentBytes + fallbackBytes <= targetBudgetBytes) break
            if (!includeProtectKey && key == protectKey) continue
            val stored = entries[key] ?: continue
            val bmp = stored.tile.bitmap
            if (bmp.isRecycled) continue
            val maxDim = max(bmp.width, bmp.height)
            if (maxDim <= MIN_FALLBACK_TILE_DIMENSION_PX) continue

            val targetDim = (maxDim / 2).coerceAtLeast(MIN_FALLBACK_TILE_DIMENSION_PX)
            val scaledTile = createDownsampledTile(stored.tile, maxDimensionPx = targetDim) ?: continue
            val newBytes = bitmapSizeBytes(scaledTile.bitmap)
            if (newBytes >= stored.recordedBytes) {
                if (scaledTile.bitmap !== bmp && !scaledTile.bitmap.isRecycled) {
                    runCatching { scaledTile.bitmap.recycle() }
                }
                continue
            }

            entries[key] = StoredTile(
                tile = scaledTile,
                recordedBytes = newBytes,
                isFallbackResolution = true
            )
            if (key in awaitingUiCommitKeys) {
                awaitingUiCommitBitmaps.remove(bmp)
                awaitingUiCommitBitmaps.add(scaledTile.bitmap)
            }
            enqueueDeferredLocked(bmp)
            downsampledCount++
            recalculateBytesLocked()
        }
    }

    private fun createDownsampledTile(tile: PdfRenderedTile, maxDimensionPx: Int): PdfRenderedTile? {
        val src = tile.bitmap
        if (src.isRecycled || src.width <= 1 || src.height <= 1) return null
        val currentMax = max(src.width, src.height)
        if (currentMax <= maxDimensionPx) return null
        val ratio = maxDimensionPx.toFloat() / currentMax.toFloat()
        val dstW = (src.width * ratio).roundToInt().coerceAtLeast(32)
        val dstH = (src.height * ratio).roundToInt().coerceAtLeast(32)
        val scaled = runCatching { Bitmap.createScaledBitmap(src, dstW, dstH, true) }.getOrNull() ?: return null
        if (scaled === src) return null
        return tile.copy(bitmap = scaled)
    }

    private fun isBitmapReferencedLocked(bitmap: Bitmap): Boolean {
        return bitmap in activeUiBitmaps ||
            bitmap in awaitingUiCommitBitmaps ||
            entries.values.any { it.tile.bitmap === bitmap } ||
            fallbackEntries.values.any { it.tile.bitmap === bitmap }
    }

    private fun enqueueDeferredLocked(bitmap: Bitmap) {
        if (bitmap.isRecycled) return
        if (deferredRecycleQueue.none { it === bitmap }) {
            deferredRecycleQueue.addLast(bitmap)
        }
        var scanned = 0
        val maxScans = deferredRecycleQueue.size
        while (deferredRecycleQueue.size > MAX_DEFERRED_RECYCLE_BACKLOG && scanned < maxScans) {
            scanned++
            val candidate = deferredRecycleQueue.removeFirst()
            if (isBitmapReferencedLocked(candidate)) {
                deferredRecycleQueue.addLast(candidate)
            } else if (!candidate.isRecycled) {
                runCatching { candidate.recycle() }
            }
        }
    }

    private fun drainDeferredRecycleQueueLocked(toRecycle: MutableList<Bitmap>) {
        val remaining = ArrayDeque<Bitmap>()
        while (deferredRecycleQueue.isNotEmpty()) {
            val bmp = deferredRecycleQueue.removeFirst()
            if (isBitmapReferencedLocked(bmp)) {
                remaining.addLast(bmp)
            } else if (!bmp.isRecycled) {
                toRecycle.add(bmp)
            }
        }
        deferredRecycleQueue.addAll(remaining)
    }

    companion object {
        private const val MIN_BUDGET_BYTES = 256L * 1024L
        private const val DEFAULT_MIN_BUDGET_BYTES = 16L * 1024L * 1024L
        private const val DEFAULT_MAX_BUDGET_BYTES = 40L * 1024L * 1024L
        private const val MAX_DEFERRED_RECYCLE_BACKLOG = 32
        private const val MIN_FALLBACK_TILE_DIMENSION_PX = 160
        private const val MIN_EMERGENCY_TILE_DIMENSION_PX = 96

        fun defaultMemoryBudgetBytes(): Long {
            val maxHeap = Runtime.getRuntime().maxMemory().coerceAtLeast(64L * 1024L * 1024L)
            return (maxHeap / 8L).coerceIn(DEFAULT_MIN_BUDGET_BYTES, DEFAULT_MAX_BUDGET_BYTES)
        }

        fun defaultReservedVisibleBudgetBytes(softBytes: Long): Long =
            (softBytes + (softBytes / 2L)).coerceAtMost(56L * 1024L * 1024L)

        fun defaultHardCeilingBytes(softBytes: Long): Long =
            (softBytes * 2L).coerceAtMost(72L * 1024L * 1024L)

        fun bitmapSizeBytes(bitmap: Bitmap): Long {
            if (bitmap.isRecycled) {
                return (bitmap.width.coerceAtLeast(1).toLong() * bitmap.height.coerceAtLeast(1).toLong() * 4L)
            }
            val byteCount = runCatching { bitmap.allocationByteCount.toLong() }
                .getOrElse { runCatching { bitmap.byteCount.toLong() }.getOrDefault(0L) }
            return if (byteCount > 0L) {
                byteCount
            } else {
                (bitmap.width.coerceAtLeast(1).toLong() * bitmap.height.coerceAtLeast(1).toLong() * 4L)
            }
        }

        internal fun newIdentityBitmapSet(): MutableSet<Bitmap> =
            Collections.newSetFromMap(IdentityHashMap<Bitmap, Boolean>())

        internal fun recycleBitmapsSafely(bitmaps: List<Bitmap>) {
            val seen = newIdentityBitmapSet()
            for (bmp in bitmaps) {
                if (seen.add(bmp) && !bmp.isRecycled) {
                    runCatching { bmp.recycle() }
                }
            }
        }
    }
}

/**
 * Memory-bounded LRU cache for full-page preview renders across multi-page continuous layouts.
 *
 * Phase 2.8 visible-content protection, resolution step-down & fallback policy:
 * 1. Explicitly distinguishes 6 page states:
 *    - Currently visible pages (`visiblePinnedKeys`, with `dominantVisibleKey`)
 *    - Pages requested and actively rendering (`activelyRenderingKeys`)
 *    - Pages rendered and awaiting UI composition (`awaitingUiCommitKeys` / `awaitingUiCommitBitmaps`)
 *    - Pages actively displayed in Compose (`activeUiBitmaps`)
 *    - Adjacent prefetched pages (`adjacentPrefetchKeys`)
 *    - Optional off-screen prefetch (`optionalPrefetchKeys`) & ordinary off-screen cached pages
 * 2. Strict 6-stage eviction & fallback order:
 *    - Stage 1: Evict optional off-screen prefetch pages (`optionalPrefetchKeys`).
 *    - Stage 2: Evict ordinary off-screen cached pages.
 *    - Stage 3: Evict adjacent off-screen prefetch pages no longer needed when over `softBudgetBytes`.
 *    - Stage 4: Downsample non-dominant visible / awaiting-UI previews in-place when memory exceeds
 *      `reservedVisibleBudgetBytes` or approaches `hardCeilingBytes`, preserving page geometry and
 *      a crisp readable preview without evicting any visible page.
 *    - Stage 5: Downsample dominant / remaining visible previews in-place if needed to stay within
 *      `hardCeilingBytes`.
 *    - Stage 6: Only use last-resort eviction when `hardCeilingBytes` genuinely requires it, while
 *      retaining a compact low-resolution fallback preview in `lowResFallbacks` whenever within the
 *      hard ceiling and NEVER recycling any bitmap actively used by Compose UI.
 */
class PdfPagePreviewCache(
    maxBytes: Long = defaultPreviewBudgetBytes(),
    private val maxEntries: Int = DEFAULT_MAX_PAGES,
    reservedVisibleBytes: Long = defaultReservedVisibleBudgetBytes(maxBytes),
    hardCeilingBytes: Long = defaultHardCeilingBytes(maxBytes)
) {
    data class Key(
        val uriReference: String,
        val pageIndex: Int
    )

    private data class StoredPreview(
        val page: PdfRenderedPage,
        val recordedBytes: Long,
        val isFallbackResolution: Boolean = false
    )

    private val softBudgetBytes: Long = maxBytes.coerceAtLeast(MIN_PREVIEW_BUDGET_BYTES)
    private val reservedVisibleBudgetBytes: Long = reservedVisibleBytes.coerceAtLeast(softBudgetBytes)
    private val hardCeilingBytes: Long = hardCeilingBytes.coerceAtLeast(reservedVisibleBudgetBytes)

    private val lock = Any()
    private val entries = LinkedHashMap<Key, StoredPreview>(16, 0.75f, true)
    private val lowResFallbacks = LinkedHashMap<Key, StoredPreview>(12, 0.75f, true)

    private var visiblePinnedKeys: Set<Key> = emptySet()
    private var dominantVisibleKey: Key? = null
    private var adjacentPrefetchKeys: Set<Key> = emptySet()
    private var optionalPrefetchKeys: Set<Key> = emptySet()
    private var activelyRenderingKeys: Set<Key> = emptySet()
    private val awaitingUiCommitKeys = HashSet<Key>()
    private val awaitingUiCommitBitmaps: MutableSet<Bitmap> = PdfTileCache.newIdentityBitmapSet()
    private var activeUiBitmaps: MutableSet<Bitmap> = PdfTileCache.newIdentityBitmapSet()
    private val deferredRecycleQueue = ArrayDeque<Bitmap>()

    private var currentBytes: Long = 0L
    private var fallbackBytes: Long = 0L
    private var hitCount: Long = 0L
    private var missCount: Long = 0L
    private var evictionCount: Long = 0L
    private var downsampledCount: Long = 0L

    fun get(uriReference: String, pageIndex: Int): PdfRenderedPage? = synchronized(lock) {
        val key = Key(uriReference, pageIndex)
        val found = entries[key]
        if (found != null && !found.page.bitmap.isRecycled) {
            hitCount++
            return@synchronized found.page
        }
        if (found != null) {
            entries.remove(key)
            recalculateBytesLocked()
        }
        val fallback = lowResFallbacks[key]
        if (fallback != null && !fallback.page.bitmap.isRecycled) {
            hitCount++
            return@synchronized fallback.page
        }
        if (fallback != null) {
            lowResFallbacks.remove(key)
            recalculateBytesLocked()
        }
        missCount++
        null
    }

    /**
     * Returns true if `(uriReference, pageIndex)` is currently backed by a downsampled or emergency
     * low-resolution fallback preview so the ViewModel knows whether it can be upgraded later when
     * memory pressure subsides.
     */
    fun isFallbackResolution(uriReference: String, pageIndex: Int): Boolean = synchronized(lock) {
        val key = Key(uriReference, pageIndex)
        val primary = entries[key]
        if (primary != null && !primary.page.bitmap.isRecycled) {
            return@synchronized primary.isFallbackResolution
        }
        val fb = lowResFallbacks[key]
        fb != null && !fb.page.bitmap.isRecycled
    }

    fun put(uriReference: String, rendered: PdfRenderedPage) {
        if (rendered.bitmap.isRecycled) return
        val key = Key(uriReference, rendered.pageIndex)
        val bytes = PdfTileCache.bitmapSizeBytes(rendered.bitmap)
        synchronized(lock) {
            val existing = entries.remove(key)
            if (existing != null && existing.page.bitmap !== rendered.bitmap) {
                enqueueDeferredLocked(existing.page.bitmap)
            }
            val oldFallback = lowResFallbacks.remove(key)
            if (oldFallback != null &&
                oldFallback.page.bitmap !== rendered.bitmap &&
                oldFallback.page.bitmap !== existing?.page?.bitmap
            ) {
                enqueueDeferredLocked(oldFallback.page.bitmap)
            }

            entries[key] = StoredPreview(
                page = rendered,
                recordedBytes = bytes,
                isFallbackResolution = false
            )
            // Any visible or actively-rendering page inserted into the cache is immediately marked
            // as awaiting UI composition until Compose's DisposableEffect commits the bitmap.
            if (key in visiblePinnedKeys || key in activelyRenderingKeys) {
                awaitingUiCommitKeys.add(key)
                awaitingUiCommitBitmaps.add(rendered.bitmap)
            }
            recalculateBytesLocked()
            trimToBudgetLocked(protectKey = key)
        }
    }

    /**
     * Marks currently visible pages as pinned (highest retention priority), nearby adjacent pages
     * as secondary priority, and optional near-future prefetch pages as lowest off-screen priority.
     */
    fun setPinnedAndAdjacentPages(
        uriReference: String,
        visiblePages: Set<Int>,
        adjacentPages: Set<Int>,
        dominantPageIndex: Int? = null,
        optionalPrefetchPages: Set<Int> = emptySet()
    ) {
        synchronized(lock) {
            val nextVisible = visiblePages.mapTo(HashSet()) { Key(uriReference, it) }
            val nextAdjacent = adjacentPages
                .filter { it !in visiblePages }
                .mapTo(HashSet()) { Key(uriReference, it) }
            val nextOptional = optionalPrefetchPages
                .filter { it !in visiblePages && it !in adjacentPages }
                .mapTo(HashSet()) { Key(uriReference, it) }

            visiblePinnedKeys = nextVisible
            dominantVisibleKey = dominantPageIndex
                ?.takeIf { it in visiblePages }
                ?.let { Key(uriReference, it) }
                ?: nextVisible.firstOrNull()
            adjacentPrefetchKeys = nextAdjacent
            optionalPrefetchKeys = nextOptional

            // Any currently visible page that is already in cache but not yet in activeUiBitmaps
            // is awaiting UI composition and must be protected.
            for (vKey in nextVisible) {
                val bmp = entries[vKey]?.page?.bitmap ?: lowResFallbacks[vKey]?.page?.bitmap
                if (bmp != null && !bmp.isRecycled && bmp !in activeUiBitmaps) {
                    awaitingUiCommitKeys.add(vKey)
                }
            }
            awaitingUiCommitKeys.retainAll { it in nextVisible || it in activelyRenderingKeys }
            rebuildAwaitingUiBitmapsLocked()
            trimToBudgetLocked(protectKey = dominantVisibleKey)
        }
    }

    /**
     * Legacy convenience overload treating all supplied [pageIndices] as visible pinned pages.
     */
    fun setPinnedPages(uriReference: String, pageIndices: Set<Int>) {
        setPinnedAndAdjacentPages(
            uriReference = uriReference,
            visiblePages = pageIndices,
            adjacentPages = emptySet()
        )
    }

    /**
     * Tracks pages currently requested or in-flight in the preview worker so existing previews for
     * those pages are never discarded before replacement bitmaps arrive and commit to UI.
     */
    fun setActivelyRenderingPages(uriReference: String, renderingPages: Set<Int>) {
        synchronized(lock) {
            activelyRenderingKeys = renderingPages.mapTo(HashSet()) { Key(uriReference, it) }
            rebuildAwaitingUiBitmapsLocked()
        }
    }

    fun reservedVisibleBudgetBytes(): Long = reservedVisibleBudgetBytes

    fun hardCeilingBudgetBytes(): Long = hardCeilingBytes

    fun snapshotForDocument(uriReference: String): Map<Int, PdfRenderedPage> = synchronized(lock) {
        val out = LinkedHashMap<Int, PdfRenderedPage>()
        for ((k, v) in lowResFallbacks) {
            if (k.uriReference == uriReference && !v.page.bitmap.isRecycled) {
                out[k.pageIndex] = v.page
            }
        }
        for ((k, v) in entries) {
            if (k.uriReference == uriReference && !v.page.bitmap.isRecycled) {
                out[k.pageIndex] = v.page
            }
        }
        out
    }

    fun onPreviewsCommittedInUi(activeBitmaps: Set<Bitmap>) {
        val toRecycle = mutableListOf<Bitmap>()
        synchronized(lock) {
            val nextActive = PdfTileCache.newIdentityBitmapSet()
            activeBitmaps.forEach { if (!it.isRecycled) nextActive.add(it) }
            activeUiBitmaps = nextActive

            // Once Compose has committed activeBitmaps, clear awaitingUiCommitKeys whose bitmaps
            // are now actively tracked in activeUiBitmaps (or were superseded).
            awaitingUiCommitKeys.retainAll { key ->
                val bmp = entries[key]?.page?.bitmap ?: lowResFallbacks[key]?.page?.bitmap
                bmp != null && bmp !in activeUiBitmaps && key in activelyRenderingKeys
            }
            rebuildAwaitingUiBitmapsLocked()
            drainDeferredRecycleQueueLocked(toRecycle)
        }
        PdfTileCache.recycleBitmapsSafely(toRecycle)
    }

    fun evictDocument(uriReference: String) {
        synchronized(lock) {
            val iter = entries.entries.iterator()
            while (iter.hasNext()) {
                val entry = iter.next()
                if (entry.key.uriReference == uriReference) {
                    enqueueDeferredLocked(entry.value.page.bitmap)
                    iter.remove()
                    evictionCount++
                }
            }
            val fbIter = lowResFallbacks.entries.iterator()
            while (fbIter.hasNext()) {
                val entry = fbIter.next()
                if (entry.key.uriReference == uriReference) {
                    enqueueDeferredLocked(entry.value.page.bitmap)
                    fbIter.remove()
                }
            }
            visiblePinnedKeys = visiblePinnedKeys.filterTo(HashSet()) { it.uriReference != uriReference }
            if (dominantVisibleKey?.uriReference == uriReference) {
                dominantVisibleKey = null
            }
            adjacentPrefetchKeys = adjacentPrefetchKeys.filterTo(HashSet()) { it.uriReference != uriReference }
            optionalPrefetchKeys = optionalPrefetchKeys.filterTo(HashSet()) { it.uriReference != uriReference }
            activelyRenderingKeys = activelyRenderingKeys.filterTo(HashSet()) { it.uriReference != uriReference }
            awaitingUiCommitKeys.removeAll { it.uriReference == uriReference }
            rebuildAwaitingUiBitmapsLocked()
            recalculateBytesLocked()
        }
    }

    fun clearAllAndRecycle() {
        val toRecycle = mutableListOf<Bitmap>()
        synchronized(lock) {
            entries.values.forEach { toRecycle.add(it.page.bitmap) }
            entries.clear()
            lowResFallbacks.values.forEach { toRecycle.add(it.page.bitmap) }
            lowResFallbacks.clear()
            while (deferredRecycleQueue.isNotEmpty()) {
                toRecycle.add(deferredRecycleQueue.removeFirst())
            }
            visiblePinnedKeys = emptySet()
            dominantVisibleKey = null
            adjacentPrefetchKeys = emptySet()
            optionalPrefetchKeys = emptySet()
            activelyRenderingKeys = emptySet()
            awaitingUiCommitKeys.clear()
            awaitingUiCommitBitmaps.clear()
            activeUiBitmaps.clear()
            currentBytes = 0L
            fallbackBytes = 0L
        }
        PdfTileCache.recycleBitmapsSafely(toRecycle)
    }

    fun stats(): PdfTileCacheStats = synchronized(lock) {
        recalculateBytesLocked()
        val activePinned = visiblePinnedKeys.count { key ->
            entries[key]?.page?.bitmap?.isRecycled == false ||
                lowResFallbacks[key]?.page?.bitmap?.isRecycled == false
        }
        PdfTileCacheStats(
            entryCount = entries.size,
            currentBytes = currentBytes + fallbackBytes,
            maxBytes = softBudgetBytes,
            hitCount = hitCount,
            missCount = missCount,
            evictionCount = evictionCount,
            deferredRecycleCount = deferredRecycleQueue.size,
            pinnedCount = activePinned,
            reservedVisibleBudgetBytes = reservedVisibleBudgetBytes,
            hardCeilingBytes = hardCeilingBytes,
            awaitingUiCommitCount = awaitingUiCommitKeys.size,
            activelyRenderingCount = activelyRenderingKeys.size,
            adjacentPrefetchCount = entries.keys.count { it in adjacentPrefetchKeys },
            optionalPrefetchCount = entries.keys.count { it in optionalPrefetchKeys },
            downsampledCount = downsampledCount,
            fallbackRetainedCount = lowResFallbacks.size + entries.values.count { it.isFallbackResolution }
        )
    }

    private fun recalculateBytesLocked() {
        var primarySum = 0L
        val deadPrimary = mutableListOf<Key>()
        for ((k, v) in entries) {
            if (v.page.bitmap.isRecycled) {
                deadPrimary.add(k)
            } else {
                primarySum += v.recordedBytes.coerceAtLeast(0L)
            }
        }
        deadPrimary.forEach { entries.remove(it) }

        var fbSum = 0L
        val deadFb = mutableListOf<Key>()
        for ((k, v) in lowResFallbacks) {
            if (v.page.bitmap.isRecycled || k in entries) {
                deadFb.add(k)
            } else {
                fbSum += v.recordedBytes.coerceAtLeast(0L)
            }
        }
        deadFb.forEach { lowResFallbacks.remove(it) }

        currentBytes = primarySum.coerceAtLeast(0L)
        fallbackBytes = fbSum.coerceAtLeast(0L)
    }

    private fun rebuildAwaitingUiBitmapsLocked() {
        awaitingUiCommitBitmaps.clear()
        for (key in awaitingUiCommitKeys) {
            entries[key]?.page?.bitmap?.takeIf { !it.isRecycled }?.let { awaitingUiCommitBitmaps.add(it) }
            lowResFallbacks[key]?.page?.bitmap?.takeIf { !it.isRecycled }?.let { awaitingUiCommitBitmaps.add(it) }
        }
    }

    private fun isVisibleOrInPipelineLocked(key: Key, bitmap: Bitmap): Boolean {
        return key in visiblePinnedKeys ||
            key in activelyRenderingKeys ||
            key in awaitingUiCommitKeys ||
            bitmap in activeUiBitmaps ||
            bitmap in awaitingUiCommitBitmaps
    }

    private fun trimToBudgetLocked(protectKey: Key?) {
        recalculateBytesLocked()
        val protectedCount = (visiblePinnedKeys + awaitingUiCommitKeys + activelyRenderingKeys).size
        val effectiveMaxEntries = maxOf(maxEntries, protectedCount)
        if (currentBytes + fallbackBytes <= softBudgetBytes && entries.size <= effectiveMaxEntries) return

        // Stage 1: Evict optional off-screen prefetch entries first.
        if (optionalPrefetchKeys.isNotEmpty()) {
            val optIter = entries.entries.iterator()
            while ((currentBytes + fallbackBytes > softBudgetBytes || entries.size > effectiveMaxEntries) &&
                optIter.hasNext()
            ) {
                val entry = optIter.next()
                if (entry.key !in optionalPrefetchKeys ||
                    isVisibleOrInPipelineLocked(entry.key, entry.value.page.bitmap)
                ) {
                    continue
                }
                enqueueDeferredLocked(entry.value.page.bitmap)
                optIter.remove()
                evictionCount++
                recalculateBytesLocked()
            }
        }

        // Stage 2: Evict ordinary off-screen cache entries (neither visible, rendering, awaiting-UI, nor adjacent).
        val offscreenIter = entries.entries.iterator()
        while ((currentBytes + fallbackBytes > softBudgetBytes || entries.size > effectiveMaxEntries) &&
            offscreenIter.hasNext()
        ) {
            val entry = offscreenIter.next()
            if (entry.key == protectKey ||
                isVisibleOrInPipelineLocked(entry.key, entry.value.page.bitmap) ||
                entry.key in adjacentPrefetchKeys
            ) {
                continue
            }
            enqueueDeferredLocked(entry.value.page.bitmap)
            offscreenIter.remove()
            evictionCount++
            recalculateBytesLocked()
        }

        // Also clean up any off-screen lowResFallbacks before touching adjacent or visible content
        if (currentBytes + fallbackBytes > softBudgetBytes && lowResFallbacks.isNotEmpty()) {
            val fbIter = lowResFallbacks.entries.iterator()
            while (currentBytes + fallbackBytes > softBudgetBytes && fbIter.hasNext()) {
                val entry = fbIter.next()
                if (entry.key == protectKey || isVisibleOrInPipelineLocked(entry.key, entry.value.page.bitmap)) continue
                enqueueDeferredLocked(entry.value.page.bitmap)
                fbIter.remove()
                recalculateBytesLocked()
            }
        }

        // Stage 3: Evict adjacent prefetch entries that are no longer needed when still above soft budget.
        if (currentBytes + fallbackBytes > softBudgetBytes || entries.size > effectiveMaxEntries) {
            val adjacentIter = entries.entries.iterator()
            while ((currentBytes + fallbackBytes > softBudgetBytes || entries.size > effectiveMaxEntries) &&
                adjacentIter.hasNext()
            ) {
                val entry = adjacentIter.next()
                if (entry.key == protectKey ||
                    isVisibleOrInPipelineLocked(entry.key, entry.value.page.bitmap)
                ) {
                    continue
                }
                enqueueDeferredLocked(entry.value.page.bitmap)
                adjacentIter.remove()
                evictionCount++
                recalculateBytesLocked()
            }
        }

        // Stage 4: If visible/awaiting-UI pages exceed reservedVisibleBudgetBytes or approach hardCeilingBytes,
        // reduce the resolution of NON-DOMINANT visible previews in-place before ever evicting a visible page.
        val stepDownThreshold = minOf(reservedVisibleBudgetBytes, (hardCeilingBytes * 9L) / 10L)
        if (currentBytes + fallbackBytes > stepDownThreshold) {
            downsampleVisiblePreviewsInPlaceLocked(
                targetBudgetBytes = reservedVisibleBudgetBytes.coerceAtMost(hardCeilingBytes),
                includeDominantAndProtectKey = false,
                protectKey = protectKey,
                minTargetWidthPx = FALLBACK_PREVIEW_WIDTH_PX
            )
        }

        // Stage 5: If total bytes STILL exceed hardCeilingBytes, downsample remaining visible/dominant
        // previews in-place down to compact fallback resolution so every visible page stays non-blank.
        if (currentBytes + fallbackBytes > hardCeilingBytes) {
            downsampleVisiblePreviewsInPlaceLocked(
                targetBudgetBytes = hardCeilingBytes,
                includeDominantAndProtectKey = true,
                protectKey = protectKey,
                minTargetWidthPx = MIN_EMERGENCY_PREVIEW_WIDTH_PX
            )
        }

        // Stage 6 (Last-resort hard safety ceiling only): Only if total memory STILL exceeds
        // hardCeilingBytes after in-place downsampling, retire oldest non-active-UI entries while
        // retaining an emergency low-resolution fallback preview whenever it fits within hardCeilingBytes.
        if (currentBytes + fallbackBytes <= hardCeilingBytes) return
        val ceilingIter = entries.entries.iterator()
        while (currentBytes + fallbackBytes > hardCeilingBytes && entries.size > 1 && ceilingIter.hasNext()) {
            val entry = ceilingIter.next()
            val key = entry.key
            val bmp = entry.value.page.bitmap
            if (key == protectKey || bmp in activeUiBitmaps) continue

            // Preserve a tiny emergency fallback preview for visible/awaiting-UI pages if budget permits
            if (key in visiblePinnedKeys || key in awaitingUiCommitKeys || key in activelyRenderingKeys) {
                createDownsampledPreview(
                    page = entry.value.page,
                    targetWidthPx = MIN_EMERGENCY_PREVIEW_WIDTH_PX
                )?.let { emergencyPage ->
                    val emergencyBytes = PdfTileCache.bitmapSizeBytes(emergencyPage.bitmap)
                    val projected = (currentBytes - entry.value.recordedBytes) + fallbackBytes + emergencyBytes
                    if (projected <= hardCeilingBytes) {
                        lowResFallbacks[key] = StoredPreview(
                            page = emergencyPage,
                            recordedBytes = emergencyBytes,
                            isFallbackResolution = true
                        )
                        if (key in awaitingUiCommitKeys) {
                            awaitingUiCommitBitmaps.add(emergencyPage.bitmap)
                        }
                    } else if (!emergencyPage.bitmap.isRecycled && emergencyPage.bitmap !== bmp) {
                        runCatching { emergencyPage.bitmap.recycle() }
                    }
                }
            }

            enqueueDeferredLocked(bmp)
            ceilingIter.remove()
            evictionCount++
            recalculateBytesLocked()
        }
        rebuildAwaitingUiBitmapsLocked()
    }

    private fun downsampleVisiblePreviewsInPlaceLocked(
        targetBudgetBytes: Long,
        includeDominantAndProtectKey: Boolean,
        protectKey: Key?,
        minTargetWidthPx: Int
    ) {
        val activeCount = entries.size.coerceAtLeast(1)
        val perEntryBudgetBytes = (targetBudgetBytes / activeCount.toLong()).coerceAtLeast(64L * 1024L)
        val candidateKeys = entries.keys.toList()

        for (key in candidateKeys) {
            if (currentBytes + fallbackBytes <= targetBudgetBytes) break
            val isDominantOrProtect = (key == dominantVisibleKey || key == protectKey)
            if (!includeDominantAndProtectKey && isDominantOrProtect) continue

            val stored = entries[key] ?: continue
            val bmp = stored.page.bitmap
            if (bmp.isRecycled || bmp.width <= minTargetWidthPx) continue

            val aspect = (bmp.width.toDouble() / bmp.height.coerceAtLeast(1).toDouble()).coerceIn(0.2, 5.0)
            val budgetFittedWidth = sqrt((perEntryBudgetBytes.toDouble() * aspect) / 4.0).roundToInt()
            val halfWidth = bmp.width / 2
            val desiredFallbackWidth = minOf(halfWidth, budgetFittedWidth)
                .coerceIn(minTargetWidthPx, (bmp.width - 16).coerceAtLeast(minTargetWidthPx))

            val downsampled = createDownsampledPreview(stored.page, desiredFallbackWidth) ?: continue
            val newBytes = PdfTileCache.bitmapSizeBytes(downsampled.bitmap)
            if (newBytes >= stored.recordedBytes) {
                if (downsampled.bitmap !== bmp && !downsampled.bitmap.isRecycled) {
                    runCatching { downsampled.bitmap.recycle() }
                }
                continue
            }

            entries[key] = StoredPreview(
                page = downsampled,
                recordedBytes = newBytes,
                isFallbackResolution = true
            )
            if (key in awaitingUiCommitKeys) {
                awaitingUiCommitBitmaps.remove(bmp)
                awaitingUiCommitBitmaps.add(downsampled.bitmap)
            }
            enqueueDeferredLocked(bmp)
            downsampledCount++
            recalculateBytesLocked()
        }
    }

    private fun createDownsampledPreview(page: PdfRenderedPage, targetWidthPx: Int): PdfRenderedPage? {
        val src = page.bitmap
        if (src.isRecycled || src.width <= 1 || src.height <= 1) return null
        val clampedW = targetWidthPx.coerceAtLeast(48)
        if (src.width <= clampedW) return null
        val scale = clampedW.toFloat() / src.width.toFloat()
        val dstW = clampedW
        val dstH = (src.height * scale).roundToInt().coerceAtLeast(48)
        val scaled = runCatching { Bitmap.createScaledBitmap(src, dstW, dstH, true) }.getOrNull() ?: return null
        if (scaled === src) return null
        return page.copy(bitmap = scaled)
    }

    private fun isBitmapReferencedLocked(bitmap: Bitmap): Boolean {
        return bitmap in activeUiBitmaps ||
            bitmap in awaitingUiCommitBitmaps ||
            entries.values.any { it.page.bitmap === bitmap } ||
            lowResFallbacks.values.any { it.page.bitmap === bitmap }
    }

    private fun enqueueDeferredLocked(bitmap: Bitmap) {
        if (bitmap.isRecycled) return
        if (deferredRecycleQueue.none { it === bitmap }) {
            deferredRecycleQueue.addLast(bitmap)
        }
        var scanned = 0
        val maxScans = deferredRecycleQueue.size
        while (deferredRecycleQueue.size > MAX_DEFERRED_BACKLOG && scanned < maxScans) {
            scanned++
            val candidate = deferredRecycleQueue.removeFirst()
            if (isBitmapReferencedLocked(candidate)) {
                deferredRecycleQueue.addLast(candidate)
            } else if (!candidate.isRecycled) {
                runCatching { candidate.recycle() }
            }
        }
    }

    private fun drainDeferredRecycleQueueLocked(toRecycle: MutableList<Bitmap>) {
        val remaining = ArrayDeque<Bitmap>()
        while (deferredRecycleQueue.isNotEmpty()) {
            val bmp = deferredRecycleQueue.removeFirst()
            if (isBitmapReferencedLocked(bmp)) {
                remaining.addLast(bmp)
            } else if (!bmp.isRecycled) {
                toRecycle.add(bmp)
            }
        }
        deferredRecycleQueue.addAll(remaining)
    }

    companion object {
        private const val MIN_PREVIEW_BUDGET_BYTES = 256L * 1024L
        private const val DEFAULT_MAX_PAGES = 10
        private const val MAX_DEFERRED_BACKLOG = 20
        private const val FALLBACK_PREVIEW_WIDTH_PX = 220
        private const val MIN_EMERGENCY_PREVIEW_WIDTH_PX = 120

        fun defaultPreviewBudgetBytes(): Long {
            val maxHeap = Runtime.getRuntime().maxMemory().coerceAtLeast(64L * 1024L * 1024L)
            return (maxHeap / 10L).coerceIn(14L * 1024L * 1024L, 28L * 1024L * 1024L)
        }

        fun defaultReservedVisibleBudgetBytes(softBytes: Long): Long =
            (softBytes + (softBytes / 2L)).coerceAtMost(40L * 1024L * 1024L)

        fun defaultHardCeilingBytes(softBytes: Long): Long =
            (softBytes * 2L).coerceAtMost(56L * 1024L * 1024L)
    }
}
