package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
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
import androidx.compose.material.icons.outlined.Add
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.Download
import androidx.compose.material.icons.outlined.Eco
import androidx.compose.material.icons.outlined.NightsStay
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.abs
import kotlin.math.roundToInt
import com.example.R
import com.example.color.ImportedLutEntry
import com.example.data.SensorSettings
import com.example.data.ToneMapperMode

internal val CameraYellow = Color(0xFFFFD60A)
internal val CameraSheetBg = Color(0xE6111113)
internal val CameraSheetBorder = Color(0x33FFFFFF)

enum class CameraTopPanel {
    NONE,
    HDR,
    LUT,
    NOISE_REDUCTION,
    TONEMAP,
    EXPOSURE,
    PHOTO_TOOLS,
    SPEKTRA,
    COLOR_SCIENCE,
}

@Composable
fun LutPickerOverlay(
    importedLuts: List<ImportedLutEntry>,
    activeLutPath: String,
    lutStrength: Float,
    lookContrast: Float,
    lookSaturation: Float,
    gpuPreviewEnabled: Boolean,
    onSelectLut: (ImportedLutEntry?) -> Unit,
    onDeleteLut: (ImportedLutEntry) -> Unit,
    onImportCube: () -> Unit,
    onChangeStrength: (Float) -> Unit,
    onChangeLookStyle: (contrast: Float, saturation: Float) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        shape = RoundedCornerShape(16.dp),
        color = CameraSheetBg,
        border = BorderStroke(1.dp, CameraSheetBorder),
    ) {
        Column(
            modifier = Modifier.padding(vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 12.dp, end = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = stringResource(R.string.panel_luts_title),
                        style = MaterialTheme.typography.titleSmall.copy(
                            fontSize = 13.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        color = Color.White,
                    )
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = if (gpuPreviewEnabled) CameraYellow.copy(alpha = 0.2f) else Color(0x22FFFFFF),
                    ) {
                        Text(
                            text = if (gpuPreviewEnabled) "RAW → REC.709" else "ANDROID PREVIEW",
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                            color = if (gpuPreviewEnabled) CameraYellow else Color(0xFFB0B0B6),
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.testTag("close_lut_panel"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = stringResource(R.string.cd_close_panel),
                        tint = Color.White,
                        modifier = Modifier.size(18.dp),
                    )
                }
            }

            LazyRow(
                contentPadding = PaddingValues(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // None card
                item(key = "lut_none") {
                    val selected = activeLutPath.isBlank()
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .width(56.dp)
                            .clickable { onSelectLut(null) }
                            .testTag("lut_item_none"),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(50.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFF1F1F22))
                                .border(
                                    width = if (selected) 2.dp else 1.dp,
                                    color = if (selected) CameraYellow else Color(0x33FFFFFF),
                                    shape = RoundedCornerShape(10.dp),
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Block,
                                contentDescription = "Disable LUT",
                                tint = if (selected) CameraYellow else Color(0xFFB0B0B6),
                                modifier = Modifier.size(20.dp),
                            )
                        }
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "None",
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                            color = if (selected) CameraYellow else Color(0xFFD1D1D6),
                            maxLines = 1,
                        )
                    }
                }

                // Imported 33³ .cube LUT previews
                items(importedLuts, key = { it.id }) { entry ->
                    val selected = activeLutPath == entry.filePath
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .width(56.dp)
                            .clickable { onSelectLut(entry) }
                            .testTag("lut_item_${entry.id}"),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(50.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .border(
                                    width = if (selected) 2.dp else 1.dp,
                                    color = if (selected) CameraYellow else Color(0x33FFFFFF),
                                    shape = RoundedCornerShape(10.dp),
                                ),
                        ) {
                            Image(
                                bitmap = entry.previewBitmap.asImageBitmap(),
                                contentDescription = entry.lut.title,
                                contentScale = ContentScale.Crop,
                                modifier = Modifier.fillMaxSize(),
                            )
                            // Lattice size badge (e.g., 33³)
                            Surface(
                                color = Color(0xB8000000),
                                shape = RoundedCornerShape(3.dp),
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(3.dp),
                            ) {
                                Text(
                                    text = "${entry.lut.size}³",
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 8.sp),
                                    color = Color.White,
                                    modifier = Modifier.padding(horizontal = 3.dp, vertical = 0.5.dp),
                                )
                            }
                        }
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = entry.lut.title,
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                            color = if (selected) CameraYellow else Color(0xFFD1D1D6),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                // Import .cube button tile
                item(key = "lut_import") {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .width(56.dp)
                            .clickable { onImportCube() }
                            .testTag("import_cube_lut_button"),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(50.dp)
                                .clip(RoundedCornerShape(10.dp))
                                .background(Color(0xFF1A1A1E))
                                .border(1.dp, CameraYellow.copy(alpha = 0.6f), RoundedCornerShape(10.dp)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Add,
                                contentDescription = stringResource(R.string.load_cube_lut),
                                tint = CameraYellow,
                                modifier = Modifier.size(22.dp),
                            )
                        }
                        Spacer(Modifier.height(2.dp))
                        Text(
                            text = "Import",
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                            color = CameraYellow,
                            maxLines = 1,
                        )
                    }
                }
            }

            if (importedLuts.isEmpty()) {
                Text(
                    text = stringResource(R.string.lut_empty_hint),
                    style = MaterialTheme.typography.bodySmall.copy(fontSize = 11.sp),
                    color = Color(0xFF9E9EA6),
                    modifier = Modifier.padding(horizontal = 12.dp),
                )
            }

            // Strength slider & remove action for currently selected LUT
            val selectedEntry = importedLuts.firstOrNull { it.filePath == activeLutPath }
            if (selectedEntry != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 12.dp, end = if (selectedEntry.isBuiltIn) 12.dp else 2.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Text(
                        text = "Mix ${(lutStrength * 100).toInt()}%",
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                        color = Color(0xFFD1D1D6),
                        modifier = Modifier.width(54.dp),
                    )
                    Slider(
                        value = lutStrength,
                        onValueChange = onChangeStrength,
                        valueRange = 0f..1f,
                        colors = SliderDefaults.colors(
                            thumbColor = CameraYellow,
                            activeTrackColor = CameraYellow,
                            inactiveTrackColor = Color(0x33FFFFFF),
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("lut_strength_slider"),
                    )
                    if (!selectedEntry.isBuiltIn) {
                        IconButton(
                            onClick = { onDeleteLut(selectedEntry) },
                            modifier = Modifier.testTag("delete_selected_lut_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.DeleteOutline,
                                contentDescription = "Remove LUT",
                                tint = Color(0xFFEF4444),
                                modifier = Modifier.size(18.dp),
                            )
                        }
                    }
                }
            }

            // Compact 2D Drag Pad for live Contrast (Y-axis) x Saturation (X-axis)
            LookStyleDragPad(
                contrast = lookContrast,
                saturation = lookSaturation,
                onChange = onChangeLookStyle,
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp),
            )
        }
    }
}

