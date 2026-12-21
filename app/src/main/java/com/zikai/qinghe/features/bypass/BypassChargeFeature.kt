package com.zikai.qinghe.features.bypass

import android.content.Context
import android.content.Intent
import com.zikai.qinghe.R
import com.zikai.qinghe.core.Feature
import com.zikai.qinghe.core.FeatureContext
import com.zikai.qinghe.ui.BypassActivity

/**
 * 全局旁路充电：不玩游戏时也保持三星的「暂停 USB 供电 / 旁路充电」。
 *
 * 打开后，只要插着 PD/PPS 快充，电流就直接走充电器 → 系统，不再经过电池，
 * 适合长期插电的备用机 / 热点机 / 桌面机，避免电池长期满电高温。
 */
class BypassChargeFeature : Feature {

    override val id: String = BypassChargeService.FEATURE_ID
    override val title: String = "全局旁路充电"
    override val summary: String = "高出上限旁路，低于下限补电"
    override val iconRes: Int = R.drawable.ic_f_bolt
    override val requiresRoot: Boolean = true

    /** 需要常驻盯住 pass_through（重启/退回游戏都会被系统或游戏助推器改回 0） */
    override val needsBackground: Boolean = true

    override val isRunning: Boolean get() = BypassChargeService.running

    override fun onEnable(ctx: FeatureContext) {
        BypassChargeService.start(ctx.app)
    }

    override fun onDisable(ctx: FeatureContext) {
        // 关闭时立刻还原系统设置，再停服务
        BypassCharge.setEnabled(ctx.app, false)
        BypassChargeService.stop(ctx.app)
    }

    override fun liveStatus(ctx: FeatureContext): String = BypassChargeService.state

    override fun detailIntent(ctx: Context): Intent = Intent(ctx, BypassActivity::class.java)
}
