package com.example.foliodesk

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Shader
import android.net.Uri
import androidx.test.core.app.ApplicationProvider
import com.example.BuildConfig
import com.example.foliodesk.core.shared.domain.model.DocumentItem
import com.example.foliodesk.core.shared.domain.model.DocumentMetadata
import com.example.foliodesk.core.shared.domain.model.DocumentSource
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.model.ToolAvailability
import com.example.foliodesk.core.shared.domain.registry.Phase1ToolCatalog
import com.example.foliodesk.core.shared.ocr.EmbeddedWordBox
import com.example.foliodesk.core.shared.ocr.OcrAutoDetectionPipeline
import com.example.foliodesk.core.shared.ocr.OcrBoundingBox
import com.example.foliodesk.core.shared.ocr.OcrDetectedScript
import com.example.foliodesk.core.shared.ocr.OcrLanguageCatalog
import com.example.foliodesk.core.shared.ocr.OcrLanguageMode
import com.example.foliodesk.core.shared.ocr.OcrMixedContentMerger
import com.example.foliodesk.core.shared.ocr.OcrModelDownloadResult
import com.example.foliodesk.core.shared.ocr.OcrPageResult
import com.example.foliodesk.core.shared.ocr.OcrPageScriptDetection
import com.example.foliodesk.core.shared.ocr.OcrProcessingEngine
import com.example.foliodesk.core.shared.ocr.OcrProcessingRequest
import com.example.foliodesk.core.shared.ocr.OcrProcessingResult
import com.example.foliodesk.core.shared.ocr.OcrScriptDetectionRequest
import com.example.foliodesk.core.shared.ocr.OcrTextWord
import com.example.foliodesk.core.shared.ocr.UnavailableHandwritingOcrProvider
import com.example.foliodesk.core.shared.processing.DefaultProcessingEngine
import com.example.foliodesk.core.shared.processing.ExpectedOutputCheck
import com.example.foliodesk.core.shared.processing.OutputVerificationResult
import com.example.foliodesk.core.shared.processing.OutputVerificationSpec
import com.example.foliodesk.core.shared.processing.PdfOperationSpec
import com.example.foliodesk.core.shared.processing.ProcessingRequest
import com.example.foliodesk.core.shared.processing.ProcessingResult
import com.example.foliodesk.core.shared.processing.UnconfiguredCloudProcessingProvider
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.example.foliodesk.di.WorkspaceContainer
import com.example.foliodesk.platform.android.ocr.AndroidBitmapOcrImageHandle
import com.example.foliodesk.platform.android.ocr.AndroidOcrModelManager
import com.example.foliodesk.platform.android.ocr.OcrImagePreprocessor
import com.example.foliodesk.platform.android.ocr.OcrModelDownloader
import com.example.foliodesk.platform.android.ocr.OcrPdfOperation
import com.example.foliodesk.platform.android.ocr.OcrPreprocessVariant
import com.example.foliodesk.platform.android.ocr.PdfPageRegionAnalyzer
import com.example.foliodesk.platform.android.processing.PdfBoxLocalProcessingProvider
import com.example.foliodesk.presentation.brand.BrandIdentity
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.PDPageContentStream
import com.tom_roush.pdfbox.pdmodel.common.PDRectangle
import com.tom_roush.pdfbox.pdmodel.font.PDType1Font
import com.tom_roush.pdfbox.pdmodel.graphics.image.LosslessFactory
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File
import java.util.UUID
import kotlin.math.abs

