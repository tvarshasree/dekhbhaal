package com.dekhbhaal.app.shed.ui

import com.dekhbhaal.app.ui.components.ConfirmDialog
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.getValue
import java.util.Locale
import android.Manifest
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import com.dekhbhaal.app.R
import com.dekhbhaal.app.core.SystemDeviceState
import com.dekhbhaal.app.data.prefs.MonitoringFailureReason
import com.dekhbhaal.app.data.prefs.MonitoringStatus
import com.dekhbhaal.app.ui.components.ActionCard
import com.dekhbhaal.app.ui.components.BigButton
import com.dekhbhaal.app.ui.components.NoteCard
import com.dekhbhaal.app.ui.components.ScreenScaffold
import com.dekhbhaal.app.ui.components.SecondaryButton
import com.dekhbhaal.app.ui.components.SectionHeader
import com.dekhbhaal.app.ui.components.LogOutRow
import com.dekhbhaal.app.ui.components.SettingsRow
import com.dekhbhaal.app.ui.components.StatusHeroCard
import com.dekhbhaal.app.ui.components.StatusRow
import com.dekhbhaal.app.ui.theme.DekhBhaalIcons
import com.dekhbhaal.app.ui.theme.StatusTone

/**
 * Shed phone home (P0-3): foreground monitoring controls, live charging/outbox telemetry,
 * independent notification-drawer warning, optional battery-optimization prompt, and checklist.
 *
 * The shed phone never plays an alarm, and never uses the ALERT tone.
 */
