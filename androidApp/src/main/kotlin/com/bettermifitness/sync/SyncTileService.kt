package com.bettermifitness.sync

import android.os.Build
import android.os.Handler
import android.os.Looper
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.work.WorkInfo
import androidx.work.WorkManager
import com.bettermifitness.sync.sync.ManualSyncWork
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Quick Settings "Sync now" tile. Enqueues the same one-time work as the
 * launcher shortcut; tile shows active while that work is queued/running.
 */
class SyncTileService : TileService() {
    private var scope: CoroutineScope? = null
    private var observeJob: Job? = null

    override fun onStartListening() {
        super.onStartListening()
        val tileScope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
        scope = tileScope
        observeJob = tileScope.launch {
            WorkManager.getInstance(applicationContext)
                .getWorkInfosByTagFlow(ManualSyncWork.WORK_TAG)
                .collect { infos ->
                    val running = infos.any {
                        it.state == WorkInfo.State.RUNNING ||
                            it.state == WorkInfo.State.ENQUEUED ||
                            it.state == WorkInfo.State.BLOCKED
                    }
                    updateTile(running)
                }
        }
    }

    override fun onStopListening() {
        observeJob?.cancel()
        scope?.cancel()
        scope = null
        super.onStopListening()
    }

    override fun onClick() {
        super.onClick()
        // A tap on the locked shade must not queue a sync for whoever is
        // signed in; require unlock first.
        if (isLocked) {
            unlockAndRun { enqueueSync() }
            return
        }
        enqueueSync()
    }

    private fun enqueueSync() {
        updateTile(running = true)
        ManualSyncWork.enqueue(this) { queued ->
            // Logged out: nothing was queued, do not stay on "Syncing...".
            if (!queued) Handler(Looper.getMainLooper()).post { updateTile(running = false) }
        }
    }

    private fun updateTile(running: Boolean) {
        val tile = qsTile ?: return
        tile.state = if (running) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            tile.subtitle = if (running) getString(R.string.sync_now_tile_syncing) else null
        }
        tile.updateTile()
    }
}
