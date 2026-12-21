package com.zikai.qinghe.ui

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.BatteryManager
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import com.zikai.qinghe.R
import com.zikai.qinghe.core.UiFeedback
import com.zikai.qinghe.features.bypass.BypassCharge
import com.zikai.qinghe.features.bypass.BypassChargeService
import java.util.Locale

/**
 * 全局旁路充电二级设置页：
 *  - 展示当前状态 / 电量 / 温度 / 工作模式
 *  - 设置「低电量下限」（自动恢复充电）与「高电量上限」（自动进入旁路/兼容直供）
 */
class BypassActivity : BaseActivity() {

    private lateinit var tvState: TextView
    private lateinit var tvNow: TextView
    private lateinit var tvMode: TextView
    private lateinit var tvModeDesc: TextView
    private lateinit var tvRule: TextView
    private lateinit var tvLowVal: TextView
    private lateinit var tvHighVal: TextView
    private lateinit var lowBar: SeekBar
    private lateinit var highBar: SeekBar

    private var low = BypassCharge.DEFAULT_LOW
    private var high = BypassCharge.DEFAULT_HIGH
    private var syncing = false
    private val ui = Handler(Looper.getMainLooper())

    private val tick = object : Runnable {
        override fun run() {
            refresh()
            ui.postDelayed(this, 2000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        low = BypassCharge.low(this)
        high = BypassCharge.high(this)

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(this@BypassActivity, Ui.PAD_H), Ui.topInset(this@BypassActivity, 20f),
                Ui.dp(this@BypassActivity, Ui.PAD_H), Ui.dp(this@BypassActivity, 28f))
            setBackgroundColor(getColor(R.color.bg))
        }
        content.addView(Ui.pageHeader(this, "全局旁路充电") { finish() })

        // ---- 当前状态 ----
        val status = Ui.Group(this)
        tvState = valueRow(status, "当前状态")
        tvNow = valueRow(status, "当前电量")
        tvMode = valueRow(status, "工作模式")
        content.addView(status)

        // ---- 阈值设置 ----
        val thresholds = Ui.Group(this)
        val lowBlock = thresholdBlock(
            title = "电量低于下限 · 自动恢复充电",
            desc = "降到该电量及以下时恢复正常充电（例如停电耗电后）",
            min = 20, max = 94, initial = low
        )
        tvLowVal = lowBlock.value
        lowBar = lowBlock.bar
        thresholds.addRow(lowBlock.root)

        val highBlock = thresholdBlock(
            title = "电量高于上限 · 启用旁路供电",
            desc = "达到该电量后进入旁路 / 兼容直供，电池不再充电",
            min = 25, max = 99, initial = high
        )
        tvHighVal = highBlock.value
        highBar = highBlock.bar
        thresholds.addRow(highBlock.root)

        val ruleRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(this@BypassActivity, Ui.PAD_H), Ui.dp(this@BypassActivity, 12f),
                Ui.dp(this@BypassActivity, Ui.PAD_H), Ui.dp(this@BypassActivity, 14f))
        }
        tvRule = Ui.title(this, "", 12.5f).apply {
            setTextColor(getColor(R.color.text_muted))
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setLineSpacing(Ui.dp(this@BypassActivity, 3f).toFloat(), 1f)
        }
        ruleRow.addView(tvRule)
        thresholds.addRow(ruleRow)
        content.addView(thresholds)

        // ---- 模式说明 ----
        val descCard = Ui.card(this)
        descCard.addView(Ui.title(this, "工作说明", 15f))
        tvModeDesc = TextView(this).apply {
            textSize = 12.5f
            setTextColor(getColor(R.color.text_muted))
            setLineSpacing(Ui.dp(this@BypassActivity, 3f).toFloat(), 1f)
            setPadding(0, Ui.dp(this@BypassActivity, 8f), 0, 0)
            includeFontPadding = false
        }
        descCard.addView(tvModeDesc)
        content.addView(descCard)

        // 滑杆监听（互相约束，保证 低 + 5 <= 高）
        lowBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (syncing) return
                var v = 20 + p
                if (v > high - BypassCharge.MIN_GAP) {
                    v = high - BypassCharge.MIN_GAP
                    syncing = true
                    sb?.progress = v - 20
                    syncing = false
                }
                low = v
                tvLowVal.text = "$low%"
                updateRule()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) { sb?.let { Ui.tap(it) } }
            override fun onStopTrackingTouch(sb: SeekBar?) = persist()
        })
        highBar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                if (syncing) return
                var v = 25 + p
                if (v < low + BypassCharge.MIN_GAP) {
                    v = low + BypassCharge.MIN_GAP
                    syncing = true
                    sb?.progress = v - 25
                    syncing = false
                }
                high = v
                tvHighVal.text = "$high%"
                updateRule()
            }
            override fun onStartTrackingTouch(sb: SeekBar?) { sb?.let { Ui.tap(it) } }
            override fun onStopTrackingTouch(sb: SeekBar?) = persist()
        })

        setContentView(ScrollView(this).apply {
            setBackgroundColor(getColor(R.color.bg))
            isVerticalScrollBarEnabled = false
            addView(Ui.wrapColumn(this@BypassActivity, content))
        })
        updateRule()
        refresh()
    }

    override fun onResume() {
        super.onResume()
        UiFeedback.onResume()
        refresh()
        ui.removeCallbacks(tick)
        ui.post(tick)
    }

    override fun onPause() {
        UiFeedback.onPause()
        ui.removeCallbacks(tick)
        super.onPause()
    }

    private fun persist() {
        BypassCharge.setThresholds(this, low, high)
        // 把规范化后的值写回界面
        low = BypassCharge.low(this)
        high = BypassCharge.high(this)
        syncing = true
        lowBar.progress = low - 20
        highBar.progress = high - 25
        syncing = false
        tvLowVal.text = "$low%"
        tvHighVal.text = "$high%"
        updateRule()
    }

    private fun updateRule() {
        tvRule.text = buildString {
            append("• 电量 ≥ $high%：进入旁路 / 兼容直供（充电器供电，电池不过流）\n")
            append("• 电量 ≤ $low%：恢复正常充电\n")
            append("• 中间区间：保持当前状态（迟滞，避免反复切换）\n")
            append("• 拔电后再插电：低于 $high% 先补电到上限，≥ $high% 立即旁路")
        }
    }

    private fun refresh() {
        val running = BypassChargeService.running
        tvState.text = if (running) BypassChargeService.state else "未开启"
        tvState.setTextColor(getColor(if (running) R.color.switch_on else R.color.text_muted))

        val bm = getSystemService(Context.BATTERY_SERVICE) as? BatteryManager
        val lv = bm?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY) ?: -1
        val sticky = runCatching {
            registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        }.getOrNull()
        val t = sticky?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE) ?: Int.MIN_VALUE
        val plugged = (sticky?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        tvNow.text = buildString {
            if (lv >= 0) append("$lv%")
            if (t != Int.MIN_VALUE) append(String.format(Locale.US, " · %.1f℃", t / 10f))
            append(if (plugged) " · 已插电" else " · 未插电")
        }

        val mode = BypassChargeService.currentMode
        tvMode.text = when (mode) {
            BypassCharge.Mode.HARDWARE -> "硬件旁路 + 兼容回退"
            BypassCharge.Mode.EMULATED -> "兼容直供（截止保持）"
            BypassCharge.Mode.NONE -> "不支持"
            null -> "检测中"
        }
        tvModeDesc.text = when (mode) {
            BypassCharge.Mode.HARDWARE ->
                "本机有 pass_through 硬件旁路节点：\n" +
                    "• 接 25W+ PD/PPS 快充时走真硬件旁路（电池退出电流回路）；\n" +
                    "• 接普通/低压充电器时自动回退到「兼容直供」：用充电上限压住电量，充电器供系统、电池电流≈0，不会像 slate 模式那样放电。"
            BypassCharge.Mode.EMULATED ->
                "本机没有 pass_through 硬件节点，使用兼容直供：\n" +
                    "• 高于上限时把充电上限压到当前电量：电池立即停止充电，充电器继续给系统供电，电池不掉电；\n" +
                    "• 低于下限恢复原上限正常充电，到上限再切回直供。\n" +
                    "普通/低压 USB 充电器同样有效。"
            BypassCharge.Mode.NONE -> "本机既没有 pass_through 也没有 batt_full_capacity，无法启用旁路。"
            null -> "正在检测本机充电控制能力…"
        }
    }

    private fun valueRow(group: Ui.Group, title: String): TextView {
        val row = Ui.settingRow(this, title)
        val tv = TextView(this).apply {
            text = "--"
            textSize = 13f
            setTextColor(getColor(R.color.text_muted))
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
            gravity = Gravity.END
            setPadding(Ui.dp(this@BypassActivity, 10f), 0, 0, 0)
        }
        row.addView(tv)
        group.addRow(row)
        return tv
    }

    private class ThresholdBlock(val root: LinearLayout, val bar: SeekBar, val value: TextView)

    private fun thresholdBlock(title: String, desc: String, min: Int, max: Int, initial: Int): ThresholdBlock {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(this@BypassActivity, Ui.PAD_H), Ui.dp(this@BypassActivity, 14f),
                Ui.dp(this@BypassActivity, Ui.PAD_H), Ui.dp(this@BypassActivity, 8f))
        }
        val head = Ui.horizontal(this)
        head.addView(Ui.title(this, title, 15.5f),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val value = TextView(this).apply {
            text = "$initial%"
            textSize = 14f
            setTextColor(getColor(R.color.switch_on))
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
        }
        head.addView(value)
        root.addView(head)
        root.addView(Ui.title(this, desc, 12f).apply {
            setTextColor(getColor(R.color.text_muted))
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setPadding(0, Ui.dp(this@BypassActivity, 4f), 0, 0)
        })
        val bar = SeekBar(this).apply {
            this.max = max - min
            progress = (initial - min).coerceIn(0, this.max)
            progressTintList = ColorStateList.valueOf(getColor(R.color.switch_on))
            thumbTintList = ColorStateList.valueOf(getColor(R.color.switch_on))
            progressBackgroundTintList = ColorStateList.valueOf(getColor(R.color.surface_alt))
            setPadding(Ui.dp(this@BypassActivity, 2f), Ui.dp(this@BypassActivity, 10f),
                Ui.dp(this@BypassActivity, 2f), 0)
        }
        root.addView(bar)
        return ThresholdBlock(root, bar, value)
    }
}
