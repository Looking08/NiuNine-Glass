package com.niunine.theme

import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.RippleDrawable
import android.graphics.drawable.StateListDrawable
import android.view.View
import android.view.ViewGroup
import android.widget.TextView

/**
 * UI 审计 —— 把当前页面**每一个 View 的视觉参数**打进日志。
 *
 * 存在的理由：要「重构 UI」就必须先知道宿主到底用了什么。
 * 小牛的加固包不能反编译出可读的布局，而按类名猜（`endsWith("Card")` 这类）
 * 只覆盖得到我们已经认识的东西 —— 真正常见的按钮、chip、开关、列表行，
 * 名字千奇百怪，猜是猜不全的。
 *
 * 所以换个方向：**先把实际渲染出来的参数倒出来，再按数据写规则**。
 * 每条记录包含：层级缩进、类名、id 名、屏幕位置与尺寸、是否可点击、
 * 背景 Drawable 的类型/填充色/圆角/描边、文字内容/字号/颜色。
 *
 * 打开方式（改文件 + 冷启动，不用重装）：
 * ```
 * adb shell "echo 'uidump=1' > /sdcard/Android/data/com.niu.cloud/files/NiuNine/flags.txt"
 * ```
 * 同一页面签名只打一次，切页签会自动再打一份，所以「依次点四个页签」
 * 就等于收集了四个页面的清单。日志：`.../NiuNine/niunine.log`，行首 `[UI]`。
 */
object UiAudit {

    private var lastSig: String = ""
    @Volatile private var lastAt: Long = 0L

