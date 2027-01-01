package com.example.ui.screens

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBars
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBars
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.CameraAlt
import androidx.compose.material.icons.outlined.Cameraswitch
import androidx.compose.material.icons.outlined.Contrast
import androidx.compose.material.icons.outlined.Eco
import androidx.compose.material.icons.outlined.Filter
import androidx.compose.material.icons.outlined.Grain
import androidx.compose.material.icons.outlined.HdrStrong
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.example.R
import com.example.camera.Camera2RawController
import com.example.camera.CameraStatus
import com.example.camera.CameraUiTelemetry
import com.example.camera.LiveHistogramData
import com.example.color.CubeLut3D
import com.example.color.ImportedLutEntry
import com.example.data.AspectRatioOption
import com.example.data.BokehStyle
import com.example.data.BurstExportFormat
import com.example.data.CaptureMode
import com.example.data.ExportMode
import com.example.data.GridOverlayMode
import com.example.data.SensorSettings
import com.example.data.SpektraFilmLook
import com.example.data.ToneMapperMode
import com.example.data.VideoBitrate
import com.example.data.VideoColorProfile
import com.example.data.VideoFps
import com.example.data.VideoResolution
import com.example.gl.BokehGlSurfaceView
import com.example.gl.BokehRenderParams
import com.example.gl.BokehRenderer
import com.example.gl.LiveRawGlRenderer
import com.example.gl.LiveRawGlSurfaceView
import com.example.gl.LiveRawPreviewParams
import com.example.portrait.PortraitProcessor
import com.example.raw.SpektraEffectsProcessor
import com.example.video.Camera2VideoController
import com.example.video.LogTonemapBuilder
import com.example.video.VideoState
import com.example.video.VideoTelemetry
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlin.math.roundToInt

