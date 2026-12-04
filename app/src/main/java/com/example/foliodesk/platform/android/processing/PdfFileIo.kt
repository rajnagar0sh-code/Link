package com.example.foliodesk.platform.android.processing

import android.content.Context
import android.net.Uri
import android.os.StatFs
import androidx.core.content.FileProvider
import com.example.foliodesk.core.shared.domain.validation.DocumentValidator
import com.example.foliodesk.core.shared.processing.PageDimensionsPts
import com.example.foliodesk.core.shared.processing.ProcessingError
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.BufferedInputStream
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlin.math.roundToInt

data class InspectedPdfInfo(
    val pageCount: Int,
    val sizeBytes: Long,
    val pageRotations: List<Int>,
    val pageDimensions: List<PageDimensionsPts>,
    val embeddedImageCount: Int
)

sealed interface PdfInspectionResult {
    data class Valid(val info: InspectedPdfInfo) : PdfInspectionResult
    data class Failed(val error: ProcessingError) : PdfInspectionResult
}

data class OutputFileTarget(
    val file: File,
    val uriReference: String,
    val fileName: String,
    val extension: String = fileName.substringAfterLast('.', "pdf").lowercase()
)

/**
 * Platform-abstracted file I/O layer for the PDF processing and offline conversion engine.
 * Handles Android SAF content URIs, temporary streaming copies, storage checks,
 * non-overwriting output allocation for any supported format, ZIP packaging, and SAF exports.
 */
interface PdfFileIo {
    fun ensureInitialized()
    fun createWorkDirectory(jobId: String): File
    suspend fun materializeInput(uriReference: String, workDir: File, label: String): Result<File>
    suspend fun materializeInput(
        uriReference: String,
        workDir: File,
        label: String,
        defaultExtension: String
    ): Result<File> = materializeInput(uriReference, workDir, label)

    fun allocateUniqueOutput(baseName: String, suffix: String = ""): Result<OutputFileTarget>
    fun allocateUniqueArtifactOutput(
        baseName: String,
        extension: String,
        suffix: String = "",
        useConvertedDirectory: Boolean = true,
        requiredBytesHint: Long = 0L
    ): Result<OutputFileTarget> = allocateUniqueOutput(baseName, suffix)

    suspend fun createZipArchive(
        sourceFiles: List<Pair<String, File>>,
        baseName: String,
        suffix: String = "bundle"
    ): Result<OutputFileTarget> = Result.failure(
        ProcessingException(ProcessingError.UnsupportedFeature("ZIP packaging is unavailable."))
    )

    suspend fun inspectPdf(uriReference: String): PdfInspectionResult
    suspend fun exportToDestinationUri(sourceUriReference: String, destinationUri: Uri): Result<Long>
    fun deleteSafely(file: File?)
    fun resolveLocalFile(uriReference: String): File?
}

