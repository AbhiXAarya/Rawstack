package com.example.raw

import com.example.color.ColorScience
import com.example.data.OverrideMode
import com.example.data.SensorSettings
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.random.Random

/**
 * Full-Resolution (Zero Pixel Binning) RAW HDR Stacking & Robust Noise Reduction Engine.
 *
 * Key guarantees:
 *  - ZERO pixel binning: `bayer12Bit` is ALWAYS written at full cropped sensor resolution
 *    (even-aligned aspect-ratio crop preserves exact RGGB/GRBG/GBRG/BGGR CFA phase).
 *  - Streaming O(1)-frame accumulator safely merges up to 30 frames without OOM.
 *  - Highlight-safe White Balance + ColorMatrix -> Rec.709 eliminates pink/magenta highlights.
 *  - Robust Temporal (motion-gated), Chroma (YCbCr bilateral), and Luminance (bilateral) NR.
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

        // Apply even-aligned Aspect Ratio SENSOR CROP with ZERO pixel binning (step = 1)!
        val crop = settings.aspectRatio.computeEvenSensorCrop(baseMetadata.width, baseMetadata.height)
        val fullW = crop.width
        val fullH = crop.height

        val wbGains = if (settings.autoWhiteBalanceEnabled) {
            ColorScience.safeWbGainsFromNeutral(baseMetadata.asShotNeutral)
        } else {
            ColorScience.kelvinTintToWbGains(settings.whiteBalanceKelvin, settings.whiteBalanceTint)
        }
        val neutralForMeta = if (settings.autoWhiteBalanceEnabled) {
            baseMetadata.asShotNeutral
        } else {
            floatArrayOf(1f / wbGains[0], 1.0f, 1f / wbGains[2])
        }

        val metadata = baseMetadata.copy(
            width = fullW,
            height = fullH,
            blackLevel = activeBlack,
            whiteLevel = activeWhite,
            bitDepth = bitDepth,
            asShotNeutral = neutralForMeta,
        )

        val totalPx = fullW * fullH

        // Step 1: Select sharpest Reference Frame (lightweight strided Laplacian variance)
        onProgress(0.10f, "Analyzing ${frames.size} full-res RAW frames…")
        var refIdx = 0
        var bestSharp = -1f
        for (i in frames.indices) {
            val s = estimateFrameSharpness(frames[i], crop.left, crop.top, fullW, fullH, activeBlack, activeWhite, metadata.cfaPattern)
            if (s > bestSharp) {
                bestSharp = s
                refIdx = i
            }
        }
        val refFrameData = frames[refIdx]
        val refEv = max(1.0, refFrameData.exposureTimeNs.toDouble() * refFrameData.iso)

        // Unpack reference frame at FULL native cropped resolution (zero pixel binning!)
        val refLinear = unpackCropLinear(refFrameData, crop.left, crop.top, fullW, fullH, activeBlack, activeWhite, metadata.cfaPattern)

        // Fast path for single-frame Photo mode: keep exact full-res Bayer pixels untouched!
        val mergedBayer: FloatArray
        val motionMaskFull: ByteArray?
        val staticCount: Int

        if (frames.size == 1) {
            onProgress(0.45f, "Preserving untouched full-res ${fullW}×${fullH} Bayer CFA…")
            mergedBayer = refLinear
            motionMaskFull = null
            staticCount = totalPx
        } else {
            onProgress(0.22f, "Reference #${refIdx + 1} selected · Streaming ${frames.size}-frame HDR stack…")
            val accumNum = FloatArray(totalPx)
            val accumDen = FloatArray(totalPx)
            val minMotionArr = FloatArray(totalPx) { 1f }

            val temporalStrength = if (settings.temporalDenoiseEnabled) {
                settings.temporalDenoiseStrength.coerceIn(0f, 1f)
            } else 0f
            // Higher temporal NR widens the soft rejection gate for cleaner static noise averaging
            val motionThresh = (settings.deghostThreshold * (0.75f + temporalStrength * 0.9f)).coerceIn(0.02f, 0.40f)

            // Seed with reference frame
            for (i in 0 until totalPx) {
                val rVal = refLinear[i]
                val wRef = exposureHatWeight(rVal, 1.0f) * 1.45f
                accumNum[i] = rVal * wRef
                accumDen[i] = wRef
            }

            // Stream remaining frames ONE AT A TIME into the accumulator (O(1) RAM for up to 30 frames!)
            for (fIdx in frames.indices) {
                if (fIdx == refIdx) continue
                val prog = 0.25f + 0.42f * (fIdx.toFloat() / frames.size.coerceAtLeast(1))
                onProgress(prog, "Aligning & merging frame ${fIdx + 1}/${frames.size}…")

                val curFrame = frames[fIdx]
                val curEv = max(1.0, curFrame.exposureTimeNs.toDouble() * curFrame.iso)
                val evScale = (refEv / curEv).toFloat()
                val curLin = unpackCropLinear(curFrame, crop.left, crop.top, fullW, fullH, activeBlack, activeWhite, metadata.cfaPattern)
                val (dx, dy) = estimateBayerShift(refLinear, curLin, fullW, fullH)

                for (y in 0 until fullH) {
                    val sy = (y + dy).coerceIn(0, fullH - 1)
                    val rowOff = y * fullW
                    val srcRowOff = sy * fullW
                    for (x in 0 until fullW) {
                        val idx = rowOff + x
                        val sx = (x + dx).coerceIn(0, fullW - 1)
                        val rRaw = refLinear[idx]
                        val sRaw = curLin[srcRowOff + sx]
                        val normSample = sRaw * evScale

                        // Motion detection & soft Hermite de-ghosting against reference luminance
                        val denom = max(0.09f, rRaw + 0.12f)
                        val diff = abs(normSample - rRaw) / denom
                        val t = ((diff - motionThresh) / max(0.02f, motionThresh)).coerceIn(0f, 1f)
                        val motionStatic = 1f - t * t * (3f - 2f * t)
                        if (motionStatic < minMotionArr[idx]) minMotionArr[idx] = motionStatic

                        // Hat weighting + highlight rescue from underexposed brackets
                        val hat = exposureHatWeight(sRaw, evScale)
                        val hiRescue = if (rRaw >= 0.90f && evScale > 1.25f && sRaw < 0.92f) 3.2f else 1.0f
                        // Temporal denoise boosts static multi-frame averaging power
                        val nrGain = if (temporalStrength > 0.01f) {
                            0.55f + temporalStrength * 1.15f
                        } else {
                            if (rRaw >= 0.90f || rRaw <= 0.08f) 1.0f else 0.18f
                        }

                        val wPx = hat * hiRescue * motionStatic * nrGain
                        accumNum[idx] += normSample * wPx
                        accumDen[idx] += wPx
                    }
                }
            }

            mergedBayer = FloatArray(totalPx)
            motionMaskFull = ByteArray(totalPx)
            var stCount = 0
            for (i in 0 until totalPx) {
                mergedBayer[i] = accumNum[i] / max(1e-5f, accumDen[i])
                val m = minMotionArr[i].coerceIn(0f, 1f)
                motionMaskFull[i] = (m * 255f).roundToInt().toByte()
                if (m >= 0.55f) stCount++
            }
            staticCount = stCount
        }

        // Step 2: Re-mosaic merged linear Bayer back to FULL native resolution uint16 container (ZERO binning!)
        onProgress(0.74f, "Re-mosaicing full-res ${fullW}×${fullH} ${bitDepth}-bit Bayer DNG…")
        val bayer12Bit = remosaicToBayer(mergedBayer, fullW, fullH, metadata)

        // Step 3: Build crisp preview RGB buffer (capped at 1440px only for GL display & JPEG speed)
        val previewStep = computeEvenPreviewStep(fullW, fullH, maxDim = 1440)
        val pW = ((fullW / previewStep) / 2) * 2
        val pH = ((fullH / previewStep) / 2) * 2

        val previewMergedBayer = if (previewStep == 1) mergedBayer else downsampleBayerEven(mergedBayer, fullW, fullH, pW, pH, previewStep)
        val previewRefBayer = if (previewStep == 1) refLinear else downsampleBayerEven(refLinear, fullW, fullH, pW, pH, previewStep)

        onProgress(0.84f, "Demosaicing Rec.709 preview & applying Chroma/Luma NR…")
        val camTo709 = ColorScience.buildCameraToRec709Matrix(metadata.colorMatrix1)
        val mergedRgb = demosaicToRec709(previewMergedBayer, pW, pH, metadata.cfaPattern, wbGains, camTo709)
        val baseRgb = demosaicToRec709(previewRefBayer, pW, pH, metadata.cfaPattern, wbGains, camTo709)

        // Robust YCbCr Chroma + Edge-Preserving Luminance Noise Reduction on demosaiced preview
        if (settings.chromaDenoiseEnabled || settings.luminanceDenoiseEnabled) {
            applyBilateralYcbcrDenoise(
                rgb = mergedRgb,
                w = pW,
                h = pH,
                chromaStrength = if (settings.chromaDenoiseEnabled) settings.chromaDenoiseStrength else 0f,
                lumaStrength = if (settings.luminanceDenoiseEnabled) settings.luminanceDenoiseStrength else 0f,
            )
        }

        val previewMotionMask = ByteArray(pW * pH) { idx ->
            if (motionMaskFull == null) 255.toByte()
            else {
                val py = idx / pW
                val px = idx % pW
                motionMaskFull[(py * previewStep).coerceAtMost(fullH - 1) * fullW + (px * previewStep).coerceAtMost(fullW - 1)]
            }
        }

        // Compute 64-bin RGB histogram
        val histR = IntArray(64)
        val histG = IntArray(64)
        val histB = IntArray(64)
        val hStride = max(1, (pW * pH) / 20_000)
        for (i in 0 until pW * pH step hStride) {
            histR[mapHistBin(mergedRgb[i * 3 + 0])]++
            histG[mapHistBin(mergedRgb[i * 3 + 1])]++
            histB[mapHistBin(mergedRgb[i * 3 + 2])]++
        }

        val elapsedMs = (System.nanoTime() - startMs) / 1_000_000L
        onProgress(1f, "Ready (${fullW}×${fullH} full-res)")

        return StackedHdrResult(
            width = pW,
            height = pH,
            linearRadianceRgb = mergedRgb,
            baseReferenceRgb = baseRgb,
            bayer12Bit = bayer12Bit,
            motionMask = previewMotionMask,
            metadata = metadata,
            frameCount = frames.size,
            referenceFrameIndex = refIdx,
            referenceSharpnessScore = bestSharp,
            histogramR = histR,
            histogramG = histG,
            histogramB = histB,
            staticPixelPercent = (staticCount.toFloat() / totalPx) * 100f,
            estimatedUncompressedBytes = fullW.toLong() * fullH * 2L + 4096L,
            processingTimeMs = elapsedMs,
            engineLabel = if (NativeRawEngine.isLoaded) "NDK C++ / Full-Res" else "Full-Res HDR / Rec.709",
            bayerWidth = fullW,
            bayerHeight = fullH,
        )
    }

    private fun exposureHatWeight(sampleRaw: Float, evScale: Float): Float {
        if (sampleRaw >= 0.96f && evScale > 1.05f) return 0.015f
        return max(0.05f, 1f - abs(sampleRaw - 0.45f) * 1.65f)
    }

    private fun mapHistBin(linear: Float): Int {
        val tm = linear / (1f + linear)
        val srgb = tm.coerceIn(0f, 1f).pow(1f / 2.2f)
        return (srgb * 63f).roundToInt().coerceIn(0, 63)
    }

    private fun computeEvenPreviewStep(w: Int, h: Int, maxDim: Int): Int {
        var step = 1
        while ((w / step) > maxDim || (h / step) > maxDim) {
            step *= 2
        }
        return step
    }

    /**
     * Even-step Bayer subsampling ONLY for the preview RGB display buffer —
     * NEVER used for the DNG `bayer12Bit` buffer!
     */
    private fun downsampleBayerEven(src: FloatArray, srcW: Int, srcH: Int, dstW: Int, dstH: Int, step: Int): FloatArray {
        val out = FloatArray(dstW * dstH)
        for (dy in 0 until dstH step 2) {
            val sy0 = (dy * step).coerceAtMost(srcH - 2)
            for (dx in 0 until dstW step 2) {
                val sx0 = (dx * step).coerceAtMost(srcW - 2)
                out[dy * dstW + dx] = src[sy0 * srcW + sx0]
                out[dy * dstW + dx + 1] = src[sy0 * srcW + sx0 + 1]
                out[(dy + 1) * dstW + dx] = src[(sy0 + 1) * srcW + sx0]
                out[(dy + 1) * dstW + dx + 1] = src[(sy0 + 1) * srcW + sx0 + 1]
            }
        }
        return out
    }

    private fun unpackCropLinear(
        frame: CapturedRawFrame,
        cropLeft: Int,
        cropTop: Int,
        outW: Int,
        outH: Int,
        blackLevel: FloatArray,
        whiteLevel: Float,
        cfaPattern: Int,
    ): FloatArray {
        val out = FloatArray(outW * outH)
        val buf = frame.buffer
        val stride = frame.rowStrideBytes

        for (y in 0 until outH) {
            val srcY = cropTop + y
            val rowOff = srcY * stride
            val dstRow = y * outW
            for (x in 0 until outW) {
                val srcX = cropLeft + x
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

                val cfaIdx = cfaChannelIndex(x, y, cfaPattern)
                val bl = blackLevel[cfaIdx]
                val denom = max(1f, whiteLevel - bl)
                out[dstRow + x] = ((rawDn - bl) / denom).coerceIn(0f, 1f)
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
        val wlInt = wl.roundToInt()
        for (y in 0 until h) {
            val rowOff = y * w
            for (x in 0 until w) {
                val idx = rowOff + x
                val cfaIdx = cfaChannelIndex(x, y, metadata.cfaPattern)
                val bl = metadata.blackLevel[cfaIdx]
                val dn = (linearBayer[idx].coerceAtLeast(0f) * (wl - bl) + bl).roundToInt()
                out[idx] = dn.coerceIn(0, wlInt).toShort()
            }
        }
        return out
    }

    /**
     * Bilinear demosaic followed by highlight-safe WB and normalized sensor->Rec.709 matrix.
     * Prevents magenta/pink highlights on saturated skies and bright lamps!
     */
    private fun demosaicToRec709(
        bayer: FloatArray,
        w: Int,
        h: Int,
        cfaPattern: Int,
        wbGains: FloatArray,
        camTo709: FloatArray,
    ): FloatArray {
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
                val rRaw: Float; val gRaw: Float; val bRaw: Float
                when (cfaIdx) {
                    0 -> { rRaw = c; gRaw = gAvg; bRaw = diagAvg }
                    1 -> { rRaw = hAvg; gRaw = c; bRaw = vAvg }
                    2 -> { rRaw = vAvg; gRaw = c; bRaw = hAvg }
                    else -> { rRaw = diagAvg; gRaw = gAvg; bRaw = c }
                }
                val (wr, wg, wb) = ColorScience.applyHighlightSafeWb(rRaw, gRaw, bRaw, wbGains)
                val (rr, gg, bb) = ColorScience.applyMatrix3x3(camTo709, wr, wg, wb)
                val o = (y * w + x) * 3
                rgb[o] = rr
                rgb[o + 1] = gg
                rgb[o + 2] = bb
            }
        }
        return rgb
    }

    /**
     * Edge-preserving bilateral Chroma & Luminance denoiser operating in YCbCr space.
     * Cleans shadow color speckle aggressively while keeping fine luminance detail crisp.
     */
    private fun applyBilateralYcbcrDenoise(
        rgb: FloatArray,
        w: Int,
        h: Int,
        chromaStrength: Float,
        lumaStrength: Float,
    ) {
        if (chromaStrength <= 0.01f && lumaStrength <= 0.01f) return
        val yArr = FloatArray(w * h)
        val cbArr = FloatArray(w * h)
        val crArr = FloatArray(w * h)

        for (i in 0 until w * h) {
            val r = rgb[i * 3]
            val g = rgb[i * 3 + 1]
            val b = rgb[i * 3 + 2]
            val y = 0.2126f * r + 0.7152f * g + 0.0722f * b
            yArr[i] = y
            cbArr[i] = b - y
            crArr[i] = r - y
        }

        val sigmaY = 0.04f + lumaStrength * 0.14f
        val sigmaC = 0.06f + chromaStrength * 0.25f

        for (y in 1 until h - 1) {
            for (x in 1 until w - 1) {
                val c = y * w + x
                val y0 = yArr[c]; val cb0 = cbArr[c]; val cr0 = crArr[c]
                var ySum = y0; var yWSum = 1f
                var cbSum = cb0; var crSum = cr0; var cWSum = 1f

                for (dy in -1..1) {
                    for (dx in -1..1) {
                        if (dx == 0 && dy == 0) continue
                        val n = (y + dy) * w + (x + dx)
                        val dY = abs(yArr[n] - y0)
                        val wY = exp(-(dY * dY) / max(1e-5f, sigmaY * sigmaY))
                        ySum += yArr[n] * wY
                        yWSum += wY

                        val dC = abs(cbArr[n] - cb0) + abs(crArr[n] - cr0) + dY * 0.6f
                        val wC = exp(-(dC * dC) / max(1e-5f, sigmaC * sigmaC))
                        cbSum += cbArr[n] * wC
                        crSum += crArr[n] * wC
                        cWSum += wC
                    }
                }

                val yOut = y0 + ((ySum / yWSum) - y0) * (lumaStrength * 0.75f)
                val cbOut = cb0 + ((cbSum / cWSum) - cb0) * (chromaStrength * 0.92f)
                val crOut = cr0 + ((crSum / cWSum) - cr0) * (chromaStrength * 0.92f)

                val rOut = max(0f, yOut + crOut)
                val bOut = max(0f, yOut + cbOut)
                val gOut = max(0f, (yOut - 0.2126f * rOut - 0.0722f * bOut) / 0.7152f)
                val o = c * 3
                rgb[o] = rOut
                rgb[o + 1] = gOut
                rgb[o + 2] = bOut
            }
        }
    }

    private fun estimateFrameSharpness(
        frame: CapturedRawFrame,
        cropLeft: Int,
        cropTop: Int,
        w: Int,
        h: Int,
        bl: FloatArray,
        wl: Float,
        cfaPattern: Int,
    ): Float {
        val buf = frame.buffer
        val stride = frame.rowStrideBytes
        var sum = 0.0
        var sumSq = 0.0
        var count = 0
        val step = max(8, min(w, h) / 48)
        for (y in 4 until h - 4 step step) {
            for (x in 4 until w - 4 step step) {
                fun px(ox: Int, oy: Int): Float {
                    val sx = cropLeft + x + ox
                    val sy = cropTop + y + oy
                    val dn = if (frame.isPackedRaw12) {
                        val bi = sy * stride + (sx / 2) * 3
                        if (bi + 2 < buf.size) {
                            val b0 = buf[bi].toInt() and 0xFF
                            val b1 = buf[bi + 1].toInt() and 0xFF
                            val b2 = buf[bi + 2].toInt() and 0xFF
                            if ((sx and 1) == 0) (b0 shl 4) or (b2 and 0x0F) else (b1 shl 4) or ((b2 ushr 4) and 0x0F)
                        } else 0
                    } else {
                        val bi = sy * stride + sx * 2
                        if (bi + 1 < buf.size) (buf[bi].toInt() and 0xFF) or ((buf[bi + 1].toInt() and 0xFF) shl 8) else 0
                    }
                    val b = bl[cfaChannelIndex(x + ox, y + oy, cfaPattern)]
                    return ((dn - b) / max(1f, wl - b)).coerceIn(0f, 1f)
                }
                val lap = px(-2, 0) + px(2, 0) + px(0, -2) + px(0, 2) - 4f * px(0, 0)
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
        var bestDx = 0
        var bestDy = 0
        var bestSad = Float.MAX_VALUE
        val margin = min(16, min(w, h) / 10)
        val step = max(8, min(w, h) / 48)
        for (dy in -6..6 step 2) {
            for (dx in -6..6 step 2) {
                var sad = 0f
                var count = 0
                for (y in margin until h - margin step step) {
                    for (x in margin until w - margin step step) {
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
     * Generates a synthetic 12-bit RAW HDR bracketed burst (1..30 frames) with clean neutral
     * color balance (no pink cast) for testing stacking, NR, crop, and lossless LJ92 DNG export.
     */
    fun generateSyntheticTestBurst(settings: SensorSettings): Pair<List<CapturedRawFrame>, RawBurstMetadata> {
        val w = 640
        val h = 480 // Native 4:3 sensor before aspect-ratio crop!
        val bl = if (settings.blackLevelMode == OverrideMode.MANUAL) {
            settings.manualBlackLevels
        } else {
            floatArrayOf(64f, 64f, 64f, 64f)
        }
        val wl = if (settings.whiteLevelMode == OverrideMode.MANUAL) {
            settings.whiteLevel.toFloat()
        } else {
            4095f
        }
        val count = settings.frameCount.coerceIn(1, 30)
        val evStep = settings.evBracketStep
        val midIdx = count / 2
        val baseExpNs = 10_000_000L
        val baseIso = 100
        val rng = Random(42)

        val frames = List(count) { idx ->
            val evOffset = (idx - midIdx) * evStep
            val gain = 2.0.pow(evOffset.toDouble()).toFloat()
            val expNs = (baseExpNs * gain).toLong().coerceIn(250_000L, 1_000_000_000L)
            val bytes = ByteArray(w * h * 2)
            val moveX = (idx - midIdx) * 8f

            for (y in 0 until h) {
                val ny = y.toFloat() / h
                for (x in 0 until w) {
                    val nx = x.toFloat() / w
                    val sunDist = hypot(nx - 0.62f, (ny - 0.30f) * (h.toFloat() / w))
                    val sunCore = exp(-sunDist * sunDist * 210f) * 5.2f
                    val sunHalo = exp(-sunDist * sunDist * 14f) * 1.15f

                    val skyGrad = (1f - ny).coerceIn(0f, 1f)
                    // Neutral balanced sky/sunset values matching AsShotNeutral=[0.56, 1.0, 0.64]
                    var r = (0.06f + 0.65f * skyGrad.pow(2.0f) + sunCore * 1.0f + sunHalo * 0.95f) * 0.58f
                    var g = 0.08f + 0.48f * skyGrad.pow(2.2f) + sunCore * 0.98f + sunHalo * 0.65f
                    var b = (0.14f + 0.68f * skyGrad.pow(1.4f) + sunCore * 0.75f + sunHalo * 0.30f) * 0.66f

                    val ridge = 0.54f + 0.08f * sin(nx * PI * 3.1).toFloat() + 0.03f * cos(nx * PI * 9.0).toFloat()
                    if (ny > ridge) {
                        val water = ny > 0.72f
                        if (water) {
                            val ripple = 0.5f + 0.5f * sin(nx * 46f + ny * 90f)
                            val reflect = exp(-abs(nx - 0.62f) * 9f) * (1.1f * ripple)
                            r = (0.04f + reflect * 0.8f) * 0.58f
                            g = 0.06f + reflect * 0.56f
                            b = (0.09f + reflect * 0.32f) * 0.66f
                        } else {
                            r = (0.035f + 0.015f * sin(nx * 30f)) * 0.58f
                            g = 0.038f + 0.012f * cos(ny * 25f)
                            b = 0.042f * 0.66f
                            if (nx in 0.22f..0.34f && ny in 0.58f..0.69f) {
                                r = 1.65f * 0.58f
                                g = 1.02f
                                b = 0.38f * 0.66f
                            }
                        }
                    }

                    val objDist = hypot((x - (w * 0.36f + moveX)) / w, (y - h * 0.36f) / h)
                    if (objDist < 0.032f) {
                        r *= 0.14f; g *= 0.14f; b *= 0.14f
                    }

                    val cfa = cfaChannelIndex(x, y, 0)
                    val ch = when (cfa) { 0 -> r; 3 -> b; else -> g }
                    val noise = (rng.nextFloat() - 0.5f) * 0.010f
                    val exposed = (ch * gain + noise).coerceIn(0f, 1f)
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
            cfaPattern = 0,
            blackLevel = bl,
            whiteLevel = wl,
            bitDepth = if (wl <= 1023f) 10 else if (wl <= 4095f) 12 else 14,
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