@Composable
fun ViewfinderScreen(
    cameraController: Camera2RawController,
    telemetry: CameraUiTelemetry,
    liveHistogram: LiveHistogramData?,
    settings: SensorSettings,
    hasCameraPermission: Boolean,
    hasStackedResult: Boolean,
    lastThumbnail: Bitmap?,
    activeCubeLut: CubeLut3D?,
    importedLuts: List<ImportedLutEntry>,
    isProcessing: Boolean,
    isCapturing: Boolean = false,
    processingProgress: Float,
    processingLabel: String,
    cameraNotice: String?,
    volumeShutterTrigger: Int,
    onDismissNotice: () -> Unit,
    onRequestPermission: () -> Unit,
    onSelectCaptureMode: (CaptureMode) -> Unit,
    onShutterPhoto: (useHardware: Boolean) -> Unit,
    onShutterBurst: (useHardware: Boolean) -> Unit,
    onToggleGpuPreview: () -> Unit,
    onSelectToneMapper: (ToneMapperMode) -> Unit,
    onSetFrameCount: (Int) -> Unit,
    onSetEvStep: (Float) -> Unit,
    onSetBurstExportFormat: (BurstExportFormat) -> Unit,
    onSetPhotoExportFormat: (BurstExportFormat) -> Unit,
    onSetDefaultExportMode: (ExportMode) -> Unit,
    onSelectAspectRatio: (AspectRatioOption) -> Unit,
    onSetEvBias: (Float) -> Unit,
    onSetFocus: (autoOn: Boolean, manualNorm: Float) -> Unit,
    onToggleFocusPeaking: (Boolean) -> Unit,
    onToggleZebra: (Boolean) -> Unit,
    onToggleHistogram: (Boolean) -> Unit,
    onSetGridMode: (GridOverlayMode) -> Unit,
    onToggleHorizon: (Boolean) -> Unit,
    onSetSelfTimer: (Int) -> Unit,
    onUpdateCorrections: (dpcOn: Boolean, lscOn: Boolean) -> Unit,
    onSavePreset: (Int) -> Unit,
    onRecallPreset: (Int) -> Unit,
    onUpdateExposure: (autoOn: Boolean, iso: Int, shutterNs: Long) -> Unit,
    onUpdateWhiteBalance: (autoOn: Boolean, kelvin: Int, tint: Float) -> Unit,
    onPreviewExposure: (autoOn: Boolean, iso: Int, shutterNs: Long) -> Unit = { _, _, _ -> },
    onPreviewWhiteBalance: (autoOn: Boolean, kelvin: Int, tint: Float) -> Unit = { _, _, _ -> },
    onBindLiveRawRenderer: (LiveRawGlRenderer?) -> Unit,
    onUpdateNoiseReduction: (
        temporalOn: Boolean,
        temporalAmt: Float,
        chromaOn: Boolean,
        chromaAmt: Float,
        lumaOn: Boolean,
        lumaAmt: Float,
    ) -> Unit,
    onSelectLut: (ImportedLutEntry?) -> Unit,
    onDeleteLut: (ImportedLutEntry) -> Unit,
    onImportCubeLut: () -> Unit,
    onChangeLutStrength: (Float) -> Unit,
    onChangeLookStyle: (contrast: Float, saturation: Float) -> Unit,
    onOpenStudio: () -> Unit,
    onOpenSettings: () -> Unit,
    portraitProcessor: PortraitProcessor,
    portraitApertureFStop: Float,
    portraitBokehStyle: BokehStyle,
    portraitFocusPoint: Pair<Float, Float>,
    portraitEngineProvider: String,
    onChangePortraitAperture: (Float) -> Unit,
    onSelectPortraitBokehStyle: (BokehStyle) -> Unit,
    onSetPortraitFocusPoint: (Float, Float) -> Unit,
    onShutterPortrait: (useHardware: Boolean, fallbackBitmap: Bitmap?) -> Unit,
    nightModelReady: Boolean,
    nightDownloadProgress: Float?,
    nightDownloadLabel: String,
    onToggleNightMode: (Boolean) -> Unit,
    onDownloadNightModel: () -> Unit,
    onCancelNightDownload: () -> Unit,
    onImportNightModel: () -> Unit,
    onToggleSpektra: (Boolean) -> Unit,
    onUpdateSpektraLook: (look: SpektraFilmLook, strength: Float) -> Unit,
    onUpdateSpektraGrain: (intensity: Float, saturation: Float, size: Float) -> Unit,
    onUpdateSpektraHalation: (intensity: Float, scatterScale: Float) -> Unit,
    onUpdateSpektraBloom: (glimmerglass: Float, mist: Float) -> Unit,
    onResetSpektra: () -> Unit,
    videoController: Camera2VideoController,
    videoTelemetry: VideoTelemetry,
    hasAudioPermission: Boolean,
    onRequestAudioPermission: () -> Unit,
    onSelectVideoResolution: (VideoResolution) -> Unit,
    onSelectVideoFps: (VideoFps) -> Unit,
    onSelectVideoBitrate: (VideoBitrate) -> Unit,
    onToggleVideoLogMode: (Boolean) -> Unit,
    onSelectVideoColorProfile: (VideoColorProfile) -> Unit,
    onStartVideoRecording: () -> Unit,
    onStopVideoRecording: () -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val scope = rememberCoroutineScope()
    var textureRef by remember { mutableStateOf<SurfaceTexture?>(null) }
    var textureViewRef by remember { mutableStateOf<TextureView?>(null) }
    var bokehRendererRef by remember { mutableStateOf<BokehRenderer?>(null) }
    var viewfinderSize by remember { mutableStateOf(IntSize(1, 1)) }
    var activePanel by remember { mutableStateOf(CameraTopPanel.NONE) }
    var zoomExpanded by remember { mutableStateOf(false) }
    var videoZoomRatio by remember { mutableFloatStateOf(1.0f) }
    var audioPrompted by remember { mutableStateOf(false) }
    var videoFormatPickerOpen by remember { mutableStateOf(false) }

    val isPortrait = settings.captureMode == CaptureMode.PORTRAIT
    val isVideo = settings.captureMode == CaptureMode.VIDEO
    val isRecordingVideo = isVideo && videoTelemetry.state == VideoState.RECORDING
    val useRawGpuPreview = settings.gpuPreviewEnabled && !isPortrait && !isVideo

    // Photo mode pro interactive states
    var focusTapOffset by remember { mutableStateOf<Offset?>(null) }
    var holdingBypass by remember { mutableStateOf(false) }
    var splitCompareActive by remember { mutableStateOf(false) }
    var splitRatio by remember { mutableFloatStateOf(0.5f) }
    var shutterFlashAlpha by remember { mutableFloatStateOf(0f) }
    var countdownSeconds by remember { mutableIntStateOf(0) }
    var fallbackHistogram by remember { mutableStateOf<LiveHistogramData?>(null) }

    val progressAnim by animateFloatAsState(
        targetValue = if (telemetry.status == CameraStatus.CAPTURING_BURST && telemetry.burstTargetCount > 0) {
            telemetry.burstCapturedCount.toFloat() / telemetry.burstTargetCount.toFloat()
        } else if (isProcessing) {
            processingProgress
        } else 0f,
        animationSpec = spring(),
        label = "shutter_progress",
    )

    val canHardwareCapture = hasCameraPermission && telemetry.status == CameraStatus.PREVIEWING
    val shutterBusy = isCapturing || telemetry.status == CameraStatus.CAPTURING_BURST

    fun triggerCaptureNow() {
        haptic.performHapticFeedback(HapticFeedbackType.LongPress)
        if (settings.captureMode != CaptureMode.VIDEO) {
            scope.launch {
                shutterFlashAlpha = 0.72f
                delay(85)
                shutterFlashAlpha = 0f
            }
        }
        when (settings.captureMode) {
            CaptureMode.PHOTO -> onShutterPhoto(canHardwareCapture)
            CaptureMode.BURST -> onShutterBurst(canHardwareCapture)
            CaptureMode.PORTRAIT -> {
                val snap = runCatching {
                    val tv = textureViewRef
                    if (tv != null && tv.isAvailable) tv.getBitmap() else null
                }.getOrNull()
                onShutterPortrait(canHardwareCapture, snap)
            }
            CaptureMode.VIDEO -> {
                if (isRecordingVideo) onStopVideoRecording() else onStartVideoRecording()
            }
        }
    }

    fun startShutterSequence() {
        if (isVideo) {
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            if (isRecordingVideo) onStopVideoRecording() else onStartVideoRecording()
            return
        }
        if (shutterBusy) return
        if (countdownSeconds > 0) {
            countdownSeconds = 0
            return
        }
        val secs = if (settings.captureMode == CaptureMode.PHOTO) settings.selfTimerSeconds else 0
        if (secs <= 0) {
            triggerCaptureNow()
        } else {
            scope.launch {
                countdownSeconds = secs
                while (countdownSeconds > 0) {
                    haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    delay(1000)
                    if (countdownSeconds <= 0) return@launch
                    countdownSeconds -= 1
                }
                triggerCaptureNow()
            }
        }
    }

    // Hardware volume-key shutter trigger
    LaunchedEffect(volumeShutterTrigger) {
        if (volumeShutterTrigger > 0) {
            startShutterSequence()
        }
    }

    // Sample native Android TextureView when GPU RAW preview is OFF so live histogram always works (skipped in Video mode)
    LaunchedEffect(settings.histogramEnabled, settings.gpuPreviewEnabled, hasCameraPermission, isVideo) {
        if (!settings.histogramEnabled || settings.gpuPreviewEnabled || !hasCameraPermission || isVideo) {
            fallbackHistogram = null
            return@LaunchedEffect
        }
        while (isActive) {
            val tv = textureViewRef
            if (tv != null && tv.isAvailable) {
                runCatching { tv.getBitmap(48, 36) }.getOrNull()?.let { bmp ->
                    fallbackHistogram = sampleBitmapHistogram(bmp)
                    bmp.recycle()
                }
            }
            delay(350)
        }
    }

    // Auto-hide focus reticle unless AF/AE lock is engaged
    LaunchedEffect(focusTapOffset, telemetry.afAeLocked) {
        if (focusTapOffset != null && !telemetry.afAeLocked) {
            delay(3200)
            focusTapOffset = null
        }
    }

    LaunchedEffect(settings.captureMode) {
        if (settings.captureMode == CaptureMode.VIDEO) {
            activePanel = CameraTopPanel.NONE
            zoomExpanded = false
            if (!hasAudioPermission && !audioPrompted) {
                audioPrompted = true
                onRequestAudioPermission()
            }
        } else {
            videoZoomRatio = 1.0f
            videoFormatPickerOpen = false
        }
        if (settings.captureMode != CaptureMode.BURST && activePanel == CameraTopPanel.HDR) {
            activePanel = CameraTopPanel.NONE
        }
        if (settings.captureMode != CaptureMode.PHOTO &&
            (activePanel == CameraTopPanel.PHOTO_TOOLS ||
                activePanel == CameraTopPanel.SPEKTRA ||
                activePanel == CameraTopPanel.COLOR_SCIENCE)
        ) {
            activePanel = CameraTopPanel.NONE
        }
    }

    // Stage A: Ultra-light live Portrait viewfinder loop (ML Kit STREAM_MODE only, zero DA3-SMALL)
    LaunchedEffect(isPortrait, hasCameraPermission, isProcessing, bokehRendererRef) {
        val renderer = bokehRendererRef
        if (!isPortrait || !hasCameraPermission || isProcessing || renderer == null) {
            return@LaunchedEffect
        }
        val pool = arrayOfNulls<Bitmap>(4)
        var poolW = 0
        var poolH = 0
        var lastGlSlot = -1
        var mlKitSlot = -1
        var mlKitSubmittedAt = 0L

        while (isActive) {
            val tv = textureViewRef
            if (tv != null && tv.isAvailable && tv.width > 0 && tv.height > 0) {
                val vw = tv.width
                val vh = tv.height
                val scale = (720f / maxOf(vw, vh).toFloat()).coerceAtMost(1f)
                val targetW = (vw * scale).roundToInt().coerceAtLeast(240)
                val targetH = (vh * scale).roundToInt().coerceAtLeast(240)
                if (targetW != poolW || targetH != poolH) {
                    for (i in pool.indices) pool[i] = null
                    poolW = targetW
                    poolH = targetH
                    lastGlSlot = -1
                    mlKitSlot = -1
                }

                val now = System.currentTimeMillis()
                if (mlKitSlot >= 0 && now - mlKitSubmittedAt > 400L) {
                    mlKitSlot = -1
                }

                var pickIdx = -1
                for (i in pool.indices) {
                    if (i != lastGlSlot && i != mlKitSlot) {
                        pickIdx = i
                        break
                    }
                }
                if (pickIdx < 0) pickIdx = 0

                val bmp = pool[pickIdx] ?: Bitmap.createBitmap(
                    targetW,
                    targetH,
                    Bitmap.Config.ARGB_8888,
                ).also { pool[pickIdx] = it }

                val ok = runCatching {
                    tv.getBitmap(bmp)
                    true
                }.getOrDefault(false)

                if (ok) {
                    lastGlSlot = pickIdx
                    renderer.submitLiveImage(bmp)

                    if (mlKitSlot < 0) {
                        val slotForCallback = pickIdx
                        val submitted = portraitProcessor.processLiveFrame(bmp, 0) { mask ->
                            renderer.submitLiveMask(mask.maskData, mask.width, mask.height)
                            if (mlKitSlot == slotForCallback) {
                                mlKitSlot = -1
                            }
                        }
                        if (submitted) {
                            mlKitSlot = slotForCallback
                            mlKitSubmittedAt = now
                        }
                    }
                }
            }
            delay(33L)
        }
    }

    LaunchedEffect(cameraNotice) {
        if (cameraNotice != null) {
            delay(4000)
            onDismissNotice()
        }
    }

    val lifecycleOwner = LocalLifecycleOwner.current
    var resumeTick by remember { mutableIntStateOf(0) }

    DisposableEffect(lifecycleOwner) {
        val observer = LifecycleEventObserver { _, event ->
            when (event) {
                Lifecycle.Event.ON_PAUSE -> {
                    videoController.closeCamera()
                    cameraController.closeCamera()
                }
                Lifecycle.Event.ON_RESUME -> {
                    resumeTick += 1
                }
                else -> Unit
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        onDispose {
            lifecycleOwner.lifecycle.removeObserver(observer)
            onBindLiveRawRenderer(null)
            videoController.closeCamera()
            cameraController.closeCamera()
        }
    }

    LaunchedEffect(hasCameraPermission, textureRef, resumeTick, isVideo, hasAudioPermission) {
        val st = textureRef ?: return@LaunchedEffect
        val released = android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.O &&
            runCatching { st.isReleased }.getOrDefault(false)
        if (released) {
            textureRef = null
            return@LaunchedEffect
        }
        if (!hasCameraPermission) return@LaunchedEffect
        if (isVideo) {
            cameraController.closeCamera()
            val vState = videoController.telemetry.value.state
            if (vState == VideoState.IDLE || vState == VideoState.ERROR) {
                videoController.openVideoCamera(st, settings, hasAudioPermission)
            }
        } else {
            videoController.closeCamera()
            val curStatus = cameraController.telemetry.value.status
            if (curStatus == CameraStatus.IDLE || curStatus == CameraStatus.ERROR) {
                cameraController.openCamera(st, settings)
            }
        }
    }

    val liveRawParams = remember(
        settings.toneMapper,
        settings.lutStrength,
        settings.chromaDenoiseEnabled,
        settings.chromaDenoiseStrength,
        settings.luminanceDenoiseEnabled,
        settings.luminanceDenoiseStrength,
        settings.aspectRatio,
        settings.zebraClippingEnabled,
        settings.focusPeakingEnabled,
        settings.lookContrast,
        settings.lookSaturation,
        settings.spektraEnabled,
        settings.spektraFilmLook,
        settings.spektraLookStrength,
        settings.spektraGrainIntensity,
        settings.spektraGrainSaturation,
        settings.spektraGrainSize,
        settings.spektraHalationIntensity,
        settings.spektraHalationScale,
        settings.spektraGlimmerglass,
        settings.spektraMist,
        telemetry.livePostRawGain,
        holdingBypass,
        splitCompareActive,
        splitRatio,
    ) {
        val spOn = settings.spektraEnabled
        LiveRawPreviewParams(
            toneMapperId = settings.toneMapper.id,
            lutStrength = settings.lutStrength,
            chromaDenoiseStrength = if (settings.chromaDenoiseEnabled) settings.chromaDenoiseStrength else 0f,
            luminanceDenoiseStrength = if (settings.luminanceDenoiseEnabled) settings.luminanceDenoiseStrength else 0f,
            aspectW = settings.aspectRatio.ratioW,
            aspectH = settings.aspectRatio.ratioH,
            exposureGain = telemetry.livePostRawGain.coerceIn(1.0f, 4.0f),
            zebraEnabled = settings.zebraClippingEnabled,
            focusPeakingEnabled = settings.focusPeakingEnabled,
            bypassLook = holdingBypass,
            splitRatio = if (splitCompareActive && !holdingBypass) splitRatio else 0f,
            lookContrast = settings.lookContrast,
            lookSaturation = settings.lookSaturation,
            spektraLookId = if (spOn) settings.spektraFilmLook.id else 0,
            spektraLookStrength = if (spOn) settings.spektraLookStrength else 0f,
            spektraBypassLut = SpektraEffectsProcessor.shouldBypassCubeLut(settings),
            spektraGrainIntensity = if (spOn) settings.spektraGrainIntensity else 0f,
            spektraGrainSaturation = settings.spektraGrainSaturation,
            spektraGrainSize = settings.spektraGrainSize,
            spektraHalationIntensity = if (spOn) settings.spektraHalationIntensity else 0f,
            spektraHalationScale = settings.spektraHalationScale,
            spektraGlimmerglass = if (spOn) settings.spektraGlimmerglass else 0f,
            spektraMist = if (spOn) settings.spektraMist else 0f,
        )
    }

    val bokehParams = remember(
        portraitApertureFStop,
        portraitBokehStyle,
        portraitFocusPoint,
    ) {
        BokehRenderParams(
            apertureFStop = portraitApertureFStop,
            focusX = portraitFocusPoint.first,
            focusY = portraitFocusPoint.second,
            bokehStyle = portraitBokehStyle,
            sampleCount = BokehRenderer.LIVE_SAMPLE_COUNT,
            liveMaskOnly = true,
            mirrorHorizontal = false,
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        // 1. Pitch-black Top Bar: Tools/HDR/LUT/NR/GPU/Tonemap (Photo/Burst/Portrait) or Hardware Video Specs (Video)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.Black)
                .windowInsetsPadding(WindowInsets.statusBars)
                .padding(horizontal = 4.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (isVideo) {
                val isLogC3 = settings.videoColorProfile == VideoColorProfile.LOGC3_AWG3
                val isFlatLog = settings.videoColorProfile == VideoColorProfile.FLAT_LOG
                val isRec709 = settings.videoColorProfile == VideoColorProfile.REC709
                val codecLabel = if (videoTelemetry.isTenBitActive) "HEVC 10-BIT" else "HEVC 8-BIT"
                val rangeLabel = when {
                    isLogC3 -> "AWG3 · LOGC3"
                    isFlatLog -> "LOG · ISP OFF"
                    isRec709 -> "REC.709 · SDR"
                    videoTelemetry.isHlg10Supported -> "HLG10 BT.2020"
                    else -> "SDR BT.709"
                }
                val logC3Cyan = Color(0xFF64D2FF)
                val rec709Light = Color(0xFFE5E5EA)
                val rangeAccent = when {
                    isLogC3 -> logC3Cyan
                    isRec709 -> rec709Light
                    else -> CameraYellow
                }
                listOf(
                    Triple(codecLabel, videoTelemetry.isTenBitActive, if (isLogC3) logC3Cyan else CameraYellow),
                    Triple(rangeLabel, isLogC3 || isFlatLog || isRec709 || videoTelemetry.isHlg10Supported, rangeAccent),
                    Triple("${videoTelemetry.actualWidth}×${videoTelemetry.actualHeight}", settings.videoResolution == VideoResolution.RES_4K, CameraYellow),
                    Triple("${videoTelemetry.actualFps} FPS", false, CameraYellow),
                    Triple("${videoTelemetry.actualBitrateMbps}M", false, CameraYellow),
                ).forEach { (chipLabel, highlight, accent) ->
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = if (highlight) accent.copy(alpha = 0.16f) else Color(0xFF161618),
                        border = BorderStroke(
                            1.dp,
                            if (highlight) accent.copy(alpha = 0.6f) else Color(0x22FFFFFF),
                        ),
                    ) {
                        Text(
                            text = chipLabel,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = if (highlight) accent else Color(0xFFD1D1D6),
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                        )
                    }
                }
            } else {
                val anyNrActive = settings.nightModeEnabled ||
                    settings.temporalDenoiseEnabled ||
                    settings.chromaDenoiseEnabled ||
                    settings.luminanceDenoiseEnabled
                val anyPhotoToolActive = settings.histogramEnabled ||
                    settings.zebraClippingEnabled ||
                    settings.focusPeakingEnabled ||
                    settings.horizonLevelEnabled ||
                    settings.gridOverlayMode != GridOverlayMode.NONE ||
                    settings.selfTimerSeconds > 0 ||
                    !settings.autoFocusEnabled ||
                    splitCompareActive

                if (settings.captureMode == CaptureMode.BURST) {
                    TopBarOptionButton(
                        icon = Icons.Outlined.HdrStrong,
                        label = stringResource(R.string.top_hdr),
                        active = activePanel == CameraTopPanel.HDR,
                        testTag = "top_option_hdr",
                        onClick = {
                            activePanel = if (activePanel == CameraTopPanel.HDR) CameraTopPanel.NONE else CameraTopPanel.HDR
                        },
                    )
                } else {
                    TopBarOptionButton(
                        icon = Icons.Outlined.Tune,
                        label = stringResource(R.string.top_tools),
                        active = activePanel == CameraTopPanel.PHOTO_TOOLS || anyPhotoToolActive,
                        testTag = "top_option_tools",
                        onClick = {
                            activePanel = if (activePanel == CameraTopPanel.PHOTO_TOOLS) {
                                CameraTopPanel.NONE
                            } else {
                                CameraTopPanel.PHOTO_TOOLS
                            }
                        },
                    )
                }
                if (settings.captureMode == CaptureMode.PHOTO) {
                    val colorModeActive = settings.toneMapper == ToneMapperMode.NATURAL ||
                        settings.toneMapper == ToneMapperMode.VIBRANT
                    val topLabel = if (settings.toneMapper == ToneMapperMode.VIBRANT) {
                        stringResource(R.string.top_vibrant)
                    } else {
                        stringResource(R.string.top_natural)
                    }
                    val topIcon = if (settings.toneMapper == ToneMapperMode.VIBRANT) {
                        Icons.Outlined.AutoAwesome
                    } else {
                        Icons.Outlined.Eco
                    }
                    TopBarOptionButton(
                        icon = topIcon,
                        label = topLabel,
                        active = activePanel == CameraTopPanel.COLOR_SCIENCE || colorModeActive,
                        contentDescription = stringResource(R.string.cd_toggle_natural),
                        testTag = "top_option_natural",
                        onClick = {
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            if (activePanel == CameraTopPanel.COLOR_SCIENCE) {
                                activePanel = CameraTopPanel.NONE
                            } else {
                                if (!colorModeActive) {
                                    onSelectToneMapper(ToneMapperMode.NATURAL)
                                }
                                activePanel = CameraTopPanel.COLOR_SCIENCE
                            }
                        },
                    )
                }
                TopBarOptionButton(
                    icon = Icons.Outlined.Filter,
                    label = stringResource(R.string.top_lut),
                    active = activePanel == CameraTopPanel.LUT || settings.activeCubeLutPath.isNotBlank(),
                    testTag = "top_option_lut",
                    onClick = {
                        activePanel = if (activePanel == CameraTopPanel.LUT) CameraTopPanel.NONE else CameraTopPanel.LUT
                    },
                )
                TopBarOptionButton(
                    icon = Icons.Outlined.Grain,
                    label = stringResource(R.string.top_nr),
                    active = activePanel == CameraTopPanel.NOISE_REDUCTION || anyNrActive,
                    testTag = "top_option_nr",
                    onClick = {
                        activePanel = if (activePanel == CameraTopPanel.NOISE_REDUCTION) CameraTopPanel.NONE else CameraTopPanel.NOISE_REDUCTION
                    },
                )
                TopBarOptionButton(
                    icon = Icons.Outlined.Memory,
                    label = stringResource(R.string.top_gpu),
                    active = settings.gpuPreviewEnabled,
                    testTag = "top_option_gpu",
                    onClick = onToggleGpuPreview,
                )
                TopBarOptionButton(
                    icon = Icons.Outlined.Contrast,
                    label = settings.toneMapper.shortLabel,
                    active = activePanel == CameraTopPanel.TONEMAP,
                    testTag = "top_option_tonemap",
                    onClick = {
                        activePanel = if (activePanel == CameraTopPanel.TONEMAP) CameraTopPanel.NONE else CameraTopPanel.TONEMAP
                    },
                )
            }
        }

        // 2. Central Viewfinder
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(Color(0xFF0A0A0C))
                .onSizeChanged { viewfinderSize = it }
                .pointerInput(hasCameraPermission, settings.gpuPreviewEnabled, isPortrait, isVideo, activePanel, zoomExpanded) {
                    detectTapGestures(
                        onTap = { pos ->
                            if (activePanel != CameraTopPanel.NONE || zoomExpanded || videoFormatPickerOpen) {
                                activePanel = CameraTopPanel.NONE
                                zoomExpanded = false
                                videoFormatPickerOpen = false
                            } else if (hasCameraPermission) {
                                focusTapOffset = pos
                                val nx = (pos.x / viewfinderSize.width.coerceAtLeast(1)).coerceIn(0f, 1f)
                                val ny = (pos.y / viewfinderSize.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                                if (isVideo) {
                                    videoController.triggerFocusAt(nx, ny)
                                } else {
                                    cameraController.triggerFocusAt(nx, ny, lockAeAf = false)
                                    if (isPortrait) {
                                        onSetPortraitFocusPoint(nx, ny)
                                    }
                                }
                                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            }
                        },
                        onLongPress = {
                            if (settings.gpuPreviewEnabled && !isVideo) {
                                holdingBypass = true
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            }
                        },
                        onPress = {
                            tryAwaitRelease()
                            holdingBypass = false
                        },
                    )
                }
                .pointerInput(telemetry.liveZoomRatio, videoZoomRatio, isVideo) {
                    detectTransformGestures { _, pan, zoom, _ ->
                        if (abs(zoom - 1f) > 0.01f) {
                            if (isVideo) {
                                val nextZoom = (videoZoomRatio * zoom).coerceIn(1.0f, 4.0f)
                                videoZoomRatio = nextZoom
                                videoController.setZoomRatio(nextZoom)
                            } else {
                                val nextZoom = (telemetry.liveZoomRatio * zoom).coerceIn(1.0f, 2.0f)
                                cameraController.setZoomRatio(nextZoom)
                            }
                        } else if (!isVideo && focusTapOffset != null && abs(pan.y) > 4f && activePanel == CameraTopPanel.NONE) {
                            val deltaEv = (-pan.y / 220f)
                            onSetEvBias((settings.evBias + deltaEv).coerceIn(-3f, 3f))
                        }
                    }
                }
                .pointerInput(activePanel, splitCompareActive, settings.gpuPreviewEnabled, isPortrait, isVideo) {
                    // Left-to-right swipe turns on GPU LUT preview & opens the LUT picker (disabled in Portrait & Video)
                    awaitEachGesture {
                        val down = awaitFirstDown(requireUnconsumed = false)
                        val startPos = down.position
                        var triggered = false
                        while (true) {
                            val event = awaitPointerEvent()
                            val pressed = event.changes.filter { it.pressed }
                            if (pressed.isEmpty()) break
                            if (pressed.size > 1) {
                                // Yield immediately to multi-touch pinch zoom
                                break
                            }
                            val cur = pressed.first()
                            val dx = cur.position.x - startPos.x
                            val dy = cur.position.y - startPos.y
                            if (!triggered &&
                                !isPortrait &&
                                !isVideo &&
                                activePanel == CameraTopPanel.NONE &&
                                !splitCompareActive &&
                                dx > 110f &&
                                dx > abs(dy) * 1.45f
                            ) {
                                triggered = true
                                cur.consume()
                                if (!settings.gpuPreviewEnabled) {
                                    onToggleGpuPreview()
                                }
                                activePanel = CameraTopPanel.LUT
                                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                            }
                        }
                    }
                },
        ) {
            if (hasCameraPermission) {
                BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
                    val previewFrameMod = if (isVideo) {
                        val activeW = if (videoTelemetry.state == VideoState.IDLE) settings.videoResolution.width else videoTelemetry.actualWidth
                        val activeH = if (videoTelemetry.state == VideoState.IDLE) settings.videoResolution.height else videoTelemetry.actualHeight
                        val targetRatio = LogTonemapBuilder.computePreviewFitAspect(activeW, activeH, portraitHold = true)
                        val availRatio = if (maxHeight.value > 0f) maxWidth.value / maxHeight.value else 0.5f
                        if (targetRatio > availRatio) {
                            Modifier.width(maxWidth).height(maxWidth / targetRatio).align(Alignment.Center)
                        } else {
                            Modifier.height(maxHeight).width(maxHeight * targetRatio).align(Alignment.Center)
                        }
                    } else {
                        Modifier.fillMaxSize()
                    }
                    AndroidView(
                        modifier = previewFrameMod.alpha(
                            when {
                                // Keep TextureView faintly alive so MediaTek HAL continues pumping frames for getBitmap()
                                isPortrait -> 0.01f
                                useRawGpuPreview -> 0f
                                else -> 1f
                            },
                        ),
                    factory = { ctx ->
                        TextureView(ctx).apply {
                            textureViewRef = this
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, w: Int, h: Int) {
                                    textureRef = surface
                                }

                                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) = Unit

                                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                                    textureRef = null
                                    videoController.closeCamera()
                                    cameraController.closeCamera()
                                    return true
                                }

                                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                            }
                        }
                    },
                )
                }

                if (isPortrait) {
                    DisposableEffect(Unit) {
                        onBindLiveRawRenderer(null)
                        onDispose { bokehRendererRef = null }
                    }
                    BokehGlSurfaceView(
                        params = bokehParams,
                        onRendererReady = { renderer -> bokehRendererRef = renderer },
                        modifier = Modifier
                            .fillMaxSize()
                            .testTag("portrait_bokeh_surface"),
                    )
                } else if (useRawGpuPreview) {
                    LiveRawGlSurfaceView(
                        params = liveRawParams,
                        activeCubeLut = activeCubeLut,
                        onRendererReady = { renderer -> onBindLiveRawRenderer(renderer) },
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    DisposableEffect(Unit) {
                        onBindLiveRawRenderer(null)
                        onDispose { }
                    }
                }
            }

            // Framing Grid, Horizon Level & Sensor-Crop Mask (clean 16:9 framing in Video mode)
            CompositionGridOverlay(mode = settings.gridOverlayMode)
            HorizonLevelOverlay(enabled = settings.horizonLevelEnabled)
            if (!isVideo) {
                AspectRatioCropMask(aspectRatio = settings.aspectRatio)
            }

            // Tap-to-focus Reticle
            focusTapOffset?.let { tap ->
                FocusReticleOverlay(
                    tapOffsetPx = tap,
                    evBias = settings.evBias,
                    afAeLocked = !isVideo && telemetry.afAeLocked,
                    onToggleLock = {
                        if (!isVideo) {
                            val nextLock = !telemetry.afAeLocked
                            cameraController.setAfAeLocked(nextLock)
                            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                        }
                    },
                )
            }

            // Top badges: Stream Mode + Live Histogram (left) | Aspect Ratio (right)
            if (activePanel != CameraTopPanel.HDR) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.Top,
                ) {
                    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        val isLogC3Badge = isVideo && settings.videoColorProfile == VideoColorProfile.LOGC3_AWG3
                        val isRec709Badge = isVideo && settings.videoColorProfile == VideoColorProfile.REC709
                        val badgeAccent = when {
                            isLogC3Badge -> Color(0xFF64D2FF)
                            isRec709Badge -> Color(0xFFE5E5EA)
                            else -> CameraYellow
                        }
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = Color(0x88000000),
                            border = BorderStroke(
                                1.dp,
                                if (isVideo || settings.gpuPreviewEnabled) badgeAccent.copy(alpha = 0.55f) else Color(0x28FFFFFF),
                            ),
                        ) {
                            Text(
                                text = when {
                                    isLogC3Badge -> "LOGC3 · AWG3 ${if (videoTelemetry.isTenBitActive) "10-BIT" else "8-BIT"}"
                                    isVideo && settings.videoColorProfile == VideoColorProfile.FLAT_LOG -> "LOG · ISP BYPASS"
                                    isRec709Badge -> "REC.709 · SDR"
                                    isVideo -> "VIDEO · ${videoTelemetry.activeProfileBadge}"
                                    isPortrait -> "PORTRAIT · ${formatAperture(portraitApertureFStop)}"
                                    holdingBypass -> "ORIGINAL REC.709"
                                    settings.gpuPreviewEnabled -> "RAW → REC.709"
                                    else -> "ANDROID"
                                },
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.SemiBold,
                                ),
                                color = if (isVideo || isPortrait || settings.gpuPreviewEnabled || holdingBypass) badgeAccent else Color(0xFFD1D1D6),
                                modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            )
                        }
                        if (!isVideo && settings.nightModeEnabled) {
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = CameraYellow.copy(alpha = 0.20f),
                                border = BorderStroke(1.dp, CameraYellow.copy(alpha = 0.7f)),
                                modifier = Modifier.testTag("night_active_badge"),
                            ) {
                                Text(
                                    text = if (nightModelReady) "NIGHT · AI" else "NIGHT",
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontSize = 10.sp,
                                        fontWeight = FontWeight.Bold,
                                    ),
                                    color = CameraYellow,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                                )
                            }
                        }
                        if (!isVideo && settings.histogramEnabled) {
                            LiveHistogramWidget(
                                data = if (settings.gpuPreviewEnabled) liveHistogram else fallbackHistogram,
                            )
                        }
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        if (isRecordingVideo) {
                            VideoRecordingTimerPill(elapsedMs = videoTelemetry.recordingElapsedMs)
                        }
                        if (!isVideo && settings.captureMode == CaptureMode.PHOTO && settings.selfTimerSeconds > 0) {
                            Surface(
                                shape = RoundedCornerShape(50),
                                color = CameraYellow.copy(alpha = 0.22f),
                                border = BorderStroke(1.dp, CameraYellow),
                            ) {
                                Text(
                                    text = "${settings.selfTimerSeconds}s",
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold),
                                    color = CameraYellow,
                                    modifier = Modifier.padding(horizontal = 8.dp, vertical = 5.dp),
                                )
                            }
                        }
                        if (!isVideo) {
                            Surface(
                                onClick = {
                                    val values = AspectRatioOption.entries
                                    val nextIdx = (values.indexOf(settings.aspectRatio) + 1) % values.size
                                    onSelectAspectRatio(values[nextIdx])
                                },
                                shape = RoundedCornerShape(50),
                                color = Color(0x88000000),
                                border = BorderStroke(1.dp, Color(0x33FFFFFF)),
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("aspect_ratio_button"),
                            ) {
                                Text(
                                    text = settings.aspectRatio.label,
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp, fontWeight = FontWeight.Bold),
                                    color = CameraYellow,
                                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                                )
                            }
                        }
                    }
                }
            }

            // Right-side colorful round Spektra button in Photo mode
            if (settings.captureMode == CaptureMode.PHOTO &&
                (activePanel == CameraTopPanel.NONE || activePanel == CameraTopPanel.SPEKTRA) &&
                countdownSeconds == 0
            ) {
                val spektraActive = SpektraEffectsProcessor.isActive(settings)
                SpektraRoundButton(
                    isActive = spektraActive,
                    isPanelOpen = activePanel == CameraTopPanel.SPEKTRA,
                    onClick = {
                        zoomExpanded = false
                        activePanel = if (activePanel == CameraTopPanel.SPEKTRA) {
                            CameraTopPanel.NONE
                        } else {
                            CameraTopPanel.SPEKTRA
                        }
                    },
                    modifier = Modifier
                        .align(Alignment.CenterEnd)
                        .padding(end = 10.dp),
                )
            }

            // Self-Timer Countdown Overlay
            if (countdownSeconds > 0) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color(0x55000000))
                        .clickable { countdownSeconds = 0 },
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = "$countdownSeconds",
                        style = MaterialTheme.typography.displayLarge.copy(
                            fontSize = 96.sp,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = CameraYellow,
                    )
                }
            }

            // HDR Burst Overlay opens right underneath top bar
            androidx.compose.animation.AnimatedVisibility(
                visible = activePanel == CameraTopPanel.HDR,
                enter = fadeIn() + slideInVertically { -it / 4 },
                exit = fadeOut() + slideOutVertically { -it / 4 },
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 8.dp),
            ) {
                HdrBurstOverlay(
                    settings = settings,
                    onSetFrameCount = onSetFrameCount,
                    onSetEvStep = onSetEvStep,
                    onSetBurstExportFormat = onSetBurstExportFormat,
                    onSetDefaultExportMode = onSetDefaultExportMode,
                    onClose = { activePanel = CameraTopPanel.NONE },
                )
            }

            // Permission / No-RAW guidance card
            if ((!hasCameraPermission || telemetry.status == CameraStatus.NO_RAW_SUPPORT) &&
                activePanel == CameraTopPanel.NONE && countdownSeconds == 0
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(horizontal = 28.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    Surface(
                        shape = RoundedCornerShape(22.dp),
                        color = Color(0xD9121215),
                        border = BorderStroke(1.dp, Color(0x28FFFFFF)),
                    ) {
                        Column(
                            modifier = Modifier.padding(22.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Box(
                                modifier = Modifier
                                    .size(50.dp)
                                    .clip(CircleShape)
                                    .background(CameraYellow.copy(alpha = 0.16f)),
                                contentAlignment = Alignment.Center,
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.CameraAlt,
                                    contentDescription = null,
                                    tint = CameraYellow,
                                    modifier = Modifier.size(24.dp),
                                )
                            }
                            Text(
                                text = if (!hasCameraPermission) stringResource(R.string.camera_permission_title) else "Hardware RAW Unavailable",
                                style = MaterialTheme.typography.titleMedium,
                                color = Color.White,
                                textAlign = TextAlign.Center,
                            )
                            Text(
                                text = if (!hasCameraPermission) stringResource(R.string.camera_permission_body)
                                else "Tap the shutter to test full-res Lossless LJ92 DNG, JPEG, or HDR burst stacking.",
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFFB4B4BC),
                                textAlign = TextAlign.Center,
                            )
                            if (!hasCameraPermission) {
                                Button(
                                    onClick = onRequestPermission,
                                    colors = ButtonDefaults.buttonColors(containerColor = CameraYellow, contentColor = Color.Black),
                                    modifier = Modifier.fillMaxWidth().testTag("grant_camera_permission_button"),
                                ) {
                                    Text(stringResource(R.string.grant_camera_permission), fontWeight = FontWeight.SemiBold)
                                }
                            }
                            OutlinedButton(
                                onClick = {
                                    when (settings.captureMode) {
                                        CaptureMode.PHOTO -> onShutterPhoto(false)
                                        CaptureMode.BURST -> onShutterBurst(false)
                                        CaptureMode.PORTRAIT -> triggerCaptureNow()
                                        CaptureMode.VIDEO -> onRequestPermission()
                                    }
                                },
                                border = BorderStroke(1.dp, Color(0x55FFFFFF)),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                                modifier = Modifier.fillMaxWidth().testTag("load_test_burst_button"),
                            ) {
                                Icon(Icons.Outlined.AutoAwesome, contentDescription = null, modifier = Modifier.size(18.dp))
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    when (settings.captureMode) {
                                        CaptureMode.PHOTO -> "Test Photo (${settings.photoExportFormat.label})"
                                        CaptureMode.BURST -> "Test ${settings.frameCount}F HDR Burst"
                                        CaptureMode.PORTRAIT -> "Test Portrait (${formatAperture(portraitApertureFStop)})"
                                        CaptureMode.VIDEO -> "Grant Camera for Video"
                                    },
                                )
                            }
                        }
                    }
                }
            }

            // Processing / Notice Pill
            if (activePanel != CameraTopPanel.HDR) {
                Column(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = if (isRecordingVideo) 56.dp else 48.dp, start = 16.dp, end = 16.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                ) {
                    if (isProcessing) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = Color(0xCC0D0D10),
                            border = BorderStroke(1.dp, CameraYellow.copy(alpha = 0.5f)),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                            ) {
                                CircularProgressIndicator(modifier = Modifier.size(16.dp), strokeWidth = 2.dp, color = CameraYellow)
                                Text(
                                    text = processingLabel.ifBlank { "Processing RAW…" },
                                    style = MaterialTheme.typography.labelSmall,
                                    color = Color.White,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    } else if (cameraNotice != null) {
                        Surface(
                            onClick = onDismissNotice,
                            shape = RoundedCornerShape(50),
                            color = Color(0xD90E0E12),
                            border = BorderStroke(1.dp, Color(0x33FFFFFF)),
                        ) {
                            Text(
                                text = cameraNotice,
                                style = MaterialTheme.typography.labelSmall,
                                color = CameraYellow,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                            )
                        }
                    }
                }
            }

            // Bottom Overlay Drawers (Photo Tools / LUT / NR / Tonemap / Exposure & WB)
            androidx.compose.animation.AnimatedVisibility(
                visible = activePanel != CameraTopPanel.NONE && activePanel != CameraTopPanel.HDR,
                enter = fadeIn() + slideInVertically { it / 4 },
                exit = fadeOut() + slideOutVertically { it / 4 },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 14.dp),
            ) {
                when (activePanel) {
                    CameraTopPanel.PHOTO_TOOLS -> PhotoToolsDrawer(
                        settings = settings,
                        minFocusDistance = telemetry.minFocusDistance,
                        splitCompareActive = splitCompareActive,
                        onSetPhotoExportFormat = onSetPhotoExportFormat,
                        onSetDefaultExportMode = onSetDefaultExportMode,
                        onSetEvBias = onSetEvBias,
                        onSetFocus = onSetFocus,
                        onToggleFocusPeaking = onToggleFocusPeaking,
                        onToggleZebra = onToggleZebra,
                        onToggleHistogram = onToggleHistogram,
                        onSetGridMode = onSetGridMode,
                        onToggleHorizon = onToggleHorizon,
                        onSetSelfTimer = onSetSelfTimer,
                        onToggleSplitCompare = { splitCompareActive = !splitCompareActive },
                        onUpdateCorrections = onUpdateCorrections,
                        onRecallPreset = onRecallPreset,
                        onSavePreset = onSavePreset,
                        onClose = { activePanel = CameraTopPanel.NONE },
                    )
                    CameraTopPanel.LUT -> LutPickerOverlay(
                        importedLuts = importedLuts,
                        activeLutPath = settings.activeCubeLutPath,
                        lutStrength = settings.lutStrength,
                        lookContrast = settings.lookContrast,
                        lookSaturation = settings.lookSaturation,
                        gpuPreviewEnabled = settings.gpuPreviewEnabled,
                        onSelectLut = onSelectLut,
                        onDeleteLut = onDeleteLut,
                        onImportCube = onImportCubeLut,
                        onChangeStrength = onChangeLutStrength,
                        onChangeLookStyle = onChangeLookStyle,
                        onClose = { activePanel = CameraTopPanel.NONE },
                    )
                    CameraTopPanel.NOISE_REDUCTION -> NoiseReductionOverlay(
                        settings = settings,
                        activeIso = if (settings.autoExposureEnabled) telemetry.liveIso else settings.manualIso,
                        nightModelReady = nightModelReady,
                        nightDownloadProgress = nightDownloadProgress,
                        nightDownloadLabel = nightDownloadLabel,
                        onToggleNightMode = onToggleNightMode,
                        onDownloadNightModel = onDownloadNightModel,
                        onCancelNightDownload = onCancelNightDownload,
                        onImportNightModel = onImportNightModel,
                        onUpdateNoiseReduction = onUpdateNoiseReduction,
                        onClose = { activePanel = CameraTopPanel.NONE },
                    )
                    CameraTopPanel.TONEMAP -> ToneMapOverlay(
                        activeMode = settings.toneMapper,
                        onSelectMode = onSelectToneMapper,
                        onClose = { activePanel = CameraTopPanel.NONE },
                    )
                    CameraTopPanel.COLOR_SCIENCE -> ColorScienceOverlay(
                        activeMode = settings.toneMapper,
                        onSelectMode = { mode ->
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                            onSelectToneMapper(mode)
                        },
                        onClose = { activePanel = CameraTopPanel.NONE },
                    )
                    CameraTopPanel.EXPOSURE -> ExposureWbOverlay(
                        settings = settings,
                        liveIso = telemetry.liveIso,
                        liveExposureNs = telemetry.liveExposureNs,
                        onUpdateExposure = onUpdateExposure,
                        onUpdateWhiteBalance = onUpdateWhiteBalance,
                        onPreviewExposure = onPreviewExposure,
                        onPreviewWhiteBalance = onPreviewWhiteBalance,
                        onClose = { activePanel = CameraTopPanel.NONE },
                    )
                    CameraTopPanel.SPEKTRA -> SpektraPanelOverlay(
                        settings = settings,
                        gpuPreviewEnabled = settings.gpuPreviewEnabled,
                        onToggleEnabled = onToggleSpektra,
                        onUpdateLook = onUpdateSpektraLook,
                        onUpdateGrain = onUpdateSpektraGrain,
                        onUpdateHalation = onUpdateSpektraHalation,
                        onUpdateBloom = onUpdateSpektraBloom,
                        onResetEffects = onResetSpektra,
                        onClose = { activePanel = CameraTopPanel.NONE },
                    )
                    else -> Unit
                }
            }

            // Video Cinema & Open Gate Format Picker Drawer
            androidx.compose.animation.AnimatedVisibility(
                visible = isVideo && videoFormatPickerOpen && !isRecordingVideo,
                enter = fadeIn() + slideInVertically { it / 4 },
                exit = fadeOut() + slideOutVertically { it / 4 },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 12.dp),
            ) {
                VideoFormatPickerOverlay(
                    selected = settings.videoResolution,
                    actualWidth = if (videoTelemetry.state == VideoState.IDLE) settings.videoResolution.width else videoTelemetry.actualWidth,
                    actualHeight = if (videoTelemetry.state == VideoState.IDLE) settings.videoResolution.height else videoTelemetry.actualHeight,
                    onSelect = onSelectVideoResolution,
                    onClose = { videoFormatPickerOpen = false },
                )
            }

            // Bottom Viewfinder Bar: AE/M (left) | Zoom Pill + Split Slider (center) | Settings (right)
            if ((activePanel == CameraTopPanel.NONE || activePanel == CameraTopPanel.HDR) && !videoFormatPickerOpen) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (!isVideo && splitCompareActive && settings.gpuPreviewEnabled) {
                        Slider(
                            value = splitRatio,
                            onValueChange = { splitRatio = it.coerceIn(0.05f, 0.95f) },
                            colors = SliderDefaults.colors(
                                thumbColor = CameraYellow,
                                activeTrackColor = CameraYellow,
                                inactiveTrackColor = Color(0x55FFFFFF),
                            ),
                            modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp).testTag("split_compare_slider"),
                        )
                    }
                    if (zoomExpanded) {
                        ZoomStepStrip(
                            currentZoom = if (isVideo) videoZoomRatio else telemetry.liveZoomRatio,
                            onSelectZoom = { z ->
                                if (isVideo) {
                                    videoZoomRatio = z
                                    videoController.setZoomRatio(z)
                                } else {
                                    cameraController.setZoomRatio(z)
                                }
                            },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    Box(modifier = Modifier.fillMaxWidth()) {
                        Surface(
                            onClick = {
                                zoomExpanded = false
                                activePanel = if (activePanel == CameraTopPanel.EXPOSURE) CameraTopPanel.NONE else CameraTopPanel.EXPOSURE
                            },
                            shape = CircleShape,
                            color = if (!settings.autoExposureEnabled || !settings.autoWhiteBalanceEnabled) {
                                CameraYellow.copy(alpha = 0.2f)
                            } else Color(0x73000000),
                            border = if (!settings.autoExposureEnabled || !settings.autoWhiteBalanceEnabled) {
                                BorderStroke(1.dp, CameraYellow)
                            } else null,
                            modifier = Modifier
                                .align(Alignment.CenterStart)
                                .minimumInteractiveComponentSize()
                                .size(44.dp)
                                .testTag("open_exposure_button"),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Text(
                                    text = if (settings.autoExposureEnabled) "AE" else "M",
                                    style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold, fontSize = 12.sp),
                                    color = if (settings.autoExposureEnabled) Color.White else CameraYellow,
                                )
                            }
                        }

                        val z = if (isVideo) videoZoomRatio.coerceIn(1.0f, 4.0f) else telemetry.liveZoomRatio.coerceIn(1.0f, 2.0f)
                        val zLabel = if (abs(z - 1f) < 0.05f) "1x"
                        else if (abs(z - 2f) < 0.05f) "2x"
                        else "${"%.1f".format(z)}x"
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = Color(0x88000000),
                            border = BorderStroke(1.dp, if (zoomExpanded) CameraYellow else Color(0x28FFFFFF)),
                            modifier = Modifier
                                .align(Alignment.Center)
                                .minimumInteractiveComponentSize()
                                .testTag("zoom_pill_toggle"),
                            onClick = { zoomExpanded = !zoomExpanded },
                        ) {
                            Row(
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(10.dp),
                                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                            ) {
                                Text(zLabel, style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold, fontSize = 13.sp), color = CameraYellow)
                                Text(if (zoomExpanded) "▾" else "1–2x", style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp), color = Color(0xFFD1D1D6))
                            }
                        }

                        Surface(
                            onClick = onOpenSettings,
                            shape = CircleShape,
                            color = Color(0x73000000),
                            modifier = Modifier
                                .align(Alignment.CenterEnd)
                                .minimumInteractiveComponentSize()
                                .size(44.dp)
                                .testTag("open_settings_button"),
                        ) {
                            Box(contentAlignment = Alignment.Center) {
                                Icon(Icons.Outlined.Settings, contentDescription = stringResource(R.string.cd_settings), tint = Color.White, modifier = Modifier.size(21.dp))
                            }
                        }
                    }
                }
            }

            // Crisp white shutter flash pulse on capture
            if (shutterFlashAlpha > 0f) {
                Box(modifier = Modifier.fillMaxSize().background(Color.White.copy(alpha = shutterFlashAlpha)))
            }
        }

        // 2b. Persistent Live Portrait or Video Mode Controls
        if (isPortrait) {
            PortraitControlsPanel(
                apertureFStop = portraitApertureFStop,
                bokehStyle = portraitBokehStyle,
                engineBadge = portraitEngineProvider,
                onChangeAperture = onChangePortraitAperture,
                onSelectBokehStyle = onSelectPortraitBokehStyle,
            )
        } else if (isVideo) {
            VideoControlsPanel(
                settings = settings,
                telemetry = videoTelemetry,
                formatPickerOpen = videoFormatPickerOpen && !isRecordingVideo,
                onToggleFormatPicker = { videoFormatPickerOpen = !videoFormatPickerOpen },
                onSelectFps = onSelectVideoFps,
                onSelectBitrate = onSelectVideoBitrate,
                onSelectColorProfile = onSelectVideoColorProfile,
            )
        }

        // 2c. Persistent Main-Screen Pro Strip (ISO ±50 | Shutter ±5 | WB | Tint) across Photo, Burst & Portrait
        MainProExposureBar(
            settings = settings,
            liveIso = telemetry.liveIso,
            liveExposureNs = telemetry.liveExposureNs,
            onUpdateExposure = onUpdateExposure,
            onUpdateWhiteBalance = onUpdateWhiteBalance,
            onPreviewExposure = onPreviewExposure,
            onPreviewWhiteBalance = onPreviewWhiteBalance,
        )

        // 3. Pitch-black Bottom Mode Strip (Burst, Photo, Portrait, Video) + Shutter Deck
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.Black)
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(top = 6.dp, bottom = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(horizontalArrangement = Arrangement.spacedBy(16.dp), verticalAlignment = Alignment.CenterVertically) {
                CaptureMode.entries.forEach { mode ->
                    val selected = settings.captureMode == mode
                    Box(
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                                enabled = !isRecordingVideo,
                            ) { onSelectCaptureMode(mode) }
                            .padding(horizontal = 8.dp, vertical = 6.dp)
                            .testTag("mode_tab_${mode.name.lowercase()}"),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = mode.label,
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontSize = 15.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            ),
                            color = when {
                                selected -> CameraYellow
                                isRecordingVideo -> Color(0x55FFFFFF)
                                else -> Color(0xE0FFFFFF)
                            },
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 28.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box(
                    modifier = Modifier
                        .size(54.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF1C1C1E))
                        .border(1.dp, Color(0x28FFFFFF), RoundedCornerShape(10.dp))
                        .clickable(enabled = !isRecordingVideo) {
                            if (hasStackedResult) onOpenStudio()
                            else onShutterPhoto(false)
                        }
                        .testTag("open_studio_button"),
                    contentAlignment = Alignment.Center,
                ) {
                    if (lastThumbnail != null) {
                        Image(
                            bitmap = lastThumbnail.asImageBitmap(),
                            contentDescription = stringResource(R.string.cd_studio),
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize().alpha(if (isRecordingVideo) 0.45f else 1f),
                        )
                    } else {
                        Icon(
                            Icons.Outlined.PhotoLibrary,
                            contentDescription = stringResource(R.string.cd_studio),
                            tint = if (isRecordingVideo) Color(0x559E9EA6) else Color(0xFF9E9EA6),
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }

                val interactionSource = remember { MutableInteractionSource() }
                val isPressed by interactionSource.collectIsPressedAsState()
                val scale by animateFloatAsState(targetValue = if (isPressed) 0.92f else 1f, animationSpec = spring(), label = "shutter_scale")
                val recInnerSize by animateDpAsState(targetValue = if (isRecordingVideo) 28.dp else 56.dp, animationSpec = spring(), label = "rec_inner_size")
                val recInnerCorner by animateDpAsState(targetValue = if (isRecordingVideo) 6.dp else 28.dp, animationSpec = spring(), label = "rec_inner_corner")
                val shutterCd = when {
                    isVideo && isRecordingVideo -> stringResource(R.string.cd_stop_video)
                    isVideo -> stringResource(R.string.cd_record_video)
                    else -> stringResource(R.string.cd_shutter)
                }

                Box(
                    modifier = Modifier
                        .size(82.dp)
                        .scale(scale)
                        .clip(CircleShape)
                        .semantics { contentDescription = shutterCd }
                        .clickable(
                            interactionSource = interactionSource,
                            indication = null,
                            enabled = if (isVideo) hasCameraPermission else !shutterBusy,
                        ) { startShutterSequence() }
                        .testTag("shutter_button"),
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val outerStroke = 4.dp.toPx()
                        drawCircle(Color(0xFFE5E5EA), radius = size.minDimension / 2f - outerStroke / 2f, style = Stroke(outerStroke))
                        if (!isVideo) {
                            drawCircle(CameraYellow, radius = size.minDimension / 2f - 10.dp.toPx(), style = Stroke(2.dp.toPx()))
                            if (progressAnim > 0f) {
                                drawArc(CameraYellow, -90f, progressAnim * 360f, false, style = Stroke(outerStroke + 1.dp.toPx(), cap = StrokeCap.Round))
                            }
                        }
                    }
                    when (settings.captureMode) {
                        CaptureMode.BURST -> Text(
                            "${settings.frameCount}F",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                            color = CameraYellow,
                        )
                        CaptureMode.PORTRAIT -> Text(
                            formatAperture(portraitApertureFStop),
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold, fontSize = 11.sp),
                            color = CameraYellow,
                        )
                        CaptureMode.VIDEO -> Box(
                            modifier = Modifier
                                .size(recInnerSize)
                                .clip(RoundedCornerShape(recInnerCorner))
                                .background(Color(0xFFFF3B30)),
                        )
                        CaptureMode.PHOTO -> Unit
                    }
                }

                val canSwitchLens = hasCameraPermission && !isRecordingVideo
                Surface(
                    onClick = {
                        textureRef?.let { st ->
                            if (isVideo) {
                                videoZoomRatio = 1.0f
                                videoController.switchLens(st, settings, hasAudioPermission)
                            } else {
                                cameraController.switchLens(st, settings)
                            }
                        }
                    },
                    enabled = canSwitchLens,
                    shape = CircleShape,
                    color = Color(0xFF1F1F22),
                    modifier = Modifier.size(54.dp).testTag("switch_camera_button"),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            Icons.Outlined.Cameraswitch,
                            contentDescription = stringResource(R.string.cd_switch_camera),
                            tint = if (canSwitchLens) Color.White else Color(0x66FFFFFF),
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
            }
        }
    }
}

