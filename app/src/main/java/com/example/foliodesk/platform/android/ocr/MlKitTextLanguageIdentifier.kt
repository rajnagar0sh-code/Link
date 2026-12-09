package com.example.foliodesk.platform.android.ocr

import com.example.foliodesk.core.shared.ocr.IdentifiedLanguageCandidate
import com.example.foliodesk.core.shared.ocr.TextLanguageIdentifier
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.languageid.LanguageIdentificationOptions
import com.google.mlkit.nl.languageid.LanguageIdentifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.util.concurrent.Executor
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume

/**
 * Bundled offline Android text-level language identifier backed by Google ML Kit
 * `com.google.mlkit:language-id:17.0.6`.
 *
 * Guarantees:
 * - 100% offline bundled model (no Play Services download or network required).
 * - Used strictly on independent extracted/OCR text blocks as a complement to Tesseract OSD
 *   and Unicode script analysis — NEVER replaces Tesseract for OCR.
 * - Degrades safely to unavailable/empty candidates on headless JVM / Robolectric runtimes
 *   where native ML Kit JNI is absent.
 */
class MlKitTextLanguageIdentifier(
    private val logger: DiagnosticLogger,
    private val confidenceThreshold: Float = 0.35f
) : TextLanguageIdentifier {

    override val identifierName: String = "ML Kit Language ID 17.0.6 (Offline Bundled)"

    private val disabledDueToRuntime = AtomicBoolean(false)
    private val directExecutor = Executor { runnable -> runnable.run() }
    @Volatile
    private var clientInstance: LanguageIdentifier? = null

    override val isAvailableOffline: Boolean
        get() = !disabledDueToRuntime.get()

    private fun getOrCreateClient(): LanguageIdentifier? {
        if (disabledDueToRuntime.get()) return null
        clientInstance?.let { return it }
        return synchronized(this) {
            if (disabledDueToRuntime.get()) return@synchronized null
            clientInstance?.let { return@synchronized it }
            try {
                val options = LanguageIdentificationOptions.Builder()
                    .setConfidenceThreshold(confidenceThreshold)
                    .build()
                LanguageIdentification.getClient(options).also { clientInstance = it }
            } catch (t: Throwable) {
                disabledDueToRuntime.set(true)
                logger.warn(
                    "MlKitLanguageId",
                    "ML Kit Language ID unavailable in this runtime (${t::class.simpleName}): ${t.message}"
                )
                null
            }
        }
    }

    override suspend fun identifyPossibleLanguages(textBlock: String): List<IdentifiedLanguageCandidate> =
        withContext(Dispatchers.Default) {
            if (textBlock.isBlank() || disabledDueToRuntime.get()) return@withContext emptyList()
            val client = getOrCreateClient() ?: return@withContext emptyList()

            try {
                withTimeoutOrNull(2_500L) {
                    suspendCancellableCoroutine { cont ->
                        val task = client.identifyPossibleLanguages(textBlock)
                        task.addOnSuccessListener(directExecutor) { results ->
                            if (!cont.isActive) return@addOnSuccessListener
                            val mapped = results.map { item ->
                                IdentifiedLanguageCandidate(
                                    bcp47Tag = item.languageTag,
                                    confidence = item.confidence.coerceIn(0f, 1f)
                                )
                            }.sortedByDescending { it.confidence }
                            cont.resume(mapped)
                        }.addOnFailureListener(directExecutor) { error ->
                            val cause = error.cause
                            if (cause is UnsatisfiedLinkError || cause is NoClassDefFoundError || error is IllegalStateException) {
                                disabledDueToRuntime.set(true)
                            }
                            logger.warn(
                                "MlKitLanguageId",
                                "Language identification failed for block (${error::class.simpleName}): ${error.message}"
                            )
                            if (cont.isActive) cont.resume(emptyList())
                        }.addOnCanceledListener(directExecutor) {
                            if (cont.isActive) cont.resume(emptyList())
                        }
                    }
                } ?: run {
                    disabledDueToRuntime.set(true)
                    logger.warn("MlKitLanguageId", "Language identification timed out in current runtime; disabling for session.")
                    emptyList()
                }
            } catch (t: Throwable) {
                if (t is UnsatisfiedLinkError || t is NoClassDefFoundError || t is IllegalStateException) {
                    disabledDueToRuntime.set(true)
                }
                logger.warn(
                    "MlKitLanguageId",
                    "Language identification runtime fallback (${t::class.simpleName}): ${t.message}"
                )
                emptyList()
            }
        }
}
