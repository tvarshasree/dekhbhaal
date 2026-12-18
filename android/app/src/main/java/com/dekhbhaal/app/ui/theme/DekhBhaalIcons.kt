package com.dekhbhaal.app.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.graphics.vector.PathBuilder
import androidx.compose.ui.graphics.vector.path
import androidx.compose.ui.unit.dp

/**
 * DekhBhaal's own line icons: 24 × 24 grid, one 1.9-unit stroke, round caps and joins.
 * Drawn in code so the app needs no icon library and every icon shares the same style.
 * Colour comes from the Icon tint.
 */
object DekhBhaalIcons {

    private const val STROKE = 1.9f

    private fun lineIcon(name: String, autoMirror: Boolean = false, draw: PathBuilder.() -> Unit): ImageVector =
        ImageVector.Builder(
            name = name,
            defaultWidth = 24.dp,
            defaultHeight = 24.dp,
            viewportWidth = 24f,
            viewportHeight = 24f,
            autoMirror = autoMirror,
        ).path(
            fill = null,
            stroke = SolidColor(Color.Black),
            strokeLineWidth = STROKE,
            strokeLineCap = StrokeCap.Round,
            strokeLineJoin = StrokeJoin.Round,
            pathBuilder = draw,
        ).build()

    /** Full circle of radius [r] around ([cx], [cy]). */
    private fun PathBuilder.circle(cx: Float, cy: Float, r: Float) {
        moveTo(cx - r, cy)
        arcTo(r, r, 0f, isMoreThanHalf = false, isPositiveArc = true, x1 = cx + r, y1 = cy)
        arcTo(r, r, 0f, isMoreThanHalf = false, isPositiveArc = true, x1 = cx - r, y1 = cy)
    }

    /** A dot drawn as a zero-length round-capped line. */
    private fun PathBuilder.dot(x: Float, y: Float) {
        moveTo(x, y); lineTo(x + 0.01f, y)
    }

    /** Poultry shed: pitched roof, walls, door. */
    val Shed = lineIcon("Shed") {
        moveTo(3f, 11f); lineTo(12f, 4f); lineTo(21f, 11f)
        moveTo(5.5f, 9.2f); verticalLineTo(20f); horizontalLineTo(18.5f); verticalLineTo(9.2f)
        moveTo(10f, 20f); verticalLineTo(14.5f); horizontalLineTo(14f); verticalLineTo(20f)
    }

    /** Caretaker: bell. */
    val Bell = lineIcon("Bell") {
        moveTo(6f, 16.5f); verticalLineTo(11f)
        arcTo(6f, 6f, 0f, isMoreThanHalf = false, isPositiveArc = true, x1 = 18f, y1 = 11f)
        verticalLineTo(16.5f); lineTo(19.5f, 18.5f); horizontalLineTo(4.5f); close()
        moveTo(10f, 21.2f); horizontalLineTo(14f)
    }

    /** Charging. */
    val Bolt = lineIcon("Bolt") {
        moveTo(13.5f, 3f); lineTo(6f, 13.5f); horizontalLineTo(11.5f); lineTo(10.5f, 21f)
        lineTo(18f, 10.5f); horizontalLineTo(12.5f); close()
    }

    /** Internet. */
    val Wifi = lineIcon("Wifi") {
        moveTo(3.8f, 9.6f); quadTo(12f, 2.8f, 20.2f, 9.6f)
        moveTo(6.9f, 13f); quadTo(12f, 8.8f, 17.1f, 13f)
        moveTo(9.9f, 16.3f); quadTo(12f, 14.7f, 14.1f, 16.3f)
        dot(12f, 19.6f)
    }

    /** Sync: two curved arrows. */
    val Sync = lineIcon("Sync") {
        moveTo(5f, 12f)
        arcTo(7f, 7f, 0f, isMoreThanHalf = false, isPositiveArc = true, x1 = 17.4f, y1 = 7.6f)
        moveTo(17.8f, 3.6f); verticalLineTo(7.8f); horizontalLineTo(13.6f)
        moveTo(19f, 12f)
        arcTo(7f, 7f, 0f, isMoreThanHalf = false, isPositiveArc = true, x1 = 6.6f, y1 = 16.4f)
        moveTo(6.2f, 20.4f); verticalLineTo(16.2f); horizontalLineTo(10.4f)
    }

