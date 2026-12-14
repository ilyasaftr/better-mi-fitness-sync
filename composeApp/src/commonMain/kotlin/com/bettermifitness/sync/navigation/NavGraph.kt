package com.bettermifitness.sync.navigation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.NavigationBar
import androidx.compose.material3.NavigationBarItem
import androidx.compose.material3.NavigationBarItemDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import androidx.navigation.NavDestination.Companion.hasRoute
import androidx.navigation.compose.NavHost
import androidx.navigation.compose.composable
import androidx.navigation.compose.currentBackStackEntryAsState
import androidx.navigation.compose.rememberNavController
import androidx.navigation.toRoute
import com.bettermifitness.sync.data.MiSessionManager
import com.bettermifitness.sync.data.preferences.TokenStore
import com.bettermifitness.sync.theme.BrandColors
import com.bettermifitness.sync.ui.dashboard.DashboardScreen
import com.bettermifitness.sync.ui.dashboard.DashboardTab
import com.bettermifitness.sync.ui.dashboard.MetricDetailScreen
import com.bettermifitness.sync.ui.icons.AppIcon
import com.bettermifitness.sync.ui.icons.AppIcons
import com.bettermifitness.sync.ui.home.HomeScreen
import com.bettermifitness.sync.ui.login.LoginScreen
import com.bettermifitness.sync.ui.settings.SettingsScreen
import com.bettermifitness.sync.ui.sync.SyncScreen
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable
import org.koin.compose.koinInject
import org.koin.compose.viewmodel.sharedKoinViewModel

@Serializable
private data object HomeRoute

@Serializable
private data object SettingsRoute

@Serializable
private data object SyncRoute

@Serializable
private data object DashboardRoute

@Serializable
private data object ActivityRoute

@Serializable
private data object SleepRoute

@Serializable
private data object HealthRoute

@Serializable
private data class MetricDetailRoute(val metricKey: String)

/** Flipped once auth bootstrap resolves; Android splash waits on it. */
object AuthBootstrapGate {
    var ready: Boolean by mutableStateOf(false)
}

// Login is not in NavHost, so Back from Home cannot pop to Login.
// Only logout sets LoggedOut.
private enum class AuthBootstrap {
    Loading,
    LoggedOut,
    LoggedIn,
}

