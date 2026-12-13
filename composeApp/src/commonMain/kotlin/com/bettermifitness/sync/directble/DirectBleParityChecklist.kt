package com.bettermifitness.sync.directble

internal object DirectBleParityChecklist {
    fun diagnosticLines(): List<String> = listOf(
        "connect: implemented [CODE]; FE95/Xiaomi SPP V2 transport; Band 10 connection verified [MEASURED]",
        "authentication: implemented [CODE]; account key and BLE V2 handshake verified on Band 10 [MEASURED]",
        "battery: implemented [CODE]; standard battery characteristic plus encrypted fallback",
        "steps: implemented [CODE]; daily-details v4 and summary v5; daily totals matched minute aggregation [MEASURED]",
        "heart-rate: implemented [CODE]; history parser and Health writer; recent samples matched the earlier capture [MEASURED]",
        "resting-HR: implemented [CODE] when daily-summary field is valid; availability on this Band 10 unverified",
        "distance/calories: implemented [CODE] daily summary/details parsing and Health mapping; separate device comparison pending",
        "SpO2: implemented [CODE] parser and Health writer; no Band 10 value was returned earlier [UNVERIFIED]",
        "stress: not implemented for Health; diagnostic parsing exists, but no standard HealthKit/Health Connect record",
        "sleep: implemented [CODE] parser and Health writer; Band 10 file availability remains unverified",
        "workouts: implemented [CODE] for supported summary versions and Health workout writes; " +
            "Freeband leaves detail/GPS raw; this app does not sync those files",
        "activity files: implemented [CODE] today/past listing, fetch, CRC validation, and parser routing",
        "acknowledgement: never by default; opt-in only after a complete, successful Health write [CODE]",
        "live-HR: out of scope; continuous measurement is not historical data sync",
        "notifications: out of scope; notification forwarding is not historical data sync",
        "alarms: out of scope; wearable alarm control is outside the direct sync scope",
        "weather: out of scope; weather push is outside the direct sync scope",
        "watch faces: out of scope; watch-face transfer is outside the direct sync scope",
        "find band: out of scope; locate/ring controls are outside the direct sync scope",
        "settings: not implemented for band configuration; app sync, Health, and acknowledgement preferences exist",
        "background: implemented experimentally [CODE]; iOS disconnects after sync and uses OS-opportunistic " +
            "tasks/state restoration; Android uses event-driven scan/WorkManager; hardware unverified",
        "protocol sources [CODE]: Freeband docs/ACTIVITY.md, docs/STAY-CONNECTED.md, ActivityFiles.swift; Gadgetbridge Xiaomi parsers",
        "reference scope: NOOP imports Mi Fitness exports, OpenValens lists BLE support, BandBridge focuses on discovery/deployment",
        "license note: Gadgetbridge is AGPL; no reference-project implementation code was copied",
        "limits [UNVERIFIED]: file availability varies with firmware and Mi Fitness history/acknowledgement state",
    )
}
