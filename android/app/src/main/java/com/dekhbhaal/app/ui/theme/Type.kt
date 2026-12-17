package com.dekhbhaal.app.ui.theme

import androidx.compose.material3.Typography
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.Hyphens
import androidx.compose.ui.text.style.LineBreak
import androidx.compose.ui.unit.sp

/**
 * The one place the app's font is chosen. Today this is the phone's own font (Roboto for
 * English, Noto Sans Devanagari for Hindi). To switch to a bundled font such as Hind, put the
 * files in res/font and change only this value.
 */
val DekhBhaalFontFamily: FontFamily = FontFamily.Default

private fun style(size: Int, line: Int, weight: FontWeight = FontWeight.Normal, hyphenate: Boolean = false) =
    TextStyle(
        fontFamily = DekhBhaalFontFamily,
        fontSize = size.sp,
        lineHeight = line.sp,
        fontWeight = weight,
        // Headings only: at the largest font sizes a long English word may not fit a line, so it is
        // hyphenated ("unavail-able") instead of broken at an arbitrary letter. Body text is never
        // hyphenated, because split words are harder to read for less confident readers.
        hyphens = if (hyphenate) Hyphens.Auto else Hyphens.None,
        lineBreak = if (hyphenate) LineBreak.Heading else LineBreak.Paragraph,
    )

/**
 * Large, calm type. All sizes are in sp so they follow the phone's font-size setting.
 * Line heights are ~1.45× because Devanagari needs room above and below for matras.
 */
internal val DekhBhaalTypography = Typography(
    displaySmall = style(36, 46, FontWeight.SemiBold, hyphenate = true),          // big numbers (future: counts, times)
    headlineMedium = style(28, 38, FontWeight.SemiBold, hyphenate = true),        // app name on the welcome screen
    headlineSmall = style(25, 35, FontWeight.SemiBold, hyphenate = true),         // screen titles
    titleLarge = style(22, 32, FontWeight.SemiBold, hyphenate = true),            // main status headline
    titleMedium = style(20, 29, FontWeight.Medium, hyphenate = true),             // card and row titles
    bodyLarge = style(19, 28),                                  // main body text
    bodyMedium = style(17, 25),                                 // row values, descriptions
    labelLarge = style(20, 28, FontWeight.SemiBold),            // buttons
    labelMedium = style(16, 22, FontWeight.Medium),             // section headings
)
