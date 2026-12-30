package com.example.ui.screens

import android.os.SystemClock
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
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
import androidx.compose.foundation.layout.heightIn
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
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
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
import kotlinx.coroutines.delay
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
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
    onPreviewExposure: ((autoOn: Boolean, iso: Int, shutterNs: Long) -> Unit)? = null,
    onPreviewWhiteBalance: ((autoOn: Boolean, kelvin: Int, tint: Float) -> Unit)? = null,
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
                            if (!auto && settings.manualIso <= 0) liveIso.coerceIn(50, 3200) else settings.manualIso.coerceIn(50, 3200),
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
                // ISO logarithmic slider + quick preset chips
                ProControlSliderRow(
                    title = "ISO",
                    valueFraction = isoToSlider(settings.manualIso),
                    formatValue = { "${sliderToIso(it)}" },
                    trackColors = ISO_TRACK_COLORS,
                    thumbColorFor = { CameraYellow },
                    neutralFraction = null,
                    testTag = "overlay_iso_slider",
                    onPreview = { frac ->
                        onPreviewExposure?.invoke(false, sliderToIso(frac), settings.manualShutterNs)
                    },
                    onChange = { frac, _ ->
                        onUpdateExposure(false, sliderToIso(frac), settings.manualShutterNs)
                    },
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    items(IsoPresets.ALL, key = { it }) { iso ->
                        ProChip(
                            label = "$iso",
                            selected = settings.manualIso == iso,
                            testTag = "iso_chip_$iso",
                            onClick = { onUpdateExposure(false, iso, settings.manualShutterNs) },
                        )
                    }
                }
                // Shutter logarithmic slider + quick preset chips
                ProControlSliderRow(
                    title = "S",
                    valueFraction = shutterToSlider(settings.manualShutterNs),
                    formatValue = { ShutterPresets.format(sliderToShutterNs(it)) },
                    trackColors = SHUTTER_TRACK_COLORS,
                    thumbColorFor = { CameraYellow },
                    neutralFraction = null,
                    testTag = "overlay_shutter_slider",
                    onPreview = { frac ->
                        onPreviewExposure?.invoke(false, settings.manualIso.coerceIn(50, 3200), sliderToShutterNs(frac))
                    },
                    onChange = { frac, _ ->
                        onUpdateExposure(false, settings.manualIso.coerceIn(50, 3200), sliderToShutterNs(frac))
                    },
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 14.dp),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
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
                ProControlSliderRow(
                    title = "WB",
                    valueFraction = kelvinToSlider(settings.whiteBalanceKelvin),
                    formatValue = { "${sliderToKelvin(it)}K" },
                    trackColors = WB_TRACK_COLORS,
                    thumbColorFor = { wbThumbColor(it) },
                    neutralFraction = WB_DAYLIGHT_FRACTION,
                    testTag = "wb_kelvin_slider",
                    onPreview = { frac ->
                        onPreviewWhiteBalance?.invoke(false, sliderToKelvin(frac), settings.whiteBalanceTint.roundToInt().toFloat())
                    },
                    onChange = { frac, _ ->
                        onUpdateWhiteBalance(false, sliderToKelvin(frac), settings.whiteBalanceTint.roundToInt().toFloat())
                    },
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
                ProControlSliderRow(
                    title = "Tint",
                    valueFraction = tintToSlider(settings.whiteBalanceTint),
                    formatValue = { formatTint(sliderToTint(it)) },
                    trackColors = TINT_TRACK_COLORS,
                    thumbColorFor = { tintThumbColor(it) },
                    neutralFraction = 0.5f,
                    testTag = "wb_tint_slider",
                    onPreview = { frac ->
                        onPreviewWhiteBalance?.invoke(false, settings.whiteBalanceKelvin, sliderToTint(frac).toFloat())
                    },
                    onChange = { frac, _ ->
                        onUpdateWhiteBalance(false, settings.whiteBalanceKelvin, sliderToTint(frac).toFloat())
                    },
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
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

private enum class QuickProParam { NONE, ISO, SHUTTER, WB, TINT }

/**
 * Compact 4-option Pro Bar (ISO, Shutter Speed, WB, Tint) shown directly on the main
 * viewfinder screen across Photo, Burst, and Portrait modes.
 *  - ISO & Shutter use logarithmic sliders for even per-stop travel.
 *  - WB (cool blue <-> warm amber) & Tint (green <-> magenta) use neutral-marked gradient sliders.
 */
@Composable
fun MainProExposureBar(
    settings: SensorSettings,
    liveIso: Int,
    liveExposureNs: Long,
    onUpdateExposure: (autoOn: Boolean, iso: Int, shutterNs: Long) -> Unit,
    onUpdateWhiteBalance: (autoOn: Boolean, kelvin: Int, tint: Float) -> Unit,
    modifier: Modifier = Modifier,
    onPreviewExposure: ((autoOn: Boolean, iso: Int, shutterNs: Long) -> Unit)? = null,
    onPreviewWhiteBalance: ((autoOn: Boolean, kelvin: Int, tint: Float) -> Unit)? = null,
) {
    var activeParam by remember { mutableStateOf(QuickProParam.NONE) }
    val shownIso = if (settings.autoExposureEnabled) liveIso else settings.manualIso
    val shownShutter = if (settings.autoExposureEnabled) liveExposureNs else settings.manualShutterNs
    val tintInt = settings.whiteBalanceTint.roundToInt()

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(Color.Black)
            .padding(horizontal = 10.dp, vertical = 2.dp),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        if (activeParam != QuickProParam.NONE) {
            Surface(
                shape = RoundedCornerShape(14.dp),
                color = Color(0xF0141418),
                border = BorderStroke(1.dp, Color(0x28FFFFFF)),
                modifier = Modifier.fillMaxWidth(),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 10.dp, vertical = 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    androidx.compose.runtime.key(activeParam) {
                        when (activeParam) {
                        QuickProParam.ISO -> {
                            ProControlSliderRow(
                                title = "ISO",
                                valueFraction = isoToSlider(shownIso),
                                formatValue = { "${sliderToIso(it)}" },
                                trackColors = ISO_TRACK_COLORS,
                                thumbColorFor = { CameraYellow },
                                neutralFraction = null,
                                valueHighlight = !settings.autoExposureEnabled,
                                testTag = "quick_iso_slider",
                                onPreview = { frac ->
                                    val keepShutter = if (settings.autoExposureEnabled) liveExposureNs else settings.manualShutterNs
                                    onPreviewExposure?.invoke(false, sliderToIso(frac), keepShutter)
                                },
                                onChange = { frac, _ ->
                                    val keepShutter = if (settings.autoExposureEnabled) liveExposureNs else settings.manualShutterNs
                                    onUpdateExposure(false, sliderToIso(frac), keepShutter)
                                },
                                modifier = Modifier.weight(1f),
                            )
                            ProAutoChip(
                                active = settings.autoExposureEnabled,
                                testTag = "quick_iso_auto",
                                onClick = {
                                    onUpdateExposure(!settings.autoExposureEnabled, shownIso.coerceIn(50, 3200), shownShutter)
                                },
                            )
                        }
                        QuickProParam.SHUTTER -> {
                            ProControlSliderRow(
                                title = "S",
                                valueFraction = shutterToSlider(shownShutter),
                                formatValue = { ShutterPresets.formatCompact(sliderToShutterNs(it)) },
                                trackColors = SHUTTER_TRACK_COLORS,
                                thumbColorFor = { CameraYellow },
                                neutralFraction = null,
                                valueHighlight = !settings.autoExposureEnabled,
                                testTag = "quick_shutter_slider",
                                onPreview = { frac ->
                                    val keepIso = if (settings.autoExposureEnabled) liveIso else settings.manualIso
                                    onPreviewExposure?.invoke(false, keepIso.coerceIn(50, 3200), sliderToShutterNs(frac))
                                },
                                onChange = { frac, _ ->
                                    val keepIso = if (settings.autoExposureEnabled) liveIso else settings.manualIso
                                    onUpdateExposure(false, keepIso.coerceIn(50, 3200), sliderToShutterNs(frac))
                                },
                                modifier = Modifier.weight(1f),
                            )
                            ProAutoChip(
                                active = settings.autoExposureEnabled,
                                testTag = "quick_shutter_auto",
                                onClick = {
                                    onUpdateExposure(!settings.autoExposureEnabled, shownIso.coerceIn(50, 3200), shownShutter)
                                },
                            )
                        }
                        QuickProParam.WB -> {
                            ProControlSliderRow(
                                title = "WB",
                                valueFraction = kelvinToSlider(settings.whiteBalanceKelvin),
                                formatValue = { "${sliderToKelvin(it)}K" },
                                trackColors = WB_TRACK_COLORS,
                                thumbColorFor = { wbThumbColor(it) },
                                neutralFraction = WB_DAYLIGHT_FRACTION,
                                valueHighlight = !settings.autoWhiteBalanceEnabled,
                                testTag = "quick_wb_slider",
                                onPreview = { frac ->
                                    onPreviewWhiteBalance?.invoke(
                                        false,
                                        sliderToKelvin(frac),
                                        settings.whiteBalanceTint.roundToInt().toFloat(),
                                    )
                                },
                                onChange = { frac, _ ->
                                    onUpdateWhiteBalance(
                                        false,
                                        sliderToKelvin(frac),
                                        settings.whiteBalanceTint.roundToInt().toFloat(),
                                    )
                                },
                                modifier = Modifier.weight(1f),
                            )
                            ProAutoChip(
                                active = settings.autoWhiteBalanceEnabled,
                                testTag = "quick_wb_auto",
                                onClick = {
                                    onUpdateWhiteBalance(!settings.autoWhiteBalanceEnabled, settings.whiteBalanceKelvin, settings.whiteBalanceTint.roundToInt().toFloat())
                                },
                            )
                        }
                        QuickProParam.TINT -> {
                            ProControlSliderRow(
                                title = "TINT",
                                valueFraction = tintToSlider(settings.whiteBalanceTint),
                                formatValue = { formatTint(sliderToTint(it)) },
                                trackColors = TINT_TRACK_COLORS,
                                thumbColorFor = { tintThumbColor(it) },
                                neutralFraction = 0.5f,
                                valueHighlight = !settings.autoWhiteBalanceEnabled,
                                testTag = "quick_tint_slider",
                                onPreview = { frac ->
                                    onPreviewWhiteBalance?.invoke(
                                        false,
                                        settings.whiteBalanceKelvin,
                                        sliderToTint(frac).toFloat(),
                                    )
                                },
                                onChange = { frac, _ ->
                                    onUpdateWhiteBalance(
                                        false,
                                        settings.whiteBalanceKelvin,
                                        sliderToTint(frac).toFloat(),
                                    )
                                },
                                modifier = Modifier.weight(1f),
                            )
                            ProAutoChip(
                                active = settings.autoWhiteBalanceEnabled,
                                testTag = "quick_tint_auto",
                                onClick = {
                                    onUpdateWhiteBalance(!settings.autoWhiteBalanceEnabled, settings.whiteBalanceKelvin, settings.whiteBalanceTint.roundToInt().toFloat())
                                },
                            )
                        }
                        QuickProParam.NONE -> Unit
                        }
                    }
                }
            }
        }

        // Always-visible 4-option row: ISO | Shutter | WB | Tint
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            QuickProCell(
                title = "ISO",
                value = if (settings.autoExposureEnabled) "${shownIso}A" else "$shownIso",
                active = activeParam == QuickProParam.ISO,
                isManual = !settings.autoExposureEnabled,
                testTag = "quick_bar_iso",
                modifier = Modifier.weight(1f),
                onClick = { activeParam = if (activeParam == QuickProParam.ISO) QuickProParam.NONE else QuickProParam.ISO },
            )
            QuickProCell(
                title = "S",
                value = if (settings.autoExposureEnabled) "${ShutterPresets.formatCompact(shownShutter)}A" else ShutterPresets.formatCompact(shownShutter),
                active = activeParam == QuickProParam.SHUTTER,
                isManual = !settings.autoExposureEnabled,
                testTag = "quick_bar_shutter",
                modifier = Modifier.weight(1f),
                onClick = { activeParam = if (activeParam == QuickProParam.SHUTTER) QuickProParam.NONE else QuickProParam.SHUTTER },
            )
            QuickProCell(
                title = "WB",
                value = if (settings.autoWhiteBalanceEnabled) "Auto" else "${settings.whiteBalanceKelvin}K",
                active = activeParam == QuickProParam.WB,
                isManual = !settings.autoWhiteBalanceEnabled,
                testTag = "quick_bar_wb",
                modifier = Modifier.weight(1f),
                onClick = { activeParam = if (activeParam == QuickProParam.WB) QuickProParam.NONE else QuickProParam.WB },
            )
            QuickProCell(
                title = "TINT",
                value = if (settings.autoWhiteBalanceEnabled) "Auto" else if (tintInt > 0) "+$tintInt" else "$tintInt",
                active = activeParam == QuickProParam.TINT,
                isManual = !settings.autoWhiteBalanceEnabled && tintInt != 0,
                testTag = "quick_bar_tint",
                modifier = Modifier.weight(1f),
                onClick = { activeParam = if (activeParam == QuickProParam.TINT) QuickProParam.NONE else QuickProParam.TINT },
            )
        }
    }
}

