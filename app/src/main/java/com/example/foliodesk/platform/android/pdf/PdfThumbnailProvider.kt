package com.example.foliodesk.platform.android.pdf

import android.content.Context
import android.graphics.Bitmap
import android.util.LruCache
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/**
 * Lightweight, LRU-cached PDF page thumbnail renderer reusing [AndroidPdfRendererEngine].
 * Keeps memory bounded while rendering visual page previews for Remove, Extract, Organize, Rotate, and Split.
 */
class PdfThumbnailProvider(
    private val context: Context,
    private val logger: DiagnosticLogger
) {
    private val cache = object : LruCache<String, Bitmap>(24 * 1024) { // ~24 MB KB cap
        override fun sizeOf(key: String, value: Bitmap): Int = (value.byteCount / 1024).coerceAtLeast(1)
    }

    private val engineMutex = Mutex()
    private var activeUri: String? = null
    private var engine: AndroidPdfRendererEngine? = null

    suspend fun loadThumbnail(uriReference: String, pageIndex: Int, widthPx: Int = 220): Bitmap? =
        withContext(Dispatchers.IO) {
            val cacheKey = "$uriReference#$pageIndex@$widthPx"
            cache.get(cacheKey)?.let { if (!it.isRecycled) return@withContext it }

            engineMutex.withLock {
                if (activeUri != uriReference || engine == null) {
                    engine?.close()
                    val fresh = AndroidPdfRendererEngine(context, logger)
                    when (fresh.open(uriReference)) {
                        is PdfOpenResult.Opened -> {
                            engine = fresh
                            activeUri = uriReference
                        }

                        is PdfOpenResult.Failed -> {
                            fresh.close()
                            engine = null
                            activeUri = null
                            return@withContext null
                        }
                    }
                }
                val rendered = engine?.renderPage(pageIndex, widthPx)?.getOrNull()?.bitmap ?: return@withContext null
                cache.put(cacheKey, rendered)
                rendered
            }
        }

    suspend fun close() {
        engineMutex.withLock {
            engine?.close()
            engine = null
            activeUri = null
        }
    }
}
