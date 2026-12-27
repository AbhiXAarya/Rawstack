package com.example.ui.screens

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.compose.animation.AnimatedVisibility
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
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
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
import androidx.compose.material.icons.outlined.Filter
import androidx.compose.material.icons.outlined.Grain
import androidx.compose.material.icons.outlined.HdrStrong
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.R
import com.example.camera.Camera2RawController
import com.example.camera.CameraStatus
import com.example.camera.CameraUiTelemetry
import com.example.color.CubeLut3D
import com.example.color.ImportedLutEntry
import com.example.data.AspectRatioOption
import com.example.data.BurstExportFormat
import com.example.data.CaptureMode
import com.example.data.ExportMode
import com.example.data.SensorSettings
import com.example.data.ToneMapperMode
import com.example.gl.LiveRawGlRenderer
import com.example.gl.LiveRawGlSurfaceView
import com.example.gl.LiveRawPreviewParams
import kotlinx.coroutines.delay
import kotlin.math.abs

@Composable
fun ViewfinderScreen(
    cameraController: Camera2RawController,
    telemetry: CameraUiTelemetry,
    settings: SensorSettings,
    hasCameraPermission: Boolean,
    hasStackedResult: Boolean,
    lastThumbnail: Bitmap?,
    activeCubeLut: CubeLut3D?,
    importedLuts: List<ImportedLutEntry>,
    isProcessing: Boolean,
    processingProgress: Float,
    processingLabel: String,
    cameraNotice: String?,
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
    onSetDefaultExportMode: (ExportMode) -> Unit,
    onSelectAspectRatio: (AspectRatioOption) -> Unit,
    onUpdateExposure: (autoOn: Boolean, iso: Int, shutterNs: Long) -> Unit,
    onUpdateWhiteBalance: (autoOn: Boolean, kelvin: Int, tint: Float) -> Unit,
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
    onOpenStudio: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    var textureRef by remember { mutableStateOf<SurfaceTexture?>(null) }
    var activePanel by remember { mutableStateOf(CameraTopPanel.NONE) }
    var zoomExpanded by remember { mutableStateOf(false) }

    val progressAnim by animateFloatAsState(
        targetValue = if (telemetry.status == CameraStatus.CAPTURING_BURST && telemetry.burstTargetCount > 0) {
            telemetry.burstCapturedCount.toFloat() / telemetry.burstTargetCount.toFloat()
        } else if (isProcessing) {
            processingProgress
        } else 0f,
        animationSpec = spring(),
        label = "shutter_progress",
    )

    // Close HDR panel if user switches back to Photo mode
    LaunchedEffect(settings.captureMode) {
        if (settings.captureMode != CaptureMode.BURST && activePanel == CameraTopPanel.HDR) {
            activePanel = CameraTopPanel.NONE
        }
    }

    LaunchedEffect(cameraNotice) {
        if (cameraNotice != null) {
            delay(4000)
            onDismissNotice()
        }
    }

    LaunchedEffect(hasCameraPermission, textureRef) {
        val st = textureRef
        if (hasCameraPermission && st != null && telemetry.status == CameraStatus.IDLE) {
            cameraController.openCamera(st, settings)
        }
    }

    DisposableEffect(Unit) {
        onDispose {
            onBindLiveRawRenderer(null)
            cameraController.closeCamera()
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
    ) {
        LiveRawPreviewParams(
            toneMapperId = settings.toneMapper.id,
            lutStrength = settings.lutStrength,
            chromaDenoiseStrength = if (settings.chromaDenoiseEnabled) settings.chromaDenoiseStrength else 0f,
            luminanceDenoiseStrength = if (settings.luminanceDenoiseEnabled) settings.luminanceDenoiseStrength else 0f,
            aspectW = settings.aspectRatio.ratioW,
            aspectH = settings.aspectRatio.ratioH,
            exposureGain = 1.0f,
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        // 1. Pitch-black Top Bar: HDR (Burst mode) + LUT + NR + GPU + Tonemap
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.Black)
                .windowInsetsPadding(WindowInsets.statusBars)
                .padding(horizontal = 8.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val anyNrActive = settings.temporalDenoiseEnabled ||
                settings.chromaDenoiseEnabled ||
                settings.luminanceDenoiseEnabled

            if (settings.captureMode == CaptureMode.BURST) {
                TopBarOptionButton(
                    icon = Icons.Outlined.HdrStrong,
                    label = stringResource(R.string.top_hdr),
                    active = activePanel == CameraTopPanel.HDR,
                    testTag = "top_option_hdr",
                    onClick = {
                        activePanel = if (activePanel == CameraTopPanel.HDR) {
                            CameraTopPanel.NONE
                        } else {
                            CameraTopPanel.HDR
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
                    activePanel = if (activePanel == CameraTopPanel.NOISE_REDUCTION) {
                        CameraTopPanel.NONE
                    } else {
                        CameraTopPanel.NOISE_REDUCTION
                    }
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
                label = if (settings.toneMapper == ToneMapperMode.ACES_FILMIC) "ACES" else "AgX",
                active = activePanel == CameraTopPanel.TONEMAP,
                testTag = "top_option_tonemap",
                onClick = {
                    activePanel = if (activePanel == CameraTopPanel.TONEMAP) {
                        CameraTopPanel.NONE
                    } else {
                        CameraTopPanel.TONEMAP
                    }
                },
            )
        }

        // 2. Central Viewfinder: Native Android Camera2 Preview (default) OR Real RAW -> Rec.709 GPU Preview
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(Color(0xFF0A0A0C)),
        ) {
            if (hasCameraPermission) {
                // Keep native TextureView attached so Camera2 previewSurface stays valid during GPU mode switches
                AndroidView(
                    modifier = Modifier
                        .fillMaxSize()
                        .alpha(if (settings.gpuPreviewEnabled) 0f else 1f),
                    factory = { ctx ->
                        TextureView(ctx).apply {
                            surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                                override fun onSurfaceTextureAvailable(surface: SurfaceTexture, w: Int, h: Int) {
                                    textureRef = surface
                                    cameraController.openCamera(surface, settings)
                                }

                                override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, w: Int, h: Int) = Unit

                                override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean {
                                    textureRef = null
                                    cameraController.closeCamera()
                                    return true
                                }

                                override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
                            }
                        }
                    },
                )

                // Real Camera2 RAW stream -> Rec.709 GPU GLSL preview when GPU icon is ON
                if (settings.gpuPreviewEnabled) {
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

            // Sensor-crop Aspect Ratio Framing Mask (4:3, 16:9, 3:2, 1:1)
            AspectRatioCropMask(
                aspectRatio = settings.aspectRatio,
                modifier = Modifier.fillMaxSize(),
            )

            // Dismiss open overlay or expanded zoom strip when tapping canvas
            if (activePanel != CameraTopPanel.NONE || zoomExpanded) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) {
                            activePanel = CameraTopPanel.NONE
                            zoomExpanded = false
                        },
                )
            }

            // Compact top-row badges inside viewfinder: Stream Mode (left) & Aspect Ratio crop pill (right)
            if (activePanel != CameraTopPanel.HDR) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.TopCenter)
                        .padding(horizontal = 14.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = Color(0x88000000),
                        border = BorderStroke(
                            1.dp,
                            if (settings.gpuPreviewEnabled) CameraYellow.copy(alpha = 0.55f) else Color(0x28FFFFFF),
                        ),
                    ) {
                        Text(
                            text = if (settings.gpuPreviewEnabled) "RAW → REC.709" else "ANDROID",
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 10.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = if (settings.gpuPreviewEnabled) CameraYellow else Color(0xFFD1D1D6),
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                        )
                    }

                    // Step 3: On-screen Aspect Ratio Sensor Crop cycler (4:3, 16:9, 3:2, 1:1)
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
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 11.sp,
                                fontWeight = FontWeight.Bold,
                            ),
                            color = CameraYellow,
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
                        )
                    }
                }
            }

            // HDR Burst Overlay opens RIGHT UNDERNEATH the top bar HDR icon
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

            // Guidance card when camera permission missing or hardware RAW absent
            if ((!hasCameraPermission || telemetry.status == CameraStatus.NO_RAW_SUPPORT) &&
                activePanel == CameraTopPanel.NONE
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
                                text = if (!hasCameraPermission) {
                                    stringResource(R.string.camera_permission_title)
                                } else {
                                    "Hardware RAW Unavailable"
                                },
                                style = MaterialTheme.typography.titleMedium,
                                color = Color.White,
                                textAlign = TextAlign.Center,
                            )
                            Text(
                                text = if (!hasCameraPermission) {
                                    stringResource(R.string.camera_permission_body)
                                } else {
                                    "Tap the shutter to test full-res Lossless LJ92 DNG or HDR burst stacking."
                                },
                                style = MaterialTheme.typography.bodySmall,
                                color = Color(0xFFB4B4BC),
                                textAlign = TextAlign.Center,
                            )
                            if (!hasCameraPermission) {
                                Button(
                                    onClick = onRequestPermission,
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = CameraYellow,
                                        contentColor = Color.Black,
                                    ),
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("grant_camera_permission_button"),
                                ) {
                                    Text(
                                        text = stringResource(R.string.grant_camera_permission),
                                        fontWeight = FontWeight.SemiBold,
                                    )
                                }
                            }
                            OutlinedButton(
                                onClick = {
                                    if (settings.captureMode == CaptureMode.PHOTO) onShutterPhoto(false)
                                    else onShutterBurst(false)
                                },
                                border = BorderStroke(1.dp, Color(0x55FFFFFF)),
                                colors = ButtonDefaults.outlinedButtonColors(contentColor = Color.White),
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("load_test_burst_button"),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.AutoAwesome,
                                    contentDescription = null,
                                    modifier = Modifier.size(18.dp),
                                )
                                Spacer(Modifier.width(8.dp))
                                Text(
                                    text = if (settings.captureMode == CaptureMode.PHOTO) {
                                        "Test Lossless LJ92 Photo"
                                    } else {
                                        "Test ${settings.frameCount}F HDR Burst"
                                    },
                                )
                            }
                        }
                    }
                }
            }

            // Processing / Save Notice Pill
            if (activePanel != CameraTopPanel.HDR) {
                Column(
                    modifier = Modifier
                        .align(Alignment.TopCenter)
                        .padding(top = 48.dp, start = 16.dp, end = 16.dp),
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
                                CircularProgressIndicator(
                                    modifier = Modifier.size(16.dp),
                                    strokeWidth = 2.dp,
                                    color = CameraYellow,
                                )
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

            // Bottom Overlay Drawer (LUT / NR / Tonemap / Exposure & WB)
            androidx.compose.animation.AnimatedVisibility(
                visible = activePanel != CameraTopPanel.NONE && activePanel != CameraTopPanel.HDR,
                enter = fadeIn() + slideInVertically { it / 4 },
                exit = fadeOut() + slideOutVertically { it / 4 },
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 14.dp),
            ) {
                when (activePanel) {
                    CameraTopPanel.LUT -> LutPickerOverlay(
                        importedLuts = importedLuts,
                        activeLutPath = settings.activeCubeLutPath,
                        lutStrength = settings.lutStrength,
                        gpuPreviewEnabled = settings.gpuPreviewEnabled,
                        onSelectLut = onSelectLut,
                        onDeleteLut = onDeleteLut,
                        onImportCube = onImportCubeLut,
                        onChangeStrength = onChangeLutStrength,
                        onClose = { activePanel = CameraTopPanel.NONE },
                    )
                    CameraTopPanel.NOISE_REDUCTION -> NoiseReductionOverlay(
                        settings = settings,
                        onUpdateNoiseReduction = onUpdateNoiseReduction,
                        onClose = { activePanel = CameraTopPanel.NONE },
                    )
                    CameraTopPanel.TONEMAP -> ToneMapOverlay(
                        activeMode = settings.toneMapper,
                        onSelectMode = onSelectToneMapper,
                        onClose = { activePanel = CameraTopPanel.NONE },
                    )
                    CameraTopPanel.EXPOSURE -> ExposureWbOverlay(
                        settings = settings,
                        liveIso = telemetry.liveIso,
                        liveExposureNs = telemetry.liveExposureNs,
                        onUpdateExposure = onUpdateExposure,
                        onUpdateWhiteBalance = onUpdateWhiteBalance,
                        onClose = { activePanel = CameraTopPanel.NONE },
                    )
                    else -> Unit
                }
            }

            // Bottom viewfinder controls: AE/M (left) | 1.0x..2.0x Zoom (center) | Settings (right)
            if (activePanel == CameraTopPanel.NONE || activePanel == CameraTopPanel.HDR) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .padding(horizontal = 16.dp, vertical = 12.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    if (zoomExpanded) {
                        ZoomStepStrip(
                            currentZoom = telemetry.liveZoomRatio,
                            onSelectZoom = { z -> cameraController.setZoomRatio(z) },
                            modifier = Modifier.fillMaxWidth(),
                        )
                    }

                    Box(modifier = Modifier.fillMaxWidth()) {
                        // Left: AE / M Exposure + WB/Tint toggle button
                        Surface(
                            onClick = {
                                zoomExpanded = false
                                activePanel = if (activePanel == CameraTopPanel.EXPOSURE) {
                                    CameraTopPanel.NONE
                                } else {
                                    CameraTopPanel.EXPOSURE
                                }
                            },
                            shape = CircleShape,
                            color = if (!settings.autoExposureEnabled || !settings.autoWhiteBalanceEnabled) {
                                CameraYellow.copy(alpha = 0.2f)
                            } else {
                                Color(0x73000000)
                            },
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
                                    style = MaterialTheme.typography.labelMedium.copy(
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 12.sp,
                                    ),
                                    color = if (settings.autoExposureEnabled) Color.White else CameraYellow,
                                )
                            }
                        }

                        // Center: Active Zoom Pill (taps to expand 1.0x, 1.1x, ..., 1.9x, 2.0x)
                        val z = telemetry.liveZoomRatio.coerceIn(1.0f, 2.0f)
                        val zLabel = if (abs(z - 1f) < 0.05f) "1x"
                        else if (abs(z - 2f) < 0.05f) "2x"
                        else "${"%.1f".format(z)}x"
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = Color(0x88000000),
                            border = BorderStroke(
                                1.dp,
                                if (zoomExpanded) CameraYellow else Color(0x28FFFFFF),
                            ),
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
                                Text(
                                    text = zLabel,
                                    style = MaterialTheme.typography.labelMedium.copy(
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 13.sp,
                                    ),
                                    color = CameraYellow,
                                )
                                Text(
                                    text = if (zoomExpanded) "▾" else "1–2x",
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                    color = Color(0xFFD1D1D6),
                                )
                            }
                        }

                        // Right: Settings button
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
                                Icon(
                                    imageVector = Icons.Outlined.Settings,
                                    contentDescription = stringResource(R.string.cd_settings),
                                    tint = Color.White,
                                    modifier = Modifier.size(21.dp),
                                )
                            }
                        }
                    }
                }
            }
        }

        // 3. Pitch-black Bottom Mode Strip (ONLY Burst and Photo) + Shutter Deck
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.Black)
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(top = 12.dp, bottom = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(32.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                CaptureMode.entries.forEach { mode ->
                    val selected = settings.captureMode == mode
                    Box(
                        modifier = Modifier
                            .minimumInteractiveComponentSize()
                            .clickable(
                                interactionSource = remember { MutableInteractionSource() },
                                indication = null,
                            ) { onSelectCaptureMode(mode) }
                            .padding(horizontal = 12.dp, vertical = 6.dp)
                            .testTag("mode_tab_${mode.name.lowercase()}"),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = mode.label,
                            style = MaterialTheme.typography.titleMedium.copy(
                                fontSize = 16.sp,
                                fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            ),
                            color = if (selected) CameraYellow else Color(0xE0FFFFFF),
                        )
                    }
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 28.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Left: rounded-square thumbnail of last capture (taps into Studio)
                Box(
                    modifier = Modifier
                        .size(54.dp)
                        .clip(RoundedCornerShape(10.dp))
                        .background(Color(0xFF1C1C1E))
                        .border(1.dp, Color(0x28FFFFFF), RoundedCornerShape(10.dp))
                        .clickable {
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
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Icon(
                            imageVector = Icons.Outlined.PhotoLibrary,
                            contentDescription = stringResource(R.string.cd_studio),
                            tint = Color(0xFF9E9EA6),
                            modifier = Modifier.size(22.dp),
                        )
                    }
                }

                // Center: Yellow-ringed Shutter Button
                val canHardwareCapture = hasCameraPermission && telemetry.status == CameraStatus.PREVIEWING
                val interactionSource = remember { MutableInteractionSource() }
                val isPressed by interactionSource.collectIsPressedAsState()
                val scale by animateFloatAsState(
                    targetValue = if (isPressed) 0.92f else 1f,
                    animationSpec = spring(),
                    label = "shutter_scale",
                )

                Box(
                    modifier = Modifier
                        .size(82.dp)
                        .scale(scale)
                        .clip(CircleShape)
                        .clickable(
                            interactionSource = interactionSource,
                            indication = null,
                            enabled = !isProcessing,
                        ) {
                            if (settings.captureMode == CaptureMode.PHOTO) {
                                onShutterPhoto(canHardwareCapture)
                            } else {
                                onShutterBurst(canHardwareCapture)
                            }
                        }
                        .testTag("shutter_button"),
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        val outerStroke = 4.dp.toPx()
                        drawCircle(
                            color = Color(0xFFE5E5EA),
                            radius = size.minDimension / 2f - outerStroke / 2f,
                            style = Stroke(width = outerStroke),
                        )
                        drawCircle(
                            color = CameraYellow,
                            radius = size.minDimension / 2f - 10.dp.toPx(),
                            style = Stroke(width = 2.dp.toPx()),
                        )
                        if (progressAnim > 0f) {
                            drawArc(
                                color = CameraYellow,
                                startAngle = -90f,
                                sweepAngle = progressAnim * 360f,
                                useCenter = false,
                                style = Stroke(width = outerStroke + 1.dp.toPx(), cap = StrokeCap.Round),
                            )
                        }
                    }
                    if (settings.captureMode == CaptureMode.BURST) {
                        Text(
                            text = "${settings.frameCount}F",
                            style = MaterialTheme.typography.labelMedium.copy(fontWeight = FontWeight.Bold),
                            color = CameraYellow,
                        )
                    }
                }

                // Right: Switch Camera button
                Surface(
                    onClick = { textureRef?.let { cameraController.switchLens(it, settings) } },
                    enabled = hasCameraPermission,
                    shape = CircleShape,
                    color = Color(0xFF1F1F22),
                    modifier = Modifier
                        .size(54.dp)
                        .testTag("switch_camera_button"),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Outlined.Cameraswitch,
                            contentDescription = stringResource(R.string.cd_switch_camera),
                            tint = if (hasCameraPermission) Color.White else Color(0x66FFFFFF),
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TopBarOptionButton(
    icon: ImageVector,
    label: String,
    active: Boolean,
    testTag: String,
    onClick: () -> Unit,
) {
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(2.dp),
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(12.dp))
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 6.dp)
            .testTag(testTag),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = if (active) CameraYellow else Color.White,
            modifier = Modifier.size(23.dp),
        )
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