@Composable
private fun QuickProCell(
    title: String,
    value: String,
    active: Boolean,
    isManual: Boolean,
    testTag: String,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = when {
            active -> CameraYellow.copy(alpha = 0.20f)
            isManual -> Color(0xFF1E1C12)
            else -> Color(0xFF151518)
        },
        border = BorderStroke(
            width = 1.dp,
            color = when {
                active -> CameraYellow
                isManual -> CameraYellow.copy(alpha = 0.45f)
                else -> Color(0x22FFFFFF)
            },
        ),
        modifier = modifier
            .minimumInteractiveComponentSize()
            .testTag(testTag),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 4.dp, vertical = 5.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp, fontWeight = FontWeight.Medium),
                color = if (active || isManual) CameraYellow.copy(alpha = 0.9f) else Color(0xFF9E9EA6),
                maxLines = 1,
            )
            Text(
                text = value,
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp, fontWeight = FontWeight.Bold),
                color = if (active || isManual) CameraYellow else Color.White,
                maxLines = 1,
            )
        }
    }
}

private const val ISO_SLIDER_MIN = 50.0
private const val ISO_SLIDER_MAX = 3200.0
private val ISO_LOG_SPAN = ln(ISO_SLIDER_MAX / ISO_SLIDER_MIN)

private const val SHUTTER_SLIDER_MIN_NS = 250_000.0     // 1/4000s
private const val SHUTTER_SLIDER_MAX_NS = 1_000_000_000.0 // 1s
private val SHUTTER_LOG_SPAN = ln(SHUTTER_SLIDER_MAX_NS / SHUTTER_SLIDER_MIN_NS)

