package com.niunine.theme

import android.content.Context
import android.view.View

/**
 * 拖拽把手 —— 一个**完全透明**的触摸区，视觉上的把手由 [DockGlassView] 自己绘制。
 *
 * 为什么需要它，而不是直接让胶囊可拖：
 *  胶囊本体和底栏是兄弟 View，而底栏的页签在按下时会消费事件，
 *  之后 ViewGroup 只会把 MOVE 投给「已经消费 DOWN 的那个子 View」，
 *  外层的 OnTouchListener 根本收不到后续事件。
 *
 * 1.0.4 的解法是 hook `Activity.dispatchTouchEvent` —— 能拿到完整手势，但代价太大：
 * 那是加固产品做方法序言 / ArtMethod 入口校验的典型目标。实测随后就出现了
 * 「被检测到闪退」。所以 1.0.5 换成这个：**自己的 View 接自己的手势，零框架钩子**。
 *
 * 尺寸刻意做小（96x20dp，贴在胶囊顶部中央）：页签的图标和文字在垂直中线上，
 * 不会和这块区域重叠，所以点击、长按、滑动全部保持原样。
 */
class DockGripView(context: Context) : View(context) {

    init {
        // 必须可点击，才会在 dispatchTouchEvent 里被当作目标并回调 OnTouchListener
        isClickable = true
        isFocusable = false
        // 不画任何东西：把手由玻璃自己画，否则会出现两层
        setWillNotDraw(true)
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
    }
}