    /** 同一份树只打一次。用「类名 + id + 尺寸」拼签名，不去 hash 全文，便于肉眼比对。 */
    fun maybeDump(root: View) {
        if (!Flags.on("uidump")) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastAt < 500L) return
        val sig = signature(root)
        if (sig == lastSig) return
        lastSig = sig
        lastAt = now
        runCatching { Kit.log(build(root)) }.onFailure { Kit.log("[UI] dump 失败", it) }
    }

    private fun signature(root: View): String {
        val sb = StringBuilder()
        fun rec(v: View, d: Int) {
            if (d > 6) return
            sb.append(v.javaClass.name.hashCode() % 1000).append(',')
            sb.append(v.id).append(',').append(v.width).append('x').append(v.height).append(';')
            if (v is ViewGroup) for (i in 0 until v.childCount) rec(v.getChildAt(i), d + 1)
        }
        rec(root, 0)
        return sb.toString()
    }

    private fun build(root: View): String {
        val sb = StringBuilder()
        val o = IntArray(2)
        root.getLocationOnScreen(o)
        val rootTop = o[1]
        sb.append("[UI] ===== 页面清单 root=${root.javaClass.simpleName} =====\n")
        walk(root, 0, rootTop, sb)
        return sb.toString().trimEnd()
    }

    private fun walk(v: View, depth: Int, rootTop: Int, sb: StringBuilder) {
        if (!v.isShown || v.width <= 0 || v.height <= 0) return
        if (isOwn(v)) return          // 我们自己的玻璃/胶囊/触摸层，不需要审计

        val idName = runCatching { v.resources.getResourceEntryName(v.id) }.getOrNull()
        val o = IntArray(2)
        v.getLocationOnScreen(o)

        sb.append("[UI] ").append("  ".repeat(depth))
            .append(v.javaClass.simpleName)
        if (!idName.isNullOrEmpty()) sb.append('#').append(idName)
        sb.append(' ').append(v.width).append('x').append(v.height)
        // x 也要打：只给宽高的话，「水平居中了没有」这件事根本没法判断
        // （2.11 想把车模居中，靠的就是这个坐标）。
        sb.append(" x=").append(o[0])
        sb.append(" y=").append(o[1] - rootTop)
        if (v.isClickable) sb.append(" C")          // C = clickable
        if (!v.isEnabled) sb.append(" DIS")
        if (v.alpha != 1f) sb.append(" a=").append(v.alpha)

        val bg = describeBg(v.background, 0, v.resources.displayMetrics.density)
        if (bg != null) sb.append(" bg[").append(bg).append(']')

        if (v is TextView) {
            val t = v.text?.toString()?.replace('\n', ' ')?.take(18) ?: ""
            if (t.isNotEmpty()) sb.append(" 「").append(t).append('」')
            sb.append(" ").append(fmtSp(v.textSize, v)).append("sp")
            sb.append(" #").append(hex(v.currentTextColor))
            if (v.typeface?.isBold == true) sb.append(" B")
        }
        sb.append('\n')

        if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1, rootTop, sb)
    }

    private fun isOwn(v: View): Boolean =
        v is DockGlassView || v is DockDropletView || v is DockTouchOverlay

    private fun fmtSp(px: Float, v: View): String {
        val scaled = v.resources.displayMetrics.scaledDensity
        return if (scaled > 0f) String.format("%.1f", px / scaled) else "?"
    }

    private fun hex(c: Int): String = String.format("%08X", c)

    /**
     * 背景描述。**递归拆三层**：胸背常常是
     * `RippleDrawable(StateListDrawable(GradientDrawable))` 这种套娃，
     * 只看最外层只会得到一堆 "RippleDrawable"，等于没看出来任何东西。
     */
    private fun describeBg(d: Drawable?, depth: Int = 0, den: Float = 1f): String? {
        if (d == null || depth > 3) return null
        return when (d) {
            is RippleDrawable -> {
                val inner = describeBg(d.getDrawable(0), depth + 1, den)
                "R!" + (inner ?: "-")
            }
            is StateListDrawable -> {
                val n = runCatching { stateCount(d) }.getOrDefault(-1)
                // 只描述当前状态命中的那一层，否则每个 selector 都会打一大串
                val cur = runCatching {
                    val c = stateCount(d)
                    if (c > 0) describeBg(child(d, c - 1), depth + 1, den) else null
                }.getOrNull()
                "SLD($n){" + (cur ?: "-") + "}"
            }
            is LayerDrawable -> {
                val parts = (0 until d.numberOfLayers).mapNotNull {
                    describeBg(runCatching { d.getDrawable(it) }.getOrNull(), depth + 1, den)
                }
                "Layer[" + parts.joinToString("+") + "]"
            }
            is GradientDrawable -> {
                val sb = StringBuilder("GD")
                runCatching { d.color?.let { sb.append(" fill=").append(hex(it.defaultColor)) } }
                runCatching {
                    val r = d.cornerRadius
                    if (r > 0f) sb.append(" r=").append(String.format("%.1f", r / den))
                    else {
                        val rr = d.cornerRadii
                        if (rr != null) sb.append(" radii=").append(rr.joinToString(",") { String.format("%.1f", it / den) }.take(40))
                    }
                }
                // getStrokeWidth / getStrokeColor 在 compileSdk 里不是公开 API，只能反射
                runCatching {
                    val st = fieldOf(d, "mStrokeWidth") as? Int ?: 0
                    if (st > 0) {
                        val sc = (fieldOf(d, "mStrokeColors") as? android.content.res.ColorStateList)?.defaultColor
                            ?: (fieldOf(d, "mStrokeColor") as? Int) ?: 0
                        sb.append(" stroke=").append(String.format("%.1f", st / den)).append('/').append(hex(sc))
                    }
                }
                runCatching {
                    if (fieldOf(d, "mGradientColors") != null) sb.append(" grad")
                }
                sb.toString()
            }
            is ColorDrawable -> "Color" + hex(d.color)
            else -> "?" + d.javaClass.simpleName
        }
    }

    private fun stateCount(d: StateListDrawable): Int {
        val m = findMethod(d.javaClass, "getStateCount")
        return (m?.invoke(d) as? Int) ?: -1
    }

    private fun child(d: StateListDrawable, i: Int): Drawable? {
        val m = findMethod(d.javaClass, "getStateDrawable", Int::class.javaPrimitiveType!!)
        return m?.invoke(d, i) as? Drawable
    }

    private fun findMethod(c: Class<*>, name: String, vararg types: Class<*>): java.lang.reflect.Method? {
        var cur: Class<*>? = c
        while (cur != null) {
            runCatching {
                val m = cur.getDeclaredMethod(name, *types)
                m.isAccessible = true
                return m
            }
            cur = cur.superclass
        }
        return null
    }

    private fun fieldOf(o: Any, name: String): Any? {
        var cur: Class<*>? = o.javaClass
        while (cur != null) {
            runCatching {
                val f = cur.getDeclaredField(name)
                f.isAccessible = true
                return f.get(o)
            }
            cur = cur.superclass
        }
        return null
    }
}
