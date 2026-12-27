package com.niunine.theme

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.view.View

/**
 * 覆盖在胶囊正上方的透明触摸层。
 *
 * 它存在的理由，是让「整块胶囊都能拖」和「页签照样能点」同时成立，
 * 并且**画面上不出现任何把手**。
 *
 * 为什么不能直接把 OnTouchListener 挂在底栏上：
 * `BottomBarLayout` 是个 ViewGroup，四个页签都在它里面。ViewGroup 的分发规则是
 * 「只有消费了 DOWN 的那个子 View 才会继续收到 MOVE/UP」，一旦页签吃掉了 DOWN，
 * 挂在父容器上的监听器就再也收不到后续事件 —— 拖拽永远起不来。
 * 反过来，如果在胶囊上盖一个 View 且让它吞掉所有事件，页签就点不动了。
 *
 * 所以真正的解法是「吞下来，再按需转发」：
 *  - 短按 → [DockController] 合成一对 DOWN/UP 派发给底栏，页签走原生点击；
 *  - 长按 → 进入拖拽。
 *
 * 本类原本**一个像素都不画**（`setWillNotDraw(true)`）。2.8.3 曾经加过一条 2dp 盖条，
 * 用来遮宿主底栏顶端的分隔线 —— 那个方案在 2.8.4 已经**废弃并默认关闭**
 * （[Config.dockLineCap] 开关保留，语义见下）：
 *
 * ===== 关于底栏顶端那条横线（1.0.3 起用户提过五次）=====
 *
 * 前三次是我们的投影和内侧高光。第四、五次指向的是另一条线，判定过程：
 *
 *  1. 位置是 `y=2840`，而**底栏实际在 `y=2840..3072`** —— 注意底栏是被我们抬高过的，
 *     不是屏幕最底部。之前有一次 View 树 dump 抓在布局生效之前（那时读到 2936），
 *     把方向带偏了一整轮；
 *  2. 线的横向宽度 1278px，正好等于底栏宽度 1280 —— 跟着底栏走的；
 *  3. 逐层排除（2.8.4 的 [Flags] 运行时开关，一次开机内连续对比）：
 *     关玻璃描边、摘页签背景、关 GPU 着色器、清 foreground、清 background —— **都没用**；
 *     只有「底栏整层 INVISIBLE」能让它消失（2840 行由 241 回到 249）。
 *
 * 结论：它由 `BottomBarLayout` 在 `dispatchDraw` 里画，所以 `setWillNotDraw(true)`
 * （只管 `onDraw`）无效、`background` / `foreground` 也无效。
 *
 * 2.8.3 的盖条为什么不行：盖条是**一个常数色**，而玻璃底下是模糊背景、横向亮度本来就在变，
 * 盖上去只是把一条亮线换成一条暗线（亮色 241 vs 周围 249、暗色 26 vs 29），
 * 放大 30 倍依然是一条横贯全宽的带子 —— 等于把投诉原地搬了个位置。
 *
 * 2.8.4 改用 [Theming.neutralizeBar] 里的 `View.setClipBounds`，从 `draw()` 层面
 * 把底栏顶上 3dp 裁掉。本类的盖条于是成了冗余，默认关闭。
 */
class DockTouchOverlay(context: Context) : View(context) {

    private val capPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    init {
        isClickable = true          // 只有 clickable/focusable 才会被当作触摸目标
        isFocusable = false
        setWillNotDraw(false)       // 2.8.3：要画那条盖条了
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        // 不允许被宿主当成「挡住了页签」而拒绝分发
        isSoundEffectsEnabled = false
    }

    /**
     * 宿主顶部分隔线的名义厚度。
     *
     * 注意：2.8.4 之后这条线已由 `setClipBounds` 从源头裁掉，这里只服务于
     * 兜底开关 [Config.dockLineCap]。实测那条带子占 6px（@4x，约 1.5dp），
     * 盖条取 2dp 是为了连抗锯齿的边缘一起压住。
     */
    private fun capHeight(): Float = 2f * resources.displayMetrics.density

    /**
     * 子胶囊 —— 用来把盖条分段。
     *
     * 必要性来自实测：盖条铺成一条（统一色）之后，横线确实没了，
     * 但在子胶囊那一段压出了 251 的色块，而胶囊内部是 255 —— 4 级的台阶，
     * 位置又正好在「胶囊头顶」，等于把用户的投诉原地挪了个位置。
     *
     * 两段色分开算：
     *  - 胶囊外：玻璃面首段色叠页面底色（≈250）
     *  - 胶囊内：子胶囊面叠玻璃面（≈255）
     * 各自和自己所在区域的底色一致，接缝就只剩 1 级。
     */
    var dropletRef: java.lang.ref.WeakReference<View>? = null

    private var lastDl = -2
    private var lastDr = -2

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!Config.dockLineCap) return
        val h = capHeight()
        if (h <= 0f || width <= 0) return
        val night = Skin.dockNight()
        capPaint.color = Skin.dockCap(night)

        val dv = dropletRef?.get()
        // 同一个父容器，坐标直接读 left+translationX，不需要额外换算
        val dl = dv?.let { (it.left + it.translationX).toInt() } ?: -1
        val dr = if (dv != null && dl >= 0) dl + dv.width else -1
        // 拖动时子胶囊在动，而本 View 不会自动重绘 —— 分段边界留在旧位置就会
        // 在胶囊范围内露出一块外层的盖条色。位置一变就再画一帧，代价只有两个矩形。
        if (dl != lastDl || dr != lastDr) {
            lastDl = dl
            lastDr = dr
            postInvalidateOnAnimation()
        }

        if (dl in 0 until width && dr > dl) {
            if (dl > 0) canvas.drawRect(0f, 0f, dl.toFloat(), h, capPaint)
            capPaint.color = Skin.dropletCap(night)
            canvas.drawRect(dl.toFloat(), 0f, dr.toFloat(), h, capPaint)
            if (dr < width) {
                // 记得把颜色换回外层色 —— 漏了这一句，胶囊右侧整段会被涂成子胶囊的白色
                capPaint.color = Skin.dockCap(night)
                canvas.drawRect(dr.toFloat(), 0f, width.toFloat(), h, capPaint)
            }
        } else {
            canvas.drawRect(0f, 0f, width.toFloat(), h, capPaint)
        }
    }

    /** 明暗或色调变了，盖条颜色要跟着变。 */
    fun refreshSkin() {
        invalidate()
    }
}
