package com.zikai.qinghe.features.keepalive

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.zikai.qinghe.core.Logs

/** AlarmManager 每分钟自检广播：检查并拉起守护服务与所有已开启但没在跑的功能服务。 */
class KeepAliveReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != KeepAlive.TICK_ACTION) return
        val app = context.applicationContext
        val pending = goAsync()
        Thread {
            try {
                if (!KeepAlive.isEnabled(app)) {
                    KeepAlive.cancelSchedules(app)
                    return@Thread
                }
                Logs.i("keep", "定时自检")
                KeepAlive.ensureAll(app)
            } catch (e: Exception) {
                Logs.w("keep", "自检异常: ${e.message}")
            } finally {
                pending.finish()
            }
        }.start()
    }
}
