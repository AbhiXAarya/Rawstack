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
    val cameraModel: String = "RawStack Sensor",
    val exposureTimeNs: Long = 10_000_000L,
    val iso: Int = 100,
    val isSyntheticTestFrame: Boolean = false,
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
