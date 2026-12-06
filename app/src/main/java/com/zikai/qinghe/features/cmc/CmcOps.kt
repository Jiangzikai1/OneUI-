package com.zikai.qinghe.features.cmc

import com.zikai.qinghe.core.Logs
import com.zikai.qinghe.core.RootShell

/**
 * 原模块 s24_cmc_push_route 的逻辑移植（纯 root，无系统分区改动）。
 *
 * 原理：Samsung Push（com.sec.spp.push）本来要连 <brokerIP>:5229 建立跨设备通话通道，
 * 但某些网络（港版刷国行 + 代理/路由差异）打不通；原模块把它 DNAT 到本机 relay，
 * relay 再用一条"可用路径"连回 broker。
 *
 * 这里用 Java Socket 实现 relay，替代原模块依赖的 busybox nc，因此不需要 busybox。
 */
object CmcOps {

    const val PUSH_PKG = "com.sec.spp.push"
    private const val PREFS =
        "/data/user_de/0/com.sec.spp.push/shared_prefs/com.sec.spp.push.config.xml"

    private const val NAT = "QH_CMC_NAT"
    private const val FILTER = "QH_CMC_FILT"
    const val PORT_FIRST = 55329
    const val PORT_SECOND = 55330
    const val BROKER_PORT = 5229

    fun pushUid(): Int? {
        if (!RootShell.isAvailable()) return null
        val out = RootShell.exec("cmd package list packages --user 0 -U $PUSH_PKG")
        val m = Regex("package:$PUSH_PKG\\s+uid:(\\d+)").find(out) ?: return null
        return m.groupValues[1].toIntOrNull()
    }

    /** 读取 Samsung Push 记录的上游 broker IP（与原模块的过滤规则一致）。 */
    fun upstreams(): List<String> {
        val xml = RootShell.exec("cat $PREFS")
        if (!xml.contains("an-gld.push.samsungosp.com")) return emptyList()
        val ips = Regex("<string name=\"(?:primaryIp|secondaryIp)\">([0-9.]+)</string>")
            .findAll(xml).map { it.groupValues[1] }.distinct().toList()
        return ips.filter { ip ->
            val p = ip.split(".").mapNotNull { it.toIntOrNull() }
            p.size == 4 && p[0] in 1..223 && p[0] != 10 && p[0] != 127 &&
                !(p[0] == 169 && p[1] == 254) && !(p[0] == 172 && p[1] in 16..31) &&
                !(p[0] == 192 && p[1] == 168) && !(p[0] == 100 && p[1] in 64..127)
        }
    }

    fun applyRules(uid: Int, targets: List<String>): Boolean {
        val cmd = buildString {
            append("IPT=/system/bin/iptables; ")
            // 清理旧链
            append("\$IPT -w 3 -t nat -D OUTPUT -j $NAT 2>/dev/null; ")
            append("\$IPT -w 3 -t nat -F $NAT 2>/dev/null; ")
            append("\$IPT -w 3 -t nat -X $NAT 2>/dev/null; ")
            append("\$IPT -w 3 -D OUTPUT -j $FILTER 2>/dev/null; ")
            append("\$IPT -w 3 -F $FILTER 2>/dev/null; ")
            append("\$IPT -w 3 -X $FILTER 2>/dev/null; ")
            // 只允许 Push 自己访问本机 relay 端口，其他 uid 一律拒绝
            append("\$IPT -w 3 -N $FILTER && ")
            append("\$IPT -w 3 -A $FILTER -p tcp -d 127.0.0.1 --dport $PORT_FIRST:$PORT_SECOND ")
            append("-m owner ! --uid-owner $uid -j REJECT && ")
            append("\$IPT -w 3 -I OUTPUT -j $FILTER && ")
            append("\$IPT -w 3 -t nat -N $NAT && ")
            append("\$IPT -w 3 -t nat -I OUTPUT -j $NAT && ")
            targets.take(2).forEachIndexed { i, ip ->
                val port = PORT_FIRST + i
                append("\$IPT -w 3 -t nat -A $NAT -p tcp -d $ip --dport $BROKER_PORT ")
                append("-m owner --uid-owner $uid -j DNAT --to-destination 127.0.0.1:$port && ")
            }
            append("echo RULES_OK")
        }
        val out = RootShell.exec(cmd, timeoutSec = 30)
        val ok = out.contains("RULES_OK")
        Logs.i("cmc", "applyRules ok=$ok targets=$targets")
        return ok
    }

    fun clearRules() {
        RootShell.exec(
            "IPT=/system/bin/iptables; " +
                "\$IPT -w 3 -t nat -D OUTPUT -j $NAT 2>/dev/null; " +
                "\$IPT -w 3 -t nat -F $NAT 2>/dev/null; " +
                "\$IPT -w 3 -t nat -X $NAT 2>/dev/null; " +
                "\$IPT -w 3 -D OUTPUT -j $FILTER 2>/dev/null; " +
                "\$IPT -w 3 -F $FILTER 2>/dev/null; " +
                "\$IPT -w 3 -X $FILTER 2>/dev/null; echo CLEARED",
            timeoutSec = 20
        )
        Logs.i("cmc", "规则已清理")
    }

    fun dump(): String = RootShell.exec(
        "/system/bin/iptables -w 3 -t nat -L $NAT -nvx 2>&1; " +
            "/system/bin/iptables -w 3 -L $FILTER -nvx 2>&1",
        timeoutSec = 15
    ).trim()
}
