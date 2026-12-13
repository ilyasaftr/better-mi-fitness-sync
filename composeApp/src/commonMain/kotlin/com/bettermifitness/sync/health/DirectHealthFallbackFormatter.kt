package com.bettermifitness.sync.health

object DirectHealthFallbackFormatter {
    fun format(snapshot: DirectHealthLatestSnapshot): String? {
        val values = buildList {
            snapshot.steps?.let { add("steps $it") }
            snapshot.heartRateBpm?.let { add("HR $it bpm") }
            snapshot.spo2Percent?.let { add("SpO2 $it%") }
            snapshot.sleepMinutes?.let { add("sleep $it min") }
        }
        return values.takeIf { it.isNotEmpty() }?.joinToString(" · ")
    }
}
