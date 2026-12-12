package com.bettermifitness.sync.harness

import com.bettermifitness.sync.data.api.HeartRateEntry
import com.bettermifitness.sync.data.api.MiDirectApi
import com.bettermifitness.sync.data.api.WorkoutSession
import com.bettermifitness.sync.data.parse.MiFitnessParsers
import com.bettermifitness.sync.data.parse.toRaw
import com.mifitness.miclient.api.MiDataClient
import com.mifitness.miclient.auth.LoginResult
import com.mifitness.miclient.auth.MiAuth
import com.mifitness.miclient.auth.MiCredentials
import com.mifitness.miclient.auth.MiRegion
import com.mifitness.miclient.fds.FdsClient
import com.mifitness.miclient.fds.FdsKeys
import com.mifitness.miclient.gps.SportGpsBinary
import com.mifitness.miclient.gps.SportRecordBinary
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.system.exitProcess
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout

/**
 * Local diagnostic harness: runs the shared login, fetch, FDS enrichment and
 * record-parsing code paths against a real Mi account, with per-step timing
 * and hard timeouts, so a stuck workout sync can be pinpointed to one step.
 *
 * Read-only: nothing is written to Mi Cloud or to Health Connect/HealthKit.
 * Credentials come from the environment or an interactive prompt and are
 * never printed, logged, or stored.
 *
 * Run: ./gradlew :composeApp:runSyncHarness --args="--days 30"
 */
private data class Options(
    val days: Int = 30,
    val stepTimeoutSec: Long = 90,
    val region: String? = null,
)

private fun printUsage() {
    println(
        """
        Sync harness (read-only diagnostic, shared app code paths)

        Usage: ./gradlew :composeApp:runSyncHarness --args="[options]"

        Options:
          --days N            Lookback window in days (default 30)
          --timeout-sec N     Hard timeout per fetch/workout step (default 90)
          --region CODE       Mi region override: cn, sg, us, de, ru, i2
          --help              Show this help and exit

        Credentials (never printed or stored):
          MI_EMAIL / MI_PASSWORD environment variables, or interactive prompt.
          OTP and captcha codes are prompted interactively when Xiaomi asks.
        """.trimIndent(),
    )
}

private fun parseArgs(args: Array<String>): Options? {
    var options = Options()
    var i = 0
    while (i < args.size) {
        when (args[i]) {
            "--help", "-h" -> return null
            "--days" -> options = options.copy(days = args.getOrNull(++i)?.toIntOrNull() ?: 30)
            "--timeout-sec" -> options = options.copy(stepTimeoutSec = args.getOrNull(++i)?.toLongOrNull() ?: 90)
            "--region" -> options = options.copy(region = args.getOrNull(++i))
            else -> println("Unknown option ignored: ${args[i]}")
        }
        i++
    }
    return options
}

private fun promptLine(label: String): String {
    print(label)
    System.out.flush()
    return readlnOrNull()?.trim().orEmpty()
}

private fun promptSecret(label: String): String {
    val console = System.console()
    if (console != null) {
        return String(console.readPassword(label) ?: CharArray(0))
    }
    print("$label(no console, input will echo) ")
    System.out.flush()
    return readlnOrNull().orEmpty()
}

private suspend fun login(options: Options): MiCredentials {
    val email = System.getenv("MI_EMAIL")?.takeIf { it.isNotBlank() } ?: promptLine("Mi account email: ")
    val password = System.getenv("MI_PASSWORD")?.takeIf { it.isNotEmpty() } ?: promptSecret("Mi account password: ")
    require(email.isNotBlank() && password.isNotEmpty()) { "Email and password are required" }
    val auth = MiAuth()
    var result = withTimeout(LOGIN_TIMEOUT_MS) { auth.login(email, password) }
    while (true) {
        when (val current = result) {
            is LoginResult.Success -> {
                val region = options.region ?: System.getenv("MI_REGION")?.takeIf { it.isNotBlank() }
                val credentials = if (region != null) {
                    current.credentials.copy(region = MiRegion.normalizeCode(region))
                } else {
                    current.credentials
                }
                println("Login ok (region=${credentials.region})")
                return credentials
            }
            is LoginResult.OtpRequired -> {
                println("Xiaomi requires an email OTP for ${current.maskedTarget}; sending it now.")
                withTimeout(LOGIN_TIMEOUT_MS) { current.sendOtp() }
                val code = promptLine("Enter the OTP code: ")
                val credentials = withTimeout(LOGIN_TIMEOUT_MS) { current.verifyOtp(code) }
                result = LoginResult.Success(credentials)
            }
            is LoginResult.CaptchaRequired -> {
                val image = withTimeout(LOGIN_TIMEOUT_MS) { current.fetchImage() }
                val file = File("/tmp/mi-captcha.jpg")
                file.writeBytes(image.bytes)
                println("Xiaomi requires a picture captcha; image saved to ${file.absolutePath}")
                val code = promptLine("Enter the captcha code: ")
                result = withTimeout(LOGIN_TIMEOUT_MS) { current.submitCode(code, image.ick) }
            }
        }
    }
}

