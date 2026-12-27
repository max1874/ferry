package com.max1874.ferry

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.compositeOver

/**
 * App-owned surfaces shared with the Web/iOS palette; native controls keep Material roles.
 * Canonical role/usage documentation: docs/design-system.md at the repository root.
 */
@Immutable
internal data class FerryColors(
    val canvas: Color,
    val navigation: Color,
    val panel: Color,
    val inset: Color,
    val input: Color,
    val elevated: Color,
    val hover: Color,
    val selected: Color,
    val outgoing: Color,
    val divider: Color,
    val outline: Color,
    val text: Color,
    val secondaryText: Color,
    val accent: Color,
    val onAccent: Color,
    val error: Color,
    val warning: Color,
) {
    // The subtle accent fill keeps Clear all above 4.5:1 in light mode, including the composite.
    val queue: Color get() = accent.copy(alpha = .06f).compositeOver(canvas)
    // The queue is a labeled container, not an input: its boundary is decorative.
    val queueOutline: Color get() = divider
}

/** Buttons over a photo, the same in either appearance: solid, so they hold over any image. */
internal val viewerControl = Color(0xFF3E3F44)
internal val viewerControlPressed = Color(0xFF57585E)

private val lightColors = FerryColors(
    canvas = Color(0xFFF5F5F7),
    navigation = Color(0xFFEBECEF),
    panel = Color(0xFFFFFFFF),
    inset = Color(0xFFF8F8FA),
    input = Color(0xFFFFFFFF),
    elevated = Color(0xFFFFFFFF),
    hover = Color(0xFFE2E4E9),
    selected = Color(0xFFCDD7E8),
    outgoing = Color(0xFFE9EDF5),
    divider = Color(0xFFDFE1E5),
    outline = Color(0xFF7B8089),
    text = Color(0xFF22252B),
    secondaryText = Color(0xFF535B67),
    accent = Color(0xFF0057AD),
    onAccent = Color(0xFFFFFFFF),
    error = Color(0xFFB42318),
    warning = Color(0xFF805000),
)

private val darkColors = FerryColors(
    canvas = Color(0xFF18191C),
    navigation = Color(0xFF131416),
    panel = Color(0xFF222428),
    inset = Color(0xFF1D1F23),
    input = Color(0xFF151619),
    elevated = Color(0xFF2B2D32),
    hover = Color(0xFF34363C),
    selected = Color(0xFF363B49),
    outgoing = Color(0xFF292E39),
    divider = Color(0xFF36383D),
    outline = Color(0xFF7B7F89),
    text = Color(0xFFF1F2F4),
    secondaryText = Color(0xFFB8BDC7),
    accent = Color(0xFF9DBBEA),
    onAccent = Color(0xFF072D55),
    error = Color(0xFFFFB4AB),
    warning = Color(0xFFFFD083),
)

/** Define every Material3 role so its default palette cannot introduce unrelated tinted surfaces. */
private fun FerryColors.materialScheme(inverse: FerryColors) = ColorScheme(
    primary = accent,
    onPrimary = onAccent,
    primaryContainer = selected,
    onPrimaryContainer = text,
    inversePrimary = inverse.accent,
    secondary = secondaryText,
    onSecondary = input,
    secondaryContainer = selected,
    onSecondaryContainer = text,
    tertiary = accent,
    onTertiary = onAccent,
    tertiaryContainer = outgoing,
    onTertiaryContainer = text,
    background = canvas,
    onBackground = text,
    surface = panel,
    onSurface = text,
    surfaceVariant = inset,
    onSurfaceVariant = secondaryText,
    // Elevation uses the explicit neutral surface levels rather than adding a second accent tint.
    surfaceTint = panel,
    inverseSurface = inverse.panel,
    inverseOnSurface = inverse.text,
    error = error,
    onError = input,
    errorContainer = error.copy(alpha = .12f).compositeOver(panel),
    onErrorContainer = error,
    outline = outline,
    outlineVariant = divider,
    scrim = Color.Black,
    surfaceBright = elevated,
    surfaceDim = navigation,
    surfaceContainer = elevated, // Material3 menus request this role.
    surfaceContainerHigh = elevated,
    surfaceContainerHighest = hover,
    surfaceContainerLow = inset,
    surfaceContainerLowest = input,
    // Fixed roles deliberately retain the same light pair when a native component requests them.
    primaryFixed = lightColors.outgoing,
    primaryFixedDim = lightColors.selected,
    onPrimaryFixed = lightColors.text,
    onPrimaryFixedVariant = lightColors.secondaryText,
    secondaryFixed = lightColors.inset,
    secondaryFixedDim = lightColors.hover,
    onSecondaryFixed = lightColors.text,
    onSecondaryFixedVariant = lightColors.secondaryText,
    tertiaryFixed = lightColors.outgoing,
    tertiaryFixedDim = lightColors.selected,
    onTertiaryFixed = lightColors.text,
    onTertiaryFixedVariant = lightColors.secondaryText,
)

private val lightScheme = lightColors.materialScheme(darkColors)
private val darkScheme = darkColors.materialScheme(lightColors)
// Keep Material3's type scale and shape roles explicit at the same production entry point.
private val ferryTypography = Typography()
private val ferryShapes = Shapes()

internal fun ferryColors(darkTheme: Boolean): FerryColors = if (darkTheme) darkColors else lightColors
internal fun ferryColorScheme(darkTheme: Boolean): ColorScheme = if (darkTheme) darkScheme else lightScheme

internal val LocalFerryColors = staticCompositionLocalOf { lightColors }

/** A stable provider: changing appearance recomposes the existing content, including its editor. */
@Composable
internal fun FerryTheme(darkTheme: Boolean = isSystemInDarkTheme(), content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalFerryColors provides ferryColors(darkTheme)) {
        MaterialTheme(colorScheme = ferryColorScheme(darkTheme), typography = ferryTypography,
            shapes = ferryShapes, content = content)
    }
}
