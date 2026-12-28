package com.example.raw

/**
 * Single captured RAW sensor plane along with its Camera2 exposure & sensor parameters.
 */
data class CapturedRawFrame(
    val buffer: ByteArray,
    val width: Int,
    val height: Int,
    val rowStrideBytes: Int,
    val isPackedRaw12: Boolean,
    val exposureTimeNs: Long,
    val iso: Int,
    val evOffset: Float,
)

data class LensShadingData(
    val rows: Int,
    val cols: Int,
    val gains: FloatArray, // Interleaved [R, Gr, Gb, B] row-major gains (length = rows * cols * 4)
)

/**
 * Linear heteroscedastic sensor noise model from Camera2 `SENSOR_NOISE_PROFILE`:
 * variance(x) = max(1e-7, shotScale * max(0, x) + readOffset) in normalized [0..1] linear domain.
 */
data class SensorNoiseModel(
    val shotScale: Float,
    val readOffset: Float,
    val isCalibratedFromCamera: Boolean = false,
) {
    fun varianceAt(linearValue: Float): Float {
        val x = if (linearValue > 0f) linearValue else 0f
        return (shotScale * x + readOffset).coerceAtLeast(1e-7f)
    }

    companion object {
        fun forIsoFallback(iso: Int): SensorNoiseModel {
            val gain = (iso.coerceAtLeast(50) / 100f)
            // Conservative realistic smartphone CMOS RAW variance model in normalized [0..1]
            val shot = (2.2e-5f * gain).coerceIn(1e-6f, 0.05f)
            val read = (3.0e-6f * gain * gain).coerceIn(1e-7f, 0.02f)
            return SensorNoiseModel(shotScale = shot, readOffset = read, isCalibratedFromCamera = false)
        }
    }
}

/**
 * Color & calibration metadata harvested from the Reference Frame's TotalCaptureResult
 * (or user sensor overrides).
 */
data class RawBurstMetadata(
    val width: Int,
    val height: Int,
    val cfaPattern: Int, // 0=RGGB, 1=GRBG, 2=GBRG, 3=BGGR
    val blackLevel: FloatArray, // [R, Gr, Gb, B]
    val whiteLevel: Float,
    val bitDepth: Int,
    val colorMatrix1: FloatArray, // 3x3 row-major
    val colorMatrix2: FloatArray?, // 3x3 row-major
    val asShotNeutral: FloatArray, // [r, g, b]
    val calibrationIlluminant1: Int = 21, // D65
    val calibrationIlluminant2: Int = 17, // StdA
    val forwardMatrix1: FloatArray? = null,
    val forwardMatrix2: FloatArray? = null,
    val cameraModel: String = "RawStack Sensor",
    val exposureTimeNs: Long = 10_000_000L,
    val iso: Int = 100,
    val isSyntheticTestFrame: Boolean = false,
    val lensShading: LensShadingData? = null,
    val noiseModel: SensorNoiseModel? = null,
    val postRawSensitivityBoost: Int = 100,
) {
    val cfaName: String
        get() = when (cfaPattern) {
            1 -> "GRBG"
            2 -> "GBRG"
            3 -> "BGGR"
            else -> "RGGB"
        }
}

/**
 * Result of linear RAW burst alignment, de-ghosting, radiance merge, and 12-bit Bayer re-mosaicing.
 */
data class StackedHdrResult(
    val width: Int,
    val height: Int,
    val linearRadianceRgb: FloatArray, // W * H * 3 (float32 linear radiance, may exceed 1.0 in highlights)
    val baseReferenceRgb: FloatArray,  // W * H * 3 (single reference frame for Before/After compare)
    val bayer12Bit: ShortArray,        // W * H re-mosaiced uint16 container [0..whiteLevel] with BlackLevel restored
    val motionMask: ByteArray,         // W * H (0 = motion fallback to ref, 255 = static merged)
    val metadata: RawBurstMetadata,
    val frameCount: Int,
    val referenceFrameIndex: Int,
    val referenceSharpnessScore: Float,
    val histogramR: IntArray,          // 64-bin log-spaced display histogram
    val histogramG: IntArray,
    val histogramB: IntArray,
    val staticPixelPercent: Float,
    val estimatedUncompressedBytes: Long,
    val processingTimeMs: Long,
    val engineLabel: String,
    val bayerWidth: Int = width,
    val bayerHeight: Int = height,
)

data class Lj92Stats(
    val encodedBytes: Long,
    val rawBytes: Long,
    val compressionRatioPercent: Float, // e.g., 46.2% smaller
    val maxPixelError: Int,             // 0 means mathematically bit-exact
    val isBitExact: Boolean,
    val encodeTimeMs: Long,
)

data class DngExportResult(
    val displayName: String,
    val uriString: String,
    val fileSizeBytes: Long,
    val compressionTag: Int,
    val bitDepth: Int,
    val bitExactVerified: Boolean,
    val maxPixelError: Int,
    val embeddedDcpName: String?,
)
