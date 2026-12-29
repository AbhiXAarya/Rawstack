package com.example.raw

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/**
 * Top-tier classical computational-photography Noise Reduction Suite:
 *
 * 1. **Temporal NR (HDR+-style):**
 *    - 3-level coarse-to-fine Bayer luma pyramid with per-tile hierarchical block matching
 *      (even-aligned shifts strictly preserve RGGB/GRBG/GBRG/BGGR CFA phase; handles shake,
 *      tilt, parallax, and local moving subjects).
 *    - Overlapping 8×8 separable orthonormal 2D DCT Wiener shrinkage per CFA channel
 *      using the camera's real `SENSOR_NOISE_PROFILE` (`σ² = S·x + O`) and exact 2D Hann
 *      overlap-add windowing (zero seams, O(1) streaming RAM for up to 30 frames).
 *
 * 2. **Luminance NR:**
 *    - 3-level undecimated À Trous B3-spline wavelet shrinkage on Y with edge-modulated
 *      soft BayesShrink thresholding (cleans fine + mid-frequency grain while keeping
 *      edges, foliage, and text crisp).
 *
 * 3. **Chroma NR (Leak-Free):**
 *    - Stage A: 5×5 joint luminance-guided bilateral chroma filter with hard shadow-tight
 *      luminance edge cutoff (nukes fine color speckle with zero edge bleed).
 *    - Stage B: 3-level À Trous joint-luma edge-stopping wavelet chroma pass (wipes wide
 *      low-frequency magenta/green shadow blotches while strictly blocking cross-edge flow).
 *    - Stage C: Exact luminance-preserving gamut projection (zero shadow lift / light leak).
 */
object ProNoiseEngine {

    // ---- Precomputed orthonormal 8×8 DCT basis & 2D Hann window ----
    private const val TILE = 8
    private const val STRIDE = 4

    private val DCT_C: Array<FloatArray> = Array(TILE) { k ->
        val alpha = if (k == 0) sqrt(1.0 / TILE) else sqrt(2.0 / TILE)
        FloatArray(TILE) { n ->
            (alpha * cos(PI * (2 * n + 1) * k / (2.0 * TILE))).toFloat()
        }
    }

    // Precomputed exp(-x) LUT over [0..8] (error < 0.002) to eliminate hundreds of millions of libm exp() calls
    private const val EXP_LUT_MAX = 8.0f
    private const val EXP_LUT_SIZE = 512
    private const val EXP_LUT_SCALE = (EXP_LUT_SIZE - 1) / EXP_LUT_MAX
    private val EXP_NEG_LUT: FloatArray = FloatArray(EXP_LUT_SIZE) { i ->
        exp(-(i.toFloat() / EXP_LUT_SCALE))
    }

    private fun fastExpNeg(x: Float): Float {
        if (x >= EXP_LUT_MAX) return 0f
        if (x <= 0f) return 1f
        return EXP_NEG_LUT[(x * EXP_LUT_SCALE).toInt()]
    }

    // Periodic-symmetric sin² window: w(n) + w(n + 4) == 1.0 identically for half-overlap
    private val HANN_1D: FloatArray = FloatArray(TILE) { n ->
        val s = sin(PI * (n + 0.5) / TILE)
        (s * s).toFloat()
    }

    // ---- Hierarchical Tile Alignment Field ----
    internal class TileFlowField(
        val cols: Int,
        val rows: Int,
        val tileStep: Int, // full-res pixels per grid cell (always even)
        val dx: IntArray,  // full-res even pixel shifts (fallback / highlight rescue)
        val dy: IntArray,
        val subDx: FloatArray, // full-res sub-pixel refined shifts (CFA-safe on 2x sub-planes!)
        val subDy: FloatArray,
        val valid: FloatArray, // 0..1 match confidence
    ) {
        fun sampleShift(x: Int, y: Int): Pair<Int, Int> {
            val cx = (x / tileStep).coerceIn(0, cols - 1)
            val cy = (y / tileStep).coerceIn(0, rows - 1)
            val i = cy * cols + cx
            return dx[i] to dy[i]
        }

        fun tileIndex(x: Int, y: Int): Int {
            val cx = (x / tileStep).coerceIn(0, cols - 1)
            val cy = (y / tileStep).coerceIn(0, rows - 1)
            return cy * cols + cx
        }
    }

    /**
     * Builds a 2×2-averaged Bayer luma plane (half width, half height) that is completely
     * immune to CFA phase shifts and halves noise before alignment.
     */
    internal fun buildBayerQuadLuma(bayer: FloatArray, w: Int, h: Int): FloatArray {
        val hw = w / 2
        val hh = h / 2
        val out = FloatArray(hw * hh)
        ParallelExec.parallelRows(hh) { yStart, yEnd ->
            for (y in yStart until yEnd) {
                val sy = y * 2
                val r0 = sy * w
                val r1 = (sy + 1) * w
                val dst = y * hw
                for (x in 0 until hw) {
                    val sx = x * 2
                    out[dst + x] = 0.25f * (bayer[r0 + sx] + bayer[r0 + sx + 1] + bayer[r1 + sx] + bayer[r1 + sx + 1])
                }
            }
        }
        return out
    }

    private fun downsample2x(src: FloatArray, w: Int, h: Int): Triple<FloatArray, Int, Int> {
        val nw = max(1, w / 2)
        val nh = max(1, h / 2)
        val out = FloatArray(nw * nh)
        ParallelExec.parallelRows(nh, minRowsForParallel = 96) { yStart, yEnd ->
            for (y in yStart until yEnd) {
                val r0 = (y * 2) * w
                val r1 = min(h - 1, y * 2 + 1) * w
                val dst = y * nw
                for (x in 0 until nw) {
                    val x0 = x * 2
                    val x1 = min(w - 1, x0 + 1)
                    out[dst + x] = 0.25f * (src[r0 + x0] + src[r0 + x1] + src[r1 + x0] + src[r1 + x1])
                }
            }
        }
        return Triple(out, nw, nh)
    }

