package com.example.foliodesk.platform.android.conversion

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Typeface
import android.text.Layout
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.StaticLayout
import android.text.TextPaint
import android.text.style.MetricAffectingSpan
import com.example.R
import com.example.foliodesk.platform.android.ocr.GlyphlessUnicodeTtfBuilder
import com.tom_roush.fontbox.ttf.TrueTypeCollection
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.font.PDFont
import com.tom_roush.pdfbox.pdmodel.font.PDType0Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.pdmodel.graphics.state.RenderingMode
import java.io.Closeable
import java.io.File
import java.io.FileOutputStream
import kotlin.math.ceil
import kotlin.math.max

/**
 * Thrown whenever PDF text encoding, shaping, or content-stream emission fails so
 * errors are never silently swallowed behind a successful conversion result.
 */
class PdfTextRenderingException(
    message: String,
    cause: Throwable? = null
) : IllegalStateException(message, cause)

data class UnsupportedCharacterInfo(
    val codePoint: Int,
    val scriptName: String,
    val sample: String,
    val occurrences: Int
) {
    val hexCode: String
        get() = "U+%04X".format(codePoint)
}

data class UnicodeCoverageReport(
    val totalVisibleCodePoints: Int,
    val unsupportedCharacters: List<UnsupportedCharacterInfo>,
    val replacementCharCount: Int,
    val deviceFallbackScriptsUsed: Set<String>,
    val complexScriptsDetected: Set<String>,
    val usesComplexShaping: Boolean
) {
    val hasUnsupportedCharacters: Boolean
        get() = unsupportedCharacters.isNotEmpty() || replacementCharCount > 0

    fun formatUnsupportedErrorMessage(): String {
        if (replacementCharCount > 0 && unsupportedCharacters.isEmpty()) {
            return "Input text contains $replacementCharCount corrupted Unicode replacement character(s) (U+FFFD) and cannot be converted reliably without data loss."
        }
        val byScript = unsupportedCharacters.groupBy { it.scriptName }
        val details = byScript.entries.take(4).joinToString("; ") { (script, chars) ->
            val total = chars.sumOf { it.occurrences }
            val sampleCodes = chars.take(3).joinToString(", ") { "${it.hexCode} '${it.sample}'" }
            "$script ($total char(s): $sampleCodes)"
        }
        val extra = if (byScript.size > 4) " and ${byScript.size - 4} more script(s)" else ""
        return "Cannot convert without character loss: unsupported Unicode text detected in $details$extra. " +
            "Guaranteed offline scripts: ${SupportedScriptCatalog.guaranteedScriptSummary}."
    }
}

/**
 * Phase 3.1 Unicode TrueType font loader, explicit coverage validator, complex-script shaper,
 * and line wrapper for PDFBox.
 *
 * Dual-path rendering strategy:
 * 1. Simple LTR scripts (Latin, Greek, Cyrillic, numbers, punctuation without combining marks):
 *    Rendered directly as vector `PDType0Font` text with embedded `/ToUnicode` CMap.
 * 2. Complex scripts (Bengali, Devanagari, combining marks, Indic/Arabic fallbacks, ZWNJ/ZWJ):
 *    - Visual layer: Shaped by Android's native Minikin + HarfBuzz engine (`StaticLayout` + bundled
 *      Noto `Typeface`s) onto a 288-DPI transparent ARGB bitmap and embedded losslessly at exact
 *      baseline coordinates.
 *    - Searchable text layer: Exact original Unicode text emitted at the same coordinates using
 *      `RenderingMode.NEITHER` so search, copy/paste, and `PDFTextStripper` preserve 100% of
 *      original Unicode code points.
 *
 * Guarantees:
 * - Never silently skips or drops unsupported Unicode characters.
 * - Never swallows PDF text-writing exceptions.
 * - Safely supports both `.ttf` and `.ttc` (via `TrueTypeCollection`) device fallback fonts
 *   and explicitly reports any device-dependent fallback usage.
 */
