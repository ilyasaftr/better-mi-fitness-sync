package com.bettermifitness.sync.health

import androidx.health.connect.client.records.ActiveCaloriesBurnedRecord
import androidx.health.connect.client.records.CyclingPedalingCadenceRecord
import androidx.health.connect.client.records.DistanceRecord
import androidx.health.connect.client.records.ElevationGainedRecord
import androidx.health.connect.client.records.ExerciseRoute
import androidx.health.connect.client.records.ExerciseSessionRecord
import androidx.health.connect.client.records.HeartRateRecord
import androidx.health.connect.client.records.PowerRecord
import androidx.health.connect.client.records.SpeedRecord
import androidx.health.connect.client.records.StepsCadenceRecord
import androidx.health.connect.client.records.StepsRecord as HcStepsRecord
import androidx.health.connect.client.records.metadata.Metadata
import androidx.health.connect.client.units.Energy
import androidx.health.connect.client.units.Length
import androidx.health.connect.client.units.Power
import androidx.health.connect.client.units.Velocity
import com.bettermifitness.sync.data.api.WorkoutSession
import com.bettermifitness.sync.data.api.WorkoutTimedSample
import java.time.Instant
import java.time.ZoneOffset
import kotlin.reflect.KClass

/**
 * Builds Health Connect records for one workout (SRP: record construction only).
 *
 * Series are split into epoch-aligned 5-minute window records and
 * the route is capped, because Health Connect inserts cross the
 * Android binder (~1 MB shared buffer): one record holding a whole
 * per-second series, or a session holding a whole GPS route, makes
 * long workouts fail with TransactionTooLargeException and retry
 * forever. Window client IDs are deterministic
 * (`<workout>:hr:<windowStart>`), so re-syncs replace the same
 * windows and [staleRecordIds] can enumerate every window a
 * previous version of this workout may have written.
 */
class AndroidWorkoutRecordFactory {

    fun buildRecords(session: WorkoutSession): List<androidx.health.connect.client.records.Record> {
        val zo = zoneOffsetOf(session)
        val start = Instant.ofEpochSecond(session.startTime)
        val end = Instant.ofEpochSecond(session.endTime)
        val mapping = SportTypeMapper.map(session.activityType)
        val notes = WorkoutNotes.build(session)
        val version = WorkoutFormSeries.contentVersion(
            session,
            mapping.title,
            mapping.healthConnectType,
        )
        val meta = Metadata.manualEntry(
            clientRecordId = HealthRecordIds.workout(session.startTime),
            clientRecordVersion = version,
        )
        val out = ArrayList<androidx.health.connect.client.records.Record>()
        val route = exerciseRouteOrNull(session)
        out += if (route != null) {
            ExerciseSessionRecord(
                startTime = start,
                startZoneOffset = zo,
                endTime = end,
                endZoneOffset = zoneOffsetOf(session, end),
                metadata = meta,
                exerciseType = mapping.healthConnectType,
                title = mapping.title,
                notes = notes,
                exerciseRoute = route,
            )
        } else {
            ExerciseSessionRecord(
                startTime = start,
                endTime = end,
                startZoneOffset = zo,
                endZoneOffset = zoneOffsetOf(session, end),
                exerciseType = mapping.healthConnectType,
                title = mapping.title,
                notes = notes,
                metadata = meta,
            )
        }

        session.distanceMeters?.takeIf { it > 0 }?.let { d ->
            out += DistanceRecord(
                startTime = start,
                endTime = end,
                startZoneOffset = zo,
                endZoneOffset = zoneOffsetOf(session, end),
                distance = Length.meters(d),
                metadata = Metadata.manualEntry(
                    clientRecordId = HealthRecordIds.workout(session.startTime) + ":dist",
                    clientRecordVersion = version,
                ),
            )
        }
        session.caloriesKcal?.takeIf { it > 0 }?.let { c ->
            out += ActiveCaloriesBurnedRecord(
                startTime = start,
                endTime = end,
                startZoneOffset = zo,
                endZoneOffset = zoneOffsetOf(session, end),
                energy = Energy.kilocalories(c),
                metadata = Metadata.manualEntry(
                    clientRecordId = HealthRecordIds.workout(session.startTime) + ":kcal",
                    clientRecordVersion = version,
                ),
            )
        }
        session.totalSteps?.takeIf { it > 0 }?.let { steps ->
            out += HcStepsRecord(
                startTime = start,
                endTime = end,
                startZoneOffset = zo,
                endZoneOffset = zoneOffsetOf(session, end),
                count = steps.toLong(),
                metadata = Metadata.manualEntry(
                    clientRecordId = HealthRecordIds.workout(session.startTime) + ":steps",
                    clientRecordVersion = version,
                ),
            )
        }
        session.elevationGainM?.takeIf { it > 0 }?.let { gain ->
            try {
                out += ElevationGainedRecord(
                    startTime = start,
                    endTime = end,
                    startZoneOffset = zo,
                    endZoneOffset = zoneOffsetOf(session, end),
                    elevation = Length.meters(gain),
                    metadata = Metadata.manualEntry(
                        clientRecordId = HealthRecordIds.workout(session.startTime) + ":elev",
                        clientRecordVersion = version,
                    ),
                )
            } catch (_: Exception) { /* optional */ }
        }
        addHeartRate(out, session, version)
        addSpeed(out, session, version)
        addCadence(out, session, version)
        addPower(out, session, version)
        return out
    }

