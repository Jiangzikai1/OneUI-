package com.zikai.qinghe.features.keepalive

import android.content.Context
import android.os.SystemClock
import com.zikai.qinghe.core.DingTalk
import com.zikai.qinghe.core.Logs
import com.zikai.qinghe.core.Prefs
import com.zikai.qinghe.core.RootShell
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 第三方 SIP 应用保活：Linphone + Voice SIP Agent + Shizuku。
 *
 * 不修改两个 SIP 应用的配置与数据，只在进程/前台服务掉线时把它们拉回来：
 *  - Linphone（org.linphone）：前台服务 CoreKeepAliveThirdPartyAccountsService；
 *    注册状态取它自己日志里最后一条 `is moving from state [X] to [Y]`。
 *  - Voice SIP Agent（io.github.sparkcyf.voicesipagent）：官方 adb 控制广播 op=status
 *    返回 sip / takeover / shizuku 等字段；MainActivity.onCreate 会主动拉起 GatewayService。
 *  - Shizuku（moe.shizuku.privileged.api）：VSA 依赖它；`shizuku_server` 不在时用
 *    `libshizuku.so --apk=<base.apk>`（Shizuku 自己的 root 启动方式）拉回来。
 *
 * 每 60 秒由 KeepAlive.ensureAll / start 触发，30 秒节流 + 单飞保护；
 * 另在 root 看门狗脚本里每 20 秒做进程级兜底。只观测与拉起，不开关 VSA 的 takeover。
 */
object SipGuard {

    /** 主界面小绿点用的在线状态：true=在线，false=离线，null=尚未探测 */
    data class SipStatus(
        val shizuku: Boolean? = null,
        val linphone: Boolean? = null,
        val vsa: Boolean? = null,
        val summary: String = "",
        val updatedAt: Long = 0L
    )

    private const val TAG = "sip"
    private const val LP_PKG = "org.linphone"
    private const val VSA_PKG = "io.github.sparkcyf.voicesipagent"
    private const val SHZ_PKG = "moe.shizuku.privileged.api"
    private const val PROBE_PATH = "/data/local/tmp/qinghe_sip_probe.sh"
    private const val MIN_INTERVAL_MS = 30_000L
    private const val ACTION_GAP_MS = 90_000L
    private const val KEY_LP_ONLINE = "sip_online_linphone"
    private const val KEY_VSA_ONLINE = "sip_online_vsa"
    private const val KEY_SHZ_ONLINE = "sip_online_shizuku"

    private val running = AtomicBoolean(false)
    private val lastActionAt = ConcurrentHashMap<String, Long>()
    private val listeners = CopyOnWriteArrayList<(SipStatus) -> Unit>()

    @Volatile
    var status: SipStatus = SipStatus()
        private set

    @Volatile
    private var lastRunAt = 0L

    @Volatile
    private var lastSummary: String? = null

    @Volatile
    private var lpSvcMissing = 0

    @Volatile
    private var vsaNoReply = 0

    fun addListener(l: (SipStatus) -> Unit) {
        if (!listeners.contains(l)) listeners.add(l)
    }

    fun removeListener(l: (SipStatus) -> Unit) {
        listeners.remove(l)
    }

    /** 主界面回到前台时调用：立刻刷新一次（绕过节流；本轮若正在跑就等它通知） */
    fun refreshNow(ctx: Context) {
        lastRunAt = 0L
        ensureAsync(ctx)
    }

    /** 与 KeepAlive 的 60 秒自检同节拍调用；无 root 时静默跳过 */
    fun ensureAsync(ctx: Context) {
        val now = SystemClock.elapsedRealtime()
        if (now - lastRunAt < MIN_INTERVAL_MS) return
        if (!running.compareAndSet(false, true)) return
        lastRunAt = now
        val app = ctx.applicationContext
        Thread {
            try {
                tick(app)
            } catch (e: Exception) {
                Logs.w(TAG, "SIP 自检异常: ${e.message}")
            } finally {
                running.set(false)
            }
        }.start()
    }

