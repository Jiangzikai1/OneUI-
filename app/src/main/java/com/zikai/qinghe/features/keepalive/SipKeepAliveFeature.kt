package com.zikai.qinghe.features.keepalive

import com.zikai.qinghe.R
import com.zikai.qinghe.core.Feature
import com.zikai.qinghe.core.FeatureContext

/**
 * SIP 应用保活总开关：一个开关同时守护 Linphone 与 Voice SIP Agent（及它们依赖的 Shizuku）。
 *
 * 关掉后：SipGuard 不再做拉起 / 重绑 / 白名单放行 / 钉钉推送，root 看门狗也跳过 SIP 进程检查；
 * 主界面三个在线状态小绿点仍会照常探测显示。默认开启（Prefs 无记录时视为开）。
 * 支持通用的长按防呆锁定（强制开启并锁定 / 解除锁定）。
 */
class SipKeepAliveFeature : Feature {

    override val id: String = SipGuard.FEATURE_ID
    override val title: String = "SIP 应用保活"
    override val summary: String = "守护 Linphone 与 Voice SIP Agent"
    override val iconRes: Int = R.drawable.ic_stat_keepalive
    override val requiresRoot: Boolean = true
    override val needsBackground: Boolean = true
    override val defaultEnabled: Boolean = true

    override fun onEnable(ctx: FeatureContext) {
        SipGuard.setKeepAlive(ctx.app, true)
    }

    override fun onDisable(ctx: FeatureContext) {
        SipGuard.setKeepAlive(ctx.app, false)
    }
}
