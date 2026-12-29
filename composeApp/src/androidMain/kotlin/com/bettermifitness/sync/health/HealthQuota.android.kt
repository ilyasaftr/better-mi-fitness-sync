package com.bettermifitness.sync.health

import android.os.Build

/**
 * True when this failure is a Health Connect quota refusal.
 *
 * Primary signal: platform `HealthConnectException` with error
 * code 7 (`ERROR_RATE_LIMIT_EXCEEDED`, API 34+), found by walking
 * the cause chain because Jetpack connect-client wraps it in
 * `IllegalStateException`. The platform class is matched by name
 * and read reflectively so this stays safe on API 28-33, where
 * the class does not exist. Falls back to the message markers in
 * [HealthQuota.isQuotaExceeded] for the pre-14 Health Connect app
 * path.
 */
fun Throwable.isHealthConnectQuotaExceeded(): Boolean {
    if (Build.VERSION.SDK_INT >= 34) {
        val platformHit = generateSequence(this) { it.cause }.any { failure ->
            failure.javaClass.name == PLATFORM_EXCEPTION_CLASS &&
                runCatching {
                    failure.javaClass.getMethod("getErrorCode").invoke(failure) as? Int
                }.getOrNull() == ERROR_RATE_LIMIT_EXCEEDED
        }
        if (platformHit) return true
    }
    return HealthQuota.isQuotaExceeded(this)
}

private const val PLATFORM_EXCEPTION_CLASS =
    "android.health.connect.HealthConnectException"

/** `HealthConnectException.ERROR_RATE_LIMIT_EXCEEDED` (API 34+). */
private const val ERROR_RATE_LIMIT_EXCEEDED = 7
