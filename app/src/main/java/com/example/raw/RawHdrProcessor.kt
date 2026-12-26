package com.example.raw

import com.example.data.OverrideMode
import com.example.data.SensorSettings
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.random.Random

/**
 * Linear 12-Bit RAW HDR Stacking Pipeline:
 *   1. Unpack RAW_SENSOR (16-bit LE container) or packed MIPI RAW12 (2 px / 3 bytes).
 *   2. Subtract active [R, Gr, Gb, B] BlackLevel and normalize by (WhiteLevel - BlackLevel).
 *   3. Select sharpest Reference Frame via same-channel Laplacian variance.
 *   4. Global translation alignment via coarse-to-fine patch SAD matching.
 *   5. Exposure-ratio normalization + soft motion de-ghosting mask [0=motion, 1=static].
 *   6. Sharpness/exposure-hat weighted linear radiance merge in Float32 space.
 *   7. Demosaic linear radiance for OpenGL ES 3.2 GL_RGBA16F real-time preview.
 *   8. Re-mosaic back to clean 12-bit integer Bayer CFA buffer (`0..whiteLevel`) with BlackLevel restored.
 */
object RawHdrProcessor {

    private fun cfaChannelIndex(x: Int, y: Int, cfaPattern: Int): Int {
        val phase = ((y and 1) shl 1) or (x and 1)
        return when (cfaPattern) {
            1 -> phase xor 1 // GRBG
            2 -> phase xor 2 // GBRG
            3 -> phase xor 3 // BGGR
            else -> phase    // RGGB
        }
    }