private class StepLog {
    var timeouts = 0
    var failures = 0
    val slowest = mutableListOf<Pair<String, Long>>()

    fun record(label: String, elapsedMs: Long) {
        slowest += label to elapsedMs
    }
}

private suspend fun <T> timedStep(
    log: StepLog,
    label: String,
    timeoutSec: Long,
    block: suspend () -> T,
): T? {
    val started = System.nanoTime()
    return try {
        val result = withTimeout(timeoutSec * 1000) { block() }
        val elapsed = (System.nanoTime() - started) / 1_000_000
        log.record(label, elapsed)
        println("  $label: ok in ${elapsed}ms")
        result
    } catch (e: TimeoutCancellationException) {
        val elapsed = (System.nanoTime() - started) / 1_000_000
        log.timeouts++
        log.record("$label (TIMEOUT)", elapsed)
        println("  $label: TIMEOUT after ${elapsed}ms (limit ${timeoutSec}s) <-- stuck candidate")
        null
    } catch (e: Exception) {
        val elapsed = (System.nanoTime() - started) / 1_000_000
        log.failures++
        log.record("$label (failed)", elapsed)
        println("  $label: FAILED in ${elapsed}ms: ${e::class.simpleName}: ${e.message}")
        null
    }
}

private suspend fun fetchAllByTime(
    api: MiDirectApi,
    key: String,
    from: String,
    to: String,
): List<HeartRateEntry> {
    val all = mutableListOf<HeartRateEntry>()
    var next: String? = null
    var pages = 0
    while (pages < MAX_PAGES) {
        val result = api.getDataByTime(key, from, to, next).result ?: break
        all += result.dataList
        pages++
        if (!result.hasMore || result.nextKey.isNullOrEmpty()) break
        next = result.nextKey
    }
    return all
}

private suspend fun fetchCounts(api: MiDirectApi, options: Options, log: StepLog, from: String, to: String) {
    println("Fetching last ${options.days} days, counts and timing per data type:")
    val byTimeKeys = listOf(
        "steps", "calories", "heart_rate", "single_heart_rate", "sleep",
        "spo2", "single_spo2", "weight", "blood_pressure",
        "temperature_characteristic", "vo2_max",
    )
    for (key in byTimeKeys) {
        val rows = timedStep(log, "fetch $key", options.stepTimeoutSec) {
            fetchAllByTime(api, key, from, to)
        }
        if (rows != null) println("    $key rows=${rows.size}")
    }
    val latestKeys = listOf(
        "resting_heart_rate", "single_heart_rate", "single_temperature",
        "weight", "single_spo2", "vo2_max", "sleep,watch_night_sleep,watch_daytime_sleep",
    )
    for (key in latestKeys) {
        val rows = timedStep(log, "latest $key", options.stepTimeoutSec) {
            api.getLatest(key, limit = 30).result?.dataList.orEmpty()
        }
        if (rows != null) println("    latest $key rows=${rows.size}")
    }
}

