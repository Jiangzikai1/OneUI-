package com.zikai.qinghe.features.bypass

import android.content.Context
import android.provider.Settings
import com.zikai.qinghe.core.Logs
import com.zikai.qinghe.core.Prefs
import com.zikai.qinghe.core.RootShell

/**
 * 三星旁路充电底层控制，按机型能力自动选路径：
 *
 * 1) HARDWARE：内核有 /sys/class/power_supply/battery/pass_through（S22 及以后、One UI 新版）。
 *    写 Settings.System.pass_through = 1，One UI 的 BatteryService 会把值镜像到该节点。
 *    注意：三星固件只在 PD/PPS（25W+）充电器下才真正把电池移出回路；普通 USB 只会标记不生效。
 *
 * 2) EMULATED：没有硬件旁路节点（如 S21 Ultra / SM-G9980）。
 *    用 batt_full_capacity（充电上限）做兼容直供：高于上限时把截止上限压到当前电量，
 *    电池立刻停止充电、系统由充电器供电、电池电流≈0（不会像 slate 模式那样放电）；
 *    低于下限时恢复原始上限，正常充电。
 *
 * 阈值（低/高电量）带迟滞：<= 下限恢复充电，>= 上限进入旁路/直供，中间保持当前状态。
 */
object BypassCharge {

    enum class Mode { HARDWARE, EMULATED, NONE }

    const val SETTING_KEY = "pass_through"
    const val KEY_LOW = "bypass_low"
    const val KEY_HIGH = "bypass_high"
    const val KEY_BAND = "bypass_band_active"

    const val DEFAULT_LOW = 40
    const val DEFAULT_HIGH = 80
    const val MIN_LOW = 20
    const val MIN_GAP = 5

    private const val TAG = "bypass"
    private const val PASS_NODE = "/sys/class/power_supply/battery/pass_through"
    private const val CAP_NODE = "/sys/class/power_supply/battery/batt_full_capacity"
    private const val BACKUP_KEY = "bypass_cap_backup"

    /** 安全地板：电量 <= 20% 时恢复充电（与三星固件的 20% 保护一致） */
    private const val SAFETY_FLOOR = 20
    private const val CAP_CEILING = 99

    @Volatile
    private var cachedMode: Mode? = null

    /** 上次写入成功的截止上限，值没变就不再起 root 进程 */
    @Volatile
    private var lastCapWritten: String? = null

    @Volatile
    private var capNodeChecked: Boolean? = null

    private fun root(cmd: String): String = RootShell.exec(cmd).trim()

    fun detectMode(force: Boolean = false): Mode {
        cachedMode?.let { if (!force) return it }
        val m = when {
            root("[ -e $PASS_NODE ] && echo 1 || echo 0") == "1" -> Mode.HARDWARE
            root("[ -w $CAP_NODE ] && echo 1 || echo 0") == "1" -> Mode.EMULATED
            else -> Mode.NONE
        }
        cachedMode = m
        Logs.i(TAG, "检测到充电控制模式: $m")
        return m
    }

    // ---------------- 阈值设置 ----------------

    fun low(ctx: Context): Int =
        Prefs.of(ctx).getInt(KEY_LOW, DEFAULT_LOW).coerceIn(MIN_LOW, 94)

    fun high(ctx: Context): Int {
        val l = low(ctx)
        return Prefs.of(ctx).getInt(KEY_HIGH, DEFAULT_HIGH).coerceIn(l + MIN_GAP, 99)
    }

    /** 写入高低阈值，自动保证 低 + 5 <= 高 <= 99 */
    fun setThresholds(ctx: Context, lowIn: Int, highIn: Int) {
        val l = lowIn.coerceIn(MIN_LOW, 94)
        val h = highIn.coerceIn(l + MIN_GAP, 99)
        Prefs.of(ctx).edit().putInt(KEY_LOW, l).putInt(KEY_HIGH, h).apply()
        Logs.i(TAG, "阈值更新: 低=$l% 高=$h%")
    }

    fun bandActive(ctx: Context): Boolean = Prefs.of(ctx).getBoolean(KEY_BAND, false)

    fun setBandActive(ctx: Context, active: Boolean) {
        Prefs.of(ctx).edit().putBoolean(KEY_BAND, active).apply()
    }

    // ---------------- 开关 ----------------

    /** 读取系统设置里的当前值；读不到返回 null（不把读失败当成 0）。 */
    fun readSetting(ctx: Context): Int? = runCatching {
        Settings.System.getInt(ctx.contentResolver, SETTING_KEY)
    }.getOrNull()

    /** 打开/关闭旁路功能（打开后具体充/旁路由阈值状态机决定）。 */
    fun setEnabled(ctx: Context, on: Boolean): Boolean {
        if (!RootShell.isAvailable()) {
            Logs.w(TAG, "setEnabled($on) 跳过：root 不可用")
            return false
        }
        if (!on) setBandActive(ctx, false)
        return when (detectMode()) {
            Mode.HARDWARE -> {
                if (on) applyHardware(false) else {
                    applyHardware(false)
                    cleanupEmulated(ctx)
                    true
                }
            }
            Mode.EMULATED -> if (on) ensureBackup(ctx) else disableEmulated(ctx)
            Mode.NONE -> {
                Logs.w(TAG, "本机既无 pass_through 节点也无 batt_full_capacity，无法旁路")
                false
            }
        }
    }

