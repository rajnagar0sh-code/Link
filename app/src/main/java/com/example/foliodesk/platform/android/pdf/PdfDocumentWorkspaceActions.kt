package com.example.foliodesk.platform.android.pdf

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import android.print.PageRange
import android.print.PrintAttributes
import android.print.PrintDocumentAdapter
import android.print.PrintDocumentInfo
import android.print.PrintManager
import android.provider.DocumentsContract
import androidx.core.content.FileProvider
import com.example.foliodesk.core.shared.domain.viewer.PdfPageTextLayer
import com.example.foliodesk.core.shared.domain.viewer.PdfTextSearchEngine
import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import com.example.foliodesk.core.shared.ocr.OcrTextSource
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.example.foliodesk.platform.android.processing.PdfFileIo
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream

data class PdfTextMatch(
    val matchIndex: Int,
    val pageIndex: Int,
    val snippet: String,
    val matchedText: String = "",
    val charStart: Int = 0,
    val charEnd: Int = 0,
    val boundingBoxes: List<OcrBoundingBox> = emptyList(),
    val source: OcrTextSource = OcrTextSource.EMBEDDED
) {
    val primaryBoundingBox: OcrBoundingBox?
        get() = OcrBoundingBox.merge(boundingBoxes)
}

sealed interface PdfTextExtractionResult {
    data class Extracted(
        val pageTexts: List<String>,
        val totalCharacterCount: Int,
        val pageLayers: List<PdfPageTextLayer> = emptyList()
    ) : PdfTextExtractionResult

    data class Failed(val reason: String) : PdfTextExtractionResult
}

sealed interface PdfSearchState {
    data object Idle : PdfSearchState
    data class Searching(val query: String) : PdfSearchState
    data class Results(
        val query: String,
        val matches: List<PdfTextMatch>,
        val activeMatchIndex: Int
    ) : PdfSearchState

    data class NoMatches(val query: String) : PdfSearchState
    data class NoSearchableText(
        val message: String = "This PDF has no searchable text layer. Run OCR to recognize text and make it searchable and selectable."
    ) : PdfSearchState
}

sealed interface PdfRenameResult {
    data class Renamed(
        val newFileName: String,
        val newUriReference: String
    ) : PdfRenameResult

    data class UnsupportedByProvider(
        val suggestedFileName: String,
        val message: String
    ) : PdfRenameResult

    data class Failed(val message: String) : PdfRenameResult
}

/**
 * Android PDF Reader document actions:
 * - Real PDFBox text extraction & in-document text search
 * - Honest file renaming (app-managed files & SAF `FLAG_SUPPORTS_RENAME` providers, with honest fallback)
 * - Save a Copy streaming with non-zero output verification
 * - Android native printing via [PrintManager] and [PdfStreamPrintDocumentAdapter]
 */
