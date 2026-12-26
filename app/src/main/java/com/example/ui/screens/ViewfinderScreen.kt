package com.example.ui.screens

import android.graphics.Bitmap
import android.graphics.SurfaceTexture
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
import androidx.compose.material.icons.outlined.Filter
import androidx.compose.material.icons.outlined.Grain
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
import com.example.R
import com.example.camera.Camera2RawController
import com.example.camera.CameraStatus
import com.example.camera.CameraUiTelemetry
import com.example.color.CubeLut3D
import com.example.color.ImportedLutEntry
import com.example.data.CaptureMode
import com.example.data.SensorSettings
import com.example.data.ToneMapperMode
import com.example.gl.LiveCameraGlSurfaceView
import com.example.gl.LivePreviewParams
import kotlinx.coroutines.delay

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

    val progressAnim by animateFloatAsState(
        targetValue = if (telemetry.status == CameraStatus.CAPTURING_BURST && telemetry.burstTargetCount > 0) {
            telemetry.burstCapturedCount.toFloat() / telemetry.burstTargetCount.toFloat()
        } else if (isProcessing) {
            processingProgress
        } else 0f,
        animationSpec = spring(),
        label = "shutter_progress",
    )

    LaunchedEffect(cameraNotice) {
        if (cameraNotice != null) {
            delay(3600)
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
        onDispose { cameraController.closeCamera() }
    }

    val liveParams = remember(
        settings.gpuPreviewEnabled,
        settings.toneMapper,
        settings.lutStrength,
        settings.chromaDenoiseEnabled,
        settings.chromaDenoiseStrength,
        settings.luminanceDenoiseEnabled,
        settings.luminanceDenoiseStrength,
        telemetry.lensFacing,
    ) {
        LivePreviewParams(
            gpuPreviewEnabled = settings.gpuPreviewEnabled,
            toneMapperId = settings.toneMapper.id,
            lutStrength = settings.lutStrength,
            chromaDenoiseStrength = if (settings.chromaDenoiseEnabled) settings.chromaDenoiseStrength else 0f,
            luminanceDenoiseStrength = if (settings.luminanceDenoiseEnabled) settings.luminanceDenoiseStrength else 0f,
            mirrorHorizontal = telemetry.lensFacing == android.hardware.camera2.CameraCharacteristics.LENS_FACING_FRONT,
        )
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black),
    ) {
        // 1. Pitch-black Top Bar with EXACTLY 4 evenly spaced options: LUT, NR, GPU, Tonemap
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.Black)
                .windowInsetsPadding(WindowInsets.statusBars)
                .padding(horizontal = 12.dp, vertical = 10.dp),
            horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            val anyNrActive = settings.temporalDenoiseEnabled ||
                settings.chromaDenoiseEnabled ||
                settings.luminanceDenoiseEnabled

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

        // 2. Central Live GPU Viewfinder Frame
        Box(
            modifier = Modifier
                .fillMaxWidth()
                .weight(1f)
                .background(Color(0xFF0A0A0C)),
        ) {
            if (hasCameraPermission) {
                LiveCameraGlSurfaceView(
                    params = liveParams,
                    activeCubeLut = activeCubeLut,
                    onSurfaceTextureReady = { st ->
                        textureRef = st
                        cameraController.openCamera(st, settings)
                    },
                    modifier = Modifier.fillMaxSize(),
                )
            }

            // Dismiss open top overlay when tapping viewfinder canvas
            if (activePanel != CameraTopPanel.NONE) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                        ) { activePanel = CameraTopPanel.NONE },
                )
            }

            // Guidance card when camera permission missing or hardware RAW absent
            if (!hasCameraPermission || telemetry.status == CameraStatus.NO_RAW_SUPPORT) {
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
                                    "Tap the shutter to test single-shot Lossless LJ92 DNG export or load a synthetic 12-bit RAW frame."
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
                                        stringResource(R.string.open_studio_sample)
                                    },
                                )
                            }
                        }
                    }
                }
            }

            // Processing / Save Notice Pill
            Column(
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 12.dp, start = 16.dp, end = 16.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(8.dp),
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

            // Active Overlay Drawer (LUT / NR / Tonemap) positioned cleanly above zoom pill
            androidx.compose.animation.AnimatedVisibility(
                visible = activePanel != CameraTopPanel.NONE,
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
                    CameraTopPanel.NONE -> Unit
                }
            }

            // Screenshot-matching bottom viewfinder controls: Zoom Pill (center) & Settings Circle (right)
            if (activePanel == CameraTopPanel.NONE) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .align(Alignment.BottomCenter)
                        .padding(horizontal = 18.dp, vertical = 14.dp),
                ) {
                    // 1x / 2x Zoom Pill
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = Color(0x66000000),
                        modifier = Modifier.align(Alignment.Center),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            modifier = Modifier.padding(horizontal = 4.dp),
                        ) {
                            listOf(1.0f to "1x", 2.0f to "2x").forEach { (zoom, label) ->
                                val selected = kotlin.math.abs(telemetry.liveZoomRatio - zoom) < 0.35f
                                Box(
                                    modifier = Modifier
                                        .minimumInteractiveComponentSize()
                                        .clip(CircleShape)
                                        .clickable { cameraController.setZoomRatio(zoom) }
                                        .padding(horizontal = 10.dp, vertical = 6.dp)
                                        .testTag("zoom_pill_$label"),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Text(
                                        text = label,
                                        style = MaterialTheme.typography.labelMedium.copy(
                                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                            fontSize = 13.sp,
                                        ),
                                        color = if (selected) CameraYellow else Color.White,
                                    )
                                }
                            }
                        }
                    }

                    // Bottom-right circular settings button (matches screenshot wand position)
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

        // 3. Pure pitch-black Bottom Mode Strip (ONLY Burst and Photo) + Shutter Deck
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .background(Color.Black)
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(top = 14.dp, bottom = 18.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(20.dp),
        ) {
            // ONLY two capture modes: Burst and Photo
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

            // Shutter Row: Thumbnail | Yellow-ringed Shutter Button | Switch Camera
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 28.dp),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Left: rounded-square thumbnail of last capture (taps into HDR/DNG Studio)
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

                // Center: Iconic yellow-ringed circular shutter button matching screenshot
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
                        // Subtle inner yellow ring (signature Photo/Burst aesthetic from screenshot)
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

                // Right: Switch Camera circular dark button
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
            .padding(horizontal = 12.dp, vertical = 6.dp)
            .testTag(testTag),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = label,
            tint = if (active) CameraYellow else Color.White,
            modifier = Modifier.size(24.dp),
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
