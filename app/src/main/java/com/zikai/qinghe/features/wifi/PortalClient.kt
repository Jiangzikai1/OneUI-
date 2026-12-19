package com.zikai.qinghe.features.wifi

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import com.zikai.qinghe.core.Logs
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.SecureRandom
import javax.net.ssl.HostnameVerifier
import javax.net.ssl.HttpsURLConnection
import javax.net.ssl.SSLContext
import javax.net.ssl.SSLSocketFactory
import javax.net.ssl.X509TrustManager
import java.security.cert.X509Certificate
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * 校园/酒店网页认证（captive portal）自动登录客户端。
 *
 * 通用流程：
 *  1. 判断系统是否已联网（NET_CAPABILITY_VALIDATED）；
 *  2. 未联网则用网关首页 + generate_204 探测拿到门户地址（点击 WiFi 自动获取 URL 的实现点）；
 *  3. 解析门户登录表单（字段名做启发式匹配，兼容 txtLogin/txtPasswd、username/password 等）；
 *  4. 带上 Cookie POST 表单，用 X-Auth-State / 页面特征 / 二次探测三重判定成功；
 *  5. 全程 bindProcessToNetwork 到 WiFi，避免请求走流量卡。
 */
class PortalClient(private val ctx: Context) {

    data class Step(val text: String)

    /**
     * @param portalSeen 本次探测是否**确实**看到门户特征：
     *   true = 确实有门户（302 到登录页 / 认出登录表单）；
     *   false = 明确没有门户（网关返回正常页面 / generate_204 是 204）；
     *   null = 没探测或无法判断（快检、全部探测失败）。
     */
    data class Probe(
        val online: Boolean,
        val portalUrl: String?,
        val gateway: String?,
        val steps: List<Step>,
        val portalSeen: Boolean? = null
    ) {
        fun trail(): String = steps.joinToString("\n") { "· ${it.text}" }
    }

    data class Result(val ok: Boolean, val message: String, val detail: String = "")

    private data class Resp(
        val code: Int,
        val headers: Map<String, String>,
        val setCookies: List<String>,
        val location: String?,
        val body: String
    )

    private data class FormInfo(
        val action: String?,
        val fields: LinkedHashMap<String, String>,
        val userField: String?,
        val pwdField: String?
    )