    /** 是否有 batt_full_capacity 可做兼容直供（硬件机型在非 PD/PPS 充电器下回退用） */
    fun hasCapNode(): Boolean {
        capNodeChecked?.let { return it }
        val ok = root("[ -w $CAP_NODE ] && echo 1 || echo 0") == "1"
        capNodeChecked = ok
        return ok
    }

    /** 关闭功能时清理兼容直供留下的截止上限与备份 */
    fun cleanupEmulated(ctx: Context) {
        restoreEmulated(ctx)
        Prefs.of(ctx).edit().remove(BACKUP_KEY).apply()
    }

    /** 硬件旁路：写系统设置 + 直写节点兜底。 */
    fun applyHardware(on: Boolean): Boolean {
        val v = if (on) 1 else 0
        val out = root(
            "settings put system $SETTING_KEY $v; " +
                "[ -w $PASS_NODE ] && echo $v > $PASS_NODE; " +
                "settings get system $SETTING_KEY"
        )
        val ok = out.lineSequence().lastOrNull()?.trim() == v.toString()
        Logs.i(TAG, "hardware pass_through=$v -> ${if (ok) "ok" else "fail($out)"}")
        return ok
    }

    // ---------------- 兼容直供（充电上限保持） ----------------

    /** 进入兼容模式前记下原始截止上限，只记一次，避免把覆盖值当原值。 */
    private fun ensureBackup(ctx: Context): Boolean {
        val prefs = Prefs.of(ctx)
        if (prefs.getString(BACKUP_KEY, null) == null) {
            val cur = readCap()
            prefs.edit().putString(BACKUP_KEY, cur).apply()
            Logs.i(TAG, "记录原充电上限 batt_full_capacity=$cur")
        }
        // 硬件路径的开关值清零，避免混用
        root("settings put system $SETTING_KEY 0")
        return true
    }

    /**
     * 兼容直供同步：
     *  - 插电且处于旁路状态：把截止上限压到当前电量（cap 跟随电量，电池不充不放）
     *  - 未插电 / 处于充电状态 / 电量低于安全地板：恢复原始上限，正常充电
     * @return 写入后的目标截止值；未保持（已恢复充电）返回 null
     */
    fun applyEmulated(ctx: Context, plugged: Boolean, level: Int, bypassOn: Boolean): Int? {
        if (Prefs.of(ctx).getString(BACKUP_KEY, null) == null) ensureBackup(ctx)
        if (!plugged || !bypassOn || level <= SAFETY_FLOOR) {
            restoreEmulated(ctx)
            return null
        }
        val target = level.coerceIn(SAFETY_FLOOR + 1, CAP_CEILING)
        return if (writeCap(target.toString())) target else null
    }

    fun restoreEmulated(ctx: Context) {
        val backup = Prefs.of(ctx).getString(BACKUP_KEY, null) ?: "100"
        writeCap(backup)
    }

    private fun writeCap(v: String): Boolean {
        if (lastCapWritten == v) return true
        val out = root("echo $v > $CAP_NODE; cat $CAP_NODE")
        val ok = out.lineSequence().lastOrNull()?.trim() == v
        if (ok) lastCapWritten = v
        Logs.i(TAG, "emulated batt_full_capacity=$v -> ${if (ok) "ok" else "fail($out)"}")
        return ok
    }

    private fun readCap(): String = root("cat $CAP_NODE").ifEmpty { "100" }

    private fun disableEmulated(ctx: Context): Boolean {
        val prefs = Prefs.of(ctx)
        val backup = prefs.getString(BACKUP_KEY, null) ?: "100"
        val ok = writeCap(backup)
        prefs.edit().remove(BACKUP_KEY).apply()
        root("settings put system $SETTING_KEY 0")
        return ok
    }

    /**
     * 硬件旁路是否真的在供电：读电池电流 current_now（mA）。
     * 三星固件即使写了 pass_through=1，也只有接 PD/PPS（25W+）充电器时才会真正把电池移出回路；
     * 普通 USB / 电脑口时电流仍有几百 mA（仍在充电/涓流）。
     */
    fun isEffectivelyBypassing(): Boolean {
        val out = root("cat /sys/class/power_supply/battery/current_now 2>/dev/null")
        val cur = out.trim().lineSequence().firstOrNull()?.trim()?.toLongOrNull() ?: return false
        return kotlin.math.abs(cur) <= 80L
    }

    /** 硬件路径的周期自愈：被系统重置或游戏助推器覆盖后补回当前期望值。 */
    fun enforceHardware(ctx: Context, on: Boolean): Boolean {
        val want = if (on) 1 else 0
        if (readSetting(ctx) == want) return true
        return applyHardware(on)
    }
}