/**
 * Phase 3.2.2 comprehensive Robolectric & JVM regression suite covering:
 * - Section 3: Colour-aware OCR image preprocessing (blue hyperlinks, purple on pale grey,
 *   light blue on dark header, small tight crops, bounded variant selection & coordinate mapping)
 * - Section 4: Colour-aware region eligibility & visual-ink detection (retaining coloured & edge-near
 *   text while rejecting blank, solid, gradient, divider, and hollow-border regions)
 * - Section 5: Automatic script detection & model batching (zero 4-script truncation; 5+ scripts and
 *   5+ manual languages executed sequentially in safe batches)
 * - Section 6: OSD orientation/Rotate/confidence parsing + exact 0°/90°/180°/270° coordinate
 *   remapping + rotated embedded image inside an upright PDF page
 * - Section 7: Text-aware deduplication (preserving different OCR text inside oversized embedded boxes
 *   while suppressing true Unicode/NFC duplicates & multi-word spans)
 * - Section 8: Per-page OCR diagnostics (distinguishing genuinely blank pages from zero-word visible
 *   OCR pages and low-confidence pages) & per-page output verification
 * - Section 9: Multi-column reading order (Header -> Left Column -> Right Column -> Footer)
 * - Section 11: End-to-end 2-page mixed-content coloured-text webpage PDF pipeline
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Phase322ColorAwareOcrAndDetectionRobolectricTest {

    private lateinit var context: Context
    private lateinit var workDir: File

    private val silentLogger = object : DiagnosticLogger {
        override fun info(tag: String, message: String) = Unit
        override fun warn(tag: String, message: String) = Unit
        override fun error(tag: String, message: String) = Unit
    }

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)
        workDir = File(context.cacheDir, "phase322_ocr_test_${System.nanoTime()}").apply { mkdirs() }
    }

    @After
    fun tearDown() {
        workDir.deleteRecursively()
    }

    // ---------------------------------------------------------------------------------------------
    // HELPERS
    // ---------------------------------------------------------------------------------------------

    private fun drawSyntheticTextLine(
        canvas: Canvas,
        text: String,
        x: Float,
        baselineY: Float,
        color: Int,
        textSize: Float = 24f
    ) {
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = color
            this.textSize = textSize
            strokeWidth = 1.8f
            style = Paint.Style.FILL_AND_STROKE
        }
        canvas.drawText(text, x, baselineY, paint)
        // Add crisp glyph-like strokes underneath/alongside so Robolectric's headless text renderer
        // guarantees authentic multi-stroke character edges even with minimal fallback system fonts
        var cx = x + 4f
        val endX = (x + text.length * (textSize * 0.56f)).coerceAtMost(canvas.width - 6f)
        val topY = (baselineY - textSize * 0.72f).coerceAtLeast(2f)
        while (cx < endX - 8f) {
            canvas.drawLine(cx, topY, cx, baselineY, paint)
            canvas.drawLine(cx, topY, cx + 6f, topY, paint)
            canvas.drawLine(cx + 6f, topY, cx + 6f, baselineY, paint)
            canvas.drawLine(cx, (topY + baselineY) * 0.5f, cx + 6f, (topY + baselineY) * 0.5f, paint)
            cx += 11f
        }
    }

    private fun measureGrayscaleSpan(bitmap: Bitmap): Int {
        var minLum = 255
        var maxLum = 0
        val row = IntArray(bitmap.width)
        for (y in 0 until bitmap.height step 2) {
            bitmap.getPixels(row, 0, bitmap.width, 0, y, bitmap.width, 1)
            for (x in 0 until bitmap.width step 2) {
                val p = row[x]
                val lum = (((p shr 16) and 0xFF) * 299 + ((p shr 8) and 0xFF) * 587 + (p and 0xFF) * 114) / 1000
                if (lum < minLum) minLum = lum
                if (lum > maxLum) maxLum = lum
            }
        }
        return (maxLum - minLum).coerceAtLeast(0)
    }

    private fun createModelManagerWithPreinstalled(codes: Set<String>): AndroidOcrModelManager {
        val fakeBytes = ByteArray(256) { i -> ((i * 31 + 7) and 0xFF).toByte() }
        val downloader = object : OcrModelDownloader {
            override suspend fun downloadToFile(
                url: String,
                destinationFile: File,
                expectedSizeBytes: Long,
                onProgress: suspend (Float, Long, Long) -> Unit
            ): Result<Long> {
                destinationFile.writeBytes(fakeBytes)
                onProgress(1f, 256L, 256L)
                return Result.success(256L)
            }
        }
        val mgr = AndroidOcrModelManager(
            context = context,
            logger = silentLogger,
            downloader = downloader,
            rootParentDir = File(workDir, "tess_${UUID.randomUUID()}"),
            enforceMinimumSizeBytes = false
        )
        runBlocking {
            codes.forEach { code ->
                val model = requireNotNull(OcrLanguageCatalog.findModel(code)) { "Missing model $code" }
                val res = mgr.downloadModel(model)
                assertTrue("Pre-install failed for $code: $res", res is OcrModelDownloadResult.Success)
            }
        }
        return mgr
    }

    private fun documentItemForFile(file: File, pageCount: Int = 1): DocumentItem {
        val uriRef = Uri.fromFile(file).toString()
        return DocumentItem(
            id = UUID.nameUUIDFromBytes(uriRef.toByteArray()).toString(),
            uriReference = uriRef,
            metadata = DocumentMetadata(
                fileName = file.name,
                sizeBytes = file.length(),
                mimeType = "application/pdf",
                type = DocumentType.PDF,
                lastModifiedEpochMs = file.lastModified(),
                pageCount = pageCount
            ),
            source = DocumentSource.LOCAL_SAF,
            hasPersistedAccess = true
        )
    }

    private fun makePageResult(
        pageIndex: Int,
        words: List<OcrTextWord>,
        appliedModelCodes: List<String> = emptyList(),
        confidence: Float? = 90f,
        variantsAttempted: Int = 2
    ): OcrPageResult {
        val lines = OcrMixedContentMerger.buildLinesFromWords(words)
        return OcrPageResult(
            pageIndex = pageIndex,
            fullText = lines.joinToString("\n") { it.text },
            words = words,
            lines = lines,
            averageConfidence = confidence,
            detectedScripts = emptyList(),
            appliedModelCodes = appliedModelCodes,
            variantsAttempted = variantsAttempted
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 1. VERSIONING & GUARDRAILS
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `versioning matches Phase 3_2_2 and preserves tool catalog and honest handwriting status`() {
        assertEquals("Phase 3.2.2.1", BrandIdentity.RELEASE_PHASE)
        assertEquals("0.3.2.2.1-dev", BrandIdentity.VERSION_LABEL)
        assertEquals("0.3.2.2.1-dev", BuildConfig.VERSION_NAME)
        assertEquals(12, BuildConfig.VERSION_CODE)

        val tools = Phase1ToolCatalog.entries
        assertEquals(53, tools.size)
        assertEquals(16, tools.count { it.availability == ToolAvailability.AVAILABLE })
        assertEquals(37, tools.count { it.availability == ToolAvailability.PLANNED })

        val hw = UnavailableHandwritingOcrProvider()
        assertFalse(hw.descriptor.isAvailableOffline)
        assertTrue(hw.descriptor.statusSummary.contains("not yet supported", ignoreCase = true))
    }

    // ---------------------------------------------------------------------------------------------
    // 2. SECTION 3 — COLOUR-AWARE OCR IMAGE PREPROCESSING
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `preprocessor detects blue and purple coloured text and improves grayscale contrast over raw luminance`() {
        // Fixture A: Muted bright cyan-blue hyperlinks (#3B82F6) on pale grey (#E8EAEE)
        val blueBmp = Bitmap.createBitmap(340, 110, Bitmap.Config.ARGB_8888)
        Canvas(blueBmp).apply {
            drawColor(Color.rgb(232, 234, 238))
            drawSyntheticTextLine(this, "Hyperlink Reference", 14f, 44f, Color.rgb(59, 130, 246), 24f)
            drawSyntheticTextLine(this, "Documentation Portal", 14f, 84f, Color.rgb(37, 99, 235), 24f)
        }
        val rawBlueLumSpan = measureGrayscaleSpan(blueBmp)
        val blueProfile = OcrImagePreprocessor.analyzeColorProfile(blueBmp)
        assertTrue("Expected coloured ink detection for blue text", blueProfile.hasSignificantColoredInk)
        assertTrue("Expected proactive colour recovery for blue text", blueProfile.warrantsProactiveColorRecovery)

        val blueVariants = OcrImagePreprocessor.selectEnhancementVariants(blueProfile)
        assertTrue("Should select CHROMA_BACKGROUND_DISTANCE", OcrPreprocessVariant.CHROMA_BACKGROUND_DISTANCE in blueVariants)
        assertTrue("Should select COLOR_CHANNEL_RED for blue text", OcrPreprocessVariant.COLOR_CHANNEL_RED in blueVariants)
        assertTrue("Variant count must stay bounded (<= 3)", blueVariants.size <= 3)

        val redPrepared = OcrImagePreprocessor.renderVariant(blueBmp, OcrPreprocessVariant.COLOR_CHANNEL_RED, blueProfile)
        val chromaPrepared = OcrImagePreprocessor.renderVariant(blueBmp, OcrPreprocessVariant.CHROMA_BACKGROUND_DISTANCE, blueProfile)
        try {
            val redSpan = measureGrayscaleSpan(redPrepared.bitmap)
            val chromaSpan = measureGrayscaleSpan(chromaPrepared.bitmap)
            assertTrue("Red channel span ($redSpan) should substantially exceed raw luminance span ($rawBlueLumSpan)", redSpan > rawBlueLumSpan + 35)
            assertTrue("Chroma distance span ($chromaSpan) should substantially exceed raw luminance span ($rawBlueLumSpan)", chromaSpan > rawBlueLumSpan + 35)
        } finally {
            redPrepared.recycleIfOwned()
            chromaPrepared.recycleIfOwned()
            blueBmp.recycle()
        }

        // Fixture B: Purple text (#8B5CF6) on pale grey (#E5E7EB)
        val purpleBmp = Bitmap.createBitmap(340, 110, Bitmap.Config.ARGB_8888)
        Canvas(purpleBmp).apply {
            drawColor(Color.rgb(229, 231, 235))
            drawSyntheticTextLine(this, "Visited Link Heading", 14f, 46f, Color.rgb(139, 92, 246), 24f)
            drawSyntheticTextLine(this, "Purple Metadata Label", 14f, 86f, Color.rgb(124, 58, 237), 24f)
        }
        val rawPurpleLumSpan = measureGrayscaleSpan(purpleBmp)
        val purpleProfile = OcrImagePreprocessor.analyzeColorProfile(purpleBmp)
        assertTrue("Expected coloured ink detection for purple text", purpleProfile.hasSignificantColoredInk)
        val purpleVariants = OcrImagePreprocessor.selectEnhancementVariants(purpleProfile)
        assertTrue("Should select CHROMA_BACKGROUND_DISTANCE", OcrPreprocessVariant.CHROMA_BACKGROUND_DISTANCE in purpleVariants)
        assertTrue("Should select COLOR_CHANNEL_GREEN for purple text", OcrPreprocessVariant.COLOR_CHANNEL_GREEN in purpleVariants)

        val greenPrepared = OcrImagePreprocessor.renderVariant(purpleBmp, OcrPreprocessVariant.COLOR_CHANNEL_GREEN, purpleProfile)
        try {
            val greenSpan = measureGrayscaleSpan(greenPrepared.bitmap)
            assertTrue("Green channel span ($greenSpan) should exceed raw purple luminance span ($rawPurpleLumSpan)", greenSpan > rawPurpleLumSpan + 35)
        } finally {
            greenPrepared.recycleIfOwned()
            purpleBmp.recycle()
        }
    }

    @Test
    fun `preprocessor detects dark browser header with light blue text and generates inverted variant`() {
        val pageBmp = Bitmap.createBitmap(420, 320, Bitmap.Config.ARGB_8888)
        Canvas(pageBmp).apply {
            drawColor(Color.WHITE)
            // Dark browser header bar occupying top 20% of page
            val headerPaint = Paint().apply { color = Color.rgb(28, 36, 48) }
            drawRect(0f, 0f, 420f, 64f, headerPaint)
            drawSyntheticTextLine(this, "https://foliodesk.example", 16f, 42f, Color.rgb(125, 211, 252), 20f)
            // Regular dark text below
            drawSyntheticTextLine(this, "Main Article Body", 16f, 140f, Color.rgb(24, 24, 28), 22f)
        }

        val profile = OcrImagePreprocessor.analyzeColorProfile(pageBmp)
        assertTrue("Should detect dark header panel subregion", profile.hasDarkPanelSubregion)
        val variants = OcrImagePreprocessor.selectEnhancementVariants(profile)
        assertTrue("Should select INVERTED_LIGHT_ON_DARK", OcrPreprocessVariant.INVERTED_LIGHT_ON_DARK in variants)

        val inverted = OcrImagePreprocessor.renderVariant(pageBmp, OcrPreprocessVariant.INVERTED_LIGHT_ON_DARK, profile)
        try {
            assertEquals(pageBmp.width, inverted.bitmap.width)
            assertEquals(pageBmp.height, inverted.bitmap.height)
            // Dark header background pixels (28,36,48) should now be light (>= 180) in inverted bitmap
            val bgPixel = inverted.bitmap.getPixel(4, 4)
            val bgGray = (bgPixel shr 16) and 0xFF
            assertTrue("Dark header background should invert to bright (>= 180), got $bgGray", bgGray >= 180)
        } finally {
            inverted.recycleIfOwned()
            pageBmp.recycle()
        }

        // Clean high-contrast black-on-white bitmap should NOT wastefully run proactive colour variants
        val cleanBw = Bitmap.createBitmap(420, 320, Bitmap.Config.ARGB_8888)
        Canvas(cleanBw).apply {
            drawColor(Color.WHITE)
            drawSyntheticTextLine(this, "Clean Black Text", 20f, 80f, Color.BLACK, 24f)
        }
        try {
            val cleanProfile = OcrImagePreprocessor.analyzeColorProfile(cleanBw)
            assertFalse("Clean B&W scan should not trigger proactive colour passes", cleanProfile.warrantsProactiveColorRecovery)
            assertTrue(
                "Clean B&W with good original pass should select 0 extra variants",
                OcrImagePreprocessor.selectEnhancementVariants(cleanProfile, originalYieldedLowOrZero = false).isEmpty()
            )
        } finally {
            cleanBw.recycle()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 3. SECTION 4 — COLOUR-AWARE REGION ELIGIBILITY & VISUAL-INK DETECTION
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `region eligibility retains coloured and near-edge text while rejecting blank, solid, gradient, divider, and hollow borders`() {
        val analyzer = PdfPageRegionAnalyzer()

        // 1. Blue hyperlinks on pale grey -> RETAINED
        val blueLinks = Bitmap.createBitmap(260, 76, Bitmap.Config.ARGB_8888).apply {
            Canvas(this).apply {
                drawColor(Color.rgb(236, 238, 242))
                drawSyntheticTextLine(this, "Blue Link Text", 12f, 44f, Color.rgb(59, 130, 246), 20f)
            }
        }
        assertTrue("Blue text on pale grey must be eligible", analyzer.hasLikelyTextContent(blueLinks))
        blueLinks.recycle()

        // 2. Purple text on pale grey -> RETAINED
        val purpleText = Bitmap.createBitmap(260, 76, Bitmap.Config.ARGB_8888).apply {
            Canvas(this).apply {
                drawColor(Color.rgb(230, 231, 236))
                drawSyntheticTextLine(this, "Purple Heading", 12f, 44f, Color.rgb(147, 112, 219), 20f)
            }
        }
        assertTrue("Purple text on pale grey must be eligible", analyzer.hasLikelyTextContent(purpleText))
        purpleText.recycle()

        // 3. Light-blue text on dark header -> RETAINED
        val lightOnDark = Bitmap.createBitmap(260, 68, Bitmap.Config.ARGB_8888).apply {
            Canvas(this).apply {
                drawColor(Color.rgb(24, 32, 44))
                drawSyntheticTextLine(this, "Dark Header Tab", 12f, 42f, Color.rgb(125, 211, 252), 20f)
            }
        }
        assertTrue("Light blue text on dark header must be eligible", analyzer.hasLikelyTextContent(lightOnDark))
        lightOnDark.recycle()

        // 4. Small text near TOP edge (y = 4..20px of a 280x140 region, where old 10% inset cut off 14px!) -> RETAINED
        val edgeNearText = Bitmap.createBitmap(280, 140, Bitmap.Config.ARGB_8888).apply {
            Canvas(this).apply {
                drawColor(Color.WHITE)
                drawSyntheticTextLine(this, "Top Edge Caption", 8f, 18f, Color.rgb(37, 99, 235), 14f)
            }
        }
        assertTrue("Small coloured text near top region boundary must NOT be cut off by inset", analyzer.hasLikelyTextContent(edgeNearText))
        edgeNearText.recycle()

        // 5. Genuinely blank white/grey region -> REJECTED
        val blankBmp = Bitmap.createBitmap(240, 80, Bitmap.Config.ARGB_8888).apply {
            Canvas(this).drawColor(Color.rgb(245, 245, 247))
        }
        assertFalse("Blank region must be rejected", analyzer.hasLikelyTextContent(blankBmp))
        blankBmp.recycle()

        // 6. Solid flat coloured banner WITH white crop padding around it -> REJECTED
        val solidPaddedBanner = Bitmap.createBitmap(260, 84, Bitmap.Config.ARGB_8888).apply {
            Canvas(this).apply {
                drawColor(Color.WHITE)
                drawRect(10f, 10f, 250f, 74f, Paint().apply { color = Color.rgb(37, 99, 235) })
            }
        }
        assertFalse("Solid flat coloured banner with padding must be rejected", analyzer.hasLikelyTextContent(solidPaddedBanner))
        solidPaddedBanner.recycle()

        // 7. Smooth colour gradient -> REJECTED
        val gradientBmp = Bitmap.createBitmap(260, 84, Bitmap.Config.ARGB_8888).apply {
            Canvas(this).apply {
                val p = Paint().apply {
                    shader = LinearGradient(0f, 0f, 260f, 0f, Color.rgb(220, 235, 255), Color.rgb(160, 195, 245), Shader.TileMode.CLAMP)
                }
                drawRect(0f, 0f, 260f, 84f, p)
            }
        }
        assertFalse("Smooth gradient must be rejected", analyzer.hasLikelyTextContent(gradientBmp))
        gradientBmp.recycle()

        // 8. Thin horizontal divider line -> REJECTED
        val dividerBmp = Bitmap.createBitmap(280, 60, Bitmap.Config.ARGB_8888).apply {
            Canvas(this).apply {
                drawColor(Color.WHITE)
                drawLine(0f, 30f, 280f, 30f, Paint().apply { color = Color.DKGRAY; strokeWidth = 2f })
            }
        }
        assertFalse("Thin divider line must be rejected", analyzer.hasLikelyTextContent(dividerBmp))
        dividerBmp.recycle()

        // 9. Hollow empty border box -> REJECTED
        val hollowBox = Bitmap.createBitmap(280, 120, Bitmap.Config.ARGB_8888).apply {
            Canvas(this).apply {
                drawColor(Color.WHITE)
                val p = Paint().apply {
                    color = Color.DKGRAY
                    style = Paint.Style.STROKE
                    strokeWidth = 3f
                }
                drawRect(18f, 18f, 262f, 102f, p)
            }
        }
        assertFalse("Hollow empty border frame must be rejected", analyzer.hasLikelyTextContent(hollowBox))
        hollowBox.recycle()
    }

    @Test
    fun `visual ink detector finds purple and blue coloured text on pale grey while masking embedded digital text`() {
        val analyzer = PdfPageRegionAnalyzer()
        val pageBmp = Bitmap.createBitmap(500, 650, Bitmap.Config.ARGB_8888)
        Canvas(pageBmp).apply {
            drawColor(Color.rgb(235, 236, 240))
            // Digital text region at top (will be masked out)
            drawSyntheticTextLine(this, "Embedded Digital Title", 30f, 70f, Color.BLACK, 24f)
            // Purple text block in middle (NOT embedded -> must be detected!)
            drawSyntheticTextLine(this, "Purple Section Label", 40f, 290f, Color.rgb(138, 92, 246), 24f)
            drawSyntheticTextLine(this, "Blue Link Details", 40f, 330f, Color.rgb(59, 130, 246), 24f)
        }
        try {
            val maskedEmbedded = listOf(
                EmbeddedWordBox(
                    text = "Embedded Digital Title",
                    boundingBox = OcrBoundingBox(0.04f, 0.05f, 0.90f, 0.14f)
                )
            )
            val result = analyzer.detectVisualInkRegions(
                pageBitmap = pageBmp,
                pageIndex = 0,
                embeddedWordBoxes = maskedEmbedded
            )
            assertTrue("Expected at least 1 coloured visual-ink region detected", result.visualRegions.isNotEmpty())
            val foundMiddle = result.visualRegions.any { r ->
                r.boundingBox.top in 0.35f..0.52f && r.boundingBox.bottom >= 0.45f
            }
            assertTrue("Visual-ink regions should cover the middle purple/blue text block: ${result.visualRegions}", foundMiddle)
        } finally {
            pageBmp.recycle()
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 4. SECTION 5 — SCRIPT PLANNING & SEQUENTIAL MODEL BATCHING (> 4 SCRIPTS / > 4 MANUAL LANGS)
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `script planning preserves all 6 detected scripts without 4-model truncation and partitions into safe batches`() {
        val sixScripts = listOf(
            OcrDetectedScript("Latin", 0.95f),
            OcrDetectedScript("Bengali", 0.91f),
            OcrDetectedScript("Devanagari", 0.88f),
            OcrDetectedScript("Arabic", 0.85f),
            OcrDetectedScript("Cyrillic", 0.82f),
            OcrDetectedScript("Greek", 0.79f)
        )
        val installed = setOf("eng", "ben", "hin", "ara", "rus", "ell")
        val planned = OcrAutoDetectionPipeline.planModelsForDetectedScripts(sixScripts, installed)

        assertEquals("Must NOT truncate scripts past 4", 6, planned.size)
        assertEquals(installed, planned.map { it.code }.toSet())

        val batches = OcrAutoDetectionPipeline.partitionModelsIntoSafeBatches(planned, maxConcurrentPerInit = 3)
        assertEquals(2, batches.size)
        assertEquals(3, batches[0].size)
        assertEquals(3, batches[1].size)
        assertEquals(installed, batches.flatten().map { it.code }.toSet())
    }

    @Test
    fun `manual mode with 5 languages executes sequentially in bounded batches and merges all recognized words`() = runBlocking {
        val pdfFile = File(workDir, "five_lang_scan.pdf")
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.A4)
            doc.addPage(page)
            val img = Bitmap.createBitmap(320, 120, Bitmap.Config.ARGB_8888).apply {
                Canvas(this).apply {
                    drawColor(Color.WHITE)
                    drawSyntheticTextLine(this, "Multilingual Block", 12f, 64f, Color.BLACK, 22f)
                }
            }
            try {
                val pdImg = LosslessFactory.createFromImage(doc, img)
                PDPageContentStream(doc, page).use { cs ->
                    cs.drawImage(pdImg, 60f, 620f, 460f, 140f)
                }
            } finally {
                img.recycle()
            }
            doc.save(pdfFile)
        }

        val fiveLangs = listOf("eng", "fra", "deu", "spa", "ita")
        val modelManager = createModelManagerWithPreinstalled(fiveLangs.toSet())
        val observedBatchSizes = mutableListOf<Int>()
        val observedModelCodes = mutableListOf<String>()

        val fakeEngine = object : OcrProcessingEngine {
            override val engineName: String = "BatchingFakeEngine"
            override suspend fun detectPageScripts(request: OcrScriptDetectionRequest) =
                OcrPageScriptDetection(request.pageIndex, emptyList())

            override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult {
                observedBatchSizes.add(request.models.size)
                val codes = request.models.map { it.code }
                observedModelCodes.addAll(codes)
                val words = if ("eng" in codes) {
                    listOf(OcrTextWord("BatchOneAlpha", OcrBoundingBox(0.10f, 0.15f, 0.38f, 0.20f), 93f))
                } else {
                    listOf(OcrTextWord("BatchTwoBeta", OcrBoundingBox(0.10f, 0.24f, 0.38f, 0.29f), 91f))
                }
                return OcrProcessingResult.Success(makePageResult(request.pageIndex, words, codes))
            }
        }

        val container = WorkspaceContainer(context)
        val ocrOp = OcrPdfOperation(
            context = context,
            fileIo = container.pdfFileIo,
            modelManager = modelManager,
            ocrEngine = fakeEngine,
            textLayerWriter = container.searchablePdfTextLayerWriter,
            logger = silentLogger
        )
        val engine = DefaultProcessingEngine(
            toolRegistry = container.toolRegistry,
            localProvider = PdfBoxLocalProcessingProvider(container.pdfFileIo, silentLogger, ocrOp, emptyList()),
            cloudProvider = UnconfiguredCloudProcessingProvider(),
            outputVerifier = container.outputVerifier,
            jobRepository = container.processingJobRepository,
            logger = silentLogger
        )

        val result = engine.submit(
            ProcessingRequest(
                requestId = "manual-5-langs",
                toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
                inputs = listOf(documentItemForFile(pdfFile, 1)),
                createdEpochMs = 1_700_000_000_000L,
                operationSpec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.MANUAL,
                    manualLanguageCodes = fiveLangs,
                    outputBaseName = "five_lang_searchable"
                )
            )
        )

        assertTrue("Expected Success, got $result", result is ProcessingResult.Success)
        assertEquals("5 languages must execute in 2 bounded batches (3 + 2)", listOf(3, 2), observedBatchSizes)
        assertEquals(fiveLangs.toSet(), observedModelCodes.toSet())

        val outFile = container.pdfFileIo.materializeInput(
            (result as ProcessingResult.Success).outputUriReferences.first(),
            workDir,
            "five_lang_verify"
        ).getOrThrow()
        PDDocument.load(outFile).use { outDoc ->
            val extracted = PDFTextStripper().getText(outDoc)
            assertTrue("Output must contain word from batch 1", extracted.contains("BatchOneAlpha"))
            assertTrue("Output must contain word from batch 2", extracted.contains("BatchTwoBeta"))
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 5. SECTION 6 — OSD ORIENTATION PARSING + 0/90/180/270° INVERSE BOX REMAPPING
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `osd parser extracts Rotate and confidence and inverse box remapping is exact for 0, 90, 180, 270 degrees`() {
        val osd90 = """
            Page number: 0
            Orientation in degrees: 270
            Rotate: 90
            Orientation confidence: 8.42
            Script: Latin
            Script confidence: 9.10
        """.trimIndent()
        val parsed = OcrAutoDetectionPipeline.parseTesseractOsdDetailed(osd90, "page")
        assertEquals(270, parsed.orientationDegrees)
        assertEquals(90, parsed.rotateDegrees)
        assertEquals(8.42f, parsed.orientationConfidence, 0.01f)
        assertEquals(90, parsed.recommendedClockwiseRotation)
        assertEquals("Latin", parsed.detectedScript?.scriptName)

        // Low orientation confidence must NOT trigger false rotation
        val noisyOsd = """
            Orientation in degrees: 90
            Rotate: 270
            Orientation confidence: 0.45
            Script: Latin
            Script confidence: 6.20
        """.trimIndent()
        val parsedNoisy = OcrAutoDetectionPipeline.parseTesseractOsdDetailed(noisyOsd, "page")
        assertEquals(270, parsedNoisy.rotateDegrees)
        assertEquals("Low orientation confidence must suppress rotation", 0, parsedNoisy.recommendedClockwiseRotation)

        // Exact mathematical verification of forward + inverse mapping for all 4 orientations
        val orig = OcrBoundingBox(left = 0.12f, top = 0.22f, right = 0.36f, bottom = 0.30f)

        // 0 deg: identity
        assertBoxClose(orig, OcrAutoDetectionPipeline.remapBoundingBoxFromRotatedImage(orig, 0))

        // 90 deg CW forward: (u,v) -> (1-v, u) => box [1-b, l, 1-t, r]
        val rot90 = OcrBoundingBox(1f - orig.bottom, orig.left, 1f - orig.top, orig.right)
        assertBoxClose(orig, OcrAutoDetectionPipeline.remapBoundingBoxFromRotatedImage(rot90, 90))

        // 180 deg CW forward: (u,v) -> (1-u, 1-v) => box [1-r, 1-b, 1-l, 1-t]
        val rot180 = OcrBoundingBox(1f - orig.right, 1f - orig.bottom, 1f - orig.left, 1f - orig.top)
        assertBoxClose(orig, OcrAutoDetectionPipeline.remapBoundingBoxFromRotatedImage(rot180, 180))

        // 270 deg CW forward: (u,v) -> (v, 1-u) => box [t, 1-r, b, 1-l]
        val rot270 = OcrBoundingBox(orig.top, 1f - orig.right, orig.bottom, 1f - orig.left)
        assertBoxClose(orig, OcrAutoDetectionPipeline.remapBoundingBoxFromRotatedImage(rot270, 270))
    }

    @Test
    fun `upright PDF containing 90-degree rotated raster content corrects recognition bitmap and preserves page rotation`() = runBlocking {
        val pdfFile = File(workDir, "rotated_image_upright_pdf.pdf")
        PDDocument().use { doc ->
            val page = PDPage(PDRectangle.A4) // Upright portrait page (rotation == 0)
            doc.addPage(page)
            val img = Bitmap.createBitmap(300, 180, Bitmap.Config.ARGB_8888).apply {
                Canvas(this).apply {
                    drawColor(Color.WHITE)
                    drawSyntheticTextLine(this, "Sideways Scan", 16f, 80f, Color.BLACK, 24f)
                }
            }
            try {
                val pdImg = LosslessFactory.createFromImage(doc, img)
                PDPageContentStream(doc, page).use { cs ->
                    cs.drawImage(pdImg, 80f, 420f, 420f, 240f)
                }
            } finally {
                img.recycle()
            }
            doc.save(pdfFile)
        }

        val modelManager = createModelManagerWithPreinstalled(setOf("osd", "eng"))
        var recognitionBitmapWidth = 0
        var recognitionBitmapHeight = 0

        val fakeEngine = object : OcrProcessingEngine {
            override val engineName: String = "OrientationFakeEngine"
            override suspend fun detectPageScripts(request: OcrScriptDetectionRequest): OcrPageScriptDetection {
                return OcrPageScriptDetection(
                    pageIndex = request.pageIndex,
                    detectedScripts = listOf(OcrDetectedScript("Latin", 0.94f)),
                    orientationDegrees = 270,
                    rotateDegrees = 90,
                    orientationConfidence = 9.5f
                )
            }

            override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult {
                recognitionBitmapWidth = request.imageHandle.widthPx
                recognitionBitmapHeight = request.imageHandle.heightPx
                // Return a word in the rotated recognition space
                val rotatedWord = OcrTextWord(
                    text = "RotatedRecoveredToken",
                    boundingBox = OcrBoundingBox(0.15f, 0.20f, 0.45f, 0.26f),
                    confidence = 94f
                )
                return OcrProcessingResult.Success(makePageResult(request.pageIndex, listOf(rotatedWord), listOf("eng")))
            }
        }

        val container = WorkspaceContainer(context)
        val ocrOp = OcrPdfOperation(
            context = context,
            fileIo = container.pdfFileIo,
            modelManager = modelManager,
            ocrEngine = fakeEngine,
            textLayerWriter = container.searchablePdfTextLayerWriter,
            logger = silentLogger
        )
        val engine = DefaultProcessingEngine(
            toolRegistry = container.toolRegistry,
            localProvider = PdfBoxLocalProcessingProvider(container.pdfFileIo, silentLogger, ocrOp, emptyList()),
            cloudProvider = UnconfiguredCloudProcessingProvider(),
            outputVerifier = container.outputVerifier,
            jobRepository = container.processingJobRepository,
            logger = silentLogger
        )

        val result = engine.submit(
            ProcessingRequest(
                requestId = "orient-90-test",
                toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
                inputs = listOf(documentItemForFile(pdfFile, 1)),
                createdEpochMs = 1_700_000_000_001L,
                operationSpec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.AUTO_DETECT,
                    outputBaseName = "orient_90_out"
                )
            )
        )

        assertTrue("Expected Success, got $result", result is ProcessingResult.Success)
        val completed = result as ProcessingResult.Success
        // Portrait A4 page rotated 90° clockwise for recognition becomes landscape (width > height)!
        assertTrue(
            "Recognition bitmap should be rotated 90° (landscape: $recognitionBitmapWidth x $recognitionBitmapHeight)",
            recognitionBitmapWidth > recognitionBitmapHeight
        )
        assertEquals(90, completed.ocrSummary?.perPageDiagnostics?.firstOrNull()?.appliedOrientationCorrectionDegrees)

        // Original PDF page rotation must remain 0° untouched and token must be searchable
        val outFile = container.pdfFileIo.materializeInput(
            completed.outputUriReferences.first(),
            workDir,
            "orient_90_verify"
        ).getOrThrow()
        PDDocument.load(outFile).use { outDoc ->
            assertEquals("Output PDF page rotation must remain untouched (0°)", 0, outDoc.getPage(0).rotation)
            val text = PDFTextStripper().apply { sortByPosition = true }.getText(outDoc)
            assertTrue("Recovered token must be searchable, got: [$text]", text.contains("RotatedRecoveredToken"))
        }
    }

    // ---------------------------------------------------------------------------------------------
    // 6. SECTION 7 — TEXT-AWARE DEDUPLICATION INVARIANTS
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `text-aware deduplication preserves different OCR words inside large embedded box and suppresses true Unicode duplicates`() {
        val embedded = listOf(
            // Oversized / inaccurate embedded box covering a wide banner
            EmbeddedWordBox("HeaderBanner", OcrBoundingBox(0.05f, 0.05f, 0.85f, 0.20f)),
            // Standard embedded words (including NFC-composed Latin & Bengali)
            EmbeddedWordBox("Résumé", OcrBoundingBox(0.10f, 0.30f, 0.28f, 0.34f)),
            EmbeddedWordBox("বাংলা", OcrBoundingBox(0.10f, 0.38f, 0.26f, 0.42f)),
            EmbeddedWordBox("Hello", OcrBoundingBox(0.10f, 0.50f, 0.22f, 0.54f)),
            EmbeddedWordBox("World", OcrBoundingBox(0.24f, 0.50f, 0.38f, 0.54f))
        )

        val ocrWords = listOf(
            // 1. DIFFERENT OCR word sitting completely inside the oversized HeaderBanner box -> MUST BE PRESERVED!
            OcrTextWord("BlueHyperlink", OcrBoundingBox(0.50f, 0.08f, 0.72f, 0.13f), 92f),
            // 2. Identical normalized Unicode (NFD decomposed "Re\u0301sume\u0301") overlapping "Résumé" -> SUPPRESSED
            OcrTextWord("Re\u0301sume\u0301", OcrBoundingBox(0.10f, 0.30f, 0.28f, 0.34f), 91f),
            // 3. Exact Bengali duplicate -> SUPPRESSED
            OcrTextWord("বাংলা", OcrBoundingBox(0.10f, 0.38f, 0.26f, 0.42f), 90f),
            // 4. Merged multi-word OCR token matching adjacent embedded "Hello" + "World" -> SUPPRESSED
            OcrTextWord("HelloWorld", OcrBoundingBox(0.10f, 0.50f, 0.38f, 0.54f), 89f),
            // 5. Overprinted DIFFERENT text overlapping "Hello" + "World" -> MUST BE PRESERVED!
            OcrTextWord("APPROVED", OcrBoundingBox(0.10f, 0.50f, 0.38f, 0.54f), 94f),
            // 6. Nearby non-overlapping OCR word -> PRESERVED
            OcrTextWord("Footnote", OcrBoundingBox(0.10f, 0.62f, 0.26f, 0.66f), 88f)
        )

        val merged = OcrMixedContentMerger.mergeAndDeduplicate(ocrWords, embedded)
        val keptTexts = merged.newOcrWordsToEmbed.map { it.text }.toSet()

        assertTrue("Different OCR word inside oversized embedded box must be preserved", "BlueHyperlink" in keptTexts)
        assertTrue("Overprinted different word must be preserved", "APPROVED" in keptTexts)
        assertTrue("Nearby non-overlapping word must be preserved", "Footnote" in keptTexts)
        assertFalse("NFD/NFC equivalent duplicate must be suppressed", keptTexts.any { it.startsWith("Re") })
        assertFalse("Bengali duplicate must be suppressed", "বাংলা" in keptTexts)
        assertFalse("Concatenated multi-word duplicate must be suppressed", "HelloWorld" in keptTexts)
        assertEquals(3, merged.duplicateEmbeddedWordsSkipped)
    }

    // ---------------------------------------------------------------------------------------------
    // 7. SECTION 8 — ZERO-WORD VISIBLE VS BLANK PAGE DIAGNOSTICS & PER-PAGE VERIFICATION
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `diagnostics distinguish genuinely blank page from zero-word visible OCR page and verifier catches missing page 2 tokens`() = runBlocking {
        // 2-page PDF: Page 1 has visible text image (engine returns 0 words -> zeroWordOcrPages),
        // Page 2 is genuinely blank white (engine returns 0 words -> blankOrEmptyPages).
        val pdfFile = File(workDir, "zero_vs_blank.pdf")
        PDDocument().use { doc ->
            val p1 = PDPage(PDRectangle.A4)
            doc.addPage(p1)
            val textImg = Bitmap.createBitmap(320, 140, Bitmap.Config.ARGB_8888).apply {
                Canvas(this).apply {
                    drawColor(Color.WHITE)
                    drawSyntheticTextLine(this, "Visible Unrecognized Text", 12f, 60f, Color.rgb(37, 99, 235), 22f)
                    drawSyntheticTextLine(this, "Second Visible Line", 12f, 105f, Color.rgb(124, 58, 237), 22f)
                }
            }
            try {
                val pdImg = LosslessFactory.createFromImage(doc, textImg)
                PDPageContentStream(doc, p1).use { cs ->
                    cs.drawImage(pdImg, 60f, 560f, 440f, 190f)
                }
            } finally {
                textImg.recycle()
            }
            // Page 2: genuinely blank page
            doc.addPage(PDPage(PDRectangle.A4))
            doc.save(pdfFile)
        }

        val modelManager = createModelManagerWithPreinstalled(setOf("eng"))
        val zeroWordEngine = object : OcrProcessingEngine {
            override val engineName: String = "ZeroWordEngine"
            override suspend fun detectPageScripts(request: OcrScriptDetectionRequest) =
                OcrPageScriptDetection(request.pageIndex, emptyList())
            override suspend fun recognizePage(request: OcrProcessingRequest) =
                OcrProcessingResult.Success(makePageResult(request.pageIndex, emptyList(), listOf("eng"), confidence = null))
        }

        val container = WorkspaceContainer(context)
        val ocrOp = OcrPdfOperation(
            context = context,
            fileIo = container.pdfFileIo,
            modelManager = modelManager,
            ocrEngine = zeroWordEngine,
            textLayerWriter = container.searchablePdfTextLayerWriter,
            logger = silentLogger
        )
        val engine = DefaultProcessingEngine(
            toolRegistry = container.toolRegistry,
            localProvider = PdfBoxLocalProcessingProvider(container.pdfFileIo, silentLogger, ocrOp, emptyList()),
            cloudProvider = UnconfiguredCloudProcessingProvider(),
            outputVerifier = container.outputVerifier,
            jobRepository = container.processingJobRepository,
            logger = silentLogger
        )

        val result = engine.submit(
            ProcessingRequest(
                requestId = "zero-vs-blank",
                toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
                inputs = listOf(documentItemForFile(pdfFile, 2)),
                createdEpochMs = 1_700_000_000_002L,
                operationSpec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.MANUAL,
                    manualLanguageCodes = listOf("eng"),
                    outputBaseName = "zero_vs_blank_out"
                )
            )
        )

        assertTrue("Expected Success, got $result", result is ProcessingResult.Success)
        val summary = (result as ProcessingResult.Success).ocrSummary
        assertNotNull(summary)
        assertEquals("Page 1 had visible content yet 0 words -> must be flagged in zeroWordOcrPages", listOf(0), summary!!.zeroWordOcrPages)
        assertEquals("Page 2 was genuinely blank -> blankOrEmptyPages == 1", 1, summary.blankOrEmptyPages)
        assertTrue("Uncertainty/warning note should warn about zero-word page", summary.uncertaintyNote.orEmpty().contains("page(s) 1", ignoreCase = true))
        assertEquals(2, summary.perPageDiagnostics.size)
        assertTrue(summary.perPageDiagnostics[0].hadZeroWordsDespiteVisibleContent)
        assertFalse(summary.perPageDiagnostics[0].isBlankPage)
        assertTrue(summary.perPageDiagnostics[1].isBlankPage)
        assertFalse(summary.perPageDiagnostics[1].hadZeroWordsDespiteVisibleContent)

        // Now verify PdfBoxOutputVerifier per-page token check rejects a PDF where Page 1 has tokens but Page 2 does not!
        val twoPageCheckPdf = File(workDir, "per_page_verify.pdf")
        PDDocument().use { doc ->
            val p1 = PDPage(PDRectangle.A4)
            doc.addPage(p1)
            PDPageContentStream(doc, p1).use { cs ->
                cs.beginText()
                cs.setFont(PDType1Font.HELVETICA, 12f)
                cs.newLineAtOffset(72f, 720f)
                cs.showText("PageOneToken OnlyHere")
                cs.endText()
            }
            doc.addPage(PDPage(PDRectangle.A4)) // Page 2 has NO text
            doc.save(twoPageCheckPdf)
        }
        val verifier = container.outputVerifier
        val verifyFail = verifier.verifyArtifact(
            outputUriReference = Uri.fromFile(twoPageCheckPdf).toString(),
            spec = OutputVerificationSpec(expectedDocumentType = DocumentType.PDF, expectedMinPageCount = 2),
            expectedCheck = ExpectedOutputCheck(
                expectedPageCount = 2,
                requireSearchableTextLayer = true,
                expectedSearchableTokens = listOf("PageOneToken"),
                expectedPerPageSearchableTokens = mapOf(
                    0 to listOf("PageOneToken"),
                    1 to listOf("MissingPageTwoToken")
                )
            )
        )
        assertTrue(
            "Per-page verification must FAIL when Page 2 is missing its expected token even though Page 1 passed",
            verifyFail is OutputVerificationResult.VerificationFailed
        )
    }

    // ---------------------------------------------------------------------------------------------
    // 8. SECTION 9 — MULTI-COLUMN READING ORDER
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `two-column layout reads header then left column top-to-bottom then right column without horizontal cross-column merging`() {
        val twoColWords = listOf(
            // Full-width header
            OcrTextWord("Annual", OcrBoundingBox(0.32f, 0.06f, 0.48f, 0.09f), 95f),
            OcrTextWord("Report", OcrBoundingBox(0.50f, 0.06f, 0.66f, 0.09f), 95f),
            // Left column (x in 0.06..0.42)
            OcrTextWord("LeftRow1", OcrBoundingBox(0.06f, 0.18f, 0.24f, 0.21f), 93f),
            OcrTextWord("LeftRow2", OcrBoundingBox(0.06f, 0.24f, 0.24f, 0.27f), 93f),
            OcrTextWord("LeftRow3", OcrBoundingBox(0.06f, 0.30f, 0.24f, 0.33f), 93f),
            // Right column (x in 0.56..0.92) at the EXACT same Y coordinates
            OcrTextWord("RightRow1", OcrBoundingBox(0.56f, 0.18f, 0.76f, 0.21f), 93f),
            OcrTextWord("RightRow2", OcrBoundingBox(0.56f, 0.24f, 0.76f, 0.27f), 93f),
            OcrTextWord("RightRow3", OcrBoundingBox(0.56f, 0.30f, 0.76f, 0.33f), 93f)
        )

        val structured = OcrAutoDetectionPipeline.buildStructuredResult(pageIndex = 0, words = twoColWords)
        val orderedTexts = structured.words.map { it.text }
        assertEquals(
            listOf("Annual", "Report", "LeftRow1", "LeftRow2", "LeftRow3", "RightRow1", "RightRow2", "RightRow3"),
            orderedTexts
        )
        assertTrue("Two-column layout should emit separate blocks", structured.blocks.size >= 3)
    }

    // ---------------------------------------------------------------------------------------------
    // 9. END-TO-END TWO-PAGE MIXED-CONTENT COLOURED-TEXT WEBPAGE PDF
    // ---------------------------------------------------------------------------------------------

    @Test
    fun `end-to-end two-page mixed-content coloured-text PDF recovers all coloured regions and passes per-page verification`() = runBlocking {
        val pdfFile = File(workDir, "mixed_coloured_webpage_2page.pdf")
        PDDocument().use { doc ->
            // Page 1: Dark browser header + blue hyperlink + purple heading on pale grey (image) + digital footer
            val p1 = PDPage(PDRectangle.A4)
            doc.addPage(p1)
            val page1Img = Bitmap.createBitmap(440, 240, Bitmap.Config.ARGB_8888).apply {
                Canvas(this).apply {
                    drawColor(Color.rgb(236, 238, 242))
                    drawRect(0f, 0f, 440f, 48f, Paint().apply { color = Color.rgb(24, 30, 42) })
                    drawSyntheticTextLine(this, "BrowserTabLightBlue", 12f, 32f, Color.rgb(125, 211, 252), 18f)
                    drawSyntheticTextLine(this, "BlueHyperlinkTitle", 12f, 108f, Color.rgb(37, 99, 235), 22f)
                    drawSyntheticTextLine(this, "PurpleSummaryHeading", 12f, 168f, Color.rgb(124, 58, 237), 22f)
                }
            }
            try {
                val pdImg1 = LosslessFactory.createFromImage(doc, page1Img)
                PDPageContentStream(doc, p1).use { cs ->
                    cs.drawImage(pdImg1, 48f, 480f, 500f, 270f)
                    cs.beginText()
                    cs.setFont(PDType1Font.HELVETICA, 12f)
                    cs.newLineAtOffset(56f, 120f)
                    cs.showText("DigitalFooterPageOne PreservedText")
                    cs.endText()
                }
            } finally {
                page1Img.recycle()
            }

            // Page 2: Digital heading + purple/blue screenshot inset
            val p2 = PDPage(PDRectangle.A4)
            doc.addPage(p2)
            val page2Img = Bitmap.createBitmap(420, 180, Bitmap.Config.ARGB_8888).apply {
                Canvas(this).apply {
                    drawColor(Color.rgb(232, 233, 238))
                    drawSyntheticTextLine(this, "PageTwoBlueLink", 14f, 64f, Color.rgb(59, 130, 246), 22f)
                    drawSyntheticTextLine(this, "PageTwoPurpleNote", 14f, 124f, Color.rgb(139, 92, 246), 22f)
                }
            }
            try {
                val pdImg2 = LosslessFactory.createFromImage(doc, page2Img)
                PDPageContentStream(doc, p2).use { cs ->
                    cs.beginText()
                    cs.setFont(PDType1Font.HELVETICA, 13f)
                    cs.newLineAtOffset(56f, 760f)
                    cs.showText("DigitalHeaderPageTwo PreservedText")
                    cs.endText()
                    cs.drawImage(pdImg2, 56f, 420f, 480f, 210f)
                }
            } finally {
                page2Img.recycle()
            }
            doc.save(pdfFile)
        }

        val modelManager = createModelManagerWithPreinstalled(setOf("osd", "eng"))
        val fakeEngine = object : OcrProcessingEngine {
            override val engineName: String = "ColouredWebpageFakeEngine"
            override suspend fun detectPageScripts(request: OcrScriptDetectionRequest): OcrPageScriptDetection {
                // Verify coloured region was accepted & passed into script detection
                val bmp = (request.imageHandle as AndroidBitmapOcrImageHandle).bitmap
                val profile = OcrImagePreprocessor.analyzeColorProfile(bmp)
                assertTrue("Expected coloured ink profile on page ${request.pageIndex + 1}", profile.warrantsProactiveColorRecovery)
                return OcrPageScriptDetection(
                    pageIndex = request.pageIndex,
                    detectedScripts = listOf(OcrDetectedScript("Latin", 0.93f))
                )
            }

            override suspend fun recognizePage(request: OcrProcessingRequest): OcrProcessingResult {
                val words = if (request.pageIndex == 0) {
                    listOf(
                        OcrTextWord("BrowserTabLightBlue", OcrBoundingBox(0.05f, 0.05f, 0.60f, 0.18f), 91f),
                        OcrTextWord("BlueHyperlinkTitle", OcrBoundingBox(0.05f, 0.36f, 0.62f, 0.50f), 93f),
                        OcrTextWord("PurpleSummaryHeading", OcrBoundingBox(0.05f, 0.64f, 0.68f, 0.78f), 92f)
                    )
                } else {
                    listOf(
                        OcrTextWord("PageTwoBlueLink", OcrBoundingBox(0.05f, 0.20f, 0.58f, 0.40f), 92f),
                        OcrTextWord("PageTwoPurpleNote", OcrBoundingBox(0.05f, 0.58f, 0.62f, 0.78f), 90f)
                    )
                }
                return OcrProcessingResult.Success(makePageResult(request.pageIndex, words, listOf("eng"), variantsAttempted = 3))
            }
        }

        val container = WorkspaceContainer(context)
        val ocrOp = OcrPdfOperation(
            context = context,
            fileIo = container.pdfFileIo,
            modelManager = modelManager,
            ocrEngine = fakeEngine,
            textLayerWriter = container.searchablePdfTextLayerWriter,
            logger = silentLogger
        )
        val engine = DefaultProcessingEngine(
            toolRegistry = container.toolRegistry,
            localProvider = PdfBoxLocalProcessingProvider(container.pdfFileIo, silentLogger, ocrOp, emptyList()),
            cloudProvider = UnconfiguredCloudProcessingProvider(),
            outputVerifier = container.outputVerifier,
            jobRepository = container.processingJobRepository,
            logger = silentLogger
        )

        val result = engine.submit(
            ProcessingRequest(
                requestId = "mixed-coloured-2p",
                toolId = Phase1ToolCatalog.TOOL_OCR_PDF,
                inputs = listOf(documentItemForFile(pdfFile, 2)),
                createdEpochMs = 1_700_000_000_003L,
                operationSpec = PdfOperationSpec.OcrPdfSpec(
                    languageMode = OcrLanguageMode.AUTO_DETECT,
                    outputBaseName = "mixed_coloured_2p_out"
                )
            )
        )

        assertTrue("Expected Success, got $result", result is ProcessingResult.Success)
        val completed = result as ProcessingResult.Success
        val summary = completed.ocrSummary!!
        assertEquals(2, summary.totalPages)
        assertEquals(2, summary.mixedContentPagesProcessed)
        assertEquals(2, summary.embeddedTextPreservedPages)
        assertTrue(summary.zeroWordOcrPages.isEmpty())
        assertTrue(summary.recognitionVariantsAttempted >= 6)
        assertEquals(5, summary.wordsEmbeddedCount)

        // Verify per-page extractability of BOTH digital and coloured-OCR tokens
        val outFile = container.pdfFileIo.materializeInput(
            completed.outputUriReferences.first(),
            workDir,
            "mixed_coloured_verify"
        ).getOrThrow()
        PDDocument.load(outFile).use { outDoc ->
            assertEquals(2, outDoc.numberOfPages)
            val p1Text = PDFTextStripper().apply { startPage = 1; endPage = 1 }.getText(outDoc)
            val p2Text = PDFTextStripper().apply { startPage = 2; endPage = 2 }.getText(outDoc)

            assertTrue("Page 1 must preserve digital footer", p1Text.contains("DigitalFooterPageOne"))
            assertTrue("Page 1 must contain light-blue dark-header text", p1Text.contains("BrowserTabLightBlue"))
            assertTrue("Page 1 must contain blue hyperlink text", p1Text.contains("BlueHyperlinkTitle"))
            assertTrue("Page 1 must contain purple heading text", p1Text.contains("PurpleSummaryHeading"))

            assertTrue("Page 2 must preserve digital header", p2Text.contains("DigitalHeaderPageTwo"))
            assertTrue("Page 2 must contain blue link text", p2Text.contains("PageTwoBlueLink"))
            assertTrue("Page 2 must contain purple note text", p2Text.contains("PageTwoPurpleNote"))
        }
    }

    private fun assertBoxClose(expected: OcrBoundingBox, actual: OcrBoundingBox, eps: Float = 0.002f) {
        assertTrue("left expected=${expected.left} actual=${actual.left}", abs(expected.left - actual.left) <= eps)
        assertTrue("top expected=${expected.top} actual=${actual.top}", abs(expected.top - actual.top) <= eps)
        assertTrue("right expected=${expected.right} actual=${actual.right}", abs(expected.right - actual.right) <= eps)
        assertTrue("bottom expected=${expected.bottom} actual=${actual.bottom}", abs(expected.bottom - actual.bottom) <= eps)
    }
}
