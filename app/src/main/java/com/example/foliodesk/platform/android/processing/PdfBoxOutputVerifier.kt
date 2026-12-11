package com.example.foliodesk.platform.android.processing

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import com.example.foliodesk.core.shared.domain.model.DocumentType
import com.example.foliodesk.core.shared.domain.validation.DocumentValidator
import com.example.foliodesk.core.shared.processing.ArtifactFormat
import com.example.foliodesk.core.shared.processing.ExpectedOutputCheck
import com.example.foliodesk.core.shared.processing.OutputVerificationResult
import com.example.foliodesk.core.shared.processing.OutputVerificationSpec
import com.example.foliodesk.core.shared.processing.OutputVerifier
import com.example.foliodesk.core.shared.processing.PageDimensionsPts
import com.example.foliodesk.core.shared.processing.ProducedArtifactCandidate
import com.example.foliodesk.platform.android.conversion.SupportedScriptCatalog
import com.example.foliodesk.platform.android.pdf.PositionedPdfTextExtractor
import com.tom_roush.pdfbox.contentstream.operator.Operator
import com.tom_roush.pdfbox.cos.COSName
import com.tom_roush.pdfbox.io.MemoryUsageSetting
import com.tom_roush.pdfbox.pdfparser.PDFStreamParser
import com.tom_roush.pdfbox.pdmodel.PDDocument
import com.tom_roush.pdfbox.pdmodel.PDPage
import com.tom_roush.pdfbox.pdmodel.encryption.InvalidPasswordException
import com.tom_roush.pdfbox.pdmodel.graphics.image.PDImageXObject
import com.tom_roush.pdfbox.rendering.PDFRenderer
import com.tom_roush.pdfbox.text.PDFTextStripper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileInputStream
import java.nio.charset.StandardCharsets
import java.text.Normalizer
import java.util.zip.ZipFile
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Mandatory post-execution multi-format output verifier.
 * Reopens every generated artifact (PDF, JPG, PNG, TXT, HTML, ZIP) to verify existence,
 * non-zero byte length, format signature, decodability/readability, and operation-specific invariants.
 */