    /**
     * Client IDs a previous write of this workout may have left in
     * Health Connect: the legacy single-record series IDs from
     * before windowing, plus every window ID across the session
     * span (a richer earlier version may have written windows the
     * current series no longer covers). The writer deletes these
     * before inserting, chunked by ID count.
     */
    fun staleRecordIds(
        session: WorkoutSession,
    ): Map<KClass<out androidx.health.connect.client.records.Record>, List<String>> {
        val base = HealthRecordIds.workout(session.startTime)
        val firstWindow = windowStart(session.startTime)
        val windows = generateSequence(firstWindow) { it + SERIES_WINDOW_SEC }
            .takeWhile { it <= session.endTime }
            .toList()
        fun ids(suffix: String) = listOf(base + suffix) +
            windows.map { "$base$suffix:$it" }
        return mapOf(
            HeartRateRecord::class to ids(":hr"),
            SpeedRecord::class to ids(":spd"),
            StepsCadenceRecord::class to ids(":cad"),
            CyclingPedalingCadenceRecord::class to ids(":pcad"),
            PowerRecord::class to ids(":pow"),
        )
    }

    private fun windowStart(timeSec: Long): Long =
        (timeSec / SERIES_WINDOW_SEC) * SERIES_WINDOW_SEC

    /** Samples grouped into epoch-aligned windows, oldest first. */
    private fun windows(
        series: List<WorkoutTimedSample>,
    ): List<Pair<Long, List<WorkoutTimedSample>>> =
        series.groupBy { windowStart(it.timeSec) }
            .entries.sortedBy { it.key }
            .map { it.key to it.value.sortedBy { sample -> sample.timeSec } }

    private fun addHeartRate(
        out: MutableList<androidx.health.connect.client.records.Record>,
        session: WorkoutSession,
        version: Long,
    ) {
        if (session.heartRateSeries.size < 2) return
        for ((window, samples) in windows(session.heartRateSeries)) {
            val start = Instant.ofEpochSecond(samples.first().timeSec)
            val end = Instant.ofEpochSecond(samples.last().timeSec).plusSeconds(1)
            if (!end.isAfter(start)) continue
            out += HeartRateRecord(
                startTime = start,
                endTime = end,
                startZoneOffset = zoneOffsetOf(session, start),
                endZoneOffset = zoneOffsetOf(session, end),
                samples = samples.map {
                    HeartRateRecord.Sample(
                        time = Instant.ofEpochSecond(it.timeSec),
                        beatsPerMinute = it.value.toLong().coerceIn(30, 250),
                    )
                },
                metadata = Metadata.manualEntry(
                    clientRecordId = HealthRecordIds.workout(session.startTime) +
                        ":hr:$window",
                    clientRecordVersion = version,
                ),
            )
        }
    }

    private fun addSpeed(
        out: MutableList<androidx.health.connect.client.records.Record>,
        session: WorkoutSession,
        version: Long,
    ) {
        val series = WorkoutFormSeries.speed(session)
        if (series.size < 2) return
        try {
            for ((window, samples) in windows(series)) {
                val start = Instant.ofEpochSecond(samples.first().timeSec)
                val end = Instant.ofEpochSecond(samples.last().timeSec).plusSeconds(1)
                if (!end.isAfter(start)) continue
                out += SpeedRecord(
                    startTime = start,
                    endTime = end,
                    startZoneOffset = zoneOffsetOf(session, start),
                    endZoneOffset = zoneOffsetOf(session, end),
                    samples = samples.map {
                        SpeedRecord.Sample(
                            time = Instant.ofEpochSecond(it.timeSec),
                            speed = Velocity.metersPerSecond(it.value.coerceIn(0.0, 15.0)),
                        )
                    },
                    metadata = Metadata.manualEntry(
                        clientRecordId = HealthRecordIds.workout(session.startTime) +
                            ":spd:$window",
                        clientRecordVersion = version,
                    ),
                )
            }
        } catch (_: Exception) { /* optional */ }
    }

