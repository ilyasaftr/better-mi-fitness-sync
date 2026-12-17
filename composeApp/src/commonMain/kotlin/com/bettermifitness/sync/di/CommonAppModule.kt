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
import com.bettermifitness.sync.data.preferences.SyncedWorkoutStore
import com.bettermifitness.sync.data.preferences.UserPrefsSnapshotPort
import com.bettermifitness.sync.data.localstore.CloudIngestor
import com.bettermifitness.sync.data.localstore.HealthDestinationWriter
import com.bettermifitness.sync.data.localstore.LocalHealthRecordStore
import com.bettermifitness.sync.data.localstore.db.HealthRecordDatabase
import com.bettermifitness.sync.data.preferences.AvatarStore
import com.bettermifitness.sync.data.preferences.TokenStore
import com.bettermifitness.sync.data.repository.HealthRepository
import com.bettermifitness.sync.data.repository.HealthSyncRunner
import com.bettermifitness.sync.health.HealthAvailability
import com.bettermifitness.sync.health.HealthPermissionRequester
import com.bettermifitness.sync.health.HealthRecordDeleter
import com.bettermifitness.sync.health.HealthSampleWriter
import com.bettermifitness.sync.health.HealthStore
import com.bettermifitness.sync.health.HealthWeightReader
import com.bettermifitness.sync.health.HealthWriter
import com.bettermifitness.sync.notifications.NotificationPolicy
import com.bettermifitness.sync.notifications.NotificationPresenter
import com.bettermifitness.sync.notifications.NotificationStatePort
import com.bettermifitness.sync.data.preferences.HistorySyncStore
import com.bettermifitness.sync.sync.DirectBleSyncRunner
import com.bettermifitness.sync.sync.HistorySyncEngine
import com.bettermifitness.sync.sync.MiCloudSyncRunner
import com.bettermifitness.sync.sync.SyncCoordinator
import com.bettermifitness.sync.sync.SyncMethod
import com.bettermifitness.sync.sync.SyncSourceRunner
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
    single { CredentialsStore(get(), get()) }
    single<CredentialsPort> { get<CredentialsStore>() }
    single { SyncPreferences(get()) }
    single<SyncPreferencesPort> { get<SyncPreferences>() }
    single<NotificationStatePort> { get<SyncPreferences>() }
    single {
        NotificationPolicy(
            store = get<NotificationStatePort>(),
            presenter = get<NotificationPresenter>(),
        )
    }
    single<UserPrefsSnapshotPort> { get<SyncPreferences>() }
    single<SyncedWorkoutStore> { get<SyncPreferences>() }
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
    single { TokenStore(get(), get(), get(), silentRelogin = get<SilentRelogin>(), avatarStore = get()) }

    single { MiAuth() }
    single {
        val auth = get<MiAuth>()
        MiSessionManager(
            credentialsStore = get(),
            refreshWithPassToken = { credentials, onRotated ->
                auth.refreshWithPassToken(credentials, onPassTokenRotated = onRotated)
            },
            silentRelogin = get<SilentRelogin>(),
            notifications = get<NotificationPolicy>(),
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
    single<HealthWeightReader> { get<HealthWriter>() }
    single<HealthAvailability> { get<HealthWriter>() }
    single<HealthPermissionRequester> { get<HealthWriter>() }
    single<HealthRecordDeleter> { get<HealthWriter>() }

    // Local-first record store. Cloud sync ingests into it and Health
    // is written from it by the destination writer (PR B).
    single { HealthRecordDatabase(get()) }
    single { LocalHealthRecordStore(get(), get()) }

    // Stateless local-store pipeline stages, shared as singles.
    single { CloudIngestor(get()) }
    single {
        HealthDestinationWriter(
            store = get(),
            healthWriter = get<HealthSampleWriter>(),
            deleter = get<HealthRecordDeleter>(),
        )
    }
    single {
        HealthRepository(
            session = get(),
            healthWeightReader = get(),
            syncedWorkouts = get<SyncedWorkoutStore>(),
            localStore = get(),
            ingestor = get(),
            destinationWriter = get(),
        )
    }
    single<HealthSyncRunner> { get<HealthRepository>() }

    // One runner per configured sync method; the coordinator
    // dispatches by SyncMethod and never falls back to the other
    // source. Direct BLE is a Skipped stub until BLE ingest lands.
    single {
        MiCloudSyncRunner(
            session = get<SyncSessionPort>(),
            credentials = get<CredentialsPort>(),
            repository = get<HealthSyncRunner>(),
        )
    }
    single { DirectBleSyncRunner() }
    single<Map<SyncMethod, SyncSourceRunner>> {
        mapOf(
            SyncMethod.MI_CLOUD to get<MiCloudSyncRunner>(),
            SyncMethod.DIRECT_BLE to get<DirectBleSyncRunner>(),
        )
    }
    single {
        SyncCoordinator(
            session = get<SyncSessionPort>(),
            syncPreferences = get<SyncPreferencesPort>(),
            healthAvailability = get<HealthAvailability>(),
            healthPermissions = get<HealthPermissionRequester>(),
            runners = get(),
            notifications = get<NotificationPolicy>(),
        )
    }

    factory {
        LoginViewModel(
            miAuth = get(),
            sessionManager = get(),
            tokenStore = get(),
            regionDiscovery = get(),
            silentRelogin = get(),
            notifications = get<NotificationPolicy>(),
        )
    }
    single<HistorySyncStore> { get<SyncPreferences>() }
    single {
        HistorySyncEngine(
            coordinator = get(),
            store = get<HistorySyncStore>(),
            session = get<SyncSessionPort>(),
            syncPreferences = get<SyncPreferencesPort>(),
        )
    }

    viewModelOf(::HomeViewModel)
    viewModelOf(::SyncViewModel)
    viewModelOf(::SettingsViewModel)
}
