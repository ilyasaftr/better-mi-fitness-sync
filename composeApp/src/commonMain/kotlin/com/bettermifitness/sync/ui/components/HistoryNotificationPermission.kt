package com.bettermifitness.sync.ui.components

import androidx.compose.runtime.Composable

/**
 * Returns a callback that asks for notification permission when a history
 * sync starts (Android 13+), so progress can show outside the app.
 * No-op where the platform has no equivalent.
 */
@Composable
expect fun rememberHistoryNotificationPermissionRequester(): () -> Unit
