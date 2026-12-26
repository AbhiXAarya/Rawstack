package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val ColorTokenSurfaceHighest = androidx.compose.ui.graphics.Color(0xFF252C37)

private val RawStackColorScheme = darkColorScheme(
    primary = AmberGold,
    onPrimary = ObsidianVoid,
    primaryContainer = AmberGoldSoft,
    onPrimaryContainer = AmberGoldBright,
    secondary = OpticalTeal,
    onSecondary = ObsidianVoid,
    secondaryContainer = OpticalTealSoft,
    onSecondaryContainer = OpticalTeal,
    tertiary = SlateLight,
    onTertiary = ObsidianVoid,
    background = ObsidianVoid,
    onBackground = BoneWhite,
    surface = ObsidianSurface,
    onSurface = BoneWhite,
    surfaceVariant = ObsidianElevated,
    onSurfaceVariant = SlateLight,
    surfaceContainerLowest = ObsidianVoid,
    surfaceContainerLow = ObsidianSurface,
    surfaceContainer = ObsidianElevated,
    surfaceContainerHigh = ObsidianCard,
    surfaceContainerHighest = ColorTokenSurfaceHighest,
    outline = HairlineBorder,
    outlineVariant = HairlineBorder,
    error = SignalRed,
    onError = BoneWhite,
    errorContainer = SignalRedSoft,
    onErrorContainer = SignalRed,
)

private val RawStackShapes = Shapes(
    extraSmall = RoundedCornerShape(6.dp),
    small = RoundedCornerShape(10.dp),
    medium = RoundedCornerShape(14.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp),
)

@Composable
fun RawStackHdrTheme(
    content: @Composable () -> Unit,
) {
    MaterialTheme(
        colorScheme = RawStackColorScheme,
        typography = AppTypography,
        shapes = RawStackShapes,
        content = content,
    )
}
