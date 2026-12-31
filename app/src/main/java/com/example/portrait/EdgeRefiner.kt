package com.example.portrait

import android.graphics.Bitmap
import com.example.raw.ParallelExec
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * High-precision RGB Color-Covariance Guided Filter & Alpha Matting Refiner
 * for Portrait cutouts and monocular depth maps (He, Sun & Tang, TPAMI 2013).
 *
 * Compared to separable bilateral filtering:
 *  - Eliminates cross-shaped blur smears on curved shoulders, ears, and stray hair.
 *  - Solves the local 3x3 RGB linear model `q = a^T * I + b` so hair wisps and leaf
 *    gaps snap cleanly onto the true high-res RGB silhouette.
 *  - Runs in O(N) time independent of filter radius using sliding-window box sums
 *    parallelized across [ParallelExec.parallelRows].
 */
object EdgeRefiner {

    /**
     * Reusable downscaled RGB guide shared across mask and depth refinement passes
     * so the full-res source bitmap is only downscaled and unpacked once.
     */
    class RgbGuide internal constructor(
        val width: Int,
        val height: Int,
        internal val r: FloatArray,
        internal val g: FloatArray,
        internal val b: FloatArray,
        // Precomputed quadratic terms for fast O(1) covariance computation
        internal val rr: FloatArray,
        internal val rg: FloatArray,
        internal val rb: FloatArray,
        internal val gg: FloatArray,
        internal val gb: FloatArray,
        internal val bb: FloatArray,
    )

    fun buildGuide(guideBitmap: Bitmap, maxGuideEdge: Int = 768): RgbGuide? {
        if (guideBitmap.isRecycled) return null
        val srcW = guideBitmap.width.coerceAtLeast(1)
        val srcH = guideBitmap.height.coerceAtLeast(1)
        val scale = (maxGuideEdge.toFloat() / max(srcW, srcH).toFloat()).coerceAtMost(1f)
        val gw = (srcW * scale).roundToInt().coerceAtLeast(16)
        val gh = (srcH * scale).roundToInt().coerceAtLeast(16)
        val count = gw * gh

        val scaledGuide = if (gw != srcW || gh != srcH) {
            Bitmap.createScaledBitmap(guideBitmap, gw, gh, true)
        } else {
            guideBitmap
        }
        val pixels = IntArray(count)
        scaledGuide.getPixels(pixels, 0, gw, 0, 0, gw, gh)
        if (scaledGuide !== guideBitmap) {
            scaledGuide.recycle()
        }

        val guideR = FloatArray(count)
        val guideG = FloatArray(count)
        val guideB = FloatArray(count)
        val rr = FloatArray(count)
        val rg = FloatArray(count)
        val rb = FloatArray(count)
        val gg = FloatArray(count)
        val gb = FloatArray(count)
        val bb = FloatArray(count)
        val inv255 = 1f / 255f

        ParallelExec.parallelRows(gh, minRowsForParallel = 64) { yStart, yEnd ->
            val start = yStart * gw
            val end = yEnd * gw
            for (i in start until end) {
                val px = pixels[i]
                val r = ((px ushr 16) and 0xFF) * inv255
                val g = ((px ushr 8) and 0xFF) * inv255
                val b = (px and 0xFF) * inv255
                guideR[i] = r
                guideG[i] = g
                guideB[i] = b
                rr[i] = r * r
                rg[i] = r * g
                rb[i] = r * b
                gg[i] = g * g
                gb[i] = g * b
                bb[i] = b * b
            }
        }
        return RgbGuide(gw, gh, guideR, guideG, guideB, rr, rg, rb, gg, gb, bb)
    }

