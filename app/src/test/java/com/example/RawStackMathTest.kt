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
}
