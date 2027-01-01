package com.example.ui.screens

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.data.SensorSettings
import com.example.data.VideoAspectCategory
import com.example.data.VideoBitrate
import com.example.data.VideoColorProfile
import com.example.data.VideoFps
import com.example.data.VideoResolution
import com.example.video.LogTonemapBuilder
import com.example.video.VideoState
import com.example.video.VideoTelemetry

private val RecordRed = Color(0xFFFF3B30)

/**
 * Pulsing red recording timer pill shown at the top of the viewfinder while recording video.
 */
@Composable
fun VideoRecordingTimerPill(
    elapsedMs: Long,
    modifier: Modifier = Modifier,
) {
    val pulse = rememberInfiniteTransition(label = "rec_dot_pulse")
    val dotAlpha by pulse.animateFloat(
        initialValue = 1f,
        targetValue = 0.25f,
        animationSpec = infiniteRepeatable(tween(550), RepeatMode.Reverse),
        label = "rec_dot_alpha",
    )

    Surface(
        shape = RoundedCornerShape(50),
        color = Color(0xB8000000),
        border = BorderStroke(1.dp, RecordRed.copy(alpha = 0.65f)),
        modifier = modifier.testTag("video_recording_timer"),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
        ) {
            Box(
                modifier = Modifier
                    .size(8.dp)
                    .alpha(dotAlpha)
                    .clip(CircleShape)
                    .background(RecordRed),
            )
            Text(
                text = LogTonemapBuilder.formatRecordingTime(elapsedMs),
                style = MaterialTheme.typography.labelMedium.copy(
                    fontFamily = FontFamily.Monospace,
                    fontWeight = FontWeight.Bold,
                    fontSize = 13.sp,
                ),
                color = Color.White,
            )
        }
    }
}

/**
 * Compact horizontal control strip for Video Mode:
 * Format/Ratio drawer trigger (`4K`, `OG 4:3`, `2.39:1`, etc.), FPS (`24`/`30`),
 * Bitrate (`50M`–`120M`), and `LOG` vs `HLG10/STD` toggle. Locks cleanly while recording.
 */
@Composable
fun VideoControlsPanel(
    settings: SensorSettings,
    telemetry: VideoTelemetry,
    formatPickerOpen: Boolean,
    onToggleFormatPicker: () -> Unit,
    onSelectFps: (VideoFps) -> Unit,
    onSelectBitrate: (VideoBitrate) -> Unit,
    onSelectColorProfile: (VideoColorProfile) -> Unit,
    modifier: Modifier = Modifier,
) {
    val isRecording = telemetry.state == VideoState.RECORDING
    val controlsEnabled = !isRecording

    Row(
        modifier = modifier
            .fillMaxWidth()
            .background(Color(0xFF0A0A0C))
            .horizontalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        // Resolution / Cinema Aspect Ratio pill (opens full grouped picker)
        VideoQuickPill(
            label = "${settings.videoResolution.label} ▾",
            highlighted = formatPickerOpen || settings.videoResolution != VideoResolution.RES_1080P,
            enabled = controlsEnabled,
            testTag = "video_res_pill",
            onClick = onToggleFormatPicker,
        )

        // FPS pill (cycles 24 ↔ 30)
        VideoQuickPill(
            label = "${settings.videoFps.label}fps",
            highlighted = settings.videoFps == VideoFps.FPS_24,
            enabled = controlsEnabled,
            testTag = "video_fps_pill",
            onClick = {
                val next = if (settings.videoFps == VideoFps.FPS_24) {
                    VideoFps.FPS_30
                } else {
                    VideoFps.FPS_24
                }
                onSelectFps(next)
            },
        )

        // Bitrate pill (cycles 50M -> 80M -> 100M -> 120M)
        VideoQuickPill(
            label = "${settings.videoBitrate.label}bps",
            highlighted = settings.videoBitrate == VideoBitrate.MBPS_100 || settings.videoBitrate == VideoBitrate.MBPS_120,
            enabled = controlsEnabled,
            testTag = "video_bitrate_pill",
            onClick = {
                val all = VideoBitrate.entries
                val idx = all.indexOf(settings.videoBitrate)
                onSelectBitrate(all[(idx + 1) % all.size])
            },
        )

        // Color Profile pill (cycles HLG10 -> Rec.709 -> LOG -> LogC3 AWG3)
        val profile = settings.videoColorProfile
        val profileLabel = when (profile) {
            VideoColorProfile.HLG10 -> if (telemetry.isHlg10Supported) {
                stringResource(R.string.video_mode_std)
            } else {
                stringResource(R.string.video_mode_sdr)
            }
            VideoColorProfile.REC709 -> stringResource(R.string.video_mode_rec709)
            VideoColorProfile.FLAT_LOG -> stringResource(R.string.video_mode_log)
            VideoColorProfile.LOGC3_AWG3 -> "LogC3"
        }
        val profileAccent = when (profile) {
            VideoColorProfile.HLG10 -> Color(0xFF34C759)
            VideoColorProfile.REC709 -> Color(0xFFE5E5EA)
            VideoColorProfile.FLAT_LOG -> CameraYellow
            VideoColorProfile.LOGC3_AWG3 -> Color(0xFF64D2FF)
        }
        VideoQuickPill(
            label = profileLabel,
            highlighted = true,
            accentColor = profileAccent,
            enabled = controlsEnabled,
            testTag = "video_log_toggle",
            onClick = {
                val all = VideoColorProfile.entries
                val next = all[(all.indexOf(profile) + 1) % all.size]
                onSelectColorProfile(next)
            },
        )

        // Subtle live status tag
        Surface(
            shape = RoundedCornerShape(50),
            color = Color(0xFF18181B),
            border = BorderStroke(1.dp, Color(0x22FFFFFF)),
        ) {
            Text(
                text = "OIS · AAC 192k",
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.Medium),
                color = Color(0xFFA1A1AA),
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
            )
        }
    }
}