private const val WB_MIN_K = 2500f
private const val WB_MAX_K = 9000f
private const val WB_DAYLIGHT_FRACTION = (5500f - WB_MIN_K) / (WB_MAX_K - WB_MIN_K)
private const val TINT_MIN = -50f
private const val TINT_MAX = 50f

private const val SLIDER_COMMIT_THROTTLE_MS = 65L

private val ISO_TRACK_COLORS = listOf(Color(0xFF3A3A40), Color(0xFF6E6850), CameraYellow.copy(alpha = 0.85f))
private val SHUTTER_TRACK_COLORS = listOf(Color(0xFF3A3A40), Color(0xFF6E6850), CameraYellow.copy(alpha = 0.85f))
// Left (2500K cool compensation -> blue) -> 5500K daylight (neutral white) -> Right (9000K warm -> amber)
private val WB_TRACK_COLORS = listOf(
    Color(0xFF5B9DF9),
    Color(0xFFB8D6FC),
    Color(0xFFFFFFFF),
    Color(0xFFFDE293),
    Color(0xFFF59E0B),
)
// Left (-50 green) -> 0 (neutral white) -> Right (+50 magenta)
private val TINT_TRACK_COLORS = listOf(
    Color(0xFF22C55E),
    Color(0xFFF4F4F5),
    Color(0xFFE879F9),
)

