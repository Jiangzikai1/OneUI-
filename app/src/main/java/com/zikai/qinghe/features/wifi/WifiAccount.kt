package com.zikai.qinghe.features.wifi

import android.content.Context
import com.zikai.qinghe.core.Logs
import com.zikai.qinghe.core.Prefs
import com.zikai.qinghe.core.RootShell
import com.zikai.qinghe.core.Secrets
import org.json.JSONArray
import org.json.JSONObject

/**
 * 一套 WiFi 账号。按 SSID 绑定，公司一套、宿舍一套，互不干扰。
 *
 * 与 v1 的区别：v1 只有一份配置，要么绑一个 SSID、要么"匹配任意门户"。
 * 一旦要在公司（开放网络）和宿舍（apex 门户）之间来回切，单份配置就不够用了
 * —— 每次换网都得手动改账号，还不能自动连接。
 */
data class WifiAccount(
    val ssid: String = "",
    val login: String = "",
    val password: String = "",
    /** 开放网络为 "open"，其余为 "wpa2"（连网时用） */
    val security: String = "wpa2",
    val autoLogin: Boolean = true,
    /** 需要 root：不在线时主动把手机连上这个网络 */
    val autoConnect: Boolean = false
) {
    val key: String get() = ssid.trim().lowercase()

    /** 能不能登录：开关开着且账号密码齐全 */
    val ready: Boolean get() = autoLogin && login.isNotBlank() && password.isNotBlank()

    /** 开放网络不需要密码 */
    val needsPassword: Boolean get() = security != "open"
}

object WifiAccounts {

    private const val KEY_V2 = "wifi_accounts_v2"
    private const val KEY_V1 = "wifi_profile_v1"