/**
 * Interactive 2D Contrast (Y-axis) × Saturation (X-axis) drag pad styled like modern flagship cameras.
 * Live on GPU RAW → Rec.709 preview and baked into exported 8-bit Rec.709 JPEG (DNG stays untouched).
 */
@Composable
private fun LookStyleDragPad(
    contrast: Float,
    saturation: Float,
    onChange: (contrast: Float, saturation: Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    val cPct = (contrast * 100f).roundToInt()
    val sPct = (saturation * 100f).roundToInt()
    val isModified = abs(contrast) > 0.01f || abs(saturation) > 0.01f

    Column(
        modifier = modifier,
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "Contrast & Saturation",
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = Color.White,
                )
                Surface(
                    shape = RoundedCornerShape(50),
                    color = if (isModified) CameraYellow.copy(alpha = 0.16f) else Color(0x22FFFFFF),
                ) {
                    val cStr = if (cPct > 0) "+$cPct" else "$cPct"
                    val sStr = if (sPct > 0) "+$sPct" else "$sPct"
                    Text(
                        text = "C $cStr · S $sStr",
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                        color = if (isModified) CameraYellow else Color(0xFFB0B0B6),
                        modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.dp),
                    )
                }
            }
            if (isModified) {
                Text(
                    text = "Reset",
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    color = CameraYellow,
                    modifier = Modifier
                        .clip(RoundedCornerShape(50))
                        .clickable { onChange(0f, 0f) }
                        .padding(horizontal = 8.dp, vertical = 2.dp)
                        .testTag("reset_look_pad_button"),
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxWidth()
                .height(82.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(Color(0xFF161619))
                .border(1.dp, Color(0x33FFFFFF), RoundedCornerShape(10.dp))
                .pointerInput(Unit) {
                    detectTapGestures { pos ->
                        val w = size.width.coerceAtLeast(1).toFloat()
                        val h = size.height.coerceAtLeast(1).toFloat()
                        val sat = ((pos.x / w) * 2f - 1f).coerceIn(-1f, 1f)
                        val con = (1f - (pos.y / h) * 2f).coerceIn(-1f, 1f)
                        onChange(con, sat)
                    }
                }
                .pointerInput(Unit) {
                    detectDragGestures { change, _ ->
                        change.consume()
                        val w = size.width.coerceAtLeast(1).toFloat()
                        val h = size.height.coerceAtLeast(1).toFloat()
                        val sat = ((change.position.x / w) * 2f - 1f).coerceIn(-1f, 1f)
                        val con = (1f - (change.position.y / h) * 2f).coerceIn(-1f, 1f)
                        onChange(con, sat)
                    }
                }
                .testTag("look_style_drag_pad"),
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val w = size.width
                val h = size.height

                // Compact dot-matrix grid (5 cols x 4 rows)
                val cols = 5
                val rows = 4
                for (r in 1 until rows) {
                    val py = h * r / rows
                    for (c in 1 until cols) {
                        val px = w * c / cols
                        drawCircle(
                            color = Color(0x28FFFFFF),
                            radius = 1.2.dp.toPx(),
                            center = Offset(px, py),
                        )
                    }
                }

                // Hairline center crosshairs
                drawLine(Color(0x38FFFFFF), Offset(w / 2f, 0f), Offset(w / 2f, h), 1.dp.toPx())
                drawLine(Color(0x38FFFFFF), Offset(0f, h / 2f), Offset(w, h / 2f), 1.dp.toPx())

                // Draggable puck position: X = saturation (-1..+1), Y = -contrast (+1 at top)
                val px = ((saturation + 1f) * 0.5f * w).coerceIn(11.dp.toPx(), w - 11.dp.toPx())
                val py = ((1f - contrast) * 0.5f * h).coerceIn(11.dp.toPx(), h - 11.dp.toPx())

                // Subtle tether to origin when adjusted
                if (isModified) {
                    drawLine(
                        color = CameraYellow.copy(alpha = 0.45f),
                        start = Offset(w / 2f, h / 2f),
                        end = Offset(px, py),
                        strokeWidth = 1.25.dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                }

                // Outer glow + solid yellow puck with crisp inner dot
                drawCircle(
                    color = CameraYellow.copy(alpha = 0.24f),
                    radius = 12.dp.toPx(),
                    center = Offset(px, py),
                )
                drawCircle(
                    color = CameraYellow,
                    radius = 7.5.dp.toPx(),
                    center = Offset(px, py),
                )
                drawCircle(
                    color = Color.Black,
                    radius = 2.5.dp.toPx(),
                    center = Offset(px, py),
                )
            }

            // Axis micro-labels
            Text(
                text = "CONTRAST +",
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 8.sp),
                color = Color(0x88FFFFFF),
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(top = 3.dp),
            )
            Text(
                text = "SOFT",
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 8.sp),
                color = Color(0x88FFFFFF),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(bottom = 3.dp),
            )
            Text(
                text = "MUTED",
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 8.sp),
                color = Color(0x88FFFFFF),
                modifier = Modifier
                    .align(Alignment.CenterStart)
                    .padding(start = 6.dp),
            )
            Text(
                text = "VIVID",
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 8.sp),
                color = Color(0x88FFFFFF),
                modifier = Modifier
                    .align(Alignment.CenterEnd)
                    .padding(end = 6.dp),
            )
        }
    }
}

