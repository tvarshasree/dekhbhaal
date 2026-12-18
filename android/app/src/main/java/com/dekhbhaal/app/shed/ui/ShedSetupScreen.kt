package com.dekhbhaal.app.shed.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import com.dekhbhaal.app.R
import com.dekhbhaal.app.ui.components.BigButton
import com.dekhbhaal.app.ui.components.NoteCard
import com.dekhbhaal.app.ui.components.ScreenScaffold
import com.dekhbhaal.app.ui.theme.DekhBhaalIcons
import com.dekhbhaal.app.ui.theme.StatusTone

@Composable
fun ShedSetupScreen(
    uiState: ShedSetupUiState,
    onFarmNameChanged: (String) -> Unit,
    onShedNameChanged: (String) -> Unit,
    onOwnerNameChanged: (String) -> Unit,
    onDebugUrlChanged: (String) -> Unit,
    onSubmit: () -> Unit,
    onBack: (() -> Unit)?,
) {
    ScreenScaffold(
        title = stringResource(R.string.shed_setup_title),
        onBack = onBack,
        headerIcon = DekhBhaalIcons.Shed,
        bottomAction = {
            BigButton(
                text = stringResource(if (uiState.isSubmitting) R.string.shed_setup_in_progress else R.string.shed_setup_submit),
                enabled = !uiState.isSubmitting,
                onClick = onSubmit,
            )
        },
    ) {
        Text(
            text = stringResource(R.string.shed_setup_intro),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        if (uiState.hasPendingRecovery) {
            NoteCard(
                title = stringResource(R.string.shed_setup_title),
                message = stringResource(R.string.shed_setup_recovering_note),
                icon = DekhBhaalIcons.Sync,
            )
        }

        if (uiState.errorMessageRes != null) {
            com.dekhbhaal.app.ui.components.StatusHeroCard(
                title = stringResource(R.string.shed_setup_title),
                message = stringResource(uiState.errorMessageRes),
                tone = StatusTone.ALERT,
                icon = DekhBhaalIcons.Attention,
            )
        }

        OutlinedTextField(
            value = uiState.farmName,
            onValueChange = onFarmNameChanged,
            label = { Text(stringResource(R.string.shed_setup_farm_label)) },
            singleLine = true,
            enabled = !uiState.isSubmitting,
            modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
            value = uiState.shedName,
            onValueChange = onShedNameChanged,
            label = { Text(stringResource(R.string.shed_setup_shed_label)) },
            singleLine = true,
            enabled = !uiState.isSubmitting,
            modifier = Modifier.fillMaxWidth(),
        )

        OutlinedTextField(
            value = uiState.ownerName,
            onValueChange = onOwnerNameChanged,
            label = { Text(stringResource(R.string.shed_setup_owner_label)) },
            singleLine = true,
            enabled = !uiState.isSubmitting,
            modifier = Modifier.fillMaxWidth(),
        )

        if (uiState.allowDebugBaseUrl) {
            OutlinedTextField(
                value = uiState.debugBaseUrl,
                onValueChange = onDebugUrlChanged,
                label = { Text(stringResource(R.string.shed_setup_debug_url_label)) },
                singleLine = true,
                enabled = !uiState.isSubmitting,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
