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
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.floor
import kotlin.math.max
import kotlin.math.min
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
 * Full-resolution, high-quality JPEG exporter (target **3 MB – 6 MB**) for
 * Photo captures, Burst HDR stacks, and Portrait bokeh exports.
 *
 * Demosaics directly from the full native resolution `stacked.bayer12Bit`
 * (e.g. 4000×3000 / 12 MP) instead of the downscaled GL preview buffer,
 * applies the exact same universal dual-illuminant color matrix, AgX/ACES
 * tone mapper, optional 33³ `.cube` 3D LUT, and 2D Look Contrast/Saturation,
 * and adaptively tunes JPEG quality so files land cleanly inside 3–6 MB.
 */
object JpegExporter {

    const val TARGET_MIN_BYTES = 3 * 1024 * 1024
    const val TARGET_MAX_BYTES = 6 * 1024 * 1024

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
     * Adaptively encodes [bitmap] to JPEG targeting [minBytes]..[maxBytes] (default 3–6 MB).
     * Never degrades unnecessarily below quality 82; bumps up to 100 when under [minBytes].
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

        // Too small: maximize detail up to quality 100
        if (bytes.size < minBytes && q < 100) {
            for (nextQ in intArrayOf(98, 99, 100)) {
                if (nextQ <= q) continue
                val candidate = compressAt(nextQ)
                if (candidate.size <= maxBytes) {
                    bytes = candidate
                    q = nextQ
                    if (bytes.size >= minBytes) break
                } else {
                    break
                }
            }
        }

        // Too large: step down gently until <= maxBytes (keeps sharp detail above 6 MB ceiling)
        if (bytes.size > maxBytes) {
            val steps = intArrayOf(95, 93, 91, 89, 87, 85, 83, 81, 78, 75)
            for (nextQ in steps) {
                if (nextQ >= q) continue
                val candidate = compressAt(nextQ)
                bytes = candidate
                q = nextQ
                if (bytes.size <= maxBytes) break
            }
        }