@Composable
fun ShedHomeScreen(
    uiState: ShedHomeUiState,
    onRefreshDeviceState: () -> Unit,
    onStartMonitoring: () -> Unit,
    onStopMonitoring: () -> Unit,
    onSkipBatteryOptimization: () -> Unit,
    onBatteryRequestUnavailable: () -> Unit,
    onOpenChecklist: () -> Unit,
    onOpenSetup: () -> Unit = {},
    onOpenPairing: () -> Unit = {},
    onSyncNow: () -> Unit = {},
    onChangeLanguage: () -> Unit,
    onChangeRole: () -> Unit,
    onLogOut: () -> Unit,
) {
    val context = LocalContext.current
    LifecycleResumeEffect(Unit) {
        onRefreshDeviceState()
        onPauseOrDispose { }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission(),
    ) {
        onRefreshDeviceState()
    }
    val settingsLauncher = rememberLauncherForActivityResult(
        ActivityResultContracts.StartActivityForResult(),
    ) {
        onRefreshDeviceState()
    }

    var confirmStop by rememberSaveable { mutableStateOf(false) }
    if (confirmStop) {
        ConfirmDialog(
            title = stringResource(R.string.confirm_stop_title),
            message = stringResource(R.string.confirm_stop_message),
            confirmLabel = stringResource(R.string.action_stop_monitoring),
            dismissLabel = stringResource(R.string.confirm_stop_keep),
            onConfirm = {
                confirmStop = false
                onStopMonitoring()
            },
            onDismiss = { confirmStop = false },
        )
    }

    val hero = resolveShedHero(uiState)
    val afterSetup = stringResource(R.string.status_value_after_setup)
    val requestNotifPermission: () -> Unit = {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            launchSafely(context, SystemDeviceState.appNotificationSettingsIntent(context), settingsLauncher::launch)
        }
    }
    val openNotifSettings: () -> Unit = {
        val opened = launchSafely(
            context,
            SystemDeviceState.appNotificationSettingsIntent(context),
            settingsLauncher::launch,
        )
        if (!opened) {
            launchSafely(context, SystemDeviceState.appDetailsSettingsIntent(context), settingsLauncher::launch)
        }
    }
    val requestBattery: () -> Unit = {
        requestBatteryExemption(
            context = context,
            launch = settingsLauncher::launch,
            onUnavailable = onBatteryRequestUnavailable,
        )
    }

    ScreenScaffold(
        title = stringResource(R.string.home_shed_title),
        headerIcon = DekhBhaalIcons.Shed,
        onTitleClick = onChangeRole,
        titleClickLabel = stringResource(R.string.action_change_role),
    ) {
        if (uiState.isShedRegistered) {
            MonitoringControlsSection(
                uiState = uiState,
                hero = hero,
                onStartMonitoring = onStartMonitoring,
                onRequestStopMonitoring = { confirmStop = true },
            )
            CloudStatusCardsSection(uiState = uiState, onOpenSetup = onOpenSetup)
            PermissionAndBatteryCardsSection(
                uiState = uiState,
                onRequestNotificationPermission = requestNotifPermission,
                onOpenNotificationSettings = openNotifSettings,
                onRequestBatteryExemption = requestBattery,
                onSkipBatteryOptimization = onSkipBatteryOptimization,
            )
        } else {
            // Prioritize cloud registration and OS readiness before local monitoring when not yet registered.
            CloudStatusCardsSection(uiState = uiState, onOpenSetup = onOpenSetup)
            MonitoringControlsSection(
                uiState = uiState,
                hero = hero,
                onStartMonitoring = onStartMonitoring,
                onRequestStopMonitoring = { confirmStop = true },
            )
            PermissionAndBatteryCardsSection(
                uiState = uiState,
                onRequestNotificationPermission = requestNotifPermission,
                onOpenNotificationSettings = openNotifSettings,
                onRequestBatteryExemption = requestBattery,
                onSkipBatteryOptimization = onSkipBatteryOptimization,
            )
        }

        SectionHeader(stringResource(R.string.section_status))
        val (chargingValue, chargingTone) = when {
            // The last reading is stale once nothing is watching the charger.
            !uiState.isMonitoringActive ->
                stringResource(R.string.shed_status_charging_not_monitoring) to StatusTone.NEUTRAL
            uiState.unresumedIncidentId != null || uiState.lastPluggedIn == false ->
                stringResource(R.string.shed_status_charging_unplugged) to StatusTone.WARNING
            uiState.lastPluggedIn == true ->
                stringResource(R.string.shed_status_charging_plugged) to StatusTone.GOOD
            else ->
                stringResource(R.string.shed_status_charging_waiting) to StatusTone.NEUTRAL
        }
        StatusRow(stringResource(R.string.status_label_charging), chargingValue, DekhBhaalIcons.Bolt, chargingTone)

        StatusRow(
            label = stringResource(R.string.shed_status_label_pending_events),
            value = stringResource(R.string.shed_status_pending_events_count, uiState.pendingEventCount),
            icon = DekhBhaalIcons.Clock,
            tone = if (uiState.pendingEventCount > 0) StatusTone.WARNING else StatusTone.NEUTRAL,
        )

        val batteryValue = if (uiState.batteryOptimizationExempt) {
            stringResource(R.string.shed_status_battery_exempt)
        } else {
            stringResource(R.string.shed_status_battery_reduced)
        }
        val batteryTone = if (uiState.batteryOptimizationExempt) StatusTone.GOOD else StatusTone.NEUTRAL
        StatusRow(stringResource(R.string.shed_status_label_battery_opt), batteryValue, DekhBhaalIcons.Battery, batteryTone)

        val internetValue = if (uiState.isOnline) {
            stringResource(R.string.status_value_online)
        } else {
            stringResource(R.string.status_value_offline)
        }
        val internetTone = if (uiState.isOnline) StatusTone.GOOD else StatusTone.WARNING
        StatusRow(stringResource(R.string.status_label_internet), internetValue, DekhBhaalIcons.Wifi, internetTone)

        val lastSyncText = when {
            !uiState.isShedRegistered -> afterSetup
            uiState.lastSyncedAtMs != null -> formatTime(uiState.lastSyncedAtMs)
            else -> stringResource(R.string.status_value_never)
        }
        StatusRow(stringResource(R.string.status_label_last_sync), lastSyncText, DekhBhaalIcons.Sync, StatusTone.NEUTRAL)

        val lastHbText = when {
            !uiState.isShedRegistered -> afterSetup
            uiState.lastHeartbeatSentAtMs != null -> formatTime(uiState.lastHeartbeatSentAtMs)
            else -> stringResource(R.string.status_value_never)
        }
        StatusRow(stringResource(R.string.status_label_heartbeat), lastHbText, DekhBhaalIcons.Clock, StatusTone.NEUTRAL)

        if (uiState.rejectedEventCount > 0) {
            StatusRow(
                label = stringResource(R.string.status_label_rejected_events),
                value = uiState.rejectedEventCount.toString(),
                icon = DekhBhaalIcons.Attention,
                tone = StatusTone.WARNING,
            )
        }

        if (uiState.isShedRegistered) {
            NoteCard(
                title = stringResource(R.string.status_label_heartbeat),
                message = stringResource(R.string.shed_heartbeat_disclaimer),
                icon = DekhBhaalIcons.Clock,
            )
        }

        NoteCard(
            title = stringResource(R.string.home_shed_silent_title),
            message = stringResource(R.string.home_shed_silent_message),
            icon = DekhBhaalIcons.Silent,
        )

        SectionHeader(stringResource(R.string.section_settings))
        if (uiState.isShedRegistered) {
            SettingsRow(stringResource(R.string.action_add_caretaker), DekhBhaalIcons.Bell, onOpenPairing)
            SettingsRow(stringResource(R.string.action_sync_now), DekhBhaalIcons.Sync, onSyncNow)
        }
        SettingsRow(stringResource(R.string.action_open_checklist), DekhBhaalIcons.Checklist, onOpenChecklist)
        SettingsRow(stringResource(R.string.action_change_language), DekhBhaalIcons.Language, onChangeLanguage)
        SettingsRow(stringResource(R.string.action_change_role), DekhBhaalIcons.Swap, onChangeRole)
        if (uiState.isShedRegistered) {
            LogOutRow(stringResource(R.string.log_out_shed_message), onLogOut)
        }
    }
}

