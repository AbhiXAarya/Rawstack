package com.example.data

import android.content.Context
import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.floatPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.longPreferencesKey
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
        val BURST_EXPORT_FORMAT = stringPreferencesKey("burst_export_format")
        val ASPECT_RATIO = stringPreferencesKey("aspect_ratio_crop")
        val AE_ENABLED = booleanPreferencesKey("auto_exposure_enabled")
        val MANUAL_ISO = intPreferencesKey("manual_iso")
        val MANUAL_SHUTTER_NS = longPreferencesKey("manual_shutter_ns")
        val AWB_ENABLED = booleanPreferencesKey("auto_wb_enabled")
        val WB_KELVIN = intPreferencesKey("wb_kelvin")
        val WB_TINT = floatPreferencesKey("wb_tint")
        val PHOTO_EXPORT_FORMAT = stringPreferencesKey("photo_export_format")
        val EV_BIAS = floatPreferencesKey("ev_bias")
        val AF_ENABLED = booleanPreferencesKey("auto_focus_enabled")
        val MANUAL_FOCUS = floatPreferencesKey("manual_focus_norm")
        val FOCUS_PEAKING = booleanPreferencesKey("focus_peaking_enabled")
        val ZEBRA_CLIPPING = booleanPreferencesKey("zebra_clipping_enabled")
        val HISTOGRAM_ON = booleanPreferencesKey("histogram_enabled")
        val GRID_MODE = stringPreferencesKey("grid_overlay_mode")
        val HORIZON_ON = booleanPreferencesKey("horizon_level_enabled")
        val SELF_TIMER = intPreferencesKey("self_timer_seconds")
        val DPC_ON = booleanPreferencesKey("dead_pixel_correction_enabled")
        val LSC_ON = booleanPreferencesKey("lens_shading_correction_enabled")
        val PRESET_C1 = stringPreferencesKey("preset_c1_raw")
        val PRESET_C2 = stringPreferencesKey("preset_c2_raw")
        val LOOK_CONTRAST = floatPreferencesKey("look_contrast")
        val LOOK_SATURATION = floatPreferencesKey("look_saturation")
        val PORTRAIT_APERTURE = floatPreferencesKey("portrait_aperture_fstop")
        val PORTRAIT_BOKEH_STYLE = stringPreferencesKey("portrait_bokeh_style")
        val NIGHT_MODE_ENABLED = booleanPreferencesKey("night_mode_enabled")
        val NIGHT_MODEL_NAME = stringPreferencesKey("night_model_name")
        val NIGHT_MODEL_SIZE = longPreferencesKey("night_model_size_bytes")
        val SPEKTRA_ENABLED = booleanPreferencesKey("spektra_enabled")
        val SPEKTRA_FILM_LOOK = stringPreferencesKey("spektra_film_look")
        val SPEKTRA_LOOK_STRENGTH = floatPreferencesKey("spektra_look_strength")
        val SPEKTRA_GRAIN_INTENSITY = floatPreferencesKey("spektra_grain_intensity")
        val SPEKTRA_GRAIN_SAT = floatPreferencesKey("spektra_grain_saturation")
        val SPEKTRA_GRAIN_SIZE = floatPreferencesKey("spektra_grain_size")
        val SPEKTRA_HALATION_INTENSITY = floatPreferencesKey("spektra_halation_intensity")
        val SPEKTRA_HALATION_SCALE = floatPreferencesKey("spektra_halation_scale")
        val SPEKTRA_GLIMMERGLASS = floatPreferencesKey("spektra_glimmerglass")
        val SPEKTRA_MIST = floatPreferencesKey("spektra_mist")
        val VIDEO_RESOLUTION = stringPreferencesKey("video_resolution")
        val VIDEO_FPS = stringPreferencesKey("video_fps")
        val VIDEO_BITRATE = stringPreferencesKey("video_bitrate")
        val VIDEO_LOG_MODE = booleanPreferencesKey("video_log_mode")
        val VIDEO_COLOR_PROFILE = stringPreferencesKey("video_color_profile")
    }

    val settingsFlow: Flow<SensorSettings> = context.sensorSettingsDataStore.data
        .catch { err ->
            if (err is IOException) emit(androidx.datastore.preferences.core.emptyPreferences())
            else throw err
        }
        .map { prefs ->
            SensorSettings(
                frameCount = (prefs[Keys.FRAME_COUNT] ?: 5).coerceIn(1, 30),
                evBracketStep = (prefs[Keys.EV_STEP] ?: 1.0f).coerceIn(0.3f, 3.0f),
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
                blackLevelR = prefs[Keys.BLACK_R] ?: 64,
                blackLevelGr = prefs[Keys.BLACK_GR] ?: 64,
                blackLevelGb = prefs[Keys.BLACK_GB] ?: 64,
                blackLevelB = prefs[Keys.BLACK_B] ?: 64,
                whiteLevelMode = runCatching {
                    OverrideMode.valueOf(prefs[Keys.WHITE_MODE] ?: OverrideMode.AUTO.name)
                }.getOrDefault(OverrideMode.AUTO),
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
                gpuPreviewEnabled = prefs[Keys.GPU_PREVIEW] ?: false,
                temporalDenoiseEnabled = prefs[Keys.TEMPORAL_NR_ON] ?: true,
                temporalDenoiseStrength = (prefs[Keys.TEMPORAL_NR_AMT] ?: 0.60f).coerceIn(0f, 1f),
                chromaDenoiseEnabled = prefs[Keys.CHROMA_NR_ON] ?: true,
                chromaDenoiseStrength = (prefs[Keys.CHROMA_NR_AMT] ?: 0.55f).coerceIn(0f, 1f),
                luminanceDenoiseEnabled = prefs[Keys.LUMA_NR_ON] ?: false,
                luminanceDenoiseStrength = (prefs[Keys.LUMA_NR_AMT] ?: 0.35f).coerceIn(0f, 1f),
                lutStrength = (prefs[Keys.LUT_STRENGTH] ?: 1.0f).coerceIn(0f, 1f),
                burstExportFormat = runCatching {
                    BurstExportFormat.valueOf(prefs[Keys.BURST_EXPORT_FORMAT] ?: BurstExportFormat.BOTH.name)
                }.getOrDefault(BurstExportFormat.BOTH),
                aspectRatio = runCatching {
                    AspectRatioOption.valueOf(prefs[Keys.ASPECT_RATIO] ?: AspectRatioOption.RATIO_4_3.name)
                }.getOrDefault(AspectRatioOption.RATIO_4_3),
                autoExposureEnabled = prefs[Keys.AE_ENABLED] ?: true,
                manualIso = (prefs[Keys.MANUAL_ISO] ?: 100).coerceIn(50, 3200),
                manualShutterNs = (prefs[Keys.MANUAL_SHUTTER_NS] ?: 10_000_000L).coerceIn(100_000L, 4_000_000_000L),
                autoWhiteBalanceEnabled = prefs[Keys.AWB_ENABLED] ?: true,
                whiteBalanceKelvin = (prefs[Keys.WB_KELVIN] ?: 5500).coerceIn(2500, 9000),
                whiteBalanceTint = (prefs[Keys.WB_TINT] ?: 0f).coerceIn(-50f, 50f),
                photoExportFormat = runCatching {
                    BurstExportFormat.valueOf(prefs[Keys.PHOTO_EXPORT_FORMAT] ?: BurstExportFormat.DNG.name)
                }.getOrDefault(BurstExportFormat.DNG),
                evBias = (prefs[Keys.EV_BIAS] ?: 0f).coerceIn(-3f, 3f),
                autoFocusEnabled = prefs[Keys.AF_ENABLED] ?: true,
                manualFocusNormalized = (prefs[Keys.MANUAL_FOCUS] ?: 0.5f).coerceIn(0f, 1f),
                focusPeakingEnabled = prefs[Keys.FOCUS_PEAKING] ?: false,
                zebraClippingEnabled = prefs[Keys.ZEBRA_CLIPPING] ?: false,
                histogramEnabled = prefs[Keys.HISTOGRAM_ON] ?: false,
                gridOverlayMode = runCatching {
                    GridOverlayMode.valueOf(prefs[Keys.GRID_MODE] ?: GridOverlayMode.NONE.name)
                }.getOrDefault(GridOverlayMode.NONE),
                horizonLevelEnabled = prefs[Keys.HORIZON_ON] ?: false,
                selfTimerSeconds = when (prefs[Keys.SELF_TIMER] ?: 0) {
                    3 -> 3
                    10 -> 10
                    else -> 0
                },
                deadPixelCorrectionEnabled = prefs[Keys.DPC_ON] ?: true,
                lensShadingCorrectionEnabled = prefs[Keys.LSC_ON] ?: true,
                presetC1Raw = prefs[Keys.PRESET_C1] ?: "",
                presetC2Raw = prefs[Keys.PRESET_C2] ?: "",
                lookContrast = (prefs[Keys.LOOK_CONTRAST] ?: 0f).coerceIn(-1f, 1f),
                lookSaturation = (prefs[Keys.LOOK_SATURATION] ?: 0f).coerceIn(-1f, 1f),
                portraitApertureFStop = (prefs[Keys.PORTRAIT_APERTURE] ?: 2.8f).coerceIn(1.4f, 16.0f),
                portraitBokehStyle = runCatching {
                    BokehStyle.valueOf(prefs[Keys.PORTRAIT_BOKEH_STYLE] ?: BokehStyle.CIRCLE.name)
                }.getOrDefault(BokehStyle.CIRCLE),
                nightModeEnabled = prefs[Keys.NIGHT_MODE_ENABLED] ?: false,
                nightModelName = prefs[Keys.NIGHT_MODEL_NAME] ?: "",
                nightModelSizeBytes = prefs[Keys.NIGHT_MODEL_SIZE] ?: 0L,
                spektraFilmLook = runCatching {
                    SpektraFilmLook.valueOf(prefs[Keys.SPEKTRA_FILM_LOOK] ?: SpektraFilmLook.NONE.name)
                }.getOrDefault(SpektraFilmLook.NONE),
                spektraLookStrength = (prefs[Keys.SPEKTRA_LOOK_STRENGTH] ?: 0.85f).coerceIn(0f, 1f),
                spektraGrainIntensity = (prefs[Keys.SPEKTRA_GRAIN_INTENSITY] ?: 0f).coerceIn(0f, 1f),
                spektraGrainSaturation = (prefs[Keys.SPEKTRA_GRAIN_SAT] ?: 0.25f).coerceIn(0f, 1f),
                spektraGrainSize = (prefs[Keys.SPEKTRA_GRAIN_SIZE] ?: 1.0f).coerceIn(0.5f, 2.5f),
                spektraHalationIntensity = (prefs[Keys.SPEKTRA_HALATION_INTENSITY] ?: 0f).coerceIn(0f, 1f),
                spektraHalationScale = (prefs[Keys.SPEKTRA_HALATION_SCALE] ?: 1.2f).coerceIn(0.5f, 2.5f),
                spektraGlimmerglass = (prefs[Keys.SPEKTRA_GLIMMERGLASS] ?: 0f).coerceIn(0f, 1f),
                spektraMist = (prefs[Keys.SPEKTRA_MIST] ?: 0f).coerceIn(0f, 1f),
                spektraEnabled = prefs[Keys.SPEKTRA_ENABLED] ?: run {
                    val savedLook = runCatching {
                        SpektraFilmLook.valueOf(prefs[Keys.SPEKTRA_FILM_LOOK] ?: SpektraFilmLook.NONE.name)
                    }.getOrDefault(SpektraFilmLook.NONE)
                        (savedLook != SpektraFilmLook.NONE && (prefs[Keys.SPEKTRA_LOOK_STRENGTH] ?: 0.85f) > 0.001f) ||
                        (prefs[Keys.SPEKTRA_GRAIN_INTENSITY] ?: 0f) > 0.001f ||
                        (prefs[Keys.SPEKTRA_HALATION_INTENSITY] ?: 0f) > 0.001f ||
                        (prefs[Keys.SPEKTRA_GLIMMERGLASS] ?: 0f) > 0.001f ||
                        (prefs[Keys.SPEKTRA_MIST] ?: 0f) > 0.001f
                },
                videoResolution = runCatching {
                    VideoResolution.valueOf(prefs[Keys.VIDEO_RESOLUTION] ?: VideoResolution.RES_4K.name)
                }.getOrDefault(VideoResolution.RES_4K),
                videoFps = runCatching {
                    VideoFps.valueOf(prefs[Keys.VIDEO_FPS] ?: VideoFps.FPS_30.name)
                }.getOrDefault(VideoFps.FPS_30),
                videoBitrate = runCatching {
                    VideoBitrate.valueOf(prefs[Keys.VIDEO_BITRATE] ?: VideoBitrate.MBPS_80.name)
                }.getOrDefault(VideoBitrate.MBPS_80),
                videoLogMode = prefs[Keys.VIDEO_LOG_MODE] ?: false,
                videoColorProfile = runCatching {
                    val raw = prefs[Keys.VIDEO_COLOR_PROFILE]
                    if (raw != null) {
                        VideoColorProfile.valueOf(raw)
                    } else if (prefs[Keys.VIDEO_LOG_MODE] == true) {
                        VideoColorProfile.FLAT_LOG
                    } else {
                        VideoColorProfile.HLG10
                    }
                }.getOrDefault(VideoColorProfile.HLG10),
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

    suspend fun updateBurstExportFormat(format: BurstExportFormat) = edit { prefs ->
        prefs[Keys.BURST_EXPORT_FORMAT] = format.name
    }

    suspend fun updateAspectRatio(ratio: AspectRatioOption) = edit { prefs ->
        prefs[Keys.ASPECT_RATIO] = ratio.name
    }

    suspend fun updateExposure(autoEnabled: Boolean, iso: Int, shutterNs: Long) = edit { prefs ->
        prefs[Keys.AE_ENABLED] = autoEnabled
        prefs[Keys.MANUAL_ISO] = iso.coerceIn(50, 3200)
        prefs[Keys.MANUAL_SHUTTER_NS] = shutterNs.coerceIn(100_000L, 4_000_000_000L)
    }

    suspend fun updateWhiteBalance(autoEnabled: Boolean, kelvin: Int, tint: Float) = edit { prefs ->
        prefs[Keys.AWB_ENABLED] = autoEnabled
        prefs[Keys.WB_KELVIN] = kelvin.coerceIn(2500, 9000)
        prefs[Keys.WB_TINT] = tint.coerceIn(-50f, 50f)
    }

    suspend fun updatePhotoExportFormat(format: BurstExportFormat) = edit { prefs ->
        prefs[Keys.PHOTO_EXPORT_FORMAT] = format.name
    }

    suspend fun updateEvBias(ev: Float) = edit { prefs ->
        prefs[Keys.EV_BIAS] = ev.coerceIn(-3f, 3f)
    }

    suspend fun updateFocus(autoEnabled: Boolean, manualNormalized: Float) = edit { prefs ->
        prefs[Keys.AF_ENABLED] = autoEnabled
        prefs[Keys.MANUAL_FOCUS] = manualNormalized.coerceIn(0f, 1f)
    }

    suspend fun updateFocusPeaking(enabled: Boolean) = edit { prefs ->
        prefs[Keys.FOCUS_PEAKING] = enabled
    }

    suspend fun updateZebraClipping(enabled: Boolean) = edit { prefs ->
        prefs[Keys.ZEBRA_CLIPPING] = enabled
    }

    suspend fun updateHistogramEnabled(enabled: Boolean) = edit { prefs ->
        prefs[Keys.HISTOGRAM_ON] = enabled
    }

    suspend fun updateGridOverlayMode(mode: GridOverlayMode) = edit { prefs ->
        prefs[Keys.GRID_MODE] = mode.name
    }

    suspend fun updateHorizonLevelEnabled(enabled: Boolean) = edit { prefs ->
        prefs[Keys.HORIZON_ON] = enabled
    }

    suspend fun updateSelfTimerSeconds(seconds: Int) = edit { prefs ->
        prefs[Keys.SELF_TIMER] = when (seconds) {
            3 -> 3
            10 -> 10
            else -> 0
        }
    }

    suspend fun updateImageCorrections(dpcEnabled: Boolean, lscEnabled: Boolean) = edit { prefs ->
        prefs[Keys.DPC_ON] = dpcEnabled
        prefs[Keys.LSC_ON] = lscEnabled
    }

    suspend fun savePreset(slot: Int, preset: CameraPreset) = edit { prefs ->
        if (slot == 1) prefs[Keys.PRESET_C1] = preset.encode()
        else prefs[Keys.PRESET_C2] = preset.encode()
    }

    suspend fun applyPreset(preset: CameraPreset) = edit { prefs ->
        prefs[Keys.PHOTO_EXPORT_FORMAT] = preset.photoExportFormat.name
        prefs[Keys.ASPECT_RATIO] = preset.aspectRatio.name
        prefs[Keys.TONE_MAPPER] = preset.toneMapper.name
        prefs[Keys.AE_ENABLED] = preset.autoExposureEnabled
        prefs[Keys.MANUAL_ISO] = preset.manualIso.coerceIn(50, 3200)
        prefs[Keys.MANUAL_SHUTTER_NS] = preset.manualShutterNs.coerceIn(100_000L, 4_000_000_000L)
        prefs[Keys.EV_BIAS] = preset.evBias.coerceIn(-3f, 3f)
        prefs[Keys.AWB_ENABLED] = preset.autoWhiteBalanceEnabled
        prefs[Keys.WB_KELVIN] = preset.whiteBalanceKelvin.coerceIn(2500, 9000)
        prefs[Keys.WB_TINT] = preset.whiteBalanceTint.coerceIn(-50f, 50f)
        prefs[Keys.CUBE_PATH] = preset.activeCubeLutPath
        prefs[Keys.CUBE_NAME] = preset.activeCubeLutName
        prefs[Keys.LUT_STRENGTH] = preset.lutStrength.coerceIn(0f, 1f)
        prefs[Keys.LOOK_CONTRAST] = preset.lookContrast.coerceIn(-1f, 1f)
        prefs[Keys.LOOK_SATURATION] = preset.lookSaturation.coerceIn(-1f, 1f)
        prefs[Keys.FOCUS_PEAKING] = preset.focusPeakingEnabled
        prefs[Keys.GRID_MODE] = preset.gridOverlayMode.name
    }

    suspend fun updateLookStyle(contrast: Float, saturation: Float) = edit { prefs ->
        prefs[Keys.LOOK_CONTRAST] = contrast.coerceIn(-1f, 1f)
        prefs[Keys.LOOK_SATURATION] = saturation.coerceIn(-1f, 1f)
    }

    suspend fun updatePortraitAperture(fStop: Float) = edit { prefs ->
        prefs[Keys.PORTRAIT_APERTURE] = fStop.coerceIn(1.4f, 16.0f)
    }

    suspend fun updatePortraitBokehStyle(style: BokehStyle) = edit { prefs ->
        prefs[Keys.PORTRAIT_BOKEH_STYLE] = style.name
    }

    suspend fun updateNightModeEnabled(enabled: Boolean) = edit { prefs ->
        prefs[Keys.NIGHT_MODE_ENABLED] = enabled
    }

    suspend fun updateNightModelInfo(name: String, sizeBytes: Long) = edit { prefs ->
        prefs[Keys.NIGHT_MODEL_NAME] = name
        prefs[Keys.NIGHT_MODEL_SIZE] = sizeBytes.coerceAtLeast(0L)
    }

    suspend fun updateSpektraEnabled(enabled: Boolean) = edit { prefs ->
        prefs[Keys.SPEKTRA_ENABLED] = enabled
    }

    suspend fun updateSpektraLook(look: SpektraFilmLook, strength: Float) = edit { prefs ->
        prefs[Keys.SPEKTRA_FILM_LOOK] = look.name
        prefs[Keys.SPEKTRA_LOOK_STRENGTH] = strength.coerceIn(0f, 1f)
    }

    suspend fun updateSpektraGrain(intensity: Float, saturation: Float, size: Float) = edit { prefs ->
        prefs[Keys.SPEKTRA_GRAIN_INTENSITY] = intensity.coerceIn(0f, 1f)
        prefs[Keys.SPEKTRA_GRAIN_SAT] = saturation.coerceIn(0f, 1f)
        prefs[Keys.SPEKTRA_GRAIN_SIZE] = size.coerceIn(0.5f, 2.5f)
    }

    suspend fun updateSpektraHalation(intensity: Float, scatterScale: Float) = edit { prefs ->
        prefs[Keys.SPEKTRA_HALATION_INTENSITY] = intensity.coerceIn(0f, 1f)
        prefs[Keys.SPEKTRA_HALATION_SCALE] = scatterScale.coerceIn(0.5f, 2.5f)
    }

    suspend fun updateSpektraBloom(glimmerglass: Float, mist: Float) = edit { prefs ->
        prefs[Keys.SPEKTRA_GLIMMERGLASS] = glimmerglass.coerceIn(0f, 1f)
        prefs[Keys.SPEKTRA_MIST] = mist.coerceIn(0f, 1f)
    }

    suspend fun resetSpektra() = edit { prefs ->
        prefs[Keys.SPEKTRA_ENABLED] = false
        prefs[Keys.SPEKTRA_FILM_LOOK] = SpektraFilmLook.NONE.name
        prefs[Keys.SPEKTRA_LOOK_STRENGTH] = 0.85f
        prefs[Keys.SPEKTRA_GRAIN_INTENSITY] = 0f
        prefs[Keys.SPEKTRA_GRAIN_SAT] = 0.25f
        prefs[Keys.SPEKTRA_GRAIN_SIZE] = 1.0f
        prefs[Keys.SPEKTRA_HALATION_INTENSITY] = 0f
        prefs[Keys.SPEKTRA_HALATION_SCALE] = 1.2f
        prefs[Keys.SPEKTRA_GLIMMERGLASS] = 0f
        prefs[Keys.SPEKTRA_MIST] = 0f
    }

    suspend fun updateVideoResolution(res: VideoResolution) = edit { prefs ->
        prefs[Keys.VIDEO_RESOLUTION] = res.name
    }

    suspend fun updateVideoFps(fps: VideoFps) = edit { prefs ->
        prefs[Keys.VIDEO_FPS] = fps.name
    }

    suspend fun updateVideoBitrate(bitrate: VideoBitrate) = edit { prefs ->
        prefs[Keys.VIDEO_BITRATE] = bitrate.name
    }

    suspend fun updateVideoLogMode(enabled: Boolean) = edit { prefs ->
        prefs[Keys.VIDEO_LOG_MODE] = enabled
        prefs[Keys.VIDEO_COLOR_PROFILE] = if (enabled) VideoColorProfile.FLAT_LOG.name else VideoColorProfile.HLG10.name
    }

    suspend fun updateVideoColorProfile(profile: VideoColorProfile) = edit { prefs ->
        prefs[Keys.VIDEO_COLOR_PROFILE] = profile.name
        prefs[Keys.VIDEO_LOG_MODE] = profile == VideoColorProfile.FLAT_LOG || profile == VideoColorProfile.LOGC3_AWG3
    }

    private suspend fun edit(block: (androidx.datastore.preferences.core.MutablePreferences) -> Unit) {
        context.sensorSettingsDataStore.edit(block)
    }
}
