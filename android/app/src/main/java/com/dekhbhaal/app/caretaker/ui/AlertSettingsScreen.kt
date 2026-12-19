package com.dekhbhaal.app.caretaker.ui

import com.dekhbhaal.app.ui.components.SecondaryButton
import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.dekhbhaal.app.R
import com.dekhbhaal.app.caretaker.AlertPreferences
import com.dekhbhaal.app.ui.components.ChoiceCard
import com.dekhbhaal.app.ui.theme.DekhBhaalIcons
import com.dekhbhaal.app.ui.components.NoteCard
import com.dekhbhaal.app.ui.components.ScreenScaffold
import com.dekhbhaal.app.ui.components.SectionHeader
import com.dekhbhaal.app.ui.theme.Spacing

@Composable
fun AlertSettingsScreen(
    uiState: CaretakerUiState,
    onRefresh: () -> Unit,
    onPreferencesChanged: (AlertPreferences) -> Unit,
    onSendTest: () -> Unit,
    onBack: () -> Unit,
) {
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { onRefresh() }
    LaunchedEffect(Unit) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            permission.launch(Manifest.permission.POST_NOTIFICATIONS)
        }
    }
    LifecycleResumeEffect(Unit) {
        onRefresh()
        onPauseOrDispose { }
    }
    val preferences = uiState.preferences
    ScreenScaffold(
        title = stringResource(R.string.alert_settings_title),
        onBack = onBack,
        headerIcon = DekhBhaalIcons.Bell,
    ) {
        if (!uiState.alertsEnabled) AlertsOffBanner(onRefresh)
        SectionHeader(stringResource(R.string.alert_sound_header))
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
            ChoiceCard(
                title = stringResource(R.string.alert_sound_default),
                selected = !preferences.customSound,
                onSelect = { onPreferencesChanged(preferences.copy(customSound = false)) },
            )
            ChoiceCard(
                title = stringResource(R.string.alert_sound_custom),
                selected = preferences.customSound,
                onSelect = { onPreferencesChanged(preferences.copy(customSound = true)) },
            )
        }
        SectionHeader(stringResource(R.string.alert_vibration_header))
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
            ChoiceCard(
                title = stringResource(R.string.alert_vibration_on),
                selected = preferences.vibration,
                onSelect = { onPreferencesChanged(preferences.copy(vibration = true)) },
            )
            ChoiceCard(
                title = stringResource(R.string.alert_vibration_off),
                selected = !preferences.vibration,
                onSelect = { onPreferencesChanged(preferences.copy(vibration = false)) },
            )
        }
        SecondaryButton(
            text = stringResource(R.string.alert_test_action),
            onClick = onSendTest,
        )
        uiState.testResultRes?.let {
            NoteCard(
                title = stringResource(R.string.alert_test_action),
                message = stringResource(it),
                icon = DekhBhaalIcons.Bell,
            )
        }
        NoteCard(
            title = stringResource(R.string.alert_sms_email_title),
            message = stringResource(R.string.alert_sms_email_message),
            icon = DekhBhaalIcons.Silent,
        )
    }
}