@Composable
fun NoiseReductionOverlay(
    settings: SensorSettings,
    activeIso: Int,
    nightModelReady: Boolean,
    nightDownloadProgress: Float?,
    nightDownloadLabel: String,
    onToggleNightMode: (Boolean) -> Unit,
    onDownloadNightModel: () -> Unit,
    onCancelNightDownload: () -> Unit,
    onImportNightModel: () -> Unit,
    onUpdateNoiseReduction: (
        temporalOn: Boolean,
        temporalAmt: Float,
        chromaOn: Boolean,
        chromaAmt: Float,
        lumaOn: Boolean,
        lumaAmt: Float,
    ) -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val photoPlan = remember(activeIso) { com.example.raw.SmartPhotoNrPolicy.forIso(activeIso) }
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp),
        shape = RoundedCornerShape(20.dp),
        color = CameraSheetBg,
        border = BorderStroke(1.dp, CameraSheetBorder),
    ) {
        Column(
            modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = stringResource(R.string.panel_nr_title),
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = Color.White,
                    )
                    if (settings.captureMode == com.example.data.CaptureMode.PHOTO) {
                        Surface(
                            shape = RoundedCornerShape(50),
                            color = CameraYellow.copy(alpha = 0.16f),
                            modifier = Modifier.testTag("smart_photo_nr_pill"),
                        ) {
                            Text(
                                text = photoPlan.summaryLabel(),
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                color = CameraYellow,
                                modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
                            )
                        }
                    }
                }
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.testTag("close_nr_panel"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = stringResource(R.string.cd_close_panel),
                        tint = Color.White,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            // Optional Night AI RAW Denoiser toggle (user-imported RawNIND model_bayer.onnx)
            Surface(
                shape = RoundedCornerShape(12.dp),
                color = if (settings.nightModeEnabled) CameraYellow.copy(alpha = 0.14f) else Color(0xFF1C1C20),
                border = BorderStroke(
                    1.dp,
                    if (settings.nightModeEnabled) CameraYellow.copy(alpha = 0.55f) else Color(0x26FFFFFF),
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(end = 8.dp),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 10.dp, vertical = 8.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.NightsStay,
                            contentDescription = null,
                            tint = if (settings.nightModeEnabled) CameraYellow else Color(0xFFB0B0B6),
                            modifier = Modifier.size(18.dp),
                        )
                        Column(modifier = Modifier.weight(1f)) {
                            Text(
                                text = "Night",
                                style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.SemiBold),
                                color = if (settings.nightModeEnabled) CameraYellow else Color.White,
                            )
                            Text(
                                text = when {
                                    nightDownloadProgress != null -> nightDownloadLabel.ifBlank { "Downloading…" }
                                    nightModelReady -> {
                                        val sizeStr = com.example.raw.NightOnnxDenoiser.formatFileSize(settings.nightModelSizeBytes)
                                        "AI RAW denoiser · Ready ($sizeStr)"
                                    }
                                    else -> "AI RAW denoiser · 31 MB one-time download"
                                },
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                color = if (nightDownloadProgress != null) CameraYellow else Color(0xFFA0A0A8),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                        if (nightDownloadProgress != null) {
                            Surface(
                                onClick = onCancelNightDownload,
                                shape = RoundedCornerShape(50),
                                color = Color(0x28FFFFFF),
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("nr_cancel_night_download_button"),
                            ) {
                                Text(
                                    text = "Cancel",
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
                                    color = Color.White,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                )
                            }
                        } else if (!nightModelReady) {
                            Surface(
                                onClick = onDownloadNightModel,
                                shape = RoundedCornerShape(50),
                                color = CameraYellow,
                                modifier = Modifier
                                    .minimumInteractiveComponentSize()
                                    .testTag("nr_download_night_model_button"),
                            ) {
                                Row(
                                    verticalAlignment = Alignment.CenterVertically,
                                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Outlined.Download,
                                        contentDescription = "Download Night model",
                                        tint = Color.Black,
                                        modifier = Modifier.size(13.dp),
                                    )
                                    Text(
                                        text = "Get",
                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.Bold),
                                        color = Color.Black,
                                    )
                                }
                            }
                        }
                        Switch(
                            checked = settings.nightModeEnabled,
                            onCheckedChange = onToggleNightMode,
                            colors = SwitchDefaults.colors(
                                checkedThumbColor = Color.Black,
                                checkedTrackColor = CameraYellow,
                                uncheckedThumbColor = Color(0xFFB0B0B6),
                                uncheckedTrackColor = Color(0xFF2C2C2E),
                            ),
                            modifier = Modifier.testTag("night_mode_switch"),
                        )
                    }
                    if (nightDownloadProgress != null) {
                        LinearProgressIndicator(
                            progress = { nightDownloadProgress.coerceIn(0f, 1f) },
                            color = CameraYellow,
                            trackColor = Color(0x28FFFFFF),
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 10.dp, end = 10.dp, bottom = 8.dp)
                                .height(3.dp),
                        )
                    }
                }
            }

            NoiseControlRow(
                title = "Temporal Denoise",
                subtitle = "HDR+ tiled pyramid & 2D DCT Wiener",
                enabled = settings.temporalDenoiseEnabled,
                strength = settings.temporalDenoiseStrength,
                testTagPrefix = "nr_temporal",
                onToggle = {
                    onUpdateNoiseReduction(
                        it, settings.temporalDenoiseStrength,
                        settings.chromaDenoiseEnabled, settings.chromaDenoiseStrength,
                        settings.luminanceDenoiseEnabled, settings.luminanceDenoiseStrength,
                    )
                },
                onStrengthChange = {
                    onUpdateNoiseReduction(
                        settings.temporalDenoiseEnabled, it,
                        settings.chromaDenoiseEnabled, settings.chromaDenoiseStrength,
                        settings.luminanceDenoiseEnabled, settings.luminanceDenoiseStrength,
                    )
                },
            )
            NoiseControlRow(
                title = "Chroma Denoise",
                subtitle = "Leak-free bilateral + wavelet YCbCr",
                enabled = settings.chromaDenoiseEnabled,
                strength = settings.chromaDenoiseStrength,
                testTagPrefix = "nr_chroma",
                onToggle = {
                    onUpdateNoiseReduction(
                        settings.temporalDenoiseEnabled, settings.temporalDenoiseStrength,
                        it, settings.chromaDenoiseStrength,
                        settings.luminanceDenoiseEnabled, settings.luminanceDenoiseStrength,
                    )
                },
                onStrengthChange = {
                    onUpdateNoiseReduction(
                        settings.temporalDenoiseEnabled, settings.temporalDenoiseStrength,
                        settings.chromaDenoiseEnabled, it,
                        settings.luminanceDenoiseEnabled, settings.luminanceDenoiseStrength,
                    )
                },
            )
            NoiseControlRow(
                title = "Luminance Denoise",
                subtitle = "3-level À Trous wavelet BayesShrink",
                enabled = settings.luminanceDenoiseEnabled,
                strength = settings.luminanceDenoiseStrength,
                testTagPrefix = "nr_luma",
                onToggle = {
                    onUpdateNoiseReduction(
                        settings.temporalDenoiseEnabled, settings.temporalDenoiseStrength,
                        settings.chromaDenoiseEnabled, settings.chromaDenoiseStrength,
                        it, settings.luminanceDenoiseStrength,
                    )
                },
                onStrengthChange = {
                    onUpdateNoiseReduction(
                        settings.temporalDenoiseEnabled, settings.temporalDenoiseStrength,
                        settings.chromaDenoiseEnabled, settings.chromaDenoiseStrength,
                        settings.luminanceDenoiseEnabled, it,
                    )
                },
            )
        }
    }
}

