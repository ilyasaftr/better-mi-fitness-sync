package com.bettermifitness.sync.ui.components

import androidx.compose.runtime.Composable

/** iOS history sync stays in-app; no notification permission to ask for. */
@Composable
actual fun rememberHistoryNotificationPermissionRequester(): () -> Unit = {}
