package com.example.foliodesk.platform.android.conversion

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.pdf.PdfRenderer
import android.os.ParcelFileDescriptor
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.model.ExecutionMode
import com.example.foliodesk.core.shared.processing.ArtifactFormat
import com.example.foliodesk.core.shared.processing.ConversionLayoutMath
import com.example.foliodesk.core.shared.processing.ConversionSummary
import com.example.foliodesk.core.shared.processing.ExpectedOutputCheck
import com.example.foliodesk.core.shared.processing.OperationSpecValidator
import com.example.foliodesk.core.shared.processing.OutputVerificationSpec
import com.example.foliodesk.core.shared.processing.PdfOperation
import com.example.foliodesk.core.shared.processing.PdfToImageSpec
import com.example.foliodesk.core.shared.processing.ProcessingError
import com.example.foliodesk.core.shared.processing.ProcessingProgress
import com.example.foliodesk.core.shared.processing.ProcessingRequest
import com.example.foliodesk.core.shared.processing.ProducedArtifactCandidate
import com.example.foliodesk.core.shared.processing.RawOperationOutput
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.example.foliodesk.platform.android.processing.AndroidPdfFileIo
import com.example.foliodesk.platform.android.processing.PdfFileIo
import com.example.foliodesk.platform.android.processing.ProcessingException
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.rendering.ImageType
import com.tom_roush.pdfbox.rendering.PDFRenderer
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.util.Locale

/**
 * Reusable offline PDF-to-Image export engine shared by both `PDF to JPG` and `PDF to PNG`.
 *
 * Guarantees:
 * - Renders directly from source PDF pages (never screenshots or cached preview thumbnails).
 * - Renders sequentially and recycles each page bitmap immediately after encoding to disk.
 * - Clamps oversized page/DPI combinations cleanly to memory-safe pixel budgets with warning.
 * - Uses deterministic zero-padded naming (`document_page_001.jpg` / `document_page_001.png`).
 * - Fills white background before encoding JPG so transparent PDFs never produce black artifacts.
 */
