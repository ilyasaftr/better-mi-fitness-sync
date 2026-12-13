package com.bettermifitness.sync.directble

import androidx.compose.runtime.Composable

@Composable
internal expect fun rememberDirectBlePermissionRequest(
    onGranted: () -> Unit,
    onDenied: () -> Unit,
): () -> Unit
