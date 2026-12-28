package com.example.ui.screens

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.example.data.BokehStyle
import kotlin.math.ln
import kotlin.math.pow

/**
 * Persistent Portrait Mode control panel shown directly above the shutter deck:
 *  - Live Aperture Slider (`f/1.4` .. `f/16`) with logarithmic response for precise shallow-DoF control.
 *  - Live Bokeh Lens Style Picker (`Circle`, `Biotar`, `Anamorphic`, `Hexagon`).
 *  - Active acceleration badge (`NNAPI`, `XNNPACK`, or `ML Kit`).
 */
@Composable
fun PortraitControlsPanel(
    apertureFStop: Float,
    bokehStyle: BokehStyle,
    engineBadge: String,
    onChangeAperture: (Float) -> Unit,
    onSelectBokehStyle: (BokehStyle) -> Unit,
    modifier: Modifier = Modifier,
) {
    val sliderPos = fStopToSlider(apertureFStop)
    val fStopLabel = formatAperture(apertureFStop)

    Column(
        modifier = modifier
            .fillMaxWidth()
            .background(Color(0xD90A0A0D))
            .padding(horizontal = 16.dp, vertical = 10.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        // Row 1: Bokeh Lens Style Picker
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            BokehStyle.entries.forEach { style ->
                val selected = bokehStyle == style
                Surface(
                    shape = RoundedCornerShape(50),
                    color = if (selected) CameraYellow.copy(alpha = 0.22f) else Color(0xFF1C1C20),
                    border = BorderStroke(
                        width = if (selected) 1.25.dp else 1.dp,
                        color = if (selected) CameraYellow else Color(0x2EFFFFFF),
                    ),
                    modifier = Modifier
                        .minimumInteractiveComponentSize()
                        .clip(RoundedCornerShape(50))
                        .clickable { onSelectBokehStyle(style) }
                        .testTag("portrait_bokeh_style_${style.name.lowercase()}"),
                ) {
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier.padding(horizontal = 14.dp, vertical = 7.dp),
                    ) {
                        Text(
                            text = style.label,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontSize = 12.sp,
                                fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            ),
                            color = if (selected) CameraYellow else Color(0xFFE5E5EA),
                            maxLines = 1,
                        )
                    }
                }
            }
        }

        // Row 2: Live Aperture Slider (f/1.4 - f/16) + Engine Badge
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Surface(
                shape = RoundedCornerShape(8.dp),
                color = Color(0xFF1C1C20),
                border = BorderStroke(1.dp, Color(0x33FFFFFF)),
            ) {
                Text(
                    text = fStopLabel,
                    style = MaterialTheme.typography.labelMedium.copy(
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                    ),
                    color = CameraYellow,
                    modifier = Modifier
                        .padding(horizontal = 9.dp, vertical = 5.dp)
                        .testTag("portrait_aperture_value"),
                )
            }

            Slider(
                value = sliderPos,
                onValueChange = { pos -> onChangeAperture(sliderToFStop(pos)) },
                valueRange = 0f..1f,
                colors = SliderDefaults.colors(
                    thumbColor = CameraYellow,
                    activeTrackColor = CameraYellow,
                    inactiveTrackColor = Color(0x40FFFFFF),
                ),
                modifier = Modifier
                    .weight(1f)
                    .testTag("portrait_aperture_slider"),
            )

            Surface(
                shape = RoundedCornerShape(8.dp),
                color = Color(0xFF19191D),
                border = BorderStroke(1.dp, Color(0x26FFFFFF)),
            ) {
                Text(
                    text = shortEngineLabel(engineBadge),
                    style = MaterialTheme.typography.labelSmall.copy(fontSize = 10.sp),
                    color = Color(0xFFB4B4BC),
                    maxLines = 1,
                    modifier = Modifier.padding(horizontal = 7.dp, vertical = 4.dp),
                )
            }
        }
    }
}

private const val MIN_FSTOP = 1.4f
private const val MAX_FSTOP = 16.0f
private val LOG_SPAN = ln((MAX_FSTOP / MIN_FSTOP).toDouble())

private fun fStopToSlider(fStop: Float): Float {
    val clamped = fStop.coerceIn(MIN_FSTOP, MAX_FSTOP)
    return (ln((clamped / MIN_FSTOP).toDouble()) / LOG_SPAN).toFloat().coerceIn(0f, 1f)
}

private fun sliderToFStop(slider: Float): Float {
    val t = slider.coerceIn(0f, 1f).toDouble()
    val raw = (MIN_FSTOP * (MAX_FSTOP / MIN_FSTOP).toDouble().pow(t)).toFloat()
    return raw.coerceIn(MIN_FSTOP, MAX_FSTOP)
}

fun formatAperture(fStop: Float): String {
    val c = fStop.coerceIn(MIN_FSTOP, MAX_FSTOP)
    return if (c < 10f) "f/${"%.1f".format(c)}" else "f/${c.toInt()}"
}

private fun shortEngineLabel(provider: String): String = when {
    provider.contains("NNAPI", ignoreCase = true) -> "NNAPI"
    provider.contains("XNNPACK", ignoreCase = true) -> "XNNPACK"
    provider.contains("missing", ignoreCase = true) -> "ML Kit"
    else -> "ML Kit"
}
