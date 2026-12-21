package com.zikai.qinghe.ui

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.View
import com.zikai.qinghe.R

/**
 * 自绘开关。
 *
 * 系统 Switch 的 track drawable 自带半透明 alpha，tint 上去颜色会被冲淡（蓝色变浅蓝），
 * 所以这里直接画：轨道颜色可控，动画 140ms，点击不触发任何重排。
 */
class Toggle(context: Context) : View(context) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val colorOn = context.getColor(R.color.switch_on)
    private val colorOff = context.getColor(R.color.text_faint)
    // One UI 的滑块恒为白色，深色底上才立得起来
    private val colorThumb = Color.WHITE

    private val density = resources.displayMetrics.density
    private val trackH = 32f * density
    private val trackW = 56f * density
    private val pad = 3f * density

    /** 0 = 关，1 = 开；中间值用于动画 */
    private var progress = 0f
    private var checkedState = false
    private var animator: ValueAnimator? = null

    var onCheckedChange: ((Boolean) -> Unit)? = null

    var isChecked: Boolean
        get() = checkedState
        set(value) {
            if (checkedState == value) return
            checkedState = value
            animateTo(if (value) 1f else 0f)
            onCheckedChange?.invoke(value)
        }

    init {
        isClickable = true
        isFocusable = true
    }

    /** 首次渲染/强制回弹时直接落到目标状态，并取消残留动画，避免滑块被旧动画带偏 */
    fun setCheckedWithoutAnimation(value: Boolean) {
        animator?.cancel()
        animator = null
        checkedState = value
        progress = if (value) 1f else 0f
        invalidate()
    }

    private fun animateTo(target: Float) {
        animator?.cancel()
        animator = ValueAnimator.ofFloat(progress, target).apply {
            duration = 140
            addUpdateListener {
                progress = it.animatedValue as Float
                invalidate()
            }
            start()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        setMeasuredDimension(trackW.toInt(), trackH.toInt())
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val r = h / 2f

        // 轨道：关闭灰 → 开启蓝，按 progress 插值
        paint.style = Paint.Style.FILL
        paint.alpha = 255
        paint.color = blend(colorOff, colorOn, progress)
        canvas.drawRoundRect(0f, 0f, w, h, r, r, paint)

        // 滑块：白色 + 极轻投影，浅色轨道上也能立起来
        val thumbR = r - pad
        val x = pad + thumbR + progress * (w - 2 * pad - 2 * thumbR)
        paint.color = Color.BLACK
        paint.alpha = 28
        canvas.drawCircle(x, r + density * 0.7f, thumbR, paint)
        paint.alpha = 255
        paint.color = colorThumb
        canvas.drawCircle(x, r, thumbR, paint)
    }

    private fun blend(from: Int, to: Int, t: Float): Int {
        val a = (Color.alpha(from) + (Color.alpha(to) - Color.alpha(from)) * t).toInt()
        val r = (Color.red(from) + (Color.red(to) - Color.red(from)) * t).toInt()
        val g = (Color.green(from) + (Color.green(to) - Color.green(from)) * t).toInt()
        val b = (Color.blue(from) + (Color.blue(to) - Color.blue(from)) * t).toInt()
        return Color.argb(a, r, g, b)
    }

    override fun performClick(): Boolean {
        if (!isEnabled) return false
        performHapticFeedback(android.view.HapticFeedbackConstants.CONTEXT_CLICK)
        isChecked = !isChecked
        return super.performClick()
    }

    /** 让无障碍 / 自动化工具仍把它识别成开关 */
    override fun getAccessibilityClassName(): CharSequence = "android.widget.Switch"
}
