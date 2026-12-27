package com.example.ui.screens

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.hardware.display.DisplayManager
import android.view.Display
import android.view.Surface
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.BookmarkAdd
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.Lock
import androidx.compose.material.icons.outlined.LockOpen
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
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.camera.LiveHistogramData
import com.example.data.BurstExportFormat
import com.example.data.CameraPreset
import com.example.data.ExportMode
import com.example.data.GridOverlayMode
import com.example.data.SensorSettings
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt

/**
 * Compact corner RGB + Luminance live histogram with highlight clip warning badge.
 */
@Composable
fun LiveHistogramWidget(
    data: LiveHistogramData?,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .width(126.dp)
            .height(54.dp),
        shape = RoundedCornerShape(10.dp),
        color = Color(0x9908080A),
        border = BorderStroke(1.dp, Color(0x28FFFFFF)),
    ) {
        Box(modifier = Modifier.fillMaxSize().padding(horizontal = 6.dp, vertical = 5.dp)) {
            if (data != null && data.luma.isNotEmpty()) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val w = size.width
                    val h = size.height
                    val n = data.luma.size
                    val dx = w / (n - 1).coerceAtLeast(1)

                    fun drawChannel(arr: FloatArray, color: Color, fillAlpha: Float) {
                        val path = Path().apply {
                            moveTo(0f, h)
                            for (i in 0 until n) {
                                lineTo(i * dx, h - arr[i].coerceIn(0f, 1f) * h)
                            }
                            lineTo(w, h)
                            close()
                        }
                        drawPath(path, color.copy(alpha = fillAlpha))
                    }

                    drawChannel(data.r, Color(0xFFEF4444), 0.28f)
                    drawChannel(data.g, Color(0xFF22C55E), 0.26f)
                    drawChannel(data.b, Color(0xFF3B82F6), 0.28f)
                    drawChannel(data.luma, Color.White, 0.34f)
                }
                if (data.highlightClipPercent >= 1.5f) {
                    Text(
                        text = "${"%.0f".format(data.highlightClipPercent)}%",
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 8.sp, fontWeight = FontWeight.Bold),
                        color = Color(0xFFFF453A),
                        modifier = Modifier.align(Alignment.TopEnd),
                    )
                }
            } else {
                Text(
                    text = "HIST",
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                    color = Color(0x88FFFFFF),
                    modifier = Modifier.align(Alignment.Center),
                )
            }
        }
    }
}

/**
 * Crisp Rule-of-Thirds (3x3) or Golden Ratio (0.382 / 0.618) framing grid overlay.
 */
@Composable
fun CompositionGridOverlay(
    mode: GridOverlayMode,
    modifier: Modifier = Modifier,
) {
    if (mode == GridOverlayMode.NONE) return
    Canvas(modifier = modifier.fillMaxSize()) {
        val w = size.width
        val h = size.height
        val lineColor = Color(0x4DFFFFFF)
        val stroke = 1.dp.toPx()
        val f1 = if (mode == GridOverlayMode.GOLDEN) 0.382f else (1f / 3f)
        val f2 = 1f - f1

        drawLine(lineColor, Offset(w * f1, 0f), Offset(w * f1, h), stroke)
        drawLine(lineColor, Offset(w * f2, 0f), Offset(w * f2, h), stroke)
        drawLine(lineColor, Offset(0f, h * f1), Offset(w, h * f1), stroke)
        drawLine(lineColor, Offset(0f, h * f2), Offset(w, h * f2), stroke)
    }
}

/**
 * Hardware accelerometer horizon level using DisplayManager for rotation-safe axis remapping.
 * Snaps bright yellow when level within ±1.2°.
 */
