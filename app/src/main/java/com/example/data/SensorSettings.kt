package com.example.data

enum class VendorTagType(val label: String) {
    INT("INT"),
    BYTE("BYTE"),
    LONG("LONG"),
    FLOAT("FLOAT"),
}

enum class OverrideMode {
    AUTO,
    MANUAL,
}

enum class ExportMode(val label: String, val compressionTag: Int) {
    UNCOMPRESSED_12BIT("Uncompressed 12-Bit DNG", 1),
    LOSSLESS_LJ92_12BIT("Lossless LJ92 12-Bit DNG", 7),
}

enum class CaptureMode(val label: String) {
    BURST("Burst"),
    PHOTO("Photo"),
    PORTRAIT("Portrait"),
    VIDEO("Video"),
}

enum class VideoAspectCategory(val label: String) {
    STANDARD("Standard 16:9"),
    OPEN_GATE("Open Gate & Sensor"),
    CINEMA("Cinema & Wide"),
}

enum class VideoResolution(
    val label: String,
    val ratioLabel: String,
    val width: Int,
    val height: Int,
    val category: VideoAspectCategory,
) {
    RES_1080P("1080p", "16:9", 1920, 1080, VideoAspectCategory.STANDARD),
    RES_2K_16_9("2K", "16:9", 2560, 1440, VideoAspectCategory.STANDARD),
    RES_4K("4K", "16:9", 3840, 2160, VideoAspectCategory.STANDARD),
    RES_4K_WIDE("4K+", "16:9", 4096, 2304, VideoAspectCategory.STANDARD),
    RES_OPEN_GATE_4_3("OG 4:3", "4:3", 4096, 3072, VideoAspectCategory.OPEN_GATE),
    RES_4K_4_3("4K 4:3", "4:3", 3840, 2880, VideoAspectCategory.OPEN_GATE),
    RES_VISTAVISION("4K 3:2", "1.56:1", 4096, 2628, VideoAspectCategory.OPEN_GATE),
    RES_SQUARE_1_1("1:1", "1:1", 3072, 3072, VideoAspectCategory.OPEN_GATE),
    RES_UNIVISIUM_2_1("2:1", "2:1", 2560, 1280, VideoAspectCategory.CINEMA),
    RES_WIDE_222("2.22:1", "2.22:1", 3968, 1788, VideoAspectCategory.CINEMA),
    RES_20_9("20:9", "20:9", 3840, 1728, VideoAspectCategory.CINEMA),
    RES_SCOPE_239("2.39:1", "2.39:1", 3968, 1664, VideoAspectCategory.CINEMA),
    ;

    val aspectRatio: Float
        get() = width.toFloat() / height.toFloat()
}

enum class VideoFps(val label: String, val fps: Int) {
    FPS_24("24", 24),
    FPS_30("30", 30),
}

enum class VideoBitrate(val label: String, val bps: Int) {
    MBPS_50("50M", 50_000_000),
    MBPS_80("80M", 80_000_000),
    MBPS_100("100M", 100_000_000),
    MBPS_120("120M", 120_000_000),
}

enum class VideoColorProfile(val label: String, val badge: String) {
    HLG10("HLG10", "10-BIT HLG10 · BT.2020"),
    REC709("Rec.709", "REC.709 · SDR"),
    FLAT_LOG("LOG", "FLAT LOG · BT.709"),
    LOGC3_AWG3("LogC3", "LOGC3 · AWG3 10-BIT"),
}

enum class BokehStyle(val id: Int, val label: String) {
    CIRCLE(0, "Circle"),
    BIOTAR(1, "Biotar"),
    ANAMORPHIC(2, "Anamorphic"),
    HEXAGON(3, "Hexagon"),
    ;

    companion object {
        fun fromId(id: Int): BokehStyle = entries.firstOrNull { it.id == id } ?: CIRCLE
    }
}

enum class BurstExportFormat(val label: String) {
    JPEG("JPEG"),
    DNG("DNG"),
    BOTH("Both"),
}

enum class GridOverlayMode(val label: String) {
    NONE("Off"),
    THIRDS("3×3"),
    GOLDEN("Golden"),
}

