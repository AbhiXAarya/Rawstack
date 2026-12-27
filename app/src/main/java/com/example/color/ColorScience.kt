package com.example.color

import com.example.data.ToneMapperMode
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/**
 * Color science helpers for accurate sensor-to-Rec.709 conversion, Kelvin/Tint white balance,
 * and highlight-safe desaturation that prevents clipped RAW highlights from turning pink/magenta.
 */
object ColorScience {

    // D65 XYZ -> Linear Rec.709 / sRGB primary matrix (row-major)
    private val XYZ_TO_REC709 = floatArrayOf(
         3.2404542f, -1.5371385f, -0.4985314f,
        -0.9692660f,  1.8760108f,  0.0415560f,
         0.0556434f, -0.2040259f,  1.0572252f,
    )

    /**
     * Converts correlated color temperature (2500K–9000K) and green↔magenta tint (-50..+50)
     * into linear RGB white-balance channel multipliers normalized so G = 1.0.
     * Uses Tanner Helland's blackbody curve approximation blended relative to 5500K daylight.
     */
    fun kelvinTintToWbGains(kelvin: Int, tint: Float): FloatArray {
        val temp = (kelvin.coerceIn(2500, 9000)) / 100.0
        val rRef: Double
        val gRef: Double
        val bRef: Double

        if (temp <= 66.0) {
            rRef = 255.0
            gRef = (99.4708025861 * ln(temp) - 161.1195681661).coerceIn(1.0, 255.0)
            bRef = if (temp <= 19.0) 1.0
            else (138.5177312231 * ln(temp - 10.0) - 305.0447927307).coerceIn(1.0, 255.0)
        } else {
            rRef = (329.698727446 * (temp - 60.0).pow(-0.1332047592)).coerceIn(1.0, 255.0)
            gRef = (288.1221695283 * (temp - 60.0).pow(-0.0755148492)).coerceIn(1.0, 255.0)
            bRef = 255.0
        }

        // Convert display reference to linear ratios normalized to G=1.0
        val rLin = (rRef / 255.0).pow(2.2)
        val gLin = (gRef / 255.0).pow(2.2)
        val bLin = (bRef / 255.0).pow(2.2)

        // Tint shifts green relative to R/B: negative = greener, positive = warmer/magenta
        val tintScale = (1.0 + (tint.coerceIn(-50f, 50f) / 100.0) * 0.45).toFloat()

        // Invert illuminant color to compute neutralizing white-balance gains
        val rGain = ((gLin / rLin) * tintScale).toFloat().coerceIn(0.65f, 3.2f)
        val bGain = ((gLin / bLin) * tintScale).toFloat().coerceIn(0.65f, 3.2f)
        return floatArrayOf(rGain, 1.0f, bGain)
    }

    /**
     * Safely converts Camera2/DNG `AsShotNeutral` [r, g, b] into normalized WB gains [rG, 1f, bG].
     * Protects against zero/NaN/inverted HAL values that otherwise trigger severe pink casts.
     */
    fun safeWbGainsFromNeutral(asShotNeutral: FloatArray): FloatArray {
        val rn = if (asShotNeutral.isNotEmpty() && asShotNeutral[0].isFinite() && asShotNeutral[0] > 0.05f) {
            asShotNeutral[0]
        } else 0.56f
        val gn = if (asShotNeutral.size > 1 && asShotNeutral[1].isFinite() && asShotNeutral[1] > 0.05f) {
            asShotNeutral[1]
        } else 1.0f
        val bn = if (asShotNeutral.size > 2 && asShotNeutral[2].isFinite() && asShotNeutral[2] > 0.05f) {
            asShotNeutral[2]
        } else 0.64f

        val rGain = (gn / rn).coerceIn(0.75f, 2.8f)
        val bGain = (gn / bn).coerceIn(0.75f, 2.8f)
        return floatArrayOf(rGain, 1.0f, bGain)
    }

    /**
     * Derives a normalized camera-RGB -> linear Rec.709 3x3 row-major matrix from DNG ColorMatrix1.
     * Falls back cleanly to identity if ColorMatrix1 is degenerate/singular.
     */
    fun buildCameraToRec709Matrix(colorMatrix1: FloatArray): FloatArray {
        if (colorMatrix1.size < 9) return identity3x3()
        val invCm = invert3x3(colorMatrix1) ?: return identity3x3()
        val product = mul3x3(XYZ_TO_REC709, invCm)
        // Row-normalize so neutral [1,1,1] stays perfectly neutral (prevents pink/green cast!)
        val out = FloatArray(9)
        for (row in 0 until 3) {
            val sum = product[row * 3] + product[row * 3 + 1] + product[row * 3 + 2]
            if (!sum.isFinite() || abs(sum) < 0.05f) return identity3x3()
            out[row * 3 + 0] = product[row * 3 + 0] / sum
            out[row * 3 + 1] = product[row * 3 + 1] / sum
            out[row * 3 + 2] = product[row * 3 + 2] / sum
        }
        return out
    }

