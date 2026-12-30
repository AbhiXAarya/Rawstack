package com.example.raw

import android.graphics.Bitmap
import android.graphics.Color
import com.example.color.ColorScience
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
        val rgb = stacked.linearRadianceRgb
        if (rgb.isEmpty() || stacked.width <= 0 || stacked.height <= 0) {
            return renderSquareThumbnailFromBayer(stacked, toneMapper, outSize)
        }
        val w = stacked.width
        val h = stacked.height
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
                    ToneMapperMode.ACES_FILMIC -> ColorScience.acesToneMapRgb(r, g, b)
                    ToneMapperMode.AGX_PUNCHY -> ColorScience.agxToneMapRgb(r, g, b, punchy = true)
                    ToneMapperMode.CINEMA -> ColorScience.cinemaToneMapRgb(r, g, b)
                    ToneMapperMode.NATURAL -> ColorScience.naturalToneMapRgb(r, g, b)
                    ToneMapperMode.VIBRANT -> ColorScience.vibrantToneMapRgb(r, g, b)
                    else -> ColorScience.agxToneMapRgb(r, g, b, punchy = false)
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

    private fun renderSquareThumbnailFromBayer(
        stacked: StackedHdrResult,
        toneMapper: ToneMapperMode,
        outSize: Int,
    ): Bitmap {
        val w = stacked.bayerWidth
        val h = stacked.bayerHeight
        val bayer = stacked.bayer12Bit
        val out = IntArray(outSize * outSize)
        if (w < 4 || h < 4 || bayer.size < w * h) {
            val bmp = Bitmap.createBitmap(outSize, outSize, Bitmap.Config.ARGB_8888)
            bmp.setPixels(out, 0, outSize, 0, 0, outSize, outSize)
            return bmp
        }
        val meta = stacked.metadata
        val cfa = meta.cfaPattern and 3
        val bl = meta.blackLevel
        val wl = meta.whiteLevel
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
        val postRawGain = (meta.postRawSensitivityBoost / 100f).coerceIn(1.0f, 4.0f)
        val side = minOf(w, h)
        val startX = ((w - side) / 2) and -2
        val startY = ((h - side) / 2) and -2

        fun norm(sx: Int, sy: Int): Float {
            val ch = (((sy and 1) shl 1) or (sx and 1)) xor cfa
            val raw = (bayer[sy * w + sx].toInt() and 0xFFFF).toFloat()
            val blCh = bl[ch]
            return ((raw - blCh) / max(1f, wl - blCh)).coerceIn(0f, 1f)
        }

        for (dy in 0 until outSize) {
            val sy = (startY + ((dy * side) / outSize) and -2).coerceIn(0, h - 2)
            for (dx in 0 until outSize) {
                val sx = (startX + ((dx * side) / outSize) and -2).coerceIn(0, w - 2)
                var rRaw = 0f; var gRaw = 0f; var bRaw = 0f
                for (oy in 0..1) {
                    for (ox in 0..1) {
                        val v = norm(sx + ox, sy + oy)
                        when (((oy shl 1) or ox) xor cfa) {
                            0 -> rRaw = v
                            3 -> bRaw = v
                            else -> gRaw += v * 0.5f
                        }
                    }
                }
                val (wr, wg, wb) = ColorScience.applyHighlightSafeWb(rRaw, gRaw, bRaw, wbGains)
                val (lr0, lg0, lb0) = ColorScience.applyMatrix3x3(camTo709, wr, wg, wb)
                val lr = max(0f, lr0 * postRawGain)
                val lg = max(0f, lg0 * postRawGain)
                val lb = max(0f, lb0 * postRawGain)
                val (mr, mg, mb) = when (toneMapper) {
                    ToneMapperMode.ACES_FILMIC -> ColorScience.acesToneMapRgb(lr, lg, lb)
                    ToneMapperMode.AGX_PUNCHY -> ColorScience.agxToneMapRgb(lr, lg, lb, punchy = true)
                    ToneMapperMode.CINEMA -> ColorScience.cinemaToneMapRgb(lr, lg, lb)
                    ToneMapperMode.NATURAL -> ColorScience.naturalToneMapRgb(lr, lg, lb)
                    ToneMapperMode.VIBRANT -> ColorScience.vibrantToneMapRgb(lr, lg, lb)
                    else -> ColorScience.agxToneMapRgb(lr, lg, lb, punchy = false)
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

    private fun linearToSrgb(c: Float): Float {
        val cl = c.coerceIn(0f, 1f)
        return if (cl <= 0.0031308f) cl * 12.92f
        else 1.055f * cl.pow(1f / 2.4f) - 0.055f
    }
}
