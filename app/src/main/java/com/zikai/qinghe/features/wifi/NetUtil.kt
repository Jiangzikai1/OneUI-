package com.zikai.qinghe.features.wifi

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.wifi.WifiInfo
import android.net.wifi.WifiManager
import android.os.SystemClock
import com.zikai.qinghe.core.Logs
import com.zikai.qinghe.core.RootShell
import java.net.Inet4Address

/**
 * 网络与 SSID 读取。
 * 优先级：系统 API（需定位权限）→ WifiManager（旧通道）→ root（KernelSU 下 `cmd wifi status`）。
 * 全部失败也不影响登录：配置里可以选“匹配任意门户 WiFi”。
 */
object NetUtil {

    private const val UNKNOWN = "<unknown ssid>"

    @Volatile
    private var lastWarnAt = 0L

    @Volatile
    private var rootSsid: String? = null

    @Volatile
    private var rootSsidAt = 0L

    fun wifiNetwork(cm: ConnectivityManager): Network? {
        cm.allNetworks.forEach { n ->
            val caps = cm.getNetworkCapabilities(n) ?: return@forEach
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) return n
        }
        return null
    }

    fun isWifiNetwork(cm: ConnectivityManager, network: Network?): Boolean {
        val caps = cm.getNetworkCapabilities(network ?: return false) ?: return false
        return caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)
    }

    fun gateway(cm: ConnectivityManager, network: Network): String? {
        val lp = cm.getLinkProperties(network) ?: return null
        lp.routes?.forEach { r ->
            val g = r.gateway
            if (r.isDefaultRoute && g is Inet4Address) return g.hostAddress
        }
        return null
    }

    fun ssid(ctx: Context): String? {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

        // 1) NetworkCapabilities.transportInfo
        runCatching {
            val n = wifiNetwork(cm) ?: return@runCatching
            val info = cm.getNetworkCapabilities(n)?.transportInfo
            if (info is WifiInfo) {
                val s = info.ssid?.trim('"')
                if (!s.isNullOrBlank() && s != UNKNOWN) return s
            }
        }

        // 2) WifiManager 旧通道（部分 ROM 仍可用）
        runCatching {
            val wm = ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as WifiManager
            val s = @Suppress("DEPRECATION") wm.connectionInfo?.ssid?.trim('"')
            if (!s.isNullOrBlank() && s != UNKNOWN) return s
        }

        // 3) root 兜底：起 su 进程较贵，这里缓存 30 秒，避免界面每次刷新都执行一次
        if (RootShell.isAvailable()) {
            val now = SystemClock.elapsedRealtime()
            val cached = rootSsid
            if (!cached.isNullOrBlank() && now - rootSsidAt < 30_000) return cached
            val out = RootShell.exec("cmd wifi status")
            val hit = Regex("SSID:\\s*\"([^\"]+)\"").find(out)?.groupValues?.get(1)
            rootSsid = hit
            rootSsidAt = now
            if (!hit.isNullOrBlank()) return hit
        }

        // 4) 限流告警，避免 2 秒一条刷屏
        val now = SystemClock.elapsedRealtime()
        if (now - lastWarnAt > 60_000) {
            lastWarnAt = now
            Logs.w("net", "SSID 读取不到（定位权限/定位开关/root 均不可用），不影响“匹配任意门户”模式")
        }
        return null
    }


    fun validated(cm: ConnectivityManager, network: Network?): Boolean {
        val caps = cm.getNetworkCapabilities(network ?: return false) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }

    /** 当前已连接 WiFi 的安全类型：0=开放，其余按 wpa2 处理；读不到默认 open */
    fun currentSecurityType(ctx: Context): String = runCatching {
        if (RootShell.isAvailable()) {
            val out = RootShell.exec("cmd wifi status")
            val m = Regex("Security type:\\s*(\\d+)").find(out)
            if (m != null) return@runCatching if (m.groupValues[1] == "0") "open" else "wpa2"
        }
        "open"
    }.getOrDefault("open")

    fun connected(cm: ConnectivityManager): Boolean {
        val caps = cm.getNetworkCapabilities(cm.activeNetwork ?: return false) ?: return false
        return caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
    }
}
