package com.example.foliodesk.platform.android.conversion

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.util.Base64
import android.webkit.WebResourceRequest
import android.webkit.WebResourceResponse
import android.webkit.WebSettings
import android.webkit.WebView
import android.webkit.WebViewClient
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.model.ExecutionMode
import com.example.foliodesk.core.shared.domain.registry.Phase1ToolCatalog
import com.example.foliodesk.core.shared.processing.ArtifactFormat
import com.example.foliodesk.core.shared.processing.ConversionLayoutMath
import com.example.foliodesk.core.shared.processing.ConversionSummary
import com.example.foliodesk.core.shared.processing.ExpectedOutputCheck
import com.example.foliodesk.core.shared.processing.HtmlToPdfSpec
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
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.example.foliodesk.platform.android.processing.PdfFileIo
import com.example.foliodesk.platform.android.processing.ProcessingException
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.File
import java.io.IOException
import java.nio.charset.StandardCharsets
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Offline HTML-to-PDF conversion engine.
 *
 * Security & offline guarantees:
 * - All HTML passes through [HtmlSecuritySanitizer] prior to layout: JavaScript, iframes,
 *   inline event handlers, remote `http(s)://` resources, and path-traversal attempts are blocked.
 * - Relative local CSS & images are strictly confined to the source HTML file's directory
 *   when `allowSafeLocalResources = true`; inline `data:image/png|jpeg|webp;base64,...` images are supported.
 * - Includes [configureLockedDownWebView] for strict Android WebView offline security hardening
 *   and renders deterministically via [StructuredHtmlPdfRenderer] (PDFBox + bundled Unicode Noto fonts)
 *   so headings, CSS styling, tables, lists, images, explicit CSS page breaks, multi-page pagination,
 *   Unicode scripts, and malformed HTML all convert cleanly offline without crashes or network calls.
 */
