package com.zikai.qinghe.core

import android.content.Context
import android.util.Base64
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 钉钉自定义机器人 Webhook 推送（无第三方依赖）。
 *
 * 配置存在应用私有 Prefs（Webhook 与加签密钥都经 AndroidKeyStore 加密）：
 *  - dingtalk_webhook
 *  - dingtalk_secret（可选，安全设置选「加签」时填）
 * 消息为 text 类型，固定以「OneUI轻盒」开头（关键词安全设置可填「轻盒」）。
 * 发送失败（无网络 / HTTP 错误 / errcode≠0）会留一条挂起消息，之后由 SipGuard 的下一次自检重试补发。
 */
object DingTalk {

    private const val TAG = "ding"
    private const val KEY_URL = "dingtalk_webhook"
    private const val KEY_SECRET = "dingtalk_secret"
    private const val KEY_PENDING = "dingtalk_pending"
    private const val PREFIX = "OneUI轻盒"
    private val lock = Any()

    fun webhookUrl(ctx: Context): String {
        val enc = Prefs.of(ctx).getString(KEY_URL, "").orEmpty()
        return if (enc.isEmpty()) "" else Secrets.decrypt(enc)
    }

    fun secret(ctx: Context): String {
        val enc = Prefs.of(ctx).getString(KEY_SECRET, "").orEmpty()
        return if (enc.isEmpty()) "" else Secrets.decrypt(enc)
    }

    fun isConfigured(ctx: Context): Boolean = webhookUrl(ctx).startsWith("http")

    fun save(ctx: Context, url: String, secret: String) {
        val prefs = Prefs.of(ctx).edit()
        if (url.isBlank()) {
            prefs.remove(KEY_URL).remove(KEY_SECRET)
        } else {
            prefs.putString(KEY_URL, Secrets.encrypt(url.trim()))
            prefs.putString(KEY_SECRET, if (secret.isBlank()) "" else Secrets.encrypt(secret.trim()))
        }
        prefs.apply()
        Logs.i(TAG, if (url.isBlank()) "已清除钉钉机器人配置" else "已保存钉钉机器人配置")
    }

    fun nowText(): String =
        SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())

    fun message(lines: List<String>): String = "$PREFIX ${lines.joinToString("\n")}"

    /** 异步推送；失败时留一条挂起消息等下次自检补发。未配置则直接忽略。 */
    fun notifyAsync(ctx: Context, content: String) {
        val app = ctx.applicationContext
        if (!isConfigured(app)) return
        Thread {
            synchronized(lock) {
                val ok = runCatching { sendNow(app, content) }.getOrDefault(false)
                val prefs = Prefs.of(app)
                if (ok) {
                    prefs.edit().remove(KEY_PENDING).apply()
                } else {
                    // 告警内容本身是完整状态快照，只留最新一条即可
                    prefs.edit().putString(KEY_PENDING, content).apply()
                }
            }
        }.start()
    }

    /** 补发上一次失败的挂起消息（每个 60 秒自检周期调用一次；仍失败就继续等） */
    fun retryPendingAsync(ctx: Context) {
        val app = ctx.applicationContext
        if (!isConfigured(app)) return
        val pending = Prefs.of(app).getString(KEY_PENDING, "").orEmpty()
        if (pending.isEmpty()) return
        Thread {
            synchronized(lock) {
                val cur = Prefs.of(app).getString(KEY_PENDING, "").orEmpty()
                if (cur.isNotEmpty() && runCatching { sendNow(app, cur) }.getOrDefault(false)) {
                    Prefs.of(app).edit().remove(KEY_PENDING).apply()
                    Logs.i(TAG, "挂起告警补发成功")
                }
            }
        }.start()
    }

    /** 同步发送一条文本消息（必须在后台线程调用），成功返回 true */
    fun sendNow(ctx: Context, content: String): Boolean {
        val url = webhookUrl(ctx)
        if (!url.startsWith("http")) {
            Logs.w(TAG, "未配置 Webhook，无法推送")
            return false
        }
        val secret = secret(ctx)
        val finalUrl = if (secret.isNotEmpty()) signUrl(url, secret) else url
        val body = "{\"msgtype\":\"text\",\"text\":{\"content\":${jsonString(content)}}}"
        val conn = (URL(finalUrl).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 8000
            readTimeout = 8000
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        try {
            conn.outputStream.use { it.write(body.toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val resp = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader()?.use { it.readText() }.orEmpty()
            val ok = code in 200..299 && Regex("\"errcode\"\\s*:\\s*0\\b").containsMatchIn(resp)
            if (ok) {
                Logs.i(TAG, "钉钉推送成功")
            } else {
                Logs.w(TAG, "钉钉推送失败 HTTP $code ${resp.take(160).replace("\n", " ")}")
            }
            return ok
        } finally {
            conn.disconnect()
        }
    }

    /** 钉钉加签：URL 追加 timestamp 与 sign（HmacSHA256 + Base64 + URL 编码） */
    private fun signUrl(url: String, secret: String): String {
        val ts = System.currentTimeMillis().toString()
        val mac = Mac.getInstance("HmacSHA256").apply {
            init(SecretKeySpec(secret.toByteArray(Charsets.UTF_8), "HmacSHA256"))
        }
        val sign = Base64.encodeToString(
            mac.doFinal("$ts\n$secret".toByteArray(Charsets.UTF_8)), Base64.NO_WRAP
        )
        val sep = if (url.contains("?")) "&" else "?"
        return "$url${sep}timestamp=$ts&sign=${URLEncoder.encode(sign, "UTF-8")}"
    }

    private fun jsonString(s: String): String = buildString {
        append('"')
        for (ch in s) {
            when (ch) {
                '"' -> append("\\\"")
                '\\' -> append("\\\\")
                '\n' -> append("\\n")
                '\r' -> append("\\r")
                '\t' -> append("\\t")
                else -> if (ch < ' ') append(String.format("\\u%04x", ch.code)) else append(ch)
            }
        }
        append('"')
    }
}
