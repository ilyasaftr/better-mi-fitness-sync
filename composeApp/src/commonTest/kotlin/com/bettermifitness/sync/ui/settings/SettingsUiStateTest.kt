package com.bettermifitness.sync.ui.settings

import com.bettermifitness.sync.data.preferences.UserPrefsSnapshot
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SettingsUiStateTest {
    @Test
    fun unloadedPreferencesKeepSettingsNotReady() {
        val state = settingsUiState().withPreferences(UserPrefsSnapshot())

        assertFalse(state.prefsReady)
        assertEquals(emptySet(), state.enabledMetrics)
        assertEquals(7, state.rangeDays)
        assertFalse(state.autoSync)
    }

    @Test
    fun cachedPreferencesSeedInitialSettingsState() {
        val enabledMetrics = setOf("steps", "sleep")
        val state = settingsUiState().withPreferences(
            UserPrefsSnapshot(
                ready = true,
                enabledMetrics = enabledMetrics,
                syncRangeDays = 30,
                autoSync = true,
            ),
        )

        assertTrue(state.prefsReady)
        assertEquals(enabledMetrics, state.enabledMetrics)
        assertEquals(30, state.rangeDays)
        assertTrue(state.autoSync)
    }

    private fun settingsUiState() = SettingsUiState(
        lastBackgroundSyncLabel = "",
        lastBackgroundStatusTitle = "",
        lastBackgroundDetail = "",
        lastSyncLabel = "",
        lastSyncStatusTitle = "",
        lastSyncDetail = "",
    )
}
