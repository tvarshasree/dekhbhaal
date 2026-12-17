package com.dekhbhaal.app.shed.ui

import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.dekhbhaal.app.R
import com.dekhbhaal.app.ui.components.NoteCard
import com.dekhbhaal.app.ui.components.ScreenScaffold
import com.dekhbhaal.app.ui.components.SectionHeader
import com.dekhbhaal.app.ui.components.SettingsRow
import com.dekhbhaal.app.ui.components.StatusHeroCard
import com.dekhbhaal.app.ui.components.StatusRow
import com.dekhbhaal.app.ui.theme.DekhBhaalIcons
import com.dekhbhaal.app.ui.theme.StatusTone

/**
 * Shed phone home. Layout: headline status → status checklist → "this phone is silent" note →
 * settings. Monitoring arrives in P0-2/P0-3; until then the headline says plainly that monitoring
 * is not running, and each checklist row says it starts after setup (no made-up values).
 *
 * The shed phone never plays an alarm, and never uses the ALERT tone.
 */
@Composable
fun ShedHomeScreen(
    onChangeLanguage: () -> Unit,
    onChangeRole: () -> Unit,
) {
    val afterSetup = stringResource(R.string.status_value_after_setup)
    ScreenScaffold(title = stringResource(R.string.home_shed_title), headerIcon = DekhBhaalIcons.Shed) {
        StatusHeroCard(
            title = stringResource(R.string.status_monitoring_unavailable),
            message = stringResource(R.string.home_shed_not_set_up),
            tone = StatusTone.WARNING,
            icon = DekhBhaalIcons.Attention,
        )

        SectionHeader(stringResource(R.string.section_status))
        StatusRow(stringResource(R.string.status_label_charging), afterSetup, DekhBhaalIcons.Bolt, StatusTone.NEUTRAL)
        StatusRow(stringResource(R.string.status_label_internet), afterSetup, DekhBhaalIcons.Wifi, StatusTone.NEUTRAL)
        StatusRow(stringResource(R.string.status_label_last_sync), afterSetup, DekhBhaalIcons.Sync, StatusTone.NEUTRAL)

        NoteCard(
            title = stringResource(R.string.home_shed_silent_title),
            message = stringResource(R.string.home_shed_silent_message),
            icon = DekhBhaalIcons.Silent,
        )

        SectionHeader(stringResource(R.string.section_settings))
        SettingsRow(stringResource(R.string.action_change_language), DekhBhaalIcons.Language, onChangeLanguage)
        SettingsRow(stringResource(R.string.action_change_role), DekhBhaalIcons.Swap, onChangeRole)
    }
}
