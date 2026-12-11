package com.zikai.qinghe.ui

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import com.zikai.qinghe.R

/**
 * 手写 UI 的小工具，避免引入 appcompat / material 依赖，保持包体轻量。
 *
 * 视觉规格对齐 One UI 8（参考 UnlockAI 那种样式）：
 *  - 深色是纯黑底 + #1B1B1D 胶囊卡，不描边、不投影，靠色阶分层
 *  - 卡片大圆角（26dp），整行可点，左边一个 44dp 圆形图标
 *  - 标题 17sp 中粗，副标题 12.5sp 次级灰，右侧胶囊开关
 */
object Ui {

    /** 平板/横屏时内容列的最大宽度，超过就居中收窄，避免卡片被拉成一条 */
    const val MAX_CONTENT_DP = 620f

    /** screenWidthDp >= 600 视为宽屏（平板 / 折叠屏展开 / 手机横屏） */
    fun isWide(ctx: Context): Boolean =
        ctx.resources.configuration.screenWidthDp >= 600

    /** 宽屏下把整页内容收成一列并居中；窄屏原样返回 */
    fun wrapColumn(ctx: Context, content: View): View {
        if (!isWide(ctx)) return content
        val frame = FrameLayout(ctx)
        val lp = FrameLayout.LayoutParams(
            dp(ctx, MAX_CONTENT_DP), FrameLayout.LayoutParams.WRAP_CONTENT
        )
        lp.gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        frame.addView(content, lp)
        return frame
    }

    /** 全局统一的控件内边距：左右 20dp、上下 15dp。所有卡片/行/滑杆都按这个来 */
    const val PAD_H = 20f
    const val PAD_V = 15f

    fun dp(ctx: Context, v: Float): Int = (v * ctx.resources.displayMetrics.density).toInt()

