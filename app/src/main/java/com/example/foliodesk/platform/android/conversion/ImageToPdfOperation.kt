package com.example.foliodesk.platform.android.conversion

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.model.ExecutionMode
import com.example.foliodesk.core.shared.processing.ArtifactFormat
import com.example.foliodesk.core.shared.processing.ConversionLayoutMath
import com.example.foliodesk.core.shared.processing.ConversionSummary
import com.example.foliodesk.core.shared.processing.ExpectedOutputCheck
import com.example.foliodesk.core.shared.processing.ImageConversionItem
import com.example.foliodesk.core.shared.processing.ImagePdfCompressionPreset
import com.example.foliodesk.core.shared.processing.ImageToPdfSpec
import com.example.foliodesk.core.shared.processing.OperationSpecValidator
import com.example.foliodesk.core.shared.processing.OutputVerificationSpec
import com.example.foliodesk.core.shared.processing.PageDimensionsPts
import com.example.foliodesk.core.shared.processing.PdfOperation
import com.example.foliodesk.core.shared.processing.ProcessingError
import com.example.foliodesk.core.shared.processing.ProcessingProgress
import com.example.foliodesk.core.shared.processing.ProcessingRequest
import com.example.foliodesk.core.shared.processing.ProducedArtifactCandidate
import com.example.foliodesk.core.shared.processing.RawOperationOutput
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.example.foliodesk.platform.android.processing.PdfFileIo
import com.example.foliodesk.platform.android.processing.ProcessingException
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.image.JPEGFactory
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Reusable offline Image-to-PDF conversion engine shared by both `JPG to PDF` and `PNG to PDF`.
 *
 * Guarantees:
 * - Bounded sequential bitmap decode (`inSampleSize` + immediate `recycle()`).
 * - Correct EXIF orientation + user per-image rotation.
 * - Strict aspect-ratio preservation (never stretches images; uses center-crop for Fill/Crop).
 * - Preserves alpha/sharpness via lossless embedding for PNG or original-quality mode.
 * - Cleans up temporary and incomplete output files on error or cancellation.
 */
