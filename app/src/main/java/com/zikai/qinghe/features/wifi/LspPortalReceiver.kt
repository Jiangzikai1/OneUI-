package com.zikai.qinghe.features.wifi

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.zikai.qinghe.core.Logs
import com.zikai.qinghe.xposed.LspBridge

/**
 * 接收 LSP Hook 发来的"系统门户页已出现"事件：
 * 立即唤醒后台服务执行登录，省掉一轮探测等待。
 */
class LspPortalReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != LspBridge.ACTION_PORTAL_SEEN) return
        val url = intent.getStringExtra(LspBridge.EXTRA_URL).orEmpty()
        Logs.i("lsp", "系统门户页出现：${url.ifBlank { "<无 url>" }}")
        WifiAutoLoginService.start(context)
    }
}
