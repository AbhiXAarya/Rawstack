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
import com.example.color.CubeLut3D
import com.example.color.CubeLutParser
import com.example.color.DcpProfile
import com.example.color.DcpProfileParser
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

    init {
        viewModelScope.launch(Dispatchers.IO) {
            _deviceCapabilities.value = VendorTagInspector.inspectDefaultCamera(appContext)
        }
        // Restore saved DCP / LUT files if present and keep OpenGL tone mapper in sync
        viewModelScope.launch {
            settings.collect { s ->
                cameraController.updateSettings(s)
                _studioState.update { st ->
                    st.copy(
                        renderParams = st.renderParams.copy(toneMapperId = s.toneMapper.id),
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

    fun clearBanners() {
        _studioState.update { it.copy(statusBanner = null, errorBanner = null) }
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
                val parsed = CubeLutParser.parse(text, name).getOrThrow()
                val dir = File(appContext.filesDir, "luts").apply { mkdirs() }
                val dest = File(dir, "active_look.cube")
                dest.writeText(text)
                settingsRepo.updateActiveCubeLut(dest.absolutePath, parsed.title)
                _studioState.update {
                    it.copy(
                        activeCubeLut = parsed,
                        renderParams = it.renderParams.copy(lutStrength = 1.0f),
                        statusBanner = "Loaded ${parsed.size}³ LUT: ${parsed.title}",
                        errorBanner = null,
                    )
                }
            }.onFailure { err ->
                _studioState.update {
                    it.copy(errorBanner = "LUT error: ${err.message}")
                }
            }
        }
    }

    fun clearCubeLut() {
        viewModelScope.launch(Dispatchers.IO) {
            File(appContext.filesDir, "luts/active_look.cube").delete()
            settingsRepo.updateActiveCubeLut("", "")
            _studioState.update {
                it.copy(
                    activeCubeLut = null,
                    statusBanner = "Cleared .cube 3D LUT",
                )
            }
        }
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