data class CameraPreset(
    val name: String,
    val photoExportFormat: BurstExportFormat,
    val aspectRatio: AspectRatioOption,
    val toneMapper: ToneMapperMode,
    val autoExposureEnabled: Boolean,
    val manualIso: Int,
    val manualShutterNs: Long,
    val evBias: Float,
    val autoWhiteBalanceEnabled: Boolean,
    val whiteBalanceKelvin: Int,
    val whiteBalanceTint: Float,
    val activeCubeLutPath: String,
    val activeCubeLutName: String,
    val lutStrength: Float,
    val lookContrast: Float = 0f,
    val lookSaturation: Float = 0f,
    val focusPeakingEnabled: Boolean,
    val gridOverlayMode: GridOverlayMode,
) {
    fun encode(): String = listOf(
        "name=${name.replace("|", " ")}",
        "fmt=${photoExportFormat.name}",
        "ar=${aspectRatio.name}",
        "tm=${toneMapper.name}",
        "ae=$autoExposureEnabled",
        "iso=$manualIso",
        "sh=$manualShutterNs",
        "ev=$evBias",
        "awb=$autoWhiteBalanceEnabled",
        "k=$whiteBalanceKelvin",
        "t=$whiteBalanceTint",
        "lp=${activeCubeLutPath.replace("|", "")}",
        "ln=${activeCubeLutName.replace("|", " ")}",
        "ls=$lutStrength",
        "lc=$lookContrast",
        "lsa=$lookSaturation",
        "fp=$focusPeakingEnabled",
        "gr=${gridOverlayMode.name}",
    ).joinToString("|")

    companion object {
        fun fromSettings(name: String, s: SensorSettings) = CameraPreset(
            name = name,
            photoExportFormat = s.photoExportFormat,
            aspectRatio = s.aspectRatio,
            toneMapper = s.toneMapper,
            autoExposureEnabled = s.autoExposureEnabled,
            manualIso = s.manualIso,
            manualShutterNs = s.manualShutterNs,
            evBias = s.evBias,
            autoWhiteBalanceEnabled = s.autoWhiteBalanceEnabled,
            whiteBalanceKelvin = s.whiteBalanceKelvin,
            whiteBalanceTint = s.whiteBalanceTint,
            activeCubeLutPath = s.activeCubeLutPath,
            activeCubeLutName = s.activeCubeLutName,
            lutStrength = s.lutStrength,
            lookContrast = s.lookContrast,
            lookSaturation = s.lookSaturation,
            focusPeakingEnabled = s.focusPeakingEnabled,
            gridOverlayMode = s.gridOverlayMode,
        )

        fun decode(raw: String): CameraPreset? {
            if (raw.isBlank()) return null
            return runCatching {
                val map = raw.split("|").mapNotNull { entry ->
                    val idx = entry.indexOf('=')
                    if (idx > 0) entry.substring(0, idx) to entry.substring(idx + 1) else null
                }.toMap()
                CameraPreset(
                    name = map["name"] ?: "Preset",
                    photoExportFormat = runCatching { BurstExportFormat.valueOf(map["fmt"] ?: "DNG") }.getOrDefault(BurstExportFormat.DNG),
                    aspectRatio = runCatching { AspectRatioOption.valueOf(map["ar"] ?: "RATIO_4_3") }.getOrDefault(AspectRatioOption.RATIO_4_3),
                    toneMapper = runCatching { ToneMapperMode.valueOf(map["tm"] ?: "AGX") }.getOrDefault(ToneMapperMode.AGX),
                    autoExposureEnabled = map["ae"]?.toBooleanStrictOrNull() ?: true,
                    manualIso = (map["iso"]?.toIntOrNull() ?: 100).coerceIn(50, 3200),
                    manualShutterNs = (map["sh"]?.toLongOrNull() ?: 10_000_000L).coerceIn(100_000L, 4_000_000_000L),
                    evBias = (map["ev"]?.toFloatOrNull() ?: 0f).coerceIn(-3f, 3f),
                    autoWhiteBalanceEnabled = map["awb"]?.toBooleanStrictOrNull() ?: true,
                    whiteBalanceKelvin = (map["k"]?.toIntOrNull() ?: 5500).coerceIn(2500, 9000),
                    whiteBalanceTint = (map["t"]?.toFloatOrNull() ?: 0f).coerceIn(-50f, 50f),
                    activeCubeLutPath = map["lp"] ?: "",
                    activeCubeLutName = map["ln"] ?: "",
                    lutStrength = (map["ls"]?.toFloatOrNull() ?: 1f).coerceIn(0f, 1f),
                    lookContrast = (map["lc"]?.toFloatOrNull() ?: 0f).coerceIn(-1f, 1f),
                    lookSaturation = (map["lsa"]?.toFloatOrNull() ?: 0f).coerceIn(-1f, 1f),
                    focusPeakingEnabled = map["fp"]?.toBooleanStrictOrNull() ?: false,
                    gridOverlayMode = runCatching { GridOverlayMode.valueOf(map["gr"] ?: "NONE") }.getOrDefault(GridOverlayMode.NONE),
                )
            }.getOrNull()
        }
    }
}

