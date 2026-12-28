package com.example.raw

import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.example.color.ColorScience
import com.example.color.CubeLut3D
import com.example.data.SensorSettings
import com.example.data.ToneMapperMode
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

data class JpegExportResult(
    val displayName: String,
    val uriString: String,
    val fileSizeBytes: Long,
    val width: Int,
    val height: Int,
    val jpegQuality: Int = 97,
)

/**
 * Full-resolution, high-speed JPEG exporter (target **3 MB – 6 MB**) optimized for
 * MediaTek Dimensity 7200 (Vivo T3):
 *  - Zero per-pixel heap allocations (eliminates ~48M boxed `Triple` allocations per 12 MP shot).
 *  - Precomputed Rec.709 OETF & AgX tone-map LUTs eliminate tens of millions of `pow`/`ln` calls.
 *  - Direct inline Bayer array indexing with edge-directed green demosaicing.
 *  - Fast parallel joint-luma chroma-only noise reduction on exported ARGB pixels.
 *  - Smart proportional adaptive JPEG quality search (typically 1–2 passes into 3–6 MB).
 */
object JpegExporter {

    const val TARGET_MIN_BYTES = 3 * 1024 * 1024
    const val TARGET_MAX_BYTES = 6 * 1024 * 1024

    // Precomputed 4096-entry Rec.709 OETF LUT over [0..1]
    private const val OETF_SIZE = 4096
    private const val OETF_MAX_IDX = OETF_SIZE - 1
    private val REC709_OETF_LUT: FloatArray = FloatArray(OETF_SIZE) { i ->
        val c = i.toFloat() / OETF_MAX_IDX.toFloat()
        if (c < 0.018f) 4.5f * c else 1.099f * c.pow(0.45f) - 0.099f
    }

    // Fast AgX LUTs for exact 1:1 parity with LiveRawGlRenderer GPU shader (zero ln/pow per pixel)
    private const val AGX_MIN_EV = -12.47393f
    private const val AGX_INV_EV_SPAN = 1f / (4.026069f - AGX_MIN_EV)
    private const val AGX_POW_SIZE = 4096
    private const val AGX_POW_MAX = 1.25f
    private const val AGX_POW_SCALE = (AGX_POW_SIZE - 1) / AGX_POW_MAX
    private const val POW22_SIZE = 4096
    private const val POW22_MAX_IDX = POW22_SIZE - 1
    private val LN2 = ln(2.0).toFloat()

    // 256-entry mantissa table for ~0.002-stop accurate branchless log2(x)
    private val LOG2_MANTISSA_LUT: FloatArray = FloatArray(256) { i ->
        ln(1f + (i + 0.5f) / 256f) / LN2
    }
    private val AGX_POW118_LUT: FloatArray = FloatArray(AGX_POW_SIZE) { i ->
        (i.toFloat() / AGX_POW_SCALE).pow(1.18f)
    }
    private val AGX_POW130_LUT: FloatArray = FloatArray(AGX_POW_SIZE) { i ->
        (i.toFloat() / AGX_POW_SCALE).pow(1.30f)
    }
    private val POW22_LUT: FloatArray = FloatArray(POW22_SIZE) { i ->
        (i.toFloat() / POW22_MAX_IDX.toFloat()).pow(2.2f)
    }

    private fun fastRec709(linear: Float): Float {
        if (linear <= 0f) return 0f
        if (linear >= 1f) return 1f
        return REC709_OETF_LUT[(linear * OETF_MAX_IDX).toInt()]
    }

    private fun fastLog2(x: Float): Float {
        val bits = java.lang.Float.floatToRawIntBits(x)
        val exp = ((bits ushr 23) and 0xFF) - 127
        return exp + LOG2_MANTISSA_LUT[(bits ushr 15) and 0xFF]
    }

    private fun fastAgxCurve(x: Float): Float {
        val c = when {
            x <= 0f -> 0f
            x >= 1f -> 1f
            else -> x
        }
        val x2 = c * c
        val x4 = x2 * x2
        return 15.5f * x4 * x2 - 40.14f * x4 * c + 31.96f * x4 -
            6.868f * x2 * c + 0.4298f * x2 + 0.1191f * c - 0.00232f
    }

    private fun fastPowLook(v: Float, lut: FloatArray): Float {
        if (v <= 0f) return 0f
        if (v >= AGX_POW_MAX) return lut[AGX_POW_SIZE - 1]
        return lut[(v * AGX_POW_SCALE).toInt()]
    }

    private fun fastPow22(v: Float): Float {
        if (v <= 0f) return 0f
        if (v >= 1f) return 1f
        return POW22_LUT[(v * POW22_MAX_IDX).toInt()]
    }

