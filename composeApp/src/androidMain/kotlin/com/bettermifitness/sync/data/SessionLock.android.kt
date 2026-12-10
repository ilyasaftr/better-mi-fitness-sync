package com.bettermifitness.sync.data

actual class SessionLock {
    actual fun <T> withLock(block: () -> T): T = synchronized(this, block)
}
