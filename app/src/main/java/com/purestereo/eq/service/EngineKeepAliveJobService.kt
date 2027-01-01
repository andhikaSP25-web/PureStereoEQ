package com.purestereo.eq.service

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.Build
import android.util.Log
import com.purestereo.eq.PureStereoApp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * OS-persisted periodic watchdog that revives the audio DSP engine and foreground service
 * if an aggressive OEM memory manager ever kills the background process.
 */
class EngineKeepAliveJobService : JobService() {

    private val jobScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var activeWorkJob: Job? = null

    override fun onStartJob(params: JobParameters?): Boolean {
        val app = PureStereoApp.from(this)
        activeWorkJob?.cancel()
        activeWorkJob = jobScope.launch {
            try {
                app.repository.awaitInitialLoad()
                val state = app.repository.state.value
                if (!state.masterEnabled) {
                    return@launch
                }
                app.engine.refreshHardwareAudioInfo()
                val granted = app.adbTracker.isDumpPermissionGranted()
                app.engine.setAdbDumpGranted(granted)
                if (!app.engine.isPureGlobalOutputActive() && granted && state.adbDumpTrackingEnabled) {
                    val sessions = app.adbTracker.pollActivePlaybackSessions()
                    app.engine.syncAdbDumpedSessions(sessions)
                }
                app.engine.updateState(state, immediate = true)
                app.engine.verifyAttachedSessionsHealthy()
                if (!app.serviceRunning.value) {
                    EqualizerForegroundService.startOrSync(applicationContext)
                }
            } catch (t: Throwable) {
                Log.w(TAG, "Watchdog check warning: ${t.message}")
            } finally {
                jobFinished(params, false)
            }
        }
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean {
        activeWorkJob?.cancel()
        return true
    }

    override fun onDestroy() {
        activeWorkJob?.cancel()
        jobScope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val TAG = "EngineKeepAliveJob"
        private const val JOB_ID_PERIODIC = 4810
        private const val JOB_ID_IMMEDIATE_REVIVE = 4811

        fun schedulePeriodic(context: Context) {
            try {
                val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
                val existing = scheduler.allPendingJobs.any { it.id == JOB_ID_PERIODIC }
                if (existing) return

                val component = ComponentName(context, EngineKeepAliveJobService::class.java)
                val info = JobInfo.Builder(JOB_ID_PERIODIC, component)
                    .setPeriodic(15L * 60L * 1000L)
                    .setPersisted(true)
                    .build()
                scheduler.schedule(info)
            } catch (t: Throwable) {
                Log.w(TAG, "Could not schedule periodic keep-alive: ${t.message}")
            }
        }

        fun scheduleQuickRevive(context: Context, delayMs: Long = 1500L) {
            val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
            val component = ComponentName(context, EngineKeepAliveJobService::class.java)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    val expeditedInfo = JobInfo.Builder(JOB_ID_IMMEDIATE_REVIVE, component)
                        .setExpedited(true)
                        .build()
                    if (scheduler.schedule(expeditedInfo) == JobScheduler.RESULT_SUCCESS) {
                        return
                    }
                } catch (_: Throwable) {
                }
            }
            try {
                val info = JobInfo.Builder(JOB_ID_IMMEDIATE_REVIVE, component)
                    .setMinimumLatency(delayMs)
                    .setOverrideDeadline(delayMs + 3500L)
                    .build()
                scheduler.schedule(info)
            } catch (t: Throwable) {
                Log.w(TAG, "Could not schedule quick revive: ${t.message}")
            }
        }

        fun cancelAll(context: Context) {
            try {
                val scheduler = context.getSystemService(Context.JOB_SCHEDULER_SERVICE) as JobScheduler
                scheduler.cancel(JOB_ID_PERIODIC)
                scheduler.cancel(JOB_ID_IMMEDIATE_REVIVE)
            } catch (_: Throwable) {
            }
        }
    }
}
