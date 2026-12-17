package com.bettermifitness.sync.health

import com.bettermifitness.sync.data.api.WorkoutRoutePoint
import com.bettermifitness.sync.data.api.WorkoutSession
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.suspendCancellableCoroutine
import platform.CoreLocation.CLLocation
import platform.CoreLocation.CLLocationCoordinate2DMake
import platform.Foundation.NSDate
import com.bettermifitness.sync.diagnostics.AppLog
import com.bettermifitness.sync.diagnostics.LogCategory
import platform.Foundation.dateWithTimeIntervalSince1970
import platform.HealthKit.HKHealthStore
import platform.HealthKit.HKQuantity
import platform.HealthKit.HKQuantitySample
import platform.HealthKit.HKSample
import platform.HealthKit.HKUnit
import platform.HealthKit.HKWorkout
import platform.HealthKit.HKWorkoutBuilder
import platform.HealthKit.HKWorkoutConfiguration
import platform.HealthKit.HKWorkoutRouteBuilder
import platform.HealthKit.HKWorkoutSessionLocationTypeIndoor
import platform.HealthKit.HKWorkoutSessionLocationTypeOutdoor
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

/**
 * Imports a single Mi workout into HealthKit (SRP: orchestration only).
 * Sample construction is delegated to [IosWorkoutSampleFactory].
 */
