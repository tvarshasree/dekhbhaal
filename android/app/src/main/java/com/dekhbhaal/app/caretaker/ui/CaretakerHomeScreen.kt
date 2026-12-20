package com.dekhbhaal.app.caretaker.ui

import android.content.Intent
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.dekhbhaal.app.shed.ui.formatTime
import com.dekhbhaal.app.R
import com.dekhbhaal.app.core.SystemDeviceState
import com.dekhbhaal.app.shed.ui.launchSafely
import com.dekhbhaal.app.ui.components.ActionCard
import com.dekhbhaal.app.ui.theme.DekhBhaalIcons
import com.dekhbhaal.app.ui.components.ScreenScaffold
import com.dekhbhaal.app.ui.components.SectionHeader
import com.dekhbhaal.app.ui.components.LogOutRow
import com.dekhbhaal.app.ui.components.SettingsRow
import com.dekhbhaal.app.ui.components.StatusHeroCard
import com.dekhbhaal.app.ui.components.StatusRow
import com.dekhbhaal.app.ui.theme.StatusTone

/** Red warning shown on every caretaker screen while Android will not sound an alert. */
@Composable
fun AlertsOffBanner(onChanged: () -> Unit) {
    val context = LocalContext.current
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) { onChanged() }
    ActionCard(
        title = stringResource(R.string.alerts_off_title),
        message = stringResource(R.string.alerts_off_message),
        tone = StatusTone.ALERT,
        icon = DekhBhaalIcons.Attention,
        primaryLabel = stringResource(R.string.action_open_notification_settings),
        onPrimaryClick = {
            val open: (Intent) -> Unit = launcher::launch
            if (!launchSafely(context, SystemDeviceState.appNotificationSettingsIntent(context), open)) {
                launchSafely(context, SystemDeviceState.appDetailsSettingsIntent(context), open)
            }
        },
    )
}

@Composable
fun CaretakerHomeScreen(
    uiState: CaretakerUiState,
    onRefresh: () -> Unit,
    onJoin: () -> Unit,
    onAlertSettings: () -> Unit,
    onChangeLanguage: () -> Unit,
    onChangeRole: () -> Unit,
    onAcknowledge: (String) -> Unit,
    onLogOut: () -> Unit,
) {
    LifecycleResumeEffect(Unit) {
        onRefresh()
        onPauseOrDispose { }
    }
    val membership = uiState.membership
    ScreenScaffold(
        title = stringResource(R.string.home_caretaker_title),
        headerIcon = DekhBhaalIcons.Bell,
        onTitleClick = onChangeRole,
        titleClickLabel = stringResource(R.string.action_change_role),
    ) {
        if (membership == null) {
            StatusHeroCard(
                title = stringResource(R.string.home_caretaker_not_joined_title),
                message = stringResource(R.string.home_caretaker_not_joined_message),
                tone = StatusTone.WARNING,
                icon = DekhBhaalIcons.Attention,
            )
            ActionCard(
                title = stringResource(R.string.join_title),
                message = stringResource(R.string.join_intro),
                tone = StatusTone.NEUTRAL,
                icon = DekhBhaalIcons.Shed,
                primaryLabel = stringResource(R.string.join_title),
                onPrimaryClick = onJoin,
            )
        } else {
            uiState.openAlerts.forEach { alert ->
                ActionCard(
                    title = stringResource(R.string.alert_open_title),
                    message = stringResource(
                        R.string.alert_open_message,
                        alert.shedName,
                        formatTime(alert.openedAtMs),
                    ),
                    tone = StatusTone.ALERT,
                    icon = DekhBhaalIcons.Attention,
                    primaryLabel = stringResource(R.string.alert_ack_action),
                    onPrimaryClick = { onAcknowledge(alert.incidentId) },
                )
            }
            if (!uiState.alertsEnabled) AlertsOffBanner(onRefresh)
            if (uiState.needsRejoin) {
                ActionCard(
                    title = stringResource(R.string.shed_reauth_title),
                    message = stringResource(R.string.caretaker_rejoin_message),
                    tone = StatusTone.ALERT,
                    icon = DekhBhaalIcons.Attention,
                    primaryLabel = stringResource(R.string.join_title),
                    onPrimaryClick = onJoin,
                )
            }
            val ready = uiState.alertsEnabled && !uiState.needsRejoin
            StatusHeroCard(
                title = stringResource(R.string.home_caretaker_joined_title, membership.shedName),
                message = stringResource(
                    if (ready) R.string.home_caretaker_joined_message else R.string.home_caretaker_not_ready_message,
                ),
                tone = if (ready) StatusTone.GOOD else StatusTone.WARNING,
                icon = DekhBhaalIcons.Shed,
            )
            SectionHeader(stringResource(R.string.section_status))
            val role = if (membership.rank == "PRIMARY") {
                stringResource(R.string.pairing_rank_primary)
            } else {
                stringResource(R.string.pairing_rank_backup, membership.backupOrder ?: 1)
            }
            StatusRow(stringResource(R.string.status_label_your_role), role, DekhBhaalIcons.Phone, StatusTone.NEUTRAL)
            val online = stringResource(
                if (uiState.isOnline) R.string.status_value_online else R.string.status_value_offline,
            )
            val onlineTone = if (uiState.isOnline) StatusTone.GOOD else StatusTone.WARNING
            StatusRow(stringResource(R.string.status_label_internet), online, DekhBhaalIcons.Wifi, onlineTone)
        }
        SectionHeader(stringResource(R.string.section_settings))
        if (membership != null) {
            SettingsRow(stringResource(R.string.alert_settings_title), DekhBhaalIcons.Bell, onAlertSettings)
        }
        SettingsRow(stringResource(R.string.action_change_language), DekhBhaalIcons.Language, onChangeLanguage)
        SettingsRow(stringResource(R.string.action_change_role), DekhBhaalIcons.Swap, onChangeRole)
        if (membership != null) {
            LogOutRow(stringResource(R.string.log_out_caretaker_message), onLogOut)
        }
    }
}
