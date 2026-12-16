package com.bettermifitness.sync

expect object DirectAutoSyncPlatform {
    fun configure(enabled: Boolean)
    fun shouldKeepConnectionAlive(): Boolean
    fun nextStateLabel(enabled: Boolean, hasSelectedDevice: Boolean): String
}