        return bytes to q
    }

    /**
     * Full native sensor resolution direct Bayer -> Rec.709 ARGB rendering.
     * Avoids allocating a 144 MB float RGB image by writing directly into a single 48 MB IntArray
     * (for 12 MP) using edge-directed green demosaicing.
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
        val bl = meta.blackLevel
        val wl = meta.whiteLevel
        val invRange = floatArrayOf(
            1f / (wl - bl[0]).coerceAtLeast(1f),
            1f / (wl - bl[1]).coerceAtLeast(1f),
            1f / (wl - bl[2]).coerceAtLeast(1f),
            1f / (wl - bl[3]).coerceAtLeast(1f),
        )

        val wbGains = ColorScience.safeWbGainsFromNeutral(meta.asShotNeutral)
        val camTo709 = ColorScience.buildUniversalCameraToRec709Matrix(
            colorMatrix1 = meta.colorMatrix1,
            colorMatrix2 = meta.colorMatrix2,
            forwardMatrix1 = meta.forwardMatrix1,
            forwardMatrix2 = meta.forwardMatrix2,
            illuminant1 = meta.calibrationIlluminant1,
            illuminant2 = meta.calibrationIlluminant2,
            wbGains = wbGains,
        )

        val pixels = IntArray(w * h)
        val lutMix = settings.lutStrength.coerceIn(0f, 1f)
        val useLut = activeLut != null && lutMix > 0.001f

        fun normAt(x: Int, y: Int): Float {
            val ch = RawHdrProcessor.cfaChannelIndex(x, y, cfa)
            val raw = (bayer[y * w + x].toInt() and 0xFFFF).toFloat()
            return ((raw - bl[ch]) * invRange[ch]).coerceAtLeast(0f)
        }

        ParallelExec.parallelRows(h) { yStart, yEnd ->
            for (y in yStart until yEnd) {
                val yM = max(0, y - 1)
                val yP = min(h - 1, y + 1)
                val rowOff = y * w
                for (x in 0 until w) {
                    val xM = max(0, x - 1)
                    val xP = min(w - 1, x + 1)

                    val c = normAt(x, y)
                    val nL = normAt(xM, y)
                    val nR = normAt(xP, y)
                    val nU = normAt(x, yM)
                    val nD = normAt(x, yP)
                    val hAvg = 0.5f * (nL + nR)
                    val vAvg = 0.5f * (nU + nD)
                    val diagAvg = 0.25f * (
                        normAt(xM, yM) + normAt(xP, yM) +
                            normAt(xM, yP) + normAt(xP, yP)
                        )
                    // Edge-directed green interpolation prevents zipper artifacts at 100% zoom
                    val dh = abs(nL - nR)
                    val dv = abs(nU - nD)
                    val gEdge = when {
                        dh < dv * 0.85f -> hAvg
                        dv < dh * 0.85f -> vAvg
                        else -> 0.5f * (hAvg + vAvg)
                    }

                    val rRaw: Float
                    val gRaw: Float
                    val bRaw: Float
                    when (RawHdrProcessor.cfaChannelIndex(x, y, cfa)) {
                        0 -> { rRaw = c; gRaw = gEdge; bRaw = diagAvg }
                        1 -> { rRaw = hAvg; gRaw = c; bRaw = vAvg }
                        2 -> { rRaw = vAvg; gRaw = c; bRaw = hAvg }
                        else -> { rRaw = diagAvg; gRaw = gEdge; bRaw = c }
                    }

                    val (wr, wg, wb) = ColorScience.applyHighlightSafeWb(rRaw, gRaw, bRaw, wbGains)
                    val (lr, lg, lb) = ColorScience.applyMatrix3x3(camTo709, wr, wg, wb)

                    val mr = ColorScience.toneMapChannel(lr, settings.toneMapper)
                    val mg = ColorScience.toneMapChannel(lg, settings.toneMapper)
                    val mb = ColorScience.toneMapChannel(lb, settings.toneMapper)

                    var rOut = ColorScience.linearToRec709(mr)
                    var gOut = ColorScience.linearToRec709(mg)
                    var bOut = ColorScience.linearToRec709(mb)

                    val (vr, vg, vb) = ColorScience.applyPunchyVividLook(rOut, gOut, bOut)
                    rOut = vr
                    gOut = vg
                    bOut = vb

                    if (useLut && activeLut != null) {
                        val (tr, tg, tb) = sampleLut(activeLut, rOut, gOut, bOut)
                        rOut += (tr - rOut) * lutMix
                        gOut += (tg - gOut) * lutMix
                        bOut += (tb - bOut) * lutMix
                    }

                    val (cr, cg, cb) = ColorScience.applyLookContrastSaturation(
                        rOut, gOut, bOut,
                        settings.lookContrast,
                        settings.lookSaturation,
                    )

                    pixels[rowOff + x] = Color.rgb(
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

        ParallelExec.parallelRows(h) { yStart, yEnd ->
            for (y in yStart until yEnd) {
                val rowStart = y * w
                val rowEnd = rowStart + w
                for (i in rowStart until rowEnd) {
                    val idx = i * 3
                    val mr = ColorScience.toneMapChannel(rgb[idx + 0], settings.toneMapper)
                    val mg = ColorScience.toneMapChannel(rgb[idx + 1], settings.toneMapper)
                    val mb = ColorScience.toneMapChannel(rgb[idx + 2], settings.toneMapper)

                    var rOut = ColorScience.linearToRec709(mr)
                    var gOut = ColorScience.linearToRec709(mg)
                    var bOut = ColorScience.linearToRec709(mb)

                    val (vr, vg, vb) = ColorScience.applyPunchyVividLook(rOut, gOut, bOut)
                    rOut = vr
                    gOut = vg
                    bOut = vb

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