/**
 * Grouped drawer for picking Video resolution and cinema / open-gate aspect ratios.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
fun VideoFormatPickerOverlay(
    selected: VideoResolution,
    actualWidth: Int,
    actualHeight: Int,
    onSelect: (VideoResolution) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = Color(0xEB111114),
        border = BorderStroke(1.dp, Color(0x28FFFFFF)),
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp)
            .testTag("video_format_picker_overlay"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column {
                    Text(
                        text = "Cinema & Open Gate Formats",
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = Color.White,
                    )
                    Text(
                        text = "Active sensor output: ${actualWidth}×${actualHeight}",
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                        color = CameraYellow,
                    )
                }
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.testTag("video_format_picker_close"),
                ) {
                    Icon(Icons.Outlined.Close, contentDescription = "Close format picker", tint = Color(0xFFD1D1D6))
                }
            }

            VideoAspectCategory.entries.forEach { category ->
                val items = VideoResolution.entries.filter { it.category == category }
                Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    Text(
                        text = category.label.uppercase(),
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontSize = 10.sp,
                            fontWeight = FontWeight.Bold,
                            letterSpacing = 0.8.sp,
                        ),
                        color = Color(0xFF9E9EA6),
                    )
                    FlowRow(
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                        verticalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        items.forEach { preset ->
                            VideoFormatChip(
                                preset = preset,
                                active = preset == selected,
                                onClick = {
                                    onSelect(preset)
                                    onClose()
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun VideoFormatChip(
    preset: VideoResolution,
    active: Boolean,
    onClick: () -> Unit,
) {
    val borderColor = if (active) CameraYellow else Color(0x2EFFFFFF)
    val bgColor = if (active) CameraYellow.copy(alpha = 0.18f) else Color(0xFF1C1C20)
    // Proportional mini frame rectangle showing relative shape (4:3 tall vs 2.39:1 wide)
    val maxThumbW = 24f
    val maxThumbH = 14f
    val ratio = preset.aspectRatio
    val thumbW = if (ratio >= maxThumbW / maxThumbH) maxThumbW else maxThumbH * ratio
    val thumbH = if (ratio >= maxThumbW / maxThumbH) maxThumbW / ratio else maxThumbH

    Surface(
        shape = RoundedCornerShape(12.dp),
        color = bgColor,
        border = BorderStroke(1.dp, borderColor),
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .clickable(onClick = onClick)
            .testTag("video_fmt_${preset.name.lowercase()}"),
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp),
        ) {
            Box(
                modifier = Modifier.width(24.dp).height(14.dp),
                contentAlignment = Alignment.Center,
            ) {
                Box(
                    modifier = Modifier
                        .size(width = thumbW.dp, height = thumbH.dp)
                        .clip(RoundedCornerShape(2.dp))
                        .background(if (active) CameraYellow.copy(alpha = 0.25f) else Color(0xFF2B2B31))
                        .border(1.dp, if (active) CameraYellow else Color(0x88FFFFFF), RoundedCornerShape(2.dp)),
                )
            }
            Column {
                Text(
                    text = preset.label,
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontWeight = FontWeight.Bold,
                        fontSize = 11.sp,
                    ),
                    color = if (active) CameraYellow else Color.White,
                )
                Text(
                    text = "${preset.width}×${preset.height}",
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 9.sp,
                        fontFamily = FontFamily.Monospace,
                    ),
                    color = if (active) CameraYellow.copy(alpha = 0.85f) else Color(0xFFA1A1AA),
                )
            }
            Spacer(Modifier.width(1.dp))
        }
    }
}

@Composable
private fun VideoQuickPill(
    label: String,
    highlighted: Boolean,
    enabled: Boolean,
    testTag: String,
    accentColor: Color = CameraYellow,
    onClick: () -> Unit,
) {
    val bgColor by animateColorAsState(
        targetValue = if (highlighted) accentColor.copy(alpha = 0.22f) else Color(0xFF1C1C1F),
        label = "video_pill_bg",
    )
    val borderColor = if (highlighted) accentColor.copy(alpha = 0.85f) else Color(0x2EFFFFFF)
    val textColor = if (!enabled) Color(0x66FFFFFF) else if (highlighted) accentColor else Color.White

    Surface(
        shape = RoundedCornerShape(50),
        color = bgColor,
        border = BorderStroke(1.dp, borderColor.copy(alpha = if (enabled) borderColor.alpha else 0.35f)),
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .clickable(enabled = enabled, onClick = onClick)
            .testTag(testTag),
    ) {
        Text(
            text = label,
            style = MaterialTheme.typography.labelMedium.copy(
                fontWeight = FontWeight.Bold,
                fontSize = 11.sp,
            ),
            color = textColor,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
        )
    }
}
