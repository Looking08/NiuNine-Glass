package com.niunine.theme

import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PixelFormat
import android.graphics.Shader
import android.graphics.drawable.Drawable

/**
 * 顶部渐隐底：上段**实色**，下段渐变到全透明。
 *
 * ===== 它解决的问题 =====
 *
 * 车况页的标题栏要透明（内容从下面滚过去），但状态栏那 ~54dp 里，
 * 宿主自己铺了一层不透明的品牌淡蓝（实测 #D9E7FA）—— 用户看到的就是
 * 「一滑头顶变蓝、不透明了」。
 *
 * 那层蓝没法从我们这一侧找到对应 View（它不在我们能枚举到的子层级里），
 * 所以反过来做：**在标题栏上盖一层「上实下虚」的底**。
 *
 *  - 上段实色 = 页面底色，把状态栏那一块盖干净；
 *  - 下段渐变到透明 = 标题栏下半部分仍然是透明的，内容照样透上来。
 *
 * 视觉结果就是 iOS 那种「导航栏和内容柔和过渡」，而不是一条硬切的分界线。
 *
 * 为什么不用 `GradientDrawable`：它只支持均匀分布的色标，
 * 做不出「前 55% 全实、后 45% 渐隐」这种需要自定义 position 的渐变。
 */
class TopFadeBg(
    private val color: Int,
    /** 实色段占比（0~1）。低于这个比例的部分完全不透明。 */
    private val solidRatio: Float = 0.55f,
) : Drawable() {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var lastH = -1

    override fun draw(canvas: Canvas) {
        val b = bounds
        val h = b.height()
        if (h <= 0 || b.width() <= 0) return
        if (h != lastH) {
            lastH = h
            val r = (color shr 16) and 0xFF
            val g = (color shr 8) and 0xFF
            val bl = color and 0xFF
            val clear = (0 shl 24) or (r shl 16) or (g shl 8) or bl
            paint.shader = LinearGradient(
                0f, b.top.toFloat(), 0f, b.bottom.toFloat(),
                intArrayOf(color, color, clear),
                floatArrayOf(0f, solidRatio, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        canvas.drawRect(
            b.left.toFloat(), b.top.toFloat(),
            b.right.toFloat(), b.bottom.toFloat(), paint
        )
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
