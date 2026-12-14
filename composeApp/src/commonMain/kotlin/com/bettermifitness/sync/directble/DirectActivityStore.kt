package com.bettermifitness.sync.directble

import com.bettermifitness.sync.data.api.ActiveCaloriesSample
import com.bettermifitness.sync.data.api.DistanceSample
import com.bettermifitness.sync.data.api.HeartRateSample
import com.bettermifitness.sync.data.api.SleepSession
import com.bettermifitness.sync.data.api.SpO2Sample
import com.bettermifitness.sync.data.api.StepsRecord
import com.bettermifitness.sync.data.api.TemperatureSample
import com.bettermifitness.sync.data.api.Vo2MaxSample
import com.bettermifitness.sync.data.api.WorkoutSession
import com.bettermifitness.sync.directble.db.DirectActivityDatabase
import com.bettermifitness.sync.directble.db.Direct_activity_record
import com.bettermifitness.sync.directble.db.Direct_device_profile
import com.bettermifitness.sync.health.HealthRecordIds
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.decodeFromString
import kotlin.time.Clock

private const val SOURCE_XIAOMI_BLE = "xiaomi_ble"

internal data class DirectActivityRecordInput(
    val fingerprint: String,
    val deviceId: String,
    val fileId: String,
    val metric: String,
    val timestampSeconds: Long,
    val endTimestampSeconds: Long? = null,
    val timezoneQuarterHours: Int? = null,
    val value: Double? = null,
    val source: String = SOURCE_XIAOMI_BLE,
    val payloadJson: String,
    val observedAtSeconds: Long,
)

internal data class DirectActivityFileInput(
    val deviceId: String,
    val fileId: String,
    val parsedRecordCount: Int,
    val parsedJson: String,
    val unsupportedRecordCount: Int,
    val warningCount: Int,
    val lastSeenAtSeconds: Long,
)

internal data class DirectActivityPersistResult(
    val insertedRecords: Int,
    val duplicatesSkipped: Int,
    val storedFiles: Int,
    val persistedParsedRecords: Int,
)

internal data class DirectStoredActivityFile(
    val deviceId: String,
    val fileId: MiWearActivityFileId,
    val parsedRecordCount: Int,
    val persistedRecordCount: Int,
    val unsupportedRecordCount: Int,
    val warningCount: Int,
    val parsedRecords: MiWearActivityFileRecords,
)

data class DirectActivityDaySummary(
    val date: String,
    val steps: Int,
)

data class DirectMetricDay(
    val date: String,
    val steps: Int? = null,
    val activeCalories: Int? = null,
    val distanceMeters: Int? = null,
    val sleepMinutes: Int? = null,
    val avgHeartRateBpm: Int? = null,
    val restingHeartRateBpm: Int? = null,
    val spo2Percent: Int? = null,
    val stress: Int? = null,
)

data class DirectActivityHistory(
    val recordCount: Int = 0,
    val pendingHealthWriteCount: Int = 0,
    val todaySteps: Int? = null,
    val latestHeartRateBpm: Int? = null,
    val latestSpo2Percent: Int? = null,
    val latestSleepMinutes: Int? = null,
    val recentSteps: List<DirectActivityDaySummary> = emptyList(),
    val latestRestingHeartRateBpm: Int? = null,
    val latestStress: Int? = null,
    val todayActiveCalories: Int? = null,
    val todayDistanceMeters: Int? = null,
    val sleepDeepMinutes: Int? = null,
    val sleepLightMinutes: Int? = null,
    val sleepRemMinutes: Int? = null,
    val sleepAwakeMinutes: Int? = null,
    val sleepStartEpochSeconds: Long? = null,
    val sleepEndEpochSeconds: Long? = null,
    val latestHrvMs: Int? = null,
    val lastObservedEpochSeconds: Long? = null,
    val dailySeries: List<DirectMetricDay> = emptyList(),
)

