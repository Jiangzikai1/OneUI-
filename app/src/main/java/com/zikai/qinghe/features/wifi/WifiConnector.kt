package com.zikai.qinghe.features.wifi

import android.content.Context
import com.zikai.qinghe.core.Logs
import com.zikai.qinghe.core.RootShell

/**
 * 主动连网（需要 root）。
 *
 * 系统的自动重连只对"自己保存过、且标记为自动加入"的网络生效；开放网络在多数三星机型上
 * 默认不会自动加入，公司这种 ALTATRONIC-OFFICE 就是典型 —— 每次都要手动点一下。
 * 这里用 `cmd wifi connect-network` 代替手点，root 下可直接调系统 shell。
 */
object WifiConnector {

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

    /**
     * 发起连接。返回是否"命令成功"（真正的连上还要等系统回调）。
     * 开放网络不传密码；其余按 wpa2 传，失败再退回 wpa3（有的企业网是 WPA3 过渡模式）。
     */
    fun connect(account: WifiAccount): Boolean {
        val ssid = account.ssid.trim()
        if (ssid.isBlank()) return false

        val commands = buildList {
            if (account.security == "open") {
                add("cmd wifi connect-network \"$ssid\" open")
            } else {
                val pwd = account.password
                if (pwd.isNotBlank()) {
                    add("cmd wifi connect-network \"$ssid\" wpa2 \"$pwd\"")
                    add("cmd wifi connect-network \"$ssid\" wpa3 \"$pwd\"")
                }
            }
        }

        commands.forEach { cmd ->
            val out = RootShell.exec(cmd, timeoutSec = 15)
            val ok = out.contains("success", ignoreCase = true) ||
                out.contains("connected", ignoreCase = true) ||
                (!out.contains("fail", ignoreCase = true) && !out.contains("error", ignoreCase = true))
            Logs.i("wifi", "连接 $ssid: $cmd -> ${out.lineSequence().firstOrNull()?.take(60) ?: "无输出"}")
            if (ok) return true
        }
        return false
    }
}
