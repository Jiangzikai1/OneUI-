package com.zikai.qinghe.features.wifi

import android.content.Context
import android.net.wifi.WifiManager
import com.zikai.qinghe.core.Logs
import com.zikai.qinghe.core.RootShell

/**
 * 主动连网（root 增强）。
 *
 * 两条路：
 *  - 新版系统（One UI 7/8 等）的 `cmd wifi` 带 connect-network，直接指定 SSID 立刻连；
 *  - 三星 One UI 6.1 等把 connect-network 精简掉了：退化为「系统建议网络 + 打开 WiFi + 触发扫描」，
 *    由系统自动加入（见 [WifiSuggester]），不靠点屏幕。
 */
object WifiConnector {

    /** connect-network 是否可用，探测一次即可 */
    @Volatile
    private var connectCmd: Boolean? = null

    fun supportsConnectCommand(): Boolean {
        connectCmd?.let { return it }
        val ok = runCatching {
            RootShell.exec("cmd wifi help").contains("connect-network")
        }.getOrDefault(false)
        connectCmd = ok
        Logs.i("wifi", "cmd wifi connect-network 可用=$ok")
        return ok
    }

    private fun wm(ctx: Context): WifiManager? =
        ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    fun isWifiEnabled(ctx: Context): Boolean =
        runCatching { wm(ctx)?.isWifiEnabled == true }.getOrDefault(false)

    /**
     * 确保 WiFi 处于打开状态（被手动关掉时强制打开）。
     * root 用 `cmd wifi set-wifi-enabled enabled`（Samsung 6.1 实测可用），无 root 退回系统 API。
     */
    fun ensureWifiOn(ctx: Context): Boolean {
        if (isWifiEnabled(ctx)) return true
        Logs.i("wifi", "WiFi 处于关闭状态，自动强制打开")
        if (RootShell.isAvailable()) {
            RootShell.exec("cmd wifi set-wifi-enabled enabled")
        } else {
            runCatching { wm(ctx)?.isWifiEnabled = true }
        }
        // 开关状态是异步刷新的，稍等系统落状态，避免 3 秒巡检重复触发
        repeat(12) {
            if (isWifiEnabled(ctx)) return true
            Thread.sleep(250)
        }
        return isWifiEnabled(ctx)
    }

    /** 触发一次主动扫描，让系统尽快发现保存过/建议过的网络并自动加入 */
    fun startScan(ctx: Context) {
        if (RootShell.isAvailable()) {
            RootShell.exec("cmd wifi start-scan")
        } else {
            runCatching { @Suppress("DEPRECATION") wm(ctx)?.startScan() }
        }
    }

    /** 触发扫描并等系统回填结果（扫描通常 2~3 秒完成） */
    fun startScanAndWait(ctx: Context, waitMs: Long = 2_500L) {
        startScan(ctx)
        runCatching { Thread.sleep(waitMs) }
    }

    /** 系统说"命令被接受"——只有明确 initiated/success/connected 才算，拒绝类输出一律算失败 */
    private fun connectAccepted(out: String): Boolean {
        val s = out.lowercase()
        if (s.contains("fail") || s.contains("error") || s.contains("no suitable") ||
            s.contains("not found") || s.contains("cannot") || s.contains("unable") ||
            s.contains("invalid") || s.contains("reject")
        ) return false
        return s.contains("initiated") || s.contains("success") || s.contains("connected")
    }

    /**
     * 重建一次 WiFi 连接（关→开），用于门户登录成功后让系统 NetworkMonitor
     * 重新验证网络并清掉「登录到 WLAN 网络」通知/感叹号。会话按 MAC 保持，重连不会掉登录。
     */
    fun bounceWifi(ctx: Context): Boolean {
        if (!RootShell.isAvailable()) return false
        Logs.i("wifi", "重建 WiFi 连接以触发系统重新验证")
        RootShell.exec("cmd wifi set-wifi-enabled disabled")
        Thread.sleep(1_200)
        RootShell.exec("cmd wifi set-wifi-enabled enabled")
        Thread.sleep(800)
        startScan(ctx)
        return true
    }

    /**
     * 扫描结果里有没有这个 SSID。
     *
     * `cmd wifi list-scan-results` 的表格是「BSSID 频率 RSSI 时长 SSID [Flags]」，
     * SSID 不带引号、以空格分隔，所以按"整词相等"匹配，避免 ALTATRONIC-OFFICE
     * 误命中 ALTATRONIC-OFFICE-5G 这类前缀相同的网络。
     */
    fun visible(ctx: Context, ssid: String): Boolean {
        val out = RootShell.exec("cmd wifi list-scan-results")
        if (out.isBlank()) return false
        val target = ssid.trim()
        if (target.isEmpty()) return false
        return out.lineSequence().any { line ->
            line.contains("\"$target\"") ||
                line.split(Regex("\\s{2,}")).any { it.trim() == target } ||
                line.contains(" $target ")
        }
    }

