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
 * Full-Resolution (Zero Pixel Binning) RAW HDR Stacking & Top-Tier Classical NR Engine.
 *
 * Key guarantees:
 *  - ZERO pixel binning: `bayer12Bit` is ALWAYS written at full cropped sensor resolution
 *    (even-aligned aspect-ratio crop preserves exact RGGB/GRBG/GBRG/BGGR CFA phase).
 *  - Streaming O(1)-frame accumulator safely merges up to 30 frames without OOM.
 *  - Highlight-safe White Balance + ColorMatrix -> Rec.709 eliminates pink/magenta highlights.
 *  - Top-tier 3-engine NR:
 *      1. Temporal: HDR+ 3-level tiled pyramid + 8×8 2D DCT Wiener merge (SENSOR_NOISE_PROFILE)
 *      2. Luminance: 3-level undecimated À Trous B3-spline wavelet BayesShrink
 *      3. Chroma: 5×5 joint-luma bilateral + 3-level À Trous edge-stopping wavelet (leak-free)
 */
object RawHdrProcessor {

    internal fun cfaChannelIndex(x: Int, y: Int, cfaPattern: Int): Int {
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
        buildPreviewRgb: Boolean = true,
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

        // Crop is computed from the selected reference frame's actual dimensions below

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

        // Step 1: Select sharpest Reference Frame (lightweight strided Laplacian variance)
        onProgress(0.10f, "Analyzing ${frames.size} full-res RAW frames…")
        var refIdx = 0
        var bestSharp = -1f
        for (i in frames.indices) {
            val f = frames[i]
            val fCrop = settings.aspectRatio.computeEvenSensorCrop(f.width, f.height)
            val s = estimateFrameSharpness(f, fCrop.left, fCrop.top, fCrop.width, fCrop.height, activeBlack, activeWhite, baseMetadata.cfaPattern)
            if (s > bestSharp) {
                bestSharp = s
                refIdx = i
            }
        }
        val refFrameData = frames[refIdx]
        val refEv = max(1.0, refFrameData.exposureTimeNs.toDouble() * refFrameData.iso)

        // Apply even-aligned Aspect Ratio SENSOR CROP using actual reference frame size (ZERO pixel binning!)
        val crop = settings.aspectRatio.computeEvenSensorCrop(refFrameData.width, refFrameData.height)
        val fullW = crop.width
        val fullH = crop.height

        val metadata = baseMetadata.copy(
            width = fullW,
            height = fullH,
            blackLevel = activeBlack,
            whiteLevel = activeWhite,
            bitDepth = bitDepth,
            asShotNeutral = neutralForMeta,
        )

        val totalPx = fullW * fullH
        val previewStep = computeEvenPreviewStep(fullW, fullH, maxDim = 1440)
        val pW = (((fullW / previewStep) / 2) * 2).coerceAtLeast(2)
        val pH = (((fullH / previewStep) / 2) * 2).coerceAtLeast(2)

        // Unpack reference frame at FULL native cropped resolution (zero pixel binning!)
        val refLinear = unpackCropLinear(refFrameData, crop.left, crop.top, fullW, fullH, activeBlack, activeWhite, metadata.cfaPattern)

        // Capture untouched preview reference BEFORE in-place temporal merge (only when preview RGB is requested)
        val previewRefBayer: FloatArray? = if (buildPreviewRgb && frames.size > 1) {
            if (previewStep == 1) refLinear.copyOf() else downsampleBayerEven(refLinear, fullW, fullH, pW, pH, previewStep)
        } else {
            null
        }

        val mergedBayer: FloatArray
        val minMotionSub: ByteArray?
        val subW = fullW / 2
        val subH = fullH / 2
        val staticCount: Int

        val activeNoiseModel = metadata.noiseModel ?: SensorNoiseModel.forIsoFallback(refFrameData.iso)

        if (frames.size == 1) {
            onProgress(0.45f, "Preserving untouched full-res ${fullW}×${fullH} Bayer CFA…")
            mergedBayer = refLinear
            minMotionSub = null
            staticCount = totalPx
        } else if (fullW >= 16 && fullH >= 16) {
            val temporalStrength = if (settings.temporalDenoiseEnabled) {
                settings.temporalDenoiseStrength.coerceIn(0f, 1f)
            } else 0f
            val nTag = if (activeNoiseModel.isCalibratedFromCamera) "cal" else "ISO${refFrameData.iso}"
            onProgress(0.20f, "HDR+ pyramid + 2D DCT Wiener (${frames.size}F · $nTag)…")

            val refQuadLuma = ProNoiseEngine.buildBayerQuadLuma(refLinear, fullW, fullH)
            val lumaW = subW
            val lumaH = subH
            val refPyramid = ProNoiseEngine.buildRefPyramid(refQuadLuma, lumaW, lumaH)
            val wienerScratch = ProNoiseEngine.WienerScratch(subW * subH)

            // Only allocate highlight-rescue full-res arrays when frames actually have different exposures!
            val hasExposureBracket = frames.any { f ->
                val fEv = max(1.0, f.exposureTimeNs.toDouble() * f.iso)
                (refEv / fEv) > 1.20
            }

            val accumDelta = FloatArray(totalPx)
            val accumHighlightSum: FloatArray? = if (hasExposureBracket) FloatArray(totalPx) else null
            val accumHighlightW: FloatArray? = if (hasExposureBracket) FloatArray(totalPx) else null
            val motionSub: ByteArray? = if (buildPreviewRgb) ByteArray(subW * subH) { 255.toByte() } else null

            var curLinBuf: FloatArray? = null
            var mergedCount = 1
            for (fIdx in frames.indices) {
                if (fIdx == refIdx) continue
                val curFrame = frames[fIdx]
                if (curFrame.width < fullW + crop.left || curFrame.height < fullH + crop.top) continue
                val prog = 0.24f + 0.44f * (fIdx.toFloat() / frames.size.coerceAtLeast(1))
                onProgress(prog, "Tiled Wiener merge ${fIdx + 1}/${frames.size}…")

                val curEv = max(1.0, curFrame.exposureTimeNs.toDouble() * curFrame.iso)
                val evScale = (refEv / curEv).toFloat()
                val reusableBuf = curLinBuf ?: FloatArray(totalPx).also { curLinBuf = it }
                val curLin = unpackCropLinear(curFrame, crop.left, crop.top, fullW, fullH, activeBlack, activeWhite, metadata.cfaPattern, reusableBuf)
                val curQuadLuma = ProNoiseEngine.buildBayerQuadLuma(curLin, fullW, fullH)

                val flow = ProNoiseEngine.estimateTiledBayerFlow(
                    refLuma = refQuadLuma,
                    curLuma = curQuadLuma,
                    lumaW = lumaW,
                    lumaH = lumaH,
                    evScale = evScale,
                    noiseModel = activeNoiseModel,
                    refPyramid = refPyramid,
                )

                ProNoiseEngine.accumulateFrameWienerDct(
                    refBayer = refLinear,
                    curBayer = curLin,
                    fullW = fullW,
                    fullH = fullH,
                    evScale = evScale,
                    flow = flow,
                    noiseModel = activeNoiseModel,
                    temporalStrength = temporalStrength,
                    deghostThreshold = settings.deghostThreshold,
                    accumDelta = accumDelta,
                    accumHighlightSum = accumHighlightSum,
                    accumHighlightW = accumHighlightW,
                    minMotionSub = motionSub,
                    scratch = wienerScratch,
                )
                mergedCount++
            }

            // Merge directly in-place into refLinear in parallel to save an entire full-res FloatArray!
            val invCount = 1f / mergedCount.coerceAtLeast(1).toFloat()
            if (accumHighlightSum != null && accumHighlightW != null) {
                ParallelExec.parallelRows(fullH) { yStart, yEnd ->
                    for (y in yStart until yEnd) {
                        val rowStart = y * fullW
                        val rowEnd = rowStart + fullW
                        for (i in rowStart until rowEnd) {
                            val baseV = refLinear[i]
                            var v = baseV + accumDelta[i] * invCount
                            val hw = accumHighlightW[i]
                            if (hw > 1e-4f) {
                                val hVal = accumHighlightSum[i] / hw
                                val blend = ((baseV - 0.89f) / 0.08f).coerceIn(0f, 1f)
                                v = v * (1f - blend) + hVal * blend
                            }
                            refLinear[i] = max(0f, v)
                        }
                    }
                }
            } else {
                ParallelExec.parallelRows(fullH) { yStart, yEnd ->
                    for (y in yStart until yEnd) {
                        val rowStart = y * fullW
                        val rowEnd = rowStart + fullW
                        for (i in rowStart until rowEnd) {
                            refLinear[i] = max(0f, refLinear[i] + accumDelta[i] * invCount)
                        }
                    }
                }
            }
            mergedBayer = refLinear
            minMotionSub = motionSub

            var stSubCount = 0
            if (motionSub != null) {
                for (i in motionSub.indices) {
                    if ((motionSub[i].toInt() and 0xFF) >= 115) stSubCount++
                }
                staticCount = (stSubCount.toLong() * totalPx / motionSub.size.coerceAtLeast(1)).toInt()
            } else {
                staticCount = totalPx
            }
        } else {
            mergedBayer = refLinear
            minMotionSub = null
            staticCount = totalPx
        }

        // Step 1.5: Apply Dead/Hot-Pixel Correction & Camera2 LensShadingMap gain correction
        if (settings.deadPixelCorrectionEnabled) {
            onProgress(0.71f, "Correcting hot & stuck sensor pixels…")
            correctDeadPixelsInPlace(mergedBayer, fullW, fullH, metadata.cfaPattern)
        }
        val lsc = metadata.lensShading
        if (settings.lensShadingCorrectionEnabled && lsc != null && lsc.rows >= 2 && lsc.cols >= 2) {
            onProgress(0.73f, "Applying LensShadingMap (${lsc.cols}×${lsc.rows}) correction…")
            applyLensShadingInPlace(mergedBayer, fullW, fullH, metadata.cfaPattern, lsc)
        }

        // Step 2: Re-mosaic merged linear Bayer back to FULL native resolution uint16 container (ZERO binning!)
        onProgress(0.75f, "Re-mosaicing full-res ${fullW}×${fullH} ${bitDepth}-bit Bayer DNG…")
        val bayer12Bit = remosaicToBayer(mergedBayer, fullW, fullH, metadata)

        // Step 3: Optionally build crisp preview RGB buffer (skipped when caller renders straight from bayer12Bit!)
        if (!buildPreviewRgb) {
            val elapsedMs = (System.nanoTime() - startMs) / 1_000_000L
            onProgress(1f, "Ready (${fullW}×${fullH} full-res)")
            return StackedHdrResult(
                width = 0,
                height = 0,
                linearRadianceRgb = FloatArray(0),
                baseReferenceRgb = FloatArray(0),
                bayer12Bit = bayer12Bit,
                motionMask = ByteArray(0),
                metadata = metadata,
                frameCount = frames.size,
                referenceFrameIndex = refIdx,
                referenceSharpnessScore = bestSharp,
                histogramR = IntArray(64),
                histogramG = IntArray(64),
                histogramB = IntArray(64),
                staticPixelPercent = (staticCount.toFloat() / totalPx) * 100f,
                estimatedUncompressedBytes = fullW.toLong() * fullH * 2L + 4096L,
                processingTimeMs = elapsedMs,
                engineLabel = if (NativeRawEngine.isLoaded) "HDR+ DCT · LJ92" else "HDR+ DCT · Full-Res",
                bayerWidth = fullW,
                bayerHeight = fullH,
            )
        }

        val previewMergedBayer = if (previewStep == 1) mergedBayer else downsampleBayerEven(mergedBayer, fullW, fullH, pW, pH, previewStep)

        onProgress(0.84f, "Demosaicing Rec.709 preview & applying Chroma/Luma NR…")
        val camTo709 = ColorScience.buildUniversalCameraToRec709Matrix(
            colorMatrix1 = metadata.colorMatrix1,
            colorMatrix2 = metadata.colorMatrix2,
            forwardMatrix1 = metadata.forwardMatrix1,
            forwardMatrix2 = metadata.forwardMatrix2,
            illuminant1 = metadata.calibrationIlluminant1,
            illuminant2 = metadata.calibrationIlluminant2,
            wbGains = wbGains,
        )
        val mergedRgb = demosaicToRec709(previewMergedBayer, pW, pH, metadata.cfaPattern, wbGains, camTo709)
        val baseRgb = if (previewRefBayer == null) {
            mergedRgb.copyOf()
        } else {
            demosaicToRec709(previewRefBayer, pW, pH, metadata.cfaPattern, wbGains, camTo709)
        }

        // Multi-scale separable wavelet Luminance + leak-free Chroma Noise Reduction
        if (settings.chromaDenoiseEnabled || settings.luminanceDenoiseEnabled) {
            onProgress(0.90f, "Wavelet Luma & leak-free Chroma NR…")
            ProNoiseEngine.applyProYcbcrDenoise(
                rgb = mergedRgb,
                w = pW,
                h = pH,
                chromaStrength = if (settings.chromaDenoiseEnabled) settings.chromaDenoiseStrength else 0f,
                lumaStrength = if (settings.luminanceDenoiseEnabled) settings.luminanceDenoiseStrength else 0f,
                noiseModel = activeNoiseModel,
            )
        }

        val previewMotionMask = ByteArray(pW * pH)
        if (minMotionSub == null) {
            previewMotionMask.fill(255.toByte())
        } else {
            val maxSy = (subH - 1).coerceAtLeast(0)
            val maxSx = (subW - 1).coerceAtLeast(0)
            ParallelExec.parallelRows(pH) { yStart, yEnd ->
                for (py in yStart until yEnd) {
                    val sy = ((py * previewStep) / 2).coerceIn(0, maxSy)
                    val sRow = sy * subW
                    val dRow = py * pW
                    for (px in 0 until pW) {
                        val sx = ((px * previewStep) / 2).coerceIn(0, maxSx)
                        previewMotionMask[dRow + px] = minMotionSub[sRow + sx]
                    }
                }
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
            engineLabel = if (NativeRawEngine.isLoaded) "HDR+ DCT · Wavelet · LJ92" else "HDR+ DCT · Wavelet NR",
            bayerWidth = fullW,
            bayerHeight = fullH,
        )
    }

    /**
     * Lazily populates HDR Studio preview RGB buffers from full-res `bayer12Bit` when a shot was
     * captured with `buildPreviewRgb = false` (e.g., fast Photo capture).
     */
    fun ensurePreviewRgb(
        stacked: StackedHdrResult,
        settings: SensorSettings,
    ): StackedHdrResult {
        if (stacked.linearRadianceRgb.isNotEmpty() && stacked.width > 0 && stacked.height > 0) {
            return stacked
        }
        val fullW = stacked.bayerWidth
        val fullH = stacked.bayerHeight
        val bayerShort = stacked.bayer12Bit
        if (fullW < 4 || fullH < 4 || bayerShort.size < fullW * fullH) return stacked

        val meta = stacked.metadata
        val previewStep = computeEvenPreviewStep(fullW, fullH, maxDim = 1280)
        val pW = (((fullW / previewStep) / 2) * 2).coerceAtLeast(2)
        val pH = (((fullH / previewStep) / 2) * 2).coerceAtLeast(2)
        val bl = meta.blackLevel
        val wl = meta.whiteLevel
        val cfa = meta.cfaPattern
        val previewBayer = FloatArray(pW * pH)

        ParallelExec.parallelRows(pH) { yStart, yEnd ->
            val yAligned = yStart and -2
            var dy = yAligned
            while (dy < yEnd) {
                val sy0 = (dy * previewStep).coerceAtMost(fullH - 2)
                for (dx in 0 until pW step 2) {
                    val sx0 = (dx * previewStep).coerceAtMost(fullW - 2)
                    val s00 = sy0 * fullW + sx0
                    val s10 = (sy0 + 1) * fullW + sx0
                    val c00 = cfaChannelIndex(0, 0, cfa)
                    val c01 = cfaChannelIndex(1, 0, cfa)
                    val c10 = cfaChannelIndex(0, 1, cfa)
                    val c11 = cfaChannelIndex(1, 1, cfa)
                    previewBayer[dy * pW + dx] = (((bayerShort[s00].toInt() and 0xFFFF) - bl[c00]) / max(1f, wl - bl[c00])).coerceIn(0f, 1f)
                    previewBayer[dy * pW + dx + 1] = (((bayerShort[s00 + 1].toInt() and 0xFFFF) - bl[c01]) / max(1f, wl - bl[c01])).coerceIn(0f, 1f)
                    previewBayer[(dy + 1) * pW + dx] = (((bayerShort[s10].toInt() and 0xFFFF) - bl[c10]) / max(1f, wl - bl[c10])).coerceIn(0f, 1f)
                    previewBayer[(dy + 1) * pW + dx + 1] = (((bayerShort[s10 + 1].toInt() and 0xFFFF) - bl[c11]) / max(1f, wl - bl[c11])).coerceIn(0f, 1f)
                }
                dy += 2
            }
        }

        val wbGains = if (settings.autoWhiteBalanceEnabled) {
            ColorScience.safeWbGainsFromNeutral(meta.asShotNeutral)
        } else {
            ColorScience.kelvinTintToWbGains(settings.whiteBalanceKelvin, settings.whiteBalanceTint)
        }
        val camTo709 = ColorScience.buildUniversalCameraToRec709Matrix(
            colorMatrix1 = meta.colorMatrix1,
            colorMatrix2 = meta.colorMatrix2,
            forwardMatrix1 = meta.forwardMatrix1,
            forwardMatrix2 = meta.forwardMatrix2,
            illuminant1 = meta.calibrationIlluminant1,
            illuminant2 = meta.calibrationIlluminant2,
            wbGains = wbGains,
        )
        val mergedRgb = demosaicToRec709(previewBayer, pW, pH, cfa, wbGains, camTo709)
        val baseRgb = mergedRgb.copyOf()

        if (settings.chromaDenoiseEnabled || settings.luminanceDenoiseEnabled) {
            val activeNoiseModel = meta.noiseModel ?: SensorNoiseModel.forIsoFallback(meta.iso)
            ProNoiseEngine.applyProYcbcrDenoise(
                rgb = mergedRgb,
                w = pW,
                h = pH,
                chromaStrength = if (settings.chromaDenoiseEnabled) settings.chromaDenoiseStrength else 0f,
                lumaStrength = if (settings.luminanceDenoiseEnabled) settings.luminanceDenoiseStrength else 0f,
                noiseModel = activeNoiseModel,
            )
        }

        val histR = IntArray(64)
        val histG = IntArray(64)
        val histB = IntArray(64)
        val hStride = max(1, (pW * pH) / 20_000)
        for (i in 0 until pW * pH step hStride) {
            histR[mapHistBin(mergedRgb[i * 3 + 0])]++
            histG[mapHistBin(mergedRgb[i * 3 + 1])]++
            histB[mapHistBin(mergedRgb[i * 3 + 2])]++
        }

        return stacked.copy(
            width = pW,
            height = pH,
            linearRadianceRgb = mergedRgb,
            baseReferenceRgb = baseRgb,
            motionMask = ByteArray(pW * pH) { 255.toByte() },
            histogramR = histR,
            histogramG = histG,
            histogramB = histB,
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
        ParallelExec.parallelRows(dstH) { yStart, yEnd ->
            var dy = yStart and -2
            while (dy < yEnd) {
                val sy0 = (dy * step).coerceAtMost(srcH - 2)
                val sRow0 = sy0 * srcW
                val sRow1 = (sy0 + 1) * srcW
                val dRow0 = dy * dstW
                val dRow1 = (dy + 1) * dstW
                for (dx in 0 until dstW step 2) {
                    val sx0 = (dx * step).coerceAtMost(srcW - 2)
                    out[dRow0 + dx] = src[sRow0 + sx0]
                    out[dRow0 + dx + 1] = src[sRow0 + sx0 + 1]
                    out[dRow1 + dx] = src[sRow1 + sx0]
                    out[dRow1 + dx + 1] = src[sRow1 + sx0 + 1]
                }
                dy += 2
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
        dst: FloatArray? = null,
    ): FloatArray {
        val needed = outW * outH
        val out = if (dst != null && dst.size >= needed) dst else FloatArray(needed)
        val buf = frame.buffer
        val stride = frame.rowStrideBytes
        val bufSize = buf.size
        val packed12 = frame.isPackedRaw12
        val invDenom = FloatArray(4) { i -> 1f / max(1f, whiteLevel - blackLevel[i]) }
        val bl0 = blackLevel[0]; val bl1 = blackLevel[1]; val bl2 = blackLevel[2]; val bl3 = blackLevel[3]
        val d0 = invDenom[0]; val d1 = invDenom[1]; val d2 = invDenom[2]; val d3 = invDenom[3]
        val evenW = outW and -2

        ParallelExec.parallelRows(outH) { yStart, yEnd ->
            for (y in yStart until yEnd) {
                val srcY = cropTop + y
                val rowOff = srcY * stride
                val dstRow = y * outW
                val c0 = cfaChannelIndex(0, y, cfaPattern)
                val c1 = cfaChannelIndex(1, y, cfaPattern)
                val rowBl0 = when (c0) { 0 -> bl0; 1 -> bl1; 2 -> bl2; else -> bl3 }
                val rowBl1 = when (c1) { 0 -> bl0; 1 -> bl1; 2 -> bl2; else -> bl3 }
                val rowInv0 = when (c0) { 0 -> d0; 1 -> d1; 2 -> d2; else -> d3 }
                val rowInv1 = when (c1) { 0 -> d0; 1 -> d1; 2 -> d2; else -> d3 }

                if (packed12) {
                    var x = 0
                    while (x < evenW) {
                        val bIdx = rowOff + ((cropLeft + x) ushr 1) * 3
                        if (bIdx + 2 < bufSize) {
                            val b0 = buf[bIdx].toInt() and 0xFF
                            val b1 = buf[bIdx + 1].toInt() and 0xFF
                            val b2 = buf[bIdx + 2].toInt() and 0xFF
                            val dn0 = (b0 shl 4) or (b2 and 0x0F)
                            val dn1 = (b1 shl 4) or ((b2 ushr 4) and 0x0F)
                            val v0 = (dn0 - rowBl0) * rowInv0
                            val v1 = (dn1 - rowBl1) * rowInv1
                            out[dstRow + x] = if (v0 < 0f) 0f else if (v0 > 1f) 1f else v0
                            out[dstRow + x + 1] = if (v1 < 0f) 0f else if (v1 > 1f) 1f else v1
                        } else {
                            out[dstRow + x] = 0f
                            out[dstRow + x + 1] = 0f
                        }
                        x += 2
                    }
                    if (evenW < outW) {
                        val srcX = cropLeft + evenW
                        val bIdx = rowOff + (srcX ushr 1) * 3
                        val dn = if (bIdx + 2 < bufSize) {
                            val b0 = buf[bIdx].toInt() and 0xFF
                            val b2 = buf[bIdx + 2].toInt() and 0x0F
                            (b0 shl 4) or b2
                        } else 0
                        out[dstRow + evenW] = ((dn - rowBl0) * rowInv0).coerceIn(0f, 1f)
                    }
                } else {
                    var x = 0
                    var bIdx = rowOff + cropLeft * 2
                    while (x < evenW && bIdx + 3 < bufSize) {
                        val dn0 = (buf[bIdx].toInt() and 0xFF) or ((buf[bIdx + 1].toInt() and 0xFF) shl 8)
                        val dn1 = (buf[bIdx + 2].toInt() and 0xFF) or ((buf[bIdx + 3].toInt() and 0xFF) shl 8)
                        val v0 = (dn0 - rowBl0) * rowInv0
                        val v1 = (dn1 - rowBl1) * rowInv1
                        out[dstRow + x] = if (v0 < 0f) 0f else if (v0 > 1f) 1f else v0
                        out[dstRow + x + 1] = if (v1 < 0f) 0f else if (v1 > 1f) 1f else v1
                        x += 2
                        bIdx += 4
                    }
                    while (x < outW) {
                        val idx = rowOff + (cropLeft + x) * 2
                        val dn = if (idx + 1 < bufSize) {
                            (buf[idx].toInt() and 0xFF) or ((buf[idx + 1].toInt() and 0xFF) shl 8)
                        } else 0
                        val bl = if ((x and 1) == 0) rowBl0 else rowBl1
                        val inv = if ((x and 1) == 0) rowInv0 else rowInv1
                        out[dstRow + x] = ((dn - bl) * inv).coerceIn(0f, 1f)
                        x++
                    }
                }
            }
        }
        return out
    }

    /**
     * Suppresses isolated hot / dead / stuck pixels using a same-CFA-channel
     * 4-neighbor median replacement (stride 2 preserves true edges & Bayer parity).
     */
    internal fun correctDeadPixelsInPlace(
        bayer: FloatArray,
        w: Int,
        h: Int,
        cfaPattern: Int,
    ) {
        if (w < 6 || h < 6) return
        val lock = Any()
        val repIdx = ArrayList<Int>(256)
        val repVal = ArrayList<Float>(256)
        ParallelExec.parallelRows(h - 4) { relStart, relEnd ->
            val yStart = relStart + 2
            val yEnd = relEnd + 2
            var localIdx: ArrayList<Int>? = null
            var localVal: ArrayList<Float>? = null
            for (y in yStart until yEnd) {
                val rowOff = y * w
                val rowUp = (y - 2) * w
                val rowDn = (y + 2) * w
                for (x in 2 until w - 2) {
                    val idx = rowOff + x
                    val c = bayer[idx]
                    val n0 = bayer[rowOff + x - 2]
                    val n1 = bayer[rowOff + x + 2]
                    val n2 = bayer[rowUp + x]
                    val n3 = bayer[rowDn + x]
                    val minN = min(min(n0, n1), min(n2, n3))
                    val maxN = max(max(n0, n1), max(n2, n3))
                    val med = (n0 + n1 + n2 + n3 - minN - maxN) * 0.5f
                    val spread = max(0.06f, (maxN - minN) * 1.4f)
                    val isHot = c > maxN + spread && c > med + 0.14f
                    val isDead = c < minN - spread && med > 0.10f && c < 0.015f
                    if (isHot || isDead) {
                        if (localIdx == null) {
                            localIdx = ArrayList()
                            localVal = ArrayList()
                        }
                        localIdx.add(idx)
                        localVal!!.add(med)
                    }
                }
            }
            if (localIdx != null && localIdx.isNotEmpty()) {
                synchronized(lock) {
                    repIdx.addAll(localIdx)
                    repVal.addAll(localVal!!)
                }
            }
        }
        for (i in 0 until repIdx.size) {
            bayer[repIdx[i]] = repVal[i]
        }
    }

    /**
     * Applies Camera2 LensShadingMap bilinear 4-channel RGGB gain correction
     * across the full-resolution linear Bayer array to eliminate corner vignetting
     * and edge color cast.
     */
    internal fun applyLensShadingInPlace(
        bayer: FloatArray,
        w: Int,
        h: Int,
        cfaPattern: Int,
        lsc: LensShadingData,
    ) {
        val rows = lsc.rows
        val cols = lsc.cols
        val gains = lsc.gains
        if (rows < 2 || cols < 2 || gains.size < rows * cols * 4) return

        val maxRow = rows - 1
        val maxCol = cols - 1
        val invW = 1f / (w - 1).coerceAtLeast(1)
        val invH = 1f / (h - 1).coerceAtLeast(1)

        ParallelExec.parallelRows(h) { yStart, yEnd ->
            for (y in yStart until yEnd) {
                val gy = y * invH * maxRow
                val r0 = gy.toInt().coerceIn(0, maxRow)
                val r1 = (r0 + 1).coerceAtMost(maxRow)
                val fy = gy - r0
                val rowOff = y * w
                for (x in 0 until w) {
                    val gx = x * invW * maxCol
                    val c0 = gx.toInt().coerceIn(0, maxCol)
                    val c1 = (c0 + 1).coerceAtMost(maxCol)
                    val fx = gx - c0
                    val ch = cfaChannelIndex(x, y, cfaPattern)
                    val g00 = gains[(r0 * cols + c0) * 4 + ch]
                    val g10 = gains[(r0 * cols + c1) * 4 + ch]
                    val g01 = gains[(r1 * cols + c0) * 4 + ch]
                    val g11 = gains[(r1 * cols + c1) * 4 + ch]
                    val top = g00 + (g10 - g00) * fx
                    val bot = g01 + (g11 - g01) * fx
                    val gain = (top + (bot - top) * fy).coerceIn(0.8f, 3.5f)
                    bayer[rowOff + x] = (bayer[rowOff + x] * gain).coerceIn(0f, 1.0f)
                }
            }
        }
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
        val blArr = metadata.blackLevel
        val cfa = metadata.cfaPattern
        val evenW = w and -2
        ParallelExec.parallelRows(h) { yStart, yEnd ->
            for (y in yStart until yEnd) {
                val rowOff = y * w
                val c0 = cfaChannelIndex(0, y, cfa)
                val c1 = cfaChannelIndex(1, y, cfa)
                val bl0 = blArr[c0]; val span0 = wl - bl0
                val bl1 = blArr[c1]; val span1 = wl - bl1
                var x = 0
                while (x < evenW) {
                    val idx = rowOff + x
                    val v0 = linearBayer[idx]
                    val dn0 = ((if (v0 > 0f) v0 else 0f) * span0 + bl0 + 0.5f).toInt()
                    out[idx] = (if (dn0 < 0) 0 else if (dn0 > wlInt) wlInt else dn0).toShort()
                    val v1 = linearBayer[idx + 1]
                    val dn1 = ((if (v1 > 0f) v1 else 0f) * span1 + bl1 + 0.5f).toInt()
                    out[idx + 1] = (if (dn1 < 0) 0 else if (dn1 > wlInt) wlInt else dn1).toShort()
                    x += 2
                }
                if (evenW < w) {
                    val idx = rowOff + evenW
                    val v = linearBayer[idx]
                    val dn = ((if (v > 0f) v else 0f) * span0 + bl0 + 0.5f).toInt()
                    out[idx] = (if (dn < 0) 0 else if (dn > wlInt) wlInt else dn).toShort()
                }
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
        ParallelExec.parallelRows(h) { yStart, yEnd ->
            for (y in yStart until yEnd) {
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
        }
        return rgb
    }

    /**
     * Delegates to [ProNoiseEngine.applyProYcbcrDenoise] (3-level À Trous wavelet Luminance NR +
     * 5×5 joint-luma bilateral & 3-level edge-stopping wavelet leak-free Chroma NR).
     */
    internal fun applyBilateralYcbcrDenoise(
        rgb: FloatArray,
        w: Int,
        h: Int,
        chromaStrength: Float,
        lumaStrength: Float,
    ) {
        ProNoiseEngine.applyProYcbcrDenoise(
            rgb = rgb,
            w = w,
            h = h,
            chromaStrength = chromaStrength,
            lumaStrength = lumaStrength,
            noiseModel = null,
        )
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
