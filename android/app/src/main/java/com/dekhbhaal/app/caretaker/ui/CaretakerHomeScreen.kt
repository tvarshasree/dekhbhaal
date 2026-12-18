package com.dekhbhaal.app.caretaker.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.dekhbhaal.app.R
import com.dekhbhaal.app.ui.components.ScreenScaffold
import com.dekhbhaal.app.ui.components.SectionHeader
import com.dekhbhaal.app.ui.components.SettingsRow
import com.dekhbhaal.app.ui.components.StatusHeroCard
import com.dekhbhaal.app.ui.components.StatusRow
import com.dekhbhaal.app.ui.theme.DekhBhaalIcons
import com.dekhbhaal.app.ui.theme.StatusTone

/**
 * Caretaker home. Layout: headline status (later: the alert card with "I'm handling it") →
 * status checklist → settings. Joining a shed and receiving alerts arrive in P0-6/P0-7; until
 * then each checklist row says it starts after joining (no made-up values).
 */
@Composable
fun CaretakerHomeScreen(
    onChangeLanguage: () -> Unit,
    onChangeRole: () -> Unit,
) {
    val afterJoining = stringResource(R.string.status_value_after_joining)
    ScreenScaffold(title = stringResource(R.string.home_caretaker_title), headerIcon = DekhBhaalIcons.Bell) {
        StatusHeroCard(
            title = stringResource(R.string.home_caretaker_not_joined_title),
            message = stringResource(R.string.home_caretaker_not_joined_message),
            tone = StatusTone.WARNING,
            icon = DekhBhaalIcons.Attention,
        )

        SectionHeader(stringResource(R.string.section_status))
        StatusRow(stringResource(R.string.status_label_shed_phone), afterJoining, DekhBhaalIcons.Phone, StatusTone.NEUTRAL)
        StatusRow(stringResource(R.string.status_label_internet), afterJoining, DekhBhaalIcons.Wifi, StatusTone.NEUTRAL)
        StatusRow(stringResource(R.string.status_label_last_sync), afterJoining, DekhBhaalIcons.Sync, StatusTone.NEUTRAL)

        SectionHeader(stringResource(R.string.section_settings))
        SettingsRow(stringResource(R.string.action_change_language), DekhBhaalIcons.Language, onChangeLanguage)
        SettingsRow(stringResource(R.string.action_change_role), DekhBhaalIcons.Swap, onChangeRole)
    }
}