class PdfToImageOperation(
    override val toolId: String,
    private val targetFormat: ArtifactFormat,
    private val fileIo: PdfFileIo,
    private val logger: DiagnosticLogger
) : PdfOperation {

    override val supportedExecutionModes: Set<ExecutionMode> = setOf(ExecutionMode.LOCAL)

    override suspend fun execute(
        request: ProcessingRequest,
        onProgress: suspend (ProcessingProgress) -> Unit
    ): RawOperationOutput = withContext(Dispatchers.IO) {
        fileIo.ensureInitialized()

        val input = request.inputs.firstOrNull()
            ?: return@withContext RawOperationOutput.Failed(
                ProcessingError.EmptySelection("Select a PDF document to export as ${targetFormat.displayLabel}.")
            )

        val spec = (request.operationSpec as? PdfToImageSpec)?.copy(outputFormat = targetFormat)
            ?: PdfToImageSpec(
                outputFormat = targetFormat,
                outputBaseName = request.configuration.outputFileNameHint
                    ?: input.metadata.fileName.substringBeforeLast('.')
            )

        val workDir = fileIo.createWorkDirectory(request.requestId)
        val createdFiles = mutableListOf<File>()

        try {
            onProgress(ProcessingProgress(0.03f, "Opening source PDF"))
            val inputFile = fileIo.materializeInput(input.uriReference, workDir, "pdf_img_src", "pdf").getOrElse { ex ->
                val err = (ex as? ProcessingException)?.processingError ?: ProcessingError.FileAccessDenied()
                return@withContext RawOperationOutput.Failed(err)
            }

            PDDocument.load(inputFile, MemoryUsageSetting.setupTempFileOnly()).use { doc ->
                val totalPages = doc.numberOfPages
                val validationError = OperationSpecValidator.validateForSourcePageCount(spec, totalPages)
                if (validationError != null) {
                    return@withContext RawOperationOutput.Failed(validationError)
                }

                val selectedIndices = ConversionLayoutMath.resolvePdfToImagePages(spec, totalPages)
                    .getOrElse { ex ->
                        return@withContext RawOperationOutput.Failed(
                            ProcessingError.InvalidPageRange(ex.message ?: "Invalid page selection.")
                        )
                    }

                val padDigits = maxOf(3, totalPages.toString().length)
                val pdfBoxRenderer = PDFRenderer(doc)
                val candidates = ArrayList<ProducedArtifactCandidate>(selectedIndices.size)
                val checks = ArrayList<ExpectedOutputCheck>(selectedIndices.size)
                val warnings = mutableListOf<String>()
                var anyClamped = false
                var minEffectiveDpi = spec.dpi

                val pfd = runCatching {
                    ParcelFileDescriptor.open(inputFile, ParcelFileDescriptor.MODE_READ_ONLY)
                }.getOrNull()
                val nativeRenderer = pfd?.let {
                    runCatching { PdfRenderer(it) }.getOrNull()
                }

                try {
                    selectedIndices.forEachIndexed { exportIdx, pageIndex ->
                        currentCoroutineContext().ensureActive()
                        val pageNumber = pageIndex + 1
                        onProgress(
                            ProcessingProgress(
                                fraction = (0.05f + (exportIdx.toFloat() / selectedIndices.size.toFloat()) * 0.88f)
                                    .coerceIn(0.05f, 0.93f),
                                stageLabel = "Rendering page $pageNumber of $totalPages (${targetFormat.displayLabel})",
                                processedUnits = exportIdx,
                                totalUnits = selectedIndices.size
                            )
                        )

                        val pdPage = doc.getPage(pageIndex)
                        val visualBox = resolveVisualPageSizePts(pdPage)
                        val renderDims = ConversionLayoutMath.resolveSafeRenderDimensions(
                            pageWidthPts = visualBox.first,
                            pageHeightPts = visualBox.second,
                            requestedDpi = spec.dpi
                        )
                        if (renderDims.wasClampedForMemory) {
                            anyClamped = true
                        }
                        if (renderDims.effectiveDpi < minEffectiveDpi) {
                            minEffectiveDpi = renderDims.effectiveDpi
                        }

                        val pageSuffix = "page_${String.format(Locale.US, "%0${padDigits}d", pageNumber)}"
                        val outputTarget = fileIo.allocateUniqueArtifactOutput(
                            baseName = spec.outputBaseName,
                            extension = targetFormat.extension,
                            suffix = pageSuffix,
                            useConvertedDirectory = true
                        ).getOrElse { ex ->
                            cleanupFiles(createdFiles)
                            val err = (ex as? ProcessingException)?.processingError
                                ?: ProcessingError.InsufficientStorage()
                            return@withContext RawOperationOutput.Failed(err)
                        }
                        createdFiles.add(outputTarget.file)

                        val bitmap = renderPageBitmap(
                            nativeRenderer = nativeRenderer,
                            pdfBoxRenderer = pdfBoxRenderer,
                            pageIndex = pageIndex,
                            targetWidthPx = renderDims.widthPx,
                            targetHeightPx = renderDims.heightPx,
                            effectiveDpi = renderDims.effectiveDpi.toFloat()
                        ) ?: run {
                            cleanupFiles(createdFiles)
                            return@withContext RawOperationOutput.Failed(
                                ProcessingError.ExecutionFailure("Failed to render PDF page $pageNumber.")
                            )
                        }

                        val encodedWidth: Int
                        val encodedHeight: Int
                        try {
                            encodedWidth = bitmap.width
                            encodedHeight = bitmap.height
                            FileOutputStream(outputTarget.file).use { fos ->
                                val compressOk = when (targetFormat) {
                                    ArtifactFormat.PNG -> bitmap.compress(Bitmap.CompressFormat.PNG, 100, fos)
                                    else -> bitmap.compress(
                                        Bitmap.CompressFormat.JPEG,
                                        spec.jpegQuality.qualityPercent,
                                        fos
                                    )
                                }
                                fos.flush()
                                if (!compressOk) {
                                    throw IOException("Bitmap encoder returned false for page $pageNumber.")
                                }
                            }
                        } finally {
                            if (!bitmap.isRecycled) {
                                bitmap.recycle()
                            }
                        }

                        candidates.add(
                            ProducedArtifactCandidate(
                                uriReference = outputTarget.uriReference,
                                fileName = outputTarget.fileName,
                                extension = targetFormat.extension,
                                format = targetFormat,
                                mimeType = targetFormat.mimeType,
                                pageNumber = pageNumber,
                                sourceDocumentUri = input.uriReference
                            )
                        )
                        checks.add(
                            ExpectedOutputCheck(
                                expectedFormat = targetFormat,
                                expectedMinWidthPx = (encodedWidth - 2).coerceAtLeast(1),
                                expectedMinHeightPx = (encodedHeight - 2).coerceAtLeast(1),
                                expectedMaxWidthPx = encodedWidth + 2,
                                expectedMaxHeightPx = encodedHeight + 2
                            )
                        )
                    }
                } finally {
                    runCatching { nativeRenderer?.close() }
                    runCatching { pfd?.close() }
                }

                if (anyClamped) {
                    warnings.add(
                        "One or more oversized pages were automatically scaled to $minEffectiveDpi DPI to stay within memory safety limits."
                    )
                }

                val verificationSpec = OutputVerificationSpec(
                    expectedDocumentType = DocumentType.IMAGE,
                    expectedFormat = targetFormat,
                    minOutputBytes = 64L,
                    requireReadableHeader = true,
                    expectedOutputFileCount = candidates.size,
                    perOutputChecks = checks
                )

                RawOperationOutput.Produced(
                    outputUriReferences = candidates.map { it.uriReference },
                    candidates = candidates,
                    resolvedVerificationSpec = verificationSpec,
                    conversionSummary = ConversionSummary(
                        outputFormat = targetFormat,
                        sourcePageCount = totalPages,
                        exportedItemCount = candidates.size,
                        effectiveDpi = minEffectiveDpi,
                        warnings = warnings
                    ),
                    cleanupOnVerificationFailure = { cleanupFiles(createdFiles) }
                )
            }
        } catch (ce: CancellationException) {
            cleanupFiles(createdFiles)
            throw ce
        } catch (_: InvalidPasswordException) {
            cleanupFiles(createdFiles)
            RawOperationOutput.Failed(ProcessingError.PasswordProtected())
        } catch (io: IOException) {
            cleanupFiles(createdFiles)
            val err = if (io.message?.contains("ENOSPC", ignoreCase = true) == true ||
                io.message?.contains("No space", ignoreCase = true) == true
            ) {
                ProcessingError.InsufficientStorage()
            } else {
                ProcessingError.CorruptedPdf("The selected PDF could not be opened or rendered.")
            }
            RawOperationOutput.Failed(err)
        } catch (_: OutOfMemoryError) {
            cleanupFiles(createdFiles)
            RawOperationOutput.Failed(
                ProcessingError.ExecutionFailure(
                    "Export exceeded available memory. Try a lower DPI preset or fewer pages."
                )
            )
        } catch (t: Throwable) {
            cleanupFiles(createdFiles)
            logger.error("PdfToImageOperation", "PDF to ${targetFormat.displayLabel} failed: ${t::class.simpleName}")
            RawOperationOutput.Failed(
                ProcessingError.ExecutionFailure("PDF image export failed: ${t.message ?: t::class.simpleName}")
            )
        } finally {
            fileIo.deleteSafely(workDir)
        }
    }

    private fun resolveVisualPageSizePts(page: PDPage): Pair<Float, Float> {
        val box = page.cropBox ?: page.mediaBox
        val rot = AndroidPdfFileIo.normalizeRotation(page.rotation)
        return if (rot == 90 || rot == 270) {
            box.height to box.width
        } else {
            box.width to box.height
        }
    }

    private fun renderPageBitmap(
        nativeRenderer: PdfRenderer?,
        pdfBoxRenderer: PDFRenderer,
        pageIndex: Int,
        targetWidthPx: Int,
        targetHeightPx: Int,
        effectiveDpi: Float
    ): Bitmap? {
        if (nativeRenderer != null && pageIndex in 0 until nativeRenderer.pageCount) {
            val nativeBmp = runCatching {
                nativeRenderer.openPage(pageIndex).use { rPage ->
                    val bmp = Bitmap.createBitmap(targetWidthPx, targetHeightPx, Bitmap.Config.ARGB_8888)
                    Canvas(bmp).drawColor(Color.WHITE)
                    rPage.render(bmp, null, null, PdfRenderer.Page.RENDER_MODE_FOR_PRINT)
                    bmp
                }
            }.getOrNull()
            if (nativeBmp != null) return nativeBmp
        }

        // PDFBox fallback (used on Robolectric JVM tests or if native PdfRenderer rejects a PDF)
        return runCatching {
            val rendered = pdfBoxRenderer.renderImageWithDPI(pageIndex, effectiveDpi, ImageType.ARGB)
            if (targetFormat == ArtifactFormat.JPG) {
                // Ensure opaque white backdrop so JPEG compression never darkens transparent areas
                val flattened = Bitmap.createBitmap(rendered.width, rendered.height, Bitmap.Config.ARGB_8888)
                val canvas = Canvas(flattened)
                canvas.drawColor(Color.WHITE)
                canvas.drawBitmap(rendered, 0f, 0f, null)
                if (!rendered.isRecycled) rendered.recycle()
                flattened
            } else {
                rendered
            }
        }.onFailure { t ->
            logger.warn("PdfToImageOperation", "PDFBox fallback render failed on page ${pageIndex + 1}: ${t::class.simpleName}")
        }.getOrNull()
    }

    private fun cleanupFiles(files: List<File>) {
        files.forEach { fileIo.deleteSafely(it) }
    }
}