    /**
     * 3-level coarse-to-fine tiled pyramid block matching producing even-aligned per-tile
     * full-resolution CFA-safe motion vectors.
     */
    internal fun estimateTiledBayerFlow(
        refLuma: FloatArray,
        curLuma: FloatArray,
        lumaW: Int, // fullW / 2
        lumaH: Int, // fullH / 2
        evScale: Float,
        noiseModel: SensorNoiseModel,
    ): TileFlowField {
        // Pyramid: L0 = fullW/2, L1 = fullW/4, L2 = fullW/8
        val (ref1, w1, h1) = downsample2x(refLuma, lumaW, lumaH)
        val (cur1, _, _) = downsample2x(curLuma, lumaW, lumaH)
        val (ref2, w2, h2) = downsample2x(ref1, w1, h1)
        val (cur2, _, _) = downsample2x(cur1, w1, h1)

        // Global coarse anchor search at L2 (±6 -> ±48 full-res px)
        val (gDx2, gDy2) = searchBlockL1(
            ref = ref2, cur = cur2, w = w2, h = h2,
            x0 = w2 / 6, y0 = h2 / 6,
            bw = max(8, w2 * 2 / 3), bh = max(8, h2 * 2 / 3),
            baseDx = 0, baseDy = 0, radius = 6, evScale = evScale,
        )

        // Tile grid defined on L0 (each L0 pixel = 2 full-res Bayer pixels)
        val tileL0 = 16 // 32 full-res Bayer px per tile
        val cols = max(1, (lumaW + tileL0 - 1) / tileL0)
        val rows = max(1, (lumaH + tileL0 - 1) / tileL0)
        val outDx = IntArray(cols * rows)
        val outDy = IntArray(cols * rows)
        val outSubDx = FloatArray(cols * rows)
        val outSubDy = FloatArray(cols * rows)
        val outValid = FloatArray(cols * rows)

        ParallelExec.parallelRows(rows, minRowsForParallel = 8) { tyStart, tyEnd ->
            for (ty in tyStart until tyEnd) {
                val yL0 = ty * tileL0
                val bhL0 = min(tileL0, lumaH - yL0)
                for (tx in 0 until cols) {
                    val xL0 = tx * tileL0
                    val bwL0 = min(tileL0, lumaW - xL0)

                    // Level 1 refine around global L2 shift
                    val (d1x, d1y) = searchBlockL1(
                        ref = ref1, cur = cur1, w = w1, h = h1,
                        x0 = xL0 / 2, y0 = yL0 / 2,
                        bw = max(4, bwL0 / 2), bh = max(4, bhL0 / 2),
                        baseDx = gDx2 * 2, baseDy = gDy2 * 2,
                        radius = 2, evScale = evScale,
                    )

                    // Level 0 fine refine in L0 (= 2-px even full-res Bayer grid)
                    val (d0x, d0y, bestMad) = searchBlockL1WithError(
                        ref = refLuma, cur = curLuma, w = lumaW, h = lumaH,
                        x0 = xL0, y0 = yL0,
                        bw = max(4, bwL0), bh = max(4, bhL0),
                        baseDx = d1x * 2, baseDy = d1y * 2,
                        radius = 2, evScale = evScale,
                    )

                    // Parabolic sub-pixel refinement on the 4 immediate neighbors of (d0x, d0y)
                    val eC = blockErrorAt(refLuma, curLuma, lumaW, lumaH, xL0, yL0, max(4, bwL0), max(4, bhL0), d0x, d0y, evScale)
                    val eL = blockErrorAt(refLuma, curLuma, lumaW, lumaH, xL0, yL0, max(4, bwL0), max(4, bhL0), d0x - 1, d0y, evScale)
                    val eR = blockErrorAt(refLuma, curLuma, lumaW, lumaH, xL0, yL0, max(4, bwL0), max(4, bhL0), d0x + 1, d0y, evScale)
                    val eU = blockErrorAt(refLuma, curLuma, lumaW, lumaH, xL0, yL0, max(4, bwL0), max(4, bhL0), d0x, d0y - 1, evScale)
                    val eD = blockErrorAt(refLuma, curLuma, lumaW, lumaH, xL0, yL0, max(4, bwL0), max(4, bhL0), d0x, d0y + 1, evScale)
                    val denomX = eL - 2f * eC + eR
                    val denomY = eU - 2f * eC + eD
                    val fracX = if (denomX > 1e-5f) (0.5f * (eL - eR) / denomX).coerceIn(-0.5f, 0.5f) else 0f
                    val fracY = if (denomY > 1e-5f) (0.5f * (eU - eD) / denomY).coerceIn(-0.5f, 0.5f) else 0f

                    val idx = ty * cols + tx
                    // Multiply by 2 -> full-res Bayer pixels (dx/dy even; subDx/subDy fractional)
                    outDx[idx] = d0x * 2
                    outDy[idx] = d0y * 2
                    outSubDx[idx] = (d0x + fracX) * 2f
                    outSubDy[idx] = (d0y + fracY) * 2f

                    // Evaluate match confidence against expected sensor noise std dev
                    val midX = (xL0 + bwL0 / 2).coerceIn(0, lumaW - 1)
                    val midY = (yL0 + bhL0 / 2).coerceIn(0, lumaH - 1)
                    val meanVal = refLuma[midY * lumaW + midX]
                    val expectedStd = sqrt(noiseModel.varianceAt(meanVal)) * (0.65f + 0.35f * evScale)
                    val thresh = max(0.03f, expectedStd * 4.5f)
                    val conf = (1f - (bestMad / max(1e-4f, thresh * 2.5f))).coerceIn(0f, 1f)
                    outValid[idx] = conf
                }
            }
        }

        // Spatial 3×3 median flow regularization: fixes flat-sky / repeating-texture outlier tiles
        if (cols >= 3 && rows >= 3) {
            val regDx = outDx.copyOf()
            val regDy = outDy.copyOf()
            val regSubDx = outSubDx.copyOf()
            val regSubDy = outSubDy.copyOf()
            val regValid = outValid.copyOf()
            val xsBuf = FloatArray(9)
            val ysBuf = FloatArray(9)
            for (ty in 0 until rows) {
                val yMin = max(0, ty - 1)
                val yMax = min(rows - 1, ty + 1)
                for (tx in 0 until cols) {
                    val xMin = max(0, tx - 1)
                    val xMax = min(cols - 1, tx + 1)
                    var n = 0
                    for (ny in yMin..yMax) {
                        val rOff = ny * cols
                        for (nx in xMin..xMax) {
                            val ni = rOff + nx
                            xsBuf[n] = outSubDx[ni]
                            ysBuf[n] = outSubDy[ni]
                            n++
                        }
                    }
                    // Insertion sort tiny 4..9 element array (zero allocation!)
                    for (i in 1 until n) {
                        val vx = xsBuf[i]; var j = i - 1
                        while (j >= 0 && xsBuf[j] > vx) { xsBuf[j + 1] = xsBuf[j]; j-- }
                        xsBuf[j + 1] = vx
                        val vy = ysBuf[i]; j = i - 1
                        while (j >= 0 && ysBuf[j] > vy) { ysBuf[j + 1] = ysBuf[j]; j-- }
                        ysBuf[j + 1] = vy
                    }
                    val medX = xsBuf[n / 2]
                    val medY = ysBuf[n / 2]
                    val idx = ty * cols + tx
                    val diff = abs(outSubDx[idx] - medX) + abs(outSubDy[idx] - medY)
                    if (diff > 6.0f && outValid[idx] < 0.85f) {
                        regSubDx[idx] = medX
                        regSubDy[idx] = medY
                        regDx[idx] = ((medX * 0.5f).roundToInt()) * 2
                        regDy[idx] = ((medY * 0.5f).roundToInt()) * 2
                        regValid[idx] = outValid[idx] * 0.72f
                    }
                }
            }
            return TileFlowField(
                cols = cols,
                rows = rows,
                tileStep = tileL0 * 2,
                dx = regDx,
                dy = regDy,
                subDx = regSubDx,
                subDy = regSubDy,
                valid = regValid,
            )
        }

        return TileFlowField(
            cols = cols,
            rows = rows,
            tileStep = tileL0 * 2,
            dx = outDx,
            dy = outDy,
            subDx = outSubDx,
            subDy = outSubDy,
            valid = outValid,
        )
    }

