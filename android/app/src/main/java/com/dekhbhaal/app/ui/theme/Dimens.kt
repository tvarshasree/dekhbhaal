package com.dekhbhaal.app.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Shapes
import androidx.compose.ui.unit.dp

/** Spacing scale. Use these instead of one-off dp values so screens stay consistent. */
object Spacing {
    val xs = 4.dp
    val sm = 8.dp
    val md = 12.dp
    val lg = 16.dp
    val xl = 20.dp
    val xxl = 28.dp
}

/** Minimum height for every tappable control: well above the 48 dp guideline, for gloved or wet hands. */
val MinTouchTarget = 64.dp

/** Size of the round icon badges used in rows, cards and headers. */
val IconBadgeSize = 44.dp

/** Soft, rounded corners everywhere: rows 16, cards 20, hero cards 28. */
internal val DekhBhaalShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(16.dp),
    large = RoundedCornerShape(20.dp),
    extraLarge = RoundedCornerShape(28.dp),
)
