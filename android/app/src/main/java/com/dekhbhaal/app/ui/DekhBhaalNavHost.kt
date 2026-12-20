package com.dekhbhaal.app.ui

import com.dekhbhaal.app.caretaker.ui.JoinShedScreen
import com.dekhbhaal.app.caretaker.ui.CaretakerViewModel
import com.dekhbhaal.app.caretaker.ui.AlertSettingsScreen
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import kotlinx.coroutines.launch
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.navigation.NavHostController
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.rememberNavController
import com.dekhbhaal.app.AppContainer
import com.dekhbhaal.app.caretaker.ui.CaretakerHomeScreen
import com.dekhbhaal.app.core.AppLanguage
import com.dekhbhaal.app.core.LocaleManager
import com.dekhbhaal.app.core.PhoneRole
import com.dekhbhaal.app.data.prefs.AppSettings
import com.dekhbhaal.app.setup.LanguageScreen
import com.dekhbhaal.app.setup.RoleScreen
import com.dekhbhaal.app.setup.SetupViewModel
import com.dekhbhaal.app.shed.ui.PairingCodeScreen
import com.dekhbhaal.app.shed.ui.PairingCodeViewModel
import com.dekhbhaal.app.shed.ui.ShedChecklistScreen
import com.dekhbhaal.app.shed.ui.ShedHomeScreen
import com.dekhbhaal.app.shed.ui.ShedHomeViewModel
import com.dekhbhaal.app.shed.ui.ShedSetupScreen
import com.dekhbhaal.app.shed.ui.ShedSetupViewModel

object Routes {
    const val LANGUAGE = "language"
    const val ROLE = "role"
    const val HOME = "home"
    const val SHED_CHECKLIST = "shed_checklist"
    const val SHED_SETUP = "shed_setup"
    const val PAIRING_CODE = "pairing_code"
    const val JOIN_SHED = "join_shed"
    const val ALERT_SETTINGS = "alert_settings"
}

/** Start destination for a fresh launch: language first, then role, then the role's home. */
internal fun startRouteFor(settings: AppSettings): String = when {
    settings.language == null -> Routes.LANGUAGE
    settings.role == null -> Routes.ROLE
    else -> Routes.HOME
}