class PdfDocumentWorkspaceActions(
    private val context: Context,
    private val fileIo: PdfFileIo,
    private val logger: DiagnosticLogger
) {

    fun sanitizePdfFileName(rawName: String): String? {
        val trimmed = rawName
            .trim()
            .replace('/', '_')
            .replace('\\', '_')
            .replace("\u0000", "")
        if (trimmed.isBlank() || trimmed == "." || trimmed == "..") return null
        return if (trimmed.endsWith(".pdf", ignoreCase = true)) {
            val stem = trimmed.dropLast(4).trim()
            if (stem.isBlank()) return null
            "$stem.pdf"
        } else {
            "$trimmed.pdf"
        }
    }

    private val positionedTextExtractor = PositionedPdfTextExtractor()

    /**
     * Extracts structured word-positioned text layers page-by-page from a PDF document for
     * interactive text selection, copy, and exact-coordinate in-reader search.
     * Never simulates OCR: if a document has no text layer, [totalCharacterCount] is 0.
     */
    suspend fun extractPageTexts(uriReference: String): PdfTextExtractionResult = withContext(Dispatchers.IO) {
        fileIo.ensureInitialized()
        val tempWork = fileIo.createWorkDirectory("search_${System.nanoTime()}")
        try {
            val localFile = fileIo.materializeInput(uriReference, tempWork, "search").getOrElse {
                return@withContext PdfTextExtractionResult.Failed("Unable to read PDF for text extraction.")
            }
            try {
                PDDocument.load(localFile, MemoryUsageSetting.setupTempFileOnly()).use { doc ->
                    val layers = positionedTextExtractor.extractAllPageLayers(doc)
                    val texts = layers.map { it.fullText }
                    val totalChars = layers.sumOf { layer ->
                        layer.fullText.count { !it.isWhitespace() }
                    }
                    PdfTextExtractionResult.Extracted(
                        pageTexts = texts,
                        totalCharacterCount = totalChars,
                        pageLayers = layers
                    )
                }
            } catch (t: Throwable) {
                logger.warn("PdfWorkspaceActions", "Text extraction failed: ${t::class.simpleName}")
                PdfTextExtractionResult.Failed("Unable to inspect text layer for this PDF.")
            }
        } finally {
            fileIo.deleteSafely(tempWork)
        }
    }

    /**
     * Searches structured positioned page layers using the shared Unicode-aware [PdfTextSearchEngine]
     * so every match carries exact character ranges and normalized page bounding boxes.
     */
    fun searchPageLayers(
        pageLayers: List<PdfPageTextLayer>,
        rawQuery: String
    ): PdfSearchState {
        val hasAnySelectableText = pageLayers.any { it.hasSelectableText }
        if (!hasAnySelectableText) {
            return PdfSearchState.NoSearchableText()
        }
        val query = rawQuery.trim()
        if (query.isEmpty()) {
            return PdfSearchState.Idle
        }

        val indexedMatches = PdfTextSearchEngine.search(
            pageLayers = pageLayers,
            rawQuery = query,
            maxMatches = MAX_SEARCH_MATCHES
        )
        if (indexedMatches.isEmpty()) {
            return PdfSearchState.NoMatches(query = query)
        }

        val matches = indexedMatches.map { indexed ->
            PdfTextMatch(
                matchIndex = indexed.matchIndex,
                pageIndex = indexed.pageIndex,
                snippet = indexed.snippet,
                matchedText = indexed.matchedText,
                charStart = indexed.charStart,
                charEnd = indexed.charEnd,
                boundingBoxes = indexed.boundingBoxes,
                source = indexed.source
            )
        }
        return PdfSearchState.Results(
            query = query,
            matches = matches,
            activeMatchIndex = 0
        )
    }

    /**
     * Backward-compatible plain-text search helper retained for existing callers/tests.
     */
    fun searchExtractedPages(
        pageTexts: List<String>,
        totalCharacterCount: Int,
        rawQuery: String
    ): PdfSearchState {
        if (totalCharacterCount <= 0 || pageTexts.all { it.isBlank() }) {
            return PdfSearchState.NoSearchableText()
        }
        val query = rawQuery.trim()
        if (query.isEmpty()) {
            return PdfSearchState.Idle
        }

        val matches = mutableListOf<PdfTextMatch>()
        pageTexts.forEachIndexed { pageIndex, pageText ->
            if (pageText.isNotBlank()) {
                var searchFrom = 0
                while (searchFrom < pageText.length && matches.size < MAX_SEARCH_MATCHES) {
                    val foundAt = pageText.indexOf(query, startIndex = searchFrom, ignoreCase = true)
                    if (foundAt < 0) break

                    val snippetStart = (foundAt - 32).coerceAtLeast(0)
                    val snippetEnd = (foundAt + query.length + 44).coerceAtMost(pageText.length)
                    val prefix = if (snippetStart > 0) "…" else ""
                    val suffix = if (snippetEnd < pageText.length) "…" else ""
                    val snippet = prefix + pageText.substring(snippetStart, snippetEnd).trim() + suffix

                    matches.add(
                        PdfTextMatch(
                            matchIndex = matches.size,
                            pageIndex = pageIndex,
                            snippet = snippet,
                            matchedText = pageText.substring(foundAt, (foundAt + query.length).coerceAtMost(pageText.length)),
                            charStart = foundAt,
                            charEnd = (foundAt + query.length).coerceAtMost(pageText.length)
                        )
                    )
                    searchFrom = foundAt + query.length.coerceAtLeast(1)
                }
            }
        }

        return if (matches.isEmpty()) {
            PdfSearchState.NoMatches(query = query)
        } else {
            PdfSearchState.Results(
                query = query,
                matches = matches,
                activeMatchIndex = 0
            )
        }
    }

    /**
     * Performs a real rename when supported by the backing storage:
     * 1. For app-managed files (`file://` or `processed_pdfs` FileProvider URIs), renames on disk
     *    without overwriting any existing file.
     * 2. For SAF `content://` URIs, queries `COLUMN_FLAGS` for `FLAG_SUPPORTS_RENAME` and calls
     *    `DocumentsContract.renameDocument`.
     * 3. If the storage provider does not allow renaming, returns [PdfRenameResult.UnsupportedByProvider]
     *    so the caller never falsely claims the document was renamed and can offer Save a Copy.
     */
    suspend fun renameDocument(
        uriReference: String,
        requestedName: String
    ): PdfRenameResult = withContext(Dispatchers.IO) {
        val sanitizedName = sanitizePdfFileName(requestedName)
            ?: return@withContext PdfRenameResult.Failed("Enter a valid PDF file name.")

        // Case 1: App-managed local file or processed_outputs FileProvider URI
        val localFile = fileIo.resolveLocalFile(uriReference)
        if (localFile != null && localFile.exists()) {
            val parentDir = localFile.parentFile
                ?: return@withContext PdfRenameResult.Failed("Unable to locate parent directory for rename.")
            val targetFile = File(parentDir, sanitizedName)

            if (targetFile.absolutePath == localFile.absolutePath) {
                return@withContext PdfRenameResult.Renamed(
                    newFileName = sanitizedName,
                    newUriReference = uriReference
                )
            }
            if (targetFile.exists()) {
                return@withContext PdfRenameResult.Failed(
                    "A file named \"$sanitizedName\" already exists. Choose a different name."
                )
            }
            val renamedOk = runCatching { localFile.renameTo(targetFile) }.getOrDefault(false)
            if (!renamedOk || !targetFile.exists()) {
                return@withContext PdfRenameResult.Failed("Failed to rename local PDF file.")
            }

            val newUriRef = if (uriReference.startsWith("file://", ignoreCase = true)) {
                Uri.fromFile(targetFile).toString()
            } else {
                val authority = "${context.packageName}.fileprovider"
                runCatching {
                    FileProvider.getUriForFile(context, authority, targetFile).toString()
                }.getOrElse {
                    Uri.fromFile(targetFile).toString()
                }
            }
            logger.info("PdfWorkspaceActions", "Renamed app-managed PDF file to $sanitizedName")
            return@withContext PdfRenameResult.Renamed(
                newFileName = sanitizedName,
                newUriReference = newUriRef
            )
        }

        // Case 2: SAF content:// URI
        val uri = runCatching { Uri.parse(uriReference) }.getOrNull()
        if (uri != null && uri.scheme.equals("content", ignoreCase = true)) {
            val isDocUri = runCatching { DocumentsContract.isDocumentUri(context, uri) }.getOrDefault(false)
            val supportsRename = if (isDocUri) {
                querySafSupportsRename(uri)
            } else {
                false
            }

            if (isDocUri && supportsRename) {
                val renamedUri = runCatching {
                    DocumentsContract.renameDocument(context.contentResolver, uri, sanitizedName)
                }.getOrNull()

                if (renamedUri != null) {
                    runCatching {
                        context.contentResolver.takePersistableUriPermission(
                            renamedUri,
                            Intent.FLAG_GRANT_READ_URI_PERMISSION
                        )
                    }
                    logger.info("PdfWorkspaceActions", "Renamed SAF document via DocumentsContract")
                    return@withContext PdfRenameResult.Renamed(
                        newFileName = sanitizedName,
                        newUriReference = renamedUri.toString()
                    )
                }
            }

            return@withContext PdfRenameResult.UnsupportedByProvider(
                suggestedFileName = sanitizedName,
                message = "This storage provider does not allow in-place renaming. You can save a copy as \"$sanitizedName\" instead."
            )
        }

        PdfRenameResult.UnsupportedByProvider(
            suggestedFileName = sanitizedName,
            message = "In-place renaming is not supported for this document source. Save a copy as \"$sanitizedName\" instead."
        )
    }

    suspend fun saveCopyToDestinationUri(
        sourceUriReference: String,
        destinationUri: Uri
    ): Result<Long> = fileIo.exportToDestinationUri(sourceUriReference, destinationUri)

    /**
     * Initiates a system print job using Android's [PrintManager] and a streaming PDF [PrintDocumentAdapter].
     */
    fun printPdfDocument(
        activityContext: Context,
        uriReference: String,
        documentName: String,
        pageCount: Int
    ): Result<PrintDocumentAdapter> {
        val brandName = com.example.foliodesk.presentation.brand.BrandIdentity.PRODUCT_NAME
        val adapter = PdfStreamPrintDocumentAdapter(
            context = context,
            fileIo = fileIo,
            uriReference = uriReference,
            jobName = documentName.ifBlank { "$brandName PDF" },
            pageCount = pageCount
        )
        return runCatching {
            val printManager = activityContext.getSystemService(Context.PRINT_SERVICE) as? PrintManager
                ?: throw IllegalStateException("System Print Service is unavailable on this device.")
            val jobTitle = "${brandName}_${documentName.ifBlank { "Document" }}"
            printManager.print(jobTitle, adapter, PrintAttributes.Builder().build())
            logger.info("PdfWorkspaceActions", "Dispatched PDF to Android PrintManager")
            adapter
        }
    }

    private fun querySafSupportsRename(uri: Uri): Boolean {
        return runCatching {
            context.contentResolver.query(
                uri,
                arrayOf(DocumentsContract.Document.COLUMN_FLAGS),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_FLAGS)
                    if (idx >= 0 && !cursor.isNull(idx)) {
                        val flags = cursor.getInt(idx)
                        return@use (flags and DocumentsContract.Document.FLAG_SUPPORTS_RENAME) != 0
                    }
                }
                false
            } ?: false
        }.getOrDefault(false)
    }

    companion object {
        private const val MAX_SEARCH_MATCHES = 200
    }
}