    /**
     * Convenience wrapper for testing or standalone guide arrays (pure Kotlin, no Bitmap).
     */
    internal fun buildGuideFromRgb(
        width: Int,
        height: Int,
        r: FloatArray,
        g: FloatArray,
        b: FloatArray,
    ): RgbGuide {
        val count = width * height
        val rr = FloatArray(count)
        val rg = FloatArray(count)
        val rb = FloatArray(count)
        val gg = FloatArray(count)
        val gb = FloatArray(count)
        val bb = FloatArray(count)
        for (i in 0 until count) {
            val rv = r[i]; val gv = g[i]; val bv = b[i]
            rr[i] = rv * rv; rg[i] = rv * gv; rb[i] = rv * bv
            gg[i] = gv * gv; gb[i] = gv * bv; bb[i] = bv * bv
        }
        return RgbGuide(width, height, r, g, b, rr, rg, rb, gg, gb, bb)
    }

    /**
     * Backward-compatible entry point delegating to RGB Guided Filter.
     */
    fun refineWithRgbJointBilateral(
        map: FloatArray,
        mapW: Int,
        mapH: Int,
        guideBitmap: Bitmap,
        maxGuideEdge: Int = 768,
        radius: Int = 6,
        sigmaColor: Float = 0.06f,
        @Suppress("UNUSED_PARAMETER") sigmaSpace: Float = 3.2f,
        isMask: Boolean = false,
    ): Triple<FloatArray, Int, Int> {
        if (mapW <= 1 || mapH <= 1 || map.isEmpty() || guideBitmap.isRecycled) {
            return Triple(map, mapW, mapH)
        }
        val guide = buildGuide(guideBitmap, maxGuideEdge) ?: return Triple(map, mapW, mapH)
        return refineWithGuide(
            map = map,
            mapW = mapW,
            mapH = mapH,
            guide = guide,
            radius = radius,
            sigmaColor = sigmaColor,
            isMask = isMask,
        )
    }

    /**
     * Refines a normalized `[0..1]` single-channel [map] using the 3x3 RGB Color Guided Filter.
     *
     * When [isMask] is true, runs a gentle hair-preserving soft stretch over `[0.06..0.94]`
     * (never crushes wispy hair strands like the old `[0.18..0.82]` hard S-curve).
     */
    fun refineWithGuide(
        map: FloatArray,
        mapW: Int,
        mapH: Int,
        guide: RgbGuide,
        radius: Int = 6,
        sigmaColor: Float = 0.06f,
        @Suppress("UNUSED_PARAMETER") sigmaSpace: Float = 3.2f,
        isMask: Boolean = false,
        epsOverride: Float? = null,
    ): Triple<FloatArray, Int, Int> {
        if (mapW <= 1 || mapH <= 1 || map.isEmpty()) {
            return Triple(map, mapW, mapH)
        }
        val eps = (epsOverride ?: (sigmaColor * sigmaColor)).coerceAtLeast(1e-5f)
        val src = resampleBilinear(map, mapW, mapH, guide.width, guide.height)
        val refined = guidedFilterRgb(guide, src, radius.coerceIn(1, 16), eps)
        if (isMask) {
            val count = refined.size
            ParallelExec.parallelRows(guide.height, minRowsForParallel = 64) { yStart, yEnd ->
                val s = yStart * guide.width
                val e = min(count, yEnd * guide.width)
                for (i in s until e) {
                    refined[i] = softHairAlpha(refined[i])
                }
            }
        }
        return Triple(refined, guide.width, guide.height)
    }

