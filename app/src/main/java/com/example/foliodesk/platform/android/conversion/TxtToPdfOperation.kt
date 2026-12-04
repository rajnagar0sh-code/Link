package com.example.foliodesk.platform.android.conversion

import android.content.Context
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.model.ExecutionMode
import com.example.foliodesk.core.shared.domain.registry.Phase1ToolCatalog
import com.example.foliodesk.core.shared.processing.ArtifactFormat
import com.example.foliodesk.core.shared.processing.ConversionLayoutMath
import com.example.foliodesk.core.shared.processing.ConversionSummary
import com.example.foliodesk.core.shared.processing.ExpectedOutputCheck
import com.example.foliodesk.core.shared.processing.OperationSpecValidator
import com.example.foliodesk.core.shared.processing.OutputVerificationSpec
import com.example.foliodesk.core.shared.processing.PageDimensionsPts
import com.example.foliodesk.core.shared.processing.PdfOperation
import com.example.foliodesk.core.shared.processing.ProcessingError
import com.example.foliodesk.core.shared.processing.ProcessingProgress
import com.example.foliodesk.core.shared.processing.ProcessingRequest
import com.example.foliodesk.core.shared.processing.ProducedArtifactCandidate
import com.example.foliodesk.core.shared.processing.RawOperationOutput
import com.example.foliodesk.core.shared.processing.TextAlignmentOption
import com.example.foliodesk.core.shared.processing.TxtToPdfSpec
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.example.foliodesk.platform.android.processing.PdfFileIo
import com.example.foliodesk.platform.android.processing.ProcessingException
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction
import java.nio.charset.StandardCharsets
import kotlin.math.roundToInt

/**
 * Offline TXT-to-PDF conversion engine with bundled Unicode Noto font support.
 *
 * Supports:
 * - Imported `.txt` files or direct pasted/typed text.
 * - Full Unicode text (English, Bengali, Hindi, punctuation, mixed scripts) with zero missing glyphs.
 * - Automatic word wrapping, long unbroken word splitting, newline/paragraph preservation,
 *   multi-page pagination without clipping, A4/Letter, Portrait/Landscape, margins, font size,
 *   line spacing, text alignment, and optional page numbers.
 */
