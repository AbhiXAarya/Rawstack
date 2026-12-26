package com.example.ui

import android.app.Application
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.example.camera.Camera2RawController
import com.example.camera.CameraUiTelemetry
import com.example.camera.DeviceRawCapabilities
import com.example.camera.VendorTagInspector
import android.graphics.Bitmap
import com.example.color.CubeLut3D
import com.example.color.CubeLutLibrary
import com.example.color.CubeLutParser
import com.example.color.DcpProfile
import com.example.color.DcpProfileParser
import com.example.color.ImportedLutEntry
import com.example.data.CaptureMode
import com.example.data.ExportMode
import com.example.data.OverrideMode
import com.example.data.SensorSettings
import com.example.data.SensorSettingsRepository
import com.example.data.ToneMapperMode
import com.example.data.VendorTagType
import com.example.gl.HdrRenderParams
import com.example.raw.DngExportResult
import com.example.raw.DngExporter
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

    fun toggleGpuPreview() = viewModelScope.launch {
        settingsRepo.updateGpuPreviewEnabled(!settings.value.gpuPreviewEnabled)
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
     */
    fun capturePhotoLosslessDng(useHardware: Boolean) {
        if (_studioState.value.isProcessing) return
        val currentSettings = settings.value
        _studioState.update {
            it.copy(
                isProcessing = true,
                processingProgress = 0.15f,
                processingLabel = "Capturing DNG & compressing LJ92…",
                errorBanner = null,
                statusBanner = null,
            )
        }
        viewModelScope.launch(Dispatchers.Default) {
            val pairResult = if (useHardware) {
                cameraController.captureSingleRawPhoto(currentSettings)
            } else {
                val (frames, meta) = RawHdrProcessor.generateSyntheticTestBurst(
                    currentSettings.copy(frameCount = 1),
                )
                Result.success(frames.first() to meta)
            }

            pairResult.fold(
                onSuccess = { (frame, meta) ->
                    _studioState.update {
                        it.copy(processingProgress = 0.45f, processingLabel = "Processing linear DNG…")
                    }
                    val stacked = RawHdrProcessor.stackBurst(
                        listOf(frame),
                        meta,
                        currentSettings.copy(frameCount = 1),
                    )
                    val thumb = RawThumbnailGenerator.renderSquareThumbnail(stacked, currentSettings.toneMapper)
                    _lastThumbnail.value = thumb

                    _studioState.update {
                        it.copy(processingProgress = 0.72f, processingLabel = "Encoding Lossless JPEG (LJ92)…")
                    }
                    val lj92Stats = Lj92Codec.verifyBitExact(
                        bayerPixels = stacked.bayer12Bit,
                        width = stacked.width,
                        height = stacked.height,
                        bitDepth = stacked.metadata.bitDepth,
                    )
                    val exportResult = DngExporter.exportToMediaStore(
                        context = appContext,
                        stacked = stacked,
                        exportMode = ExportMode.LOSSLESS_LJ92_12BIT,
                        dcpProfile = _studioState.value.activeDcp,
                    )
                    val notice = exportResult.fold(
                        onSuccess = { exp ->
                            val mb = "%.2f MB".format(exp.fileSizeBytes / (1024f * 1024f))
                            val pct = "%.0f%%".format(lj92Stats.compressionRatioPercent)
                            "Saved Lossless LJ92 DNG · $mb ($pct smaller · err ${exp.maxPixelError})"
                        },
                        onFailure = { err ->
                            "LJ92 save failed: ${err.message}"
                        },
                    )
                    withContext(Dispatchers.Main) {
                        _studioState.update {
                            it.copy(
                                isProcessing = false,
                                processingProgress = 1f,
                                processingLabel = "",
                                stackedResult = stacked,
                                lj92Stats = lj92Stats,
                                lastExport = exportResult.getOrNull(),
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

    fun captureBurstAndStack() {
        if (_studioState.value.isProcessing) return
        val currentSettings = settings.value
        _studioState.update {
            it.copy(
                isProcessing = true,
                processingProgress = 0.08f,
                processingLabel = "Capturing ${currentSettings.frameCount}-frame RAW burst…",
                errorBanner = null,
                statusBanner = null,
            )
        }

        viewModelScope.launch(Dispatchers.Default) {
            val captureResult = cameraController.captureRawBurst(currentSettings)
            captureResult.fold(
                onSuccess = { (frames, metadata) ->
                    runStackingPipeline(frames, metadata, currentSettings)
                },
                onFailure = { err ->
                    _studioState.update {
                        it.copy(
                            isProcessing = false,
                            errorBanner = err.message ?: "RAW burst capture failed.",
                        )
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
            runStackingPipeline(frames, metadata, currentSettings)
        }
    }

    private suspend fun runStackingPipeline(
        frames: List<com.example.raw.CapturedRawFrame>,
        metadata: com.example.raw.RawBurstMetadata,
        currentSettings: SensorSettings,
    ) {
        val stacked = RawHdrProcessor.stackBurst(frames, metadata, currentSettings) { prog, label ->
            _studioState.update {
                it.copy(processingProgress = prog, processingLabel = label)
            }
        }
        _studioState.update {
            it.copy(processingProgress = 0.92f, processingLabel = "Verifying bit-exact LJ92 lossless round-trip…")
        }
        val lj92Stats = Lj92Codec.verifyBitExact(
            bayerPixels = stacked.bayer12Bit,
            width = stacked.width,
            height = stacked.height,
            bitDepth = stacked.metadata.bitDepth,
        )
        val thumb = RawThumbnailGenerator.renderSquareThumbnail(stacked, currentSettings.toneMapper)
        _lastThumbnail.value = thumb
        withContext(Dispatchers.Main) {
            _studioState.update {
                it.copy(
                    isProcessing = false,
                    processingProgress = 1f,
                    processingLabel = "",
                    stackedResult = stacked,
                    lj92Stats = lj92Stats,
                    lastExport = null,
                )
            }
            _currentScreen.value = AppScreen.STUDIO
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
            val file = File(path)
            if (!file.exists()) return@withContext
            val parsed = CubeLutParser.parse(file.readText(), fallbackName).getOrNull() ?: return@withContext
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
