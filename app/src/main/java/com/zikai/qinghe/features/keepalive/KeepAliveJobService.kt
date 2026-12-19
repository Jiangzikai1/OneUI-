package com.zikai.qinghe.features.keepalive

import android.app.job.JobParameters
import android.app.job.JobService

/** JobScheduler 15 分钟持久化兜底：闹钟被系统清理时仍能自检拉起。 */
class KeepAliveJobService : JobService() {

    override fun onStartJob(params: JobParameters?): Boolean {
        Thread {
            runCatching { KeepAlive.ensureAll(this) }
            jobFinished(params, false)
        }.start()
        return true
    }

    override fun onStopJob(params: JobParameters?): Boolean = true
}
