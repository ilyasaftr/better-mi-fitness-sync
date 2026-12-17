package com.bettermifitness.sync.platform

/**
 * Mutual exclusion for short in-memory state transitions (session
 * activate / clear / refresh publication, log buffer appends), so
 * logout or a new sign-in cannot interleave between a refresh's
 * generation check and its client activation. Lives in the neutral
 * platform package so diagnostics and data can both use it without
 * a package cycle.
 */
expect class SessionLock() {
    fun <T> withLock(block: () -> T): T
}
