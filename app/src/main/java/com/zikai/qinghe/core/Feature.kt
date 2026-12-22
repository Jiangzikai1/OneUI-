package com.zikai.qinghe.core

import android.content.Context
import android.content.Intent

/**
 * 一个小功能（可插拔模块）的统一契约。
 *
 * 后续要加新功能，只需要：
 * 1. 实现本接口；
 * 2. 在 FeatureRegistry 里注册；
 * 3. 需要 UI 就返回 detailIntent，不需要就留空（纯后台模块）。
 */
interface Feature {

    /** 稳定唯一 ID，用于持久化开关状态，发布后不要改。 */
    val id: String

    /** 列表标题 */
    val title: String

    /** 一句话说明（One UI 卡片上显示在标题下面那一行） */
    val summary: String

    /** 列表左侧圆形图标，返回 0 表示不显示 */
    val iconRes: Int get() = 0

    /** 是否必须 root 才能正常工作（用于 UI 提示） */
    val requiresRoot: Boolean get() = false

    /** 是否必须在 LSPosed / Vector 注入后才能工作（未注入时开关置灰） */
    val requiresLsp: Boolean get() = false

    /** 是否有"后台常驻"语义；纯工具型功能返回 false，UI 不显示开关 */
    val hasToggle: Boolean get() = true

    /** 首次安装（Prefs 里没有该功能开关记录）时的默认开关状态 */
    val defaultEnabled: Boolean get() = false

    /**
     * 打开后是否真的需要在后台常驻（服务/监听）。
     *
     * 只有返回 true 且开关已打开的功能，才允许占用后台、才值得申请 doze 白名单。
     * 开关关掉的一律不得有任何后台活动 —— 这是本应用的硬约束。
     */
    val needsBackground: Boolean get() = false

    /** 打开开关 */
    fun onEnable(ctx: FeatureContext)

    /** 关闭开关 */
    fun onDisable(ctx: FeatureContext)

    /** 详情页（返回 null 表示没有配置界面） */
    fun detailIntent(ctx: Context): Intent? = null

    /** 卡片上的实时状态文字，默认空 */
    fun liveStatus(ctx: FeatureContext): String = ""

    /**
     * 后台服务是否在跑（供保活自检只补拉掉线的服务，避免每分钟重复执行有副作用的 onEnable）。
     * 无服务的纯配置类功能默认视为"无需拉起"。
     */
    val isRunning: Boolean get() = true
}

/** 功能运行期上下文，避免每个功能各自去拿系统服务。 */
class FeatureContext(val app: Context) {
    fun log(tag: String, msg: String) = Logs.i(tag, msg)
}
