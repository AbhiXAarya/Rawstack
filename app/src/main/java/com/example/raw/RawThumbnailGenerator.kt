package com.example.raw

import android.graphics.Bitmap
import android.graphics.Color
import com.example.data.ToneMapperMode
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * Generates a fast square preview Bitmap from a linear radiance buffer for the camera
 * viewfinder's bottom-left gallery thumbnail slot.
 */
object RawThumbnailGenerator {

    fun renderSquareThumbnail(
        stacked: StackedHdrResult,
        toneMapper: ToneMapperMode,
        outSize: Int = 144,
    ): Bitmap {
        val w = stacked.width
        val h = stacked.height
        val rgb = stacked.linearRadianceRgb
        val side = minOf(w, h)
        val startX = (w - side) / 2
        val startY = (h - side) / 2
        val out = IntArray(outSize * outSize)

        for (dy in 0 until outSize) {
            val sy = startY + (dy * side) / outSize
            for (dx in 0 until outSize) {
                val sx = startX + (dx * side) / outSize
                val idx = (sy * w + sx) * 3
                val r = max(0f, rgb[idx])
                val g = max(0f, rgb[idx + 1])
                val b = max(0f, rgb[idx + 2])

                val (mr, mg, mb) = when (toneMapper) {
                    ToneMapperMode.ACES_FILMIC -> Triple(
                        acesScalar(r),
                        acesScalar(g),
                        acesScalar(b),
                    )
                    else -> Triple(
                        agxScalar(r),
                        agxScalar(g),
                        agxScalar(b),
                    )
                }
                out[dy * outSize + dx] = Color.rgb(
                    (linearToSrgb(mr) * 255f).roundToInt().coerceIn(0, 255),
                    (linearToSrgb(mg) * 255f).roundToInt().coerceIn(0, 255),
                    (linearToSrgb(mb) * 255f).roundToInt().coerceIn(0, 255),
                )
            }
        }
        val bmp = Bitmap.createBitmap(outSize, outSize, Bitmap.Config.ARGB_8888)
        bmp.setPixels(out, 0, outSize, 0, 0, outSize, outSize)
        return bmp
    }

    private fun acesScalar(x: Float): Float {
        val a = x * (x + 0.0245786f) - 0.000090537f
        val b = x * (0.983729f * x + 0.4329510f) + 0.238081f
        return (a / max(0.0001f, b)).coerceIn(0f, 1f)
    }

    private fun agxScalar(x: Float): Float {
        val v = max(1e-6f, x)
        val logVal = (ln(v) / ln(2f) + 12.47393f) / (4.026069f + 12.47393f)
        val t = logVal.coerceIn(0f, 1f)
        val s = t * t * (3f - 2f * t)
        return s.pow(2.2f).coerceIn(0f, 1f)
    }

    private fun linearToSrgb(c: Float): Float {
        val cl = c.coerceIn(0f, 1f)
        return if (cl <= 0.0031308f) cl * 12.92f
        else 1.055f * cl.pow(1f / 2.4f) - 0.055f
    }
}
