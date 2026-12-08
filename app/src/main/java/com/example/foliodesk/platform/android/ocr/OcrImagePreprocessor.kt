package com.example.foliodesk.platform.android.ocr

import android.graphics.Bitmap
import android.graphics.Matrix
import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Bounded, contrast-driven preprocessing variants used by [TesseractAndroidOcrEngine]
 * to recover coloured, low-contrast, small, tinted-background, and light-on-dark printed text
 * without modifying the original PDF visual content.
 */
enum class OcrPreprocessVariant {
    ORIGINAL,
    CONTRAST_GRAYSCALE,
    COLOR_CHANNEL_RED,
    COLOR_CHANNEL_GREEN,
    COLOR_CHANNEL_BLUE,
    CHROMA_BACKGROUND_DISTANCE,
    INVERTED_LIGHT_ON_DARK,
    ADAPTIVE_THRESHOLD
}

/**
 * Measured colour & contrast characteristics of a page or region bitmap.
 * Computed in a single bounded row-scan pass without cloning the bitmap.
 */
data class OcrColorContrastProfile(
    val widthPx: Int,
    val heightPx: Int,
    val backgroundR: Int,
    val backgroundG: Int,
    val backgroundB: Int,
    val backgroundLuminance: Int,
    val luminanceSpan: Int,
    val redChannelSpan: Int,
    val greenChannelSpan: Int,
    val blueChannelSpan: Int,
    val maxChromaDistance: Int,
    val coloredInkPixelRatio: Float,
    val redDominantContrastRatio: Float,
    val greenDominantContrastRatio: Float,
    val blueDominantContrastRatio: Float,
    val darkPixelRatio: Float,
    val lightInkOnDarkRatio: Float,
    val isDarkBackground: Boolean,
    val hasDarkPanelSubregion: Boolean,
    val hasTintedBackground: Boolean,
    val isSmallOrTightRegion: Boolean
) {
    /** True when coloured ink (blue hyperlinks, purple headings, cyan labels, etc.) is present. */
    val hasSignificantColoredInk: Boolean
        get() = coloredInkPixelRatio >= 0.0025f ||
            (maxChromaDistance >= 55 && (redDominantContrastRatio >= 0.0015f || greenDominantContrastRatio >= 0.0015f || blueDominantContrastRatio >= 0.0015f))

    /** True when enhanced colour/contrast passes are warranted even if the original pass returned some words. */
    val warrantsProactiveColorRecovery: Boolean
        get() = hasSignificantColoredInk ||
            isDarkBackground ||
            hasDarkPanelSubregion ||
            hasTintedBackground ||
            luminanceSpan < 145
}

/**
 * Holds a prepared recognition bitmap along with ownership and transform metadata so callers can
 * recycle deterministically in `finally` and map coordinates cleanly back to original image space.
 */
data class PreparedOcrBitmap(
    val variant: OcrPreprocessVariant,
    val bitmap: Bitmap,
    val ownsBitmap: Boolean,
    val scaleFactor: Float = 1f,
    val appliedClockwiseRotationDegrees: Int = 0
) {
    fun recycleIfOwned() {
        if (ownsBitmap && !bitmap.isRecycled) {
            bitmap.recycle()
        }
    }
}

/**
 * Memory-bounded, deterministic colour-aware OCR image preprocessor.
 *
 * Key design properties:
 * - Never alters or mutates the source bitmap or PDF visual appearance.
 * - Uses single-row scan buffers (`IntArray(width)`) for analysis and pixel transforms.
 * - Recovers blue/cyan text (Red channel + chroma distance), purple/magenta text (Green channel
 *   + chroma distance), light-blue/white text on dark panels (polarity inversion), and small
 *   low-contrast tinted-box text (contrast stretch + bounded upscaling + local adaptive thresholding).
 * - Strictly bounds output dimensions (`<= MAX_PREPROCESS_DIM_PX`) and variant count (`<= 3` extra passes).
 */
object OcrImagePreprocessor {