private fun isoToSlider(iso: Int): Float {
    val safe = iso.toDouble().coerceIn(ISO_SLIDER_MIN, ISO_SLIDER_MAX)
    return (ln(safe / ISO_SLIDER_MIN) / ISO_LOG_SPAN).toFloat().coerceIn(0f, 1f)
}

private fun sliderToIso(fraction: Float): Int {
    val raw = ISO_SLIDER_MIN * exp(fraction.coerceIn(0f, 1f).toDouble() * ISO_LOG_SPAN)
    return when {
        raw < 200.0 -> ((raw / 25.0).roundToInt() * 25).coerceIn(50, 200)
        raw < 1600.0 -> ((raw / 50.0).roundToInt() * 50).coerceIn(200, 1600)
        else -> ((raw / 100.0).roundToInt() * 100).coerceIn(1600, 3200)
    }
}

private fun shutterToSlider(ns: Long): Float {
    val safe = ns.toDouble().coerceIn(SHUTTER_SLIDER_MIN_NS, SHUTTER_SLIDER_MAX_NS)
    return (ln(safe / SHUTTER_SLIDER_MIN_NS) / SHUTTER_LOG_SPAN).toFloat().coerceIn(0f, 1f)
}

private fun sliderToShutterNs(fraction: Float): Long {
    val rawNs = SHUTTER_SLIDER_MIN_NS * exp(fraction.coerceIn(0f, 1f).toDouble() * SHUTTER_LOG_SPAN)
    if (rawNs >= 450_000_000.0) {
        val tenths = (rawNs / 100_000_000.0).roundToInt().coerceIn(5, 10)
        return tenths * 100_000_000L
    }
    val denom = 1_000_000_000.0 / rawNs
    val snappedDenom = when {
        denom >= 1000.0 -> ((denom / 250.0).roundToInt() * 250)
        denom >= 400.0 -> ((denom / 50.0).roundToInt() * 50)
        denom >= 100.0 -> ((denom / 10.0).roundToInt() * 10)
        denom >= 30.0 -> ((denom / 5.0).roundToInt() * 5)
        else -> denom.roundToInt()
    }.coerceIn(3, 4000)
    return (1_000_000_000L / snappedDenom.toLong()).coerceIn(250_000L, 1_000_000_000L)
}

