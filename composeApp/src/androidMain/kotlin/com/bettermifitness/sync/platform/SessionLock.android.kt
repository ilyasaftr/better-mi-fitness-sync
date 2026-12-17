package com.bettermifitness.sync.platform

actual class SessionLock {
    actual fun <T> withLock(block: () -> T): T = synchronized(this, block)
}
