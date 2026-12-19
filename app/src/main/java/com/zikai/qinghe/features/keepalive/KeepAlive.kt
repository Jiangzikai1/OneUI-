package com.zikai.qinghe.features.keepalive

import android.app.AlarmManager
import android.app.PendingIntent
import android.app.job.JobInfo
import android.app.job.JobScheduler
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.zikai.qinghe.core.FeatureManager
import com.zikai.qinghe.core.Logs
import com.zikai.qinghe.core.RootShell
import java.io.File

/**
 * 无人值守保活 / 自启动。
 *
 * 多层保险：
 *  1) KernelSU/Magisk 根看门狗脚本（/data/adb/service.d/qinghe_keepalive.sh）：
 *     开机自动启动并在进程/服务没了时拉起重启（连 force-stop/被系统杀都能兜住）
 *  2) AlarmManager 每 60 秒自检（doze 白名单 + 精确闹钟已 root 放行）→ KeepAliveReceiver
 *  3) JobScheduler 每 15 分钟持久化任务兜底
 *  4) 常驻前台服务 KeepAliveService（START_STICKY、stopWithTask=false）
 *  5) BootReceiver 开机/更新/解锁后恢复所有已开启功能
 *
 * 只有用户打开的「无人值守保活」开关处于开启状态时才会运行；关闭后全部撤销。
 */
object KeepAlive {

    const val FEATURE_ID = "auto_keepalive"
    const val TICK_ACTION = "com.zikai.qinghe.action.KEEPALIVE_TICK"
    private const val TAG = "keep"
    private const val JOB_ID = 0x5148
    private const val ALARM_REQUEST = 0x4b41
    private const val WATCHDOG_PATH = "/data/adb/service.d/qinghe_keepalive.sh"
    private const val TICK_MS = 60_000L

    @Volatile
    private var lastAmnestyAt = 0L

    fun isEnabled(ctx: Context): Boolean =
        FeatureManager.byId(FEATURE_ID)?.let { FeatureManager.isEnabled(it) } ?: false

    /** Application.onCreate 时调用：只要保活开关开着就确保守护与调度存在（无论进程被谁拉起） */
    fun onAppCreate(ctx: Context) {
        if (!isEnabled(ctx)) return
        Thread {
            runCatching { ensureAll(ctx) }.onFailure { Logs.w(TAG, "进程启动保活失败: ${it.message}") }
        }.start()
    }

    fun start(ctx: Context) {
        val app = ctx.applicationContext
        ensureSchedules(app)
        startService(app)
        Thread { runCatching { applyRootAmnesty(app) }.onFailure { Logs.w(TAG, "root 保活配置失败: ${it.message}") } }.start()
    }

    fun stop(ctx: Context) {
        val app = ctx.applicationContext
        cancelSchedules(app)
        runCatching { app.stopService(Intent(app, KeepAliveService::class.java)) }
        Thread { runCatching { removeRootWatchdog(app) } }.start()
    }

    /** 开机 / 更新 / 解锁广播统一入口 */
    fun onBoot(ctx: Context, action: String, onlyMissing: Boolean) {
        val app = ctx.applicationContext
        if (!FeatureManager.anyEnabled()) {
            Logs.i(TAG, "收到 $action，但没有开启任何功能，跳过启动")
            return
        }
        Logs.i(TAG, "收到 $action，恢复已启用功能")
        runCatching { FeatureManager.startEnabledFeatures(onlyMissing = onlyMissing) }
            .onFailure { Logs.e(TAG, "恢复功能失败: ${it.message}") }
        if (isEnabled(app)) start(app)
    }

    /** 自检：拉起守护服务 + 只补拉没在跑的功能服务 + 调度下一次自检 */
    fun ensureAll(ctx: Context) {
        val app = ctx.applicationContext
        if (!isEnabled(app)) {
            cancelSchedules(app)
            return
        }
        ensureSchedules(app)
        startService(app)
        runCatching { FeatureManager.startEnabledFeatures(onlyMissing = true) }
            .onFailure { Logs.w(TAG, "自检拉起功能失败: ${it.message}") }
        Thread { runCatching { applyRootAmnesty(app) } }.start()
    }

