package com.example

import com.example.color.CubeLutParser
import com.example.color.DcpProfileParser
import com.example.data.ExportMode
import com.example.raw.DngExporter
import com.example.raw.Lj92Codec
import com.example.raw.RawBurstMetadata
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.random.Random

class RawStackMathTest {

    @Test
    fun lj92_12BitBayerRoundTrip_isBitExact() {
        val w = 64
        val h = 48
        val rng = Random(1234)
        val src = ShortArray(w * h) { idx ->
            val x = idx % w
            val y = idx / w
            // Mix smooth gradients, sharp edges, and full 0..4095 extremes
            val v = if (x == 0 && y == 0) 0
            else if (x == 1 && y == 0) 4095
            else ((x * 55 + y * 30 + rng.nextInt(32)) and 0x0FFF)
            v.toShort()
        }

        val stats = Lj92Codec.verifyBitExact(src, w, h, bitDepth = 12)
        assertTrue("Expected bit-exact LJ92 round-trip, maxErr=${stats.maxPixelError}", stats.isBitExact)
        assertEquals(0, stats.maxPixelError)
        assertTrue("Expected positive compression savings on smooth Bayer gradient", stats.encodedBytes < stats.rawBytes)
    }

    @Test
    fun dngExporter_writesValidHeadersForBothModes() {
        val w = 32
        val h = 24
        val bayer = ShortArray(w * h) { ((it * 17 + 256) and 0x0FFF).toShort() }
        val meta = RawBurstMetadata(
            width = w,
            height = h,
            cfaPattern = 0,
            blackLevel = floatArrayOf(256f, 256f, 256f, 256f),
            whiteLevel = 4095f,
            bitDepth = 12,
            colorMatrix1 = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f),
            colorMatrix2 = null,
            asShotNeutral = floatArrayOf(0.55f, 1.0f, 0.65f),
        )

        val (uncBytes, uncOk, _) = DngExporter.buildDngBytes(bayer, meta, ExportMode.UNCOMPRESSED_12BIT)
        val (ljBytes, ljOk, ljErr) = DngExporter.buildDngBytes(bayer, meta, ExportMode.LOSSLESS_LJ92_12BIT)

