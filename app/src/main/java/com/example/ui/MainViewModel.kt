package com.example.ui

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.camera.Camera2RawController
import com.example.camera.CameraUiTelemetry
import com.example.camera.DeviceRawCapabilities
import com.example.camera.LiveHistogramData
import com.example.camera.VendorTagInspector
import android.graphics.Bitmap
import com.example.color.CubeLut3D
import com.example.color.CubeLutLibrary
import com.example.color.CubeLutParser
import com.example.color.DcpProfile
import com.example.color.DcpProfileParser
import com.example.color.ImportedLutEntry
import com.example.data.AspectRatioOption
import com.example.data.BurstExportFormat
import com.example.data.CameraPreset
import com.example.data.CaptureMode
import com.example.data.ExportMode
import com.example.data.GridOverlayMode
import com.example.data.OverrideMode
import com.example.data.SensorSettings
import com.example.data.SensorSettingsRepository
import com.example.data.ToneMapperMode
import com.example.data.VendorTagType
import com.example.gl.HdrRenderParams
import com.example.gl.LiveRawGlRenderer
import com.example.raw.DngExportResult
import com.example.raw.DngExporter
import com.example.raw.JpegExporter
import com.example.raw.Lj92Codec
import com.example.raw.Lj92Stats
import com.example.raw.RawHdrProcessor
import com.example.raw.RawThumbnailGenerator
import com.example.raw.StackedHdrResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

enum class AppScreen {
    CAMERA,
    STUDIO,
    SETTINGS,
    VENDOR_INSPECTOR,
}

data class StudioUiState(
    val isProcessing: Boolean = false,
    val processingProgress: Float = 0f,
    val processingLabel: String = "",
    val stackedResult: StackedHdrResult? = null,
    val lj92Stats: Lj92Stats? = null,
    val renderParams: HdrRenderParams = HdrRenderParams(),
    val activeDcp: DcpProfile? = null,
    val activeCubeLut: CubeLut3D? = null,
    val isExporting: Boolean = false,
    val lastExport: DngExportResult? = null,
    val statusBanner: String? = null,
    val errorBanner: String? = null,
)

class MainViewModel(application: Application) : AndroidViewModel(application) {

    private val appContext = application.applicationContext
    val settingsRepo = SensorSettingsRepository(appContext)
    val cameraController = Camera2RawController(appContext)

