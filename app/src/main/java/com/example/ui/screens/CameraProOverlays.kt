package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.data.AspectRatioOption
import com.example.data.BurstExportFormat
import com.example.data.EvStepOptions
import com.example.data.ExportMode
import com.example.data.FrameCountOptions
import com.example.data.IsoPresets
import com.example.data.SensorSettings
import com.example.data.ShutterPresets
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * Shown directly underneath the top bar when tapping the HDR icon in Burst mode.
 * Controls frame count (up to 30F), EV difference, auto-export format (JPEG / DNG / Both),
 * and DNG encoding (Lossless LJ92 vs Uncompressed).
 */
@Composable
fun HdrBurstOverlay(
    settings: SensorSettings,
    onSetFrameCount: (Int) -> Unit,
    onSetEvStep: (Float) -> Unit,
    onSetBurstExportFormat: (BurstExportFormat) -> Unit,
    onSetDefaultExportMode: (ExportMode) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp),
        shape = RoundedCornerShape(20.dp),
        color = CameraSheetBg,
        border = BorderStroke(1.dp, CameraSheetBorder),
    ) {
        Column(
            modifier = Modifier.padding(top = 8.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.panel_hdr_title),
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = Color.White,
                    )
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = CameraYellow.copy(alpha = 0.18f),
                    ) {
                        Text(
                            text = "${settings.frameCount}F · ±${"%.1f".format(settings.evBracketStep)} EV",
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                            color = CameraYellow,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                        )
                    }
                }
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.testTag("close_hdr_panel"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = stringResource(R.string.cd_close_panel),
                        tint = Color.White,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            // Frame Count (up to 30 frames)
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "Frames to Stack",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFFD1D1D6),
                    )
                    Text(
                        text = "${settings.frameCount} / 30",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = CameraYellow,
                    )
                }
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(FrameCountOptions.ALL, key = { it }) { count ->
                        val selected = settings.frameCount == count
                        ProChip(
                            label = "${count}F",
                            selected = selected,
                            testTag = "hdr_frames_$count",
                            onClick = { onSetFrameCount(count) },
                        )
                    }
                }
                Slider(
                    value = settings.frameCount.toFloat(),
                    onValueChange = { onSetFrameCount(it.roundToInt().coerceIn(1, 30)) },
                    valueRange = 1f..30f,
                    colors = SliderDefaults.colors(
                        thumbColor = CameraYellow,
                        activeTrackColor = CameraYellow,
                        inactiveTrackColor = Color(0x33FFFFFF),
                    ),
                    modifier = Modifier
                        .fillMaxWidth()
                        .height(30.dp)
                        .padding(horizontal = 14.dp)
                        .testTag("hdr_frames_slider"),
                )
            }

            // EV Bracket Step
            Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = "EV Difference",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFFD1D1D6),
                    )
                    Text(
                        text = "±${"%.1f".format(settings.evBracketStep)} EV / step",
                        style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = CameraYellow,
                    )
                }
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(EvStepOptions.ALL, key = { it }) { ev ->
                        val selected = abs(settings.evBracketStep - ev) < 0.05f
                        ProChip(
                            label = "${"%.1f".format(ev)} EV",
                            selected = selected,
                            testTag = "hdr_ev_${"%.1f".format(ev).replace('.', '_')}",
                            onClick = { onSetEvStep(ev) },
                        )
                    }
                }
            }

            // Burst Auto-Export Format: JPEG / DNG / Both
            Column(
                modifier = Modifier.padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "Auto-Export Format",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFFD1D1D6),
                )
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    BurstExportFormat.entries.forEach { fmt ->
                        val selected = settings.burstExportFormat == fmt
                        Surface(
                            onClick = { onSetBurstExportFormat(fmt) },
                            shape = RoundedCornerShape(10.dp),
                            color = if (selected) CameraYellow.copy(alpha = 0.2f) else Color(0xFF1C1C1E),
                            border = BorderStroke(
                                width = if (selected) 1.5.dp else 1.dp,
                                color = if (selected) CameraYellow else Color(0x28FFFFFF),
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .minimumInteractiveComponentSize()
                                .testTag("burst_format_${fmt.name.lowercase()}"),
                        ) {
                            Box(
                                modifier = Modifier.padding(vertical = 8.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = fmt.label,
                                    style = MaterialTheme.typography.labelMedium.copy(
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                    ),
                                    color = if (selected) CameraYellow else Color.White,
                                )
                            }
                        }
                    }
                }
            }

            // DNG Compression Toggle (Lossless LJ92 vs Uncompressed)
            if (settings.burstExportFormat != BurstExportFormat.JPEG) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "DNG",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFFB0B0B6),
                    )
                    listOf(
                        ExportMode.LOSSLESS_LJ92_12BIT to "Lossless LJ92",
                        ExportMode.UNCOMPRESSED_12BIT to "Uncompressed",
                    ).forEach { (mode, label) ->
                        val selected = settings.defaultExportMode == mode
                        Surface(
                            onClick = { onSetDefaultExportMode(mode) },
                            shape = RoundedCornerShape(50),
                            color = if (selected) CameraYellow.copy(alpha = 0.18f) else Color(0xFF1C1C1E),
                            border = BorderStroke(1.dp, if (selected) CameraYellow else Color(0x28FFFFFF)),
                            modifier = Modifier
                                .weight(1f)
                                .minimumInteractiveComponentSize()
                                .testTag("dng_mode_${mode.name.lowercase()}"),
                        ) {
                            Box(
                                modifier = Modifier.padding(vertical = 6.dp),
                                contentAlignment = Alignment.Center,
                            ) {
                                Text(
                                    text = label,
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                                    ),
                                    color = if (selected) CameraYellow else Color(0xFFD1D1D6),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

/**
 * Manual & Auto Exposure (AE, ISO, Shutter Speed) + White Balance (AWB, Kelvin, Tint) drawer.
 */
@Composable
fun ExposureWbOverlay(
    settings: SensorSettings,
    liveIso: Int,
    liveExposureNs: Long,
    onUpdateExposure: (autoOn: Boolean, iso: Int, shutterNs: Long) -> Unit,
    onUpdateWhiteBalance: (autoOn: Boolean, kelvin: Int, tint: Float) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp),
        shape = RoundedCornerShape(20.dp),
        color = CameraSheetBg,
        border = BorderStroke(1.dp, CameraSheetBorder),
    ) {
        Column(
            modifier = Modifier.padding(top = 8.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.panel_exposure_title),
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = Color.White,
                )
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.testTag("close_exposure_panel"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = stringResource(R.string.cd_close_panel),
                        tint = Color.White,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            // Auto Exposure Switch
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (settings.autoExposureEnabled) "Auto Exposure (Native AE)" else "Manual Exposure",
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                        color = Color.White,
                    )
                    Text(
                        text = "ISO ${if (settings.autoExposureEnabled) liveIso else settings.manualIso} · ${
                            ShutterPresets.format(if (settings.autoExposureEnabled) liveExposureNs else settings.manualShutterNs)
                        }",
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                        color = CameraYellow,
                    )
                }
                Switch(
                    checked = settings.autoExposureEnabled,
                    onCheckedChange = { auto ->
                        onUpdateExposure(
                            auto,
                            if (!auto && settings.manualIso <= 0) liveIso.coerceIn(50, 6400) else settings.manualIso,
                            if (!auto && settings.manualShutterNs <= 0L) liveExposureNs else settings.manualShutterNs,
                        )
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.Black,
                        checkedTrackColor = CameraYellow,
                        uncheckedThumbColor = Color(0xFFB0B0B6),
                        uncheckedTrackColor = Color(0xFF2C2C2E),
                    ),
                    modifier = Modifier.testTag("ae_switch"),
                )
            }

            if (!settings.autoExposureEnabled) {
                // ISO Chips
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    item {
                        Text(
                            text = "ISO",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFF9E9EA6),
                            modifier = Modifier.padding(end = 4.dp, top = 12.dp),
                        )
                    }
                    items(IsoPresets.ALL, key = { it }) { iso ->
                        ProChip(
                            label = "$iso",
                            selected = settings.manualIso == iso,
                            testTag = "iso_chip_$iso",
                            onClick = { onUpdateExposure(false, iso, settings.manualShutterNs) },
                        )
                    }
                }
                // Shutter Chips
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    item {
                        Text(
                            text = "S",
                            style = MaterialTheme.typography.labelSmall,
                            color = Color(0xFF9E9EA6),
                            modifier = Modifier.padding(end = 8.dp, top = 12.dp),
                        )
                    }
                    items(ShutterPresets.ALL, key = { it.first }) { (ns, lbl) ->
                        val selected = abs(settings.manualShutterNs - ns) < (ns / 5).coerceAtLeast(100_000L)
                        ProChip(
                            label = lbl,
                            selected = selected,
                            testTag = "shutter_chip_${lbl.replace('/', '_')}",
                            onClick = { onUpdateExposure(false, settings.manualIso, ns) },
                        )
                    }
                }
            }

            // Auto White Balance Switch
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = if (settings.autoWhiteBalanceEnabled) "Auto White Balance (AWB)" else "Manual WB & Tint",
                        style = MaterialTheme.typography.bodySmall.copy(fontWeight = FontWeight.Medium),
                        color = Color.White,
                    )
                    Text(
                        text = if (settings.autoWhiteBalanceEnabled) {
                            "Highlight-safe neutral protection active"
                        } else {
                            "${settings.whiteBalanceKelvin}K · Tint ${if (settings.whiteBalanceTint >= 0f) "+" else ""}${settings.whiteBalanceTint.roundToInt()}"
                        },
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                        color = if (settings.autoWhiteBalanceEnabled) Color(0xFF9E9EA6) else CameraYellow,
                    )
                }
                Switch(
                    checked = settings.autoWhiteBalanceEnabled,
                    onCheckedChange = { auto ->
                        onUpdateWhiteBalance(auto, settings.whiteBalanceKelvin, settings.whiteBalanceTint)
                    },
                    colors = SwitchDefaults.colors(
                        checkedThumbColor = Color.Black,
                        checkedTrackColor = CameraYellow,
                        uncheckedThumbColor = Color(0xFFB0B0B6),
                        uncheckedTrackColor = Color(0xFF2C2C2E),
                    ),
                    modifier = Modifier.testTag("awb_switch"),
                )
            }

            if (!settings.autoWhiteBalanceEnabled) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "WB ${settings.whiteBalanceKelvin}K",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFFD1D1D6),
                        modifier = Modifier.width(68.dp),
                    )
                    Slider(
                        value = settings.whiteBalanceKelvin.toFloat(),
                        onValueChange = {
                            onUpdateWhiteBalance(false, (it / 50f).roundToInt() * 50, settings.whiteBalanceTint)
                        },
                        valueRange = 2500f..9000f,
                        colors = SliderDefaults.colors(
                            thumbColor = CameraYellow,
                            activeTrackColor = CameraYellow,
                            inactiveTrackColor = Color(0x33FFFFFF),
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .height(30.dp)
                            .testTag("wb_kelvin_slider"),
                    )
                }
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    val tInt = settings.whiteBalanceTint.roundToInt()
                    Text(
                        text = "Tint ${if (tInt >= 0) "+$tInt" else "$tInt"}",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFFD1D1D6),
                        modifier = Modifier.width(68.dp),
                    )
                    Slider(
                        value = settings.whiteBalanceTint,
                        onValueChange = {
                            onUpdateWhiteBalance(false, settings.whiteBalanceKelvin, it)
                        },
                        valueRange = -50f..50f,
                        colors = SliderDefaults.colors(
                            thumbColor = Color(0xFF4ADE80),
                            activeTrackColor = Color(0xFFE879F9),
                            inactiveTrackColor = Color(0xFF22C55E).copy(alpha = 0.55f),
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .height(30.dp)
                            .testTag("wb_tint_slider"),
                    )
                }
            }
        }
    }
}

