package com.zikai.qinghe.features.wifi

import android.content.Context
import com.zikai.qinghe.core.Logs
import com.zikai.qinghe.core.Prefs
import com.zikai.qinghe.core.Secrets
import org.json.JSONObject

/**
 * 门户登录凭证。v1 只存一份“主账号”，可绑定某个 SSID，也可以匹配任意门户 WiFi。
 */
data class WifiProfile(
    var ssid: String = "",
    var matchAny: Boolean = true,
    var login: String = "",
    var password: String = "",
    var remember: Boolean = true,
    var autoLogin: Boolean = true
)

object ProfileStore {

    private const val KEY = "wifi_profile_v1"

    fun load(ctx: Context): WifiProfile? {
        val raw = Prefs.of(ctx).getString(KEY, null) ?: return null
        return runCatching {
            val o = JSONObject(raw)
            WifiProfile(
                ssid = o.optString("ssid", ""),
                matchAny = o.optBoolean("matchAny", true),
                login = o.optString("login", ""),
                password = Secrets.decrypt(o.optString("password", "")),
                remember = o.optBoolean("remember", true),
                autoLogin = o.optBoolean("autoLogin", true)
            )
        }.getOrElse {
            Logs.w("profile", "读取配置失败: ${it.message}")
            null
        }
    }

    fun save(ctx: Context, p: WifiProfile) {
        val o = JSONObject()
            .put("ssid", p.ssid)
            .put("matchAny", p.matchAny)
            .put("login", p.login)
            .put("password", Secrets.encrypt(p.password))
            .put("remember", p.remember)
            .put("autoLogin", p.autoLogin)
        Prefs.of(ctx).edit().putString(KEY, o.toString()).apply()
        Logs.i("profile", "已保存配置 ssid=${p.ssid.ifBlank { "<任意>" }} login=${p.login}")
    }

    fun clear(ctx: Context) = Prefs.of(ctx).edit().remove(KEY).apply()

    /** 当前 SSID 是否命中配置 */
    fun match(ctx: Context, ssid: String?): WifiProfile? {
        val p = load(ctx) ?: return null
        if (!p.autoLogin || p.login.isBlank() || p.password.isBlank()) return null
        if (p.matchAny) return p
        if (ssid != null && p.ssid.equals(ssid, ignoreCase = true)) return p
        return null
    }
}
