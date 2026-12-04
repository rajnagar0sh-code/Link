package com.example.foliodesk.core.shared.domain.model

/**
 * Pure Kotlin document models designed for Kotlin Multiplatform extraction (`:shared/commonMain`).
 * Contains zero Android or platform-specific imports.
 */
enum class DocumentType(
    val displayLabel: String,
    val primaryMimeType: String,
    val extensions: Set<String>
) {
    PDF(
        displayLabel = "PDF",
        primaryMimeType = "application/pdf",
        extensions = setOf("pdf")
    ),
    IMAGE(
        displayLabel = "Image",
        primaryMimeType = "image/*",
        extensions = setOf("jpg", "jpeg", "png", "webp", "heic", "bmp")
    ),
    OFFICE(
        displayLabel = "Office",
        primaryMimeType = "application/octet-stream",
        extensions = setOf("doc", "docx", "ppt", "pptx", "xls", "xlsx")
    ),
    TEXT(
        displayLabel = "Text",
        primaryMimeType = "text/plain",
        extensions = setOf("txt", "text", "log", "csv")
    ),
    HTML(
        displayLabel = "HTML",
        primaryMimeType = "text/html",
        extensions = setOf("html", "htm")
    ),
    ARCHIVE(
        displayLabel = "Archive",
        primaryMimeType = "application/zip",
        extensions = setOf("zip")
    ),
    UNKNOWN(
        displayLabel = "Document",
        primaryMimeType = "application/octet-stream",
        extensions = emptySet()
    );

    companion object {
        fun fromMimeAndName(mimeType: String?, fileName: String): DocumentType {
            val normalizedMime = mimeType?.lowercase().orEmpty()
            val ext = fileName.substringAfterLast('.', "").lowercase()
            return when {
                normalizedMime == "application/pdf" || ext == "pdf" -> PDF
                normalizedMime.startsWith("image/") || ext in IMAGE.extensions -> IMAGE
                normalizedMime == "text/html" || normalizedMime == "application/xhtml+xml" || ext in HTML.extensions -> HTML
                normalizedMime == "text/plain" || ext in TEXT.extensions -> TEXT
                normalizedMime == "application/zip" || normalizedMime == "application/x-zip-compressed" || ext in ARCHIVE.extensions -> ARCHIVE
                ext in OFFICE.extensions -> OFFICE
                else -> UNKNOWN
            }
        }
    }
}

enum class DocumentSource {
    LOCAL_SAF,
    PHOTO_PICKER,
    APP_EXPORT,
    CLOUD_SYNC
}

data class DocumentMetadata(
    val fileName: String,
    val sizeBytes: Long,
    val mimeType: String,
    val type: DocumentType,
    val lastModifiedEpochMs: Long?,
    val pageCount: Int? = null
)

data class DocumentItem(
    val id: String,
    val uriReference: String,
    val metadata: DocumentMetadata,
    val source: DocumentSource,
    val isFavorite: Boolean = false,
    val lastOpenedEpochMs: Long = 0L,
    val addedEpochMs: Long = 0L,
    val hasPersistedAccess: Boolean = false
)

enum class LibraryFilter {
    ALL,
    RECENT,
    PROCESSED,
    PDF,
    IMAGES,
    FAVORITES
}

enum class DocumentSortOrder {
    RECENTLY_OPENED,
    NAME_ASC,
    SIZE_DESC
}

data class StorageOverview(
    val indexedDocumentCount: Int,
    val pdfCount: Int,
    val imageCount: Int,
    val totalIndexedBytes: Long,
    val tempCacheBytes: Long
)
