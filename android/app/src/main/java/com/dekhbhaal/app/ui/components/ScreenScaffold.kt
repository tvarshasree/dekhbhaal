package com.dekhbhaal.app.ui.components

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import com.dekhbhaal.app.R
import com.dekhbhaal.app.ui.theme.DekhBhaalIcons
import com.dekhbhaal.app.ui.theme.MinTouchTarget
import com.dekhbhaal.app.ui.theme.Spacing

/**
 * Common screen frame: a calm title bar on the page colour (optional back arrow and icon badge),
 * a scrollable body that works at the largest font size, and an optional main action pinned
 * above the gesture bar.
 */
@Composable
fun ScreenScaffold(
    title: String,
    onBack: (() -> Unit)? = null,
    headerIcon: ImageVector? = null,
    onTitleClick: (() -> Unit)? = null,
    titleClickLabel: String? = null,
    bottomAction: (@Composable () -> Unit)? = null,
    content: @Composable ColumnScope.() -> Unit,
) {
    Scaffold(
        containerColor = MaterialTheme.colorScheme.background,
        topBar = {
            TitleBar(
                title = title,
                onBack = onBack,
                headerIcon = headerIcon,
                onTitleClick = onTitleClick,
                titleClickLabel = titleClickLabel,
            )
        },
        bottomBar = {
            if (bottomAction != null) {
                // Edge-to-edge: keep the primary button clear of the gesture/navigation bar.
                Column(
                    Modifier
                        .navigationBarsPadding()
                        .padding(horizontal = Spacing.xl, vertical = Spacing.lg),
                ) { bottomAction() }
            }
        },
    ) { inner ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(inner)
                .verticalScroll(rememberScrollState())
                .padding(horizontal = Spacing.xl, vertical = Spacing.sm)
                .padding(bottom = Spacing.xl),
            verticalArrangement = Arrangement.spacedBy(Spacing.md),
            content = content,
        )
    }
}

@Composable
private fun TitleBar(
    title: String,
    onBack: (() -> Unit)?,
    headerIcon: ImageVector?,
    onTitleClick: (() -> Unit)? = null,
    titleClickLabel: String? = null,
) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding()
            .let { base ->
                if (onBack == null && onTitleClick != null) {
                    base.clickable(
                        role = Role.Button,
                        onClickLabel = titleClickLabel,
                        onClick = onTitleClick,
                    )
                } else {
                    base
                }
            }
            .heightIn(min = MinTouchTarget + Spacing.lg)
            .padding(
                start = if (onBack != null) Spacing.sm else Spacing.xl,
                end = Spacing.xl,
                top = Spacing.sm,
                bottom = Spacing.sm,
            ),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.md),
    ) {
        if (onBack != null) {
            IconButton(onClick = onBack, modifier = Modifier.size(56.dp)) {
                Icon(
                    DekhBhaalIcons.Back,
                    contentDescription = stringResource(R.string.action_back),
                    tint = MaterialTheme.colorScheme.onBackground,
                    modifier = Modifier.size(28.dp),
                )
            }
        }
        val contentRowModifier = Modifier
            .weight(1f)
            .let { base ->
                if (onBack != null && onTitleClick != null) {
                    base.clickable(
                        role = Role.Button,
                        onClickLabel = titleClickLabel,
                        onClick = onTitleClick,
                    )
                } else {
                    base
                }
            }
        Row(
            modifier = contentRowModifier,
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.md),
        ) {
            if (headerIcon != null) {
                IconBadge(
                    icon = headerIcon,
                    container = MaterialTheme.colorScheme.primaryContainer,
                    tint = MaterialTheme.colorScheme.onPrimaryContainer,
                    size = 52.dp,
                )
            }
            Text(
                text = title,
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onBackground,
                modifier = Modifier.semantics { heading() },
            )
        }
    }
}
