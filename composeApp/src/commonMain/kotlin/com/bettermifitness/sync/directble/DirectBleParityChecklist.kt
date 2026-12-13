package com.bettermifitness.sync.directble

internal object DirectBleParityChecklist {
    fun diagnosticLines(): List<String> = listOf(
        "connect: implemented [CODE]; FE95/Xiaomi SPP V2 transport; Band 10 connection verified [MEASURED]",
        "authentication: implemented [CODE]; account key and BLE V2 handshake verified on Band 10 [MEASURED]",
        "Mi Fitness binding [APK CODE]: `WearBinderV2` queries type 1/id 17; `LocalWearBinderV2` uses " +
            "type 1/id 18, 19, and 25; `PSKWearBinderV2` is the server-backed path; " +
            "health-src8/com/xiaomi/fit/device/bind/{WearBinderV2,LocalWearBinderV2,PSKWearBinderV2}.java",
        "battery: implemented [CODE]; standard battery characteristic plus encrypted fallback",
        "steps: implemented [CODE]; daily-details v4 and summary v5; daily totals matched minute aggregation [MEASURED]",
        "heart-rate: implemented [CODE]; history parser and Health writer; recent samples matched the earlier capture [MEASURED]",
        "resting-HR: implemented [CODE] when daily-summary field is valid; availability on this Band 10 unverified",
        "distance/calories: implemented [CODE] daily summary/details parsing and Health mapping; separate device comparison pending",
        "SpO2: implemented [CODE] parser and Health writer; no Band 10 value was returned earlier [UNVERIFIED]",
        "stress: not implemented for Health; diagnostic parsing exists, but no standard HealthKit/Health Connect record",
        "sleep: implemented [CODE] parser and Health writer; Band 10 file availability remains unverified",
        "workouts: partial [CODE]; supported summary versions and Health workout writes exist, but " +
            "workout detail/GPS file parsing and Health routes are not implemented; " +
            "Freeband retains those raw files",
        "activity files: implemented [CODE] today/past listing, fetch, CRC validation, and parser routing",
        "local persistence: implemented [CODE]; parsed steps, distance, calories, HR/resting HR, SpO2, stress, " +
            "sleep, and workout records are committed to account-scoped SQLDelight storage before Health writes; " +
            "fingerprint uniqueness deduplicates re-fetches and Health-written flags survive app restarts",
        "Health sync: implemented [CODE] from pending local records; stable HealthKit/Health Connect record IDs " +
            "deduplicate this app's cloud/direct writes; exact matching against other apps' Health samples is not " +
            "implemented; Health reads provide disconnected-band latest-value fallback and are optional for writes",
        "history: implemented [CODE]; local database displays today steps, latest stored HR/SpO2/sleep, pending " +
            "Health-write count, and seven days of step totals; Health values appear as fallback only when available",
        "pairing/offline: Mi Cloud is used to discover the paired device and retrieve/store its authentication key; " +
            "cached account-bound keys and profiles allow direct BLE sync without a network connection afterward; " +
            "one-time Mi Cloud history import is not implemented",
        "acknowledgement: never by default; the opt-in Direct-primary policy acknowledges only after parsed files " +
            "and records are persisted and every linked record has a complete successful Health write; the local " +
            "database re-checks file cleanliness, unsupported content, settle age, written rows, and prior ACK state; " +
            "preview/parse-only runs never acknowledge [CODE]",
        "live-HR/steps/activity: implemented [CODE] on Android SettingsScreen.DirectLiveStatsSection and " +
            "iOS SettingsView; authenticated 8/45 start, 8/46 stop, 8/47 field 39 " +
            "(steps 1, calories 2, HR 4, standing-hours 6); " +
            "Freeband MiProtocol.swift:401-412 and BandLink.swift:620-626,697-701,947; 120s cap from " +
            "BandLink.swift:184; receive-time timestamp; Mi Fitness `DeviceModelExtKt.startDeviceHr` " +
            "sends type 8/id 45 and `DistanceHeaderViewHolder.DataHandlerImpl` consumes 8/47 HR; " +
            "wearable-src11/sources/com/xiaomi/fitness/sport/{extension/DeviceModelExtKt.java:263-294," +
            "view/launch/viewholder/DistanceHeaderViewHolder.java:26-35,400-421}; " +
            "Band 10 live hardware validation pending [UNVERIFIED]",
        "live workout stats: implemented [CODE] parser for 8/50 field 42 HR/calories/steps/distance while " +
            "a band workout is active; Gadgetbridge PR #6921 and Freeband docs/CAPABILITIES.md:610; " +
            "8/50 was not found in the inspected Mi Fitness sender/UI sources; live values/hardware not yet " +
            "validated [UNVERIFIED]",
        "standard GATT HR sharing (180D/2A37): not implemented; it requires the band's sharing setting; " +
            "My Band BLE/Services/MiBandUUID.swift:39-43 and BLE/RealtimeHeartRateService.swift:7-12,95-106; " +
            "authenticated BLE V2 protobuf 8/47 is the supported active stream",
        "live Health HR: out of scope for live sessions; the temporary live stream is display-only and never " +
            "writes per-second HR or activity samples to Health [CODE]",
        "phone-started workout control/raw sensor/GPS routes: out of scope; requires workout-control, location, " +
            "and high-rate sensor protocols with significant battery and side effects",
        "notifications: out of scope; Mi Fitness uses type 7/id 0 add and id 1 remove, 7/14 action results, " +
            "and type 2/id 14-15 settings; `BlueToothSender`, `BleNotifyModel`, and `NotifyComponent` " +
            "(wearable-src11/sources/com/xiaomi/fitness/notify); forwarding/settings are not historical sync",
        "alarms: out of scope; Mi Fitness proto alarm list/add/update use type 17/id 0/1/2 and dismiss/snooze " +
            "uses 17/16; 17/6 syncs weekday data; `WearableDeviceModel`, `AlarmConsoleService`, and " +
            "`AlarmWeekdayHelper` (wearable-src9/src10); wearable controls are outside direct sync",
        "weather: out of scope; Mi Fitness sends current/daily/hourly weather as type 10/id 0/1/2, " +
            "pressure as 10/4, UV as 10/12, and city-list/update operations as 10/5 and 10/7; " +
            "`BlueToothSender`, `SyncWeatherManagerImp`, and `WeatherSetViewModel` " +
            "(wearable-src10/src12); these settings/pushes are not historical sync",
        "watch faces: out of scope; watch-face transfer is outside the direct sync scope",
        "find band: out of scope; locate/ring controls are outside the direct sync scope",
        "settings: not implemented for band configuration; app sync, Health, and acknowledgement preferences exist",
        "background: direct auto-sync is experimental [CODE]; Android uses FE95 PendingIntent scan and a " +
            "connected-device WorkManager foreground worker, disconnecting after each sync; iOS uses a stable " +
            "CBCentralManager restoration identifier and opportunistic BGTasks, disconnecting by default; " +
            "a Freeband-style held authenticated session is intentionally not enabled because it occupies the " +
            "exclusive BLE channel and may block Mi Fitness; its idle battery cost has not been measured; " +
            "Android scan errors trigger bounded WorkManager " +
            "re-arming and Bluetooth-state changes restore the scan; Android does not retain a permanent link; " +
            "force-quit/OS scheduling and iOS 26 AccessorySetupKit rules limit wake-ups",
        "Mi Fitness Android background [APK CODE]: `FitnessAutoSyncService` schedules Job 1999 every 900000 ms; " +
            "after config/interval checks, it calls `syncDataAuto` only when the current device is already " +
            "connected, otherwise it falls back to server sync; `SyncComponent.backStageConnect` registers " +
            "handlers in the :device process and on-connect callbacks, not an explicit periodic BLE scan; " +
            "wearable-src9/sources/com/xiaomi/fit/fitness/request/FitnessAutoSyncService.java:11-12,45-52,80-124; " +
            "wearable-src12/sources/com/xiaomi/fitness/sync/init/SyncComponent.java:60-90",
        "background design sources [CODE]: Freeband docs/STAY-CONNECTED.md documents a held authenticated " +
            "session for event-driven features, but it can block Mi Fitness; Apple CoreBluetooth restoration " +
            "requires a stable ID and willRestoreState handling; Android recommends PendingIntent scans or " +
            "companion presence for wake-up and a connected-device foreground service for long work; this app " +
            "uses short disconnect-after-sync sessions to preserve Mi Fitness access",
        "live protocol sources [CODE]: Freeband MiProtocol.swift, BandLink.swift, and docs/CAPABILITIES.md 12.2; " +
            "CAPABILITIES.md:464/610; Gadgetbridge PR #6921 decodes subtype 50 field 42, " +
            "including Band 10 frame coverage",
        "Mi Fitness file commands [APK CODE]: `FitnessWearPbImpl` uses type 8/id 1 today IDs, 2 history IDs, " +
            "3/4 file requests, and type 8/id 5 file confirmation; `FitnessReceiverHandler` routes type 102 chunks to " +
            "`FitnessDataReceiver`, which checks segment order and optional CRC32; " +
            "health-src8/sources/com/xiaomi/fit/fitness/device/mi/{send/FitnessWearPbImpl.java:60-108," +
            "receive/FitnessReceiverHandler.java:13-22,receive/FitnessDataReceiver.java:84-111,121-139}",
        "Mi Fitness file ID/layout [APK CODE]: `FitnessDataId` is 7 bytes: little-endian timestamp, " +
            "15-minute timezone offset, version, then a kind byte (daily/sport bit, type bits, 2-bit file type); " +
            "health-src8/sources/com/xiaomi/fit/data/common/data/mi/FitnessDataId.java:193-210,246-294",
        "Mi Fitness parser routing [APK CODE]: daily type 0/file 0 is a daily record and file 1 a daily report; " +
            "daily types 2/3/8 are daytime/night/all-day sleep; sport data uses file 0 record, 1 report, " +
            "2 GPS, 3 recovery-rate; `FitnessDataParser` " +
            "(health-src8/sources/com/xiaomi/fit/fitness/parser/FitnessDataParser.java:18-80)",
        "Mi Fitness file ACK [APK CODE]: type 8/id 5 is a file-level confirmation after the parse-success " +
            "path in `FitnessDeviceSyncManager`/`FitnessDataSyncBaseImpl`; this is distinct from SPP V2 " +
            "per-frame transport ACKs; this app keeps file ACK disabled by default and only offers it after " +
            "successful Health writes; health-src8/.../FitnessDeviceSyncManager.java:225-234,586-600 and " +
            ".../FitnessDataSyncBaseImpl.java:157-170,302-306",
        "Mi Fitness sleep write-back [APK CODE]: after a newly parsed daily type 8 file, " +
            "`FitnessDeviceSyncManager` calls `SleepSegmentUtils`, which writes the phone-computed sleep result " +
            "with type 8/id 41; seven-day-capable devices receive up to 7 days; this is not a raw-sleep fetch; " +
            "health-src8/sources/com/xiaomi/fit/fitness/device/mi/parse/utils/SleepSegmentUtils.java:103-117,126-207",
        "activity sources [CODE]: Freeband docs/ACTIVITY.md and ActivityFiles.swift; Gadgetbridge Xiaomi parsers; " +
            "Mi Fitness `FitnessDataId`, `FitnessDataReceiver`, `FitnessDataParser`, and `FitnessWearPbImpl` " +
            "(health-src8; protocol facts only)",
        "reference scope: NOOP's Xiaomi path imports Mi Fitness export files; its experimental Mi Band BLE " +
            "scanner is no-auth live-HR discovery only; OpenValens v1.2.0 lists Smart Band 10 direct BLE " +
            "support but publishes no equivalent live/background protocol detail; BandBridge's App Store " +
            "listing advertises health data, watch faces, controls, weather and alarms, but has no source code " +
            "for protocol comparison",
        "APK research scope [APK CODE]: decompiled Mi Fitness wearable 3.60.0i (wearable-src9..12) and " +
            "health 9.9.772 (health-src8); static source is not Band 10 hardware validation; only protocol " +
            "facts and class names were recorded, no proprietary implementation code was copied",
        "limits [UNVERIFIED]: file availability varies with firmware and Mi Fitness history/acknowledgement state",
    )
}
