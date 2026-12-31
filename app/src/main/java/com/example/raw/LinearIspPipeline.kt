package com.example.raw

import android.graphics.Bitmap
import com.example.color.ColorScience
import com.example.color.CubeLut3D
import com.example.data.SensorSettings
import com.example.data.ToneMapperMode
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Cache-hot banded FP32 linear ISP pipeline (CPU path & GPU fallback).
 *
 * Processing stages per 256-row band (+12-row halo, zero OOM even on 50 MP sensors):
 *  1. Hamilton-Adams edge-directed Green + color-difference (R-G, B-G) demosaic.
 *  2. Highlight-safe WB + Universal Camera->Rec.709 3x3 + Vivo post-RAW AE boost.
 *  3. Anscombe Variance-Stabilizing Transform (VST) edge-preserving full-res Luminance NR
 *     calibrated directly to `SensorNoiseModel` (cleans deep shadows without waxy midtones).
 *  4. Linear-domain half-res (4:2:0) 3x3 Chroma Median + 2-scale joint-luma edge-stopping
 *     Chroma NR + luma-aware bilinear upsample + exact luminance-preserving gamut clamp.
 *  5. Subtle Super-Res micro-detail sharpening when `frameCount >= 2`.
 *  6. Exact 1:1 Troy Sobotka AgX / AgX Punchy / ACES / Linear + Rec.709 OETF + Punchy Look
 *     + 33³ .cube 3D LUT + 2D Contrast/Saturation -> ARGB_8888 Bitmap.
 */
object LinearIspPipeline {

    private const val BAND_HEIGHT = 256
    private const val HALO = 12

    // Precomputed display-matched sRGB OETF LUT (exact match to GPU export, LiveRawGlRenderer & Studio)
    private const val OETF_SIZE = 4096
    private const val OETF_MAX_IDX = OETF_SIZE - 1
    private val REC709_OETF_LUT: FloatArray = FloatArray(OETF_SIZE) { i ->
        val l = i.toFloat() / OETF_MAX_IDX
        if (l <= 0.0031308f) 12.92f * l else (1.055f * l.pow(1f / 2.4f) - 0.055f).coerceIn(0f, 1f)
    }

    private const val AGX_MIN_EV = -12.47393f
    private const val AGX_INV_EV_SPAN = 1f / (4.026069f - AGX_MIN_EV)
    private val LOG2_MANTISSA_LUT: FloatArray = FloatArray(256) { i ->
        log2(1.0f + i.toFloat() / 256.0f)
    }

    private const val AGX_POW_SIZE = 2048
    private const val AGX_POW_MAX = 1.6f
    private const val AGX_POW_SCALE = (AGX_POW_SIZE - 1) / AGX_POW_MAX
    private val AGX_POW118_LUT: FloatArray = FloatArray(AGX_POW_SIZE) { i ->
        (i.toFloat() / AGX_POW_SCALE).pow(1.18f)
    }
    private val AGX_POW130_LUT: FloatArray = FloatArray(AGX_POW_SIZE) { i ->
        (i.toFloat() / AGX_POW_SCALE).pow(1.30f)
    }

