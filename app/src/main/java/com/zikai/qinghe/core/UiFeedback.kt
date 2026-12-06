package com.zikai.qinghe.core

import android.os.Handler
import android.os.Looper
import android.widget.Toast
import com.zikai.qinghe.App

/**
 * 轻量反馈：只做 Toast，且**只在应用处于前台时**才弹。
 *
 * 后台（用户没在看应用）时不打扰 —— 通知栏保持安静，结果都记进日志和卡片状态里。
 */
object UiFeedback {

    private val ui = Handler(Looper.getMainLooper())

    @Volatile
    private var resumed = 0

    @Volatile
    var enabled: Boolean = true

    val isForeground: Boolean get() = resumed > 0

    fun onResume() {
        resumed++
    }

    fun onPause() {
        if (resumed > 0) resumed--
    }

    fun toast(message: String) {
        if (!enabled || !isForeground) return
        val text = message.lineSequence().firstOrNull()?.take(60) ?: return
        if (text.isBlank()) return
        ui.post {
            runCatching { Toast.makeText(App.instance, text, Toast.LENGTH_SHORT).show() }
        }
    }
}