/**
 * Translucent framing mask reflecting the exact even-aligned sensor crop aspect ratio.
 */
@Composable
fun AspectRatioCropMask(
    aspectRatio: AspectRatioOption,
    modifier: Modifier = Modifier,
) {
    androidx.compose.foundation.Canvas(modifier = modifier.fillMaxSize()) {
        // Vertical portrait viewfinder framing (sensor rotates 90 deg)
        val viewW = size.width
        val viewH = size.height
        val targetPortraitAspect = aspectRatio.ratioH / aspectRatio.ratioW
        val viewAspect = viewW / viewH.coerceAtLeast(1f)
        val maskColor = Color(0x99000000)

        if (targetPortraitAspect > viewAspect) {
            // Letterbox top & bottom
            val frameH = viewW / targetPortraitAspect
            val bar = ((viewH - frameH) / 2f).coerceAtLeast(0f)
            if (bar > 1f) {
                drawRect(maskColor, size = androidx.compose.ui.geometry.Size(viewW, bar))
                drawRect(
                    maskColor,
                    topLeft = androidx.compose.ui.geometry.Offset(0f, viewH - bar),
                    size = androidx.compose.ui.geometry.Size(viewW, bar),
                )
            }
        } else {
            // Pillarbox left & right
            val frameW = viewH * targetPortraitAspect
            val bar = ((viewW - frameW) / 2f).coerceAtLeast(0f)
            if (bar > 1f) {
                drawRect(maskColor, size = androidx.compose.ui.geometry.Size(bar, viewH))
                drawRect(
                    maskColor,
                    topLeft = androidx.compose.ui.geometry.Offset(viewW - bar, 0f),
                    size = androidx.compose.ui.geometry.Size(bar, viewH),
                )
            }
        }
    }
}