private fun kelvinToSlider(kelvin: Int): Float =
    ((kelvin.toFloat() - WB_MIN_K) / (WB_MAX_K - WB_MIN_K)).coerceIn(0f, 1f)

private fun sliderToKelvin(fraction: Float): Int {
    val raw = WB_MIN_K + fraction.coerceIn(0f, 1f) * (WB_MAX_K - WB_MIN_K)
    return ((raw / 50f).roundToInt() * 50).coerceIn(WB_MIN_K.toInt(), WB_MAX_K.toInt())
}

private fun tintToSlider(tint: Float): Float =
    ((tint - TINT_MIN) / (TINT_MAX - TINT_MIN)).coerceIn(0f, 1f)

private fun sliderToTint(fraction: Float): Int =
    (TINT_MIN + fraction.coerceIn(0f, 1f) * (TINT_MAX - TINT_MIN)).roundToInt().coerceIn(-50, 50)

private fun formatTint(tint: Int): String = if (tint > 0) "+$tint" else "$tint"

private fun wbThumbColor(fraction: Float): Color {
    val f = fraction.coerceIn(0f, 1f)
    return if (f <= WB_DAYLIGHT_FRACTION) {
        val t = (f / WB_DAYLIGHT_FRACTION).coerceIn(0f, 1f)
        lerp(Color(0xFF60A5FA), Color.White, t)
    } else {
        val t = ((f - WB_DAYLIGHT_FRACTION) / (1f - WB_DAYLIGHT_FRACTION)).coerceIn(0f, 1f)
        lerp(Color.White, Color(0xFFF59E0B), t)
    }
}

private fun tintThumbColor(fraction: Float): Color {
    val f = fraction.coerceIn(0f, 1f)
    return if (f <= 0.5f) {
        lerp(Color(0xFF22C55E), Color.White, f * 2f)
    } else {
        lerp(Color.White, Color(0xFFE879F9), (f - 0.5f) * 2f)
    }
}

/**
 * Responsive pro-camera slider row with:
 *  - Local drag state + post-release hold so the thumb never fights async DataStore updates
 *  - Throttled live updates (~65ms) + guaranteed exact commit on drag release
 *  - Crisp gradient track with optional neutral tick mark
 *  - Full Material 3 48.dp touch target height
 */
