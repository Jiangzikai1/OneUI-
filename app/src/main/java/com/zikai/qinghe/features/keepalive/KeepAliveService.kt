package com.zikai.qinghe.features.keepalive

import android.app.Service
import android.content.Intent
import android.os.IBinder
import com.zikai.qinghe.core.FeatureManager
import com.zikai.qinghe.core.Logs
import com.zikai.qinghe.features.wifi.NotificationHelper

/**
 * 无人值守保活前台服务：START_STICKY + stopWithTask=false。
 * 被系统回收后由 STICKY / Alarm / JobScheduler / root 看门狗任意一路拉起。
 */
class KeepAliveService : Service() {

    override fun onCreate() {
        super.onCreate()
        NotificationHelper.ensureChannel(this)
        startForeground(
            NOTIFICATION_ID,
            NotificationHelper.build(this, "无人值守保活", "开机自启 · 每 60 秒自检并拉起已开启功能")
        )
        running = true
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (!KeepAlive.isEnabled(this)) {
            Logs.i("keep", "保活开关未开启，服务自行退出")
            stopSelf()
            return START_NOT_STICKY
        }
        KeepAlive.ensureSchedules(this)
        Thread {
            runCatching { FeatureManager.startEnabledFeatures(onlyMissing = true) }
                .onFailure { Logs.w("keep", "服务拉起功能失败: ${it.message}") }
        }.start()
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // 用户划掉最近任务后若服务被带走，数秒后由闹钟广播重新拉起
        KeepAlive.armRestart(this, 2_000L)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        running = false
        if (KeepAlive.isEnabled(this)) {
            Logs.w("keep", "保活服务被销毁，安排重新拉起")
            KeepAlive.armRestart(this, 5_000L)
        }
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    companion object {
        private const val NOTIFICATION_ID = NotificationHelper.NOTIFICATION_ID + 4

        @Volatile
        var running: Boolean = false
            private set
    }
}
