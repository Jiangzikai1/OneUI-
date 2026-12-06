package com.zikai.qinghe.core

import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList

/**
 * 全局环形日志：内存保留最近 400 行，同时输出到 logcat（TAG: QingHe/xxx）。
 * UI 通过 addListener 实时追加，避免引入 Flow / LiveData。
 */
object Logs {

    private const val MAX_LINES = 400
    private val lines = ArrayDeque<String>()
    private val listeners = CopyOnWriteArrayList<(String) -> Unit>()
    private val timeFormat = SimpleDateFormat("HH:mm:ss", Locale.getDefault())

    fun i(tag: String, msg: String) = append("I", tag, msg)
    fun w(tag: String, msg: String) = append("W", tag, msg)
    fun e(tag: String, msg: String) = append("E", tag, msg)

    private fun append(level: String, tag: String, msg: String) {
        val line = "${timeFormat.format(Date())} $level/$tag  $msg"
        synchronized(lines) {
            if (lines.size >= MAX_LINES) lines.removeFirst()
            lines.addLast(line)
        }
        when (level) {
            "E" -> android.util.Log.e("QingHe/$tag", msg)
            "W" -> android.util.Log.w("QingHe/$tag", msg)
            else -> android.util.Log.i("QingHe/$tag", msg)
        }
        listeners.forEach { runCatching { it(line) } }
    }

    fun snapshot(): List<String> = synchronized(lines) { lines.toList() }

    fun clear() = synchronized(lines) { lines.clear() }

    fun addListener(l: (String) -> Unit) = listeners.add(l)

    fun removeListener(l: (String) -> Unit) = listeners.remove(l)
}
