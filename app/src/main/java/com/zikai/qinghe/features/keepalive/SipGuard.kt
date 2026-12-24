package com.zikai.qinghe.features.keepalive

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.SystemClock
import com.zikai.qinghe.core.DingTalk
import com.zikai.qinghe.core.FeatureManager
import com.zikai.qinghe.core.Logs
import com.zikai.qinghe.core.NetWatch
import com.zikai.qinghe.core.Prefs
import com.zikai.qinghe.core.RootShell
import com.zikai.qinghe.features.bypass.BypassChargeService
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

    const val FEATURE_ID = "sip_keepalive"
    private const val TAG = "sip"
    private const val LP_PKG = "org.linphone"
    private const val VSA_PKG = "io.github.sparkcyf.voicesipagent"
    private const val SHZ_PKG = "moe.shizuku.privileged.api"
    private const val PROBE_PATH = "/data/local/tmp/qinghe_sip_probe.sh"
    /** 保活开关标记文件：存在=开。root 看门狗与探针脚本靠它决定是否做白名单放行 / 进程拉起 */
    private const val MARKER_PATH = "/data/local/tmp/qinghe_sip_keepalive.on"
    private const val MIN_INTERVAL_MS = 30_000L
    private const val ACTION_GAP_MS = 90_000L
    private const val KEY_LP_ONLINE = "sip_online_linphone"
    private const val KEY_VSA_ONLINE = "sip_online_vsa"
    private const val KEY_SHZ_ONLINE = "sip_online_shizuku"
    private const val KEY_LAST_HOURLY = "sip_last_hourly_push"
    private const val KEY_FOLLOWUP_LEFT = "sip_followup_left"
    private const val KEY_FOLLOWUP_NEXT = "sip_followup_next"
    /** 断网恢复补推：断网信息推送后，每 3 分钟再推一次当前状态，共再推 2 次 */
    private const val FOLLOWUP_TIMES = 2
    private const val FOLLOWUP_GAP_MS = 3 * 60_000L
    /** 补推迟到超过 15 分钟（应用被杀/关机等）就放弃，避免补推过期状态 */
    private const val FOLLOWUP_MAX_LATE_MS = 15 * 60_000L
    /** 进程启动后的冷静期：等 SIP 应用启动/重新注册完成再做离线告警与整点推送，避免重启瞬间误报断联 */
    private const val STARTUP_GRACE_MS = 90_000L
    private val INCOMING_TYPES = setOf(1, 3, 5, 6)

    /** 当前进程启动时刻（elapsedRealtime），用于启动冷静期判断 */
    private val processStartAt = SystemClock.elapsedRealtime()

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

    /** SIP 保活开关是否开启（主界面「SIP 应用保活」卡片，默认开） */
    fun isKeepAliveEnabled(ctx: Context): Boolean =
        FeatureManager.byId(FEATURE_ID)?.let { FeatureManager.isEnabled(it) } ?: true

    /** 开关切换时调用：写入/删除给 root 看门狗与探针看的标记文件；开启时立刻刷新一次 */
    fun setKeepAlive(ctx: Context, on: Boolean) {
        val app = ctx.applicationContext
        Thread {
            runCatching {
                if (RootShell.isAvailable()) {
                    RootShell.exec(if (on) "touch $MARKER_PATH" else "rm -f $MARKER_PATH")
                }
            }.onFailure { Logs.w(TAG, "写 SIP 保活标记失败: ${it.message}") }
            Logs.i(TAG, if (on) "SIP 保活开关：开启" else "SIP 保活开关：关闭")
            if (on) refreshNow(app)
        }.start()
    }

    /**
     * 钉钉推送内容（三行）：
     *   当前电量：64%
     *   状态：旁路 / 充电中 / 未充电
     *   SIP：正常  或  linphone已断联、voice sip agent已断联、shizuku已断联
     * 消息里始终含关键词 SIP，可直接用于钉钉机器人「自定义关键词」校验。
     */
    fun buildStatusMessage(
        ctx: Context,
        lpOnline: Boolean,
        vsaOnline: Boolean,
        shzOnline: Boolean
    ): String {
        val app = ctx.applicationContext
        val sticky = runCatching {
            app.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val bm = app.getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val level = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
            ?.takeIf { it in 0..100 }
            ?: run {
                val lv = sticky?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
                val sc = sticky?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
                if (lv >= 0 && sc > 0) lv * 100 / sc else 0
            }
        val charging = sticky?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ==
            BatteryManager.BATTERY_STATUS_CHARGING || (bm?.isCharging == true)
        val bs = BypassChargeService.state
        val bypassing = BypassChargeService.running && (bs.contains("直供") || bs.contains("旁路"))
        val chargeState = when {
            bypassing -> "旁路"
            charging -> "充电中"
            else -> "未充电"
        }
        val bad = ArrayList<String>(3)
        if (!lpOnline) bad.add("linphone已断联")
        if (!vsaOnline) bad.add("voice sip agent已断联")
        if (!shzOnline) bad.add("shizuku已断联")
        val sip = if (bad.isEmpty()) "正常" else bad.joinToString("、")
        return "当前电量：$level%\n状态：$chargeState\nSIP：$sip"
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
        NetWatch.checkNow(ctx)
        if (!RootShell.isAvailable()) return
        val enabled = isKeepAliveEnabled(ctx)
        val script = runCatching {
            ctx.assets.open("sip_probe.sh").bufferedReader().use { it.readText() }
        }.getOrElse {
            Logs.w(TAG, "读取 SIP 探针脚本失败: ${it.message}")
            return
        }
        val out = RootShell.exec(
            (if (enabled) "touch $MARKER_PATH" else "rm -f $MARKER_PATH") + "\n" +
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
        if (!enabled) {
            // 保活开关关闭：只更新主界面小绿点，不拉起/重绑、不放行白名单、不推钉钉；
            // 同时清掉未推送的断网/复查队列与挂起消息，避免重新打开时补推过期内容
            clearQueuedState(ctx)
            return
        }
        updateAlerts(
            ctx,
            StatusLine(lpInst, lpOnline, lpDetail),
            StatusLine(vsaInst, vsaOnline, vsaDetail),
            StatusLine(shzInst, shzOnline, "shizuku_server 未运行")
        )
        maybeHourlyPush(ctx, !lpInst || lpOnline, !vsaInst || vsaOnline, !shzInst || shzOnline)
        flushOutage(ctx, !lpInst || lpOnline, !vsaInst || vsaOnline, !shzInst || shzOnline)
        maybeFollowupPush(ctx, !lpInst || lpOnline, !vsaInst || vsaOnline, !shzInst || shzOnline)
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
        // 进程刚启动（开机/被杀重启/更新后）先等 SIP 应用启动并注册，避免把启动过程误报成断联
        if (SystemClock.elapsedRealtime() - processStartAt < STARTUP_GRACE_MS) return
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
        DingTalk.notifyAsync(ctx, buildStatusMessage(ctx, lpNow, vsaNow, shzNow))
    }

    /** 每小时整点后第一次自检时推送一次当前状态（正常也推；未配置钉钉则只记时间桶） */
    private fun maybeHourlyPush(ctx: Context, lpOk: Boolean, vsaOk: Boolean, shzOk: Boolean) {
        // 启动冷静期内不推（也不占用当前小时桶），等状态稳定后由下一次自检补推
        if (SystemClock.elapsedRealtime() - processStartAt < STARTUP_GRACE_MS) return
        val bucket = java.text.SimpleDateFormat("yyyyMMddHH", java.util.Locale.US)
            .format(java.util.Date())
        val prefs = Prefs.of(ctx)
        val last = prefs.getString(KEY_LAST_HOURLY, null)
        if (last == bucket) return
        prefs.edit().putString(KEY_LAST_HOURLY, bucket).apply()
        // 首次运行没有历史记录时只初始化时间桶，避免一装好就立刻推一条
        if (last == null || !DingTalk.isConfigured(ctx)) return
        DingTalk.notifyAsync(ctx, buildStatusMessage(ctx, lpOk, vsaOk, shzOk))
    }

    /**
     * 断网恢复后的第一次自检：推一条「断网时段 + 断网期间来电号码 + 当前状态」。
     * 来电号码从系统通话记录（call_log/calls）里查，root 执行 content query，不需要申请 READ_CALL_LOG 权限。
     */
    private fun flushOutage(ctx: Context, lpOk: Boolean, vsaOk: Boolean, shzOk: Boolean) {
        val span = NetWatch.pendingOutage(ctx) ?: return
        NetWatch.clearPendingOutage(ctx)
        if (!DingTalk.isConfigured(ctx)) return
        val (start, end) = span
        val calls = queryIncomingNumbers(start, end)
        val dur = formatDuration(end - start)
        val callText = if (calls.isEmpty()) "无" else calls.joinToString("、")
        val outage = "断网时段：${NetWatch.fmt(start)} ~ ${NetWatch.fmt(end)}（$dur）\n" +
            "断网期间来电：$callText"
        val status = buildStatusMessage(ctx, lpOk, vsaOk, shzOk)
        DingTalk.notifyAsync(ctx, "$outage\n$status")
        // 刚恢复网络时 SIP 可能还没刷新/重新注册：3 分钟后再补推两次当前状态
        Prefs.of(ctx).edit()
            .putInt(KEY_FOLLOWUP_LEFT, FOLLOWUP_TIMES)
            .putLong(KEY_FOLLOWUP_NEXT, System.currentTimeMillis() + FOLLOWUP_GAP_MS)
            .apply()
    }

    /**
     * 断网恢复后的状态复查：在断网信息推送之后，每 3 分钟再推一次当前状态，共 2 次
     * （时间点存 Prefs，进程被杀/重启后仍会继续）。
     */
    private fun maybeFollowupPush(ctx: Context, lpOk: Boolean, vsaOk: Boolean, shzOk: Boolean) {
        val prefs = Prefs.of(ctx)
        val left = prefs.getInt(KEY_FOLLOWUP_LEFT, 0)
        if (left <= 0) return
        val next = prefs.getLong(KEY_FOLLOWUP_NEXT, 0L)
        val now = System.currentTimeMillis()
        if (now < next) return
        if (now - next > FOLLOWUP_MAX_LATE_MS) {
            prefs.edit().remove(KEY_FOLLOWUP_LEFT).remove(KEY_FOLLOWUP_NEXT).apply()
            Logs.i(TAG, "断网恢复补推已过期（迟到 ${((now - next) / 1000)} 秒），放弃")
            return
        }
        DingTalk.notifyAsync(ctx, buildStatusMessage(ctx, lpOk, vsaOk, shzOk))
        val remain = left - 1
        if (remain <= 0) {
            prefs.edit().remove(KEY_FOLLOWUP_LEFT).remove(KEY_FOLLOWUP_NEXT).apply()
        } else {
            prefs.edit()
                .putInt(KEY_FOLLOWUP_LEFT, remain)
                .putLong(KEY_FOLLOWUP_NEXT, now + FOLLOWUP_GAP_MS)
                .apply()
        }
        Logs.i(TAG, "断网恢复补推状态（剩余 $remain 次）")
    }

    /** 保活关闭时清掉未推送的断网/复查队列与钉钉挂起消息，避免重新打开时补推过期内容 */
    private fun clearQueuedState(ctx: Context) {
        val prefs = Prefs.of(ctx)
        var cleared = false
        if (prefs.contains(KEY_FOLLOWUP_LEFT) || prefs.contains(KEY_FOLLOWUP_NEXT)) {
            prefs.edit().remove(KEY_FOLLOWUP_LEFT).remove(KEY_FOLLOWUP_NEXT).apply()
            cleared = true
        }
        if (NetWatch.pendingOutage(ctx) != null) {
            NetWatch.clearPendingOutage(ctx)
            cleared = true
        }
        if (NetWatch.dropOngoing(ctx)) cleared = true
        if (DingTalk.hasPending(ctx)) {
            DingTalk.clearPending(ctx)
            cleared = true
        }
        if (cleared) Logs.i(TAG, "保活已关闭：清掉未推送的断网/复查/挂起消息")
    }

    private fun queryIncomingNumbers(start: Long, end: Long): List<String> {
        val out = RootShell.exec(
            "content query --uri content://call_log/calls --projection number:type:date " +
                "--where \"date >= $start AND date <= $end\" --sort \"date ASC\"",
            timeoutSec = 15
        )
        val seen = LinkedHashSet<String>()
        Regex("number=([^,]+),\\s*type=(\\d+)").findAll(out).forEach { m ->
            val num = m.groupValues[1].trim()
            val type = m.groupValues[2].toIntOrNull() ?: 0
            // 1 来电 / 3 未接 / 5 拒接 / 6 拦截 都算「来了电话」
            if (type in INCOMING_TYPES && num.isNotEmpty() && num != "null") seen.add(num)
        }
        return seen.toList().take(20)
    }

    private fun formatDuration(ms: Long): String {
        val s = (ms / 1000).coerceAtLeast(0)
        val h = s / 3600
        val m = (s % 3600) / 60
        val sec = s % 60
        return when {
            h > 0 -> "${h}小时${m}分"
            m > 0 -> "${m}分${sec}秒"
            else -> "${sec}秒"
        }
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