    private fun tick(ctx: Context) {
        if (!RootShell.isAvailable()) return
        val script = runCatching {
            ctx.assets.open("sip_probe.sh").bufferedReader().use { it.readText() }
        }.getOrElse {
            Logs.w(TAG, "读取 SIP 探针脚本失败: ${it.message}")
            return
        }
        val out = RootShell.exec(
            "cat > $PROBE_PATH <<'QZPROBE'\n$script\nQZPROBE\nsh $PROBE_PATH",
            timeoutSec = 25
        )
        if (out.isBlank()) {
            Logs.w(TAG, "SIP 探针无输出（root 不可用或执行超时）")
            return
        }
        val m = HashMap<String, String>()
        out.lineSequence().forEach { line ->
            val t = line.trim()
            if (!t.startsWith("QZ_")) return@forEach
            val i = t.indexOf('=')
            if (i > 0) m[t.substring(0, i)] = t.substring(i + 1)
        }
        if (m.isEmpty()) {
            Logs.w(TAG, "SIP 探针输出异常: ${out.trim().take(100)}")
            return
        }

        val shzInst = m["QZ_SHZ_INST"] == "1"
        val shzRun = m["QZ_SHZ_RUN"] == "1"
        val lpInst = m["QZ_LP_INST"] == "1"
        val lpPid = firstPid(m["QZ_LP_PID"])
        val lpSvc = (m["QZ_LP_SVC"]?.toIntOrNull() ?: 0) > 0
        val lpStateRaw = m["QZ_LP_STATE"].orEmpty()
        val lpState = parseState(lpStateRaw)
        if (lpPid != 0 && lpState == null) {
            Logs.w(TAG, "Linphone 状态行未解析: ${lpStateRaw.take(160).ifEmpty { "（无输出）" }}")
        }
        val vsaInst = m["QZ_VSA_INST"] == "1"
        val vsaPid = firstPid(m["QZ_VSA_PID"])
        val vsaSvc = (m["QZ_VSA_SVC"]?.toIntOrNull() ?: 0) > 0
        val vsaRaw = m["QZ_VSA_STATUS"].orEmpty()
            .removePrefix("data=\"").removeSuffix("\"")
        val vsaTakeover = field(vsaRaw, "takeover")
        val vsaSip = field(vsaRaw, "sip")
        val vsaShz = field(vsaRaw, "shizuku")

        val summary = buildString {
            append("Shizuku=").append(
                if (!shzInst) "未安装" else if (shzRun) "在线" else "未运行"
            )
            if (lpInst) {
                append(" | Linphone=")
                append(
                    when {
                        lpPid == 0 -> "进程不在"
                        else -> prettyState(lpState) ?: "状态未知"
                    }
                )
                if (lpPid != 0 && !lpSvc) append(" 服务缺失")
            }
            if (vsaInst) {
                append(" | VSA=")
                when {
                    vsaPid == 0 -> append("进程不在")
                    vsaRaw.isBlank() -> append("控制器无响应")
                    else -> append("sip:").append(vsaSip ?: "-")
                        .append(" takeover:").append(vsaTakeover ?: "-")
                        .append(" shizuku:").append(vsaShz ?: "-")
                }
            }
        }
        if (summary != lastSummary) {
            lastSummary = summary
            Logs.i(TAG, "状态 $summary")
        }

        val lpOnline = lpInst && lpPid != 0 && lpSvc &&
            (lpState == "LinphoneRegistrationOk" || lpState == "LinphoneRegistrationRefreshing")
        val vsaOnline = vsaInst && vsaPid != 0 && vsaSvc && vsaTakeover == "on" &&
            (vsaSip == "ready" || vsaSip == "up")
        val shzOnline = shzInst && shzRun
        val lpDetail = when {
            lpPid == 0 -> "进程不在"
            !lpSvc -> "前台服务缺失"
            lpState == null -> "状态未知"
            else -> prettyState(lpState) ?: lpState
        }
        val vsaDetail = when {
            vsaPid == 0 -> "进程不在"
            vsaRaw.isBlank() -> "控制器无响应"
            else -> {
                val sipPart = vsaRaw.substringAfter(" sip=", "").substringBefore(" stack=", "")
                    .ifBlank { vsaSip ?: "-" }
                "sip=$sipPart takeover=${vsaTakeover ?: "-"} shizuku=${vsaShz ?: "-"}"
            }
        }

        // 小绿点状态 + 状态变化时推送钉钉（离线才推，恢复不推；同一状态不重复刷屏）
        val st = SipStatus(
            shizuku = if (shzInst) shzOnline else false,
            linphone = if (lpInst) lpOnline else false,
            vsa = if (vsaInst) vsaOnline else false,
            summary = summary,
            updatedAt = System.currentTimeMillis()
        )
        status = st
        listeners.forEach { runCatching { it(st) } }
        updateAlerts(
            ctx,
            StatusLine(lpInst, lpOnline, lpDetail),
            StatusLine(vsaInst, vsaOnline, vsaDetail),
            StatusLine(shzInst, shzOnline, "shizuku_server 未运行")
        )
        DingTalk.retryPendingAsync(ctx)

        // 1) Shizuku 服务被杀了 → 用它自己的 root 启动方式拉回来（VSA 依赖它）
        if (shzInst && !shzRun && allowAction("shizuku")) {
            val r = RootShell.exec(
                "LIB=\$(ls /data/app/*/$SHZ_PKG-*/lib/arm64/libshizuku.so 2>/dev/null | head -n 1); " +
                    "APK=\$(pm path $SHZ_PKG 2>/dev/null | head -n 1 | cut -d: -f2); " +
                    "if [ -n \"\$LIB\" ] && [ -n \"\$APK\" ]; then " +
                    "\"\$LIB\" --apk=\"\$APK\" >/dev/null 2>&1 & sleep 2; fi; " +
                    "pidof shizuku_server 2>/dev/null",
                timeoutSec = 15
            )
            Logs.w(TAG, "Shizuku 服务不在，尝试拉起: ${r.trim().ifEmpty { "无输出" }}")
        }

        // 2) Linphone
        if (lpInst) {
            if (lpPid == 0) {
                lpSvcMissing = 0
                if (allowAction("linphone")) {
                    launchApp(LP_PKG)
                    Logs.w(TAG, "Linphone 进程不在，已尝试拉起")
                }
            } else if (!lpSvc) {
                lpSvcMissing++
                if (lpSvcMissing >= 2) {
                    lpSvcMissing = 0
                    if (allowAction("linphone")) {
                        launchApp(LP_PKG)
                        Logs.w(TAG, "Linphone 前台服务缺失，已拉起应用到前台")
                    }
                }
            } else {
                lpSvcMissing = 0
            }
        }

        // 3) Voice SIP Agent（只保活/重绑，不改 takeover 等任何设置）
        if (vsaInst) {
            if (vsaPid == 0) {
                vsaNoReply = 0
                if (allowAction("vsa")) {
                    launchApp(VSA_PKG)
                    Logs.w(TAG, "Voice SIP Agent 进程不在，已尝试拉起")
                }
            } else if (vsaRaw.isBlank()) {
                vsaNoReply++
                if (vsaNoReply >= 2 && allowAction("vsa")) {
                    vsaNoReply = 0
                    launchApp(VSA_PKG)
                    Logs.w(TAG, "Voice SIP Agent 控制器无响应，已拉起应用到前台")
                }
            } else {
                vsaNoReply = 0
                // 网关开着但没连上 Shizuku / 前台服务缺失：拉到前台一次让它重新绑定
                val needBind = vsaTakeover == "on" && (vsaShz != "CONNECTED" || !vsaSvc)
                if (needBind && shzRun && allowAction("vsa")) {
                    launchApp(VSA_PKG)
                    Logs.w(TAG, "Voice SIP Agent 未绑定 Shizuku 或前台服务缺失，已拉起应用到前台")
                }
            }
        }
    }

