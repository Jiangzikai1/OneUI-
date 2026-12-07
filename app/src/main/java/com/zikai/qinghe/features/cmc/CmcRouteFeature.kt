package com.zikai.qinghe.features.cmc

import com.zikai.qinghe.R
import android.content.Context
import com.zikai.qinghe.core.Feature
import com.zikai.qinghe.core.FeatureContext

/**
 * 功能 3：跨设备通话路由（对应模块 s24_cmc_push_route）。
 * 纯 root + 本机 relay 实现，不刷模块、不改系统分区；关闭时自动清理 iptables 规则。
 */
class CmcRouteFeature : Feature {

    override val id: String = "cmc_route"
    override val title: String = "跨设备通话路由（CMC）"
    override val summary: String = "对应 s24_cmc_push_route：把 Samsung Push 的 broker 连接转到本机 relay，港版/国行混刷后恢复跨设备接打电话"
    override val iconRes: Int = R.drawable.ic_f_call
    override val requiresRoot: Boolean = true

    /** relay 必须常驻才能持续转发 Push 连接 */
    override val needsBackground: Boolean = true

    override fun onEnable(ctx: FeatureContext) {
        CmcRelayService.start(ctx.app)
    }

    override fun onDisable(ctx: FeatureContext) {
        CmcRelayService.stop(ctx.app)
    }

    override fun liveStatus(ctx: FeatureContext): String = CmcRelayService.state

    override fun detailIntent(ctx: Context): android.content.Intent? = null
}
