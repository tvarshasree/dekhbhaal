package com.dekhbhaal.app.ui

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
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
import com.dekhbhaal.app.shed.ui.ShedChecklistScreen
import com.dekhbhaal.app.shed.ui.ShedHomeScreen
import com.dekhbhaal.app.shed.ui.ShedHomeViewModel

object Routes {
    const val LANGUAGE = "language"
    const val ROLE = "role"
    const val HOME = "home"
    const val SHED_CHECKLIST = "shed_checklist"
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
            when (settingsState.value?.role) {
                PhoneRole.CARETAKER -> CaretakerHomeScreen(onChangeLanguage = toLanguage, onChangeRole = toRole)
                else -> {
                    val shedViewModel: ShedHomeViewModel = viewModel(
                        factory = ShedHomeViewModel.Factory(
                            settingsStore = container.settingsStore,
                            telemetrySource = container.shedIncidentRepository,
                            serviceController = container.serviceController,
                            deviceStateReader = container.deviceStateReader,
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
                        onChangeLanguage = toLanguage,
                        onChangeRole = toRole,
                    )
                }
            }
        }
        composable(Routes.SHED_CHECKLIST) {
            val shedViewModel: ShedHomeViewModel = viewModel(
                factory = ShedHomeViewModel.Factory(
                    settingsStore = container.settingsStore,
                    telemetrySource = container.shedIncidentRepository,
                    serviceController = container.serviceController,
                    deviceStateReader = container.deviceStateReader,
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

private fun NavHostController.backOrNull(): (() -> Unit)? =
    if (previousBackStackEntry != null) ({ popBackStack(); Unit }) else null