class UnicodePdfFontBundle(
    private val context: Context,
    private val document: PDDocument,
    private val allowSystemFontFallbacks: Boolean = true
) : Closeable {

    data class FontEntry(
        val id: String,
        val pdfFont: PDFont,
        val typeface: Typeface?,
        val isDeviceFallback: Boolean,
        val fallbackScriptName: String? = null
    )

    data class TextRun(
        val entry: FontEntry,
        val text: String
    ) {
        val font: PDFont get() = entry.pdfFont
    }

    data class WrappedLine(
        val rawText: String,
        val runs: List<TextRun>,
        val bold: Boolean,
        val requiresComplexShaping: Boolean
    ) {
        val isEmpty: Boolean get() = rawText.isEmpty() || runs.isEmpty()
    }

    private val openCollections = mutableListOf<TrueTypeCollection>()
    private val glyphSupportCache = HashMap<Long, Boolean>()

    private val regularLatinEntry: FontEntry by lazy {
        loadBundledFontEntry(
            id = "noto_sans_regular",
            resId = R.font.noto_sans,
            cacheFileName = "noto_sans.ttf",
            boldFallback = false
        ) ?: throw PdfTextRenderingException("Failed to load bundled Noto Sans Regular font.")
    }

    private val boldLatinEntry: FontEntry by lazy {
        loadBundledFontEntry(
            id = "noto_sans_bold",
            resId = R.font.noto_sans_bold,
            cacheFileName = "noto_sans_bold.ttf",
            boldFallback = true
        ) ?: regularLatinEntry
    }

    private val bengaliEntry: FontEntry? by lazy {
        loadBundledFontEntry(
            id = "noto_sans_bengali",
            resId = R.font.noto_sans_bengali,
            cacheFileName = "noto_sans_bengali.ttf",
            boldFallback = false
        )
    }

    private val devanagariEntry: FontEntry? by lazy {
        loadBundledFontEntry(
            id = "noto_sans_devanagari",
            resId = R.font.noto_sans_devanagari,
            cacheFileName = "noto_sans_devanagari.ttf",
            boldFallback = false
        )
    }

    private val systemFallbackEntries: List<FontEntry> by lazy {
        if (!allowSystemFontFallbacks) return@lazy emptyList()
        loadVerifiedSystemFallbackEntries()
    }

    /**
     * Lazy glyphless Unicode font used exclusively in `RenderingMode.NEITHER` when an invisible
     * searchable layer contains shaping joiners (ZWNJ/ZWJ) or code points whose visual font
     * lacks a nominal `/ToUnicode` cmap entry.
     */
    private var invisibleJoinerCarrierFont: PDFont? = null
    private val invisibleCarrierExtraCps = linkedSetOf<Int>()

    /**
     * Inspects EVERY code point in [text] before rendering any page.
     * Identifies unsupported characters, replacement characters, complex scripts,
     * and any reliance on device-dependent system fallback fonts.
     */
    fun inspectCoverage(text: String, bold: Boolean = false): UnicodeCoverageReport {
        var totalVisible = 0
        var replacementCount = 0
        val unsupportedCounts = LinkedHashMap<Int, Int>()
        val fallbackScripts = LinkedHashSet<String>()
        val complexScripts = LinkedHashSet<String>()
        var usesShaping = false

        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charCount = Character.charCount(cp)
            i += charCount

            if (SupportedScriptCatalog.isIgnorableControlCodePoint(cp)) {
                continue
            }
            if (cp == 0xFFFD) {
                replacementCount++
                continue
            }
            if (SupportedScriptCatalog.isShapingJoiner(cp)) {
                usesShaping = true
                continue
            }

            if (!Character.isWhitespace(cp)) {
                totalVisible++
            }

            if (SupportedScriptCatalog.requiresComplexShaping(cp)) {
                usesShaping = true
                complexScripts.add(SupportedScriptCatalog.scriptDisplayName(cp))
            }

            val token = String(Character.toChars(cp))
            val resolved = selectFontForCodePoint(cp, token, bold)
            if (resolved == null) {
                unsupportedCounts[cp] = (unsupportedCounts[cp] ?: 0) + 1
            } else if (resolved.isDeviceFallback) {
                fallbackScripts.add(resolved.fallbackScriptName ?: SupportedScriptCatalog.scriptDisplayName(cp))
            }
        }

        val unsupportedList = unsupportedCounts.entries.map { (cp, count) ->
            UnsupportedCharacterInfo(
                codePoint = cp,
                scriptName = SupportedScriptCatalog.scriptDisplayName(cp),
                sample = String(Character.toChars(cp)),
                occurrences = count
            )
        }

        return UnicodeCoverageReport(
            totalVisibleCodePoints = totalVisible,
            unsupportedCharacters = unsupportedList,
            replacementCharCount = replacementCount,
            deviceFallbackScriptsUsed = fallbackScripts,
            complexScriptsDetected = complexScripts,
            usesComplexShaping = usesShaping
        )
    }

    /**
     * Segments [text] into contiguous font runs.
     * NEVER silently discards unsupported characters — throws [PdfTextRenderingException]
     * if any visible character lacks a supporting font.
     */
    fun segmentIntoRuns(text: String, bold: Boolean = false): List<TextRun> {
        if (text.isEmpty()) return emptyList()
        val runs = mutableListOf<TextRun>()
        var currentEntry: FontEntry? = null
        val sb = StringBuilder()

        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            val charCount = Character.charCount(cp)
            i += charCount

            if (cp == 0xFEFF || (cp < 0x20 && cp != 0x09) || cp == 0x7F) {
                continue
            }
            if (cp == 0xFFFD) {
                throw PdfTextRenderingException(
                    "Encountered Unicode replacement character (U+FFFD) during PDF text segmentation."
                )
            }

            val token = if (cp == 0x09) "    " else String(Character.toChars(cp))

            // Keep ZWNJ/ZWJ attached to the surrounding script run so HarfBuzz shaping receives them
            if (SupportedScriptCatalog.isShapingJoiner(cp)) {
                val target = currentEntry ?: (if (bold) boldLatinEntry else regularLatinEntry)
                if (currentEntry === target) {
                    sb.append(token)
                } else {
                    if (currentEntry != null && sb.isNotEmpty()) {
                        runs.add(TextRun(currentEntry, sb.toString()))
                        sb.setLength(0)
                    }
                    currentEntry = target
                    sb.append(token)
                }
                continue
            }

            val chosen = selectFontForCodePoint(cp, token, bold)
                ?: throw PdfTextRenderingException(
                    "Unsupported Unicode character U+%04X ('%s', %s) cannot be rendered by available fonts.".format(
                        cp,
                        token,
                        SupportedScriptCatalog.scriptDisplayName(cp)
                    )
                )

            if (currentEntry === chosen) {
                sb.append(token)
            } else {
                if (currentEntry != null && sb.isNotEmpty()) {
                    runs.add(TextRun(currentEntry, sb.toString()))
                    sb.setLength(0)
                }
                currentEntry = chosen
                sb.append(token)
            }
        }
        if (currentEntry != null && sb.isNotEmpty()) {
            runs.add(TextRun(currentEntry, sb.toString()))
        }
        return runs
    }

    fun measureTextWidth(text: String, fontSizePt: Float, bold: Boolean = false): Float {
        if (text.isEmpty()) return 0f
        val runs = segmentIntoRuns(text, bold)
        return if (SupportedScriptCatalog.requiresComplexShaping(text)) {
            measureShapedLineWidthPts(runs, fontSizePt)
        } else {
            measureVectorRunsWidth(runs, fontSizePt)
        }
    }

    fun measureLineWidth(line: WrappedLine, fontSizePt: Float): Float {
        if (line.isEmpty) return 0f
        return if (line.requiresComplexShaping) {
            measureShapedLineWidthPts(line.runs, fontSizePt)
        } else {
            measureVectorRunsWidth(line.runs, fontSizePt)
        }
    }

    private fun measureVectorRunsWidth(runs: List<TextRun>, fontSizePt: Float): Float {
        var total = 0f
        for (run in runs) {
            val w = run.font.getStringWidth(run.text) / 1000f * fontSizePt
            total += w
        }
        return total
    }

    /**
     * Wraps a single paragraph into [WrappedLine]s fitting within [maxWidthPts],
     * respecting shaped glyph widths for Bengali/Devanagari/complex scripts.
     */
    fun wrapParagraph(
        paragraph: String,
        fontSizePt: Float,
        maxWidthPts: Float,
        bold: Boolean = false
    ): List<WrappedLine> {
        val safeMaxW = maxWidthPts.coerceAtLeast(fontSizePt * 2f)
        if (paragraph.isEmpty()) {
            return listOf(WrappedLine("", emptyList(), bold, false))
        }

        val expanded = paragraph.replace("\t", "    ")
        val tokens = tokenizePreservingSpaces(expanded)
        val lines = mutableListOf<WrappedLine>()
        val currentLine = StringBuilder()

        fun flushCurrentLine() {
            val lineText = currentLine.toString().trimEnd()
            val runs = segmentIntoRuns(lineText, bold)
            val shaped = SupportedScriptCatalog.requiresComplexShaping(lineText)
            lines.add(WrappedLine(lineText, runs, bold, shaped))
            currentLine.setLength(0)
        }

        for (token in tokens) {
            if (token.isEmpty()) continue
            val isWhitespace = token.all { it == ' ' }
            if (isWhitespace && currentLine.isEmpty()) {
                if (lines.isEmpty()) {
                    currentLine.append(token)
                }
                continue
            }

            val candidate = if (currentLine.isEmpty()) token else currentLine.toString() + token
            val candidateWidth = measureTextWidth(candidate, fontSizePt, bold)
            if (candidateWidth <= safeMaxW) {
                currentLine.append(token)
            } else if (!isWhitespace) {
                if (currentLine.isNotEmpty()) {
                    flushCurrentLine()
                }
                if (measureTextWidth(token, fontSizePt, bold) <= safeMaxW) {
                    currentLine.append(token)
                } else {
                    val chunks = breakLongWord(token, fontSizePt, safeMaxW, bold)
                    for (cIdx in 0 until chunks.size - 1) {
                        val chText = chunks[cIdx]
                        lines.add(
                            WrappedLine(
                                rawText = chText,
                                runs = segmentIntoRuns(chText, bold),
                                bold = bold,
                                requiresComplexShaping = SupportedScriptCatalog.requiresComplexShaping(chText)
                            )
                        )
                    }
                    if (chunks.isNotEmpty()) {
                        currentLine.append(chunks.last())
                    }
                }
            }
        }

        if (currentLine.isNotEmpty() || lines.isEmpty()) {
            flushCurrentLine()
        }
        return lines
    }

    /**
     * Renders a [WrappedLine] into [contentStream].
     * - Simple LTR lines: pure vector `PDType0Font` text.
     * - Complex-script / combining-mark lines: Android HarfBuzz/Minikin shaped 288-DPI visual layer
     *   paired with an exact invisible (`RenderingMode.NEITHER`) Unicode text layer.
     *
     * Throws [PdfTextRenderingException] on any error — never swallows failures.
     */
    fun drawLine(
        contentStream: PDPageContentStream,
        line: WrappedLine,
        startX: Float,
        baselineY: Float,
        fontSizePt: Float,
        colorRgb: Triple<Int, Int, Int> = Triple(26, 30, 38)
    ) {
        if (line.isEmpty) return

        if (!line.requiresComplexShaping) {
            contentStream.setNonStrokingColor(colorRgb.first, colorRgb.second, colorRgb.third)
            drawVectorRuns(contentStream, line.runs, startX, baselineY, fontSizePt)
            return
        }

        // Complex-script path: HarfBuzz/Minikin visual shaping + exact invisible Unicode text layer
        drawShapedComplexLine(
            contentStream = contentStream,
            line = line,
            startX = startX,
            baselineY = baselineY,
            fontSizePt = fontSizePt,
            colorRgb = colorRgb
        )
    }

    /**
     * Direct vector text emission for simple LTR runs.
     * NEVER catches/swallows exceptions.
     */
    fun drawVectorRuns(
        contentStream: PDPageContentStream,
        runs: List<TextRun>,
        startX: Float,
        baselineY: Float,
        fontSizePt: Float
    ) {
        if (runs.isEmpty()) return
        try {
            contentStream.beginText()
            contentStream.newLineAtOffset(startX, baselineY)
            for (run in runs) {
                if (run.text.isEmpty()) continue
                contentStream.setFont(run.font, fontSizePt)
                contentStream.showText(run.text)
            }
            contentStream.endText()
        } catch (t: Throwable) {
            throw PdfTextRenderingException(
                "PDF vector text emission failed: ${t.message ?: t::class.simpleName}",
                t
            )
        }
    }

    private fun drawShapedComplexLine(
        contentStream: PDPageContentStream,
        line: WrappedLine,
        startX: Float,
        baselineY: Float,
        fontSizePt: Float,
        colorRgb: Triple<Int, Int, Int>
    ) {
        val scale = SHAPED_RENDER_DPI / 72f
        val textSizePx = fontSizePt * scale
        val spannable = buildShapedSpannable(line.runs)
        val paint = createBaseTextPaint(textSizePx, colorRgb, line.bold)

        val desiredWidthPx = ceil(Layout.getDesiredWidth(spannable, paint).toDouble()).toInt().coerceAtLeast(2)
        val layoutWidthPx = desiredWidthPx + 8
        val staticLayout = StaticLayout.Builder
            .obtain(spannable, 0, spannable.length, paint, layoutWidthPx)
            .setAlignment(Layout.Alignment.ALIGN_NORMAL)
            .setIncludePad(true)
            .setLineSpacing(0f, 1f)
            .build()

        val bitmapW = (staticLayout.width + 4).coerceIn(2, MAX_SHAPED_BITMAP_WIDTH_PX)
        val bitmapH = (staticLayout.height + 4).coerceIn(2, MAX_SHAPED_BITMAP_HEIGHT_PX)
        val lineBaselinePx = if (staticLayout.lineCount > 0) staticLayout.getLineBaseline(0).toFloat() else (bitmapH * 0.78f)

        val bitmap = Bitmap.createBitmap(bitmapW, bitmapH, Bitmap.Config.ARGB_8888)
        try {
            bitmap.eraseColor(Color.TRANSPARENT)
            val canvas = Canvas(bitmap)
            canvas.save()
            canvas.translate(2f, 2f)
            staticLayout.draw(canvas)
            canvas.restore()

            if (line.rawText.any { !it.isWhitespace() && !SupportedScriptCatalog.isShapingJoiner(it.code) }) {
                if (!hasVisibleInkPixels(bitmap)) {
                    val runInfo = line.runs.joinToString { "${it.entry.id}(tf=${it.entry.typeface != null},len=${it.text.length})" }
                    throw PdfTextRenderingException(
                        "Complex-script shaper produced zero visible ink pixels for non-blank line " +
                            "[bitmap=${bitmapW}x${bitmapH}, desiredW=$desiredWidthPx, lines=${staticLayout.lineCount}, " +
                            "baseline=$lineBaselinePx, runs=$runInfo]."
                    )
                }
            }

            val pdImage = LosslessFactory.createFromImage(document, bitmap)
            val drawW = bitmapW / scale
            val drawH = bitmapH / scale
            // Align Android's top-down baseline inside the bitmap precisely with PDF's bottom-up baselineY
            val descentFromBaselinePts = (bitmapH - (lineBaselinePx + 2f)) / scale
            val drawX = startX - (2f / scale)
            val drawY = baselineY - descentFromBaselinePts

            contentStream.drawImage(pdImage, drawX, drawY, drawW, drawH)
        } catch (t: Throwable) {
            if (t is PdfTextRenderingException) throw t
            throw PdfTextRenderingException(
                "Complex-script visual shaping failed: ${t.message ?: t::class.simpleName}",
                t
            )
        } finally {
            if (!bitmap.isRecycled) {
                bitmap.recycle()
            }
        }

        // Pair with an exact, lossless invisible Unicode text layer for search, copy, and PDFTextStripper
        drawInvisibleUnicodeLayer(contentStream, line.runs, startX, baselineY, fontSizePt)
    }

    private fun drawInvisibleUnicodeLayer(
        contentStream: PDPageContentStream,
        runs: List<TextRun>,
        startX: Float,
        baselineY: Float,
        fontSizePt: Float
    ) {
        if (runs.isEmpty()) return
        try {
            contentStream.beginText()
            contentStream.setRenderingMode(RenderingMode.NEITHER)
            contentStream.newLineAtOffset(startX, baselineY)

            for (run in runs) {
                if (run.text.isEmpty()) continue
                var i = 0
                val normalBuf = StringBuilder()

                fun flushNormal() {
                    if (normalBuf.isNotEmpty()) {
                        contentStream.setFont(run.font, fontSizePt)
                        contentStream.showText(normalBuf.toString())
                        normalBuf.setLength(0)
                    }
                }

                while (i < run.text.length) {
                    val cp = run.text.codePointAt(i)
                    val charCount = Character.charCount(cp)
                    val ch = run.text.substring(i, i + charCount)
                    i += charCount

                    if (supportsCodePoint(run.font, cp, ch)) {
                        normalBuf.append(ch)
                    } else {
                        flushNormal()
                        val carrier = ensureInvisibleCarrierFont(cp)
                        contentStream.setFont(carrier, fontSizePt)
                        contentStream.showText(ch)
                    }
                }
                flushNormal()
            }

            contentStream.setRenderingMode(RenderingMode.FILL)
            contentStream.endText()
        } catch (t: Throwable) {
            throw PdfTextRenderingException(
                "Invisible searchable Unicode layer emission failed: ${t.message ?: t::class.simpleName}",
                t
            )
        }
    }

    private fun ensureInvisibleCarrierFont(requiredCodePoint: Int): PDFont {
        val current = invisibleJoinerCarrierFont
        if (current != null && supportsCodePoint(current, requiredCodePoint, String(Character.toChars(requiredCodePoint)))) {
            return current
        }
        invisibleCarrierExtraCps.add(requiredCodePoint)
        val ttfBytes = GlyphlessUnicodeTtfBuilder.buildForExtraCodePoints(
            extraCodePoints = invisibleCarrierExtraCps,
            fontNameSuffix = "Inv${invisibleCarrierExtraCps.size}"
        )
        val loaded = runCatching {
            ttfBytes.inputStream().use { PDType0Font.load(document, it, true) }
        }.recoverCatching {
            ttfBytes.inputStream().use { PDType0Font.load(document, it, false) }
        }.getOrElse { ex ->
            throw PdfTextRenderingException(
                "Failed to build invisible Unicode /ToUnicode carrier font for U+%04X".format(requiredCodePoint),
                ex
            )
        }
        invisibleJoinerCarrierFont = loaded
        return loaded
    }

    private fun measureShapedLineWidthPts(runs: List<TextRun>, fontSizePt: Float): Float {
        val scale = SHAPED_RENDER_DPI / 72f
        val spannable = buildShapedSpannable(runs)
        if (spannable.isEmpty()) return 0f
        val paint = createBaseTextPaint(fontSizePt * scale, Triple(26, 30, 38), bold = false)
        val widthPx = Layout.getDesiredWidth(spannable, paint)
        return widthPx / scale
    }

    private fun buildShapedSpannable(runs: List<TextRun>): SpannableStringBuilder {
        val ssb = SpannableStringBuilder()
        for (run in runs) {
            if (run.text.isEmpty()) continue
            val start = ssb.length
            ssb.append(run.text)
            val end = ssb.length
            run.entry.typeface?.let { tf ->
                ssb.setSpan(CustomTypefaceSpan(tf), start, end, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
            }
        }
        return ssb
    }

    private fun createBaseTextPaint(
        textSizePx: Float,
        colorRgb: Triple<Int, Int, Int>,
        bold: Boolean
    ): TextPaint {
        return TextPaint(Paint.ANTI_ALIAS_FLAG or Paint.SUBPIXEL_TEXT_FLAG).apply {
            textSize = textSizePx
            color = Color.rgb(colorRgb.first, colorRgb.second, colorRgb.third)
            typeface = (if (bold) boldLatinEntry.typeface else regularLatinEntry.typeface)
                ?: if (bold) Typeface.DEFAULT_BOLD else Typeface.DEFAULT
        }
    }

    private fun hasVisibleInkPixels(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w)
        val rowStep = max(1, h / 64)
        var y = 0
        while (y < h) {
            bitmap.getPixels(pixels, 0, w, 0, y, w, 1)
            for (px in pixels) {
                if ((px ushr 24) > 8) return true
            }
            y += rowStep
        }
        return false
    }

    private fun breakLongWord(
        word: String,
        fontSizePt: Float,
        maxWidthPts: Float,
        bold: Boolean
    ): List<String> {
        val result = mutableListOf<String>()
        val chunk = StringBuilder()
        var i = 0
        while (i < word.length) {
            val cp = word.codePointAt(i)
            val charCount = Character.charCount(cp)
            val ch = word.substring(i, i + charCount)
            i += charCount

            val next = chunk.toString() + ch
            if (chunk.isNotEmpty() && measureTextWidth(next, fontSizePt, bold) > maxWidthPts) {
                result.add(chunk.toString())
                chunk.setLength(0)
            }
            chunk.append(ch)
        }
        if (chunk.isNotEmpty()) {
            result.add(chunk.toString())
        }
        return result
    }

    private fun tokenizePreservingSpaces(text: String): List<String> {
        val tokens = mutableListOf<String>()
        var i = 0
        while (i < text.length) {
            val isSpace = text[i] == ' '
            val start = i
            while (i < text.length && (text[i] == ' ') == isSpace) {
                i++
            }
            tokens.add(text.substring(start, i))
        }
        return tokens
    }

    private fun selectFontForCodePoint(cp: Int, token: String, bold: Boolean): FontEntry? {
        val primaryLatin = if (bold) boldLatinEntry else regularLatinEntry

        // Script-directed priority for bundled Indic fonts
        if (cp in 0x0980..0x09FF) {
            bengaliEntry?.let { if (supportsCodePoint(it.pdfFont, cp, token)) return it }
        }
        if (cp in 0x0900..0x097F) {
            devanagariEntry?.let { if (supportsCodePoint(it.pdfFont, cp, token)) return it }
        }

        if (supportsCodePoint(primaryLatin.pdfFont, cp, token)) return primaryLatin
        if (bold && supportsCodePoint(regularLatinEntry.pdfFont, cp, token)) return regularLatinEntry
        bengaliEntry?.let { if (supportsCodePoint(it.pdfFont, cp, token)) return it }
        devanagariEntry?.let { if (supportsCodePoint(it.pdfFont, cp, token)) return it }

        for (fallback in systemFallbackEntries) {
            if (supportsCodePoint(fallback.pdfFont, cp, token)) return fallback
        }
        return null
    }

    private fun supportsCodePoint(font: PDFont, cp: Int, token: String): Boolean {
        val key = (System.identityHashCode(font).toLong() shl 32) xor (cp.toLong() and 0xFFFFFFFFL)
        glyphSupportCache[key]?.let { return it }

        val supported = runCatching {
            val encoded = font.encode(token)
            if (font is PDType0Font &&
                encoded.size == 2 &&
                encoded[0].toInt() == 0 &&
                encoded[1].toInt() == 0 &&
                cp != 0x20 && cp != 0x09 && cp != 0x0A && cp != 0x0D
            ) {
                false
            } else {
                encoded.isNotEmpty()
            }
        }.getOrDefault(false)

        glyphSupportCache[key] = supported
        return supported
    }

    private fun loadBundledFontEntry(
        id: String,
        resId: Int,
        cacheFileName: String,
        boldFallback: Boolean
    ): FontEntry? {
        val pdfFont = runCatching {
            context.resources.openRawResource(resId).use { input ->
                PDType0Font.load(document, input, true)
            }
        }.recoverCatching {
            context.resources.openRawResource(resId).use { input ->
                PDType0Font.load(document, input, false)
            }
        }.getOrNull() ?: return null

        val cachedFile = materializeBundledFontFile(resId, cacheFileName)
        val typeface = cachedFile?.let { file ->
            runCatching { Typeface.createFromFile(file) }.getOrNull()
        } ?: if (boldFallback) Typeface.DEFAULT_BOLD else Typeface.DEFAULT

        return FontEntry(
            id = id,
            pdfFont = pdfFont,
            typeface = typeface,
            isDeviceFallback = false
        )
    }

    private fun materializeBundledFontFile(resId: Int, fileName: String): File? {
        return runCatching {
            val dir = File(context.cacheDir, "foliodesk_bundled_fonts").apply { mkdirs() }
            val target = File(dir, fileName)
            val bytes = context.resources.openRawResource(resId).use { it.readBytes() }
            if (!target.exists() || target.length() != bytes.size.toLong()) {
                val tmp = File(dir, "$fileName.tmp.${System.nanoTime()}")
                FileOutputStream(tmp).use { it.write(bytes) }
                if (!tmp.renameTo(target)) {
                    FileOutputStream(target).use { it.write(bytes) }
                    tmp.delete()
                }
            }
            target
        }.getOrNull()
    }

    /**
     * Safely loads verified system fallback fonts, supporting both standalone `.ttf` files
     * AND `.ttc` TrueType Collections via PDFBox/FontBox's [TrueTypeCollection].
     */
    private fun loadVerifiedSystemFallbackEntries(): List<FontEntry> {
        val entries = mutableListOf<FontEntry>()
        for ((candidate, file) in SupportedScriptCatalog.existingFallbackFiles()) {
            val lower = file.name.lowercase()
            if (lower.endsWith(".ttf")) {
                val pdfFont = runCatching { PDType0Font.load(document, file) }.getOrNull()
                if (pdfFont != null) {
                    val tf = runCatching { Typeface.createFromFile(file) }.getOrNull()
                    entries.add(
                        FontEntry(
                            id = "sys_${candidate.scriptName.lowercase()}_${file.name}",
                            pdfFont = pdfFont,
                            typeface = tf,
                            isDeviceFallback = true,
                            fallbackScriptName = candidate.scriptName
                        )
                    )
                }
            } else if (lower.endsWith(".ttc")) {
                // Properly open TrueTypeCollection (.ttc) and load compatible sub-fonts via FontBox
                runCatching {
                    val collection = TrueTypeCollection(file)
                    openCollections.add(collection)
                    var subIdx = 0
                    collection.processAllFonts { ttf ->
                        if (subIdx < 2) {
                            val loaded = runCatching {
                                PDType0Font.load(document, ttf, true)
                            }.getOrNull()
                            if (loaded != null) {
                                val tf = runCatching { Typeface.createFromFile(file) }.getOrNull()
                                entries.add(
                                    FontEntry(
                                        id = "sys_ttc_${candidate.scriptName.lowercase()}_${file.name}_$subIdx",
                                        pdfFont = loaded,
                                        typeface = tf,
                                        isDeviceFallback = true,
                                        fallbackScriptName = candidate.scriptName
                                    )
                                )
                                subIdx++
                            }
                        }
                    }
                }
            }
        }
        return entries
    }

    override fun close() {
        openCollections.forEach { col ->
            runCatching { col.close() }
        }
        openCollections.clear()
    }

    private class CustomTypefaceSpan(
        private val customTypeface: Typeface
    ) : MetricAffectingSpan() {
        override fun updateDrawState(tp: TextPaint) {
            tp.typeface = customTypeface
        }

        override fun updateMeasureState(tp: TextPaint) {
            tp.typeface = customTypeface
        }
    }

    companion object {
        private const val SHAPED_RENDER_DPI = 288f
        private const val MAX_SHAPED_BITMAP_WIDTH_PX = 4096
        private const val MAX_SHAPED_BITMAP_HEIGHT_PX = 512
    }
}
