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
 *    写 Settings.System.pass_through = 1，One UI 的 BatteryService 会把值镜像到该节点，
 *    充电器直接给系统供电，电池退出电流回路。
 *
 * 2) EMULATED：没有硬件旁路节点（如 S21 Ultra / SM-G9980）。
 *    三星这代只保留了 batt_full_capacity（充电截止上限）：把它压到当前电量（最高 99%），
 *    电池充到该点即截止，系统由充电器供电、电池电流归零，同样避免长期满电充电发热。
 *    拔掉充电器或电量 <= 20% 时恢复原上限，避免影响正常使用 / 低电回充。
 *
 * 所有写入都走 root（与项目其他 root 功能一致）。
 */
object BypassCharge {

    enum class Mode { HARDWARE, EMULATED, NONE }

    const val SETTING_KEY = "pass_through"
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

    /** 读取系统设置里的当前值；读不到返回 null（不把读失败当成 0）。 */
    fun readSetting(ctx: Context): Int? = runCatching {
        Settings.System.getInt(ctx.contentResolver, SETTING_KEY)
    }.getOrNull()

    /** 打开/恢复旁路开关。返回是否写入成功。 */
    fun setEnabled(ctx: Context, on: Boolean): Boolean {
        if (!RootShell.isAvailable()) {
            Logs.w(TAG, "setEnabled($on) 跳过：root 不可用")
            return false
        }
        return when (detectMode()) {
            Mode.HARDWARE -> applyHardware(on)
            Mode.EMULATED -> if (on) ensureBackup(ctx) else disableEmulated(ctx)
            Mode.NONE -> {
                Logs.w(TAG, "本机既无 pass_through 节点也无 batt_full_capacity，无法旁路")
                false
            }
        }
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

    /** 模拟路径：进入前记下原始截止上限，只记一次，避免把覆盖值当原值。 */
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
     * 模拟路径的周期同步（只在充电器插着且电量高于安全地板时压住上限）。
     * @return 写入后的目标截止值；写入失败返回 null
     */
    fun syncEmulated(ctx: Context, plugged: Boolean, level: Int): Int? {
        if (Prefs.of(ctx).getString(BACKUP_KEY, null) == null) ensureBackup(ctx)
        val backup = Prefs.of(ctx).getString(BACKUP_KEY, null) ?: "100"
        if (!plugged) {
            writeCap(backup)
            return null
        }
        if (level <= SAFETY_FLOOR) {
            writeCap(backup)
            return null
        }
        val target = level.coerceAtMost(CAP_CEILING)
        return if (writeCap(target.toString())) target else null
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

    /** 硬件路径的周期自愈：被系统重置或游戏助推器覆盖后补回 1；已为 1 时不起 root。 */
    fun enforceHardware(ctx: Context): Boolean {
        if (readSetting(ctx) == 1) return true
        return applyHardware(true)
    }
}
