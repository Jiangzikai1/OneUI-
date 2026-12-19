package com.zikai.qinghe.features.keepalive

import android.content.Context
import android.content.Intent
import com.zikai.qinghe.R
import com.zikai.qinghe.core.Feature
import com.zikai.qinghe.core.FeatureContext

/**
 * 无人值守保活：开关打开后，开机自启、进程/服务被杀自动拉起全部已开启功能。
 */
class KeepAliveFeature : Feature {

    override val id: String = KeepAlive.FEATURE_ID
    override val title: String = "无人值守保活"
    override val summary: String = "开机自启 · 被杀自动拉起全部功能"
    override val iconRes: Int = R.drawable.ic_f_shield
    override val needsBackground: Boolean = true
    override val isRunning: Boolean get() = KeepAliveService.running

    override fun onEnable(ctx: FeatureContext) {
        KeepAlive.start(ctx.app)
    }

    override fun onDisable(ctx: FeatureContext) {
        KeepAlive.stop(ctx.app)
    }

    override fun liveStatus(ctx: FeatureContext): String =
        if (KeepAliveService.running) "守护中 · 每 60s 自检" else "未守护"

    override fun detailIntent(ctx: Context): Intent? = null
}
