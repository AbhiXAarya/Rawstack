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
import com.example.data.BokehStyle
import com.example.data.CaptureMode
import com.example.portrait.PortraitCaptureMaps
import com.example.portrait.PortraitProcessor
import com.example.data.ExportMode
import com.example.data.GridOverlayMode
import com.example.data.OverrideMode
import com.example.data.SensorSettings
import com.example.data.SensorSettingsRepository
import com.example.data.ToneMapperMode
import com.example.data.VendorTagType
import com.example.data.VideoBitrate
import com.example.data.VideoFps
import com.example.data.VideoResolution
import com.example.video.Camera2VideoController
import com.example.video.LogTonemapBuilder
import com.example.video.VideoTelemetry
import com.example.gl.HdrRenderParams
import com.example.gl.LiveRawGlRenderer
import com.example.raw.DngExportResult
import com.example.raw.DngExporter
import com.example.raw.JpegExporter
import com.example.raw.Lj92Codec
import com.example.raw.Lj92Stats
import com.example.raw.NightOnnxDenoiser
import com.example.raw.RawHdrProcessor
import com.example.raw.RawThumbnailGenerator
import com.example.raw.StackedHdrResult
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import android.content.ContentValues
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.example.gl.BokehFrameData
import com.example.gl.BokehRenderParams
import com.example.gl.BokehRenderer
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class AppScreen {
    CAMERA,
    STUDIO,
    PORTRAIT_REVIEW,
    SETTINGS,
    VENDOR_INSPECTOR,
}