@Serializable
internal data class DirectStressValue(
    val timestampSeconds: Long,
    val value: Int,
)

class DirectActivityStore(
    private val database: DirectActivityDatabase,
) {
    private val queries = database.directActivityQueries
    private val mutex = Mutex()
    private val json = Json {
        allowStructuredMapKeys = true
        encodeDefaults = true
        ignoreUnknownKeys = true
    }

    internal suspend fun persistPreview(
        accountId: String,
        deviceId: String,
        preview: MiWearActivityPreview,
        nowEpochSeconds: Long = Clock.System.now().epochSeconds,
    ): DirectActivityPersistResult {
        val records = MiWearDirectHealthMapper.map(preview)
        return persistBatch(
            accountId = accountId,
            records = records.toStoredInputs(deviceId, preview, nowEpochSeconds),
            files = preview.parsedFiles.map { file ->
                DirectActivityFileInput(
                    deviceId = deviceId,
                    fileId = file.fileId.encode().toHex(),
                    parsedRecordCount = file.recordCount.coerceAtLeast(0),
                    parsedJson = json.encodeToString(file),
                    unsupportedRecordCount = file.unsupportedCount(),
                    warningCount = if (file.warningCode == null) 0 else 1,
                    lastSeenAtSeconds = nowEpochSeconds,
                )
            },
        )
    }

    internal suspend fun persistBatch(
        accountId: String,
        records: List<DirectActivityRecordInput>,
        files: List<DirectActivityFileInput>,
    ): DirectActivityPersistResult = mutex.withLock {
        require(accountId.isNotBlank())
        val before = queries.getAccountRecordCount(accountId).executeAsOne()
        database.transaction {
            records.forEach { record ->
                queries.insertRecord(
                    accountId = accountId,
                    fingerprint = record.fingerprint,
                    deviceId = record.deviceId,
                    fileId = record.fileId,
                    metric = record.metric,
                    timestampSeconds = record.timestampSeconds,
                    endTimestampSeconds = record.endTimestampSeconds,
                    timezoneQuarterHours = record.timezoneQuarterHours?.toLong(),
                    value_ = record.value,
                    source = record.source,
                    payloadJson = record.payloadJson,
                    observedAtSeconds = record.observedAtSeconds,
                )
            }
            files.forEach { file ->
                queries.upsertActivityFile(
                    accountId = accountId,
                    deviceId = file.deviceId,
                    fileId = file.fileId,
                    parsedRecordCount = file.parsedRecordCount.toLong(),
                    parsedJson = file.parsedJson,
                    persistedRecordCount = file.parsedRecordCount.toLong(),
                    unsupportedRecordCount = file.unsupportedRecordCount.toLong(),
                    warningCount = file.warningCount.toLong(),
                    lastSeenAtSeconds = file.lastSeenAtSeconds,
                )
            }
        }
        val after = queries.getAccountRecordCount(accountId).executeAsOne()
        val inserted = (after - before).coerceAtLeast(0).toInt()
        DirectActivityPersistResult(
            insertedRecords = inserted,
            duplicatesSkipped = (records.size - inserted).coerceAtLeast(0),
            storedFiles = files.size,
            persistedParsedRecords = files.sumOf { it.parsedRecordCount },
        )
    }

    internal suspend fun pendingRecords(accountId: String): List<DirectStoredActivityRecord> =
        mutex.withLock {
            queries.getPendingRecords(accountId).executeAsList().map { it.toDomain() }
        }

    internal suspend fun pendingHealthData(accountId: String): PendingDirectHealthData = mutex.withLock {
        val pending = queries.getPendingRecords(accountId)
            .executeAsList()
            .map { it.toDomain() }
            .newestPerMetricTimestamp()
        PendingDirectHealthData(
            records = pending,
            data = pending.toHealthData(),
        )
    }

    internal suspend fun markMetricTimestampWritten(
        accountId: String,
        metric: String,
        timestampSeconds: Long,
    ) = mutex.withLock {
        queries.markRecordsAtTimeHealthWritten(accountId, metric, timestampSeconds)
    }

    internal suspend fun markFilesHealthWritten(accountId: String, deviceId: String) = mutex.withLock {
        val ready = queries.getAccountFiles(accountId).executeAsList()
            .filter {
                it.deviceId == deviceId &&
                    it.parsedRecordCount > 0L &&
                    it.persistedRecordCount >= it.parsedRecordCount &&
                    it.unsupportedRecordCount == 0L &&
                    it.warningCount == 0L
            }
        database.transaction {
            ready.forEach { file ->
                queries.markFileHealthWritten(accountId, deviceId, file.fileId)
            }
        }
    }

    internal suspend fun readyFilesToAcknowledge(
        accountId: String,
        nowEpochSeconds: Long = Clock.System.now().epochSeconds,
    ): List<DirectStoredActivityFile> =
        mutex.withLock {
            queries.getReadyToAcknowledgeFiles(accountId).executeAsList().mapNotNull { row ->
                val parsedFile = runCatching {
                    json.decodeFromString<MiWearActivityFileRecords>(row.parsedJson)
                }.getOrNull() ?: return@mapNotNull null
                val decodedId = row.fileId.fromHex()?.let(MiWearActivityFileId::decode)
                    ?: return@mapNotNull null
                if (parsedFile.fileId != decodedId) return@mapNotNull null
                if (decodedId !in MiWearActivityFileAcknowledger.eligibleFiles(
                        listOf(parsedFile),
                        nowEpochSeconds,
                    )
                ) {
                    return@mapNotNull null
                }
                DirectStoredActivityFile(
                    deviceId = row.deviceId,
                    fileId = decodedId,
                    parsedRecordCount = row.parsedRecordCount.toInt(),
                    persistedRecordCount = row.persistedRecordCount.toInt(),
                    unsupportedRecordCount = row.unsupportedRecordCount.toInt(),
                    warningCount = row.warningCount.toInt(),
                    parsedRecords = parsedFile,
                )
            }
        }

    internal suspend fun markFileAckDelivered(accountId: String, deviceId: String, fileId: MiWearActivityFileId) =
        mutex.withLock {
            queries.markFileAckDelivered(accountId, deviceId, fileId.encode().toHex())
        }

    internal suspend fun saveDeviceProfile(accountId: String, target: DirectBleTarget) = mutex.withLock {
        queries.upsertDeviceProfile(
            accountId = accountId,
            deviceId = target.deviceId,
            name = target.name,
            model = target.model,
            bluetoothAddress = target.bluetoothAddress.orEmpty(),
            region = target.region,
            updatedAtSeconds = Clock.System.now().epochSeconds,
        )
    }

    internal suspend fun deviceProfile(accountId: String, deviceId: String): DirectBleTarget? = mutex.withLock {
        queries.getDeviceProfile(accountId, deviceId)
            .executeAsOneOrNull()
            ?.toTarget()
    }

    internal suspend fun deviceProfiles(accountId: String): List<DirectBleTarget> = mutex.withLock {
        queries.getAccountDeviceProfiles(accountId)
            .executeAsList()
            .map { it.toTarget() }
    }

    internal suspend fun history(
        accountId: String,
        nowEpochSeconds: Long = Clock.System.now().epochSeconds,
    ): DirectActivityHistory = mutex.withLock {
        val all = queries.getAccountRecords(accountId)
            .executeAsList()
            .map { it.toDomain() }
            .newestPerMetricTimestamp()
        val stepRecords = all.filter { it.metric == METRIC_STEPS }
        val stepsByDay = stepRecords.groupBy { it.localDayStart() }
            .mapValues { (_, rows) -> rows.sumOf { it.value?.toInt() ?: 0 } }
        val timezoneQuarterHours = stepRecords.maxByOrNull { it.timestampSeconds }
            ?.timezoneQuarterHours ?: 0
        val todayStart = dayStart(nowEpochSeconds, timezoneQuarterHours)
        val recentDays = (0L until HISTORY_DAYS).mapNotNull { offset ->
            val day = todayStart - offset * SECONDS_PER_DAY
            val value = stepsByDay[day] ?: return@mapNotNull null
            DirectActivityDaySummary(
                date = kotlin.time.Instant.fromEpochSeconds(
                    day + timezoneQuarterHours * SECONDS_PER_QUARTER_HOUR,
                ).toString().take(10),
                steps = value,
            )
        }
        val latestHeartRate = all.firstOrNull { it.metric == METRIC_HEART_RATE }?.value?.toInt()
        val latestSpo2 = all.firstOrNull { it.metric == METRIC_SPO2 }?.value?.toInt()
        val latestSleep = all.firstOrNull { it.metric == METRIC_SLEEP }
        val latestSleepMinutes = latestSleep?.value?.toInt()
        val sleepSession = latestSleep?.let { it.toRecordOrNull() as? SleepSession }
        fun stageMinutes(stage: Int): Int? = sleepSession?.stages
            ?.filter { it.stage == stage }
            ?.sumOf { ((it.endTime - it.startTime) / 60).toInt() }
            ?.takeIf { sleepSession.stages.isNotEmpty() }
        fun todaySum(metric: String): Int? = all
            .filter { it.metric == metric && dayStart(it.timestampSeconds, timezoneQuarterHours) == todayStart }
            .takeIf { it.isNotEmpty() }
            ?.sumOf { it.value ?: 0.0 }?.toInt()
        val todaySteps = stepsByDay[todayStart]
        fun daySum(day: Long, metric: String): Int? = all
            .filter { it.metric == metric && dayStart(it.timestampSeconds, timezoneQuarterHours) == day }
            .takeIf { it.isNotEmpty() }?.sumOf { it.value ?: 0.0 }?.toInt()
        fun dayAvg(day: Long, metric: String): Int? = all
            .filter { it.metric == metric && dayStart(it.timestampSeconds, timezoneQuarterHours) == day }
            .mapNotNull { it.value }.takeIf { it.isNotEmpty() }?.average()?.toInt()
        val dailySeries = (29L downTo 0L).map { offset ->
            val day = todayStart - offset * SECONDS_PER_DAY
            DirectMetricDay(
                date = kotlin.time.Instant.fromEpochSeconds(
                    day + timezoneQuarterHours * SECONDS_PER_QUARTER_HOUR,
                ).toString().take(10),
                steps = stepsByDay[day],
                activeCalories = daySum(day, METRIC_ACTIVE_CALORIES),
                distanceMeters = daySum(day, METRIC_DISTANCE),
                sleepMinutes = daySum(day, METRIC_SLEEP),
                avgHeartRateBpm = dayAvg(day, METRIC_HEART_RATE),
                restingHeartRateBpm = dayAvg(day, METRIC_RESTING_HEART_RATE),
                spo2Percent = dayAvg(day, METRIC_SPO2),
                stress = dayAvg(day, METRIC_STRESS),
            )
        }
        DirectActivityHistory(
            recordCount = queries.getAccountRecordCount(accountId).executeAsOne().toInt(),
            pendingHealthWriteCount = queries.getPendingRecordCount(accountId).executeAsOne().toInt(),
            todaySteps = todaySteps,
            latestHeartRateBpm = latestHeartRate,
            latestSpo2Percent = latestSpo2,
            latestSleepMinutes = latestSleepMinutes,
            recentSteps = recentDays,
            latestRestingHeartRateBpm = all.firstOrNull {
                it.metric == METRIC_RESTING_HEART_RATE
            }?.value?.toInt(),
            latestStress = all.firstOrNull { it.metric == METRIC_STRESS }?.value?.toInt(),
            todayActiveCalories = todaySum(METRIC_ACTIVE_CALORIES),
            todayDistanceMeters = todaySum(METRIC_DISTANCE),
            sleepDeepMinutes = stageMinutes(2),
            sleepLightMinutes = stageMinutes(3),
            sleepRemMinutes = stageMinutes(4),
            sleepAwakeMinutes = stageMinutes(5),
            sleepStartEpochSeconds = sleepSession?.startTime,
            sleepEndEpochSeconds = sleepSession?.endTime,
            latestHrvMs = sleepSession?.avgHrvMs,
            lastObservedEpochSeconds = all.maxOfOrNull { it.observedAtSeconds },
            dailySeries = dailySeries,
        )
    }

    internal suspend fun counts(accountId: String): Pair<Int, Int> = mutex.withLock {
        queries.getAccountRecordCount(accountId).executeAsOne().toInt() to
            queries.getPendingRecordCount(accountId).executeAsOne().toInt()
    }

    internal suspend fun clearAccount(accountId: String) = mutex.withLock {
        database.transaction {
            queries.clearAccountRecords(accountId)
            queries.clearAccountFiles(accountId)
            queries.clearAccountDeviceProfile(accountId)
        }
    }

    internal suspend fun clearAll() = mutex.withLock {
        database.transaction {
            queries.clearAllDirectData()
            queries.clearAllFiles()
            queries.clearAllDeviceProfiles()
        }
    }

    private fun MiWearDirectHealthData.toStoredInputs(
        deviceId: String,
        preview: MiWearActivityPreview,
        observedAtSeconds: Long,
    ): List<DirectActivityRecordInput> = buildList {
        steps.forEach { sample ->
            addRecord(
                metric = METRIC_STEPS,
                timestamp = sample.date.toLongOrNull() ?: return@forEach,
                end = sample.endTime,
                timezone = sample.tzIn15Min,
                value = sample.steps.toDouble(),
                payload = sample,
                deviceId = deviceId,
                preview = preview,
                observedAtSeconds = observedAtSeconds,
            )
        }
        distance.forEach { sample ->
            addRecord(
                METRIC_DISTANCE,
                sample.startTime,
                sample.endTime,
                sample.tzIn15Min,
                sample.meters,
                sample,
                deviceId,
                preview,
                observedAtSeconds,
            )
        }
        activeCalories.forEach { sample ->
            addRecord(
                METRIC_ACTIVE_CALORIES,
                sample.startTime,
                sample.endTime,
                sample.tzIn15Min,
                sample.kilocalories,
                sample,
                deviceId,
                preview,
                observedAtSeconds,
            )
        }
        heartRate.forEach { sample ->
            addRecord(
                METRIC_HEART_RATE,
                sample.timestamp,
                null,
                sample.tzIn15Min,
                sample.bpm.toDouble(),
                sample,
                deviceId,
                preview,
                observedAtSeconds,
            )
        }
        restingHeartRate.forEach { sample ->
            addRecord(
                METRIC_RESTING_HEART_RATE,
                sample.timestamp,
                null,
                sample.tzIn15Min,
                sample.bpm.toDouble(),
                sample,
                deviceId,
                preview,
                observedAtSeconds,
            )
        }
        spo2.forEach { sample ->
            addRecord(
                METRIC_SPO2,
                sample.timestamp,
                null,
                sample.tzIn15Min,
                sample.percentage.toDouble(),
                sample,
                deviceId,
                preview,
                observedAtSeconds,
            )
        }
        stressValues.forEach { sample ->
            val payload = DirectStressValue(sample.timestampSeconds, sample.value)
            addRecord(
                METRIC_STRESS,
                sample.timestampSeconds,
                null,
                null,
                sample.value.toDouble(),
                payload,
                deviceId,
                preview,
                observedAtSeconds,
            )
        }
        temperature.forEach { sample ->
            addRecord(
                METRIC_TEMPERATURE,
                sample.timestamp,
                null,
                sample.tzIn15Min,
                sample.bodyCelsius,
                sample,
                deviceId,
                preview,
                observedAtSeconds,
            )
        }
        vo2Max.forEach { sample ->
            addRecord(
                METRIC_VO2_MAX,
                sample.timestamp,
                null,
                sample.tzIn15Min,
                sample.mlPerKgMin,
                sample,
                deviceId,
                preview,
                observedAtSeconds,
            )
        }
        sleep.forEach { sample ->
            addRecord(
                METRIC_SLEEP,
                sample.startTime,
                sample.endTime,
                sample.tzIn15Min,
                ((sample.endTime - sample.startTime) / 60).toDouble(),
                sample,
                deviceId,
                preview,
                observedAtSeconds,
            )
        }
        workouts.forEach { sample ->
            addRecord(
                METRIC_WORKOUTS,
                sample.startTime,
                sample.endTime,
                sample.tzIn15Min,
                sample.distanceMeters ?: sample.caloriesKcal,
                sample,
                deviceId,
                preview,
                observedAtSeconds,
            )
        }
    }

    private inline fun <reified T> MutableList<DirectActivityRecordInput>.addRecord(
        metric: String,
        timestamp: Long,
        end: Long?,
        timezone: Int?,
        value: Double?,
        payload: T,
        deviceId: String,
        preview: MiWearActivityPreview,
        observedAtSeconds: Long,
    ) {
        val encodedPayload = json.encodeToString(payload)
        val fingerprint = HealthRecordIds.version(
            metric,
            timestamp,
            end,
            timezone,
            value,
            encodedPayload,
        ).toULong().toString(16)
        add(
            DirectActivityRecordInput(
                fingerprint = fingerprint,
                deviceId = deviceId,
                fileId = preview.sourceFileId(metric, timestamp),
                metric = metric,
                timestampSeconds = timestamp,
                endTimestampSeconds = end,
                timezoneQuarterHours = timezone,
                value = value,
                payloadJson = encodedPayload,
                observedAtSeconds = observedAtSeconds,
            ),
        )
    }

    private fun MiWearActivityPreview.sourceFileId(metric: String, timestamp: Long): String {
        val bucketEnd = timestamp + HEALTH_BUCKET_SECONDS
        val file = parsedFiles.asSequence().filter { parsed ->
            when (metric) {
                METRIC_STEPS, METRIC_DISTANCE, METRIC_ACTIVE_CALORIES ->
                    parsed.minuteSamples.any { it.timestampSeconds in timestamp until bucketEnd }
                METRIC_HEART_RATE ->
                    parsed.heartRates.any { it.timestampSeconds == timestamp } ||
                        parsed.minuteSamples.any { it.timestampSeconds == timestamp && it.heartRate != null }
                METRIC_RESTING_HEART_RATE ->
                    parsed.dailySummary?.restingHeartRateBpm != null &&
                        parsed.fileId.timestampSeconds == timestamp
                METRIC_SPO2 ->
                    parsed.spo2Values.any { it.timestampSeconds == timestamp } ||
                        parsed.minuteSamples.any { it.timestampSeconds == timestamp && it.spo2 != null }
                METRIC_STRESS ->
                    parsed.stressValues.any { it.timestampSeconds == timestamp } ||
                        parsed.minuteSamples.any { it.timestampSeconds == timestamp && it.stress != null }
                METRIC_TEMPERATURE ->
                    parsed.temperatureValues.any { it.timestampSeconds == timestamp }
                METRIC_SLEEP -> parsed.sleep?.startSeconds == timestamp
                METRIC_WORKOUTS -> parsed.workout?.startSeconds == timestamp
                else -> false
            }
        }.maxByOrNull { it.fileId.timestampSeconds }
        return (file ?: parsedFiles.maxByOrNull { it.fileId.timestampSeconds })
            ?.fileId
            ?.encode()
            ?.toHex()
            ?: UNKNOWN_FILE_ID
    }

    private fun MiWearActivityFileRecords.unsupportedCount(): Int =
        stressValues.size +
            minuteSamples.count { it.activityLevel != null || it.activityType != null } +
            if (fileId.kind == MiWearActivityFileKind.UNKNOWN) recordCount.coerceAtLeast(1) else 0

    private fun DirectStoredActivityRecord.toRecordOrNull(): Any? = runCatching {
        when (metric) {
            METRIC_STEPS -> json.decodeFromString<StepsRecord>(payloadJson)
            METRIC_DISTANCE -> json.decodeFromString<DistanceSample>(payloadJson)
            METRIC_ACTIVE_CALORIES -> json.decodeFromString<ActiveCaloriesSample>(payloadJson)
            METRIC_HEART_RATE, METRIC_RESTING_HEART_RATE ->
                json.decodeFromString<HeartRateSample>(payloadJson)
            METRIC_SPO2 -> json.decodeFromString<SpO2Sample>(payloadJson)
            METRIC_STRESS -> json.decodeFromString<DirectStressValue>(payloadJson)
            METRIC_TEMPERATURE -> json.decodeFromString<TemperatureSample>(payloadJson)
            METRIC_VO2_MAX -> json.decodeFromString<Vo2MaxSample>(payloadJson)
            METRIC_SLEEP -> json.decodeFromString<SleepSession>(payloadJson)
            METRIC_WORKOUTS -> json.decodeFromString<WorkoutSession>(payloadJson)
            else -> null
        }
    }.getOrNull()

    private fun List<DirectStoredActivityRecord>.newestPerMetricTimestamp(): List<DirectStoredActivityRecord> =
        groupBy { it.metric to it.timestampSeconds }
            .values
            .mapNotNull { rows -> rows.maxByOrNull { it.observedAtSeconds } }
            .sortedByDescending { it.timestampSeconds }

    private fun List<DirectStoredActivityRecord>.toHealthData(): MiWearDirectHealthData {
        val decoded = mapNotNull { row -> row.toRecordOrNull()?.let { row.metric to it } }
        return MiWearDirectHealthData(
            steps = decoded.mapNotNull { (_, value) -> value as? StepsRecord },
            distance = decoded.mapNotNull { (_, value) -> value as? DistanceSample },
            activeCalories = decoded.mapNotNull { (_, value) -> value as? ActiveCaloriesSample },
            heartRate = decoded.filter { it.first == METRIC_HEART_RATE }
                .mapNotNull { it.second as? HeartRateSample },
            restingHeartRate = decoded.filter { it.first == METRIC_RESTING_HEART_RATE }
                .mapNotNull { it.second as? HeartRateSample },
            spo2 = decoded.mapNotNull { (_, value) -> value as? SpO2Sample },
            temperature = decoded.mapNotNull { (_, value) -> value as? TemperatureSample },
            vo2Max = decoded.mapNotNull { (_, value) -> value as? Vo2MaxSample },
            sleep = decoded.mapNotNull { (_, value) -> value as? SleepSession },
            workouts = decoded.mapNotNull { (_, value) -> value as? WorkoutSession },
            stressValues = decoded.mapNotNull { (_, value) ->
                (value as? DirectStressValue)?.let {
                    MiWearTimedValue(it.timestampSeconds, it.value)
                }
            },
        )
    }

    private fun Direct_activity_record.toDomain() = DirectStoredActivityRecord(
        fingerprint = fingerprint,
        deviceId = deviceId,
        fileId = fileId,
        metric = metric,
        timestampSeconds = timestampSeconds,
        endTimestampSeconds = endTimestampSeconds,
        timezoneQuarterHours = timezoneQuarterHours?.toInt(),
        value = value_,
        source = source,
        payloadJson = payloadJson,
        observedAtSeconds = observedAtSeconds,
        healthWritten = healthWritten != 0L,
    )

    private fun Direct_device_profile.toTarget(): DirectBleTarget = DirectBleTarget(
        deviceId = deviceId,
        name = name,
        model = model,
        bluetoothAddress = bluetoothAddress.takeIf(String::isNotBlank),
        region = region,
    )

    private fun DirectStoredActivityRecord.localDayStart(): Long =
        dayStart(timestampSeconds, timezoneQuarterHours ?: 0)

    private fun dayStart(timestampSeconds: Long, timezoneQuarterHours: Int): Long {
        val offset = timezoneQuarterHours * SECONDS_PER_QUARTER_HOUR
        val localTimestamp = timestampSeconds + offset
        return localTimestamp - localTimestamp.mod(SECONDS_PER_DAY) - offset
    }

    private fun ByteArray.toHex(): String = joinToString("") { byte ->
        (byte.toInt() and 0xff).toString(16).padStart(2, '0')
    }

    private fun String.fromHex(): ByteArray? {
        if (length != FILE_ID_HEX_LENGTH || length % 2 != 0) return null
        return runCatching {
            chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        }.getOrNull()
    }

    private companion object {
        const val METRIC_STEPS = "steps"
        const val METRIC_DISTANCE = "distance"
        const val METRIC_ACTIVE_CALORIES = "active_calories"
        const val METRIC_HEART_RATE = "heart_rate"
        const val METRIC_RESTING_HEART_RATE = "resting_heart_rate"
        const val METRIC_SPO2 = "spo2"
        const val METRIC_STRESS = "stress"
        const val METRIC_TEMPERATURE = "temperature"
        const val METRIC_VO2_MAX = "vo2_max"
        const val METRIC_SLEEP = "sleep"
        const val METRIC_WORKOUTS = "workouts"
        const val UNKNOWN_FILE_ID = "unknown"
        const val HEALTH_BUCKET_SECONDS = 15 * 60L
        const val SECONDS_PER_QUARTER_HOUR = 15 * 60L
        const val SECONDS_PER_DAY = 24 * 60 * 60L
        const val HISTORY_DAYS = 7L
        const val FILE_ID_HEX_LENGTH = 14
    }
}

