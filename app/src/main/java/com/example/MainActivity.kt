package com.example

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import android.view.KeyEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.ExportMode
import com.example.data.ToneMapperMode
import com.example.ui.AppScreen
import com.example.ui.MainViewModel
import com.example.ui.screens.PortraitReviewScreen
import com.example.ui.screens.PreviewStudioScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.screens.VendorInspectorScreen
import com.example.ui.screens.ViewfinderScreen
import com.example.ui.theme.RawStackHdrTheme

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()
    private val volumeShutterTrigger = mutableIntStateOf(0)

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        if ((keyCode == KeyEvent.KEYCODE_VOLUME_DOWN || keyCode == KeyEvent.KEYCODE_VOLUME_UP) &&
            viewModel.currentScreen.value == AppScreen.CAMERA &&
            event?.repeatCount == 0
        ) {
            volumeShutterTrigger.intValue += 1
            return true
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            RawStackHdrTheme {
                val currentScreen by viewModel.currentScreen.collectAsStateWithLifecycle()
                val settings by viewModel.settings.collectAsStateWithLifecycle()
                val telemetry by viewModel.cameraTelemetry.collectAsStateWithLifecycle()
                val videoTelemetry by viewModel.videoTelemetry.collectAsStateWithLifecycle()
                val liveHistogram by viewModel.liveHistogram.collectAsStateWithLifecycle()
                val studioState by viewModel.studioState.collectAsStateWithLifecycle()
                val deviceCaps by viewModel.deviceCapabilities.collectAsStateWithLifecycle()
                val importedLuts by viewModel.importedLuts.collectAsStateWithLifecycle()
                val lastThumbnail by viewModel.lastThumbnail.collectAsStateWithLifecycle()
                val cameraNotice by viewModel.cameraNotice.collectAsStateWithLifecycle()
                val portraitApertureFStop by viewModel.portraitApertureFStop.collectAsStateWithLifecycle()
                val portraitBokehStyle by viewModel.portraitBokehStyle.collectAsStateWithLifecycle()
                val portraitFocusPoint by viewModel.portraitFocusPoint.collectAsStateWithLifecycle()
                val portraitEngineProvider by viewModel.portraitEngineProvider.collectAsStateWithLifecycle()
                val portraitCaptureResult by viewModel.portraitCaptureResult.collectAsStateWithLifecycle()
                val portraitExporting by viewModel.portraitExporting.collectAsStateWithLifecycle()
                val portraitReviewMessage by viewModel.portraitReviewMessage.collectAsStateWithLifecycle()
                val nightModelReady by viewModel.nightModelReady.collectAsStateWithLifecycle()
                val nightDownloadProgress by viewModel.nightDownloadProgress.collectAsStateWithLifecycle()
                val nightDownloadLabel by viewModel.nightDownloadLabel.collectAsStateWithLifecycle()
                val volTrigger by volumeShutterTrigger

                var hasCameraPermission by remember {
                    mutableStateOf(
                        ContextCompat.checkSelfPermission(
                            this,
                            Manifest.permission.CAMERA,
                        ) == PackageManager.PERMISSION_GRANTED,
                    )
                }

                val permissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission(),
                ) { granted ->
                    hasCameraPermission = granted
                    if (granted) viewModel.refreshDeviceCapabilities()
                }

                var hasAudioPermission by remember {
                    mutableStateOf(
                        ContextCompat.checkSelfPermission(
                            this,
                            Manifest.permission.RECORD_AUDIO,
                        ) == PackageManager.PERMISSION_GRANTED,
                    )
                }

                val audioPermissionLauncher = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission(),
                ) { granted ->
                    hasAudioPermission = granted
                }

                // Zero-permission SAF pickers for Adobe .dcp camera profiles and .cube 3D LUTs
                val dcpPicker = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument(),
                ) { uri ->
                    if (uri != null) viewModel.importDcpProfile(uri)
                }

                val cubePicker = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument(),
                ) { uri ->
                    if (uri != null) viewModel.importCubeLut(uri)
                }

                val nightModelPicker = rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.OpenDocument(),
                ) { uri ->
                    if (uri != null) viewModel.importNightModel(uri)
                }

                when (currentScreen) {
                    AppScreen.CAMERA -> ViewfinderScreen(
                        cameraController = viewModel.cameraController,
                        telemetry = telemetry,
                        liveHistogram = liveHistogram,
                        settings = settings,
                        hasCameraPermission = hasCameraPermission,
                        hasStackedResult = studioState.stackedResult != null,
                        lastThumbnail = lastThumbnail,
                        activeCubeLut = studioState.activeCubeLut,
                        importedLuts = importedLuts,
                        isProcessing = studioState.isProcessing,
                        isCapturing = studioState.isCapturing,
                        processingProgress = studioState.processingProgress,
                        processingLabel = studioState.processingLabel,
                        cameraNotice = cameraNotice,
                        volumeShutterTrigger = volTrigger,
                        onDismissNotice = { viewModel.clearCameraNotice() },
                        onRequestPermission = { permissionLauncher.launch(Manifest.permission.CAMERA) },
                        onSelectCaptureMode = { viewModel.setCaptureMode(it) },
                        onShutterPhoto = { useHw -> viewModel.capturePhotoLosslessDng(useHw) },
                        onShutterBurst = { useHw -> viewModel.captureBurstAndStack(useHw) },
                        onToggleGpuPreview = { viewModel.toggleGpuPreview() },
                        onSelectToneMapper = { viewModel.setToneMapper(it) },
                        onSetFrameCount = { viewModel.setFrameCount(it) },
                        onSetEvStep = { viewModel.setEvStep(it) },
                        onSetBurstExportFormat = { viewModel.setBurstExportFormat(it) },
                        onSetPhotoExportFormat = { viewModel.setPhotoExportFormat(it) },
                        onSetDefaultExportMode = { viewModel.setDefaultExportMode(it) },
                        onSelectAspectRatio = { viewModel.setAspectRatio(it) },
                        onSetEvBias = { viewModel.setEvBias(it) },
                        onSetFocus = { autoOn, norm -> viewModel.updateFocus(autoOn, norm) },
                        onToggleFocusPeaking = { viewModel.setFocusPeaking(it) },
                        onToggleZebra = { viewModel.setZebraClipping(it) },
                        onToggleHistogram = { viewModel.setHistogramEnabled(it) },
                        onSetGridMode = { viewModel.setGridOverlayMode(it) },
                        onToggleHorizon = { viewModel.setHorizonLevelEnabled(it) },
                        onSetSelfTimer = { viewModel.setSelfTimerSeconds(it) },
                        onUpdateCorrections = { dpc, lsc -> viewModel.updateImageCorrections(dpc, lsc) },
                        onSavePreset = { slot -> viewModel.savePreset(slot) },
                        onRecallPreset = { slot -> viewModel.recallPreset(slot) },
                        onUpdateExposure = { autoOn, iso, shutterNs ->
                            viewModel.updateExposure(autoOn, iso, shutterNs)
                        },
                        onUpdateWhiteBalance = { autoOn, kelvin, tint ->
                            viewModel.updateWhiteBalance(autoOn, kelvin, tint)
                        },
                        onPreviewExposure = { autoOn, iso, shutterNs ->
                            viewModel.previewExposure(autoOn, iso, shutterNs)
                        },
                        onPreviewWhiteBalance = { autoOn, kelvin, tint ->
                            viewModel.previewWhiteBalance(autoOn, kelvin, tint)
                        },
                        onBindLiveRawRenderer = { renderer -> viewModel.bindLiveRawRenderer(renderer) },
                        onUpdateNoiseReduction = { tOn, tAmt, cOn, cAmt, lOn, lAmt ->
                            viewModel.updateNoiseReduction(tOn, tAmt, cOn, cAmt, lOn, lAmt)
                        },
                        onSelectLut = { viewModel.selectImportedLut(it) },
                        onDeleteLut = { viewModel.deleteImportedLut(it) },
                        onImportCubeLut = { cubePicker.launch(arrayOf("*/*")) },
                        onChangeLutStrength = { viewModel.setLutStrength(it) },
                        onChangeLookStyle = { c, s -> viewModel.setLookStyle(c, s) },
                        onOpenStudio = { viewModel.navigateTo(AppScreen.STUDIO) },
                        onOpenSettings = { viewModel.navigateTo(AppScreen.SETTINGS) },
                        portraitProcessor = viewModel.portraitProcessor,
                        portraitApertureFStop = portraitApertureFStop,
                        portraitBokehStyle = portraitBokehStyle,
                        portraitFocusPoint = portraitFocusPoint,
                        portraitEngineProvider = portraitEngineProvider,
                        onChangePortraitAperture = { viewModel.setPortraitAperture(it) },
                        onSelectPortraitBokehStyle = { viewModel.setPortraitBokehStyle(it) },
                        onSetPortraitFocusPoint = { nx, ny -> viewModel.setPortraitFocusPoint(nx, ny) },
                        onShutterPortrait = { useHw, bmp -> viewModel.capturePortrait(useHw, bmp) },
                        nightModelReady = nightModelReady,
                        nightDownloadProgress = nightDownloadProgress,
                        nightDownloadLabel = nightDownloadLabel,
                        onToggleNightMode = { viewModel.setNightModeEnabled(it) },
                        onDownloadNightModel = { viewModel.downloadNightModel() },
                        onCancelNightDownload = { viewModel.cancelNightDownload() },
                        onImportNightModel = { nightModelPicker.launch(arrayOf("*/*")) },
                        onToggleSpektra = { viewModel.setSpektraEnabled(it) },
                        onUpdateSpektraLook = { look, s -> viewModel.updateSpektraLook(look, s) },
                        onUpdateSpektraGrain = { i, s, sz -> viewModel.updateSpektraGrain(i, s, sz) },
                        onUpdateSpektraHalation = { i, sc -> viewModel.updateSpektraHalation(i, sc) },
                        onUpdateSpektraBloom = { g, m -> viewModel.updateSpektraBloom(g, m) },
                        onResetSpektra = { viewModel.resetSpektra() },
                        videoController = viewModel.videoController,
                        videoTelemetry = videoTelemetry,
                        hasAudioPermission = hasAudioPermission,
                        onRequestAudioPermission = { audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                        onSelectVideoResolution = { viewModel.setVideoResolution(it) },
                        onSelectVideoFps = { viewModel.setVideoFps(it) },
                        onSelectVideoBitrate = { viewModel.setVideoBitrate(it) },
                        onToggleVideoLogMode = { viewModel.setVideoLogMode(it) },
                        onSelectVideoColorProfile = { viewModel.setVideoColorProfile(it) },
                        onStartVideoRecording = { viewModel.startVideoRecording(hasAudioPermission) },
                        onStopVideoRecording = { viewModel.stopVideoRecording() },
                    )

                    AppScreen.STUDIO -> PreviewStudioScreen(
                        state = studioState,
                        onBack = { viewModel.navigateBack() },
                        onUpdateParams = { viewModel.updateRenderParams(it) },
                        onSelectToneMapper = { viewModel.setToneMapper(it) },
                        onPickDcp = { dcpPicker.launch(arrayOf("*/*")) },
                        onClearDcp = { viewModel.clearDcpProfile() },
                        onPickCubeLut = { cubePicker.launch(arrayOf("*/*")) },
                        onClearCubeLut = { viewModel.clearCubeLut() },
                        onExportUncompressed = { viewModel.exportDng(ExportMode.UNCOMPRESSED_12BIT) },
                        onExportLossless = { viewModel.exportDng(ExportMode.LOSSLESS_LJ92_12BIT) },
                        onLoadTestBurst = { viewModel.loadSyntheticTestBurst() },
                        onDismissBanner = { viewModel.clearBanners() },
                    )

                    AppScreen.PORTRAIT_REVIEW -> {
                        val maps = portraitCaptureResult
                        if (maps != null) {
                            PortraitReviewScreen(
                                captureMaps = maps,
                                apertureFStop = portraitApertureFStop,
                                bokehStyle = portraitBokehStyle,
                                focusPoint = portraitFocusPoint,
                                isExporting = portraitExporting,
                                statusMessage = portraitReviewMessage,
                                onChangeAperture = { viewModel.setPortraitAperture(it) },
                                onSelectBokehStyle = { viewModel.setPortraitBokehStyle(it) },
                                onSetFocusPoint = { nx, ny -> viewModel.setPortraitFocusPoint(nx, ny) },
                                onSaveJpeg = { viewModel.exportPortraitJpeg() },
                                onDismissStatus = { viewModel.clearPortraitReviewMessage() },
                                onBack = { viewModel.navigateBack() },
                            )
                        } else {
                            androidx.compose.runtime.LaunchedEffect(Unit) {
                                viewModel.navigateBack()
                            }
                        }
                    }

                    AppScreen.SETTINGS -> SettingsScreen(
                        settings = settings,
                        activeDcpName = studioState.activeDcp?.profileName ?: settings.activeDcpName,
                        activeLutName = studioState.activeCubeLut?.title ?: settings.activeCubeLutName,
                        onBack = { viewModel.navigateBack() },
                        onSaveVendorTag = { en, name, type, value ->
                            viewModel.updateVendorTag(en, name, type, value)
                        },
                        onSaveBlackLevel = { mode, r, gr, gb, b ->
                            viewModel.updateBlackLevel(mode, r, gr, gb, b)
                        },
                        onSaveWhiteLevel = { mode, v -> viewModel.updateWhiteLevel(mode, v) },
                        onSetFrameCount = { viewModel.setFrameCount(it) },
                        onSetEvStep = { viewModel.setEvStep(it) },
                        onSetDeghostThreshold = { viewModel.updateDeghostThreshold(it) },
                        onPickDcp = { dcpPicker.launch(arrayOf("*/*")) },
                        onPickCubeLut = { cubePicker.launch(arrayOf("*/*")) },
                        onInspectVendorKeys = {
                            viewModel.refreshDeviceCapabilities()
                            viewModel.navigateTo(AppScreen.VENDOR_INSPECTOR)
                        },
                        nightModelReady = nightModelReady,
                        nightDownloadProgress = nightDownloadProgress,
                        nightDownloadLabel = nightDownloadLabel,
                        onToggleNightMode = { viewModel.setNightModeEnabled(it) },
                        onDownloadNightModel = { viewModel.downloadNightModel() },
                        onCancelNightDownload = { viewModel.cancelNightDownload() },
                        onImportNightModel = { nightModelPicker.launch(arrayOf("*/*")) },
                        onRemoveNightModel = { viewModel.removeNightModel() },
                    )

                    AppScreen.VENDOR_INSPECTOR -> VendorInspectorScreen(
                        capabilities = deviceCaps,
                        onBack = { viewModel.navigateBack() },
                        onRefresh = { viewModel.refreshDeviceCapabilities() },
                        onUseVendorKey = { keyName ->
                            viewModel.updateVendorTag(
                                enabled = true,
                                name = keyName,
                                type = settings.customVendorTagType,
                                value = settings.customVendorTagValue,
                            )
                            viewModel.navigateBack()
                        },
                    )
                }
            }
        }
    }
}