class HtmlToPdfOperation(
    private val context: Context,
    private val fileIo: PdfFileIo,
    private val logger: DiagnosticLogger
) : PdfOperation {

    override val toolId: String = Phase1ToolCatalog.TOOL_HTML_TO_PDF
    override val supportedExecutionModes: Set<ExecutionMode> = setOf(ExecutionMode.LOCAL)

    override suspend fun execute(
        request: ProcessingRequest,
        onProgress: suspend (ProcessingProgress) -> Unit
    ): RawOperationOutput = withContext(Dispatchers.IO) {
        fileIo.ensureInitialized()

        val spec = (request.operationSpec as? HtmlToPdfSpec) ?: HtmlToPdfSpec(
            outputBaseName = request.configuration.outputFileNameHint
                ?: request.inputs.firstOrNull()?.metadata?.fileName?.substringBeforeLast('.')
                ?: "html_document"
        )
        val validationError = OperationSpecValidator.validateForSourcePageCount(spec, sourcePageCount = 1)
        if (validationError != null) {
            return@withContext RawOperationOutput.Failed(validationError)
        }

        val workDir = fileIo.createWorkDirectory(request.requestId)
        var outputFile: File? = null

        try {
            onProgress(ProcessingProgress(0.06f, "Reading HTML source"))
            var baseResourceDir: File? = null
            val rawHtml: String = if (spec.inlineHtml != null && request.inputs.isEmpty()) {
                spec.inlineHtml
            } else if (request.inputs.isNotEmpty()) {
                val input = request.inputs.first()
                val resolvedOrig = fileIo.resolveLocalFile(input.uriReference)
                if (resolvedOrig != null && resolvedOrig.exists()) {
                    baseResourceDir = resolvedOrig.parentFile
                }
                val localFile = fileIo.materializeInput(input.uriReference, workDir, "html_src", "html").getOrElse { ex ->
                    val err = (ex as? ProcessingException)?.processingError ?: ProcessingError.FileAccessDenied()
                    return@withContext RawOperationOutput.Failed(err)
                }
                if (baseResourceDir == null) {
                    baseResourceDir = localFile.parentFile
                }
                localFile.readText(StandardCharsets.UTF_8)
            } else {
                return@withContext RawOperationOutput.Failed(
                    ProcessingError.EmptySelection("Select an HTML file or paste HTML content to convert.")
                )
            }

            if (rawHtml.isBlank()) {
                return@withContext RawOperationOutput.Failed(
                    ProcessingError.EmptySelection("HTML document is empty. Add content before converting to PDF.")
                )
            }

            onProgress(ProcessingProgress(0.15f, "Sanitizing HTML for offline safety"))
            val sanitized = HtmlSecuritySanitizer.sanitize(
                rawHtml = rawHtml,
                allowSafeLocalResources = spec.allowSafeLocalResources
            )

            val warnings = mutableListOf<String>()
            if (sanitized.blockedCount > 0) {
                warnings.add(
                    "Blocked ${sanitized.blockedCount} unsafe or external resource reference(s) for offline privacy."
                )
            }

            val parsedBlocks = HtmlDocumentParser.parse(
                sanitizedHtml = sanitized.sanitizedHtml,
                baseResourceDir = if (spec.allowSafeLocalResources) baseResourceDir else null
            )

            if (parsedBlocks.isEmpty()) {
                return@withContext RawOperationOutput.Failed(
                    ProcessingError.EmptySelection(
                        "HTML contains no renderable content after removing unsupported or unsafe markup."
                    )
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

            onProgress(ProcessingProgress(0.24f, "Checking Unicode script coverage"))
            val pageBox = ConversionLayoutMath.resolveDocumentPageBox(spec.pageSize, spec.orientation)
            val combinedHtmlText = extractAllTextForCoverage(parsedBlocks)
            val renderResult = PDDocument().use { document ->
                UnicodePdfFontBundle(context, document).use { fontBundle ->
                    val coverage = fontBundle.inspectCoverage(combinedHtmlText, bold = false)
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

                    onProgress(ProcessingProgress(0.32f, "Rendering HTML layout to PDF"))
                    val renderer = StructuredHtmlPdfRenderer(
                        document = document,
                        fontBundle = fontBundle,
                        pageWidthPts = pageBox.widthPts,
                        pageHeightPts = pageBox.heightPts,
                        marginPts = spec.margins.marginPts,
                        includeBackgroundGraphics = spec.includeBackgroundGraphics,
                        baseResourceDir = if (spec.allowSafeLocalResources) baseResourceDir else null
                    )
                    val result = renderer.render(parsedBlocks) { frac, stage ->
                        currentCoroutineContext().ensureActive()
                        onProgress(ProcessingProgress((0.32f + frac * 0.60f).coerceIn(0.32f, 0.92f), stage))
                    }
                    currentCoroutineContext().ensureActive()
                    onProgress(ProcessingProgress(0.95f, "Saving PDF document"))
                    document.save(outputTarget.file)
                    result.copy(usedComplexShaping = coverage.usesComplexShaping)
                }
            }

            val expectedDims = List(renderResult.pageCount) {
                PageDimensionsPts(pageBox.widthPts.roundToInt(), pageBox.heightPts.roundToInt())
            }
            val sampleTokens = renderResult.renderedPlainText
                .split(Regex("\\s+"))
                .map { it.trim() }
                .filter { tok -> tok.length >= 3 && tok.any { it.isLetterOrDigit() } }
                .distinct()
                .take(8)

            val verificationSpec = OutputVerificationSpec(
                expectedDocumentType = DocumentType.PDF,
                expectedFormat = ArtifactFormat.PDF,
                minOutputBytes = 100L,
                requireReadableHeader = true,
                expectedMinPageCount = renderResult.pageCount,
                expectedOutputFileCount = 1,
                perOutputChecks = listOf(
                    ExpectedOutputCheck(
                        expectedFormat = ArtifactFormat.PDF,
                        expectedPageCount = renderResult.pageCount,
                        expectedPageDimensions = expectedDims,
                        requireNonEmptyText = renderResult.renderedPlainText.isNotBlank(),
                        expectedTextTokens = sampleTokens,
                        expectedNormalizedContent = renderResult.renderedPlainText.takeIf { it.isNotBlank() },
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
                    sourcePageCount = renderResult.pageCount,
                    exportedItemCount = 1,
                    blockedExternalResourceCount = sanitized.blockedCount,
                    rendererBackend = if (renderResult.usedComplexShaping) {
                        "Offline Sanitized HTML Engine + HarfBuzz/Minikin Shaping"
                    } else {
                        "Offline Sanitized HTML Engine"
                    },
                    warnings = warnings
                ),
                cleanupOnVerificationFailure = { fileIo.deleteSafely(outputTarget.file) }
            )
        } catch (ce: CancellationException) {
            fileIo.deleteSafely(outputFile)
            throw ce
        } catch (renderEx: PdfTextRenderingException) {
            fileIo.deleteSafely(outputFile)
            logger.error("HtmlToPdfOperation", "HTML text rendering failed: ${renderEx.message}")
            RawOperationOutput.Failed(
                ProcessingError.ExecutionFailure(
                    renderEx.message ?: "HTML to PDF failed while writing Unicode text."
                )
            )
        } catch (io: IOException) {
            fileIo.deleteSafely(outputFile)
            val err = if (io.message?.contains("ENOSPC", ignoreCase = true) == true ||
                io.message?.contains("No space", ignoreCase = true) == true
            ) {
                ProcessingError.InsufficientStorage()
            } else {
                ProcessingError.ExecutionFailure("HTML to PDF failed due to a storage error.")
            }
            RawOperationOutput.Failed(err)
        } catch (t: Throwable) {
            fileIo.deleteSafely(outputFile)
            logger.error("HtmlToPdfOperation", "HTML to PDF failed: ${t::class.simpleName}")
            RawOperationOutput.Failed(
                ProcessingError.ExecutionFailure("HTML to PDF conversion failed: ${t.message ?: t::class.simpleName}")
            )
        } finally {
            fileIo.deleteSafely(workDir)
        }
    }

    private fun extractAllTextForCoverage(blocks: List<HtmlBlock>): String {
        val sb = StringBuilder()
        for (block in blocks) {
            when (block) {
                is HtmlBlock.TextBlock -> sb.append(block.text).append('\n')
                is HtmlBlock.TableBlock -> {
                    for (row in block.rows) {
                        for (cell in row.cells) {
                            sb.append(cell.text).append(' ')
                        }
                        sb.append('\n')
                    }
                }
                is HtmlBlock.ImageBlock -> {
                    if (block.alt.isNotBlank()) sb.append(block.alt).append('\n')
                }
                else -> Unit
            }
        }
        return sb.toString()
    }

    companion object {
        /**
         * Configures an Android WebView with strict offline security boundaries:
         * JavaScript disabled, all network loads blocked, file/content URLs disabled,
         * and request interception rejecting every external URI.
         */
        @Suppress("SetJavaScriptEnabled")
        fun configureLockedDownWebView(webView: WebView) {
            webView.settings.apply {
                javaScriptEnabled = false
                blockNetworkLoads = true
                blockNetworkImage = true
                allowFileAccess = false
                allowContentAccess = false
                domStorageEnabled = false
                databaseEnabled = false
                cacheMode = WebSettings.LOAD_NO_CACHE
            }
            webView.webViewClient = object : WebViewClient() {
                override fun shouldInterceptRequest(
                    view: WebView?,
                    request: WebResourceRequest?
                ): WebResourceResponse {
                    return WebResourceResponse("text/plain", "utf-8", ByteArrayInputStream(ByteArray(0)))
                }
            }
        }
    }
}

private data class CssStyle(
    val colorRgb: Triple<Int, Int, Int>? = null,
    val backgroundRgb: Triple<Int, Int, Int>? = null,
    val fontSizePt: Float? = null,
    val bold: Boolean? = null,
    val align: TextAlignmentOption? = null,
    val pageBreakBefore: Boolean = false,
    val pageBreakAfter: Boolean = false
)

private sealed interface HtmlBlock {
    data class TextBlock(
        val text: String,
        val fontSizePt: Float,
        val bold: Boolean,
        val style: CssStyle,
        val spacingBeforePts: Float = 4f,
        val spacingAfterPts: Float = 8f,
        val indentPts: Float = 0f,
        val isCodeBlock: Boolean = false
    ) : HtmlBlock

    data class HorizontalRule(val style: CssStyle) : HtmlBlock

    data class PageBreak(val reason: String = "css") : HtmlBlock

    data class ImageBlock(
        val src: String,
        val alt: String,
        val style: CssStyle
    ) : HtmlBlock

    data class TableBlock(
        val rows: List<TableRow>,
        val style: CssStyle
    ) : HtmlBlock

    data class TableRow(
        val cells: List<TableCell>,
        val isHeaderRow: Boolean
    )

    data class TableCell(
        val text: String,
        val isHeader: Boolean,
        val style: CssStyle
    )
}

private object HtmlDocumentParser {

    private val STYLE_BLOCK_REGEX = Regex("""<style\b[^>]*>([\s\S]*?)</style>""", RegexOption.IGNORE_CASE)
    private val LINK_CSS_REGEX = Regex("""<link\b[^>]*rel\s*=\s*["']?stylesheet["']?[^>]*>""", RegexOption.IGNORE_CASE)
    private val BODY_REGEX = Regex("""<body\b[^>]*>([\s\S]*?)</body>""", RegexOption.IGNORE_CASE)
    private val HEAD_REGEX = Regex("""<head\b[^>]*>[\s\S]*?</head>""", RegexOption.IGNORE_CASE)
    private val COMMENT_REGEX = Regex("""<!--[\s\S]*?-->""")
    private val TABLE_REGEX = Regex("""<table\b([^>]*)>([\s\S]*?)(?:</table>|$)""", RegexOption.IGNORE_CASE)
    private val TR_REGEX = Regex("""<tr\b[^>]*>([\s\S]*?)(?:</tr>|(?=<tr\b)|$)""", RegexOption.IGNORE_CASE)
    private val CELL_REGEX = Regex("""<(th|td)\b([^>]*)>([\s\S]*?)(?:</\1>|(?=<t[hd]\b)|$)""", RegexOption.IGNORE_CASE)
    private val ELEMENT_REGEX = Regex(
        """<(h[1-6]|p|div|section|article|blockquote|pre|li|ul|ol|hr|img|table)\b([^>]*)>""",
        RegexOption.IGNORE_CASE
    )

    fun parse(sanitizedHtml: String, baseResourceDir: File?): List<HtmlBlock> {
        val noComments = COMMENT_REGEX.replace(sanitizedHtml, "")
        val cssRules = HashMap<String, CssStyle>()

        // Load local safe stylesheets if linked
        LINK_CSS_REGEX.findAll(noComments).forEach { match ->
            val href = extractAttr(match.value, "href")
            if (!href.isNullOrBlank()) {
                HtmlSecuritySanitizer.resolveSafeLocalFile(baseResourceDir, href)?.let { cssFile ->
                    runCatching { cssFile.readText(StandardCharsets.UTF_8) }.getOrNull()?.let { cssText ->
                        parseCssRules(cssText, cssRules)
                    }
                }
            }
        }
        // Parse inline <style> blocks
        STYLE_BLOCK_REGEX.findAll(noComments).forEach { match ->
            parseCssRules(match.groupValues[1], cssRules)
        }

        val bodyContent = BODY_REGEX.find(noComments)?.groupValues?.get(1)
            ?: HEAD_REGEX.replace(STYLE_BLOCK_REGEX.replace(noComments, ""), "")

        val blocks = mutableListOf<HtmlBlock>()
        var cursor = 0
        var orderedListCounter = 0

        // Walk top-level structured tokens cleanly (handles malformed/unclosed tags gracefully)
        while (cursor < bodyContent.length) {
            val nextMatch = ELEMENT_REGEX.find(bodyContent, cursor)
            if (nextMatch == null) {
                val trailingText = stripInlineTags(bodyContent.substring(cursor))
                if (trailingText.isNotBlank()) {
                    blocks.add(
                        HtmlBlock.TextBlock(
                            text = trailingText,
                            fontSizePt = 11f,
                            bold = false,
                            style = cssRules["p"] ?: CssStyle()
                        )
                    )
                }
                break
            }

            if (nextMatch.range.first > cursor) {
                val leading = stripInlineTags(bodyContent.substring(cursor, nextMatch.range.first))
                if (leading.isNotBlank()) {
                    blocks.add(
                        HtmlBlock.TextBlock(
                            text = leading,
                            fontSizePt = 11f,
                            bold = false,
                            style = cssRules["p"] ?: CssStyle()
                        )
                    )
                }
            }

            val tag = nextMatch.groupValues[1].lowercase()
            val attrs = nextMatch.groupValues[2]
            val mergedStyle = resolveStyleForElement(tag, attrs, cssRules)

            if (mergedStyle.pageBreakBefore && blocks.isNotEmpty()) {
                blocks.add(HtmlBlock.PageBreak("before_$tag"))
            }

            when (tag) {
                "hr" -> {
                    blocks.add(HtmlBlock.HorizontalRule(mergedStyle))
                    cursor = nextMatch.range.last + 1
                }

                "img" -> {
                    val src = extractAttr(attrs, "src").orEmpty()
                    val alt = decodeEntities(extractAttr(attrs, "alt").orEmpty())
                    if (src.isNotBlank()) {
                        blocks.add(HtmlBlock.ImageBlock(src = src, alt = alt, style = mergedStyle))
                    }
                    cursor = nextMatch.range.last + 1
                }

                "table" -> {
                    val tableMatch = TABLE_REGEX.find(bodyContent, nextMatch.range.first)
                    if (tableMatch != null && tableMatch.range.first == nextMatch.range.first) {
                        val rows = parseTableRows(tableMatch.groupValues[2], cssRules)
                        if (rows.isNotEmpty()) {
                            blocks.add(HtmlBlock.TableBlock(rows = rows, style = mergedStyle))
                        }
                        cursor = tableMatch.range.last + 1
                    } else {
                        cursor = nextMatch.range.last + 1
                    }
                }

                "ul" -> {
                    orderedListCounter = 0
                    cursor = nextMatch.range.last + 1
                }

                "ol" -> {
                    orderedListCounter = 1
                    cursor = nextMatch.range.last + 1
                }

                "div", "section", "article" -> {
                    // Container tag: if it has a page-break or background, emit break; recurse into inner tags naturally
                    cursor = nextMatch.range.last + 1
                }

                else -> {
                    val closePattern = Regex("""</$tag\s*>""", RegexOption.IGNORE_CASE)
                    val closeMatch = closePattern.find(bodyContent, nextMatch.range.last + 1)
                    val nextBlockStart = ELEMENT_REGEX.find(bodyContent, nextMatch.range.last + 1)?.range?.first
                    val innerEnd = when {
                        closeMatch != null && (nextBlockStart == null || closeMatch.range.first <= nextBlockStart || tag == "pre") ->
                            closeMatch.range.first
                        nextBlockStart != null -> nextBlockStart
                        else -> bodyContent.length
                    }
                    val rawInner = bodyContent.substring(nextMatch.range.last + 1, innerEnd)
                    cursor = if (closeMatch != null && closeMatch.range.first == innerEnd) {
                        closeMatch.range.last + 1
                    } else {
                        innerEnd
                    }

                    // Extract any inline <img> inside a paragraph/heading before emitting text
                    val innerImgRegex = Regex("""<img\b([^>]*)>""", RegexOption.IGNORE_CASE)
                    innerImgRegex.findAll(rawInner).forEach { imgMatch ->
                        val src = extractAttr(imgMatch.groupValues[1], "src").orEmpty()
                        if (src.isNotBlank()) {
                            blocks.add(
                                HtmlBlock.ImageBlock(
                                    src = src,
                                    alt = decodeEntities(extractAttr(imgMatch.groupValues[1], "alt").orEmpty()),
                                    style = CssStyle()
                                )
                            )
                        }
                    }

                    val hasBoldInner = rawInner.contains("<b", ignoreCase = true) ||
                        rawInner.contains("<strong", ignoreCase = true)
                    val plainText = if (tag == "pre") {
                        decodeEntities(Regex("""<[^>]+>""").replace(rawInner, ""))
                    } else {
                        stripInlineTags(rawInner)
                    }

                    if (plainText.isNotBlank()) {
                        val (defaultSize, defaultBold, beforeSp, afterSp, indent) = when (tag) {
                            "h1" -> BlockDefaults(20f, true, 12f, 8f, 0f)
                            "h2" -> BlockDefaults(16.5f, true, 10f, 6f, 0f)
                            "h3" -> BlockDefaults(14f, true, 8f, 5f, 0f)
                            "h4" -> BlockDefaults(12.5f, true, 6f, 4f, 0f)
                            "h5", "h6" -> BlockDefaults(11.5f, true, 6f, 4f, 0f)
                            "blockquote" -> BlockDefaults(11f, false, 6f, 8f, 18f)
                            "pre" -> BlockDefaults(9.5f, false, 6f, 8f, 10f)
                            "li" -> BlockDefaults(11f, false, 2f, 4f, 16f)
                            else -> BlockDefaults(11f, hasBoldInner, 4f, 8f, 0f)
                        }
                        val displayText = if (tag == "li") {
                            if (orderedListCounter > 0) {
                                "${orderedListCounter++}. $plainText"
                            } else {
                                "• $plainText"
                            }
                        } else {
                            plainText
                        }
                        blocks.add(
                            HtmlBlock.TextBlock(
                                text = displayText,
                                fontSizePt = mergedStyle.fontSizePt ?: defaultSize,
                                bold = mergedStyle.bold ?: defaultBold,
                                style = mergedStyle,
                                spacingBeforePts = beforeSp,
                                spacingAfterPts = afterSp,
                                indentPts = indent,
                                isCodeBlock = tag == "pre"
                            )
                        )
                    }
                }
            }

            if (mergedStyle.pageBreakAfter) {
                blocks.add(HtmlBlock.PageBreak("after_$tag"))
            }
        }

        // Trim trailing redundant page breaks
        while (blocks.lastOrNull() is HtmlBlock.PageBreak) {
            blocks.removeAt(blocks.lastIndex)
        }
        return blocks
    }

    private data class BlockDefaults(
        val fontSizePt: Float,
        val bold: Boolean,
        val beforePts: Float,
        val afterPts: Float,
        val indentPts: Float
    )

    private fun parseTableRows(tableInner: String, cssRules: Map<String, CssStyle>): List<HtmlBlock.TableRow> {
        val rows = mutableListOf<HtmlBlock.TableRow>()
        TR_REGEX.findAll(tableInner).forEach { rowMatch ->
            val cells = mutableListOf<HtmlBlock.TableCell>()
            var headerRow = false
            CELL_REGEX.findAll(rowMatch.groupValues[1]).forEach { cellMatch ->
                val tag = cellMatch.groupValues[1].lowercase()
                val attrs = cellMatch.groupValues[2]
                val isHeader = tag == "th"
                if (isHeader) headerRow = true
                val cellText = stripInlineTags(cellMatch.groupValues[3])
                cells.add(
                    HtmlBlock.TableCell(
                        text = cellText,
                        isHeader = isHeader,
                        style = resolveStyleForElement(tag, attrs, cssRules)
                    )
                )
            }
            if (cells.isNotEmpty()) {
                rows.add(HtmlBlock.TableRow(cells = cells, isHeaderRow = headerRow))
            }
        }
        return rows
    }

    private fun parseCssRules(cssText: String, target: MutableMap<String, CssStyle>) {
        val cleaned = Regex("""/\*[\s\S]*?\*/""").replace(cssText, "")
        val ruleRegex = Regex("""([^{}]+)\{([^{}]*)\}""")
        ruleRegex.findAll(cleaned).forEach { m ->
            val selectors = m.groupValues[1].split(',').map { it.trim().lowercase() }.filter { it.isNotEmpty() }
            val style = parseCssDeclarations(m.groupValues[2])
            for (sel in selectors) {
                target[sel] = mergeStyles(target[sel], style)
            }
        }
    }

    private fun resolveStyleForElement(tag: String, attrs: String, cssRules: Map<String, CssStyle>): CssStyle {
        var acc = cssRules[tag] ?: CssStyle()
        val classNames = extractAttr(attrs, "class")?.split(Regex("\\s+")).orEmpty()
        for (cls in classNames) {
            if (cls.isNotBlank()) {
                cssRules[".${cls.lowercase()}"]?.let { acc = mergeStyles(acc, it) }
            }
        }
        val id = extractAttr(attrs, "id")
        if (!id.isNullOrBlank()) {
            cssRules["#${id.lowercase()}"]?.let { acc = mergeStyles(acc, it) }
        }
        val inlineStyle = extractAttr(attrs, "style")
        if (!inlineStyle.isNullOrBlank()) {
            acc = mergeStyles(acc, parseCssDeclarations(inlineStyle))
        }
        return acc
    }

    private fun parseCssDeclarations(decls: String): CssStyle {
        var color: Triple<Int, Int, Int>? = null
        var bg: Triple<Int, Int, Int>? = null
        var fontSize: Float? = null
        var bold: Boolean? = null
        var align: TextAlignmentOption? = null
        var breakBefore = false
        var breakAfter = false

        decls.split(';').forEach { part ->
            val idx = part.indexOf(':')
            if (idx <= 0) return@forEach
            val prop = part.substring(0, idx).trim().lowercase()
            val value = part.substring(idx + 1).trim().lowercase()
            when (prop) {
                "color" -> color = parseColor(value)
                "background", "background-color" -> bg = parseColor(value)
                "font-size" -> fontSize = parseFontSizePt(value)
                "font-weight" -> bold = value == "bold" || (value.toIntOrNull() ?: 400) >= 600
                "text-align" -> align = when {
                    value.startsWith("center") -> TextAlignmentOption.CENTER
                    value.startsWith("right") -> TextAlignmentOption.RIGHT
                    else -> TextAlignmentOption.LEFT
                }
                "page-break-before", "break-before" -> {
                    if (value == "always" || value == "page") breakBefore = true
                }
                "page-break-after", "break-after" -> {
                    if (value == "always" || value == "page") breakAfter = true
                }
            }
        }
        return CssStyle(
            colorRgb = color,
            backgroundRgb = bg,
            fontSizePt = fontSize,
            bold = bold,
            align = align,
            pageBreakBefore = breakBefore,
            pageBreakAfter = breakAfter
        )
    }

    private fun mergeStyles(base: CssStyle?, override: CssStyle): CssStyle {
        if (base == null) return override
        return CssStyle(
            colorRgb = override.colorRgb ?: base.colorRgb,
            backgroundRgb = override.backgroundRgb ?: base.backgroundRgb,
            fontSizePt = override.fontSizePt ?: base.fontSizePt,
            bold = override.bold ?: base.bold,
            align = override.align ?: base.align,
            pageBreakBefore = base.pageBreakBefore || override.pageBreakBefore,
            pageBreakAfter = base.pageBreakAfter || override.pageBreakAfter
        )
    }

    private fun parseFontSizePt(value: String): Float? {
        val num = Regex("""([0-9]+(?:\.[0-9]+)?)""").find(value)?.groupValues?.get(1)?.toFloatOrNull() ?: return null
        val pt = when {
            value.endsWith("px") -> num * 0.75f
            value.endsWith("em") || value.endsWith("rem") -> num * 11f
            else -> num
        }
        return pt.coerceIn(7f, 36f)
    }

    private fun parseColor(raw: String): Triple<Int, Int, Int>? {
        val token = raw.split(Regex("\\s+")).firstOrNull()?.trim() ?: return null
        if (token.startsWith("#")) {
            val hex = token.substring(1)
            return when (hex.length) {
                3 -> Triple(
                    hex.substring(0, 1).repeat(2).toIntOrNull(16) ?: return null,
                    hex.substring(1, 2).repeat(2).toIntOrNull(16) ?: return null,
                    hex.substring(2, 3).repeat(2).toIntOrNull(16) ?: return null
                )
                6 -> Triple(
                    hex.substring(0, 2).toIntOrNull(16) ?: return null,
                    hex.substring(2, 4).toIntOrNull(16) ?: return null,
                    hex.substring(4, 6).toIntOrNull(16) ?: return null
                )
                else -> null
            }
        }
        val rgbMatch = Regex("""rgb\(\s*(\d+)\s*,\s*(\d+)\s*,\s*(\d+)\s*\)""").find(raw)
        if (rgbMatch != null) {
            return Triple(
                rgbMatch.groupValues[1].toInt().coerceIn(0, 255),
                rgbMatch.groupValues[2].toInt().coerceIn(0, 255),
                rgbMatch.groupValues[3].toInt().coerceIn(0, 255)
            )
        }
        return when (token) {
            "black" -> Triple(20, 24, 30)
            "white" -> Triple(255, 255, 255)
            "red" -> Triple(192, 57, 43)
            "blue" -> Triple(37, 99, 235)
            "green" -> Triple(22, 163, 74)
            "navy" -> Triple(23, 37, 84)
            "gray", "grey" -> Triple(107, 114, 128)
            "lightgray", "lightgrey" -> Triple(243, 244, 246)
            else -> null
        }
    }

    private fun extractAttr(attrs: String, name: String): String? {
        val regex = Regex("""\b$name\s*=\s*(?:"([^"]*)"|'([^']*)'|([^\s>]+))""", RegexOption.IGNORE_CASE)
        val match = regex.find(attrs) ?: return null
        return match.groupValues[1].ifEmpty { match.groupValues[2] }.ifEmpty { match.groupValues[3] }
    }

    private fun stripInlineTags(fragment: String): String {
        val withLineBreaks = Regex("""<br\s*/?>""", RegexOption.IGNORE_CASE).replace(fragment, "\n")
        val noTags = Regex("""<[^>]+>""").replace(withLineBreaks, "")
        return decodeEntities(noTags)
            .lines()
            .joinToString("\n") { it.replace(Regex("""[ \t]+"""), " ").trim() }
            .trim()
    }

    private fun decodeEntities(text: String): String {
        val basic = text
            .replace("&nbsp;", " ")
            .replace("&amp;", "&")
            .replace("&lt;", "<")
            .replace("&gt;", ">")
            .replace("&quot;", "\"")
            .replace("&#39;", "'")
            .replace("&apos;", "'")
            .replace("&mdash;", "—")
            .replace("&ndash;", "–")
            .replace("&copy;", "©")
        return Regex("""&#(x?[0-9a-fA-F]+);""").replace(basic) { m ->
            val raw = m.groupValues[1]
            val cp = if (raw.startsWith("x", ignoreCase = true)) {
                raw.substring(1).toIntOrNull(16)
            } else {
                raw.toIntOrNull(10)
            }
            if (cp != null && Character.isValidCodePoint(cp)) String(Character.toChars(cp)) else ""
        }
    }
}

private class StructuredHtmlPdfRenderer(
    private val document: PDDocument,
    private val fontBundle: UnicodePdfFontBundle,
    private val pageWidthPts: Float,
    private val pageHeightPts: Float,
    private val marginPts: Float,
    private val includeBackgroundGraphics: Boolean,
    private val baseResourceDir: File?
) {
    data class RenderResult(
        val pageCount: Int,
        val renderedPlainText: String,
        val usedComplexShaping: Boolean = false
    )

    private val contentWidth = (pageWidthPts - marginPts * 2f).coerceAtLeast(72f)
    private val topY = pageHeightPts - marginPts
    private val bottomY = marginPts

    private var currentStream: PDPageContentStream? = null
    private var cursorY: Float = topY
    private var pageCount: Int = 0
    private val plainTextOut = StringBuilder()

    suspend fun render(
        blocks: List<HtmlBlock>,
        onProgress: suspend (Float, String) -> Unit
    ): RenderResult {
        startNewPage()
        try {
            blocks.forEachIndexed { idx, block ->
                onProgress(
                    idx.toFloat() / maxOf(1, blocks.size).toFloat(),
                    "Rendering HTML block ${idx + 1} of ${blocks.size}"
                )
                when (block) {
                    is HtmlBlock.PageBreak -> {
                        if (cursorY < topY - 4f) {
                            startNewPage()
                        }
                    }

                    is HtmlBlock.HorizontalRule -> {
                        ensureSpace(16f)
                        cursorY -= 6f
                        currentStream?.let { cs ->
                            cs.setStrokingColor(200, 206, 214)
                            cs.setLineWidth(0.75f)
                            cs.moveTo(marginPts, cursorY)
                            cs.lineTo(pageWidthPts - marginPts, cursorY)
                            cs.stroke()
                        }
                        cursorY -= 10f
                    }

                    is HtmlBlock.TextBlock -> renderTextBlock(block)
                    is HtmlBlock.ImageBlock -> renderImageBlock(block)
                    is HtmlBlock.TableBlock -> renderTableBlock(block)
                }
            }
        } finally {
            runCatching { currentStream?.close() }
            currentStream = null
        }

        return RenderResult(
            pageCount = pageCount.coerceAtLeast(1),
            renderedPlainText = plainTextOut.toString()
        )
    }

    private fun startNewPage() {
        runCatching { currentStream?.close() }
        val page = PDPage(PDRectangle(pageWidthPts, pageHeightPts))
        document.addPage(page)
        pageCount++
        currentStream = PDPageContentStream(document, page)
        cursorY = topY
    }

    private fun ensureSpace(requiredPts: Float) {
        if (cursorY - requiredPts < bottomY && cursorY < topY - 4f) {
            startNewPage()
        }
    }

    private fun renderTextBlock(block: HtmlBlock.TextBlock) {
        val lineHeight = (block.fontSizePt * 1.38f).coerceAtLeast(block.fontSizePt * 1.15f)
        val availW = (contentWidth - block.indentPts).coerceAtLeast(60f)
        val wrappedLines = block.text.split("\n").flatMap { line ->
            fontBundle.wrapParagraph(line, block.fontSizePt, availW, block.bold)
        }
        if (wrappedLines.isEmpty()) return

        plainTextOut.append(block.text).append('\n')
        cursorY -= block.spacingBeforePts

        val color = block.style.colorRgb ?: Triple(26, 30, 38)
        val bg = if (includeBackgroundGraphics) {
            block.style.backgroundRgb ?: if (block.isCodeBlock) Triple(244, 246, 248) else null
        } else null

        for (line in wrappedLines) {
            ensureSpace(lineHeight + 2f)
            val cs = currentStream ?: return
            if (bg != null) {
                cs.setNonStrokingColor(bg.first, bg.second, bg.third)
                cs.addRect(marginPts + block.indentPts - 3f, cursorY - lineHeight + 2f, availW + 6f, lineHeight)
                cs.fill()
            }
            if (!line.isEmpty) {
                val lineW = fontBundle.measureLineWidth(line, block.fontSizePt)
                val startX = when (block.style.align ?: TextAlignmentOption.LEFT) {
                    TextAlignmentOption.LEFT -> marginPts + block.indentPts
                    TextAlignmentOption.CENTER -> marginPts + block.indentPts + ((availW - lineW) / 2f).coerceAtLeast(0f)
                    TextAlignmentOption.RIGHT -> marginPts + block.indentPts + (availW - lineW).coerceAtLeast(0f)
                }
                fontBundle.drawLine(cs, line, startX, cursorY - block.fontSizePt, block.fontSizePt, color)
            }
            cursorY -= lineHeight
        }
        cursorY -= block.spacingAfterPts
    }

    private fun renderImageBlock(block: HtmlBlock.ImageBlock) {
        val bitmap = decodeSafeImage(block.src)
        if (bitmap == null) {
            if (block.alt.isNotBlank()) {
                renderTextBlock(
                    HtmlBlock.TextBlock(
                        text = "[Image: ${block.alt}]",
                        fontSizePt = 10f,
                        bold = false,
                        style = CssStyle(colorRgb = Triple(107, 114, 128))
                    )
                )
            }
            return
        }

        try {
            val naturalW = (bitmap.width * 0.75f).coerceAtLeast(24f)
            val naturalH = (bitmap.height * 0.75f).coerceAtLeast(24f)
            val maxW = contentWidth
            val maxH = (topY - bottomY) * 0.75f
            val scale = min(1f, min(maxW / naturalW, maxH / naturalH))
            val drawW = naturalW * scale
            val drawH = naturalH * scale

            ensureSpace(drawH + 10f)
            val pdImage = LosslessFactory.createFromImage(document, bitmap)
            val drawX = when (block.style.align ?: TextAlignmentOption.LEFT) {
                TextAlignmentOption.CENTER -> marginPts + (contentWidth - drawW) / 2f
                TextAlignmentOption.RIGHT -> marginPts + (contentWidth - drawW)
                TextAlignmentOption.LEFT -> marginPts
            }
            currentStream?.drawImage(pdImage, drawX, cursorY - drawH, drawW, drawH)
            cursorY -= (drawH + 10f)
        } finally {
            if (!bitmap.isRecycled) bitmap.recycle()
        }
    }

    private fun renderTableBlock(table: HtmlBlock.TableBlock) {
        val colCount = table.rows.maxOfOrNull { it.cells.size } ?: return
        if (colCount <= 0) return

        val colW = contentWidth / colCount.toFloat()
        val cellPad = 5f
        val cellFontSize = 10f
        val lineHeight = 13.5f

        cursorY -= 6f
        for (row in table.rows) {
            val wrappedCells = row.cells.map { cell ->
                plainTextOut.append(cell.text).append(' ')
                fontBundle.wrapParagraph(
                    paragraph = cell.text,
                    fontSizePt = cellFontSize,
                    maxWidthPts = (colW - cellPad * 2f).coerceAtLeast(24f),
                    bold = cell.isHeader || row.isHeaderRow
                )
            }
            plainTextOut.append('\n')

            val maxLines = wrappedCells.maxOfOrNull { max(1, it.size) } ?: 1
            val rowHeight = (maxLines * lineHeight + cellPad * 2f).coerceAtLeast(20f)
            ensureSpace(rowHeight + 2f)

            val cs = currentStream ?: return
            val rowBottom = cursorY - rowHeight

            for (cIdx in 0 until colCount) {
                val cellX = marginPts + cIdx * colW
                val cell = row.cells.getOrNull(cIdx)
                val bg = if (includeBackgroundGraphics) {
                    cell?.style?.backgroundRgb ?: if (row.isHeaderRow || cell?.isHeader == true) Triple(236, 240, 246) else null
                } else null

                if (bg != null) {
                    cs.setNonStrokingColor(bg.first, bg.second, bg.third)
                    cs.addRect(cellX, rowBottom, colW, rowHeight)
                    cs.fill()
                }
                cs.setStrokingColor(196, 203, 214)
                cs.setLineWidth(0.6f)
                cs.addRect(cellX, rowBottom, colW, rowHeight)
                cs.stroke()

                val lines = wrappedCells.getOrNull(cIdx).orEmpty()
                val textColor = cell?.style?.colorRgb ?: Triple(26, 30, 38)
                var textY = cursorY - cellPad - cellFontSize
                for (line in lines) {
                    if (!line.isEmpty) {
                        fontBundle.drawLine(cs, line, cellX + cellPad, textY, cellFontSize, textColor)
                    }
                    textY -= lineHeight
                }
            }
            cursorY = rowBottom
        }
        cursorY -= 8f
    }

    private fun decodeSafeImage(src: String): Bitmap? {
        if (src.startsWith("data:image/", ignoreCase = true)) {
            val commaIdx = src.indexOf(',')
            if (commaIdx <= 0) return null
            val meta = src.substring(0, commaIdx)
            if (!meta.contains("base64", ignoreCase = true)) return null
            val payload = src.substring(commaIdx + 1).trim()
            return runCatching {
                val bytes = Base64.decode(payload, Base64.DEFAULT)
                BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            }.getOrNull()
        }

        val localFile = HtmlSecuritySanitizer.resolveSafeLocalFile(baseResourceDir, src) ?: return null
        return runCatching {
            val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(localFile.absolutePath, opts)
            var sample = 1
            while (max(opts.outWidth, opts.outHeight) / sample > 2048) sample *= 2
            BitmapFactory.decodeFile(
                localFile.absolutePath,
                BitmapFactory.Options().apply { inSampleSize = sample }
            )
        }.getOrNull()
    }
}
