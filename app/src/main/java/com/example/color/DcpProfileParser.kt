package com.example.color

import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.min

/**
 * Parsed Adobe DNG Camera Profile (.dcp) binary TIFF container.
 * Supports Little-Endian ("II", magic 0x4352 / 17234) and Big-Endian ("MM") headers per
 * the Adobe DNG Specification 1.4 Chapter 6 (DCP Profile Files).
 */
data class DcpProfile(
    val profileName: String,
    val uniqueCameraModel: String,
    val calibrationIlluminant1: Int,
    val calibrationIlluminant2: Int,
    val colorMatrix1: FloatArray,
    val colorMatrix2: FloatArray?,
    val forwardMatrix1: FloatArray?,
    val forwardMatrix2: FloatArray?,
    val profileToneCurve: FloatArray?, // interleaved [in0, out0, in1, out1, ...]
    val sourceFileName: String,
) {
    /**
     * Evaluates the profile tone curve LUT (256 samples in [0..1]) via linear interpolation
     * for upload to the OpenGL ES 3.2 fragment shader as a 1D/2D strip texture.
     */
    fun bakeToneCurveLut256(): FloatArray {
        val lut = FloatArray(256) { it / 255f }
        val curve = profileToneCurve ?: return lut
        val pairs = curve.size / 2
        if (pairs < 2) return lut

        for (i in 0 until 256) {
            val x = i / 255f
            var out = curve[1]
            if (x <= curve[0]) {
                out = curve[1]
            } else if (x >= curve[(pairs - 1) * 2]) {
                out = curve[(pairs - 1) * 2 + 1]
            } else {
                for (p in 0 until pairs - 1) {
                    val x0 = curve[p * 2]
                    val y0 = curve[p * 2 + 1]
                    val x1 = curve[(p + 1) * 2]
                    val y1 = curve[(p + 1) * 2 + 1]
                    if (x in x0..x1) {
                        val t = if (x1 > x0) (x - x0) / (x1 - x0) else 0f
                        out = y0 + t * (y1 - y0)
                        break
                    }
                }
            }
            lut[i] = out.coerceIn(0f, 1f)
        }
        return lut
    }

    override fun equals(other: Any?): Boolean {
        if (this === other) return true
        if (other !is DcpProfile) return false
        return profileName == other.profileName &&
            sourceFileName == other.sourceFileName &&
            colorMatrix1.contentEquals(other.colorMatrix1)
    }

    override fun hashCode(): Int = 31 * profileName.hashCode() + sourceFileName.hashCode()
}

object DcpProfileParser {

    // DNG / DCP TIFF Tag IDs (Adobe DNG Spec 1.4)
    private const val TAG_COLOR_MATRIX_1 = 0xC621
    private const val TAG_COLOR_MATRIX_2 = 0xC622
    private const val TAG_CALIBRATION_ILLUM_1 = 0xC65A
    private const val TAG_CALIBRATION_ILLUM_2 = 0xC65B
    private const val TAG_UNIQUE_CAMERA_MODEL = 0xC614
    private const val TAG_PROFILE_NAME = 0xC6F8
    private const val TAG_PROFILE_TONE_CURVE = 0xC6FC
    private const val TAG_FORWARD_MATRIX_1 = 0xC714
    private const val TAG_FORWARD_MATRIX_2 = 0xC715

    private const val TYPE_ASCII = 2
    private const val TYPE_SHORT = 3
    private const val TYPE_RATIONAL = 5
    private const val TYPE_SRATIONAL = 10
    private const val TYPE_FLOAT = 11