    private const val POW22_SIZE = 2048
    private const val POW22_MAX_IDX = POW22_SIZE - 1
    private val POW22_LUT: FloatArray = FloatArray(POW22_SIZE) { i ->
        (i.toFloat() / POW22_MAX_IDX).pow(2.2f)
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

    private fun median9(a: FloatArray): Float {
        for (i in 1 until 9) {
            val v = a[i]
            var j = i - 1
            while (j >= 0 && a[j] > v) {
                a[j + 1] = a[j]
                j--
            }
            a[j + 1] = v
        }
        return a[4]
    }

    fun renderFullRes(
        stacked: StackedHdrResult,
        settings: SensorSettings,
        activeLut: CubeLut3D?,
    ): Bitmap {
        val w = stacked.bayerWidth
        val h = stacked.bayerHeight
        val bayer = stacked.bayer12Bit
        val meta = stacked.metadata
        val cfaMask = meta.cfaPattern and 3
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
        val wbR = wbGains[0]; val wbG = wbGains[1]; val wbB = wbGains[2]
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

        val postRawGain = (meta.postRawSensitivityBoost / 100f).coerceIn(1.0f, 4.0f)
        val toneMode = settings.toneMapper
        val agxPunchy = toneMode == ToneMapperMode.AGX_PUNCHY
        val agxSlope = if (agxPunchy) 1.10f else 1.08f
        val agxSat = if (agxPunchy) 1.40f else 1.28f
        val agxPowLut = if (agxPunchy) AGX_POW130_LUT else AGX_POW118_LUT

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

        // Noise model scaled softly by stacked frame count so multi-frame shots aren't double-smoothed
        val noiseModel = meta.noiseModel ?: SensorNoiseModel.forIsoFallback(meta.iso)
        val frameVarReduction = 1f / sqrt(stacked.frameCount.coerceAtLeast(1).toFloat())
        val effShot = (noiseModel.shotScale * postRawGain * frameVarReduction).coerceAtLeast(1e-6f)
        val effRead = (noiseModel.readOffset * postRawGain * postRawGain * frameVarReduction).coerceAtLeast(1e-7f)
        val vstAlpha = (effRead / (effShot * effShot)) + 0.375f
        val invShot = 1f / effShot

        val lumaNrEnabled = settings.luminanceDenoiseEnabled && settings.luminanceDenoiseStrength > 0.01f
        val lumaNrAmt = if (lumaNrEnabled) {
            (settings.luminanceDenoiseStrength * if (stacked.frameCount >= 3) 0.72f else 1.0f).coerceIn(0f, 1f)
        } else 0f

        val chromaNrEnabled = settings.chromaDenoiseEnabled && settings.chromaDenoiseStrength > 0.01f
        val chromaNrAmt = if (chromaNrEnabled) settings.chromaDenoiseStrength.coerceIn(0f, 1f) else 0f

        // Subtle Super-Res micro-detail boost only on multi-frame merged captures
        val sharpenAmt = if (stacked.frameCount >= 2) {
            (0.16f + 0.04f * (stacked.frameCount - 2).coerceAtMost(6)).coerceIn(0f, 0.36f)
        } else 0f

        val pixels = IntArray(w * h)
        val maxBandH = min(h, BAND_HEIGHT + HALO * 2)
        val maxBandPx = w * maxBandH
        val maxHalfW = (w + 1) / 2
        val maxHalfH = (maxBandH + 1) / 2
        val maxHalfPx = maxHalfW * maxHalfH

        // Reused band buffers (peak ~22 MB regardless of 12 MP / 50 MP sensor size!)
        val gBand = FloatArray(maxBandPx)
        val yBand = FloatArray(maxBandPx)
        val yCleanBand = FloatArray(maxBandPx)
        val cbBand = FloatArray(maxBandPx)
        val crBand = FloatArray(maxBandPx)
        val yHalf = FloatArray(maxHalfPx)
        val cbHalf = FloatArray(maxHalfPx)
        val crHalf = FloatArray(maxHalfPx)
        val cbMed = FloatArray(maxHalfPx)
        val crMed = FloatArray(maxHalfPx)
        val cbFlt = FloatArray(maxHalfPx)
        val crFlt = FloatArray(maxHalfPx)
        val zBand = if (lumaNrEnabled) FloatArray(maxBandPx) else FloatArray(0)

        fun normAt(x: Int, y: Int): Float {
            val cx = x.coerceIn(0, w - 1)
            val cy = y.coerceIn(0, h - 1)
            val ch = (((cy and 1) shl 1) or (cx and 1)) xor cfaMask
            val raw = (bayer[cy * w + cx].toInt() and 0xFFFF).toFloat()
            val v = when (ch) {
                0 -> (raw - bl0) * inv0
                1 -> (raw - bl1) * inv1
                2 -> (raw - bl2) * inv2
                else -> (raw - bl3) * inv3
            }
            return if (v > 0f) v else 0f
        }

        var yTop = 0
        while (yTop < h) {
            val yBot = min(h, yTop + BAND_HEIGHT)
            val haloTop = max(0, yTop - HALO)
            val haloBot = min(h, yBot + HALO)
            val bh = haloBot - haloTop

            // Step 1A: Hamilton-Adams Laplacian-corrected edge-directed Green plane
            ParallelExec.parallelRows(bh) { ry0, ry1 ->
                for (ry in ry0 until ry1) {
                    val y = haloTop + ry
                    val rowOff = ry * w
                    for (x in 0 until w) {
                        val ch = (((y and 1) shl 1) or (x and 1)) xor cfaMask
                        val c = normAt(x, y)
                        if (ch == 1 || ch == 2) {
                            gBand[rowOff + x] = c
                        } else {
                            val gL = normAt(x - 1, y); val gR = normAt(x + 1, y)
                            val gU = normAt(x, y - 1); val gD = normAt(x, y + 1)
                            val cL2 = normAt(x - 2, y); val cR2 = normAt(x + 2, y)
                            val cU2 = normAt(x, y - 2); val cD2 = normAt(x, y + 2)
                            val dh = abs(gL - gR) + abs(2f * c - cL2 - cR2)
                            val dv = abs(gU - gD) + abs(2f * c - cU2 - cD2)
                            val gH = 0.5f * (gL + gR) + 0.25f * (2f * c - cL2 - cR2)
                            val gV = 0.5f * (gU + gD) + 0.25f * (2f * c - cU2 - cD2)
                            val gEst = when {
                                dh < dv * 0.85f -> gH
                                dv < dh * 0.85f -> gV
                                else -> 0.5f * (gH + gV)
                            }
                            gBand[rowOff + x] = gEst.coerceIn(0f, 1.0f)
                        }
                    }
                }
            }

            // Step 1B: Color-difference (R-G, B-G) interpolation -> WB -> 3x3 -> postRawGain -> linear Y/Cb/Cr
            ParallelExec.parallelRows(bh) { ry0, ry1 ->
                for (ry in ry0 until ry1) {
                    val y = haloTop + ry
                    val yM = max(0, ry - 1)
                    val yP = min(bh - 1, ry + 1)
                    val rowOff = ry * w
                    val rowM = yM * w
                    val rowP = yP * w
                    for (x in 0 until w) {
                        val xM = max(0, x - 1)
                        val xP = min(w - 1, x + 1)
                        val idx = rowOff + x
                        val g0 = gBand[idx]
                        val ch = (((y and 1) shl 1) or (x and 1)) xor cfaMask
                        val rRaw: Float
                        val bRaw: Float
                        when (ch) {
                            0 -> {
                                rRaw = normAt(x, y)
                                val bg = 0.25f * (
                                    (normAt(x - 1, y - 1) - gBand[rowM + xM]) +
                                        (normAt(x + 1, y - 1) - gBand[rowM + xP]) +
                                        (normAt(x - 1, y + 1) - gBand[rowP + xM]) +
                                        (normAt(x + 1, y + 1) - gBand[rowP + xP])
                                    )
                                bRaw = (g0 + bg).coerceAtLeast(0f)
                            }
                            3 -> {
                                bRaw = normAt(x, y)
                                val rg = 0.25f * (
                                    (normAt(x - 1, y - 1) - gBand[rowM + xM]) +
                                        (normAt(x + 1, y - 1) - gBand[rowM + xP]) +
                                        (normAt(x - 1, y + 1) - gBand[rowP + xM]) +
                                        (normAt(x + 1, y + 1) - gBand[rowP + xP])
                                    )
                                rRaw = (g0 + rg).coerceAtLeast(0f)
                            }
                            1 -> {
                                // Gr row: R is horizontal, B is vertical
                                val rg = 0.5f * ((normAt(x - 1, y) - gBand[rowOff + xM]) + (normAt(x + 1, y) - gBand[rowOff + xP]))
                                val bg = 0.5f * ((normAt(x, y - 1) - gBand[rowM + x]) + (normAt(x, y + 1) - gBand[rowP + x]))
                                rRaw = (g0 + rg).coerceAtLeast(0f)
                                bRaw = (g0 + bg).coerceAtLeast(0f)
                            }
                            else -> {
                                // Gb row: B is horizontal, R is vertical
                                val bg = 0.5f * ((normAt(x - 1, y) - gBand[rowOff + xM]) + (normAt(x + 1, y) - gBand[rowOff + xP]))
                                val rg = 0.5f * ((normAt(x, y - 1) - gBand[rowM + x]) + (normAt(x, y + 1) - gBand[rowP + x]))
                                rRaw = (g0 + rg).coerceAtLeast(0f)
                                bRaw = (g0 + bg).coerceAtLeast(0f)
                            }
                        }

                        // Highlight-safe WB
                        val rawMax = max(rRaw, max(g0, bRaw))
                        var wr = rRaw * wbR
                        var wg = g0 * wbG
                        var wb = bRaw * wbB
                        if (rawMax >= 0.88f) {
                            val t = ((rawMax - 0.88f) / 0.12f).coerceIn(0f, 1f)
                            val blend = t * t * (3f - 2f * t)
                            val peak = max(wg, min(wr, wb))
                            wr += (peak - wr) * blend
                            wg += (peak - wg) * blend
                            wb += (peak - wb) * blend
                        }

                        val lr = max(0f, (m0 * wr + m1 * wg + m2 * wb) * postRawGain)
                        val lg = max(0f, (m3 * wr + m4 * wg + m5 * wb) * postRawGain)
                        val lb = max(0f, (m6 * wr + m7 * wg + m8 * wb) * postRawGain)

                        val yVal = 0.2126f * lr + 0.7152f * lg + 0.0722f * lb
                        yBand[idx] = yVal
                        cbBand[idx] = lb - yVal
                        crBand[idx] = lr - yVal
                    }
                }
            }

            // Step 2: Anscombe VST full-res edge-preserving Luminance NR
            if (lumaNrEnabled) {
                ParallelExec.parallelRows(bh) { ry0, ry1 ->
                    for (ry in ry0 until ry1) {
                        val rOff = ry * w
                        for (x in 0 until w) {
                            val i = rOff + x
                            zBand[i] = 2f * sqrt(max(0f, yBand[i] * invShot + vstAlpha))
                        }
                    }
                }
                val edgeSigmaZ = 1.65f + lumaNrAmt * 1.45f
                val invSig2 = 1f / (edgeSigmaZ * edgeSigmaZ)
                val hardCut = edgeSigmaZ * 2.4f
                val blendL = (lumaNrAmt * 0.90f).coerceIn(0f, 0.92f)
                ParallelExec.parallelRows(bh) { ry0, ry1 ->
                    for (ry in ry0 until ry1) {
                        val rOff = ry * w
                        for (x in 0 until w) {
                            val i = rOff + x
                            val z0 = zBand[i]
                            var sum = z0 * 2.0f
                            var wSum = 2.0f
                            // Compact 8-tap diamond + diagonal edge-preserving filter in constant-variance space
                            val xm1 = max(0, x - 1); val xp1 = min(w - 1, x + 1)
                            val ym1 = max(0, ry - 1); val yp1 = min(bh - 1, ry + 1)
                            val xm2 = max(0, x - 2); val xp2 = min(w - 1, x + 2)
                            val ym2 = max(0, ry - 2); val yp2 = min(bh - 1, ry + 2)

                            val nIdx = intArrayOf(
                                rOff + xm1, rOff + xp1, ym1 * w + x, yp1 * w + x,
                                ym1 * w + xm1, ym1 * w + xp1, yp1 * w + xm1, yp1 * w + xp1,
                                rOff + xm2, rOff + xp2, ym2 * w + x, yp2 * w + x,
                            )
                            val sW = floatArrayOf(1.0f, 1.0f, 1.0f, 1.0f, 0.7f, 0.7f, 0.7f, 0.7f, 0.45f, 0.45f, 0.45f, 0.45f)
                            for (k in 0 until 12) {
                                val zn = zBand[nIdx[k]]
                                val d = abs(zn - z0)
                                if (d > hardCut) continue
                                val wt = sW[k] / (1f + d * d * invSig2)
                                sum += zn * wt
                                wSum += wt
                            }
                            val zFlt = z0 + ((sum / wSum) - z0) * blendL
                            val yRec = ((zFlt * 0.5f) * (zFlt * 0.5f) - vstAlpha) * effShot
                            yCleanBand[i] = max(0f, yRec)
                        }
                    }
                }
            } else {
                System.arraycopy(yBand, 0, yCleanBand, 0, bh * w)
            }

            // Step 3: Linear-domain Half-Res (4:2:0) 3×3 Chroma Median + 2-Scale Edge-Stopping Chroma NR
            val hw = (w + 1) / 2
            val hh = (bh + 1) / 2
            if (chromaNrEnabled && hw >= 4 && hh >= 4) {
                ParallelExec.parallelRows(hh) { hy0, hy1 ->
                    for (hy in hy0 until hy1) {
                        val fy0 = min(bh - 1, hy * 2)
                        val fy1 = min(bh - 1, fy0 + 1)
                        val r0 = fy0 * w; val r1 = fy1 * w
                        val hr = hy * hw
                        for (hx in 0 until hw) {
                            val fx0 = min(w - 1, hx * 2)
                            val fx1 = min(w - 1, fx0 + 1)
                            val hi = hr + hx
                            yHalf[hi] = 0.25f * (yBand[r0 + fx0] + yBand[r0 + fx1] + yBand[r1 + fx0] + yBand[r1 + fx1])
                            cbHalf[hi] = 0.25f * (cbBand[r0 + fx0] + cbBand[r0 + fx1] + cbBand[r1 + fx0] + cbBand[r1 + fx1])
                            crHalf[hi] = 0.25f * (crBand[r0 + fx0] + crBand[r0 + fx1] + crBand[r1 + fx0] + crBand[r1 + fx1])
                        }
                    }
                }

                // 3×3 Chroma Median pre-pass (crushes hot magenta/green single-pixel speckles cleanly!)
                ParallelExec.parallelRows(hh) { hy0, hy1 ->
                    val bBuf = FloatArray(9)
                    val rBuf = FloatArray(9)
                    for (hy in hy0 until hy1) {
                        val hr = hy * hw
                        for (hx in 0 until hw) {
                            var k = 0
                            for (dy in -1..1) {
                                val ny = (hy + dy).coerceIn(0, hh - 1) * hw
                                for (dx in -1..1) {
                                    val nx = (hx + dx).coerceIn(0, hw - 1)
                                    bBuf[k] = cbHalf[ny + nx]
                                    rBuf[k] = crHalf[ny + nx]
                                    k++
                                }
                            }
                            cbMed[hr + hx] = median9(bBuf)
                            crMed[hr + hx] = median9(rBuf)
                        }
                    }
                }

                // 2-scale joint-luma edge-stopping Chroma NR (step 1 + step 3 on half-res = wide radius!)
                val cBlend = (chromaNrAmt * 1.15f).coerceIn(0f, 1f)
                val sigC = 0.095f + chromaNrAmt * 0.26f
                val invSigC2 = 1f / (sigC * sigC)
                for (pass in 0..1) {
                    val srcCb = if (pass == 0) cbMed else cbFlt
                    val srcCr = if (pass == 0) crMed else crFlt
                    val dstCb = if (pass == 0) cbFlt else cbHalf
                    val dstCr = if (pass == 0) crFlt else crHalf
                    val step = if (pass == 0) 1 else 3
                    ParallelExec.parallelRows(hh) { hy0, hy1 ->
                        for (hy in hy0 until hy1) {
                            val hr = hy * hw
                            for (hx in 0 until hw) {
                                val i = hr + hx
                                val y0 = yHalf[i]
                                val cb0 = srcCb[i]
                                val cr0 = srcCr[i]
                                val lTol = 0.032f + 0.055f * max(0f, y0)
                                val lHard = lTol * 2.2f
                                val invL2 = 1f / (lTol * lTol)
                                var cbSum = cb0 * 2f
                                var crSum = cr0 * 2f
                                var wSum = 2f
                                for (dy in -1..1) {
                                    val ny = (hy + dy * step).coerceIn(0, hh - 1) * hw
                                    for (dx in -1..1) {
                                        if (dx == 0 && dy == 0) continue
                                        val nx = (hx + dx * step).coerceIn(0, hw - 1)
                                        val n = ny + nx
                                        val dY = abs(yHalf[n] - y0)
                                        if (dY > lHard) continue
                                        val dC = abs(srcCb[n] - cb0) + abs(srcCr[n] - cr0)
                                        val wt = (if (dx == 0 || dy == 0) 1.0f else 0.7f) /
                                            (1f + dY * dY * invL2 + dC * dC * invSigC2)
                                        cbSum += srcCb[n] * wt
                                        crSum += srcCr[n] * wt
                                        wSum += wt
                                    }
                                }
                                dstCb[i] = cb0 + ((cbSum / wSum) - cb0) * cBlend
                                dstCr[i] = cr0 + ((crSum / wSum) - cr0) * cBlend
                            }
                        }
                    }
                }
            }

            // Step 4 + 5: Luma-aware upsample + gamut clamp + Super-Res detail boost + AgX/ACES + LUT -> ARGB
            val outRows = yBot - yTop
            val ryStartOffset = yTop - haloTop
            ParallelExec.parallelRows(outRows) { o0, o1 ->
                for (oy in o0 until o1) {
                    val y = yTop + oy
                    val ry = ryStartOffset + oy
                    val rowOff = ry * w
                    val dstRow = y * w
                    val ryU = max(0, ry - 1) * w
                    val ryD = min(bh - 1, ry + 1) * w
                    for (x in 0 until w) {
                        val idx = rowOff + x
                        var yOut = yCleanBand[idx]

                        // Subtle static-edge Super-Res micro-detail boost on multi-frame captures
                        if (sharpenAmt > 0f) {
                            val xm = max(0, x - 1)
                            val xp = min(w - 1, x + 1)
                            val blur = 0.25f * (yCleanBand[rowOff + xm] + yCleanBand[rowOff + xp] + yCleanBand[ryU + x] + yCleanBand[ryD + x])
                            val detail = yOut - blur
                            if (abs(detail) > 0.008f && abs(detail) < 0.22f) {
                                yOut = max(0f, yOut + detail * sharpenAmt)
                            }
                        }

                        var cbOut = cbBand[idx]
                        var crOut = crBand[idx]
                        if (chromaNrEnabled && hw >= 4 && hh >= 4) {
                            val hx0 = (x ushr 1).coerceIn(0, hw - 1)
                            val hy0 = (ry ushr 1).coerceIn(0, hh - 1)
                            val hx1 = min(hw - 1, hx0 + 1)
                            val hy1 = min(hh - 1, hy0 + 1)
                            val yRef = yBand[idx]
                            val lTol = 0.030f + 0.055f * max(0f, yRef)
                            val i00 = hy0 * hw + hx0; val i10 = hy0 * hw + hx1
                            val i01 = hy1 * hw + hx0; val i11 = hy1 * hw + hx1
                            val w00 = 1f / (1f + abs(yHalf[i00] - yRef) / lTol)
                            val w10 = 1f / (1f + abs(yHalf[i10] - yRef) / lTol)
                            val w01 = 1f / (1f + abs(yHalf[i01] - yRef) / lTol)
                            val w11 = 1f / (1f + abs(yHalf[i11] - yRef) / lTol)
                            val invW = 1f / (w00 + w10 + w01 + w11)
                            cbOut = (cbHalf[i00] * w00 + cbHalf[i10] * w10 + cbHalf[i01] * w01 + cbHalf[i11] * w11) * invW
                            crOut = (crHalf[i00] * w00 + crHalf[i10] * w10 + crHalf[i01] * w01 + crHalf[i11] * w11) * invW
                        }

                        // Exact luminance-preserving gamut projection (zero shadow lift!)
                        var lr = yOut + crOut
                        var lb = yOut + cbOut
                        val gDelta = -(0.2126f * crOut + 0.0722f * cbOut) / 0.7152f
                        var lg = yOut + gDelta
                        if (lr < 0f || lg < 0f || lb < 0f) {
                            var sc = if (yOut > 1e-6f) 1f else 0f
                            if (yOut > 1e-6f) {
                                if (lr < 0f && crOut < -1e-6f) sc = min(sc, -yOut / crOut)
                                if (lb < 0f && cbOut < -1e-6f) sc = min(sc, -yOut / cbOut)
                                if (lg < 0f && gDelta < -1e-6f) sc = min(sc, -yOut / gDelta)
                                sc = sc.coerceIn(0f, 1f)
                            }
                            cbOut *= sc; crOut *= sc
                            lr = max(0f, yOut + crOut)
                            lb = max(0f, yOut + cbOut)
                            lg = max(0f, yOut - (0.2126f * crOut + 0.0722f * cbOut) / 0.7152f)
                        }

                        // Tone map (1:1 Troy Sobotka AgX / AgX Punchy / ACES / Linear)
                        val tmR: Float; val tmG: Float; val tmB: Float
                        when (toneMode) {
                            ToneMapperMode.ACES_FILMIC -> {
                                val xr = 0.59719f * lr + 0.35458f * lg + 0.04823f * lb
                                val xg = 0.07600f * lr + 0.90834f * lg + 0.01566f * lb
                                val xb = 0.02840f * lr + 0.13383f * lg + 0.83777f * lb
                                val qr = (xr * (xr + 0.0245786f) - 0.000090537f) / max(0.0001f, xr * (0.983729f * xr + 0.4329510f) + 0.238081f)
                                val qg = (xg * (xg + 0.0245786f) - 0.000090537f) / max(0.0001f, xg * (0.983729f * xg + 0.4329510f) + 0.238081f)
                                val qb = (xb * (xb + 0.0245786f) - 0.000090537f) / max(0.0001f, xb * (0.983729f * xb + 0.4329510f) + 0.238081f)
                                tmR = (1.60475f * qr - 0.53108f * qg - 0.07367f * qb).coerceIn(0f, 1f)
                                tmG = (-0.10208f * qr + 1.10813f * qg - 0.00605f * qb).coerceIn(0f, 1f)
                                tmB = (-0.00327f * qr - 0.07276f * qg + 1.07602f * qb).coerceIn(0f, 1f)
                            }
                            ToneMapperMode.LINEAR -> {
                                tmR = lr.coerceIn(0f, 1f); tmG = lg.coerceIn(0f, 1f); tmB = lb.coerceIn(0f, 1f)
                            }
                            else -> {
                                var ar = max(1e-10f, 0.84247906f * lr + 0.07843360f * lg + 0.07922375f * lb)
                                var ag = max(1e-10f, 0.04232824f * lr + 0.87846864f * lg + 0.07916613f * lb)
                                var ab = max(1e-10f, 0.04237565f * lr + 0.07843360f * lg + 0.87914297f * lb)
                                ar = fastPowLook(fastAgxCurve((fastLog2(ar) - AGX_MIN_EV) * AGX_INV_EV_SPAN) * agxSlope, agxPowLut)
                                ag = fastPowLook(fastAgxCurve((fastLog2(ag) - AGX_MIN_EV) * AGX_INV_EV_SPAN) * agxSlope, agxPowLut)
                                ab = fastPowLook(fastAgxCurve((fastLog2(ab) - AGX_MIN_EV) * AGX_INV_EV_SPAN) * agxSlope, agxPowLut)
                                val al = 0.2126f * ar + 0.7152f * ag + 0.0722f * ab
                                ar = max(0f, al + agxSat * (ar - al))
                                ag = max(0f, al + agxSat * (ag - al))
                                ab = max(0f, al + agxSat * (ab - al))
                                tmR = fastPow22(1.19687900f * ar - 0.09802088f * ag - 0.09902974f * ab)
                                tmG = fastPow22(-0.05289685f * ar + 1.15190313f * ag - 0.09896118f * ab)
                                tmB = fastPow22(-0.05297163f * ar - 0.09804345f * ag + 1.15107368f * ab)
                            }
                        }

                        var rOut = fastRec709(tmR)
                        var gOut = fastRec709(tmG)
                        var bOut = fastRec709(tmB)

                        // Punchy vivid look (skipped in Neutral mode for pure RAW -> Rec.709)
                        if (toneMode != ToneMapperMode.LINEAR) {
                            val sR = rOut * rOut * (3f - 2f * rOut); rOut += (sR - rOut) * 0.18f
                            val sG = gOut * gOut * (3f - 2f * gOut); gOut += (sG - gOut) * 0.18f
                            val sB = bOut * bOut * (3f - 2f * bOut); bOut += (sB - bOut) * 0.18f
                            val mx = max(rOut, max(gOut, bOut))
                            val mn = min(rOut, min(gOut, bOut))
                            val skinMask = if (rOut > gOut && gOut > bOut && (rOut - bOut) > 0.02f) {
                                (((rOut - bOut) - 0.02f) / 0.30f).coerceIn(0f, 1f)
                            } else 0f
                            val vGain = 1f + 0.22f * (1f - (mx - mn)).coerceIn(0f, 1f) * (1f - 0.45f * skinMask)
                            val lumaV = 0.2126f * rOut + 0.7152f * gOut + 0.0722f * bOut
                            rOut = (lumaV + (rOut - lumaV) * vGain).coerceIn(0f, 1f)
                            gOut = (lumaV + (gOut - lumaV) * vGain).coerceIn(0f, 1f)
                            bOut = (lumaV + (bOut - lumaV) * vGain).coerceIn(0f, 1f)
                        }

                        // Optional 33³ .cube 3D LUT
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
                            val tr = lerp3(lutData, i000, i100, i010, i110, i001, i101, i011, i111, 0, dr, dg, db)
                            val tg = lerp3(lutData, i000, i100, i010, i110, i001, i101, i011, i111, 1, dr, dg, db)
                            val tb = lerp3(lutData, i000, i100, i010, i110, i001, i101, i011, i111, 2, dr, dg, db)
                            rOut += (tr - rOut) * lutMix
                            gOut += (tg - gOut) * lutMix
                            bOut += (tb - bOut) * lutMix
                        }

                        // 2D Look Drag Pad Contrast & Saturation
                        val cr = ((rOut - 0.5f) * cGain + 0.5f).coerceIn(0f, 1f)
                        val cg = ((gOut - 0.5f) * cGain + 0.5f).coerceIn(0f, 1f)
                        val cb = ((bOut - 0.5f) * cGain + 0.5f).coerceIn(0f, 1f)
                        val lumaC = 0.2126f * cr + 0.7152f * cg + 0.0722f * cb
                        val fr = ((lumaC + (cr - lumaC) * sGain) * 255f + 0.5f).toInt().coerceIn(0, 255)
                        val fg = ((lumaC + (cg - lumaC) * sGain) * 255f + 0.5f).toInt().coerceIn(0, 255)
                        val fb = ((lumaC + (cb - lumaC) * sGain) * 255f + 0.5f).toInt().coerceIn(0, 255)
                        pixels[dstRow + x] = (0xFF shl 24) or (fr shl 16) or (fg shl 8) or fb
                    }
                }
            }

            yTop = yBot
        }

        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        bmp.setPixels(pixels, 0, w, 0, 0, w, h)
        return bmp
    }