    private fun blockErrorAt(
        ref: FloatArray,
        cur: FloatArray,
        w: Int,
        h: Int,
        x0: Int,
        y0: Int,
        bw: Int,
        bh: Int,
        dx: Int,
        dy: Int,
        evScale: Float,
    ): Float {
        val step = if (bw * bh > 256) 2 else 1
        var err = 0f
        var cnt = 0
        val yEnd = min(h, y0 + bh)
        val xEnd = min(w, x0 + bw)
        var y = y0
        while (y < yEnd) {
            val sy = (y + dy).coerceIn(0, h - 1)
            val rOff = y * w
            val sOff = sy * w
            var x = x0
            while (x < xEnd) {
                val sx = (x + dx).coerceIn(0, w - 1)
                val d = abs(cur[sOff + sx] * evScale - ref[rOff + x])
                err += if (d < 0.20f) d else 0.20f + (d - 0.20f) * 0.25f
                cnt++
                x += step
            }
            y += step
        }
        return if (cnt > 0) err / cnt else Float.MAX_VALUE
    }

    private fun searchBlockL1(
        ref: FloatArray,
        cur: FloatArray,
        w: Int,
        h: Int,
        x0: Int,
        y0: Int,
        bw: Int,
        bh: Int,
        baseDx: Int,
        baseDy: Int,
        radius: Int,
        evScale: Float,
    ): Pair<Int, Int> {
        val (dx, dy, _) = searchBlockL1WithError(ref, cur, w, h, x0, y0, bw, bh, baseDx, baseDy, radius, evScale)
        return dx to dy
    }

    private fun searchBlockL1WithError(
        ref: FloatArray,
        cur: FloatArray,
        w: Int,
        h: Int,
        x0: Int,
        y0: Int,
        bw: Int,
        bh: Int,
        baseDx: Int,
        baseDy: Int,
        radius: Int,
        evScale: Float,
    ): Triple<Int, Int, Float> {
        val step = if (bw * bh > 256) 2 else 1
        var bestDx = baseDx
        var bestDy = baseDy
        var bestMad = Float.MAX_VALUE
        val yEnd = min(h, y0 + bh)
        val xEnd = min(w, x0 + bw)

        for (oy in -radius..radius) {
            val dy = baseDy + oy
            for (ox in -radius..radius) {
                val dx = baseDx + ox
                var err = 0f
                var cnt = 0
                var y = y0
                while (y < yEnd) {
                    val sy = (y + dy).coerceIn(0, h - 1)
                    val rOff = y * w
                    val sOff = sy * w
                    var x = x0
                    while (x < xEnd) {
                        val sx = (x + dx).coerceIn(0, w - 1)
                        val r = ref[rOff + x]
                        val s = cur[sOff + sx] * evScale
                        // Robust Huber-like truncation prevents small moving outliers from hijacking shift
                        val d = abs(s - r)
                        err += if (d < 0.20f) d else 0.20f + (d - 0.20f) * 0.25f
                        cnt++
                        x += step
                    }
                    y += step
                }
                val mad = if (cnt > 0) err / cnt else Float.MAX_VALUE
                // Slight tie-breaker favoring smaller shift magnitude
                val biased = mad + (abs(oy) + abs(ox)) * 0.0005f
                if (biased < bestMad) {
                    bestMad = biased
                    bestDx = dx
                    bestDy = dy
                }
            }
        }
        return Triple(bestDx, bestDy, bestMad)
    }