/**
 * Android [PrintDocumentAdapter] that streams the active PDF document directly to the print spooler.
 */
class PdfStreamPrintDocumentAdapter(
    private val context: Context,
    private val fileIo: PdfFileIo,
    private val uriReference: String,
    private val jobName: String,
    private val pageCount: Int
) : PrintDocumentAdapter() {

    override fun onLayout(
        oldAttributes: PrintAttributes?,
        newAttributes: PrintAttributes?,
        cancellationSignal: CancellationSignal?,
        callback: LayoutResultCallback,
        extras: Bundle?
    ) {
        if (cancellationSignal?.isCanceled == true) {
            callback.onLayoutCancelled()
            return
        }
        val safePages = if (pageCount > 0) pageCount else PrintDocumentInfo.PAGE_COUNT_UNKNOWN
        val info = PrintDocumentInfo.Builder(jobName.ifBlank { "document.pdf" })
            .setContentType(PrintDocumentInfo.CONTENT_TYPE_DOCUMENT)
            .setPageCount(safePages)
            .build()
        callback.onLayoutFinished(info, newAttributes != oldAttributes)
    }

    override fun onWrite(
        pages: Array<out PageRange>?,
        destination: ParcelFileDescriptor,
        cancellationSignal: CancellationSignal?,
        callback: WriteResultCallback
    ) {
        try {
            val localFile = fileIo.resolveLocalFile(uriReference)
            val inputStream = if (localFile != null && localFile.exists()) {
                FileInputStream(localFile)
            } else {
                context.contentResolver.openInputStream(Uri.parse(uriReference))
            }

            if (inputStream == null) {
                callback.onWriteFailed("Unable to open PDF source stream for printing.")
                return
            }

            inputStream.use { src ->
                FileOutputStream(destination.fileDescriptor).use { dst ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (cancellationSignal?.isCanceled == true) {
                            callback.onWriteCancelled()
                            return
                        }
                        val read = src.read(buffer)
                        if (read <= 0) break
                        dst.write(buffer, 0, read)
                    }
                    dst.flush()
                }
            }
            callback.onWriteFinished(arrayOf(PageRange.ALL_PAGES))
        } catch (t: Throwable) {
            callback.onWriteFailed(t.message ?: "Error writing PDF stream to print destination.")
        }
    }
}
