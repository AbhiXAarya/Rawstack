package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.outlined.Block
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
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
}

@Composable
fun LutPickerOverlay(
    importedLuts: List<ImportedLutEntry>,
    activeLutPath: String,
    lutStrength: Float,
    gpuPreviewEnabled: Boolean,
    onSelectLut: (ImportedLutEntry?) -> Unit,
    onDeleteLut: (ImportedLutEntry) -> Unit,
    onImportCube: () -> Unit,
    onChangeStrength: (Float) -> Unit,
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
            modifier = Modifier.padding(vertical = 12.dp),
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
                        text = stringResource(R.string.panel_luts_title),
                        style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                        color = Color.White,
                    )
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = if (gpuPreviewEnabled) CameraYellow.copy(alpha = 0.2f) else Color(0x22FFFFFF),
                    ) {
                        Text(
                            text = if (gpuPreviewEnabled) "RAW → REC.709" else "ANDROID PREVIEW",
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                            color = if (gpuPreviewEnabled) CameraYellow else Color(0xFFB0B0B6),
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 3.dp),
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
                        modifier = Modifier.size(20.dp),
                    )
                }
            }

            LazyRow(
                contentPadding = PaddingValues(horizontal = 14.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                // None card
                item(key = "lut_none") {
                    val selected = activeLutPath.isBlank()
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .width(72.dp)
                            .clickable { onSelectLut(null) }
                            .testTag("lut_item_none"),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(68.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0xFF1F1F22))
                                .border(
                                    width = if (selected) 2.dp else 1.dp,
                                    color = if (selected) CameraYellow else Color(0x33FFFFFF),
                                    shape = RoundedCornerShape(12.dp),
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Block,
                                contentDescription = "Disable LUT",
                                tint = if (selected) CameraYellow else Color(0xFFB0B0B6),
                                modifier = Modifier.size(24.dp),
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "None",
                            style = MaterialTheme.typography.labelSmall,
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
                            .width(72.dp)
                            .clickable { onSelectLut(entry) }
                            .testTag("lut_item_${entry.id}"),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(68.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .border(
                                    width = if (selected) 2.dp else 1.dp,
                                    color = if (selected) CameraYellow else Color(0x33FFFFFF),
                                    shape = RoundedCornerShape(12.dp),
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
                                shape = RoundedCornerShape(4.dp),
                                modifier = Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(4.dp),
                            ) {
                                Text(
                                    text = "${entry.lut.size}³",
                                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                                    color = Color.White,
                                    modifier = Modifier.padding(horizontal = 4.dp, vertical = 1.dp),
                                )
                            }
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = entry.lut.title,
                            style = MaterialTheme.typography.labelSmall,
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
                            .width(72.dp)
                            .clickable { onImportCube() }
                            .testTag("import_cube_lut_button"),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(68.dp)
                                .clip(RoundedCornerShape(12.dp))
                                .background(Color(0xFF1A1A1E))
                                .border(1.dp, CameraYellow.copy(alpha = 0.6f), RoundedCornerShape(12.dp)),
                            contentAlignment = Alignment.Center,
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Add,
                                contentDescription = stringResource(R.string.load_cube_lut),
                                tint = CameraYellow,
                                modifier = Modifier.size(26.dp),
                            )
                        }
                        Spacer(Modifier.height(4.dp))
                        Text(
                            text = "Import",
                            style = MaterialTheme.typography.labelSmall,
                            color = CameraYellow,
                            maxLines = 1,
                        )
                    }
                }
            }

            if (importedLuts.isEmpty()) {
                Text(
                    text = stringResource(R.string.lut_empty_hint),
                    style = MaterialTheme.typography.bodySmall,
                    color = Color(0xFF9E9EA6),
                    modifier = Modifier.padding(horizontal = 16.dp),
                )
            }

            // Strength slider & remove action for currently selected LUT
            val selectedEntry = importedLuts.firstOrNull { it.filePath == activeLutPath }
            if (selectedEntry != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(
                        text = "Mix ${(lutStrength * 100).toInt()}%",
                        style = MaterialTheme.typography.labelSmall,
                        color = Color(0xFFD1D1D6),
                        modifier = Modifier.width(62.dp),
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
                    IconButton(
                        onClick = { onDeleteLut(selectedEntry) },
                        modifier = Modifier.testTag("delete_selected_lut_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.DeleteOutline,
                            contentDescription = "Remove LUT",
                            tint = Color(0xFFEF4444),
                            modifier = Modifier.size(20.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
fun NoiseReductionOverlay(
    settings: SensorSettings,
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
                Text(
                    text = stringResource(R.string.panel_nr_title),
                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.SemiBold),
                    color = Color.White,
                )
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

            NoiseControlRow(
                title = "Temporal Denoise",
                subtitle = "Multi-frame motion-gated suppression",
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
                subtitle = "Color-speckle reduction in YCbCr",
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
                subtitle = "Edge-preserving grain smoothing",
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

            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(end = 8.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                ToneMapperMode.CAMERA_PRIMARY.forEach { mode ->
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
                            modifier = Modifier.padding(12.dp),
                            verticalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Text(
                                    text = mode.label,
                                    style = MaterialTheme.typography.titleSmall.copy(fontWeight = FontWeight.Bold),
                                    color = if (selected) CameraYellow else Color.White,
                                )
                                Box(
                                    modifier = Modifier
                                        .size(10.dp)
                                        .clip(CircleShape)
                                        .background(if (selected) CameraYellow else Color(0x33FFFFFF)),
                                )
                            }
                            ToneCurveGlyph(
                                isAces = mode == ToneMapperMode.ACES_FILMIC,
                                color = if (selected) CameraYellow else Color(0xFFB0B0B6),
                            )
                            Text(
                                text = if (mode == ToneMapperMode.ACES_FILMIC) {
                                    "Filmic AP1 contrast & deep shadows"
                                } else {
                                    "Natural highlight roll-off & skin"
                                },
                                style = MaterialTheme.typography.labelSmall.copy(fontSize = 11.sp),
                                color = Color(0xFFA0A0A8),
                                maxLines = 2,
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun ToneCurveGlyph(
    isAces: Boolean,
    color: Color,
) {
    Canvas(
        modifier = Modifier
            .fillMaxWidth()
            .height(28.dp),
    ) {
        val w = size.width
        val h = size.height
        // Subtle axis baseline
        drawLine(Color(0x22FFFFFF), Offset(0f, h - 1f), Offset(w, h - 1f), 1.dp.toPx())
        val path = Path().apply {
            moveTo(0f, h - 2f)
            if (isAces) {
                cubicTo(w * 0.25f, h - 2f, w * 0.42f, h * 0.08f, w, 3f)
            } else {
                cubicTo(w * 0.30f, h * 0.90f, w * 0.56f, h * 0.22f, w, 5f)
            }
        }
        drawPath(path, color = color, style = Stroke(width = 2.dp.toPx(), cap = StrokeCap.Round))
    }
}