    /**
     * Two-stage coarse-to-fine Guided Filter for portrait hair/clothing cutouts:
     *  1. Coarse pass (`radius=7, eps=0.004`) eliminates 256px ML Kit stair-stepping and snaps
     *     broad contours (shoulders, arms, head) onto true RGB edges.
     *  2. Fine pass (`radius=2, eps=0.0008`) recovers crisp wispy hair strands, ear edges,
     *     glasses frames, and gaps between foliage/arms.
     */
    fun refineMaskMultiScale(
        rawMask: FloatArray,
        mapW: Int,
        mapH: Int,
        guide: RgbGuide,
    ): Triple<FloatArray, Int, Int> {
        if (mapW <= 1 || mapH <= 1 || rawMask.isEmpty()) {
            return Triple(rawMask, mapW, mapH)
        }
        val upsampled = resampleBilinear(rawMask, mapW, mapH, guide.width, guide.height)
        val cleaned = cleanupMaskIslandsAndHoles(upsampled, guide.width, guide.height)
        val coarse = guidedFilterRgb(guide, cleaned, radius = 7, eps = 0.0042f)
        val fine = guidedFilterRgb(guide, coarse, radius = 2, eps = 0.00085f)
        val trimmed = trimIsolatedMaskFringe(fine, guide.width, guide.height)

        val w = guide.width
        val count = w * guide.height
        ParallelExec.parallelRows(guide.height, minRowsForParallel = 64) { yStart, yEnd ->
            val s = yStart * w
            val e = min(count, yEnd * w)
            for (i in s until e) {
                trimmed[i] = softHairAlpha(trimmed[i])
            }
        }
        return Triple(trimmed, w, guide.height)
    }

    /**
     * Exact O(N) 3x3 Color-Covariance Guided Filter.
     */
    internal fun guidedFilterRgb(
        guide: RgbGuide,
        p: FloatArray,
        radius: Int,
        eps: Float,
    ): FloatArray {
        val w = guide.width
        val h = guide.height
        val count = w * h
        val scratch = FloatArray(count)

        val iR = guide.r
        val iG = guide.g
        val iB = guide.b

        // Local means of guide channels
        val meanR = boxMean(iR, w, h, radius, scratch)
        val meanG = boxMean(iG, w, h, radius, scratch)
        val meanB = boxMean(iB, w, h, radius, scratch)

        // Local means of quadratic guide channels -> symmetric 3x3 covariance matrix
        val meanRR = boxMean(guide.rr, w, h, radius, scratch)
        val meanRG = boxMean(guide.rg, w, h, radius, scratch)
        val meanRB = boxMean(guide.rb, w, h, radius, scratch)
        val meanGG = boxMean(guide.gg, w, h, radius, scratch)
        val meanGB = boxMean(guide.gb, w, h, radius, scratch)
        val meanBB = boxMean(guide.bb, w, h, radius, scratch)

        // Local mean of input map and cross-products with guide channels
        val meanP = boxMean(p, w, h, radius, scratch)
        val prod = FloatArray(count)
        for (i in 0 until count) prod[i] = iR[i] * p[i]
        val meanRP = boxMean(prod, w, h, radius, scratch)
        for (i in 0 until count) prod[i] = iG[i] * p[i]
        val meanGP = boxMean(prod, w, h, radius, scratch)
        for (i in 0 until count) prod[i] = iB[i] * p[i]
        val meanBP = boxMean(prod, w, h, radius, scratch)

        val aR = FloatArray(count)
        val aG = FloatArray(count)
        val aB = FloatArray(count)
        val bBuf = FloatArray(count)

        ParallelExec.parallelRows(h, minRowsForParallel = 64) { yStart, yEnd ->
            val s = yStart * w
            val e = min(count, yEnd * w)
            for (i in s until e) {
                val mr = meanR[i]; val mg = meanG[i]; val mb = meanB[i]
                val mp = meanP[i]

                // Symmetric covariance matrix Sigma + eps * I
                val sRR = meanRR[i] - mr * mr + eps
                val sRG = meanRG[i] - mr * mg
                val sRB = meanRB[i] - mr * mb
                val sGG = meanGG[i] - mg * mg + eps
                val sGB = meanGB[i] - mg * mb
                val sBB = meanBB[i] - mb * mb + eps

                val cR = meanRP[i] - mr * mp
                val cG = meanGP[i] - mg * mp
                val cB = meanBP[i] - mb * mp

                // Analytic 3x3 symmetric cofactor inverse
                val coRR = sGG * sBB - sGB * sGB
                val coRG = -(sRG * sBB - sRB * sGB)
                val coRB = sRG * sGB - sRB * sGG
                val coGG = sRR * sBB - sRB * sRB
                val coGB = -(sRR * sGB - sRG * sRB)
                val coBB = sRR * sGG - sRG * sRG

                val det = sRR * coRR + sRG * coRG + sRB * coRB
                val invDet = if (det > 1e-12f) 1f / det else 0f

                val ar = (coRR * cR + coRG * cG + coRB * cB) * invDet
                val ag = (coRG * cR + coGG * cG + coGB * cB) * invDet
                val ab = (coRB * cR + coGB * cG + coBB * cB) * invDet

                aR[i] = ar
                aG[i] = ag
                aB[i] = ab
                bBuf[i] = mp - (ar * mr + ag * mg + ab * mb)
            }
        }

        val meanAR = boxMean(aR, w, h, radius, scratch)
        val meanAG = boxMean(aG, w, h, radius, scratch)
        val meanAB = boxMean(aB, w, h, radius, scratch)
        val meanBias = boxMean(bBuf, w, h, radius, scratch)

        val out = FloatArray(count)
        ParallelExec.parallelRows(h, minRowsForParallel = 64) { yStart, yEnd ->
            val s = yStart * w
            val e = min(count, yEnd * w)
            for (i in s until e) {
                out[i] = (meanAR[i] * iR[i] + meanAG[i] * iG[i] + meanAB[i] * iB[i] + meanBias[i]).coerceIn(0f, 1f)
            }
        }
        return out
    }

