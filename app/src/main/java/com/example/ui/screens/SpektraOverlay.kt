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
import androidx.compose.material.icons.outlined.Block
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.R
import com.example.data.SensorSettings
import com.example.data.SpektraFilmLook
import com.example.raw.SpektraEffectsProcessor
import kotlin.math.roundToInt

private enum class SpektraTab(val label: String) {
    LOOK("Look"),
    GRAIN("Grain"),
    HALATION("Halation"),
    BLOOM("Bloom"),
}

private val SpectrumColors = listOf(
    Color(0xFF00D4FF), // Cyan
    Color(0xFF2E6CFF), // Royal Blue
    Color(0xFF8B3DFF), // Violet
    Color(0xFFFF2F92), // Magenta
    Color(0xFFFF4D2E), // Scarlet / Halation Red
    Color(0xFFFFB800), // Amber
    Color(0xFF28E070), // Spectral Green
    Color(0xFF00D4FF), // Seamless sweep wrap
)

/**
 * Colorful round Spektra button docked on the right side of the Photo viewfinder.
 * Styled with a vibrant spectral sweep inspired by Spektrafilm's light-spectrum branding.
 */
@Composable
fun SpektraRoundButton(
    isActive: Boolean,
    isPanelOpen: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val cdText = stringResource(R.string.cd_open_spektra)
    val label = stringResource(R.string.spektra_label)
    val sweepBrush = remember { Brush.sweepGradient(SpectrumColors) }

    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        modifier = modifier
            .minimumInteractiveComponentSize()
            .clip(RoundedCornerShape(16.dp))
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { contentDescription = cdText }
            .padding(horizontal = 4.dp, vertical = 4.dp)
            .testTag("spektra_round_button"),
    ) {
        Box(
            modifier = Modifier
                .size(50.dp)
                .shadow(
                    elevation = if (isActive || isPanelOpen) 10.dp else 4.dp,
                    shape = CircleShape,
                    ambientColor = Color(0xFFFF2F92),
                    spotColor = Color(0xFF00D4FF),
                )
                .clip(CircleShape)
                .background(sweepBrush)
                .padding(if (isActive || isPanelOpen) 3.dp else 2.5.dp),
            contentAlignment = Alignment.Center,
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clip(CircleShape)
                    .background(
                        Brush.linearGradient(
                            colors = listOf(Color(0xF2121218), Color(0xF21E1828)),
                        ),
                    )
                    .border(
                        width = if (isPanelOpen) 1.5.dp else 0.75.dp,
                        color = if (isPanelOpen) Color.White else Color(0x44FFFFFF),
                        shape = CircleShape,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                // Minimal spectral prism/wave mark
                Canvas(modifier = Modifier.size(26.dp)) {
                    val w = size.width
                    val h = size.height
                    val midY = h * 0.5f
                    drawCircle(
                        brush = sweepBrush,
                        radius = w * 0.36f,
                        style = Stroke(width = 2.2.dp.toPx()),
                    )
                    drawLine(
                        color = Color(0xFF00D4FF),
                        start = Offset(w * 0.14f, midY + h * 0.14f),
                        end = Offset(w * 0.44f, midY - h * 0.12f),
                        strokeWidth = 2.dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                    drawLine(
                        color = Color(0xFFFF4D2E),
                        start = Offset(w * 0.44f, midY - h * 0.12f),
                        end = Offset(w * 0.86f, midY + h * 0.08f),
                        strokeWidth = 2.dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                    drawCircle(
                        color = Color(0xFFFFD60A),
                        radius = 2.4.dp.toPx(),
                        center = Offset(w * 0.44f, midY - h * 0.12f),
                    )
                }
            }
            if (isActive) {
                Box(
                    modifier = Modifier
                        .align(Alignment.TopEnd)
                        .padding(3.dp)
                        .size(8.dp)
                        .clip(CircleShape)
                        .background(CameraYellow)
                        .border(1.dp, Color.Black, CircleShape),
                )
            }
        }
        Spacer(Modifier.height(3.dp))
        Surface(
            shape = RoundedCornerShape(50),
            color = Color(0xA6000000),
            border = if (isActive || isPanelOpen) BorderStroke(0.75.dp, CameraYellow.copy(alpha = 0.7f)) else null,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontSize = 10.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.2.sp,
                ),
                color = if (isActive || isPanelOpen) CameraYellow else Color.White,
                maxLines = 1,
                modifier = Modifier.padding(horizontal = 6.dp, vertical = 1.5.dp),
            )
        }
    }
}