    private data class StatusLine(val installed: Boolean, val online: Boolean, val detail: String)

    /**
     * 钉钉告警：只在该服务从「上次在线/未知」变成「离线」时推一次；已离线不重复推，恢复后再次掉线才会再推。
     * 上次状态持久化在 Prefs 里，进程重启也不会重复推送。
     */
    private fun updateAlerts(ctx: Context, lp: StatusLine, vsa: StatusLine, shz: StatusLine) {
        val prefs = Prefs.of(ctx)
        val prevLp = prefs.getBoolean(KEY_LP_ONLINE, true)
        val prevVsa = prefs.getBoolean(KEY_VSA_ONLINE, true)
        val prevShz = prefs.getBoolean(KEY_SHZ_ONLINE, true)
        val lpNow = !lp.installed || lp.online
        val vsaNow = !vsa.installed || vsa.online
        val shzNow = !shz.installed || shz.online
        val editor = prefs.edit()
        var dirty = false
        if (lpNow != prevLp) { editor.putBoolean(KEY_LP_ONLINE, lpNow); dirty = true }
        if (vsaNow != prevVsa) { editor.putBoolean(KEY_VSA_ONLINE, vsaNow); dirty = true }
        if (shzNow != prevShz) { editor.putBoolean(KEY_SHZ_ONLINE, shzNow); dirty = true }
        if (dirty) editor.apply()
        val failed = (prevLp && !lpNow) || (prevVsa && !vsaNow) || (prevShz && !shzNow)
        if (!failed) return
        val lines = listOf(
            "SIP 链路异常（${DingTalk.nowText()}）",
            "Linphone：" + when {
                !lp.installed -> "未安装"
                lp.online -> "在线"
                else -> "离线（${lp.detail}）"
            },
            "Voice SIP Agent：" + when {
                !vsa.installed -> "未安装"
                vsa.online -> "在线"
                else -> "离线（${vsa.detail}）"
            },
            "Shizuku：" + when {
                !shz.installed -> "未安装"
                shz.online -> "在线"
                else -> "离线（${shz.detail}）"
            }
        )
        DingTalk.notifyAsync(ctx, DingTalk.message(lines))
    }