@Composable
private fun ProControlSliderRow(
    title: String,
    valueFraction: Float,
    formatValue: (Float) -> String,
    trackColors: List<Color>,
    thumbColorFor: (Float) -> Color,
    neutralFraction: Float?,
    testTag: String,
    onChange: (fraction: Float, isFinal: Boolean) -> Unit,
    modifier: Modifier = Modifier,
    valueHighlight: Boolean = true,
    onPreview: ((fraction: Float) -> Unit)? = null,
) {
    var isDragging by remember { mutableStateOf(false) }
    var dragValue by remember { mutableFloatStateOf(valueFraction.coerceIn(0f, 1f)) }
    var pendingValue by remember { mutableStateOf<Float?>(null) }
    var lastEmitMs by remember { mutableLongStateOf(0L) }

    LaunchedEffect(valueFraction, pendingValue) {
        val p = pendingValue ?: return@LaunchedEffect
        if (formatValue(valueFraction) == formatValue(p) || abs(valueFraction - p) < 0.008f) {
            pendingValue = null
        } else {
            delay(350L)
            pendingValue = null
        }
    }

    val shownFraction = when {
        isDragging -> dragValue
        pendingValue != null -> pendingValue!!
        else -> valueFraction
    }.coerceIn(0f, 1f)

    val thumbColor = thumbColorFor(shownFraction)

    Row(
        modifier = modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(
            text = title,
            style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp, fontWeight = FontWeight.Medium),
            color = Color(0xFF9E9EA6),
            maxLines = 1,
            modifier = Modifier.width(34.dp),
        )
        Box(
            modifier = Modifier
                .weight(1f)
                .heightIn(min = 48.dp),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 10.dp)
                    .heightIn(min = 14.dp),
            ) {
                val trackHeight = 6.dp.toPx()
                val trackTop = (size.height - trackHeight) / 2f
                val corner = CornerRadius(trackHeight / 2f, trackHeight / 2f)
                drawRoundRect(
                    brush = Brush.horizontalGradient(colors = trackColors),
                    topLeft = Offset(0f, trackTop),
                    size = Size(size.width, trackHeight),
                    cornerRadius = corner,
                )
                drawRoundRect(
                    color = Color(0x33FFFFFF),
                    topLeft = Offset(0f, trackTop),
                    size = Size(size.width, trackHeight),
                    cornerRadius = corner,
                    style = androidx.compose.ui.graphics.drawscope.Stroke(width = 0.75.dp.toPx()),
                )
                if (neutralFraction != null) {
                    val x = size.width * neutralFraction.coerceIn(0f, 1f)
                    val tickH = 12.dp.toPx()
                    drawLine(
                        color = Color(0xDDFFFFFF),
                        start = Offset(x, (size.height - tickH) / 2f),
                        end = Offset(x, (size.height + tickH) / 2f),
                        strokeWidth = 1.5.dp.toPx(),
                    )
                }
            }
            Slider(
                value = shownFraction,
                onValueChange = { raw ->
                    val clamped = raw.coerceIn(0f, 1f)
                    isDragging = true
                    dragValue = clamped
                    onPreview?.invoke(clamped)
                    val now = SystemClock.uptimeMillis()
                    if (now - lastEmitMs >= SLIDER_COMMIT_THROTTLE_MS) {
                        lastEmitMs = now
                        onChange(clamped, false)
                    }
                },
                onValueChangeFinished = {
                    val finalVal = dragValue
                    isDragging = false
                    pendingValue = finalVal
                    lastEmitMs = SystemClock.uptimeMillis()
                    onPreview?.invoke(finalVal)
                    onChange(finalVal, true)
                },
                valueRange = 0f..1f,
                colors = SliderDefaults.colors(
                    thumbColor = thumbColor,
                    activeTrackColor = Color.Transparent,
                    inactiveTrackColor = Color.Transparent,
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .minimumInteractiveComponentSize()
                    .testTag(testTag),
            )
        }
        Text(
            text = formatValue(shownFraction),
            style = MaterialTheme.typography.labelMedium.copy(
                fontSize = 12.sp,
                fontWeight = FontWeight.Bold,
            ),
            color = if (valueHighlight) CameraYellow else Color.White,
            maxLines = 1,
            textAlign = TextAlign.End,
            modifier = Modifier.width(50.dp),
        )
    }
}

@Composable
private fun ProAutoChip(
    active: Boolean,
    testTag: String,
    onClick: () -> Unit,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(8.dp),
        color = if (active) CameraYellow else Color(0xFF26262B),
        modifier = Modifier
            .minimumInteractiveComponentSize()
            .testTag(testTag),
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 9.dp, vertical = 7.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = "AUTO",
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold),
                color = if (active) Color.Black else Color(0xFFD1D1D6),
            )
        }
    }
}
