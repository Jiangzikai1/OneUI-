package com.zikai.qinghe.features.btlink

import android.content.Context
import android.content.Intent
import com.zikai.qinghe.core.Feature
import com.zikai.qinghe.core.FeatureContext
import com.zikai.qinghe.ui.BtLinkActivity

/**
 * 蓝牙联动：连上指定设备就关掉 HXaudio（音效让位给耳机），断开就恢复。
 *
 * 依赖 root，因为 HXaudio 没有对外可触发的开关入口，只能停进程 / 重新拉起。
 */
class BtLinkFeature : Feature {

    override val id: String = "bt_link"
    override val title: String = "蓝牙联动音效"
    override val summary: String = "连上指定蓝牙设备后关闭 HXaudio，断开后恢复"
    override val requiresRoot: Boolean = true
    override val needsBackground: Boolean = true

    override fun onEnable(ctx: FeatureContext) {
        BtLinkService.start(ctx.app)
    }

    override fun onDisable(ctx: FeatureContext) {
        BtLinkService.stop(ctx.app)
    }

    override fun detailIntent(ctx: Context): Intent = Intent(ctx, BtLinkActivity::class.java)

    override fun liveStatus(ctx: FeatureContext): String {
        val cfg = BtLinkStore.load(ctx.app)
        if (!cfg.ready) return "未选择蓝牙设备"
        return BtLinkService.state
    }
}
