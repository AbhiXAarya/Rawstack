package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.map
import java.io.IOException

private val Context.sensorSettingsDataStore: DataStore<Preferences> by preferencesDataStore(
    name = "rawstack_sensor_settings",
)

class SensorSettingsRepository(private val context: Context) {

    private object Keys {
        val FRAME_COUNT = intPreferencesKey("frame_count")
        val EV_STEP = floatPreferencesKey("ev_bracket_step")
        val VENDOR_ENABLED = booleanPreferencesKey("custom_vendor_tag_enabled")
        val VENDOR_NAME = stringPreferencesKey("custom_vendor_tag_name")
        val VENDOR_TYPE = stringPreferencesKey("custom_vendor_tag_type")
        val VENDOR_VALUE = stringPreferencesKey("custom_vendor_tag_value")
        val BLACK_MODE = stringPreferencesKey("black_level_mode")
        val BLACK_R = intPreferencesKey("black_level_r")
        val BLACK_GR = intPreferencesKey("black_level_gr")
        val BLACK_GB = intPreferencesKey("black_level_gb")
        val BLACK_B = intPreferencesKey("black_level_b")
        val WHITE_MODE = stringPreferencesKey("white_level_mode")
        val WHITE_LEVEL = intPreferencesKey("white_level")
        val DEGHOST_THRESHOLD = floatPreferencesKey("deghost_threshold")
        val TONE_MAPPER = stringPreferencesKey("tone_mapper")
        val EXPORT_MODE = stringPreferencesKey("default_export_mode")
        val DCP_PATH = stringPreferencesKey("active_dcp_path")
        val DCP_NAME = stringPreferencesKey("active_dcp_name")
        val CUBE_PATH = stringPreferencesKey("active_cube_lut_path")
        val CUBE_NAME = stringPreferencesKey("active_cube_lut_name")
        val CAPTURE_MODE = stringPreferencesKey("capture_mode")
        val GPU_PREVIEW = booleanPreferencesKey("gpu_preview_enabled")
        val TEMPORAL_NR_ON = booleanPreferencesKey("temporal_denoise_enabled")
        val TEMPORAL_NR_AMT = floatPreferencesKey("temporal_denoise_strength")
        val CHROMA_NR_ON = booleanPreferencesKey("chroma_denoise_enabled")
        val CHROMA_NR_AMT = floatPreferencesKey("chroma_denoise_strength")
        val LUMA_NR_ON = booleanPreferencesKey("luminance_denoise_enabled")
        val LUMA_NR_AMT = floatPreferencesKey("luminance_denoise_strength")
        val LUT_STRENGTH = floatPreferencesKey("lut_strength")
    }

    val settingsFlow: Flow<SensorSettings> = context.sensorSettingsDataStore.data
        .catch { err ->
            if (err is IOException) emit(androidx.datastore.preferences.core.emptyPreferences())
            else throw err
        }
        .map { prefs ->
            SensorSettings(
                frameCount = (prefs[Keys.FRAME_COUNT] ?: 5).let {
                    if (it in FrameCountOptions.ALL) it else 5
                },
                evBracketStep = prefs[Keys.EV_STEP] ?: 1.5f,
                customVendorTagEnabled = prefs[Keys.VENDOR_ENABLED] ?: false,
                customVendorTagName = prefs[Keys.VENDOR_NAME]
                    ?: "org.codeaurora.qcamera3.sensor_mode.sensor_mode",
                customVendorTagType = runCatching {
                    VendorTagType.valueOf(prefs[Keys.VENDOR_TYPE] ?: VendorTagType.INT.name)
                }.getOrDefault(VendorTagType.INT),
                customVendorTagValue = prefs[Keys.VENDOR_VALUE] ?: "1",
                blackLevelMode = runCatching {
                    OverrideMode.valueOf(prefs[Keys.BLACK_MODE] ?: OverrideMode.AUTO.name)
                }.getOrDefault(OverrideMode.AUTO),
                blackLevelR = prefs[Keys.BLACK_R] ?: 256,
                blackLevelGr = prefs[Keys.BLACK_GR] ?: 256,
                blackLevelGb = prefs[Keys.BLACK_GB] ?: 256,
                blackLevelB = prefs[Keys.BLACK_B] ?: 256,
                whiteLevelMode = runCatching {
                    OverrideMode.valueOf(prefs[Keys.WHITE_MODE] ?: OverrideMode.MANUAL.name)
                }.getOrDefault(OverrideMode.MANUAL),
                whiteLevel = (prefs[Keys.WHITE_LEVEL] ?: 4095).coerceIn(255, 65535),
                deghostThreshold = (prefs[Keys.DEGHOST_THRESHOLD] ?: 0.085f).coerceIn(0.01f, 0.4f),
                toneMapper = runCatching {
                    ToneMapperMode.valueOf(prefs[Keys.TONE_MAPPER] ?: ToneMapperMode.AGX.name)
                }.getOrDefault(ToneMapperMode.AGX),
                defaultExportMode = runCatching {
                    ExportMode.valueOf(prefs[Keys.EXPORT_MODE] ?: ExportMode.LOSSLESS_LJ92_12BIT.name)
                }.getOrDefault(ExportMode.LOSSLESS_LJ92_12BIT),
                activeDcpPath = prefs[Keys.DCP_PATH] ?: "",
                activeDcpName = prefs[Keys.DCP_NAME] ?: "",
                activeCubeLutPath = prefs[Keys.CUBE_PATH] ?: "",
                activeCubeLutName = prefs[Keys.CUBE_NAME] ?: "",
                captureMode = runCatching {
                    CaptureMode.valueOf(prefs[Keys.CAPTURE_MODE] ?: CaptureMode.PHOTO.name)
                }.getOrDefault(CaptureMode.PHOTO),
                gpuPreviewEnabled = prefs[Keys.GPU_PREVIEW] ?: true,
                temporalDenoiseEnabled = prefs[Keys.TEMPORAL_NR_ON] ?: true,
                temporalDenoiseStrength = (prefs[Keys.TEMPORAL_NR_AMT] ?: 0.60f).coerceIn(0f, 1f),
                chromaDenoiseEnabled = prefs[Keys.CHROMA_NR_ON] ?: true,
                chromaDenoiseStrength = (prefs[Keys.CHROMA_NR_AMT] ?: 0.55f).coerceIn(0f, 1f),
                luminanceDenoiseEnabled = prefs[Keys.LUMA_NR_ON] ?: false,
                luminanceDenoiseStrength = (prefs[Keys.LUMA_NR_AMT] ?: 0.35f).coerceIn(0f, 1f),
                lutStrength = (prefs[Keys.LUT_STRENGTH] ?: 1.0f).coerceIn(0f, 1f),
            )
        }

