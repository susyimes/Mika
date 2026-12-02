package com.wangzan101.mika.memory

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import android.os.PersistableBundle
import android.util.Log
import com.wangzan101.mika.MikaApp
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** A persisted civil-time appointment. It needs no exact alarm or foreground notification. */
class DreamJob : JobService() {
    private var work: Job? = null
    private var workId: String? = null

    override fun onStartJob(params: JobParameters): Boolean {
        if (params.jobId != JOB_ID) return false
        val id = params.extras.getString(WORK_ID) ?: return false
        val runtime = (application as MikaApp).dream
        workId = id
        work = CoroutineScope(Dispatchers.Main).launch {
            val failed = try {
                withContext(Dispatchers.IO) { runtime.runOnce(id) }
                false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                Log.w(TAG, "Dream did not complete")
                true
            }
            if (workId != id) return@launch
            workId = null
            work = null
            val retry = failed && runtime.allowSystemRetry()
            jobFinished(params, retry)
            if (!retry) withContext(Dispatchers.IO) { runtime.refresh() }
        }
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean {
        val id = params.extras.getString(WORK_ID) ?: return false
        if (workId != id) return false
        work?.cancel()
        work = null
        workId = null
        return (application as MikaApp).dream.allowSystemRetry()
    }

    override fun onDestroy() {
        work?.cancel()
        super.onDestroy()
    }

    companion object {
        internal const val JOB_ID = 0x44524541
        private const val WORK_ID = "dream_work_id"
        private const val AT_MS = "dream_at_ms"
        private const val BACKOFF_MS = 15 * 60_000L
        private const val TAG = "MikaDream"

        internal fun schedule(context: Context, id: String, at: Long, now: Long, force: Boolean, jobId: Int): Boolean {
            val scheduler = checkNotNull(context.getSystemService(JobScheduler::class.java))
            val previous = scheduler.getPendingJob(jobId)
            if (!force && previous?.isPersisted == true && previous.extras.getString(WORK_ID) == id &&
                previous.extras.getLong(AT_MS) == at) return true
            val extras = PersistableBundle().apply { putString(WORK_ID, id); putLong(AT_MS, at) }
            val job = JobInfo.Builder(jobId, ComponentName(context, DreamJob::class.java))
                .setPersisted(true)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY)
                .setMinimumLatency((at - now).coerceAtLeast(0L))
                .setBackoffCriteria(BACKOFF_MS, JobInfo.BACKOFF_POLICY_LINEAR)
                .setExtras(extras)
                .build()
            return scheduler.schedule(job) == JobScheduler.RESULT_SUCCESS
        }

        internal fun cancel(context: Context, jobId: Int = JOB_ID) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            if (scheduler.getPendingJob(jobId) != null) scheduler.cancel(jobId)
        }
    }
}