class ImageToPdfOperation(
    override val toolId: String,
    private val defaultSourceFormat: ArtifactFormat,
    private val fileIo: PdfFileIo,
    private val logger: DiagnosticLogger
) : PdfOperation {

    override val supportedExecutionModes: Set<ExecutionMode> = setOf(ExecutionMode.LOCAL)

    override suspend fun execute(
        request: ProcessingRequest,
        onProgress: suspend (ProcessingProgress) -> Unit
    ): RawOperationOutput = withContext(Dispatchers.IO) {
        fileIo.ensureInitialized()

        val spec = (request.operationSpec as? ImageToPdfSpec) ?: buildDefaultSpec(request)
        val validationError = OperationSpecValidator.validateForSourcePageCount(spec, sourcePageCount = 1)
        if (validationError != null) {
            return@withContext RawOperationOutput.Failed(validationError)
        }

        val workDir = fileIo.createWorkDirectory(request.requestId)
        var outputFile: File? = null

        try {
            val items = spec.orderedItems
            val outputTarget = fileIo.allocateUniqueArtifactOutput(
                baseName = spec.outputBaseName,
                extension = ArtifactFormat.PDF.extension,
                suffix = "",
                useConvertedDirectory = true
            ).getOrElse { ex ->
                val err = (ex as? ProcessingException)?.processingError
                    ?: ProcessingError.ExecutionFailure("Unable to allocate output PDF.")
                return@withContext RawOperationOutput.Failed(err)
            }
            outputFile = outputTarget.file

            val expectedDimensions = ArrayList<PageDimensionsPts>(items.size)
            val expectedAspectRatios = ArrayList<Float>(items.size)
            val warnings = mutableListOf<String>()
            val materializedCache = LinkedHashMap<String, File>()

            PDDocument().use { document ->
                items.forEachIndexed { index, item ->
                    currentCoroutineContext().ensureActive()
                    onProgress(
                        ProcessingProgress(
                            fraction = (index.toFloat() / items.size.toFloat()).coerceIn(0f, 0.92f),
                            stageLabel = "Converting image ${index + 1} of ${items.size}",
                            processedUnits = index,
                            totalUnits = items.size
                        )
                    )

                    val extHint = item.fileName.substringAfterLast('.', defaultSourceFormat.extension)
                    val localFile = materializedCache[item.uriReference] ?: fileIo.materializeInput(
                        uriReference = item.uriReference,
                        workDir = workDir,
                        label = "img_${index + 1}",
                        defaultExtension = extHint
                    ).getOrElse { ex ->
                        fileIo.deleteSafely(outputFile)
                        val err = (ex as? ProcessingException)?.processingError ?: ProcessingError.FileAccessDenied()
                        return@withContext RawOperationOutput.Failed(err)
                    }.also { materializedCache[item.uriReference] = it }

                    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                    BitmapFactory.decodeFile(localFile.absolutePath, bounds)
                    if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
                        fileIo.deleteSafely(outputFile)
                        return@withContext RawOperationOutput.Failed(
                            ProcessingError.ValidationFailed(
                                "Image '${item.fileName}' is corrupted or in an unsupported image format."
                            )
                        )
                    }

                    val mimeLower = bounds.outMimeType?.lowercase().orEmpty()
                    val isSupportedMime = mimeLower.isEmpty() || mimeLower in SUPPORTED_IMAGE_MIMES
                    if (!isSupportedMime) {
                        fileIo.deleteSafely(outputFile)
                        return@withContext RawOperationOutput.Failed(
                            ProcessingError.UnsupportedFeature(
                                "Unsupported image format '$mimeLower' for '${item.fileName}'."
                            )
                        )
                    }

                    val sampleSize = computeInSampleSize(
                        srcWidth = bounds.outWidth,
                        srcHeight = bounds.outHeight,
                        maxEdgePx = spec.compression.maxPixelEdge
                    )
                    if (sampleSize > 1) {
                        warnings.add("Scaled large image '${item.fileName}' safely (1/${sampleSize}x) to protect memory.")
                    }

                    val decodeOptions = BitmapFactory.Options().apply {
                        inSampleSize = sampleSize
                        inPreferredConfig = Bitmap.Config.ARGB_8888
                    }
                    val rawBitmap = BitmapFactory.decodeFile(localFile.absolutePath, decodeOptions)
                        ?: run {
                            fileIo.deleteSafely(outputFile)
                            return@withContext RawOperationOutput.Failed(
                                ProcessingError.ValidationFailed(
                                    "Could not decode image '${item.fileName}'. The file may be corrupted."
                                )
                            )
                        }

                    var orientedBitmap: Bitmap = rawBitmap
                    var preparedBitmap: Bitmap? = null
                    try {
                        val exifTransform = ExifOrientationReader.readOrientationTransform(localFile)
                        orientedBitmap = applyExifAndUserRotation(
                            source = rawBitmap,
                            exif = exifTransform,
                            userRotationDegrees = item.normalizedExtraRotation
                        )
                        if (orientedBitmap !== rawBitmap && !rawBitmap.isRecycled) {
                            rawBitmap.recycle()
                        }

                        val pageBox = ConversionLayoutMath.resolveImagePageBox(
                            imageWidthPx = orientedBitmap.width,
                            imageHeightPx = orientedBitmap.height,
                            pageSize = spec.pageSize,
                            orientation = spec.orientation,
                            margins = spec.margins
                        )

                        val placement = ConversionLayoutMath.computeImagePlacement(
                            imageWidthPx = orientedBitmap.width,
                            imageHeightPx = orientedBitmap.height,
                            pageBox = pageBox,
                            margins = spec.margins,
                            placement = spec.placement
                        )

                        val finalBitmap = if (placement.requiresCenterCrop) {
                            centerCropBitmap(
                                source = orientedBitmap,
                                widthFraction = placement.cropWidthFraction,
                                heightFraction = placement.cropHeightFraction
                            ).also { preparedBitmap = it }
                        } else {
                            orientedBitmap
                        }

                        val isPngSource = mimeLower == "image/png" ||
                            item.fileName.endsWith(".png", ignoreCase = true) ||
                            defaultSourceFormat == ArtifactFormat.PNG

                        val pdImage = when {
                            spec.compression == ImagePdfCompressionPreset.ORIGINAL_QUALITY ||
                                (isPngSource && finalBitmap.hasAlpha()) -> {
                                LosslessFactory.createFromImage(document, finalBitmap)
                            }
                            isPngSource && spec.compression == ImagePdfCompressionPreset.HIGH -> {
                                LosslessFactory.createFromImage(document, finalBitmap)
                            }
                            else -> {
                                val quality = ((spec.compression.jpegQuality ?: 90) / 100f).coerceIn(0.45f, 0.96f)
                                JPEGFactory.createFromImage(document, finalBitmap, quality)
                            }
                        }

                        val page = PDPage(PDRectangle(pageBox.widthPts, pageBox.heightPts))
                        document.addPage(page)
                        expectedDimensions.add(
                            PageDimensionsPts(
                                widthPts = pageBox.widthPts.roundToInt(),
                                heightPts = pageBox.heightPts.roundToInt()
                            )
                        )
                        expectedAspectRatios.add(
                            finalBitmap.width.toFloat() / finalBitmap.height.coerceAtLeast(1).toFloat()
                        )

                        PDPageContentStream(document, page).use { cs ->
                            cs.drawImage(
                                pdImage,
                                placement.drawX,
                                placement.drawY,
                                placement.drawWidth,
                                placement.drawHeight
                            )
                        }
                    } finally {
                        if (preparedBitmap != null && preparedBitmap !== orientedBitmap && !preparedBitmap!!.isRecycled) {
                            preparedBitmap!!.recycle()
                        }
                        if (!orientedBitmap.isRecycled) {
                            orientedBitmap.recycle()
                        }
                        if (!rawBitmap.isRecycled) {
                            rawBitmap.recycle()
                        }
                    }
                }

                currentCoroutineContext().ensureActive()
                onProgress(
                    ProcessingProgress(
                        fraction = 0.95f,
                        stageLabel = "Saving PDF document",
                        processedUnits = items.size,
                        totalUnits = items.size
                    )
                )
                document.save(outputTarget.file)
            }

            val verificationSpec = OutputVerificationSpec(
                expectedDocumentType = DocumentType.PDF,
                expectedFormat = ArtifactFormat.PDF,
                minOutputBytes = 100L,
                requireReadableHeader = true,
                expectedMinPageCount = items.size,
                expectedOutputFileCount = 1,
                perOutputChecks = listOf(
                    ExpectedOutputCheck(
                        expectedFormat = ArtifactFormat.PDF,
                        expectedPageCount = items.size,
                        expectedPageDimensions = expectedDimensions,
                        requireEmbeddedImagesOnAllPages = true,
                        expectedImageAspectRatios = expectedAspectRatios,
                        requireVisibleRenderedContentOnAllPages = true
                    )
                )
            )

            RawOperationOutput.Produced(
                outputUriReferences = listOf(outputTarget.uriReference),
                candidates = listOf(
                    ProducedArtifactCandidate(
                        uriReference = outputTarget.uriReference,
                        fileName = outputTarget.fileName,
                        extension = ArtifactFormat.PDF.extension,
                        format = ArtifactFormat.PDF,
                        mimeType = ArtifactFormat.PDF.mimeType,
                        sourceDocumentUri = items.firstOrNull()?.uriReference
                    )
                ),
                resolvedVerificationSpec = verificationSpec,
                conversionSummary = ConversionSummary(
                    outputFormat = ArtifactFormat.PDF,
                    sourcePageCount = items.size,
                    exportedItemCount = 1,
                    warnings = warnings
                ),
                cleanupOnVerificationFailure = { fileIo.deleteSafely(outputTarget.file) }
            )
        } catch (ce: CancellationException) {
            fileIo.deleteSafely(outputFile)
            throw ce
        } catch (io: IOException) {
            fileIo.deleteSafely(outputFile)
            val err = if (io.message?.contains("ENOSPC", ignoreCase = true) == true ||
                io.message?.contains("No space", ignoreCase = true) == true
            ) {
                ProcessingError.InsufficientStorage()
            } else {
                ProcessingError.ExecutionFailure("Image to PDF failed due to a storage I/O error.")
            }
            RawOperationOutput.Failed(err)
        } catch (_: OutOfMemoryError) {
            fileIo.deleteSafely(outputFile)
            RawOperationOutput.Failed(
                ProcessingError.ExecutionFailure(
                    "An image was too large for available memory. Try Balanced compression or fewer images."
                )
            )
        } catch (t: Throwable) {
            fileIo.deleteSafely(outputFile)
            logger.error("ImageToPdfOperation", "Conversion failed: ${t::class.simpleName}")
            RawOperationOutput.Failed(
                ProcessingError.ExecutionFailure("Image conversion failed: ${t.message ?: t::class.simpleName}")
            )
        } finally {
            fileIo.deleteSafely(workDir)
        }
    }

    private fun buildDefaultSpec(request: ProcessingRequest): ImageToPdfSpec {
        val items = request.inputs.mapIndexed { idx, doc ->
            ImageConversionItem(
                itemId = "${doc.id}_$idx",
                uriReference = doc.uriReference,
                fileName = doc.metadata.fileName
            )
        }
        val baseName = request.configuration.outputFileNameHint
            ?: request.inputs.firstOrNull()?.metadata?.fileName?.substringBeforeLast('.')
            ?: "images_to_pdf"
        return ImageToPdfSpec(
            orderedItems = items,
            sourceFormatFilter = defaultSourceFormat,
            outputBaseName = baseName
        )
    }

    private fun computeInSampleSize(srcWidth: Int, srcHeight: Int, maxEdgePx: Int): Int {
        val longest = max(srcWidth, srcHeight)
        var sampleSize = 1
        while ((longest / sampleSize) > maxEdgePx) {
            sampleSize *= 2
        }
        return sampleSize.coerceAtLeast(1)
    }

    private fun applyExifAndUserRotation(
        source: Bitmap,
        exif: ExifOrientationReader.OrientationTransform,
        userRotationDegrees: Int
    ): Bitmap {
        val totalRotation = ((exif.rotationDegrees + userRotationDegrees) % 360 + 360) % 360
        if (totalRotation == 0 && !exif.flipHorizontal && !exif.flipVertical) {
            return source
        }
        val matrix = Matrix()
        if (exif.flipHorizontal || exif.flipVertical) {
            matrix.postScale(
                if (exif.flipHorizontal) -1f else 1f,
                if (exif.flipVertical) -1f else 1f
            )
        }
        if (totalRotation != 0) {
            matrix.postRotate(totalRotation.toFloat())
        }
        return Bitmap.createBitmap(source, 0, 0, source.width, source.height, matrix, true)
    }

    private fun centerCropBitmap(
        source: Bitmap,
        widthFraction: Float,
        heightFraction: Float
    ): Bitmap {
        val cropW = (source.width * widthFraction).roundToInt().coerceIn(1, source.width)
        val cropH = (source.height * heightFraction).roundToInt().coerceIn(1, source.height)
        val startX = ((source.width - cropW) / 2).coerceAtLeast(0)
        val startY = ((source.height - cropH) / 2).coerceAtLeast(0)
        return Bitmap.createBitmap(source, startX, startY, cropW, cropH)
    }

    companion object {
        private val SUPPORTED_IMAGE_MIMES = setOf(
            "image/jpeg",
            "image/jpg",
            "image/png",
            "image/webp",
            "image/bmp"
        )
    }
}
