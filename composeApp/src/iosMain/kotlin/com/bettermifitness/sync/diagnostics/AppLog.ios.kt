package com.bettermifitness.sync.diagnostics

import com.bettermifitness.sync.oslog.bmfs_os_log
import com.bettermifitness.sync.oslog.bmfs_os_log_create
import kotlinx.cinterop.CPointer
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import platform.posix.O_APPEND
import platform.posix.O_CREAT
import platform.posix.O_WRONLY
import platform.posix.close
import platform.posix.open
import platform.posix.write
import platform.Foundation.NSBundle
import platform.Foundation.NSDocumentDirectory
import platform.Foundation.NSFileManager
import platform.Foundation.NSString
import platform.Foundation.NSUTF8StringEncoding
import platform.Foundation.NSUserDomainMask
import platform.Foundation.create
import platform.Foundation.writeToFile

// os_log_type_t values (os/log.h). WARN maps to the default/notice
// type and ERROR to error, both of which the unified log persists;
// debug/info are captured only while a debugger or log stream is
// attached, so release noise stays out of the persisted log.
private const val OS_LOG_TYPE_DEFAULT = 0
private const val OS_LOG_TYPE_INFO = 1
private const val OS_LOG_TYPE_DEBUG = 2
private const val OS_LOG_TYPE_ERROR = 16

@OptIn(ExperimentalForeignApi::class, kotlin.experimental.ExperimentalNativeApi::class)
actual fun platformMinLogLevel(): LogLevel =
    if (kotlin.native.Platform.isDebugBinary) LogLevel.DEBUG else LogLevel.INFO

@OptIn(ExperimentalForeignApi::class)
actual fun platformLogSink(): LogSink = object : LogSink {
    private val subsystem: String =
        NSBundle.mainBundle.bundleIdentifier ?: "com.bettermifitness.sync"
    private val logs = mutableMapOf<LogCategory, CPointer<*>?>()

    override fun write(level: LogLevel, category: LogCategory, message: String) {
        val log = logs.getOrPut(category) {
            bmfs_os_log_create(subsystem, category.tag)
        } ?: return
        val type = when (level) {
            LogLevel.DEBUG -> OS_LOG_TYPE_DEBUG
            LogLevel.INFO -> OS_LOG_TYPE_INFO
            LogLevel.WARN -> OS_LOG_TYPE_DEFAULT
            LogLevel.ERROR -> OS_LOG_TYPE_ERROR
        }
        bmfs_os_log(log, type, message)
    }
}

@OptIn(ExperimentalForeignApi::class)
actual fun platformPersistedLogStore(): PersistedLogStore? = runCatching {
    val directory = NSFileManager.defaultManager.URLForDirectory(
        directory = NSDocumentDirectory,
        inDomain = NSUserDomainMask,
        appropriateForURL = null,
        create = false,
        error = null,
    ) ?: return null
    val dirPath = "${directory.path}/diagnostics"
    val filePath = "$dirPath/app.log"
    BoundedPersistedLogStore(
        object : RawLogFile {
            override fun readText(): String? {
                val data = NSFileManager.defaultManager.contentsAtPath(filePath)
                    ?: return null
                return NSString.create(data, NSUTF8StringEncoding)?.let { it as String }
            }

            override fun appendText(text: String) {
                // POSIX append: NSFileHandle has no usable factory in
                // the Kotlin bindings, and rewriting the whole ring
                // per line would churn flash at the 256 KB cap.
                NSFileManager.defaultManager.createDirectoryAtPath(
                    dirPath,
                    withIntermediateDirectories = true,
                    attributes = null,
                    error = null,
                )
                val fd = open(filePath, O_WRONLY or O_CREAT or O_APPEND, 0b110100100)
                if (fd < 0) {
                    writeText(readText().orEmpty() + text)
                    return
                }
                try {
                    val bytes = text.encodeToByteArray()
                    bytes.usePinned { pinned ->
                        var written = 0
                        while (written < bytes.size) {
                            val count = write(
                                fd,
                                pinned.addressOf(written),
                                (bytes.size - written).toULong(),
                            )
                            if (count <= 0) break
                            written += count.toInt()
                        }
                    }
                } finally {
                    close(fd)
                }
            }

            override fun writeText(text: String) {
                NSFileManager.defaultManager.createDirectoryAtPath(
                    dirPath,
                    withIntermediateDirectories = true,
                    attributes = null,
                    error = null,
                )
                (text as NSString).writeToFile(
                    filePath,
                    atomically = true,
                    encoding = NSUTF8StringEncoding,
                    error = null,
                )
            }

            override fun clear() {
                NSFileManager.defaultManager.removeItemAtPath(filePath, error = null)
            }
        },
    )
}.getOrNull()
