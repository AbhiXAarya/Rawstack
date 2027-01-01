package com.example.video

import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.pow

/**
 * Pure-Kotlin exact color-science constants and math for **ARRI LogC3 (V3, EI 800)**
 * and **ARRI Wide Gamut 3 (AWG3)** wide-gamut video encoding.
 *
 * Pipeline (single-pass on GPU for 10-bit HLG10 input):
 *   1. ITU-R BT.2100 inverse HLG OETF (`E'` -> scene-referred linear light `E`)
 *   2. Reference-white exposure alignment (`1.0 / inverseHlgOetf(0.75) ≈ 3.77416f`):
 *      - HLG 18% gray (`E'≈0.38`) -> LogC3 `~0.391` (matches official ARRI EI 800)
 *      - HLG diffuse white (`E'=0.75`) -> LogC3 `~0.571` (matches official ARRI EI 800)
 *      - HLG peak highlight (`E'=1.00`) -> LogC3 `~0.712` (clean highlight headroom)
 *   3. Exact 3×3 chromaticity matrix (`BT.2020 -> AWG3`, or `BT.709 -> AWG3` on SDR fallback)
 *   4. Official ARRI LogC3 (V3, EI 800) piecewise transfer function
 */
object LogC3ColorSpace {

    // Official ARRI LogC3 (V3, EI 800) encoding constants
    const val LOGC3_CUT = 0.010591f
    const val LOGC3_A = 5.555556f
    const val LOGC3_B = 0.052272f
    const val LOGC3_C = 0.247190f
    const val LOGC3_D = 0.385537f
    const val LOGC3_E = 5.367655f
    const val LOGC3_F = 0.092809f

    // Official ITU-R BT.2100 HLG OETF constants
    const val HLG_A = 0.17883277f
    const val HLG_B = 0.28466892f // 1 - 4a
    const val HLG_C = 0.55991073f // 0.5 - a * ln(4a)

    // Aligns BT.2408 HLG reference diffuse white (E'=0.75) to scene-linear 1.0 (LogC3 ≈ 0.571)
    const val HLG_WHITE_TO_LINEAR_SCALE = 3.77416f

    // Row-major 3×3 Normalised Primary Matrix: ARRI Wide Gamut 3 (AWG3) -> CIE XYZ (D65)
    private val AWG3_TO_XYZ = floatArrayOf(
        0.638008f, 0.214704f, 0.097744f,
        0.291954f, 0.823841f, -0.115795f,
        0.002798f, -0.067034f, 1.153294f,
    )

    // Row-major 3×3 Normalised Primary Matrix: ITU-R BT.2020 -> CIE XYZ (D65)
    private val BT2020_TO_XYZ = floatArrayOf(
        0.636958f, 0.144617f, 0.168881f,
        0.262700f, 0.677998f, 0.059302f,
        0.000000f, 0.028073f, 1.060985f,
    )

    // Row-major 3×3 Normalised Primary Matrix: ITU-R BT.709 -> CIE XYZ (D65)
    private val BT709_TO_XYZ = floatArrayOf(
        0.412391f, 0.357584f, 0.180481f,
        0.212639f, 0.715169f, 0.072192f,
        0.019331f, 0.119195f, 0.950532f,
    )

    private val XYZ_TO_AWG3: FloatArray = invert3x3(AWG3_TO_XYZ)

    /** Exact row-major 3×3 matrix converting linear BT.2020 RGB -> linear ARRI Wide Gamut 3 RGB. */
    val BT2020_TO_AWG3_ROW_MAJOR: FloatArray = multiply3x3(XYZ_TO_AWG3, BT2020_TO_XYZ)

    /** Exact row-major 3×3 matrix converting linear BT.709 RGB -> linear ARRI Wide Gamut 3 RGB. */
    val BT709_TO_AWG3_ROW_MAJOR: FloatArray = multiply3x3(XYZ_TO_AWG3, BT709_TO_XYZ)

    /** Column-major version for OpenGL `glUniformMatrix3fv(..., transpose = false, ...)`. */
    val BT2020_TO_AWG3_GL: FloatArray = transpose3x3(BT2020_TO_AWG3_ROW_MAJOR)

