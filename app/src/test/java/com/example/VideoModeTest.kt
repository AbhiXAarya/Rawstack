package com.example

import com.example.data.CaptureMode
import com.example.data.SensorSettings
import com.example.data.VideoBitrate
import com.example.data.VideoColorProfile
import com.example.data.VideoFps
import com.example.data.VideoResolution
import com.example.video.LogC3ColorSpace
import com.example.video.LogTonemapBuilder
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.ln

class VideoModeTest {

    @Test
    fun evalLogCurveMatchesFormulaEndpointsAndIsStrictlyMonotonic() {
        val bf = LogTonemapBuilder.DEFAULT_BLACK_FLOOR
        val s = LogTonemapBuilder.DEFAULT_STRENGTH

        assertEquals(0.06f, bf, 1e-6f)
        assertEquals(9.0f, s, 1e-6f)
        assertEquals(0.06f, LogTonemapBuilder.evalLogCurve(0f, bf, s), 1e-5f)
        assertEquals(1.0f, LogTonemapBuilder.evalLogCurve(1f, bf, s), 1e-5f)

        val expectedMid = (bf + (1f - bf) * (ln(1.0 + s * 0.5) / ln(1.0 + s)).toFloat())
        assertEquals(expectedMid, LogTonemapBuilder.evalLogCurve(0.5f, bf, s), 1e-5f)

        // Clamping outside [0, 1]
        assertEquals(0.06f, LogTonemapBuilder.evalLogCurve(-0.25f, bf, s), 1e-5f)
        assertEquals(1.0f, LogTonemapBuilder.evalLogCurve(1.5f, bf, s), 1e-5f)

        // Monotonicity across 64 samples
        var prev = LogTonemapBuilder.evalLogCurve(0f, bf, s)
        for (i in 1 until 64) {
            val x = i / 63f
            val y = LogTonemapBuilder.evalLogCurve(x, bf, s)
            assertTrue("Log curve must increase strictly at x=$x ($y <= $prev)", y > prev)
            prev = y
        }
    }

    @Test
    fun buildInterleavedCurveRespectsMaxCurvePointsCap() {
        val c64 = LogTonemapBuilder.buildInterleavedCurve(maxCurvePoints = 128)
        assertEquals(64 * 2, c64.size)
        assertEquals(0f, c64[0], 1e-6f)
        assertEquals(0.06f, c64[1], 1e-5f)
        assertEquals(1f, c64[c64.lastIndex - 1], 1e-6f)
        assertEquals(1f, c64[c64.lastIndex], 1e-6f)

        val c32 = LogTonemapBuilder.buildInterleavedCurve(maxCurvePoints = 32)
        assertEquals(32 * 2, c32.size)
        assertEquals(0f, c32[0], 1e-6f)
        assertEquals(1f, c32[c32.lastIndex], 1e-6f)

        val cMin = LogTonemapBuilder.buildInterleavedCurve(maxCurvePoints = 1)
        assertEquals(2 * 2, cMin.size)
    }

    @Test
    fun clampManualShutterCapsToFramePeriod() {
        // 24 fps -> max ~41.666 ms
        val period24 = 1_000_000_000L / 24L
        assertEquals(period24, LogTonemapBuilder.clampManualShutterForFps(200_000_000L, 24))
        assertEquals(10_000_000L, LogTonemapBuilder.clampManualShutterForFps(10_000_000L, 24))

        // 30 fps -> max ~33.333 ms
        val period30 = 1_000_000_000L / 30L
        assertEquals(period30, LogTonemapBuilder.clampManualShutterForFps(100_000_000L, 30))
        assertEquals(8_000_000L, LogTonemapBuilder.clampManualShutterForFps(8_000_000L, 30))

        // Respects sensor minimum
        assertEquals(250_000L, LogTonemapBuilder.clampManualShutterForFps(10_000L, 30, minExposureNs = 250_000L))
    }

    @Test
    fun chooseBestFpsRangePrefersExactLockedThenTightestFallback() {
        val fullList = listOf(15 to 30, 24 to 24, 15 to 24, 30 to 30)
        assertEquals(24 to 24, LogTonemapBuilder.chooseBestFpsRange(fullList, 24))
        assertEquals(30 to 30, LogTonemapBuilder.chooseBestFpsRange(fullList, 30))

        val variableOnly = listOf(10 to 30, 20 to 30, 15 to 25)
        assertEquals(20 to 30, LogTonemapBuilder.chooseBestFpsRange(variableOnly, 30))
        assertEquals(15 to 25, LogTonemapBuilder.chooseBestFpsRange(variableOnly, 24))
        assertEquals(24 to 24, LogTonemapBuilder.chooseBestFpsRange(emptyList(), 24))
    }

