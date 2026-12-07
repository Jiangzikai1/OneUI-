package com.zikai.qinghe.features.eq

import android.content.Context
import com.zikai.qinghe.core.Prefs

/**
 * 十段均衡 + 低频推力。
 *
 * 两个概念分开：
 *  - gains：10 段曲线，用户自己画（-12..+12dB）
 *  - punch：低频推力（0..15dB）。它不进 EQ，而是走 DynamicsProcessing 的
 *           MBC 低频段补偿增益 —— 这是"小低音炮"那种密度感的来源。
 *           单纯抬 EQ 只会被限幅器压回去，压低频才是对的。
 */
/** 一条预设：曲线 + 推荐推力，点一下两个都到位 */
data class Preset(val name: String, val gains: IntArray, val punch: Int)

data class EqProfile(
    val gains: List<Int> = List(BANDS_HZ.size) { 0 },
    val punch: Int = DEFAULT_PUNCH,
    val bypass: Boolean = false,
    /** 当前曲线是基于哪套预设改的；"还原"就回到这套预设的出厂值 */
    val presetName: String = "平直"
) {

    fun gain(index: Int): Int = gains.getOrElse(index) { 0 }

    val effective: Boolean get() = !bypass && (punch > 0 || gains.any { it != 0 })

    fun withGain(index: Int, db: Int): EqProfile {
        val next = gains.toMutableList()
        while (next.size < BANDS_HZ.size) next.add(0)
        next[index] = db.coerceIn(MIN_DB, MAX_DB)
        return copy(gains = next)
    }

    fun withPunch(db: Int): EqProfile = copy(punch = db.coerceIn(0, MAX_PUNCH))

    fun withPreset(preset: Preset): EqProfile = copy(
        gains = List(BANDS_HZ.size) { preset.gains.getOrElse(it) { 0 }.coerceIn(MIN_DB, MAX_DB) },
        punch = preset.punch.coerceIn(0, MAX_PUNCH),
        presetName = preset.name
    )

    /** 这套预设的出厂值 */
    fun presetDefaults(): Preset =
        PRESETS.firstOrNull { it.name == presetName } ?: PRESETS.first()

    /** 卡片/状态行用的一句话 */
    fun describe(): String = when {
        bypass -> "已旁路 · 原厂"
        !effective -> "平直 · 未调整"
        else -> "推力 +$punch" + if (gains.any { it != 0 }) " · 自定义曲线" else ""
    }

    companion object {
        const val MIN_DB = -12
        const val MAX_DB = 12
        const val MAX_PUNCH = 15
        const val DEFAULT_PUNCH = 6

        val BANDS_HZ = intArrayOf(31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)

        fun label(hz: Int): String = if (hz >= 1000) "${hz / 1000}k" else "$hz"

        /**
         * 预设。
         *
         * 「18PM」是照着 iPhone Pro Max 那类听感做的本机适配曲线（S24 Ultra 扬声器）。
         * 第一版把 250Hz 抬到 +8、2kHz 压 -2，结果听起来"闷"——因为手机喇叭的 250~500Hz
         * 直接顶在人耳最敏感的中低频，抬这里得到的是"糊"，不是"沉"。这一版改成分工：
         *  - 62/125Hz：承重（真正让人"感觉到"低频的地方）
         *  - 250Hz 只给 +3：给厚度，不抢清晰度
         *  - 500Hz 减 1：专门清"闷"的这一段
         *  - 1k/2k 不动：通透感全靠这段，压了就糊
         *  - 4k~16k 升 1~3dB：补空气感和"开"的感觉
         *  推力降到 6：压缩越重越平、越闷，通透需要留瞬态。
         *
         * 注意「低音炮」不是把 31/62 拉满 —— 手机外放在 100Hz 以下基本没输出能力，
         * 拉满只会白白吃掉动态余量，被限幅器一压，听感更闷。真正的"炮"在 125~250Hz。
         */
        val PRESETS: List<Preset> = listOf(
            Preset("平直", intArrayOf(0, 0, 0, 0, 0, 0, 0, 0, 0, 0), 0),
            Preset("18PM", intArrayOf(0, 3, 5, 3, -1, 0, 0, 1, 2, 3), 6),
            Preset("通透低音", intArrayOf(-1, 2, 4, 1, -2, 0, 1, 2, 3, 4), 3),
            Preset("低音炮", intArrayOf(0, 4, 7, 5, 2, -1, -2, -1, 0, 0), 11),
            Preset("人声", intArrayOf(-3, -2, 0, 2, 4, 4, 3, 1, -1, -2), 3),
            Preset("明亮", intArrayOf(-3, -2, -1, 0, 1, 2, 3, 4, 4, 3), 2)
        )
    }
}

object EqStore {

    private const val K_GAINS = "eq_gains"
    private const val K_PUNCH = "eq_punch"
    private const val K_BYPASS = "eq_bypass"
    private const val K_PRESET = "eq_preset"

    fun load(ctx: Context): EqProfile {
        val p = Prefs.of(ctx)
        val raw = p.getString(K_GAINS, null)
        val gains = if (raw.isNullOrBlank()) {
            List(EqProfile.BANDS_HZ.size) { 0 }
        } else {
            val parsed = raw.split(",").mapNotNull { it.trim().toIntOrNull() }
            List(EqProfile.BANDS_HZ.size) { parsed.getOrElse(it) { 0 } }
                .map { it.coerceIn(EqProfile.MIN_DB, EqProfile.MAX_DB) }
        }
        return EqProfile(
            gains = gains,
            punch = p.getInt(K_PUNCH, EqProfile.DEFAULT_PUNCH).coerceIn(0, EqProfile.MAX_PUNCH),
            bypass = p.getBoolean(K_BYPASS, false),
            presetName = p.getString(K_PRESET, "平直") ?: "平直"
        )
    }

    fun save(ctx: Context, profile: EqProfile) {
        Prefs.of(ctx).edit()
            .putString(K_GAINS, profile.gains.joinToString(","))
            .putInt(K_PUNCH, profile.punch)
            .putBoolean(K_BYPASS, profile.bypass)
            .putString(K_PRESET, profile.presetName)
            .apply()
    }
}