    const val MAX_PREPROCESS_DIM_PX = 2200
    const val DEFAULT_MAX_EXTRA_VARIANTS = 3

    /**
     * Analyzes RGB channel contrast, background colour, coloured-ink prevalence, and dark-panel
     * presence in a single strided row pass.
     */
    fun analyzeColorProfile(bitmap: Bitmap): OcrColorContrastProfile {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0 || bitmap.isRecycled) {
            return OcrColorContrastProfile(
                widthPx = 0,
                heightPx = 0,
                backgroundR = 255,
                backgroundG = 255,
                backgroundB = 255,
                backgroundLuminance = 255,
                luminanceSpan = 0,
                redChannelSpan = 0,
                greenChannelSpan = 0,
                blueChannelSpan = 0,
                maxChromaDistance = 0,
                coloredInkPixelRatio = 0f,
                redDominantContrastRatio = 0f,
                greenDominantContrastRatio = 0f,
                blueDominantContrastRatio = 0f,
                darkPixelRatio = 0f,
                lightInkOnDarkRatio = 0f,
                isDarkBackground = false,
                hasDarkPanelSubregion = false,
                hasTintedBackground = false,
                isSmallOrTightRegion = true
            )
        }

        val step = max(1, max(w, h) / 260)
        val rowBuf = IntArray(w)

        // Pass A: Estimate outer-margin median R, G, B background
        val histR = IntArray(256)
        val histG = IntArray(256)
        val histB = IntArray(256)
        var marginSamples = 0
        val marginX = max(2, (w * 0.05f).roundToInt())
        val marginY = max(2, (h * 0.05f).roundToInt())

        var y = 0
        while (y < h) {
            val onYMargin = y < marginY || y >= h - marginY
            bitmap.getPixels(rowBuf, 0, w, 0, y, w, 1)
            var x = 0
            while (x < w) {
                val onXMargin = x < marginX || x >= w - marginX
                if (onYMargin || onXMargin) {
                    val p = rowBuf[x]
                    histR[(p shr 16) and 0xFF]++
                    histG[(p shr 8) and 0xFF]++
                    histB[p and 0xFF]++
                    marginSamples++
                }
                x += step
            }
            y += step
        }

        val bgR = medianFromHistogram(histR, marginSamples, 255)
        val bgG = medianFromHistogram(histG, marginSamples, 255)
        val bgB = medianFromHistogram(histB, marginSamples, 255)
        val bgLum = (bgR * 299 + bgG * 587 + bgB * 114) / 1000

        // Pass B: Measure per-channel ranges, coloured ink prevalence, and dark-panel subregions
        var minLum = 255
        var maxLum = 0
        var minR = 255
        var maxR = 0
        var minG = 255
        var maxG = 0
        var minB = 255
        var maxB = 0
        var maxChromaDist = 0

        var totalSamples = 0
        var coloredInkSamples = 0
        var redDominantSamples = 0
        var greenDominantSamples = 0
        var blueDominantSamples = 0
        var darkPixels = 0
        var lightOnDarkTransitions = 0

        // Track horizontal bands (8 bands) to detect dark header/footer panels containing light text
        val bandCount = 8
        val bandTotal = IntArray(bandCount)
        val bandDark = IntArray(bandCount)
        val bandBrightInDarkBand = IntArray(bandCount)

