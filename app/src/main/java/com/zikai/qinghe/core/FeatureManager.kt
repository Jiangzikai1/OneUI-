package com.zikai.qinghe.core

import android.content.Context
import com.zikai.qinghe.features.bypass.BypassChargeFeature
import com.zikai.qinghe.features.eq.SpeakerEqFeature
import com.zikai.qinghe.features.keepalive.KeepAliveFeature
import com.zikai.qinghe.features.cmc.CmcRouteFeature
import com.zikai.qinghe.features.hotword.HotwordFeature
import com.zikai.qinghe.features.wifi.WifiAutoLoginFeature

/**
 * 功能注册表 + 开关状态管理。
 * 开关状态存在 SharedPreferences: feature_enabled_<id>，卸载重装前一直有效。
 *
 * 后台策略（硬约束）：
 * - 没有任何开关打开时，本应用不得占用后台：不注册服务、不加 doze 白名单、不自启。
 * - 只有 needsBackground = true 且开着的功能，才允许常驻并申请白名单。
 * - 开关一关，对应服务立刻停，白名单立刻撤。
 */
object FeatureManager {

    private lateinit var ctx: FeatureContext
    private val features = LinkedHashMap<String, Feature>()

    fun init(app: Context) {
        ctx = FeatureContext(app.applicationContext)
        // ---- 在这里注册功能，WiFi 自动登录是第一个 ----
        register(WifiAutoLoginFeature())
        register(BypassChargeFeature())
        register(CmcRouteFeature())
        // 蓝牙联动（拉起/停掉 HXaudio）已被"扬声器均衡"取代：调音现在自己做，
        // 不再需要外部进程配合；相关代码留在 features/btlink 下未注册，随时可恢复。
        register(SpeakerEqFeature())
        register(HotwordFeature())
        register(KeepAliveFeature())
    }

    private fun register(f: Feature) {
        features[f.id] = f
        Logs.i("feature", "注册功能 ${f.id} (${f.title})")
    }

    fun all(): List<Feature> = features.values.toList()

    fun byId(id: String): Feature? = features[id]

    fun isEnabled(f: Feature): Boolean =
        Prefs.of(ctx.app).getBoolean("feature_enabled_${f.id}", false)

    /** 有没有任何功能开着（决定本应用是否允许有后台） */
    fun anyEnabled(): Boolean = features.values.any { isEnabled(it) }

    /** 有没有"需要常驻"的功能开着（决定是否值得加 doze 白名单） */
    fun anyEnabledNeedingBackground(): Boolean =
        features.values.any { it.needsBackground && isEnabled(it) }

    fun setEnabled(f: Feature, enabled: Boolean) {
        val prefs = Prefs.of(ctx.app)
        prefs.edit().putBoolean("feature_enabled_${f.id}", enabled).apply()
        runCatching {
            if (enabled) f.onEnable(ctx) else f.onDisable(ctx)
        }.onFailure {
            Logs.e("feature", "切换 ${f.id} 失败: ${it.message}")
        }
        // 开关变化后立刻同步后台许可：全关 → 撤服务 + 撤白名单
        syncBackgroundPolicy()
        Logs.i("feature", "${f.id} -> ${if (enabled) "ON" else "OFF"}")
    }

    /**
     * 进程/开机启动时，把已开启的功能重新拉起；全关时什么也不做。
     * @param onlyMissing 保活自检用：只拉起 isRunning=false 的服务型功能，避免重复执行副作用
     */
    fun startEnabledFeatures(onlyMissing: Boolean = false) {
        if (!anyEnabled()) {
            Logs.i("feature", "没有开启的功能，不启动任何后台组件")
            return
        }
        features.values.filter { isEnabled(it) }.forEach { f ->
            if (onlyMissing && f.isRunning) return@forEach
            if (onlyMissing) Logs.i("feature", "保活补拉 ${f.id}")
            runCatching { f.onEnable(ctx) }.onFailure { e ->
                Logs.w("feature", "${f.id} 启动失败: ${e.message}")
            }
        }
    }

    /**
     * 让后台许可与开关状态严格对齐。
     * 没有需要常驻的开关 → 撤销 doze 白名单（一次，用 prefs 记忆避免反复执行 su）。
     */
    fun syncBackgroundPolicy() {
        val pkg = ctx.app.packageName
        val want = anyEnabledNeedingBackground()
        val prefs = Prefs.of(ctx.app)
        val marked = prefs.getBoolean("battery_whitelisted", false)
        if (want == marked) return
        if (want) {
            if (RootShell.whitelistBattery(pkg)) {
                prefs.edit().putBoolean("battery_whitelisted", true).apply()
            }
        } else {
            // 即使当前没 root（比如临时 root 掉了），也把标记清掉，下次有 root 时不会误判
            RootShell.unwhitelistBattery(pkg)
            prefs.edit().putBoolean("battery_whitelisted", false).apply()
        }
    }

    fun context(): FeatureContext = ctx
}
