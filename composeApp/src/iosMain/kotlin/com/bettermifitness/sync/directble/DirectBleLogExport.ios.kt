package com.bettermifitness.sync.directble

import androidx.compose.runtime.Composable

@Composable
internal actual fun rememberDirectBleLogExportActions(): DirectBleLogExportActions =
    object : DirectBleLogExportActions {
        // The iOS Settings screen provides native Files and share-sheet actions.
        override fun save(fileName: String, content: String) = Unit
        override fun share(fileName: String, content: String) = Unit
    }