@Composable
fun HorizonLevelOverlay(
    enabled: Boolean,
    modifier: Modifier = Modifier,
) {
    if (!enabled) return
    val context = LocalContext.current
    var rollDegrees by remember { mutableFloatStateOf(0f) }

    DisposableEffect(context) {
        val sm = context.getSystemService(Context.SENSOR_SERVICE) as? SensorManager
            ?: return@DisposableEffect onDispose { }
        val dm = context.getSystemService(DisplayManager::class.java)
        val accel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        val listener = object : SensorEventListener {
            override fun onSensorChanged(event: SensorEvent) {
                val rawX = event.values[0]
                val rawY = event.values[1]
                val rotation = dm?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
                val (gx, gy) = when (rotation) {
                    Surface.ROTATION_90 -> -rawY to rawX
                    Surface.ROTATION_180 -> -rawX to -rawY
                    Surface.ROTATION_270 -> rawY to -rawX
                    else -> rawX to rawY
                }
                val angle = Math.toDegrees(atan2(gx.toDouble(), gy.toDouble())).toFloat()
                val clamped = angle.coerceIn(-45f, 45f)
                rollDegrees = rollDegrees * 0.78f + clamped * 0.22f
            }

            override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit
        }
        if (accel != null) {
            sm.registerListener(listener, accel, SensorManager.SENSOR_DELAY_UI)
        }
        onDispose { sm.unregisterListener(listener) }
    }

    val isLevel = abs(rollDegrees) < 1.2f
    val color = if (isLevel) CameraYellow else Color(0xCCFFFFFF)

    Canvas(modifier = modifier.fillMaxSize()) {
        val cx = size.width / 2f
        val cy = size.height / 2f
        val span = size.width * 0.36f
        val gap = 24.dp.toPx()
        val stroke = if (isLevel) 2.2.dp.toPx() else 1.5.dp.toPx()

        // Fixed outer reference ticks
        drawLine(Color(0x55FFFFFF), Offset(cx - span * 0.6f, cy), Offset(cx - span * 0.42f, cy), 1.2.dp.toPx())
        drawLine(Color(0x55FFFFFF), Offset(cx + span * 0.42f, cy), Offset(cx + span * 0.6f, cy), 1.2.dp.toPx())

        rotate(degrees = -rollDegrees, pivot = Offset(cx, cy)) {
            drawLine(color, Offset(cx - span * 0.4f, cy), Offset(cx - gap, cy), stroke, StrokeCap.Round)
            drawLine(color, Offset(cx + gap, cy), Offset(cx + span * 0.4f, cy), stroke, StrokeCap.Round)
            drawCircle(color, radius = 3.dp.toPx(), center = Offset(cx, cy), style = Stroke(1.5.dp.toPx()))
        }
    }
}

/**
 * Tap-to-focus reticle with AF/AE lock toggle button and compact vertical EV bias indicator.
 */
@Composable
fun FocusReticleOverlay(
    tapOffsetPx: Offset,
    evBias: Float,
    afAeLocked: Boolean,
    onToggleLock: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val sizeDp = 74.dp
    Box(modifier = modifier.fillMaxSize()) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            modifier = Modifier.offset {
                IntOffset(
                    x = (tapOffsetPx.x - 105f).roundToInt(),
                    y = (tapOffsetPx.y - 105f).roundToInt(),
                )
            },
        ) {
            Box(
                modifier = Modifier
                    .size(sizeDp)
                    .border(
                        width = if (afAeLocked) 2.dp else 1.5.dp,
                        color = if (afAeLocked) CameraYellow else Color.White,
                        shape = RoundedCornerShape(10.dp),
                    ),
                contentAlignment = Alignment.TopCenter,
            ) {
                Surface(
                    onClick = onToggleLock,
                    shape = RoundedCornerShape(50),
                    color = if (afAeLocked) CameraYellow else Color(0xAA000000),
                    modifier = Modifier
                        .offset(y = (-14).dp)
                        .minimumInteractiveComponentSize()
                        .testTag("af_ae_lock_toggle"),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(2.dp),
                    ) {
                        Icon(
                            imageVector = if (afAeLocked) Icons.Outlined.Lock else Icons.Outlined.LockOpen,
                            contentDescription = "Toggle AF/AE lock",
                            tint = if (afAeLocked) Color.Black else Color.White,
                            modifier = Modifier.size(11.dp),
                        )
                        Text(
                            text = if (afAeLocked) "AE/AF" else "AF",
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 8.sp, fontWeight = FontWeight.Bold),
                            color = if (afAeLocked) Color.Black else Color.White,
                        )
                    }
                }
            }
            if (abs(evBias) > 0.05f) {
                Surface(
                    shape = RoundedCornerShape(50),
                    color = Color(0xB3000000),
                    modifier = Modifier.padding(top = 4.dp),
                ) {
                    val sign = if (evBias > 0f) "+" else ""
                    Text(
                        text = "$sign${"%.1f".format(evBias)} EV",
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold),
                        color = CameraYellow,
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                    )
                }
            }
        }
    }
}

