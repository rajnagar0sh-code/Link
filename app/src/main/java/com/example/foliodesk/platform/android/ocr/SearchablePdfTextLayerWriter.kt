package com.example.foliodesk.platform.android.ocr

import android.content.Context
import com.example.foliodesk.core.shared.domain.viewer.PdfPageCoordinateMapper
import com.example.foliodesk.core.shared.ocr.OcrPageResult
import com.example.foliodesk.core.shared.ocr.TextLayerEmbeddingReport
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.example.foliodesk.platform.android.processing.AndroidPdfFileIo
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.state.RenderingMode
import com.tom_roush.pdfbox.util.Matrix
import java.text.Bidi

/**
 * Embeds an invisible, searchable, selectable Unicode text layer (`RenderingMode.NEITHER`)
 * onto an existing PDF page while preserving 100% of the original scanned visual content,
 * dimensions, cropBox, and page rotation.
 *
 * Uses dynamically synthesized subset-embedded glyphless Unicode TrueType fonts
 * ([GlyphlessUnicodeTtfBuilder]) so any BMP script — Latin, Devanagari, Bengali, Gujarati,
 * Gurmukhi, Tamil, Telugu, Kannada, Malayalam, Arabic, Hebrew, Cyrillic, Greek, Thai,
 * Chinese (Simplified/Traditional), Japanese, Korean, Vietnamese, etc. — encodes losslessly
 * with `/Encoding /Identity-H` + `/ToUnicode` CMap and zero `\uFFFD` corruption.
 */