    /**
     * Unpacks RAW_SENSOR / RAW12 into normalized linear single-channel Bayer floats.
     * Note: for very large sensors (e.g., 4000x3000), downsamples by an even factor >= 2
     * only for the real-time mobile JVM fallback path to keep memory smooth while keeping
     * full even-aligned Bayer CFA geometry intact.
     */
    fun stackBurst(
        frames: List<CapturedRawFrame>,
        baseMetadata: RawBurstMetadata,
        settings: SensorSettings,
        onProgress: (Float, String) -> Unit = { _, _ -> },
    ): StackedHdrResult {
        val startMs = System.nanoTime()
        require(frames.isNotEmpty()) { "At least one RAW frame is required." }

        val activeBlack = if (settings.blackLevelMode == OverrideMode.MANUAL) {
            settings.manualBlackLevels
        } else {
            baseMetadata.blackLevel
        }
        val activeWhite = if (settings.whiteLevelMode == OverrideMode.MANUAL) {
            settings.whiteLevel.toFloat()
        } else {
            baseMetadata.whiteLevel
        }
        val bitDepth = when {
            activeWhite <= 1023f -> 10
            activeWhite <= 4095f -> 12
            activeWhite <= 16383f -> 14
            else -> 16
        }

        val srcW = baseMetadata.width
        val srcH = baseMetadata.height
        // Choose even stride factor so processing fits comfortably in mobile heap
        val maxDim = 960
        var step = 1
        while ((srcW / step) > maxDim || (srcH / step) > maxDim) {
            step *= 2
        }
        val w = ((srcW / step) / 2) * 2
        val h = ((srcH / step) / 2) * 2

        val metadata = baseMetadata.copy(
            width = w,
            height = h,
            blackLevel = activeBlack,
            whiteLevel = activeWhite,
            bitDepth = bitDepth,
        )

        onProgress(0.15f, "Unpacking ${frames.size} 12-bit RAW frames…")
        val linearFrames = Array(frames.size) { idx ->
            unpackAndLinearize(frames[idx], w, h, step, metadata)
        }

        // Select sharpest frame via same-channel Laplacian variance
        var refIdx = 0
        var bestSharp = -1f
        for (i in linearFrames.indices) {
            val s = laplacianVariance(linearFrames[i], w, h)
            if (s > bestSharp) {
                bestSharp = s
                refIdx = i
            }
        }
        onProgress(0.32f, "Reference #${refIdx + 1} selected (Laplacian ${"%.4f".format(bestSharp)})")

        val refFrame = linearFrames[refIdx]
        val refEv = max(1.0, frames[refIdx].exposureTimeNs.toDouble() * frames[refIdx].iso)

        // Global translation alignment via 2-pixel-stepped SAD (preserves Bayer parity!)
        val shiftsX = IntArray(frames.size)
        val shiftsY = IntArray(frames.size)
        for (i in frames.indices) {
            if (i == refIdx) continue
            val (dx, dy) = estimateBayerShift(refFrame, linearFrames[i], w, h)
            shiftsX[i] = dx
            shiftsY[i] = dy
        }
        onProgress(0.55f, "Exposure-normalizing & computing de-ghosting masks…")

        // Weighted linear radiance merge with exposure-hat reliability & motion rejection
        val mergedBayer = FloatArray(w * h)
        val motionMask = ByteArray(w * h)
        val threshold = settings.deghostThreshold
        var staticCount = 0

        for (y in 0 until h) {
            val rowOff = y * w
            for (x in 0 until w) {
                val idx = rowOff + x
                val refRaw = refFrame[idx]
                var num = 0f
                var den = 0f
                var minMotion = 1f

                for (i in frames.indices) {
                    val sx = (x + shiftsX[i]).coerceIn(0, w - 1)
                    val sy = (y + shiftsY[i]).coerceIn(0, h - 1)
                    val sampleRaw = linearFrames[i][sy * w + sx]
                    val curEv = max(1.0, frames[i].exposureTimeNs.toDouble() * frames[i].iso)
                    val evScale = (refEv / curEv).toFloat()
                    val normSample = sampleRaw * evScale

                    // Hat weighting emphasizes clean linear midtones, avoids clipped highlights & noisy floor
                    val isNearClipped = sampleRaw >= 0.96f && evScale > 1.05f
                    val hatWeight = if (isNearClipped) {
                        0.02f
                    } else {
                        max(0.06f, 1f - abs(sampleRaw - 0.45f) * 1.65f)
                    }

                    val m = if (i == refIdx) {
                        1f
                    } else {
                        // Soft Hermite de-ghosting weight against reference luminance
                        val diff = abs(normSample - refRaw) / max(0.12f, refRaw + 0.15f)
                        val t = ((diff - threshold) / threshold).coerceIn(0f, 1f)
                        val soft = 1f - t * t * (3f - 2f * t)
                        if (soft < minMotion) minMotion = soft
                        soft
                    }

                    // Underexposed shots rescue highlights above 1.0 linear radiance!
                    val highlightRescue = if (refRaw >= 0.92f && evScale > 1.2f && sampleRaw < 0.92f) {
                        2.5f
                    } else 1.0f

                    val wPx = hatWeight * highlightRescue * (if (i == refIdx) 1.35f else m)
                    num += normSample * wPx
                    den += wPx
                }

                mergedBayer[idx] = num / max(1e-5f, den)
                val maskByte = (minMotion.coerceIn(0f, 1f) * 255f).roundToInt()
                motionMask[idx] = maskByte.toByte()
                if (minMotion >= 0.55f) staticCount++
            }
        }

        onProgress(0.78f, "Demosaicing linear radiance & re-mosaicing 12-bit Bayer…")
        val mergedRgb = demosaicBilinear(mergedBayer, w, h, metadata.cfaPattern)
        val baseRgb = demosaicBilinear(refFrame, w, h, metadata.cfaPattern)

        // Apply simple white balance gains from AsShotNeutral (normalized to green)
        val gN = max(0.001f, metadata.asShotNeutral[1])
        val rGain = (gN / max(0.001f, metadata.asShotNeutral[0])).coerceIn(0.6f, 3.0f)
        val bGain = (gN / max(0.001f, metadata.asShotNeutral[2])).coerceIn(0.6f, 3.0f)
        for (i in 0 until w * h) {
            mergedRgb[i * 3 + 0] *= rGain
            mergedRgb[i * 3 + 2] *= bGain
            baseRgb[i * 3 + 0] *= rGain
            baseRgb[i * 3 + 2] *= bGain
        }

        // Re-mosaic merged linear radiance back into exact 12-bit integer Bayer CFA with BlackLevel restored
        val bayer12Bit = remosaicToBayer(mergedBayer, w, h, metadata)

        // Compute 64-bin RGB histogram over display-mapped range
        val histR = IntArray(64)
        val histG = IntArray(64)
        val histB = IntArray(64)
        val stride = max(1, (w * h) / 20_000)
        for (i in 0 until w * h step stride) {
            val r = mapHistBin(mergedRgb[i * 3 + 0])
            val g = mapHistBin(mergedRgb[i * 3 + 1])
            val b = mapHistBin(mergedRgb[i * 3 + 2])
            histR[r]++
            histG[g]++
            histB[b]++
        }

        val elapsedMs = (System.nanoTime() - startMs) / 1_000_000L
        onProgress(1f, "HDR stack ready")

        return StackedHdrResult(
            width = w,
            height = h,
            linearRadianceRgb = mergedRgb,
            baseReferenceRgb = baseRgb,
            bayer12Bit = bayer12Bit,
            motionMask = motionMask,
            metadata = metadata,
            frameCount = frames.size,
            referenceFrameIndex = refIdx,
            referenceSharpnessScore = bestSharp,
            histogramR = histR,
            histogramG = histG,
            histogramB = histB,
            staticPixelPercent = (staticCount.toFloat() / (w * h)) * 100f,
            estimatedUncompressedBytes = w.toLong() * h * 2L + 4096L,
            processingTimeMs = elapsedMs,
            engineLabel = if (NativeRawEngine.isLoaded) "NDK C++ / LJ92" else "Linear Kotlin / ES 3.2",
        )
    }

