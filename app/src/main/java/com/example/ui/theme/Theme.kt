package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.unit.dp

private val NoiseBudsDarkColorScheme = darkColorScheme(
    primary = NoiseColors.Primary,
    onPrimary = NoiseColors.OnPrimary,
    primaryContainer = NoiseColors.SurfaceContainerHigh,
    onPrimaryContainer = NoiseColors.OnSurface,
    secondary = NoiseColors.Accent,
    onSecondary = NoiseColors.OnAccent,
    secondaryContainer = NoiseColors.SurfaceContainer,
    onSecondaryContainer = NoiseColors.OnSurface,
    tertiary = NoiseColors.OnSurfaceVariant,
    onTertiary = NoiseColors.Surface,
    background = NoiseColors.Surface,
    onBackground = NoiseColors.OnSurface,
    surface = NoiseColors.Surface,
    onSurface = NoiseColors.OnSurface,
    surfaceVariant = NoiseColors.SurfaceContainer,
    onSurfaceVariant = NoiseColors.OnSurfaceVariant,
    surfaceContainerLowest = NoiseColors.Surface,
    surfaceContainerLow = NoiseColors.SurfaceContainerLow,
    surfaceContainer = NoiseColors.SurfaceContainer,
    surfaceContainerHigh = NoiseColors.SurfaceContainerHigh,
    surfaceContainerHighest = NoiseColors.Primary,
    outline = NoiseColors.Outline,
    outlineVariant = NoiseColors.OutlineVariant
)

val NoiseShapes = Shapes(
    small = RoundedCornerShape(8.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
    extraLarge = RoundedCornerShape(20.dp)
)

@Composable
fun NoiseBudsTheme(
    content: @Composable () -> Unit
) {
    MaterialTheme(
        colorScheme = NoiseBudsDarkColorScheme,
        typography = NoiseTypography,
        shapes = NoiseShapes,
        content = content
    )
}
