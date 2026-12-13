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
        "live-HR/steps/activity: implemented [CODE]; authenticated 8/45 start, 8/46 stop, 8/47 field 39 " +
            "(steps 1, calories 2, HR 4, standing-hours 6); " +
            "Freeband MiProtocol.swift:401-412 and BandLink.swift:620-626,697-701,947; 120s cap from " +
            "BandLink.swift:184; receive-time timestamp; Band 10 hardware validation pending [UNVERIFIED]",
        "live workout stats: implemented [CODE] parser for 8/50 field 42 HR/calories/steps/distance while " +
            "a band workout is active; Gadgetbridge PR #6921 and Freeband docs/CAPABILITIES.md:610; " +
            "live values/hardware not yet validated [UNVERIFIED]",
        "standard GATT HR sharing (180D/2A37): not implemented; it requires the band's sharing setting; " +
            "My Band BLE/Services/MiBandUUID.swift:39-43 and BLE/RealtimeHeartRateService.swift:7-12,95-106; " +
            "authenticated BLE V2 protobuf 8/47 is the supported active stream",
        "live Health HR: optional, default preview-only; one plausible HR sample/minute uses shared stable " +
            "Health IDs; no live steps/calories/workout write [CODE]",
        "phone-started workouts/raw sensor/GPS live stream: out of scope; requires workout-control, location, " +
            "and high-rate sensor protocols with significant battery and side effects",
        "notifications: out of scope; notification forwarding is not historical data sync",
        "alarms: out of scope; wearable alarm control is outside the direct sync scope",
        "weather: out of scope; weather push is outside the direct sync scope",
        "watch faces: out of scope; watch-face transfer is outside the direct sync scope",
        "find band: out of scope; locate/ring controls are outside the direct sync scope",
        "settings: not implemented for band configuration; app sync, Health, and acknowledgement preferences exist",
        "background: historical auto-sync is experimental [CODE]; iOS state restoration/OS-opportunistic " +
            "tasks; Android event-driven scan/WorkManager; live streaming remains foreground-only",
        "live protocol sources [CODE]: Freeband MiProtocol.swift, BandLink.swift, and docs/CAPABILITIES.md 12.2; " +
            "CAPABILITIES.md:464/610; Gadgetbridge PR #6921 decodes subtype 50 field 42, " +
            "including Band 10 frame coverage",
        "activity sources [CODE]: Freeband docs/ACTIVITY.md and ActivityFiles.swift; Gadgetbridge Xiaomi parsers",
        "reference scope: NOOP imports Mi Fitness exports, OpenValens lists BLE support, BandBridge focuses on discovery/deployment",
        "license note: Gadgetbridge is AGPL; no reference-project implementation code was copied",
        "limits [UNVERIFIED]: file availability varies with firmware and Mi Fitness history/acknowledgement state",
    )
}