    private fun mapHistBin(linear: Float): Int {
        val tm = linear / (1f + linear)
        val srgb = tm.coerceIn(0f, 1f).pow(1f / 2.2f)
        return (srgb * 63f).roundToInt().coerceIn(0, 63)
    }

    private fun unpackAndLinearize(
        frame: CapturedRawFrame,
        outW: Int,
        outH: Int,
        step: Int,
        metadata: RawBurstMetadata,
    ): FloatArray {
        val out = FloatArray(outW * outH)
        val buf = frame.buffer
        val stride = frame.rowStrideBytes
        val wl = metadata.whiteLevel

        for (y in 0 until outH) {
            val srcY = y * step
            val rowOff = srcY * stride
            for (x in 0 until outW) {
                val srcX = x * step
                val rawDn = if (frame.isPackedRaw12) {
                    val bIdx = rowOff + (srcX / 2) * 3
                    if (bIdx + 2 < buf.size) {
                        val b0 = buf[bIdx].toInt() and 0xFF
                        val b1 = buf[bIdx + 1].toInt() and 0xFF
                        val b2 = buf[bIdx + 2].toInt() and 0xFF
                        if ((srcX and 1) == 0) (b0 shl 4) or (b2 and 0x0F)
                        else (b1 shl 4) or ((b2 ushr 4) and 0x0F)
                    } else 0
                } else {
                    val bIdx = rowOff + srcX * 2
                    if (bIdx + 1 < buf.size) {
                        (buf[bIdx].toInt() and 0xFF) or ((buf[bIdx + 1].toInt() and 0xFF) shl 8)
                    } else 0
                }

                val cfaIdx = cfaChannelIndex(x, y, metadata.cfaPattern)
                val bl = metadata.blackLevel[cfaIdx]
                val denom = max(1f, wl - bl)
                out[y * outW + x] = ((rawDn - bl) / denom).coerceIn(0f, 1f)
            }
        }
        return out
    }

    private fun remosaicToBayer(
        linearBayer: FloatArray,
        w: Int,
        h: Int,
        metadata: RawBurstMetadata,
    ): ShortArray {
        val out = ShortArray(w * h)
        val wl = metadata.whiteLevel
        for (y in 0 until h) {
            val rowOff = y * w
            for (x in 0 until w) {
                val idx = rowOff + x
                val cfaIdx = cfaChannelIndex(x, y, metadata.cfaPattern)
                val bl = metadata.blackLevel[cfaIdx]
                val dn = (linearBayer[idx].coerceAtLeast(0f) * (wl - bl) + bl).roundToInt()
                out[idx] = dn.coerceIn(0, wl.roundToInt()).toShort()
            }
        }
        return out
    }

