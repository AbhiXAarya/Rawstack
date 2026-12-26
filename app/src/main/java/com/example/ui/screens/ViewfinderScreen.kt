package com.example.ui.screens

import android.graphics.SurfaceTexture
import android.view.TextureView
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.outlined.PhotoLibrary
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.example.R
import com.example.camera.Camera2RawController
import com.example.camera.CameraStatus
import com.example.camera.CameraUiTelemetry
import com.example.data.FrameCountOptions
import com.example.data.SensorSettings
import com.example.data.ToneMapperMode

@Composable
fun ViewfinderScreen(
    cameraController: Camera2RawController,
    telemetry: CameraUiTelemetry,
    settings: SensorSettings,
    hasCameraPermission: Boolean,
    hasStackedResult: Boolean,
    isProcessing: Boolean,
    processingProgress: Float,
    processingLabel: String,
    activeDcpName: String,
    activeLutName: String,
    onRequestPermission: () -> Unit,
    onCaptureBurst: () -> Unit,
    onLoadTestBurst: () -> Unit,
    onSelectFrameCount: (Int) -> Unit,
    onCycleToneMapper: () -> Unit,
    onOpenStudio: () -> Unit,
    onOpenSettings: () -> Unit,
) {
    var textureRef by remember { mutableStateOf<SurfaceTexture?>(null) }
    val burstProgress by animateFloatAsState(
        targetValue = if (telemetry.status == CameraStatus.CAPTURING_BURST && telemetry.burstTargetCount > 0) {
            telemetry.burstCapturedCount.toFloat() / telemetry.burstTargetCount.toFloat()
        } else if (isProcessing) {
            processingProgress
        } else 0f,
        animationSpec = spring(),
        label = "burst_ring",
    )

    DisposableEffect(Unit) {
        onDispose { cameraController.closeCamera() }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(MaterialTheme.colorScheme.background),
    ) {
        // Live Camera2 Preview Surface when permission granted
        if (hasCameraPermission) {
            AndroidView(
                modifier = Modifier.fillMaxSize(),
                factory = { ctx ->
                    TextureView(ctx).apply {
                        surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                                textureRef = st
                                cameraController.openCamera(st, settings)
                            }

                            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) = Unit

                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture): Boolean {
                                textureRef = null
                                cameraController.closeCamera()
                                return true
                            }

                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) = Unit
                        }
                    }
                },
            )
        }

        // Subtle optical vignette + gradient chrome for high-contrast HUD legibility
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        0f to MaterialTheme.colorScheme.background.copy(alpha = 0.85f),
                        0.22f to Color.Transparent,
                        0.68f to Color.Transparent,
                        1f to MaterialTheme.colorScheme.background.copy(alpha = 0.94f),
                    ),
                ),
        )

        // Precision Rule-of-Thirds + Optical Center Crosshair
        val gridColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.14f)
        val crossColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.45f)
        Canvas(modifier = Modifier.fillMaxSize()) {
            val w = size.width
            val h = size.height
            drawLine(gridColor, Offset(w / 3f, h * 0.14f), Offset(w / 3f, h * 0.72f), 1.dp.toPx())
            drawLine(gridColor, Offset(w * 2f / 3f, h * 0.14f), Offset(w * 2f / 3f, h * 0.72f), 1.dp.toPx())
            drawLine(gridColor, Offset(0f, h * 0.33f), Offset(w, h * 0.33f), 1.dp.toPx())
            drawLine(gridColor, Offset(0f, h * 0.53f), Offset(w, h * 0.53f), 1.dp.toPx())
            val cx = w / 2f
            val cy = h * 0.43f
            val arm = 10.dp.toPx()
            drawLine(crossColor, Offset(cx - arm, cy), Offset(cx + arm, cy), 1.2.dp.toPx())
            drawLine(crossColor, Offset(cx, cy - arm), Offset(cx, cy + arm), 1.2.dp.toPx())
        }

        // Center Guidance Card when permission is missing or device lacks RAW sensor
        if (!hasCameraPermission || telemetry.status == CameraStatus.NO_RAW_SUPPORT) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(horizontal = 24.dp),
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    shape = MaterialTheme.shapes.large,
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.90f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                ) {
                    Column(
                        modifier = Modifier.padding(22.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(52.dp)
                                .clip(CircleShape)
                                .background(MaterialTheme.colorScheme.primaryContainer),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.CameraAlt,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(26.dp),
                            )
                        }
                        Text(
                            text = if (!hasCameraPermission) {
                                stringResource(R.string.camera_permission_title)
                            } else {
                                "Hardware RAW Unavailable"
                            },
                            style = MaterialTheme.typography.titleMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            textAlign = TextAlign.Center,
                        )
                        Text(
                            text = if (!hasCameraPermission) {
                                stringResource(R.string.camera_permission_body)
                            } else {
                                telemetry.lastError
                                    ?: "This device/emulator does not expose Camera2 RAW_SENSOR output. Load a synthetic 12-bit bracketed burst to test stacking, OpenGL ES 3.2 AgX/ACES/.dcp/.cube grading, and bit-exact LJ92 DNG export."
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                        if (!hasCameraPermission) {
                            Button(
                                onClick = onRequestPermission,
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .testTag("grant_camera_permission_button"),
                            ) {
                                Text(stringResource(R.string.grant_camera_permission))
                            }
                        }
                        OutlinedButton(
                            onClick = onLoadTestBurst,
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("load_test_burst_button"),
                            border = BorderStroke(1.dp, MaterialTheme.colorScheme.secondary),
                            colors = ButtonDefaults.outlinedButtonColors(
                                contentColor = MaterialTheme.colorScheme.secondary,
                            ),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.AutoAwesome,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(Modifier.width(8.dp))
                            Text(stringResource(R.string.open_studio_sample))
                        }
                    }
                }
            }
        }

        // Top Telemetry Bar
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .windowInsetsPadding(WindowInsets.statusBars)
                .padding(horizontal = 16.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Brand + RAW Bit-Depth Telemetry Pill
                Surface(
                    shape = RoundedCornerShape(50),
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.82f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(8.dp)
                                .clip(CircleShape)
                                .background(
                                    if (telemetry.status == CameraStatus.PREVIEWING) {
                                        MaterialTheme.colorScheme.secondary
                                    } else {
                                        MaterialTheme.colorScheme.primary
                                    },
                                ),
                        )
                        Text(
                            text = "${settings.effectiveBitDepth}-BIT ${telemetry.rawFormatLabel}",
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                        )
                        Text(
                            text = "WL ${settings.whiteLevel}",
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }

                // Right actions: Tone Mapper quick cycle + Settings
                Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                    Surface(
                        onClick = onCycleToneMapper,
                        shape = RoundedCornerShape(50),
                        color = MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.92f),
                        border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.55f)),
                        modifier = Modifier.testTag("cycle_tonemap_button"),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Tune,
                                contentDescription = null,
                                tint = MaterialTheme.colorScheme.primary,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = settings.toneMapper.shortLabel,
                                style = MaterialTheme.typography.labelMedium,
                                color = MaterialTheme.colorScheme.onPrimaryContainer,
                            )
                        }
                    }

                    IconButton(
                        onClick = onOpenSettings,
                        modifier = Modifier.testTag("open_settings_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Settings,
                            contentDescription = stringResource(R.string.cd_settings),
                            tint = MaterialTheme.colorScheme.onSurface,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
            }

            // Secondary metadata strip: Shutter, ISO, EV Bracket Span, Active DCP / LUT
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                val shutterStr = formatShutter(telemetry.liveExposureNs)
                TelemetryChip("$shutterStr · ISO ${telemetry.liveIso}")
                val halfSpan = (settings.frameCount / 2) * settings.evBracketStep
                TelemetryChip("±${"%.1f".format(halfSpan)} EV", accent = MaterialTheme.colorScheme.primary)
                if (settings.customVendorTagEnabled) {
                    TelemetryChip("V-TAG ON", accent = MaterialTheme.colorScheme.secondary)
                }
                if (activeDcpName.isNotBlank()) {
                    TelemetryChip("DCP: $activeDcpName", maxWidth = 110)
                }
                if (activeLutName.isNotBlank()) {
                    TelemetryChip("LUT: $activeLutName", maxWidth = 110)
                }
            }
        }

        // Bottom Camera Cockpit Controls
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .windowInsetsPadding(WindowInsets.navigationBars)
                .padding(horizontal = 20.dp, vertical = 14.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(14.dp),
        ) {
            if (isProcessing) {
                Surface(
                    shape = MaterialTheme.shapes.medium,
                    color = MaterialTheme.colorScheme.surface.copy(alpha = 0.92f),
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.primary.copy(alpha = 0.5f)),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 10.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        CircularProgressIndicator(
                            modifier = Modifier.size(18.dp),
                            strokeWidth = 2.dp,
                            color = MaterialTheme.colorScheme.primary,
                        )
                        Text(
                            text = processingLabel.ifBlank { "Stacking RAW burst…" },
                            style = MaterialTheme.typography.labelMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }

            // Frame Count Selector (3, 5, 8, 12)
            Surface(
                shape = RoundedCornerShape(50),
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.85f),
                border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
            ) {
                Row(
                    modifier = Modifier.padding(4.dp),
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "BURST",
                        style = MaterialTheme.typography.labelSmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 10.dp, end = 4.dp),
                    )
                    FrameCountOptions.ALL.forEach { count ->
                        val selected = settings.frameCount == count
                        Surface(
                            onClick = { onSelectFrameCount(count) },
                            shape = RoundedCornerShape(50),
                            color = if (selected) MaterialTheme.colorScheme.primary else Color.Transparent,
                            modifier = Modifier.testTag("frame_count_$count"),
                        ) {
                            Box(
                                modifier = Modifier
                                    .padding(horizontal = 14.dp, vertical = 10.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = "${count}F",
                                    style = MaterialTheme.typography.labelMedium.copy(
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                    ),
                                    color = if (selected) {
                                        MaterialTheme.colorScheme.onPrimary
                                    } else {
                                        MaterialTheme.colorScheme.onSurface
                                    },
                                )
                            }
                        }
                    }
                }
            }

            // Shutter Row: Studio Button | Shutter Ring | Switch Lens
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                // Open HDR Studio
                Surface(
                    onClick = { if (hasStackedResult) onOpenStudio() else onLoadTestBurst() },
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    border = BorderStroke(
                        1.dp,
                        if (hasStackedResult) MaterialTheme.colorScheme.secondary else MaterialTheme.colorScheme.outline,
                    ),
                    modifier = Modifier
                        .size(54.dp)
                        .testTag("open_studio_button"),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = if (hasStackedResult) Icons.Outlined.PhotoLibrary else Icons.Outlined.AutoAwesome,
                            contentDescription = stringResource(R.string.cd_studio),
                            tint = if (hasStackedResult) {
                                MaterialTheme.colorScheme.secondary
                            } else {
                                MaterialTheme.colorScheme.onSurface
                            },
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }

                // Precision Shutter Trigger with Burst Ring
                val canHardwareCapture = hasCameraPermission && telemetry.status == CameraStatus.PREVIEWING
                val ringBg = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.25f)
                val ringAccent = MaterialTheme.colorScheme.primary
                Box(
                    modifier = Modifier
                        .size(84.dp)
                        .clip(CircleShape)
                        .clickable(enabled = !isProcessing) {
                            if (canHardwareCapture) onCaptureBurst() else onLoadTestBurst()
                        }
                        .testTag("shutter_button"),
                    contentAlignment = Alignment.Center,
                ) {
                    Canvas(modifier = Modifier.fillMaxSize()) {
                        drawCircle(
                            color = ringBg,
                            style = Stroke(width = 4.dp.toPx()),
                        )
                        if (burstProgress > 0f) {
                            drawArc(
                                color = ringAccent,
                                startAngle = -90f,
                                sweepAngle = burstProgress * 360f,
                                useCenter = false,
                                style = Stroke(width = 4.dp.toPx(), cap = StrokeCap.Round),
                            )
                        }
                    }
                    Box(
                        modifier = Modifier
                            .size(66.dp)
                            .clip(CircleShape)
                            .background(
                                if (canHardwareCapture) MaterialTheme.colorScheme.onSurface
                                else MaterialTheme.colorScheme.primary,
                            )
                            .border(2.dp, MaterialTheme.colorScheme.background, CircleShape),
                        contentAlignment = Alignment.Center,
                    ) {
                        Text(
                            text = if (canHardwareCapture) "RAW" else "TEST",
                            style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                            color = MaterialTheme.colorScheme.background,
                        )
                    }
                }

                // Switch Camera Lens
                Surface(
                    onClick = {
                        textureRef?.let { cameraController.switchLens(it, settings) }
                    },
                    enabled = hasCameraPermission,
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surfaceVariant,
                    border = BorderStroke(1.dp, MaterialTheme.colorScheme.outline),
                    modifier = Modifier
                        .size(54.dp)
                        .testTag("switch_camera_button"),
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(
                            imageVector = Icons.Outlined.Cameraswitch,
                            contentDescription = stringResource(R.string.cd_switch_camera),
                            tint = if (hasCameraPermission) {
                                MaterialTheme.colorScheme.onSurface
                            } else {
                                MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.45f)
                            },
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun TelemetryChip(
    label: String,
    accent: Color? = null,
    maxWidth: Int? = null,
) {
    Surface(
        shape = RoundedCornerShape(8.dp),
        color = MaterialTheme.colorScheme.surface.copy(alpha = 0.78f),
        border = BorderStroke(
            1.dp,
            (accent ?: MaterialTheme.colorScheme.outline).copy(alpha = 0.55f),
        ),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelSmall,
            color = accent ?: MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier
                .then(if (maxWidth != null) Modifier.padding(horizontal = 7.dp, vertical = 4.dp) else Modifier.padding(horizontal = 7.dp, vertical = 4.dp)),
        )
    }
}

private fun formatShutter(ns: Long): String {
    if (ns <= 0L) return "1/100s"
    val sec = ns / 1_000_000_000.0
    return if (sec >= 0.5) "${"%.1f".format(sec)}s"
    else "1/${(1.0 / sec).toInt().coerceAtLeast(1)}s"
}
