package com.dekhbhaal.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

/**
 * Material 3 colour roles mapped onto the Sunshine & Citrus palette.
 *  - primary   = Sunshine yellow (main buttons, with charcoal text)
 *  - secondary = Teal deep (calm/good states; safe for white text)
 *  - tertiary  = Orange deep (small accents such as settings icons)
 * Light only: the app is used outdoors and in sheds, where a light screen is easiest to read.
 */
private val colors = lightColorScheme(
    primary = Citrus.Sun,
    onPrimary = Citrus.Charcoal,
    primaryContainer = Citrus.SunMist,
    onPrimaryContainer = Citrus.SunInk,
    secondary = Citrus.TealDeep,
    onSecondary = Color.White,
    secondaryContainer = Citrus.TealMist,
    onSecondaryContainer = Citrus.TealInk,
    tertiary = Citrus.OrangeDeep,
    onTertiary = Color.White,
    tertiaryContainer = Citrus.OrangeMist,
    onTertiaryContainer = Citrus.OrangeInk,
    background = Citrus.Ivory,
    onBackground = Citrus.Charcoal,
    surface = Citrus.Ivory,
    onSurface = Citrus.Charcoal,
    surfaceVariant = Citrus.Sand,
    onSurfaceVariant = Citrus.Muted,
    surfaceContainerLowest = Citrus.Card,
    surfaceContainerLow = Citrus.Card,
    surfaceContainer = Citrus.Card,
    surfaceContainerHigh = Citrus.Sand,
    surfaceContainerHighest = Citrus.Sand,
    outline = Citrus.Outline,
    outlineVariant = Citrus.SandLine,
    error = Citrus.AlertRed,
    onError = Color.White,
    errorContainer = Citrus.AlertMist,
    onErrorContainer = Citrus.AlertInk,
)

@Composable
fun DekhBhaalTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = colors,
        typography = DekhBhaalTypography,
        shapes = DekhBhaalShapes,
        content = content,
    )
}
