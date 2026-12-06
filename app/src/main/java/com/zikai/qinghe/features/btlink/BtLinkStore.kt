package com.zikai.qinghe.features.btlink

import android.content.Context
import com.zikai.qinghe.core.Prefs

/**
 * 蓝牙联动配置：指定一台蓝牙设备，连上就关掉目标应用音效，断开就恢复。
 *
 * 默认目标就是 HXaudio（com.lab.hxaudio），它能查到的入口只有 MainActivity，
 * 没有可被第三方触发的广播或 Service，所以只能「整进程停掉 / 重新拉起」。
 */
object BtLinkStore {

    data class Config(
        val mac: String,
        val name: String,
        val pkg: String,
        val activity: String
    ) {
        val ready: Boolean get() = mac.isNotBlank() && pkg.isNotBlank()
    }

    private const val KEY_MAC = "bt_link_mac"
    private const val KEY_NAME = "bt_link_name"
    private const val KEY_PKG = "bt_link_pkg"
    private const val KEY_ACT = "bt_link_activity"

    const val DEFAULT_PKG = "com.lab.hxaudio"
    const val DEFAULT_ACTIVITY = "com.lab.hxaudio/.MainActivity"

    fun load(ctx: Context): Config {
        val p = Prefs.of(ctx)
        return Config(
            mac = p.getString(KEY_MAC, "") ?: "",
            name = p.getString(KEY_NAME, "") ?: "",
            pkg = p.getString(KEY_PKG, DEFAULT_PKG) ?: DEFAULT_PKG,
            activity = p.getString(KEY_ACT, DEFAULT_ACTIVITY) ?: DEFAULT_ACTIVITY
        )
    }

    fun save(ctx: Context, c: Config) {
        Prefs.of(ctx).edit()
            .putString(KEY_MAC, c.mac)
            .putString(KEY_NAME, c.name)
            .putString(KEY_PKG, c.pkg)
            .putString(KEY_ACT, c.activity)
            .apply()
    }
}
