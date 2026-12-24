package com.zikai.qinghe.core

import android.os.SystemClock
import java.util.concurrent.TimeUnit

/**
 * 极简 root 执行器（KernelSU / KernelSU-Next / SukiSU / Magisk 通用），不依赖 libsu。
 *
 * 会逐个尝试多个 su 路径：KernelSU-Next 在「元模块未安装」时 `/system/bin/su` 不存在，
 * 这种情况下任何应用都发不出授权请求，管理器里自然也搜不到本应用。
 *
 * 探测结果带 TTL：失败只缓存 2 秒，避免重启后 su 晚挂载 / 授权晚到导致「一直未激活」、
 * 必须手动点 Root 诊断才会刷新；成功缓存后 exec 固定使用探测到的 su 绝对路径。
 */
object RootShell {

    data class Probe(val ok: Boolean, val detail: String)

    private val CANDIDATES = listOf(
        "su",
        "/system/bin/su",
        "/product/bin/su",
        "/system/xbin/su",
        "/debug_ramdisk/su",
        "/data/adb/ksu/bin/su"
    )

    /** 失败缓存最长 60 秒（连续失败退避），成功缓存 120 秒（见 probe） */
    private const val OK_TTL_MS = 120_000L

    @Volatile
    private var cached: Probe? = null

    @Volatile
    private var cachedAt = 0L

    @Volatile
    private var suPath: String = "su"

    /** 已确认可用的 su 路径；确认后失败重试只 spawn 这一个，避免刷一堆失败的 su 进程 */
    @Volatile
    private var knownPath: String? = null

    /** 连续探测失败次数，用于指数退避（失败缓存 TTL） */
    @Volatile
    private var failStreak: Int = 0

    fun isAvailable(force: Boolean = false): Boolean = probe(force).ok

    @Synchronized
    fun probe(force: Boolean = false): Probe {
        val now = SystemClock.elapsedRealtime()
        val c = cached
        if (!force && c != null) {
            val ttl = if (c.ok) OK_TTL_MS else {
                // 连续失败指数退避：2s → 4s → 8s → 16s → 32s → 60s 封顶
                val shift = (failStreak - 1).coerceIn(0, 5)
                minOf(60_000L, 2_000L shl shift)
            }
            if (now - cachedAt < ttl) return c
        }
        val tried = ArrayList<String>()
        var hit: Probe? = null
        var hitPath: String? = null
        val kp = knownPath
        // 已确认过路径就只试它；连续失败 3 次以上再全量扫描（防 su 路径变更）
        val paths = when {
            kp == null -> CANDIDATES
            failStreak < 3 -> listOf(kp)
            else -> listOf(kp) + CANDIDATES.filter { it != kp }
        }
        for (path in paths) {
            val ok = runCatching {
                val p = ProcessBuilder(path, "-c", "id").redirectErrorStream(true).start()
                // 先 waitFor 再读输出：未授权时管理器弹窗阻塞也不会把探测线程永久卡死
                val done = p.waitFor(8, TimeUnit.SECONDS)
                if (!done) {
                    p.destroy()
                    tried.add("$path -> timeout")
                    return@runCatching false
                }
                val out = p.inputStream.bufferedReader().use { it.readText() }.trim()
                tried.add("$path -> ${out.lineSequence().firstOrNull() ?: "无输出"}")
                out.contains("uid=0")
            }.getOrElse {
                tried.add("$path -> ${it.javaClass.simpleName}: ${it.message}")
                false
            }
            if (ok) {
                hit = Probe(true, "已授权（$path）")
                hitPath = path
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
        if (result.ok && hitPath != null) {
            suPath = hitPath
            knownPath = hitPath
            failStreak = 0
        } else {
            failStreak++
        }
        cached = result
        cachedAt = now
        Logs.i("root", "probe ok=${result.ok} :: ${result.detail.replace("\n", " | ")}")
        return result
    }

    fun exec(cmd: String, timeoutSec: Long = 10): String = runCatching {
        val p = ProcessBuilder(suPath, "-c", cmd).redirectErrorStream(true).start()
        val buf = StringBuilder()
        val reader = Thread {
            runCatching {
                p.inputStream.bufferedReader().use { r ->
                    val b = CharArray(4096)
                    while (true) {
                        val n = r.read(b)
                        if (n < 0) break
                        synchronized(buf) { buf.append(b, 0, n) }
                    }
                }
            }
        }.apply { isDaemon = true; start() }
        val done = p.waitFor(timeoutSec, TimeUnit.SECONDS)
        if (!done) {
            p.destroy()
            Logs.w("root", "执行超时 [${cmd.take(60)}]")
            return ""
        }
        reader.join(300)
        synchronized(buf) { buf.toString() }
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
