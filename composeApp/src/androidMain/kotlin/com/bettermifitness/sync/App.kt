package com.bettermifitness.sync

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.material3.MaterialTheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.dp
import com.bettermifitness.sync.data.preferences.SyncPreferences
import com.bettermifitness.sync.navigation.NavGraph
import com.bettermifitness.sync.theme.BetterMiFitnessSyncTheme
import org.koin.compose.koinInject

@Composable
fun App() {
    val syncPreferences = koinInject<SyncPreferences>()
    val prefs by syncPreferences.snapshot.collectAsState()
    BetterMiFitnessSyncTheme(dynamicColor = prefs.dynamicColor) {
        // Large screens (tablet/foldable): cap content at 640dp, centered,
        // instead of stretching rows edge to edge.
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(MaterialTheme.colorScheme.background),
            contentAlignment = Alignment.TopCenter,
        ) {
            Box(
                modifier = Modifier
                    .widthIn(max = 640.dp)
                    .fillMaxSize(),
            ) {
                NavGraph()
            }
        }
    }
}
