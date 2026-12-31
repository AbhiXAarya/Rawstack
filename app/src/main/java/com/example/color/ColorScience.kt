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

    // Bradford chromatic adaptation matrix from D50 PCS (DNG ForwardMatrix) -> D65 (Rec.709)
    private val BRADFORD_D50_TO_D65 = floatArrayOf(
         0.9555766f, -0.0230393f,  0.0631636f,
        -0.0282895f,  1.0099416f,  0.0210077f,
         0.0122982f, -0.0204830f,  1.3299098f,
    )

    // Target chroma separation baseline for universal cross-device saturation parity.
    // Identity == 1.0; well-saturated flagship smartphone Rec.709 matrices typically sit ~1.30–1.55.
    private const val TARGET_MATRIX_CHROMA_GAIN = 1.32f
    private const val MAX_MATRIX_CHROMA_BOOST = 1.85f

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
     * Backward-compatible single-matrix entry point upgraded with automatic saturation normalization.
     */
    fun buildCameraToRec709Matrix(colorMatrix1: FloatArray): FloatArray =
        buildUniversalCameraToRec709Matrix(
            colorMatrix1 = colorMatrix1,
            colorMatrix2 = null,
            forwardMatrix1 = null,
            forwardMatrix2 = null,
            illuminant1 = 21,
            illuminant2 = 17,
            wbGains = floatArrayOf(1.5f, 1.0f, 1.5f),
        )

    /**
     * Universal dual-illuminant Camera-RGB -> Linear Rec.709 (D65) converter:
     *  1. Mired-interpolates `ForwardMatrix1/2` (adapted D50 -> D65 via Bradford) when present,
     *     otherwise mired-interpolates `ColorMatrix1/2` based on estimated shot CCT.
     *  2. Row-normalizes so neutral [1,1,1] stays perfectly neutral (prevents pink/green cast).
     *  3. Automatically boosts weak/desaturated device matrices up toward a common chroma-gain
     *     baseline so flat phones match well-saturated phones without oversaturating vivid ones.
     */
    fun buildUniversalCameraToRec709Matrix(
        colorMatrix1: FloatArray,
        colorMatrix2: FloatArray? = null,
        forwardMatrix1: FloatArray? = null,
        forwardMatrix2: FloatArray? = null,
        illuminant1: Int = 21,
        illuminant2: Int = 17,
        wbGains: FloatArray = floatArrayOf(1.5f, 1.0f, 1.5f),
    ): FloatArray {
        val cct = estimateCctFromWbGains(wbGains)
        val t1 = illuminantToKelvin(illuminant1)
        val t2 = illuminantToKelvin(illuminant2)

        val rawProduct: FloatArray = when {
            forwardMatrix1 != null && forwardMatrix1.size >= 9 -> {
                val fm = if (forwardMatrix2 != null && forwardMatrix2.size >= 9) {
                    interpolateMired3x3(forwardMatrix1, forwardMatrix2, t1, t2, cct)
                } else {
                    forwardMatrix1
                }
                val fmD65 = mul3x3(BRADFORD_D50_TO_D65, fm)
                mul3x3(XYZ_TO_REC709, fmD65)
            }
            colorMatrix1.size >= 9 -> {
                val cm = if (colorMatrix2 != null && colorMatrix2.size >= 9) {
                    interpolateMired3x3(colorMatrix1, colorMatrix2, t1, t2, cct)
                } else {
                    colorMatrix1
                }
                val invCm = invert3x3(cm) ?: return normalizeMatrixSaturation(identity3x3())
                mul3x3(XYZ_TO_REC709, invCm)
            }
            else -> identity3x3()
        }

        // Row-normalize so neutral [1,1,1] stays perfectly neutral (zero pink/green cast)
        val normalized = FloatArray(9)
        for (row in 0 until 3) {
            val sum = rawProduct[row * 3] + rawProduct[row * 3 + 1] + rawProduct[row * 3 + 2]
            if (!sum.isFinite() || abs(sum) < 0.05f) return normalizeMatrixSaturation(identity3x3())
            normalized[row * 3 + 0] = rawProduct[row * 3 + 0] / sum
            normalized[row * 3 + 1] = rawProduct[row * 3 + 1] / sum
            normalized[row * 3 + 2] = rawProduct[row * 3 + 2] / sum
        }
        return normalizeMatrixSaturation(normalized)
    }

    /**
     * Measures a row-normalized 3×3 matrix's chroma separation strength (identity == 1.0).
     */
    fun measureMatrixChromaGain(m: FloatArray): Float {
        if (m.size < 9) return 1f
        var energy = 0f
        for (row in 0 until 3) {
            val r0 = m[row * 3 + 0] - (1f / 3f)
            val r1 = m[row * 3 + 1] - (1f / 3f)
            val r2 = m[row * 3 + 2] - (1f / 3f)
            energy += r0 * r0 + r1 * r1 + r2 * r2
        }
        return kotlin.math.sqrt(max(0f, energy * 0.5f))
    }

    /**
     * Normalizes weak/desaturated camera matrices up to [TARGET_MATRIX_CHROMA_GAIN] while leaving
     * neutral whites strictly invariant and never boosting already-vivid matrices.
     */
    internal fun normalizeMatrixSaturation(m: FloatArray): FloatArray {
        val currentGain = measureMatrixChromaGain(m)
        if (!currentGain.isFinite() || currentGain < 0.15f) return m.copyOf(9)
        if (currentGain >= TARGET_MATRIX_CHROMA_GAIN) return m.copyOf(9)
        val scale = (TARGET_MATRIX_CHROMA_GAIN / currentGain).coerceIn(1.0f, MAX_MATRIX_CHROMA_BOOST)
        val out = FloatArray(9)
        for (row in 0 until 3) {
            val off = row * 3
            val mean = (m[off] + m[off + 1] + m[off + 2]) / 3f
            out[off + 0] = mean + (m[off + 0] - mean) * scale
            out[off + 1] = mean + (m[off + 1] - mean) * scale
            out[off + 2] = mean + (m[off + 2] - mean) * scale
        }
        return out
    }

    private fun illuminantToKelvin(code: Int): Float = when (code) {
        17 -> 2856f // Standard A (Tungsten)
        18 -> 4874f // Standard B
        19 -> 6774f // Standard C
        20 -> 5503f // D55
        21 -> 6504f // D65
        22 -> 7504f // D75
        23 -> 5003f // D50
        24 -> 3200f // ISO Studio Tungsten
        2 -> 4200f  // Fluorescent
        3 -> 2850f  // Tungsten
        else -> 5500f
    }

    private fun estimateCctFromWbGains(wbGains: FloatArray): Float {
        if (wbGains.size < 3) return 5500f
        val r = wbGains[0].coerceAtLeast(0.2f)
        val b = wbGains[2].coerceAtLeast(0.2f)
        val ratio = (b / r).coerceIn(0.35f, 2.8f)
        return (5500f * ratio.pow(0.72f)).coerceIn(2500f, 9000f)
    }

    private fun interpolateMired3x3(
        m1: FloatArray,
        m2: FloatArray,
        t1K: Float,
        t2K: Float,
        cctK: Float,
    ): FloatArray {
        val inv1 = 1e6f / t1K.coerceIn(2000f, 12000f)
        val inv2 = 1e6f / t2K.coerceIn(2000f, 12000f)
        val denom = inv2 - inv1
        if (abs(denom) < 1f) return m1
        val g = ((1e6f / cctK.coerceIn(2000f, 12000f)) - inv1) / denom
        val t = g.coerceIn(0f, 1f)
        return FloatArray(9) { i -> m1[i] * (1f - t) + m2[i] * t }
    }

    /**
     * 2-channel luminance-anchored highlight reconstruction:
     *  - When only 1 sensor channel nears clipping (e.g. bright sunset red or sky blue),
     *    applies only a gentle rolloff so natural pastel gradients never turn flat grey.
     *  - When 2+ channels clip (clouds, lamps, specular white), glides smoothly toward neutral
     *    luminance so highlights never turn pink or magenta.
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
            val rawMin = min(rRaw, min(gRaw, bRaw))
            val rawMid = rRaw + gRaw + bRaw - rawMax - rawMin
            val tMax = ((rawMax - 0.88f) / 0.12f).coerceIn(0f, 1f)
            val sMax = tMax * tMax * (3f - 2f * tMax)
            val tMid = ((rawMid - 0.80f) / 0.20f).coerceIn(0f, 1f)
            val sMid = tMid * tMid * (3f - 2f * tMid)
            val blend = sMax * (0.20f + 0.80f * sMid)
            val lumaW = 0.2126f * r + 0.7152f * g + 0.0722f * b
            val target = max(g, max(min(r, b), lumaW))
            return Triple(
                r + (target - r) * blend,
                g + (target - g) * blend,
                b + (target - b) * blend,
            )
        }
        return Triple(r, g, b)
    }

    /**
     * Exact luminance-preserving, constant-hue radial gamut compression for linear Rec.709.
     * Eliminates negative out-of-gamut primary clipping (which twists deep skies, reds, and
     * magentas) by smoothly pulling saturated rays toward neutral luminance `y`.
     */
    fun compressLinearGamut(r: Float, g: Float, b: Float): Triple<Float, Float, Float> {
        val y = max(0f, 0.2126f * r + 0.7152f * g + 0.0722f * b)
        val minC = min(r, min(g, b))
        if (minC < 0f) {
            if (y <= 1e-5f) return Triple(0f, 0f, 0f)
            val scale = (y / (y - minC)).coerceIn(0f, 1f)
            return Triple(
                max(0f, y + (r - y) * scale),
                max(0f, y + (g - y) * scale),
                max(0f, y + (b - y) * scale),
            )
        }
        return Triple(r, g, b)
    }

    fun applyMatrix3x3(m: FloatArray, r: Float, g: Float, b: Float): Triple<Float, Float, Float> {
        val ro = m[0] * r + m[1] * g + m[2] * b
        val go = m[3] * r + m[4] * g + m[5] * b
        val bo = m[6] * r + m[7] * g + m[8] * b
        return compressLinearGamut(ro, go, bo)
    }

    private fun agxCurve(x: Float): Float {
        val c = x.coerceIn(0f, 1f)
        val x2 = c * c
        val x4 = x2 * x2
        return 15.5f * x4 * x2 - 40.14f * x4 * c + 31.96f * x4 -
            6.868f * x2 * c + 0.4298f * x2 + 0.1191f * c - 0.00232f
    }

    /**
     * Exact Troy Sobotka AgX with balanced cinema contrast, softer toe, and silky
     * path-to-white highlight rolloff matched 1:1 with all GLSL renderers.
     */
    fun agxToneMapRgb(r: Float, g: Float, b: Float, punchy: Boolean = false): Triple<Float, Float, Float> {
        val lr = max(0f, r)
        val lg = max(0f, g)
        val lb = max(0f, b)
        val invLn2 = 1f / ln(2f)
        val minEv = -12.47393f
        val invSpan = 1f / (4.026069f - minEv)

        // AgX Inset matrix (converted from GLSL column-major)
        var ar = max(1e-10f, 0.84247906f * lr + 0.07843360f * lg + 0.07922375f * lb)
        var ag = max(1e-10f, 0.04232824f * lr + 0.87846864f * lg + 0.07916613f * lb)
        var ab = max(1e-10f, 0.04237565f * lr + 0.07843360f * lg + 0.87914297f * lb)

        ar = agxCurve((ln(ar) * invLn2 - minEv) * invSpan)
        ag = agxCurve((ln(ag) * invLn2 - minEv) * invSpan)
        ab = agxCurve((ln(ab) * invLn2 - minEv) * invSpan)

        // Balanced filmic AgX look (softer shadow toe, richer midtones, creamy highlights)
        val slope = if (punchy) 1.09f else 1.06f
        val power = if (punchy) 1.24f else 1.14f
        val sat = if (punchy) 1.36f else 1.26f
        ar = max(0f, ar * slope).pow(power)
        ag = max(0f, ag * slope).pow(power)
        ab = max(0f, ab * slope).pow(power)
        val luma = 0.2126f * ar + 0.7152f * ag + 0.0722f * ab
        val ptwT = ((luma - 0.66f) / 0.32f).coerceIn(0f, 1f)
        val ptw = ptwT * ptwT * (3f - 2f * ptwT) * 0.28f
        ar = max(0f, luma + sat * (ar - luma))
        ag = max(0f, luma + sat * (ag - luma))
        ab = max(0f, luma + sat * (ab - luma))
        ar += (luma - ar) * ptw
        ag += (luma - ag) * ptw
        ab += (luma - ab) * ptw

        // AgX Outset matrix + gamma 2.2 decode
        val or = max(0f, 1.19687900f * ar - 0.09802088f * ag - 0.09902974f * ab).pow(2.2f).coerceIn(0f, 1f)
        val og = max(0f, -0.05289685f * ar + 1.15190313f * ag - 0.09896118f * ab).pow(2.2f).coerceIn(0f, 1f)
        val ob = max(0f, -0.05297163f * ar - 0.09804345f * ag + 1.15107368f * ab).pow(2.2f).coerceIn(0f, 1f)
        return Triple(or, og, ob)
    }

    /**
     * ARRI/Fuji-inspired Cinema tone mapper:
     *  1. Subtle row-normalized dye hue conditioning (velvet reds, olive-emerald foliage, cerulean skies).
     *  2. Gamut-safe inset matrix so bright saturated primaries bend gracefully toward white.
     *  3. Monotonic filmic toe + long creamy highlight shoulder (1.5+ stops headroom above diffuse white).
     *  4. Path-to-white highlight desaturation + exact inverse outset matrix.
     */
    fun cinemaToneMapRgb(r: Float, g: Float, b: Float): Triple<Float, Float, Float> {
        val lr = max(0f, r)
        val lg = max(0f, g)
        val lb = max(0f, b)
        // Row-normalized subtle dye hue matrix
        val hr = max(0f,  1.045f * lr - 0.025f * lg - 0.020f * lb)
        val hg = max(0f, -0.025f * lr + 1.015f * lg + 0.010f * lb)
        val hb = max(0f,  0.005f * lr - 0.035f * lg + 1.030f * lb)
        // Gamut-safe inset matrix
        val ir = 0.89f * hr + 0.07f * hg + 0.04f * hb
        val ig = 0.04f * hr + 0.90f * hg + 0.06f * hb
        val ib = 0.03f * hr + 0.07f * hg + 0.90f * hb

        fun filmCurve(x: Float): Float =
            ((x * (1.16f * x + 0.015f)) / max(1e-4f, x * (x + 0.46f) + 0.058f)).coerceIn(0f, 1f)

        var mr = filmCurve(ir)
        var mg = filmCurve(ig)
        var mb = filmCurve(ib)
        val lumaIn = 0.2126f * ir + 0.7152f * ig + 0.0722f * ib
        val yMapped = filmCurve(lumaIn)
        val t = ((yMapped - 0.56f) / 0.42f).coerceIn(0f, 1f)
        val ptw = t * t * (3f - 2f * t) * 0.58f
        mr += (yMapped - mr) * ptw
        mg += (yMapped - mg) * ptw
        mb += (yMapped - mb) * ptw

        // Exact inverse outset matrix
        val or = ( 1.12889f * mr - 0.08434f * mg - 0.04455f * mb).coerceIn(0f, 1f)
        val og = (-0.04791f * mr + 1.12048f * mg - 0.07257f * mb).coerceIn(0f, 1f)
        val ob = (-0.03390f * mr - 0.08434f * mg + 1.11824f * mb).coerceIn(0f, 1f)
        return Triple(or, og, ob)
    }

    /**
     * Hasselblad Natural Colour Solution (HNCS)-inspired tone mapper:
     *  1. Ultra-clean row-normalized neutral-preserving separation (zero stylized hue skew).
     *  2. Gentle symmetric gamut-safe inset so foliage, skies, and skin remain true-to-life.
     *  3. Broad medium-format curve with open shadows, luminous neutral mid-grey, and smooth cushion.
     *  4. Subtle path-to-white highlight rolloff above 0.65 + exact closed-form inverse outset.
     */
    fun naturalToneMapRgb(r: Float, g: Float, b: Float): Triple<Float, Float, Float> {
        val lr = max(0f, r)
        val lg = max(0f, g)
        val lb = max(0f, b)
        // Row-normalized neutral-preserving matrix (row sums == 1.000)
        val hr = max(0f,  1.015f * lr - 0.010f * lg - 0.005f * lb)
        val hg = max(0f, -0.010f * lr + 1.015f * lg - 0.005f * lb)
        val hb = max(0f, -0.005f * lr - 0.010f * lg + 1.015f * lb)
        // Gentle symmetric inset matrix
        val ir = 0.950f * hr + 0.025f * hg + 0.025f * hb
        val ig = 0.025f * hr + 0.950f * hg + 0.025f * hb
        val ib = 0.025f * hr + 0.025f * hg + 0.950f * hb

        fun naturalCurve(x: Float): Float =
            ((x * (1.08f * x + 0.018f)) / max(1e-4f, x * (x + 0.36f) + 0.070f)).coerceIn(0f, 1f)

        var mr = naturalCurve(ir)
        var mg = naturalCurve(ig)
        var mb = naturalCurve(ib)
        val lumaIn = 0.2126f * ir + 0.7152f * ig + 0.0722f * ib
        val yMapped = naturalCurve(lumaIn)
        val t = ((yMapped - 0.65f) / 0.35f).coerceIn(0f, 1f)
        val ptw = t * t * (3f - 2f * t) * 0.35f
        mr += (yMapped - mr) * ptw
        mg += (yMapped - mg) * ptw
        mb += (yMapped - mb) * ptw

        // Exact closed-form inverse outset matrix
        val or = ( 1.0540541f * mr - 0.0270270f * mg - 0.0270270f * mb).coerceIn(0f, 1f)
        val og = (-0.0270270f * mr + 1.0540541f * mg - 0.0270270f * mb).coerceIn(0f, 1f)
        val ob = (-0.0270270f * mr - 0.0270270f * mg + 1.0540541f * mb).coerceIn(0f, 1f)
        return Triple(or, og, ob)
    }

    /**
     * Fujifilm-inspired Vibrant tone mapper:
     *  1. Row-normalized Provia/Velvia-inspired hue separation (emerald greens, crimson reds, cobalt skies).
     *  2. Gamut-safe inset matrix so saturated hues stay velvety and never neon-clip.
     *  3. Crisp black anchor, luminous midtones, and graceful HDR highlight rolloff.
     *  4. Gentle skin-safe chroma lift + path-to-white highlight desaturation + exact inverse outset.
     */
    fun vibrantToneMapRgb(r: Float, g: Float, b: Float): Triple<Float, Float, Float> {
        val lr = max(0f, r)
        val lg = max(0f, g)
        val lb = max(0f, b)
        // Row-normalized Fujifilm-inspired hue matrix (row sums == 1.000)
        val hr = max(0f,  1.105f * lr - 0.065f * lg - 0.040f * lb)
        val hg = max(0f, -0.055f * lr + 1.095f * lg - 0.040f * lb)
        val hb = max(0f, -0.020f * lr - 0.085f * lg + 1.105f * lb)
        // Gamut-safe inset matrix
        val ir = 0.900f * hr + 0.055f * hg + 0.045f * hb
        val ig = 0.040f * hr + 0.910f * hg + 0.050f * hb
        val ib = 0.030f * hr + 0.060f * hg + 0.910f * hb

        fun fujiCurve(x: Float): Float =
            ((x * (1.12f * x + 0.012f)) / max(1e-4f, x * (x + 0.38f) + 0.062f)).coerceIn(0f, 1f)

        var mr = fujiCurve(ir)
        var mg = fujiCurve(ig)
        var mb = fujiCurve(ib)
        val lumaIn = 0.2126f * ir + 0.7152f * ig + 0.0722f * ib
        val yMapped = fujiCurve(lumaIn)
        // Gentle Fujifilm midtone chroma lift (strictly neutral-preserving)
        val skinMask = if (mr > mg && mg > mb && (mr - mb) > 0.02f) {
            (((mr - mb) - 0.02f) / 0.32f).coerceIn(0f, 1f)
        } else 0f
        val lift = 1.0f + 0.14f * (1.0f - 0.55f * skinMask)
        mr = (yMapped + (mr - yMapped) * lift).coerceIn(0f, 1f)
        mg = (yMapped + (mg - yMapped) * lift).coerceIn(0f, 1f)
        mb = (yMapped + (mb - yMapped) * lift).coerceIn(0f, 1f)
        // Smooth path-to-white rolloff above 0.60
        val t = ((yMapped - 0.60f) / 0.38f).coerceIn(0f, 1f)
        val ptw = t * t * (3f - 2f * t) * 0.45f
        mr += (yMapped - mr) * ptw
        mg += (yMapped - mg) * ptw
        mb += (yMapped - mb) * ptw

        // Exact inverse outset matrix (row sums == 1.000)
        val or = ( 1.115678f * mr - 0.064025f * mg - 0.051653f * mb).coerceIn(0f, 1f)
        val og = (-0.047191f * mr + 1.105605f * mg - 0.058414f * mb).coerceIn(0f, 1f)
        val ob = (-0.033669f * mr - 0.070786f * mg + 1.104455f * mb).coerceIn(0f, 1f)
        return Triple(or, og, ob)
    }

    /**
     * Stephen Hill ACES Filmic RRT + ODT fit with pre-ACES highlight gamut compression
     * to prevent neon blue/red clipping, matched 1:1 with all GLSL renderers.
     */
    fun acesToneMapRgb(r: Float, g: Float, b: Float): Triple<Float, Float, Float> {
        var lr = max(0f, r)
        var lg = max(0f, g)
        var lb = max(0f, b)
        val peak = max(lr, max(lg, lb))
        val lPre = 0.2126f * lr + 0.7152f * lg + 0.0722f * lb
        val gRoll = ((peak - 0.75f) / 1.75f).coerceIn(0f, 1f)
        val gMix = gRoll * gRoll * 0.18f
        lr += (lPre - lr) * gMix
        lg += (lPre - lg) * gMix
        lb += (lPre - lb) * gMix

        // ACESIn (converted from GLSL column-major)
        val xr = 0.59719f * lr + 0.35458f * lg + 0.04823f * lb
        val xg = 0.07600f * lr + 0.90834f * lg + 0.01566f * lb
        val xb = 0.02840f * lr + 0.13383f * lg + 0.83777f * lb
        val qr = (xr * (xr + 0.0245786f) - 0.000090537f) / max(0.0001f, xr * (0.983729f * xr + 0.4329510f) + 0.238081f)
        val qg = (xg * (xg + 0.0245786f) - 0.000090537f) / max(0.0001f, xg * (0.983729f * xg + 0.4329510f) + 0.238081f)
        val qb = (xb * (xb + 0.0245786f) - 0.000090537f) / max(0.0001f, xb * (0.983729f * xb + 0.4329510f) + 0.238081f)
        // ACESOut (converted from GLSL column-major)
        val or = (1.60475f * qr - 0.53108f * qg - 0.07367f * qb).coerceIn(0f, 1f)
        val og = (-0.10208f * qr + 1.10813f * qg - 0.00605f * qb).coerceIn(0f, 1f)
        val ob = (-0.00327f * qr - 0.07276f * qg + 1.07602f * qb).coerceIn(0f, 1f)
        return Triple(or, og, ob)
    }

    fun toneMapChannel(x: Float, mode: ToneMapperMode): Float {
        val v = max(0f, x)
        return when (mode) {
            ToneMapperMode.ACES_FILMIC -> {
                val a = v * (v + 0.0245786f) - 0.000090537f
                val b = v * (0.983729f * v + 0.4329510f) + 0.238081f
                (a / max(0.0001f, b)).coerceIn(0f, 1f)
            }
            ToneMapperMode.CINEMA -> {
                ((v * (1.16f * v + 0.015f)) / max(1e-4f, v * (v + 0.46f) + 0.058f)).coerceIn(0f, 1f)
            }
            ToneMapperMode.NATURAL -> {
                ((v * (1.08f * v + 0.018f)) / max(1e-4f, v * (v + 0.36f) + 0.070f)).coerceIn(0f, 1f)
            }
            ToneMapperMode.VIBRANT -> {
                ((v * (1.12f * v + 0.012f)) / max(1e-4f, v * (v + 0.38f) + 0.062f)).coerceIn(0f, 1f)
            }
            ToneMapperMode.LINEAR -> v.coerceIn(0f, 1f)
            else -> {
                val lv = (ln(max(1e-10f, v)) / ln(2f) + 12.47393f) / (4.026069f + 12.47393f)
                val c = max(0f, agxCurve(lv) * 1.06f).pow(1.14f)
                c.pow(2.2f).coerceIn(0f, 1f)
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

    /**
     * Applies Rec.709 perceptual Contrast (-1..+1) and Saturation (-1..+1) identically
     * to the LiveRawGlRenderer GLSL shader so exported 8-bit Rec.709 JPEGs match preview 1:1.
     */
    fun applyLookContrastSaturation(
        r: Float,
        g: Float,
        b: Float,
        contrast: Float,
        saturation: Float,
    ): Triple<Float, Float, Float> {
        val cClamped = contrast.coerceIn(-1f, 1f)
        val sClamped = saturation.coerceIn(-1f, 1f)
        val cGain = if (cClamped >= 0f) 1f + cClamped * 0.75f else 1f + cClamped * 0.55f
        val cr = ((r - 0.5f) * cGain + 0.5f).coerceIn(0f, 1f)
        val cg = ((g - 0.5f) * cGain + 0.5f).coerceIn(0f, 1f)
        val cb = ((b - 0.5f) * cGain + 0.5f).coerceIn(0f, 1f)

        val luma = 0.2126f * cr + 0.7152f * cg + 0.0722f * cb
        val sGain = 1f + sClamped
        return Triple(
            (luma + (cr - luma) * sGain).coerceIn(0f, 1f),
            (luma + (cg - luma) * sGain).coerceIn(0f, 1f),
            (luma + (cb - luma) * sGain).coerceIn(0f, 1f),
        )
    }

    /**
     * Filmic ARRI/Fuji-inspired Rec.709 color polish matched 1:1 with all GLSL shaders:
     *  - Gentle non-crushing midtone S-curve (0.10 blend) keeping shadows rich & open.
     *  - Skin-safe perceptual vibrance (muted colors lift cleanly; portraits stay natural).
     *  - Subtractive dye density (deepens luminance slightly on vivid non-skin tones like real film).
     *  - Soft upper-highlight desaturation above 0.80 so bright tones roll off cleanly to white.
     */
    fun applyPunchyVividLook(r: Float, g: Float, b: Float): Triple<Float, Float, Float> {
        fun softPunch(x: Float): Float {
            val c = x.coerceIn(0f, 1f)
            val s = c * c * (3f - 2f * c)
            return c + (s - c) * 0.10f
        }
        val pr = softPunch(r)
        val pg = softPunch(g)
        val pb = softPunch(b)

        val mx = max(pr, max(pg, pb))
        val mn = min(pr, min(pg, pb))
        val sat = mx - mn
        // Skin-tone protection: soften both vibrance and dye darkening on warm skin hues (R > G > B)
        val skinMask = if (pr > pg && pg > pb && (pr - pb) > 0.02f) {
            (((pr - pb) - 0.02f) / 0.30f).coerceIn(0f, 1f)
        } else 0f
        val vibranceAmt = 0.20f * (1f - sat).coerceIn(0f, 1f) * (1f - 0.50f * skinMask)
        val luma = 0.2126f * pr + 0.7152f * pg + 0.0722f * pb
        val gain = 1f + vibranceAmt
        var vr = (luma + (pr - luma) * gain).coerceIn(0f, 1f)
        var vg = (luma + (pg - luma) * gain).coerceIn(0f, 1f)
        var vb = (luma + (pb - luma) * gain).coerceIn(0f, 1f)

        // Subtractive dye density (Helmholtz–Kohlrausch luminance darkening on vivid non-skin hues)
        val density = 1f - 0.085f * sat * sat * (1f - 0.55f * skinMask)
        vr *= density
        vg *= density
        vb *= density

        // Silky Rec.709 highlight shoulder desaturation above 0.80
        val lOut = 0.2126f * vr + 0.7152f * vg + 0.0722f * vb
        val hiT = ((lOut - 0.80f) / 0.20f).coerceIn(0f, 1f)
        val hiRoll = hiT * hiT * (3f - 2f * hiT) * 0.24f
        return Triple(
            (vr + (lOut - vr) * hiRoll).coerceIn(0f, 1f),
            (vg + (lOut - vg) * hiRoll).coerceIn(0f, 1f),
            (vb + (lOut - vb) * hiRoll).coerceIn(0f, 1f),
        )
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