        y = 0
        while (y < h) {
            bitmap.getPixels(rowBuf, 0, w, 0, y, w, 1)
            val bandIdx = ((y.toLong() * bandCount) / h).toInt().coerceIn(0, bandCount - 1)
            var prevWasDark = false
            var prevWasLight = false

            var x = 0
            while (x < w) {
                val p = rowBuf[x]
                val r = (p shr 16) and 0xFF
                val g = (p shr 8) and 0xFF
                val b = p and 0xFF
                val lum = (r * 299 + g * 587 + b * 114) / 1000

                if (lum < minLum) minLum = lum
                if (lum > maxLum) maxLum = lum
                if (r < minR) minR = r
                if (r > maxR) maxR = r
                if (g < minG) minG = g
                if (g > maxG) maxG = g
                if (b < minB) minB = b
                if (b > maxB) maxB = b

                val dR = abs(r - bgR)
                val dG = abs(g - bgG)
                val dB = abs(b - bgB)
                val chromaDist = sqrt((dR * dR + dG * dG + dB * dB).toDouble()).roundToInt()
                if (chromaDist > maxChromaDist) maxChromaDist = chromaDist

                val saturation = max(r, max(g, b)) - min(r, min(g, b))
                if (saturation >= 24 && chromaDist >= 32) {
                    coloredInkSamples++
                    // Blue/cyan text suppresses Red most strongly relative to light background
                    if (dR >= dG + 12 && dR >= dB + 12) {
                        redDominantSamples++
                    } else if (dG >= dR + 10 && dG >= dB + 10) {
                        // Purple/magenta/pink suppresses Green most strongly
                        greenDominantSamples++
                    } else if (dB >= dR + 12 && dB >= dG + 12) {
                        // Amber/yellow/orange suppresses Blue most strongly
                        blueDominantSamples++
                    }
                }

                bandTotal[bandIdx]++
                val isDarkPx = lum < 92
                val isBrightPx = lum > 135 || max(r, max(g, b)) > 165
                if (isDarkPx) {
                    darkPixels++
                    bandDark[bandIdx]++
                    if (prevWasLight) lightOnDarkTransitions++
                } else if (isBrightPx) {
                    bandBrightInDarkBand[bandIdx]++
                    if (prevWasDark) lightOnDarkTransitions++
                }

                prevWasDark = isDarkPx
                prevWasLight = isBrightPx
                totalSamples++
                x += step
            }
            y += step
        }

        val denom = max(1, totalSamples).toFloat()
        val darkRatio = darkPixels.toFloat() / denom
        val isDarkBg = bgLum < 110

        var hasDarkPanel = false
        for (b in 0 until bandCount) {
            if (bandTotal[b] < 10) continue
            val bDarkRatio = bandDark[b].toFloat() / bandTotal[b].toFloat()
            val bBrightRatio = bandBrightInDarkBand[b].toFloat() / bandTotal[b].toFloat()
            if (bDarkRatio >= 0.35f && bBrightRatio >= 0.015f) {
                hasDarkPanel = true
                break
            }
        }
        if (!hasDarkPanel && darkRatio >= 0.06f && lightOnDarkTransitions >= 8) {
            hasDarkPanel = true
        }

        val bgSat = max(bgR, max(bgG, bgB)) - min(bgR, min(bgG, bgB))
        val hasTintedBg = !isDarkBg && (bgLum < 236 || bgSat >= 14)

