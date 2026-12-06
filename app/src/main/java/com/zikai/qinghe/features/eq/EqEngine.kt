package com.zikai.qinghe.features.eq

import android.media.audiofx.AudioEffect
import android.media.audiofx.BassBoost
import android.media.audiofx.DynamicsProcessing
import android.media.audiofx.Equalizer
import com.zikai.qinghe.core.Logs

/**
 * 十段均衡 + 低频推力，挂在全局输出（session 0）。
 *
 * 为什么"光抬 EQ 不猛"：
 *   手机喇叭在 100Hz 以下几乎没有输出，抬 62Hz 只是把数字做大，耳朵听不到，
 *   反而把峰值顶到 0dBFS，限幅器一路往下压，整首歌变轻 —— 越调越不猛。
 *
 * 所以这里用三段 MBC（多段压缩）做"炮"：
 *   低频段（<250Hz）用一个 2.5:1 的压缩 + 补偿增益。压缩把低频的峰均比压平，
 *   补偿增益再把整段抬回来 —— 结果是低频"密度"上去了，声音变厚变猛，
 *   而峰值并没有超过原来的天花板，不会被限幅器吃掉。
 *   同时中频段压得比低频更狠，整体响度不变，低频相对更突出。
 *
 * 两条路：先 DP（10 段 EQ + 3 段 MBC + 限幅），不行才退到系统 5 段 EQ。
 */
class EqEngine {

    private var dp: DynamicsProcessing? = null
    private var eq: Equalizer? = null
    private var bb: BassBoost? = null

    @Volatile
    var mode: String = "未挂载"
        private set

    @Volatile
    var error: String = ""
        private set

    fun set(profile: EqProfile): Boolean {
        if (!profile.effective) {
            release()
            mode = if (profile.bypass) "已旁路 · 原厂" else "平直"
            return true
        }
        dp?.let { return updateDp(it, profile) }
        eq?.let { return updateLegacy(it, profile) }

        error = ""
        val dpError = runCatching { attachDp(profile) }.exceptionOrNull()
        if (dp != null) return true
        Logs.w("eq", "DynamicsProcessing 不可用：${dpError?.message}")

        val eqError = runCatching { attachLegacy(profile) }.exceptionOrNull()
        if (eq != null) return true

        error = (eqError ?: dpError)?.message.orEmpty()
        mode = "挂载失败"
        Logs.e("eq", "均衡挂载失败：$error")
        return false
    }

    fun release() {
        runCatching { dp?.setEnabled(false) }
        runCatching { dp?.release() }
        runCatching { eq?.setEnabled(false) }
        runCatching { eq?.release() }
        runCatching { bb?.setEnabled(false) }
        runCatching { bb?.release() }
        dp = null; eq = null; bb = null
        if (mode.startsWith("已挂载")) mode = "未挂载"
    }

    val attached: Boolean get() = dp != null || eq != null

    // ---------------- DynamicsProcessing ----------------

    private fun attachDp(profile: EqProfile) {
        val bands = EqProfile.BANDS_HZ.size
        val eqStage = DynamicsProcessing.Eq(true, true, bands)
        for (i in 0 until bands) eqStage.setBand(i, eqBand(i, profile.gain(i)))

        val mbcStage = DynamicsProcessing.Mbc(true, true, MBC_CUTOFF.size)
        mbcBands(profile.punch).forEachIndexed { i, b -> mbcStage.setBand(i, b) }

        val builder = DynamicsProcessing.Config.Builder(
            DynamicsProcessing.VARIANT_FAVOR_FREQUENCY_RESOLUTION,
            CHANNELS,
            true, bands,              // preEq
            true, MBC_CUTOFF.size,    // mbc：炮的来源
            false, 0,                 // postEq
            true                      // limiter：最后一道保险
        )
        for (ch in 0 until CHANNELS) {
            builder.setPreEqByChannelIndex(ch, eqStage)
            builder.setMbcByChannelIndex(ch, mbcStage)
        }
        builder.setLimiterAllChannelsTo(DynamicsProcessing.Limiter(true, true, 0, 5f, 200f, 20f, -1f, 0f))

        val effect = DynamicsProcessing(0, 0, builder.build())
        if (effect.setEnabled(true) != AudioEffect.SUCCESS) {
            runCatching { effect.release() }
            throw IllegalStateException("setEnabled 失败")
        }
        dp = effect
        mode = "已挂载 · 10段EQ+低频压缩"
    }

