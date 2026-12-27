package com.niunine.theme

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.RectF
import android.graphics.drawable.Drawable

/**
 * 内缩圆角底 —— 一块「比 View 小一圈」的圆角矩形。
 *
 * ===== 为什么要自己写，而不是用 InsetDrawable =====
 *
 * `InsetDrawable.getPadding()` 会把内缩量当作 **background padding 反馈给 View**。
 * 这个项目已经被它坑过一次：给 6 个 chip 设 6dp 内缩，每个 View 直接宽了 48px
 * （6dp×2@4x）。在这里后果更严重 —— 目标是给 `CarCtrlLayout` 铺一张卡，
 * 它里面是 4 个按比例排好位置的按钮，View 的 padding 一变，4 个按钮全部错位。
 *
 * 所以这里**刻意不重写 `getPadding`**，让它保持 Drawable 默认的 (0,0,0,0)。
 * 背景画小了，但 layout 尺寸一个像素都不动。
 */
class InsetRoundBg(
    color: Int,
    private val radius: Float,
    private val insetX: Int,
    private val insetTop: Int,
    private val insetBottom: Int = 0,
    /**
     * 底色最大绘制高度（px），0 = 不限制。
     *
     * 为什么需要：`CarCtrlLayout` 是宿主自定义 ViewGroup 的子，我们改父容器高度后
     * 它会跟着变高（实测从 488px 涨到 1000+），白底被拉长，直接盖住了下面的
     * 「位置 / 骑行数据」整张卡。这里给白底一个固定高度，容器多大都不影响观感。
     */
    private val maxHeight: Int = 0,
) : Drawable() {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = color }
    private val rect = RectF()

    override fun draw(canvas: Canvas) {
        val b = bounds
        val top = b.top + insetTop
        var bottom = (b.bottom - insetBottom).toFloat()
        if (maxHeight > 0) {
            val cap = (top + maxHeight).toFloat()
            if (bottom > cap) bottom = cap
        }
        rect.set(
            (b.left + insetX).toFloat(),
            top.toFloat(),
            (b.right - insetX).toFloat(),
            bottom,
        )
        if (rect.width() <= 0f || rect.height() <= 0f) return
        canvas.drawRoundRect(rect, radius, radius, paint)
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java", ReplaceWith("PixelFormat.TRANSLUCENT"))
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