/**
 * Expandable 0.1x-step zoom bar from 1.0x to 2.0x (`1.0x, 1.1x, ..., 1.9x, 2.0x`).
 */
@Composable
fun ZoomStepStrip(
    currentZoom: Float,
    onSelectZoom: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val stops = (10..20).map { it / 10f }
    Surface(
        shape = RoundedCornerShape(50),
        color = Color(0xCC0D0D10),
        border = BorderStroke(1.dp, Color(0x28FFFFFF)),
        modifier = modifier,
    ) {
        LazyRow(
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 2.dp),
            horizontalArrangement = Arrangement.spacedBy(2.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            items(stops, key = { (it * 10f).roundToInt() }) { z ->
                val selected = abs(currentZoom - z) < 0.05f
                val label = if (z == 1.0f || z == 2.0f) "${z.toInt()}x" else "${"%.1f".format(z)}x"
                Box(
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(CircleShape)
                        .background(if (selected) CameraYellow.copy(alpha = 0.22f) else Color.Transparent)
                        .clickable { onSelectZoom(z) }
                        .padding(horizontal = 8.dp, vertical = 6.dp)
                        .testTag("zoom_stop_${(z * 10f).roundToInt()}"),
                    contentAlignment = Alignment.Center,
                ) {
                    Text(
                        text = label,
                        style = MaterialTheme.typography.labelSmall.copy(
                            fontSize = 11.sp,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                        ),
                        color = if (selected) CameraYellow else Color.White,
                    )
                }
            }
        }
    }
}

@Composable
private fun ProChip(
    label: String,
    selected: Boolean,
    testTag: String,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(50),
        color = if (selected) CameraYellow.copy(alpha = 0.2f) else Color(0xFF1C1C1E),
        border = BorderStroke(1.dp, if (selected) CameraYellow else Color(0x28FFFFFF)),
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .testTag(testTag),
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                ),
                color = if (selected) CameraYellow else Color(0xFFD1D1D6),
            )
        }
    }
}
