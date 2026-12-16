package com.example.northstar.dash

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log
import com.example.northstar.data.DashPrefs

/**
 * Zero-battery OS-managed JobService that closes the "opened app at home on Wi-Fi" dead-zone.
 *
 * Why this exists:
 * [FastReconnectManager.syncWifiPendingIntentWake] cannot register its single-shot `PendingIntent`
 * in `system_server` while the phone is connected to home/office Wi-Fi (otherwise Android fires it
 * immediately for the home router and releases it). If the app process is later killed before the
 * rider leaves home, the in-process `NetworkCallback.onLost()` never runs, leaving the
 * `PendingIntent` permanently disarmed when the rider reaches their bike.
 *
 * Scheduling this job with [JobInfo.NETWORK_TYPE_CELLULAR] costs 0% idle battery: Android holds it
 * dormant while on home/office Wi-Fi, and runs it once for ~20 ms the moment home Wi-Fi drops to
 * 5G/LTE — arming the `PendingIntent` in `system_server` before the rider even turns the key.
 */
class WifiArmJobService : JobService() {
    companion object {
        private const val TAG = "WifiArmJob"
        private const val JOB_ID = 4712

        fun scheduleWhenOnWifi(context: Context) {
            val appCtx = context.applicationContext
            if (!DashPrefs.wirelessAutoConnect(appCtx)) {
                cancel(appCtx)
                return
            }
            val js = appCtx.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            if (js.getPendingJob(JOB_ID) != null) return
            val info = JobInfo.Builder(JOB_ID, ComponentName(appCtx, WifiArmJobService::class.java))
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_CELLULAR)
                .setPersisted(true)
                .build()
            val res = runCatching { js.schedule(info) }.getOrDefault(JobScheduler.RESULT_FAILURE)
            if (res == JobScheduler.RESULT_SUCCESS) {
                Log.i(TAG, "Scheduled zero-battery cellular handoff job to arm Wi-Fi PendingIntent after leaving home Wi-Fi")
            }
        }

        fun cancel(context: Context) {
            val js = context.applicationContext.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return
            runCatching { js.cancel(JOB_ID) }
        }
    }

    override fun onStartJob(params: JobParameters?): Boolean {
        val appCtx = applicationContext
        Log.i(TAG, "Phone left Wi-Fi onto cellular → arming OS PendingIntent, outdoor Wi-Fi demand & motion wake")
        runCatching {
            if (DashPrefs.wirelessAutoConnect(appCtx)) {
                FastReconnectManager.onLeftWifiToCellular(appCtx)
            }
        }
        return false
    }

    override fun onStopJob(params: JobParameters?): Boolean = false
}