enum class AspectRatioOption(val label: String, val ratioW: Float, val ratioH: Float) {
    RATIO_4_3("4:3", 4f, 3f),
    RATIO_16_9("16:9", 16f, 9f),
    RATIO_3_2("3:2", 3f, 2f),
    RATIO_1_1("1:1", 1f, 1f),
    ;

    /**
     * Computes an even-pixel-aligned sensor crop rectangle so Bayer CFA parity
     * (`RGGB` / `GRBG` / `GBRG` / `BGGR`) is strictly preserved with zero pixel binning.
     */
    fun computeEvenSensorCrop(srcW: Int, srcH: Int): SensorCropRect {
        val targetAspect = ratioW / ratioH
        val srcAspect = srcW.toFloat() / srcH.coerceAtLeast(1).toFloat()
        val rawW: Int
        val rawH: Int
        if (srcAspect > targetAspect) {
            rawH = srcH
            rawW = (srcH * targetAspect).toInt()
        } else {
            rawW = srcW
            rawH = (srcW / targetAspect).toInt()
        }
        val cropW = (rawW / 2) * 2
        val cropH = (rawH / 2) * 2
        val left = (((srcW - cropW) / 2) / 2) * 2
        val top = (((srcH - cropH) / 2) / 2) * 2
        return SensorCropRect(left = left, top = top, width = cropW, height = cropH)
    }
}

data class SensorCropRect(
    val left: Int,
    val top: Int,
    val width: Int,
    val height: Int,
)

enum class ToneMapperMode(val id: Int, val label: String, val shortLabel: String, val description: String) {
    AGX(0, "AgX", "AgX", "Log-domain sigmoid with silky highlight rolloff & subtractive color"),
    AGX_PUNCHY(1, "AgX Punchy", "AgX+", "AgX with deeper toe contrast and vivid midtone separation"),
    ACES_FILMIC(2, "ACES", "ACES", "Gamut-safe AP1 RRT+ODT cinema curve for wide dynamic range"),
    DCP_CURVE(3, "DCP Curve", "DCP", "Applies loaded Adobe .dcp ColorMatrix & ProfileToneCurve"),
    LINEAR(4, "Neutral", "NEU", "Direct Rec.709 OETF without tone curve or color look"),
    CINEMA(5, "Cinema", "CINE", "ARRI/Fuji-inspired soft shoulder, path-to-white & subtractive dye color"),
    NATURAL(6, "Natural", "NAT", "Hasselblad-inspired Natural Colour Solution: true-to-life color, smooth rolloff & neutral skin"),
    VIBRANT(7, "Vibrant", "VIB", "Fujifilm-inspired rich emerald foliage, luminous skin, cobalt skies & velvety rolloff"),
    ;

    companion object {
        val CAMERA_PRIMARY = listOf(NATURAL, VIBRANT, CINEMA, AGX, ACES_FILMIC, LINEAR)
    }
}

/**
 * Lightweight mathematical film-stock response models inspired by Spektrafilm
 * negative/print emulsion behavior (zero `.cube` LUT files).
 * Applied strictly after `RAW → Rec.709 → (AgX | ACES | Neutral)`.
 */
