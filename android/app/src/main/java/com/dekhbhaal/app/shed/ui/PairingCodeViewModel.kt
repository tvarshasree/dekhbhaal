package com.dekhbhaal.app.shed.ui

import androidx.annotation.StringRes
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.dekhbhaal.app.R
import com.dekhbhaal.app.core.ApiErrorMapper
import com.dekhbhaal.app.data.prefs.SettingsStore
import com.dekhbhaal.app.data.remote.PairingCodeOutcome
import com.dekhbhaal.app.data.remote.ShedApiGateway
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.time.Instant

data class IssuedPairingCode(
    val code: String,
    val expiresAt: String,
    val rank: String,
    val backupOrder: Int?,
)

data class PairingCodeUiState(
    val isCreating: Boolean = false,
    /** Codes that have not expired, one per caretaker position, newest last. */
    val codes: List<IssuedPairingCode> = emptyList(),
    val ownerAuthRequired: Boolean = false,
    @param:StringRes val errorMessageRes: Int? = null,
) {
    val latestCode: IssuedPairingCode? get() = codes.lastOrNull()
}

private fun List<IssuedPairingCode>.unexpired() =
    filter { Instant.parse(it.expiresAt).isAfter(Instant.now()) }

class PairingCodeViewModel(
    private val settingsStore: SettingsStore,
    private val gateway: ShedApiGateway,
    /** Outlives this screen, so the codes are still there after going back. */
    private val issuedCodes: MutableStateFlow<List<IssuedPairingCode>> = MutableStateFlow(emptyList()),
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        PairingCodeUiState(codes = issuedCodes.value.unexpired()),
    )
    val uiState: StateFlow<PairingCodeUiState> = _uiState.asStateFlow()

    fun generatePrimary() = generate(rank = "PRIMARY", backupOrder = null)
    fun generateBackup(order: Int) = generate(rank = "BACKUP", backupOrder = order)

    private fun generate(rank: String, backupOrder: Int?) {
        if (_uiState.value.isCreating) return
        viewModelScope.launch {
            val shedId = settingsStore.settings.first().shedId
            if (shedId.isNullOrBlank()) {
                _uiState.update { it.copy(errorMessageRes = R.string.error_unauthenticated) }
                return@launch
            }
            _uiState.update { it.copy(isCreating = true, errorMessageRes = null, ownerAuthRequired = false) }
            when (val outcome = gateway.createPairingCode(shedId, rank, backupOrder)) {
                is PairingCodeOutcome.Success -> {
                    val issued = IssuedPairingCode(
                        code = outcome.response.code,
                        expiresAt = outcome.response.expiresAt,
                        rank = outcome.response.rank,
                        backupOrder = outcome.response.backupOrder,
                    )
                    val codes = issuedCodes.value.unexpired()
                        .filterNot { it.rank == issued.rank && it.backupOrder == issued.backupOrder } + issued
                    issuedCodes.value = codes
                    _uiState.update { it.copy(isCreating = false, codes = codes) }
                }
                is PairingCodeOutcome.ApiFailure -> {
                    _uiState.update {
                        it.copy(
                            isCreating = false,
                            // The only conflict here is the server limit of unused codes.
                            errorMessageRes = if (outcome.errorCode == "CONFLICT") {
                                R.string.error_too_many_codes
                            } else {
                                ApiErrorMapper.messageFor(outcome.errorCode)
                            },
                        )
                    }
                }
                PairingCodeOutcome.AuthRequired -> {
                    _uiState.update {
                        it.copy(
                            isCreating = false,
                            ownerAuthRequired = true,
                            errorMessageRes = R.string.error_token_expired,
                        )
                    }
                }
                PairingCodeOutcome.KeystoreUnavailable -> {
                    _uiState.update {
                        it.copy(
                            isCreating = false,
                            ownerAuthRequired = true,
                            errorMessageRes = R.string.shed_setup_keystore_error,
                        )
                    }
                }
                is PairingCodeOutcome.NetworkFailure -> {
                    _uiState.update {
                        it.copy(
                            isCreating = false,
                            errorMessageRes = R.string.shed_setup_network_error,
                        )
                    }
                }
            }
        }
    }

    class Factory(
        private val settingsStore: SettingsStore,
        private val gateway: ShedApiGateway,
        private val issuedCodes: MutableStateFlow<List<IssuedPairingCode>>,
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T =
            PairingCodeViewModel(settingsStore, gateway, issuedCodes) as T
    }
}