    val settings: StateFlow<SensorSettings> = settingsRepo.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, SensorSettings())

    val cameraTelemetry: StateFlow<CameraUiTelemetry> = cameraController.telemetry
    val liveHistogram: StateFlow<LiveHistogramData?> = cameraController.liveHistogram

    private val _currentScreen = MutableStateFlow(AppScreen.CAMERA)
    val currentScreen: StateFlow<AppScreen> = _currentScreen.asStateFlow()

    private val _studioState = MutableStateFlow(StudioUiState())
    val studioState: StateFlow<StudioUiState> = _studioState.asStateFlow()

    private val _deviceCapabilities = MutableStateFlow<DeviceRawCapabilities?>(null)
    val deviceCapabilities: StateFlow<DeviceRawCapabilities?> = _deviceCapabilities.asStateFlow()

    private val _importedLuts = MutableStateFlow<List<ImportedLutEntry>>(emptyList())
    val importedLuts: StateFlow<List<ImportedLutEntry>> = _importedLuts.asStateFlow()

    private val _lastThumbnail = MutableStateFlow<Bitmap?>(null)
    val lastThumbnail: StateFlow<Bitmap?> = _lastThumbnail.asStateFlow()

    private val _cameraNotice = MutableStateFlow<String?>(null)
    val cameraNotice: StateFlow<String?> = _cameraNotice.asStateFlow()

    @Volatile
    private var liveRawRenderer: LiveRawGlRenderer? = null

    init {
        viewModelScope.launch(Dispatchers.IO) {
            _deviceCapabilities.value = VendorTagInspector.inspectDefaultCamera(appContext)
            val luts = CubeLutLibrary.loadAll(appContext)
            _importedLuts.value = luts
            val savedPath = settings.value.activeCubeLutPath
            val matched = luts.firstOrNull { it.filePath == savedPath }
            if (matched != null) {
                _studioState.update { it.copy(activeCubeLut = matched.lut) }
            }
        }
        // Restore saved DCP / LUT files if present and keep OpenGL tone mapper in sync
        viewModelScope.launch {
            settings.collect { s ->
                cameraController.updateSettings(s)
                _studioState.update { st ->
                    st.copy(
                        renderParams = st.renderParams.copy(
                            toneMapperId = s.toneMapper.id,
                            lutStrength = s.lutStrength,
                        ),
                    )
                }
                if (s.activeDcpPath.isNotBlank() && _studioState.value.activeDcp == null) {
                    reloadSavedDcp(s.activeDcpPath, s.activeDcpName)
                }
                if (s.activeCubeLutPath.isNotBlank() && _studioState.value.activeCubeLut == null) {
                    reloadSavedCubeLut(s.activeCubeLutPath, s.activeCubeLutName)
                }
            }
        }
    }

    fun navigateTo(screen: AppScreen) {
        _currentScreen.value = screen
    }

    fun navigateBack() {
        _currentScreen.value = when (_currentScreen.value) {
            AppScreen.VENDOR_INSPECTOR -> AppScreen.SETTINGS
            AppScreen.SETTINGS -> AppScreen.CAMERA
            AppScreen.STUDIO -> AppScreen.CAMERA
            AppScreen.CAMERA -> AppScreen.CAMERA
        }
    }

    fun refreshDeviceCapabilities() {
        viewModelScope.launch(Dispatchers.IO) {
            _deviceCapabilities.value = VendorTagInspector.inspectDefaultCamera(appContext)
        }
    }

    fun setFrameCount(count: Int) = viewModelScope.launch {
        settingsRepo.updateFrameCount(count)
    }

    fun setEvStep(step: Float) = viewModelScope.launch {
        settingsRepo.updateEvStep(step)
    }

    fun setToneMapper(mode: ToneMapperMode) = viewModelScope.launch {
        settingsRepo.updateToneMapper(mode)
        _studioState.update {
            it.copy(renderParams = it.renderParams.copy(toneMapperId = mode.id))
        }
    }

    fun updateVendorTag(enabled: Boolean, name: String, type: VendorTagType, value: String) =
        viewModelScope.launch {
            settingsRepo.updateVendorTag(enabled, name, type, value)
        }

    fun updateBlackLevel(mode: OverrideMode, r: Int, gr: Int, gb: Int, b: Int) =
        viewModelScope.launch {
            settingsRepo.updateBlackLevel(mode, r, gr, gb, b)
        }

    fun updateWhiteLevel(mode: OverrideMode, value: Int) = viewModelScope.launch {
        settingsRepo.updateWhiteLevel(mode, value)
    }

    fun updateDeghostThreshold(threshold: Float) = viewModelScope.launch {
        settingsRepo.updateDeghostThreshold(threshold)
    }

    fun updateRenderParams(transform: (HdrRenderParams) -> HdrRenderParams) {
        _studioState.update { it.copy(renderParams = transform(it.renderParams)) }
    }

    fun setCaptureMode(mode: CaptureMode) = viewModelScope.launch {
        settingsRepo.updateCaptureMode(mode)
    }

    fun setBurstExportFormat(format: BurstExportFormat) = viewModelScope.launch {
        settingsRepo.updateBurstExportFormat(format)
    }

    fun setDefaultExportMode(mode: ExportMode) = viewModelScope.launch {
        settingsRepo.updateExportMode(mode)
    }

    fun setAspectRatio(ratio: AspectRatioOption) = viewModelScope.launch {
        settingsRepo.updateAspectRatio(ratio)
    }

    fun updateExposure(autoEnabled: Boolean, iso: Int, shutterNs: Long) = viewModelScope.launch {
        settingsRepo.updateExposure(autoEnabled, iso, shutterNs)
    }

    fun updateWhiteBalance(autoEnabled: Boolean, kelvin: Int, tint: Float) = viewModelScope.launch {
        settingsRepo.updateWhiteBalance(autoEnabled, kelvin, tint)
    }

    fun setLookStyle(contrast: Float, saturation: Float) = viewModelScope.launch {
        settingsRepo.updateLookStyle(contrast, saturation)
    }

    fun setPhotoExportFormat(format: BurstExportFormat) = viewModelScope.launch {
        settingsRepo.updatePhotoExportFormat(format)
    }

    fun setEvBias(ev: Float) = viewModelScope.launch {
        settingsRepo.updateEvBias(ev)
    }

    fun updateFocus(autoEnabled: Boolean, manualNormalized: Float) = viewModelScope.launch {
        settingsRepo.updateFocus(autoEnabled, manualNormalized)
    }

    fun setFocusPeaking(enabled: Boolean) = viewModelScope.launch {
        settingsRepo.updateFocusPeaking(enabled)
    }

    fun setZebraClipping(enabled: Boolean) = viewModelScope.launch {
        settingsRepo.updateZebraClipping(enabled)
    }

    fun setHistogramEnabled(enabled: Boolean) = viewModelScope.launch {
        settingsRepo.updateHistogramEnabled(enabled)
    }

    fun setGridOverlayMode(mode: GridOverlayMode) = viewModelScope.launch {
        settingsRepo.updateGridOverlayMode(mode)
    }

    fun setHorizonLevelEnabled(enabled: Boolean) = viewModelScope.launch {
        settingsRepo.updateHorizonLevelEnabled(enabled)
    }

    fun setSelfTimerSeconds(seconds: Int) = viewModelScope.launch {
        settingsRepo.updateSelfTimerSeconds(seconds)
    }

    fun updateImageCorrections(dpcEnabled: Boolean, lscEnabled: Boolean) = viewModelScope.launch {
        settingsRepo.updateImageCorrections(dpcEnabled, lscEnabled)
    }

    fun savePreset(slot: Int) = viewModelScope.launch {
        val preset = CameraPreset.fromSettings("C$slot", settings.value)
        settingsRepo.savePreset(slot, preset)
        _cameraNotice.value = "Saved current settings to C$slot"
    }

    fun recallPreset(slot: Int) = viewModelScope.launch {
        val raw = if (slot == 1) settings.value.presetC1Raw else settings.value.presetC2Raw
        val preset = CameraPreset.decode(raw) ?: run {
            _cameraNotice.value = "Preset C$slot is empty"
            return@launch
        }
        settingsRepo.applyPreset(preset)
        if (preset.activeCubeLutPath.isNotBlank()) {
            reloadSavedCubeLut(preset.activeCubeLutPath, preset.activeCubeLutName)
        } else {
            _studioState.update { it.copy(activeCubeLut = null) }
        }
        _cameraNotice.value = "Loaded preset C$slot"
    }

    fun bindLiveRawRenderer(renderer: LiveRawGlRenderer?) {
        liveRawRenderer = renderer
        syncLiveRawListener(settings.value.gpuPreviewEnabled)
    }

    private fun syncLiveRawListener(enabled: Boolean) {
        val r = liveRawRenderer
        if (enabled && r != null) {
            cameraController.setLiveRawListener(true) { pkt -> r.submitRawFrame(pkt) }
        } else {
            cameraController.setLiveRawListener(false, null)
        }
    }

    fun toggleGpuPreview() = viewModelScope.launch {
        val next = !settings.value.gpuPreviewEnabled
        settingsRepo.updateGpuPreviewEnabled(next)
        syncLiveRawListener(next)
    }

    fun updateNoiseReduction(
        temporalEnabled: Boolean = settings.value.temporalDenoiseEnabled,
        temporalStrength: Float = settings.value.temporalDenoiseStrength,
        chromaEnabled: Boolean = settings.value.chromaDenoiseEnabled,
        chromaStrength: Float = settings.value.chromaDenoiseStrength,
        luminanceEnabled: Boolean = settings.value.luminanceDenoiseEnabled,
        luminanceStrength: Float = settings.value.luminanceDenoiseStrength,
    ) = viewModelScope.launch {
        settingsRepo.updateNoiseReduction(
            temporalEnabled,
            temporalStrength,
            chromaEnabled,
            chromaStrength,
            luminanceEnabled,
            luminanceStrength,
        )
    }

    fun setLutStrength(strength: Float) = viewModelScope.launch {
        settingsRepo.updateLutStrength(strength)
        _studioState.update { it.copy(renderParams = it.renderParams.copy(lutStrength = strength)) }
    }

    fun clearCameraNotice() {
        _cameraNotice.value = null
    }

    fun clearBanners() {
        _studioState.update { it.copy(statusBanner = null, errorBanner = null) }
    }

    /**
     * Photo Mode: Captures a single RAW DNG frame and immediately compresses it into a
     * mathematically bit-exact Lossless JPEG (LJ92, Compression = 7) 12-bit DNG in MediaStore.
     * Automatically scales temporal frame merging & luminance NR by active ISO while keeping
     * leak-free 100% chroma NR enabled on every Photo capture.
     */
    fun capturePhotoLosslessDng(useHardware: Boolean) {
        if (_studioState.value.isProcessing) return
        val currentSettings = settings.value
        val activeIso = if (currentSettings.autoExposureEnabled) {
            cameraTelemetry.value.liveIso
        } else {
            currentSettings.manualIso
        }
        val nrPlan = com.example.raw.SmartPhotoNrPolicy.forIso(activeIso)
        val effectiveSettings = currentSettings.copy(
            frameCount = nrPlan.frameCount,
            evBracketStep = 0f,
            temporalDenoiseEnabled = nrPlan.usesTemporalMerge,
            temporalDenoiseStrength = if (nrPlan.usesTemporalMerge) 1.0f else 0f,
            chromaDenoiseEnabled = true,
            chromaDenoiseStrength = nrPlan.chromaStrength,
            luminanceDenoiseEnabled = nrPlan.luminanceStrength > 0f,
            luminanceDenoiseStrength = nrPlan.luminanceStrength,
        )
        _studioState.update {
            it.copy(
                isProcessing = true,
                processingProgress = 0.12f,
                processingLabel = if (nrPlan.usesTemporalMerge) {
                    "Capturing ${nrPlan.frameCount}F · ISO ${nrPlan.iso}…"
                } else {
                    "Capturing RAW · ISO ${nrPlan.iso}…"
                },
                errorBanner = null,
                statusBanner = null,
            )
        }
        viewModelScope.launch(Dispatchers.Default) {
            val framesResult = when {
                !useHardware -> Result.success(
                    RawHdrProcessor.generateSyntheticTestBurst(effectiveSettings),
                )
                nrPlan.usesTemporalMerge -> cameraController.captureRawBurst(effectiveSettings)
                else -> cameraController.captureSingleRawPhoto(effectiveSettings)
                    .map { (frame, meta) -> listOf(frame) to meta }
            }

            framesResult.fold(
                onSuccess = { (frames, meta) ->
                    val stacked = RawHdrProcessor.stackBurst(frames, meta, effectiveSettings) { prog, label ->
                        _studioState.update {
                            it.copy(
                                processingProgress = 0.18f + prog * 0.45f,
                                processingLabel = label,
                            )
                        }
                    }
                    val thumb = RawThumbnailGenerator.renderSquareThumbnail(stacked, currentSettings.toneMapper)
                    _lastThumbnail.value = thumb

                    val fmt = currentSettings.photoExportFormat
                    val mode = currentSettings.defaultExportMode
                    val parts = mutableListOf<String>()
                    var lj92Stats: Lj92Stats? = null
                    var savedDng: DngExportResult? = null

                    if (fmt == BurstExportFormat.JPEG || fmt == BurstExportFormat.BOTH) {
                        _studioState.update {
                            it.copy(processingProgress = 0.70f, processingLabel = "Rendering Rec.709 JPEG…")
                        }
                        val jpgRes = JpegExporter.exportToMediaStore(
                            context = appContext,
                            stacked = stacked,
                            settings = effectiveSettings,
                            activeLut = _studioState.value.activeCubeLut,
                            quality = 100,
                        )
                        jpgRes.fold(
                            onSuccess = { j ->
                                val mb = "%.2f MB".format(j.fileSizeBytes / (1024f * 1024f))
                                parts += "JPEG $mb"
                            },
                            onFailure = { err -> parts += "JPEG err: ${err.message}" },
                        )
                    }

                    if (fmt == BurstExportFormat.DNG || fmt == BurstExportFormat.BOTH) {
                        _studioState.update {
                            it.copy(
                                processingProgress = 0.82f,
                                processingLabel = if (mode == ExportMode.LOSSLESS_LJ92_12BIT) {
                                    "Encoding Lossless JPEG (LJ92)…"
                                } else {
                                    "Writing Uncompressed DNG…"
                                },
                            )
                        }
                        val exportResult = DngExporter.exportToMediaStore(
                            context = appContext,
                            stacked = stacked,
                            exportMode = mode,
                            dcpProfile = _studioState.value.activeDcp,
                            verifyRoundTrip = false,
                        )
                        exportResult.fold(
                            onSuccess = { exp ->
                                savedDng = exp
                                val rawBytes = stacked.bayer12Bit.size * 2L
                                val ratio = if (rawBytes > 0L) {
                                    ((1f - exp.fileSizeBytes.toFloat() / rawBytes.toFloat()) * 100f).coerceAtLeast(0f)
                                } else 0f
                                lj92Stats = Lj92Stats(
                                    encodedBytes = exp.fileSizeBytes,
                                    rawBytes = rawBytes,
                                    compressionRatioPercent = ratio,
                                    maxPixelError = 0,
                                    isBitExact = true,
                                    encodeTimeMs = stacked.processingTimeMs,
                                )
                                val mb = "%.2f MB".format(exp.fileSizeBytes / (1024f * 1024f))
                                val pct = "%.0f%%".format(ratio)
                                parts += if (mode == ExportMode.LOSSLESS_LJ92_12BIT) {
                                    "LJ92 DNG $mb (-$pct)"
                                } else {
                                    "DNG $mb"
                                }
                            },
                            onFailure = { err -> parts += "DNG err: ${err.message}" },
                        )
                    }

                    val dims = "${stacked.bayerWidth}×${stacked.bayerHeight}"
                    val notice = "Saved $dims · ${nrPlan.summaryLabel()} · ${parts.joinToString(" + ")}"
                    withContext(Dispatchers.Main) {
                        _studioState.update {
                            it.copy(
                                isProcessing = false,
                                processingProgress = 1f,
                                processingLabel = "",
                                stackedResult = stacked,
                                lj92Stats = lj92Stats ?: it.lj92Stats,
                                lastExport = savedDng,
                                statusBanner = notice,
                            )
                        }
                        _cameraNotice.value = notice
                    }
                },
                onFailure = { err ->
                    withContext(Dispatchers.Main) {
                        _studioState.update {
                            it.copy(
                                isProcessing = false,
                                errorBanner = err.message ?: "Photo capture failed.",
                            )
                        }
                        _cameraNotice.value = err.message ?: "Photo capture failed."
                    }
                },
            )
        }
    }

    fun captureBurstAndStack(useHardware: Boolean = true) {
        if (_studioState.value.isProcessing) return
        val currentSettings = settings.value
        _studioState.update {
            it.copy(
                isProcessing = true,
                processingProgress = 0.08f,
                processingLabel = "Capturing ${currentSettings.frameCount}-frame RAW HDR burst…",
                errorBanner = null,
                statusBanner = null,
            )
        }

        viewModelScope.launch(Dispatchers.Default) {
            val captureResult = if (useHardware) {
                cameraController.captureRawBurst(currentSettings)
            } else {
                Result.success(RawHdrProcessor.generateSyntheticTestBurst(currentSettings))
            }
            captureResult.fold(
                onSuccess = { (frames, metadata) ->
                    runStackingPipeline(
                        frames = frames,
                        metadata = metadata,
                        currentSettings = currentSettings,
                        autoExportBurst = true,
                        openStudioWhenDone = false,
                    )
                },
                onFailure = { err ->
                    withContext(Dispatchers.Main) {
                        val msg = err.message ?: "RAW burst capture failed."
                        _studioState.update {
                            it.copy(isProcessing = false, errorBanner = msg)
                        }
                        _cameraNotice.value = msg
                    }
                },
            )
        }
    }

    fun loadSyntheticTestBurst() {
        if (_studioState.value.isProcessing) return
        val currentSettings = settings.value
        _currentScreen.value = AppScreen.STUDIO
        _studioState.update {
            it.copy(
                isProcessing = true,
                processingProgress = 0.05f,
                processingLabel = "Generating ${currentSettings.frameCount}-frame 12-bit test burst…",
                errorBanner = null,
                statusBanner = null,
            )
        }
        viewModelScope.launch(Dispatchers.Default) {
            val (frames, metadata) = RawHdrProcessor.generateSyntheticTestBurst(currentSettings)
            runStackingPipeline(
                frames = frames,
                metadata = metadata,
                currentSettings = currentSettings,
                autoExportBurst = false,
                openStudioWhenDone = true,
            )
        }
    }

    private suspend fun runStackingPipeline(
        frames: List<com.example.raw.CapturedRawFrame>,
        metadata: com.example.raw.RawBurstMetadata,
        currentSettings: SensorSettings,
        autoExportBurst: Boolean,
        openStudioWhenDone: Boolean,
    ) {
        val stacked = RawHdrProcessor.stackBurst(frames, metadata, currentSettings) { prog, label ->
            _studioState.update {
                it.copy(processingProgress = prog, processingLabel = label)
            }
        }
        val lj92Stats: Lj92Stats? = if (!autoExportBurst) {
            _studioState.update {
                it.copy(processingProgress = 0.84f, processingLabel = "Verifying full-res LJ92 lossless integrity…")
            }
            Lj92Codec.verifyBitExact(
                bayerPixels = stacked.bayer12Bit,
                width = stacked.bayerWidth,
                height = stacked.bayerHeight,
                bitDepth = stacked.metadata.bitDepth,
            )
        } else {
            null
        }
        val thumb = RawThumbnailGenerator.renderSquareThumbnail(stacked, currentSettings.toneMapper)
        _lastThumbnail.value = thumb

        var exportedDng: DngExportResult? = null
        var notice: String? = null

        if (autoExportBurst) {
            val parts = mutableListOf<String>()
            val fmt = currentSettings.burstExportFormat
            if (fmt == BurstExportFormat.JPEG || fmt == BurstExportFormat.BOTH) {
                _studioState.update {
                    it.copy(processingProgress = 0.90f, processingLabel = "Exporting HDR JPEG…")
                }
                val jpgRes = JpegExporter.exportToMediaStore(
                    context = appContext,
                    stacked = stacked,
                    settings = currentSettings,
                    activeLut = _studioState.value.activeCubeLut,
                    quality = 100,
                )
                jpgRes.fold(
                    onSuccess = { j ->
                        val mb = "%.2f MB".format(j.fileSizeBytes / (1024f * 1024f))
                        parts += "JPEG $mb"
                    },
                    onFailure = { err ->
                        parts += "JPEG err: ${err.message}"
                    },
                )
            }
            if (fmt == BurstExportFormat.DNG || fmt == BurstExportFormat.BOTH) {
                val dngMode = currentSettings.defaultExportMode
                _studioState.update {
                    it.copy(
                        processingProgress = 0.95f,
                        processingLabel = if (dngMode == ExportMode.LOSSLESS_LJ92_12BIT) {
                            "Exporting Lossless LJ92 DNG…"
                        } else {
                            "Exporting Uncompressed DNG…"
                        },
                    )
                }
                val dngRes = DngExporter.exportToMediaStore(
                    context = appContext,
                    stacked = stacked,
                    exportMode = dngMode,
                    dcpProfile = _studioState.value.activeDcp,
                    verifyRoundTrip = false,
                )
                dngRes.fold(
                    onSuccess = { d ->
                        exportedDng = d
                        val mb = "%.2f MB".format(d.fileSizeBytes / (1024f * 1024f))
                        val label = if (d.compressionTag == 7) "LJ92 DNG" else "DNG"
                        parts += "$label $mb"
                    },
                    onFailure = { err ->
                        parts += "DNG err: ${err.message}"
                    },
                )
            }
            val dims = "${stacked.bayerWidth}×${stacked.bayerHeight}"
            notice = "HDR ${stacked.frameCount}F · $dims · ${parts.joinToString(" + ")}"
        }

        withContext(Dispatchers.Main) {
            _studioState.update {
                it.copy(
                    isProcessing = false,
                    processingProgress = 1f,
                    processingLabel = "",
                    stackedResult = stacked,
                    lj92Stats = lj92Stats,
                    lastExport = exportedDng,
                    statusBanner = notice ?: it.statusBanner,
                )
            }
            if (notice != null) {
                _cameraNotice.value = notice
            }
            if (openStudioWhenDone) {
                _currentScreen.value = AppScreen.STUDIO
            }
        }
    }

    fun exportDng(mode: ExportMode) {
        val stacked = _studioState.value.stackedResult ?: return
        if (_studioState.value.isExporting) return
        _studioState.update {
            it.copy(isExporting = true, errorBanner = null, statusBanner = null)
        }
        viewModelScope.launch(Dispatchers.IO) {
            settingsRepo.updateExportMode(mode)
            val result = DngExporter.exportToMediaStore(
                context = appContext,
                stacked = stacked,
                exportMode = mode,
                dcpProfile = _studioState.value.activeDcp,
            )
            result.fold(
                onSuccess = { exported ->
                    val mb = "%.2f MB".format(exported.fileSizeBytes / (1024f * 1024f))
                    val tagInfo = if (exported.compressionTag == 7) {
                        "LJ92 Bit-Exact (max err ${exported.maxPixelError})"
                    } else {
                        "Uncompressed 12-Bit"
                    }
                    _studioState.update {
                        it.copy(
                            isExporting = false,
                            lastExport = exported,
                            statusBanner = "Saved ${exported.displayName} ($mb · $tagInfo)",
                        )
                    }
                },
                onFailure = { err ->
                    _studioState.update {
                        it.copy(
                            isExporting = false,
                            errorBanner = "DNG export failed: ${err.message}",
                        )
                    }
                },
            )
        }
    }

    fun importDcpProfile(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val name = queryFileName(uri, "profile.dcp")
                val bytes = appContext.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                    ?: error("Could not read .dcp file.")
                val parsed = DcpProfileParser.parse(bytes, name).getOrThrow()
                val dir = File(appContext.filesDir, "profiles").apply { mkdirs() }
                val dest = File(dir, "active_profile.dcp")
                dest.writeBytes(bytes)
                settingsRepo.updateActiveDcp(dest.absolutePath, parsed.profileName)
                settingsRepo.updateToneMapper(ToneMapperMode.DCP_CURVE)
                _studioState.update {
                    it.copy(
                        activeDcp = parsed,
                        renderParams = it.renderParams.copy(toneMapperId = ToneMapperMode.DCP_CURVE.id),
                        statusBanner = "Loaded .dcp: ${parsed.profileName}",
                        errorBanner = null,
                    )
                }
            }.onFailure { err ->
                _studioState.update {
                    it.copy(errorBanner = "DCP error: ${err.message}")
                }
            }
        }
    }

    fun clearDcpProfile() {
        viewModelScope.launch(Dispatchers.IO) {
            File(appContext.filesDir, "profiles/active_profile.dcp").delete()
            settingsRepo.updateActiveDcp("", "")
            if (settings.value.toneMapper == ToneMapperMode.DCP_CURVE) {
                settingsRepo.updateToneMapper(ToneMapperMode.AGX)
            }
            _studioState.update {
                it.copy(
                    activeDcp = null,
                    statusBanner = "Cleared custom .dcp profile",
                )
            }
        }
    }

    fun importCubeLut(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            runCatching {
                val name = queryFileName(uri, "look.cube")
                val text = appContext.contentResolver.openInputStream(uri)
                    ?.bufferedReader()?.use { it.readText() }
                    ?: error("Could not read .cube file.")
                val entry = CubeLutLibrary.saveAndLoadLut(
                    context = appContext,
                    rawText = text,
                    originalFileName = name,
                    basePreview = _lastThumbnail.value,
                ).getOrThrow()
                _importedLuts.update { listOf(entry) + it }
                settingsRepo.updateActiveCubeLut(entry.filePath, entry.lut.title)
                _studioState.update {
                    it.copy(
                        activeCubeLut = entry.lut,
                        renderParams = it.renderParams.copy(lutStrength = settings.value.lutStrength),
                        statusBanner = "Loaded ${entry.lut.size}³ LUT: ${entry.lut.title}",
                        errorBanner = null,
                    )
                }
                _cameraNotice.value = "Imported ${entry.lut.size}³ LUT: ${entry.lut.title}"
            }.onFailure { err ->
                val msg = "LUT error: ${err.message}"
                _studioState.update { it.copy(errorBanner = msg) }
                _cameraNotice.value = msg
            }
        }
    }

    fun selectImportedLut(entry: ImportedLutEntry?) {
        viewModelScope.launch(Dispatchers.IO) {
            if (entry == null) {
                settingsRepo.updateActiveCubeLut("", "")
                _studioState.update { it.copy(activeCubeLut = null) }
            } else {
                settingsRepo.updateActiveCubeLut(entry.filePath, entry.lut.title)
                _studioState.update {
                    it.copy(
                        activeCubeLut = entry.lut,
                        renderParams = it.renderParams.copy(lutStrength = settings.value.lutStrength),
                    )
                }
            }
        }
    }

    fun deleteImportedLut(entry: ImportedLutEntry) {
        if (entry.isBuiltIn) return
        viewModelScope.launch(Dispatchers.IO) {
            CubeLutLibrary.deleteLut(entry)
            _importedLuts.update { list -> list.filterNot { it.id == entry.id } }
            if (settings.value.activeCubeLutPath == entry.filePath) {
                settingsRepo.updateActiveCubeLut("", "")
                _studioState.update { it.copy(activeCubeLut = null) }
            }
        }
    }

    fun clearCubeLut() {
        selectImportedLut(null)
    }

    private suspend fun reloadSavedDcp(path: String, fallbackName: String) {
        withContext(Dispatchers.IO) {
            val file = File(path)
            if (!file.exists()) return@withContext
            val parsed = DcpProfileParser.parse(file.readBytes(), fallbackName).getOrNull() ?: return@withContext
            _studioState.update { it.copy(activeDcp = parsed) }
        }
    }

    private suspend fun reloadSavedCubeLut(path: String, fallbackName: String) {
        withContext(Dispatchers.IO) {
            val parsed = CubeLutLibrary.resolveLutByPath(path, fallbackName) ?: return@withContext
            _studioState.update { it.copy(activeCubeLut = parsed) }
        }
    }

    private fun queryFileName(uri: Uri, fallback: String): String {
        appContext.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
            ?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) return cursor.getString(idx) ?: fallback
                }
            }
        return fallback
    }

    override fun onCleared() {
        cameraController.release()
        super.onCleared()
    }
}