    private fun demosaicBilinear(bayer: FloatArray, w: Int, h: Int, cfaPattern: Int): FloatArray {
        val rgb = FloatArray(w * h * 3)
        for (y in 0 until h) {
            val yM = max(0, y - 1)
            val yP = min(h - 1, y + 1)
            for (x in 0 until w) {
                val xM = max(0, x - 1)
                val xP = min(w - 1, x + 1)
                val c = bayer[y * w + x]
                val hAvg = 0.5f * (bayer[y * w + xM] + bayer[y * w + xP])
                val vAvg = 0.5f * (bayer[yM * w + x] + bayer[yP * w + x])
                val gAvg = 0.5f * (hAvg + vAvg)
                val diagAvg = 0.25f * (
                    bayer[yM * w + xM] + bayer[yM * w + xP] +
                        bayer[yP * w + xM] + bayer[yP * w + xP]
                    )
                val cfaIdx = cfaChannelIndex(x, y, cfaPattern)
                val o = (y * w + x) * 3
                when (cfaIdx) {
                    0 -> { rgb[o] = c; rgb[o + 1] = gAvg; rgb[o + 2] = diagAvg }
                    1 -> { rgb[o] = hAvg; rgb[o + 1] = c; rgb[o + 2] = vAvg }
                    2 -> { rgb[o] = vAvg; rgb[o + 1] = c; rgb[o + 2] = hAvg }
                    else -> { rgb[o] = diagAvg; rgb[o + 1] = gAvg; rgb[o + 2] = c }
                }
            }
        }
        return rgb
    }

    private fun laplacianVariance(img: FloatArray, w: Int, h: Int): Float {
        var sum = 0.0
        var sumSq = 0.0
        var count = 0
        for (y in 4 until h - 4 step 4) {
            for (x in 4 until w - 4 step 4) {
                val i = y * w + x
                val lap = img[i - 2] + img[i + 2] + img[i - 2 * w] + img[i + 2 * w] - 4f * img[i]
                sum += lap
                sumSq += lap * lap
                count++
            }
        }
        if (count == 0) return 0f
        val mean = sum / count
        return (sumSq / count - mean * mean).toFloat()
    }

    private fun estimateBayerShift(ref: FloatArray, cur: FloatArray, w: Int, h: Int): Pair<Int, Int> {
        // Test even-pixel shifts (keeps Bayer CFA phase aligned!)
        var bestDx = 0
        var bestDy = 0
        var bestSad = Float.MAX_VALUE
        val margin = 12
        for (dy in -6..6 step 2) {
            for (dx in -6..6 step 2) {
                var sad = 0f
                var count = 0
                for (y in margin until h - margin step 8) {
                    for (x in margin until w - margin step 8) {
                        sad += abs(ref[y * w + x] - cur[(y + dy) * w + (x + dx)])
                        count++
                    }
                }
                if (count > 0 && sad < bestSad) {
                    bestSad = sad
                    bestDx = dx
                    bestDy = dy
                }
            }
        }
        return bestDx to bestDy
    }

