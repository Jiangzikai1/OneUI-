package com.zikai.qinghe.features.eq

import com.zikai.qinghe.R
import android.content.Context
import android.content.Intent
import com.zikai.qinghe.core.Feature
import com.zikai.qinghe.core.FeatureContext
import com.zikai.qinghe.core.FeatureManager
import com.zikai.qinghe.ui.EqActivity

/**
 * 扬声器均衡：10 段图示 EQ，自己调。
 *
 * 不需要 root、不需要 LSP —— 只用标准音效 API 挂在全局输出上，所以这个开关
 * 永远不会因为"没激活"而变灰。蓝牙一连上就整体摘掉，走原厂链路。
 */
class SpeakerEqFeature : Feature {

    override val id: String = SpeakerEqService.FEATURE_ID
    override val title: String = "OneUI 均衡器"
    override val summary: String = "10 段 EQ，蓝牙自动回原厂"
    override val iconRes: Int = R.drawable.ic_f_eq
    override val needsBackground: Boolean = true

    override val isRunning: Boolean get() = SpeakerEqService.running

    override fun onEnable(ctx: FeatureContext) {
        SpeakerEqService.start(ctx.app)
    }

    override fun onDisable(ctx: FeatureContext) {
        SpeakerEqService.stop(ctx.app)
    }

    override fun detailIntent(ctx: Context): Intent = Intent(ctx, EqActivity::class.java)

    override fun liveStatus(ctx: FeatureContext): String {
        val profile = EqStore.load(ctx.app)
        val enabled = runCatching { FeatureManager.isEnabled(this) }.getOrDefault(false)
        if (!enabled) return profile.describe()
        if (!SpeakerEqService.running) return "未运行"
        return SpeakerEqService.state
    }
}
