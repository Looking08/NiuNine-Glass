package com.niunine.theme

import android.view.View
import android.view.ViewParent

/**
 * 几何工具 —— 直接移植自参考模块 `mmliquidglass` 的 `ViewGeom`。
 *
 * 为什么需要它：按住子胶囊时整条 Dock 会按 `1 + 8dp / 宽` 略微放大
 * （参考实现的 `PILL_GROWTH_DP`），而玻璃 / 子胶囊里的着色器全都工作在
 * **未缩放**的本地坐标里。如果直接拿 `getLocationOnScreen()`，拿到的是
 * 放大之后的位置，采样出来的背景会跟着放大、错位，所以这里一律把缩放因子
 * 从位置与比例里除掉。
 */
internal object ViewGeom {

    /** 仅 UI 线程使用。 */
    private val anchor = IntArray(2)

    /**
     * 不含任何缩放的屏幕坐标：一路累加布局偏移与 translationX/Y（减父容器滚动），
     * 直到根 View，再把根的屏幕位置加上去。
     */
    fun unscaledScreenPos(v: View, out: IntArray): Boolean {
        var x = 0f
        var y = 0f
        var cur: View = v
        while (true) {
            val parent = cur.parent as? View ?: break
            x += cur.left + cur.translationX - parent.scrollX
            y += cur.top + cur.translationY - parent.scrollY
            cur = parent
        }
        cur.getLocationOnScreen(anchor)
        out[0] = Math.round(anchor[0] + x)
        out[1] = Math.round(anchor[1] + y)
        return true
    }

    /** `v` 左上角在 `ancestor` 坐标系里的位置（只算布局偏移）。 */
    fun positionIn(v: View, ancestor: View, out: IntArray): Boolean {
        var x = 0f
        var y = 0f
        var cur: View? = v
        while (cur != null && cur !== ancestor) {
            x += cur.left
            y += cur.top
            val p: ViewParent? = cur.parent
            cur = p as? View
        }
        if (cur !== ancestor) return false
        out[0] = Math.round(x)
        out[1] = Math.round(y)
        return true
    }

    /** 这个 View 实际被画出来的缩放（含所有祖先）。 */
    fun cumulativeScale(v: View): Float {
        var s = 1f
        var cur: View? = v
        while (cur != null) {
            s *= Math.abs(cur.scaleX)
            val p: ViewParent? = cur.parent
            cur = p as? View
        }
        return if (s < 0.01f) 1f else s
    }
}