    private fun allowAction(key: String): Boolean {
        val now = SystemClock.elapsedRealtime()
        val last = lastActionAt[key] ?: 0L
        if (now - last < ACTION_GAP_MS) return false
        lastActionAt[key] = now
        return true
    }

    /** 用 monkey 走 LAUNCHER 入口（与 VSA README 给的 adb 恢复方式一致，也适用于 force-stop 后） */
    private fun launchApp(pkg: String) {
        val out = RootShell.exec(
            "monkey -p $pkg -c android.intent.category.LAUNCHER 1",
            timeoutSec = 15
        )
        if (!out.contains("Events injected")) {
            val tail = out.trim().lineSequence().lastOrNull()?.take(80) ?: "无输出"
            Logs.w(TAG, "monkey 拉起 $pkg 失败: $tail")
        }
    }

    private fun prettyState(s: String?): String? = when (s) {
        null -> null
        "LinphoneRegistrationOk" -> "已注册"
        "LinphoneRegistrationProgress", "LinphoneRegistrationRefreshing" -> "注册中"
        "LinphoneRegistrationFailed" -> "注册失败"
        "LinphoneRegistrationNone" -> "未注册"
        "LinphoneRegistrationCleared" -> "已注销"
        else -> s.removePrefix("LinphoneRegistration")
    }

    /** 从 Linphone 日志行 `... is moving from state [X] to [Y] ...` 取最后的目标状态 Y */
    private fun parseState(line: String): String? {
        val i = line.lastIndexOf("to [")
        if (i < 0) return null
        val j = line.indexOf(']', i + 4)
        if (j <= i + 4) return null
        return line.substring(i + 4, j)
    }

    private fun firstPid(v: String?): Int =
        v?.trim()?.split(Regex("\\s+"))?.firstOrNull()?.toIntOrNull() ?: 0

    private fun field(raw: String, key: String): String? =
        Regex("(?:^|\\s)$key=([A-Za-z0-9_]+)").find(raw)?.groupValues?.get(1)
}
