package com.dekhbhaal.app.setup

import com.dekhbhaal.app.ui.components.ConfirmDialog
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.dekhbhaal.app.R
import com.dekhbhaal.app.core.PhoneRole
import com.dekhbhaal.app.ui.components.BigButton
import com.dekhbhaal.app.ui.components.ChoiceCard
import com.dekhbhaal.app.ui.components.ScreenScaffold
import com.dekhbhaal.app.ui.theme.DekhBhaalIcons
import com.dekhbhaal.app.ui.theme.Spacing

@Composable
fun RoleScreen(
    initial: PhoneRole?,
    onBack: (() -> Unit)?,
    onConfirm: (PhoneRole) -> Unit,
    monitoringOn: Boolean = false,
) {
    var selected by rememberSaveable { mutableStateOf(initial) }
    var confirmChange by rememberSaveable { mutableStateOf(false) }
    if (confirmChange) {
        ConfirmDialog(
            title = stringResource(R.string.confirm_role_title),
            message = stringResource(R.string.confirm_role_message),
            confirmLabel = stringResource(R.string.confirm_role_change),
            dismissLabel = stringResource(R.string.confirm_cancel),
            onConfirm = {
                confirmChange = false
                onConfirm(PhoneRole.CARETAKER)
            },
            onDismiss = { confirmChange = false },
        )
    }

    ScreenScaffold(
        title = stringResource(R.string.role_title),
        onBack = onBack,
        bottomAction = {
            BigButton(
                text = stringResource(R.string.action_continue),
                enabled = selected != null,
                onClick = {
                    selected?.let { role ->
                        if (monitoringOn && role == PhoneRole.CARETAKER) confirmChange = true else onConfirm(role)
                    }
                },
            )
        },
    ) {
        Text(
            stringResource(R.string.role_subtitle),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        Column(Modifier.selectableGroup(), verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
            ChoiceCard(
                title = stringResource(R.string.role_shed_title),
                description = stringResource(R.string.role_shed_description),
                icon = DekhBhaalIcons.Shed,
                selected = selected == PhoneRole.SHED,
                onSelect = { selected = PhoneRole.SHED },
            )
            ChoiceCard(
                title = stringResource(R.string.role_caretaker_title),
                description = stringResource(R.string.role_caretaker_description),
                icon = DekhBhaalIcons.Bell,
                selected = selected == PhoneRole.CARETAKER,
                onSelect = { selected = PhoneRole.CARETAKER },
            )
        }
    }
}