    /**
     * Separable O(N) sliding-window box average (exact border clamping, zero radius cost).
     */
    private fun boxMean(
        src: FloatArray,
        w: Int,
        h: Int,
        radius: Int,
        temp: FloatArray,
    ): FloatArray {
        val dst = FloatArray(w * h)
        // Horizontal pass: src -> temp
        ParallelExec.parallelRows(h, minRowsForParallel = 64) { yStart, yEnd ->
            for (y in yStart until yEnd) {
                val row = y * w
                var sum = 0f
                var win = 0
                val initEnd = min(w - 1, radius)
                for (x in 0..initEnd) {
                    sum += src[row + x]
                    win++
                }
                for (x in 0 until w) {
                    temp[row + x] = sum / win
                    val dropX = x - radius
                    if (dropX >= 0) {
                        sum -= src[row + dropX]
                        win--
                    }
                    val addX = x + radius + 1
                    if (addX < w) {
                        sum += src[row + addX]
                        win++
                    }
                }
            }
        }
        // Vertical pass: temp -> dst
        ParallelExec.parallelRows(w, minRowsForParallel = 64) { xStart, xEnd ->
            for (x in xStart until xEnd) {
                var sum = 0f
                var win = 0
                val initEnd = min(h - 1, radius)
                for (y in 0..initEnd) {
                    sum += temp[y * w + x]
                    win++
                }
                for (y in 0 until h) {
                    dst[y * w + x] = sum / win
                    val dropY = y - radius
                    if (dropY >= 0) {
                        sum -= temp[dropY * w + x]
                        win--
                    }
                    val addY = y + radius + 1
                    if (addY < h) {
                        sum += temp[addY * w + x]
                        win++
                    }
                }
            }
        }
        return dst
    }

    /**
     * Gentle hole-fill & stray-speckle removal before guided refinement:
     * keeps hair/arm silhouettes open while patching tiny false-negative pinholes inside torso/face.
     */
    private fun cleanupMaskIslandsAndHoles(mask: FloatArray, w: Int, h: Int): FloatArray {
        val count = w * h
        if (w < 5 || h < 5 || mask.size < count) return mask
        val out = mask.copyOf(count)
        ParallelExec.parallelRows(h, minRowsForParallel = 64) { yStart, yEnd ->
            val yFrom = max(1, yStart)
            val yTo = min(h - 1, yEnd)
            for (y in yFrom until yTo) {
                val row = y * w
                for (x in 1 until w - 1) {
                    val idx = row + x
                    val m = mask[idx]
                    val nSum =
                        mask[idx - w - 1] + mask[idx - w] + mask[idx - w + 1] +
                        mask[idx - 1] + mask[idx + 1] +
                        mask[idx + w - 1] + mask[idx + w] + mask[idx + w + 1]
                    val nAvg = nSum * 0.125f
                    if (m < 0.25f && nAvg > 0.78f) {
                        out[idx] = nAvg // patch interior pinhole
                    } else if (m > 0.75f && nAvg < 0.20f) {
                        out[idx] = nAvg // remove isolated floating foreground speck
                    }
                }
            }
        }
        return out
    }

