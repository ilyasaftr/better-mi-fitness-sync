package com.bettermifitness.sync.directble

import androidx.compose.runtime.Composable

@Composable
internal actual fun rememberDirectBlePermissionRequest(
    onGranted: () -> Unit,
    onDenied: () -> Unit,
): () -> Unit = onGranted
