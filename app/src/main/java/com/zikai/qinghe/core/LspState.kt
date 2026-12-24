package com.zikai.qinghe.core

import android.content.Context

/** LSP 生效状态（由 SelfAliveHook 写入时间戳，见 xposed/SelfAliveHook）。 */
object LspState {

    private const val KEY = "lsp_last_alive"

    fun lastAlive(ctx: Context): Long {
        val f = java.io.File(ctx.filesDir, "lsp_last_alive")
        if (f.exists()) {
            val t = runCatching { f.readText().trim().toLongOrNull() }.getOrNull()
            if (t != null && t > 0L) return t
        }
        // 兼容旧版（写在 SharedPreferences 里的时间戳）
        return Prefs.of(ctx).getLong(KEY, 0L)
    }

    fun isActive(ctx: Context): Boolean {
        val t = lastAlive(ctx)
        return t > 0 && System.currentTimeMillis() - t < 24 * 3600_000L
    }

    fun describe(ctx: Context): String {
        val t = lastAlive(ctx)
        if (t <= 0) return "未启用（未 Hook）"
        val fmt = java.text.SimpleDateFormat("MM-dd HH:mm", java.util.Locale.getDefault())
        return if (isActive(ctx)) "已注入 · ${fmt.format(java.util.Date(t))}" else "24h 前注入过（可能已失效）"
    }
}