enum class SpektraFilmLook(
    val id: Int,
    val label: String,
    val shortLabel: String,
    val swatchStartHex: Long,
    val swatchEndHex: Long,
    val toeLift: Float,
    val shoulderRolloff: Float,
    val contrast: Float,
    val saturation: Float,
    val shadowR: Float,
    val shadowG: Float,
    val shadowB: Float,
    val highR: Float,
    val highG: Float,
    val highB: Float,
    val mono: Boolean = false,
) {
    NONE(
        id = 0, label = "None", shortLabel = "Off",
        swatchStartHex = 0xFF2B2B30, swatchEndHex = 0xFF1A1A1F,
        toeLift = 0f, shoulderRolloff = 0f, contrast = 0f, saturation = 1f,
        shadowR = 0f, shadowG = 0f, shadowB = 0f,
        highR = 0f, highG = 0f, highB = 0f,
    ),
    VISION3_500T(
        id = 1, label = "Vision3 500T", shortLabel = "500T",
        swatchStartHex = 0xFF1E4C6E, swatchEndHex = 0xFFD98B4E,
        toeLift = 0.025f, shoulderRolloff = 0.16f, contrast = 0.24f, saturation = 0.96f,
        shadowR = -0.025f, shadowG = 0.008f, shadowB = 0.042f,
        highR = 0.032f, highG = 0.012f, highB = -0.024f,
    ),
    VISION3_250D(
        id = 2, label = "Vision3 250D", shortLabel = "250D",
        swatchStartHex = 0xFF2D5E57, swatchEndHex = 0xFFE5B36A,
        toeLift = 0.018f, shoulderRolloff = 0.14f, contrast = 0.20f, saturation = 1.04f,
        shadowR = -0.010f, shadowG = 0.012f, shadowB = 0.014f,
        highR = 0.028f, highG = 0.016f, highB = -0.018f,
    ),
    PORTRA_400(
        id = 3, label = "Portra 400", shortLabel = "Portra",
        swatchStartHex = 0xFF8E7B70, swatchEndHex = 0xFFF0C4A2,
        toeLift = 0.032f, shoulderRolloff = 0.20f, contrast = 0.10f, saturation = 0.90f,
        shadowR = 0.012f, shadowG = 0.008f, shadowB = 0.018f,
        highR = 0.036f, highG = 0.018f, highB = -0.016f,
    ),
    EKTAR_100(
        id = 4, label = "Ektar 100", shortLabel = "Ektar",
        swatchStartHex = 0xFF1F3E7A, swatchEndHex = 0xFFD94A38,
        toeLift = 0.005f, shoulderRolloff = 0.10f, contrast = 0.34f, saturation = 1.24f,
        shadowR = -0.012f, shadowG = -0.004f, shadowB = 0.024f,
        highR = 0.024f, highG = 0.004f, highB = -0.016f,
    ),
    PROVIA_100F(
        id = 5, label = "Provia 100F", shortLabel = "Provia",
        swatchStartHex = 0xFF28558F, swatchEndHex = 0xFF88C8E8,
        toeLift = 0.000f, shoulderRolloff = 0.08f, contrast = 0.30f, saturation = 1.12f,
        shadowR = -0.018f, shadowG = -0.002f, shadowB = 0.028f,
        highR = -0.004f, highG = 0.006f, highB = 0.018f,
    ),
    CINESTILL_800T(
        id = 6, label = "CineStill 800T", shortLabel = "800T",
        swatchStartHex = 0xFF0E4A66, swatchEndHex = 0xFFFF6842,
        toeLift = 0.022f, shoulderRolloff = 0.15f, contrast = 0.28f, saturation = 1.06f,
        shadowR = -0.036f, shadowG = 0.014f, shadowB = 0.052f,
        highR = 0.048f, highG = 0.010f, highB = -0.028f,
    ),
    HP5_BW(
        id = 7, label = "HP5 Plus", shortLabel = "HP5",
        swatchStartHex = 0xFF1E1E20, swatchEndHex = 0xFFD2D2D4,
        toeLift = 0.024f, shoulderRolloff = 0.16f, contrast = 0.26f, saturation = 0.0f,
        shadowR = 0f, shadowG = 0f, shadowB = 0f,
        highR = 0f, highG = 0f, highB = 0f,
        mono = true,
    ),
    ;

    companion object {
        fun fromId(id: Int): SpektraFilmLook = entries.firstOrNull { it.id == id } ?: NONE
    }
}

enum class WhiteLevelPreset(val label: String, val bitDepth: Int, val value: Int) {
    BIT_10("10-bit", 10, 1023),
    BIT_12("12-bit", 12, 4095),
    BIT_14("14-bit", 14, 16383),
}

object FrameCountOptions {
    val ALL = listOf(3, 5, 7, 9, 12, 16, 20, 24, 30)
}

