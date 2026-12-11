package com.zikai.qinghe.ui

import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Bundle
import android.view.Gravity
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import com.zikai.qinghe.R
import com.zikai.qinghe.core.FeatureManager
import com.zikai.qinghe.core.UiFeedback
import com.zikai.qinghe.features.eq.DeviceTune
import com.zikai.qinghe.features.eq.EqProfile
import com.zikai.qinghe.features.eq.EqStore
import com.zikai.qinghe.features.eq.SpeakerEqService

/**
 * OneUI 均衡器。
 *
 * 版式按 One UI 设置页做：居中大标题 + 返回箭头 + 分组卡片（组内带内缩分隔线）。
 */
class EqActivity : BaseActivity() {

    private var profile = EqProfile()
    private lateinit var tvStatus: TextView
    private lateinit var tvPunch: TextView
    private lateinit var tvResetTitle: TextView
    private val bars = ArrayList<SeekBar>()
    private val values = ArrayList<TextView>()
    private val presets = ArrayList<TextView>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        profile = EqStore.load(this)

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(this@EqActivity, Ui.PAD_H), Ui.topInset(this@EqActivity, 20f),
                Ui.dp(this@EqActivity, Ui.PAD_H), Ui.dp(this@EqActivity, 28f))
            setBackgroundColor(getColor(R.color.bg))
        }

        content.addView(Ui.pageHeader(this, "OneUI 均衡器") { finish() })

        // ---- 预设 + 低频推力 ----
        val head = Ui.Group(this)

        val chipStrip = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        EqProfile.PRESETS.forEach { preset ->
            val chip = Ui.chip(this, preset.name, R.color.text_secondary).apply {
                textSize = 12f
                setPadding(Ui.dp(this@EqActivity, 14f), Ui.dp(this@EqActivity, 7f),
                    Ui.dp(this@EqActivity, 14f), Ui.dp(this@EqActivity, 7f))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = Ui.dp(this@EqActivity, 6f) }
                setOnClickListener {
                    Ui.tap(this)
                    profile = profile.withPreset(preset)
                    syncBars()
                    persist()
                }
            }
            presets.add(chip)
            chipStrip.addView(chip)
        }
        val presetCol = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(this@EqActivity, Ui.PAD_H), Ui.dp(this@EqActivity, Ui.PAD_V),
                Ui.dp(this@EqActivity, Ui.PAD_H), Ui.dp(this@EqActivity, Ui.PAD_V))
        }
        presetCol.addView(Ui.title(this, "预设", 15.5f))
        presetCol.addView(android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            setPadding(0, Ui.dp(this@EqActivity, 10f), 0, 0)
            addView(chipStrip)
        })
        presetCol.addView(Ui.title(this, "从上往下：低音 → 高音（31Hz 最低，16kHz 最高）", 11.5f).apply {
            setTextColor(getColor(R.color.text_muted))
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setPadding(0, Ui.dp(this@EqActivity, 10f), 0, 0)
        })
        head.addRow(presetCol)

        val punchRow = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(this@EqActivity, Ui.PAD_H), Ui.dp(this@EqActivity, 12f),
                Ui.dp(this@EqActivity, Ui.PAD_H), Ui.dp(this@EqActivity, 10f))
        }
        val punchHead = Ui.horizontal(this)
        punchHead.addView(Ui.title(this, "低频推力", 15.5f),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        tvPunch = TextView(this).apply {
            text = punchText(profile.punch)
            textSize = 12.5f
            setTextColor(getColor(R.color.switch_on))
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
        }
        punchHead.addView(tvPunch)
        punchRow.addView(punchHead)
        punchRow.addView(Ui.title(this, "压缩低频再补回音量，比单纯抬 EQ 更有力度", 12f).apply {
            setTextColor(getColor(R.color.text_muted))
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setPadding(0, Ui.dp(this@EqActivity, 4f), 0, 0)
        })
        punchRow.addView(slider(
            max = EqProfile.MAX_PUNCH,
            initial = profile.punch,
            onChange = { tvPunch.text = punchText(it) },
            onCommit = { v ->
                profile = profile.withPunch(v)
                persist()
            }
        ))
        head.addRow(punchRow)
        content.addView(head)

        // ---- 10 段 ----
        val bands = Ui.Group(this)
        EqProfile.BANDS_HZ.forEachIndexed { index, hz -> bands.addRow(bandRow(index, hz)) }
        content.addView(bands)

        // ---- 旁路 + 还原 ----
        val actions = Ui.Group(this)

        val bypassRow = Ui.settingRow(this, "旁路对比", "临时摘掉效果，和原厂 A/B")
        val toggle = Ui.toggle(this)
        toggle.setCheckedWithoutAnimation(profile.bypass)
        toggle.onCheckedChange = { checked ->
            profile = profile.copy(bypass = checked)
            persist()
        }
        bypassRow.addView(toggle)
        actions.addRow(bypassRow)

        val resetRow = Ui.settingRow(this, "还原默认值", "回到当前这套预设的出厂曲线")
        tvResetTitle = (resetRow.getChildAt(0) as LinearLayout).getChildAt(0) as TextView
        resetRow.addView(Ui.chevron(this))
        resetRow.isClickable = true
        resetRow.setOnClickListener {
            Ui.tap(resetRow)
            profile = profile.withPreset(profile.presetDefaults())
            syncBars()
            persist()
        }
        actions.addRow(resetRow)

        content.addView(actions)

        tvStatus = Ui.title(this, "", 11f).apply {
            setTextColor(getColor(R.color.text_muted))
            gravity = Gravity.CENTER
            typeface = Typeface.create("sans-serif", Typeface.NORMAL)
            setPadding(Ui.dp(this@EqActivity, 2f), Ui.dp(this@EqActivity, 6f),
                Ui.dp(this@EqActivity, 2f), 0)
        }
        content.addView(tvStatus)

        setContentView(ScrollView(this).apply {
            setBackgroundColor(getColor(R.color.bg))
            isVerticalScrollBarEnabled = false
            addView(Ui.wrapColumn(this@EqActivity, content))
        })
        syncBars()
    }

    override fun onResume() {
        super.onResume()
        UiFeedback.onResume()
        refreshStatus()
    }

    override fun onPause() {
        UiFeedback.onPause()
        super.onPause()
    }

    // ---------------- 单段 ----------------

    private fun bandRow(index: Int, hz: Int): LinearLayout {
        val row = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(0, Ui.dp(this@EqActivity, 8f), 0, Ui.dp(this@EqActivity, 6f))
        }

        val head = Ui.horizontal(this)
        val name = Ui.title(this, "${EqProfile.label(hz)}Hz", 13f)
        head.addView(name)
        head.addView(TextView(this).apply {
            text = "  ${REGION[index]}"
            textSize = 10.5f
            setTextColor(getColor(R.color.text_faint))
            includeFontPadding = false
        }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))

        val value = TextView(this).apply {
            text = dbText(profile.gain(index))
            textSize = 12f
            setTextColor(getColor(R.color.switch_on))
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
            minWidth = Ui.dp(this@EqActivity, 46f)
            gravity = Gravity.END
        }
        values.add(value)
        head.addView(value)
        row.addView(head)

        val bar = slider(
            max = EqProfile.MAX_DB - EqProfile.MIN_DB,
            initial = profile.gain(index) - EqProfile.MIN_DB,
            onChange = { value.text = dbText(it + EqProfile.MIN_DB) },
            onCommit = { p ->
                profile = profile.withGain(index, p + EqProfile.MIN_DB)
                persist()
            }
        )
        bars.add(bar)
        row.addView(bar)
        return row
    }

    private fun slider(max: Int, initial: Int, onChange: (Int) -> Unit, onCommit: (Int) -> Unit): SeekBar =
        SeekBar(this).apply {
            this.max = max
            progress = initial
            progressTintList = ColorStateList.valueOf(getColor(R.color.switch_on))
            thumbTintList = ColorStateList.valueOf(getColor(R.color.switch_on))
            progressBackgroundTintList = ColorStateList.valueOf(getColor(R.color.surface_alt))
            setPadding(Ui.dp(this@EqActivity, 2f), Ui.dp(this@EqActivity, 6f),
                Ui.dp(this@EqActivity, 2f), 0)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) = onChange(p)
                override fun onStartTrackingTouch(sb: SeekBar?) {
                    sb?.let { Ui.tap(it) }
                }
                override fun onStopTrackingTouch(sb: SeekBar?) = onCommit(sb?.progress ?: initial)
            })
        }

    private fun dbText(db: Int): String =
        if (db > 0) "+$db dB" else if (db == 0) "0 dB" else "$db dB"

    private fun punchText(db: Int): String = if (db == 0) "关闭" else "+$db"

    private fun syncBars() {
        bars.forEachIndexed { i, bar ->
            val db = profile.gain(i)
            bar.progress = db - EqProfile.MIN_DB
            values.getOrNull(i)?.text = dbText(db)
        }
        tvPunch.text = punchText(profile.punch)
        tvResetTitle.text = "还原「${profile.presetName}」的默认值"
        highlightPreset()
    }

    private fun highlightPreset() {
        EqProfile.PRESETS.forEachIndexed { i, preset ->
            val gains = preset.gains
            val on = gains.indices.all { profile.gain(it) == gains[it] }
            presets.getOrNull(i)?.setTextColor(
                getColor(if (on) R.color.switch_on else R.color.text_secondary)
            )
        }
    }

    private fun refreshStatus() {
        val enabled = runCatching {
            FeatureManager.byId(SpeakerEqService.FEATURE_ID)?.let { FeatureManager.isEnabled(it) }
        }.getOrDefault(false)
        tvStatus.text = when {
            enabled == true && SpeakerEqService.running -> SpeakerEqService.state
            enabled == true -> "开关已开 · 服务未运行"
            else -> "开关未开 · ${profile.describe()}"
        }
    }

    /** 存盘 + 下发。只在这里触发，拖动过程不刷。 */
    private fun persist() {
        EqStore.save(this, profile)
        SpeakerEqService.refresh(this)
        highlightPreset()
        // 服务那边是异步改 state 的，稍等一拍再读，否则状态行会落后一帧
        tvStatus.postDelayed({ if (!isFinishing) refreshStatus() }, 350)
    }

    private fun topBase(): Int {
        val id = resources.getIdentifier("status_bar_height", "dimen", "android")
        val statusBar = if (id > 0) resources.getDimensionPixelSize(id) else Ui.dp(this, 24f)
        return statusBar + Ui.dp(this, 26f)
    }

    companion object {
        /** 每个频点属于哪一档，直接写在滑杆左边，不用去记数字 */
        private val REGION = arrayOf(
            "超低", "超低", "低音", "低音", "中低", "中", "中高", "高音", "高音", "超高"
        )
    }
}
