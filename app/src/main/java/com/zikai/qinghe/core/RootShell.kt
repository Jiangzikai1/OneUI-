package com.zikai.qinghe.core

import java.util.concurrent.TimeUnit

/**
 * 极简 root 执行器（KernelSU / KernelSU-Next / SukiSU / Magisk 通用），不依赖 libsu。
 *
 * 会逐个尝试多个 su 路径：KernelSU-Next 在「元模块未安装」时 `/system/bin/su` 不存在，
 * 这种情况下任何应用都发不出授权请求，管理器里自然也搜不到本应用。
 */
object RootShell {

    data class Probe(val ok: Boolean, val detail: String)

    private val CANDIDATES = listOf(
        "su",
        "/system/bin/su",
        "/system/xbin/su",
        "/debug_ramdisk/su",
        "/data/adb/ksu/bin/su"
    )

    @Volatile
    private var cached: Probe? = null

    fun isAvailable(force: Boolean = false): Boolean = probe(force).ok

    fun probe(force: Boolean = false): Probe {
        val c = cached
        if (!force && c != null) return c
        val tried = ArrayList<String>()
        var hit: Probe? = null
        for (path in CANDIDATES) {
            val ok = runCatching {
                val p = ProcessBuilder(path, "-c", "id").redirectErrorStream(true).start()
                val out = p.inputStream.bufferedReader().readText().trim()
                val done = p.waitFor(12, TimeUnit.SECONDS)
                if (!done) p.destroy()
                tried.add("$path -> ${out.lineSequence().firstOrNull() ?: "无输出"}")
                done && out.contains("uid=0")
            }.getOrElse {
                tried.add("$path -> ${it.javaClass.simpleName}: ${it.message}")
                false
            }
            if (ok) {
                hit = Probe(true, "已授权（$path）")
                break
            }
        }
        val result = hit ?: Probe(
            false,
            buildString {
                append("未拿到 root，逐个路径结果：\n")
                tried.forEach { append("· ").append(it).append("\n") }
                append("\n提示：not found = su 没被挂载（KernelSU-Next 管理器里「元模块状态：未安装」）；")
                append("permission denied = root 可用但本应用尚未授权。")
            }
        )
        cached = result
        Logs.i("root", "probe ok=${result.ok} :: ${result.detail.replace("\n", " | ")}")
        return result
    }

    fun exec(cmd: String, timeoutSec: Long = 10): String = runCatching {
        val p = ProcessBuilder("su", "-c", cmd).redirectErrorStream(true).start()
        val out = p.inputStream.bufferedReader().readText()
        val done = p.waitFor(timeoutSec, TimeUnit.SECONDS)
        if (!done) {
            p.destroy()
            ""
        } else {
            out
        }
    }.getOrElse {
        Logs.w("root", "执行失败 [$cmd]: ${it.message}")
        ""
    }

    /** 主动发起一次授权请求（会触发管理器弹窗），用于首次授权后刷新缓存。 */
    fun requestGrant(): Boolean = probe(force = true).ok

    /** 把自身加入 doze 白名单，避免后台服务被系统休眠策略干掉（需要 root）。 */
    fun whitelistBattery(pkg: String): Boolean {
        if (!isAvailable()) return false
        val out = exec("dumpsys deviceidle whitelist +$pkg")
        Logs.i("root", "doze 白名单: ${out.trim().ifEmpty { "ok" }}")
        return true
    }

    /** 撤销 doze 白名单：所有开关关掉后必须还回去，不留下任何保活痕迹。 */
    fun unwhitelistBattery(pkg: String): Boolean {
        if (!isAvailable()) return false
        val out = exec("dumpsys deviceidle whitelist -$pkg")
        Logs.i("root", "撤销 doze 白名单: ${out.trim().ifEmpty { "ok" }}")
        return true
    }
}
