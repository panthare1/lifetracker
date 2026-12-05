package com.lifetracker

import android.app.job.JobParameters
import android.app.job.JobService

class SyncJobService : JobService() {
    override fun onStartJob(params: JobParameters): Boolean {
        Thread {
            var ok = false
            try {
                ok = Sync.periodic(applicationContext)
            } finally {
                // needsReschedule = true => retry with the job's backoff (e.g. no internet right now).
                jobFinished(params, !ok)
            }
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters): Boolean = true
}