    fun loadAll(ctx: Context): List<WifiAccount> {
        migrateIfNeeded(ctx)
        val raw = Prefs.of(ctx).getString(KEY_V2, null) ?: return emptyList()
        return runCatching {
            val arr = JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val o = arr.optJSONObject(i) ?: return@mapNotNull null
                WifiAccount(
                    ssid = o.optString("ssid"),
                    login = o.optString("login"),
                    password = Secrets.decrypt(o.optString("password")),
                    security = o.optString("security", "wpa2"),
                    autoLogin = o.optBoolean("autoLogin", true),
                    autoConnect = o.optBoolean("autoConnect", false)
                )
            }
        }.getOrElse {
            Logs.w("accounts", "读取账号列表失败: ${it.message}")
            emptyList()
        }
    }

    fun saveAll(ctx: Context, list: List<WifiAccount>) {
        val arr = JSONArray()
        list.forEach { a ->
            arr.put(
                JSONObject()
                    .put("ssid", a.ssid)
                    .put("login", a.login)
                    .put("password", Secrets.encrypt(a.password))
                    .put("security", a.security)
                    .put("autoLogin", a.autoLogin)
                    .put("autoConnect", a.autoConnect)
            )
        }
        // 用 commit 而不是 apply：账号是低频写入，但必须立刻落盘 ——
        // 之前用 apply 时，进程被强制停止会丢掉刚存的配置，表现就是"存了但没了"
        Prefs.of(ctx).edit().putString(KEY_V2, arr.toString()).commit()
        Logs.i("accounts", "已保存 ${list.size} 套 WiFi 账号")
    }

    /** 新增或按 SSID 覆盖 */
    fun upsert(ctx: Context, account: WifiAccount): List<WifiAccount> {
        val list = loadAll(ctx).toMutableList()
        val idx = list.indexOfFirst { it.key == account.key }
        if (idx >= 0) list[idx] = account else list.add(account)
        saveAll(ctx, list)
        return list
    }

    fun remove(ctx: Context, key: String): List<WifiAccount> {
        val list = loadAll(ctx).filterNot { it.key == key }
        saveAll(ctx, list)
        return list
    }

    /**
     * 找当前 SSID 对应的账号。
     * 先精确匹配 SSID；没命中再看有没有"兜底"条目（ssid 留空的），兼容从 v1 迁过来的通用配置。
     */
    fun match(ctx: Context, ssid: String?): WifiAccount? {
        val all = loadAll(ctx)
        if (ssid.isNullOrBlank()) return all.firstOrNull { it.ssid.isBlank() && it.ready }
        all.firstOrNull { it.key == ssid.trim().lowercase() && it.ready }?.let { return it }
        return all.firstOrNull { it.ssid.isBlank() && it.ready }
    }

    /**
     * 需要在后台主动去连的网络。
     * 总开关打开期间对所有已保存的网络生效：只要填了 SSID，开放网络或带密码（家庭 WiFi 密码）就自动连，
     * 不再依赖单条账号的 autoConnect 开关（历史数据兼容）。
     */
    fun autoConnectTargets(ctx: Context): List<WifiAccount> =
        loadAll(ctx).filter {
            it.ssid.isNotBlank() && (it.security == "open" || it.password.isNotBlank())
        }

    /** 按 SSID 找已保存条目（不要求 ready，包含仅 WiFi 密码 / 导入的网络） */
    fun findBySsid(ctx: Context, ssid: String?): WifiAccount? {
        if (ssid.isNullOrBlank()) return null
        return loadAll(ctx).firstOrNull { it.key == ssid.trim().lowercase() }
    }

    /**
     * 把系统里保存过（连接过）的 WiFi 备份进本应用账号（需 root 读系统 WiFi 配置）。
     *
     * 目的：系统 WiFi 配置在重启或极端情况下丢失时，应用自己还留着 SSID + 密码，
     * 可以通过建议网络 / `cmd wifi connect-network` 重新连上。
     * 只新增没有的 SSID，或给已有但缺密码的条目补上密码；
     * 已有账号的登录账号、密码、安全类型一律不覆盖（避免冲掉门户账号）。
     *
     * @return 新增或补全的条数
     */
    fun syncFromSystem(ctx: Context): Int {
        if (!RootShell.isAvailable()) return 0
        val xml = RootShell.exec(
            "for f in /data/misc/apexdata/com.android.wifi/WifiConfigStore.xml /data/misc/wifi/WifiConfigStore.xml; " +
                "do [ -f \"\$f\" ] && cat \"\$f\" && break; done",
            timeoutSec = 15
        )
        if (xml.isBlank()) return 0
        val imported = parseSystemNetworks(xml)
        if (imported.isEmpty()) return 0
        val list = loadAll(ctx).toMutableList()
        var changed = 0
        imported.forEach { imp ->
            val idx = list.indexOfFirst { it.key == imp.key }
            if (idx < 0) {
                list.add(imp)
                changed++
            } else {
                val cur = list[idx]
                if (cur.password.isBlank() && imp.password.isNotBlank() && cur.security != "open") {
                    list[idx] = cur.copy(password = imp.password, security = imp.security)
                    changed++
                }
            }
        }
        if (changed > 0) {
            saveAll(ctx, list)
            Logs.i("accounts", "已从系统备份 $changed 个连接过的 WiFi（含密码）")
        }
        return changed
    }

    /** 解析系统 WifiConfigStore.xml：同一 SSID 多个配置时优先带密码的，其次开放网络 */
    private fun parseSystemNetworks(xml: String): List<WifiAccount> {
        val best = LinkedHashMap<String, WifiAccount>()
        val netRe = Regex("<Network>([\\s\\S]*?)</Network>")
        val ssidRe = Regex("<string name=\"SSID\">([^<]*)</string>")
        val pskRe = Regex("<string name=\"PreSharedKey\">([^<]*)</string>")
        val secRe = Regex("<int name=\"SecurityType\" value=\"(\\d+)\" />\\s*<boolean name=\"IsEnabled\" value=\"true\"")
        netRe.findAll(xml).forEach { m ->
            val block = m.groupValues[1]
            if (!block.contains("<WifiConfiguration>")) return@forEach
            val ssidRaw = ssidRe.find(block)?.groupValues?.get(1) ?: return@forEach
            val ssid = wifiString(ssidRaw).trim()
            if (ssid.isEmpty()) return@forEach
            val psk = pskRe.find(block)?.groupValues?.get(1)?.let { wifiString(it) }
                ?.takeIf { it.length in 8..63 }
            val secTypes = secRe.findAll(block).mapNotNull { it.groupValues[1].toIntOrNull() }.toSet()
            val open = 0 in secTypes
            val candidate = when {
                psk != null -> WifiAccount(
                    ssid = ssid, password = psk, security = "wpa2",
                    autoLogin = true, autoConnect = true
                )
                open -> WifiAccount(
                    ssid = ssid, password = "", security = "open",
                    autoLogin = true, autoConnect = true
                )
                else -> return@forEach
            }
            val old = best[candidate.key]
            if (old == null || (old.password.isBlank() && candidate.password.isNotBlank())) {
                best[candidate.key] = candidate
            }
        }
        return best.values.toList()
    }

    /** WifiConfiguration 的字符串是「XML 转义 + 外层引号 + 反斜杠转义」 */
    private fun wifiString(raw: String): String {
        var s = decodeXml(raw).trim()
        if (s.length >= 2 && s.startsWith("\"") && s.endsWith("\"")) {
            s = s.substring(1, s.length - 1)
            val sb = StringBuilder(s.length)
            var i = 0
            while (i < s.length) {
                val c = s[i]
                if (c == '\\' && i + 1 < s.length) {
                    sb.append(s[i + 1]); i += 2
                } else {
                    sb.append(c); i++
                }
            }
            s = sb.toString()
        }
        return s
    }

    private fun decodeXml(s: String): String {
        if (!s.contains('&')) return s
        val sb = StringBuilder(s.length)
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '&') {
                val end = s.indexOf(';', i)
                if (end > i && end - i <= 10) {
                    val ent = s.substring(i + 1, end)
                    val rep = when {
                        ent == "quot" -> "\""
                        ent == "amp" -> "&"
                        ent == "lt" -> "<"
                        ent == "gt" -> ">"
                        ent == "apos" -> "'"
                        ent.startsWith("#x") || ent.startsWith("#X") ->
                            ent.substring(2).toIntOrNull(16)?.let { String(Character.toChars(it)) }
                        ent.startsWith("#") ->
                            ent.substring(1).toIntOrNull()?.let { String(Character.toChars(it)) }
                        else -> null
                    }
                    if (rep != null) {
                        sb.append(rep); i = end + 1; continue
                    }
                }
            }
            sb.append(c); i++
        }
        return sb.toString()
    }

    // ---------------- v1 迁移 ----------------

    private fun migrateIfNeeded(ctx: Context) {
        val prefs = Prefs.of(ctx)
        if (prefs.contains(KEY_V2)) return
        val raw = prefs.getString(KEY_V1, null) ?: return
        runCatching {
            val o = JSONObject(raw)
            val ssid = o.optString("ssid", "")
            val list = listOf(
                WifiAccount(
                    ssid = ssid,
                    login = o.optString("login", ""),
                    password = Secrets.decrypt(o.optString("password", "")),
                    security = "wpa2",
                    autoLogin = o.optBoolean("autoLogin", true),
                    autoConnect = false
                )
            )
            saveAll(ctx, list)
            Logs.i("accounts", "已从 v1 迁移 1 套账号（ssid=${ssid.ifBlank { "任意" }}）")
        }.onFailure { Logs.w("accounts", "迁移 v1 配置失败: ${it.message}") }
    }
}
