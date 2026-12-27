package com.niunine.theme

import android.app.Activity
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.TextView

/**
 * 金丝雀：一个 6 秒后自动消失的小角标，用来回答「模块到底有没有跑起来」。
 *
 * 为什么需要它：
 *  1.0.1 的反馈是「勾选了作用域，但 App 没有任何变化」。这句话实际上混合了两种
 *  完全不同的故障：
 *    (a) 模块根本没被注入 —— 需要查 LSPosed 作用域/入口声明；
 *    (b) 注入了但匹配规则一条都没命中 —— 需要查 View 树和类名。
 *  两者的修法完全相反，不先分辨就改代码等于赌博。
 *
 *  角标只有在 (b) 及更后面的阶段才会出现（它由 [Theming.decorate] 调用），
 *  所以：看到角标 = 注入成功；看不到 = 注入失败。一句话定性，不用再猜。
 *
 * 正式使用时把 `Config.canary` 关掉即可，它不在「九号视觉」的交付范围内。
 */
object Canary {

    private const val TAG = "NiuNine.canary"

    fun attach(act: Activity) {
        if (!Config.canary) return
        runCatching {
            val decor = act.window?.decorView as? ViewGroup ?: return
            if (decor.findViewWithTag<View>(TAG) != null) return

            val p = { v: Float -> (v * act.resources.displayMetrics.density).toInt() }
            // 角标上直接写版本号和子胶囊的实际尺寸。
            // 2.4.0 加这一行的原因很实在：用户报「没有任何变化」时，第一件要排除的
            // 就是「到底装上了没有」。看到 2.4.0 才算装上；看到 320×264 才算胶囊尺寸对；
            // 看到 1280 就是页签数判断错了 —— 一行字，三种结论。
            val size = DockController.dropletSizeText()
            val tv = TextView(act).apply {
                tag = TAG
                text = "NiuNine ${Config.VERSION} ✔" + if (size.isEmpty()) " 已注入" else " 胶囊 $size"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 11f)
                setTextColor(Color.WHITE)
                setPadding(p(10f), p(5f), p(10f), p(5f))
                background = GradientDrawable().apply {
                    cornerRadius = p(13f).toFloat()
                    setColor(0xD9111111.toInt())
                }
                alpha = 0f
            }
            val lp = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.END
            ).apply {
                topMargin = p(40f)
                rightMargin = p(10f)
            }
            decor.addView(tv, lp)

            tv.animate().alpha(1f).setDuration(140).withEndAction {
                tv.animate().alpha(0f).setDuration(420).setStartDelay(3200).withEndAction {
                    runCatching { (tv.parent as? ViewGroup)?.removeView(tv) }
                }.start()
            }.start()

            Kit.log("[canary] 角标已显示 v=${Config.VERSION} 胶囊=${size.ifEmpty { "未挂载" }}")
        }.onFailure { Kit.log("[canary] 显示失败", it) }
    }
}
