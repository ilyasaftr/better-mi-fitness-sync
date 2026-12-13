package com.bettermifitness.sync.directble

internal object DirectAutoSyncPolicy {
    const val BACKGROUND_LOOKBACK_DAYS = 1
    const val EVENT_COOLDOWN_SECONDS = 15 * 60L
    const val RECONNECT_RETRY_LIMIT = 1
    const val RECONNECT_RETRY_DELAY_MS = 1_000L

    fun shouldRetryAfterDisconnect(error: DirectBleException, retries: Int): Boolean =
        retries < RECONNECT_RETRY_LIMIT &&
            (error is DirectBleTransportException || error is DirectBleTimeoutException)

    fun acknowledgementFileIds(
        preview: MiWearActivityPreview,
        result: DirectHealthSyncResult,
        nowEpochSeconds: Long,
    ): List<MiWearActivityFileId> {
        if (preview.warnings.isNotEmpty()) return emptyList()
        if (preview.recordCounts["stress"].orZero() > 0) return emptyList()
        if (preview.activityLevelCounts.isNotEmpty() || preview.activityTypeCounts.isNotEmpty()) {
            return emptyList()
        }
        if (result.metrics.isEmpty() || result.metrics.none { it.written > 0 }) return emptyList()
        if (result.metrics.any { metric ->
                metric.failed > 0 ||
                    metric.skipped > 0 ||
                    metric.unsupported > 0 ||
                    metric.candidates != metric.written
            }
        ) {
            return emptyList()
        }
        return preview.acknowledgementCandidates(nowEpochSeconds)
    }

    private fun Int?.orZero(): Int = this ?: 0
}
