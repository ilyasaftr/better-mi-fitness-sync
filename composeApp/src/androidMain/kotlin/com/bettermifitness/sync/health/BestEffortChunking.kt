package com.bettermifitness.sync.health

import kotlinx.coroutines.CancellationException

internal suspend fun <T> forEachChunkBestEffort(
    values: List<T>,
    chunkSize: Int,
    action: suspend (List<T>) -> Unit,
    onFailure: (Exception) -> Unit,
) {
    values.chunked(chunkSize).forEach { chunk ->
        try {
            action(chunk)
        } catch (error: CancellationException) {
            throw error
        } catch (error: Exception) {
            onFailure(error)
        }
    }
}
