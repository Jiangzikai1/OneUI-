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
import com.zikai.qinghe.R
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
 * 全局旁路充电守护（只在功能开关打开时存在）。
 *
 * 阈值状态机（带迟滞，避免反复横跳）：
 *  - 插电且电量 >= 上限 → 进入旁路：
 *       HARDWARE（S22+）写 pass_through=1 真硬件旁路；
 *       若 6 秒后电流仍 >80mA（普通/低压充电器不支持 PD/PPS），自动回退到
 *       batt_full_capacity 兼容直供保持（充电器供系统、电池电流≈0、不会放电）。
 *       EMULATED（S21 等）直接走兼容直供保持。
 *  - 插电且电量 <= 下限 → 退出旁路，恢复正常充电（充到上限再切回旁路）
 *  - 拔电 → 退出旁路状态，恢复原始充电上限；下次插电按当前电量重新判断
 *    （停电/耗电后低于上限会先补电，高于上限立即旁路）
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
            NotificationHelper.build(
                this, "全局旁路充电", "按电量阈值自动切换充电 / 旁路供电", R.drawable.ic_stat_bolt
            )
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
        var lastBand = false
        var lastSyncAt = 0L
        var first = true
        var effective = false
        var lastEffectiveAt = 0L
        var hwProbeAt = 0L
        var compat = false
        var compatLevel = -1
        var compatAt = 0L

        while (scope.isActive) {
            if (!RootShell.isAvailable()) {
                state = "需要 root"
                first = true
                delay(10_000)
                continue
            }
            if (mode == null) {
                mode = BypassCharge.detectMode()
                currentMode = mode
            }
            val lv = capacity()
            val now = SystemClock.elapsedRealtime()
            val low = BypassCharge.low(this)
            val high = BypassCharge.high(this)

            var band = BypassCharge.bandActive(this)
            if (!plugged) {
                if (band) {
                    band = false
                    BypassCharge.setBandActive(this, false)
                    Logs.i(TAG, "拔电：退出旁路状态，下次插电按当前电量重新判断")
                }
            } else {
                val nb = when {
                    !band && lv >= high -> true
                    band && lv <= low -> false
                    else -> band
                }
                if (nb != band) {
                    band = nb
                    BypassCharge.setBandActive(this, band)
                    Logs.i(TAG, "阈值切换：电量 $lv%（下限 $low% / 上限 $high%）→ ${if (band) "旁路/直供" else "恢复充电"}")
                }
            }

            val plugChanged = plugged != lastPlug
            if (plugChanged) {
                effective = false
                hwProbeAt = 0L
                compat = false
                compatLevel = -1
            }

            val transition = first || plugChanged || band != lastBand
            val periodic = now - lastSyncAt >= 15_000L
            val emuLevelChanged = mode == BypassCharge.Mode.EMULATED && band && lv != lastLevel
            val compatLevelChanged = mode == BypassCharge.Mode.HARDWARE && compat && band && lv != compatLevel

            if (transition || periodic || emuLevelChanged || compatLevelChanged) {
                when (mode) {
                    BypassCharge.Mode.HARDWARE -> {
                        if (plugged && band) {
                            if (compat) {
                                BypassCharge.applyEmulated(this, true, lv, true)
                                compatLevel = lv
                                compatAt = now
                            } else {
                                BypassCharge.applyHardware(true)
                                if (hwProbeAt == 0L) hwProbeAt = now
                            }
                        } else {
                            BypassCharge.applyHardware(false)
                            BypassCharge.restoreEmulated(this)
                        }
                    }
                    BypassCharge.Mode.EMULATED -> BypassCharge.applyEmulated(this, plugged, lv, band)
                    BypassCharge.Mode.NONE -> {}
                }
                lastPlug = plugged
                lastBand = band
                lastLevel = lv
                lastSyncAt = now
                first = false
            }

            // 硬件机型：给 6 秒确认 pass_through 是否真生效；非 PD/PPS 充电器自动回退兼容直供
            if (mode == BypassCharge.Mode.HARDWARE) {
                if (plugged && band) {
                    if (!compat && hwProbeAt > 0L && now - hwProbeAt >= 6_000L) {
                        if (now - lastEffectiveAt >= 3_000L) {
                            lastEffectiveAt = now
                            effective = BypassCharge.isEffectivelyBypassing()
                            if (!effective && BypassCharge.hasCapNode()) {
                                compat = true
                                Logs.i(TAG, "硬件旁路未生效（非 PD/PPS 充电器），改用兼容直供保持")
                                BypassCharge.applyEmulated(this, true, lv, true)
                                compatLevel = lv
                                compatAt = now
                            }
                        }
                    } else if (!compat && effective && now - lastEffectiveAt >= 10_000L) {
                        lastEffectiveAt = now
                        effective = BypassCharge.isEffectivelyBypassing()
                    } else if (compat && now - compatAt >= 15_000L) {
                        BypassCharge.applyEmulated(this, true, lv, true)
                        compatLevel = lv
                        compatAt = now
                    }
                } else {
                    effective = false
                    compat = false
                    hwProbeAt = 0L
                }
            }

            val s = buildState(mode, lv, effective, band, compat, low, high)
            if (s != state) {
                state = s
                Logs.i(TAG, "状态: $s")
            }
            delay(2_000)
        }
    }

    private fun buildState(
        mode: BypassCharge.Mode,
        lv: Int,
        effective: Boolean,
        band: Boolean,
        compat: Boolean,
        low: Int,
        high: Int
    ): String {
        val t = if (tempC > 0f) String.format(Locale.US, "%.1f℃", tempC) else ""
        return when {
            mode == BypassCharge.Mode.NONE -> "当前机型不支持"
            !plugged -> "已开启 · 等待插电"
            !band -> "充电中 $lv% → $high%"
            mode == BypassCharge.Mode.EMULATED -> "直供中 $lv% $t".trim()
            compat -> "兼容直供 $lv% $t".trim()
            effective -> "旁路中 $lv% $t".trim()
            else -> "检测旁路中 · $lv%"
        }
    }

    companion object {
        const val FEATURE_ID = "bypass_charge"
        private const val TAG = "bypass"

        @Volatile var running: Boolean = false
            private set

        @Volatile var state: String = "未开启"
            private set

        @Volatile var currentMode: BypassCharge.Mode? = null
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
