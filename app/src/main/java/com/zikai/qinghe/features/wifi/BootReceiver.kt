package com.zikai.qinghe.features.wifi

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.zikai.qinghe.core.Logs
import com.zikai.qinghe.features.keepalive.KeepAlive

/**
 * 开机 / 应用更新 / 快速开机 / 首次解锁 后，把已开启的功能与保活守护全部拉起。
 * LOCKED_BOOT_COMPLETED / USER_PRESENT 用于兜住加密存储解锁前 BOOT_COMPLETED 被跳过的情况。
 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        if (action !in BOOT_ACTIONS) return
        val onlyMissing = action == Intent.ACTION_USER_PRESENT ||
            action == "android.intent.action.LOCKED_BOOT_COMPLETED"
        runCatching { KeepAlive.onBoot(context.applicationContext, action, onlyMissing) }
            .onFailure { Logs.e("boot", "恢复失败: ${it.message}") }
    }

    companion object {
        private val BOOT_ACTIONS = setOf(
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED,
            "android.intent.action.QUICKBOOT_POWERON",
            "android.intent.action.LOCKED_BOOT_COMPLETED",
            Intent.ACTION_USER_PRESENT
        )
    }
}