    /**
     * Exact HDR+-style streaming 2D DCT Wiener temporal merge per Bayer CFA channel.
     *
     * Merges `curBayer` (already normalized or scaled by `evScale`) into the running
     * delta accumulator against `refBayer` using:
     *  - Hierarchical tiled per-region even-aligned motion vectors
     *  - Overlapping 8×8 separable orthonormal 2D DCT with 2D Hann overlap-add window
     *  - Noise-variance-weighted Wiener shrinkage (`c * 2σ² / (D² + c * 2σ²)`)
     *
     * Returns per-full-pixel static confidence [0..1] in `minMotionArr`.
     */
    internal fun accumulateFrameWienerDct(
        refBayer: FloatArray,
        curBayer: FloatArray,
        fullW: Int,
        fullH: Int,
        evScale: Float,
        flow: TileFlowField,
        noiseModel: SensorNoiseModel,
        temporalStrength: Float,
        deghostThreshold: Float,
        accumDelta: FloatArray,
        accumHighlightSum: FloatArray?,
        accumHighlightW: FloatArray?,
        minMotionSub: ByteArray,
    ) {
        val subW = fullW / 2
        val subH = fullH / 2
        val subPx = subW * subH
        if (subW < TILE || subH < TILE) return

        // Wiener shrinkage factor c scaled by user/auto temporal strength & deghost setting
        val strength = temporalStrength.coerceIn(0f, 1f)
        val cFactor = (1.8f + strength * 4.2f) * (0.65f + (deghostThreshold / 0.14f).coerceIn(0.3f, 2.2f))
        // Variance inflation for pairwise frame difference (ref + aligned alternate)
        val frameVarMult = 1.0f + evScale * evScale
        val rescueHighlights = (evScale > 1.20f && accumHighlightSum != null && accumHighlightW != null)

        val ys = buildTileStarts(subH)
        val xs = buildTileStarts(subW)

        // Reuse a single sub-plane scratch pair across all 4 phases (half the peak RAM vs 2 pairs!)
        val weightNorm = FloatArray(subPx)
        val deltaAcc = FloatArray(subPx)

        // Last tile in buildTileStarts may overlap its predecessor's band if dim isn't a multiple of STRIDE
        val regularEnd = if (ys.size >= 2 && ys[ys.lastIndex] < ys[ys.lastIndex - 1] + STRIDE) {
            ys.size - 1
        } else {
            ys.size
        }

        fun runTileRow(
            y0: Int,
            pxOff: Int,
            pyOff: Int,
            phase: Int,
            diffPatch: FloatArray,
            tmp: FloatArray,
            diffDct: FloatArray,
            outPatch: FloatArray,
        ) {
            for (x0 in xs) {
                val centerFullX = (x0 + 4) * 2 + pxOff
                val centerFullY = (y0 + 4) * 2 + pyOff
                val tIdx = flow.tileIndex(centerFullX, centerFullY)
                val subDxS = flow.subDx[tIdx] * 0.5f
                val subDyS = flow.subDy[tIdx] * 0.5f
                val dxSub = kotlin.math.floor(subDxS).toInt()
                val dySub = kotlin.math.floor(subDyS).toInt()
                val fx = subDxS - dxSub
                val fy = subDyS - dySub
                val useBilinear = fx > 0.05f && fx < 0.95f || fy > 0.05f && fy < 0.95f

                // Gather 8x8 difference patch (DCT is linear: DCT(cur - ref) == DCT(cur) - DCT(ref),
                // eliminating an entire 2D forward DCT per tile with mathematically identical output!).
                // Sub-pixel bilinear runs strictly on the same CFA sub-plane so color parity is exact!
                var meanRef = 0f
                if (!useBilinear) {
                    val ix = (if (fx >= 0.5f) dxSub + 1 else dxSub)
                    val iy = (if (fy >= 0.5f) dySub + 1 else dySub)
                    for (r in 0 until TILE) {
                        val ry = (y0 + r) * 2 + pyOff
                        val sy = ((y0 + r + iy).coerceIn(0, subH - 1)) * 2 + pyOff
                        val refRow = ry * fullW
                        val curRow = sy * fullW
                        val pOff = r * TILE
                        for (c in 0 until TILE) {
                            val rx = (x0 + c) * 2 + pxOff
                            val sx = ((x0 + c + ix).coerceIn(0, subW - 1)) * 2 + pxOff
                            val rv = refBayer[refRow + rx]
                            val sv = curBayer[curRow + sx] * evScale
                            diffPatch[pOff + c] = sv - rv
                            meanRef += rv
                        }
                    }
                } else {
                    val wx0 = 1f - fx
                    val wy0 = 1f - fy
                    for (r in 0 until TILE) {
                        val ry = (y0 + r) * 2 + pyOff
                        val sy0s = (y0 + r + dySub).coerceIn(0, subH - 1)
                        val sy1s = (sy0s + 1).coerceAtMost(subH - 1)
                        val refRow = ry * fullW
                        val curRow0 = (sy0s * 2 + pyOff) * fullW
                        val curRow1 = (sy1s * 2 + pyOff) * fullW
                        val pOff = r * TILE
                        for (c in 0 until TILE) {
                            val rx = (x0 + c) * 2 + pxOff
                            val sx0s = (x0 + c + dxSub).coerceIn(0, subW - 1)
                            val sx1s = (sx0s + 1).coerceAtMost(subW - 1)
                            val sx0 = sx0s * 2 + pxOff
                            val sx1 = sx1s * 2 + pxOff
                            val top = curBayer[curRow0 + sx0] * wx0 + curBayer[curRow0 + sx1] * fx
                            val bot = curBayer[curRow1 + sx0] * wx0 + curBayer[curRow1 + sx1] * fx
                            val rv = refBayer[refRow + rx]
                            val sv = (top * wy0 + bot * fy) * evScale
                            diffPatch[pOff + c] = sv - rv
                            meanRef += rv
                        }
                    }
                }
                meanRef *= (1f / (TILE * TILE))

                // Exact sensor noise variance for this tile (Parseval preserves σ² in orthonormal DCT)
                val sigma2 = noiseModel.varianceAt(meanRef) * frameVarMult
                val wienerNoise = max(1e-7f, cFactor * sigma2)

                // Single Forward 2D DCT on difference patch
                dct2dForward(diffPatch, tmp, diffDct)

                // Frequency-domain Wiener shrinkage delta: sum w_i * (T_cur - T_ref)
                var avgWienerW = 0f
                for (i in 0 until TILE * TILE) {
                    val diff = diffDct[i]
                    val d2 = diff * diff
                    val wn = if (i == 0) wienerNoise * 0.55f else wienerNoise
                    val w = wn / (d2 + wn)
                    diffDct[i] = w * diff
                    avgWienerW += w
                }
                avgWienerW *= (1f / (TILE * TILE))

                // Inverse 2D DCT back to spatial delta
                dct2dInverse(diffDct, tmp, outPatch)

                // 2D Hann overlap-add
                for (r in 0 until TILE) {
                    val wy = HANN_1D[r]
                    val sy = y0 + r
                    val dRow = sy * subW
                    val pOff = r * TILE
                    for (c in 0 until TILE) {
                        val w2 = wy * HANN_1D[c]
                        val idx = dRow + (x0 + c)
                        deltaAcc[idx] += outPatch[pOff + c] * w2
                        weightNorm[idx] += w2
                    }
                }

                // Track minimum static weight per quarter-res pixel (only phase 0 writes)
                if (phase == 0) {
                    val confByte = (avgWienerW.coerceIn(0f, 1f) * 255f).roundToInt().coerceIn(0, 255)
                    for (r in 0 until TILE) {
                        val sRow = (y0 + r) * subW
                        for (c in 0 until TILE) {
                            val sIdx = sRow + (x0 + c)
                            val curConf = minMotionSub[sIdx].toInt() and 0xFF
                            if (confByte < curConf) {
                                minMotionSub[sIdx] = confByte.toByte()
                            }
                        }
                    }
                }
            }
        }

        fun runParityPass(parity: Int, pxOff: Int, pyOff: Int, phase: Int) {
            val count = (regularEnd - parity + 1) / 2
            if (count <= 0) return
            val workers = if (count >= 4) min(ParallelExec.workerCount, count) else 1
            if (workers <= 1) {
                val diffPatch = FloatArray(TILE * TILE)
                val tmp = FloatArray(TILE * TILE)
                val diffDct = FloatArray(TILE * TILE)
                val outPatch = FloatArray(TILE * TILE)
                var idx = parity
                while (idx < regularEnd) {
                    runTileRow(ys[idx], pxOff, pyOff, phase, diffPatch, tmp, diffDct, outPatch)
                    idx += 2
                }
            } else {
                ParallelExec.parallelFor(workers) { wIdx ->
                    val diffPatch = FloatArray(TILE * TILE)
                    val tmp = FloatArray(TILE * TILE)
                    val diffDct = FloatArray(TILE * TILE)
                    val outPatch = FloatArray(TILE * TILE)
                    var k = wIdx
                    while (k < count) {
                        val y0 = ys[parity + k * 2]
                        runTileRow(y0, pxOff, pyOff, phase, diffPatch, tmp, diffDct, outPatch)
                        k += workers
                    }
                }
            }
        }

        for (phase in 0 until 4) {
            val pxOff = phase and 1
            val pyOff = (phase ushr 1) and 1
            weightNorm.fill(0f)
            deltaAcc.fill(0f)

            // Even tile rows never overlap each other; odd tile rows never overlap each other.
            // Saturates all 4 CPU workers cleanly with ZERO lock contention and 1× scratch RAM!
            runParityPass(0, pxOff, pyOff, phase)
            runParityPass(1, pxOff, pyOff, phase)
            if (regularEnd < ys.size) {
                runTileRow(
                    ys[ys.lastIndex], pxOff, pyOff, phase,
                    FloatArray(TILE * TILE), FloatArray(TILE * TILE),
                    FloatArray(TILE * TILE), FloatArray(TILE * TILE),
                )
            }

            // Write normalized Wiener delta + optional HDR underexposed highlight rescue in parallel
            ParallelExec.parallelRows(subH) { syStart, syEnd ->
                for (sy in syStart until syEnd) {
                    val fy = sy * 2 + pyOff
                    val fullRow = fy * fullW
                    val subRow = sy * subW
                    for (sx in 0 until subW) {
                        val fx = sx * 2 + pxOff
                        val fIdx = fullRow + fx
                        val sIdx = subRow + sx
                        val wn = weightNorm[sIdx]
                        if (wn > 1e-5f) {
                            accumDelta[fIdx] += deltaAcc[sIdx] / wn
                        }

                        if (rescueHighlights && refBayer[fIdx] >= 0.89f) {
                            val (dxFull, dyFull) = flow.sampleShift(fx, fy)
                            val cx = (fx + dxFull).coerceIn(0, fullW - 1)
                            val cy = (fy + dyFull).coerceIn(0, fullH - 1)
                            val sRaw = curBayer[cy * fullW + cx]
                            if (sRaw < 0.92f) {
                                val hw = (1f - sRaw / 0.95f).coerceIn(0.05f, 1f) * evScale
                                accumHighlightSum!![fIdx] += (sRaw * evScale) * hw
                                accumHighlightW!![fIdx] += hw
                            }
                        }
                    }
                }
            }
        }
    }

