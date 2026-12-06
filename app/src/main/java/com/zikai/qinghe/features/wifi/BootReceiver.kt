package com.zikai.qinghe.features.wifi

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import com.zikai.qinghe.core.FeatureManager
import com.zikai.qinghe.core.Logs

/** 开机 / 应用更新后，把已开启的功能重新拉起。 */
class BootReceiver : BroadcastReceiver() {

    override fun onReceive(context: Context, intent: Intent) {
        val action = intent.action ?: return
        if (action != Intent.ACTION_BOOT_COMPLETED && action != Intent.ACTION_MY_PACKAGE_REPLACED) return
        // 一个开关都没开：开机也不做任何事，不碰那个后台
        if (!FeatureManager.anyEnabled()) {
            Logs.i("boot", "收到 $action，但没有开启任何功能，跳过启动")
            return
        }
        Logs.i("boot", "收到 $action，恢复已启用功能")
        runCatching { FeatureManager.startEnabledFeatures() }
            .onFailure { Logs.e("boot", "恢复失败: ${it.message}") }
    }
}
