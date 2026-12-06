package com.zikai.qinghe.ui

import android.content.Context
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import com.zikai.qinghe.R

/**
 * 手写 UI 的小工具，避免引入 appcompat / material 依赖，保持包体轻量。
 * 视觉规格对齐 MemoDock 备忘录：纯白卡片 + 1px 细线 + 极轻阴影 + 14/18 大圆角。
 */
object Ui {

    fun dp(ctx: Context, v: Float): Int = (v * ctx.resources.displayMetrics.density).toInt()

    fun rounded(ctx: Context, colorRes: Int, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = dp(ctx, radiusDp).toFloat()
            setColor(ctx.getColor(colorRes))
        }

    /** 白卡（浅色）/ 纯色卡（深色）+ 发丝边框。深色模式不要描边，靠底色层次区分即可。 */
    fun cardBg(ctx: Context, radiusDp: Float = 16f): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = dp(ctx, radiusDp).toFloat()
            setColor(ctx.getColor(R.color.surface))
            if (!isNight(ctx)) {
                setStroke(maxOf(1, dp(ctx, 0.6f)), ctx.getColor(R.color.hairline))
            }
        }

    fun isNight(ctx: Context): Boolean =
        (ctx.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES

    fun card(ctx: Context): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(ctx, 14f), dp(ctx, 13f), dp(ctx, 14f), dp(ctx, 13f))
        background = cardBg(ctx)
        // 极轻的投影，只为了和底区分开，不做重阴影
        elevation = dp(ctx, 1f).toFloat()
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(ctx, 9f) }
    }

    fun row(ctx: Context): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(ctx, 14f), dp(ctx, 13f), dp(ctx, 14f), dp(ctx, 13f))
        background = cardBg(ctx, 14f)
        elevation = dp(ctx, 1f).toFloat()
        isClickable = true
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(ctx, 8f) }
    }

    /** 同款卡片样式，但横向排：左边标题占满，右边放开关（纵向 row + weight 会把文字挤成 0 宽） */
    fun rowH(ctx: Context): LinearLayout = row(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    fun title(ctx: Context, text: String, size: Float = 16f): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(ctx.getColor(R.color.text_primary))
        textSize = size
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        includeFontPadding = false
    }

    fun body(ctx: Context, text: String): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(ctx.getColor(R.color.text_muted))
        textSize = 12.5f
        setLineSpacing(dp(ctx, 3f).toFloat(), 1f)
        setPadding(0, dp(ctx, 5f), 0, 0)
        includeFontPadding = false
    }

    fun chip(ctx: Context, text: String, colorRes: Int): TextView = TextView(ctx).apply {
        this.text = text
        setTextColor(ctx.getColor(colorRes))
        textSize = 10.5f
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        background = rounded(ctx, R.color.surface_alt, 999f)
        setPadding(dp(ctx, 8f), dp(ctx, 3f), dp(ctx, 8f), dp(ctx, 3f))
        gravity = Gravity.CENTER
        includeFontPadding = false
    }

    /** 备忘录式小圆点 + 文字（在线态用绿点，失效态用灰点） */
    fun statusDot(ctx: Context, online: Boolean): View = View(ctx).apply {
        background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(ctx.getColor(if (online) R.color.online else R.color.text_faint))
        }
        layoutParams = LinearLayout.LayoutParams(dp(ctx, 6f), dp(ctx, 6f)).apply {
            marginEnd = dp(ctx, 6f)
        }
    }

    /**
     * 深色开关（备忘录里的 toggle 是墨色，不是彩色）。
     * 打开：墨色轨道 + 白滑块；关闭：浅灰轨道。
     */
    /** 自定义开关：开启蓝色，关闭灰色，点击不重建视图 */
    fun toggle(ctx: Context): Toggle = Toggle(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(dp(ctx, 44f), dp(ctx, 26f))
    }

    fun spacer(ctx: Context, heightDp: Float): View = View(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(ctx, heightDp))
    }

    fun horizontal(ctx: Context): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }
}