@OptIn(ExperimentalForeignApi::class)
class IosWorkoutImporter(
    private val healthStore: HKHealthStore,
    private val samples: IosWorkoutSampleFactory = IosWorkoutSampleFactory(healthStore),
    private val saveObjects: suspend (List<Any>) -> Unit,
) {

    /**
     * Returns true only when every session landed completely,
     * route and recover HR included. A transient route/recover
     * failure keeps the core workout but reports incomplete so
     * the caller withholds the synced mark and retries.
     */
    suspend fun importAll(sessions: List<WorkoutSession>): Boolean {
        val clean = HealthDataNormalizer.normalizeWorkouts(sessions)
        // Normalization-rejected sessions (e.g. over 24 hours)
        // were not written; report incomplete instead of letting
        // the caller mark them synced.
        var complete = clean.size >= sessions
            .map { HealthDataNormalizer.toEpochSeconds(it.startTime) }
            .distinct().size
        for (session in clean) {
            val sessionComplete = try {
                importWithBuilder(session)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.warn(LogCategory.HEALTH, "workout builder failed; using legacy import", e)
                // Let a total write failure propagate so the caller does
                // not mark this workout as synced.
                importLegacy(session)
            }
            if (!sessionComplete) complete = false
        }
        return complete
    }

    /**
     * Historical import via [HKWorkoutBuilder] so form metrics associate with the workout
     * (WWDC22 / Apple docs — statistics need builder-collected samples).
     */
    private suspend fun importWithBuilder(session: WorkoutSession): Boolean {
        val mapping = SportTypeMapper.map(session.activityType)
        val version = WorkoutFormSeries.contentVersion(session, mapping.title, "builder-v3-stride")
        val meta = samples.workoutMetadata(session, version)
        val start = epochDate(session.startTime)
        val end = epochDate(session.endTime)

        val config = HKWorkoutConfiguration()
        config.activityType = mapping.healthKitType.toULong()
        config.locationType = locationType(session.activityType)

        val builder = HKWorkoutBuilder(
            healthStore = healthStore,
            configuration = config,
            device = null,
        )

        beginCollection(builder, start)
        addMetadata(builder, meta)

        val core = samples.coreSamples(session, version)
        val form = samples.formSamples(session, version)
        addSamples(builder, core)
        var formAdded = 0
        var formComplete = true
        form.groupBy { it.quantityType.identifier }.forEach { (typeId, list) ->
            try {
                addSamples(builder, list)
                formAdded += list.size
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                // Authorized form samples that HealthKit rejects
                // stay missing; report incomplete so the workout
                // is not marked and the next sync retries them.
                AppLog.warn(LogCategory.HEALTH, "skip workout form type $typeId", e)
                formComplete = false
            }
        }
        if (form.isNotEmpty()) {
            AppLog.debug(
                LogCategory.HEALTH,
                "workout builder core=${core.size} " +
                    "form=$formAdded/${form.size} stride=${session.strideMetersSeries.size}",
            )
        }

        endCollection(builder, end)
        val workout = finishWorkout(builder)
        var complete = formComplete
        if (session.route.size >= 2) {
            try {
                saveRoute(workout, session.route)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLog.warn(LogCategory.HEALTH, "workout route failed", e)
                complete = false
            }
        }
        if (!saveRecoverHr(session, version)) complete = false
        return complete
    }

    private suspend fun importLegacy(session: WorkoutSession): Boolean {
        val mapping = SportTypeMapper.map(session.activityType)
        val version = WorkoutFormSeries.contentVersion(session, mapping.title, "builder-v3-stride")
        val meta = samples.workoutMetadata(session, version)
        val kcal = HKUnit.unitFromString("kcal")
        val meters = HKUnit.unitFromString("m")
        val workout = HKWorkout.workoutWithActivityType(
            workoutActivityType = mapping.healthKitType.toULong(),
            startDate = epochDate(session.startTime),
            endDate = epochDate(session.endTime),
            workoutEvents = null,
            totalEnergyBurned = session.caloriesKcal?.let { HKQuantity.quantityWithUnit(kcal, it) },
            totalDistance = session.distanceMeters?.let { HKQuantity.quantityWithUnit(meters, it) },
            metadata = meta,
        )
        saveObjects(listOf(workout))
        var complete = true
        if (session.route.size >= 2) {
            try {
                saveRoute(workout, session.route)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // Core workout is saved; report incomplete so the
                // missing route is retried instead of marked synced.
                complete = false
            }
        }
        // HealthKit accepts large sample arrays; small chunks turn one
        // workout into hundreds of sequential saves. Core-sample
        // failures propagate so the caller does not mark the workout
        // synced with its heart rate missing; form-sample failures
        // report incomplete, matching the builder path.
        samples.coreSamples(session, version)
            .chunked(HEALTHKIT_SAVE_CHUNK_SIZE)
            .forEach { chunk -> saveObjects(chunk) }
        samples.formSamples(session, version)
            .groupBy { it.quantityType.identifier }
            .forEach { (typeId, list) ->
                try {
                    list.chunked(HEALTHKIT_SAVE_CHUNK_SIZE)
                        .forEach { chunk -> saveObjects(chunk) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLog.warn(LogCategory.HEALTH, "skip workout form type $typeId", e)
                    complete = false
                }
            }
        if (!saveRecoverHr(session, version)) complete = false
        return complete
    }

    private suspend fun saveRecoverHr(session: WorkoutSession, version: Long): Boolean {
        val list = samples.recoverHeartRateSamples(session, version)
        if (list.isEmpty()) return true
        return try {
            saveObjects(list)
            true
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun beginCollection(builder: HKWorkoutBuilder, start: NSDate) {
        suspendCancellableCoroutine { cont ->
            builder.beginCollectionWithStartDate(start) { ok, error ->
                if (!cont.isActive) return@beginCollectionWithStartDate
                if (ok) cont.resume(Unit)
                else cont.resumeWithException(
                    Exception(error?.localizedDescription ?: "beginCollection failed"),
                )
            }
        }
    }

    private suspend fun addMetadata(builder: HKWorkoutBuilder, meta: Map<Any?, Any?>) {
        suspendCancellableCoroutine { cont ->
            builder.addMetadata(meta) { ok, error ->
                if (ok) cont.resume(Unit)
                else cont.resumeWithException(
                    Exception(error?.localizedDescription ?: "addMetadata failed"),
                )
            }
        }
    }

    private suspend fun addSamples(builder: HKWorkoutBuilder, list: List<HKQuantitySample>) {
        if (list.isEmpty()) return
        list.chunked(HEALTHKIT_SAVE_CHUNK_SIZE).forEach { chunk ->
            suspendCancellableCoroutine { cont ->
                @Suppress("UNCHECKED_CAST")
                builder.addSamples(chunk as List<HKSample>) { ok, error ->
                    if (ok) cont.resume(Unit)
                    else cont.resumeWithException(
                        Exception(error?.localizedDescription ?: "addSamples failed"),
                    )
                }
            }
        }
    }

    private suspend fun endCollection(builder: HKWorkoutBuilder, end: NSDate) {
        suspendCancellableCoroutine { cont ->
            builder.endCollectionWithEndDate(end) { ok, error ->
                if (ok) cont.resume(Unit)
                else cont.resumeWithException(
                    Exception(error?.localizedDescription ?: "endCollection failed"),
                )
            }
        }
    }

    private suspend fun finishWorkout(builder: HKWorkoutBuilder): HKWorkout =
        suspendCancellableCoroutine { cont ->
            builder.finishWorkoutWithCompletion { finished, error ->
                if (finished != null) cont.resume(finished)
                else cont.resumeWithException(
                    Exception(error?.localizedDescription ?: "finishWorkout failed"),
                )
            }
        }

    private suspend fun saveRoute(workout: HKWorkout, route: List<WorkoutRoutePoint>) {
        val locations = route.map { p ->
            val date = epochDate(p.timeSec)
            CLLocation(
                coordinate = CLLocationCoordinate2DMake(p.latitude, p.longitude),
                altitude = p.altitudeMeters ?: 0.0,
                horizontalAccuracy = p.horizontalAccuracyMeters ?: 10.0,
                verticalAccuracy = if (p.altitudeMeters != null) 10.0 else -1.0,
                timestamp = date,
            )
        }
        val routeBuilder = HKWorkoutRouteBuilder(healthStore = healthStore, device = null)
        suspendCancellableCoroutine { cont ->
            routeBuilder.insertRouteData(locations) { success, error ->
                // A timeout may have cancelled the wait while the
                // insert was pending; do not start the finish
                // save after the deadline.
                if (!cont.isActive) return@insertRouteData
                if (!success) {
                    cont.resumeWithException(
                        Exception(error?.localizedDescription ?: "insertRouteData failed"),
                    )
                    return@insertRouteData
                }
                routeBuilder.finishRouteWithWorkout(workout, metadata = null) { _, finishError ->
                    if (!cont.isActive) return@finishRouteWithWorkout
                    if (finishError != null) {
                        cont.resumeWithException(Exception(finishError.localizedDescription))
                    } else {
                        cont.resume(Unit)
                    }
                }
            }
        }
    }

    private fun locationType(activityType: String): Long {
        val a = activityType.lowercase()
        return if (
            a.contains("indoor") || a.contains("treadmill") || a.contains("spinning")
        ) {
            HKWorkoutSessionLocationTypeIndoor
        } else {
            HKWorkoutSessionLocationTypeOutdoor
        }
    }

    private fun epochDate(sec: Long): NSDate =
        NSDate.dateWithTimeIntervalSince1970(sec.toDouble())

    companion object {
        /** Samples per HealthKit save; per-second HR makes small chunks dominate sync time. */
        const val HEALTHKIT_SAVE_CHUNK_SIZE = 1000
    }
}
