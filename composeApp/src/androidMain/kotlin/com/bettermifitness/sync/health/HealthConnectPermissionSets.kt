package com.bettermifitness.sync.health

internal data class HealthConnectPermissionSets(
    val write: Set<String>,
    val read: Set<String>,
) {
    val requested: Set<String>
        get() = write + read

    fun hasAllWritePermissions(granted: Set<String>): Boolean =
        write.isNotEmpty() && granted.containsAll(write)

    fun missingWritePermissions(granted: Set<String>): Set<String> = write - granted
}