    /**
     * Highlight-safe WB application: smoothly rolls saturated sensor pixels toward neutral white
     * so clipped skies/lamps never turn bright pink or magenta after multiplying R & B gains.
     */
    fun applyHighlightSafeWb(
        rRaw: Float,
        gRaw: Float,
        bRaw: Float,
        wbGains: FloatArray,
    ): Triple<Float, Float, Float> {
        val rawMax = max(rRaw, max(gRaw, bRaw))
        val r = rRaw * wbGains[0]
        val g = gRaw * wbGains[1]
        val b = bRaw * wbGains[2]
        if (rawMax >= 0.88f) {
            // Smoothly pull clipped regions toward their maximum balanced neutral luminance
            val t = ((rawMax - 0.88f) / 0.12f).coerceIn(0f, 1f)
            val blend = t * t * (3f - 2f * t)
            val peak = max(g, min(r, b))
            return Triple(
                r + (peak - r) * blend,
                g + (peak - g) * blend,
                b + (peak - b) * blend,
            )
        }
        return Triple(r, g, b)
    }

    fun applyMatrix3x3(m: FloatArray, r: Float, g: Float, b: Float): Triple<Float, Float, Float> {
        val ro = max(0f, m[0] * r + m[1] * g + m[2] * b)
        val go = max(0f, m[3] * r + m[4] * g + m[5] * b)
        val bo = max(0f, m[6] * r + m[7] * g + m[8] * b)
        return Triple(ro, go, bo)
    }

    fun toneMapChannel(x: Float, mode: ToneMapperMode): Float {
        val v = max(0f, x)
        return when (mode) {
            ToneMapperMode.ACES_FILMIC -> {
                val a = v * (v + 0.0245786f) - 0.000090537f
                val b = v * (0.983729f * v + 0.4329510f) + 0.238081f
                (a / max(0.0001f, b)).coerceIn(0f, 1f)
            }
            ToneMapperMode.LINEAR -> v.coerceIn(0f, 1f)
            else -> {
                // AgX log-sigmoid approximation
                val lv = (ln(max(1e-6f, v)) / ln(2f) + 12.47393f) / (4.026069f + 12.47393f)
                val t = lv.coerceIn(0f, 1f)
                val s = t * t * (3f - 2f * t)
                s.pow(2.2f).coerceIn(0f, 1f)
            }
        }
    }

    /**
     * Standard Rec.709 OETF transfer function (linear -> display-referred [0..1]).
     */
    fun linearToRec709(c: Float): Float {
        val cl = c.coerceIn(0f, 1f)
        return if (cl < 0.018f) 4.5f * cl else 1.099f * cl.pow(0.45f) - 0.099f
    }

    fun linearToSrgb(c: Float): Float {
        val cl = c.coerceIn(0f, 1f)
        return if (cl <= 0.0031308f) cl * 12.92f else 1.055f * cl.pow(1f / 2.4f) - 0.055f
    }

    fun identity3x3(): FloatArray = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

    private fun mul3x3(a: FloatArray, b: FloatArray): FloatArray {
        val out = FloatArray(9)
        for (r in 0 until 3) {
            for (c in 0 until 3) {
                out[r * 3 + c] = a[r * 3 + 0] * b[0 * 3 + c] +
                    a[r * 3 + 1] * b[1 * 3 + c] +
                    a[r * 3 + 2] * b[2 * 3 + c]
            }
        }
        return out
    }

    private fun invert3x3(m: FloatArray): FloatArray? {
        val a = m[0]; val b = m[1]; val c = m[2]
        val d = m[3]; val e = m[4]; val f = m[5]
        val g = m[6]; val h = m[7]; val i = m[8]
        val det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
        if (!det.isFinite() || abs(det) < 1e-6f) return null
        val inv = 1f / det
        return floatArrayOf(
            (e * i - f * h) * inv,
            (c * h - b * i) * inv,
            (b * f - c * e) * inv,
            (f * g - d * i) * inv,
            (a * i - c * g) * inv,
            (c * d - a * f) * inv,
            (d * h - e * g) * inv,
            (b * g - a * h) * inv,
            (a * e - b * d) * inv,
        )
    }
}
