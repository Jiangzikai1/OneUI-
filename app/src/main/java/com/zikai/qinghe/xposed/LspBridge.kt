package com.zikai.qinghe.xposed

import android.content.Context
import android.content.Intent
import de.robv.android.xposed.XposedBridge

/** Hook 进程 -> 本应用的通信桥（广播）。只发送最小信息，不含任何凭证。 */
object LspBridge {

    const val ACTION_PORTAL_SEEN = "com.zikai.qinghe.action.LSP_PORTAL_SEEN"
    const val EXTRA_URL = "url"

    private const val SELF_PACKAGE = "com.zikai.qinghe"

    fun sendPortalSeen(ctx: Context, url: String) {
        runCatching {
            ctx.sendBroadcast(
                Intent(ACTION_PORTAL_SEEN)
                    .setPackage(SELF_PACKAGE)
                    .putExtra(EXTRA_URL, url)
            )
        }.onFailure { XposedBridge.log("QingHe: 广播失败 ${it.message}") }
    }
}