    fun parse(bytes: ByteArray, fileName: String): Result<DcpProfile> = runCatching {
        require(bytes.size >= 16) { "File is too small to be a valid .dcp profile." }

        val order = when {
            bytes[0] == 'I'.code.toByte() && bytes[1] == 'I'.code.toByte() -> ByteOrder.LITTLE_ENDIAN
            bytes[0] == 'M'.code.toByte() && bytes[1] == 'M'.code.toByte() -> ByteOrder.BIG_ENDIAN
            else -> throw IllegalArgumentException("Invalid TIFF byte order marker in .dcp file.")
        }

        val buf = ByteBuffer.wrap(bytes).order(order)
        val magic = buf.getShort(2).toInt() and 0xFFFF
        // Adobe DCP uses magic 0x4352 ("CR" = 17234); also accept standard TIFF magic 42
        require(magic == 0x4352 || magic == 42) {
            "Unexpected .dcp magic header: 0x${magic.toString(16).uppercase()}"
        }

        val ifdOffset = buf.getInt(4)
        require(ifdOffset >= 8 && ifdOffset + 2 <= bytes.size) { "Corrupt .dcp IFD offset." }

        val entryCount = buf.getShort(ifdOffset).toInt() and 0xFFFF
        var profileName = fileName.substringBeforeLast('.')
        var cameraModel = "Generic RAW Sensor"
        var illum1 = 21 // D65
        var illum2 = 17 // Standard Light A
        var cm1: FloatArray? = null
        var cm2: FloatArray? = null
        var fm1: FloatArray? = null
        var fm2: FloatArray? = null
        var toneCurve: FloatArray? = null

        for (i in 0 until entryCount) {
            val base = ifdOffset + 2 + i * 12
            if (base + 12 > bytes.size) break
            val tag = buf.getShort(base).toInt() and 0xFFFF
            val type = buf.getShort(base + 2).toInt() and 0xFFFF
            val count = buf.getInt(base + 4)
            val valOffset = buf.getInt(base + 8)

            when (tag) {
                TAG_PROFILE_NAME -> if (type == TYPE_ASCII) {
                    profileName = readAscii(bytes, base + 8, valOffset, count)
                        .ifBlank { profileName }
                }
                TAG_UNIQUE_CAMERA_MODEL -> if (type == TYPE_ASCII) {
                    cameraModel = readAscii(bytes, base + 8, valOffset, count)
                        .ifBlank { cameraModel }
                }
                TAG_CALIBRATION_ILLUM_1 -> if (type == TYPE_SHORT) {
                    illum1 = buf.getShort(base + 8).toInt() and 0xFFFF
                }
                TAG_CALIBRATION_ILLUM_2 -> if (type == TYPE_SHORT) {
                    illum2 = buf.getShort(base + 8).toInt() and 0xFFFF
                }
                TAG_COLOR_MATRIX_1 -> cm1 = readMatrixOrArray(buf, bytes.size, type, count, valOffset)
                TAG_COLOR_MATRIX_2 -> cm2 = readMatrixOrArray(buf, bytes.size, type, count, valOffset)
                TAG_FORWARD_MATRIX_1 -> fm1 = readMatrixOrArray(buf, bytes.size, type, count, valOffset)
                TAG_FORWARD_MATRIX_2 -> fm2 = readMatrixOrArray(buf, bytes.size, type, count, valOffset)
                TAG_PROFILE_TONE_CURVE -> if (type == TYPE_FLOAT && count >= 4) {
                    toneCurve = readFloats(buf, bytes.size, valOffset, count)
                }
            }
        }

        val finalCm1 = cm1?.takeIf { it.size >= 9 }?.copyOf(9)
            ?: throw IllegalArgumentException("DCP file does not contain a valid ColorMatrix1 (0xC621).")

        DcpProfile(
            profileName = profileName,
            uniqueCameraModel = cameraModel,
            calibrationIlluminant1 = illum1,
            calibrationIlluminant2 = illum2,
            colorMatrix1 = finalCm1,
            colorMatrix2 = cm2?.takeIf { it.size >= 9 }?.copyOf(9),
            forwardMatrix1 = fm1?.takeIf { it.size >= 9 }?.copyOf(9),
            forwardMatrix2 = fm2?.takeIf { it.size >= 9 }?.copyOf(9),
            profileToneCurve = toneCurve,
            sourceFileName = fileName,
        )
    }

    private fun readAscii(bytes: ByteArray, inlinePos: Int, offset: Int, count: Int): String {
        val len = count.coerceAtLeast(0)
        val start = if (len <= 4) inlinePos else offset
        if (start < 0 || start >= bytes.size) return ""
        val end = min(bytes.size, start + len)
        return String(bytes, start, end - start, Charsets.UTF_8).trim('\u0000', ' ')
    }

    private fun readFloats(buf: ByteBuffer, maxSize: Int, offset: Int, count: Int): FloatArray? {
        if (offset < 0 || offset + count * 4 > maxSize) return null
        return FloatArray(count) { i -> buf.getFloat(offset + i * 4) }
    }

    private fun readMatrixOrArray(
        buf: ByteBuffer,
        maxSize: Int,
        type: Int,
        count: Int,
        offset: Int,
    ): FloatArray? {
        if (count <= 0) return null
        return when (type) {
            TYPE_SRATIONAL -> {
                if (offset < 0 || offset + count * 8 > maxSize) return null
                FloatArray(count) { i ->
                    val num = buf.getInt(offset + i * 8).toFloat()
                    val den = buf.getInt(offset + i * 8 + 4).toFloat()
                    if (den == 0f) 0f else num / den
                }
            }
            TYPE_RATIONAL -> {
                if (offset < 0 || offset + count * 8 > maxSize) return null
                FloatArray(count) { i ->
                    val num = (buf.getInt(offset + i * 8).toLong() and 0xFFFFFFFFL).toFloat()
                    val den = (buf.getInt(offset + i * 8 + 4).toLong() and 0xFFFFFFFFL).toFloat()
                    if (den == 0f) 0f else num / den
                }
            }
            TYPE_FLOAT -> readFloats(buf, maxSize, offset, count)
            else -> null
        }
    }

    fun illuminantLabel(code: Int): String = when (code) {
        17 -> "StdA (2856K)"
        19 -> "D50 (5000K)"
        20 -> "D55 (5500K)"
        21 -> "D65 (6504K)"
        22 -> "D75 (7500K)"
        23 -> "D50 (5000K)"
        else -> "ID $code"
    }
}