object EvStepOptions {
    val ALL = listOf(0.3f, 0.5f, 1.0f, 1.5f, 2.0f, 2.5f, 3.0f)
}

object ShutterPresets {
    // Common shutter speeds in nanoseconds
    val ALL = listOf(
        250_000L to "1/4000",
        500_000L to "1/2000",
        1_000_000L to "1/1000",
        2_000_000L to "1/500",
        4_000_000L to "1/250",
        8_000_000L to "1/125",
        16_666_667L to "1/60",
        33_333_333L to "1/30",
        66_666_667L to "1/15",
        125_000_000L to "1/8",
        250_000_000L to "1/4",
        500_000_000L to "1/2",
        1_000_000_000L to "1s",
    )

    fun format(ns: Long): String {
        if (ns <= 0L) return "1/100s"
        val sec = ns / 1_000_000_000.0
        return if (sec >= 0.45) "${"%.1f".format(sec)}s"
        else "1/${(1.0 / sec).toInt().coerceAtLeast(1)}s"
    }

    fun formatCompact(ns: Long): String {
        if (ns <= 0L) return "1/100"
        val sec = ns / 1_000_000_000.0
        return if (sec >= 0.45) "${"%.1f".format(sec)}s"
        else "1/${(1.0 / sec).toInt().coerceAtLeast(1)}"
    }

    /**
     * Steps shutter speed denominator by [delta] (default ±5, e.g. 1/100 ↔ 1/105 ↔ 1/110).
     * Snaps cleanly to the nearest multiple of 5 when coming from an arbitrary AE value.
     */
    fun stepDenomBy5(currentNs: Long, delta: Int): Long {
        val safeNs = currentNs.coerceIn(250_000L, 4_000_000_000L)
        val rawDenom = (1_000_000_000.0 / safeNs.toDouble()).toInt().coerceIn(5, 4000)
        val snapped = ((rawDenom + 2) / 5) * 5
        val nextDenom = (snapped + delta).coerceIn(5, 4000)
        return (1_000_000_000L / nextDenom.toLong()).coerceIn(250_000L, 200_000_000L)
    }
}

object IsoPresets {
    val ALL = listOf(50, 100, 150, 200, 250, 300, 400, 500, 600, 800, 1000, 1200, 1600, 2400, 3200)

    /**
     * Steps ISO by [delta] (default ±50, e.g. 100 ↔ 150 ↔ 200).
     * Snaps cleanly to the nearest multiple of 50 when coming from an arbitrary AE value.
     */
    fun stepBy50(currentIso: Int, delta: Int): Int {
        val snapped = ((currentIso.coerceIn(50, 3200) + 25) / 50) * 50
        return (snapped + delta).coerceIn(50, 3200)
    }
}

