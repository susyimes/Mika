package com.wangzan101.mika.memory

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.util.Log
import com.wangzan101.mika.MikaApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Persisted only while there is review work. Android can defer the interval. */
class PeriodicLearningJob : JobService() {
    private var work: Job? = null

    override fun onStartJob(params: JobParameters): Boolean {
        val runtime = (application as MikaApp).periodicLearning
        work = CoroutineScope(Dispatchers.Main).launch {
            try {
                withContext(Dispatchers.IO) { runtime.runOnce() }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w("MikaPeriodicLearning", "Periodic skill review failed", e)
            }
            work = null
            jobFinished(params, false)
            withContext(Dispatchers.IO) { runtime.reconcile() }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        work?.cancel()
        work = null
        // The pending item stays in the queue for the next periodic window.
        return false
    }

    override fun onDestroy() {
        work?.cancel()
        super.onDestroy()
    }

    companion object {
        internal const val JOB_ID = 0x4d4c524e
        private const val INTERVAL_MS = PeriodicLearning.INTERVAL_MINUTES * 60_000L
        private const val FLEX_MS = 5 * 60_000L

        internal fun reconcile(context: Context, needed: Boolean) {
            val scheduler = checkNotNull(context.getSystemService(JobScheduler::class.java))
            val pending = scheduler.getPendingJob(JOB_ID)
            if (!needed) {
                if (pending != null) scheduler.cancel(JOB_ID)
                return
            }
            if (pending?.isPeriodic == true && pending.isPersisted &&
                pending.intervalMillis == INTERVAL_MS && pending.flexMillis == FLEX_MS) return
            val job = JobInfo.Builder(JOB_ID, ComponentName(context, PeriodicLearningJob::class.java))
                .setPeriodic(INTERVAL_MS, FLEX_MS)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setPersisted(true)
                .build()
            check(scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS) { "Could not schedule periodic learning" }
        }
    }
}
