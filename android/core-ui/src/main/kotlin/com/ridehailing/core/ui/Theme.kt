package com.ridehailing.core.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/**
 * Mono theme (ux-overhaul, board-13): one greyscale ramp for both actor modes — the mode
 * no longer changes the palette (status lives in labels/weight/icons, not color). Dark
 * mode is the inverted ramp (black surfaces, white ink). Manrope carries every style and
 * shapes follow the board radii (sheet 32 / card 20 / button+chip 18 / control 14).
 */
private object MonoLight {
    val bg = Mono.ColorToken.bg
    val surface = Mono.ColorToken.surface
    val surface2 = Mono.ColorToken.surface2
    val line = Mono.ColorToken.line
    val ink = Mono.ColorToken.ink
    val muted = Mono.ColorToken.muted
    val primary = Mono.ColorToken.black
    val onPrimary = Mono.ColorToken.white
    val grey800 = Mono.ColorToken.grey800
    val black = Mono.ColorToken.black
    val white = Mono.ColorToken.white
}

private object MonoDark {
    val bg = Mono.ColorToken.bgDark
    val surface = Mono.ColorToken.surfaceDark
    val surface2 = Mono.ColorToken.surface2Dark
    val line = Mono.ColorToken.lineDark
    val ink = Mono.ColorToken.inkDark
    val muted = Mono.ColorToken.mutedDark
    val primary = Mono.ColorToken.white
    val onPrimary = Mono.ColorToken.bgDark
    val grey800 = Mono.ColorToken.grey800Dark
}

private fun monoLightScheme() = lightColorScheme(
    primary = MonoLight.primary,
    onPrimary = MonoLight.onPrimary,
    primaryContainer = MonoLight.surface2,
    onPrimaryContainer = MonoLight.ink,
    secondary = MonoLight.surface2,
    onSecondary = MonoLight.ink,
    secondaryContainer = MonoLight.surface2,
    onSecondaryContainer = MonoLight.ink,
    tertiary = MonoLight.grey800,
    onTertiary = MonoLight.white,
    background = MonoLight.bg,
    onBackground = MonoLight.ink,
    surface = MonoLight.surface,
    onSurface = MonoLight.ink,
    surfaceVariant = MonoLight.surface2,
    onSurfaceVariant = MonoLight.muted,
    surfaceTint = Color.Transparent,
    inverseSurface = MonoLight.ink,
    inverseOnSurface = MonoLight.bg,
    outline = MonoLight.muted,
    outlineVariant = MonoLight.line,
    error = MonoLight.primary,
    onError = MonoLight.onPrimary,
    errorContainer = MonoLight.surface2,
    onErrorContainer = MonoLight.ink,
    scrim = MonoLight.black,
)

private fun monoDarkScheme() = darkColorScheme(
    primary = MonoDark.primary,
    onPrimary = MonoDark.onPrimary,
    primaryContainer = MonoDark.surface2,
    onPrimaryContainer = MonoDark.ink,
    secondary = MonoDark.surface2,
    onSecondary = MonoDark.ink,
    secondaryContainer = MonoDark.surface2,
    onSecondaryContainer = MonoDark.ink,
    tertiary = MonoDark.grey800,
    onTertiary = MonoDark.bg,
    background = MonoDark.bg,
    onBackground = MonoDark.ink,
    surface = MonoDark.surface,
    onSurface = MonoDark.ink,
    surfaceVariant = MonoDark.surface2,
    onSurfaceVariant = MonoDark.muted,
    surfaceTint = Color.Transparent,
    inverseSurface = MonoDark.ink,
    inverseOnSurface = MonoDark.bg,
    outline = MonoDark.muted,
    outlineVariant = MonoDark.line,
    error = MonoDark.primary,
    onError = MonoDark.onPrimary,
    errorContainer = MonoDark.surface2,
    onErrorContainer = MonoDark.ink,
    scrim = MonoDark.primary,
)

/** Board radii: sheet 32 / card 20 / button+chip 18 / control 14. */
val MonoShapes = Shapes(
    extraSmall = RoundedCornerShape(Mono.Radius.control.dp),
    small = RoundedCornerShape(Mono.Radius.button.dp),
    medium = RoundedCornerShape(Mono.Radius.card.dp),
    large = RoundedCornerShape(Mono.Radius.sheet.dp),
    extraLarge = RoundedCornerShape(Mono.Radius.sheet.dp),
)

/**
 * App theme (ux-overhaul). The [mode] parameter stays in the signature because both
 * MainActivity shells pass it (and future mode-specific copy may key off it), but the
 * mono palette is deliberately mode-independent: one design language, two apps.
 */
@Composable
fun RideHailingTheme(
    mode: AppMode,
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit,
) {
    val colors = if (darkTheme) monoDarkScheme() else monoLightScheme()
    MaterialTheme(
        colorScheme = colors,
        typography = MonoTypography,
        shapes = MonoShapes,
        content = content,
    )
}

/** Marker so unit tests pin the palette revision without touching Compose. */
object ThemeVersion {
    const val SCHEMA: Int = 3
}