    fun exportToMediaStore(
        context: Context,
        stacked: StackedHdrResult,
        settings: SensorSettings,
        activeLut: CubeLut3D?,
        quality: Int = 97,
    ): Result<JpegExportResult> = runCatching {
        val useFullResBayer = stacked.bayer12Bit.isNotEmpty() &&
            stacked.bayerWidth >= 16 &&
            stacked.bayerHeight >= 16 &&
            stacked.bayer12Bit.size >= stacked.bayerWidth * stacked.bayerHeight

        val bmp: Bitmap = if (useFullResBayer) {
            try {
                renderFullResFromBayer(stacked, settings, activeLut)
            } catch (_: OutOfMemoryError) {
                System.gc()
                renderFromPreviewRgb(stacked, settings, activeLut)
            }
        } else {
            renderFromPreviewRgb(stacked, settings, activeLut)
        }

        val w = bmp.width
        val h = bmp.height
        val (bytes, usedQuality) = encodeAdaptiveJpeg(
            bitmap = bmp,
            minBytes = TARGET_MIN_BYTES,
            maxBytes = TARGET_MAX_BYTES,
            initialQuality = quality.coerceIn(90, 100),
        )
        bmp.recycle()

        val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val displayName = "RAWSTACK_${stamp}_HDR_${stacked.frameCount}F.jpg"

        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(
                    MediaStore.Images.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_DCIM}/RawStackHDR",
                )
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: error("Could not create MediaStore entry for JPEG export.")