/**
 * Compact lightweight Spektra film emulation drawer with 4 tabs:
 *  - **Look**: native mathematical film stock curves (zero `.cube` LUTs) + Mix % slider
 *  - **Grain**: Grain Intensity, Grain Saturation, Grain Size
 *  - **Halation**: Halation Intensity, Scatter Scale
 *  - **Bloom**: Glimmerglass, Mist
 */
@Composable
fun SpektraPanelOverlay(
    settings: SensorSettings,
    gpuPreviewEnabled: Boolean,
    onToggleEnabled: (Boolean) -> Unit,
    onUpdateLook: (look: SpektraFilmLook, strength: Float) -> Unit,
    onUpdateGrain: (intensity: Float, saturation: Float, size: Float) -> Unit,
    onUpdateHalation: (intensity: Float, scatterScale: Float) -> Unit,
    onUpdateBloom: (glimmerglass: Float, mist: Float) -> Unit,
    onResetEffects: () -> Unit,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var activeTab by remember { mutableStateOf(SpektraTab.LOOK) }
    val spektraOn = settings.spektraEnabled
    val hasAnyEffect = (settings.spektraFilmLook != SpektraFilmLook.NONE && settings.spektraLookStrength > 0.001f) ||
        settings.spektraGrainIntensity > 0.001f ||
        settings.spektraHalationIntensity > 0.001f ||
        settings.spektraGlimmerglass > 0.001f ||
        settings.spektraMist > 0.001f
    val toggleCd = stringResource(R.string.cd_toggle_spektra)
    val sweepBrush = remember { Brush.sweepGradient(SpectrumColors) }

    Surface(
        modifier = modifier
            .fillMaxWidth()
            .padding(horizontal = 16.dp),
        shape = RoundedCornerShape(18.dp),
        color = CameraSheetBg,
        border = BorderStroke(1.dp, CameraSheetBorder),
    ) {
        Column(
            modifier = Modifier.padding(top = 8.dp, bottom = 12.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            // Header
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(start = 14.dp, end = 2.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Box(
                        modifier = Modifier
                            .size(14.dp)
                            .clip(CircleShape)
                            .background(sweepBrush),
                    )
                    Text(
                        text = stringResource(R.string.spektra_label),
                        style = MaterialTheme.typography.titleSmall.copy(
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Bold,
                        ),
                        color = Color.White,
                    )
                    Surface(
                        shape = RoundedCornerShape(50),
                        color = when {
                            !spektraOn -> Color(0x22FFFFFF)
                            gpuPreviewEnabled -> CameraYellow.copy(alpha = 0.18f)
                            else -> Color(0x22FFFFFF)
                        },
                    ) {
                        Text(
                            text = when {
                                !spektraOn -> "OFF"
                                gpuPreviewEnabled -> "LIVE GPU"
                                else -> "ON EXPORT"
                            },
                            style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp, fontWeight = FontWeight.SemiBold),
                            color = if (spektraOn && gpuPreviewEnabled) CameraYellow else Color(0xFFB0B0B6),
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 2.dp),
                        )
                    }
                }
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (hasAnyEffect) {
                        Text(
                            text = "Reset",
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontSize = 11.sp,
                                fontWeight = FontWeight.SemiBold,
                            ),
                            color = CameraYellow,
                            modifier = Modifier
                                .minimumInteractiveComponentSize()
                                .clip(RoundedCornerShape(50))
                                .clickable(onClick = onResetEffects)
                                .padding(horizontal = 8.dp, vertical = 6.dp)
                                .testTag("spektra_reset_button"),
                        )
                    }
                    Switch(
                        checked = spektraOn,
                        onCheckedChange = onToggleEnabled,
                        colors = SwitchDefaults.colors(
                            checkedThumbColor = Color.Black,
                            checkedTrackColor = CameraYellow,
                            checkedBorderColor = CameraYellow,
                            uncheckedThumbColor = Color(0xFFC5C5CC),
                            uncheckedTrackColor = Color(0x33FFFFFF),
                            uncheckedBorderColor = Color(0x55FFFFFF),
                        ),
                        modifier = Modifier
                            .semantics { contentDescription = toggleCd }
                            .testTag("spektra_enabled_switch"),
                    )
                    IconButton(
                        onClick = onClose,
                        modifier = Modifier.testTag("close_spektra_panel"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Close,
                            contentDescription = stringResource(R.string.cd_close_panel),
                            tint = Color.White,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }

            // 4-tab pill bar: Look | Grain | Halation | Bloom
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .alpha(if (spektraOn) 1f else 0.45f),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp),
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                SpektraTab.entries.forEach { tab ->
                    val selected = activeTab == tab
                    val dotActive = when (tab) {
                        SpektraTab.LOOK -> settings.spektraFilmLook != SpektraFilmLook.NONE
                        SpektraTab.GRAIN -> settings.spektraGrainIntensity > 0.001f
                        SpektraTab.HALATION -> settings.spektraHalationIntensity > 0.001f
                        SpektraTab.BLOOM -> settings.spektraGlimmerglass > 0.001f || settings.spektraMist > 0.001f
                    }
                    Surface(
                        onClick = { activeTab = tab },
                        shape = RoundedCornerShape(50),
                        color = if (selected) CameraYellow.copy(alpha = 0.22f) else Color(0x1EFFFFFF),
                        border = BorderStroke(
                            1.dp,
                            if (selected) CameraYellow else if (dotActive) CameraYellow.copy(alpha = 0.45f) else Color(0x22FFFFFF),
                        ),
                        modifier = Modifier
                            .weight(1f)
                            .minimumInteractiveComponentSize()
                            .testTag("spektra_tab_${tab.name.lowercase()}"),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 6.dp, vertical = 8.dp),
                            horizontalArrangement = Arrangement.Center,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            if (dotActive && !selected) {
                                Box(
                                    modifier = Modifier
                                        .size(5.dp)
                                        .clip(CircleShape)
                                        .background(CameraYellow),
                                )
                                Spacer(Modifier.width(4.dp))
                            }
                            Text(
                                text = tab.label,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontSize = 11.sp,
                                    fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                                ),
                                color = if (selected) CameraYellow else Color(0xFFDCDCE2),
                                maxLines = 1,
                            )
                        }
                    }
                }
            }

            // Tab Content
            when (activeTab) {
                SpektraTab.LOOK -> SpektraLookSection(
                    activeLook = settings.spektraFilmLook,
                    lookStrength = settings.spektraLookStrength,
                    toneLabel = settings.toneMapper.label,
                    lutBypassed = SpektraEffectsProcessor.shouldBypassCubeLut(settings) &&
                        settings.activeCubeLutPath.isNotBlank(),
                    onSelectLook = { look -> onUpdateLook(look, settings.spektraLookStrength) },
                    onChangeStrength = { s -> onUpdateLook(settings.spektraFilmLook, s) },
                )

                SpektraTab.GRAIN -> Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    SpektraSliderRow(
                        label = "Grain Intensity",
                        valueText = "${(settings.spektraGrainIntensity * 100f).roundToInt()}%",
                        value = settings.spektraGrainIntensity,
                        valueRange = 0f..1f,
                        active = settings.spektraGrainIntensity > 0.001f,
                        testTag = "spektra_grain_intensity_slider",
                        onValueChange = { v ->
                            onUpdateGrain(v, settings.spektraGrainSaturation, settings.spektraGrainSize)
                        },
                    )
                    SpektraSliderRow(
                        label = "Grain Saturation",
                        valueText = "${(settings.spektraGrainSaturation * 100f).roundToInt()}%",
                        value = settings.spektraGrainSaturation,
                        valueRange = 0f..1f,
                        active = settings.spektraGrainIntensity > 0.001f && settings.spektraGrainSaturation > 0.001f,
                        testTag = "spektra_grain_saturation_slider",
                        onValueChange = { v ->
                            onUpdateGrain(settings.spektraGrainIntensity, v, settings.spektraGrainSize)
                        },
                    )
                    SpektraSliderRow(
                        label = "Grain Size",
                        valueText = "${"%.1f".format(settings.spektraGrainSize)}×",
                        value = settings.spektraGrainSize,
                        valueRange = 0.5f..2.5f,
                        active = settings.spektraGrainIntensity > 0.001f,
                        testTag = "spektra_grain_size_slider",
                        onValueChange = { v ->
                            onUpdateGrain(settings.spektraGrainIntensity, settings.spektraGrainSaturation, v)
                        },
                    )
                }

                SpektraTab.HALATION -> Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    SpektraSliderRow(
                        label = "Halation Intensity",
                        valueText = "${(settings.spektraHalationIntensity * 100f).roundToInt()}%",
                        value = settings.spektraHalationIntensity,
                        valueRange = 0f..1f,
                        active = settings.spektraHalationIntensity > 0.001f,
                        testTag = "spektra_halation_intensity_slider",
                        onValueChange = { v ->
                            onUpdateHalation(v, settings.spektraHalationScale)
                        },
                    )
                    SpektraSliderRow(
                        label = "Scatter Scale",
                        valueText = "${"%.1f".format(settings.spektraHalationScale)}×",
                        value = settings.spektraHalationScale,
                        valueRange = 0.5f..2.5f,
                        active = settings.spektraHalationIntensity > 0.001f,
                        testTag = "spektra_halation_scale_slider",
                        onValueChange = { v ->
                            onUpdateHalation(settings.spektraHalationIntensity, v)
                        },
                    )
                }

                SpektraTab.BLOOM -> Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp),
                    verticalArrangement = Arrangement.spacedBy(2.dp),
                ) {
                    SpektraSliderRow(
                        label = "Glimmerglass",
                        valueText = "${(settings.spektraGlimmerglass * 100f).roundToInt()}%",
                        value = settings.spektraGlimmerglass,
                        valueRange = 0f..1f,
                        active = settings.spektraGlimmerglass > 0.001f,
                        testTag = "spektra_glimmerglass_slider",
                        onValueChange = { v ->
                            onUpdateBloom(v, settings.spektraMist)
                        },
                    )
                    SpektraSliderRow(
                        label = "Mist",
                        valueText = "${(settings.spektraMist * 100f).roundToInt()}%",
                        value = settings.spektraMist,
                        valueRange = 0f..1f,
                        active = settings.spektraMist > 0.001f,
                        testTag = "spektra_mist_slider",
                        onValueChange = { v ->
                            onUpdateBloom(settings.spektraGlimmerglass, v)
                        },
                    )
                }
            }
            }
        }
    }
}

