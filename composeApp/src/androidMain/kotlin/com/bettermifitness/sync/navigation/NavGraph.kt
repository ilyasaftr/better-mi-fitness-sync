package com.bettermifitness.sync.navigation

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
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
import androidx.navigation.compose.rememberNavController
import com.bettermifitness.sync.data.MiSessionManager
import com.bettermifitness.sync.data.preferences.TokenStore
import com.bettermifitness.sync.notifications.AppNotificationKind
import com.bettermifitness.sync.notifications.NotificationNavigation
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

    // Notification tap routing: session-expired opens login, sync
    // failure opens Sync (handled inside the logged-in graph below).
    val notificationDestination = NotificationNavigation.destination
    LaunchedEffect(notificationDestination, auth) {
        when {
            notificationDestination == null ||
                auth == AuthBootstrap.Loading -> Unit
            notificationDestination == AppNotificationKind.DESTINATION_LOGIN -> {
                NotificationNavigation.consume()
                if (auth == AuthBootstrap.LoggedIn) {
                    auth = AuthBootstrap.LoggedOut
                }
            }
            notificationDestination == AppNotificationKind.DESTINATION_SYNC &&
                auth == AuthBootstrap.LoggedOut -> {
                // Signed out: the login screen is the destination.
                NotificationNavigation.consume()
            }
            else -> Unit
        }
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
            LaunchedEffect(notificationDestination) {
                if (notificationDestination ==
                    AppNotificationKind.DESTINATION_SYNC
                ) {
                    NotificationNavigation.consume()
                    navController.navigate(SyncRoute) { launchSingleTop = true }
                }
            }
            NavHost(
                navController = navController,
                startDestination = HomeRoute,
            ) {
                composable<HomeRoute> { entry ->
                    HomeScreen(
                        viewModel = entry.sharedKoinViewModel(navController),
                        // Guard on the current destination so rapid taps during
                        // the transition cannot stack duplicate screens.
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
                        onLogout = { auth = AuthBootstrap.LoggedOut },
                    )
                }
                composable<SettingsRoute> { entry ->
                    SettingsScreen(
                        viewModel = entry.sharedKoinViewModel(navController),
                        onBack = { navController.popBackStack() },
                        onOpenSync = {
                            if (navController.currentDestination?.hasRoute<SettingsRoute>() == true) {
                                navController.navigate(SyncRoute) { launchSingleTop = true }
                            }
                        },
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
