package com.zikai.qinghe.features.wifi

import com.zikai.qinghe.R
import android.content.Context
import android.content.Intent
import com.zikai.qinghe.core.Feature
import com.zikai.qinghe.core.FeatureContext
import com.zikai.qinghe.ui.WifiDetailActivity

/**
 * 功能 1：WiFi 网页认证（captive portal）后台静默登录。
 *
 * 不依赖 LSPosed：认证本质是 HTTP 表单提交，用系统 ConnectivityManager + HttpURLConnection
 * 即可完成；root 只用于补足 SSID 读取、doze 白名单、失败重连这些“增强项”。
 */
class WifiAutoLoginFeature : Feature {

    override val id: String = "wifi_autologin"
    override val title: String = "WiFi 自动登录"
    override val summary: String = "按 SSID 存多套账号，自动切换"
    override val iconRes: Int = R.drawable.ic_f_wifi
    override val requiresRoot: Boolean = false

    /** 只有这个功能真的需要常驻（监听网络变化 + 心跳） */
    override val needsBackground: Boolean = true

    override val isRunning: Boolean get() = WifiAutoLoginService.running

    override fun onEnable(ctx: FeatureContext) {
        // 白名单统一由 FeatureManager.syncBackgroundPolicy() 按开关状态加/撤，这里不重复申请
        WifiAutoLoginService.start(ctx.app)
    }

    override fun onDisable(ctx: FeatureContext) {
        WifiAutoLoginService.stop(ctx.app)
        WifiSuggester.clear(ctx.app)
    }

    override fun detailIntent(ctx: Context): Intent = Intent(ctx, WifiDetailActivity::class.java)

    override fun liveStatus(ctx: FeatureContext): String = WifiAutoLoginService.lastEvent
}