        return OcrColorContrastProfile(
            widthPx = w,
            heightPx = h,
            backgroundR = bgR,
            backgroundG = bgG,
            backgroundB = bgB,
            backgroundLuminance = bgLum,
            luminanceSpan = max(0, maxLum - minLum),
            redChannelSpan = max(0, maxR - minR),
            greenChannelSpan = max(0, maxG - minG),
            blueChannelSpan = max(0, maxB - minB),
            maxChromaDistance = maxChromaDist,
            coloredInkPixelRatio = coloredInkSamples.toFloat() / denom,
            redDominantContrastRatio = redDominantSamples.toFloat() / denom,
            greenDominantContrastRatio = greenDominantSamples.toFloat() / denom,
            blueDominantContrastRatio = blueDominantSamples.toFloat() / denom,
            darkPixelRatio = darkRatio,
            lightInkOnDarkRatio = lightOnDarkTransitions.toFloat() / denom,
            isDarkBackground = isDarkBg,
            hasDarkPanelSubregion = hasDarkPanel,
            hasTintedBackground = hasTintedBg,
            isSmallOrTightRegion = min(w, h) < 200 || h < 130
        )
    }

    /**
     * Selects a bounded list of *additional* preprocessing variants (excluding [OcrPreprocessVariant.ORIGINAL])
     * justified by the measured [profile]. Never blindly runs every transform.
     *
     * @param originalYieldedLowOrZero true when the initial ORIGINAL pass returned 0 words or low confidence
     */
    fun selectEnhancementVariants(
        profile: OcrColorContrastProfile,
        originalYieldedLowOrZero: Boolean = false,
        maxAdditionalVariants: Int = DEFAULT_MAX_EXTRA_VARIANTS
    ): List<OcrPreprocessVariant> {
        val cap = maxAdditionalVariants.coerceIn(0, 4)
        if (cap == 0 || profile.widthPx <= 0 || profile.heightPx <= 0) return emptyList()

        val selected = LinkedHashSet<OcrPreprocessVariant>()

        // 1. Light text on dark background or dark header panel (e.g. browser chrome / dark banner)
        if (profile.isDarkBackground || profile.hasDarkPanelSubregion) {
            selected.add(OcrPreprocessVariant.INVERTED_LIGHT_ON_DARK)
        }

        // 2. Coloured printed text (blue links, purple headings, cyan labels, tinted backgrounds):
        //    CHROMA_BACKGROUND_DISTANCE converts ANY coloured or dark text on a pale/grey background
        //    into crisp dark-on-white in a single pass.
        if (profile.hasSignificantColoredInk) {
            selected.add(OcrPreprocessVariant.CHROMA_BACKGROUND_DISTANCE)
            // Also pick the single strongest colour channel when a specific hue dominates
            val redScore = profile.redDominantContrastRatio +
                if (profile.redChannelSpan >= profile.luminanceSpan + 10) 0.01f else 0f
            val greenScore = profile.greenDominantContrastRatio +
                if (profile.greenChannelSpan >= profile.luminanceSpan + 10) 0.01f else 0f
            val blueScore = profile.blueDominantContrastRatio +
                if (profile.blueChannelSpan >= profile.luminanceSpan + 10) 0.01f else 0f

            when {
                redScore >= greenScore && redScore >= blueScore && redScore >= 0.0015f -> {
                    selected.add(OcrPreprocessVariant.COLOR_CHANNEL_RED)
                }
                greenScore >= redScore && greenScore >= blueScore && greenScore >= 0.0015f -> {
                    selected.add(OcrPreprocessVariant.COLOR_CHANNEL_GREEN)
                }
                blueScore >= 0.0015f -> {
                    selected.add(OcrPreprocessVariant.COLOR_CHANNEL_BLUE)
                }
            }
        }

        // 3. Tinted background, low luminance contrast, small tight crops, or weak original pass
        if (selected.size < cap && (profile.hasTintedBackground || profile.luminanceSpan < 145 || originalYieldedLowOrZero)) {
            if (profile.hasTintedBackground || profile.luminanceSpan < 130) {
                selected.add(OcrPreprocessVariant.ADAPTIVE_THRESHOLD)
            }
            if (selected.size < cap) {
                selected.add(OcrPreprocessVariant.CONTRAST_GRAYSCALE)
            }
        }

        // 4. If original yielded 0 words and we still have headroom, ensure at least contrast grayscale + adaptive
        if (originalYieldedLowOrZero && selected.isEmpty()) {
            selected.add(OcrPreprocessVariant.CONTRAST_GRAYSCALE)
            if (cap >= 2) {
                selected.add(OcrPreprocessVariant.ADAPTIVE_THRESHOLD)
            }
        }

        return selected.take(cap)
    }

    /**
     * Renders a single requested [variant] from [source] without mutating [source].
     * Small tight text crops can be moderately upscaled (bounded to [MAX_PREPROCESS_DIM_PX]) so
     * Tesseract's LSTM recognizer receives legible glyph heights.
     */
    fun renderVariant(
        source: Bitmap,
        variant: OcrPreprocessVariant,
        profile: OcrColorContrastProfile? = null,
        upscaleSmallText: Boolean = true
    ): PreparedOcrBitmap {
        val w = source.width
        val h = source.height
        if (w <= 0 || h <= 0 || source.isRecycled) {
            return PreparedOcrBitmap(variant = variant, bitmap = source, ownsBitmap = false, scaleFactor = 1f)
        }

        val scale = computeBoundedUpscaleFactor(w, h, upscaleSmallText)
        val workingSource: Bitmap
        val ownsWorking: Boolean
        if (scale > 1.01f) {
            val targetW = (w * scale).roundToInt().coerceIn(w, MAX_PREPROCESS_DIM_PX)
            val targetH = (h * scale).roundToInt().coerceIn(h, MAX_PREPROCESS_DIM_PX)
            workingSource = Bitmap.createScaledBitmap(source, targetW, targetH, true)
            ownsWorking = true
        } else {
            workingSource = source
            ownsWorking = false
        }

        if (variant == OcrPreprocessVariant.ORIGINAL) {
            return PreparedOcrBitmap(
                variant = variant,
                bitmap = workingSource,
                ownsBitmap = ownsWorking,
                scaleFactor = scale
            )
        }

        return try {
            val effectiveProfile = profile ?: analyzeColorProfile(source)
            val transformed = when (variant) {
                OcrPreprocessVariant.ORIGINAL -> workingSource
                OcrPreprocessVariant.CONTRAST_GRAYSCALE -> buildContrastStretchedChannel(workingSource, ChannelMode.LUMINANCE, invert = false)
                OcrPreprocessVariant.COLOR_CHANNEL_RED -> buildContrastStretchedChannel(workingSource, ChannelMode.RED, invert = false)
                OcrPreprocessVariant.COLOR_CHANNEL_GREEN -> buildContrastStretchedChannel(workingSource, ChannelMode.GREEN, invert = false)
                OcrPreprocessVariant.COLOR_CHANNEL_BLUE -> buildContrastStretchedChannel(workingSource, ChannelMode.BLUE, invert = false)
                OcrPreprocessVariant.CHROMA_BACKGROUND_DISTANCE -> buildChromaDistanceBitmap(
                    workingSource,
                    effectiveProfile.backgroundR,
                    effectiveProfile.backgroundG,
                    effectiveProfile.backgroundB
                )
                OcrPreprocessVariant.INVERTED_LIGHT_ON_DARK -> buildInvertedLightOnDarkBitmap(workingSource)
                OcrPreprocessVariant.ADAPTIVE_THRESHOLD -> buildAdaptiveThresholdBitmap(workingSource)
            }
            PreparedOcrBitmap(
                variant = variant,
                bitmap = transformed,
                ownsBitmap = true,
                scaleFactor = scale
            )
        } finally {
            if (ownsWorking && !workingSource.isRecycled) {
                workingSource.recycle()
            }
        }
    }

    /**
     * Rotates [source] clockwise by a multiple of 90° (`0`, `90`, `180`, `270`) strictly for OCR
     * recognition without mutating the source bitmap or underlying PDF page.
     */
    fun rotateBitmapClockwise(source: Bitmap, clockwiseDegrees: Int): PreparedOcrBitmap {
        val norm = ((clockwiseDegrees % 360) + 360) % 360
        if (norm == 0 || source.isRecycled) {
            return PreparedOcrBitmap(
                variant = OcrPreprocessVariant.ORIGINAL,
                bitmap = source,
                ownsBitmap = false,
                appliedClockwiseRotationDegrees = 0
            )
        }
        val outW = if (norm == 90 || norm == 270) source.height else source.width
        val outH = if (norm == 90 || norm == 270) source.width else source.height
        val rotated = Bitmap.createBitmap(outW.coerceAtLeast(1), outH.coerceAtLeast(1), Bitmap.Config.ARGB_8888)
        val matrix = Matrix().apply {
            postTranslate(-source.width * 0.5f, -source.height * 0.5f)
            postRotate(norm.toFloat())
            postTranslate(outW * 0.5f, outH * 0.5f)
        }
        val canvas = android.graphics.Canvas(rotated)
        canvas.drawColor(android.graphics.Color.WHITE)
        canvas.drawBitmap(source, matrix, android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG))
        return PreparedOcrBitmap(
            variant = OcrPreprocessVariant.ORIGINAL,
            bitmap = rotated,
            ownsBitmap = true,
            appliedClockwiseRotationDegrees = norm
        )
    }

    /**
     * Maps a normalized `[0..1]` word bounding box from a preprocessed (possibly upscaled) variant
     * back to the original image's normalized `[0..1]` space. Because scaling is uniform across the
     * image canvas and [OcrBoundingBox.fromPixelRect] divides by the variant's pixel dimensions,
     * the normalized coordinates preserve alignment cleanly.
     */
    fun remapNormalizedBoxFromVariant(
        box: OcrBoundingBox,
        appliedClockwiseRotationDegrees: Int = 0
    ): OcrBoundingBox {
        if (appliedClockwiseRotationDegrees == 0) return box.clamped()
        return com.example.foliodesk.core.shared.ocr.OcrAutoDetectionPipeline
            .remapBoundingBoxFromRotatedImage(box, appliedClockwiseRotationDegrees)
    }

    private fun computeBoundedUpscaleFactor(w: Int, h: Int, upscaleSmallText: Boolean): Float {
        if (!upscaleSmallText) return 1f
        val minSide = min(w, h)
        val maxSide = max(w, h)
        if (maxSide >= MAX_PREPROCESS_DIM_PX) return 1f
        val desired = when {
            minSide < 90 -> 2.0f
            minSide < 180 -> 1.5f
            else -> 1.0f
        }
        val maxAllowed = MAX_PREPROCESS_DIM_PX.toFloat() / maxSide.toFloat()
        return min(desired, maxAllowed).coerceAtLeast(1f)
    }

    private enum class ChannelMode { LUMINANCE, RED, GREEN, BLUE }

    private fun buildContrastStretchedChannel(
        source: Bitmap,
        mode: ChannelMode,
        invert: Boolean
    ): Bitmap {
        val w = source.width
        val h = source.height
        val row = IntArray(w)
        val hist = IntArray(256)
        var count = 0
        val step = max(1, max(w, h) / 240)

        var y = 0
        while (y < h) {
            source.getPixels(row, 0, w, 0, y, w, 1)
            var x = 0
            while (x < w) {
                val v = extractChannel(row[x], mode)
                hist[v]++
                count++
                x += step
            }
            y += step
        }

        // Percentile-clipped stretch (1%..99%) so isolated dust pixels don't flatten contrast
        val lowCut = percentileFromHistogram(hist, count, 0.01f, 0)
        val highCut = percentileFromHistogram(hist, count, 0.99f, 255)
        val span = max(16, highCut - lowCut)

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        for (ry in 0 until h) {
            source.getPixels(row, 0, w, 0, ry, w, 1)
            for (rx in 0 until w) {
                val raw = extractChannel(row[rx], mode)
                var stretched = (((raw - lowCut) * 255) / span).coerceIn(0, 255)
                if (invert) stretched = 255 - stretched
                // Mild S-curve boost around midtones to crisp anti-aliased strokes
                stretched = applyTextContrastCurve(stretched)
                row[rx] = (0xFF shl 24) or (stretched shl 16) or (stretched shl 8) or stretched
            }
            out.setPixels(row, 0, w, 0, ry, w, 1)
        }
        return out
    }

    /**
     * Converts pixel distance from the page's outer-margin RGB background `(bgR, bgG, bgB)`
     * into high-contrast black-on-white grayscale.
     * Any ink — dark black, royal blue, cyan, purple, magenta, green, or red — that differs
     * chromatically from the background becomes dark strokes on a clean white background.
     */
    private fun buildChromaDistanceBitmap(
        source: Bitmap,
        bgR: Int,
        bgG: Int,
        bgB: Int
    ): Bitmap {
        val w = source.width
        val h = source.height
        val row = IntArray(w)
        val distHist = IntArray(256)
        var samples = 0
        val step = max(1, max(w, h) / 240)

        var y = 0
        while (y < h) {
            source.getPixels(row, 0, w, 0, y, w, 1)
            var x = 0
            while (x < w) {
                val d = pixelColorDistance(row[x], bgR, bgG, bgB)
                distHist[d]++
                samples++
                x += step
            }
            y += step
        }

        val bgFloor = percentileFromHistogram(distHist, samples, 0.50f, 0).coerceAtMost(24)
        val inkCeil = percentileFromHistogram(distHist, samples, 0.992f, 160).coerceAtLeast(bgFloor + 36)
        val span = max(28, inkCeil - bgFloor)

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        for (ry in 0 until h) {
            source.getPixels(row, 0, w, 0, ry, w, 1)
            for (rx in 0 until w) {
                val dist = pixelColorDistance(row[rx], bgR, bgG, bgB)
                val inkStrength = (((dist - bgFloor) * 255) / span).coerceIn(0, 255)
                val gray = applyTextContrastCurve(255 - inkStrength)
                row[rx] = (0xFF shl 24) or (gray shl 16) or (gray shl 8) or gray
            }
            out.setPixels(row, 0, w, 0, ry, w, 1)
        }
        return out
    }

    /**
     * Polarity-inverted brightness+chroma pass specifically targeting light/cyan/white text on dark
     * browser headers, dark cards, or dark-mode panels.
     * Uses `max(R, G, B)` instead of pure luminance so saturated light-blue (`#58A6FF`) on dark navy
     * (`#1A1E26`) becomes strong black text on white!
     */
    private fun buildInvertedLightOnDarkBitmap(source: Bitmap): Bitmap {
        val w = source.width
        val h = source.height
        val row = IntArray(w)
        val hist = IntArray(256)
        var samples = 0
        val step = max(1, max(w, h) / 240)

        var y = 0
        while (y < h) {
            source.getPixels(row, 0, w, 0, y, w, 1)
            var x = 0
            while (x < w) {
                val p = row[x]
                val v = max((p shr 16) and 0xFF, max((p shr 8) and 0xFF, p and 0xFF))
                hist[v]++
                samples++
                x += step
            }
            y += step
        }

        val lowCut = percentileFromHistogram(hist, samples, 0.02f, 15)
        val highCut = percentileFromHistogram(hist, samples, 0.99f, 240)
        val span = max(24, highCut - lowCut)

        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        for (ry in 0 until h) {
            source.getPixels(row, 0, w, 0, ry, w, 1)
            for (rx in 0 until w) {
                val p = row[rx]
                val maxCh = max((p shr 16) and 0xFF, max((p shr 8) and 0xFF, p and 0xFF))
                val normBright = (((maxCh - lowCut) * 255) / span).coerceIn(0, 255)
                val inverted = applyTextContrastCurve(255 - normBright)
                row[rx] = (0xFF shl 24) or (inverted shl 16) or (inverted shl 8) or inverted
            }
            out.setPixels(row, 0, w, 0, ry, w, 1)
        }
        return out
    }

    /**
     * Local adaptive thresholding using a coarse block-mean map (keeps memory tiny — no full-res
     * LongArray integral image needed on large pages). Uses `min(R, G, B)` for light backgrounds
     * so coloured strokes (blue, purple, green, red) stand out crisply against pale/tinted boxes.
     */
    private fun buildAdaptiveThresholdBitmap(source: Bitmap): Bitmap {
        val w = source.width
        val h = source.height
        val blockSize = (min(w, h) / 24).coerceIn(16, 48)
        val gridW = (w + blockSize - 1) / blockSize
        val gridH = (h + blockSize - 1) / blockSize
        val blockSum = LongArray(gridW * gridH)
        val blockCnt = IntArray(gridW * gridH)
        val row = IntArray(w)

        // Pass 1: accumulate local block means using min(R, G, B) (strongest response to any coloured ink)
        for (y in 0 until h) {
            source.getPixels(row, 0, w, 0, y, w, 1)
            val gy = y / blockSize
            val rowOff = gy * gridW
            for (x in 0 until w) {
                val p = row[x]
                val v = min((p shr 16) and 0xFF, min((p shr 8) and 0xFF, p and 0xFF))
                val idx = rowOff + (x / blockSize)
                blockSum[idx] += v.toLong()
                blockCnt[idx]++
            }
        }

        val blockMean = IntArray(gridW * gridH) { idx ->
            if (blockCnt[idx] > 0) (blockSum[idx] / blockCnt[idx]).toInt() else 255
        }

        // Pass 2: threshold each pixel against a 3x3 smoothed local neighborhood mean
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val delta = 16
        for (y in 0 until h) {
            source.getPixels(row, 0, w, 0, y, w, 1)
            val gy = y / blockSize
            for (x in 0 until w) {
                val gx = x / blockSize
                var neighSum = 0
                var neighCnt = 0
                for (dy in -1..1) {
                    val ny = gy + dy
                    if (ny !in 0 until gridH) continue
                    val nOff = ny * gridW
                    for (dx in -1..1) {
                        val nx = gx + dx
                        if (nx !in 0 until gridW) continue
                        neighSum += blockMean[nOff + nx]
                        neighCnt++
                    }
                }
                val localMean = if (neighCnt > 0) neighSum / neighCnt else 255
                val p = row[x]
                val v = min((p shr 16) and 0xFF, min((p shr 8) and 0xFF, p and 0xFF))
                // Soft transition around threshold keeps anti-aliased thin glyphs readable for LSTM
                val diff = localMean - v
                val gray = when {
                    diff >= delta + 18 -> 0
                    diff <= delta - 8 -> 255
                    else -> (255 - ((diff - (delta - 8)) * 255) / 26).coerceIn(0, 255)
                }
                row[x] = (0xFF shl 24) or (gray shl 16) or (gray shl 8) or gray
            }
            out.setPixels(row, 0, w, 0, y, w, 1)
        }
        return out
    }

    private fun extractChannel(pixel: Int, mode: ChannelMode): Int {
        val r = (pixel shr 16) and 0xFF
        val g = (pixel shr 8) and 0xFF
        val b = pixel and 0xFF
        return when (mode) {
            ChannelMode.LUMINANCE -> (r * 299 + g * 587 + b * 114) / 1000
            ChannelMode.RED -> r
            ChannelMode.GREEN -> g
            ChannelMode.BLUE -> b
        }
    }

    private fun pixelColorDistance(pixel: Int, bgR: Int, bgG: Int, bgB: Int): Int {
        val r = (pixel shr 16) and 0xFF
        val g = (pixel shr 8) and 0xFF
        val b = pixel and 0xFF
        val dR = abs(r - bgR)
        val dG = abs(g - bgG)
        val dB = abs(b - bgB)
        // Combine max channel deviation + L2 chroma norm (scaled to [0..255])
        val maxCh = max(dR, max(dG, dB))
        val l2 = (sqrt((dR * dR + dG * dG + dB * dB).toDouble()) / 1.732).roundToInt()
        return max(maxCh, l2).coerceIn(0, 255)
    }

    private fun applyTextContrastCurve(v: Int): Int {
        // Gentle piecewise boost: pushes pale background (>= 215) cleanly toward white and crisp strokes (< 95) darker
        return when {
            v >= 220 -> (220 + ((v - 220) * 35) / 35).coerceIn(220, 255)
            v <= 85 -> ((v * 65) / 85).coerceIn(0, 65)
            else -> (65 + ((v - 85) * 155) / 135).coerceIn(65, 220)
        }
    }

    private fun medianFromHistogram(hist: IntArray, total: Int, fallback: Int): Int {
        if (total <= 0) return fallback
        val target = total / 2
        var accum = 0
        for (i in 0..255) {
            accum += hist[i]
            if (accum >= target) return i
        }
        return fallback
    }

    private fun percentileFromHistogram(hist: IntArray, total: Int, fraction: Float, fallback: Int): Int {
        if (total <= 0) return fallback
        val target = (total * fraction).roundToInt().coerceIn(1, total)
        var accum = 0
        for (i in 0..255) {
            accum += hist[i]
            if (accum >= target) return i
        }
        return fallback
    }
}
