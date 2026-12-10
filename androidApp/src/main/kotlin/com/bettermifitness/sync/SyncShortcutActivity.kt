package com.bettermifitness.sync

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import com.bettermifitness.sync.sync.ManualSyncWork

/** Launcher "Sync now" shortcut: enqueue one-time sync, then open the app. */
class SyncShortcutActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        ManualSyncWork.enqueue(this)
        startActivity(
            Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP),
        )
        finish()
    }
}