private data class ShedHeroSpec(
    val titleRes: Int,
    val messageRes: Int,
    val tone: StatusTone,
    val icon: androidx.compose.ui.graphics.vector.ImageVector,
)

@Composable
private fun MonitoringControlsSection(
    uiState: ShedHomeUiState,
    hero: ShedHeroSpec,
    onStartMonitoring: () -> Unit,
    onRequestStopMonitoring: () -> Unit,
) {
    StatusHeroCard(
        title = stringResource(hero.titleRes),
        message = stringResource(hero.messageRes),
        tone = hero.tone,
        icon = hero.icon,
    )

    when {
        uiState.isMonitoringActive -> {
            SecondaryButton(
                text = stringResource(R.string.action_stop_monitoring),
                onClick = onRequestStopMonitoring,
            )
        }
        uiState.monitoringStatus == MonitoringStatus.START_REQUESTED -> Unit
        else -> {
            val labelRes = if (uiState.monitoringStatus == MonitoringStatus.START_FAILED) {
                R.string.action_retry_monitoring
            } else {
                R.string.action_start_monitoring
            }
            BigButton(
                text = stringResource(labelRes),
                onClick = onStartMonitoring,
            )
        }
    }
}

@Composable
private fun CloudStatusCardsSection(
    uiState: ShedHomeUiState,
    onOpenSetup: () -> Unit,
) {
    val cloudAccessProblem = uiState.credentialStorageDegraded || uiState.reauthReason != null
    val offlineBanner: @Composable () -> Unit = {
        if (!uiState.isOnline) {
            NoteCard(
                title = stringResource(R.string.shed_offline_banner_title),
                message = stringResource(
                    if (uiState.isShedRegistered) {
                        R.string.shed_offline_banner_message
                    } else {
                        R.string.shed_offline_banner_unregistered_message
                    },
                ),
                icon = DekhBhaalIcons.Wifi,
            )
        }
    }

    if (uiState.isShedRegistered) {
        offlineBanner()
    }

    if (cloudAccessProblem && uiState.isShedRegistered) {
        // No action: setup would create a second shed, and there is no restore route yet.
        NoteCard(
            title = stringResource(R.string.shed_reauth_title),
            message = stringResource(R.string.shed_reauth_message),
            icon = DekhBhaalIcons.Attention,
        )
    } else if (cloudAccessProblem) {
        val message = if (uiState.credentialStorageDegraded) {
            stringResource(R.string.shed_keystore_degraded_message)
        } else {
            stringResource(R.string.shed_setup_intro)
        }
        ActionCard(
            title = stringResource(R.string.shed_reauth_title),
            message = message,
            tone = StatusTone.ALERT,
            icon = DekhBhaalIcons.Attention,
            primaryLabel = stringResource(R.string.action_reauth_shed),
            onPrimaryClick = onOpenSetup,
        )
    } else if (!uiState.isShedRegistered) {
        ActionCard(
            title = stringResource(R.string.shed_setup_title),
            message = stringResource(R.string.shed_setup_intro),
            tone = StatusTone.NEUTRAL,
            icon = DekhBhaalIcons.Sync,
            primaryLabel = stringResource(R.string.action_setup_shed),
            onPrimaryClick = onOpenSetup,
        )
    }

    if (!uiState.isShedRegistered) {
        offlineBanner()
    }
}

