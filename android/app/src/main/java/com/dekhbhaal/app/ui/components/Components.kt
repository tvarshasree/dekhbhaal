package com.dekhbhaal.app.ui.components

import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import androidx.compose.material3.TextButton
import androidx.compose.material3.AlertDialog
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.interaction.InteractionSource
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.RadioButtonDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.ripple
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.colorResource
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.dekhbhaal.app.R
import com.dekhbhaal.app.ui.theme.DekhBhaalIcons
import com.dekhbhaal.app.ui.theme.IconBadgeSize
import com.dekhbhaal.app.ui.theme.MinTouchTarget
import com.dekhbhaal.app.ui.theme.SelectionAccent
import com.dekhbhaal.app.ui.theme.Spacing
import com.dekhbhaal.app.ui.theme.StatusTone
import com.dekhbhaal.app.ui.theme.toneColors

/* ---------- Motion ---------- */

private const val COLOR_ANIM_MS = 400

/** Phone font-size setting from which layouts switch to their roomier, stacked form. */
private const val LARGE_FONT_SCALE = 1.3f

// Debug labels for animation tooling (never shown to users).
private const val ANIM_PRESS_SCALE = "pressScale"
private const val ANIM_TONE_CONTAINER = "toneContainer"
private const val ANIM_TONE_CONTENT = "toneContent"
private const val ANIM_TONE_ICON = "toneIcon"
private const val ANIM_CHOICE_CONTAINER = "choiceContainer"
private const val ANIM_CHOICE_BORDER = "choiceBorder"
private const val ANIM_HERO_TEXT = "heroText"
private const val ANIM_ROW_VALUE = "rowValue"

/** Gentle press feedback: the control shrinks to 97 % while pressed. */
@Composable
private fun pressScaleOf(source: InteractionSource): Float {
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) 0.97f else 1f, label = ANIM_PRESS_SCALE)
    return scale
}

/** Status colours fade instead of jumping when a state changes (e.g. charging stops). */
@Composable
private fun animatedTone(tone: StatusTone): Triple<Color, Color, Color> {
    val target = toneColors(tone)
    val container by animateColorAsState(target.container, tween(COLOR_ANIM_MS), label = ANIM_TONE_CONTAINER)
    val content by animateColorAsState(target.content, tween(COLOR_ANIM_MS), label = ANIM_TONE_CONTENT)
    val icon by animateColorAsState(target.icon, tween(COLOR_ANIM_MS), label = ANIM_TONE_ICON)
    return Triple(container, content, icon)
}

/* ---------- Building blocks ---------- */

/** A line icon sitting in a soft round badge. */
@Composable
fun IconBadge(
    icon: ImageVector,
    container: Color,
    tint: Color,
    modifier: Modifier = Modifier,
    size: Dp = IconBadgeSize,
) {
    Box(
        modifier = modifier.size(size).clip(CircleShape).background(container),
        contentAlignment = Alignment.Center,
    ) {
        Icon(icon, contentDescription = null, tint = tint, modifier = Modifier.size(size * 0.56f))
    }
}

/** The DekhBhaal mark (a chick under a care arc) on its teal disc, same as the app icon. */
@Composable
fun BrandMark(modifier: Modifier = Modifier, size: Dp = 96.dp) {
    Box(
        modifier = modifier.size(size).clip(CircleShape).background(colorResource(R.color.ic_launcher_background)),
        contentAlignment = Alignment.Center,
    ) {
        // The launcher foreground is drawn on a 108-unit canvas with padding, so it fills the disc.
        Image(
            painter = painterResource(R.drawable.ic_launcher_foreground),
            contentDescription = null,
            modifier = Modifier.size(size * 1.35f),
        )
    }
}

@Composable
fun SectionHeader(text: String, modifier: Modifier = Modifier) {
    Text(
        text = text,
        style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier
            .padding(top = Spacing.sm, start = Spacing.xs)
            .semantics { heading() },
    )
}

/* ---------- Buttons ---------- */

/** The one main action on a screen. Sunshine yellow with charcoal text, full width, at least 64 dp tall. */
@Composable
fun BigButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    enabled: Boolean = true,
) {
    val source = remember { MutableInteractionSource() }
    val scale = pressScaleOf(source)
    Button(
        onClick = onClick,
        enabled = enabled,
        interactionSource = source,
        shape = MaterialTheme.shapes.large,
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = MinTouchTarget)
            .graphicsLayer { scaleX = scale; scaleY = scale },
    ) {
        Text(text = text, style = MaterialTheme.typography.labelLarge, textAlign = TextAlign.Center)
    }
}