        assertTrue(uncOk && ljOk && ljErr == 0)
        assertEquals('I'.code.toByte(), uncBytes[0])
        assertEquals('I'.code.toByte(), uncBytes[1])
        assertEquals('I'.code.toByte(), ljBytes[0])
        assertEquals(42, ByteBuffer.wrap(ljBytes).order(ByteOrder.LITTLE_ENDIAN).getShort(2).toInt())
        assertTrue("Lossless LJ92 DNG should be smaller than uncompressed DNG", ljBytes.size < uncBytes.size)
    }

    @Test
    fun cubeLutParser_parses3DLut() {
        val sampleCube = """
            # Test 2x2x2 cube
            TITLE "Cinema Warm"
            DOMAIN_MIN 0.0 0.0 0.0
            DOMAIN_MAX 1.0 1.0 1.0
            LUT_3D_SIZE 2
            0.0 0.0 0.0
            1.0 0.0 0.0
            0.0 1.0 0.0
            1.0 1.0 0.0
            0.0 0.0 1.0
            1.0 0.0 1.0
            0.0 1.0 1.0
            1.0 1.0 1.0
        """.trimIndent()
        val parsed = CubeLutParser.parse(sampleCube, "warm.cube").getOrThrow()
        assertEquals("Cinema Warm", parsed.title)
        assertEquals(2, parsed.size)
        assertEquals(32, parsed.rgbaFloatData.size)
    }

    @Test
    fun dcpProfileParser_parsesMinimalAdobeDcp() {
        // Minimal valid Adobe DCP header ("II", 0x4352, IFD with ColorMatrix1 + ProfileName)
        val extraOffset = 8 + 2 + 2 * 12 + 4
        val nameBytes = "Kodak Test\u0000".toByteArray(Charsets.UTF_8)
        val cmOffset = extraOffset + 12
        val total = cmOffset + 9 * 8
        val bb = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN)
        bb.put('I'.code.toByte()); bb.put('I'.code.toByte())
        bb.putShort(0x4352.toShort())
        bb.putInt(8)
        bb.putShort(2.toShort())
        // Tag 0xC621 ColorMatrix1 (SRATIONAL x 9)
        bb.putShort(0xC621.toShort()); bb.putShort(10); bb.putInt(9); bb.putInt(cmOffset)
        // Tag 0xC6F8 ProfileName (ASCII)
        bb.putShort(0xC6F8.toShort()); bb.putShort(2); bb.putInt(nameBytes.size); bb.putInt(extraOffset)
        bb.putInt(0)
        bb.put(nameBytes)
        bb.position(cmOffset)
        val cm = floatArrayOf(0.8f, -0.1f, 0f, -0.2f, 1.1f, 0.1f, 0f, 0.1f, 0.7f)
        for (v in cm) {
            bb.putInt((v * 10000).toInt())
            bb.putInt(10000)
        }
        val parsed = DcpProfileParser.parse(bb.array(), "test.dcp").getOrThrow()
        assertEquals("Kodak Test", parsed.profileName)
        assertEquals(0.8f, parsed.colorMatrix1[0], 0.001f)
    }

    @Test
    fun aspectRatioCrop_isEvenAlignedAndMatchesTarget() {
        val srcW = 4000
        val srcH = 3000
        for (option in com.example.data.AspectRatioOption.entries) {
            val crop = option.computeEvenSensorCrop(srcW, srcH)
            assertEquals("left must be even for CFA parity", 0, crop.left % 2)
            assertEquals("top must be even for CFA parity", 0, crop.top % 2)
            assertEquals("width must be even", 0, crop.width % 2)
            assertEquals("height must be even", 0, crop.height % 2)
            assertTrue(crop.left >= 0 && crop.top >= 0)
            assertTrue(crop.left + crop.width <= srcW)
            assertTrue(crop.top + crop.height <= srcH)
            val actualRatio = crop.width.toFloat() / crop.height.toFloat()
            val expectedRatio = option.ratioW / option.ratioH
            assertEquals(expectedRatio, actualRatio, 0.02f)
        }
    }

    @Test
    fun highlightSafeWb_preventsPinkMagentaClipOnSaturatedHighlights() {
        val wbGains = floatArrayOf(1.82f, 1.0f, 1.64f)
        val (rOut, gOut, bOut) = com.example.color.ColorScience.applyHighlightSafeWb(
            rRaw = 1.0f,
            gRaw = 1.0f,
            bRaw = 1.0f,
            wbGains = wbGains,
        )
        // Saturated white MUST stay neutral (R == G == B), never magenta (R=1.82, G=1.0, B=1.64)!
        assertEquals(gOut, rOut, 0.001f)
        assertEquals(gOut, bOut, 0.001f)

        val safe = com.example.color.ColorScience.safeWbGainsFromNeutral(floatArrayOf(0f, Float.NaN, 0f))
        assertTrue(safe.all { it.isFinite() && it in 0.75f..2.8f })
    }

    @Test
    fun burstStacker_preservesFullUnbinnedCroppedBayerDimensions() {
        val settings = com.example.data.SensorSettings(
            frameCount = 5,
            aspectRatio = com.example.data.AspectRatioOption.RATIO_16_9,
        )
        val (frames, meta) = com.example.raw.RawHdrProcessor.generateSyntheticTestBurst(settings)
        val expectedCrop = settings.aspectRatio.computeEvenSensorCrop(meta.width, meta.height)
        val stacked = com.example.raw.RawHdrProcessor.stackBurst(frames, meta, settings)
        assertEquals("Zero pixel binning: bayerWidth must match cropped sensor width", expectedCrop.width, stacked.bayerWidth)
        assertEquals("Zero pixel binning: bayerHeight must match cropped sensor height", expectedCrop.height, stacked.bayerHeight)
        assertEquals(expectedCrop.width * expectedCrop.height, stacked.bayer12Bit.size)
        val lj92 = Lj92Codec.verifyBitExact(stacked.bayer12Bit, stacked.bayerWidth, stacked.bayerHeight, stacked.metadata.bitDepth)
        assertTrue("Full-res stacked Bayer must remain bit-exact in LJ92", lj92.isBitExact)
    }

    @Test
    fun cameraPreset_roundTripsCleanly() {
        val original = com.example.data.SensorSettings(
            photoExportFormat = com.example.data.BurstExportFormat.BOTH,
            aspectRatio = com.example.data.AspectRatioOption.RATIO_3_2,
            toneMapper = com.example.data.ToneMapperMode.ACES_FILMIC,
            autoExposureEnabled = false,
            manualIso = 800,
            manualShutterNs = 8_000_000L,
            evBias = -0.7f,
            autoWhiteBalanceEnabled = false,
            whiteBalanceKelvin = 6200,
            whiteBalanceTint = 8f,
            focusPeakingEnabled = true,
            gridOverlayMode = com.example.data.GridOverlayMode.GOLDEN,
            lookContrast = 0.45f,
            lookSaturation = -0.30f,
        )
        val preset = com.example.data.CameraPreset.fromSettings("C1", original)
        val decoded = com.example.data.CameraPreset.decode(preset.encode())!!
        assertEquals(com.example.data.BurstExportFormat.BOTH, decoded.photoExportFormat)
        assertEquals(com.example.data.AspectRatioOption.RATIO_3_2, decoded.aspectRatio)
        assertEquals(com.example.data.ToneMapperMode.ACES_FILMIC, decoded.toneMapper)
        assertEquals(800, decoded.manualIso)
        assertEquals(-0.7f, decoded.evBias, 0.001f)
        assertEquals(6200, decoded.whiteBalanceKelvin)
        assertEquals(com.example.data.GridOverlayMode.GOLDEN, decoded.gridOverlayMode)
        assertTrue(decoded.focusPeakingEnabled)
        assertEquals(0.45f, decoded.lookContrast, 0.001f)
        assertEquals(-0.30f, decoded.lookSaturation, 0.001f)
    }

    @Test
    fun lookContrastSaturation_matchesRec709MonochromeAndIdentity() {
        val (idR, idG, idB) = com.example.color.ColorScience.applyLookContrastSaturation(
            r = 0.7f, g = 0.4f, b = 0.2f, contrast = 0f, saturation = 0f,
        )
        assertEquals(0.7f, idR, 0.0001f)
        assertEquals(0.4f, idG, 0.0001f)
        assertEquals(0.2f, idB, 0.0001f)

        val (monoR, monoG, monoB) = com.example.color.ColorScience.applyLookContrastSaturation(
            r = 0.8f, g = 0.3f, b = 0.1f, contrast = 0f, saturation = -1f,
        )
        val expectedLuma = 0.2126f * 0.8f + 0.7152f * 0.3f + 0.0722f * 0.1f
        assertEquals(expectedLuma, monoR, 0.0001f)
        assertEquals(expectedLuma, monoG, 0.0001f)
        assertEquals(expectedLuma, monoB, 0.0001f)

        val (darkR, _, brightB) = com.example.color.ColorScience.applyLookContrastSaturation(
            r = 0.3f, g = 0.5f, b = 0.7f, contrast = 1f, saturation = 0f,
        )
        assertTrue("High contrast should darken below 0.5 (got $darkR)", darkR < 0.3f)
        assertTrue("High contrast should brighten above 0.5 (got $brightB)", brightB > 0.7f)
        assertEquals(0.5f - darkR, brightB - 0.5f, 0.0001f)
    }

    @Test
    fun deadPixelCorrection_replacesHotAndDeadOutliers() {
        val w = 12
        val h = 12
        val bayer = FloatArray(w * h) { 0.42f }
        bayer[6 * w + 6] = 1.0f // Hot pixel
        bayer[4 * w + 4] = 0.0f // Dead stuck pixel

        com.example.raw.RawHdrProcessor.correctDeadPixelsInPlace(bayer, w, h, cfaPattern = 0)
        assertEquals(0.42f, bayer[6 * w + 6], 0.01f)
        assertEquals(0.42f, bayer[4 * w + 4], 0.01f)
    }

    @Test
    fun lensShadingCorrection_boostsCornerRelativeToCenter() {
        val w = 16
        val h = 16
        val bayer = FloatArray(w * h) { 0.30f }
        val gains = FloatArray(2 * 2 * 4) { 1.0f }
        // Boost top-left cell (0,0) to 1.5x across all RGGB channels
        gains[0] = 1.5f; gains[1] = 1.5f; gains[2] = 1.5f; gains[3] = 1.5f
        val lsc = com.example.raw.LensShadingData(rows = 2, cols = 2, gains = gains)

        com.example.raw.RawHdrProcessor.applyLensShadingInPlace(bayer, w, h, cfaPattern = 0, lsc = lsc)
        assertEquals(0.45f, bayer[0], 0.01f)
        assertEquals(0.30f, bayer[(h - 1) * w + (w - 1)], 0.01f)
    }

    @Test
    fun builtInCubeLuts_providesTenValid33CubeLuts() {
        val specs = com.example.color.BuiltInCubeLuts.specs
        assertEquals(10, specs.size)
        assertEquals(10, specs.map { it.id }.toSet().size)
        assertEquals(10, specs.map { it.title }.toSet().size)

        val expectedLen = 33 * 33 * 33 * 4
        for (spec in specs) {
            val lut = com.example.color.BuiltInCubeLuts.buildByPath(spec.virtualPath)!!
            assertEquals(33, lut.size)
            assertEquals(spec.title, lut.title)
            assertEquals(expectedLen, lut.rgbaFloatData.size)
            // Sample corners & mid-gray to ensure finite [0..1] range
            val midIdx = ((16 * 33 + 16) * 33 + 16) * 4
            for (ch in 0..2) {
                val v = lut.rgbaFloatData[midIdx + ch]
                assertTrue("${spec.id} mid-gray out of range: $v", v.isFinite() && v in 0f..1f)
            }
            if (spec.id == "noir_bw") {
                val mr = lut.rgbaFloatData[midIdx]
                val mg = lut.rgbaFloatData[midIdx + 1]
                val mb = lut.rgbaFloatData[midIdx + 2]
                assertTrue("Noir B&W should stay nearly neutral silver", kotlin.math.abs(mr - mb) < 0.03f && kotlin.math.abs(mg - mr) < 0.02f)
            }
        }
    }

    @Test
    fun smartPhotoNrPolicy_matchesAllIsoThresholds() {
        val cases = listOf(
            // iso, expectedFrames, expectedLuma
            Triple(100, 1, 0f),
            Triple(200, 1, 0f),
            Triple(201, 3, 0f),
            Triple(350, 3, 0f),
            Triple(399, 3, 0f),
            Triple(400, 4, 0f),
            Triple(401, 5, 0.5f),
            Triple(600, 5, 0.5f),
            Triple(601, 6, 0.5f),
            Triple(1000, 6, 0.5f),
            Triple(1001, 8, 1.0f),
            Triple(3200, 8, 1.0f),
        )
        for ((iso, frames, luma) in cases) {
            val plan = com.example.raw.SmartPhotoNrPolicy.forIso(iso)
            assertEquals("ISO $iso frame count", frames, plan.frameCount)
            assertEquals("ISO $iso luma strength", luma, plan.luminanceStrength, 0.0001f)
            assertEquals("ISO $iso chroma always 100%", 1.0f, plan.chromaStrength, 0.0001f)
        }
    }

    @Test
    fun chromaDenoise_100Percent_hasNoLightLeakIntoDarkEdge() {
        val w = 12
        val h = 12
        val rgb = FloatArray(w * h * 3)
        // Left half: dark neutral shadow (0.02). Right half: bright warm yellow light (1.0, 0.85, 0.05).
        for (y in 0 until h) {
            for (x in 0 until w) {
                val o = (y * w + x) * 3
                if (x < 6) {
                    rgb[o] = 0.02f; rgb[o + 1] = 0.02f; rgb[o + 2] = 0.02f
                } else {
                    rgb[o] = 1.00f; rgb[o + 1] = 0.85f; rgb[o + 2] = 0.05f
                }
            }
        }
        com.example.raw.RawHdrProcessor.applyBilateralYcbcrDenoise(
            rgb = rgb, w = w, h = h, chromaStrength = 1.0f, lumaStrength = 0.0f,
        )
        // Dark border pixel directly adjacent to bright light (x = 5, y = 6) must NOT leak color or lift
        val edgeOff = (6 * w + 5) * 3
        assertEquals(0.02f, rgb[edgeOff], 0.001f)
        assertEquals(0.02f, rgb[edgeOff + 1], 0.001f)
        assertEquals(0.02f, rgb[edgeOff + 2], 0.001f)

        // Flat region with equal-luminance red/blue color speckle should smooth cleanly
        val flat = FloatArray(w * h * 3)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val o = (y * w + x) * 3
                if ((x + y) % 2 == 0) {
                    flat[o] = 0.44f; flat[o + 1] = 0.40f; flat[o + 2] = 0.36f
                } else {
                    flat[o] = 0.36f; flat[o + 1] = 0.40f; flat[o + 2] = 0.44f
                }
            }
        }
        com.example.raw.RawHdrProcessor.applyBilateralYcbcrDenoise(
            rgb = flat, w = w, h = h, chromaStrength = 1.0f, lumaStrength = 0.0f,
        )
        val midOff = (6 * w + 6) * 3
        val spreadAfter = kotlin.math.abs(flat[midOff] - flat[midOff + 2])
        assertTrue("Expected flat chroma speckle to reduce significantly (got spread=$spreadAfter)", spreadAfter < 0.03f)
    }

    @Test
    fun proNoiseTemporal_wienerDct_reducesNoiseAndHandlesShift() {
        val w = 64
        val h = 64
        val rng = Random(42)
        val noiseStd = 0.035f
        val noiseModel = com.example.raw.SensorNoiseModel(
            shotScale = noiseStd * noiseStd,
            readOffset = noiseStd * noiseStd * 0.5f,
            isCalibratedFromCamera = true,
        )

        fun makeFrame(shiftX: Int, shiftY: Int): FloatArray = FloatArray(w * h) { idx ->
            val x = (idx % w) + shiftX
            val y = (idx / w) + shiftY
            val base = if (x < 32 && y < 64) 0.25f else 0.72f
            val n = ((rng.nextFloat() + rng.nextFloat() + rng.nextFloat()) / 3f - 0.5f) * 2f * noiseStd * 1.8f
            (base + n).coerceIn(0f, 1f)
        }

        val ref = makeFrame(0, 0)
        val refLuma = com.example.raw.ProNoiseEngine.buildBayerQuadLuma(ref, w, h)
        val accumDelta = FloatArray(w * h)
        val accumHiSum = FloatArray(w * h)
        val accumHiW = FloatArray(w * h)
        val minMotionSub = ByteArray((w / 2) * (h / 2)) { 255.toByte() }
        val frameCount = 6

        for (f in 1 until frameCount) {
            val sx = if (f % 2 == 0) 2 else 0 // Even Bayer shift
            val cur = makeFrame(sx, 0)
            val curLuma = com.example.raw.ProNoiseEngine.buildBayerQuadLuma(cur, w, h)
            val flow = com.example.raw.ProNoiseEngine.estimateTiledBayerFlow(
                refLuma = refLuma,
                curLuma = curLuma,
                lumaW = w / 2,
                lumaH = h / 2,
                evScale = 1f,
                noiseModel = noiseModel,
            )
            // Verify every shift is even (strict CFA parity!)
            assertTrue(flow.dx.all { it % 2 == 0 })
            assertTrue(flow.dy.all { it % 2 == 0 })
            com.example.raw.ProNoiseEngine.accumulateFrameWienerDct(
                refBayer = ref,
                curBayer = cur,
                fullW = w,
                fullH = h,
                evScale = 1f,
                flow = flow,
                noiseModel = noiseModel,
                temporalStrength = 1.0f,
                deghostThreshold = 0.14f,
                accumDelta = accumDelta,
                accumHighlightSum = accumHiSum,
                accumHighlightW = accumHiW,
                minMotionSub = minMotionSub,
            )
        }

        val merged = FloatArray(w * h) { i -> (ref[i] + accumDelta[i] / frameCount).coerceIn(0f, 1f) }
        fun flatStd(arr: FloatArray): Float {
            var sum = 0.0
            var cnt = 0
            for (y in 8..56) for (x in 4..24) { sum += arr[y * w + x]; cnt++ }
            val mean = sum / cnt
            var v = 0.0
            for (y in 8..56) for (x in 4..24) { val d = arr[y * w + x] - mean; v += d * d }
            return kotlin.math.sqrt(v / cnt).toFloat()
        }
        val refStd = flatStd(ref)
        val mergedStd = flatStd(merged)
        assertTrue("HDR+ DCT Wiener must cut noise significantly (ref=$refStd, merged=$mergedStd)", mergedStd < refStd * 0.65f)
        // Edge must remain crisp (high contrast across x=31 vs x=33)
        val leftEdge = merged[32 * w + 28]
        val rightEdge = merged[32 * w + 36]
        assertTrue("Edge contrast must remain sharp (left=$leftEdge, right=$rightEdge)", rightEdge - leftEdge > 0.38f)
    }

    @Test
    fun proNoiseWaveletLuminance_reducesGrainPreservingEdge() {
        val w = 32
        val h = 32
        val rng = Random(99)
        val rgb = FloatArray(w * h * 3)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val base = if (x < 16) 0.30f else 0.85f
                val grain = (rng.nextFloat() - 0.5f) * 0.06f
                val v = (base + grain).coerceIn(0f, 1f)
                val o = (y * w + x) * 3
                rgb[o] = v; rgb[o + 1] = v; rgb[o + 2] = v
            }
        }
        val before = rgb.copyOf()
        com.example.raw.ProNoiseEngine.applyProYcbcrDenoise(
            rgb = rgb, w = w, h = h, chromaStrength = 0f, lumaStrength = 1.0f,
            noiseModel = com.example.raw.SensorNoiseModel.forIsoFallback(1600),
        )
        fun regionStd(arr: FloatArray): Float {
            var sum = 0.0; var cnt = 0
            for (y in 4..28) for (x in 2..12) { sum += arr[(y * w + x) * 3]; cnt++ }
            val mean = sum / cnt
            var v = 0.0
            for (y in 4..28) for (x in 2..12) { val d = arr[(y * w + x) * 3] - mean; v += d * d }
            return kotlin.math.sqrt(v / cnt).toFloat()
        }
        val stdBefore = regionStd(before)
        val stdAfter = regionStd(rgb)
        assertTrue("Wavelet luma NR should reduce flat grain (before=$stdBefore, after=$stdAfter)", stdAfter < stdBefore * 0.65f)
        val step = rgb[(16 * w + 18) * 3] - rgb[(16 * w + 13) * 3]
        assertTrue("Wavelet luma NR must keep step edge crisp (step=$step)", step > 0.45f)
    }

    @Test
    fun proNoiseChroma_killsBroadBlotchesWithoutLeak() {
        val w = 32
        val h = 32
        val rgb = FloatArray(w * h * 3)
        // Broad 4x4 magenta/cyan blotches at constant luminance 0.35
        for (y in 0 until h) {
            for (x in 0 until w) {
                val o = (y * w + x) * 3
                val patch = ((x / 4) + (y / 4)) % 2 == 0
                if (patch) {
                    rgb[o] = 0.40f; rgb[o + 1] = 0.35f; rgb[o + 2] = 0.30f
                } else {
                    rgb[o] = 0.30f; rgb[o + 1] = 0.35f; rgb[o + 2] = 0.40f
                }
            }
        }
        com.example.raw.ProNoiseEngine.applyProYcbcrDenoise(
            rgb = rgb, w = w, h = h, chromaStrength = 1.0f, lumaStrength = 0f,
        )
        val mid = (16 * w + 16) * 3
        val diffRB = kotlin.math.abs(rgb[mid] - rgb[mid + 2])
        assertTrue("Multi-scale wavelet chroma NR should flatten broad blotches (diff=$diffRB)", diffRB < 0.03f)
    }

    @Test
    fun universalColorMatrix_normalizesFlatSensorsWithoutTint() {
        // Desaturated flat matrix (blended 30% toward gray)
        val flat = floatArrayOf(
            0.78f, 0.11f, 0.11f,
            0.11f, 0.78f, 0.11f,
            0.11f, 0.11f, 0.78f,
        )
        val gainBefore = com.example.color.ColorScience.measureMatrixChromaGain(flat)
        val normalized = com.example.color.ColorScience.normalizeMatrixSaturation(flat)
        val gainAfter = com.example.color.ColorScience.measureMatrixChromaGain(normalized)
        assertTrue("Flat sensor matrix must boost toward target (before=$gainBefore, after=$gainAfter)", gainAfter > gainBefore + 0.4f)
        // Neutral [1, 1, 1] must remain perfectly neutral (zero cast!)
        val (nr, ng, nb) = com.example.color.ColorScience.applyMatrix3x3(normalized, 1f, 1f, 1f)
        assertEquals(1f, nr, 0.001f)
        assertEquals(1f, ng, 0.001f)
        assertEquals(1f, nb, 0.001f)

        // Already vivid matrix must NOT be oversaturated
        val vivid = floatArrayOf(
            1.45f, -0.32f, -0.13f,
            -0.25f, 1.48f, -0.23f,
            -0.12f, -0.35f, 1.47f,
        )
        val vividOut = com.example.color.ColorScience.normalizeMatrixSaturation(vivid)
        assertEquals(
            com.example.color.ColorScience.measureMatrixChromaGain(vivid),
            com.example.color.ColorScience.measureMatrixChromaGain(vividOut),
            0.001f,
        )
    }

    @Test
    fun punchyVividLook_boostsMutedColorsMoreThanSkinTones() {
        // Neutral gray stays perfectly neutral
        val (gr, gg, gb) = com.example.color.ColorScience.applyPunchyVividLook(0.5f, 0.5f, 0.5f)
        assertEquals(gg, gr, 0.0001f)
        assertEquals(gg, gb, 0.0001f)

        // Muted sky blue gains noticeable chroma separation
        val (sr, sg, sb) = com.example.color.ColorScience.applyPunchyVividLook(0.35f, 0.45f, 0.58f)
        val beforeSky = 0.58f - 0.35f
        val afterSky = sb - sr
        assertTrue("Muted blue should become punchier (before=$beforeSky, after=$afterSky)", afterSky > beforeSky)

        // Skin tone (R > G > B) gets a gentler relative boost than equivalent cool blue
        val (kr, kg, kb) = com.example.color.ColorScience.applyPunchyVividLook(0.58f, 0.45f, 0.35f)
        val skyRatio = afterSky / beforeSky
        val skinRatio = (kr - kb) / (0.58f - 0.35f)
        assertTrue("Skin tones should boost more gently than cool tones (skin=$skinRatio, sky=$skyRatio)", skinRatio < skyRatio)
    }

    @Test
    fun cinemaToneMap_preservesNeutralAndRollsOffHighlights() {
        // Neutral greys remain strictly neutral across shadow, mid, and HDR peak
        for (v in listOf(0.05f, 0.18f, 0.5f, 1.0f, 3.0f)) {
            val (r, g, b) = com.example.color.ColorScience.cinemaToneMapRgb(v, v, v)
            assertEquals(g, r, 0.001f)
            assertEquals(g, b, 0.001f)
        }
        // Monotonic highlight rolloff with silky headroom above 1.0 diffuse white
        val (_, gMid, _) = com.example.color.ColorScience.cinemaToneMapRgb(0.18f, 0.18f, 0.18f)
        val (_, gOne, _) = com.example.color.ColorScience.cinemaToneMapRgb(1.0f, 1.0f, 1.0f)
        val (_, gHdr, _) = com.example.color.ColorScience.cinemaToneMapRgb(2.5f, 2.5f, 2.5f)
        assertTrue("Mid-grey should land cleanly near 0.18-0.28 linear (got $gMid)", gMid in 0.16f..0.28f)
        assertTrue("Diffuse white should preserve highlight headroom below 0.90 (got $gOne)", gOne in 0.68f..0.88f)
        assertTrue("HDR highlight should roll smoothly above white (one=$gOne, hdr=$gHdr)", gHdr > gOne && gHdr <= 1.0f)

        // Path-to-white desaturates strongly overexposed primaries relative to midtones
        val (mr, mg, mb) = com.example.color.ColorScience.cinemaToneMapRgb(0.8f, 0.2f, 0.1f)
        val (hr, hg, hb) = com.example.color.ColorScience.cinemaToneMapRgb(4.0f, 1.0f, 0.5f)
        val midSpread = mr - mb
        val hdrSpread = hr - hb
        assertTrue("Overexposed chroma should roll smoothly toward white (mid=$midSpread, hdr=$hdrSpread)", hdrSpread < midSpread)
    }

    @Test
    fun naturalToneMap_preservesNeutralAndTrueToLifeHeadroom() {
        // Strict neutral preservation across shadows, mid-grey, diffuse white, and HDR peaks
        for (v in listOf(0.02f, 0.05f, 0.18f, 0.5f, 1.0f, 2.5f, 4.0f)) {
            val (r, g, b) = com.example.color.ColorScience.naturalToneMapRgb(v, v, v)
            assertEquals(g, r, 0.001f)
            assertEquals(g, b, 0.001f)
        }
        val (_, gMid, _) = com.example.color.ColorScience.naturalToneMapRgb(0.18f, 0.18f, 0.18f)
        val (_, gOne, _) = com.example.color.ColorScience.naturalToneMapRgb(1.0f, 1.0f, 1.0f)
        val (_, gHdr, _) = com.example.color.ColorScience.naturalToneMapRgb(2.5f, 2.5f, 2.5f)
        assertTrue("Mid-grey should stay luminous & natural (got $gMid)", gMid in 0.20f..0.28f)
        assertTrue("Diffuse white should hold smooth cushion headroom (got $gOne)", gOne in 0.72f..0.85f)
        assertTrue("HDR highlight should glide monotonically above white (one=$gOne, hdr=$gHdr)", gHdr > gOne && gHdr <= 1.0f)

        // Subtle path-to-white softens strongly overexposed primaries without skewing midtones
        val (mr, _, mb) = com.example.color.ColorScience.naturalToneMapRgb(0.8f, 0.2f, 0.1f)
        val (hr, _, hb) = com.example.color.ColorScience.naturalToneMapRgb(4.0f, 1.0f, 0.5f)
        assertTrue("Overexposed chroma should roll softly toward white (mid=${mr - mb}, hdr=${hr - hb})", (hr - hb) < (mr - mb))
    }

    @Test
    fun vibrantToneMap_preservesNeutralAndEnhancesColorOverNatural() {
        // Strict neutral preservation across shadows, mid-grey, diffuse white, and HDR peaks
        for (v in listOf(0.02f, 0.05f, 0.18f, 0.5f, 1.0f, 2.5f, 4.0f)) {
            val (r, g, b) = com.example.color.ColorScience.vibrantToneMapRgb(v, v, v)
            assertEquals(g, r, 0.001f)
            assertEquals(g, b, 0.001f)
        }
        val (_, gMid, _) = com.example.color.ColorScience.vibrantToneMapRgb(0.18f, 0.18f, 0.18f)
        val (_, gOne, _) = com.example.color.ColorScience.vibrantToneMapRgb(1.0f, 1.0f, 1.0f)
        val (_, gHdr, _) = com.example.color.ColorScience.vibrantToneMapRgb(2.5f, 2.5f, 2.5f)
        assertTrue("Mid-grey should stay rich & luminous (got $gMid)", gMid in 0.20f..0.28f)
        assertTrue("Diffuse white should preserve headroom (got $gOne)", gOne in 0.72f..0.85f)
        assertTrue("HDR highlight should roll smoothly above white (one=$gOne, hdr=$gHdr)", gHdr > gOne && gHdr <= 1.0f)

        // Fujifilm Vibrant should render noticeably richer sky/foliage chroma than Hasselblad Natural
        val (nr, ng, nb) = com.example.color.ColorScience.naturalToneMapRgb(0.18f, 0.55f, 0.25f)
        val (vr, vg, vb) = com.example.color.ColorScience.vibrantToneMapRgb(0.18f, 0.55f, 0.25f)
        val natSpread = ng - maxOf(nr, nb)
        val vibSpread = vg - maxOf(vr, vb)
        assertTrue("Vibrant foliage should have richer chroma than Natural (nat=$natSpread, vib=$vibSpread)", vibSpread > natSpread)

        // Path-to-white softens strongly overexposed primaries cleanly
        val (mr, _, mb) = com.example.color.ColorScience.vibrantToneMapRgb(0.8f, 0.2f, 0.1f)
        val (hr, _, hb) = com.example.color.ColorScience.vibrantToneMapRgb(4.0f, 1.0f, 0.5f)
        assertTrue("Overexposed chroma should roll softly toward white (mid=${mr - mb}, hdr=${hr - hb})", (hr - hb) < (mr - mb))
    }

    @Test
    fun compressLinearGamut_preservesLuminanceWithoutNegativeClipping() {
        val (r, g, b) = com.example.color.ColorScience.compressLinearGamut(-0.2f, 0.1f, 0.9f)
        assertTrue("All channels must be >= 0 (got $r, $g, $b)", r >= 0f && g >= 0f && b >= 0f)
        val lumaIn = 0.2126f * -0.2f + 0.7152f * 0.1f + 0.0722f * 0.9f
        val lumaOut = 0.2126f * r + 0.7152f * g + 0.0722f * b
        assertEquals(lumaIn, lumaOut, 0.001f)
    }

    @Test
    fun highlightSafeWb_preservesWarmSunsetWhileNeutralizingClippedWhite() {
        val wb = floatArrayOf(1.82f, 1.0f, 1.64f)
        val (sr, sg, sb) = com.example.color.ColorScience.applyHighlightSafeWb(0.96f, 0.55f, 0.20f, wb)
        // Single-channel near-clip warm sunset should remain distinctly warm (not pulled to grey)
        assertTrue("Sunset red should remain warm above green and blue ($sr, $sg, $sb)", sr > sg + 0.5f && sg > sb)
    }

    @Test
    fun edgeRefiner_rgbGuidedFilter_snapsBlurryMaskToCrispRgbEdge() {
        val w = 32
        val h = 32
        val count = w * h
        val r = FloatArray(count)
        val g = FloatArray(count)
        val b = FloatArray(count)
        val blurryMask = FloatArray(count)

        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                if (x < 16) {
                    // Bright sunlit leaf/sky background
                    r[i] = 0.85f; g[i] = 0.92f; b[i] = 0.78f
                } else {
                    // Darker foreground jacket
                    r[i] = 0.16f; g[i] = 0.18f; b[i] = 0.24f
                }
                // Blurry low-res ML Kit ramp across x = 11..21
                blurryMask[i] = ((x - 11f) / 10f).coerceIn(0f, 1f)
            }
        }

        val guide = com.example.portrait.EdgeRefiner.buildGuideFromRgb(w, h, r, g, b)
        val refined = com.example.portrait.EdgeRefiner.guidedFilterRgb(guide, blurryMask, radius = 5, eps = 0.002f)

        val beforeStep = blurryMask[16 * w + 16] - blurryMask[16 * w + 15]
        val afterStep = refined[16 * w + 16] - refined[16 * w + 15]
        assertTrue("Guided filter should snap blurry mask tightly to RGB edge (before=$beforeStep, after=$afterStep)", afterStep > beforeStep * 3f && afterStep > 0.45f)
        assertTrue("Background side should stay low (got ${refined[16 * w + 10]})", refined[16 * w + 10] < 0.12f)
        assertTrue("Subject side should stay high (got ${refined[16 * w + 22]})", refined[16 * w + 22] > 0.88f)
    }

    @Test
    fun edgeRefiner_multiScaleMatting_preservesFineHairStrands() {
        val w = 48
        val h = 48
        val count = w * h
        val r = FloatArray(count)
        val g = FloatArray(count)
        val b = FloatArray(count)
        val rawMask = FloatArray(count)

        for (y in 0 until h) {
            for (x in 0 until w) {
                val i = y * w + x
                val isSubject = x >= 24
                val isHairWisp = x == 20 && y in 12..36
                if (isSubject || isHairWisp) {
                    r[i] = 0.12f; g[i] = 0.10f; b[i] = 0.09f
                } else {
                    r[i] = 0.88f; g[i] = 0.92f; b[i] = 0.80f
                }
                rawMask[i] = when {
                    x >= 24 -> 1.0f
                    x in 18..23 -> 0.55f // Soft low-res halo overlapping hair wisp & bright sky
                    else -> 0.0f
                }
            }
        }

        val guide = com.example.portrait.EdgeRefiner.buildGuideFromRgb(w, h, r, g, b)
        val (refined, outW, outH) = com.example.portrait.EdgeRefiner.refineMaskMultiScale(rawMask, w, h, guide)
        assertEquals(w, outW)
        assertEquals(h, outH)

        val hairAlpha = refined[24 * w + 20]
        val adjacentSkyAlpha = refined[24 * w + 19]
        val farSkyAlpha = refined[24 * w + 8]
        assertTrue("Fine hair wisp must stay well above background sky (hair=$hairAlpha, sky=$adjacentSkyAlpha)", hairAlpha > adjacentSkyAlpha + 0.25f)
        assertTrue("Sky right next to hair should drop sharply from 0.55 halo (got $adjacentSkyAlpha)", adjacentSkyAlpha < 0.30f)
        assertTrue("Far sky must be zero (got $farSkyAlpha)", farSkyAlpha < 0.02f)
    }
}