/**
 * Photo Mode Pro Tools Drawer:
 *  - Export format (DNG / JPEG / Both) & DNG compression (Lossless LJ92 / Uncompressed)
 *  - Self-Timer (Off / 3s / 10s), Grid (Off / 3x3 / Golden), Histogram, Zebra, Peaking, Horizon, Split Compare
 *  - Manual Focus (AF/MF slider)
 *  - Dead-Pixel & Lens Shading Correction toggles
 *  - Capture Presets (C1 / C2) save & recall
 */
@Composable
fun PhotoToolsDrawer(
    settings: SensorSettings,
    minFocusDistance: Float,
    splitCompareActive: Boolean,
    onSetPhotoExportFormat: (BurstExportFormat) -> Unit,
    onSetDefaultExportMode: (ExportMode) -> Unit,
    onSetEvBias: (Float) -> Unit,
    onSetFocus: (autoOn: Boolean, manualNorm: Float) -> Unit,
    onToggleFocusPeaking: (Boolean) -> Unit,
    onToggleZebra: (Boolean) -> Unit,
    onToggleHistogram: (Boolean) -> Unit,
    onSetGridMode: (GridOverlayMode) -> Unit,
    onToggleHorizon: (Boolean) -> Unit,
    onSetSelfTimer: (Int) -> Unit,
    onToggleSplitCompare: () -> Unit,
    onUpdateCorrections: (dpcOn: Boolean, lscOn: Boolean) -> Unit,
    onRecallPreset: (Int) -> Unit,
    onSavePreset: (Int) -> Unit,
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
            modifier = Modifier
                .padding(top = 8.dp, bottom = 14.dp)
                .height(340.dp)
                .verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 16.dp, end = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.panel_photo_tools_title),
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = Color.White,
                )
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.testTag("close_photo_tools_panel"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = stringResource(R.string.cd_close_panel),
                        tint = Color.White,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            // Capture Presets C1 / C2
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                listOf(1 to settings.presetC1Raw, 2 to settings.presetC2Raw).forEach { (slot, raw) ->
                    val hasSaved = remember(raw) { CameraPreset.decode(raw) != null }
                    Surface(
                        shape = RoundedCornerShape(12.dp),
                        color = if (hasSaved) CameraYellow.copy(alpha = 0.14f) else Color(0xFF1C1C1E),
                        border = BorderStroke(1.dp, if (hasSaved) CameraYellow else Color(0x28FFFFFF)),
                        modifier = Modifier.weight(1f),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Box(
                                modifier = Modifier
                                    .weight(1f)
                                    .minimumInteractiveComponentSize()
                                    .clickable(enabled = hasSaved) { onRecallPreset(slot) }
                                    .testTag("recall_preset_c$slot"),
                                contentAlignment = Alignment.CenterStart,
                            ) {
                                Text(
                                    text = if (hasSaved) "Recall C$slot" else "C$slot Empty",
                                    style = MaterialTheme.typography.labelSmall.copy(fontWeight = FontWeight.Bold),
                                    color = if (hasSaved) CameraYellow else Color(0xFF9E9EA6),
                                )
                            }
                            IconButton(
                                onClick = { onSavePreset(slot) },
                                modifier = Modifier.testTag("save_preset_c$slot"),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.BookmarkAdd,
                                    contentDescription = "Save preset C$slot",
                                    tint = Color.White,
                                    modifier = Modifier.size(18.dp),
                                )
                            }
                        }
                    }
                }
            }

            // Photo Export Format: DNG / JPEG / Both
            Column(
                modifier = Modifier.padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Text(
                    text = "Photo Export Format",
                    style = MaterialTheme.typography.labelSmall,
                    color = Color(0xFFD1D1D6),
                )
                Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    BurstExportFormat.entries.forEach { fmt ->
                        val selected = settings.photoExportFormat == fmt
                        ToolPill(
                            label = fmt.label,
                            selected = selected,
                            testTag = "photo_format_${fmt.name.lowercase()}",
                            onClick = { onSetPhotoExportFormat(fmt) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                if (settings.photoExportFormat != BurstExportFormat.JPEG) {
                    Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        listOf(
                            ExportMode.LOSSLESS_LJ92_12BIT to "Lossless LJ92",
                            ExportMode.UNCOMPRESSED_12BIT to "Uncompressed",
                        ).forEach { (mode, lbl) ->
                            ToolPill(
                                label = lbl,
                                selected = settings.defaultExportMode == mode,
                                testTag = "photo_dng_${mode.name.lowercase()}",
                                onClick = { onSetDefaultExportMode(mode) },
                                modifier = Modifier.weight(1f),
                            )
                        }
                    }
                }
            }

            // EV Bias Slider (-3 to +3 EV)
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                val sign = if (settings.evBias > 0.05f) "+" else ""
                Text(
                    text = "EV $sign${"%.1f".format(settings.evBias)}",
                    style = MaterialTheme.typography.labelSmall,
                    color = CameraYellow,
                    modifier = Modifier.width(62.dp),
                )
                Slider(
                    value = settings.evBias,
                    onValueChange = { onSetEvBias(((it * 10f).roundToInt() / 10f).coerceIn(-3f, 3f)) },
                    valueRange = -3f..3f,
                    colors = SliderDefaults.colors(
                        thumbColor = CameraYellow,
                        activeTrackColor = CameraYellow,
                        inactiveTrackColor = Color(0x33FFFFFF),
                    ),
                    modifier = Modifier
                        .weight(1f)
                        .height(30.dp)
                        .testTag("photo_ev_slider"),
                )
            }

            // Self-Timer & Composition Grid
            Column(
                modifier = Modifier.padding(horizontal = 16.dp),
                verticalArrangement = Arrangement.spacedBy(5.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Timer",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFFD1D1D6),
                        modifier = Modifier.width(42.dp),
                    )
                    listOf(0 to "Off", 3 to "3s", 10 to "10s").forEach { (sec, lbl) ->
                        ToolPill(
                            label = lbl,
                            selected = settings.selfTimerSeconds == sec,
                            testTag = "timer_$sec",
                            onClick = { onSetSelfTimer(sec) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Grid",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFFD1D1D6),
                        modifier = Modifier.width(42.dp),
                    )
                    GridOverlayMode.entries.forEach { gm ->
                        ToolPill(
                            label = gm.label,
                            selected = settings.gridOverlayMode == gm,
                            testTag = "grid_${gm.name.lowercase()}",
                            onClick = { onSetGridMode(gm) },
                            modifier = Modifier.weight(1f),
                        )
                    }
                }
            }

            // Quick Assist Chips: Histogram, Zebra, Peaking, Horizon, Split Compare
            LazyRow(
                contentPadding = PaddingValues(horizontal = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                item {
                    ToolPill(
                        label = "Histogram",
                        selected = settings.histogramEnabled,
                        testTag = "toggle_histogram",
                        onClick = { onToggleHistogram(!settings.histogramEnabled) },
                    )
                }
                item {
                    ToolPill(
                        label = "Zebra",
                        selected = settings.zebraClippingEnabled,
                        testTag = "toggle_zebra",
                        onClick = { onToggleZebra(!settings.zebraClippingEnabled) },
                    )
                }
                item {
                    ToolPill(
                        label = "Peaking",
                        selected = settings.focusPeakingEnabled,
                        testTag = "toggle_peaking",
                        onClick = { onToggleFocusPeaking(!settings.focusPeakingEnabled) },
                    )
                }
                item {
                    ToolPill(
                        label = "Level",
                        selected = settings.horizonLevelEnabled,
                        testTag = "toggle_horizon",
                        onClick = { onToggleHorizon(!settings.horizonLevelEnabled) },
                    )
                }
                item {
                    ToolPill(
                        label = "Split LUT",
                        selected = splitCompareActive,
                        testTag = "toggle_split_compare",
                        onClick = onToggleSplitCompare,
                    )
                }
            }

            // Manual Focus
            Column(modifier = Modifier.padding(horizontal = 16.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    Text(
                        text = if (settings.autoFocusEnabled) "Auto Focus (AF-C)" else "Manual Focus (${"%.0f".format(settings.manualFocusNormalized * 100)}%)",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color.White,
                    )
                    Switch(
                        checked = !settings.autoFocusEnabled,
                        enabled = minFocusDistance > 0f || !settings.autoFocusEnabled,
                        onCheckedChange = { manualOn -> onSetFocus(!manualOn, settings.manualFocusNormalized) },
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.Black,
                            checkedTrackColor = CameraYellow,
                            uncheckedThumbColor = Color(0xFFB0B0B6),
                            uncheckedTrackColor = Color(0xFF2C2C2E),
                        ),
                        modifier = Modifier.testTag("manual_focus_switch"),
                    )
                }
                if (!settings.autoFocusEnabled) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Text("∞", color = Color(0xFFB0B0B6), fontSize = 13.sp)
                        Slider(
                            value = settings.manualFocusNormalized,
                            onValueChange = { onSetFocus(false, it) },
                            valueRange = 0f..1f,
                            colors = SliderDefaults.colors(
                                thumbColor = CameraYellow,
                                activeTrackColor = CameraYellow,
                                inactiveTrackColor = Color(0x33FFFFFF),
                            ),
                            modifier = Modifier
                                .weight(1f)
                                .height(28.dp)
                                .testTag("manual_focus_slider"),
                        )
                        Text("M", color = Color(0xFFB0B0B6), fontSize = 11.sp)
                    }
                }
            }

            // Sensor Corrections: Dead-Pixel Correction & Lens Shading Correction
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ToolPill(
                    label = if (settings.deadPixelCorrectionEnabled) "DPC On" else "DPC Off",
                    selected = settings.deadPixelCorrectionEnabled,
                    testTag = "toggle_dpc",
                    onClick = { onUpdateCorrections(!settings.deadPixelCorrectionEnabled, settings.lensShadingCorrectionEnabled) },
                    modifier = Modifier.weight(1f),
                )
                ToolPill(
                    label = if (settings.lensShadingCorrectionEnabled) "LSC On" else "LSC Off",
                    selected = settings.lensShadingCorrectionEnabled,
                    testTag = "toggle_lsc",
                    onClick = { onUpdateCorrections(settings.deadPixelCorrectionEnabled, !settings.lensShadingCorrectionEnabled) },
                    modifier = Modifier.weight(1f),
                )
            }
        }
    }
}

@Composable
private fun ToolPill(
    label: String,
    selected: Boolean,
    testTag: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(10.dp),
        color = if (selected) CameraYellow.copy(alpha = 0.2f) else Color(0xFF1C1C1E),
        border = BorderStroke(1.dp, if (selected) CameraYellow else Color(0x28FFFFFF)),
        modifier = modifier
            .minimumInteractiveComponentSize()
            .testTag(testTag),
    ) {
        Box(
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Normal,
                    fontSize = 11.sp,
                ),
                color = if (selected) CameraYellow else Color(0xFFD1D1D6),
                maxLines = 1,
            )
        }
    }
}