    /**
     * Removes thin isolated background-colored fringe speckles clinging to the outer
     * rim of the subject mask without chewing into fine hair tips.
     */
    fun trimIsolatedMaskFringe(mask: FloatArray, width: Int, height: Int): FloatArray {
        val count = width * height
        if (width < 5 || height < 5 || mask.size < count) return mask
        val out = mask.copyOf(count)
        ParallelExec.parallelRows(height, minRowsForParallel = 64) { yStart, yEnd ->
            val yFrom = max(1, yStart)
            val yTo = min(height - 1, yEnd)
            for (y in yFrom until yTo) {
                val row = y * width
                for (x in 1 until width - 1) {
                    val idx = row + x
                    val m = mask[idx]
                    if (m in 0.22f..0.82f) {
                        var bgNeighbors = 0
                        for (dy in -1..1) {
                            val nr = (y + dy) * width
                            for (dx in -1..1) {
                                if (dx == 0 && dy == 0) continue
                                if (mask[nr + x + dx] < 0.22f) bgNeighbors++
                            }
                        }
                        if (bgNeighbors >= 6) {
                            out[idx] = m * 0.30f
                        }
                    }
                }
            }
        }
        return out
    }

    /**
     * Hair-preserving alpha stretch: cleanly zeros pure background noise (<0.05)
     * and locks solid interior (>0.94), leaving the entire 0.05..0.94 hair feather intact.
     */
    private fun softHairAlpha(v: Float): Float {
        if (v <= 0.05f) return 0f
        if (v >= 0.94f) return 1f
        return ((v - 0.05f) / 0.89f).coerceIn(0f, 1f)
    }

    private fun resampleBilinear(
        src: FloatArray,
        srcW: Int,
        srcH: Int,
        dstW: Int,
        dstH: Int,
    ): FloatArray {
        if (srcW == dstW && srcH == dstH) return src.copyOf(srcW * srcH)
        val out = FloatArray(dstW * dstH)
        val scaleX = (srcW - 1).coerceAtLeast(0).toFloat() / (dstW - 1).coerceAtLeast(1).toFloat()
        val scaleY = (srcH - 1).coerceAtLeast(0).toFloat() / (dstH - 1).coerceAtLeast(1).toFloat()

        ParallelExec.parallelRows(dstH, minRowsForParallel = 64) { yStart, yEnd ->
            for (y in yStart until yEnd) {
                val gy = y * scaleY
                val y0 = gy.toInt().coerceIn(0, srcH - 1)
                val y1 = min(srcH - 1, y0 + 1)
                val fy = gy - y0
                val r0 = y0 * srcW
                val r1 = y1 * srcW
                val dstRow = y * dstW
                for (x in 0 until dstW) {
                    val gx = x * scaleX
                    val x0 = gx.toInt().coerceIn(0, srcW - 1)
                    val x1 = min(srcW - 1, x0 + 1)
                    val fx = gx - x0

                    val v00 = src[r0 + x0]
                    val v10 = src[r0 + x1]
                    val v01 = src[r1 + x0]
                    val v11 = src[r1 + x1]
                    val top = v00 + (v10 - v00) * fx
                    val bot = v01 + (v11 - v01) * fx
                    out[dstRow + x] = (top + (bot - top) * fy).coerceIn(0f, 1f)
                }
            }
        }
        return out
    }
}
