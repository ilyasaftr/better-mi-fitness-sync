package com.bettermifitness.sync.di

import androidx.datastore.core.DataStore
import androidx.datastore.preferences.core.PreferenceDataStoreFactory
import androidx.datastore.preferences.core.Preferences
import app.cash.sqldelight.db.SqlDriver
import app.cash.sqldelight.driver.native.NativeSqliteDriver
import com.bettermifitness.sync.data.localstore.db.HealthRecordDatabase
import com.bettermifitness.sync.data.preferences.IosPlatformDeviceIdStore
import com.bettermifitness.sync.data.preferences.PlatformDeviceIdStore
import com.bettermifitness.sync.data.secrets.KeychainSecretStore
import com.bettermifitness.sync.data.secrets.SecretStore
import com.bettermifitness.sync.health.HealthWriter
import com.bettermifitness.sync.notifications.IosNotificationPresenter
import com.bettermifitness.sync.notifications.NotificationPresenter
import kotlinx.cinterop.ExperimentalForeignApi
import okio.Path.Companion.toPath
import org.koin.core.module.Module
import org.koin.dsl.module
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSUserDomainMask

@OptIn(ExperimentalForeignApi::class)
actual fun platformModule(): Module = module {
    single<DataStore<Preferences>> {
        PreferenceDataStoreFactory.createWithPath(
            produceFile = {
                val directory = NSFileManager.defaultManager.URLForDirectory(
                    directory = NSDocumentDirectory,
                    inDomain = NSUserDomainMask,
                    appropriateForURL = null,
                    create = false,
                    error = null,
                )!!
                "${directory.path}/mi_fitness_prefs.preferences_pb".toPath()
            },
        )
    }
    single<SqlDriver> {
        // App-private storage; OS sandbox + device encryption for v1.
        NativeSqliteDriver(HealthRecordDatabase.Schema, "health_records.db")
    }
    single { HealthWriter() }
    single<SecretStore> { KeychainSecretStore() }
    single<PlatformDeviceIdStore> { IosPlatformDeviceIdStore() }
    single<NotificationPresenter> { IosNotificationPresenter() }
}
