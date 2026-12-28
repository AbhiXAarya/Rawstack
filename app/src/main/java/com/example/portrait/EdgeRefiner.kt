package com.example.portrait

import android.graphics.Bitmap
import com.example.raw.ParallelExec
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Fast RGB-guided Joint Bilateral Edge Refiner for Portrait segmentation masks
 * and monocular depth maps.
 *
 * Optimized for mobile big.LITTLE (MediaTek Dimensity 7200 / Vivo T3):
 *  - Precomputed 512-entry `exp(-x)` LUT replaces millions of libm `exp()` calls.
 *  - Both separable horizontal & vertical passes run across [ParallelExec.parallelRows].
 */
object EdgeRefiner {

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

    /**
     * Reusable downscaled RGB guide shared across mask and depth edge-refinement passes
     * so the full-res 12 MP source bitmap is only downscaled and unpacked once.
     */
    class RgbGuide internal constructor(
        val width: Int,
        val height: Int,
        internal val r: FloatArray,
        internal val g: FloatArray,
        internal val b: FloatArray,
    )

    fun buildGuide(guideBitmap: Bitmap, maxGuideEdge: Int = 512): RgbGuide? {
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
        val inv255 = 1f / 255f
        ParallelExec.parallelRows(gh, minRowsForParallel = 64) { yStart, yEnd ->
            val start = yStart * gw
            val end = yEnd * gw
            for (i in start until end) {
                val px = pixels[i]
                guideR[i] = ((px ushr 16) and 0xFF) * inv255
                guideG[i] = ((px ushr 8) and 0xFF) * inv255
                guideB[i] = (px and 0xFF) * inv255
            }
        }
        return RgbGuide(gw, gh, guideR, guideG, guideB)
    }

    /**
     * Refines a normalized `[0..1]` single-channel [map] (`mapW × mapH`) using a
     * downscaled RGB guide derived from [guideBitmap].
     */
    fun refineWithRgbJointBilateral(
        map: FloatArray,
        mapW: Int,
        mapH: Int,
        guideBitmap: Bitmap,
        maxGuideEdge: Int = 512,
        radius: Int = 4,
        sigmaColor: Float = 0.085f,
        sigmaSpace: Float = 3.2f,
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
            sigmaSpace = sigmaSpace,
            isMask = isMask,
        )
    }

    /**
     * Refines a normalized `[0..1]` single-channel [map] using a prebuilt [RgbGuide]
     * (bit-for-bit identical math, zero duplicate bitmap downscale/unpack).
     */
    fun refineWithGuide(
        map: FloatArray,
        mapW: Int,
        mapH: Int,
        guide: RgbGuide,
        radius: Int = 4,
        sigmaColor: Float = 0.085f,
        sigmaSpace: Float = 3.2f,
        isMask: Boolean = false,
    ): Triple<FloatArray, Int, Int> {
        if (mapW <= 1 || mapH <= 1 || map.isEmpty()) {
            return Triple(map, mapW, mapH)
        }

        val gw = guide.width
        val gh = guide.height
        val count = gw * gh
        val guideR = guide.r
        val guideG = guide.g
        val guideB = guide.b

        val src = resampleBilinear(map, mapW, mapH, gw, gh)
        val temp = FloatArray(count)
        val out = FloatArray(count)

        val invTwoSigmaColorSq = 1f / (2f * sigmaColor * sigmaColor).coerceAtLeast(1e-5f)
        val invTwoSigmaSpaceSq = 1f / (2f * sigmaSpace * sigmaSpace).coerceAtLeast(1e-5f)
        val spatialW = FloatArray(radius * 2 + 1) { d ->
            val dx = (d - radius).toFloat()
            exp(-(dx * dx) * invTwoSigmaSpaceSq)
        }

        // Pass 1: Parallel horizontal RGB-guided joint bilateral filter
        ParallelExec.parallelRows(gh, minRowsForParallel = 64) { yStart, yEnd ->
            for (y in yStart until yEnd) {
                val rowOff = y * gw
                for (x in 0 until gw) {
                    val cIdx = rowOff + x
                    val cr = guideR[cIdx]
                    val cg = guideG[cIdx]
                    val cb = guideB[cIdx]
                    var sum = 0f
                    var wSum = 0f

                    val x0 = max(0, x - radius)
                    val x1 = min(gw - 1, x + radius)
                    for (nx in x0..x1) {
                        val nIdx = rowOff + nx
                        val dr = guideR[nIdx] - cr
                        val dg = guideG[nIdx] - cg
                        val db = guideB[nIdx] - cb
                        val cDistSq = dr * dr + dg * dg + db * db
                        val w = spatialW[nx - x + radius] * fastExpNeg(cDistSq * invTwoSigmaColorSq)
                        sum += src[nIdx] * w
                        wSum += w
                    }
                    temp[cIdx] = if (wSum > 1e-6f) sum / wSum else src[cIdx]
                }
            }
        }

        // Pass 2: Parallel vertical RGB-guided joint bilateral filter
        ParallelExec.parallelRows(gh, minRowsForParallel = 64) { yStart, yEnd ->
            for (y in yStart until yEnd) {
                val y0 = max(0, y - radius)
                val y1 = min(gh - 1, y + radius)
                val rowOff = y * gw
                for (x in 0 until gw) {
                    val cIdx = rowOff + x
                    val cr = guideR[cIdx]
                    val cg = guideG[cIdx]
                    val cb = guideB[cIdx]
                    var sum = 0f
                    var wSum = 0f

                    for (ny in y0..y1) {
                        val nIdx = ny * gw + x
                        val dr = guideR[nIdx] - cr
                        val dg = guideG[nIdx] - cg
                        val db = guideB[nIdx] - cb
                        val cDistSq = dr * dr + dg * dg + db * db
                        val w = spatialW[ny - y + radius] * fastExpNeg(cDistSq * invTwoSigmaColorSq)
                        sum += temp[nIdx] * w
                        wSum += w
                    }
                    val v = (if (wSum > 1e-6f) sum / wSum else temp[cIdx]).coerceIn(0f, 1f)
                    out[cIdx] = if (isMask) smoothstep(0.18f, 0.82f, v) else v
                }
            }
        }

        return Triple(out, gw, gh)
    }

    /**
     * Removes thin isolated background-colored fringe speckles clinging to the outer
     * rim of the subject mask (like sharp green leaf "teeth" on a maroon sleeve).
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
                    if (m in 0.25f..0.90f) {
                        var bgNeighbors = 0
                        for (dy in -1..1) {
                            val nr = (y + dy) * width
                            for (dx in -1..1) {
                                if (dx == 0 && dy == 0) continue
                                if (mask[nr + x + dx] < 0.30f) bgNeighbors++
                            }
                        }
                        if (bgNeighbors >= 5) {
                            out[idx] = m * 0.25f
                        }
                    }
                }
            }
        }
        return out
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

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0).coerceAtLeast(1e-5f)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}
