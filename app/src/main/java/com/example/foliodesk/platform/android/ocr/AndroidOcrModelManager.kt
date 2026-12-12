package com.example.foliodesk.platform.android.ocr

import android.content.Context
import com.example.foliodesk.core.shared.ocr.OcrLanguageCatalog
import com.example.foliodesk.core.shared.ocr.OcrModelDefinition
import com.example.foliodesk.core.shared.ocr.OcrModelDownloadResult
import com.example.foliodesk.core.shared.ocr.OcrModelInfo
import com.example.foliodesk.core.shared.ocr.OcrModelInstallState
import com.example.foliodesk.core.shared.ocr.OcrModelManager
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.job
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap

/**
 * Streaming downloader abstraction so production uses HTTPS [HttpURLConnection]
 * and automated tests can deterministically exercise downloads, corruption, cancellation,
 * retries, and offline caching.
 */
interface OcrModelDownloader {
    suspend fun downloadToFile(
        url: String,
        destinationFile: File,
        expectedSizeBytes: Long,
        onProgress: suspend (fraction: Float, downloadedBytes: Long, totalBytes: Long) -> Unit
    ): Result<Long>
}

class HttpUrlConnectionOcrModelDownloader : OcrModelDownloader {
    override suspend fun downloadToFile(
        url: String,
        destinationFile: File,
        expectedSizeBytes: Long,
        onProgress: suspend (fraction: Float, downloadedBytes: Long, totalBytes: Long) -> Unit
    ): Result<Long> = withContext(Dispatchers.IO) {
        if (!url.startsWith("https://", ignoreCase = true)) {
            return@withContext Result.failure(IllegalArgumentException("OCR model downloads must use HTTPS."))
        }
        var connection: HttpURLConnection? = null
        try {
            destinationFile.parentFile?.let { if (!it.exists()) it.mkdirs() }
            connection = (URL(url).openConnection() as HttpURLConnection).apply {
                requestMethod = "GET"
                connectTimeout = 20_000
                readTimeout = 45_000
                instanceFollowRedirects = true
                setRequestProperty("Accept", "application/octet-stream")
                setRequestProperty(
                    "User-Agent",
                    "${com.example.foliodesk.presentation.brand.BrandIdentity.PRODUCT_NAME}-Android-OCR/${com.example.foliodesk.presentation.brand.BrandIdentity.VERSION_LABEL}"
                )
            }
            val statusCode = connection.responseCode
            if (statusCode !in 200..299) {
                return@withContext Result.failure(
                    IOException("Model server returned HTTP $statusCode while downloading OCR pack.")
                )
            }
            val contentLength = connection.contentLengthLong.takeIf { it > 0L } ?: expectedSizeBytes
            var downloaded = 0L
            connection.inputStream.use { input ->
                FileOutputStream(destinationFile).use { output ->
                    val buffer = ByteArray(32 * 1024)
                    var lastReportedBytes = 0L
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        downloaded += read
                        if (downloaded - lastReportedBytes >= 64 * 1024 || downloaded == contentLength) {
                            lastReportedBytes = downloaded
                            val fraction = if (contentLength > 0L) {
                                (downloaded.toFloat() / contentLength.toFloat()).coerceIn(0f, 0.99f)
                            } else {
                                0.5f
                            }
                            onProgress(fraction, downloaded, contentLength)
                        }
                    }
                    output.flush()
                    runCatching { output.fd.sync() }
                }
            }
            onProgress(1f, downloaded, contentLength.coerceAtLeast(downloaded))
            Result.success(downloaded)
        } catch (ce: CancellationException) {
            throw ce
        } catch (t: Throwable) {
            Result.failure(t)
        } finally {
            runCatching { connection?.disconnect() }
        }
    }
}

/**
 * Manages on-demand Tesseract `tessdata_fast` 4.1.0 language, script, and OSD models
 * in app-private storage:
 * - Language packs: `context.filesDir/tesseract/tessdata/<code>.traineddata`
 * - Script packs: `context.filesDir/tesseract/tessdata/script/<Script>.traineddata`
 * - OSD support: `context.filesDir/tesseract/tessdata/osd.traineddata`
 *
 * Guarantees:
 * - Atomic `.part` download & rename so interrupted/cancelled downloads never leave broken models behind.
 * - Real integrity checks (HTTPS URL, binary non-HTML header, minimum byte size, post-install SHA-256 tamper sidecar).
 * - Deduplicated downloads per model via per-model mutex + explicit cancellation support.
 * - Active-job deletion lock preventing removal of any model currently used by an OCR job.
 * - 100% offline execution once a model is installed.
 */
