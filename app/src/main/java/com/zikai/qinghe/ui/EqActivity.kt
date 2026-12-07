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
 * 十段均衡详情页。
 *
 * 布局顺序刻意写成「低频在上、高频在下」，并在上面写清楚方向，避免"哪边是高"的歧义。
 * 每个频点标了区域名（超低/低音/中/高音），不用记数字也能找到要动的那一段。
 */
class EqActivity : BaseActivity() {

    private var profile = EqProfile()
    private lateinit var tvStatus: TextView
    private lateinit var tvPunch: TextView
    private val bars = ArrayList<SeekBar>()
    private val values = ArrayList<TextView>()
    private val presets = ArrayList<TextView>()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        profile = EqStore.load(this)

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(Ui.dp(this@EqActivity, 18f), topBase(),
                Ui.dp(this@EqActivity, 18f), Ui.dp(this@EqActivity, 28f))
            setBackgroundColor(getColor(R.color.bg))
        }

        content.addView(Ui.title(this, "扬声器均衡", 22f))

        tvStatus = Ui.chip(this, "", R.color.text_muted).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = Ui.dp(this@EqActivity, 10f) }
        }
        content.addView(tvStatus)

        // ---- 方向说明：从上往下 = 低音 → 高音 ----
        content.addView(Ui.body(this, "从上往下：低音 → 高音（31Hz 最低，16kHz 最高）"))

        // ---- 预设 ----
        val presetRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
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
            presetRow.addView(chip)
        }
        content.addView(android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = Ui.dp(this@EqActivity, 6f) }
            addView(presetRow)
        })

        // 本机适配说明：型号对得上就直说，对不上也如实写
        content.addView(Ui.body(this, DeviceTune.note()))

        // ---- 低频推力（炮量）----
        val punchCard = Ui.card(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = Ui.dp(this@EqActivity, 12f) }
        }
        val punchHead = Ui.horizontal(this)
        punchHead.addView(Ui.title(this, "低频推力", 14f),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        tvPunch = TextView(this).apply {
            text = punchText(profile.punch)
            textSize = 12.5f
            setTextColor(getColor(R.color.switch_on))
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            includeFontPadding = false
        }
        punchHead.addView(tvPunch)
        punchCard.addView(punchHead)
        punchCard.addView(Ui.body(this, "压缩低频并补回音量，比单纯抬 EQ 更\u201c炮\u201d"))

        punchCard.addView(slider(
            max = EqProfile.MAX_PUNCH,
            initial = profile.punch,
            onChange = { tvPunch.text = punchText(it) },
            onCommit = { v ->
                profile = profile.withPunch(v)
                persist()
            }
        ))
        content.addView(punchCard)

        // ---- 十段 ----
        val card = Ui.card(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { topMargin = Ui.dp(this@EqActivity, 9f) }
        }
        EqProfile.BANDS_HZ.forEachIndexed { index, hz -> card.addView(bandRow(index, hz)) }
        content.addView(card)

        // ---- 旁路对比 ----
        val bypassRow = Ui.rowH(this).apply {
            setPadding(Ui.dp(this@EqActivity, 14f), Ui.dp(this@EqActivity, 6f),
                Ui.dp(this@EqActivity, 14f), Ui.dp(this@EqActivity, 6f))
        }
        bypassRow.addView(Ui.title(this, "旁路对比", 14f),
            LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        val toggle = Ui.toggle(this)
        toggle.setCheckedWithoutAnimation(profile.bypass)
        toggle.onCheckedChange = { checked ->
            profile = profile.copy(bypass = checked)
            persist()
        }
        bypassRow.addView(toggle)
        content.addView(bypassRow)

        // ---- 还原 ----
        val reset = Ui.row(this).apply {
            setPadding(Ui.dp(this@EqActivity, 14f), Ui.dp(this@EqActivity, 15f),
                Ui.dp(this@EqActivity, 14f), Ui.dp(this@EqActivity, 15f))
            setOnClickListener {
                Ui.tap(this)
                profile = profile.withPreset(EqProfile.PRESETS[0])
                syncBars()
                persist()
            }
        }
        reset.addView(Ui.title(this, "还原平直", 14f).apply {
            setTextColor(getColor(R.color.text_secondary))
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT
            )
        })
        content.addView(reset)

        setContentView(ScrollView(this).apply {
            setBackgroundColor(getColor(R.color.bg))
            addView(content)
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
            setPadding(0, Ui.dp(this@EqActivity, 6f), 0, 0)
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
