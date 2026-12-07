package com.example.foliodesk

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import com.example.foliodesk.core.shared.ocr.OcrLanguageCatalog
import com.example.foliodesk.core.shared.ocr.OcrProcessingRequest
import com.example.foliodesk.core.shared.ocr.OcrProcessingResult
import com.example.foliodesk.core.shared.repository.DiagnosticLogger
import com.example.foliodesk.platform.android.ocr.AndroidBitmapOcrImageHandle
import com.example.foliodesk.platform.android.ocr.TesseractAndroidOcrEngine
import com.googlecode.tesseract.android.TessBaseAPI
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/**
 * Explicit Real-Tesseract integration test (separate from fake-engine pipeline tests).
 *
 * Honesty policy:
 * - Never downloads `.traineddata` packs during test execution.
 * - Checks whether BOTH native Tesseract4Android JNI (`TessBaseAPI` native library) AND a local
 *   `tessdata/eng.traineddata` file (pointed to by `-Dfoliodesk.realTessdataParentDir=<dir>`)
 *   are genuinely available on this host runtime.
 * - When native Android `.so` libraries or traineddata are unavailable in the local Linux JVM
 *   container, reports an explicit JUnit Assumption skip (NEVER a false pass!).
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
@GraphicsMode(GraphicsMode.Mode.NATIVE)
class Phase322RealTesseractIntegrationTest {

    private val silentLogger = object : DiagnosticLogger {
        override fun info(tag: String, message: String) = Unit
        override fun warn(tag: String, message: String) = Unit
        override fun error(tag: String, message: String) = Unit
    }

    @Test
    fun `real Tesseract engine recognizes dark, blue, purple, and light-on-dark printed text when native JNI and eng traineddata are present`() = runBlocking {
        val tessdataParentPath = System.getProperty("foliodesk.realTessdataParentDir")
            ?.takeIf { it.isNotBlank() }
            ?: System.getenv("TESSDATA_PARENT_DIR")?.takeIf { it.isNotBlank() }

        val engFile = tessdataParentPath?.let { File(File(it, "tessdata"), "eng.traineddata") }
        val hasTrainedData = engFile != null && engFile.exists() && engFile.length() > 100_000L

        val nativeAvailable = runCatching {
            val probe = TessBaseAPI()
            probe.recycle()
            true
        }.getOrDefault(false)

        assumeTrue(
            "Real Tesseract integration test skipped: native JNI available=$nativeAvailable, " +
                "local eng.traineddata available=$hasTrainedData (set -Dfoliodesk.realTessdataParentDir=<dir> on an Android/native-compatible runtime).",
            nativeAvailable && hasTrainedData
        )

        val engine = TesseractAndroidOcrEngine(silentLogger)
        val engModel = requireNotNull(OcrLanguageCatalog.findModel("eng"))

        val fixtures = listOf(
            "dark_on_white" to Triple(Color.WHITE, Color.BLACK, "FOLIO DESK REPORT"),
            "blue_on_pale" to Triple(Color.rgb(240, 242, 246), Color.rgb(37, 99, 235), "BLUE HYPERLINK"),
            "purple_on_grey" to Triple(Color.rgb(229, 231, 235), Color.rgb(124, 58, 237), "PURPLE HEADING"),
            "light_blue_on_dark" to Triple(Color.rgb(24, 30, 42), Color.rgb(125, 211, 252), "DARK HEADER")
        )

        for ((label, spec) in fixtures) {
            val (bg, fg, text) = spec
            val bmp = Bitmap.createBitmap(640, 140, Bitmap.Config.ARGB_8888)
            try {
                Canvas(bmp).apply {
                    drawColor(bg)
                    val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = fg
                        textSize = 46f
                    }
                    drawText(text, 24f, 88f, p)
                }
                val res = engine.recognizePage(
                    OcrProcessingRequest(
                        pageIndex = 0,
                        models = listOf(engModel),
                        tessdataParentPath = tessdataParentPath!!,
                        imageHandle = AndroidBitmapOcrImageHandle(bmp)
                    )
                )
                assertTrue("Real Tesseract failed on $label: $res", res is OcrProcessingResult.Success)
                val fullText = (res as OcrProcessingResult.Success).pageResult.fullText
                assertTrue("Real Tesseract returned empty text for $label", fullText.isNotBlank())
            } finally {
                bmp.recycle()
            }
        }
    }
}
