package com.zikai.qinghe.core

import android.app.UiModeManager
import android.content.Context
import android.content.res.Configuration
import android.os.Build

/**
 * 应用级深浅色。
 *
 * 这套界面是按 One UI 深色做的（纯黑底 + 近黑卡片），但很多人的系统是浅色模式，
 * 跟随系统就会变成"灰白一片"，跟参考样式完全不是一回事。
 * 所以这里给一个「始终深色」的开关，默认开；用的是系统 API
 * `UiModeManager.setApplicationNightMode`，只影响本应用，不改系统设置。
 */
object AppTheme {

    private const val KEY_FORCE_DARK = "force_dark"

    fun isForceDark(ctx: Context): Boolean =
        Prefs.of(ctx).getBoolean(KEY_FORCE_DARK, true)

    /** 在 Application.onCreate 里调一次即可；低版本系统没有这个 API，直接跟随系统 */
    fun apply(ctx: Context) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        val um = ctx.getSystemService(UiModeManager::class.java) ?: return
        val mode = if (isForceDark(ctx)) UiModeManager.MODE_NIGHT_YES else UiModeManager.MODE_NIGHT_AUTO
        runCatching { um.setApplicationNightMode(mode) }
    }

    /**
     * 强行把 Context 的 uiMode 改成 night。
     *
     * 系统给的 `setApplicationNightMode` 在部分机器上不生效（本机实测无效），
     * 所以再兜一层：Activity 的 attachBaseContext 里直接改 Configuration，
     * 资源解析一定走 values-night。
     */
    fun wrap(base: Context): Context {
        if (!isForceDark(base)) return base
        val config = Configuration(base.resources.configuration)
        config.uiMode = (config.uiMode and Configuration.UI_MODE_NIGHT_MASK.inv()) or
            Configuration.UI_MODE_NIGHT_YES
        return base.createConfigurationContext(config)
    }

    fun setForceDark(ctx: Context, on: Boolean) {
        Prefs.of(ctx).edit().putBoolean(KEY_FORCE_DARK, on).apply()
        apply(ctx)
    }
}
