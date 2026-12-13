package com.bettermifitness.sync.di

import com.bettermifitness.sync.data.MiRegionDiscovery
import com.bettermifitness.sync.data.MiSessionManager
import com.bettermifitness.sync.data.ReloginStatePort
import com.bettermifitness.sync.data.SilentRelogin
import com.bettermifitness.sync.data.preferences.CredentialsPort
import com.bettermifitness.sync.data.preferences.CredentialsStore
import com.bettermifitness.sync.data.preferences.ReloginStateStore
import com.bettermifitness.sync.data.preferences.SyncPreferences
import com.bettermifitness.sync.data.preferences.SyncPreferencesPort
import com.bettermifitness.sync.data.preferences.SyncSessionPort
import com.bettermifitness.sync.data.preferences.AvatarStore
import com.bettermifitness.sync.data.preferences.TokenStore
import com.bettermifitness.sync.data.secrets.DirectAuthKeyStore
import com.bettermifitness.sync.directble.DirectBleConnector
import com.bettermifitness.sync.directble.DirectAutoSyncRunner
import com.bettermifitness.sync.directble.DirectActivityStore
import com.bettermifitness.sync.directble.db.DirectActivityDatabase
import com.bettermifitness.sync.data.repository.HealthRepository
import com.bettermifitness.sync.data.repository.HealthSyncRunner
import com.bettermifitness.sync.health.HealthAvailability
import com.bettermifitness.sync.health.HealthPermissionRequester
import com.bettermifitness.sync.health.HealthSampleWriter
import com.bettermifitness.sync.health.HealthStore
import com.bettermifitness.sync.health.DirectHealthSnapshotReader
import com.bettermifitness.sync.health.HealthWriter
import com.bettermifitness.sync.sync.SyncCoordinator
import com.bettermifitness.sync.ui.home.HomeViewModel
import com.bettermifitness.sync.ui.login.LoginViewModel
import com.bettermifitness.sync.ui.settings.SettingsViewModel
import com.bettermifitness.sync.ui.sync.SyncViewModel
import com.mifitness.miclient.auth.MiAuth
import org.koin.core.module.Module
import org.koin.core.module.dsl.viewModelOf
import org.koin.dsl.module

/**
 * Shared Koin graph for Android and iOS.
 * Platform-only factories (DataStore path, HealthWriter instance) live in [platformModule].
 */
fun commonAppModule(): Module = module {
    single { DirectActivityDatabase(get()) }
    single { DirectActivityStore(get()) }
    single { CredentialsStore(get(), get()) }
    single<CredentialsPort> { get<CredentialsStore>() }
    single { SyncPreferences(get()) }
    single<SyncPreferencesPort> { get<SyncPreferences>() }
    single { ReloginStateStore(get()) }
    single<ReloginStatePort> { get<ReloginStateStore>() }
    single {
        SilentRelogin(
            secrets = get(),
            state = get<ReloginStatePort>(),
            login = get<MiAuth>()::loginWithoutVerification,
        )
    }
    single { AvatarStore(get()) }
    single { DirectAuthKeyStore(get()) }
    single { DirectBleConnector() }
    single {
        TokenStore(
            dataStore = get(),
            credentials = get(),
            sync = get(),
            silentRelogin = get(),
            avatarStore = get(),
            directAuthKeys = get(),
            directActivityStore = get(),
        )
    }

    single { MiAuth() }
    single {
        val auth = get<MiAuth>()
        MiSessionManager(
            credentialsStore = get(),
            refreshWithPassToken = { credentials, onRotated ->
                auth.refreshWithPassToken(credentials, onPassTokenRotated = onRotated)
            },
            silentRelogin = get<SilentRelogin>(),
            fetchAvatarIcon = { credentials, onRotated ->
                com.mifitness.miclient.auth.MiAccountAvatar.fetchIconUrl(credentials, onRotated)
            },
        )
    }
    single<SyncSessionPort> { get<MiSessionManager>() }
    single { MiRegionDiscovery() }

    // Platform module registers HealthWriter; bind ISP ports to the same instance.
    single<HealthStore> { get<HealthWriter>() }
    single<HealthSampleWriter> { get<HealthWriter>() }
    single<com.bettermifitness.sync.health.HealthWeightReader> { get<HealthWriter>() }
    single<DirectHealthSnapshotReader> { get<HealthWriter>() }
    single<HealthAvailability> { get<HealthWriter>() }
    single<HealthPermissionRequester> { get<HealthWriter>() }

    single { HealthRepository(get(), get<HealthStore>(), get<SyncPreferences>()) }
    single<HealthSyncRunner> { get<HealthRepository>() }
    single {
        SyncCoordinator(
            session = get<SyncSessionPort>(),
            credentials = get<CredentialsPort>(),
            syncPreferences = get<SyncPreferencesPort>(),
            healthAvailability = get<HealthAvailability>(),
            healthPermissions = get<HealthPermissionRequester>(),
            repository = get<HealthSyncRunner>(),
        )
    }
    single {
        DirectAutoSyncRunner(
            session = get(),
            tokenStore = get(),
            preferences = get(),
            directAuthKeys = get(),
            connector = get(),
            healthAvailability = get(),
            healthWriter = get(),
            activityStore = get(),
        )
    }

    factory {
        LoginViewModel(
            miAuth = get(),
            sessionManager = get(),
            tokenStore = get(),
            regionDiscovery = get(),
            silentRelogin = get(),
        )
    }
    viewModelOf(::HomeViewModel)
    viewModelOf(::SyncViewModel)
    viewModelOf(::SettingsViewModel)
}