private fun sampleBitmapHistogram(bmp: Bitmap): LiveHistogramData {
    val bins = 32
    val luma = FloatArray(bins)
    val rH = FloatArray(bins)
    val gH = FloatArray(bins)
    val bH = FloatArray(bins)
    var clipped = 0
    var total = 0
    val w = bmp.width
    val h = bmp.height
    for (y in 0 until h step 2) {
        for (x in 0 until w step 2) {
            val px = bmp.getPixel(x, y)
            val r = (px shr 16) and 0xFF
            val g = (px shr 8) and 0xFF
            val b = px and 0xFF
            val l = (0.2126f * r + 0.7152f * g + 0.0722f * b).toInt().coerceIn(0, 255)
            luma[(l * (bins - 1)) / 255] += 1f
            rH[(r * (bins - 1)) / 255] += 1f
            gH[(g * (bins - 1)) / 255] += 1f
            bH[(b * (bins - 1)) / 255] += 1f
            if (r >= 252 || g >= 252 || b >= 252) clipped++
            total++
        }
    }
    val maxL = luma.maxOrNull()?.coerceAtLeast(1f) ?: 1f
    val maxC = maxOf(rH.maxOrNull() ?: 1f, gH.maxOrNull() ?: 1f, bH.maxOrNull() ?: 1f).coerceAtLeast(1f)
    for (i in 0 until bins) {
        luma[i] /= maxL
        rH[i] /= maxC
        gH[i] /= maxC
        bH[i] /= maxC
    }
    return LiveHistogramData(
        luma = luma,
        r = rH,
        g = gH,
        b = bH,
        highlightClipPercent = if (total > 0) clipped * 100f / total else 0f,
    )
}

@Composable
private fun TopBarOptionButton(
    icon: ImageVector,
    label: String,
    active: Boolean,
    testTag: String,
    contentDescription: String = label,
    onClick: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 6.dp, vertical = 6.dp)
            .testTag(testTag),
    ) {
        Icon(icon, contentDescription = contentDescription, tint = if (active) CameraYellow else Color.White, modifier = Modifier.size(22.dp))
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall.copy(
                fontSize = 10.sp,
                fontWeight = if (active) FontWeight.SemiBold else FontWeight.Normal,
            ),
            color = if (active) CameraYellow else Color(0xFFB4B4BC),
            maxLines = 1,
        )
    }
}