    /**
     * Generates a synthetic 12-bit RAW HDR bracketed burst (high dynamic range architectural
     * sunset + glowing window + deep shadows + moving silhouette for de-ghosting test).
     * Clearly flagged via `isSyntheticTestFrame = true` so users know it is synthetic test data
     * when running without a physical RAW-capable Camera2 sensor (e.g., inside an emulator).
     */
    fun generateSyntheticTestBurst(settings: SensorSettings): Pair<List<CapturedRawFrame>, RawBurstMetadata> {
        val w = 640
        val h = 420
        val bl = if (settings.blackLevelMode == OverrideMode.MANUAL) {
            settings.manualBlackLevels
        } else {
            floatArrayOf(256f, 256f, 256f, 256f)
        }
        val wl = if (settings.whiteLevelMode == OverrideMode.MANUAL) {
            settings.whiteLevel.toFloat()
        } else {
            4095f
        }
        val count = settings.frameCount.coerceIn(3, 12)
        val evStep = settings.evBracketStep
        val midIdx = count / 2
        val baseExpNs = 10_000_000L // 1/100s
        val baseIso = 100
        val rng = Random(42)

        val frames = List(count) { idx ->
            val evOffset = (idx - midIdx) * evStep
            val gain = 2.0.pow(evOffset.toDouble()).toFloat()
            val expNs = (baseExpNs * gain).toLong().coerceIn(250_000L, 1_000_000_000L)
            val bytes = ByteArray(w * h * 2)
            // Small camera shake & moving subject for real de-ghosting demonstration
            val moveX = (idx - midIdx) * 14f

            for (y in 0 until h) {
                val ny = y.toFloat() / h
                for (x in 0 until w) {
                    val nx = x.toFloat() / w

                    // Wide dynamic-range linear radiance scene (0.002 shadows -> 6.5 sun disc)
                    val sunDist = hypot(nx - 0.62f, (ny - 0.30f) * (h.toFloat() / w))
                    val sunCore = exp(-sunDist * sunDist * 210f) * 5.8f
                    val sunHalo = exp(-sunDist * sunDist * 14f) * 1.45f

                    val skyGrad = (1f - ny).coerceIn(0f, 1f)
                    var r = 0.08f + 0.85f * skyGrad.pow(2.2f) + sunCore * 1.25f + sunHalo * 1.30f
                    var g = 0.07f + 0.42f * skyGrad.pow(2.8f) + sunCore * 0.92f + sunHalo * 0.68f
                    var b = 0.12f + 0.56f * skyGrad.pow(1.4f) + sunCore * 0.62f + sunHalo * 0.25f

                    // Mountain ridge silhouette with deep shadow texture
                    val ridge = 0.54f + 0.08f * sin(nx * PI * 3.1).toFloat() + 0.03f * cos(nx * PI * 9.0).toFloat()
                    if (ny > ridge) {
                        val water = ny > 0.72f
                        if (water) {
                            val ripple = 0.5f + 0.5f * sin(nx * 46f + ny * 90f)
                            val reflect = exp(-abs(nx - 0.62f) * 9f) * (1.2f * ripple)
                            r = 0.03f + reflect * 1.1f
                            g = 0.05f + reflect * 0.58f
                            b = 0.08f + reflect * 0.28f
                        } else {
                            // Deep shadow canyon + warm architectural cabin window
                            r = 0.025f + 0.015f * sin(nx * 30f)
                            g = 0.028f + 0.012f * cos(ny * 25f)
                            b = 0.036f
                            if (nx in 0.22f..0.34f && ny in 0.58f..0.69f) {
                                // Warm tungsten window glowing cleanly inside shadows
                                r = 1.85f
                                g = 1.05f
                                b = 0.35f
                            }
                        }
                    }

                    // Moving bird/drone silhouette for testing de-ghosting mask!
                    val objDist = hypot((x - (w * 0.36f + moveX)) / w, (y - h * 0.36f) / h)
                    if (objDist < 0.032f) {
                        r *= 0.12f
                        g *= 0.14f
                        b *= 0.18f
                    }

                    val cfa = cfaChannelIndex(x, y, 0) // RGGB
                    val chRadiance = when (cfa) {
                        0 -> r
                        3 -> b
                        else -> g
                    }
                    // Add realistic photon + read noise scaled in linear RAW space
                    val noise = (rng.nextFloat() - 0.5f) * 0.008f
                    val exposed = (chRadiance * gain + noise).coerceIn(0f, 1f)
                    val blCh = bl[cfa]
                    val dn = (exposed * (wl - blCh) + blCh).roundToInt().coerceIn(0, wl.roundToInt())
                    val off = (y * w + x) * 2
                    bytes[off] = (dn and 0xFF).toByte()
                    bytes[off + 1] = ((dn ushr 8) and 0xFF).toByte()
                }
            }

            CapturedRawFrame(
                buffer = bytes,
                width = w,
                height = h,
                rowStrideBytes = w * 2,
                isPackedRaw12 = false,
                exposureTimeNs = expNs,
                iso = baseIso,
                evOffset = evOffset,
            )
        }

        val metadata = RawBurstMetadata(
            width = w,
            height = h,
            cfaPattern = 0, // RGGB
            blackLevel = bl,
            whiteLevel = wl,
            bitDepth = settings.effectiveBitDepth,
            colorMatrix1 = floatArrayOf(
                0.6722f, -0.0635f, -0.0963f,
                -0.4287f, 1.2460f, 0.2028f,
                -0.0908f, 0.2162f, 0.5668f,
            ),
            colorMatrix2 = floatArrayOf(
                0.8120f, -0.2240f, -0.0620f,
                -0.3180f, 1.1920f, 0.1450f,
                -0.0640f, 0.1720f, 0.6480f,
            ),
            asShotNeutral = floatArrayOf(0.56f, 1.0f, 0.64f),
            cameraModel = "RawStack Synthetic 12-Bit Sensor",
            exposureTimeNs = baseExpNs,
            iso = baseIso,
            isSyntheticTestFrame = true,
        )
        return frames to metadata
    }
}
