package com.zikai.qinghe

import android.app.Application
import com.zikai.qinghe.core.AppTheme
import com.zikai.qinghe.core.FeatureManager
import com.zikai.qinghe.core.Logs
import com.zikai.qinghe.core.NetWatch
import com.zikai.qinghe.features.keepalive.KeepAlive
import com.zikai.qinghe.features.keepalive.SipGuard

class App : Application() {

    override fun onCreate() {
        super.onCreate()
        instance = this
        AppTheme.apply(this)
        FeatureManager.init(this)
        Logs.i("app", "轻盒启动，已注册 ${FeatureManager.all().size} 个功能")
        // 只要保活开关开着，进程一起来（开机/闹钟/看门狗拉起/用户打开）就补全守护与所有已开启服务
        runCatching { KeepAlive.onAppCreate(this) }
        // 断网监测：网络恢复时立刻触发一次 SIP 自检，把断网时段与来电号码推出去
        runCatching { NetWatch.start(this) { SipGuard.refreshNow(it) } }
    }

    companion object {
        lateinit var instance: App
            private set
    }
}
