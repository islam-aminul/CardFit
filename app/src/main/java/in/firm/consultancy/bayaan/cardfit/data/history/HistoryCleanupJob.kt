package `in`.firm.consultancy.bayaan.cardfit.data.history

import android.app.job.JobInfo
import android.app.job.JobParameters
import android.app.job.JobScheduler
import android.app.job.JobService
import android.content.ComponentName
import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

/**
 * Deletes History items unused for the chosen keep period, about once a day, even if the app isn't opened. Uses the
 * framework JobScheduler: no extra library and no extra permission. The job isn't kept across a
 * restart of the phone (that would need RECEIVE_BOOT_COMPLETED); [schedule] runs at every app start
 * and puts it back, and the app also purges then.
 */
class HistoryCleanupJob : JobService() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    override fun onStartJob(params: JobParameters): Boolean {
        scope.launch {
            runCatching { AndroidHistoryStore.get(applicationContext).purgeExpired() }
            jobFinished(params, false)
        }
        return true
    }

    /** Stopped early: try again later. */
    override fun onStopJob(params: JobParameters): Boolean = true

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    companion object {
        private const val JOB_ID = 15_001
        private const val ONE_DAY_MS = 24L * 60 * 60 * 1000

        /** Schedule the daily clean-up unless it is already scheduled. Safe to call often. */
        fun schedule(context: Context) {
            val scheduler = context.getSystemService(JobScheduler::class.java) ?: return
            if (scheduler.getPendingJob(JOB_ID) != null) return
            val job = JobInfo.Builder(JOB_ID, ComponentName(context, HistoryCleanupJob::class.java))
                .setPeriodic(ONE_DAY_MS)
                .build()
            runCatching { scheduler.schedule(job) }
        }
    }
}