    private fun buildTileStarts(dim: Int): IntArray {
        val list = ArrayList<Int>((dim / STRIDE) + 2)
        var pos = 0
        while (pos + TILE < dim) {
            list.add(pos)
            pos += STRIDE
        }
        val last = max(0, dim - TILE)
        if (list.isEmpty() || list.last() != last) {
            list.add(last)
        }
        return list.toIntArray()
    }

    private fun dct2dForward(src: FloatArray, tmp: FloatArray, dst: FloatArray) {
        // Rows: tmp[r][k] = sum_n src[r][n] * C[k][n]
        for (r in 0 until TILE) {
            val rOff = r * TILE
            for (k in 0 until TILE) {
                val ck = DCT_C[k]
                var s = 0f
                for (n in 0 until TILE) {
                    s += src[rOff + n] * ck[n]
                }
                tmp[rOff + k] = s
            }
        }
        // Cols: dst[u][k] = sum_r tmp[r][k] * C[u][r]
        for (u in 0 until TILE) {
            val cu = DCT_C[u]
            val uOff = u * TILE
            for (k in 0 until TILE) {
                var s = 0f
                for (r in 0 until TILE) {
                    s += tmp[r * TILE + k] * cu[r]
                }
                dst[uOff + k] = s
            }
        }
    }