    private val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE) as ConnectivityManager

    /** 极简 Cookie 罐：host -> name=value，够用且不依赖 WebView。 */
    private val cookieJar = HashMap<String, LinkedHashMap<String, String>>()

    // ---------------- 对外接口 ----------------

    suspend fun detect(network: Network? = null, quick: Boolean = false): Probe = withContext(Dispatchers.IO) {
        bindWifi(network) { detectBlocking(network, quick) }
    }

    suspend fun login(
        network: Network? = null,
        probe: Probe? = null,
        account: WifiAccount? = null
    ): Result = withContext(Dispatchers.IO) {
        bindWifi(network) { loginBlocking(network, probe, account) }
    }

    suspend fun logout(network: Network? = null): Result = withContext(Dispatchers.IO) {
        bindWifi(network) { logoutBlocking(network) }
    }

    // ---------------- 核心实现 ----------------

    private inline fun <T> bindWifi(network: Network?, block: () -> T): T {
        val prev = cm.boundNetworkForProcess
        val target = network ?: NetUtil.wifiNetwork(cm)
        if (target != null) runCatching { cm.bindProcessToNetwork(target) }
        try {
            return block()
        } finally {
            runCatching { cm.bindProcessToNetwork(prev) }
        }
    }

    private fun detectBlocking(network: Network?, quick: Boolean = false): Probe {
        val steps = ArrayList<Step>()
        val effective = network ?: NetUtil.wifiNetwork(cm)
        val gw = effective?.let { NetUtil.gateway(cm, it) }
        steps.add(Step("网关 ${gw ?: "未知"}"))

        if (effective != null) {
            val caps = cm.getNetworkCapabilities(effective)
            val validated = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED) == true
            val captive = caps?.hasCapability(NetworkCapabilities.NET_CAPABILITY_CAPTIVE_PORTAL) == true
            steps.add(Step("系统判定 validated=$validated captive=$captive"))
            // 注意：门户下线后系统可能仍短暂标记 VALIDATED，因此 quick 模式才允许直接返回
            if (quick && validated && !captive) return Probe(true, null, gw, steps, portalSeen = null)
        }

        // 1) 网关首页通常直接 302 到门户
        if (gw != null) {
            val gwUrl = "http://$gw/"
            val r = http(gwUrl, follow = false, timeoutMs = 4000)
            if (r != null) {
                steps.add(Step("GET $gwUrl -> ${r.code}"))
                val loc = r.location
                if (r.code in 300..399 && !loc.isNullOrBlank()) {
                    val target = resolve(gwUrl, loc)
                    // 302 的目标在“已登录”和“未登录”时可能相同，必须看内容才能判定
                    val page = http(target, follow = true, timeoutMs = 4000)
                    if (page != null && isOnlinePage(page.body)) {
                        steps.add(Step("门户页显示已在线"))
                        return Probe(true, null, gw, steps, portalSeen = true)
                    }
                    return Probe(false, target, gw, steps, portalSeen = true)
                }
                if (r.code in 200..299 && looksLikePortal(r.body)) {
                    return Probe(false, gwUrl, gw, steps, portalSeen = true)
                }
                if (r.code in 200..299) {
                    // 网关直接给正常页面：这个网络没有门户，可以记下来少打扰
                    return Probe(true, null, gw, steps, portalSeen = false)
                }
            } else {
                steps.add(Step("网关首页不可达"))
            }
        }

        // 2) 标准 generate_204 探测
        for (p in PROBES) {
            val r = http(p, follow = false, timeoutMs = 4000) ?: continue
            steps.add(Step("GET $p -> ${r.code}"))
            val loc = r.location
            when {
                r.code == 204 -> return Probe(true, null, gw, steps, portalSeen = false)
                r.code in 300..399 && !loc.isNullOrBlank() ->
                    return Probe(false, resolve(p, loc), gw, steps, portalSeen = true)
                r.code in 200..299 && looksLikePortal(r.body) ->
                    return Probe(false, p, gw, steps, portalSeen = true)
                r.code in 200..299 -> return Probe(true, null, gw, steps, portalSeen = false)
            }
        }

        steps.add(Step("所有探测均失败，按“需要登录”处理"))
        return Probe(false, gw?.let { "http://$it/" }, gw, steps, portalSeen = null)
    }

    private fun loginBlocking(
        network: Network?,
        probeArg: Probe? = null,
        accountArg: WifiAccount? = null
    ): Result {
        // 优先用调用方按 SSID 选好的那套账号；兜底再按当前 SSID 匹配一次
        val account = accountArg ?: WifiAccounts.match(ctx, NetUtil.ssid(ctx))
            ?: return Result(false, "这套 WiFi 还没保存账号")
        if (account.login.isBlank() || account.password.isBlank()) {
            return Result(false, "账号或密码为空")
        }

        val probe = probeArg ?: detectBlocking(network)
        if (probe.online) return Result(true, "当前已可联网，无需登录", probe.trail())

        val candidates = LinkedHashSet<String>()
        probe.portalUrl?.let { candidates.add(it) }
        probe.gateway?.let {
            candidates.add("http://$it/portal/login.html")
            candidates.add("http://$it/")
        }
        if (candidates.isEmpty()) return Result(false, "未能定位认证门户", probe.trail())

        val trail = StringBuilder()
        var form: FormInfo? = null
        var base: String? = null

        for (c in candidates) {
            val page = http(c, follow = true, timeoutMs = 6000)
            if (page == null) {
                trail.append("GET $c 失败\n")
                continue
            }
            trail.append("GET $c -> ${page.code}, ${page.body.length}B\n")
            if (isOnlinePage(page.body)) return Result(true, "门户显示已在线", trail.toString())
            val f = parseForm(page.body)
            if (f != null) {
                form = f
                base = c
                break
            }
        }

        if (form == null || base == null) {
            return Result(false, "没找到登录表单（门户结构可能已改版）", trail.toString() + probe.trail())
        }

        val userField = form.userField ?: "txtLogin"
        val pwdField = form.pwdField ?: "txtPasswd"
        val action = resolve(base, form.action)

        val fields = form.fields
        fields[userField] = account.login
        fields[pwdField] = account.password
        if (fields.containsKey("chkRemember")) fields["chkRemember"] = "1"
        if (fields.containsKey("btnLogin")) fields["btnLogin"] = "Login"
        if (fields.containsKey("reqCheck")) fields["reqCheck"] = "false"
        // 模板变量兜底（极少数情况门户会返回未渲染的 %requrl）
        for ((k, v) in fields.entries.toList()) {
            if (v.startsWith("%")) fields[k] = ""
        }

        trail.append("POST $action 字段=${fields.keys.joinToString(",")}\n")
        val post = http(action, method = "POST", form = encode(fields), follow = false, timeoutMs = 8000)
            ?: return Result(false, "登录请求失败（连接异常）", trail.toString())

        val state = post.headers["x-auth-state"]
        val bodyTrim = post.body.trim()
        val huaweiErr = Regex("ErrorMsg=([0-9A-Za-z]+)").find(bodyTrim)?.groupValues?.get(1)
        val huaweiOk = huaweiErr == null && (
            bodyTrim.contains("location=", true) || bodyTrim.contains("sid=", true)
            )
        trail.append("响应 HTTP ${post.code}, X-Auth-State=${state ?: "无"}, body=${bodyTrim.take(120)}\n")
        val ok = huaweiOk || state?.equals("true", true) == true ||
            isOnlinePage(post.body) || (huaweiErr == null && verifyOnline())
        val msg = when {
            ok -> "登录成功"
            huaweiErr != null -> "门户拒绝登录（ErrorMsg=$huaweiErr）"
            state != null -> "门户拒绝登录（X-Auth-State=$state）"
            else -> "登录失败（HTTP ${post.code}）"
        }
        return Result(ok, msg, trail.toString())
    }

    private fun logoutBlocking(network: Network?): Result {
        val effective = network ?: NetUtil.wifiNetwork(cm)
        val gw = effective?.let { NetUtil.gateway(cm, it) } ?: return Result(false, "未获取到网关")
        val page = http("http://$gw/portal/user-authen.php", follow = true, timeoutMs = 6000)
            ?: return Result(false, "门户页面打不开")
        val hash = Regex("user-authen\\.php\\?logout=([0-9a-fA-F]+)").find(page.body)?.groupValues?.get(1)
            ?: return Result(false, "未找到登出链接（当前可能未登录）")
        val r = http("http://$gw/portal/user-authen.php?logout=$hash", follow = true, timeoutMs = 6000)
            ?: return Result(false, "登出请求失败")
        val offline = !verifyOnline()
        return Result(offline, if (offline) "已登出" else "登出结果不确定（HTTP ${r.code}）")
    }

    // ---------------- HTTP ----------------

    private fun http(
        url: String,
        method: String = "GET",
        form: String? = null,
        follow: Boolean = false,
        timeoutMs: Int = 5000
    ): Resp? {
        var conn: HttpURLConnection? = null
        return try {
            val urlObj = URL(url)
            conn = (urlObj.openConnection() as HttpURLConnection)
            // 企业/酒店路由器门户常用自签名 HTTPS 证书（如华为 /simple/view/login.html）
            // 仅对局域网私有地址放行，公网仍校验证书
            if (conn is HttpsURLConnection && hostIsPrivate(urlObj.host)) {
                conn.sslSocketFactory = trustAllFactory
                conn.hostnameVerifier = HostnameVerifier { _, _ -> true }
            }
            conn.requestMethod = method
            conn.instanceFollowRedirects = follow
            conn.connectTimeout = timeoutMs
            conn.readTimeout = timeoutMs
            conn.useCaches = false
            conn.setRequestProperty("User-Agent", UA)
            conn.setRequestProperty("Accept", "text/html,application/xhtml+xml,*/*;q=0.8")
            conn.setRequestProperty("Accept-Language", "zh-CN,zh;q=0.9,en;q=0.8")
            cookieHeader(url)?.let { conn.setRequestProperty("Cookie", it) }
            if (form != null) {
                conn.doOutput = true
                conn.setRequestProperty("Content-Type", "application/x-www-form-urlencoded")
                conn.outputStream.use { it.write(form.toByteArray(Charsets.UTF_8)) }
            }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val body = stream?.bufferedReader()?.use { it.readText() }.orEmpty()
            val headers = HashMap<String, String>()
            conn.headerFields.forEach { (k, v) ->
                if (k != null && v != null) headers[k.lowercase()] = v.joinToString(", ")
            }
            val setCookies = conn.headerFields["Set-Cookie"].orEmpty()
            storeCookies(url, setCookies)
            Resp(code, headers, setCookies, conn.getHeaderField("Location"), body.take(200_000))
        } catch (e: Exception) {
            Logs.w("http", "$method $url -> ${e.javaClass.simpleName}: ${e.message}")
            null
        } finally {
            conn?.disconnect()
        }
    }

    // ---------------- 解析与工具 ----------------

    private fun parseForm(html: String): FormInfo? {
        parseHuaweiForm(html)?.let { return it }
        val formRegex = Regex("<form[^>]*>", RegexOption.IGNORE_CASE)
        val formTag = formRegex.findAll(html).firstOrNull { tag ->
            val block = html.substring(tag.range.last, minOf(html.length, tag.range.last + 4000))
            block.contains("password", true)
        }?.value ?: return null

        val start = html.indexOf(formTag)
        val end = html.indexOf("</form>", start).let { if (it < 0) html.length else it }
        val block = html.substring(start, end)

        val action = Regex("action\\s*=\\s*[\"']([^\"']*)[\"']", RegexOption.IGNORE_CASE)
            .find(formTag)?.groupValues?.get(1)

        val fields = LinkedHashMap<String, String>()
        var userField: String? = null
        var pwdField: String? = null

        Regex("<input[^>]*>", RegexOption.IGNORE_CASE).findAll(block).forEach { m ->
            val tag = m.value
            val name = attr(tag, "name") ?: return@forEach
            val id = attr(tag, "id") ?: ""
            val type = (attr(tag, "type") ?: "text").lowercase()
            val value = attr(tag, "value") ?: ""
            fields[name] = value
            val key = name.lowercase()
            if (type == "password" && pwdField == null) pwdField = name
            if (type != "password" && userField == null && (key in USER_KEYS || id.lowercase() in USER_KEYS)) {
                userField = name
            }
        }
        if (pwdField == null) {
            pwdField = fields.keys.firstOrNull { it.lowercase() in PWD_KEYS }
        }
        if (pwdField == null) return null
        return FormInfo(action, fields, userField, pwdField)
    }

    /**
     * 华为/华三 交换机型门户（HTTPS 自签 /simple/view/login.html）适配：
     * 页面没有 <form>，输入框只有 id=username/password（没有 name 属性），
     * 点登录由 JS 向 /login.cgi? POST `UserName=&Password=&Edition=0`；
     * 成功返回 `sid=...&location=...`，失败返回 `ErrorMsg=xxxx`。
     */
    private fun parseHuaweiForm(html: String): FormInfo? {
        val low = html.lowercase()
        if (!low.contains("loginweb") && !low.contains("login.cgi")) return null
        if (!Regex("id\\s*=\\s*[\"']username[\"']", RegexOption.IGNORE_CASE).containsMatchIn(html)) return null
        if (!Regex("id\\s*=\\s*[\"']password[\"']", RegexOption.IGNORE_CASE).containsMatchIn(html)) return null
        val fields = LinkedHashMap<String, String>()
        fields["UserName"] = ""
        fields["Password"] = ""
        fields["Edition"] = "0"
        return FormInfo("/login.cgi?_=1", fields, "UserName", "Password")
    }

    private fun attr(tag: String, name: String): String? =
        Regex("$name\\s*=\\s*[\"']([^\"']*)[\"']", RegexOption.IGNORE_CASE)
            .find(tag)?.groupValues?.get(1)

    private fun looksLikePortal(body: String): Boolean {
        if (body.isBlank()) return false
        val b = body.lowercase()
        return b.contains("txtlogin") || b.contains("please login") ||
            b.contains("user-authen") || (b.contains("<form") && b.contains("password")) ||
            (b.contains("loginweb") && b.contains("type=\"password\""))
    }

    private fun isOnlinePage(body: String): Boolean {
        if (body.isBlank()) return false
        val b = body.lowercase()
        return b.contains("currently online") || b.contains("您目前在线") ||
            (b.contains("logout=") && !b.contains("txtpasswd"))
    }

    private fun verifyOnline(): Boolean {
        for (p in PROBES) {
            val r = http(p, follow = false, timeoutMs = 4000) ?: continue
            if (r.code == 204) return true
            if (r.code in 200..299) return true
        }
        return false
    }

    private fun resolve(base: String, ref: String?): String {
        if (ref.isNullOrBlank()) return base
        if (ref.startsWith("http://", true) || ref.startsWith("https://", true)) return ref
        val b = runCatching { URL(base) }.getOrNull() ?: return base
        val origin = "${b.protocol}://${b.authority}"
        return if (ref.startsWith("/")) {
            origin + ref
        } else {
            val dir = b.path.substringBeforeLast('/', "")
            "$origin$dir/$ref"
        }
    }

    private fun encode(map: Map<String, String>): String =
        map.entries.joinToString("&") { (k, v) ->
            "${URLEncoder.encode(k, "UTF-8")}=${URLEncoder.encode(v, "UTF-8")}"
        }

    companion object {
        private const val UA =
            "Mozilla/5.0 (Linux; Android 14; Tablet) AppleWebKit/537.36 (KHTML, like Gecko) " +
                "Chrome/124.0.0.0 Safari/537.36"

        private val PROBES = listOf(
            "http://connectivitycheck.gstatic.com/generate_204",
            "http://connect.rom.miui.com/generate_204",
            "http://wifi.vivo.com.cn/generate_204",
            "http://www.baidu.com/robots.txt"
        )

        private val USER_KEYS = setOf(
            "txtlogin", "username", "user", "userid", "account", "login", "loginname", "name", "user_name"
        )
        private val PWD_KEYS = setOf(
            "txtpasswd", "password", "passwd", "pwd", "pass", "userpwd"
        )
    }

    private fun hostIsPrivate(host: String): Boolean {
        val h = host.lowercase().trim('[', ']')
        if (h == "localhost" || h == "::1") return true
        val p = h.split(".")
        if (p.size == 4) {
            val a = p[0].toIntOrNull() ?: return false
            val b = p[1].toIntOrNull() ?: return false
            return a == 10 || a == 127 || (a == 172 && b in 16..31) ||
                (a == 192 && b == 168) || (a == 169 && b == 254)
        }
        return h.contains(":")
    }

    private val trustAllFactory: SSLSocketFactory by lazy {
        val ctx = SSLContext.getInstance("TLS")
        ctx.init(null, arrayOf(object : X509TrustManager {
            override fun checkClientTrusted(chain: Array<X509Certificate>?, authType: String?) {}
            override fun checkServerTrusted(chain: Array<X509Certificate>?, authType: String?) {}
            override fun getAcceptedIssuers(): Array<X509Certificate> = emptyArray()
        }), SecureRandom())
        ctx.socketFactory
    }

    private fun hostOf(url: String): String =
        runCatching { URL(url).authority }.getOrDefault("")

    private fun cookieHeader(url: String): String? {
        val jar = cookieJar[hostOf(url)] ?: return null
        if (jar.isEmpty()) return null
        return jar.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    private fun storeCookies(url: String, setCookies: List<String>) {
        if (setCookies.isEmpty()) return
        val jar = cookieJar.getOrPut(hostOf(url)) { LinkedHashMap() }
        setCookies.forEach { raw ->
            val pair = raw.substringBefore(';')
            val idx = pair.indexOf('=')
            if (idx > 0) {
                val name = pair.substring(0, idx).trim()
                val value = pair.substring(idx + 1).trim()
                if (name.isNotEmpty()) jar[name] = value
            }
        }
    }
}