class AndroidOcrModelManager(
    context: Context,
    private val logger: DiagnosticLogger,
    private val downloader: OcrModelDownloader = HttpUrlConnectionOcrModelDownloader(),
    private val rootParentDir: File = File(context.applicationContext.filesDir, "tesseract"),
    private val enforceMinimumSizeBytes: Boolean = true,
    private val catalogModels: List<OcrModelDefinition> = OcrLanguageCatalog.allDownloadableModels
) : OcrModelManager {

    private val tessdataDir: File
        get() = File(rootParentDir, "tessdata").apply { if (!exists()) mkdirs() }

    private val downloadLocks = ConcurrentHashMap<String, Mutex>()
    private val perModelLocks = ConcurrentHashMap<String, Mutex>()
    private val activeDownloadJobs = ConcurrentHashMap<String, Job>()
    private val activeJobModelRefs = ConcurrentHashMap<String, Set<String>>()
    private val modelsFlow = MutableStateFlow(computeCurrentModelSnapshot())

    override fun observeModels(): Flow<List<OcrModelInfo>> = modelsFlow.asStateFlow()

    override fun getTessdataParentDirectoryPath(): String {
        tessdataDir
        return rootParentDir.absolutePath
    }

    override suspend fun refreshModelStates(): List<OcrModelInfo> = withContext(Dispatchers.IO) {
        val snapshot = computeCurrentModelSnapshot()
        modelsFlow.update { current ->
            val currentByCode = current.associateBy { it.model.code.lowercase() }
            snapshot.map { fresh ->
                val key = fresh.model.code.lowercase()
                val existing = currentByCode[key]
                if (existing != null &&
                    existing.state == OcrModelInstallState.DOWNLOADING &&
                    activeDownloadJobs.containsKey(key)
                ) {
                    existing
                } else {
                    fresh
                }
            }
        }
        modelsFlow.value
    }

    override suspend fun isInstalled(model: OcrModelDefinition): Boolean = withContext(Dispatchers.IO) {
        verifyModelIntegrity(model)
    }

    override suspend fun isInstalledCode(modelCode: String): Boolean {
        val model = OcrLanguageCatalog.findModel(modelCode) ?: return false
        return isInstalled(model)
    }

    override suspend fun installedModelCodes(): Set<String> = withContext(Dispatchers.IO) {
        val installed = mutableSetOf<String>()
        for (model in catalogModels) {
            val file = modelFileFor(model)
            if (file.exists() && file.isFile && verifyModelIntegrity(model)) {
                installed.add(model.code)
            }
        }
        installed
    }

    override suspend fun missingModels(models: List<OcrModelDefinition>): List<OcrModelDefinition> =
        withContext(Dispatchers.IO) {
            models.distinctBy { it.code }.filterNot { verifyModelIntegrity(it) }
        }

    override fun markModelsInUse(jobId: String, modelCodes: Collection<String>) {
        if (modelCodes.isEmpty()) return
        activeJobModelRefs[jobId] = modelCodes.map { it.lowercase() }.toSet()
    }

    override fun releaseModelsInUse(jobId: String) {
        activeJobModelRefs.remove(jobId)
    }

    override fun isModelInUse(modelCode: String): Boolean {
        val norm = modelCode.lowercase()
        return activeJobModelRefs.values.any { norm in it }
    }

    override fun cancelDownload(modelCode: String) {
        activeDownloadJobs.remove(modelCode.lowercase())?.cancel()
    }

    override suspend fun verifyModelIntegrity(model: OcrModelDefinition): Boolean {
        val key = model.code.lowercase()
        if (activeDownloadJobs[key]?.isActive == true) return false
        val mutex = perModelLocks.computeIfAbsent(key) { Mutex() }
        return mutex.withLock {
            if (activeDownloadJobs[key]?.isActive == true) return@withLock false
            withContext(Dispatchers.IO) {
                verifyModelIntegrityUnlocked(model)
            }
        }
    }

    private fun verifyModelIntegrityUnlocked(model: OcrModelDefinition): Boolean {
        val key = model.code.lowercase()
        // Never report a model as installed while an active download is still writing it
        if (activeDownloadJobs[key]?.isActive == true) {
            return false
        }
        val file = modelFileFor(model)
        // Clean up stale orphaned temporary artifacts left by an interrupted prior run
        val orphanPart = File(file.parentFile, "${file.name}.part")
        val orphanStage = File(file.parentFile, "${file.name}.stage")
        if (orphanPart.exists()) runCatching { orphanPart.delete() }
        if (orphanStage.exists()) runCatching { orphanStage.delete() }

        if (!file.exists() || !file.isFile || !file.canRead()) return false
        val validation = validateCandidateFile(model, file)
        if (!validation.isValid) {
            logger.warn("OcrModelManager", "Integrity check failed for ${model.code}: ${validation.reason}")
            return false
        }
        val sidecar = shaSidecarFileFor(model)
        if (sidecar.exists()) {
            val expectedStoredSha = runCatching { sidecar.readText().trim().lowercase() }.getOrNull()
            if (!expectedStoredSha.isNullOrBlank() && expectedStoredSha != validation.sha256Hex) {
                logger.warn("OcrModelManager", "SHA-256 mismatch detected for installed ${model.code} model")
                return false
            }
        }
        return true
    }

    override suspend fun downloadModel(
        model: OcrModelDefinition,
        onProgress: suspend (fraction: Float, downloadedBytes: Long, totalBytes: Long) -> Unit
    ): OcrModelDownloadResult {
        val key = model.code.lowercase()
        val downloadMutex = downloadLocks.computeIfAbsent(key) { Mutex() }
        val commitMutex = perModelLocks.computeIfAbsent(key) { Mutex() }
        return downloadMutex.withLock {
            withContext(Dispatchers.IO) {
                val job = currentCoroutineContext().job
                val finalFile = modelFileFor(model)
                finalFile.parentFile?.let { if (!it.exists()) it.mkdirs() }
                val tempFile = File(finalFile.parentFile, "${finalFile.name}.part")
                val sidecarFile = shaSidecarFileFor(model)

                val alreadyValidInfo = commitMutex.withLock {
                    if (verifyModelIntegrityUnlocked(model)) {
                        inspectSingleModel(model).also { updateSingleModelState(it) }
                    } else {
                        activeDownloadJobs[key] = job
                        null
                    }
                }
                if (alreadyValidInfo != null) {
                    onProgress(1f, alreadyValidInfo.installedBytes, alreadyValidInfo.installedBytes)
                    return@withContext OcrModelDownloadResult.Success(alreadyValidInfo)
                }

                try {
                    runCatching { tempFile.delete() }

                    updateSingleModelState(
                        OcrModelInfo(
                            model = model,
                            state = OcrModelInstallState.DOWNLOADING,
                            installedBytes = 0L,
                            expectedBytes = model.approximateSizeBytes,
                            downloadProgress = 0.02f
                        )
                    )

                    val downloadResult = downloader.downloadToFile(
                        url = model.downloadUrl,
                        destinationFile = tempFile,
                        expectedSizeBytes = model.approximateSizeBytes
                    ) { fraction, downloaded, total ->
                        updateSingleModelState(
                            OcrModelInfo(
                                model = model,
                                state = OcrModelInstallState.DOWNLOADING,
                                installedBytes = downloaded,
                                expectedBytes = total.coerceAtLeast(1L),
                                downloadProgress = fraction.coerceIn(0f, 0.99f)
                            )
                        )
                        onProgress(fraction, downloaded, total)
                    }

                    downloadResult.getOrElse { error ->
                        runCatching { tempFile.delete() }
                        val message = error.message?.takeIf { it.isNotBlank() }
                            ?: "Download interrupted for ${model.displayName}. Check network and retry."
                        updateSingleModelState(
                            OcrModelInfo(
                                model = model,
                                state = OcrModelInstallState.ERROR,
                                expectedBytes = model.approximateSizeBytes,
                                errorMessage = message
                            )
                        )
                        logger.warn("OcrModelManager", "Download failed for ${model.code}: $message")
                        return@withContext OcrModelDownloadResult.Failure(message = message, isRecoverable = true)
                    }

                    commitMutex.withLock {
                        val validation = validateCandidateFile(model, tempFile)
                        if (!validation.isValid) {
                            runCatching { tempFile.delete() }
                            val reason = validation.reason ?: "Downloaded file failed integrity verification."
                            updateSingleModelState(
                                OcrModelInfo(
                                    model = model,
                                    state = OcrModelInstallState.CORRUPTED,
                                    expectedBytes = model.approximateSizeBytes,
                                    errorMessage = reason
                                )
                            )
                            logger.warn("OcrModelManager", "Downloaded ${model.code} failed verification: $reason")
                            activeDownloadJobs.remove(key, job)
                            return@withLock OcrModelDownloadResult.Failure(message = reason, isRecoverable = true)
                        }

                        if (finalFile.exists()) {
                            finalFile.delete()
                        }
                        val moved = tempFile.renameTo(finalFile)
                        if (!moved || !finalFile.exists()) {
                            val stageFile = File(finalFile.parentFile, "${finalFile.name}.stage")
                            runCatching { stageFile.delete() }
                            FileInputStream(tempFile).use { input ->
                                FileOutputStream(stageFile).use { output ->
                                    input.copyTo(output, bufferSize = 32 * 1024)
                                    output.flush()
                                    runCatching { output.fd.sync() }
                                }
                            }
                            if (!stageFile.renameTo(finalFile)) {
                                stageFile.copyTo(finalFile, overwrite = true)
                                runCatching { stageFile.delete() }
                            }
                            runCatching { tempFile.delete() }
                        }
                        if (!finalFile.exists() || !finalFile.canRead() || finalFile.length() <= 0L) {
                            runCatching { finalFile.delete() }
                            val err = "Unable to store ${model.displayName} in app storage."
                            updateSingleModelState(
                                OcrModelInfo(
                                    model = model,
                                    state = OcrModelInstallState.ERROR,
                                    expectedBytes = model.approximateSizeBytes,
                                    errorMessage = err
                                )
                            )
                            activeDownloadJobs.remove(key, job)
                            return@withLock OcrModelDownloadResult.Failure(err, isRecoverable = true)
                        }

                        validation.sha256Hex?.let { sha ->
                            runCatching {
                                val sidecarTmp = File(sidecarFile.parentFile, "${sidecarFile.name}.part")
                                FileOutputStream(sidecarTmp).use { out ->
                                    out.write(sha.toByteArray(Charsets.UTF_8))
                                    out.flush()
                                    runCatching { out.fd.sync() }
                                }
                                if (sidecarFile.exists()) sidecarFile.delete()
                                if (!sidecarTmp.renameTo(sidecarFile)) {
                                    sidecarFile.writeText(sha)
                                    sidecarTmp.delete()
                                }
                            }
                        }

                        val installedInfo = OcrModelInfo(
                            model = model,
                            state = OcrModelInstallState.INSTALLED,
                            installedBytes = finalFile.length(),
                            expectedBytes = finalFile.length(),
                            downloadProgress = 1f,
                            sha256Hex = validation.sha256Hex
                        )
                        activeDownloadJobs.remove(key, job)
                        updateSingleModelState(installedInfo)
                        logger.info(
                            "OcrModelManager",
                            "Installed ${model.code} (${finalFile.length()} bytes)"
                        )
                        OcrModelDownloadResult.Success(installedInfo)
                    }
                } catch (_: CancellationException) {
                    runCatching { tempFile.delete() }
                    activeDownloadJobs.remove(key, job)
                    updateSingleModelState(inspectSingleModel(model))
                    OcrModelDownloadResult.Cancelled
                } finally {
                    activeDownloadJobs.remove(key, job)
                }
            }
        }
    }

    override suspend fun deleteModel(model: OcrModelDefinition): Boolean {
        if (isModelInUse(model.code)) {
            logger.warn("OcrModelManager", "Blocked deleting ${model.code} because it is required by an active OCR job.")
            return false
        }
        val key = model.code.lowercase()
        val mutex = perModelLocks.computeIfAbsent(key) { Mutex() }
        return mutex.withLock {
            withContext(Dispatchers.IO) {
                if (isModelInUse(model.code)) return@withContext false
                val deleted = runCatching {
                    val f = modelFileFor(model)
                    val s = shaSidecarFileFor(model)
                    val part = File(f.parentFile, "${f.name}.part")
                    s.delete()
                    part.delete()
                    !f.exists() || f.delete()
                }.getOrDefault(false)
                updateSingleModelState(inspectSingleModel(model))
                deleted
            }
        }
    }

    private fun modelFileFor(model: OcrModelDefinition): File =
        File(tessdataDir, model.relativePathInTessdata)

    private fun shaSidecarFileFor(model: OcrModelDefinition): File {
        val f = modelFileFor(model)
        return File(f.parentFile, "${f.name}.sha256")
    }

    private fun computeCurrentModelSnapshot(): List<OcrModelInfo> =
        catalogModels.map { inspectSingleModel(it) }

    private fun inspectSingleModel(model: OcrModelDefinition): OcrModelInfo {
        val file = modelFileFor(model)
        if (!file.exists()) {
            return OcrModelInfo(
                model = model,
                state = OcrModelInstallState.NOT_INSTALLED,
                installedBytes = 0L,
                expectedBytes = model.approximateSizeBytes
            )
        }
        val validation = validateCandidateFile(model, file)
        if (!validation.isValid) {
            return OcrModelInfo(
                model = model,
                state = OcrModelInstallState.CORRUPTED,
                installedBytes = file.length(),
                expectedBytes = model.approximateSizeBytes,
                errorMessage = validation.reason
            )
        }
        val sidecar = shaSidecarFileFor(model)
        val storedSha = if (sidecar.exists()) runCatching { sidecar.readText().trim().lowercase() }.getOrNull() else null
        if (!storedSha.isNullOrBlank() && storedSha != validation.sha256Hex) {
            return OcrModelInfo(
                model = model,
                state = OcrModelInstallState.CORRUPTED,
                installedBytes = file.length(),
                expectedBytes = model.approximateSizeBytes,
                errorMessage = "Installed language pack failed integrity check. Re-download to repair."
            )
        }
        return OcrModelInfo(
            model = model,
            state = OcrModelInstallState.INSTALLED,
            installedBytes = file.length(),
            expectedBytes = file.length(),
            downloadProgress = 1f,
            sha256Hex = validation.sha256Hex
        )
    }

    private fun updateSingleModelState(updated: OcrModelInfo) {
        modelsFlow.update { current ->
            val exists = current.any { it.model.code.equals(updated.model.code, ignoreCase = true) }
            if (exists) {
                current.map { existing ->
                    if (existing.model.code.equals(updated.model.code, ignoreCase = true)) updated else existing
                }
            } else {
                current + updated
            }
        }
    }

    private data class CandidateValidation(
        val isValid: Boolean,
        val sha256Hex: String? = null,
        val reason: String? = null
    )

    private fun validateCandidateFile(model: OcrModelDefinition, file: File): CandidateValidation {
        if (!file.exists() || !file.isFile) {
            return CandidateValidation(false, reason = "Model file does not exist.")
        }
        val length = file.length()
        if (length <= 0L) {
            return CandidateValidation(false, reason = "Downloaded file is empty.")
        }
        val minBytes = if (enforceMinimumSizeBytes) model.minValidFileBytes else 64L
        if (length < minBytes) {
            return CandidateValidation(
                false,
                reason = "File is incomplete ($length bytes; expected at least $minBytes bytes)."
            )
        }

        val head = ByteArray(minOf(512, length.toInt()))
        runCatching {
            FileInputStream(file).use { stream ->
                stream.read(head)
            }
        }.onFailure {
            return CandidateValidation(false, reason = "Unable to read downloaded file header.")
        }

        val headText = String(head, Charsets.UTF_8).trimStart().lowercase()
        if (headText.startsWith("<!doctype") ||
            headText.startsWith("<html") ||
            headText.startsWith("<?xml") ||
            headText.startsWith("404:")
        ) {
            return CandidateValidation(
                false,
                reason = "Server returned an error page instead of language data."
            )
        }

        if (head.all { it == 0.toByte() }) {
            return CandidateValidation(false, reason = "File appears corrupted.")
        }

        val shaHex = computeSha256Hex(file)
            ?: return CandidateValidation(false, reason = "Unable to verify file checksum.")

        val pinnedSha = model.expectedSha256?.trim()?.lowercase()
        if (!pinnedSha.isNullOrBlank() && shaHex != pinnedSha) {
            return CandidateValidation(
                false,
                reason = "Checksum verification failed for ${model.displayName}."
            )
        }

        return CandidateValidation(isValid = true, sha256Hex = shaHex)
    }

    private fun computeSha256Hex(file: File): String? {
        return runCatching {
            val digest = MessageDigest.getInstance("SHA-256")
            FileInputStream(file).use { input ->
                val buffer = ByteArray(32 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            digest.digest().joinToString("") { byte -> "%02x".format(byte) }
        }.getOrNull()
    }
}