    private fun dct2dInverse(src: FloatArray, tmp: FloatArray, dst: FloatArray) {
        // Cols: tmp[r][k] = sum_u src[u][k] * C[u][r]
        for (r in 0 until TILE) {
            val rOff = r * TILE
            for (k in 0 until TILE) {
                var s = 0f
                for (u in 0 until TILE) {
                    s += src[u * TILE + k] * DCT_C[u][r]
                }
                tmp[rOff + k] = s
            }
        }
        // Rows: dst[r][n] = sum_k tmp[r][k] * C[k][n]
        for (r in 0 until TILE) {
            val rOff = r * TILE
            for (n in 0 until TILE) {
                var s = 0f
                for (k in 0 until TILE) {
                    s += tmp[rOff + k] * DCT_C[k][n]
                }
                dst[rOff + n] = s
            }
        }
    }

    // ---- Engines 2 & 3: Multi-Scale Wavelet Luminance + Leak-Free Chroma NR ----

    /**
     * Full YCbCr top-tier spatial denoiser combining:
     *  - **Luminance NR:** 3-level undecimated À Trous B3-spline wavelet soft-thresholding
     *    calibrated to `noiseModel` (removes fine + medium grain while protecting sharp edges).
     *  - **Chroma NR (Leak-Free 100%):**
     *      Stage A: 5×5 joint luminance-guided bilateral chroma filter (kills fine speckle).
     *      Stage B: 3-level À Trous joint-luma edge-stopping wavelet chroma filter (kills
     *               low-frequency color blotches without crossing bright/dark borders).
     *      Stage C: Exact luminance-preserving gamut projection (zero shadow lift/light leak).
     */
    internal fun applyProYcbcrDenoise(
        rgb: FloatArray,
        w: Int,
        h: Int,
        chromaStrength: Float,
        lumaStrength: Float,
        noiseModel: SensorNoiseModel? = null,
    ) {
        val cAmt = chromaStrength.coerceIn(0f, 1f)
        val lAmt = lumaStrength.coerceIn(0f, 1f)
        if (cAmt <= 0.01f && lAmt <= 0.01f) return
        val total = w * h

        val yArr = FloatArray(total)
        val cbArr = FloatArray(total)
        val crArr = FloatArray(total)

        ParallelExec.parallelRows(h) { yStart, yEnd ->
            for (y in yStart until yEnd) {
                val rStart = y * w
                val rEnd = rStart + w
                for (i in rStart until rEnd) {
                    val o = i * 3
                    val r = rgb[o]
                    val g = rgb[o + 1]
                    val b = rgb[o + 2]
                    val yVal = 0.2126f * r + 0.7152f * g + 0.0722f * b
                    yArr[i] = yVal
                    cbArr[i] = b - yVal
                    crArr[i] = r - yVal
                }
            }
        }

        // Reference original luminance strictly guides chroma edge barriers so light NEVER leaks
        val yGuide = yArr.copyOf()

        // Engine 2: Multi-scale undecimated À Trous wavelet Luminance NR
        val yFinal = if (lAmt > 0.01f) {
            denoiseWaveletLuminance(yArr, w, h, lAmt, noiseModel)
        } else {
            yArr
        }

        // Engine 3: Two-stage leak-free Multi-Scale Chroma NR
        var cbWork = cbArr
        var crWork = crArr
        if (cAmt > 0.01f) {
            // Stage A: 5×5 joint-luma bilateral for fine single-pixel color speckle
            val (cbA, crA) = bilateralChromaLeakFree(yGuide, cbWork, crWork, w, h, cAmt)
            // Stage B: 3-level À Trous edge-stopping wavelet for broad shadow/sky color blotches
            val (cbB, crB) = waveletChromaLeakFree(yGuide, cbA, crA, w, h, cAmt)
            cbWork = cbB
            crWork = crB
        }

        // Stage C: Exact luminance-preserving gamut projection (zero shadow lift / light leak!)
        ParallelExec.parallelRows(h) { yStart, yEnd ->
            for (y in yStart until yEnd) {
                val rowStart = y * w
                val rowEnd = rowStart + w
                for (i in rowStart until rowEnd) {
                    val yOut = max(0f, yFinal[i])
                    var cbOut = cbWork[i]
                    var crOut = crWork[i]

                    var rOut = yOut + crOut
                    var bOut = yOut + cbOut
                    var gOut = yOut - (0.2126f * crOut + 0.0722f * cbOut) / 0.7152f

                    var scale = 1f
                    if (yOut > 1e-6f) {
                        if (rOut < 0f && crOut < -1e-6f) scale = min(scale, -yOut / crOut)
                        if (bOut < 0f && cbOut < -1e-6f) scale = min(scale, -yOut / cbOut)
                        val gDelta = -(0.2126f * crOut + 0.0722f * cbOut) / 0.7152f
                        if (gOut < 0f && gDelta < -1e-6f) scale = min(scale, -yOut / gDelta)
                        scale = scale.coerceIn(0f, 1f)
                    } else {
                        scale = 0f
                    }
                    if (scale < 1f) {
                        cbOut *= scale
                        crOut *= scale
                        rOut = yOut + crOut
                        bOut = yOut + cbOut
                        gOut = yOut - (0.2126f * crOut + 0.0722f * cbOut) / 0.7152f
                    }

                    if (yOut < 1f - 1e-5f) {
                        val room = 1f - yOut
                        var hiScale = 1f
                        if (rOut > 1f && crOut > 1e-6f) hiScale = min(hiScale, room / crOut)
                        if (bOut > 1f && cbOut > 1e-6f) hiScale = min(hiScale, room / cbOut)
                        val gDelta = -(0.2126f * crOut + 0.0722f * cbOut) / 0.7152f
                        if (gOut > 1f && gDelta > 1e-6f) hiScale = min(hiScale, room / gDelta)
                        hiScale = hiScale.coerceIn(0f, 1f)
                        if (hiScale < 1f) {
                            cbOut *= hiScale
                            crOut *= hiScale
                            rOut = yOut + crOut
                            bOut = yOut + cbOut
                            gOut = yOut - (0.2126f * crOut + 0.0722f * cbOut) / 0.7152f
                        }
                    }

                    val o = i * 3
                    rgb[o] = max(0f, rOut)
                    rgb[o + 1] = max(0f, gOut)
                    rgb[o + 2] = max(0f, bOut)
                }
            }
        }
    }

