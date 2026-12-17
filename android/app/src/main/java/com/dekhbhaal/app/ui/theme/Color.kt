package com.dekhbhaal.app.ui.theme

import androidx.compose.ui.graphics.Color

/**
 * "Sunshine & Citrus" palette. Yellow is the brand accent, orange the secondary accent, teal the
 * calm balance colour. Most of every screen stays ivory and white; colour is used sparingly.
 * Emergency red is separate from the brand colours and is used only for real alerts.
 *
 * Each hue has four shades: Mist (card/badge fill), Base (brand colour), Deep (icons, outlines,
 * white-text surfaces), Ink (text on Mist).
 *
 * Contrast (WCAG 2.x, checked when the palette was chosen):
 *  - Charcoal on ivory 13.8:1; muted text on ivory 6.8:1
 *  - Charcoal on Sunshine base 9.4:1 (main buttons). White on yellow/orange FAILS: never use it.
 *  - White on Teal deep 5.8:1; white on alert red 6.5:1
 *  - Ink on its Mist: yellow 6.7, orange 7.0, teal 8.2, alert 10.2
 *  - Deep shades on their Mist ≥ 3.4:1 (icons); Sunshine deep used for outlines/selection
 * Re-check with the same script if any value below changes.
 */
internal object Citrus {
    // Sunshine (primary brand accent)
    val SunMist = Color(0xFFFDEFC2)
    val Sun = Color(0xFFF5C842)
    val SunDeep = Color(0xFF9A7200)
    val SunInk = Color(0xFF6B4E00)

    // Citrus (secondary accent)
    val OrangeMist = Color(0xFFFDE3CC)
    val Orange = Color(0xFFF28A35)
    val OrangeDeep = Color(0xFFB4560E)
    val OrangeInk = Color(0xFF7A3A0C)

    // Teal (balance; calm "all good" states)
    val TealMist = Color(0xFFDCEFF0)
    val Teal = Color(0xFF3D8790)
    val TealDeep = Color(0xFF2F6E76)
    val TealInk = Color(0xFF1E4A50)

    // Neutrals
    val Ivory = Color(0xFFFFF5E5)          // screen background
    val Card = Color(0xFFFFFFFF)           // cards and rows
    val Sand = Color(0xFFF3E7D3)           // quiet/neutral containers
    val SandLine = Color(0xFFEADCC4)       // hairlines, unselected card borders
    val Outline = Color(0xFF8C8274)        // control outlines (≥ 3:1 on ivory)
    val Charcoal = Color(0xFF2A2723)       // primary text
    val Muted = Color(0xFF5C554C)          // secondary text

    // Emergency red: only for real alerts on the caretaker phone. Not part of the brand palette.
    val AlertRed = Color(0xFFB3261E)
    val AlertMist = Color(0xFFFADBD8)
    val AlertInk = Color(0xFF5F1410)
}

/** Colour for selected radio buttons and selected-card borders (base yellow is too faint on white). */
val SelectionAccent: Color get() = Citrus.SunDeep

/**
 * Meaning of a status. Each tone has one fixed colour set, so a colour always means the same thing.
 * ALERT is reserved for emergencies shown to the caretaker; the shed phone never uses it.
 */
enum class StatusTone { GOOD, WARNING, ALERT, NEUTRAL }

data class ToneColors(val container: Color, val content: Color, val icon: Color)

fun toneColors(tone: StatusTone): ToneColors = when (tone) {
    StatusTone.GOOD -> ToneColors(Citrus.TealMist, Citrus.TealInk, Citrus.TealDeep)
    StatusTone.WARNING -> ToneColors(Citrus.OrangeMist, Citrus.OrangeInk, Citrus.OrangeDeep)
    StatusTone.ALERT -> ToneColors(Citrus.AlertMist, Citrus.AlertInk, Citrus.AlertRed)
    StatusTone.NEUTRAL -> ToneColors(Citrus.Sand, Citrus.Muted, Citrus.Muted)
}