@Composable
private fun NoiseControlRow(
    title: String,
    subtitle: String,
    enabled: Boolean,
    strength: Float,
    testTagPrefix: String,
    onToggle: (Boolean) -> Unit,
    onStrengthChange: (Float) -> Unit,
) {
    Column(modifier = Modifier.fillMaxWidth().padding(end = 8.dp)) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween,
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = title,
                    style = MaterialTheme.typography.bodyMedium.copy(fontWeight = FontWeight.Medium),
                    color = if (enabled) Color.White else Color(0xFF9E9EA6),
                )
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                    color = Color(0xFF8E8E93),
                )
            }
            Text(
                text = if (enabled) "${(strength * 100).toInt()}%" else "OFF",
                style = MaterialTheme.typography.labelSmall,
                color = if (enabled) CameraYellow else Color(0xFF6E6E73),
                modifier = Modifier.padding(end = 8.dp),
            )
            Switch(
                checked = enabled,
                onCheckedChange = onToggle,
                colors = SwitchDefaults.colors(
                    checkedThumbColor = Color.Black,
                    checkedTrackColor = CameraYellow,
                    uncheckedThumbColor = Color(0xFFB0B0B6),
                    uncheckedTrackColor = Color(0xFF2C2C2E),
                ),
                modifier = Modifier.testTag("${testTagPrefix}_switch"),
            )
        }
        if (enabled) {
            Slider(
                value = strength,
                onValueChange = onStrengthChange,
                valueRange = 0f..1f,
                colors = SliderDefaults.colors(
                    thumbColor = CameraYellow,
                    activeTrackColor = CameraYellow,
                    inactiveTrackColor = Color(0x33FFFFFF),
                ),
                modifier = Modifier
                    .fillMaxWidth()
                    .height(34.dp)
                    .testTag("${testTagPrefix}_slider"),
            )
        }
    }
}