    private fun lerp3(
        data: FloatArray,
        i000: Int, i100: Int, i010: Int, i110: Int,
        i001: Int, i101: Int, i011: Int, i111: Int,
        ch: Int, dr: Float, dg: Float, db: Float,
    ): Float {
        val t0 = data[i000 + ch] + (data[i100 + ch] - data[i000 + ch]) * dr
        val t1 = data[i010 + ch] + (data[i110 + ch] - data[i010 + ch]) * dr
        val t2 = data[i001 + ch] + (data[i101 + ch] - data[i001 + ch]) * dr
        val t3 = data[i011 + ch] + (data[i111 + ch] - data[i011 + ch]) * dr
        val c0 = t0 + (t1 - t0) * dg
        val c1 = t2 + (t3 - t2) * dg
        return (c0 + (c1 - c0) * db).coerceIn(0f, 1f)
    }

    /**
     * Reusable per-pixel camera-RGB -> display Rec.709 ARGB grader matching
     * [LinearIspPipeline] and `GpuRawExportEngine` 1:1 (used by Night ONNX tiles).
     */
    class ColorGrader private constructor(
        private val wbR: Float,
        private val wbG: Float,
        private val wbB: Float,
        private val m0: Float, private val m1: Float, private val m2: Float,
        private val m3: Float, private val m4: Float, private val m5: Float,
        private val m6: Float, private val m7: Float, private val m8: Float,
        private val postRawGain: Float,
        private val toneMode: ToneMapperMode,
        private val agxSlope: Float,
        private val agxSat: Float,
        private val agxPowLut: FloatArray,
        private val useLut: Boolean,
        private val lutData: FloatArray?,
        private val lutN: Int,
        private val lutNm1: Float,
        private val lutMinR: Float,
        private val lutMinG: Float,
        private val lutMinB: Float,
        private val lutInvSpanR: Float,
        private val lutInvSpanG: Float,
        private val lutInvSpanB: Float,
        private val lutMix: Float,
        private val cGain: Float,
        private val sGain: Float,
    ) {
        fun gradeToArgb(rRaw: Float, gRaw: Float, bRaw: Float): Int {
            // Highlight-safe WB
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

            val lr = max(0f, (m0 * wr + m1 * wg + m2 * wb) * postRawGain)
            val lg = max(0f, (m3 * wr + m4 * wg + m5 * wb) * postRawGain)
            val lb = max(0f, (m6 * wr + m7 * wg + m8 * wb) * postRawGain)

            val tmR: Float
            val tmG: Float
            val tmB: Float
            when (toneMode) {
                ToneMapperMode.ACES_FILMIC -> {
                    val xr = 0.59719f * lr + 0.35458f * lg + 0.04823f * lb
                    val xg = 0.07600f * lr + 0.90834f * lg + 0.01566f * lb
                    val xb = 0.02840f * lr + 0.13383f * lg + 0.83777f * lb
                    val qr = (xr * (xr + 0.0245786f) - 0.000090537f) / max(0.0001f, xr * (0.983729f * xr + 0.4329510f) + 0.238081f)
                    val qg = (xg * (xg + 0.0245786f) - 0.000090537f) / max(0.0001f, xg * (0.983729f * xg + 0.4329510f) + 0.238081f)
                    val qb = (xb * (xb + 0.0245786f) - 0.000090537f) / max(0.0001f, xb * (0.983729f * xb + 0.4329510f) + 0.238081f)
                    tmR = (1.60475f * qr - 0.53108f * qg - 0.07367f * qb).coerceIn(0f, 1f)
                    tmG = (-0.10208f * qr + 1.10813f * qg - 0.00605f * qb).coerceIn(0f, 1f)
                    tmB = (-0.00327f * qr - 0.07276f * qg + 1.07602f * qb).coerceIn(0f, 1f)
                }
                ToneMapperMode.LINEAR -> {
                    tmR = lr.coerceIn(0f, 1f)
                    tmG = lg.coerceIn(0f, 1f)
                    tmB = lb.coerceIn(0f, 1f)
                }
                else -> {
                    var ar = max(1e-10f, 0.84247906f * lr + 0.07843360f * lg + 0.07922375f * lb)
                    var ag = max(1e-10f, 0.04232824f * lr + 0.87846864f * lg + 0.07916613f * lb)
                    var ab = max(1e-10f, 0.04237565f * lr + 0.07843360f * lg + 0.87914297f * lb)
                    ar = fastPowLook(fastAgxCurve((fastLog2(ar) - AGX_MIN_EV) * AGX_INV_EV_SPAN) * agxSlope, agxPowLut)
                    ag = fastPowLook(fastAgxCurve((fastLog2(ag) - AGX_MIN_EV) * AGX_INV_EV_SPAN) * agxSlope, agxPowLut)
                    ab = fastPowLook(fastAgxCurve((fastLog2(ab) - AGX_MIN_EV) * AGX_INV_EV_SPAN) * agxSlope, agxPowLut)
                    val al = 0.2126f * ar + 0.7152f * ag + 0.0722f * ab
                    ar = max(0f, al + agxSat * (ar - al))
                    ag = max(0f, al + agxSat * (ag - al))
                    ab = max(0f, al + agxSat * (ab - al))
                    tmR = fastPow22(1.19687900f * ar - 0.09802088f * ag - 0.09902974f * ab)
                    tmG = fastPow22(-0.05289685f * ar + 1.15190313f * ag - 0.09896118f * ab)
                    tmB = fastPow22(-0.05297163f * ar - 0.09804345f * ag + 1.15107368f * ab)
                }
            }

            var rOut = fastRec709(tmR)
            var gOut = fastRec709(tmG)
            var bOut = fastRec709(tmB)

            // Punchy vivid look (skipped in Neutral mode for pure RAW -> Rec.709)
            if (toneMode != ToneMapperMode.LINEAR) {
                val sR = rOut * rOut * (3f - 2f * rOut); rOut += (sR - rOut) * 0.18f
                val sG = gOut * gOut * (3f - 2f * gOut); gOut += (sG - gOut) * 0.18f
                val sB = bOut * bOut * (3f - 2f * bOut); bOut += (sB - bOut) * 0.18f
                val mx = max(rOut, max(gOut, bOut))
                val mn = min(rOut, min(gOut, bOut))
                val skinMask = if (rOut > gOut && gOut > bOut && (rOut - bOut) > 0.02f) {
                    (((rOut - bOut) - 0.02f) / 0.30f).coerceIn(0f, 1f)
                } else 0f
                val vGain = 1f + 0.22f * (1f - (mx - mn)).coerceIn(0f, 1f) * (1f - 0.45f * skinMask)
                val lumaV = 0.2126f * rOut + 0.7152f * gOut + 0.0722f * bOut
                rOut = (lumaV + (rOut - lumaV) * vGain).coerceIn(0f, 1f)
                gOut = (lumaV + (gOut - lumaV) * vGain).coerceIn(0f, 1f)
                bOut = (lumaV + (bOut - lumaV) * vGain).coerceIn(0f, 1f)
            }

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
                val tr = lerp3(lutData, i000, i100, i010, i110, i001, i101, i011, i111, 0, dr, dg, db)
                val tg = lerp3(lutData, i000, i100, i010, i110, i001, i101, i011, i111, 1, dr, dg, db)
                val tb = lerp3(lutData, i000, i100, i010, i110, i001, i101, i011, i111, 2, dr, dg, db)
                rOut += (tr - rOut) * lutMix
                gOut += (tg - gOut) * lutMix
                bOut += (tb - bOut) * lutMix
            }

            val cr = ((rOut - 0.5f) * cGain + 0.5f).coerceIn(0f, 1f)
            val cg = ((gOut - 0.5f) * cGain + 0.5f).coerceIn(0f, 1f)
            val cb = ((bOut - 0.5f) * cGain + 0.5f).coerceIn(0f, 1f)
            val lumaC = 0.2126f * cr + 0.7152f * cg + 0.0722f * cb
            val fr = ((lumaC + (cr - lumaC) * sGain) * 255f + 0.5f).toInt().coerceIn(0, 255)
            val fg = ((lumaC + (cg - lumaC) * sGain) * 255f + 0.5f).toInt().coerceIn(0, 255)
            val fb = ((lumaC + (cb - lumaC) * sGain) * 255f + 0.5f).toInt().coerceIn(0, 255)
            return (0xFF shl 24) or (fr shl 16) or (fg shl 8) or fb
        }

