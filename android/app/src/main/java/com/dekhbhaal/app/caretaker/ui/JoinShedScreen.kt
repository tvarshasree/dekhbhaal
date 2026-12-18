package com.dekhbhaal.app.caretaker.ui

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import com.dekhbhaal.app.R
import com.dekhbhaal.app.ui.components.BigButton
import com.dekhbhaal.app.ui.theme.DekhBhaalIcons
import com.dekhbhaal.app.ui.components.ScreenScaffold
import com.dekhbhaal.app.ui.components.StatusHeroCard
import com.dekhbhaal.app.ui.theme.StatusTone

@Composable
fun JoinShedScreen(
    uiState: CaretakerUiState,
    onCodeChanged: (String) -> Unit,
    onNameChanged: (String) -> Unit,
    onDebugUrlChanged: (String) -> Unit,
    onSubmit: () -> Unit,
    onBack: () -> Unit,
) {
    ScreenScaffold(
        title = stringResource(R.string.join_title),
        onBack = onBack,
        headerIcon = DekhBhaalIcons.Shed,
        bottomAction = {
            BigButton(
                text = stringResource(if (uiState.isJoining) R.string.join_in_progress else R.string.join_submit),
                enabled = !uiState.isJoining,
                onClick = onSubmit,
            )
        },
    ) {
        Text(
            text = stringResource(R.string.join_intro),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        uiState.joinErrorRes?.let {
            StatusHeroCard(
                title = stringResource(R.string.join_title),
                message = stringResource(it),
                tone = StatusTone.ALERT,
                icon = DekhBhaalIcons.Attention,
            )
        }
        OutlinedTextField(
            value = uiState.code,
            onValueChange = onCodeChanged,
            label = { Text(stringResource(R.string.pairing_code_label)) },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
            enabled = !uiState.isJoining,
            modifier = Modifier.fillMaxWidth(),
        )
        OutlinedTextField(
            value = uiState.name,
            onValueChange = onNameChanged,
            label = { Text(stringResource(R.string.join_name_label)) },
            singleLine = true,
            enabled = !uiState.isJoining,
            modifier = Modifier.fillMaxWidth(),
        )
        if (uiState.allowDebugBaseUrl) {
            OutlinedTextField(
                value = uiState.debugBaseUrl,
                onValueChange = onDebugUrlChanged,
                label = { Text(stringResource(R.string.shed_setup_debug_url_label)) },
                singleLine = true,
                enabled = !uiState.isJoining,
                modifier = Modifier.fillMaxWidth(),
            )
        }
    }
}