/** Secondary outlined action button, full width, at least 64 dp tall. */
@Composable
fun SecondaryButton(
    text: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val source = remember { MutableInteractionSource() }
    val scale = pressScaleOf(source)
    OutlinedButton(
        onClick = onClick,
        interactionSource = source,
        shape = MaterialTheme.shapes.large,
        border = BorderStroke(1.5.dp, MaterialTheme.colorScheme.outline),
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = MinTouchTarget)
            .graphicsLayer { scaleX = scale; scaleY = scale },
    ) {
        Text(
            text = text,
            style = MaterialTheme.typography.labelLarge,
            color = MaterialTheme.colorScheme.onBackground,
            textAlign = TextAlign.Center,
        )
    }
}

/** A settings entry: icon, label and a chevron. The whole row is the touch target. */
@Composable
fun SettingsRow(
    text: String,
    icon: ImageVector,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val source = remember { MutableInteractionSource() }
    val scale = pressScaleOf(source)
    Surface(
        onClick = onClick,
        interactionSource = source,
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = modifier
            .fillMaxWidth()
            .graphicsLayer { scaleX = scale; scaleY = scale },
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = MinTouchTarget)
                .padding(horizontal = Spacing.lg, vertical = Spacing.sm),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.md),
        ) {
            // Orange is the secondary accent: used for small touches like settings icons.
            IconBadge(
                icon = icon,
                container = MaterialTheme.colorScheme.tertiaryContainer,
                tint = MaterialTheme.colorScheme.tertiary,
            )
            Text(text, style = MaterialTheme.typography.titleMedium, modifier = Modifier.weight(1f))
            Icon(
                DekhBhaalIcons.ChevronForward,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

/* ---------- Selection ---------- */

/** A large radio-style card. The whole card is the touch target. */
@Composable
fun ChoiceCard(
    title: String,
    selected: Boolean,
    onSelect: () -> Unit,
    modifier: Modifier = Modifier,
    description: String? = null,
    icon: ImageVector? = null,
) {
    val colors = MaterialTheme.colorScheme
    val source = remember { MutableInteractionSource() }
    val scale = pressScaleOf(source)
    val container by animateColorAsState(
        if (selected) colors.primaryContainer else colors.surfaceContainer, label = ANIM_CHOICE_CONTAINER,
    )
    val borderColor by animateColorAsState(
        if (selected) SelectionAccent else colors.outlineVariant, label = ANIM_CHOICE_BORDER,
    )
    Surface(
        shape = MaterialTheme.shapes.large,
        color = container,
        border = BorderStroke(if (selected) 2.5.dp else 1.dp, borderColor),
        modifier = modifier
            .fillMaxWidth()
            .graphicsLayer { scaleX = scale; scaleY = scale }
            .clip(MaterialTheme.shapes.large)
            .selectable(
                selected = selected,
                interactionSource = source,
                indication = ripple(),
                role = Role.RadioButton,
                onClick = onSelect,
            ),
    ) {
        // The min height lives on the Row so short labels are vertically centred in the card.
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = 80.dp)
                .padding(horizontal = Spacing.lg, vertical = Spacing.md),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.md),
        ) {
            RadioButton(
                selected = selected,
                onClick = null,
                colors = RadioButtonDefaults.colors(selectedColor = SelectionAccent, unselectedColor = colors.outline),
            )
            // Icon sits on the title line so the description keeps nearly the full card width
            // (matters at the largest font and display sizes).
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
                ) {
                    if (icon != null) {
                        IconBadge(
                            icon = icon,
                            container = if (selected) colors.surfaceContainerLowest else colors.primaryContainer,
                            tint = colors.onPrimaryContainer,
                            size = 40.dp,
                        )
                    }
                    Text(title, style = MaterialTheme.typography.titleMedium)
                }
                if (description != null) {
                    Text(description, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                }
            }
        }
    }
}

/* ---------- Status ---------- */

/**
 * The headline status at the top of a home screen: the one thing to understand in three seconds.
 * Colours fade and the text cross-fades when the state changes.
 */
@Composable
fun StatusHeroCard(
    title: String,
    message: String,
    tone: StatusTone,
    icon: ImageVector,
    modifier: Modifier = Modifier,
) {
    val (container, content, iconTint) = animatedTone(tone)
    Surface(
        shape = MaterialTheme.shapes.extraLarge,
        color = container,
        contentColor = content,
        modifier = modifier.fillMaxWidth(),
    ) {
        // At large font sizes the badge goes above the text so the headline keeps the full width
        // (otherwise long words such as "unavailable" break mid-word).
        val stacked = LocalDensity.current.fontScale >= LARGE_FONT_SCALE
        val badge = @Composable {
            IconBadge(icon = icon, container = MaterialTheme.colorScheme.surfaceContainerLowest, tint = iconTint, size = 56.dp)
        }
        val text = @Composable {
            AnimatedContent(
                targetState = title to message,
                transitionSpec = { fadeIn(tween(COLOR_ANIM_MS)) togetherWith fadeOut(tween(COLOR_ANIM_MS)) },
                label = ANIM_HERO_TEXT,
            ) { (t, m) ->
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    Text(t, style = MaterialTheme.typography.titleLarge)
                    Text(m, style = MaterialTheme.typography.bodyLarge)
                }
            }
        }
        if (stacked) {
            Column(Modifier.padding(Spacing.lg), verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
                badge(); text()
            }
        } else {
            Row(
                modifier = Modifier.padding(Spacing.xl),
                horizontalArrangement = Arrangement.spacedBy(Spacing.lg),
                verticalAlignment = Alignment.Top,
            ) { badge(); text() }
        }
    }
}