@Composable
fun DekhBhaalNavHost(container: AppContainer) {
    // Destinations read settingsState.value when they compose, so they always see the latest
    // saved values (the NavHost graph lambdas are not guaranteed to be rebuilt on change).
    val settingsState = container.settingsStore.settings.collectAsStateWithLifecycle(initialValue = null)
    val current = settingsState.value
    if (current == null) {
        Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) { CircularProgressIndicator() }
        return
    }

    // Keep the applied UI language in step with the saved choice (e.g. after reinstall restore).
    LaunchedEffect(current.language) { current.language?.let(LocaleManager::apply) }

    val navController = rememberNavController()
    // Computed once: later settings changes navigate explicitly instead of rebuilding the graph.
    val startRoute = remember { startRouteFor(current) }

    val setupViewModel: SetupViewModel = viewModel(
        factory = SetupViewModel.Factory(container.settingsStore, container.serviceController),
    )

    val appScope = rememberCoroutineScope()
    NavHost(navController = navController, startDestination = startRoute) {
        composable(Routes.LANGUAGE) {
            LanguageScreen(
                initial = settingsState.value?.language ?: LocaleManager.current(),
                onBack = navController.backOrNull(),
                onConfirm = { language: AppLanguage ->
                    setupViewModel.confirmLanguage(language) {
                        val hadPrevious = navController.previousBackStackEntry != null
                        if (hadPrevious) {
                            navController.popBackStack()
                        } else {
                            navController.navigate(Routes.ROLE) {
                                popUpTo(Routes.LANGUAGE) { inclusive = true }
                            }
                        }
                        // Applying the locale recreates the activity; navigation state is restored.
                        LocaleManager.apply(language)
                    }
                },
            )
        }
        composable(Routes.ROLE) {
            RoleScreen(
                initial = settingsState.value?.role,
                monitoringOn = settingsState.value?.monitoringEnabled == true,
                onBack = navController.backOrNull(),
                onConfirm = { role: PhoneRole ->
                    setupViewModel.confirmRole(role) {
                        navController.navigate(Routes.HOME) {
                            popUpTo(navController.graph.id) { inclusive = true }
                        }
                    }
                },
            )
        }
        composable(Routes.HOME) {
            val toLanguage = { navController.navigate(Routes.LANGUAGE) }
            val toRole = { navController.navigate(Routes.ROLE) }
            val logOut: () -> Unit = {
                appScope.launch {
                    container.logOut()
                    navController.navigate(Routes.ROLE) {
                        popUpTo(navController.graph.id) { inclusive = true }
                    }
                }
            }
            when (settingsState.value?.role) {
                PhoneRole.CARETAKER -> {
                    val caretakerViewModel = caretakerViewModel(container)
                    val uiState by caretakerViewModel.uiState.collectAsStateWithLifecycle()
                    CaretakerHomeScreen(
                        uiState = uiState,
                        onRefresh = caretakerViewModel::refresh,
                        onJoin = { navController.navigate(Routes.JOIN_SHED) },
                        onAlertSettings = { navController.navigate(Routes.ALERT_SETTINGS) },
                        onChangeLanguage = toLanguage,
                        onChangeRole = toRole,
                        onAcknowledge = caretakerViewModel::acknowledge,
                        onLogOut = logOut,
                    )
                }
                else -> {
                    val shedViewModel: ShedHomeViewModel = viewModel(
                        factory = ShedHomeViewModel.Factory(
                            settingsStore = container.settingsStore,
                            telemetrySource = container.shedIncidentRepository,
                            serviceController = container.serviceController,
                            deviceStateReader = container.deviceStateReader,
                            connectivitySource = container.connectivityObserver,
                            workScheduler = container.workScheduler,
                        ),
                    )
                    val uiState by shedViewModel.uiState.collectAsStateWithLifecycle()
                    ShedHomeScreen(
                        uiState = uiState,
                        onRefreshDeviceState = shedViewModel::refreshDeviceState,
                        onStartMonitoring = shedViewModel::onStartMonitoringClicked,
                        onStopMonitoring = shedViewModel::onStopMonitoringClicked,
                        onSkipBatteryOptimization = shedViewModel::onSkipBatteryOptimization,
                        onBatteryRequestUnavailable = shedViewModel::onBatteryRequestUnavailable,
                        onOpenChecklist = { navController.navigate(Routes.SHED_CHECKLIST) },
                        onOpenSetup = { navController.navigate(Routes.SHED_SETUP) },
                        onOpenPairing = { navController.navigate(Routes.PAIRING_CODE) },
                        onSyncNow = shedViewModel::onSyncNowClicked,
                        onChangeLanguage = toLanguage,
                        onChangeRole = toRole,
                        onLogOut = logOut,
                    )
                }
            }
        }
        composable(Routes.JOIN_SHED) {
            val caretakerViewModel = caretakerViewModel(container)
            val uiState by caretakerViewModel.uiState.collectAsStateWithLifecycle()
            JoinShedScreen(
                uiState = uiState,
                onCodeChanged = caretakerViewModel::onCodeChanged,
                onNameChanged = caretakerViewModel::onNameChanged,
                onDebugUrlChanged = caretakerViewModel::onDebugUrlChanged,
                onSubmit = {
                    caretakerViewModel.join {
                        navController.navigate(Routes.ALERT_SETTINGS) { popUpTo(Routes.HOME) }
                    }
                },
                onBack = { navController.popBackStack() },
            )
        }
        composable(Routes.ALERT_SETTINGS) {
            val caretakerViewModel = caretakerViewModel(container)
            val uiState by caretakerViewModel.uiState.collectAsStateWithLifecycle()
            AlertSettingsScreen(
                uiState = uiState,
                onRefresh = caretakerViewModel::refresh,
                onPreferencesChanged = caretakerViewModel::setPreferences,
                onSendTest = caretakerViewModel::sendTestAlert,
                onBack = { navController.popBackStack() },
            )
        }
        composable(Routes.SHED_SETUP) {
            val setupVm: ShedSetupViewModel = viewModel(
                factory = ShedSetupViewModel.Factory(
                    settingsStore = container.settingsStore,
                    credentialStore = container.credentialStore,
                    gateway = container.apiGateway,
                    workScheduler = container.workScheduler,
                ),
            )
            val uiState by setupVm.uiState.collectAsStateWithLifecycle()
            ShedSetupScreen(
                uiState = uiState,
                onFarmNameChanged = setupVm::onFarmNameChanged,
                onShedNameChanged = setupVm::onShedNameChanged,
                onOwnerNameChanged = setupVm::onOwnerNameChanged,
                onDebugUrlChanged = setupVm::onDebugUrlChanged,
                onSubmit = { setupVm.submit { navController.popBackStack() } },
                onBack = navController.backOrNull(),
            )
        }
        composable(Routes.PAIRING_CODE) {
            val pairingVm: PairingCodeViewModel = viewModel(
                factory = PairingCodeViewModel.Factory(
                    settingsStore = container.settingsStore,
                    gateway = container.apiGateway,
                    issuedCodes = container.pairingCodes,
                ),
            )
            val uiState by pairingVm.uiState.collectAsStateWithLifecycle()
            PairingCodeScreen(
                uiState = uiState,
                onCreatePrimary = pairingVm::generatePrimary,
                onCreateBackup1 = { pairingVm.generateBackup(1) },
                onCreateBackup2 = { pairingVm.generateBackup(2) },
                onBack = { navController.popBackStack() },
            )
        }
        composable(Routes.SHED_CHECKLIST) {
            val shedViewModel: ShedHomeViewModel = viewModel(
                factory = ShedHomeViewModel.Factory(
                    settingsStore = container.settingsStore,
                    telemetrySource = container.shedIncidentRepository,
                    serviceController = container.serviceController,
                    deviceStateReader = container.deviceStateReader,
                    connectivitySource = container.connectivityObserver,
                    workScheduler = container.workScheduler,
                ),
            )
            val uiState by shedViewModel.uiState.collectAsStateWithLifecycle()
            ShedChecklistScreen(
                uiState = uiState,
                onRefreshDeviceState = shedViewModel::refreshDeviceState,
                onBatteryRequestUnavailable = shedViewModel::onBatteryRequestUnavailable,
                onBack = { navController.popBackStack() },
            )
        }
    }
}

@Composable
private fun caretakerViewModel(container: AppContainer): CaretakerViewModel = viewModel(
    factory = CaretakerViewModel.Factory(
        settingsStore = container.settingsStore,
        gateway = container.apiGateway,
        channels = container.alertChannels,
        connectivity = container.connectivityObserver,
        pushToken = container.pushTokenSource,
        openAlerts = container.openAlerts,
        onAcknowledge = container.acknowledger::acknowledge,
    ),
)

private fun NavHostController.backOrNull(): (() -> Unit)? =
    if (previousBackStackEntry != null) ({ popBackStack(); Unit }) else null
