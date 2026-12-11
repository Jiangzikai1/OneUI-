package com.zikai.qinghe.core

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build

/**
 * 应用级深浅色。
 *
 * 只有「强制深色/不强制」两态是不够的：系统本身是深色时，"关闭"等于"跟随系统"，
 * 用户看到的就是"切了没反应"。所以改成三态：始终深色 / 始终浅色 / 跟随系统。
 */
object AppTheme {

    const val MODE_DARK = 0
    const val MODE_LIGHT = 1
    const val MODE_AUTO = 2

    private const val KEY_MODE = "theme_mode"
    private const val KEY_LEGACY = "force_dark"

    /**
     * attachBaseContext 阶段 `applicationContext` 还是 null，Prefs.of() 会 NPE
     * （表现就是整页黑屏）。所以主题判断一律走这个直连 SharedPreferences 的入口。
     */
    private fun raw(ctx: Context) = ctx.getSharedPreferences("qinghe", Context.MODE_PRIVATE)

    fun mode(ctx: Context): Int {
        val p = runCatching { raw(ctx) }.getOrElse { return MODE_DARK }
        if (p.contains(KEY_MODE)) return p.getInt(KEY_MODE, MODE_DARK)
        // 老版本只有 force_dark 布尔值，迁移一次
        val legacy = p.getBoolean(KEY_LEGACY, true)
        val migrated = if (legacy) MODE_DARK else MODE_AUTO
        p.edit().putInt(KEY_MODE, migrated).apply()
        return migrated
    }

    fun label(mode: Int): String = when (mode) {
        MODE_DARK -> "始终深色"
        MODE_LIGHT -> "始终浅色"
        else -> "跟随系统"
    }

    fun next(mode: Int): Int = when (mode) {
        MODE_DARK -> MODE_LIGHT
        MODE_LIGHT -> MODE_AUTO
        else -> MODE_DARK
    }

    fun setMode(ctx: Context, mode: Int) {
        raw(ctx).edit().putInt(KEY_MODE, mode).apply()
        apply(ctx)
    }

    /** 在 Application.onCreate 里调一次；低版本系统没有这个 API，直接跟随系统 */
    fun apply(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val um = ctx.getSystemService(UiModeManager::class.java) ?: return
        val sys = when (mode(ctx)) {
            MODE_DARK -> UiModeManager.MODE_NIGHT_YES
            MODE_LIGHT -> UiModeManager.MODE_NIGHT_NO
            else -> UiModeManager.MODE_NIGHT_AUTO
        }
        runCatching { um.setApplicationNightMode(sys) }
    }

    /**
     * 强行改 Context 的 uiMode。
     *
     * 系统给的 `setApplicationNightMode` 在部分机器上不生效（本机实测无效），
     * 所以再兜一层：Activity 的 attachBaseContext 里直接改 Configuration，
     * 资源解析一定走对应的一套 values。
     */
    fun wrap(base: Context): Context {
        val target = when (mode(base)) {
            MODE_DARK -> Configuration.UI_MODE_NIGHT_YES
            MODE_LIGHT -> Configuration.UI_MODE_NIGHT_NO
            else -> return base
        }
        val config = Configuration(base.resources.configuration)
        config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or target
        return base.createConfigurationContext(config)
    }
}
