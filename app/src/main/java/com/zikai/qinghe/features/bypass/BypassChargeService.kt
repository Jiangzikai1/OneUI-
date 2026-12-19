package com.zikai.qinghe.features.bypass

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.IBinder
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.zikai.qinghe.core.FeatureManager
import com.zikai.qinghe.core.Logs
import com.zikai.qinghe.core.RootShell
import com.zikai.qinghe.features.wifi.NotificationHelper
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.util.Locale

/**
 * 全局旁路充电的常驻守护（只在功能开关打开时存在）。
 *
 * 为什么需要它：
 *  - 重启后 pass_through 会被系统重置为 0；
 *  - 游戏助推器只在自己的游戏前后台切换时写 pass_through（进游戏写 1、退游戏写 0），
 *    退出游戏会把全局值覆盖成 0；
 *  - 模拟路径（S21 等无硬件旁路节点）需要随电量/插拔动态调整充电截止上限。
 *
 * 不破坏省电原则：开关关闭 → 服务立即停，并把系统设置/充电上限还原。
 */
class BypassChargeService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    private val batteryReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action == Intent.ACTION_BATTERY_CHANGED) {
                plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
                val t = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)
                if (t != Int.MIN_VALUE) tempC = t / 10f
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        NotificationHelper.ensureChannel(this)
        startForeground(
            NotificationHelper.NOTIFICATION_ID + 2,
            NotificationHelper.build(this, "全局旁路充电", "已开启 · 插电时电池不过流")
        )
        running = true
        registerBatteryReceiver()
        scope.launch { loop() }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val enabled = runCatching {
            FeatureManager.byId(FEATURE_ID)?.let { FeatureManager.isEnabled(it) } ?: false
        }.getOrDefault(false)
        if (!enabled) {
            Logs.i(TAG, "开关未开启，服务自行退出")
            stopSelf()
            return START_NOT_STICKY
        }
        return START_STICKY
    }

    override fun onDestroy() {
        running = false
        runCatching { unregisterReceiver(batteryReceiver) }
        scope.cancel()
        state = "已关闭"
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun registerBatteryReceiver() {
        runCatching {
            val sticky = registerReceiver(
                batteryReceiver,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED)
            )
            plugged = sticky?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
            val t = sticky?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
            if (t != Int.MIN_VALUE) tempC = t / 10f
            level = sticky?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
            if (level < 0) level = capacity()
        }.onFailure { Logs.w(TAG, "注册电池广播失败: ${it.message}") }
    }

    private fun capacity(): Int {
        val bm = getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        return bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)?.takeIf { it in 0..100 }
            ?: level
    }

    private suspend fun loop() {
        var mode: BypassCharge.Mode? = null
        var lastPlug = !plugged
        var lastLevel = -1
        var lastSyncAt = 0L
        var lastEffectiveAt = 0L
        var effective = false
        var first = true

        while (scope.isActive) {
            if (!RootShell.isAvailable()) {
                state = "需要 root"
                first = true
                delay(10_000)
                continue
            }
            if (mode == null) mode = BypassCharge.detectMode()
            val nowLevel = capacity()
            val now = SystemClock.elapsedRealtime()
            val needSync = first || plugged != lastPlug || nowLevel != lastLevel ||
                now - lastSyncAt >= 15_000

            if (mode == BypassCharge.Mode.HARDWARE && plugged && now - lastEffectiveAt >= 5_000L) {
                lastEffectiveAt = now
                effective = BypassCharge.isEffectivelyBypassing()
            }
            if (needSync) {
                when (mode) {
                    BypassCharge.Mode.HARDWARE -> BypassCharge.enforceHardware(this@BypassChargeService)
                    BypassCharge.Mode.EMULATED -> BypassCharge.syncEmulated(this, plugged, nowLevel)
                    BypassCharge.Mode.NONE -> {}
                }
                lastPlug = plugged
                lastLevel = nowLevel
                lastSyncAt = now
                first = false
            }

            val s = buildState(mode, nowLevel, effective)
            if (s != state) {
                state = s
                Logs.i(TAG, "状态: $s")
            }
            delay(2_000)
        }
    }

    private fun buildState(mode: BypassCharge.Mode, lv: Int, effective: Boolean): String {
        val t = if (tempC > 0f) String.format(Locale.US, "%.1f℃", tempC) else ""
        return when {
            mode == BypassCharge.Mode.NONE -> "当前机型不支持"
            !plugged -> "已开启 · 等待插电"
            mode == BypassCharge.Mode.HARDWARE && !effective -> "已开启 · 需PD/PPS快充"
            lv <= 20 -> "电量低 · 恢复充电"
            mode == BypassCharge.Mode.HARDWARE -> "旁路中 $lv% $t".trim()
            else -> "直供中 $lv% $t".trim()
        }
    }

    companion object {
        const val FEATURE_ID = "bypass_charge"
        private const val TAG = "bypass"

        @Volatile var running: Boolean = false
            private set

        @Volatile var state: String = "未开启"
            private set

        @Volatile private var plugged: Boolean = false
        @Volatile private var level: Int = 0
        @Volatile private var tempC: Float = 0f

        fun start(ctx: Context) {
            runCatching {
                ContextCompat.startForegroundService(
                    ctx.applicationContext,
                    Intent(ctx.applicationContext, BypassChargeService::class.java)
                )
            }.onFailure { Logs.w(TAG, "启动旁路服务失败: ${it.message}") }
        }

        fun stop(ctx: Context) {
            runCatching {
                ctx.applicationContext.stopService(Intent(ctx.applicationContext, BypassChargeService::class.java))
            }
        }
    }
}