@Composable
private fun SpektraLookSection(
    activeLook: SpektraFilmLook,
    lookStrength: Float,
    toneLabel: String,
    lutBypassed: Boolean,
    onSelectLook: (SpektraFilmLook) -> Unit,
    onChangeStrength: (Float) -> Unit,
) {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = "Base: Rec.709 · $toneLabel (no LUT)",
                style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                color = Color(0xFFB4B4BC),
            )
            if (lutBypassed) {
                Text(
                    text = "LUT bypassed",
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp, fontWeight = FontWeight.SemiBold),
                    color = CameraYellow,
                )
            }
        }

        LazyRow(
            contentPadding = PaddingValues(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            items(SpektraFilmLook.entries, key = { it.name }) { look ->
                val selected = activeLook == look
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .width(58.dp)
                        .clickable { onSelectLook(look) }
                        .testTag("spektra_look_${look.name.lowercase()}"),
                ) {
                    Box(
                        modifier = Modifier
                            .size(50.dp)
                            .clip(RoundedCornerShape(10.dp))
                            .background(
                                Brush.linearGradient(
                                    colors = listOf(Color(look.swatchStartHex), Color(look.swatchEndHex)),
                                ),
                            )
                            .border(
                                width = if (selected) 2.dp else 1.dp,
                                color = if (selected) CameraYellow else Color(0x33FFFFFF),
                                shape = RoundedCornerShape(10.dp),
                            ),
                        contentAlignment = Alignment.Center,
                    ) {
                        if (look == SpektraFilmLook.NONE) {
                            Icon(
                                imageVector = Icons.Outlined.Block,
                                contentDescription = "No film look",
                                tint = if (selected) CameraYellow else Color(0xFFB0B0B6),
                                modifier = Modifier.size(20.dp),
                            )
                        } else {
                            Text(
                                text = look.shortLabel,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontSize = 10.sp,
                                    fontWeight = FontWeight.Bold,
                                ),
                                color = Color.White,
                                maxLines = 1,
                            )
                        }
                    }
                    Spacer(Modifier.height(2.dp))
                    Text(
                        text = look.label,
                        style = MaterialTheme.typography.labelSmall.copy(fontSize = 9.sp),
                        color = if (selected) CameraYellow else Color(0xFFD1D1D6),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }

        if (activeLook != SpektraFilmLook.NONE) {
            SpektraSliderRow(
                label = "Look Mix",
                valueText = "${(lookStrength * 100f).roundToInt()}%",
                value = lookStrength,
                valueRange = 0f..1f,
                active = lookStrength > 0.001f,
                testTag = "spektra_look_mix_slider",
                onValueChange = onChangeStrength,
                modifier = Modifier.padding(horizontal = 14.dp),
            )
        }
    }
}

@Composable
private fun SpektraSliderRow(
    label: String,
    valueText: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    active: Boolean,
    testTag: String,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
) {
    Column(modifier = modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                ),
                color = if (active) Color.White else Color(0xFFC5C5CC),
            )
            Text(
                text = valueText,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontSize = 11.sp,
                    fontWeight = FontWeight.SemiBold,
                ),
                color = if (active) CameraYellow else Color(0xFF9E9EA6),
            )
        }
        Slider(
            value = value,
            onValueChange = onValueChange,
            valueRange = valueRange,
            colors = SliderDefaults.colors(
                thumbColor = if (active) CameraYellow else Color(0xFFE0E0E6),
                activeTrackColor = CameraYellow,
                inactiveTrackColor = Color(0x33FFFFFF),
            ),
            modifier = Modifier
                .fillMaxWidth()
                .testTag(testTag),
        )
    }
}
