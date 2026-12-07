package com.zikai.qinghe.ui

import android.app.Activity
import android.content.Context
import com.zikai.qinghe.core.AppTheme

/**
 * 所有页面的基类：只做一件事 —— 按「始终深色」开关改写 uiMode。
 * 必须放在 attachBaseContext，早于主题和资源的解析，否则改了也不刷新。
 */
abstract class BaseActivity : Activity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(AppTheme.wrap(newBase))
    }
}