/**
 * One line of the status checklist: what is being checked, its current value, and a tone badge.
 * The value sits under the label (not beside it) so long Hindi text and large fonts never squeeze.
 */
@Composable
fun StatusRow(
    label: String,
    value: String,
    icon: ImageVector,
    tone: StatusTone,
    modifier: Modifier = Modifier,
) {
    val (badge, _, iconTint) = animatedTone(tone)
    Surface(
        shape = MaterialTheme.shapes.medium,
        color = MaterialTheme.colorScheme.surfaceContainer,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .heightIn(min = MinTouchTarget)
                .padding(horizontal = Spacing.lg, vertical = Spacing.md),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.md),
        ) {
            IconBadge(icon = icon, container = badge, tint = iconTint)
            Column(Modifier.weight(1f)) {
                Text(label, style = MaterialTheme.typography.titleMedium)
                AnimatedContent(
                    targetState = value,
                    transitionSpec = { fadeIn(tween(COLOR_ANIM_MS)) togetherWith fadeOut(tween(COLOR_ANIM_MS)) },
                    label = ANIM_ROW_VALUE,
                ) { v ->
                    Text(v, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
            }
        }
    }
}

/** A calm explanatory note (e.g. "this phone stays silent"). Never used for alerts. */
@Composable
fun NoteCard(
    title: String,
    message: String,
    icon: ImageVector,
    modifier: Modifier = Modifier,
) {
    val tone = toneColors(StatusTone.NEUTRAL)
    Surface(
        shape = MaterialTheme.shapes.large,
        color = tone.container,
        contentColor = tone.content,
        modifier = modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier.padding(Spacing.lg),
            horizontalArrangement = Arrangement.spacedBy(Spacing.md),
            verticalAlignment = Alignment.Top,
        ) {
            IconBadge(icon = icon, container = MaterialTheme.colorScheme.surfaceContainer, tint = tone.icon)
            Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(message, style = MaterialTheme.typography.bodyMedium)
            }
        }
    }
}

/** A toned card with one primary and optional secondary action (e.g., permission or battery prompt). */
@Composable
fun ActionCard(
    title: String,
    message: String,
    tone: StatusTone,
    icon: ImageVector,
    primaryLabel: String,
    onPrimaryClick: () -> Unit,
    modifier: Modifier = Modifier,
    secondaryLabel: String? = null,
    onSecondaryClick: (() -> Unit)? = null,
) {
    val (container, content, iconTint) = animatedTone(tone)
    Surface(
        shape = MaterialTheme.shapes.large,
        color = container,
        contentColor = content,
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(
            modifier = Modifier.padding(Spacing.lg),
            verticalArrangement = Arrangement.spacedBy(Spacing.md),
        ) {
            Row(
                horizontalArrangement = Arrangement.spacedBy(Spacing.md),
                verticalAlignment = Alignment.Top,
            ) {
                IconBadge(icon = icon, container = MaterialTheme.colorScheme.surfaceContainerLowest, tint = iconTint)
                Column(verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
                    Text(title, style = MaterialTheme.typography.titleMedium)
                    Text(message, style = MaterialTheme.typography.bodyMedium)
                }
            }
            BigButton(text = primaryLabel, onClick = onPrimaryClick)
            if (secondaryLabel != null && onSecondaryClick != null) {
                SecondaryButton(text = secondaryLabel, onClick = onSecondaryClick)
            }
        }
    }
}

/** Asks before an action that would leave the shed unwatched. */
@Composable
fun LogOutRow(message: String, onLogOut: () -> Unit) {
    var confirming by remember { mutableStateOf(false) }
    SettingsRow(stringResource(R.string.action_log_out), DekhBhaalIcons.Swap, { confirming = true })
    if (confirming) {
        ConfirmDialog(
            title = stringResource(R.string.log_out_title),
            message = message,
            confirmLabel = stringResource(R.string.action_log_out),
            dismissLabel = stringResource(R.string.log_out_cancel),
            onConfirm = {
                confirming = false
                onLogOut()
            },
            onDismiss = { confirming = false },
        )
    }
}

@Composable
fun ConfirmDialog(
    title: String,
    message: String,
    confirmLabel: String,
    dismissLabel: String,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(title) },
        text = { Text(message) },
        confirmButton = { TextButton(onClick = onConfirm) { Text(confirmLabel) } },
        dismissButton = { TextButton(onClick = onDismiss) { Text(dismissLabel) } },
    )
}