class TxtToPdfOperation(
    private val context: Context,
    private val fileIo: PdfFileIo,
    private val logger: DiagnosticLogger
) : PdfOperation {

    override val toolId: String = Phase1ToolCatalog.TOOL_TXT_TO_PDF
    override val supportedExecutionModes: Set<ExecutionMode> = setOf(ExecutionMode.LOCAL)

    override suspend fun execute(
        request: ProcessingRequest,
        onProgress: suspend (ProcessingProgress) -> Unit
    ): RawOperationOutput = withContext(Dispatchers.IO) {
        fileIo.ensureInitialized()

        val spec = (request.operationSpec as? TxtToPdfSpec) ?: TxtToPdfSpec(
            outputBaseName = request.configuration.outputFileNameHint
                ?: request.inputs.firstOrNull()?.metadata?.fileName?.substringBeforeLast('.')
                ?: "text_document"
        )
        val validationError = OperationSpecValidator.validateForSourcePageCount(spec, sourcePageCount = 1)
        if (validationError != null) {
            return@withContext RawOperationOutput.Failed(validationError)
        }

        val workDir = fileIo.createWorkDirectory(request.requestId)
        var outputFile: File? = null

        try {
            onProgress(ProcessingProgress(0.05f, "Reading text input"))
            val warnings = mutableListOf<String>()
            val rawText = if (spec.inlineText != null && request.inputs.isEmpty()) {
                spec.inlineText
            } else if (request.inputs.isNotEmpty()) {
                val input = request.inputs.first()
                val localFile = fileIo.materializeInput(input.uriReference, workDir, "txt_src", "txt").getOrElse { ex ->
                    val err = (ex as? ProcessingException)?.processingError ?: ProcessingError.FileAccessDenied()
                    return@withContext RawOperationOutput.Failed(err)
                }
                val bytes = localFile.readBytes()
                if (bytes.isEmpty()) {
                    return@withContext RawOperationOutput.Failed(
                        ProcessingError.EmptySelection("Selected text file is empty (0 bytes).")
                    )
                }
                decodeTextWithFallback(bytes, warnings)
            } else {
                return@withContext RawOperationOutput.Failed(
                    ProcessingError.EmptySelection("Select a TXT file or paste text to convert.")
                )
            }

            if (rawText.isBlank()) {
                return@withContext RawOperationOutput.Failed(
                    ProcessingError.EmptySelection("Input text is blank. Add content before converting to PDF.")
                )
            }

            val outputTarget = fileIo.allocateUniqueArtifactOutput(
                baseName = spec.outputBaseName,
                extension = ArtifactFormat.PDF.extension,
                suffix = "",
                useConvertedDirectory = true
            ).getOrElse { ex ->
                val err = (ex as? ProcessingException)?.processingError ?: ProcessingError.InsufficientStorage()
                return@withContext RawOperationOutput.Failed(err)
            }
            outputFile = outputTarget.file

            val pageBox = ConversionLayoutMath.resolveDocumentPageBox(spec.pageSize, spec.orientation)
            val margin = spec.margins.marginPts
            val footerReserve = if (spec.includePageNumbers) 22f else 0f
            val contentWidth = (pageBox.widthPts - margin * 2f).coerceAtLeast(72f)
            val contentHeight = (pageBox.heightPts - margin * 2f - footerReserve).coerceAtLeast(72f)
            val lineHeight = (spec.fontSizePt * spec.lineSpacingMultiplier).coerceAtLeast(spec.fontSizePt * 1.1f)
            val linesPerPage = (contentHeight / lineHeight).toInt().coerceAtLeast(1)

            val normalizedLines = rawText
                .replace("\r\n", "\n")
                .replace('\r', '\n')
                .split("\n")

            PDDocument().use { document ->
                UnicodePdfFontBundle(context, document).use { fontBundle ->
                    onProgress(ProcessingProgress(0.14f, "Checking Unicode script coverage"))
                    val coverage = fontBundle.inspectCoverage(rawText, bold = false)
                    if (coverage.hasUnsupportedCharacters) {
                        fileIo.deleteSafely(outputFile)
                        return@withContext RawOperationOutput.Failed(
                            ProcessingError.UnsupportedFeature(coverage.formatUnsupportedErrorMessage())
                        )
                    }
                    if (coverage.deviceFallbackScriptsUsed.isNotEmpty()) {
                        warnings.add(
                            "Used device-dependent system font fallback for ${coverage.deviceFallbackScriptsUsed.joinToString(", ")}; visual rendering may vary across Android devices."
                        )
                    }

                    onProgress(ProcessingProgress(0.22f, "Laying out Unicode text"))
                    val wrappedLines = ArrayList<UnicodePdfFontBundle.WrappedLine>(normalizedLines.size * 2)
                    normalizedLines.forEachIndexed { idx, para ->
                        if (idx % 64 == 0) {
                            currentCoroutineContext().ensureActive()
                        }
                        val paraWrapped = fontBundle.wrapParagraph(
                            paragraph = para,
                            fontSizePt = spec.fontSizePt,
                            maxWidthPts = contentWidth,
                            bold = false
                        )
                        wrappedLines.addAll(paraWrapped)
                    }

                    val pages = wrappedLines.chunked(linesPerPage).ifEmpty { listOf(emptyList()) }
                    val totalPages = pages.size
                    val expectedDims = ArrayList<PageDimensionsPts>(totalPages)
                    val bodyColor = Triple(26, 30, 38)
                    val footerColor = Triple(110, 118, 129)

                    pages.forEachIndexed { pageIdx, pageLines ->
                        currentCoroutineContext().ensureActive()
                        onProgress(
                            ProcessingProgress(
                                fraction = (0.30f + (pageIdx.toFloat() / totalPages.toFloat()) * 0.62f).coerceIn(0.30f, 0.92f),
                                stageLabel = "Rendering page ${pageIdx + 1} of $totalPages",
                                processedUnits = pageIdx,
                                totalUnits = totalPages
                            )
                        )

                        val page = PDPage(PDRectangle(pageBox.widthPts, pageBox.heightPts))
                        document.addPage(page)
                        expectedDims.add(
                            PageDimensionsPts(
                                widthPts = pageBox.widthPts.roundToInt(),
                                heightPts = pageBox.heightPts.roundToInt()
                            )
                        )

                        PDPageContentStream(document, page).use { cs ->
                            var currentY = pageBox.heightPts - margin - spec.fontSizePt
                            for (line in pageLines) {
                                if (!line.isEmpty) {
                                    val lineWidth = fontBundle.measureLineWidth(line, spec.fontSizePt)
                                    val startX = when (spec.textAlignment) {
                                        TextAlignmentOption.LEFT -> margin
                                        TextAlignmentOption.CENTER -> margin + ((contentWidth - lineWidth) / 2f).coerceAtLeast(0f)
                                        TextAlignmentOption.RIGHT -> margin + (contentWidth - lineWidth).coerceAtLeast(0f)
                                    }
                                    fontBundle.drawLine(
                                        contentStream = cs,
                                        line = line,
                                        startX = startX,
                                        baselineY = currentY,
                                        fontSizePt = spec.fontSizePt,
                                        colorRgb = bodyColor
                                    )
                                }
                                currentY -= lineHeight
                            }

                            if (spec.includePageNumbers) {
                                val footerLabel = "Page ${pageIdx + 1} of $totalPages"
                                val footerFontSize = 9f
                                val footerLine = fontBundle.wrapParagraph(footerLabel, footerFontSize, contentWidth, bold = false).first()
                                val footerW = fontBundle.measureLineWidth(footerLine, footerFontSize)
                                val footerX = (pageBox.widthPts - footerW) / 2f
                                val footerY = (margin * 0.55f).coerceAtLeast(14f)
                                fontBundle.drawLine(cs, footerLine, footerX, footerY, footerFontSize, footerColor)
                            }
                        }
                    }

                    currentCoroutineContext().ensureActive()
                    onProgress(ProcessingProgress(0.95f, "Saving PDF document", totalPages, totalPages))
                    document.save(outputTarget.file)

                    val sampleTokens = rawText
                        .split(Regex("\\s+"))
                        .map { it.trim() }
                        .filter { tok -> tok.length >= 2 && tok.all { c -> !c.isISOControl() } && tok.any { it.isLetterOrDigit() } }
                        .distinct()
                        .take(8)

                    val verificationSpec = OutputVerificationSpec(
                        expectedDocumentType = DocumentType.PDF,
                        expectedFormat = ArtifactFormat.PDF,
                        minOutputBytes = 100L,
                        requireReadableHeader = true,
                        expectedMinPageCount = totalPages,
                        expectedOutputFileCount = 1,
                        perOutputChecks = listOf(
                            ExpectedOutputCheck(
                                expectedFormat = ArtifactFormat.PDF,
                                expectedPageCount = totalPages,
                                expectedPageDimensions = expectedDims,
                                requireNonEmptyText = true,
                                expectedTextTokens = sampleTokens,
                                expectedNormalizedContent = rawText,
                                ignorePageNumberFooters = spec.includePageNumbers,
                                requireNoReplacementGlyphs = true,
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
                                sourceDocumentUri = request.inputs.firstOrNull()?.uriReference
                            )
                        ),
                        resolvedVerificationSpec = verificationSpec,
                        conversionSummary = ConversionSummary(
                            outputFormat = ArtifactFormat.PDF,
                            sourcePageCount = totalPages,
                            exportedItemCount = 1,
                            rendererBackend = if (coverage.usesComplexShaping) {
                                "Unicode PDF Engine + HarfBuzz/Minikin Shaping"
                            } else {
                                "Unicode Vector PDF Engine"
                            },
                            warnings = warnings
                        ),
                        cleanupOnVerificationFailure = { fileIo.deleteSafely(outputTarget.file) }
                    )
                }
            }
        } catch (ce: CancellationException) {
            fileIo.deleteSafely(outputFile)
            throw ce
        } catch (renderEx: PdfTextRenderingException) {
            fileIo.deleteSafely(outputFile)
            logger.error("TxtToPdfOperation", "Text rendering failed: ${renderEx.message}")
            RawOperationOutput.Failed(
                ProcessingError.ExecutionFailure(
                    renderEx.message ?: "TXT to PDF failed while writing Unicode text."
                )
            )
        } catch (io: IOException) {
            fileIo.deleteSafely(outputFile)
            val err = if (io.message?.contains("ENOSPC", ignoreCase = true) == true ||
                io.message?.contains("No space", ignoreCase = true) == true
            ) {
                ProcessingError.InsufficientStorage()
            } else {
                ProcessingError.ExecutionFailure("TXT to PDF failed due to a storage error.")
            }
            RawOperationOutput.Failed(err)
        } catch (t: Throwable) {
            fileIo.deleteSafely(outputFile)
            logger.error("TxtToPdfOperation", "TXT to PDF failed: ${t::class.simpleName}")
            RawOperationOutput.Failed(
                ProcessingError.ExecutionFailure("TXT to PDF conversion failed: ${t.message ?: t::class.simpleName}")
            )
        } finally {
            fileIo.deleteSafely(workDir)
        }
    }

    private fun decodeTextWithFallback(bytes: ByteArray, warnings: MutableList<String>): String {
        // Detect UTF-16 BOM
        if (bytes.size >= 2) {
            val b0 = bytes[0].toInt() and 0xFF
            val b1 = bytes[1].toInt() and 0xFF
            if (b0 == 0xFE && b1 == 0xFF) {
                return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16BE)
            }
            if (b0 == 0xFF && b1 == 0xFE) {
                return String(bytes, 2, bytes.size - 2, StandardCharsets.UTF_16LE)
            }
        }
        // Strip UTF-8 BOM if present
        val offset = if (bytes.size >= 3 &&
            (bytes[0].toInt() and 0xFF) == 0xEF &&
            (bytes[1].toInt() and 0xFF) == 0xBB &&
            (bytes[2].toInt() and 0xFF) == 0xBF
        ) 3 else 0

        // Strict UTF-8 decode first
        val strictUtf8 = runCatching {
            val decoder = StandardCharsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
            decoder.decode(ByteBuffer.wrap(bytes, offset, bytes.size - offset)).toString()
        }.getOrNull()

        if (strictUtf8 != null) return strictUtf8

        // Graceful fallback for Windows-1252 / ISO-8859-1 files
        warnings.add("Source text file was not valid UTF-8; decoded using ISO-8859-1 fallback.")
        return String(bytes, offset, bytes.size - offset, Charset.forName("ISO-8859-1"))
    }
}