    /** 就地改参数：不释放不重建，拖动滑杆即时生效 */
    private fun updateDp(effect: DynamicsProcessing, profile: EqProfile): Boolean = runCatching {
        for (i in EqProfile.BANDS_HZ.indices) {
            effect.setPreEqBandAllChannelsTo(i, eqBand(i, profile.gain(i)))
        }
        mbcBands(profile.punch).forEachIndexed { i, b ->
            effect.setMbcBandAllChannelsTo(i, b)
        }
        if (!effect.enabled) effect.setEnabled(true)
        true
    }.getOrElse {
        Logs.w("eq", "更新参数失败，重建效果器: ${it.message}")
        runCatching { dp?.release() }
        dp = null
        runCatching { attachDp(profile) }.isSuccess && dp != null
    }

    private fun eqBand(index: Int, gainDb: Int): DynamicsProcessing.EqBand =
        DynamicsProcessing.EqBand(true, EqProfile.BANDS_HZ[index].toFloat(), gainDb.toFloat())

    /**
     * 三段压缩。频段边界 250Hz / 3kHz / 20kHz。
     * 低频段 postGain = 推力（0..15dB），就是"炮量"旋钮。
     */
    private fun mbcBands(punch: Int): List<DynamicsProcessing.MbcBand> {
        val p = punch.coerceIn(0, EqProfile.MAX_PUNCH).toFloat()
        return listOf(
            // 低频：压缩最重 + 补偿最猛
            DynamicsProcessing.MbcBand(
                true, MBC_CUTOFF[0],
                8f, 120f,                 // attack 8ms：留一点瞬态，太快的 attack 会显得"硬"
                2.2f + p / 12f,           // ratio：2.2:1 起，最高约 3.4:1（原来 3.5 太紧了）
                -30f - p * 0.7f,          // threshold：推力越大，越轻的低频也进压缩
                6f,                       // knee
                -80f, 1f,                 // noise gate, expander
                0f, p                     // preGain, postGain(补偿)
            ),
            // 中频：压得比低频还狠，整体响度不涨，低频就相对突出
            DynamicsProcessing.MbcBand(
                true, MBC_CUTOFF[1],
                8f, 100f, 2.5f, -20f, 6f, -80f, 1f, 0f, 0f
            ),
            // 高频：只做轻压缩，防止齿音被抬爆
            DynamicsProcessing.MbcBand(
                true, MBC_CUTOFF[2],
                8f, 80f, 1.6f, -16f, 6f, -80f, 1f, 0f, 0f
            )
        )
    }

    // ---------------- Equalizer 兜底（老设备 / DP 不可用） ----------------

    private fun attachLegacy(profile: EqProfile) {
        val e = Equalizer(0, 0)
        if (e.setEnabled(true) != AudioEffect.SUCCESS) {
            runCatching { e.release() }
            throw IllegalStateException("Equalizer setEnabled 失败")
        }
        eq = e
        updateLegacy(e, profile)
        val b = runCatching {
            BassBoost(0, 0).apply { setStrength((profile.punch * 60).coerceIn(0, 1000).toShort()) }
        }.getOrNull()
        b?.let {
            runCatching { it.setEnabled(true) }
            bb = it
        }
        mode = "已挂载 · 5段兜底"
    }

    private fun updateLegacy(e: Equalizer, profile: EqProfile): Boolean = runCatching {
        val bands = e.numberOfBands.toInt()
        val maxMb = e.bandLevelRange[1].toInt()
        val minMb = e.bandLevelRange[0].toInt()
        for (i in 0 until bands) {
            val hz = e.getCenterFreq(i.toShort()) / 1000
            val mb = (profile.gain(nearestBandIndex(hz)) * 100).coerceIn(minMb, maxMb)
            e.setBandLevel(i.toShort(), mb.toShort())
        }
        true
    }.getOrElse { false }

    private fun nearestBandIndex(hz: Int): Int {
        var best = 0
        var diff = Int.MAX_VALUE
        EqProfile.BANDS_HZ.forEachIndexed { i, v ->
            val d = kotlin.math.abs(v - hz)
            if (d < diff) { diff = d; best = i }
        }
        return best
    }

    companion object {
        private const val CHANNELS = 2

        /**
         * MBC 三段的上边界频率，必须递增。
         * 低频段上边界从 250Hz 收到 160Hz：250~500Hz 一旦进压缩，瞬态被压平，
         * 听感就是"闷、挤"。这一改让压缩只管真正的低频，中低留给 EQ 做减法。
         */
        private val MBC_CUTOFF = floatArrayOf(160f, 3000f, 20000f)
    }
}