class SearchablePdfTextLayerWriter(
    private val context: Context,
    private val logger: DiagnosticLogger
) {

    class DocumentFontBundle(
        private val document: PDDocument,
        private val logger: DiagnosticLogger
    ) {
        private var baseUnicodeFont: PDFont? = null
        private val scriptExtensionFonts = mutableListOf<Pair<Set<Int>, PDFont>>()

        fun fontForText(text: String): PDFont {
            val base = ensureBaseFont()
            if (canEncodeAll(base, text)) {
                return base
            }

            // Check already-loaded extension fonts for this document
            for ((covered, extFont) in scriptExtensionFonts) {
                if (text.all { ch -> ch.code in covered } || canEncodeAll(extFont, text)) {
                    return extFont
                }
            }

            // Synthesize a compact glyphless Unicode TTF covering the encountered Unicode blocks
            val expandedCodePoints = mutableSetOf<Int>()
            var idx = 0
            while (idx < text.length) {
                val cp = text.codePointAt(idx)
                idx += Character.charCount(cp)
                if (cp in 0x0020..0xFFFE) {
                    // Include a compact 128-codepoint aligned block around each code point so
                    // subsequent words in the same script reuse this single font instance.
                    val blockStart = (cp and 0xFF80).coerceAtLeast(0x0020)
                    val blockEnd = (blockStart + 0x7F).coerceAtMost(0xFFFE)
                    for (c in blockStart..blockEnd) {
                        expandedCodePoints.add(c)
                    }
                }
            }

            if (expandedCodePoints.isEmpty()) return base

            val extSuffix = "Ext${scriptExtensionFonts.size + 1}"
            val loadedExt = runCatching {
                val ttfBytes = GlyphlessUnicodeTtfBuilder.buildForExtraCodePoints(expandedCodePoints, extSuffix)
                ttfBytes.inputStream().use { input ->
                    PDType0Font.load(document, input, true)
                }
            }.recoverCatching {
                val ttfBytes = GlyphlessUnicodeTtfBuilder.buildForExtraCodePoints(expandedCodePoints, extSuffix)
                ttfBytes.inputStream().use { input ->
                    PDType0Font.load(document, input, false)
                }
            }.onFailure { t ->
                logger.warn(
                    "SearchablePdfWriter",
                    "Failed loading extended Unicode TTF: ${t::class.simpleName}: ${t.message}"
                )
            }.getOrNull()

            if (loadedExt != null) {
                scriptExtensionFonts.add(expandedCodePoints to loadedExt)
                return loadedExt
            }
            return base
        }

        private fun ensureBaseFont(): PDFont {
            baseUnicodeFont?.let { return it }
            val loaded = runCatching {
                val ttfBytes = GlyphlessUnicodeTtfBuilder.defaultTtfBytes()
                ttfBytes.inputStream().use { input ->
                    PDType0Font.load(document, input, true)
                }
            }.recoverCatching {
                val ttfBytes = GlyphlessUnicodeTtfBuilder.defaultTtfBytes()
                ttfBytes.inputStream().use { input ->
                    PDType0Font.load(document, input, false)
                }
            }.onFailure { t ->
                logger.warn(
                    "SearchablePdfWriter",
                    "Failed loading glyphless Unicode TTF: ${t::class.simpleName}: ${t.message}"
                )
            }.getOrNull() ?: PDType1Font.HELVETICA
            baseUnicodeFont = loaded
            return loaded
        }

        private fun canEncodeAll(font: PDFont, text: String): Boolean =
            runCatching { font.encode(text) }.isSuccess
    }

    fun createFontBundle(document: PDDocument): DocumentFontBundle =
        DocumentFontBundle(document = document, logger = logger)

    /**
     * Appends invisible Unicode OCR words onto [page] aligned with [pageResult]'s normalized
     * visual coordinates, accounting accurately for `cropBox`, inherited `page.rotation`
     * (0/90/180/270), and any OSD orientation correction
     * (`pageResult.appliedOrientationCorrectionDegrees`).
     *
     * Returns the number of words successfully embedded on the page.
     */
    fun embedInvisibleTextLayer(
        document: PDDocument,
        page: PDPage,
        pageResult: OcrPageResult,
        fontBundle: DocumentFontBundle
    ): Int = embedInvisibleTextLayerWithReport(
        document = document,
        page = page,
        pageResult = pageResult,
        fontBundle = fontBundle
    ).wordsSuccessfullyWritten

    /**
     * Appends invisible Unicode OCR words onto [page] and returns a structured
     * [TextLayerEmbeddingReport] detailing candidate words received, words written, skipped,
     * rejected for unsupported glyphs or invalid geometry, text-matrix/write failures, and
     * words with valid embedded positions.
     */
    fun embedInvisibleTextLayerWithReport(
        document: PDDocument,
        page: PDPage,
        pageResult: OcrPageResult,
        fontBundle: DocumentFontBundle
    ): TextLayerEmbeddingReport {
        val candidateCount = pageResult.words.size
        if (candidateCount == 0) {
            return TextLayerEmbeddingReport(
                pageIndex = pageResult.pageIndex,
                candidateWordsReceived = 0,
                wordsSuccessfullyWritten = 0
            )
        }

        val cropBox = page.cropBox ?: page.mediaBox
        val llx = cropBox.lowerLeftX
        val lly = cropBox.lowerLeftY
        val boxW = cropBox.width.coerceAtLeast(1f)
        val boxH = cropBox.height.coerceAtLeast(1f)
        val pageRotation = AndroidPdfFileIo.normalizeRotation(page.rotation)
        val osdRotation = AndroidPdfFileIo.normalizeRotation(pageResult.appliedOrientationCorrectionDegrees)
        val effectiveRotation = (pageRotation + osdRotation) % 360

        val effectiveVisualWidthPts = if (effectiveRotation == 90 || effectiveRotation == 270) boxH else boxW
        val effectiveVisualHeightPts = if (effectiveRotation == 90 || effectiveRotation == 270) boxW else boxH

        var embeddedCount = 0
        var skippedCount = 0
        var unsupportedGlyphCount = 0
        var invalidGeometryCount = 0
        var writeFailureCount = 0
        var validEmbeddedPositionsCount = 0
        val verificationTokens = LinkedHashSet<String>()

        val streamResult = runCatching {
            PDPageContentStream(
                document,
                page,
                PDPageContentStream.AppendMode.APPEND,
                true,
                true
            ).use { content ->
                content.saveGraphicsState()

                for (word in pageResult.words) {
                    val rawText = sanitizeForPdfEmbedding(word.text)
                    if (rawText.isEmpty()) {
                        skippedCount++
                        continue
                    }
                    if (!word.boundingBox.isValid) {
                        invalidGeometryCount++
                        continue
                    }

                    val font = fontBundle.fontForText(rawText)
                    val encodableText = filterEncodableCharacters(rawText, font)
                    if (encodableText.isEmpty()) {
                        unsupportedGlyphCount++
                        continue
                    }
                    val pdfVisualText = prepareForPdfVisualOrder(encodableText)

                    // Project visual-page normalized box into the word's upright reading space
                    // when OSD rotated a sideways raster scan inside a /Rotate=0 (or rotated) page.
                    val box = projectVisualBoxToOsdUpright(
                        box = word.boundingBox.clamped(),
                        osdClockwiseRotationDegrees = osdRotation
                    )
                    if (!box.isValid) {
                        invalidGeometryCount++
                        continue
                    }

                    val targetWordHeightPts = (box.height * effectiveVisualHeightPts)
                        .coerceIn(4f, effectiveVisualHeightPts * 0.5f)
                    val targetWordWidthPts = (box.width * effectiveVisualWidthPts).coerceAtLeast(2f)

                    // GlyphlessUnicodeTtfBuilder defines ASCENT=800 (+0.80*em) and DESCENT=-200 (-0.20*em),
                    // so total vertical span == 1.00 * fontSize: baseline at bottom - 0.20*h with
                    // fontSize == targetWordHeightPts round-trips the exact OCR word bounding box.
                    val baselineNormY = (box.bottom - box.height * 0.20f).coerceIn(0f, 1f)
                    val startNormX = box.left.coerceIn(0f, 1f)

                    val fontSize = targetWordHeightPts.coerceIn(4f, 144f)
                    val naturalWidthPts = runCatching {
                        (font.getStringWidth(pdfVisualText) / 1000f) * fontSize
                    }.getOrDefault(targetWordWidthPts)

                    val horizontalScalePct = if (naturalWidthPts > 0.1f) {
                        ((targetWordWidthPts / naturalWidthPts) * 100f).coerceIn(25f, 400f)
                    } else {
                        100f
                    }

                    val matrix = computePdfTextMatrix(
                        normX = startNormX,
                        normBaselineY = baselineNormY,
                        llx = llx,
                        lly = lly,
                        boxW = boxW,
                        boxH = boxH,
                        rotation = effectiveRotation
                    )

                    val hasFiniteMatrix = matrix.translateX.isFinite() &&
                        matrix.translateY.isFinite() &&
                        matrix.scaleX.isFinite() &&
                        matrix.scaleY.isFinite() &&
                        fontSize.isFinite() &&
                        horizontalScalePct.isFinite()
                    if (!hasFiniteMatrix) {
                        invalidGeometryCount++
                        continue
                    }

                    val wroteWord = runCatching {
                        content.beginText()
                        content.setRenderingMode(RenderingMode.NEITHER)
                        content.setFont(font, fontSize)
                        content.setHorizontalScaling(horizontalScalePct)
                        content.setTextMatrix(matrix)
                        content.showText(pdfVisualText)
                        content.endText()
                    }.isSuccess

                    if (wroteWord) {
                        embeddedCount++
                        validEmbeddedPositionsCount++
                        val cleanToken = encodableText.trim()
                        if (verificationTokens.size < 3 &&
                            cleanToken.length >= 2 &&
                            cleanToken.none { it.isISOControl() } &&
                            cleanToken.any { it.isLetterOrDigit() }
                        ) {
                            verificationTokens.add(cleanToken)
                        }
                    } else {
                        writeFailureCount++
                    }
                }

                content.restoreGraphicsState()
            }
        }

        if (streamResult.isFailure) {
            val remaining = (candidateCount - embeddedCount - skippedCount - unsupportedGlyphCount - invalidGeometryCount - writeFailureCount)
                .coerceAtLeast(1)
            writeFailureCount += remaining
            logger.warn(
                "SearchablePdfWriter",
                "Text-layer stream write failure on page ${pageResult.pageIndex + 1}: ${streamResult.exceptionOrNull()?.javaClass?.simpleName}"
            )
        }

        return TextLayerEmbeddingReport(
            pageIndex = pageResult.pageIndex,
            candidateWordsReceived = candidateCount,
            wordsSuccessfullyWritten = embeddedCount,
            wordsSkipped = skippedCount,
            wordsRejectedUnsupportedGlyphs = unsupportedGlyphCount,
            wordsRejectedInvalidGeometry = invalidGeometryCount,
            textMatrixOrWriteFailures = writeFailureCount,
            wordsWithValidEmbeddedPositions = validEmbeddedPositionsCount,
            embeddedVerificationTokens = verificationTokens.toList()
        )
    }

    /**
     * Exact inverse of `OcrAutoDetectionPipeline.remapBoundingBoxFromRotatedImage`: maps a
     * normalized `[0..1]` box from visual page space into the upright reading coordinate frame
     * obtained by rotating the visual page clockwise by [osdClockwiseRotationDegrees].
     */
    private fun projectVisualBoxToOsdUpright(
        box: com.example.foliodesk.core.shared.ocr.OcrBoundingBox,
        osdClockwiseRotationDegrees: Int
    ): com.example.foliodesk.core.shared.ocr.OcrBoundingBox {
        return when (AndroidPdfFileIo.normalizeRotation(osdClockwiseRotationDegrees)) {
            90 -> com.example.foliodesk.core.shared.ocr.OcrBoundingBox(
                left = 1f - box.bottom,
                top = box.left,
                right = 1f - box.top,
                bottom = box.right
            ).clamped()
            180 -> com.example.foliodesk.core.shared.ocr.OcrBoundingBox(
                left = 1f - box.right,
                top = 1f - box.bottom,
                right = 1f - box.left,
                bottom = 1f - box.top
            ).clamped()
            270 -> com.example.foliodesk.core.shared.ocr.OcrBoundingBox(
                left = box.top,
                top = 1f - box.right,
                right = box.bottom,
                bottom = 1f - box.left
            ).clamped()
            else -> box
        }
    }

    private fun computePdfTextMatrix(
        normX: Float,
        normBaselineY: Float,
        llx: Float,
        lly: Float,
        boxW: Float,
        boxH: Float,
        rotation: Int
    ): Matrix {
        val (pdfX, pdfY) = PdfPageCoordinateMapper.normalizedVisualToPdfUserPoint(
            normX = normX,
            normY = normBaselineY,
            cropBoxLowerLeftX = llx,
            cropBoxLowerLeftY = lly,
            cropBoxWidthPts = boxW,
            cropBoxHeightPts = boxH,
            rotationDegrees = rotation
        )
        return when (PdfPageCoordinateMapper.normalizeRightAngle(rotation)) {
            90 -> Matrix(0f, 1f, -1f, 0f, pdfX, pdfY)
            180 -> Matrix(-1f, 0f, 0f, -1f, pdfX, pdfY)
            270 -> Matrix(0f, -1f, 1f, 0f, pdfX, pdfY)
            else -> Matrix(1f, 0f, 0f, 1f, pdfX, pdfY)
        }
    }

    private fun sanitizeForPdfEmbedding(input: String): String {
        val sb = StringBuilder(input.length)
        for (ch in input) {
            if (ch == '\r' || ch == '\n' || ch == '\t' || ch.code < 0x20 || ch == '\uFFFD') {
                continue
            }
            sb.append(ch)
        }
        return sb.toString().trim()
    }

    private fun filterEncodableCharacters(text: String, font: PDFont): String {
        if (runCatching { font.encode(text) }.isSuccess) {
            return text
        }
        val sb = StringBuilder(text.length)
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charStr = String(Character.toChars(cp))
            if (runCatching { font.encode(charStr) }.isSuccess) {
                sb.append(charStr)
            }
            i += Character.charCount(cp)
        }
        return sb.toString()
    }

    /**
     * Converts logical Unicode text containing RTL characters (Arabic, Hebrew, Syriac, Thaana, etc.)
     * into PDF-standard visual left-to-right glyph order so standard PDF readers and PDFBox
     * `PDFTextStripper` BiDi extraction recover the exact logical Unicode string.
     */
    private fun prepareForPdfVisualOrder(text: String): String {
        val chars = text.toCharArray()
        if (!Bidi.requiresBidi(chars, 0, chars.size)) return text
        val bidi = Bidi(text, Bidi.DIRECTION_DEFAULT_LEFT_TO_RIGHT)
        val runCount = bidi.runCount
        if (runCount <= 0) return text

        val runs = Array<Pair<String, Int>>(runCount) { idx ->
            val start = bidi.getRunStart(idx)
            val limit = bidi.getRunLimit(idx)
            text.substring(start, limit) to bidi.getRunLevel(idx)
        }
        val levels = ByteArray(runCount) { idx -> runs[idx].second.toByte() }
        Bidi.reorderVisually(levels, 0, runs, 0, runCount)

        val out = StringBuilder(text.length)
        for ((runText, level) in runs) {
            if ((level and 1) == 1) {
                out.append(reverseCodePoints(runText))
            } else {
                out.append(runText)
            }
        }
        return out.toString()
    }

    private fun reverseCodePoints(input: String): String {
        val cps = mutableListOf<Int>()
        var i = 0
        while (i < input.length) {
            val cp = input.codePointAt(i)
            cps.add(cp)
            i += Character.charCount(cp)
        }
        val sb = StringBuilder(input.length)
        for (j in cps.lastIndex downTo 0) {
            sb.appendCodePoint(cps[j])
        }
        return sb.toString()
    }
}