        companion object {
            fun from(
                settings: SensorSettings,
                activeLut: CubeLut3D?,
                matrix: FloatArray,
                wbR: Float,
                wbG: Float,
                wbB: Float,
                postRawGain: Float,
            ): ColorGrader {
                val toneMode = settings.toneMapper
                val agxPunchy = toneMode == ToneMapperMode.AGX_PUNCHY
                val lutMix = settings.lutStrength.coerceIn(0f, 1f)
                val useLut = activeLut != null && lutMix > 0.001f
                val lutN = activeLut?.size ?: 0
                val lutNm1 = (lutN - 1).toFloat()
                val minR = activeLut?.domainMin?.get(0) ?: 0f
                val minG = activeLut?.domainMin?.get(1) ?: 0f
                val minB = activeLut?.domainMin?.get(2) ?: 0f
                val cClamped = settings.lookContrast.coerceIn(-1f, 1f)
                return ColorGrader(
                    wbR = wbR, wbG = wbG, wbB = wbB,
                    m0 = matrix[0], m1 = matrix[1], m2 = matrix[2],
                    m3 = matrix[3], m4 = matrix[4], m5 = matrix[5],
                    m6 = matrix[6], m7 = matrix[7], m8 = matrix[8],
                    postRawGain = postRawGain,
                    toneMode = toneMode,
                    agxSlope = if (agxPunchy) 1.10f else 1.08f,
                    agxSat = if (agxPunchy) 1.40f else 1.28f,
                    agxPowLut = if (agxPunchy) AGX_POW130_LUT else AGX_POW118_LUT,
                    useLut = useLut,
                    lutData = activeLut?.rgbaFloatData,
                    lutN = lutN,
                    lutNm1 = lutNm1,
                    lutMinR = minR,
                    lutMinG = minG,
                    lutMinB = minB,
                    lutInvSpanR = if (activeLut != null) lutNm1 / (activeLut.domainMax[0] - minR).coerceAtLeast(0.0001f) else 0f,
                    lutInvSpanG = if (activeLut != null) lutNm1 / (activeLut.domainMax[1] - minG).coerceAtLeast(0.0001f) else 0f,
                    lutInvSpanB = if (activeLut != null) lutNm1 / (activeLut.domainMax[2] - minB).coerceAtLeast(0.0001f) else 0f,
                    lutMix = lutMix,
                    cGain = if (cClamped >= 0f) 1f + cClamped * 0.75f else 1f + cClamped * 0.55f,
                    sGain = 1f + settings.lookSaturation.coerceIn(-1f, 1f),
                )
            }
        }
    }
}