    /** Silent speaker: this phone never rings. */
    val Silent = lineIcon("Silent") {
        moveTo(4f, 9.5f); horizontalLineTo(7.5f); lineTo(12f, 5.5f); verticalLineTo(18.5f)
        lineTo(7.5f, 14.5f); horizontalLineTo(4f); close()
        moveTo(16f, 9.8f); lineTo(20.2f, 14f)
        moveTo(20.2f, 9.8f); lineTo(16f, 14f)
    }

    /** Needs attention: rounded triangle with "!". */
    val Attention = lineIcon("Attention") {
        moveTo(12f, 4f); lineTo(21f, 19.5f); horizontalLineTo(3f); close()
        moveTo(12f, 10f); verticalLineTo(14f)
        dot(12f, 16.9f)
    }

    /** Waiting / starts later: clock. */
    val Clock = lineIcon("Clock") {
        circle(12f, 12f, 8.5f)
        moveTo(12f, 7.5f); verticalLineTo(12f); lineTo(15f, 14f)
    }

    /** A phone handset (the shed phone, seen from the caretaker side). */
    val Phone = lineIcon("Phone") {
        moveTo(8.5f, 3f); horizontalLineTo(15.5f)
        quadTo(17.5f, 3f, 17.5f, 5f); verticalLineTo(19f)
        quadTo(17.5f, 21f, 15.5f, 21f); horizontalLineTo(8.5f)
        quadTo(6.5f, 21f, 6.5f, 19f); verticalLineTo(5f)
        quadTo(6.5f, 3f, 8.5f, 3f); close()
        moveTo(11f, 18f); horizontalLineTo(13f)
    }

    /** Language: globe. */
    val Language = lineIcon("Language") {
        circle(12f, 12f, 8.5f)
        moveTo(3.5f, 12f); horizontalLineTo(20.5f)
        moveTo(12f, 3.5f); curveTo(8.6f, 7.5f, 8.6f, 16.5f, 12f, 20.5f)
        moveTo(12f, 3.5f); curveTo(15.4f, 7.5f, 15.4f, 16.5f, 12f, 20.5f)
    }

    /** Change role: two opposite arrows. */
    val Swap = lineIcon("Swap") {
        moveTo(5f, 8f); horizontalLineTo(19f); moveTo(15.5f, 4.5f); lineTo(19f, 8f); lineTo(15.5f, 11.5f)
        moveTo(19f, 16f); horizontalLineTo(5f); moveTo(8.5f, 12.5f); lineTo(5f, 16f); lineTo(8.5f, 19.5f)
    }

    val ChevronForward = lineIcon("ChevronForward", autoMirror = true) {
        moveTo(9.5f, 5.5f); lineTo(16f, 12f); lineTo(9.5f, 18.5f)
    }

    val Back = lineIcon("Back", autoMirror = true) {
        moveTo(19.5f, 12f); horizontalLineTo(4.5f)
        moveTo(10.5f, 6f); lineTo(4.5f, 12f); lineTo(10.5f, 18f)
    }

    /** Checkmark: all good / completed item. */
    val Check = lineIcon("Check") {
        moveTo(4.5f, 12.5f); lineTo(9.5f, 17.5f); lineTo(19.5f, 6.5f)
    }

    /** Battery: battery-optimization status. */
    val Battery = lineIcon("Battery") {
        moveTo(5f, 7.5f); horizontalLineTo(17.5f); verticalLineTo(16.5f); horizontalLineTo(5f); close()
        moveTo(19.5f, 10f); verticalLineTo(14f)
        moveTo(8.5f, 10.5f); verticalLineTo(13.5f)
        moveTo(12f, 10.5f); verticalLineTo(13.5f)
    }

    /** Checklist: setup guide. */
    val Checklist = lineIcon("Checklist") {
        moveTo(9.5f, 7f); horizontalLineTo(19.5f)
        moveTo(9.5f, 12f); horizontalLineTo(19.5f)
        moveTo(9.5f, 17f); horizontalLineTo(19.5f)
        dot(5f, 7f)
        dot(5f, 12f)
        dot(5f, 17f)
    }

    /** Lock / unlock reminder after reboot. */
    val Lock = lineIcon("Lock") {
        moveTo(6f, 11f); horizontalLineTo(18f); verticalLineTo(20f); horizontalLineTo(6f); close()
        moveTo(8.5f, 11f); verticalLineTo(7.5f)
        arcTo(3.5f, 3.5f, 0f, isMoreThanHalf = false, isPositiveArc = true, x1 = 15.5f, y1 = 7.5f)
        verticalLineTo(11f)
    }
}