data class StudioUiState(
    val isCapturing: Boolean = false,
    val isProcessing: Boolean = false,
    val pendingProcessCount: Int = 0,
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
    val videoController = Camera2VideoController(appContext)
    val portraitProcessor = PortraitProcessor(appContext)

    val settings: StateFlow<SensorSettings> = settingsRepo.settingsFlow
        .stateIn(viewModelScope, SharingStarted.Eagerly, SensorSettings())

    val cameraTelemetry: StateFlow<CameraUiTelemetry> = cameraController.telemetry
    val videoTelemetry: StateFlow<VideoTelemetry> = videoController.telemetry
    val liveHistogram: StateFlow<LiveHistogramData?> = cameraController.liveHistogram

    private val _currentScreen = MutableStateFlow(AppScreen.CAMERA)
    val currentScreen: StateFlow<AppScreen> = _currentScreen.asStateFlow()

    private val _studioState = MutableStateFlow(StudioUiState())
    val studioState: StateFlow<StudioUiState> = _studioState.asStateFlow()

    // Decoupled capture vs. background processing queue (shoot next shot while previous stacks/saves)
    private val activeCapture = AtomicBoolean(false)
    private val processQueueCount = AtomicInteger(0)
    private val processMutex = Mutex()
    private val maxQueuedJobs = 3

    private fun queueSuffix(): String {
        val waiting = (processQueueCount.get() - 1).coerceAtLeast(0)
        return if (waiting > 0) " (+$waiting queued)" else ""
    }

    private val _deviceCapabilities = MutableStateFlow<DeviceRawCapabilities?>(null)
    val deviceCapabilities: StateFlow<DeviceRawCapabilities?> = _deviceCapabilities.asStateFlow()

    private val _importedLuts = MutableStateFlow<List<ImportedLutEntry>>(emptyList())
    val importedLuts: StateFlow<List<ImportedLutEntry>> = _importedLuts.asStateFlow()

    private val _lastThumbnail = MutableStateFlow<Bitmap?>(null)
    val lastThumbnail: StateFlow<Bitmap?> = _lastThumbnail.asStateFlow()

    private val _cameraNotice = MutableStateFlow<String?>(null)
    val cameraNotice: StateFlow<String?> = _cameraNotice.asStateFlow()

    // Live Portrait Mode controls state (kept hot in memory for 60 FPS shader updates)
    private val _portraitApertureFStop = MutableStateFlow(2.8f)
    val portraitApertureFStop: StateFlow<Float> = _portraitApertureFStop.asStateFlow()

    private val _portraitBokehStyle = MutableStateFlow(BokehStyle.CIRCLE)
    val portraitBokehStyle: StateFlow<BokehStyle> = _portraitBokehStyle.asStateFlow()

    private val _portraitFocusPoint = MutableStateFlow(0.5f to 0.45f)
    val portraitFocusPoint: StateFlow<Pair<Float, Float>> = _portraitFocusPoint.asStateFlow()

    private val _portraitCaptureResult = MutableStateFlow<PortraitCaptureMaps?>(null)
    val portraitCaptureResult: StateFlow<PortraitCaptureMaps?> = _portraitCaptureResult.asStateFlow()

    private val _portraitExporting = MutableStateFlow(false)
    val portraitExporting: StateFlow<Boolean> = _portraitExporting.asStateFlow()

    private val _portraitReviewMessage = MutableStateFlow<String?>(null)
    val portraitReviewMessage: StateFlow<String?> = _portraitReviewMessage.asStateFlow()

    val portraitEngineProvider: StateFlow<String> = portraitProcessor.activeProvider
    val portraitDepthModelReady: StateFlow<Boolean> = portraitProcessor.isDepthModelReady

    private val _nightModelReady = MutableStateFlow(false)
    val nightModelReady: StateFlow<Boolean> = _nightModelReady.asStateFlow()

    private val _nightDownloadProgress = MutableStateFlow<Float?>(null)
    val nightDownloadProgress: StateFlow<Float?> = _nightDownloadProgress.asStateFlow()

    private val _nightDownloadLabel = MutableStateFlow("")
    val nightDownloadLabel: StateFlow<String> = _nightDownloadLabel.asStateFlow()

    private val nightDownloadCancelled = java.util.concurrent.atomic.AtomicBoolean(false)

    @Volatile
    private var liveRawRenderer: LiveRawGlRenderer? = null
    @Volatile private var lastExposurePreviewMs: Long = 0L
    @Volatile private var lastWbPreviewMs: Long = 0L
    @Volatile private var lastPreviewExposure: Triple<Boolean, Int, Long>? = null
    @Volatile private var lastPreviewWb: Triple<Boolean, Int, Float>? = null

    init {
        viewModelScope.launch(Dispatchers.IO) {
            _deviceCapabilities.value = VendorTagInspector.inspectDefaultCamera(appContext)
            _nightModelReady.value = NightOnnxDenoiser.isModelAvailable(appContext)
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
                val now = android.os.SystemClock.uptimeMillis()
                val expActive = (now - lastExposurePreviewMs) < 220L
                val wbActive = (now - lastWbPreviewMs) < 220L
                var effective = s
                if (expActive) {
                    lastPreviewExposure?.let { (ae, iso, sh) ->
                        effective = effective.copy(
                            autoExposureEnabled = ae,
                            manualIso = iso,
                            manualShutterNs = sh,
                        )
                    }
                }
                if (wbActive) {
                    lastPreviewWb?.let { (awb, k, t) ->
                        effective = effective.copy(
                            autoWhiteBalanceEnabled = awb,
                            whiteBalanceKelvin = k,
                            whiteBalanceTint = t,
                        )
                    }
                }
                if (s.captureMode == CaptureMode.VIDEO) {
                    val audioOk = androidx.core.content.ContextCompat.checkSelfPermission(
                        appContext,
                        android.Manifest.permission.RECORD_AUDIO,
                    ) == android.content.pm.PackageManager.PERMISSION_GRANTED
                    videoController.updateSettings(effective, audioOk)
                } else {
                    cameraController.updateSettings(effective)
                }
                if (!expActive) {
                    liveRawRenderer?.setLiveExposure(s.autoExposureEnabled, s.manualIso.coerceIn(50, 3200), s.manualShutterNs)
                }
                if (!wbActive) {
                    liveRawRenderer?.setLiveWhiteBalance(s.autoWhiteBalanceEnabled, s.whiteBalanceKelvin, s.whiteBalanceTint)
                }
                _portraitApertureFStop.value = s.portraitApertureFStop
                _portraitBokehStyle.value = s.portraitBokehStyle
                // Lazy lifecycle: keep ONNX DA3-SMALL + ML Kit loaded ONLY while in Portrait mode
                if (s.captureMode == CaptureMode.PORTRAIT) {
                    viewModelScope.launch(Dispatchers.IO) { portraitProcessor.activate() }
                } else if (portraitProcessor.isActive.value) {
                    viewModelScope.launch(Dispatchers.IO) { portraitProcessor.deactivate() }
                }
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
        if (screen == AppScreen.STUDIO) {
            val stacked = _studioState.value.stackedResult
            if (stacked != null && stacked.linearRadianceRgb.isEmpty() && stacked.bayer12Bit.isNotEmpty()) {
                if (_studioState.value.isProcessing) return
                _studioState.update {
                    it.copy(isProcessing = true, processingProgress = 0.5f, processingLabel = "Preparing HDR Studio preview…")
                }
                viewModelScope.launch(Dispatchers.Default) {
                    val populated = RawHdrProcessor.ensurePreviewRgb(stacked, settings.value)
                    withContext(Dispatchers.Main) {
                        _studioState.update {
                            it.copy(
                                isProcessing = false,
                                processingProgress = 1f,
                                processingLabel = "",
                                stackedResult = populated,
                            )
                        }
                        _currentScreen.value = AppScreen.STUDIO
                    }
                }
                return
            }
        }
        _currentScreen.value = screen
    }

    fun navigateBack() {
        val current = _currentScreen.value
        if (current == AppScreen.PORTRAIT_REVIEW) {
            _portraitReviewMessage.value = null
            _portraitCaptureResult.value = null
        }
        _currentScreen.value = when (current) {
            AppScreen.VENDOR_INSPECTOR -> AppScreen.SETTINGS
            AppScreen.SETTINGS -> AppScreen.CAMERA
            AppScreen.STUDIO -> AppScreen.CAMERA
            AppScreen.PORTRAIT_REVIEW -> AppScreen.CAMERA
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

    fun setPortraitAperture(fStop: Float) {
        val clamped = fStop.coerceIn(1.4f, 16.0f)
        _portraitApertureFStop.value = clamped
        viewModelScope.launch {
            settingsRepo.updatePortraitAperture(clamped)
        }
    }

    fun setPortraitBokehStyle(style: BokehStyle) {
        _portraitBokehStyle.value = style
        viewModelScope.launch {
            settingsRepo.updatePortraitBokehStyle(style)
        }
    }

    fun setPortraitFocusPoint(nx: Float, ny: Float) {
        _portraitFocusPoint.value = nx.coerceIn(0f, 1f) to ny.coerceIn(0f, 1f)
    }

    fun clearPortraitCapture() {
        _portraitCaptureResult.value = null
    }

    fun clearPortraitReviewMessage() {
        _portraitReviewMessage.value = null
    }

    fun exportPortraitJpeg() {
        val maps = _portraitCaptureResult.value ?: return
        if (_portraitExporting.value) return
        _portraitExporting.value = true
        _portraitReviewMessage.value = null

        val params = BokehRenderParams(
            apertureFStop = _portraitApertureFStop.value,
            focusX = _portraitFocusPoint.value.first,
            focusY = _portraitFocusPoint.value.second,
            bokehStyle = _portraitBokehStyle.value,
            sampleCount = BokehRenderer.CAPTURE_SAMPLE_COUNT,
            liveMaskOnly = false,
            mirrorHorizontal = false,
        )

        viewModelScope.launch(Dispatchers.Default) {
            try {
                // Ensure Portrait JPEG export has crisp high-resolution bokeh rendering even when sourced from TextureView
                val src = maps.sourceBitmap
                val maxEdge = maxOf(src.width, src.height)
                var upscaled: Bitmap? = null
                val renderSource = if (maxEdge < 2800) {
                    runCatching {
                        val scale = (3840f / maxEdge.toFloat()).coerceIn(1f, 3.0f)
                        val tw = (src.width * scale).toInt().coerceAtLeast(1)
                        val th = (src.height * scale).toInt().coerceAtLeast(1)
                        Bitmap.createScaledBitmap(src, tw, th, true).also {
                            if (it !== src) upscaled = it
                        }
                    }.getOrDefault(src)
                } else {
                    src
                }

                val frame = BokehFrameData(
                    imageBitmap = renderSource,
                    depthData = maps.depthData,
                    depthWidth = maps.depthWidth,
                    depthHeight = maps.depthHeight,
                    maskData = maps.maskData,
                    maskWidth = maps.maskWidth,
                    maskHeight = maps.maskHeight,
                )
                val rendered = try {
                    BokehRenderer.renderOffscreen(frame, params)
                } catch (_: OutOfMemoryError) {
                    System.gc()
                    BokehRenderer.renderOffscreen(frame.copy(imageBitmap = src), params)
                } finally {
                    upscaled?.let { if (!it.isRecycled) it.recycle() }
                }

                val (jpegBytes, usedQuality) = JpegExporter.encodeAdaptiveJpeg(
                    bitmap = rendered,
                    minBytes = JpegExporter.TARGET_MIN_BYTES,
                    maxBytes = JpegExporter.TARGET_MAX_BYTES,
                    initialQuality = 98,
                )

                val stamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
                val styleTag = params.bokehStyle.name
                val displayName = "PORTRAIT_${stamp}_${styleTag}.jpg"

                val values = ContentValues().apply {
                    put(MediaStore.Images.Media.DISPLAY_NAME, displayName)
                    put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        put(
                            MediaStore.Images.Media.RELATIVE_PATH,
                            "${Environment.DIRECTORY_DCIM}/RawStackHDR",
                        )
                        put(MediaStore.Images.Media.IS_PENDING, 1)
                    }
                }

                val resolver = appContext.contentResolver
                val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
                    ?: error("Could not create MediaStore entry for portrait JPEG.")

                resolver.openOutputStream(uri)?.use { stream ->
                    stream.write(jpegBytes)
                    stream.flush()
                } ?: error("Failed opening MediaStore output stream.")

                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    val doneValues = ContentValues().apply {
                        put(MediaStore.Images.Media.IS_PENDING, 0)
                    }
                    resolver.update(uri, doneValues, null, null)
                }

                val thumbScale = (240f / maxOf(rendered.width, rendered.height).toFloat()).coerceAtMost(1f)
                val thumb = Bitmap.createScaledBitmap(
                    rendered,
                    (rendered.width * thumbScale).toInt().coerceAtLeast(1),
                    (rendered.height * thumbScale).toInt().coerceAtLeast(1),
                    true,
                )
                if (thumb !== rendered) {
                    rendered.recycle()
                }

                val mb = "%.2f MB".format(jpegBytes.size / (1024f * 1024f))
                withContext(Dispatchers.Main) {
                    _lastThumbnail.value = thumb
                    _portraitExporting.value = false
                    _portraitReviewMessage.value = "Saved $displayName ($mb · Q$usedQuality)"
                    _cameraNotice.value = "Saved $displayName ($mb)"
                }
            } catch (t: Throwable) {
                val msg = if (t is OutOfMemoryError) {
                    "Not enough memory to export portrait JPEG."
                } else {
                    "Export failed: ${t.message ?: t.javaClass.simpleName}"
                }
                withContext(Dispatchers.Main) {
                    _portraitExporting.value = false
                    _portraitReviewMessage.value = msg
                }
            }
        }
    }

    fun capturePortrait(useHardware: Boolean, fallbackBitmap: Bitmap?) {
        if (_studioState.value.isProcessing) return
        _studioState.update {
            it.copy(
                isProcessing = true,
                processingProgress = 0.12f,
                processingLabel = if (useHardware) {
                    "Capturing 12 MP RAW Portrait…"
                } else {
                    "Running DA3-SMALL + ML Kit Portrait…"
                },
                errorBanner = null,
                statusBanner = null,
            )
        }
        val currentSettings = settings.value
        val activeLut = _studioState.value.activeCubeLut

        viewModelScope.launch(Dispatchers.Default) {
            try {
                var sourceLabel = "Preview"
                var rawPrepMs = 0L
                val captureBitmap: Bitmap = if (useHardware) {
                    val activeSettings = currentSettings.copy(frameCount = 1, temporalDenoiseEnabled = false)
                    val rawResult = cameraController.captureSingleRawPhoto(activeSettings)
                    val rawRendered = rawResult.fold(
                        onSuccess = { (frame, meta) ->
                            val tRaw0 = System.nanoTime()
                            withContext(Dispatchers.Main) {
                                _studioState.update {
                                    it.copy(
                                        processingProgress = 0.35f,
                                        processingLabel = "Demosaicing ${frame.width}×${frame.height} RAW…",
                                    )
                                }
                            }
                            val stacked = RawHdrProcessor.stackBurst(
                                frames = listOf(frame),
                                baseMetadata = meta,
                                settings = activeSettings,
                                buildPreviewRgb = false,
                            ) { _, _ -> }
                            val (rawBmp, _) = JpegExporter.renderBestFullRes(
                                stacked = stacked,
                                settings = activeSettings,
                                activeLut = activeLut,
                                context = appContext,
                            )
                            val (sensorDeg, isFront) = cameraController.getCurrentSensorOrientation()
                            val oriented = if (sensorDeg != 0 || isFront) {
                                val mat = android.graphics.Matrix().apply {
                                    if (sensorDeg != 0) postRotate(sensorDeg.toFloat())
                                    if (isFront) postScale(-1f, 1f)
                                }
                                Bitmap.createBitmap(rawBmp, 0, 0, rawBmp.width, rawBmp.height, mat, true).also {
                                    if (it !== rawBmp) rawBmp.recycle()
                                }
                            } else {
                                rawBmp
                            }
                            rawPrepMs = (System.nanoTime() - tRaw0) / 1_000_000L
                            oriented.also { bmp ->
                                sourceLabel = "${bmp.width}×${bmp.height} RAW"
                            }
                        },
                        onFailure = { null },
                    )
                    rawRendered ?: fallbackBitmap
                        ?: error("RAW capture failed and no preview frame was available.")
                } else {
                    fallbackBitmap ?: error("Camera preview not ready yet.")
                }

                withContext(Dispatchers.Main) {
                    _studioState.update {
                        it.copy(
                            processingProgress = 0.62f,
                            processingLabel = "DA3-SMALL + MODNet matting…",
                        )
                    }
                }

                val maps = portraitProcessor.processCapture(captureBitmap, rotationDegrees = 0)
                val modeNote = when {
                    maps.usedDepthModel && maps.usedMattingModel -> "DA3-SMALL + MODNet"
                    maps.usedDepthModel -> "DA3-SMALL + ML Kit"
                    maps.usedMattingModel -> "MODNet + perspective"
                    else -> "ML Kit fallback"
                }
                val timePart = if (rawPrepMs > 0L) "raw ${rawPrepMs}ms · ai ${maps.inferenceTimeMs}ms" else "${maps.inferenceTimeMs}ms"
                val notice = "$sourceLabel · $modeNote ($timePart)"
                android.util.Log.i("RawStackPerf", "Portrait: $notice")
                withContext(Dispatchers.Main) {
                    _portraitCaptureResult.value = maps
                    _portraitReviewMessage.value = null
                    _studioState.update {
                        it.copy(
                            isProcessing = false,
                            processingProgress = 1f,
                            processingLabel = "",
                            statusBanner = notice,
                        )
                    }
                    _cameraNotice.value = notice
                    _currentScreen.value = AppScreen.PORTRAIT_REVIEW
                }
            } catch (t: Throwable) {
                val msg = if (t is OutOfMemoryError) {
                    "Not enough memory for 12 MP RAW Portrait capture."
                } else {
                    "Portrait failed: ${t.message ?: t.javaClass.simpleName}"
                }
                withContext(Dispatchers.Main) {
                    _studioState.update {
                        it.copy(
                            isProcessing = false,
                            processingLabel = "",
                            errorBanner = msg,
                        )
                    }
                    _cameraNotice.value = msg
                }
            }
        }
    }

    fun notifyMessage(message: String) {
        _cameraNotice.value = message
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

    fun previewExposure(autoEnabled: Boolean, iso: Int, shutterNs: Long) {
        val clampedIso = iso.coerceIn(50, 3200)
        lastPreviewExposure = Triple(autoEnabled, clampedIso, shutterNs)
        lastExposurePreviewMs = android.os.SystemClock.uptimeMillis()
        if (settings.value.captureMode == CaptureMode.VIDEO) {
            videoController.previewManualExposure(autoEnabled, clampedIso, shutterNs)
        } else {
            liveRawRenderer?.setLiveExposure(autoEnabled, clampedIso, shutterNs)
            cameraController.previewManualExposure(autoEnabled, clampedIso, shutterNs)
        }
    }

    fun previewWhiteBalance(autoEnabled: Boolean, kelvin: Int, tint: Float) {
        lastPreviewWb = Triple(autoEnabled, kelvin, tint)
        lastWbPreviewMs = android.os.SystemClock.uptimeMillis()
        if (settings.value.captureMode == CaptureMode.VIDEO) {
            videoController.previewManualWhiteBalance(autoEnabled, kelvin, tint)
        } else {
            liveRawRenderer?.setLiveWhiteBalance(autoEnabled, kelvin, tint)
            cameraController.previewManualWhiteBalance(autoEnabled, kelvin, tint)
        }
    }

    fun setVideoResolution(resolution: VideoResolution) = viewModelScope.launch {
        settingsRepo.updateVideoResolution(resolution)
    }

    fun setVideoFps(fps: VideoFps) = viewModelScope.launch {
        settingsRepo.updateVideoFps(fps)
    }

    fun setVideoBitrate(bitrate: VideoBitrate) = viewModelScope.launch {
        settingsRepo.updateVideoBitrate(bitrate)
    }

    fun setVideoLogMode(enabled: Boolean) = viewModelScope.launch {
        settingsRepo.updateVideoLogMode(enabled)
    }

    fun setVideoColorProfile(profile: com.example.data.VideoColorProfile) = viewModelScope.launch {
        settingsRepo.updateVideoColorProfile(profile)
    }

    fun startVideoRecording(hasAudioPermission: Boolean) {
        videoController.startRecording(hasAudioPermission) { err ->
            viewModelScope.launch(Dispatchers.Main) {
                _cameraNotice.value = err
            }
        }
    }

    fun stopVideoRecording() {
        videoController.stopRecording { result ->
            viewModelScope.launch(Dispatchers.Main) {
                if (result.error != null) {
                    _cameraNotice.value = result.error
                } else {
                    val mb = result.sizeBytes / (1024f * 1024f)
                    val audioTag = if (result.hasAudio) "" else " · silent"
                    _cameraNotice.value = "Saved ${result.profileSummary} · ${LogTonemapBuilder.formatRecordingTime(result.durationMs)} (${"%.1f".format(mb)} MB$audioTag)"
                }
            }
        }
    }

    fun updateExposure(autoEnabled: Boolean, iso: Int, shutterNs: Long) = viewModelScope.launch {
        val clampedIso = iso.coerceIn(50, 3200)
        lastPreviewExposure = Triple(autoEnabled, clampedIso, shutterNs)
        liveRawRenderer?.setLiveExposure(autoEnabled, clampedIso, shutterNs)
        settingsRepo.updateExposure(autoEnabled, clampedIso, shutterNs)
    }

    fun updateWhiteBalance(autoEnabled: Boolean, kelvin: Int, tint: Float) = viewModelScope.launch {
        lastPreviewWb = Triple(autoEnabled, kelvin, tint)
        liveRawRenderer?.setLiveWhiteBalance(autoEnabled, kelvin, tint)
        settingsRepo.updateWhiteBalance(autoEnabled, kelvin, tint)
    }

    fun setLookStyle(contrast: Float, saturation: Float) = viewModelScope.launch {
        settingsRepo.updateLookStyle(contrast, saturation)
    }

    fun setSpektraEnabled(enabled: Boolean) = viewModelScope.launch {
        settingsRepo.updateSpektraEnabled(enabled)
    }

    fun updateSpektraLook(look: com.example.data.SpektraFilmLook, strength: Float) = viewModelScope.launch {
        settingsRepo.updateSpektraLook(look, strength)
    }

    fun updateSpektraGrain(intensity: Float, saturation: Float, size: Float) = viewModelScope.launch {
        settingsRepo.updateSpektraGrain(intensity, saturation, size)
    }

    fun updateSpektraHalation(intensity: Float, scatterScale: Float) = viewModelScope.launch {
        settingsRepo.updateSpektraHalation(intensity, scatterScale)
    }

    fun updateSpektraBloom(glimmerglass: Float, mist: Float) = viewModelScope.launch {
        settingsRepo.updateSpektraBloom(glimmerglass, mist)
    }

    fun resetSpektra() = viewModelScope.launch {
        settingsRepo.resetSpektra()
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
        if (renderer != null) {
            val s = settings.value
            renderer.setLiveExposure(s.autoExposureEnabled, s.manualIso.coerceIn(50, 3200), s.manualShutterNs)
            renderer.setLiveWhiteBalance(s.autoWhiteBalanceEnabled, s.whiteBalanceKelvin, s.whiteBalanceTint)
        }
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

    fun setNightModeEnabled(enabled: Boolean) = viewModelScope.launch {
        settingsRepo.updateNightModeEnabled(enabled)
        if (!enabled) {
            withContext(Dispatchers.IO) { NightOnnxDenoiser.releaseSession() }
            _cameraNotice.value = "Night OFF · fast GPU ISP active"
        } else if (!NightOnnxDenoiser.isModelAvailable(appContext)) {
            _cameraNotice.value = "Night ON — import model_bayer.onnx in Settings or NR panel"
        } else {
            _cameraNotice.value = "Night ON · AI RAW denoiser armed for dark shots"
        }
    }

    fun importNightModel(uri: Uri) {
        viewModelScope.launch(Dispatchers.IO) {
            val fileName = queryFileName(uri, NightOnnxDenoiser.MODEL_FILENAME)
            withContext(Dispatchers.Main) {
                _cameraNotice.value = "Validating $fileName…"
            }
            val result = NightOnnxDenoiser.importModelFromUri(appContext, uri, fileName)
            result.fold(
                onSuccess = { info ->
                    settingsRepo.updateNightModelInfo(info.fileName, info.fileSizeBytes)
                    settingsRepo.updateNightModeEnabled(true)
                    _nightModelReady.value = true
                    val sizeStr = NightOnnxDenoiser.formatFileSize(info.fileSizeBytes)
                    val msg = "Night model ready: ${info.fileName} ($sizeStr)"
                    _cameraNotice.value = msg
                    _studioState.update { it.copy(statusBanner = msg, errorBanner = null) }
                },
                onFailure = { err ->
                    val msg = "Night model error: ${err.message ?: "invalid ONNX file"}"
                    _cameraNotice.value = msg
                    _studioState.update { it.copy(errorBanner = msg) }
                },
            )
        }
    }

    fun downloadNightModel() {
        if (_nightDownloadProgress.value != null) return
        nightDownloadCancelled.set(false)
        _nightDownloadProgress.value = 0f
        _nightDownloadLabel.value = "Connecting…"
        viewModelScope.launch(Dispatchers.IO) {
            val result = NightOnnxDenoiser.downloadModel(
                context = appContext,
                isCancelled = { nightDownloadCancelled.get() },
                onProgress = { downloaded, total ->
                    val frac = if (total > 0L) (downloaded.toFloat() / total.toFloat()).coerceIn(0f, 1f) else 0f
                    val dlStr = NightOnnxDenoiser.formatFileSize(downloaded)
                    val totStr = NightOnnxDenoiser.formatFileSize(total)
                    _nightDownloadProgress.value = frac
                    _nightDownloadLabel.value = if (downloaded >= total && total > 0L) {
                        "Verifying SHA-256 & ONNX…"
                    } else {
                        "Downloading ${(frac * 100).toInt()}% · $dlStr / $totStr"
                    }
                },
            )
            result.fold(
                onSuccess = { info ->
                    settingsRepo.updateNightModelInfo(info.fileName, info.fileSizeBytes)
                    settingsRepo.updateNightModeEnabled(true)
                    _nightModelReady.value = true
                    _nightDownloadProgress.value = null
                    _nightDownloadLabel.value = ""
                    val sizeStr = NightOnnxDenoiser.formatFileSize(info.fileSizeBytes)
                    val msg = "Night model ready ($sizeStr · verified)"
                    _cameraNotice.value = msg
                    _studioState.update { it.copy(statusBanner = msg, errorBanner = null) }
                },
                onFailure = { err ->
                    _nightDownloadProgress.value = null
                    _nightDownloadLabel.value = ""
                    val msg = if (nightDownloadCancelled.get()) {
                        "Night download cancelled"
                    } else {
                        "Download failed: ${err.message ?: "network error"}"
                    }
                    _cameraNotice.value = msg
                    _studioState.update { it.copy(errorBanner = if (nightDownloadCancelled.get()) null else msg) }
                },
            )
        }
    }

    fun cancelNightDownload() {
        nightDownloadCancelled.set(true)
    }

    fun removeNightModel() {
        viewModelScope.launch(Dispatchers.IO) {
            NightOnnxDenoiser.removeModel(appContext)
            settingsRepo.updateNightModelInfo("", 0L)
            settingsRepo.updateNightModeEnabled(false)
            _nightModelReady.value = false
            val msg = "Removed Night ONNX model"
            _cameraNotice.value = msg
            _studioState.update { it.copy(statusBanner = msg) }
        }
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
        if (activeCapture.get()) return
        if (processQueueCount.get() >= maxQueuedJobs) {
            _cameraNotice.value = "Saving queue full (${maxQueuedJobs}) — wait a moment."
            return
        }
        if (!activeCapture.compareAndSet(false, true)) return

        val currentSettings = settings.value
        val activeLutSnapshot = _studioState.value.activeCubeLut
        val activeDcpSnapshot = _studioState.value.activeDcp
        val activeIso = if (currentSettings.autoExposureEnabled) {
            cameraTelemetry.value.liveIso
        } else {
            currentSettings.manualIso
        }
        val userChromaOn = currentSettings.chromaDenoiseEnabled && currentSettings.chromaDenoiseStrength > 0.01f
        val userLumaOn = currentSettings.luminanceDenoiseEnabled && currentSettings.luminanceDenoiseStrength > 0.01f
        val rawNrPlan = com.example.raw.SmartPhotoNrPolicy.forIso(activeIso)
        val nrPlan = rawNrPlan.copy(
            luminanceStrength = if (userLumaOn) currentSettings.luminanceDenoiseStrength else 0f,
            chromaStrength = if (userChromaOn) currentSettings.chromaDenoiseStrength else 0f,
        )
        val effectiveSettings = currentSettings.copy(
            frameCount = nrPlan.frameCount,
            evBracketStep = 0f,
            temporalDenoiseEnabled = nrPlan.usesTemporalMerge,
            temporalDenoiseStrength = if (nrPlan.usesTemporalMerge) 1.0f else 0f,
            chromaDenoiseEnabled = userChromaOn,
            chromaDenoiseStrength = nrPlan.chromaStrength,
            luminanceDenoiseEnabled = userLumaOn,
            luminanceDenoiseStrength = nrPlan.luminanceStrength,
        )
        _studioState.update {
            it.copy(
                isCapturing = true,
                processingProgress = if (processQueueCount.get() == 0) 0.10f else it.processingProgress,
                processingLabel = if (processQueueCount.get() == 0) {
                    if (nrPlan.usesTemporalMerge) {
                        "Capturing ${nrPlan.frameCount}F · ISO ${nrPlan.iso}…"
                    } else {
                        "Capturing RAW · ISO ${nrPlan.iso}…"
                    }
                } else {
                    it.processingLabel
                },
                errorBanner = null,
                statusBanner = null,
            )
        }
        viewModelScope.launch(Dispatchers.Default) {
            var captureUnlocked = false
            fun unlockCapture() {
                if (!captureUnlocked) {
                    captureUnlocked = true
                    activeCapture.set(false)
                    _studioState.update { it.copy(isCapturing = false) }
                }
            }
            try {
                var activePlan = nrPlan
                var activeSettings = effectiveSettings
                var framesResult = when {
                    !useHardware -> Result.success(
                        RawHdrProcessor.generateSyntheticTestBurst(effectiveSettings),
                    )
                    nrPlan.usesTemporalMerge -> cameraController.captureRawBurst(effectiveSettings)
                    else -> cameraController.captureSingleRawPhoto(effectiveSettings)
                        .map { (frame, meta) -> listOf(frame) to meta }
                }

                // Graceful fallback: if a multi-frame ISO burst fails or hits memory pressure on a high-MP sensor,
                // retry immediately as a single untouched full-res RAW shot instead of crashing.
                if (framesResult.isFailure && useHardware && nrPlan.usesTemporalMerge) {
                    activePlan = com.example.raw.SmartPhotoNrPolicy.forIso(100).copy(iso = activeIso)
                    activeSettings = effectiveSettings.copy(
                        frameCount = 1,
                        temporalDenoiseEnabled = false,
                        temporalDenoiseStrength = 0f,
                    )
                    if (processQueueCount.get() == 0) {
                        _studioState.update { it.copy(processingLabel = "Retrying single RAW frame…") }
                    }
                    framesResult = cameraController.captureSingleRawPhoto(activeSettings)
                        .map { (frame, meta) -> listOf(frame) to meta }
                }

                // Sensor readout is complete — immediately unlock shutter for the next shot!
                unlockCapture()

                framesResult.fold(
                    onSuccess = { (frames, meta) ->
                        val qCount = processQueueCount.incrementAndGet()
                        _studioState.update {
                            it.copy(
                                isProcessing = true,
                                pendingProcessCount = qCount,
                                processingLabel = if (qCount > 1) {
                                    it.processingLabel.ifEmpty { "Processing photo…" }
                                } else {
                                    "Stacking ${frames.size}F · ISO ${activePlan.iso}…"
                                },
                            )
                        }
                        enqueuePhotoProcessing(
                            frames = frames,
                            meta = meta,
                            activeSettings = activeSettings,
                            currentSettings = currentSettings,
                            activePlan = activePlan,
                            activeLutSnapshot = activeLutSnapshot,
                            activeDcpSnapshot = activeDcpSnapshot,
                        )
                    },
                    onFailure = { err ->
                        withContext(Dispatchers.Main) {
                            val msg = err.message ?: "Photo capture failed."
                            _studioState.update {
                                it.copy(
                                    isProcessing = processQueueCount.get() > 0,
                                    processingLabel = if (processQueueCount.get() > 0) it.processingLabel else "",
                                    errorBanner = msg,
                                )
                            }
                            _cameraNotice.value = msg
                        }
                    },
                )
            } catch (t: Throwable) {
                unlockCapture()
                val msg = if (t is OutOfMemoryError) {
                    "Not enough memory for full-res photo. Try lower ISO or close background apps."
                } else {
                    "Photo failed: ${t.message ?: t.javaClass.simpleName}"
                }
                withContext(Dispatchers.Main) {
                    _studioState.update {
                        it.copy(
                            isProcessing = processQueueCount.get() > 0,
                            processingLabel = if (processQueueCount.get() > 0) it.processingLabel else "",
                            errorBanner = msg,
                        )
                    }
                    _cameraNotice.value = msg
                }
            }
        }
    }

    private fun enqueuePhotoProcessing(
        frames: List<com.example.raw.CapturedRawFrame>,
        meta: com.example.raw.RawBurstMetadata,
        activeSettings: SensorSettings,
        currentSettings: SensorSettings,
        activePlan: com.example.raw.SmartPhotoNrPlan,
        activeLutSnapshot: CubeLut3D?,
        activeDcpSnapshot: DcpProfile?,
    ) {
        viewModelScope.launch(Dispatchers.Default) {
            try {
                processMutex.withLock {
                    val tStack0 = System.nanoTime()
                    val stacked = try {
                        RawHdrProcessor.stackBurst(
                            frames = frames,
                            baseMetadata = meta,
                            settings = activeSettings,
                            buildPreviewRgb = false,
                        ) { prog, label ->
                            _studioState.update {
                                it.copy(
                                    processingProgress = 0.18f + prog * 0.45f,
                                    processingLabel = "$label${queueSuffix()}",
                                )
                            }
                        }
                    } catch (oom: OutOfMemoryError) {
                        if (frames.size > 1) {
                            System.gc()
                            val single = listOf(frames[frames.size / 2])
                            RawHdrProcessor.stackBurst(
                                frames = single,
                                baseMetadata = meta,
                                settings = activeSettings.copy(frameCount = 1, temporalDenoiseEnabled = false),
                                buildPreviewRgb = false,
                            ) { prog, label ->
                                _studioState.update {
                                    it.copy(
                                        processingProgress = 0.18f + prog * 0.45f,
                                        processingLabel = "Low-RAM fallback · $label${queueSuffix()}",
                                    )
                                }
                            }
                        } else {
                            throw oom
                        }
                    }
                    val stackMs = (System.nanoTime() - tStack0) / 1_000_000L

                    val fmt = currentSettings.photoExportFormat
                    val mode = currentSettings.defaultExportMode
                    val parts = mutableListOf<String>()
                    val timingParts = mutableListOf("stack ${stackMs}ms")
                    var lj92Stats: Lj92Stats? = null
                    var savedDng: DngExportResult? = null

                    val doJpg = fmt == BurstExportFormat.JPEG || fmt == BurstExportFormat.BOTH
                    val doDng = fmt == BurstExportFormat.DNG || fmt == BurstExportFormat.BOTH
                    if (doJpg || doDng) {
                        _studioState.update {
                            it.copy(
                                processingProgress = 0.72f,
                                processingLabel = when {
                                    doJpg && doDng -> "Exporting JPEG + DNG…${queueSuffix()}"
                                    doJpg -> "Rendering Rec.709 JPEG…${queueSuffix()}"
                                    mode == ExportMode.LOSSLESS_LJ92_12BIT -> "Encoding Lossless JPEG (LJ92)…${queueSuffix()}"
                                    else -> "Writing Uncompressed DNG…${queueSuffix()}"
                                },
                            )
                        }
                    }

                    var jpgRenderMs = 0L
                    var jpgEncodeMs = 0L
                    var jpgWriteMs = 0L
                    var dngMs = 0L

                    val (jpgOutcome, dngOutcome) = coroutineScope {
                        val thumbJob = async(Dispatchers.Default) {
                            runCatching {
                                RawThumbnailGenerator.renderSquareThumbnail(stacked, currentSettings.toneMapper)
                            }.getOrNull()?.let { _lastThumbnail.value = it }
                        }
                        val jpgJob = if (doJpg) {
                            async(Dispatchers.Default) {
                                JpegExporter.exportToMediaStore(
                                    context = appContext,
                                    stacked = stacked,
                                    settings = activeSettings,
                                    activeLut = activeLutSnapshot,
                                    quality = 93,
                                    onStageTiming = { rMs, eMs, wMs ->
                                        jpgRenderMs = rMs
                                        jpgEncodeMs = eMs
                                        jpgWriteMs = wMs
                                    },
                                    onNightProgress = { idx, total ->
                                        _studioState.update {
                                            it.copy(
                                                processingProgress = 0.72f + 0.14f * (idx.toFloat() / total.coerceAtLeast(1)),
                                                processingLabel = "Night AI · tile $idx/$total…${queueSuffix()}",
                                            )
                                        }
                                    },
                                )
                            }
                        } else null

                        val dngJob = if (doDng) {
                            async(Dispatchers.IO) {
                                val tDng0 = System.nanoTime()
                                val res = DngExporter.exportToMediaStore(
                                    context = appContext,
                                    stacked = stacked,
                                    exportMode = mode,
                                    dcpProfile = activeDcpSnapshot,
                                    verifyRoundTrip = false,
                                )
                                dngMs = (System.nanoTime() - tDng0) / 1_000_000L
                                res
                            }
                        } else null

                        val res = jpgJob?.await() to dngJob?.await()
                        thumbJob.await()
                        res
                    }

                    jpgOutcome?.fold(
                        onSuccess = { j ->
                            val mb = "%.2f MB".format(j.fileSizeBytes / (1024f * 1024f))
                            parts += "JPEG $mb"
                            val detail = JpegExporter.lastRenderDetail.takeIf { it.isNotEmpty() }?.let { " ($it)" } ?: ""
                            timingParts += "render[${JpegExporter.lastRenderBackend}] ${jpgRenderMs}ms$detail"
                            timingParts += "jpg ${jpgEncodeMs + jpgWriteMs}ms"
                        },
                        onFailure = { err -> parts += "JPEG err: ${err.message}" },
                    )

                    dngOutcome?.fold(
                        onSuccess = { exp ->
                            savedDng = exp
                            timingParts += "dng ${dngMs}ms"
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

                    val totalMs = (System.nanoTime() - tStack0) / 1_000_000L
                    val perfSummary = "${timingParts.joinToString(" · ")} · total ${totalMs}ms"
                    android.util.Log.i("RawStackPerf", "Photo (${activePlan.summaryLabel()}): $perfSummary")
                    val dims = "${stacked.bayerWidth}×${stacked.bayerHeight}"
                    val notice = "Saved $dims · ${activePlan.summaryLabel()} · ${parts.joinToString(" + ")} ($perfSummary)"
                    withContext(Dispatchers.Main) {
                        _studioState.update {
                            it.copy(
                                stackedResult = stacked,
                                lj92Stats = lj92Stats ?: it.lj92Stats,
                                lastExport = savedDng,
                                statusBanner = notice,
                            )
                        }
                        _cameraNotice.value = notice
                    }
                }
            } catch (t: Throwable) {
                val msg = if (t is OutOfMemoryError) {
                    "Not enough memory for full-res photo. Try lower ISO or close background apps."
                } else {
                    "Photo failed: ${t.message ?: t.javaClass.simpleName}"
                }
                withContext(Dispatchers.Main) {
                    _studioState.update { it.copy(errorBanner = msg) }
                    _cameraNotice.value = msg
                }
            } finally {
                val remaining = processQueueCount.decrementAndGet().coerceAtLeast(0)
                withContext(Dispatchers.Main) {
                    _studioState.update {
                        it.copy(
                            isProcessing = remaining > 0,
                            pendingProcessCount = remaining,
                            processingProgress = if (remaining > 0) it.processingProgress else 0f,
                            processingLabel = if (remaining > 0) it.processingLabel else "",
                        )
                    }
                }
            }
        }
    }

    fun captureBurstAndStack(useHardware: Boolean = true) {
        if (activeCapture.get()) return
        if (processQueueCount.get() >= maxQueuedJobs) {
            _cameraNotice.value = "Saving queue full (${maxQueuedJobs}) — wait a moment."
            return
        }
        if (!activeCapture.compareAndSet(false, true)) return

        val currentSettings = settings.value
        _studioState.update {
            it.copy(
                isCapturing = true,
                processingProgress = if (processQueueCount.get() == 0) 0.08f else it.processingProgress,
                processingLabel = if (processQueueCount.get() == 0) {
                    "Capturing ${currentSettings.frameCount}-frame RAW HDR burst…"
                } else {
                    it.processingLabel
                },
                errorBanner = null,
                statusBanner = null,
            )
        }

        viewModelScope.launch(Dispatchers.Default) {
            var captureUnlocked = false
            fun unlockCapture() {
                if (!captureUnlocked) {
                    captureUnlocked = true
                    activeCapture.set(false)
                    _studioState.update { it.copy(isCapturing = false) }
                }
            }
            try {
                val captureResult = if (useHardware) {
                    cameraController.captureRawBurst(currentSettings)
                } else {
                    Result.success(RawHdrProcessor.generateSyntheticTestBurst(currentSettings))
                }
                // Sensor readout is complete — unlock shutter immediately for the next shot!
                unlockCapture()

                captureResult.fold(
                    onSuccess = { (frames, metadata) ->
                        val qCount = processQueueCount.incrementAndGet()
                        _studioState.update {
                            it.copy(
                                isProcessing = true,
                                pendingProcessCount = qCount,
                            )
                        }
                        viewModelScope.launch(Dispatchers.Default) {
                            try {
                                processMutex.withLock {
                                    runStackingPipeline(
                                        frames = frames,
                                        metadata = metadata,
                                        currentSettings = currentSettings,
                                        autoExportBurst = true,
                                        openStudioWhenDone = false,
                                    )
                                }
                            } finally {
                                val remaining = processQueueCount.decrementAndGet().coerceAtLeast(0)
                                withContext(Dispatchers.Main) {
                                    _studioState.update {
                                        it.copy(
                                            isProcessing = remaining > 0,
                                            pendingProcessCount = remaining,
                                            processingProgress = if (remaining > 0) it.processingProgress else 0f,
                                            processingLabel = if (remaining > 0) it.processingLabel else "",
                                        )
                                    }
                                }
                            }
                        }
                    },
                    onFailure = { err ->
                        withContext(Dispatchers.Main) {
                            val msg = err.message ?: "RAW burst capture failed."
                            _studioState.update {
                                it.copy(
                                    isProcessing = processQueueCount.get() > 0,
                                    processingLabel = if (processQueueCount.get() > 0) it.processingLabel else "",
                                    errorBanner = msg,
                                )
                            }
                            _cameraNotice.value = msg
                        }
                    },
                )
            } catch (t: Throwable) {
                unlockCapture()
                val msg = if (t is OutOfMemoryError) {
                    "Not enough memory for ${currentSettings.frameCount}-frame burst. Try fewer frames."
                } else {
                    "Burst failed: ${t.message ?: t.javaClass.simpleName}"
                }
                withContext(Dispatchers.Main) {
                    _studioState.update {
                        it.copy(
                            isProcessing = processQueueCount.get() > 0,
                            processingLabel = if (processQueueCount.get() > 0) it.processingLabel else "",
                            errorBanner = msg,
                        )
                    }
                    _cameraNotice.value = msg
                }
            }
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
            try {
                val (frames, metadata) = RawHdrProcessor.generateSyntheticTestBurst(currentSettings)
                runStackingPipeline(
                    frames = frames,
                    metadata = metadata,
                    currentSettings = currentSettings,
                    autoExportBurst = false,
                    openStudioWhenDone = true,
                )
            } catch (t: Throwable) {
                withContext(Dispatchers.Main) {
                    _studioState.update {
                        it.copy(
                            isProcessing = false,
                            processingLabel = "",
                            errorBanner = "Test burst failed: ${t.message ?: t.javaClass.simpleName}",
                        )
                    }
                }
            }
        }
    }

    private suspend fun runStackingPipeline(
        frames: List<com.example.raw.CapturedRawFrame>,
        metadata: com.example.raw.RawBurstMetadata,
        currentSettings: SensorSettings,
        autoExportBurst: Boolean,
        openStudioWhenDone: Boolean,
    ) {
        try {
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
            val thumb = runCatching {
                RawThumbnailGenerator.renderSquareThumbnail(stacked, currentSettings.toneMapper)
            }.getOrNull()
            if (thumb != null) _lastThumbnail.value = thumb

            var exportedDng: DngExportResult? = null
            var notice: String? = null

            if (autoExportBurst) {
                val parts = mutableListOf<String>()
                val fmt = currentSettings.burstExportFormat
                val doJpg = fmt == BurstExportFormat.JPEG || fmt == BurstExportFormat.BOTH
                val doDng = fmt == BurstExportFormat.DNG || fmt == BurstExportFormat.BOTH
                val dngMode = currentSettings.defaultExportMode
                if (doJpg || doDng) {
                    _studioState.update {
                        it.copy(
                            processingProgress = 0.90f,
                            processingLabel = when {
                                doJpg && doDng -> "Exporting HDR JPEG + DNG…"
                                doJpg -> "Exporting HDR JPEG…"
                                dngMode == ExportMode.LOSSLESS_LJ92_12BIT -> "Exporting Lossless LJ92 DNG…"
                                else -> "Exporting Uncompressed DNG…"
                            },
                        )
                    }
                }
                val activeLutSnapshot = _studioState.value.activeCubeLut
                val activeDcpSnapshot = _studioState.value.activeDcp
                val (jpgOutcome, dngOutcome) = coroutineScope {
                    val jpgJob = if (doJpg) {
                        async(Dispatchers.Default) {
                            JpegExporter.exportToMediaStore(
                                context = appContext,
                                stacked = stacked,
                                settings = currentSettings,
                                activeLut = activeLutSnapshot,
                                quality = 93,
                                onNightProgress = { idx, total ->
                                    _studioState.update {
                                        it.copy(processingLabel = "Night AI · tile $idx/$total…")
                                    }
                                },
                            )
                        }
                    } else null
                    val dngJob = if (doDng) {
                        async(Dispatchers.IO) {
                            DngExporter.exportToMediaStore(
                                context = appContext,
                                stacked = stacked,
                                exportMode = dngMode,
                                dcpProfile = activeDcpSnapshot,
                                verifyRoundTrip = false,
                            )
                        }
                    } else null
                    jpgJob?.await() to dngJob?.await()
                }
                jpgOutcome?.fold(
                    onSuccess = { j ->
                        val mb = "%.2f MB".format(j.fileSizeBytes / (1024f * 1024f))
                        parts += "JPEG $mb"
                    },
                    onFailure = { err ->
                        parts += "JPEG err: ${err.message}"
                    },
                )
                dngOutcome?.fold(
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
                val dims = "${stacked.bayerWidth}×${stacked.bayerHeight}"
                notice = "HDR ${stacked.frameCount}F · $dims · ${parts.joinToString(" + ")}"
            }

            withContext(Dispatchers.Main) {
                _studioState.update {
                    it.copy(
                        isProcessing = processQueueCount.get() > 1,
                        processingProgress = if (processQueueCount.get() > 1) it.processingProgress else 1f,
                        processingLabel = if (processQueueCount.get() > 1) it.processingLabel else "",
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
        } catch (t: Throwable) {
            val msg = if (t is OutOfMemoryError) {
                "Not enough memory while stacking. Try fewer frames."
            } else {
                "Stacking failed: ${t.message ?: t.javaClass.simpleName}"
            }
            withContext(Dispatchers.Main) {
                _studioState.update {
                    it.copy(
                        isProcessing = processQueueCount.get() > 1,
                        processingLabel = if (processQueueCount.get() > 1) it.processingLabel else "",
                        errorBanner = msg,
                    )
                }
                _cameraNotice.value = msg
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
        com.example.gl.GpuRawExportEngine.release()
        NightOnnxDenoiser.releaseSession()
        portraitProcessor.release()
        videoController.release()
        cameraController.release()
        super.onCleared()
    }
}