data class SensorSettings(
    val captureMode: CaptureMode = CaptureMode.PHOTO,
    val frameCount: Int = 5,
    val evBracketStep: Float = 1.0f,
    val burstExportFormat: BurstExportFormat = BurstExportFormat.BOTH,
    val aspectRatio: AspectRatioOption = AspectRatioOption.RATIO_4_3,
    val customVendorTagEnabled: Boolean = false,
    val customVendorTagName: String = "org.codeaurora.qcamera3.sensor_mode.sensor_mode",
    val customVendorTagType: VendorTagType = VendorTagType.INT,
    val customVendorTagValue: String = "1",
    val blackLevelMode: OverrideMode = OverrideMode.AUTO,
    val blackLevelR: Int = 64,
    val blackLevelGr: Int = 64,
    val blackLevelGb: Int = 64,
    val blackLevelB: Int = 64,
    // AUTO by default so real 10-bit/12-bit/14-bit sensors never suffer wrong WhiteLevel pink cast!
    val whiteLevelMode: OverrideMode = OverrideMode.AUTO,
    val whiteLevel: Int = 4095,
    val deghostThreshold: Float = 0.085f,
    val toneMapper: ToneMapperMode = ToneMapperMode.AGX,
    val defaultExportMode: ExportMode = ExportMode.LOSSLESS_LJ92_12BIT,
    // Native Android preview by default; tapping GPU switches to real RAW -> Rec.709 preview!
    val gpuPreviewEnabled: Boolean = false,
    val autoExposureEnabled: Boolean = true,
    val manualIso: Int = 100,
    val manualShutterNs: Long = 10_000_000L,
    val autoWhiteBalanceEnabled: Boolean = true,
    val whiteBalanceKelvin: Int = 5500,
    val whiteBalanceTint: Float = 0f,
    val temporalDenoiseEnabled: Boolean = true,
    val temporalDenoiseStrength: Float = 0.60f,
    val chromaDenoiseEnabled: Boolean = true,
    val chromaDenoiseStrength: Float = 0.78f,
    val luminanceDenoiseEnabled: Boolean = false,
    val luminanceDenoiseStrength: Float = 0.35f,
    val lutStrength: Float = 1.0f,
    val lookContrast: Float = 0f,     // -1.0 (soft/flat) .. +1.0 (punchy)
    val lookSaturation: Float = 0f,   // -1.0 (B&W) .. +1.0 (vivid)
    val activeDcpPath: String = "",
    val activeDcpName: String = "",
    val activeCubeLutPath: String = "",
    val activeCubeLutName: String = "",
    // Photo Mode Pro Upgrades
    val photoExportFormat: BurstExportFormat = BurstExportFormat.DNG,
    val evBias: Float = 0f,
    val autoFocusEnabled: Boolean = true,
    val manualFocusNormalized: Float = 0.5f,
    val focusPeakingEnabled: Boolean = false,
    val zebraClippingEnabled: Boolean = false,
    val histogramEnabled: Boolean = false,
    val gridOverlayMode: GridOverlayMode = GridOverlayMode.NONE,
    val horizonLevelEnabled: Boolean = false,
    val selfTimerSeconds: Int = 0,
    val deadPixelCorrectionEnabled: Boolean = true,
    val lensShadingCorrectionEnabled: Boolean = true,
    val presetC1Raw: String = "",
    val presetC2Raw: String = "",
    // Portrait Mode state
    val portraitApertureFStop: Float = 2.8f,
    val portraitBokehStyle: BokehStyle = BokehStyle.CIRCLE,
    val portraitFocusX: Float = 0.5f,
    val portraitFocusY: Float = 0.45f,
    // Optional Night AI RAW Denoiser (user-imported RawNIND model_bayer.onnx)
    val nightModeEnabled: Boolean = false,
    val nightModelName: String = "",
    val nightModelSizeBytes: Long = 0L,
    // Lightweight Spektra film emulation (Photo mode — JPEG + live GPU preview; DNG stays untouched)
    val spektraEnabled: Boolean = false,
    val spektraFilmLook: SpektraFilmLook = SpektraFilmLook.NONE,
    val spektraLookStrength: Float = 0.85f,    // 0.0 .. 1.0
    val spektraGrainIntensity: Float = 0f,     // 0.0 .. 1.0
    val spektraGrainSaturation: Float = 0.25f, // 0.0 (mono silver) .. 1.0 (dye-cloud chroma)
    val spektraGrainSize: Float = 1.0f,        // 0.5 (fine) .. 2.5 (coarse)
    val spektraHalationIntensity: Float = 0f,  // 0.0 .. 1.0
    val spektraHalationScale: Float = 1.2f,    // 0.5 .. 2.5 scatter radius multiplier
    val spektraGlimmerglass: Float = 0f,       // 0.0 .. 1.0 specular pearlescent bloom
    val spektraMist: Float = 0f,               // 0.0 .. 1.0 atmospheric highlight veil + lift
    // Hardware 10-bit Camera2 Video Mode settings
    val videoResolution: VideoResolution = VideoResolution.RES_4K,
    val videoFps: VideoFps = VideoFps.FPS_30,
    val videoBitrate: VideoBitrate = VideoBitrate.MBPS_80,
    val videoLogMode: Boolean = false,
    val videoColorProfile: VideoColorProfile = VideoColorProfile.HLG10,
) {
    val manualBlackLevels: FloatArray
        get() = floatArrayOf(
            blackLevelR.toFloat(),
            blackLevelGr.toFloat(),
            blackLevelGb.toFloat(),
            blackLevelB.toFloat(),
        )

    val effectiveBitDepth: Int
        get() = when {
            whiteLevel <= 1023 -> 10
            whiteLevel <= 4095 -> 12
            whiteLevel <= 16383 -> 14
            else -> 16
        }
}
