package com.bettermifitness.sync.directble

import com.bettermifitness.sync.DirectAutoSyncPlatform
import com.bettermifitness.sync.data.preferences.SyncPreferences
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import org.koin.mp.KoinPlatform

object DirectAutoSyncLifecycle {
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())

    fun restore(runImmediately: Boolean = false) {
        scope.launch { restoreNow(runImmediately) }
    }

    suspend fun restoreNow(runImmediately: Boolean = false) {
        val koin = KoinPlatform.getKoin()
        val preferences = koin.get<SyncPreferences>()
        val settings = preferences.directAutoSyncSettings.first()
        DirectAutoSyncPlatform.configure(settings.enabled)
        preferences.appendDirectDiagnosticLines(
            listOf(
                "direct auto-sync platform-state=" +
                    DirectAutoSyncPlatform.nextStateLabel(settings.enabled, settings.selectedDeviceId != null),
            ),
        )
        if (settings.enabled && runImmediately) {
            koin.get<DirectAutoSyncRunner>().run("app-restored")
        }
    }

    fun onBluetoothEvent() {
        scope.launch {
            val koin = KoinPlatform.getKoin()
            val preferences = koin.get<SyncPreferences>()
            val settings = preferences.directAutoSyncSettings.first()
            DirectAutoSyncPlatform.configure(settings.enabled)
            if (settings.enabled) {
                koin.get<DirectAutoSyncRunner>().run("ios-bluetooth-event")
            }
        }
    }
}

object DirectAutoSyncBackgroundBridge {
    private val scope = CoroutineScope(Dispatchers.Main + SupervisorJob())
    private var nextTaskId = 0
    private val activeJobs = mutableMapOf<Int, Job>()

    fun run(completion: (String) -> Unit): Int {
        val taskId = ++nextTaskId
        val job = scope.launch {
            val status = try {
                KoinPlatform.getKoin().get<DirectAutoSyncRunner>().run("ios-background-task").status
            } catch (_: CancellationException) {
                "cancelled"
            } catch (_: Exception) {
                "failed"
            }
            activeJobs.remove(taskId)
            completion(status)
        }
        activeJobs[taskId] = job
        return taskId
    }

    fun cancel(taskId: Int) {
        scope.launch { activeJobs.remove(taskId)?.cancel() }
    }
}