    fun rounded(ctx: Context, colorRes: Int, radiusDp: Float): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = dp(ctx, radiusDp).toFloat()
            setColor(ctx.getColor(colorRes))
        }

    /** One UI 的卡片：大圆角、无描边 */
    fun cardBg(ctx: Context, radiusDp: Float = 30f): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = dp(ctx, radiusDp).toFloat()
            setColor(ctx.getColor(R.color.surface))
        }

    fun isNight(ctx: Context): Boolean =
        (ctx.resources.configuration.uiMode and android.content.res.Configuration.UI_MODE_NIGHT_MASK) ==
            android.content.res.Configuration.UI_MODE_NIGHT_YES

    fun card(ctx: Context): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(ctx, 18f), dp(ctx, 14f), dp(ctx, 18f), dp(ctx, 14f))
        background = cardBg(ctx)
        // One UI 不叠阴影：大圆角外侧的阴影会糊出一圈脏边
        elevation = 0f
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(ctx, 10f) }
    }

    fun row(ctx: Context): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.VERTICAL
        setPadding(dp(ctx, PAD_H), dp(ctx, PAD_V), dp(ctx, PAD_H), dp(ctx, PAD_V))
        background = cardBg(ctx, 22f)
        elevation = 0f
        isClickable = true
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT,
            LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(ctx, 9f) }
    }

    /** 同款卡片样式，但横向排：左边标题占满，右边放开关 */
    fun rowH(ctx: Context): LinearLayout = row(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    /**
     * 图标底盘：正圆（参考图就是正圆，圆角方会显得"新潮"但不是这个味道）。
     * 未激活时加一圈极淡描边，深色底上才不至于糊成一团。
     */
    fun iconCircle(
        ctx: Context,
        iconRes: Int,
        bgRes: Int = R.color.surface_alt,
        tintRes: Int = R.color.on_accent
    ): FrameLayout =
        FrameLayout(ctx).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(ctx.getColor(bgRes))
                if (bgRes == R.color.surface_alt) {
                    setStroke(maxOf(1, dp(ctx, 0.8f)), ctx.getColor(R.color.divider))
                }
            }
            layoutParams = LinearLayout.LayoutParams(dp(ctx, 46f), dp(ctx, 46f))
            addView(ImageView(ctx).apply {
                setImageResource(iconRes)
                imageTintList = ColorStateList.valueOf(ctx.getColor(tintRes))
                layoutParams = FrameLayout.LayoutParams(dp(ctx, 24f), dp(ctx, 24f), Gravity.CENTER)
            })
        }

    fun title(ctx: Context, text: String, size: Float = 17f): TextView = TextView(ctx).apply {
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

    /** 自绘开关：新版的尺寸更扁更长（56×32），开启蓝色 */
    fun toggle(ctx: Context): Toggle = Toggle(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(dp(ctx, 56f), dp(ctx, 32f))
    }

    fun spacer(ctx: Context, heightDp: Float): View = View(ctx).apply {
        layoutParams = LinearLayout.LayoutParams(1, dp(ctx, heightDp))
    }

    fun horizontal(ctx: Context): LinearLayout = LinearLayout(ctx).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER_VERTICAL
    }

    /**
     * 点按反馈：CONTEXT_CLICK 是系统给"列表项/开关"用的那一档，
     * 比 KEYBOARD_TAP 更轻，比 LONG_PRESS 更短，符合 One UI 的手感。
     * 用户在系统设置里关掉"触摸震动"时，performHapticFeedback 会自动不生效。
     */
    fun tap(v: View) {
        v.performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK)
    }

    /**
     * 详情页头部：返回箭头 + 左上角小标题。
     * 二级页面不抢戏 —— 大标题留给首页，这里 20sp 就够。
     */
    fun pageHeader(ctx: Context, heading: String, onBack: () -> Unit): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(ctx, 4f), dp(ctx, 10f), 0, dp(ctx, 10f))
        }
        val back = title(ctx, "\u2039", 26f).apply {
            setTextColor(ctx.getColor(R.color.text_primary))
            setPadding(dp(ctx, 6f), 0, dp(ctx, 10f), dp(ctx, 4f))
            isClickable = true
            setOnClickListener {
                performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK)
                onBack()
            }
        }
        row.addView(back)
        row.addView(title(ctx, heading, 20f).apply {
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
        })
        return row
    }

    /**
     * 分组卡片：一个卡片里放多行，行之间自动加内缩分隔线。
     * One UI 的设置页是这种「组」的结构，而不是每行一张卡。
     */
    class Group(ctx: Context) : LinearLayout(ctx) {
        init {
            orientation = VERTICAL
            background = cardBg(ctx, 24f)
            elevation = 0f
            layoutParams = LayoutParams(
                LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(ctx, 14f) }
        }

        fun addRow(row: View) {
            if (childCount > 0) addView(divider(context))
            addView(row)
        }
    }

    fun divider(ctx: Context): View = View(ctx).apply {
        setBackgroundColor(ctx.getColor(R.color.divider))
        layoutParams = LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, maxOf(1, dp(ctx, 0.5f))
        ).apply {
            marginStart = dp(ctx, PAD_H)
            marginEnd = dp(ctx, PAD_H)
        }
    }

    /** 组内标准行：左标题（可选副标题），右侧留给你塞箭头/开关 */
    fun settingRow(ctx: Context, heading: String, subtitle: String? = null): LinearLayout {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(ctx, PAD_H), dp(ctx, PAD_V), dp(ctx, PAD_H), dp(ctx, PAD_V))
            minimumHeight = dp(ctx, 56f)
        }
        val col = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        col.addView(title(ctx, heading, 15.5f))
        if (subtitle != null) {
            col.addView(title(ctx, subtitle, 12.5f).apply {
                setTextColor(getColor(ctx, R.color.text_muted))
                typeface = Typeface.create("sans-serif", Typeface.NORMAL)
                setPadding(0, dp(ctx, 4f), 0, 0)
            })
        }
        row.addView(col, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
        return row
    }

    private fun getColor(ctx: Context, res: Int): Int = ctx.getColor(res)

    /** 右侧的行尾箭头 */
    fun chevron(ctx: Context): TextView = title(ctx, "\u203a", 20f).apply {
        setTextColor(ctx.getColor(R.color.text_faint))
    }

    /** 页面顶部内边距：One UI 的标题离状态栏更远一些 */
    fun topInset(ctx: Context, extraDp: Float): Int {
        // 平板本来就宽高充裕，顶部留白按比例收一点，不然第一屏全是空的
        val extra = if (isWide(ctx)) extraDp * 0.5f else extraDp
        val id = ctx.resources.getIdentifier("status_bar_height", "dimen", "android")
        val bar = if (id > 0) ctx.resources.getDimensionPixelSize(id) else dp(ctx, 24f)
        return bar + dp(ctx, extra)
    }
}
