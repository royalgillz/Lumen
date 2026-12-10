package com.lumen.app.data.fs

import android.app.job.JobParameters
import android.app.job.JobService

/** The job behind [SafRepository.keepRead]: it does nothing, and when it runs its
 *  permission to read one PDF ends with it. */
// @spec LIB-EXT-026
class HeldReadJob : JobService() {
    override fun onStartJob(params: JobParameters) = false
    override fun onStopJob(params: JobParameters) = false
}
