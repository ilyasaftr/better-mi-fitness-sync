import org.jetbrains.kotlin.gradle.dsl.JvmTarget
import org.jetbrains.kotlin.gradle.plugin.KotlinPlatformType

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.kotlinxSerialization)
    alias(libs.plugins.sqldelight)
    alias(libs.plugins.androidMultiplatformLibrary)
    alias(libs.plugins.mokoResources)
}

// Compose UI is Android-only (iOS is native SwiftUI), so the Compose
// compiler must not run on the iOS targets, which have no Compose runtime.
composeCompiler {
    targetKotlinPlatforms.set(setOf(KotlinPlatformType.androidJvm))
}

kotlin {
    // Android target via the official Android-KMP library plugin.
    android {
        namespace = "com.bettermifitness.sync.shared"
        // API 37.2 platform (see androidApp note).
        // Must stay at 37.1+: coil3 3.7.x AAR metadata requires compileSdk 37.1 or later.
        compileSdk {
            version = release(37) {
                minorApiLevel = 2
            }
        }
        minSdk = 28
        compilerOptions {
            jvmTarget.set(JvmTarget.JVM_17)
        }
        // Required so androidMain/res drawables pack into the Android library.
        androidResources {
            enable = true
        }
        // Run commonTest on the JVM (e.g. session-refresh policy tests) without a device.
        withHostTest {}
    }

    // iosX64 dropped: Compose Multiplatform 1.11+ no longer ships iosX64 artifacts.
    listOf(
        iosArm64(),
        iosSimulatorArm64()
    ).forEach { iosTarget ->
        // os_log bindings for the AppLog sink (variadic C API wrapped
        // in the .def file; no logging library).
        iosTarget.compilations.getByName("main").cinterops.create("oslog") {
            definitionFile.set(file("src/nativeInterop/cinterop/oslog.def"))
        }
        iosTarget.binaries.framework {
            baseName = "ComposeApp"
            isStatic = true
            // Avoid "Cannot infer a bundle ID … use -Xbinary=bundleId="
            binaryOption("bundleId", "com.bettermifitness.sync.ComposeApp")
            // Export moko APIs (StringDesc.localized(), etc.) to SwiftUI.
            export(libs.moko.resources)
            // SQLDelight native driver links the system SQLite.
            linkerOpts("-lsqlite3")
        }
    }

    // Silence expect/actual class Beta warnings (KT-61573) across all targets.
    targets.configureEach {
        compilations.configureEach {
            compileTaskProvider.configure {
                compilerOptions {
                    freeCompilerArgs.add("-Xexpect-actual-classes")
                }
            }
        }
    }

    sourceSets {
        commonMain.dependencies {
            // Shared logic only: no Compose here. Android UI lives in
            // androidMain, iOS UI is native SwiftUI, so the iOS framework
            // carries no Compose dependencies.
            implementation(project(":miclient"))

            // Shared i18n SSOT (system locale on Android + iOS)
            api(libs.moko.resources)

            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.content.negotiation)
            implementation(libs.ktor.serialization.kotlinx.json)
            implementation(libs.ktor.client.logging)
            implementation(libs.ktor.client.auth)

            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.datetime)

            implementation(libs.koin.core)
            // viewModelOf DSL for shared ViewModels (was transitive via koin-compose)
            implementation(libs.koin.core.viewmodel)

            implementation(libs.datastore.preferences.core)
            implementation(libs.sqldelight.runtime)

            implementation(libs.androidx.lifecycle.viewmodel)
        }

        androidMain.dependencies {
            // Android-only Compose UI (explicit coordinates; compose.*
            // aliases deprecated since CMP 1.10)
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.ui)
            implementation(libs.compose.material3)
            implementation(libs.jetbrains.navigation.compose)
            implementation(libs.moko.resources.compose)
            implementation(libs.koin.compose)
            implementation(libs.koin.compose.viewmodel)
            implementation(libs.koin.compose.viewmodel.navigation)
            implementation(libs.coil.compose)
            implementation(libs.coil.network.ktor3)
            implementation(libs.androidx.lifecycle.runtime.compose)

            implementation(libs.ktor.client.okhttp)
            implementation(libs.androidx.activity.compose)
            implementation(libs.health.connect)
            implementation(libs.androidx.work.runtime)
            implementation(libs.androidx.core.ktx)
            implementation(libs.androidx.lifecycle.process)
            implementation(libs.sqldelight.android.driver)
        }

        iosMain.dependencies {
            implementation(libs.ktor.client.darwin)
            implementation(libs.sqldelight.native.driver)
        }

        commonTest.dependencies {
            implementation(kotlin("test"))
            implementation(libs.kotlinx.coroutines.test)
        }

        getByName("androidHostTest").dependencies {
            implementation(kotlin("test"))
            implementation(libs.sqldelight.sqlite.driver)
        }
    }
}

// Local-first record store schema (health_record + destinations + sync runs).
sqldelight {
    databases {
        register("HealthRecordDatabase") {
            packageName.set("com.bettermifitness.sync.data.localstore.db")
            dialect("app.cash.sqldelight:sqlite-3-38-dialect:${libs.versions.sqldelight.get()}")
        }
    }
}

// moko-resources: one strings catalog for Compose + SwiftUI (system language).
multiplatformResources {
    resourcesPackage.set("com.bettermifitness.sync")
    resourcesClassName.set("MR")
    iosBaseLocalizationRegion.set("en")
    iosMinimalDeploymentTarget.set("16.0")
}

// Host (JVM) tests cannot resolve moko string resources: R$string is
// generated by the Android app module and StringDesc localization needs
// an initialized app Context, neither of which exists on the host.
// The 14 tests below touch localized strings, so they are quarantined
// here only; they still run in CI on the iOS simulator (commonTest).
// Everything else in testAndroidHostTest, including the local-store
// androidHostTest suite, runs on the host and in CI.
tasks.withType<org.gradle.api.tasks.testing.Test>().configureEach {
    if (name == "testAndroidHostTest") {
        filter {
            excludeTestsMatching("com.bettermifitness.sync.util.RelativeTimeTest")
            excludeTestsMatching("com.bettermifitness.sync.sync.SyncOutcomeLabelsTest.titles_forKnownStatuses")
            excludeTestsMatching("com.bettermifitness.sync.sync.SyncOutcomeLabelsTest.detail_prefersMessage")
            excludeTestsMatching("com.bettermifitness.sync.sync.SyncOutcomeTest.partialSuccess_fromProgress")
            excludeTestsMatching("com.bettermifitness.sync.sync.HistorySyncEngineTest.partialPeriod_isRetriedAfterCursorAndCompletes")
            excludeTestsMatching("com.bettermifitness.sync.sync.SyncCoordinatorTest.healthUnavailable")
            excludeTestsMatching("com.bettermifitness.sync.sync.SyncCoordinatorTest.inactiveSession_doesNotAttemptPassportRefresh")
            excludeTestsMatching("com.bettermifitness.sync.sync.SyncCoordinatorTest.backgroundRun_recordsBackgroundKeysOnly")
            excludeTestsMatching("com.bettermifitness.sync.sync.SyncCoordinatorTest.missingToken_userInitiated_notLoggedIn")
            excludeTestsMatching("com.bettermifitness.sync.sync.SyncCoordinatorTest.fullSuccess_persistsOutcome")
            excludeTestsMatching("com.bettermifitness.sync.sync.SyncCoordinatorTest.concurrentRun_secondReturnsAlreadyRunning")
            excludeTestsMatching("com.bettermifitness.sync.sync.SyncCoordinatorTest.partialSuccess_mapsCorrectly")
        }
    }
}
