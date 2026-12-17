package com.bettermifitness.sync.platform

/**
 * Device and OS label for the diagnostics bundle, for example
 * `Android 15 (API 35), Google Pixel 8` or `iOS 18.2, iPhone16,2`.
 * Model-level only: no serial, IMEI, advertising ID or any other
 * per-device identifier.
 */
expect fun diagnosticsPlatformLabel(): String

/** Current locale as a language tag, for example `en-US` or `id-ID`. */
expect fun diagnosticsLocaleTag(): String