    fun ensureSchedules(ctx: Context) {
        val app = ctx.applicationContext
        scheduleAlarm(app, TICK_MS)
        runCatching {
            val js = app.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler ?: return@runCatching
            if (js.getPendingJob(JOB_ID) != null) return@runCatching
            val job = JobInfo.Builder(JOB_ID, ComponentName(app, KeepAliveJobService::class.java))
                .setPeriodic(15 * 60_000L)
                .setPersisted(true)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_NONE)
                .build()
            js.schedule(job)
        }.onFailure { Logs.w(TAG, "注册 JobScheduler 失败: ${it.message}") }
    }

    fun scheduleNext(ctx: Context, delayMs: Long = TICK_MS) = scheduleAlarm(ctx.applicationContext, delayMs)

    fun armRestart(ctx: Context, delayMs: Long = 3_000L) = scheduleAlarm(ctx.applicationContext, delayMs)

    fun cancelSchedules(ctx: Context) {
        val app = ctx.applicationContext
        runCatching {
            val am = app.getSystemService(Context.ALARM_SERVICE) as? AlarmManager
            val pi = tickIntent(app, PendingIntent.FLAG_UPDATE_CURRENT)
            if (am != null && pi != null) am.cancel(pi)
            pi?.cancel()
        }
        runCatching {
            val js = app.getSystemService(Context.JOB_SCHEDULER_SERVICE) as? JobScheduler
            js?.cancel(JOB_ID)
        }
    }

    private fun tickIntent(ctx: Context, flags: Int): PendingIntent? {
        val i = Intent(ctx, KeepAliveReceiver::class.java).setAction(TICK_ACTION)
        return PendingIntent.getBroadcast(ctx, ALARM_REQUEST, i, flags or PendingIntent.FLAG_IMMUTABLE)
    }

    private fun scheduleAlarm(ctx: Context, delayMs: Long) {
        runCatching {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as? AlarmManager ?: return
            val pi = tickIntent(ctx, PendingIntent.FLAG_UPDATE_CURRENT) ?: return
            val triggerAt = SystemClock.elapsedRealtime() + delayMs
            val exact = Build.VERSION.SDK_INT < Build.VERSION_CODES.S || am.canScheduleExactAlarms()
            if (exact) {
                am.setExactAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            } else {
                am.setAndAllowWhileIdle(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, pi)
            }
        }.onFailure { Logs.w(TAG, "设置自检闹钟失败: ${it.message}") }
    }

    /** 后台启动前台服务；被系统拦下时用 root 兜底 */
    fun startService(ctx: Context) {
        val app = ctx.applicationContext
        runCatching {
            ContextCompat.startForegroundService(app, Intent(app, KeepAliveService::class.java))
            return
        }.onFailure { Logs.w(TAG, "startForegroundService 失败: ${it.message}") }
        if (RootShell.isAvailable()) {
            RootShell.exec("am start-foreground-service -n ${app.packageName}/.features.keepalive.KeepAliveService")
        }
    }

    /**
     * root 增强：防 Doze/待机/省电策略限制 + 精确闹钟 + 写入 KernelSU 看门狗脚本。
     * 60 秒节流，避免每次自检都起 root。
     */
    private fun applyRootAmnesty(ctx: Context) {
        if (!isEnabled(ctx)) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastAmnestyAt < 60_000L) return
        if (!RootShell.isAvailable()) return
        lastAmnestyAt = now
        val pkg = ctx.packageName
        RootShell.exec(
            "cmd deviceidle whitelist +$pkg; " +
                "am set-standby-bucket $pkg active; " +
                "cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow; " +
                "cmd appops set $pkg RUN_IN_BACKGROUND allow; " +
                "cmd appops set $pkg SCHEDULE_EXACT_ALARM allow"
        )
        installRootWatchdog(ctx)
    }

    private fun scriptText(): String = """
#!/system/bin/sh
# OneUI 轻盒 无人值守看门狗（由 App 自动生成/维护，关闭保活开关时会自动删除）
PKG=com.zikai.qinghe
PREF=/data/data/${'$'}PKG/shared_prefs/qinghe.xml
while [ "${'$'}(getprop sys.boot_completed)" != "1" ]; do sleep 5; done
sleep 15
CNT=${'$'}(ps -A -o ARGS 2>/dev/null | grep -cE '^sh /data/adb/service.d/qinghe_keepalive\.sh${'$'}')
if [ "${'$'}CNT" -gt 1 ]; then exit 0; fi
while true; do
  if ! pm path ${'$'}PKG >/dev/null 2>&1; then exit 0; fi
  if [ ! -f "${'$'}PREF" ]; then sleep 10; continue; fi
  if ! grep -q 'feature_enabled_auto_keepalive" value="true"' "${'$'}PREF" 2>/dev/null; then exit 0; fi
  if [ -z "${'$'}(pidof ${'$'}PKG)" ]; then
    am start-foreground-service -n ${'$'}PKG/.features.keepalive.KeepAliveService >/dev/null 2>&1
    if [ -z "${'$'}(pidof ${'$'}PKG)" ]; then
      am start -n ${'$'}PKG/.ui.MainActivity >/dev/null 2>&1
    fi
  else
    if ! dumpsys activity services ${'$'}PKG 2>/dev/null | grep -q KeepAliveService; then
      am start-foreground-service -n ${'$'}PKG/.features.keepalive.KeepAliveService >/dev/null 2>&1
    fi
    if ! dumpsys activity services ${'$'}PKG 2>/dev/null | grep -q WifiAutoLoginService; then
      if grep -q 'feature_enabled_wifi_autologin" value="true"' "${'$'}PREF" 2>/dev/null; then
        am start-foreground-service -n ${'$'}PKG/.features.wifi.WifiAutoLoginService >/dev/null 2>&1
      fi
    fi
  fi
  sleep 20
done &
""".trimStart()

    private fun installRootWatchdog(ctx: Context) {
        val cache = File(ctx.cacheDir, "qinghe_keepalive.sh")
        cache.writeText(scriptText())
        val out = RootShell.exec(
            "mkdir -p /data/adb/service.d; " +
                "cp \"${cache.absolutePath}\" $WATCHDOG_PATH; chmod 755 $WATCHDOG_PATH; chown 0:0 $WATCHDOG_PATH; " +
                "if ! ps -A -o ARGS 2>/dev/null | grep -qE '^sh /data/adb/service.d/qinghe_keepalive\\.sh${'$'}'; then " +
                "(setsid $WATCHDOG_PATH >/dev/null 2>&1 < /dev/null &); fi; " +
                "echo watchdog-ok"
        )
        Logs.i(TAG, "root 看门狗: ${out.trim().take(60)}")
    }

    private fun removeRootWatchdog(ctx: Context) {
        if (!RootShell.isAvailable()) return
        RootShell.exec("pkill -f qinghe_keepalive.sh; rm -f $WATCHDOG_PATH; echo watchdog-removed")
        Logs.i(TAG, "已移除 root 看门狗")
    }
}
