package com.example.portrait

import android.graphics.Bitmap
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Fast RGB-guided Joint Bilateral Edge Refiner for Portrait segmentation masks
 * and monocular depth maps.
 *
 * Raw ML Kit Selfie Segmentation (~256×256) and DA3-SMALL depth (504×504) lack
 * pixel-accurate clothing/foliage/hair boundaries, causing jagged background
 * fragments ("teeth") to cling onto shoulders and sleeves when the shader uses a
 * sharp mask cutoff. Filtering both maps against the photo's **3-channel RGB**
 * guide snaps edges precisely onto true color boundaries (e.g., maroon fabric vs.
 * green leaves or dark hair vs. bright sky) even where luminance is identical.
 */
object EdgeRefiner {

    /**
     * Refines a normalized `[0..1]` single-channel [map] (`mapW × mapH`) using a
     * downscaled RGB guide derived from [guideBitmap].
     *
     * Returns the refined map at `[outW × outH]` (capped at [maxGuideEdge] for speed).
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
        for (i in 0 until count) {
            val px = pixels[i]
            guideR[i] = ((px ushr 16) and 0xFF) * inv255
            guideG[i] = ((px ushr 8) and 0xFF) * inv255
            guideB[i] = (px and 0xFF) * inv255
        }

        // Bilinearly upsample coarse mask/depth to guide resolution first
        val src = resampleBilinear(map, mapW, mapH, gw, gh)
        val temp = FloatArray(count)
        val out = FloatArray(count)

        val invTwoSigmaColorSq = 1f / (2f * sigmaColor * sigmaColor).coerceAtLeast(1e-5f)
        val invTwoSigmaSpaceSq = 1f / (2f * sigmaSpace * sigmaSpace).coerceAtLeast(1e-5f)
        val spatialW = FloatArray(radius * 2 + 1) { d ->
            val dx = (d - radius).toFloat()
            exp(-(dx * dx) * invTwoSigmaSpaceSq)
        }

        // Pass 1: Horizontal RGB-guided joint bilateral filter
        for (y in 0 until gh) {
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
                    val w = spatialW[nx - x + radius] * exp(-cDistSq * invTwoSigmaColorSq)
                    sum += src[nIdx] * w
                    wSum += w
                }
                temp[cIdx] = if (wSum > 1e-6f) sum / wSum else src[cIdx]
            }
        }

        // Pass 2: Vertical RGB-guided joint bilateral filter
        for (y in 0 until gh) {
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
                    val w = spatialW[ny - y + radius] * exp(-cDistSq * invTwoSigmaColorSq)
                    sum += temp[nIdx] * w
                    wSum += w
                }
                val v = (if (wSum > 1e-6f) sum / wSum else temp[cIdx]).coerceIn(0f, 1f)
                out[cIdx] = if (isMask) {
                    // Gently tighten soft transition so noisy ML Kit fringe collapses cleanly
                    // while preserving smooth anti-aliased hair edges
                    smoothstep(0.18f, 0.82f, v)
                } else {
                    v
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
        for (y in 1 until height - 1) {
            val row = y * width
            for (x in 1 until width - 1) {
                val idx = row + x
                val m = mask[idx]
                if (m in 0.25f..0.90f) {
                    // Count strongly-background neighbors in the 4-connected + diagonal ring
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

        for (y in 0 until dstH) {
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
        return out
    }

    private fun smoothstep(edge0: Float, edge1: Float, x: Float): Float {
        val t = ((x - edge0) / (edge1 - edge0).coerceAtLeast(1e-5f)).coerceIn(0f, 1f)
        return t * t * (3f - 2f * t)
    }
}
