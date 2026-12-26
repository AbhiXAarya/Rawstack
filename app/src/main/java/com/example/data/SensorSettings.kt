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
}

enum class ToneMapperMode(val id: Int, val label: String, val shortLabel: String, val description: String) {
    AGX(0, "AgX", "AgX", "Troy Sobotka log-domain sigmoid with natural highlight desaturation"),
    AGX_PUNCHY(1, "AgX Punchy", "AgX+", "AgX with deeper toe contrast and vivid midtone separation"),
    ACES_FILMIC(2, "ACES", "ACES", "Stephen Hill AP1 RRT+ODT cinema curve for wide dynamic range"),
    DCP_CURVE(3, "DCP Curve", "DCP", "Applies loaded Adobe .dcp ColorMatrix & ProfileToneCurve"),
    LINEAR(4, "Linear", "LIN", "Direct linear-to-sRGB OETF with minimal roll-off"),
    ;

    companion object {
        val CAMERA_PRIMARY = listOf(AGX, ACES_FILMIC)
    }
}

enum class WhiteLevelPreset(val label: String, val bitDepth: Int, val value: Int) {
    BIT_10("10-bit", 10, 1023),
    BIT_12("12-bit", 12, 4095),
    BIT_14("14-bit", 14, 16383),
}

object FrameCountOptions {
    val ALL = listOf(3, 5, 8, 12)
}

object EvStepOptions {
    val ALL = listOf(0.5f, 1.0f, 1.5f, 2.0f, 2.5f)
}

data class SensorSettings(
    val captureMode: CaptureMode = CaptureMode.PHOTO,
    val frameCount: Int = 5,
    val evBracketStep: Float = 1.5f,
    val customVendorTagEnabled: Boolean = false,
    val customVendorTagName: String = "org.codeaurora.qcamera3.sensor_mode.sensor_mode",
    val customVendorTagType: VendorTagType = VendorTagType.INT,
    val customVendorTagValue: String = "1",
    val blackLevelMode: OverrideMode = OverrideMode.AUTO,
    val blackLevelR: Int = 256,
    val blackLevelGr: Int = 256,
    val blackLevelGb: Int = 256,
    val blackLevelB: Int = 256,
    val whiteLevelMode: OverrideMode = OverrideMode.MANUAL,
    val whiteLevel: Int = 4095,
    val deghostThreshold: Float = 0.085f,
    val toneMapper: ToneMapperMode = ToneMapperMode.AGX,
    val defaultExportMode: ExportMode = ExportMode.LOSSLESS_LJ92_12BIT,
    val gpuPreviewEnabled: Boolean = true,
    val temporalDenoiseEnabled: Boolean = true,
    val temporalDenoiseStrength: Float = 0.60f,
    val chromaDenoiseEnabled: Boolean = true,
    val chromaDenoiseStrength: Float = 0.55f,
    val luminanceDenoiseEnabled: Boolean = false,
    val luminanceDenoiseStrength: Float = 0.35f,
    val lutStrength: Float = 1.0f,
    val activeDcpPath: String = "",
    val activeDcpName: String = "",
    val activeCubeLutPath: String = "",
    val activeCubeLutName: String = "",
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
