package com.zikai.qinghe.core

import android.content.Context
import android.util.Base64
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import javax.crypto.Mac
import javax.crypto.spec.SecretKeySpec

/**
 * 钉钉自定义机器人 Webhook 推送（无第三方依赖）。
 *
 * 配置存在应用私有 Prefs（Webhook 与加签密钥都经 AndroidKeyStore 加密）：
 *  - dingtalk_webhook
 *  - dingtalk_secret（可选，安全设置选「加签」时填）
 * 消息为 markdown 类型：标题固定「OneUI轻盒(机型)」并加粗（### 标题），
 * 正文为 当前电量 / 状态 / SIP 三行（安全设置关键词填「SIP」）。
 * 发送失败（无网络 / HTTP 错误 / errcode≠0）会留一条挂起消息（记失败时间），之后由 SipGuard
 * 的下一次自检重试补发；超过 30 分钟仍未发出去的挂起消息直接丢弃，避免网络恢复后补发过期告警。
 */
object DingTalk {

    private const val TAG = "ding"
    private const val KEY_URL = "dingtalk_webhook"
    private const val KEY_SECRET = "dingtalk_secret"
    private const val KEY_PENDING = "dingtalk_pending"
    private const val KEY_PENDING_AT = "dingtalk_pending_at"
    /** 挂起消息最长保留时间；超过就丢弃，避免补发很久以前的过期状态 */
    private const val PENDING_TTL_MS = 30 * 60_000L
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

    /** 异步推送；失败时留一条挂起消息等下次自检补发。未配置则直接忽略。 */
    fun notifyAsync(ctx: Context, content: String) {
        val app = ctx.applicationContext
        if (!isConfigured(app)) return
        Thread {
            synchronized(lock) {
                val ok = runCatching { sendNow(app, content) }.getOrDefault(false)
                if (ok) {
                    clearPending(app)
                } else {
                    // 告警内容本身是完整状态快照，只留最新一条即可；记下失败时间用于过期判断
                    Prefs.of(app).edit()
                        .putString(KEY_PENDING, content)
                        .putLong(KEY_PENDING_AT, System.currentTimeMillis())
                        .apply()
                }
            }
        }.start()
    }

    fun hasPending(ctx: Context): Boolean =
        Prefs.of(ctx).getString(KEY_PENDING, "").orEmpty().isNotEmpty()

    fun clearPending(ctx: Context) {
        Prefs.of(ctx).edit().remove(KEY_PENDING).remove(KEY_PENDING_AT).apply()
    }

    /** 补发上一次失败的挂起消息（每个 60 秒自检周期调用一次；过期或仍失败就等下次/丢弃） */
    fun retryPendingAsync(ctx: Context) {
        val app = ctx.applicationContext
        if (!isConfigured(app)) return
        val pending = Prefs.of(app).getString(KEY_PENDING, "").orEmpty()
        if (pending.isEmpty()) return
        val pendingAt = Prefs.of(app).getLong(KEY_PENDING_AT, 0L)
        if (pendingAt > 0L && System.currentTimeMillis() - pendingAt > PENDING_TTL_MS) {
            clearPending(app)
            Logs.i(TAG, "挂起消息已超过 30 分钟，丢弃不再补发")
            return
        }
        Thread {
            synchronized(lock) {
                val cur = Prefs.of(app).getString(KEY_PENDING, "").orEmpty()
                if (cur.isNotEmpty() && runCatching { sendNow(app, cur) }.getOrDefault(false)) {
                    clearPending(app)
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
        // markdown 消息：标题固定「OneUI轻盒(机型)」并加粗显示（### 在钉钉里是加粗大标题）
        val title = "OneUI轻盒(${android.os.Build.MODEL})"
        val text = "### $title\n\n" + content.trim().replace("\n", "\n\n")
        val body = "{\"msgtype\":\"markdown\",\"markdown\":{\"title\":${jsonString(title)},\"text\":${jsonString(text)}}}"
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
                Logs.i(TAG, "钉钉推送成功: ${content.replace("\n", " | ")}")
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
