package com.bettermifitness.sync.directble

internal object DirectAutoSyncPolicy {
    const val BACKGROUND_LOOKBACK_DAYS = 7
    const val EVENT_COOLDOWN_SECONDS = 15 * 60L
    const val RECONNECT_RETRY_LIMIT = 1
    const val RECONNECT_RETRY_DELAY_MS = 1_000L

    fun shouldRetryAfterDisconnect(error: DirectBleException, retries: Int): Boolean =
        retries < RECONNECT_RETRY_LIMIT &&
            (error is DirectBleTransportException || error is DirectBleTimeoutException)
}
