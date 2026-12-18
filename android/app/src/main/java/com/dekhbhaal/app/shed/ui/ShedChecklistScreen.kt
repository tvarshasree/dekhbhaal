package com.dekhbhaal.app.shed.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.dekhbhaal.app.R
import com.dekhbhaal.app.core.SystemDeviceState
import com.dekhbhaal.app.ui.components.ActionCard
import com.dekhbhaal.app.ui.components.NoteCard
import com.dekhbhaal.app.ui.components.ScreenScaffold
import com.dekhbhaal.app.ui.theme.DekhBhaalIcons
import com.dekhbhaal.app.ui.theme.StatusTone

/**
 * Physical & OS setup checklist for the Shed phone (brief §10, ARCHITECTURE §5.4 / §7 / R8).
 */
@Composable
fun ShedChecklistScreen(
    uiState: ShedHomeUiState,
    onRefreshDeviceState: () -> Unit,
    onBatteryRequestUnavailable: () -> Unit,
    onBack: () -> Unit,
) {
    val context = LocalContext.current
    LifecycleResumeEffect(Unit) {
        onRefreshDeviceState()
        onPauseOrDispose { }
    }

    val settingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        onRefreshDeviceState()
    }

    ScreenScaffold(
        title = stringResource(R.string.checklist_title),
        onBack = onBack,
        headerIcon = DekhBhaalIcons.Checklist,
    ) {
        Text(
            text = stringResource(R.string.checklist_intro),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        NoteCard(
            title = stringResource(R.string.checklist_charger_title),
            message = stringResource(R.string.checklist_charger_body),
            icon = DekhBhaalIcons.Bolt,
        )

        NoteCard(
            title = stringResource(R.string.checklist_reboot_title),
            message = stringResource(R.string.checklist_reboot_body),
            icon = DekhBhaalIcons.Lock,
        )

        NoteCard(
            title = stringResource(R.string.checklist_silent_title),
            message = stringResource(R.string.checklist_silent_body),
            icon = DekhBhaalIcons.Silent,
        )

        if (uiState.batteryOptimizationExempt) {
            NoteCard(
                title = stringResource(R.string.checklist_battery_title),
                message = stringResource(R.string.checklist_battery_body_exempt),
                icon = DekhBhaalIcons.Battery,
            )
        } else {
            val batteryMsg = if (uiState.batteryRequestUnavailable) {
                stringResource(R.string.shed_battery_request_unavailable)
            } else {
                stringResource(R.string.checklist_battery_body_restricted)
            }
            ActionCard(
                title = stringResource(R.string.checklist_battery_title),
                message = batteryMsg,
                tone = StatusTone.NEUTRAL,
                icon = DekhBhaalIcons.Battery,
                primaryLabel = stringResource(R.string.action_allow_battery_unrestricted),
                onPrimaryClick = {
                    requestBatteryExemption(
                        context = context,
                        launch = settingsLauncher::launch,
                        onUnavailable = onBatteryRequestUnavailable,
                    )
                },
            )
        }

        if (uiState.notificationsEnabled) {
            NoteCard(
                title = stringResource(R.string.checklist_notifications_title),
                message = stringResource(R.string.checklist_notifications_on),
                icon = DekhBhaalIcons.Check,
            )
        } else {
            ActionCard(
                title = stringResource(R.string.checklist_notifications_title),
                message = stringResource(R.string.checklist_notifications_off),
                tone = StatusTone.WARNING,
                icon = DekhBhaalIcons.Attention,
                primaryLabel = stringResource(R.string.action_open_notification_settings),
                onPrimaryClick = {
                    val opened = launchSafely(
                        context,
                        SystemDeviceState.appNotificationSettingsIntent(context),
                        settingsLauncher::launch,
                    )
                    if (!opened) {
                        launchSafely(context, SystemDeviceState.appDetailsSettingsIntent(context), settingsLauncher::launch)
                    }
                },
            )
        }

        NoteCard(
            title = stringResource(R.string.checklist_oem_title),
            message = stringResource(R.string.checklist_oem_body),
            icon = DekhBhaalIcons.Phone,
        )
    }
}
