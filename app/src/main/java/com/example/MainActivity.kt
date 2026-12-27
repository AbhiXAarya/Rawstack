package com.example

import android.Manifest
import android.content.pm.PackageManager
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.example.data.ExportMode
import com.example.data.ToneMapperMode
import com.example.ui.AppScreen
import com.example.ui.MainViewModel
import com.example.ui.screens.PreviewStudioScreen
import com.example.ui.screens.SettingsScreen
import com.example.ui.screens.VendorInspectorScreen
import com.example.ui.screens.ViewfinderScreen
import com.example.ui.theme.RawStackHdrTheme

class MainActivity : ComponentActivity() {

    private val viewModel: MainViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()

        setContent {
            RawStackHdrTheme {
                val currentScreen by viewModel.currentScreen.collectAsStateWithLifecycle()
                val settings by viewModel.settings.collectAsStateWithLifecycle()
                val telemetry by viewModel.cameraTelemetry.collectAsStateWithLifecycle()
                val studioState by viewModel.studioState.collectAsStateWithLifecycle()
                val deviceCaps by viewModel.deviceCapabilities.collectAsStateWithLifecycle()
                val importedLuts by viewModel.importedLuts.collectAsStateWithLifecycle()
                val lastThumbnail by viewModel.lastThumbnail.collectAsStateWithLifecycle()
                val cameraNotice by viewModel.cameraNotice.collectAsStateWithLifecycle()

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

                when (currentScreen) {
                    AppScreen.CAMERA -> ViewfinderScreen(
                        cameraController = viewModel.cameraController,
                        telemetry = telemetry,
                        settings = settings,
                        hasCameraPermission = hasCameraPermission,
                        hasStackedResult = studioState.stackedResult != null,
                        lastThumbnail = lastThumbnail,
                        activeCubeLut = studioState.activeCubeLut,
                        importedLuts = importedLuts,
                        isProcessing = studioState.isProcessing,
                        processingProgress = studioState.processingProgress,
                        processingLabel = studioState.processingLabel,
                        cameraNotice = cameraNotice,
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
                        onSetDefaultExportMode = { viewModel.setDefaultExportMode(it) },
                        onSelectAspectRatio = { viewModel.setAspectRatio(it) },
                        onUpdateExposure = { autoOn, iso, shutterNs ->
                            viewModel.updateExposure(autoOn, iso, shutterNs)
                        },
                        onUpdateWhiteBalance = { autoOn, kelvin, tint ->
                            viewModel.updateWhiteBalance(autoOn, kelvin, tint)
                        },
                        onBindLiveRawRenderer = { renderer -> viewModel.bindLiveRawRenderer(renderer) },
                        onUpdateNoiseReduction = { tOn, tAmt, cOn, cAmt, lOn, lAmt ->
                            viewModel.updateNoiseReduction(tOn, tAmt, cOn, cAmt, lOn, lAmt)
                        },
                        onSelectLut = { viewModel.selectImportedLut(it) },
                        onDeleteLut = { viewModel.deleteImportedLut(it) },
                        onImportCubeLut = { cubePicker.launch(arrayOf("*/*")) },
                        onChangeLutStrength = { viewModel.setLutStrength(it) },
                        onOpenStudio = { viewModel.navigateTo(AppScreen.STUDIO) },
                        onOpenSettings = { viewModel.navigateTo(AppScreen.SETTINGS) },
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