class AndroidPdfFileIo(
    private val context: Context,
    private val logger: DiagnosticLogger,
    private val availableSpaceBytesProvider: ((File) -> Long)? = null
) : PdfFileIo {

    @Volatile
    private var pdfBoxInitialized = false

    private val workRootDir: File
        get() = File(context.cacheDir, "folios_tmp").apply { if (!exists()) mkdirs() }

    private val outputRootDir: File
        get() = File(context.filesDir, "processed_pdfs").apply { if (!exists()) mkdirs() }

    private val convertedRootDir: File
        get() = File(context.filesDir, "converted_files").apply { if (!exists()) mkdirs() }

    override fun ensureInitialized() {
        if (!pdfBoxInitialized) {
            synchronized(this) {
                if (!pdfBoxInitialized) {
                    runCatching { PDFBoxResourceLoader.init(context.applicationContext) }
                    pdfBoxInitialized = true
                }
            }
        }
    }

    override fun createWorkDirectory(jobId: String): File {
        val safeId = jobId.replace(Regex("[^a-zA-Z0-9_-]"), "_").take(40)
        return File(workRootDir, "work_$safeId").apply { mkdirs() }
    }

    override suspend fun materializeInput(
        uriReference: String,
        workDir: File,
        label: String
    ): Result<File> = materializeInput(uriReference, workDir, label, defaultExtension = "pdf")

    override suspend fun materializeInput(
        uriReference: String,
        workDir: File,
        label: String,
        defaultExtension: String
    ): Result<File> = withContext(Dispatchers.IO) {
        val uri = runCatching { Uri.parse(uriReference) }.getOrNull()
            ?: return@withContext Result.failure(ProcessingException(ProcessingError.InvalidPdf("Malformed file URI.")))

        if (uri.scheme.equals("file", ignoreCase = true)) {
            val existing = uri.path?.let { File(it) }
            if (existing == null || !existing.exists() || !existing.canRead()) {
                return@withContext Result.failure(ProcessingException(ProcessingError.FileAccessDenied()))
            }
            if (existing.length() <= 0L) {
                return@withContext Result.failure(
                    ProcessingException(ProcessingError.InvalidPdf("Selected file is empty (0 bytes)."))
                )
            }
            return@withContext Result.success(existing)
        }

        val resolvedExisting = resolveLocalFile(uriReference)
        if (resolvedExisting != null && resolvedExisting.exists() && resolvedExisting.canRead()) {
            if (resolvedExisting.length() <= 0L) {
                return@withContext Result.failure(
                    ProcessingException(ProcessingError.InvalidPdf("Selected file is empty (0 bytes)."))
                )
            }
            return@withContext Result.success(resolvedExisting)
        }

        val estimatedSize = runCatching {
            context.contentResolver.openAssetFileDescriptor(uri, "r")?.use { it.length } ?: 0L
        }.getOrDefault(0L)

        if (estimatedSize > 0L && !hasSufficientStorage(workDir, estimatedSize + MIN_HEADROOM_BYTES)) {
            return@withContext Result.failure(ProcessingException(ProcessingError.InsufficientStorage()))
        }

        val safeLabel = label.replace(Regex("[^a-zA-Z0-9._-]"), "_").take(48)
        val safeExt = defaultExtension.lowercase().replace(Regex("[^a-z0-9]"), "").ifBlank { "bin" }
        val tempFile = File(workDir, "in_${System.nanoTime()}_$safeLabel.$safeExt")

        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: return@withContext Result.failure(ProcessingException(ProcessingError.FileAccessDenied()))

            var totalWritten = 0L
            input.use { src ->
                FileOutputStream(tempFile).use { dst ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = src.read(buffer)
                        if (read <= 0) break
                        dst.write(buffer, 0, read)
                        totalWritten += read
                    }
                    dst.flush()
                }
            }

            if (totalWritten <= 0L) {
                deleteSafely(tempFile)
                return@withContext Result.failure(
                    ProcessingException(ProcessingError.InvalidPdf("Selected document is empty (0 bytes)."))
                )
            }

            Result.success(tempFile)
        } catch (_: SecurityException) {
            deleteSafely(tempFile)
            Result.failure(ProcessingException(ProcessingError.FileAccessDenied()))
        } catch (io: IOException) {
            deleteSafely(tempFile)
            val err = if (io.message?.contains("ENOSPC", ignoreCase = true) == true ||
                io.message?.contains("No space", ignoreCase = true) == true
            ) {
                ProcessingError.InsufficientStorage()
            } else {
                ProcessingError.FileAccessDenied("Unable to read selected document from storage.")
            }
            Result.failure(ProcessingException(err))
        }
    }

    override fun allocateUniqueOutput(baseName: String, suffix: String): Result<OutputFileTarget> =
        allocateUniqueArtifactOutput(
            baseName = baseName,
            extension = "pdf",
            suffix = suffix,
            useConvertedDirectory = false
        )

    override fun allocateUniqueArtifactOutput(
        baseName: String,
        extension: String,
        suffix: String,
        useConvertedDirectory: Boolean,
        requiredBytesHint: Long
    ): Result<OutputFileTarget> {
        val dir = if (useConvertedDirectory) convertedRootDir else outputRootDir
        val minNeeded = MIN_HEADROOM_BYTES + requiredBytesHint.coerceAtLeast(0L)
        if (!hasSufficientStorage(dir, minNeeded)) {
            return Result.failure(ProcessingException(ProcessingError.InsufficientStorage()))
        }

        val normalizedExt = extension.lowercase().trimStart('.').replace(Regex("[^a-z0-9]"), "").ifBlank { "bin" }
        val sanitizedBase = baseName
            .substringBeforeLast('.')
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
            .trim('_')
            .ifBlank { "document" }
            .take(56)

        val sanitizedSuffix = suffix
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
            .trim('_')
            .take(32)

        val stem = if (sanitizedSuffix.isNotEmpty()) "${sanitizedBase}_$sanitizedSuffix" else sanitizedBase

        var candidate = File(dir, "$stem.$normalizedExt")
        var counter = 1
        while (candidate.exists()) {
            candidate = File(dir, "${stem}_$counter.$normalizedExt")
            counter++
        }

        val uriString = toShareableUriString(candidate)
        return Result.success(
            OutputFileTarget(
                file = candidate,
                uriReference = uriString,
                fileName = candidate.name,
                extension = normalizedExt
            )
        )
    }

    override suspend fun createZipArchive(
        sourceFiles: List<Pair<String, File>>,
        baseName: String,
        suffix: String
    ): Result<OutputFileTarget> = withContext(Dispatchers.IO) {
        if (sourceFiles.isEmpty()) {
            return@withContext Result.failure(
                ProcessingException(ProcessingError.EmptySelection("No files available to package as ZIP."))
            )
        }
        val estimatedTotal = sourceFiles.sumOf { it.second.length().coerceAtLeast(0L) }
        val target = allocateUniqueArtifactOutput(
            baseName = baseName,
            extension = "zip",
            suffix = suffix,
            useConvertedDirectory = true,
            requiredBytesHint = estimatedTotal
        ).getOrElse { return@withContext Result.failure(it) }

        try {
            val usedEntryNames = mutableSetOf<String>()
            ZipOutputStream(FileOutputStream(target.file)).use { zos ->
                val buffer = ByteArray(64 * 1024)
                for ((rawName, file) in sourceFiles) {
                    if (!file.exists() || !file.isFile) continue
                    val safeName = sanitizeZipEntryName(rawName, usedEntryNames)
                    zos.putNextEntry(ZipEntry(safeName))
                    BufferedInputStream(FileInputStream(file)).use { bis ->
                        while (true) {
                            val read = bis.read(buffer)
                            if (read <= 0) break
                            zos.write(buffer, 0, read)
                        }
                    }
                    zos.closeEntry()
                }
                zos.finish()
            }
            if (!target.file.exists() || target.file.length() <= 0L) {
                deleteSafely(target.file)
                return@withContext Result.failure(
                    ProcessingException(ProcessingError.ExecutionFailure("Generated ZIP archive is empty."))
                )
            }
            Result.success(target)
        } catch (io: IOException) {
            deleteSafely(target.file)
            val err = if (io.message?.contains("ENOSPC", ignoreCase = true) == true ||
                io.message?.contains("No space", ignoreCase = true) == true
            ) {
                ProcessingError.InsufficientStorage()
            } else {
                ProcessingError.ExecutionFailure("Failed to create ZIP archive: ${io.message ?: "I/O error"}")
            }
            Result.failure(ProcessingException(err))
        }
    }

    private fun sanitizeZipEntryName(rawName: String, usedNames: MutableSet<String>): String {
        val cleanBase = rawName.substringAfterLast('/').substringAfterLast('\\')
            .replace(Regex("[^a-zA-Z0-9._-]"), "_")
            .ifBlank { "file" }
        if (usedNames.add(cleanBase)) return cleanBase
        val stem = cleanBase.substringBeforeLast('.', cleanBase)
        val ext = cleanBase.substringAfterLast('.', "")
        var idx = 1
        while (true) {
            val candidate = if (ext.isNotEmpty() && cleanBase.contains('.')) "${stem}_$idx.$ext" else "${stem}_$idx"
            if (usedNames.add(candidate)) return candidate
            idx++
        }
    }

    override suspend fun inspectPdf(uriReference: String): PdfInspectionResult = withContext(Dispatchers.IO) {
        ensureInitialized()
        val tempWork = createWorkDirectory("inspect_${System.nanoTime()}")
        try {
            val fileResult = materializeInput(uriReference, tempWork, "inspect")
            val localFile = fileResult.getOrElse { ex ->
                val error = (ex as? ProcessingException)?.processingError
                    ?: ProcessingError.FileAccessDenied()
                return@withContext PdfInspectionResult.Failed(error)
            }

            val header = readHeaderBytes(localFile)
            if (!DocumentValidator.hasValidPdfHeader(header)) {
                return@withContext PdfInspectionResult.Failed(
                    ProcessingError.InvalidPdf("Selected file is not a valid PDF (missing %PDF- header).")
                )
            }

            try {
                PDDocument.load(localFile, MemoryUsageSetting.setupTempFileOnly()).use { doc ->
                    val pageCount = doc.numberOfPages
                    if (pageCount <= 0) {
                        return@withContext PdfInspectionResult.Failed(
                            ProcessingError.InvalidPdf("Selected PDF contains zero readable pages.")
                        )
                    }

                    val rotations = ArrayList<Int>(pageCount)
                    val dimensions = ArrayList<PageDimensionsPts>(pageCount)
                    var imageCount = 0

                    for (i in 0 until pageCount) {
                        val page = doc.getPage(i)
                        rotations.add(normalizeRotation(page.rotation))
                        val box = page.cropBox ?: page.mediaBox
                        dimensions.add(
                            PageDimensionsPts(
                                widthPts = box.width.roundToInt(),
                                heightPts = box.height.roundToInt()
                            )
                        )
                        val resources = page.resources
                        if (resources != null) {
                            for (name in resources.xObjectNames) {
                                if (resources.isImageXObject(name)) {
                                    imageCount++
                                }
                            }
                        }
                    }

                    PdfInspectionResult.Valid(
                        InspectedPdfInfo(
                            pageCount = pageCount,
                            sizeBytes = localFile.length(),
                            pageRotations = rotations,
                            pageDimensions = dimensions,
                            embeddedImageCount = imageCount
                        )
                    )
                }
            } catch (_: InvalidPasswordException) {
                PdfInspectionResult.Failed(ProcessingError.PasswordProtected())
            } catch (_: IOException) {
                PdfInspectionResult.Failed(
                    ProcessingError.CorruptedPdf("The selected PDF structure is damaged or unreadable.")
                )
            } catch (t: Throwable) {
                logger.error("PdfFileIo", "PDF inspection failed: ${t::class.simpleName}")
                PdfInspectionResult.Failed(
                    ProcessingError.UnsupportedFeature("This PDF uses features that could not be inspected safely.")
                )
            }
        } finally {
            deleteSafely(tempWork)
        }
    }

    override suspend fun exportToDestinationUri(
        sourceUriReference: String,
        destinationUri: Uri
    ): Result<Long> = withContext(Dispatchers.IO) {
        try {
            val sourceUri = Uri.parse(sourceUriReference)
            val inputStream = resolveLocalFile(sourceUriReference)?.let { FileInputStream(it) }
                ?: context.contentResolver.openInputStream(sourceUri)
                ?: return@withContext Result.failure(ProcessingException(ProcessingError.FileAccessDenied()))

            val outputStream = context.contentResolver.openOutputStream(destinationUri, "w")
                ?: return@withContext Result.failure(
                    ProcessingException(ProcessingError.FileAccessDenied("Unable to write to the selected destination."))
                )

            var written = 0L
            inputStream.use { src ->
                outputStream.use { dst ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        val read = src.read(buffer)
                        if (read <= 0) break
                        dst.write(buffer, 0, read)
                        written += read
                    }
                    dst.flush()
                }
            }
            if (written <= 0L) {
                return@withContext Result.failure(
                    ProcessingException(ProcessingError.ExecutionFailure("Export wrote zero bytes."))
                )
            }
            logger.info("PdfFileIo", "Exported verified PDF artifact: bytes=$written")
            Result.success(written)
        } catch (_: SecurityException) {
            Result.failure(ProcessingException(ProcessingError.FileAccessDenied()))
        } catch (io: IOException) {
            val err = if (io.message?.contains("ENOSPC", ignoreCase = true) == true ||
                io.message?.contains("No space", ignoreCase = true) == true
            ) {
                ProcessingError.InsufficientStorage()
            } else {
                ProcessingError.ExecutionFailure("Failed to export file to destination.")
            }
            Result.failure(ProcessingException(err))
        }
    }

    override fun deleteSafely(file: File?) {
        if (file == null || !file.exists()) return
        runCatching {
            if (file.isDirectory) {
                file.deleteRecursively()
            } else {
                file.delete()
            }
        }
    }

    override fun resolveLocalFile(uriReference: String): File? {
        val uri = runCatching { Uri.parse(uriReference) }.getOrNull() ?: return null
        if (uri.scheme.equals("file", ignoreCase = true)) {
            return uri.path?.let { File(it) }?.takeIf { it.exists() }
        }
        val path = uri.path ?: return null
        if (path.contains("/processed_outputs/")) {
            val fileName = path.substringAfter("/processed_outputs/")
            val candidate = File(outputRootDir, fileName)
            if (candidate.exists()) return candidate
        }
        if (path.contains("/converted_outputs/")) {
            val fileName = path.substringAfter("/converted_outputs/")
            val candidate = File(convertedRootDir, fileName)
            if (candidate.exists()) return candidate
        }
        return null
    }

    private fun toShareableUriString(file: File): String {
        val authority = "${context.packageName}.fileprovider"
        return runCatching {
            FileProvider.getUriForFile(context, authority, file).toString()
        }.getOrElse {
            Uri.fromFile(file).toString()
        }
    }

    private fun hasSufficientStorage(targetDir: File, requiredBytes: Long): Boolean {
        availableSpaceBytesProvider?.let { provider ->
            return provider(targetDir) >= requiredBytes
        }
        return runCatching {
            val stat = StatFs(targetDir.absolutePath)
            val available = if (stat.totalBytes > 0L) {
                stat.availableBytes
            } else {
                targetDir.usableSpace
            }
            available >= requiredBytes
        }.getOrDefault(true)
    }

    private fun readHeaderBytes(file: File): ByteArray {
        return runCatching {
            FileInputStream(file).use { stream ->
                val buf = ByteArray(1024)
                val read = stream.read(buf)
                if (read <= 0) ByteArray(0) else buf.copyOf(read)
            }
        }.getOrDefault(ByteArray(0))
    }

    companion object {
        private const val MIN_HEADROOM_BYTES = 4L * 1024L * 1024L // 4 MB safety headroom

        fun normalizeRotation(degrees: Int): Int {
            val mod = ((degrees % 360) + 360) % 360
            return when {
                mod < 45 || mod >= 315 -> 0
                mod < 135 -> 90
                mod < 225 -> 180
                else -> 270
            }
        }
    }
}

class ProcessingException(val processingError: ProcessingError) : Exception(processingError.userMessage)
