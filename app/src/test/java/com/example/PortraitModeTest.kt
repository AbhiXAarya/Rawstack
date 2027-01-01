package com.example

import com.example.data.BokehStyle
import com.example.data.CaptureMode
import com.example.data.SensorSettings
import com.example.gl.BokehRenderParams
import com.example.gl.BokehRenderer
import com.example.portrait.PortraitProcessor
import com.example.ui.screens.formatAperture
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PortraitModeTest {

    @Test
    fun bokehStyleShaderIdsMatchContract() {
        assertEquals(0, BokehStyle.CIRCLE.id)
        assertEquals(1, BokehStyle.BIOTAR.id)
        assertEquals(2, BokehStyle.ANAMORPHIC.id)
        assertEquals(3, BokehStyle.HEXAGON.id)
        assertEquals(4, BokehStyle.entries.size)
    }

    @Test
    fun captureModesIncludePortraitAndVideoAlongsidePhotoAndBurst() {
        val modes = CaptureMode.entries
        assertTrue(modes.contains(CaptureMode.PHOTO))
        assertTrue(modes.contains(CaptureMode.BURST))
        assertTrue(modes.contains(CaptureMode.PORTRAIT))
        assertTrue(modes.contains(CaptureMode.VIDEO))
        assertEquals(4, modes.size)
    }

    @Test
    fun formatApertureClampsAndFormatsExpectedStops() {
        assertEquals("f/1.4", formatAperture(0.5f))
        assertEquals("f/1.4", formatAperture(1.4f))
        assertEquals("f/2.8", formatAperture(2.8f))
        assertEquals("f/8.0", formatAperture(8.0f))
        assertEquals("f/10", formatAperture(10.0f))
        assertEquals("f/16", formatAperture(16.0f))
        assertEquals("f/16", formatAperture(32.0f))
    }

    @Test
    fun portraitPipelineConstantsMatchDa3SmallSpec() {
        assertEquals("depth_anything_v3_small_fp16.onnx", PortraitProcessor.MODEL_ASSET_NAME)
        assertEquals(504, PortraitProcessor.MODEL_INPUT_SIZE)
        assertArrayEquals(floatArrayOf(0.485f, 0.456f, 0.406f), PortraitProcessor.IMAGENET_MEAN, 1e-6f)
        assertArrayEquals(floatArrayOf(0.229f, 0.224f, 0.225f), PortraitProcessor.IMAGENET_STD, 1e-6f)
    }

    @Test
    fun bokehSampleCountsAndDefaultSettingsAreValid() {
        assertEquals(36, BokehRenderer.LIVE_SAMPLE_COUNT)
        assertEquals(128, BokehRenderer.CAPTURE_SAMPLE_COUNT)
        val defaults = SensorSettings()
        assertEquals(2.8f, defaults.portraitApertureFStop, 1e-5f)
        assertEquals(BokehStyle.CIRCLE, defaults.portraitBokehStyle)
        val params = BokehRenderParams()
        assertEquals(BokehStyle.CIRCLE, params.bokehStyle)
        assertEquals(36, params.sampleCount)
    }

    @Test
    fun modnetSizingAndBundledModelsAreValid() {
        assertEquals("modnet_portrait_matting_fp16.onnx", com.example.portrait.ModnetMattingEngine.MODEL_ASSET_NAME)
        val (w43, h43) = com.example.portrait.ModnetMattingEngine.computeModnetSize(3000, 4000)
        assertEquals(480, w43)
        assertEquals(640, h43)
        assertEquals(0, w43 % 32)
        assertEquals(0, h43 % 32)

        val (w169, h169) = com.example.portrait.ModnetMattingEngine.computeModnetSize(4000, 2250)
        assertEquals(640, w169)
        assertEquals(352, h169)
        assertEquals(0, w169 % 32)
        assertEquals(0, h169 % 32)

        val (wSq, hSq) = com.example.portrait.ModnetMattingEngine.computeModnetSize(2048, 2048)
        assertEquals(640, wSq)
        assertEquals(640, hSq)

        // Verify both self-contained ONNX assets are bundled in src/main/assets
        val da3File = java.io.File("src/main/assets/${PortraitProcessor.MODEL_ASSET_NAME}")
        val modnetFile = java.io.File("src/main/assets/${com.example.portrait.ModnetMattingEngine.MODEL_ASSET_NAME}")
        assertTrue("DA3-SMALL FP16 ONNX must be bundled (${da3File.absolutePath})", da3File.exists() && da3File.length() > 10_000_000L)
        assertTrue("MODNet FP16 ONNX must be bundled (${modnetFile.absolutePath})", modnetFile.exists() && modnetFile.length() > 5_000_000L)
    }
}

