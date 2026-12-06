package com.zikai.qinghe.features.eq

import android.os.Build

/**
 * 机型适配。
 *
 * 手上一台 SM-S9280（Galaxy S24 Ultra），它是对称的双扬声器（底部 + 听筒）、
 * AKG 调音，实测下限大概在 200Hz 附近就明显衰减，1~3kHz 有明显抬升（"亮、喊"），
 * 10kHz 以上掉得快。所以针对它的曲线不是"多加低音"，而是：
 *   125/250Hz 抬 → 补下潜；1k/2k 压 → 去喊感；8k/16k 补一点 → 找空气感。
 *
 * 别的机型不套这套，免得在本来低频够的机器上糊掉。
 */
object DeviceTune {

    /** 已知适配的机型（型号前缀 → 说明） */
    private val PROFILES: List<Pair<Regex, String>> = listOf(
        Regex("SM-S92[89]\\w*") to "S24 / S24+ / S24 Ultra：125~250Hz 补下潜，1~2kHz 去喊感",
        Regex("SM-S93\\w*") to "S25 系列：低频本体更足，以压中高为主",
        Regex("SM-F\\w*") to "折叠屏：外放腔体小，低频少给、多靠压缩"
    )

    val model: String get() = Build.MODEL.orEmpty()

    fun matched(): Pair<Regex, String>? = PROFILES.firstOrNull { it.first.matches(model) }

    fun isTargetDevice(): Boolean = matched() != null

    fun note(): String {
        val m = matched()
        return when {
            m != null -> "已适配 $model · ${m.second}"
            model.isBlank() -> "未识别机型 · 用通用曲线（18PM）"
            else -> "$model 未在校准列表 · 用通用曲线（18PM），可自己微调"
        }
    }
}
