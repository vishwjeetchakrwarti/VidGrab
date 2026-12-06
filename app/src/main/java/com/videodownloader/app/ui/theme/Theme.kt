package com.videodownloader.app.ui.theme

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color

@Immutable
data class ChipPalette(
    val neutralFill: Color = LightChipNeutralFill,
    val neutralText: Color = LightChipNeutralText,
    val primaryFill: Color = LightChipPrimaryFill,
    val primaryText: Color = LightChipPrimaryText,
    val successFill: Color = LightChipSuccessFill,
    val successText: Color = LightChipSuccessText,
    val warningFill: Color = LightChipWarningFill,
    val warningText: Color = LightChipWarningText,
    val errorFill: Color = LightChipErrorFill,
    val errorText: Color = LightChipErrorText,
)

val LocalActionGradient = staticCompositionLocalOf<Brush> { LightActionGradient }
val LocalIsDarkTheme = staticCompositionLocalOf { false }
val LocalChipPalette = staticCompositionLocalOf { ChipPalette() }

private val LightChipPalette = ChipPalette()
private val DarkChipPalette = ChipPalette(
    neutralFill = DarkChipNeutralFill,
    neutralText = DarkChipNeutralText,
    primaryFill = DarkChipPrimaryFill,
    primaryText = DarkChipPrimaryText,
    successFill = DarkChipSuccessFill,
    successText = DarkChipSuccessText,
    warningFill = DarkChipWarningFill,
    warningText = DarkChipWarningText,
    errorFill = DarkChipErrorFill,
    errorText = DarkChipErrorText,
)

private val LightColors = lightColorScheme(
    primary = LightPrimary,
    onPrimary = Color.White,
    primaryContainer = LightPrimaryContainer,
    onPrimaryContainer = LightOnPrimaryContainer,
    secondary = LightPrimary,
    onSecondary = Color.White,
    secondaryContainer = LightPrimaryContainer,
    onSecondaryContainer = LightOnPrimaryContainer,
    background = LightBackground,
    onBackground = LightOnSurface,
    surface = LightSurface,
    onSurface = LightOnSurface,
    surfaceVariant = LightSurfaceVariant,
    onSurfaceVariant = LightOnSurfaceVariant,
    outline = LightOutline,
    outlineVariant = LightOutline,
    error = LightError,
    onError = Color.White,
    errorContainer = LightErrorContainer,
    onErrorContainer = LightChipErrorText,
    inverseSurface = LightOnSurface,
    inverseOnSurface = LightSurface,
    surfaceContainer = LightSurface,
    surfaceContainerHigh = LightSurfaceVariant,
)

private val DarkColors = darkColorScheme(
    primary = DarkPrimary,
    onPrimary = Color(0xFF0D0C14),
    primaryContainer = DarkPrimaryContainer,
    onPrimaryContainer = DarkOnPrimaryContainer,
    secondary = DarkPrimary,
    onSecondary = Color(0xFF0D0C14),
    secondaryContainer = DarkPrimaryContainer,
    onSecondaryContainer = DarkOnPrimaryContainer,
    background = DarkBackground,
    onBackground = DarkOnSurface,
    surface = DarkSurface,
    onSurface = DarkOnSurface,
    surfaceVariant = DarkSurfaceVariant,
    onSurfaceVariant = DarkOnSurfaceVariant,
    outline = DarkOutline,
    outlineVariant = DarkOutline,
    error = DarkError,
    onError = Color(0xFF0D0C14),
    errorContainer = DarkErrorContainer,
    onErrorContainer = DarkChipErrorText,
    inverseSurface = DarkOnSurface,
    inverseOnSurface = DarkBackground,
    surfaceContainer = DarkSurface,
    surfaceContainerHigh = DarkSurfaceVariant,
)

@Composable
private fun animateThemeColors(target: ColorScheme): ColorScheme {
    val spec = tween<Color>(durationMillis = 250)
    val background by animateColorAsState(target.background, spec, label = "bg")
    val surface by animateColorAsState(target.surface, spec, label = "surface")
    val surfaceVariant by animateColorAsState(target.surfaceVariant, spec, label = "sv")
    val onSurface by animateColorAsState(target.onSurface, spec, label = "onSurface")
    val onSurfaceVariant by animateColorAsState(target.onSurfaceVariant, spec, label = "onSv")
    val primary by animateColorAsState(target.primary, spec, label = "primary")
    val primaryContainer by animateColorAsState(target.primaryContainer, spec, label = "pc")
    val outline by animateColorAsState(target.outline, spec, label = "outline")
    return target.copy(
        background = background,
        onBackground = onSurface,
        surface = surface,
        onSurface = onSurface,
        surfaceVariant = surfaceVariant,
        onSurfaceVariant = onSurfaceVariant,
        primary = primary,
        primaryContainer = primaryContainer,
        outline = outline,
        outlineVariant = outline,
    )
}

/**
 * VidGrab theme: Soft lavender/indigo palette with vibrant electric-indigo accent.
 * Light by default, manual toggle to Dark in Settings (250 ms cross-fade per Design §9).
 */
@Composable
fun VideoDownloaderTheme(darkTheme: Boolean, content: @Composable () -> Unit) {
    val gradient = if (darkTheme) DarkActionGradient else LightActionGradient
    val chips = if (darkTheme) DarkChipPalette else LightChipPalette
    val colors = animateThemeColors(if (darkTheme) DarkColors else LightColors)
    CompositionLocalProvider(
        LocalActionGradient provides gradient,
        LocalIsDarkTheme provides darkTheme,
        LocalChipPalette provides chips,
    ) {
        MaterialTheme(
            colorScheme = colors,
            typography = AppTypography,
            content = content,
        )
    }
}
