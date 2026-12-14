import org.jetbrains.kotlin.gradle.dsl.JvmTarget

plugins {
    alias(libs.plugins.kotlinMultiplatform)
    alias(libs.plugins.composeMultiplatform)
    alias(libs.plugins.composeCompiler)
    alias(libs.plugins.kotlinxSerialization)
    alias(libs.plugins.sqldelight)
    alias(libs.plugins.androidMultiplatformLibrary)
    alias(libs.plugins.mokoResources)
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
        // Required so composeResources pack into the Android library for the app module.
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
        iosTarget.binaries.framework {
            baseName = "ComposeApp"
            isStatic = true
            // Avoid "Cannot infer a bundle ID … use -Xbinary=bundleId="
            binaryOption("bundleId", "com.bettermifitness.sync.ComposeApp")
            // Export moko APIs (StringDesc.localized(), etc.) to SwiftUI.
            export(libs.moko.resources)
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
            // Explicit Compose coordinates (compose.* aliases deprecated since CMP 1.10)
            implementation(libs.compose.runtime)
            implementation(libs.compose.foundation)
            implementation(libs.compose.ui)
            implementation(libs.compose.material3)
            implementation(libs.compose.components.resources)
            implementation(libs.jetbrains.navigation.compose)
            implementation(project(":miclient"))

            // Shared i18n SSOT (system locale on Android + iOS)
            api(libs.moko.resources)
            api(libs.moko.resources.compose)

            implementation(libs.ktor.client.core)
            implementation(libs.ktor.client.content.negotiation)
            implementation(libs.ktor.serialization.kotlinx.json)
            implementation(libs.ktor.client.logging)
            implementation(libs.ktor.client.auth)

            implementation(libs.kotlinx.serialization.json)
            implementation(libs.kotlinx.coroutines.core)
            implementation(libs.kotlinx.datetime)
            implementation(libs.cryptography.core)
            implementation(libs.cryptography.provider.optimal)
            implementation(libs.cryptography.random)

            implementation(libs.koin.core)
            implementation(libs.koin.compose)
            implementation(libs.koin.compose.viewmodel)
            implementation(libs.koin.compose.viewmodel.navigation)

            implementation(libs.datastore.preferences.core)
            implementation(libs.sqldelight.runtime)
            implementation(libs.coil.compose)
            implementation(libs.coil.network.ktor3)

            implementation(libs.androidx.lifecycle.viewmodel)
            implementation(libs.androidx.lifecycle.runtime.compose)
        }

        androidMain.dependencies {
            implementation(libs.ktor.client.okhttp)
            implementation(libs.androidx.activity.compose)
            implementation(libs.health.connect)
            implementation(libs.androidx.work.runtime)
            implementation(libs.androidx.lifecycle.process)
            implementation(libs.sqldelight.android.driver)
            implementation(libs.lottie.compose)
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

sqldelight {
    databases {
        register("DirectActivityDatabase") {
            packageName.set("com.bettermifitness.sync.directble.db")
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