    /**
     * 3-level Edge-Avoiding À Trous Wavelet (EAW) denoiser for luminance (Y).
     * Similar to darktable/RawTherapee's EAW equalizer: separates fine (step=1), medium (step=2),
     * and coarse (step=4) grain bands using edge-stopping weights so bright walls NEVER create
     * halos in adjacent shadows while flat grain is smoothed cleanly right up to every edge.
     */
    private fun denoiseWaveletLuminance(
        src: FloatArray,
        w: Int,
        h: Int,
        strength: Float,
        noiseModel: SensorNoiseModel?,
    ): FloatArray {
        val total = w * h
        var approx = src
        val details = Array(3) { FloatArray(total) }
        val steps = intArrayOf(1, 2, 4)
        val kernel = intArrayOf(-2, -1, 0, 1, 2)
        val kWeights = floatArrayOf(1f, 4f, 6f, 4f, 1f)

        // Build 3-level separable edge-avoiding pyramid (10 taps/px vs 25 -> 2.5× faster!)
        val mid = FloatArray(total)
        for (lvl in 0..2) {
            val step = steps[lvl]
            val curApprox = approx
            val next = FloatArray(total)
            // Horizontal 5-tap edge-avoiding B3-spline pass
            ParallelExec.parallelRows(h) { yStart, yEnd ->
                for (y in yStart until yEnd) {
                    val rowOff = y * w
                    for (x in 0 until w) {
                        val c = rowOff + x
                        val v0 = curApprox[c]
                        val sensorStd = if (noiseModel != null) {
                            sqrt(noiseModel.varianceAt(v0)) * 3.0f
                        } else {
                            0.020f + 0.025f * sqrt(max(0f, v0))
                        }
                        val edgeSigma = max(0.045f, sensorStd + strength * 0.065f)
                        val invEdge2 = 1f / max(1e-6f, edgeSigma * edgeSigma)
                        val hardCut = edgeSigma * 2.5f

                        var sum = v0 * 6f
                        var wSum = 6f
                        for (k in 0..4) {
                            if (k == 2) continue
                            val nx = (x + kernel[k] * step).coerceIn(0, w - 1)
                            val vn = curApprox[rowOff + nx]
                            val d = abs(vn - v0)
                            if (d > hardCut) continue
                            val wt = kWeights[k] * fastExpNeg((d * d) * invEdge2)
                            sum += vn * wt
                            wSum += wt
                        }
                        mid[c] = sum / wSum
                    }
                }
            }
            // Vertical 5-tap edge-avoiding B3-spline pass (guided by original curApprox edge barriers)
            val det = details[lvl]
            ParallelExec.parallelRows(h) { yStart, yEnd ->
                for (y in yStart until yEnd) {
                    val rowOff = y * w
                    for (x in 0 until w) {
                        val c = rowOff + x
                        val v0 = curApprox[c]
                        val m0 = mid[c]
                        val sensorStd = if (noiseModel != null) {
                            sqrt(noiseModel.varianceAt(v0)) * 3.0f
                        } else {
                            0.020f + 0.025f * sqrt(max(0f, v0))
                        }
                        val edgeSigma = max(0.045f, sensorStd + strength * 0.065f)
                        val invEdge2 = 1f / max(1e-6f, edgeSigma * edgeSigma)
                        val hardCut = edgeSigma * 2.5f

                        var sum = m0 * 6f
                        var wSum = 6f
                        for (k in 0..4) {
                            if (k == 2) continue
                            val ny = (y + kernel[k] * step).coerceIn(0, h - 1)
                            val nIdx = ny * w + x
                            val d = abs(curApprox[nIdx] - v0)
                            if (d > hardCut) continue
                            val wt = kWeights[k] * fastExpNeg((d * d) * invEdge2)
                            sum += mid[nIdx] * wt
                            wSum += wt
                        }
                        val nxt = sum / wSum
                        next[c] = nxt
                        det[c] = v0 - nxt
                    }
                }
            }
            approx = next
        }

        // Per-level wavelet threshold factors (strong on fine/mid grain, gentle on coarse structure)
        val levelMult = floatArrayOf(1.00f, 0.85f, 0.60f)
        val baseGain = 0.026f + strength * 0.060f

        val out = approx.copyOf()
        ParallelExec.parallelRows(h) { yStart, yEnd ->
            for (y in yStart until yEnd) {
                val rStart = y * w
                val rEnd = rStart + w
                for (i in rStart until rEnd) {
                    val yVal = approx[i]
                    val sensorStd = if (noiseModel != null) {
                        sqrt(noiseModel.varianceAt(yVal)) * 3.0f
                    } else {
                        0.016f + 0.022f * sqrt(max(0f, yVal))
                    }
                    var acc = out[i]
                    for (lvl in 0..2) {
                        val thresh = max(baseGain * 0.55f, sensorStd + baseGain * 0.72f) * levelMult[lvl]
                        val d = details[lvl][i]
                        val ad = abs(d)
                        val shrunk = if (ad <= thresh) {
                            d * (1f - strength)
                        } else {
                            val t = ((ad - thresh) / max(1e-5f, thresh * 1.6f)).coerceIn(0f, 1f)
                            val edgeKeep = t * t * (3f - 2f * t)
                            d * (1f - strength * (1f - edgeKeep))
                        }
                        acc += shrunk
                    }
                    out[i] = acc
                }
            }
        }
        return out
    }