@Composable
fun ToneMapOverlay(
    activeMode: ToneMapperMode,
    onSelectMode: (ToneMapperMode) -> Unit,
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
            modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.panel_tonemap_title),
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = Color.White,
                )
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.testTag("close_tonemap_panel"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = stringResource(R.string.cd_close_panel),
                        tint = Color.White,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(end = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                ToneMapperMode.CAMERA_PRIMARY.chunked(3).forEach { rowModes ->
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        rowModes.forEach { mode ->
                            val selected = activeMode == mode || (mode == ToneMapperMode.AGX && activeMode == ToneMapperMode.AGX_PUNCHY)
                            Surface(
                                onClick = { onSelectMode(mode) },
                                shape = RoundedCornerShape(14.dp),
                                color = if (selected) CameraYellow.copy(alpha = 0.14f) else Color(0xFF1C1C1E),
                                border = BorderStroke(
                                    width = if (selected) 1.5.dp else 1.dp,
                                    color = if (selected) CameraYellow else Color(0x28FFFFFF),
                                ),
                                modifier = Modifier
                                    .weight(1f)
                                    .testTag("tonemap_option_${mode.name.lowercase()}"),
                            ) {
                                Column(
                                    modifier = Modifier.padding(10.dp),
                                    verticalArrangement = Arrangement.spacedBy(6.dp),
                                ) {
                                    Row(
                                        modifier = Modifier.fillMaxWidth(),
                                        verticalAlignment = Alignment.CenterVertically,
                                        horizontalArrangement = Arrangement.SpaceBetween,
                                    ) {
                                        Text(
                                            text = mode.label,
                                            style = MaterialTheme.typography.titleSmall.copy(
                                                fontWeight = FontWeight.Bold,
                                                fontSize = 13.sp,
                                            ),
                                            color = if (selected) CameraYellow else Color.White,
                                            maxLines = 1,
                                        )
                                        Box(
                                            modifier = Modifier
                                                .size(8.dp)
                                                .clip(CircleShape)
                                                .background(if (selected) CameraYellow else Color(0x33FFFFFF)),
                                        )
                                    }
                                    ToneCurveGlyph(
                                        mode = mode,
                                        color = if (selected) CameraYellow else Color(0xFFB0B0B6),
                                    )
                                    Text(
                                        text = when (mode) {
                                            ToneMapperMode.NATURAL -> "True-to-life HNCS color"
                                            ToneMapperMode.VIBRANT -> "Fujifilm rich color"
                                            ToneMapperMode.CINEMA -> "ARRI/Fuji roll-off & color"
                                            ToneMapperMode.ACES_FILMIC -> "Filmic AP1 contrast"
                                            ToneMapperMode.LINEAR -> "Rec.709 only (lighter)"
                                            else -> "Soft highlight roll-off"
                                        },
                                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                        color = Color(0xFFA0A0A8),
                                        maxLines = 2,
                                    )
                                }
                            }
                        }
                        repeat(3 - rowModes.size) {
                            Spacer(modifier = Modifier.weight(1f))
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ToneCurveGlyph(
    mode: ToneMapperMode,
    color: Color,
) {
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(26.dp),
    ) {
        val w = size.width
        val h = size.height
        // Subtle axis baseline
        drawLine(Color(0x22FFFFFF), Offset(0f, h - 1f), Offset(w, h - 1f), 1.dp.toPx())
        val path = Path().apply {
            moveTo(0f, h - 2f)
            when (mode) {
                ToneMapperMode.NATURAL -> cubicTo(w * 0.25f, h * 0.78f, w * 0.56f, h * 0.26f, w, 4f)
                ToneMapperMode.VIBRANT -> cubicTo(w * 0.26f, h * 0.92f, w * 0.44f, h * 0.14f, w, 3f)
                ToneMapperMode.CINEMA -> cubicTo(w * 0.22f, h * 0.96f, w * 0.48f, h * 0.14f, w, 4f)
                ToneMapperMode.ACES_FILMIC -> cubicTo(w * 0.25f, h - 2f, w * 0.42f, h * 0.08f, w, 3f)
                ToneMapperMode.LINEAR -> lineTo(w, 3f)
                else -> cubicTo(w * 0.30f, h * 0.90f, w * 0.56f, h * 0.22f, w, 5f)
            }
        }
        drawPath(path, color = color, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round))
    }
}

@Composable
fun ColorScienceOverlay(
    activeMode: ToneMapperMode,
    onSelectMode: (ToneMapperMode) -> Unit,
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
            modifier = Modifier.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = stringResource(R.string.panel_color_science_title),
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = Color.White,
                )
                IconButton(
                    onClick = onClose,
                    modifier = Modifier.testTag("close_color_science_panel"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = stringResource(R.string.cd_close_panel),
                        tint = Color.White,
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(end = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                val options = listOf(
                    Triple(
                        ToneMapperMode.NATURAL,
                        Icons.Outlined.Eco,
                        stringResource(R.string.color_science_natural_sub),
                    ),
                    Triple(
                        ToneMapperMode.VIBRANT,
                        Icons.Outlined.AutoAwesome,
                        stringResource(R.string.color_science_vibrant_sub),
                    ),
                )
                options.forEach { (mode, icon, subtitle) ->
                    val selected = activeMode == mode
                    val contentColor = if (selected) Color.Black else Color.White
                    val subColor = if (selected) Color(0xCC000000) else Color(0xFFA0A0A8)
                    Surface(
                        onClick = { onSelectMode(mode) },
                        shape = RoundedCornerShape(14.dp),
                        color = if (selected) CameraYellow else Color(0xFF1C1C1E),
                        border = BorderStroke(
                            width = if (selected) 1.5.dp else 1.dp,
                            color = if (selected) CameraYellow else Color(0x28FFFFFF),
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .testTag("color_science_${mode.name.lowercase()}"),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 14.dp, vertical = 14.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            Icon(
                                imageVector = icon,
                                contentDescription = mode.label,
                                tint = contentColor,
                                modifier = Modifier.size(22.dp),
                            )
                            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                                Text(
                                    text = mode.label,
                                    style = MaterialTheme.typography.titleSmall.copy(
                                        fontWeight = FontWeight.Bold,
                                        fontSize = 14.sp,
                                    ),
                                    color = contentColor,
                                    maxLines = 1,
                                )
                                Text(
                                    text = subtitle,
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                                    color = subColor,
                                    maxLines = 1,
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}