class PdfBoxOutputVerifier(
    private val fileIo: PdfFileIo
) : OutputVerifier {

    override suspend fun verify(
        outputUriReference: String,
        spec: OutputVerificationSpec
    ): OutputVerificationResult = verifyArtifact(outputUriReference, spec, expectedCheck = null)

    override suspend fun verifyCandidate(
        candidate: ProducedArtifactCandidate,
        spec: OutputVerificationSpec,
        expectedCheck: ExpectedOutputCheck?
    ): OutputVerificationResult {
        val mergedCheck = expectedCheck?.copy(
            expectedFormat = expectedCheck.expectedFormat ?: spec.expectedFormat ?: candidate.format
        ) ?: ExpectedOutputCheck(
            expectedFormat = spec.expectedFormat ?: candidate.format
        )
        return verifyArtifact(candidate.uriReference, spec, mergedCheck)
    }

    override suspend fun verifyArtifact(
        outputUriReference: String,
        spec: OutputVerificationSpec,
        expectedCheck: ExpectedOutputCheck?
    ): OutputVerificationResult = withContext(Dispatchers.IO) {
        fileIo.ensureInitialized()

        val tempDir = fileIo.createWorkDirectory("verify_${System.nanoTime()}")
        try {
            val format = resolveExpectedFormat(outputUriReference, spec, expectedCheck)
            val localFile = fileIo.resolveLocalFile(outputUriReference)
                ?: fileIo.materializeInput(
                    uriReference = outputUriReference,
                    workDir = tempDir,
                    label = "verify",
                    defaultExtension = format.extension
                ).getOrElse {
                    return@withContext OutputVerificationResult.VerificationFailed(
                        "Output artifact could not be located or opened for verification."
                    )
                }

            if (!localFile.exists() || !localFile.isFile) {
                return@withContext OutputVerificationResult.VerificationFailed(
                    "Output file does not exist on disk."
                )
            }

            val actualBytes = localFile.length()
            if (actualBytes < spec.minOutputBytes || actualBytes <= 0L) {
                return@withContext OutputVerificationResult.VerificationFailed(
                    "Output file is empty or smaller than expected ($actualBytes bytes)."
                )
            }

            when (format) {
                ArtifactFormat.PDF -> verifyPdfFile(localFile, outputUriReference, actualBytes, spec, expectedCheck)
                ArtifactFormat.JPG -> verifyImageFile(localFile, outputUriReference, actualBytes, ArtifactFormat.JPG, expectedCheck)
                ArtifactFormat.PNG -> verifyImageFile(localFile, outputUriReference, actualBytes, ArtifactFormat.PNG, expectedCheck)
                ArtifactFormat.TXT -> verifyTextFile(localFile, outputUriReference, actualBytes, ArtifactFormat.TXT, expectedCheck)
                ArtifactFormat.HTML -> verifyTextFile(localFile, outputUriReference, actualBytes, ArtifactFormat.HTML, expectedCheck)
                ArtifactFormat.ZIP -> verifyZipFile(localFile, outputUriReference, actualBytes, expectedCheck)
            }
        } finally {
            fileIo.deleteSafely(tempDir)
        }
    }

    private fun resolveExpectedFormat(
        uriReference: String,
        spec: OutputVerificationSpec,
        check: ExpectedOutputCheck?
    ): ArtifactFormat {
        check?.expectedFormat?.let { return it }
        spec.expectedFormat?.let { return it }
        return when (spec.expectedDocumentType) {
            DocumentType.PDF -> ArtifactFormat.PDF
            DocumentType.TEXT -> ArtifactFormat.TXT
            DocumentType.HTML -> ArtifactFormat.HTML
            DocumentType.ARCHIVE -> ArtifactFormat.ZIP
            DocumentType.IMAGE -> {
                val ext = uriReference.substringAfterLast('.', "").substringBefore('?').lowercase()
                if (ext == "png") ArtifactFormat.PNG else ArtifactFormat.JPG
            }
            else -> {
                val ext = uriReference.substringAfterLast('.', "").substringBefore('?').lowercase()
                ArtifactFormat.fromExtensionOrMime(ext, null)
            }
        }
    }

    private fun verifyPdfFile(
        localFile: File,
        outputUriReference: String,
        actualBytes: Long,
        spec: OutputVerificationSpec,
        expectedCheck: ExpectedOutputCheck?
    ): OutputVerificationResult {
        if (!spec.requireReadableHeader) {
            return OutputVerificationResult.Verified(
                outputUriReference = outputUriReference,
                outputBytes = actualBytes,
                verifiedPageCount = null,
                verifiedFormat = ArtifactFormat.PDF
            )
        }

        val header = readHeaderBytes(localFile, 1024)
        if (!DocumentValidator.hasValidPdfHeader(header)) {
            return OutputVerificationResult.VerificationFailed(
                "Output file failed %PDF- signature verification."
            )
        }

        return try {
            PDDocument.load(localFile, MemoryUsageSetting.setupTempFileOnly()).use { doc ->
                val actualPages = doc.numberOfPages
                if (actualPages <= 0) {
                    return OutputVerificationResult.VerificationFailed(
                        "Reopened PDF has zero readable pages."
                    )
                }

                val minPages = spec.expectedMinPageCount
                if (minPages != null && actualPages < minPages) {
                    return OutputVerificationResult.VerificationFailed(
                        "Output PDF has $actualPages page(s), below minimum $minPages."
                    )
                }

                val expectedPages = expectedCheck?.expectedPageCount
                if (expectedPages != null && actualPages != expectedPages) {
                    return OutputVerificationResult.VerificationFailed(
                        "Page count mismatch: expected $expectedPages page(s), verified $actualPages."
                    )
                }

                val rotations = ArrayList<Int>(actualPages)
                val dimensions = ArrayList<PageDimensionsPts>(actualPages)

                for (i in 0 until actualPages) {
                    val page = doc.getPage(i)
                    rotations.add(AndroidPdfFileIo.normalizeRotation(page.rotation))
                    val box = page.cropBox ?: page.mediaBox
                    dimensions.add(
                        PageDimensionsPts(
                            widthPts = box.width.roundToInt(),
                            heightPts = box.height.roundToInt()
                        )
                    )
                }

                val expectedRots = expectedCheck?.expectedPageRotations
                if (expectedRots != null) {
                    if (expectedRots.size != rotations.size) {
                        return OutputVerificationResult.VerificationFailed("Rotation verification size mismatch.")
                    }
                    for (i in expectedRots.indices) {
                        if (rotations[i] != expectedRots[i]) {
                            return OutputVerificationResult.VerificationFailed(
                                "Page ${i + 1} rotation mismatch: expected ${expectedRots[i]}°, found ${rotations[i]}°."
                            )
                        }
                    }
                }

                val expectedDims = expectedCheck?.expectedPageDimensions
                if (expectedDims != null) {
                    if (expectedDims.size != dimensions.size) {
                        return OutputVerificationResult.VerificationFailed("Page dimension verification count mismatch.")
                    }
                    for (i in expectedDims.indices) {
                        val exp = expectedDims[i]
                        val act = dimensions[i]
                        if (abs(exp.widthPts - act.widthPts) > 3 || abs(exp.heightPts - act.heightPts) > 3) {
                            return OutputVerificationResult.VerificationFailed(
                                "Page ${i + 1} dimensions mismatch: expected ${exp.widthPts}x${exp.heightPts}, verified ${act.widthPts}x${act.heightPts}."
                            )
                        }
                    }
                }

                val needsTextVerification = expectedCheck?.requireSearchableTextLayer == true ||
                    expectedCheck?.requireNonEmptyText == true ||
                    expectedCheck?.expectedNormalizedContent != null ||
                    expectedCheck?.requireNoReplacementGlyphs == true ||
                    expectedCheck?.expectedPerPageSearchableTokens?.isNotEmpty() == true

                if (needsTextVerification) {
                    val stripper = PDFTextStripper().apply { sortByPosition = true }
                    val extractedText = runCatching { stripper.getText(doc) }.getOrDefault("")
                    if ((expectedCheck?.requireSearchableTextLayer == true ||
                            expectedCheck?.requireNonEmptyText == true ||
                            !expectedCheck?.expectedNormalizedContent.isNullOrBlank()) &&
                        extractedText.isBlank()
                    ) {
                        return OutputVerificationResult.VerificationFailed(
                            "PDF text verification failed: no extractable text found in output."
                        )
                    }
                    if (extractedText.contains('\uFFFD')) {
                        return OutputVerificationResult.VerificationFailed(
                            "PDF text verification failed: Unicode replacement character corruption detected."
                        )
                    }

                    val expectedTokens = expectedCheck?.expectedSearchableTokens.orEmpty() +
                        expectedCheck?.expectedTextTokens.orEmpty()
                    if (expectedTokens.isNotEmpty()) {
                        val normalizedExtracted = Normalizer.normalize(extractedText, Normalizer.Form.NFC).lowercase()
                        val missingToken = expectedTokens.firstOrNull { token ->
                            token.isNotBlank() &&
                                !normalizedExtracted.contains(Normalizer.normalize(token, Normalizer.Form.NFC).lowercase())
                        }
                        if (missingToken != null) {
                            return OutputVerificationResult.VerificationFailed(
                                "PDF text verification failed: expected Unicode text token not extractable from output."
                            )
                        }
                    }

                    val perPageTokens = expectedCheck?.expectedPerPageSearchableTokens.orEmpty()
                    if (perPageTokens.isNotEmpty()) {
                        for ((pageIdx, tokensForPage) in perPageTokens) {
                            val nonBlankTokens = tokensForPage.filter { it.isNotBlank() }
                            if (nonBlankTokens.isEmpty()) continue
                            if (pageIdx !in 0 until actualPages) {
                                return OutputVerificationResult.VerificationFailed(
                                    "Per-page text verification failed: expected page ${pageIdx + 1} out of range ($actualPages pages)."
                                )
                            }
                            val pageStripper = PDFTextStripper().apply {
                                sortByPosition = true
                                startPage = pageIdx + 1
                                endPage = pageIdx + 1
                            }
                            val pageText = runCatching { pageStripper.getText(doc) }.getOrDefault("")
                            if (pageText.contains('\uFFFD')) {
                                return OutputVerificationResult.VerificationFailed(
                                    "PDF text verification failed on page ${pageIdx + 1}: Unicode replacement character corruption detected."
                                )
                            }
                            val normalizedPage = Normalizer.normalize(pageText, Normalizer.Form.NFC).lowercase()
                            val missingCount = nonBlankTokens.count { tok ->
                                !normalizedPage.contains(Normalizer.normalize(tok, Normalizer.Form.NFC).lowercase())
                            }
                            if (missingCount > 0) {
                                return OutputVerificationResult.VerificationFailed(
                                    "PDF text extraction verification failed on page ${pageIdx + 1}: " +
                                        "$missingCount of ${nonBlankTokens.size} expected searchable token(s) " +
                                        "could not be extracted from the saved PDF text layer."
                                )
                            }
                        }
                    }

                    val expectedFullContent = expectedCheck?.expectedNormalizedContent
                    if (!expectedFullContent.isNullOrBlank()) {
                        val contentFailure = verifyNormalizedUnicodeContentPreserved(
                            expectedContent = expectedFullContent,
                            extractedText = extractedText,
                            ignorePageFooters = expectedCheck.ignorePageNumberFooters
                        )
                        if (contentFailure != null) {
                            return OutputVerificationResult.VerificationFailed(contentFailure)
                        }
                    }

                    if (expectedCheck?.requireSearchableTextLayer == true) {
                        val extractor = PositionedPdfTextExtractor()
                        val layers = extractor.extractAllPageLayers(doc)
                        val extractedWordBoxes = layers.flatMap { it.words }
                        if (extractedWordBoxes.isEmpty()) {
                            return OutputVerificationResult.VerificationFailed(
                                "Searchable PDF verification failed: text layer has no selectable word coordinates."
                            )
                        }
                        val invalidBox = extractedWordBoxes.firstOrNull { !it.boundingBox.isValid }
                        if (invalidBox != null) {
                            return OutputVerificationResult.VerificationFailed(
                                "Searchable PDF verification failed: text coordinates fall outside page bounds."
                            )
                        }
                    }
                }

                // Operation-specific Image-to-PDF verification: embedded image XObjects, drawn via Do,
                // aspect ratio in page order, and actual rendered page inspection (without rejecting white images)
                if (expectedCheck?.requireEmbeddedImagesOnAllPages == true) {
                    val imageCheckFailure = verifyEmbeddedImagesAndRender(
                        doc = doc,
                        expectedAspectRatios = expectedCheck.expectedImageAspectRatios
                    )
                    if (imageCheckFailure != null) {
                        return OutputVerificationResult.VerificationFailed(imageCheckFailure)
                    }
                } else if (expectedCheck?.requireVisibleRenderedContentOnAllPages == true) {
                    val renderFailure = verifyDocumentPagesRenderVisibly(doc)
                    if (renderFailure != null) {
                        return OutputVerificationResult.VerificationFailed(renderFailure)
                    }
                }

                OutputVerificationResult.Verified(
                    outputUriReference = outputUriReference,
                    outputBytes = actualBytes,
                    verifiedPageCount = actualPages,
                    verifiedRotations = rotations,
                    verifiedDimensions = dimensions,
                    verifiedFormat = ArtifactFormat.PDF
                )
            }
        } catch (_: InvalidPasswordException) {
            OutputVerificationResult.VerificationFailed("Output PDF unexpectedly requires a password to reopen.")
        } catch (t: Throwable) {
            OutputVerificationResult.VerificationFailed(
                "Output PDF could not be reopened cleanly: ${t.message ?: t::class.simpleName}"
            )
        }
    }

    private fun verifyImageFile(
        localFile: File,
        outputUriReference: String,
        actualBytes: Long,
        expectedFormat: ArtifactFormat,
        expectedCheck: ExpectedOutputCheck?
    ): OutputVerificationResult {
        val header = readHeaderBytes(localFile, 16)
        val validSignature = when (expectedFormat) {
            ArtifactFormat.JPG -> header.size >= 3 &&
                (header[0].toInt() and 0xFF) == 0xFF &&
                (header[1].toInt() and 0xFF) == 0xD8 &&
                (header[2].toInt() and 0xFF) == 0xFF
            ArtifactFormat.PNG -> header.size >= 8 &&
                (header[0].toInt() and 0xFF) == 0x89 &&
                header[1] == 0x50.toByte() &&
                header[2] == 0x4E.toByte() &&
                header[3] == 0x47.toByte() &&
                header[4] == 0x0D.toByte() &&
                header[5] == 0x0A.toByte() &&
                header[6] == 0x1A.toByte() &&
                header[7] == 0x0A.toByte()
            else -> false
        }
        if (!validSignature) {
            return OutputVerificationResult.VerificationFailed(
                "Output image failed ${expectedFormat.displayLabel} header signature verification."
            )
        }

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(localFile.absolutePath, bounds)
        val width = bounds.outWidth
        val height = bounds.outHeight
        if (width <= 0 || height <= 0) {
            return OutputVerificationResult.VerificationFailed(
                "Output ${expectedFormat.displayLabel} image could not be decoded cleanly."
            )
        }

        val mime = bounds.outMimeType?.lowercase().orEmpty()
        if (mime.isNotEmpty() && mime != expectedFormat.mimeType) {
            return OutputVerificationResult.VerificationFailed(
                "Output image MIME mismatch: expected ${expectedFormat.mimeType}, decoded $mime."
            )
        }

        expectedCheck?.expectedMinWidthPx?.let { minW ->
            if (width < minW) {
                return OutputVerificationResult.VerificationFailed(
                    "Output image width ${width}px is below minimum ${minW}px."
                )
            }
        }
        expectedCheck?.expectedMinHeightPx?.let { minH ->
            if (height < minH) {
                return OutputVerificationResult.VerificationFailed(
                    "Output image height ${height}px is below minimum ${minH}px."
                )
            }
        }
        expectedCheck?.expectedMaxWidthPx?.let { maxW ->
            if (width > maxW) {
                return OutputVerificationResult.VerificationFailed(
                    "Output image width ${width}px exceeds maximum ${maxW}px."
                )
            }
        }
        expectedCheck?.expectedMaxHeightPx?.let { maxH ->
            if (height > maxH) {
                return OutputVerificationResult.VerificationFailed(
                    "Output image height ${height}px exceeds maximum ${maxH}px."
                )
            }
        }

        return OutputVerificationResult.Verified(
            outputUriReference = outputUriReference,
            outputBytes = actualBytes,
            verifiedPageCount = 1,
            verifiedFormat = expectedFormat,
            imageWidthPx = width,
            imageHeightPx = height
        )
    }

    private fun verifyTextFile(
        localFile: File,
        outputUriReference: String,
        actualBytes: Long,
        expectedFormat: ArtifactFormat,
        expectedCheck: ExpectedOutputCheck?
    ): OutputVerificationResult {
        val text = runCatching { localFile.readText(StandardCharsets.UTF_8) }.getOrElse {
            return OutputVerificationResult.VerificationFailed("Output text file could not be read as UTF-8.")
        }
        if (expectedCheck?.requireNonEmptyText == true && text.isBlank()) {
            return OutputVerificationResult.VerificationFailed("Output text file is empty.")
        }
        if (expectedCheck?.requireNoReplacementGlyphs == true && text.contains('\uFFFD')) {
            return OutputVerificationResult.VerificationFailed(
                "Output text contains corrupted Unicode replacement characters."
            )
        }
        val tokens = expectedCheck?.expectedTextTokens.orEmpty()
        if (tokens.isNotEmpty()) {
            val lower = text.lowercase()
            val missing = tokens.firstOrNull { it.isNotBlank() && !lower.contains(it.lowercase()) }
            if (missing != null) {
                return OutputVerificationResult.VerificationFailed(
                    "Output text verification failed: expected token missing."
                )
            }
        }
        return OutputVerificationResult.Verified(
            outputUriReference = outputUriReference,
            outputBytes = actualBytes,
            verifiedPageCount = null,
            verifiedFormat = expectedFormat
        )
    }

    private fun verifyZipFile(
        localFile: File,
        outputUriReference: String,
        actualBytes: Long,
        expectedCheck: ExpectedOutputCheck?
    ): OutputVerificationResult {
        val header = readHeaderBytes(localFile, 4)
        val validSig = header.size >= 4 && header[0] == 0x50.toByte() && header[1] == 0x4B.toByte()
        if (!validSig) {
            return OutputVerificationResult.VerificationFailed("Output ZIP failed PK header signature verification.")
        }

        return try {
            ZipFile(localFile).use { zip ->
                val entries = zip.entries().toList().filter { !it.isDirectory }
                if (entries.isEmpty()) {
                    return OutputVerificationResult.VerificationFailed("ZIP archive contains zero files.")
                }
                expectedCheck?.expectedZipEntryCount?.let { expectedCount ->
                    if (entries.size != expectedCount) {
                        return OutputVerificationResult.VerificationFailed(
                            "ZIP entry count mismatch: expected $expectedCount, verified ${entries.size}."
                        )
                    }
                }
                val allowedExts = expectedCheck?.expectedZipEntryExtensions.orEmpty()
                for (entry in entries) {
                    if (allowedExts.isNotEmpty()) {
                        val ext = entry.name.substringAfterLast('.', "").lowercase()
                        if (ext !in allowedExts) {
                            return OutputVerificationResult.VerificationFailed(
                                "ZIP archive contains unexpected entry type: ${entry.name}."
                            )
                        }
                    }
                    // Verify each entry stream is actually readable and non-empty
                    var entryBytes = 0L
                    zip.getInputStream(entry).use { stream ->
                        val buf = ByteArray(8192)
                        while (true) {
                            val r = stream.read(buf)
                            if (r <= 0) break
                            entryBytes += r
                        }
                    }
                    if (entryBytes <= 0L) {
                        return OutputVerificationResult.VerificationFailed(
                            "ZIP entry ${entry.name} is empty or unreadable."
                        )
                    }
                }
                OutputVerificationResult.Verified(
                    outputUriReference = outputUriReference,
                    outputBytes = actualBytes,
                    verifiedPageCount = null,
                    verifiedFormat = ArtifactFormat.ZIP,
                    verifiedZipEntryCount = entries.size
                )
            }
        } catch (t: Throwable) {
            OutputVerificationResult.VerificationFailed(
                "Output ZIP archive could not be verified: ${t.message ?: t::class.simpleName}"
            )
        }
    }

    private fun verifyNormalizedUnicodeContentPreserved(
        expectedContent: String,
        extractedText: String,
        ignorePageFooters: Boolean
    ): String? {
        val cleanedExtracted = if (ignorePageFooters) {
            PAGE_FOOTER_REGEX.replace(extractedText, " ")
        } else {
            extractedText
        }

        val expectedNfc = Normalizer.normalize(expectedContent, Normalizer.Form.NFC)
        val extractedNfc = Normalizer.normalize(cleanedExtracted, Normalizer.Form.NFC)

        val expectedFreq = visibleCodePointFrequencies(expectedNfc)
        if (expectedFreq.isEmpty()) return null
        val extractedFreq = visibleCodePointFrequencies(extractedNfc)

        for ((cp, expectedCount) in expectedFreq) {
            val actualCount = extractedFreq[cp] ?: 0
            if (actualCount < expectedCount) {
                val sample = String(Character.toChars(cp))
                return "PDF Unicode content verification failed: missing character U+%04X ('%s') — expected %d occurrence(s), found %d."
                    .format(cp, sample, expectedCount, actualCount)
            }
        }
        return null
    }

    private fun visibleCodePointFrequencies(text: String): Map<Int, Int> {
        val freq = LinkedHashMap<Int, Int>()
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i)
            i += Character.charCount(cp)
            if (Character.isWhitespace(cp) ||
                SupportedScriptCatalog.isIgnorableControlCodePoint(cp) ||
                SupportedScriptCatalog.isShapingJoiner(cp)
            ) {
                continue
            }
            freq[cp] = (freq[cp] ?: 0) + 1
        }
        return freq
    }

    private fun verifyEmbeddedImagesAndRender(
        doc: PDDocument,
        expectedAspectRatios: List<Float>?
    ): String? {
        val totalPages = doc.numberOfPages
        if (expectedAspectRatios != null && expectedAspectRatios.size != totalPages) {
            return "Image-to-PDF verification failed: expected ${expectedAspectRatios.size} image page(s), found $totalPages."
        }

        val renderer = PDFRenderer(doc)
        for (pageIndex in 0 until totalPages) {
            val page = doc.getPage(pageIndex)
            val resources = page.resources
            val imageXObjects = LinkedHashMap<String, PDImageXObject>()
            if (resources != null) {
                for (name in resources.xObjectNames) {
                    val xObj = runCatching { resources.getXObject(name) }.getOrNull()
                    if (xObj is PDImageXObject && xObj.width > 0 && xObj.height > 0) {
                        imageXObjects[name.name] = xObj
                    }
                }
            }

            if (imageXObjects.isEmpty()) {
                return "Image-to-PDF verification failed: page ${pageIndex + 1} has no embedded image XObject."
            }

            val drawnNames = extractDrawnXObjectNames(page)
            val primaryDrawnEntry = imageXObjects.entries.firstOrNull { it.key in drawnNames }
                ?: return "Image-to-PDF verification failed: page ${pageIndex + 1} does not paint its embedded image in the page content stream."

            val pdImage = primaryDrawnEntry.value
            val actualAspect = pdImage.width.toFloat() / pdImage.height.coerceAtLeast(1).toFloat()
            val expectedAspect = expectedAspectRatios?.getOrNull(pageIndex)
            if (expectedAspect != null && expectedAspect > 0f) {
                val relDiff = abs(actualAspect - expectedAspect) / max(0.01f, expectedAspect)
                if (relDiff > 0.06f) {
                    return "Image-to-PDF verification failed on page ${pageIndex + 1}: image aspect ratio mismatch " +
                        "(expected %.3f, embedded %.3f for %dx%d).".format(
                            expectedAspect,
                            actualAspect,
                            pdImage.width,
                            pdImage.height
                        )
                }
            }

            // Render actual PDF page and verify visible content without falsely rejecting white images
            val renderedBitmap = runCatching { renderer.renderImageWithDPI(pageIndex, 36f) }.getOrElse { ex ->
                return "Image-to-PDF verification failed: page ${pageIndex + 1} could not be rendered (${ex.message ?: ex::class.simpleName})."
            }
            try {
                if (renderedBitmap.width <= 0 || renderedBitmap.height <= 0) {
                    return "Image-to-PDF verification failed: page ${pageIndex + 1} rendered empty dimensions."
                }
                val sourceImageHasNonWhite = runCatching {
                    val rawImg = pdImage.image
                    try {
                        bitmapHasNonWhitePixels(rawImg)
                    } finally {
                        if (!rawImg.isRecycled) rawImg.recycle()
                    }
                }.getOrDefault(false)

                if (sourceImageHasNonWhite && !bitmapHasNonWhitePixels(renderedBitmap)) {
                    return "Image-to-PDF verification failed: page ${pageIndex + 1} rendered completely blank despite non-white source image."
                }
            } finally {
                if (!renderedBitmap.isRecycled) {
                    renderedBitmap.recycle()
                }
            }
        }
        return null
    }

    private fun verifyDocumentPagesRenderVisibly(doc: PDDocument): String? {
        val totalPages = doc.numberOfPages
        if (totalPages <= 0) return "Rendered page verification failed: document has zero pages."
        val indicesToRender = if (totalPages <= 4) {
            (0 until totalPages).toList()
        } else {
            listOf(0, 1, totalPages - 1).distinct()
        }
        val renderer = PDFRenderer(doc)
        var anyPageHasVisibleInk = false
        for (pageIndex in indicesToRender) {
            val bitmap = runCatching { renderer.renderImageWithDPI(pageIndex, 48f) }.getOrElse { ex ->
                return "PDF visual render verification failed on page ${pageIndex + 1}: ${ex.message ?: ex::class.simpleName}"
            }
            try {
                if (bitmap.width <= 0 || bitmap.height <= 0) {
                    return "PDF visual render verification failed: page ${pageIndex + 1} produced empty bitmap."
                }
                if (bitmapHasNonWhitePixels(bitmap)) {
                    anyPageHasVisibleInk = true
                }
            } finally {
                if (!bitmap.isRecycled) bitmap.recycle()
            }
        }
        if (!anyPageHasVisibleInk) {
            return "PDF visual render verification failed: sampled pages rendered completely blank with no visible text or graphics."
        }
        return null
    }

    private fun extractDrawnXObjectNames(page: PDPage): Set<String> {
        val drawn = LinkedHashSet<String>()
        runCatching {
            val parser = PDFStreamParser(page)
            parser.parse()
            val tokens = parser.tokens
            for (idx in tokens.indices) {
                val token = tokens[idx]
                if (token is Operator && token.name == "Do" && idx > 0) {
                    val prev = tokens[idx - 1]
                    if (prev is COSName) {
                        drawn.add(prev.name)
                    }
                }
            }
        }
        return drawn
    }

    private fun bitmapHasNonWhitePixels(bitmap: Bitmap): Boolean {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return false
        val row = IntArray(w)
        val stepY = max(1, h / 64)
        val stepX = max(1, w / 64)
        var y = 0
        while (y < h) {
            bitmap.getPixels(row, 0, w, 0, y, w, 1)
            var x = 0
            while (x < w) {
                val px = row[x]
                val a = (px ushr 24) and 0xFF
                val r = (px ushr 16) and 0xFF
                val g = (px ushr 8) and 0xFF
                val b = px and 0xFF
                if (a > 12 && (r < 248 || g < 248 || b < 248)) {
                    return true
                }
                x += stepX
            }
            y += stepY
        }
        return false
    }

    private fun readHeaderBytes(file: File, maxBytes: Int): ByteArray {
        return runCatching {
            FileInputStream(file).use { stream ->
                val buf = ByteArray(maxBytes)
                val read = stream.read(buf)
                if (read <= 0) ByteArray(0) else buf.copyOf(read)
            }
        }.getOrDefault(ByteArray(0))
    }

    companion object {
        private val PAGE_FOOTER_REGEX = Regex("""(?m)^\s*Page\s+\d+\s+of\s+\d+\s*$""")
    }
}
