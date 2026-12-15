package com.bettermifitness.sync.sync

/**
 * The one sync method a user runs. Exactly one source per user, by
 * configuration: [MI_CLOUD] fetches from Mi Fitness cloud and never
 * contacts the band; [DIRECT_BLE] fetches from the band over Bluetooth
 * and never contacts Mi Cloud after first pairing. There is no "both"
 * mode, so no code path may run the other method's ingest as a fallback.
 *
 * Also stored as provenance (`source`) on local-store records.
 */
enum class SyncMethod {
    MI_CLOUD,
    DIRECT_BLE,
    ;

    companion object {
        /** Unknown or missing values fall back to the current default. */
        fun fromStorage(value: String?): SyncMethod =
            entries.firstOrNull { it.name == value } ?: MI_CLOUD
    }
}
