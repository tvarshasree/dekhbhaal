package com.dekhbhaal.app.shed.ui

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.res.stringResource
import com.dekhbhaal.app.R
import com.dekhbhaal.app.ui.components.BigButton
import com.dekhbhaal.app.ui.components.NoteCard
import com.dekhbhaal.app.ui.components.ScreenScaffold
import com.dekhbhaal.app.ui.components.SecondaryButton
import com.dekhbhaal.app.ui.components.StatusHeroCard
import com.dekhbhaal.app.ui.theme.DekhBhaalIcons
import com.dekhbhaal.app.ui.theme.StatusTone

@Composable
fun PairingCodeScreen(
    uiState: PairingCodeUiState,
    onCreatePrimary: () -> Unit,
    onCreateBackup1: () -> Unit,
    onCreateBackup2: () -> Unit,
    onBack: () -> Unit,
) {
    ScreenScaffold(
        title = stringResource(R.string.pairing_title),
        onBack = onBack,
        headerIcon = DekhBhaalIcons.Bell,
    ) {
        Text(
            text = stringResource(R.string.pairing_intro),
            style = MaterialTheme.typography.bodyLarge,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )

        // Primary first, then backups in order.
        uiState.codes.sortedBy { if (it.rank == "PRIMARY") 0 else it.backupOrder ?: 1 }.forEach { issued ->
            val rankLabel = if (issued.rank == "PRIMARY") {
                stringResource(R.string.pairing_rank_primary)
            } else {
                stringResource(R.string.pairing_rank_backup, issued.backupOrder ?: 1)
            }
            StatusHeroCard(
                title = stringResource(R.string.pairing_code_label) + ": " + issued.code,
                message = rankLabel + " — " + stringResource(R.string.pairing_expires_at, issued.expiresAt),
                tone = StatusTone.GOOD,
                icon = DekhBhaalIcons.Bell,
            )
        }

        if (uiState.ownerAuthRequired) {
            NoteCard(
                title = stringResource(R.string.shed_reauth_title),
                message = stringResource(R.string.pairing_owner_reauth_note),
                icon = DekhBhaalIcons.Attention,
            )
        } else if (uiState.errorMessageRes != null) {
            StatusHeroCard(
                title = stringResource(R.string.pairing_title),
                message = stringResource(uiState.errorMessageRes),
                tone = StatusTone.WARNING,
                icon = DekhBhaalIcons.Attention,
            )
        }

        BigButton(
            text = stringResource(R.string.pairing_btn_primary),
            enabled = !uiState.isCreating,
            onClick = onCreatePrimary,
        )
        SecondaryButton(
            text = stringResource(R.string.pairing_btn_backup1),
            onClick = { if (!uiState.isCreating) onCreateBackup1() },
        )
        SecondaryButton(
            text = stringResource(R.string.pairing_btn_backup2),
            onClick = { if (!uiState.isCreating) onCreateBackup2() },
        )
    }
}
