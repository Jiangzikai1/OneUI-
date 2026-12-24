package com.zikai.qinghe.core

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 断网监测：记录断网开始/结束时间（毫秒时间戳存 Prefs），恢复后由 SipGuard 推送断网时段与来电号码。
 *
 * 判定口径：默认网络同时具备 INTERNET + VALIDATED 才算在线；无网络、门户未认证、DNS 失败
 * （系统撤销 VALIDATED）都算断网。起止时间由 ConnectivityManager 回调即时记录；
 * SipGuard 每 60 秒自检也会调 checkNow 兜底。短于 5 秒的闪断忽略。
 */
object NetWatch {

    private const val TAG = "netwatch"
    private const val KEY_DOWN_SINCE = "net_down_since"
    private const val KEY_OUT_START = "net_outage_start"
    private const val KEY_OUT_END = "net_outage_end"
    private const val MIN_OUTAGE_MS = 5_000L

    private lateinit var appCtx: Context
    private var started = false

    @Volatile
    private var lastOnline: Boolean? = null

    @Volatile
    private var onRecovered: ((Context) -> Unit)? = null

    private val callback = object : ConnectivityManager.NetworkCallback() {
        override fun onAvailable(network: Network) { refresh() }
        override fun onLost(network: Network) { refresh() }
        override fun onCapabilitiesChanged(network: Network, caps: NetworkCapabilities) { refresh() }
    }

    /** 注册断网/恢复监听；onRecovered 在记录完断网时段后回调（用于立刻触发一次 SIP 自检推送） */
    fun start(ctx: Context, onRecovered: ((Context) -> Unit)? = null) {
        appCtx = ctx.applicationContext
        this.onRecovered = onRecovered
        if (started) return
        started = true
        runCatching {
            val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
                ?: return
            cm.registerDefaultNetworkCallback(callback)
            refresh()
        }.onFailure { Logs.w(TAG, "注册网络回调失败: ${it.message}") }
    }

    /** SipGuard 每 60 秒自检时兜底调用 */
    fun checkNow(ctx: Context) {
        appCtx = ctx.applicationContext
        refresh()
    }

    private fun currentOnline(): Boolean = runCatching {
        val cm = appCtx.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            ?: return false
        val caps = cm.getNetworkCapabilities(cm.activeNetwork) ?: return false
        caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET) &&
            caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
    }.getOrDefault(false)

    private fun refresh() {
        if (!::appCtx.isInitialized) return
        // 同步处理：避免与 SipGuard 自检线程竞态（恢复后当轮自检就能看到 pendingOutage）
        runCatching { applyState(currentOnline()) }
            .onFailure { Logs.w(TAG, "网络状态处理失败: ${it.message}") }
    }

    @Synchronized
    private fun applyState(online: Boolean) {
        val prefs = Prefs.of(appCtx)
        val now = System.currentTimeMillis()
        val since = prefs.getLong(KEY_DOWN_SINCE, 0L)
        val prev = lastOnline
        if (prev == null) {
            // 进程刚启动：离线则补记开始时间；在线且此前记着断网则补结束（进程重启后也能补推）
            if (!online) {
                if (since == 0L) prefs.edit().putLong(KEY_DOWN_SINCE, now).apply()
            } else if (since > 0L) {
                closeOutage(since, now)
            }
            lastOnline = online
            return
        }
        if (online == prev) return
        lastOnline = online
        if (!online) {
            if (since == 0L) {
                prefs.edit().putLong(KEY_DOWN_SINCE, now).apply()
                Logs.w(TAG, "断网开始 ${fmt(now)}")
            }
        } else if (since > 0L) {
            closeOutage(since, now)
        }
    }

    private fun closeOutage(since: Long, now: Long) {
        val prefs = Prefs.of(appCtx)
        val ed = prefs.edit().remove(KEY_DOWN_SINCE)
        val duration = now - since
        if (duration < MIN_OUTAGE_MS) {
            ed.apply()
            Logs.i(TAG, "短时闪断 ${duration}ms 忽略")
            return
        }
        // 若上一次断网还没推送完又断了一次，保留最早开始时间、更新结束时间合并推送
        val oldStart = prefs.getLong(KEY_OUT_START, 0L)
        val start = if (oldStart > 0L && oldStart < since) oldStart else since
        ed.putLong(KEY_OUT_START, start).putLong(KEY_OUT_END, now).apply()
        Logs.i(TAG, "断网恢复 ${fmt(start)} ~ ${fmt(now)}")
        onRecovered?.invoke(appCtx)
    }

    /** 尚未推送的断网时段（start, end），没有则 null */
    fun pendingOutage(ctx: Context): Pair<Long, Long>? {
        val p = Prefs.of(ctx)
        val s = p.getLong(KEY_OUT_START, 0L)
        val e = p.getLong(KEY_OUT_END, 0L)
        return if (s > 0L && e > s) s to e else null
    }

    fun clearPendingOutage(ctx: Context) {
        Prefs.of(ctx).edit().remove(KEY_OUT_START).remove(KEY_OUT_END).apply()
    }

    /** 丢弃正在进行中的断网起点（SIP 保活关闭时调用：关闭期间不累计断网时段） @return 是否清掉了记录 */
    fun dropOngoing(ctx: Context): Boolean {
        if (!Prefs.of(ctx).contains(KEY_DOWN_SINCE)) return false
        Prefs.of(ctx).edit().remove(KEY_DOWN_SINCE).apply()
        return true
    }

    fun fmt(ms: Long): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date(ms))
}