    /** Column-major version for OpenGL `glUniformMatrix3fv(..., transpose = false, ...)`. */
    val BT709_TO_AWG3_GL: FloatArray = transpose3x3(BT709_TO_AWG3_ROW_MAJOR)

    /** ITU-R BT.2100 inverse HLG OETF (`E' ∈ [0, 1]` -> scene-referred linear `E ∈ [0, 1]`). */
    fun inverseHlgOetf(signal: Float): Float {
        val e = signal.coerceIn(0f, 1f).toDouble()
        return if (e <= 0.5) {
            ((e * e) / 3.0).toFloat()
        } else {
            ((exp((e - HLG_C.toDouble()) / HLG_A.toDouble()) + HLG_B.toDouble()) / 12.0).toFloat()
        }
    }

    /** Approximate BT.709 SDR inverse EOTF (for fallback when HAL rejects HLG10). */
    fun inverseSdrOetf(signal: Float): Float {
        val s = signal.coerceIn(0f, 1f).toDouble()
        return if (s < 0.081) (s / 4.5).toFloat() else ((s + 0.099) / 1.099).pow(1.0 / 0.45).toFloat()
    }

    /** Official ARRI LogC3 (V3, EI 800) encoding from linear scene-referred `x` -> `[0, 1]`. */
    fun encodeLogC3(linearX: Float): Float {
        val x = linearX.coerceAtLeast(0f)
        val y = if (x > LOGC3_CUT) {
            LOGC3_C * log10((LOGC3_A * x + LOGC3_B).toDouble()).toFloat() + LOGC3_D
        } else {
            LOGC3_E * x + LOGC3_F
        }
        return y.coerceIn(0f, 1f)
    }

    /** Transforms an RGB triplet using a row-major 3×3 matrix. */
    fun applyMatrixRowMajor(m: FloatArray, r: Float, g: Float, b: Float): FloatArray = floatArrayOf(
        m[0] * r + m[1] * g + m[2] * b,
        m[3] * r + m[4] * g + m[5] * b,
        m[6] * r + m[7] * g + m[8] * b,
    )

    private fun transpose3x3(m: FloatArray): FloatArray = floatArrayOf(
        m[0], m[3], m[6],
        m[1], m[4], m[7],
        m[2], m[5], m[8],
    )

    private fun multiply3x3(a: FloatArray, b: FloatArray): FloatArray {
        val out = FloatArray(9)
        for (r in 0 until 3) {
            for (c in 0 until 3) {
                out[r * 3 + c] =
                    a[r * 3 + 0] * b[0 * 3 + c] +
                    a[r * 3 + 1] * b[1 * 3 + c] +
                    a[r * 3 + 2] * b[2 * 3 + c]
            }
        }
        return out
    }

    private fun invert3x3(m: FloatArray): FloatArray {
        val a00 = m[0].toDouble(); val a01 = m[1].toDouble(); val a02 = m[2].toDouble()
        val a10 = m[3].toDouble(); val a11 = m[4].toDouble(); val a12 = m[5].toDouble()
        val a20 = m[6].toDouble(); val a21 = m[7].toDouble(); val a22 = m[8].toDouble()

        val c00 = a11 * a22 - a12 * a21
        val c01 = -(a10 * a22 - a12 * a20)
        val c02 = a10 * a21 - a11 * a20
        val c10 = -(a01 * a22 - a02 * a21)
        val c11 = a00 * a22 - a02 * a20
        val c12 = -(a00 * a21 - a01 * a20)
        val c20 = a01 * a12 - a02 * a11
        val c21 = -(a00 * a12 - a02 * a10)
        val c22 = a00 * a11 - a01 * a10

        val det = a00 * c00 + a01 * c01 + a02 * c02
        val invDet = if (kotlin.math.abs(det) > 1e-12) 1.0 / det else 1.0
        return floatArrayOf(
            (c00 * invDet).toFloat(), (c10 * invDet).toFloat(), (c20 * invDet).toFloat(),
            (c01 * invDet).toFloat(), (c11 * invDet).toFloat(), (c21 * invDet).toFloat(),
            (c02 * invDet).toFloat(), (c12 * invDet).toFloat(), (c22 * invDet).toFloat(),
        )
    }
}
