package com.bettermifitness.sync.data

/**
 * Mutual exclusion for session state transitions (activate / clear /
 * refresh publication), so logout or a new sign-in cannot interleave
 * between a refresh's generation check and its client activation.
 */
expect class SessionLock() {
    fun <T> withLock(block: () -> T): T
}
