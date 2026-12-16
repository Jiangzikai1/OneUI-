package com.zikai.qinghe.features.wifi

import android.content.Context
import android.net.wifi.WifiManager
import android.net.wifi.WifiNetworkSuggestion
import android.os.Build
import com.zikai.qinghe.core.Logs
import com.zikai.qinghe.core.Prefs
import com.zikai.qinghe.core.RootShell

/**
 * 把轻盒里保存的 WiFi（含只需要 WiFi 密码、没有门户的家庭网络）登记成系统「建议网络」。
 *
 * Android 10+ 普通应用不能再用 addNetwork，但 WifiNetworkSuggestion 是官方通道：
 * 登记后系统会自动连接范围内匹配的 SSID（WPA2/WPA3-PSK 用保存的密码，开放网络直接连）。
 * 首次需要用户同意；有 root 时直接用 `cmd wifi network-suggestions-set-user-approved`
 * 替用户批准，实现真正的无人值守。
 */
object WifiSuggester {

    private const val TAG = "wifi"
    private const val KEY_SIG = "wifi_suggestion_sig_v2"
    private const val KEY_APPROVED = "wifi_suggestion_approved"

    private fun wm(ctx: Context): WifiManager? =
        ctx.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager

    private fun build(a: WifiAccount): WifiNetworkSuggestion? {
        if (a.ssid.isBlank()) return null
        return runCatching {
            val b = WifiNetworkSuggestion.Builder().setSsid(a.ssid)
            // WPA2/WPA3 密码合法长度为 8~63；门户账号里的「密码」经常是门户登录口令
            // （比如开放热点 6 位口令），不能当 WiFi PSK 用，这种按开放网络去连。
            val pwd = a.password
            if (a.security == "open") {
                // 开放热点，无密码
            } else if (pwd.length in 8..63) {
                b.setWpa2Passphrase(pwd)
            } else if (pwd.isNotBlank()) {
                Logs.i(TAG, "${a.ssid} 的密码长度 ${pwd.length} 非 WiFi PSK，按门户开放网络登记")
            } else {
                return null
            }
            b.build()
        }.onFailure { Logs.w(TAG, "生成建议网络失败 ${a.ssid}: ${it.message}") }.getOrNull()
    }

    /** 当前保存的、可以拿来连网的条目（有 SSID，开放网络或带密码） */
    fun candidates(ctx: Context): List<WifiAccount> =
        WifiAccounts.loadAll(ctx).filter {
            it.ssid.isNotBlank() && (it.security == "open" || it.password.isNotBlank())
        }

    /**
     * 同步系统里的建议网络列表。账号增删改后调用（force=true 强制重建）。
     * @return 是否有可用建议网络
     */
    fun sync(ctx: Context, force: Boolean = false): Boolean {
        val manager = wm(ctx) ?: return false
        val accounts = candidates(ctx)
        val desired = accounts.mapNotNull { build(it) }
        val prefs = Prefs.of(ctx)
        val sig = accounts.joinToString(";") {
            "${it.key}|${it.security}|${it.password.hashCode()}"
        }

        val existing: List<WifiNetworkSuggestion> =
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                runCatching { manager.networkSuggestions }.getOrNull().orEmpty()
            } else {
                emptyList()
            }

        // 已登记、已批准且账号没变化：不重复折腾
        if (!force && desired.isNotEmpty() && existing.isNotEmpty() &&
            sig == prefs.getString(KEY_SIG, null) && prefs.getBoolean(KEY_APPROVED, false)
        ) {
            return true
        }

        Logs.i(TAG, "建议网络同步：账号 ${accounts.size} 条，目标 ${desired.size} 条，已有 ${existing.size} 条")

        var ok = true
        runCatching {
            if (existing.isNotEmpty()) manager.removeNetworkSuggestions(existing)
            if (desired.isNotEmpty()) {
                val status = manager.addNetworkSuggestions(desired)
                Logs.i(TAG, "已登记 ${desired.size} 个建议网络 status=$status")
                ok = status == 0 || status == 3
                if (!ok && RootShell.isAvailable()) {
                    // 某些系统要求先拒绝/批准后重试
                    RootShell.exec("cmd wifi network-suggestions-set-user-approved ${ctx.packageName} yes")
                    val retry = manager.addNetworkSuggestions(desired)
                    Logs.i(TAG, "重试登记建议网络 status=$retry")
                    ok = retry == 0 || retry == 3
                }
            }
        }.onFailure {
            ok = false
            Logs.w(TAG, "同步建议网络失败: ${it.message}")
        }

        if (ok && desired.isNotEmpty()) {
            // 建议网络必须已登记在系统里，批准命令才会被记住
            if (RootShell.isAvailable()) {
                RootShell.exec("cmd wifi network-suggestions-set-user-approved ${ctx.packageName} yes")
                val approved = RootShell.exec(
                    "cmd wifi network-suggestions-has-user-approved ${ctx.packageName}"
                ).trim()
                Logs.i(TAG, "建议网络用户批准=${approved.ifEmpty { "?" }}")
                if (approved.contains("true", ignoreCase = true)) {
                    prefs.edit().putBoolean(KEY_APPROVED, true).apply()
                }
            }
            prefs.edit().putString(KEY_SIG, sig).apply()
        }
        return ok && desired.isNotEmpty()
    }

    /** 总开关关闭时撤掉本应用登记的建议网络（不影响系统自己保存的网络） */
    fun clear(ctx: Context) {
        val manager = wm(ctx) ?: return
        runCatching {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val existing = manager.networkSuggestions
                if (existing.isNotEmpty()) manager.removeNetworkSuggestions(existing)
            }
        }.onFailure { Logs.w(TAG, "清除建议网络失败: ${it.message}") }
        Prefs.of(ctx).edit().remove(KEY_SIG).apply()
    }
}
