package com.example.foliodesk.platform.android.conversion

import android.media.ExifInterface
import java.io.File
import java.io.FileInputStream

/**
 * Reliable image EXIF orientation reader combining Android's built-in [ExifInterface]
 * with a deterministic pure-Kotlin JPEG APP1/TIFF IFD0 parser so EXIF rotation handling
 * works identically on physical Android devices and Robolectric JVM environments.
 */
object ExifOrientationReader {

    data class OrientationTransform(
        val rotationDegrees: Int = 0,
        val flipHorizontal: Boolean = false,
        val flipVertical: Boolean = false
    ) {
        val isIdentity: Boolean
            get() = rotationDegrees == 0 && !flipHorizontal && !flipVertical
    }

    fun readOrientationTransform(file: File): OrientationTransform {
        val tagFromParser = runCatching { readJpegExifOrientationTag(file) }.getOrNull()
        val tagFromAndroid = runCatching {
            ExifInterface(file.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_UNDEFINED
            )
        }.getOrDefault(ExifInterface.ORIENTATION_UNDEFINED)

        val effectiveTag = when {
            tagFromAndroid != ExifInterface.ORIENTATION_UNDEFINED &&
                tagFromAndroid != ExifInterface.ORIENTATION_NORMAL -> tagFromAndroid
            tagFromParser != null && tagFromParser != 0 -> tagFromParser
            else -> tagFromAndroid
        }

        return when (effectiveTag) {
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> OrientationTransform(0, flipHorizontal = true)
            ExifInterface.ORIENTATION_ROTATE_180 -> OrientationTransform(180)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> OrientationTransform(0, flipVertical = true)
            ExifInterface.ORIENTATION_TRANSPOSE -> OrientationTransform(90, flipHorizontal = true)
            ExifInterface.ORIENTATION_ROTATE_90 -> OrientationTransform(90)
            ExifInterface.ORIENTATION_TRANSVERSE -> OrientationTransform(270, flipHorizontal = true)
            ExifInterface.ORIENTATION_ROTATE_270 -> OrientationTransform(270)
            else -> OrientationTransform(0)
        }
    }

    /**
     * Pure-Kotlin JPEG APP1 Exif IFD0 orientation tag (0x0112) parser.
     */
    internal fun readJpegExifOrientationTag(file: File): Int? {
        if (!file.exists() || file.length() < 12L) return null
        val maxRead = minOf(file.length(), 131_072L).toInt()
        val bytes = ByteArray(maxRead)
        val readLen = FileInputStream(file).use { it.read(bytes) }
        if (readLen < 12) return null

        // Verify JPEG SOI (0xFF 0xD8)
        if ((bytes[0].toInt() and 0xFF) != 0xFF || (bytes[1].toInt() and 0xFF) != 0xD8) {
            return null
        }

        var offset = 2
        while (offset + 4 <= readLen) {
            if ((bytes[offset].toInt() and 0xFF) != 0xFF) break
            val marker = bytes[offset + 1].toInt() and 0xFF
            offset += 2
            if (marker == 0xD9 || marker == 0xDA) break // EOI or SOS
            if (offset + 2 > readLen) break
            val segLen = ((bytes[offset].toInt() and 0xFF) shl 8) or (bytes[offset + 1].toInt() and 0xFF)
            if (segLen < 2 || offset + segLen > readLen) break

            if (marker == 0xE1 && segLen >= 16) {
                val exifStart = offset + 2
                if (bytes[exifStart] == 'E'.code.toByte() &&
                    bytes[exifStart + 1] == 'x'.code.toByte() &&
                    bytes[exifStart + 2] == 'i'.code.toByte() &&
                    bytes[exifStart + 3] == 'f'.code.toByte() &&
                    bytes[exifStart + 4] == 0.toByte() &&
                    bytes[exifStart + 5] == 0.toByte()
                ) {
                    val tiffStart = exifStart + 6
                    return parseTiffOrientation(bytes, tiffStart, offset + segLen)
                }
            }
            offset += segLen
        }
        return null
    }

    private fun parseTiffOrientation(data: ByteArray, tiffStart: Int, limit: Int): Int? {
        if (tiffStart + 8 > limit) return null
        val littleEndian = when {
            data[tiffStart] == 'I'.code.toByte() && data[tiffStart + 1] == 'I'.code.toByte() -> true
            data[tiffStart] == 'M'.code.toByte() && data[tiffStart + 1] == 'M'.code.toByte() -> false
            else -> return null
        }

        fun readU16(pos: Int): Int {
            val b0 = data[pos].toInt() and 0xFF
            val b1 = data[pos + 1].toInt() and 0xFF
            return if (littleEndian) (b1 shl 8) or b0 else (b0 shl 8) or b1
        }

        fun readU32(pos: Int): Int {
            val b0 = data[pos].toInt() and 0xFF
            val b1 = data[pos + 1].toInt() and 0xFF
            val b2 = data[pos + 2].toInt() and 0xFF
            val b3 = data[pos + 3].toInt() and 0xFF
            return if (littleEndian) {
                (b3 shl 24) or (b2 shl 16) or (b1 shl 8) or b0
            } else {
                (b0 shl 24) or (b1 shl 16) or (b2 shl 8) or b3
            }
        }

        if (readU16(tiffStart + 2) != 42) return null
        val ifdOffset = readU32(tiffStart + 4)
        val ifdPos = tiffStart + ifdOffset
        if (ifdPos < tiffStart || ifdPos + 2 > limit) return null

        val entryCount = readU16(ifdPos)
        var entryPos = ifdPos + 2
        for (i in 0 until entryCount) {
            if (entryPos + 12 > limit) break
            val tag = readU16(entryPos)
            if (tag == 0x0112) {
                val value = readU16(entryPos + 8)
                return value
            }
            entryPos += 12
        }
        return null
    }
}