    @Test
    fun formatRecordingTimeFormatsMinutesSecondsAndHours() {
        assertEquals("00:00", LogTonemapBuilder.formatRecordingTime(-500L))
        assertEquals("00:05", LogTonemapBuilder.formatRecordingTime(5_200L))
        assertEquals("01:23", LogTonemapBuilder.formatRecordingTime(83_900L))
        assertEquals("1:02:03", LogTonemapBuilder.formatRecordingTime((3600L + 120L + 3L) * 1000L))
    }

    @Test
    fun videoEnumsAndDefaultSettingsMatchSpecs() {
        assertEquals(3840, VideoResolution.RES_4K.width)
        assertEquals(2160, VideoResolution.RES_4K.height)
        assertEquals(1920, VideoResolution.RES_1080P.width)
        assertEquals(1080, VideoResolution.RES_1080P.height)

        assertEquals(24, VideoFps.FPS_24.fps)
        assertEquals(30, VideoFps.FPS_30.fps)

        assertEquals(listOf(50_000_000, 80_000_000, 100_000_000, 120_000_000), VideoBitrate.entries.map { it.bps })
        assertTrue(CaptureMode.entries.contains(CaptureMode.VIDEO))

        val defaults = SensorSettings()
        assertEquals(VideoResolution.RES_4K, defaults.videoResolution)
        assertEquals(VideoFps.FPS_30, defaults.videoFps)
        assertEquals(VideoBitrate.MBPS_80, defaults.videoBitrate)
        assertEquals(false, defaults.videoLogMode)

        // Verify all Open Gate & cinema presets match Vivo T3 native dimensions
        assertEquals(4096 to 3072, VideoResolution.RES_OPEN_GATE_4_3.width to VideoResolution.RES_OPEN_GATE_4_3.height)
        assertEquals(3840 to 2880, VideoResolution.RES_4K_4_3.width to VideoResolution.RES_4K_4_3.height)
        assertEquals(4096 to 2628, VideoResolution.RES_VISTAVISION.width to VideoResolution.RES_VISTAVISION.height)
        assertEquals(3072 to 3072, VideoResolution.RES_SQUARE_1_1.width to VideoResolution.RES_SQUARE_1_1.height)
        assertEquals(4096 to 2304, VideoResolution.RES_4K_WIDE.width to VideoResolution.RES_4K_WIDE.height)
        assertEquals(2560 to 1440, VideoResolution.RES_2K_16_9.width to VideoResolution.RES_2K_16_9.height)
        assertEquals(2560 to 1280, VideoResolution.RES_UNIVISIUM_2_1.width to VideoResolution.RES_UNIVISIUM_2_1.height)
        assertEquals(3968 to 1788, VideoResolution.RES_WIDE_222.width to VideoResolution.RES_WIDE_222.height)
        assertEquals(3840 to 1728, VideoResolution.RES_20_9.width to VideoResolution.RES_20_9.height)
        assertEquals(3968 to 1664, VideoResolution.RES_SCOPE_239.width to VideoResolution.RES_SCOPE_239.height)
    }

    @Test
    fun pickBestVideoSizePreservesAspectRatioOnFrontCameraAndRespectsEncoderLimits() {
        val frontCamSizes = listOf(
            2304 to 1728, // 4:3 (largest pixel count!)
            2304 to 1296, // 16:9
            2304 to 1040, // 2.22:1
            2304 to 968,  // 2.38:1 (~2.39:1 scope)
            2280 to 1080, // 19:9
            1920 to 1080, // 16:9
            1728 to 1728, // 1:1
            1600 to 720,  // 20:9
        )

        // Switching to front cam with 4K 16:9 MUST pick 16:9 (2304x1296), NOT 4:3 (2304x1728)
        assertEquals(2304 to 1296, LogTonemapBuilder.pickBestVideoSize(frontCamSizes, 3840, 2160))
        // Open Gate 4:3 picks 2304x1728
        assertEquals(2304 to 1728, LogTonemapBuilder.pickBestVideoSize(frontCamSizes, 4096, 3072))
        // Cinema Scope 2.39:1 picks 2304x968
        assertEquals(2304 to 968, LogTonemapBuilder.pickBestVideoSize(frontCamSizes, 3968, 1664))
        // Wide 2.22:1 picks 2304x1040
        assertEquals(2304 to 1040, LogTonemapBuilder.pickBestVideoSize(frontCamSizes, 3968, 1788))
        // Square 1:1 picks 1728x1728
        assertEquals(1728 to 1728, LogTonemapBuilder.pickBestVideoSize(frontCamSizes, 3072, 3072))

        // Hardware encoder cap: rejects 4096x3072 -> gracefully selects largest supported 4:3 (3840x2880)
        val rearSizes = listOf(4096 to 3072, 3840 to 2880, 3840 to 2160, 2560 to 1920)
        assertEquals(
            3840 to 2880,
            LogTonemapBuilder.pickBestVideoSize(
                available = rearSizes,
                targetWidth = 4096,
                targetHeight = 3072,
                isSupportedByEncoder = { w, _ -> w <= 3840 },
            ),
        )
    }