private suspend fun enrichOne(
    fds: FdsClient,
    session: WorkoutSession,
    cloudHrCount: Int,
    options: Options,
    log: StepLog,
    label: String,
) {
    val sid = session.gpsDeviceSid
    val ts = session.gpsTimestampSec
    val tz = session.gpsTzIn15Min ?: session.tzIn15Min
    val proto = session.gpsProtoType
    if (sid.isNullOrBlank() || ts == null || tz == null || proto == null) {
        println("  $label: no FDS identifiers (sid=${!sid.isNullOrBlank()} ts=$ts tz=$tz proto=$proto), skipped")
        return
    }
    val gps = timedStep(log, "$label gps file", options.stepTimeoutSec) {
        fds.downloadSportFile(FdsClient.SportFileRequest(sid, ts, tz, proto, FdsKeys.FILE_TYPE_GPS))
    }
    if (gps != null) {
        val points = SportGpsBinary.parsePoints(gps).size
        println("    gps bytes=${gps.size} routePoints=$points")
    }
    val cloudDense = MiDirectApi.isCloudHrDense(cloudHrCount, session.startTime, session.endTime)
    if (cloudDense) {
        println("    record file skipped: cloud HR dense ($cloudHrCount readings)")
    } else {
        val record = timedStep(log, "$label record file", options.stepTimeoutSec) {
            fds.downloadSportFile(FdsClient.SportFileRequest(sid, ts, tz, proto, FdsKeys.FILE_TYPE_RECORD))
        }
        if (record != null) {
            val parseStarted = System.nanoTime()
            val exact = SportRecordBinary.parseSecondSamples(record, session.startTime)
            val series = SportRecordBinary.parseSeries(record, session.startTime)
            val parseMs = (System.nanoTime() - parseStarted) / 1_000_000
            println(
                "    record bytes=${record.size} exactHr=${exact?.heartRate?.size ?: -1} " +
                    "exactCalorieTicks=${exact?.calorieTicks?.size ?: -1} seriesHr=${series.heartRate.size} " +
                    "pace=${series.paceSecPerKm.size} cadence=${series.cadenceSpm.size} parseMs=$parseMs",
            )
        }
    }
    val recover = timedStep(log, "$label recover file", options.stepTimeoutSec) {
        fds.downloadSportFile(FdsClient.SportFileRequest(sid, ts, tz, proto, FdsKeys.FILE_TYPE_RECOVER_RATE))
    }
    if (recover != null) {
        val samples = SportRecordBinary.parseRecoverHr(recover, session.endTime).size
        println("    recover bytes=${recover.size} recoverHr=$samples")
    }
}

private suspend fun runWorkouts(
    api: MiDirectApi,
    options: Options,
    log: StepLog,
    from: String,
    to: String,
) {
    val activityFrom = Instant.ofEpochSecond(
        Instant.parse(from).epochSecond.let { it - it.mod(3600L) },
    ).toString()
    val entries = timedStep(log, "fetch sport records", options.stepTimeoutSec) {
        api.getSportRecordsByTime(activityFrom, to)
    } ?: return
    val sessions = MiFitnessParsers.parseWorkouts(entries)
    println("Sport records: ${entries.size} rows, ${sessions.size} parsed workouts")
    val hrRows = timedStep(log, "fetch heart_rate for workout windows", options.stepTimeoutSec) {
        fetchAllByTime(api, "heart_rate", from, to) + fetchAllByTime(api, "single_heart_rate", from, to)
    }.orEmpty()
    val hrSamples = MiFitnessParsers.parseHeartRateSamples(hrRows.map { it.toRaw() })
    println("Cloud HR samples in window: ${hrSamples.size}")
    val dateFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(ZoneId.systemDefault())
    val fds = FdsClient(api.dataClient())
    try {
        sessions.forEachIndexed { index, session ->
            val label = "workout ${index + 1}/${sessions.size}"
            val cloudHr = MiFitnessParsers.heartRateInWindow(hrSamples, session.startTime, session.endTime)
            println(
                "$label: ${session.activityType} proto=${session.gpsProtoType} " +
                    "start=${dateFormat.format(Instant.ofEpochSecond(session.startTime))} " +
                    "durationMin=${(session.endTime - session.startTime) / 60} cloudHr=${cloudHr.size}",
            )
            val started = System.nanoTime()
            enrichOne(fds, session, cloudHr.size, options, log, label)
            val elapsed = (System.nanoTime() - started) / 1_000_000
            log.record(label, elapsed)
            println("  $label total ${elapsed}ms")
        }
    } finally {
        fds.close()
    }
}

fun main(args: Array<String>) {
    val options = parseArgs(args)
    if (options == null) {
        printUsage()
        return
    }
    val totalStarted = System.nanoTime()
    val log = StepLog()
    runBlocking {
        val credentials = login(options)
        val api = MiDirectApi(MiDataClient(credentials))
        val now = Instant.now()
        val from = now.minusSeconds(options.days * 86400L).toString()
        val to = now.toString()
        fetchCounts(api, options, log, from, to)
        runWorkouts(api, options, log, from, to)
    }
    val totalMs = (System.nanoTime() - totalStarted) / 1_000_000
    println("=== Summary ===")
    println("Total ${totalMs}ms, timeouts=${log.timeouts}, failures=${log.failures}")
    println("Slowest steps:")
    log.slowest.sortedByDescending { it.second }.take(10).forEach { (label, ms) ->
        println("  ${ms}ms  $label")
    }
    if (log.timeouts > 0) {
        println("RESULT: TIMEOUTS FOUND - the TIMEOUT steps above are the stuck candidates")
        exitProcess(2)
    }
    println("RESULT: completed without timeouts")
}

private const val LOGIN_TIMEOUT_MS = 120_000L
private const val MAX_PAGES = 60
