package com.zikai.qinghe

import android.app.Application
import com.zikai.qinghe.core.AppTheme
import com.zikai.qinghe.core.FeatureManager
import com.zikai.qinghe.core.Logs

class App : Application() {

    override fun onCreate() {
        super.onCreate()
        instance = this
        AppTheme.apply(this)
        FeatureManager.init(this)
        Logs.i("app", "轻盒启动，已注册 ${FeatureManager.all().size} 个功能")
    }

    companion object {
        lateinit var instance: App
            private set
    }
}