    @Test
    fun computePreviewFitAspectReturnsUnstretchedPortraitAndLandscapeRatios() {
        assertEquals(0.75f, LogTonemapBuilder.computePreviewFitAspect(4096, 3072, portraitHold = true), 1e-4f)
        assertEquals(4f / 3f, LogTonemapBuilder.computePreviewFitAspect(4096, 3072, portraitHold = false), 1e-4f)
        assertEquals(9f / 16f, LogTonemapBuilder.computePreviewFitAspect(3840, 2160, portraitHold = true), 1e-4f)
        assertEquals(1f, LogTonemapBuilder.computePreviewFitAspect(3072, 3072, portraitHold = true), 1e-4f)
        assertEquals(1664f / 3968f, LogTonemapBuilder.computePreviewFitAspect(3968, 1664, portraitHold = true), 1e-4f)
    }

    @Test
    fun logC3CurveMatchesArriEi800ReferencePointsAndIsContinuousAtCut() {
        val cut = LogC3ColorSpace.LOGC3_CUT
        assertEquals(0.092809f, LogC3ColorSpace.encodeLogC3(0f), 1e-5f)
        assertEquals(0.391f, LogC3ColorSpace.encodeLogC3(0.18f), 2e-3f)
        assertEquals(0.571f, LogC3ColorSpace.encodeLogC3(1.0f), 2e-3f)

        // C0 continuity across piecewise threshold
        val belowCut = LogC3ColorSpace.encodeLogC3(cut - 1e-6f)
        val atCut = LogC3ColorSpace.encodeLogC3(cut)
        val aboveCut = LogC3ColorSpace.encodeLogC3(cut + 1e-6f)
        assertEquals(belowCut, atCut, 1e-4f)
        assertEquals(atCut, aboveCut, 1e-4f)

        // Monotonicity across dark-to-highlight range
        val samples = listOf(0f, 0.005f, cut, 0.05f, 0.18f, 0.5f, 1.0f, 2.0f)
        for (i in 1 until samples.size) {
            val prev = LogC3ColorSpace.encodeLogC3(samples[i - 1])
            val curr = LogC3ColorSpace.encodeLogC3(samples[i])
            assertTrue("LogC3 must strictly increase at x=${samples[i]} ($curr <= $prev)", curr > prev)
        }
    }

    @Test
    fun inverseHlgOetfAndWhiteScaleAlignDiffuseWhiteAndHighlights() {
        assertEquals(0f, LogC3ColorSpace.inverseHlgOetf(0f), 1e-6f)
        assertEquals(1f / 12f, LogC3ColorSpace.inverseHlgOetf(0.5f), 1e-5f)
        assertEquals(1f, LogC3ColorSpace.inverseHlgOetf(1f), 1e-4f)

        // BT.2408 HLG diffuse white E'=0.75 scaled to scene-linear 1.0
        val diffuseWhiteLinear = LogC3ColorSpace.inverseHlgOetf(0.75f) * LogC3ColorSpace.HLG_WHITE_TO_LINEAR_SCALE
        assertEquals(1.0f, diffuseWhiteLinear, 5e-3f)
        assertEquals(0.571f, LogC3ColorSpace.encodeLogC3(diffuseWhiteLinear), 3e-3f)

        // Peak highlight headroom above diffuse white
        val peakLinear = LogC3ColorSpace.inverseHlgOetf(1.0f) * LogC3ColorSpace.HLG_WHITE_TO_LINEAR_SCALE
        assertEquals(0.712f, LogC3ColorSpace.encodeLogC3(peakLinear), 5e-3f)
    }

    @Test
    fun awg3MatricesPreserveD65WhitePoint() {
        val bt2020White = LogC3ColorSpace.applyMatrixRowMajor(
            LogC3ColorSpace.BT2020_TO_AWG3_ROW_MAJOR, 1f, 1f, 1f,
        )
        assertEquals(1f, bt2020White[0], 1e-3f)
        assertEquals(1f, bt2020White[1], 1e-3f)
        assertEquals(1f, bt2020White[2], 1e-3f)

        val bt709White = LogC3ColorSpace.applyMatrixRowMajor(
            LogC3ColorSpace.BT709_TO_AWG3_ROW_MAJOR, 1f, 1f, 1f,
        )
        assertEquals(1f, bt709White[0], 1e-3f)
        assertEquals(1f, bt709White[1], 1e-3f)
        assertEquals(1f, bt709White[2], 1e-3f)
    }

    @Test
    fun videoColorProfileEnumsAndDefaultSettings() {
        assertEquals(
            listOf(
                VideoColorProfile.HLG10,
                VideoColorProfile.REC709,
                VideoColorProfile.FLAT_LOG,
                VideoColorProfile.LOGC3_AWG3,
            ),
            VideoColorProfile.entries,
        )
        assertEquals(VideoColorProfile.HLG10, SensorSettings().videoColorProfile)
    }
}