    /**
     * Cadence by sport (Health Connect data types):
     * - Cycling → [CyclingPedalingCadenceRecord] (RPM)
     * - Run / walk / other foot sports → [StepsCadenceRecord] (steps/min)
     * There is no separate "running cadence" type beyond steps cadence.
     */
    private fun addCadence(
        out: MutableList<androidx.health.connect.client.records.Record>,
        session: WorkoutSession,
        version: Long,
    ) {
        val series = WorkoutFormSeries.cadence(session)
        if (series.size < 2) return
        val family = WorkoutMetricFamilies.classify(session.activityType)
        try {
            for ((window, samples) in windows(series)) {
                val start = Instant.ofEpochSecond(samples.first().timeSec)
                val end = Instant.ofEpochSecond(samples.last().timeSec).plusSeconds(1)
                if (!end.isAfter(start)) continue
                if (family == WorkoutMetricFamily.CYCLING) {
                    out += CyclingPedalingCadenceRecord(
                        startTime = start,
                        endTime = end,
                        startZoneOffset = zoneOffsetOf(session, start),
                        endZoneOffset = zoneOffsetOf(session, end),
                        samples = samples.map {
                            CyclingPedalingCadenceRecord.Sample(
                                time = Instant.ofEpochSecond(it.timeSec),
                                revolutionsPerMinute = it.value.coerceIn(0.0, 300.0),
                            )
                        },
                        metadata = Metadata.manualEntry(
                            clientRecordId = HealthRecordIds.workout(session.startTime) +
                                ":pcad:$window",
                            clientRecordVersion = version,
                        ),
                    )
                } else {
                    out += StepsCadenceRecord(
                        startTime = start,
                        endTime = end,
                        startZoneOffset = zoneOffsetOf(session, start),
                        endZoneOffset = zoneOffsetOf(session, end),
                        samples = samples.map {
                            StepsCadenceRecord.Sample(
                                time = Instant.ofEpochSecond(it.timeSec),
                                rate = it.value.coerceIn(0.0, 300.0),
                            )
                        },
                        metadata = Metadata.manualEntry(
                            clientRecordId = HealthRecordIds.workout(session.startTime) +
                                ":cad:$window",
                            clientRecordVersion = version,
                        ),
                    )
                }
            }
        } catch (_: Exception) { /* optional on older HC */ }
    }

    private fun addPower(
        out: MutableList<androidx.health.connect.client.records.Record>,
        session: WorkoutSession,
        version: Long,
    ) {
        val series = session.powerWattsSeries
        if (series.size < 2) return
        try {
            for ((window, samples) in windows(series)) {
                val start = Instant.ofEpochSecond(samples.first().timeSec)
                val end = Instant.ofEpochSecond(samples.last().timeSec).plusSeconds(1)
                if (!end.isAfter(start)) continue
                out += PowerRecord(
                    startTime = start,
                    endTime = end,
                    startZoneOffset = zoneOffsetOf(session, start),
                    endZoneOffset = zoneOffsetOf(session, end),
                    samples = samples.map {
                        PowerRecord.Sample(
                            time = Instant.ofEpochSecond(it.timeSec),
                            power = Power.watts(it.value.coerceIn(0.0, 2000.0)),
                        )
                    },
                    metadata = Metadata.manualEntry(
                        clientRecordId = HealthRecordIds.workout(session.startTime) +
                            ":pow:$window",
                        clientRecordVersion = version,
                    ),
                )
            }
        } catch (_: Exception) { /* optional */ }
    }

    private fun exerciseRouteOrNull(session: WorkoutSession): ExerciseRoute? {
        // Xiaomi tracks can extend beyond the session. Health Connect accepts
        // [start, end) only. Keep the complete track in the local workout payload.
        val inRange = session.route.filter { it.timeSec in session.startTime until session.endTime }
        if (inRange.size < 2) return null
        // The route rides inside the session record and cannot be
        // split across records, so cap it: evenly downsample long
        // tracks, keeping the first and last points. The complete
        // track stays in the local workout payload.
        val points = if (inRange.size <= MAX_ROUTE_POINTS) {
            inRange
        } else {
            val step = (inRange.size - 1).toDouble() / (MAX_ROUTE_POINTS - 1)
            (0 until MAX_ROUTE_POINTS)
                .map { inRange[(it * step).toInt().coerceAtMost(inRange.size - 1)] }
                .distinctBy { it.timeSec }
        }
        return try {
            val locations = points.map { p ->
                ExerciseRoute.Location(
                    time = Instant.ofEpochSecond(p.timeSec),
                    latitude = p.latitude,
                    longitude = p.longitude,
                    horizontalAccuracy = p.horizontalAccuracyMeters?.let { Length.meters(it) },
                    verticalAccuracy = null,
                    altitude = p.altitudeMeters?.let { Length.meters(it) },
                )
            }
            ExerciseRoute(locations)
        } catch (_: Exception) {
            null
        }
    }

    private fun zoneOffsetOf(session: WorkoutSession, at: Instant = Instant.ofEpochSecond(session.startTime)): ZoneOffset =
        ZoneOffsetResolver.fromMiOrSystem(
            tzIn15Min = session.tzIn15Min,
            gpsTzIn15Min = session.gpsTzIn15Min,
            at = at,
        )

    companion object {
        /** Series window length; matches background heart-rate windows. */
        const val SERIES_WINDOW_SEC = HealthRecordIds.HEART_RATE_WINDOW_SEC

        /**
         * Route point cap for the session record. At roughly 72
         * parcel bytes per location this stays near 288 KB, well
         * under the ~1 MB binder buffer.
         */
        const val MAX_ROUTE_POINTS = 4_000
    }
}
