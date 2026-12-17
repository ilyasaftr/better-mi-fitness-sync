package com.bettermifitness.sync.diagnostics

import android.content.pm.ApplicationInfo
import android.util.Log
import com.bettermifitness.sync.di.androidAppContext
import java.io.File

private fun isDebuggable(): Boolean = runCatching {
    androidAppContext().applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0
}.getOrDefault(false)

actual fun platformMinLogLevel(): LogLevel =
    if (isDebuggable()) LogLevel.DEBUG else LogLevel.INFO

actual fun platformLogSink(): LogSink = object : LogSink {
    override fun write(level: LogLevel, category: LogCategory, message: String) {
        // Debug/info stay out of release logcat (the redacted buffer
        // and persisted ring still capture info for diagnostics);
        // R8 also strips the Log.d/Log.i calls in release builds.
        if (level < LogLevel.WARN && !isDebuggable()) return
        val tag = "BetterMi.${category.tag}"
        // Host tests run against the unmocked android.jar Log stub.
        try {
            when (level) {
                LogLevel.DEBUG -> Log.d(tag, message)
                LogLevel.INFO -> Log.i(tag, message)
                LogLevel.WARN -> Log.w(tag, message)
                LogLevel.ERROR -> Log.e(tag, message)
            }
        } catch (_: RuntimeException) {
            // Unmocked android.jar Log stub in host tests.
        }
    }
}

actual fun platformPersistedLogStore(): PersistedLogStore? = runCatching {
    val file = File(androidAppContext().filesDir, "diagnostics/app.log")
    BoundedPersistedLogStore(
        object : RawLogFile {
            override fun readText(): String? =
                if (file.exists()) file.readText() else null

            override fun appendText(text: String) {
                file.parentFile?.mkdirs()
                file.appendText(text)
            }

            override fun writeText(text: String) {
                file.parentFile?.mkdirs()
                file.writeText(text)
            }

            override fun clear() {
                file.delete()
            }
        },
    )
}.getOrNull()
