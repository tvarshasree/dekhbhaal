package com.dekhbhaal.app.setup

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import com.dekhbhaal.app.R
import com.dekhbhaal.app.core.AppLanguage
import com.dekhbhaal.app.ui.components.BigButton
import com.dekhbhaal.app.ui.components.BrandMark
import com.dekhbhaal.app.ui.components.ChoiceCard
import com.dekhbhaal.app.ui.components.ScreenScaffold
import com.dekhbhaal.app.ui.theme.Spacing

/**
 * Language screen. Each language is shown in its own script so a user who can't read the
 * current language can still find theirs. On first launch (no back arrow) it also welcomes the
 * user with the DekhBhaal mark.
 */
@Composable
fun LanguageScreen(
    initial: AppLanguage?,
    onBack: (() -> Unit)?,
    onConfirm: (AppLanguage) -> Unit,
) {
    var selected by rememberSaveable { mutableStateOf(initial) }
    val firstRun = onBack == null

    ScreenScaffold(
        title = stringResource(R.string.language_title),
        onBack = onBack,
        bottomAction = {
            BigButton(
                text = stringResource(R.string.action_continue),
                enabled = selected != null,
                onClick = { selected?.let(onConfirm) },
            )
        },
    ) {
        if (firstRun) {
            Column(
                modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.sm),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(Spacing.sm),
            ) {
                BrandMark()
                Text(
                    stringResource(R.string.app_name),
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.secondary,
                )
                Text(
                    stringResource(R.string.brand_tagline),
                    style = MaterialTheme.typography.bodyLarge,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    textAlign = TextAlign.Center,
                )
            }
        }
        Text(
            stringResource(R.string.language_subtitle),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
            ChoiceCard(
                title = stringResource(R.string.language_name_hindi),
                selected = selected == AppLanguage.HINDI,
                onSelect = { selected = AppLanguage.HINDI },
            )
            ChoiceCard(
                title = stringResource(R.string.language_name_english),
                selected = selected == AppLanguage.ENGLISH,
                onSelect = { selected = AppLanguage.ENGLISH },
            )
        }
    }
}