    suspend fun updateFrameCount(count: Int) = edit { it[Keys.FRAME_COUNT] = count }

    suspend fun updateEvStep(step: Float) = edit { it[Keys.EV_STEP] = step }

    suspend fun updateVendorTag(enabled: Boolean, name: String, type: VendorTagType, value: String) =
        edit { prefs ->
            prefs[Keys.VENDOR_ENABLED] = enabled
            prefs[Keys.VENDOR_NAME] = name.trim()
            prefs[Keys.VENDOR_TYPE] = type.name
            prefs[Keys.VENDOR_VALUE] = value.trim()
        }

    suspend fun updateBlackLevel(mode: OverrideMode, r: Int, gr: Int, gb: Int, b: Int) =
        edit { prefs ->
            prefs[Keys.BLACK_MODE] = mode.name
            prefs[Keys.BLACK_R] = r.coerceIn(0, 16383)
            prefs[Keys.BLACK_GR] = gr.coerceIn(0, 16383)
            prefs[Keys.BLACK_GB] = gb.coerceIn(0, 16383)
            prefs[Keys.BLACK_B] = b.coerceIn(0, 16383)
        }

    suspend fun updateWhiteLevel(mode: OverrideMode, value: Int) = edit { prefs ->
        prefs[Keys.WHITE_MODE] = mode.name
        prefs[Keys.WHITE_LEVEL] = value.coerceIn(255, 65535)
    }

    suspend fun updateDeghostThreshold(threshold: Float) = edit { prefs ->
        prefs[Keys.DEGHOST_THRESHOLD] = threshold.coerceIn(0.01f, 0.4f)
    }

    suspend fun updateToneMapper(mode: ToneMapperMode) = edit { prefs ->
        prefs[Keys.TONE_MAPPER] = mode.name
    }

    suspend fun updateExportMode(mode: ExportMode) = edit { prefs ->
        prefs[Keys.EXPORT_MODE] = mode.name
    }

    suspend fun updateActiveDcp(path: String, name: String) = edit { prefs ->
        prefs[Keys.DCP_PATH] = path
        prefs[Keys.DCP_NAME] = name
    }

    suspend fun updateActiveCubeLut(path: String, name: String) = edit { prefs ->
        prefs[Keys.CUBE_PATH] = path
        prefs[Keys.CUBE_NAME] = name
    }

    suspend fun updateCaptureMode(mode: CaptureMode) = edit { prefs ->
        prefs[Keys.CAPTURE_MODE] = mode.name
    }

    suspend fun updateGpuPreviewEnabled(enabled: Boolean) = edit { prefs ->
        prefs[Keys.GPU_PREVIEW] = enabled
    }

    suspend fun updateNoiseReduction(
        temporalEnabled: Boolean,
        temporalStrength: Float,
        chromaEnabled: Boolean,
        chromaStrength: Float,
        luminanceEnabled: Boolean,
        luminanceStrength: Float,
    ) = edit { prefs ->
        prefs[Keys.TEMPORAL_NR_ON] = temporalEnabled
        prefs[Keys.TEMPORAL_NR_AMT] = temporalStrength.coerceIn(0f, 1f)
        prefs[Keys.CHROMA_NR_ON] = chromaEnabled
        prefs[Keys.CHROMA_NR_AMT] = chromaStrength.coerceIn(0f, 1f)
        prefs[Keys.LUMA_NR_ON] = luminanceEnabled
        prefs[Keys.LUMA_NR_AMT] = luminanceStrength.coerceIn(0f, 1f)
    }

    suspend fun updateLutStrength(strength: Float) = edit { prefs ->
        prefs[Keys.LUT_STRENGTH] = strength.coerceIn(0f, 1f)
    }

    private suspend fun edit(block: (androidx.datastore.preferences.core.MutablePreferences) -> Unit) {
        context.sensorSettingsDataStore.edit(block)
    }
}
