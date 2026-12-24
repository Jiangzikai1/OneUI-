package com.zikai.qinghe.features.wifi

import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import android.net.NetworkRequest
import android.os.Build
import android.os.IBinder
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.zikai.qinghe.R
import com.zikai.qinghe.core.FeatureManager
import com.zikai.qinghe.core.Logs
import com.zikai.qinghe.core.Prefs
import com.zikai.qinghe.core.RootShell
import com.zikai.qinghe.core.UiFeedback
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex

/**
 * 后台常驻监听：WiFi 连上 / 验证状态变化 / 心跳，都会尝试静默登录。
 * 使用 specialUse 前台服务类型，兼容 Android 15+ 的后台限制。
 */
class WifiAutoLoginService : Service() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val gate = Mutex()
    private lateinit var cm: ConnectivityManager
    private lateinit var client: PortalClient
    private var callback: ConnectivityManager.NetworkCallback? = null
    private var heartbeat: Job? = null
    private var netKeeper: Job? = null

    /** 正在执行「关→开 WiFi」重新验证，巡检此时不要抢着再开 */
    @Volatile
    private var bouncing = false

    /** 为刷新系统验证而重连后，短时间内再登录不按"被顶号"退避 */
    @Volatile
    private var suppressKickUntil = 0L

    private var lastBounceAt = 0L

    /** 上次尝试"主动连网"的时间，避免反复调 shell */
    private var lastConnectTryAt = 0L

    /** 上次把系统已保存 WiFi 备份进账号库的时间 */
    private var lastSysSyncAt = 0L

    /** 上次「已连上同名网络但未通过验证 → 用保存的 WiFi 密码重连」的时间 */
    private var lastPskRetryAt = 0L

    /** 上次周期检测「范围内有没有已保存 WiFi」的时间 */
    private var lastScanCheckAt = 0L

    /** 正在尝试切换到的 SSID 与开始时间：超时仍未连上就记一次失败并冷却该网络 */
    private var pendingSsid: String? = null
    private var pendingAt = 0L

    /** 每个 SSID 的自动连接失败次数 / 冷却截止时间（elapsedRealtime） */
    private val failCounts = HashMap<String, Int>()
    private val failUntil = HashMap<String, Long>()

    @Volatile
    private var wifiNetwork: Network? = null
    private var attempts = 0
    private var lastAttemptAt = 0L
    private var lastReachableAt = 0L

    /** 上一次登录成功的时间（用于识别“刚登录就被顶掉”） */
    private var lastOkAt = 0L

    /** 连续被顶掉的次数，用来算退避时长 */
    private var kickCount = 0

    /** 让位退避截止时间（elapsedRealtime） */
    private var backoffUntil = 0L

    /**
     * 当前这个 WiFi 是否已被确认「根本不需要门户」。
     * 确认过的网络只在很长周期做兜底探测，平时连快检都不做，几乎零请求。
     */
    @Volatile
    private var currentSsidNoPortal = false

    /** 亮屏时补一次完整探测：用户要用网了，这时候被顶掉的情况必须尽快发现 */
    private val screenOnReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != Intent.ACTION_SCREEN_ON) return
            scope.launch {
                attempt("亮屏检查", full = true)
                tryAutoConnect(NetUtil.ssid(this@WifiAutoLoginService), reason = "亮屏")
            }
        }
    }

    override fun onCreate() {
        super.onCreate()
        cm = getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager
        client = PortalClient(this)
        NotificationHelper.ensureChannel(this)
        startForeground(
            NotificationHelper.NOTIFICATION_ID,
            NotificationHelper.build(this, "WiFi 自动登录", "运行中", R.drawable.ic_stat_wifi)
        )
        registerCallbacks()
        runCatching {
            ContextCompat.registerReceiver(
                this,
                screenOnReceiver,
                IntentFilter(Intent.ACTION_SCREEN_ON),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        }.onFailure { Logs.w("wifi", "注册亮屏广播失败: ${it.message}") }
        startHeartbeat()
        startNetKeeper()
        scope.launch {
            // 开关打开即强制打开 WiFi 并把已保存网络登记为系统建议网络
            runCatching {
                WifiConnector.ensureWifiOn(this@WifiAutoLoginService)
                WifiSuggester.sync(this@WifiAutoLoginService)
            }.onFailure { Logs.w("wifi", "初始化自动连网失败: ${it.message}") }
            // 系统里连接过的 WiFi（含密码）永久备份到应用账号库
            syncSystemAccounts(force = true)
        }
        running = true
        setEvent("服务已启动，等待网络事件")
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 开关没开就立刻退出：任何路径（开机、被外部拉起、系统重试）拉起本服务时，
        // 都必须先确认功能确实处于开启状态，否则不允许留在后台。
        val enabled = runCatching {
            FeatureManager.byId("wifi_autologin")?.let { FeatureManager.isEnabled(it) } ?: false
        }.getOrDefault(false)
        if (!enabled) {
            Logs.i("wifi", "开关未开启，服务自行退出")
            stopSelf()
            return START_NOT_STICKY
        }
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        running = false
        runCatching { callback?.let { cm.unregisterNetworkCallback(it) } }
        runCatching { unregisterReceiver(screenOnReceiver) }
        heartbeat?.cancel()
        netKeeper?.cancel()
        scope.cancel()
        lastEvent = "服务已停止"
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    private fun registerCallbacks() {
        val request = NetworkRequest.Builder()
            .addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
            .build()
        val cb = object : ConnectivityManager.NetworkCallback() {
            override fun onAvailable(network: Network) {
                wifiNetwork = network
                syncSystemAccounts()
                trigger("WiFi 已连接")
            }

            override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) {
                wifiNetwork = network
                val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                val captive = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
                if (!validated || captive) {
                    trigger("验证状态变化 validated=$validated captive=$captive")
                }
            }

            override fun onLost(network: Network) {
                if (network == wifiNetwork) {
                    wifiNetwork = null
                    attempts = 0
                    // 主动断开/换网不算被顶，清掉这个标记，避免重连后误判为账号冲突
                    lastOkAt = 0
                    backoffUntil = 0
                    setEvent("WiFi 已断开")
                    scope.launch { tryAutoConnect(null, reason = "断开后重连") }
                }
            }
        }
        callback = cb
        runCatching { cm.registerNetworkCallback(request, cb) }
            .onFailure { Logs.e("wifi", "注册网络回调失败: ${it.message}") }
    }

    private fun startHeartbeat() {
        heartbeat = scope.launch {
            var idleTicks = 0
            while (isActive) {
                delay(HEARTBEAT_MS)
                val net = wifiNetwork ?: NetUtil.wifiNetwork(cm)
                if (net == null) {
                    // 完全没有 WiFi：看看配置里有没有该主动去连的网络
                    tryAutoConnect(NetUtil.ssid(this@WifiAutoLoginService), reason = "心跳发现未联网")
                    continue
                }
                wifiNetwork = net

                if (needsFullProbe(net)) {
                    // 系统已经说这个网有问题（未验证 / 被判定为门户），直接做完整探测
                    idleTicks = 0
                    attempt("心跳探测（系统标记异常）", full = true)
                } else if (idleTicks + 1 >= probeLimit()) {
                    // 一直正常：按当前网络类型决定兜底周期
                    idleTicks = 0
                    attempt("周期兜底探测", full = true)
                } else {
                    // 其余心跳只读系统状态（零请求），不打扰网络
                    idleTicks++
                    attempt("心跳快检", full = false)
                }
            }
        }
    }

    /** 只读 NetworkCapabilities，判断是否值得发 HTTP 探测（不发请求，成本为 0） */
    private fun needsFullProbe(net: Network): Boolean {
        val caps = runCatching { cm.getNetworkCapabilities(net) }.getOrNull() ?: return true
        val validated = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
        val captive = caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL)
        return !validated || captive
    }

    /** 已经确认无门户的网络，兜底周期拉长到 1 小时；其余保持 16 分钟 */
    private fun probeLimit(): Int = if (currentSsidNoPortal) OPEN_PROBE_TICKS else FULL_PROBE_TICKS

    private fun noPortalKey(ssid: String): String = "noportal_" + ssid.hashCode()

    private fun isKnownNoPortal(ssid: String?): Boolean =
        ssid != null && Prefs.of(this).getBoolean(noPortalKey(ssid), false)

    private fun setNoPortal(ssid: String, value: Boolean) {
        Prefs.of(this).edit().putBoolean(noPortalKey(ssid), value).apply()
    }

    private fun trigger(reason: String) {
        scope.launch { attempt(reason, full = true) }
    }

    /**
     * @param full true = 做完整 HTTP 探测（网关 302 / generate_204 全走一遍）
     *             false = 快速路径，系统说“已验证且非门户”就直接算在线，不发任何请求
     */
    private suspend fun attempt(reason: String, full: Boolean = true) {
        if (!gate.tryLock()) return
        try {
            val net = wifiNetwork ?: NetUtil.wifiNetwork(cm) ?: return
            val now = SystemClock.elapsedRealtime()
            // 让位退避中：宁可暂时没网，也不要和另一台设备来回互踢
            if (now < backoffUntil) return
            if (now - lastAttemptAt < MIN_INTERVAL_MS) return
            if (attempts >= MAX_ATTEMPTS) {
                if (now - lastAttemptAt < COOLDOWN_MS) return
                attempts = 0
            }
            lastAttemptAt = now

            val ssid = NetUtil.ssid(this)
            val account = WifiAccounts.match(this, ssid)
            if (account == null) {
                // 仅 WiFi 密码（无门户登录）或导入的网络：已保存过就不再提示“未配置账号”
                val saved = WifiAccounts.findBySsid(this, ssid)
                if (saved != null) {
                    setEvent("已连接 ${ssid ?: ""}".trim(), notify = false)
                    noteConnectOk(ssid)
                    // 同名 SSID 可能同时有「开放+门户」和「WPA2 密码」两种配置：若系统连到了
                    // 未通过验证的开放热点，用保存的 WiFi 密码重新连一次（PSK 往往直接放行）
                    if (saved.security != "open" && saved.password.isNotBlank()) {
                        val netNow = wifiNetwork ?: NetUtil.wifiNetwork(cm)
                        val ok = netNow != null && NetUtil.validated(cm, netNow)
                        if (!ok && SystemClock.elapsedRealtime() - lastPskRetryAt > PSK_RETRY_INTERVAL_MS) {
                            lastPskRetryAt = SystemClock.elapsedRealtime()
                            Logs.i("wifi", "$ssid 已连接但未通过系统验证，用保存的 WiFi 密码重连")
                            WifiConnector.connect(this, saved)
                        }
                    }
                    tryAutoConnect(ssid, reason = "仅 WiFi 密码")
                } else {
                    setEvent("未配置账号（当前 ${ssid ?: "未知 WiFi"}）", notify = false)
                    // 没账号也别闲着：如果这个网络在"自动连接"名单里，先把网连上
                    tryAutoConnect(ssid, reason = "无账号兜底")
                }
                return
            }

            // 这个 WiFi 以前被明确判定过「没有门户」：快检阶段直接退出，一个请求都不发
            val knownOpen = isKnownNoPortal(ssid)
            currentSsidNoPortal = knownOpen
            if (knownOpen && !full) return

            val probe = client.detect(net, quick = !full)
            if (probe.online) {
                // 记住这个网络到底有没有门户，决定以后的探测频率
                if (ssid != null) {
                    when (probe.portalSeen) {
                        false -> if (!knownOpen) {
                            setNoPortal(ssid, true)
                            currentSsidNoPortal = true
                            Logs.i("wifi", "$ssid 确认无门户，之后只在每小时兜底探一次")
                        }
                        true -> if (knownOpen) {
                            setNoPortal(ssid, false)
                            currentSsidNoPortal = false
                            Logs.i("wifi", "$ssid 又出现门户，恢复正常探测")
                        }
                        null -> Unit
                    }
                }
                // 长时间稳定在线，说明上一次“被顶”只是偶发，冲突计数清零
                if (kickCount > 0 && now - lastOkAt > STABLE_MS) {
                    kickCount = 0
                    Logs.i("wifi", "已稳定在线，账号冲突计数清零")
                }
                if (attempts != 0 || lastReachableAt == 0L) {
                    attempts = 0
                    lastReachableAt = now
                    Logs.i("wifi", "网络可用，无需登录")
                }
                noteConnectOk(ssid)
                return
            }

            // 刚登录成功没多久又被拦 → 基本可以确定是同一账号在另一台设备上登录，把本机顶了。
            // 这时候继续重登只会互相踢，干脆让位：指数退避 + 随机抖动。
            if (lastOkAt > 0 && now - lastOkAt < KICK_WINDOW_MS && now >= suppressKickUntil) {
                kickCount++
                val waitMs = backoffMs(kickCount)
                backoffUntil = now + waitMs
                lastOkAt = 0
                val sec = waitMs / 1000
                Logs.w("wifi", "疑似账号被其他设备占用（第 $kickCount 次），让位 ${sec}s")
                setEvent("账号可能被其他设备占用，${sec}s 后再试", notify = true)
                return
            }

            if (attempts == 0) {
                Logs.i("wifi", "检测到认证门户 ${probe.portalUrl ?: "<网关>"}（触发：$reason）")
            }
            val result = client.login(net, probe, account)
            if (result.ok) {
                attempts = 0
                lastOkAt = now
                noteConnectOk(ssid)
                Logs.i("wifi", result.message)
                if (!result.detail.isBlank()) Logs.i("wifi", result.detail.replace("\n", " | "))
                setEvent("已登录 ${ssid ?: ""}".trim(), notify = true)
                if (!ssid.isNullOrBlank()) {
                    Prefs.of(this@WifiAutoLoginService).edit()
                        .putString(KEY_LAST_PORTAL_SSID, ssid).apply()
                }
                // 门户登录成功后也把系统建议网络同步一次（新账号/改密码后立即生效）
                scope.launch { runCatching { WifiSuggester.sync(this@WifiAutoLoginService) } }
                scheduleRevalidate(net)
            } else {
                attempts++
                Logs.w("wifi", "登录失败 ${attempts}/$MAX_ATTEMPTS：${result.message}")
                if (!result.detail.isBlank()) Logs.w("wifi", result.detail.replace("\n", " | "))
                setEvent("登录失败 ${attempts}/$MAX_ATTEMPTS：${result.message}", notify = true)
                if (attempts >= 3 && RootShell.isAvailable()) {
                    Logs.i("wifi", "root：重建 WiFi 连接")
                    WifiConnector.bounceWifi(this)
                }
            }
        } finally {
            gate.unlock()
        }
    }

    /** 把系统里连接过的 WiFi 备份进账号库（新网络连上时补一次，60 秒节流） */
    private fun syncSystemAccounts(force: Boolean = false) {
        val now = SystemClock.elapsedRealtime()
        if (!force && now - lastSysSyncAt < SYS_SYNC_INTERVAL_MS) return
        lastSysSyncAt = now
        scope.launch {
            runCatching {
                val n = WifiAccounts.syncFromSystem(this@WifiAutoLoginService)
                if (n > 0) WifiSuggester.sync(this@WifiAutoLoginService, force = true)
            }.onFailure { Logs.w("accounts", "备份系统 WiFi 失败: ${it.message}") }
        }
    }

    private fun norm(ssid: String?): String = ssid?.trim()?.lowercase() ?: ""

    /** 某个网络连上并有网了：清掉它的失败冷却 */
    private fun noteConnectOk(ssid: String?) {
        if (ssid.isNullOrBlank()) return
        val k = norm(ssid)
        failCounts.remove(k)
        failUntil.remove(k)
    }

    /** 某个网络没连上/被系统拒绝：按次数冷却（5 分钟 → 15 分钟 → 60 分钟），避免反复断开当前可用网络 */
    private fun noteConnectFail(ssid: String) {
        val k = norm(ssid)
        val n = (failCounts[k] ?: 0) + 1
        failCounts[k] = n
        val wait = when {
            n <= 1 -> 5 * 60_000L
            n == 2 -> 15 * 60_000L
            else -> 60 * 60_000L
        }
        failUntil[k] = SystemClock.elapsedRealtime() + wait
        Logs.w("wifi", "自动连接 $ssid 未成功（第 $n 次），${wait / 60_000} 分钟内不再尝试")
    }

    /** 切换目标超过 30 秒还没连上：算失败，冷却它并立刻尝试下一个候选 */
    private fun checkPendingSwitch() {
        val p = pendingSsid ?: return
        val now = SystemClock.elapsedRealtime()
        if (now - pendingAt < SWITCH_WAIT_MS) return
        pendingSsid = null
        val cur = NetUtil.ssid(this)
        if (!cur.isNullOrBlank() && norm(cur) == norm(p)) {
            Logs.i("wifi", "已切换到 $p")
            noteConnectOk(p)
        } else {
            noteConnectFail(p)
            lastConnectTryAt = 0L
            lastScanCheckAt = 0L
        }
    }

    /**
     * 周期检测：连在别的网络（未保存的热点/其它 WiFi）或未连接时，扫一眼范围内有没有「已保存的 WiFi」，
     * 有就自动切过去；连在已保存且有网的网络上则不动。
     */
    private fun periodicDetect() {
        val now = SystemClock.elapsedRealtime()
        if (now - lastScanCheckAt < SCAN_CHECK_INTERVAL_MS) return
        lastScanCheckAt = now
        val targets = WifiAccounts.autoConnectTargets(this)
        val wildcard = WifiAccounts.loadAll(this).firstOrNull { it.ssid.isBlank() && it.ready }
        if (targets.isEmpty() && wildcard == null) return
        val net = NetUtil.wifiNetwork(cm)
        val ssidNow = NetUtil.ssid(this)
        if (net != null && !ssidNow.isNullOrBlank() && NetUtil.validated(cm, net)) {
            val lastPortal = Prefs.of(this).getString(KEY_LAST_PORTAL_SSID, null)
            val remembered = isRemembered(ssidNow, targets) ||
                (wildcard != null && norm(lastPortal) == norm(ssidNow))
            if (remembered) return
            // 当前不是已保存的网络：若所有已保存网络都在失败冷却中，不必每分钟扫描
            if (targets.isNotEmpty() && targets.all { (failUntil[it.key] ?: 0L) > now }) return
        }
        tryAutoConnect(ssidNow, "周期检测已保存网络", freshScan = true)
    }

    private fun isRemembered(ssid: String?, targets: List<WifiAccount>): Boolean {
        if (ssid.isNullOrBlank()) return false
        val k = norm(ssid)
        if (targets.any { it.key == k }) return true
        val lastPortal = Prefs.of(this).getString(KEY_LAST_PORTAL_SSID, null)
        return !lastPortal.isNullOrBlank() && norm(lastPortal) == k
    }

    /**
     * 自动连接：显式保存的账号（家庭 WiFi 密码/门户）优先；
     * 只有通配门户账号时，优先连接「上次成功登录过的门户 SSID」，
     * 再兜底连接「系统已保存、当前可见且信号最强的开放热点」（例如被系统禁用的 APEX_BUILDING_B）。
     *
     * 当前连着的不是已保存的 WiFi（例如别人的热点）时，只要范围内有已保存的 WiFi 就会主动切过去；
     * 已保存的 WiFi 连上却没网时交给 attempt() 走门户登录，不来回切。
     */
    private fun tryAutoConnect(currentSsid: String?, reason: String, freshScan: Boolean = false) {
        if (!WifiConnector.isWifiEnabled(this)) {
            if (!WifiConnector.ensureWifiOn(this)) return
        }
        val now = SystemClock.elapsedRealtime()
        if (now - lastConnectTryAt < CONNECT_INTERVAL_MS) return
        lastConnectTryAt = now

        val targets = WifiAccounts.autoConnectTargets(this)
        val wildcard = WifiAccounts.loadAll(this).firstOrNull { it.ssid.isBlank() && it.ready }
        val lastPortal = Prefs.of(this).getString(KEY_LAST_PORTAL_SSID, null)?.takeIf { it.isNotBlank() }
        val savedOpen = if (wildcard != null) WifiConnector.savedOpenSsids(this).toSet() else emptySet()

        val connectedNet = NetUtil.wifiNetwork(cm)
        val ssidNow = currentSsid ?: NetUtil.ssid(this)
        val curKey = norm(ssidNow)
        val onTarget = !ssidNow.isNullOrBlank() && (
            targets.any { it.key == curKey } ||
                (wildcard != null && (lastPortal == ssidNow || ssidNow in savedOpen))
            )
        // 已连在已保存的网络上：稳定在线不打断；没网则交给 attempt() 探测/登录门户
        if (connectedNet != null && onTarget) return

        runCatching { WifiSuggester.sync(this) }

        if (!(RootShell.isAvailable() && WifiConnector.supportsConnectCommand())) {
            WifiConnector.startScan(this)
            if (targets.isNotEmpty()) {
                Logs.i("wifi", "自动连接（$reason）：建议网络自动加入 ${targets.joinToString { it.ssid }}")
                setEvent("正在自动连接已保存的 WiFi")
            }
            return
        }

        // 扫描结果可能是旧的（离开范围后系统不主动刷新）：需要时现扫一次并等回填
        var visible = if (freshScan) emptyList() else WifiConnector.scanVisible(this, maxAgeSec = 120)
        if (visible.isEmpty()) {
            WifiConnector.startScanAndWait(this, 2_500L)
            visible = WifiConnector.scanVisible(this, maxAgeSec = 180)
        }
        val rssiOf = visible.associate { it.ssid to it.rssi }
        val now2 = SystemClock.elapsedRealtime()

        // 1) 显式保存的账号：跳过当前连着的、冷却中的；其余信号由强到弱逐个命令连接
        val candidates = targets.filter {
            rssiOf.containsKey(it.ssid) && it.key != curKey && (failUntil[it.key] ?: 0L) <= now2
        }.sortedByDescending { rssiOf[it.ssid] ?: Int.MIN_VALUE }
        candidates.forEach { target ->
            Logs.i("wifi", "自动连接（$reason）：${target.ssid} rssi=${rssiOf[target.ssid]}")
            if (WifiConnector.connect(this, target)) {
                pendingSsid = target.ssid
                pendingAt = SystemClock.elapsedRealtime()
                setEvent("正在连接 ${target.ssid}")
                return
            }
            // 命令被系统拒绝（例如保存的 PSK 不适用于该 SSID）：冷却它，接着试下一个
            noteConnectFail(target.ssid)
        }

        // 2) 通配门户账号：上次登录成功的门户 SSID
        if (wildcard != null && !lastPortal.isNullOrBlank() && rssiOf.containsKey(lastPortal) &&
            norm(lastPortal) != curKey && (failUntil[norm(lastPortal)] ?: 0L) <= now2
        ) {
            Logs.i("wifi", "自动连接（$reason）：上次门户 $lastPortal rssi=${rssiOf[lastPortal]}")
            if (WifiConnector.connectOpen(this, lastPortal)) {
                pendingSsid = lastPortal
                pendingAt = SystemClock.elapsedRealtime()
                setEvent("正在连接 $lastPortal")
                return
            }
            noteConnectFail(lastPortal)
        }

        // 3) 通配门户账号兜底：系统保存过、当前可见的开放网络里信号最强的一个
        if (wildcard != null) {
            val bestOpen = visible.firstOrNull {
                it.ssid in savedOpen && norm(it.ssid) != curKey && (failUntil[norm(it.ssid)] ?: 0L) <= now2
            }
            if (bestOpen != null) {
                Logs.i("wifi", "自动连接（$reason）：系统保存的开放热点 ${bestOpen.ssid} rssi=${bestOpen.rssi}")
                if (WifiConnector.connectOpen(this, bestOpen.ssid)) {
                    pendingSsid = bestOpen.ssid
                    pendingAt = SystemClock.elapsedRealtime()
                    setEvent("正在连接 ${bestOpen.ssid}")
                    return
                }
                noteConnectFail(bestOpen.ssid)
            }
            if (!ssidNow.isNullOrBlank() && onTarget) {
                // 对方已在目标网络但还没验证：交给门户探测流程
                return
            }
        }
    }

    /**
     * 无人值守巡检（3 秒一次，纯内存判断，不频繁起 root）：
     *  - WiFi 被手动关闭 → 立刻强制打开；
     *  - WiFi 开着但未连上 → 定期触发扫描 + 同步建议网络，让系统自动连上已保存/建议网络；
     *  - 连在未保存的网络（例如热点）或未连接时，周期扫描并自动切换到范围内已保存的 WiFi。
     */
    private fun startNetKeeper() {
        netKeeper = scope.launch {
            var lastNudgeAt = 0L
            while (isActive) {
                val enabled = runCatching {
                    FeatureManager.byId("wifi_autologin")?.let { FeatureManager.isEnabled(it) } ?: false
                }.getOrDefault(false)
                if (enabled && !bouncing) {
                    checkPendingSwitch()
                    val kick = kickRequestedAt
                    if (kick > 0L) {
                        kickRequestedAt = 0L
                        lastConnectTryAt = 0L
                        lastScanCheckAt = 0L
                        Logs.i("wifi", "收到页面/外部立即检测请求，扫描已保存的 WiFi")
                        tryAutoConnect(NetUtil.ssid(this@WifiAutoLoginService), "立即检测", freshScan = true)
                    } else if (!WifiConnector.isWifiEnabled(this@WifiAutoLoginService)) {
                        val ok = WifiConnector.ensureWifiOn(this@WifiAutoLoginService)
                        Logs.i("wifi", "巡检：WiFi 被关闭，强制打开=$ok")
                        setEvent("已自动重新打开 WiFi")
                        lastNudgeAt = 0L
                        if (ok) {
                            // 刚打开就立刻尝试连接已保存的网络
                            lastConnectTryAt = 0L
                            lastScanCheckAt = 0L
                            tryAutoConnect(null, "WiFi 自动重新打开")
                        }
                    } else if (NetUtil.wifiNetwork(cm) == null) {
                        val now = SystemClock.elapsedRealtime()
                        if (now - lastNudgeAt >= NUDGE_INTERVAL_MS) {
                            lastNudgeAt = now
                            runCatching {
                                WifiSuggester.sync(this@WifiAutoLoginService)
                                WifiConnector.startScan(this@WifiAutoLoginService)
                            }
                            lastScanCheckAt = 0L
                            tryAutoConnect(null, "巡检发现未连接")
                        }
                    } else {
                        lastNudgeAt = 0L
                    }
                    periodicDetect()
                }
                delay(3_000)
            }
        }
    }

    /**
     * 门户登录成功后，系统 NetworkMonitor 可能仍停在「门户」状态（通知不消、WiFi 感叹号）。
     * 等几秒确认仍未被系统标记 VALIDATED 时，重建一次 WiFi 连接让系统重新验证；
     * 门户会话按 MAC/IP 保留，重连后探测直接 204，系统自动清通知并去掉感叹号。
     */
    private fun scheduleRevalidate(net: Network?) {
        val target = net ?: return
        scope.launch {
            delay(4_500)
            val enabled = runCatching {
                FeatureManager.byId("wifi_autologin")?.let { FeatureManager.isEnabled(it) } ?: false
            }.getOrDefault(false)
            if (!enabled) return@launch
            val caps = runCatching { cm.getNetworkCapabilities(target) }.getOrNull() ?: return@launch
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) return@launch
            val now = SystemClock.elapsedRealtime()
            if (now - lastBounceAt < BOUNCE_COOLDOWN_MS) return@launch
            if (!RootShell.isAvailable()) {
                Logs.w("wifi", "系统仍标记门户但无 root，无法重建 WiFi 触发重新验证")
                return@launch
            }
            lastBounceAt = now
            suppressKickUntil = now + 120_000L
            bouncing = true
            Logs.i("wifi", "系统仍标记未验证/门户 → 重建 WiFi 触发系统重新验证")
            setEvent("正在刷新系统网络验证…")
            try {
                WifiSuggester.sync(this@WifiAutoLoginService)
                WifiConnector.bounceWifi(this@WifiAutoLoginService)
            } catch (e: Exception) {
                Logs.w("wifi", "重建 WiFi 失败: ${e.message}")
            } finally {
                bouncing = false
            }
        }
    }

    /** 指数退避：1→2→4→8→15 分钟封顶，再加 0~30s 抖动错开两台设备的重试时刻 */
    private fun backoffMs(n: Int): Long {
        val base = BACKOFF_BASE_MS shl (minOf(n - 1, 5))
        val capped = minOf(base, BACKOFF_MAX_MS)
        return capped + (0..30_000L).random()
    }

    /**
     * 记录事件。通知栏不再随事件改写（保持一条安静常驻），
     * 只有应用在前台时用 Toast 告诉你结果，后台就静默记日志。
     */
    private fun setEvent(text: String, notify: Boolean = false) {
        lastEvent = text
        if (notify) UiFeedback.toast(text)
    }

    companion object {
        /**
         * 心跳间隔。原来 30 秒，两台设备共用一套账号时会高频互相顶掉；
         * 门户会话通常能撑几十分钟，120 秒足够及时，也大幅降低互踢概率。
         */
        private const val HEARTBEAT_MS = 120_000L

        /** 主动连网的最小间隔（调短，WiFi 刚开/断网后尽快连上） */
        private const val CONNECT_INTERVAL_MS = 15_000L

        /** 系统已保存 WiFi 备份的最小间隔 */
        private const val SYS_SYNC_INTERVAL_MS = 60_000L

        /** 「同名网络未通过验证 → 用保存的 WiFi 密码重连」的最小间隔 */
        private const val PSK_RETRY_INTERVAL_MS = 90_000L

        /** 周期检测「范围内有没有已保存的 WiFi」的间隔 */
        private const val SCAN_CHECK_INTERVAL_MS = 60_000L

        /** 发起切换后等系统连上的时间，超过还没连上算失败 */
        private const val SWITCH_WAIT_MS = 30_000L

        /** 上次成功登录过的门户 SSID，供通配账号下次直接定位 */
        private const val KEY_LAST_PORTAL_SSID = "last_portal_ssid"

        /**
         * 系统一直说"已验证"时，每隔多少次心跳做一次完整兜底探测。
         * 8 × 120s ≈ 16 分钟 —— 正常联网几乎不产生请求，又能兜住系统没察觉的掉线。
         */
        private const val FULL_PROBE_TICKS = 8

        /** 已确认「无门户」的网络：30 × 120s = 1 小时才做一次兜底探测 */
        private const val OPEN_PROBE_TICKS = 30
        private const val MIN_INTERVAL_MS = 8_000L

        /** 断网时触发扫描/自动连接的最小间隔 */
        private const val NUDGE_INTERVAL_MS = 15_000L

        /** 为刷新系统验证而重连 WiFi 的最小间隔，防止异常时来回抖动 */
        private const val BOUNCE_COOLDOWN_MS = 300_000L
        private const val COOLDOWN_MS = 300_000L
        private const val MAX_ATTEMPTS = 8

        /** 登录后这么短时间内就被拦，判定为“被别的设备顶掉” */
        private const val KICK_WINDOW_MS = 150_000L

        /** 稳定在线超过这么长时间，才把冲突计数清零 */
        private const val STABLE_MS = 600_000L

        private const val BACKOFF_BASE_MS = 60_000L
        private const val BACKOFF_MAX_MS = 900_000L

        @Volatile
        var running: Boolean = false

        @Volatile
        var lastEvent: String = "未启动"

        /** 页面/外部要求立刻扫描并连接范围内已保存的 WiFi，由巡检循环在 3 秒内处理 */
        @Volatile
        private var kickRequestedAt: Long = 0L

        fun kickAutoConnect(ctx: Context) {
            kickRequestedAt = SystemClock.elapsedRealtime()
            if (!running) {
                val enabled = runCatching {
                    FeatureManager.byId("wifi_autologin")?.let { FeatureManager.isEnabled(it) } ?: false
                }.getOrDefault(false)
                if (enabled) start(ctx)
            }
        }

        fun start(ctx: Context) {
            val intent = Intent(ctx, WifiAutoLoginService::class.java)
            runCatching {
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                    ctx.startForegroundService(intent)
                } else {
                    ctx.startService(intent)
                }
            }.onFailure { Logs.e("wifi", "启动服务失败: ${it.javaClass.simpleName} ${it.message}") }
        }

        fun stop(ctx: Context) {
            runCatching { ctx.stopService(Intent(ctx, WifiAutoLoginService::class.java)) }
        }
    }
}
