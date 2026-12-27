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
import kotlin.math.floor
import kotlin.math.roundToInt

data class JpegExportResult(
    val displayName: String,
    val uriString: String,
    val fileSizeBytes: Long,
    val width: Int,
    val height: Int,
)

/**
 * High-quality JPEG (quality = 98) exporter for Burst HDR stacks & Photo captures.
 * Renders linear Rec.709 radiance through the active AgX / ACES tone mapper,
 * optional 33³ `.cube` 3D LUT, and writes directly to MediaStore (`DCIM/RawStackHDR`).
 */
object JpegExporter {

    fun exportToMediaStore(
        context: Context,
        stacked: StackedHdrResult,
        settings: SensorSettings,
        activeLut: CubeLut3D?,
        quality: Int = 100,
    ): Result<JpegExportResult> = runCatching {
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

                    // Universal punchy vivid Rec.709 polish (skin-safe vibrance + subtle S-curve)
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

                    // Apply 2D Look Drag Pad Contrast & Saturation identically to RAW -> Rec.709 GPU preview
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

        val baos = ByteArrayOutputStream(w * h)
        bmp.compress(Bitmap.CompressFormat.JPEG, quality.coerceIn(90, 100), baos)
        val bytes = baos.toByteArray()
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
        )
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