@Composable
fun NavGraph() {
    val tokenStore = koinInject<TokenStore>()
    val sessionManager = koinInject<MiSessionManager>()
    val lifecycleOwner = LocalLifecycleOwner.current

    var auth by remember {
        mutableStateOf(
            if (sessionManager.isActive) AuthBootstrap.LoggedIn else AuthBootstrap.Loading,
        )
    }

    LaunchedEffect(auth) {
        if (auth != AuthBootstrap.Loading) AuthBootstrapGate.ready = true
    }

    // Cold start: load saved credentials once.
    LaunchedEffect(Unit) {
        if (auth == AuthBootstrap.LoggedIn && sessionManager.isActive) {
            tokenStore.credentials.backfillPlatformDeviceIdIfPresent()
            return@LaunchedEffect
        }
        auth = restoreAuth(sessionManager, tokenStore)
    }

    // Coming back to the app: keep LoggedIn if session is still active.
    LaunchedEffect(lifecycleOwner) {
        lifecycleOwner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            if (sessionManager.isActive) {
                if (auth != AuthBootstrap.LoggedIn) auth = AuthBootstrap.LoggedIn
                return@repeatOnLifecycle
            }
            if (auth == AuthBootstrap.LoggedIn) {
                auth = restoreAuth(sessionManager, tokenStore)
            }
        }
    }

    when (auth) {
        AuthBootstrap.Loading -> {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.background),
                contentAlignment = Alignment.Center,
            ) {
                CircularProgressIndicator(color = MaterialTheme.colorScheme.primary)
            }
        }

        AuthBootstrap.LoggedOut -> {
            LoginScreen(
                onLoginSuccess = { auth = AuthBootstrap.LoggedIn },
            )
        }

        AuthBootstrap.LoggedIn -> {
            val navController = rememberNavController()
            val backStack by navController.currentBackStackEntryAsState()
            val destination = backStack?.destination
            val tabs = listOf(
                Triple(DashboardRoute, "Today", AppIcons.DirectionsWalk),
                Triple(ActivityRoute, "Activity", AppIcons.FitnessCenter),
                Triple(SleepRoute, "Sleep", AppIcons.Bedtime),
                Triple(HealthRoute, "Health", AppIcons.Favorite),
                Triple(HomeRoute, "Sync", AppIcons.Sync),
            )
            val showTabs = tabs.any { destination?.hasRoute(it.first::class) == true }
            fun navigateTab(route: Any) {
                navController.navigate(route) {
                    popUpTo(DashboardRoute) { saveState = true }
                    launchSingleTop = true
                    restoreState = true
                }
            }
            Scaffold(
                containerColor = BrandColors.NavyDeep,
                bottomBar = {
                    if (showTabs) {
                        NavigationBar(containerColor = BrandColors.Navy) {
                            tabs.forEach { (route, label, icon) ->
                                NavigationBarItem(
                                    selected = destination?.hasRoute(route::class) == true,
                                    onClick = { navigateTab(route) },
                                    icon = { AppIcon(icon, contentDescription = label) },
                                    label = { Text(label) },
                                    colors = NavigationBarItemDefaults.colors(
                                        selectedIconColor = BrandColors.Orange,
                                        selectedTextColor = BrandColors.Orange,
                                        unselectedIconColor = BrandColors.OnDarkMuted,
                                        unselectedTextColor = BrandColors.OnDarkMuted,
                                        indicatorColor = BrandColors.NavySoft,
                                    ),
                                )
                            }
                        }
                    }
                },
            ) { padding ->
                Box(Modifier.fillMaxSize().padding(padding)) {
                    NavHost(navController = navController, startDestination = DashboardRoute) {
                        composable<DashboardRoute> { entry ->
                            DashboardScreen(
                                viewModel = entry.sharedKoinViewModel(navController),
                                tab = DashboardTab.Today,
                                onSettingsClick = { navController.navigate(SettingsRoute) { launchSingleTop = true } },
                                onDirectSyncClick = { navController.navigate(SettingsRoute) { launchSingleTop = true } },
                                onMetricClick = { navController.navigate(MetricDetailRoute(it)) },
                            )
                        }
                        composable<ActivityRoute> { entry ->
                            DashboardScreen(
                                viewModel = entry.sharedKoinViewModel(navController),
                                tab = DashboardTab.Activity,
                                onSettingsClick = { navController.navigate(SettingsRoute) { launchSingleTop = true } },
                                onDirectSyncClick = { navController.navigate(SettingsRoute) { launchSingleTop = true } },
                                onMetricClick = { navController.navigate(MetricDetailRoute(it)) },
                            )
                        }
                        composable<SleepRoute> { entry ->
                            DashboardScreen(
                                viewModel = entry.sharedKoinViewModel(navController),
                                tab = DashboardTab.Sleep,
                                onSettingsClick = { navController.navigate(SettingsRoute) { launchSingleTop = true } },
                                onDirectSyncClick = { navController.navigate(SettingsRoute) { launchSingleTop = true } },
                                onMetricClick = { navController.navigate(MetricDetailRoute(it)) },
                            )
                        }
                        composable<HealthRoute> { entry ->
                            DashboardScreen(
                                viewModel = entry.sharedKoinViewModel(navController),
                                tab = DashboardTab.Health,
                                onSettingsClick = { navController.navigate(SettingsRoute) { launchSingleTop = true } },
                                onDirectSyncClick = { navController.navigate(SettingsRoute) { launchSingleTop = true } },
                                onMetricClick = { navController.navigate(MetricDetailRoute(it)) },
                            )
                        }
                        composable<MetricDetailRoute> { entry ->
                            MetricDetailScreen(
                                viewModel = entry.sharedKoinViewModel(navController),
                                metricKey = entry.toRoute<MetricDetailRoute>().metricKey,
                                onBack = { navController.popBackStack() },
                                onDirectSyncClick = { navController.navigate(SettingsRoute) { launchSingleTop = true } },
                            )
                        }
                        composable<HomeRoute> { entry ->
                            HomeScreen(
                                viewModel = entry.sharedKoinViewModel(navController),
                                onSyncClick = {
                                    if (navController.currentDestination?.hasRoute<HomeRoute>() == true) {
                                        navController.navigate(SyncRoute) { launchSingleTop = true }
                                    }
                                },
                                onSettingsClick = {
                                    if (navController.currentDestination?.hasRoute<HomeRoute>() == true) {
                                        navController.navigate(SettingsRoute) { launchSingleTop = true }
                                    }
                                },
                                onDashboardClick = { navigateTab(DashboardRoute) },
                                onLogout = { auth = AuthBootstrap.LoggedOut },
                            )
                        }
                        composable<SettingsRoute> { entry ->
                            SettingsScreen(
                                viewModel = entry.sharedKoinViewModel(navController),
                                onBack = { navController.popBackStack() },
                                onLogout = { auth = AuthBootstrap.LoggedOut },
                            )
                        }
                        composable<SyncRoute> { entry ->
                            SyncScreen(
                                viewModel = entry.sharedKoinViewModel(navController),
                                onBack = { navController.popBackStack() },
                            )
                        }
                    }
                }
            }
        }
    }
}

private suspend fun restoreAuth(
    sessionManager: MiSessionManager,
    tokenStore: TokenStore,
): AuthBootstrap {
    tokenStore.credentials.backfillPlatformDeviceIdIfPresent()
    if (sessionManager.isActive) return AuthBootstrap.LoggedIn

    val credentials = tokenStore.loadCredentials()
    if (credentials == null) {
        // Signed out with no saved account: any saved sign-in password is
        // orphaned (an interrupted logout left it behind). Retry its removal
        // before showing the login screen.
        try {
            tokenStore.clear()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // Retried again on the next signed-out start.
        }
        return AuthBootstrap.LoggedOut
    }
    return if (credentials.serviceToken.isNotBlank() &&
        credentials.userId.isNotBlank() &&
        credentials.ssecurity.isNotBlank()
    ) {
        sessionManager.activate(credentials)
        AuthBootstrap.LoggedIn
    } else {
        AuthBootstrap.LoggedOut
    }
}