    data class VisibleAp(val ssid: String, val rssi: Int)

    /** 解析 `cmd wifi list-scan-results`：可见 SSID 及信号，强到弱；超过 maxAgeSec 的旧扫描结果丢弃 */
    fun scanVisible(ctx: Context, maxAgeSec: Int = 180): List<VisibleAp> {
        val out = runCatching { RootShell.exec("cmd wifi list-scan-results") }.getOrDefault("")
        if (out.isBlank()) return emptyList()
        val list = ArrayList<VisibleAp>()
        out.lineSequence().forEach { line ->
            val t = line.trim().split(Regex("\\s+"))
            if (t.size < 6) return@forEach
            val rssi = t[2].substringBefore('(').toIntOrNull() ?: return@forEach
            val age = t[3].toDoubleOrNull() ?: 0.0
            if (age > maxAgeSec) return@forEach
            val flagIdx = t.indexOfFirst { it.startsWith("[") }
            if (flagIdx <= 4) return@forEach
            val ssid = t.subList(4, flagIdx).joinToString(" ").trim()
            if (ssid.isNotEmpty()) list.add(VisibleAp(ssid, rssi))
        }
        return list.sortedByDescending { it.rssi }
    }

    /** 系统里已经保存过密码/配置、且当前为开放（无需 PSK）的 SSID 列表 */
    fun savedOpenSsids(ctx: Context): List<String> {
        val out = runCatching { RootShell.exec("cmd wifi list-networks") }.getOrDefault("")
        if (out.isBlank()) return emptyList()
        val res = LinkedHashSet<String>()
        out.lineSequence().forEach { line ->
            val t = line.trim().split(Regex("\\s{2,}"))
            if (t.size >= 3 && t[2].trim().equals("open", ignoreCase = true)) {
                val ssid = t[1].trim()
                if (ssid.isNotBlank()) res.add(ssid)
            }
        }
        return res.toList()
    }

    /** 连接开放网络（系统已保存被禁用、或上次成功登录过的门户 SSID） */
    fun connectOpen(ctx: Context, ssid: String): Boolean {
        val target = ssid.trim()
        if (target.isBlank()) return false
        if (!supportsConnectCommand()) {
            WifiSuggester.sync(ctx)
            ensureWifiOn(ctx)
            startScan(ctx)
            return false
        }
        val out = RootShell.exec("cmd wifi connect-network \"$target\" open", timeoutSec = 15)
        val ok = connectAccepted(out)
        Logs.i("wifi", "连接开放网络 $target: ${out.trim().lineSequence().firstOrNull()?.take(60) ?: "无输出"}")
        return ok
    }

    /**
     * 发起连接。返回是否"命令成功"（真正的连上还要等系统回调）。
     * 开放网络不传密码；WPA2 先试 wpa2，失败再退回 wpa3。
     * 不支持 connect-network 的机型交给建议网络自动连，返回 false 由调用方继续等待回调。
     */
    fun connect(ctx: Context, account: WifiAccount): Boolean {
        val ssid = account.ssid.trim()
        if (ssid.isBlank()) return false

        if (!supportsConnectCommand()) {
            WifiSuggester.sync(ctx)
            ensureWifiOn(ctx)
            startScan(ctx)
            return false
        }

        val pwd = account.password
        val wifiPsk = account.security != "open" && pwd.length in 8..63
        val commands = buildList {
            if (!wifiPsk) {
                add("cmd wifi connect-network \"$ssid\" open")
            }
            if (wifiPsk) {
                add("cmd wifi connect-network \"$ssid\" wpa2 \"$pwd\"")
                add("cmd wifi connect-network \"$ssid\" wpa3 \"$pwd\"")
            }
        }

        val safeLabel = if (wifiPsk) {
            "cmd wifi connect-network \"$ssid\" wpa2/wpa3 <密码已隐藏>"
        } else {
            "cmd wifi connect-network \"$ssid\" open"
        }
        commands.forEach { cmd ->
            val out = RootShell.exec(cmd, timeoutSec = 15)
            val ok = connectAccepted(out)
            Logs.i("wifi", "连接 $ssid: $safeLabel -> ${out.lineSequence().firstOrNull()?.take(60) ?: "无输出"}")
            if (ok) return true
        }
        return false
    }
}