@Composable
private fun PermissionAndBatteryCardsSection(
    uiState: ShedHomeUiState,
    onRequestNotificationPermission: () -> Unit,
    onOpenNotificationSettings: () -> Unit,
    onRequestBatteryExemption: () -> Unit,
    onSkipBatteryOptimization: () -> Unit,
) {
    if (!uiState.notificationsEnabled) {
        ActionCard(
            title = stringResource(R.string.shed_notif_off_title),
            message = stringResource(R.string.shed_notif_off_message),
            tone = StatusTone.WARNING,
            icon = DekhBhaalIcons.Attention,
            primaryLabel = stringResource(R.string.action_allow_notifications),
            onPrimaryClick = onRequestNotificationPermission,
            secondaryLabel = stringResource(R.string.action_open_notification_settings),
            onSecondaryClick = onOpenNotificationSettings,
        )
    }

    if (!uiState.batteryOptimizationExempt && !uiState.batteryPromptSkipped) {
        val promptMsg = if (uiState.batteryRequestUnavailable) {
            stringResource(R.string.shed_battery_request_unavailable)
        } else {
            stringResource(R.string.shed_battery_prompt_message)
        }
        ActionCard(
            title = stringResource(R.string.shed_battery_prompt_title),
            message = promptMsg,
            tone = StatusTone.NEUTRAL,
            icon = DekhBhaalIcons.Battery,
            primaryLabel = stringResource(R.string.action_allow_battery_unrestricted),
            onPrimaryClick = onRequestBatteryExemption,
            secondaryLabel = stringResource(R.string.action_skip),
            onSecondaryClick = onSkipBatteryOptimization,
        )
    }
}

private fun resolveShedHero(state: ShedHomeUiState): ShedHeroSpec = when {
    state.isMonitoringActive && state.unresumedIncidentId != null -> ShedHeroSpec(
        titleRes = R.string.status_charging_stopped,
        messageRes = R.string.shed_hero_interrupted_message,
        tone = StatusTone.WARNING,
        icon = DekhBhaalIcons.Attention,
    )
    state.isMonitoringActive -> ShedHeroSpec(
        titleRes = R.string.status_monitoring,
        messageRes = R.string.shed_hero_monitoring_message,
        tone = StatusTone.GOOD,
        icon = DekhBhaalIcons.Check,
    )
    state.monitoringStatus == MonitoringStatus.START_REQUESTED -> ShedHeroSpec(
        titleRes = R.string.shed_hero_starting_title,
        messageRes = R.string.shed_hero_starting_message,
        tone = StatusTone.NEUTRAL,
        icon = DekhBhaalIcons.Clock,
    )
    state.monitoringStatus == MonitoringStatus.START_FAILED -> ShedHeroSpec(
        titleRes = R.string.status_monitoring_unavailable,
        messageRes = when (state.monitoringFailureReason) {
            MonitoringFailureReason.FGS_START_NOT_ALLOWED -> R.string.shed_hero_failed_fgs_blocked
            MonitoringFailureReason.SECURITY_EXCEPTION,
            MonitoringFailureReason.FGS_TYPE_NOT_ALLOWED, -> R.string.shed_hero_failed_permission
            else -> R.string.shed_hero_failed_general
        },
        tone = StatusTone.WARNING,
        icon = DekhBhaalIcons.Attention,
    )
    else -> ShedHeroSpec(
        titleRes = R.string.shed_hero_stopped_title,
        messageRes = R.string.shed_hero_stopped_message,
        tone = StatusTone.WARNING,
        icon = DekhBhaalIcons.Attention,
    )
}

internal fun requestBatteryExemption(
    context: Context,
    launch: (Intent) -> Unit,
    onUnavailable: () -> Unit,
) {
    val direct = launchSafely(context, SystemDeviceState.requestIgnoreBatteryOptimizationsIntent(context), launch)
    if (direct) return
    val listFallback = launchSafely(context, SystemDeviceState.batteryOptimizationListIntent(), launch)
    if (!listFallback) onUnavailable()
}

internal fun launchSafely(
    context: Context,
    intent: Intent,
    launch: (Intent) -> Unit,
): Boolean {
    if (intent.resolveActivity(context.packageManager) == null) return false
    return try {
        launch(intent)
        true
    } catch (_: ActivityNotFoundException) {
        false
    } catch (_: SecurityException) {
        false
    }
}

/** Time only for today; otherwise the date too, so an old value cannot pass for a recent one. */
internal fun formatTime(
    epochMs: Long,
    nowMs: Long = System.currentTimeMillis(),
    zone: ZoneId = ZoneId.systemDefault(),
    locale: Locale = Locale.getDefault(),
): String {
    val time = Instant.ofEpochMilli(epochMs).atZone(zone)
    val today = Instant.ofEpochMilli(nowMs).atZone(zone).toLocalDate()
    val pattern = if (time.toLocalDate() == today) "HH:mm" else "d MMM, HH:mm"
    return time.format(DateTimeFormatter.ofPattern(pattern, locale))
}