internal data class DirectStoredActivityRecord(
    val fingerprint: String,
    val deviceId: String,
    val fileId: String,
    val metric: String,
    val timestampSeconds: Long,
    val endTimestampSeconds: Long?,
    val timezoneQuarterHours: Int?,
    val value: Double?,
    val source: String,
    val payloadJson: String,
    val observedAtSeconds: Long,
    val healthWritten: Boolean,
)

internal data class PendingDirectHealthData(
    val records: List<DirectStoredActivityRecord>,
    val data: MiWearDirectHealthData,
)

internal suspend fun DirectActivityStore.markSuccessfulMetricWrites(
    accountId: String,
    pending: PendingDirectHealthData,
    result: DirectHealthSyncResult,
): Int {
    var marked = 0
    result.metrics.forEach { metricResult ->
        val storeMetric = metricResult.metric.toStoredMetric() ?: return@forEach
        val records = pending.records.filter { it.metric == storeMetric }
        val complete = metricResult.failed == 0 &&
            metricResult.skipped == 0 &&
            metricResult.unsupported == 0 &&
            metricResult.candidates == metricResult.written &&
            metricResult.candidates == records.size
        if (records.isEmpty() || !complete) {
            return@forEach
        }
        records.map { it.timestampSeconds }.distinct().forEach { timestamp ->
            markMetricTimestampWritten(accountId, storeMetric, timestamp)
        }
        marked += records.size
    }
    return marked
}

private fun String.toStoredMetric(): String? = when (this) {
    "steps" -> "steps"
    "distance" -> "distance"
    "active-calories" -> "active_calories"
    "heart-rate" -> "heart_rate"
    "resting-heart-rate" -> "resting_heart_rate"
    "spo2" -> "spo2"
    "temperature" -> "temperature"
    "vo2-max" -> "vo2_max"
    "sleep" -> "sleep"
    "workouts" -> "workouts"
    "stress" -> "stress"
    else -> null
}
