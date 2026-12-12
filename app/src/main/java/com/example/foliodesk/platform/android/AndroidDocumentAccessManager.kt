package com.example.foliodesk.platform.android

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.DocumentsContract
import android.provider.OpenableColumns
import com.example.foliodesk.core.shared.domain.model.DocumentItem
import com.example.foliodesk.core.shared.domain.model.DocumentMetadata
import com.example.foliodesk.core.shared.domain.model.DocumentSource
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.validation.DocumentValidator
import com.example.foliodesk.core.shared.domain.validation.ValidationResult
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.example.foliodesk.core.shared.repository.FileStorageProvider
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.util.UUID

sealed interface DocumentImportResult {
    data class Imported(val document: DocumentItem) : DocumentImportResult
    data class Rejected(val reason: String) : DocumentImportResult
}

/**
 * Android Storage Access Framework & Photo Picker integration.
 * - Zero broad storage permissions required.
 * - Never copies or overwrites original user files.
 * - Safely manages sandboxed temporary scratch storage inside `cacheDir/folios_tmp`.
 */
class AndroidDocumentAccessManager(
    private val context: Context,
    private val logger: DiagnosticLogger
) : FileStorageProvider {

    override val providerId: String = "android_saf_storage"

    private val tempDirectory: File
        get() = File(context.cacheDir, "folios_tmp").apply {
            if (!exists()) mkdirs()
        }

    suspend fun inspectAndBuildDocument(
        uri: Uri,
        source: DocumentSource,
        requireValidPdf: Boolean = false
    ): DocumentImportResult = withContext(Dispatchers.IO) {
        val uriString = uri.toString()
        val schemeCheck = DocumentValidator.validateUriScheme(uriString)
        if (schemeCheck is ValidationResult.Invalid) {
            return@withContext DocumentImportResult.Rejected(schemeCheck.message)
        }

        val hasPersisted = tryTakePersistableReadPermission(uri)
        val mimeType = context.contentResolver.getType(uri) ?: "application/octet-stream"

        var displayName = uri.lastPathSegment?.substringAfterLast('/')?.ifBlank { null } ?: "Untitled document"
        var sizeBytes = 0L
        var lastModified: Long? = null

        runCatching {
            val projection = arrayOf(
                OpenableColumns.DISPLAY_NAME,
                OpenableColumns.SIZE,
                DocumentsContract.Document.COLUMN_LAST_MODIFIED
            )
            context.contentResolver.query(uri, projection, null, null, null)?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                        displayName = cursor.getString(nameIdx)
                    }
                    val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                    if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                        sizeBytes = cursor.getLong(sizeIdx)
                    }
                    val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)
                    if (modIdx >= 0 && !cursor.isNull(modIdx)) {
                        val value = cursor.getLong(modIdx)
                        if (value > 0L) lastModified = value
                    }
                }
            }
        }.onFailure {
            // Fallback query with standard OpenableColumns only if provider rejects DocumentsContract column
            runCatching {
                context.contentResolver.query(
                    uri,
                    arrayOf(OpenableColumns.DISPLAY_NAME, OpenableColumns.SIZE),
                    null,
                    null,
                    null
                )?.use { cursor ->
                    if (cursor.moveToFirst()) {
                        val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                        if (nameIdx >= 0 && !cursor.isNull(nameIdx)) {
                            displayName = cursor.getString(nameIdx)
                        }
                        val sizeIdx = cursor.getColumnIndex(OpenableColumns.SIZE)
                        if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) {
                            sizeBytes = cursor.getLong(sizeIdx)
                        }
                    }
                }
            }
        }

        // If provider did not report size, measure safely via AssetFileDescriptor
        if (sizeBytes <= 0L) {
            runCatching {
                context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { afd ->
                    if (afd.length > 0L) sizeBytes = afd.length
                }
            }
        }

        val docType = DocumentType.fromMimeAndName(mimeType, displayName)

        // Read at most 1024 header bytes to validate PDF integrity without reading document content
        val leadingBytes = if (requireValidPdf || docType == DocumentType.PDF) {
            readLeadingHeaderBytes(uri)
        } else {
            null
        }

        if (requireValidPdf || docType == DocumentType.PDF) {
            if (leadingBytes == null) {
                return@withContext DocumentImportResult.Rejected(
                    "Unable to read selected file. Permission may have been revoked or the file is unavailable."
                )
            }
            val effectiveSize = if (sizeBytes > 0L) sizeBytes else leadingBytes.size.toLong()
            val pdfCheck = DocumentValidator.validatePdfCandidate(
                uriString = uriString,
                fileName = displayName,
                sizeBytes = effectiveSize,
                leadingBytes = leadingBytes
            )
            if (pdfCheck is ValidationResult.Invalid) {
                logger.warn("DocumentAccess", "Rejected invalid PDF candidate: code=${pdfCheck.code}")
                return@withContext DocumentImportResult.Rejected(pdfCheck.message)
            }
            if (sizeBytes <= 0L) sizeBytes = effectiveSize
        } else if (docType == DocumentType.UNKNOWN) {
            return@withContext DocumentImportResult.Rejected(
                "Unsupported file format. Select a PDF, image (JPG, PNG, WebP), TXT, HTML, or ZIP file."
            )
        }

        val now = System.currentTimeMillis()
        val item = DocumentItem(
            id = UUID.nameUUIDFromBytes(uriString.toByteArray()).toString(),
            uriReference = uriString,
            metadata = DocumentMetadata(
                fileName = displayName,
                sizeBytes = sizeBytes.coerceAtLeast(0L),
                mimeType = mimeType,
                type = docType,
                lastModifiedEpochMs = lastModified
            ),
            source = source,
            isFavorite = false,
            lastOpenedEpochMs = now,
            addedEpochMs = now,
            hasPersistedAccess = hasPersisted
        )
        logger.info("DocumentAccess", "Indexed document metadata: type=${docType.name}, bytes=$sizeBytes, persisted=$hasPersisted")
        DocumentImportResult.Imported(item)
    }

    fun buildShareIntent(document: DocumentItem): Intent {
        val uri = Uri.parse(document.uriReference)
        val sendIntent = Intent(Intent.ACTION_SEND).apply {
            type = document.metadata.mimeType.ifBlank { document.metadata.type.primaryMimeType }
            putExtra(Intent.EXTRA_STREAM, uri)
            putExtra(Intent.EXTRA_SUBJECT, document.metadata.fileName)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(sendIntent, "Share ${document.metadata.fileName}").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    fun buildOpenWithIntent(document: DocumentItem): Intent {
        val uri = Uri.parse(document.uriReference)
        val viewIntent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, document.metadata.mimeType.ifBlank { document.metadata.type.primaryMimeType })
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        return Intent.createChooser(viewIntent, "Open ${document.metadata.fileName}").apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
    }

    override suspend fun measureTempCacheBytes(): Long = withContext(Dispatchers.IO) {
        measureDirectoryBytes(tempDirectory)
    }

    suspend fun measureStorageBreakdown(): com.example.foliodesk.core.shared.domain.model.StorageUsageBreakdown =
        withContext(Dispatchers.IO) {
            val tempBytes = measureDirectoryBytes(tempDirectory)
            val ocrBytes = measureDirectoryBytes(File(context.filesDir, "tesseract"))
            val exportsBytes = measureDirectoryBytes(File(context.filesDir, "processed_pdfs")) +
                measureDirectoryBytes(File(context.filesDir, "converted_files"))
            val dbBase = context.getDatabasePath("foliodesk_workspace.db")
            val dbBytes = listOf(
                dbBase,
                File("${dbBase.absolutePath}-wal"),
                File("${dbBase.absolutePath}-shm")
            ).sumOf { file -> if (file.exists() && file.isFile) file.length() else 0L }

            com.example.foliodesk.core.shared.domain.model.StorageUsageBreakdown(
                tempCacheBytes = tempBytes,
                ocrModelsBytes = ocrBytes,
                workspaceDatabaseBytes = dbBytes,
                appManagedExportsBytes = exportsBytes
            )
        }

    private fun measureDirectoryBytes(dir: File): Long {
        if (!dir.exists()) return 0L
        return dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
    }

    override suspend fun cleanTempCache(): Long = withContext(Dispatchers.IO) {
        val dir = tempDirectory
        if (!dir.exists()) return@withContext 0L
        var reclaimed = 0L
        dir.walkBottomUp().forEach { file ->
            if (file != dir) {
                val len = if (file.isFile) file.length() else 0L
                if (file.delete()) {
                    reclaimed += len
                }
            }
        }
        logger.info("DocumentAccess", "Cleaned temporary workspace cache: reclaimedBytes=$reclaimed")
        reclaimed
    }

    private fun tryTakePersistableReadPermission(uri: Uri): Boolean {
        return runCatching {
            context.contentResolver.takePersistableUriPermission(
                uri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
            true
        }.getOrDefault(false)
    }

    private fun readLeadingHeaderBytes(uri: Uri): ByteArray? {
        return runCatching {
            context.contentResolver.openInputStream(uri)?.use { input ->
                val buffer = ByteArray(1024)
                val read = input.read(buffer)
                if (read <= 0) ByteArray(0) else buffer.copyOf(read)
            }
        }.getOrNull()
    }
}