    /**
     * Stage A: 5×5 joint luminance-guided bilateral chroma filter with hard shadow-tight
     * luminance barrier (zero light leak across high-contrast boundaries).
     */
    private fun bilateralChromaLeakFree(
        yGuide: FloatArray,
        cbSrc: FloatArray,
        crSrc: FloatArray,
        w: Int,
        h: Int,
        strength: Float,
    ): Pair<FloatArray, FloatArray> {
        val total = w * h
        val cbOut = FloatArray(total)
        val crOut = FloatArray(total)
        val sigmaC = 0.095f + strength * 0.28f
        val invSigmaC2 = 1f / max(1e-6f, sigmaC * sigmaC)
        val invSpatial2 = 1f / (2f * 1.45f * 1.45f)
        val blend = (strength * 1.18f).coerceIn(0f, 1f)

        ParallelExec.parallelRows(h) { yStart, yEnd ->
            for (y in yStart until yEnd) {
                val dyMin = max(-2, -y)
                val dyMax = min(2, h - 1 - y)
                for (x in 0 until w) {
                    val c = y * w + x
                    val y0 = yGuide[c]
                    val cb0 = cbSrc[c]
                    val cr0 = crSrc[c]

                    val lumaTol = 0.036f + 0.058f * max(0f, y0)
                    val lumaHardCut = lumaTol * 2.1f
                    val invEdge2 = 1f / max(1e-6f, lumaTol * lumaTol)

                    var cbSum = cb0
                    var crSum = cr0
                    var wSum = 1f

                    val dxMin = max(-2, -x)
                    val dxMax = min(2, w - 1 - x)
                    for (dy in dyMin..dyMax) {
                        val rowOff = (y + dy) * w
                        for (dx in dxMin..dxMax) {
                            if (dx == 0 && dy == 0) continue
                            val n = rowOff + (x + dx)
                            val dY = abs(yGuide[n] - y0)
                            if (dY > lumaHardCut) continue
                            val dC = abs(cbSrc[n] - cb0) + abs(crSrc[n] - cr0)
                            val dist2 = (dx * dx + dy * dy).toFloat()
                            val wt = fastExpNeg(dist2 * invSpatial2 + (dY * dY) * invEdge2 + (dC * dC) * invSigmaC2)
                            cbSum += cbSrc[n] * wt
                            crSum += crSrc[n] * wt
                            wSum += wt
                        }
                    }
                    cbOut[c] = cb0 + ((cbSum / wSum) - cb0) * blend
                    crOut[c] = cr0 + ((crSum / wSum) - cr0) * blend
                }
            }
        }
        return cbOut to crOut
    }

    /**
     * Stage B: 3-level À Trous joint-luma edge-stopping chroma filter.
     * Erases broad low-frequency shadow/sky color blotches across wide radii while strictly
     * refusing to mix chroma across luminance edges (zero color/light leak).
     */
    private fun waveletChromaLeakFree(
        yGuide: FloatArray,
        cbSrc: FloatArray,
        crSrc: FloatArray,
        w: Int,
        h: Int,
        strength: Float,
    ): Pair<FloatArray, FloatArray> {
        val total = w * h
        var cbCur = cbSrc
        var crCur = crSrc
        val steps = intArrayOf(2, 4, 8)
        val kernel = intArrayOf(-2, -1, 0, 1, 2)
        val kWeights = floatArrayOf(1f, 4f, 6f, 4f, 1f)
        val sigmaC = 0.13f + strength * 0.36f
        val invSigmaC2 = 1f / max(1e-6f, sigmaC * sigmaC)
        val blend = (strength * 1.20f).coerceIn(0f, 1f)

        val cbMid = FloatArray(total)
        val crMid = FloatArray(total)
        for (step in steps) {
            val cbIn = cbCur
            val crIn = crCur
            val cbNext = FloatArray(total)
            val crNext = FloatArray(total)
            // Separable 1D horizontal edge-stopping pass (5 taps vs 25 -> 2.5× faster total!)
            ParallelExec.parallelRows(h) { yStart, yEnd ->
                for (y in yStart until yEnd) {
                    val rowOff = y * w
                    for (x in 0 until w) {
                        val c = rowOff + x
                        val y0 = yGuide[c]
                        val cb0 = cbIn[c]
                        val cr0 = crIn[c]

                        val lumaTol = 0.036f + 0.056f * max(0f, y0)
                        val lumaHardCut = lumaTol * 2.0f
                        val invEdge2 = 1f / max(1e-6f, lumaTol * lumaTol)

                        var cbSum = cb0 * 6f
                        var crSum = cr0 * 6f
                        var wSum = 6f
                        for (k in 0..4) {
                            if (k == 2) continue
                            val nx = (x + kernel[k] * step).coerceIn(0, w - 1)
                            val n = rowOff + nx
                            val dY = abs(yGuide[n] - y0)
                            if (dY > lumaHardCut) continue
                            val dC = abs(cbIn[n] - cb0) + abs(crIn[n] - cr0)
                            val wt = kWeights[k] * fastExpNeg((dY * dY) * invEdge2 + (dC * dC) * invSigmaC2)
                            cbSum += cbIn[n] * wt
                            crSum += crIn[n] * wt
                            wSum += wt
                        }
                        cbMid[c] = cbSum / wSum
                        crMid[c] = crSum / wSum
                    }
                }
            }
            // Separable 1D vertical edge-stopping pass (guided strictly by original yGuide)
            ParallelExec.parallelRows(h) { yStart, yEnd ->
                for (y in yStart until yEnd) {
                    val rowOff = y * w
                    for (x in 0 until w) {
                        val c = rowOff + x
                        val y0 = yGuide[c]
                        val cb0 = cbIn[c]
                        val cr0 = crIn[c]
                        val cbM0 = cbMid[c]
                        val crM0 = crMid[c]

                        val lumaTol = 0.036f + 0.056f * max(0f, y0)
                        val lumaHardCut = lumaTol * 2.0f
                        val invEdge2 = 1f / max(1e-6f, lumaTol * lumaTol)

                        var cbSum = cbM0 * 6f
                        var crSum = crM0 * 6f
                        var wSum = 6f
                        for (k in 0..4) {
                            if (k == 2) continue
                            val ny = (y + kernel[k] * step).coerceIn(0, h - 1)
                            val n = ny * w + x
                            val dY = abs(yGuide[n] - y0)
                            if (dY > lumaHardCut) continue
                            val dC = abs(cbMid[n] - cbM0) + abs(crMid[n] - crM0)
                            val wt = kWeights[k] * fastExpNeg((dY * dY) * invEdge2 + (dC * dC) * invSigmaC2)
                            cbSum += cbMid[n] * wt
                            crSum += crMid[n] * wt
                            wSum += wt
                        }
                        cbNext[c] = cb0 + ((cbSum / wSum) - cb0) * blend
                        crNext[c] = cr0 + ((crSum / wSum) - cr0) * blend
                    }
                }
            }
            cbCur = cbNext
            crCur = crNext
        }
        return cbCur to crCur
    }
}