        resolver.openOutputStream(uri)?.use { stream ->
            stream.write(bytes)
            stream.flush()
        } ?: error("Failed to open output stream for $displayName")

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
        }

        JpegExportResult(
            displayName = displayName,
            uriString = uri.toString(),
            fileSizeBytes = bytes.size.toLong(),
            width = w,
            height = h,
            jpegQuality = usedQuality,
        )
    }

    /**
     * Adaptively encodes [bitmap] to JPEG targeting [minBytes]..[maxBytes] (default 3–6 MB)
     * with smart proportional quality jumps (usually 1–2 compression passes).
     */
    fun encodeAdaptiveJpeg(
        bitmap: Bitmap,
        minBytes: Int = TARGET_MIN_BYTES,
        maxBytes: Int = TARGET_MAX_BYTES,
        initialQuality: Int = 97,
    ): Pair<ByteArray, Int> {
        fun compressAt(q: Int): ByteArray {
            val baos = ByteArrayOutputStream(minBytes.coerceAtLeast(512 * 1024))
            bitmap.compress(Bitmap.CompressFormat.JPEG, q.coerceIn(75, 100), baos)
            return baos.toByteArray()
        }

        var q = initialQuality.coerceIn(82, 100)
        var bytes = compressAt(q)

        // Too small: jump straight to 100 if far below, else try 99 -> 100
        if (bytes.size < minBytes && q < 100) {
            val candidate = compressAt(100)
            if (candidate.size <= maxBytes) {
                return candidate to 100
            }
            for (nextQ in intArrayOf(99, 98)) {
                if (nextQ <= q) continue
                val c = compressAt(nextQ)
                if (c.size <= maxBytes) {
                    bytes = c
                    q = nextQ
                    break
                }
            }
            return bytes to q
        }

        // Too large: jump proportionally on the first retry to avoid 4-6 slow passes
        var attempts = 0
        while (bytes.size > maxBytes && q > 76 && attempts < 3) {
            attempts++
            val ratio = maxBytes.toFloat() / bytes.size.toFloat()
            val drop = when {
                ratio < 0.60f -> 8
                ratio < 0.78f -> 5
                ratio < 0.90f -> 3
                else -> 2
            }
            val nextQ = (q - drop).coerceAtLeast(75)
            if (nextQ == q) break
            bytes = compressAt(nextQ)
            q = nextQ
        }

        return bytes to q
    }

    /**
     * Zero-allocation, LUT-accelerated full-res Bayer -> Rec.709 ARGB rendering.
     * Directly indexes `ShortArray` + applies fast parallel chroma-only denoising.
     */
    internal fun renderFullResFromBayer(
        stacked: StackedHdrResult,
        settings: SensorSettings,
        activeLut: CubeLut3D?,
    ): Bitmap {
        val w = stacked.bayerWidth
        val h = stacked.bayerHeight
        val bayer = stacked.bayer12Bit
        val meta = stacked.metadata
        val cfa = meta.cfaPattern
        val bl0 = meta.blackLevel[0]
        val bl1 = meta.blackLevel[1]
        val bl2 = meta.blackLevel[2]
        val bl3 = meta.blackLevel[3]
        val wl = meta.whiteLevel
        val inv0 = 1f / (wl - bl0).coerceAtLeast(1f)
        val inv1 = 1f / (wl - bl1).coerceAtLeast(1f)
        val inv2 = 1f / (wl - bl2).coerceAtLeast(1f)
        val inv3 = 1f / (wl - bl3).coerceAtLeast(1f)

        val wbGains = ColorScience.safeWbGainsFromNeutral(meta.asShotNeutral)
        val wbR = wbGains[0]
        val wbG = wbGains[1]
        val wbB = wbGains[2]
        val m = ColorScience.buildUniversalCameraToRec709Matrix(
            colorMatrix1 = meta.colorMatrix1,
            colorMatrix2 = meta.colorMatrix2,
            forwardMatrix1 = meta.forwardMatrix1,
            forwardMatrix2 = meta.forwardMatrix2,
            illuminant1 = meta.calibrationIlluminant1,
            illuminant2 = meta.calibrationIlluminant2,
            wbGains = wbGains,
        )
        val m0 = m[0]; val m1 = m[1]; val m2 = m[2]
        val m3 = m[3]; val m4 = m[4]; val m5 = m[5]
        val m6 = m[6]; val m7 = m[7]; val m8 = m[8]

        val pixels = IntArray(w * h)
        val toneMode = settings.toneMapper
        val lutMix = settings.lutStrength.coerceIn(0f, 1f)
        val useLut = activeLut != null && lutMix > 0.001f

        val lutData = activeLut?.rgbaFloatData
        val lutN = activeLut?.size ?: 0
        val lutNm1 = (lutN - 1).toFloat()
        val lutMinR = activeLut?.domainMin?.get(0) ?: 0f
        val lutMinG = activeLut?.domainMin?.get(1) ?: 0f
        val lutMinB = activeLut?.domainMin?.get(2) ?: 0f
        val lutInvSpanR = if (activeLut != null) lutNm1 / (activeLut.domainMax[0] - lutMinR).coerceAtLeast(0.0001f) else 0f
        val lutInvSpanG = if (activeLut != null) lutNm1 / (activeLut.domainMax[1] - lutMinG).coerceAtLeast(0.0001f) else 0f
        val lutInvSpanB = if (activeLut != null) lutNm1 / (activeLut.domainMax[2] - lutMinB).coerceAtLeast(0.0001f) else 0f

        val cClamped = settings.lookContrast.coerceIn(-1f, 1f)
        val cGain = if (cClamped >= 0f) 1f + cClamped * 0.75f else 1f + cClamped * 0.55f
        val sGain = 1f + settings.lookSaturation.coerceIn(-1f, 1f)
        val postRawGain = (meta.postRawSensitivityBoost / 100f).coerceIn(1.0f, 4.0f)

        ParallelExec.parallelRows(h) { yStart, yEnd ->
            // Thread-local lookup table helpers (zero object creation inside pixel loop)
            fun normAt(idx: Int, ch: Int): Float {
                val raw = (bayer[idx].toInt() and 0xFFFF).toFloat()
                val v = when (ch) {
                    0 -> (raw - bl0) * inv0
                    1 -> (raw - bl1) * inv1
                    2 -> (raw - bl2) * inv2
                    else -> (raw - bl3) * inv3
                }
                return if (v > 0f) v else 0f
            }

            fun mapAces(v: Float): Float {
                val x = if (v > 0f) v else 0f
                val a = x * (x + 0.0245786f) - 0.000090537f
                val b = x * (0.983729f * x + 0.4329510f) + 0.238081f
                val res = a / max(0.0001f, b)
                return when {
                    res < 0f -> 0f
                    res > 1f -> 1f
                    else -> res
                }
            }
            val agxPunchy = toneMode == ToneMapperMode.AGX_PUNCHY
            val agxSlope = if (agxPunchy) 1.10f else 1.08f
            val agxSat = if (agxPunchy) 1.40f else 1.28f
            val agxPowLut = if (agxPunchy) AGX_POW130_LUT else AGX_POW118_LUT

            for (y in yStart until yEnd) {
                val yM = if (y > 0) y - 1 else 0
                val yP = if (y < h - 1) y + 1 else h - 1
                val rowOff = y * w
                val rowM = yM * w
                val rowP = yP * w
                val yOdd = (y and 1) shl 1

                for (x in 0 until w) {
                    val xM = if (x > 0) x - 1 else 0
                    val xP = if (x < w - 1) x + 1 else w - 1

                    val phase = yOdd or (x and 1)
                    val ch = when (cfa) {
                        1 -> phase xor 1 // GRBG
                        2 -> phase xor 2 // GBRG
                        3 -> phase xor 3 // BGGR
                        else -> phase    // RGGB
                    }
                    val phaseL = yOdd or (xM and 1)
                    val chL = when (cfa) { 1 -> phaseL xor 1; 2 -> phaseL xor 2; 3 -> phaseL xor 3; else -> phaseL }
                    val phaseR = yOdd or (xP and 1)
                    val chR = when (cfa) { 1 -> phaseR xor 1; 2 -> phaseR xor 2; 3 -> phaseR xor 3; else -> phaseR }
                    val yMOdd = (yM and 1) shl 1
                    val phaseU = yMOdd or (x and 1)
                    val chU = when (cfa) { 1 -> phaseU xor 1; 2 -> phaseU xor 2; 3 -> phaseU xor 3; else -> phaseU }
                    val yPOdd = (yP and 1) shl 1
                    val phaseD = yPOdd or (x and 1)
                    val chD = when (cfa) { 1 -> phaseD xor 1; 2 -> phaseD xor 2; 3 -> phaseD xor 3; else -> phaseD }

                    val c = normAt(rowOff + x, ch)
                    val nL = normAt(rowOff + xM, chL)
                    val nR = normAt(rowOff + xP, chR)
                    val nU = normAt(rowM + x, chU)
                    val nD = normAt(rowP + x, chD)
                    val hAvg = 0.5f * (nL + nR)
                    val vAvg = 0.5f * (nU + nD)

                    val rRaw: Float
                    val gRaw: Float
                    val bRaw: Float
                    if (ch == 0 || ch == 3) {
                        val pUL = yMOdd or (xM and 1); val cUL = when (cfa) { 1 -> pUL xor 1; 2 -> pUL xor 2; 3 -> pUL xor 3; else -> pUL }
                        val pUR = yMOdd or (xP and 1); val cUR = when (cfa) { 1 -> pUR xor 1; 2 -> pUR xor 2; 3 -> pUR xor 3; else -> pUR }
                        val pDL = yPOdd or (xM and 1); val cDL = when (cfa) { 1 -> pDL xor 1; 2 -> pDL xor 2; 3 -> pDL xor 3; else -> pDL }
                        val pDR = yPOdd or (xP and 1); val cDR = when (cfa) { 1 -> pDR xor 1; 2 -> pDR xor 2; 3 -> pDR xor 3; else -> pDR }
                        val diagAvg = 0.25f * (
                            normAt(rowM + xM, cUL) + normAt(rowM + xP, cUR) +
                                normAt(rowP + xM, cDL) + normAt(rowP + xP, cDR)
                            )
                        val dh = abs(nL - nR)
                        val dv = abs(nU - nD)
                        val gEdge = if (dh < dv * 0.85f) hAvg else if (dv < dh * 0.85f) vAvg else 0.5f * (hAvg + vAvg)
                        if (ch == 0) {
                            rRaw = c; gRaw = gEdge; bRaw = diagAvg
                        } else {
                            rRaw = diagAvg; gRaw = gEdge; bRaw = c
                        }
                    } else if (ch == 1) {
                        rRaw = hAvg; gRaw = c; bRaw = vAvg
                    } else {
                        rRaw = vAvg; gRaw = c; bRaw = hAvg
                    }

                    // Highlight-safe WB (inlined)
                    val rawMax = max(rRaw, max(gRaw, bRaw))
                    var wr = rRaw * wbR
                    var wg = gRaw * wbG
                    var wb = bRaw * wbB
                    if (rawMax >= 0.88f) {
                        val t = ((rawMax - 0.88f) / 0.12f).coerceIn(0f, 1f)
                        val blend = t * t * (3f - 2f * t)
                        val peak = max(wg, min(wr, wb))
                        wr += (peak - wr) * blend
                        wg += (peak - wg) * blend
                        wb += (peak - wb) * blend
                    }

                    // 3×3 Camera-to-Rec.709 matrix + Vivo/MediaTek post-RAW AE boost (inlined)
                    val lr = max(0f, (m0 * wr + m1 * wg + m2 * wb) * postRawGain)
                    val lg = max(0f, (m3 * wr + m4 * wg + m5 * wb) * postRawGain)
                    val lb = max(0f, (m6 * wr + m7 * wg + m8 * wb) * postRawGain)

                    // Tone map (exact 3-channel Troy Sobotka AgX matching GPU preview 1:1) + Rec.709 OETF
                    val tmR: Float
                    val tmG: Float
                    val tmB: Float
                    when (toneMode) {
                        ToneMapperMode.ACES_FILMIC -> {
                            tmR = mapAces(lr); tmG = mapAces(lg); tmB = mapAces(lb)
                        }
                        ToneMapperMode.LINEAR -> {
                            tmR = if (lr > 1f) 1f else lr
                            tmG = if (lg > 1f) 1f else lg
                            tmB = if (lb > 1f) 1f else lb
                        }
                        else -> {
                            // AgX inset matrix (column-major GLSL -> row-major CPU)
                            var ar = max(1e-10f, 0.84247906f * lr + 0.07843360f * lg + 0.07922375f * lb)
                            var ag = max(1e-10f, 0.04232824f * lr + 0.87846864f * lg + 0.07916613f * lb)
                            var ab = max(1e-10f, 0.04237565f * lr + 0.07843360f * lg + 0.87914297f * lb)

                            ar = fastAgxCurve((fastLog2(ar) - AGX_MIN_EV) * AGX_INV_EV_SPAN)
                            ag = fastAgxCurve((fastLog2(ag) - AGX_MIN_EV) * AGX_INV_EV_SPAN)
                            ab = fastAgxCurve((fastLog2(ab) - AGX_MIN_EV) * AGX_INV_EV_SPAN)

                            // Filmic AgX contrast & saturation look (matches LiveRawGlRenderer/HdrGlRenderer)
                            ar = fastPowLook(ar * agxSlope, agxPowLut)
                            ag = fastPowLook(ag * agxSlope, agxPowLut)
                            ab = fastPowLook(ab * agxSlope, agxPowLut)
                            val agxLuma = 0.2126f * ar + 0.7152f * ag + 0.0722f * ab
                            ar = max(0f, agxLuma + agxSat * (ar - agxLuma))
                            ag = max(0f, agxLuma + agxSat * (ag - agxLuma))
                            ab = max(0f, agxLuma + agxSat * (ab - agxLuma))

                            // AgX outset matrix + gamma 2.2 decode
                            tmR = fastPow22(1.19687900f * ar - 0.09802088f * ag - 0.09902974f * ab)
                            tmG = fastPow22(-0.05289685f * ar + 1.15190313f * ag - 0.09896118f * ab)
                            tmB = fastPow22(-0.05297163f * ar - 0.09804345f * ag + 1.15107368f * ab)
                        }
                    }
                    var rOut = fastRec709(tmR)
                    var gOut = fastRec709(tmG)
                    var bOut = fastRec709(tmB)

                    // Punchy vivid look (inlined)
                    val sR = rOut * rOut * (3f - 2f * rOut); rOut += (sR - rOut) * 0.18f
                    val sG = gOut * gOut * (3f - 2f * gOut); gOut += (sG - gOut) * 0.18f
                    val sB = bOut * bOut * (3f - 2f * bOut); bOut += (sB - bOut) * 0.18f
                    val mx = max(rOut, max(gOut, bOut))
                    val mn = min(rOut, min(gOut, bOut))
                    val skinMask = if (rOut > gOut && gOut > bOut && (rOut - bOut) > 0.02f) {
                        (((rOut - bOut) - 0.02f) / 0.30f).coerceIn(0f, 1f)
                    } else 0f
                    val vibAmt = 0.22f * (1f - (mx - mn)).coerceIn(0f, 1f) * (1f - 0.45f * skinMask)
                    val lumaV = 0.2126f * rOut + 0.7152f * gOut + 0.0722f * bOut
                    val vGain = 1f + vibAmt
                    rOut = (lumaV + (rOut - lumaV) * vGain).coerceIn(0f, 1f)
                    gOut = (lumaV + (gOut - lumaV) * vGain).coerceIn(0f, 1f)
                    bOut = (lumaV + (bOut - lumaV) * vGain).coerceIn(0f, 1f)

                    // Optional 33³ .cube 3D LUT (inlined trilinear lookup)
                    if (useLut && lutData != null) {
                        val rf = ((rOut - lutMinR) * lutInvSpanR).coerceIn(0f, lutNm1)
                        val gf = ((gOut - lutMinG) * lutInvSpanG).coerceIn(0f, lutNm1)
                        val bf = ((bOut - lutMinB) * lutInvSpanB).coerceIn(0f, lutNm1)
                        val r0 = rf.toInt(); val g0 = gf.toInt(); val b0 = bf.toInt()
                        val r1 = if (r0 < lutN - 1) r0 + 1 else r0
                        val g1 = if (g0 < lutN - 1) g0 + 1 else g0
                        val b1 = if (b0 < lutN - 1) b0 + 1 else b0
                        val dr = rf - r0; val dg = gf - g0; val db = bf - b0
                        val strideG = lutN * 4
                        val strideB = lutN * strideG
                        val i000 = b0 * strideB + g0 * strideG + r0 * 4
                        val i100 = b0 * strideB + g0 * strideG + r1 * 4
                        val i010 = b0 * strideB + g1 * strideG + r0 * 4
                        val i110 = b0 * strideB + g1 * strideG + r1 * 4
                        val i001 = b1 * strideB + g0 * strideG + r0 * 4
                        val i101 = b1 * strideB + g0 * strideG + r1 * 4
                        val i011 = b1 * strideB + g1 * strideG + r0 * 4
                        val i111 = b1 * strideB + g1 * strideG + r1 * 4

                        val tr0 = (lutData[i000] + (lutData[i100] - lutData[i000]) * dr)
                        val tr1 = (lutData[i010] + (lutData[i110] - lutData[i010]) * dr)
                        val tr2 = (lutData[i001] + (lutData[i101] - lutData[i001]) * dr)
                        val tr3 = (lutData[i011] + (lutData[i111] - lutData[i011]) * dr)
                        val tr = ((tr0 + (tr1 - tr0) * dg) + ((tr2 + (tr3 - tr2) * dg) - (tr0 + (tr1 - tr0) * dg)) * db).coerceIn(0f, 1f)

                        val tg0 = (lutData[i000 + 1] + (lutData[i100 + 1] - lutData[i000 + 1]) * dr)
                        val tg1 = (lutData[i010 + 1] + (lutData[i110 + 1] - lutData[i010 + 1]) * dr)
                        val tg2 = (lutData[i001 + 1] + (lutData[i101 + 1] - lutData[i001 + 1]) * dr)
                        val tg3 = (lutData[i011 + 1] + (lutData[i111 + 1] - lutData[i011 + 1]) * dr)
                        val tg = ((tg0 + (tg1 - tg0) * dg) + ((tg2 + (tg3 - tg2) * dg) - (tg0 + (tg1 - tg0) * dg)) * db).coerceIn(0f, 1f)

                        val tb0 = (lutData[i000 + 2] + (lutData[i100 + 2] - lutData[i000 + 2]) * dr)
                        val tb1 = (lutData[i010 + 2] + (lutData[i110 + 2] - lutData[i010 + 2]) * dr)
                        val tb2 = (lutData[i001 + 2] + (lutData[i101 + 2] - lutData[i001 + 2]) * dr)
                        val tb3 = (lutData[i011 + 2] + (lutData[i111 + 2] - lutData[i011 + 2]) * dr)
                        val tb = ((tb0 + (tb1 - tb0) * dg) + ((tb2 + (tb3 - tb2) * dg) - (tb0 + (tb1 - tb0) * dg)) * db).coerceIn(0f, 1f)

                        rOut += (tr - rOut) * lutMix
                        gOut += (tg - gOut) * lutMix
                        bOut += (tb - bOut) * lutMix
                    }

                    // 2D Look Drag Pad Contrast & Saturation (inlined)
                    val cr = ((rOut - 0.5f) * cGain + 0.5f).coerceIn(0f, 1f)
                    val cg = ((gOut - 0.5f) * cGain + 0.5f).coerceIn(0f, 1f)
                    val cb = ((bOut - 0.5f) * cGain + 0.5f).coerceIn(0f, 1f)
                    val lumaC = 0.2126f * cr + 0.7152f * cg + 0.0722f * cb
                    val fr = ((lumaC + (cr - lumaC) * sGain) * 255f + 0.5f).toInt().coerceIn(0, 255)
                    val fg = ((lumaC + (cg - lumaC) * sGain) * 255f + 0.5f).toInt().coerceIn(0, 255)
                    val fb = ((lumaC + (cb - lumaC) * sGain) * 255f + 0.5f).toInt().coerceIn(0, 255)

                    pixels[rowOff + x] = (0xFF shl 24) or (fr shl 16) or (fg shl 8) or fb
                }
            }
        }

        // Fast leak-free chroma-only noise reduction directly on ARGB pixels (returns buffer with zero copy-back)
        val finalPixels = if (settings.chromaDenoiseEnabled && settings.chromaDenoiseStrength > 0.05f) {
            applyFastChromaDenoiseArgb(pixels, w, h, settings.chromaDenoiseStrength)
        } else {
            pixels
        }

        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(finalPixels, 0, w, 0, 0, w, h)
        return bmp
    }

    /**
     * Strong, fast leak-free joint-luma chroma-only smoother for full-res 12 MP exports.
     * Samples 8 surrounding ring offsets (radius 2 + radius 4) strictly matching luma so
     * magenta/green color noise is wiped cleanly with ZERO sharpness loss on edges/hair.
     */
    private fun applyFastChromaDenoiseArgb(
        pixels: IntArray,
        w: Int,
        h: Int,
        strength: Float,
    ): IntArray {
        if (w <= 8 || h <= 8) return pixels
        val s = strength.coerceIn(0f, 1f)
        val blend = (s * 1.15f).coerceIn(0f, 1f)
        // Luma tolerance scales gently with strength (tight in shadows so edges stay crisp)
        val maxDy = (18 + (s * 28f).toInt())
        val out = IntArray(pixels.size)
        // Copy only top/bottom 4-row borders upfront instead of cloning the full 12 MP array
        System.arraycopy(pixels, 0, out, 0, w * 4)
        System.arraycopy(pixels, (h - 4) * w, out, (h - 4) * w, w * 4)

        ParallelExec.parallelRows(h, minRowsForParallel = 64) { yStart, yEnd ->
            val yFrom = max(4, yStart)
            val yTo = min(h - 4, yEnd)
            for (y in yFrom until yTo) {
                val rowOff = y * w
                // Left/right 4-pixel borders
                System.arraycopy(pixels, rowOff, out, rowOff, 4)
                System.arraycopy(pixels, rowOff + w - 4, out, rowOff + w - 4, 4)
                for (x in 4 until w - 4) {
                    val idx = rowOff + x
                    val cPx = pixels[idx]
                    val r0 = (cPx ushr 16) and 0xFF
                    val g0 = (cPx ushr 8) and 0xFF
                    val b0 = cPx and 0xFF
                    val y0 = (r0 * 54 + g0 * 183 + b0 * 19) ushr 8
                    val cb0 = b0 - y0
                    val cr0 = r0 - y0

                    var cbSum = cb0
                    var crSum = cr0
                    var wSum = 1

                    // 8-tap wide ring (radius 2 & 4) crushes both fine speckle and wide blotches
                    var nPx = pixels[idx - 2]
                    var nr = (nPx ushr 16) and 0xFF; var ng = (nPx ushr 8) and 0xFF; var nb = nPx and 0xFF
                    var ny = (nr * 54 + ng * 183 + nb * 19) ushr 8
                    if (abs(ny - y0) <= maxDy) { cbSum += (nb - ny) * 2; crSum += (nr - ny) * 2; wSum += 2 }

                    nPx = pixels[idx + 2]
                    nr = (nPx ushr 16) and 0xFF; ng = (nPx ushr 8) and 0xFF; nb = nPx and 0xFF
                    ny = (nr * 54 + ng * 183 + nb * 19) ushr 8
                    if (abs(ny - y0) <= maxDy) { cbSum += (nb - ny) * 2; crSum += (nr - ny) * 2; wSum += 2 }

                    nPx = pixels[idx - w * 2]
                    nr = (nPx ushr 16) and 0xFF; ng = (nPx ushr 8) and 0xFF; var nb2 = nPx and 0xFF
                    ny = (nr * 54 + ng * 183 + nb2 * 19) ushr 8
                    if (abs(ny - y0) <= maxDy) { cbSum += (nb2 - ny) * 2; crSum += (nr - ny) * 2; wSum += 2 }

                    nPx = pixels[idx + w * 2]
                    nr = (nPx ushr 16) and 0xFF; ng = (nPx ushr 8) and 0xFF; nb2 = nPx and 0xFF
                    ny = (nr * 54 + ng * 183 + nb2 * 19) ushr 8
                    if (abs(ny - y0) <= maxDy) { cbSum += (nb2 - ny) * 2; crSum += (nr - ny) * 2; wSum += 2 }

                    nPx = pixels[idx - 4 - w * 4]
                    nr = (nPx ushr 16) and 0xFF; ng = (nPx ushr 8) and 0xFF; nb = nPx and 0xFF
                    ny = (nr * 54 + ng * 183 + nb * 19) ushr 8
                    if (abs(ny - y0) <= maxDy) { cbSum += (nb - ny); crSum += (nr - ny); wSum += 1 }

                    nPx = pixels[idx + 4 - w * 4]
                    nr = (nPx ushr 16) and 0xFF; ng = (nPx ushr 8) and 0xFF; nb = nPx and 0xFF
                    ny = (nr * 54 + ng * 183 + nb * 19) ushr 8
                    if (abs(ny - y0) <= maxDy) { cbSum += (nb - ny); crSum += (nr - ny); wSum += 1 }

                    nPx = pixels[idx - 4 + w * 4]
                    nr = (nPx ushr 16) and 0xFF; ng = (nPx ushr 8) and 0xFF; nb = nPx and 0xFF
                    ny = (nr * 54 + ng * 183 + nb * 19) ushr 8
                    if (abs(ny - y0) <= maxDy) { cbSum += (nb - ny); crSum += (nr - ny); wSum += 1 }

                    nPx = pixels[idx + 4 + w * 4]
                    nr = (nPx ushr 16) and 0xFF; ng = (nPx ushr 8) and 0xFF; nb = nPx and 0xFF
                    ny = (nr * 54 + ng * 183 + nb * 19) ushr 8
                    if (abs(ny - y0) <= maxDy) { cbSum += (nb - ny); crSum += (nr - ny); wSum += 1 }

                    if (wSum > 1) {
                        val invW = 1f / wSum.toFloat()
                        val cbAvg = cbSum * invW
                        val crAvg = crSum * invW
                        val cbOut = cb0 + (cbAvg - cb0) * blend
                        val crOut = cr0 + (crAvg - cr0) * blend
                        val rOut = (y0 + crOut).toInt().coerceIn(0, 255)
                        val bOut = (y0 + cbOut).toInt().coerceIn(0, 255)
                        val gOut = (y0 - (0.297f * crOut + 0.101f * cbOut)).toInt().coerceIn(0, 255)
                        out[idx] = (0xFF shl 24) or (rOut shl 16) or (gOut shl 8) or bOut
                    } else {
                        out[idx] = cPx
                    }
                }
            }
        }
        return out
    }

    private fun renderFromPreviewRgb(
        stacked: StackedHdrResult,
        settings: SensorSettings,
        activeLut: CubeLut3D?,
    ): Bitmap {
        val w = stacked.width
        val h = stacked.height
        val rgb = stacked.linearRadianceRgb
        val pixels = IntArray(w * h)
        val lutMix = settings.lutStrength.coerceIn(0f, 1f)
        val useLut = activeLut != null && lutMix > 0.001f
        val postRawGain = (stacked.metadata.postRawSensitivityBoost / 100f).coerceIn(1.0f, 4.0f)

        ParallelExec.parallelRows(h) { yStart, yEnd ->
            for (y in yStart until yEnd) {
                val rowStart = y * w
                val rowEnd = rowStart + w
                for (i in rowStart until rowEnd) {
                    val idx = i * 3
                    val rLin = rgb[idx + 0] * postRawGain
                    val gLin = rgb[idx + 1] * postRawGain
                    val bLin = rgb[idx + 2] * postRawGain
                    val (mr, mg, mb) = when (settings.toneMapper) {
                        ToneMapperMode.AGX -> ColorScience.agxToneMapRgb(rLin, gLin, bLin, punchy = false)
                        ToneMapperMode.AGX_PUNCHY -> ColorScience.agxToneMapRgb(rLin, gLin, bLin, punchy = true)
                        else -> Triple(
                            ColorScience.toneMapChannel(rLin, settings.toneMapper),
                            ColorScience.toneMapChannel(gLin, settings.toneMapper),
                            ColorScience.toneMapChannel(bLin, settings.toneMapper),
                        )
                    }

                    var rOut = fastRec709(mr)
                    var gOut = fastRec709(mg)
                    var bOut = fastRec709(mb)

                    val (vr, vg, vb) = ColorScience.applyPunchyVividLook(rOut, gOut, bOut)
                    rOut = vr; gOut = vg; bOut = vb

                    if (useLut && activeLut != null) {
                        val (lr, lg, lb) = sampleLut(activeLut, rOut, gOut, bOut)
                        rOut += (lr - rOut) * lutMix
                        gOut += (lg - gOut) * lutMix
                        bOut += (lb - bOut) * lutMix
                    }

                    val (cr, cg, cb) = ColorScience.applyLookContrastSaturation(
                        rOut, gOut, bOut,
                        settings.lookContrast,
                        settings.lookSaturation,
                    )

                    pixels[i] = Color.rgb(
                        (cr * 255f).roundToInt().coerceIn(0, 255),
                        (cg * 255f).roundToInt().coerceIn(0, 255),
                        (cb * 255f).roundToInt().coerceIn(0, 255),
                    )
                }
            }
        }

        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(pixels, 0, w, 0, 0, w, h)
        return bmp
    }

    private fun sampleLut(lut: CubeLut3D, r: Float, g: Float, b: Float): Triple<Float, Float, Float> {
        val n = lut.size
        val nm1 = (n - 1).toFloat()
        val data = lut.rgbaFloatData
        val minR = lut.domainMin[0]; val minG = lut.domainMin[1]; val minB = lut.domainMin[2]
        val spanR = (lut.domainMax[0] - minR).coerceAtLeast(0.0001f)
        val spanG = (lut.domainMax[1] - minG).coerceAtLeast(0.0001f)
        val spanB = (lut.domainMax[2] - minB).coerceAtLeast(0.0001f)

        val rf = ((r - minR) / spanR).coerceIn(0f, 1f) * nm1
        val gf = ((g - minG) / spanG).coerceIn(0f, 1f) * nm1
        val bf = ((b - minB) / spanB).coerceIn(0f, 1f) * nm1
        val r0 = floor(rf).toInt().coerceIn(0, n - 1)
        val g0 = floor(gf).toInt().coerceIn(0, n - 1)
        val b0 = floor(bf).toInt().coerceIn(0, n - 1)
        val r1 = (r0 + 1).coerceAtMost(n - 1)
        val g1 = (g0 + 1).coerceAtMost(n - 1)
        val b1 = (b0 + 1).coerceAtMost(n - 1)
        val dr = rf - r0; val dg = gf - g0; val db = bf - b0

        fun ch(ri: Int, gi: Int, bi: Int, c: Int) = data[((bi * n + gi) * n + ri) * 4 + c]
        fun tri(c: Int): Float {
            val c00 = ch(r0, g0, b0, c) + (ch(r1, g0, b0, c) - ch(r0, g0, b0, c)) * dr
            val c10 = ch(r0, g1, b0, c) + (ch(r1, g1, b0, c) - ch(r0, g1, b0, c)) * dr
            val c01 = ch(r0, g0, b1, c) + (ch(r1, g0, b1, c) - ch(r0, g0, b1, c)) * dr
            val c11 = ch(r0, g1, b1, c) + (ch(r1, g1, b1, c) - ch(r0, g1, b1, c)) * dr
            val c0 = c00 + (c10 - c00) * dg
            val c1 = c01 + (c11 - c01) * dg
            return c0 + (c1 - c0) * db
        }
        return Triple(tri(0).coerceIn(0f, 1f), tri(1).coerceIn(0f, 1f), tri(2).coerceIn(0f, 1f))
    }
}
