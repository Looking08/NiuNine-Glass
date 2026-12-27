package com.niunine.theme

import android.graphics.Color
import android.os.SystemClock
import android.view.Choreographer
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * 底栏的四个页签。整条 dock 里只有这几颗 View 是「页签」。
 *
 * 为什么不能简单地 `getChildAt(i)`：底栏是宿主的 `BottomBarLayout`，除了四个
 * `BottomBarTextView` 之外，某些版本还会塞一条全宽的分隔线进去。全宽的那条一旦
 * 被当成「第 0 个页签」，子胶囊就会永远停在最左端。
 *
 * 所以过滤分两级：先按精确类名挑（`com.niu.cloud.main.bottombar.BottomBarTextView`），
 * 挑到 2 个以上就认为类名匹配可用；否则退化为「可见 + 有宽度 + 宽度不到底栏 60%」，
 * 这条经验规则对分隔线、占位 View 都成立。
 */
internal object TabRow {

    /**
     * 找出底栏里的页签。
     *
     * **必须容忍「页签被套了一层容器」。**
     * `activity_main_bottom` 里 `BottomBarLayout` 的直接子 View 未必就是四个
     * `BottomBarTextView` —— 只要某个版本给它们套一个全宽 FrameLayout，
     * `getChildAt(i)` 就只能拿到那一个容器：
     *
     * ```
     * BottomBarLayout 1440x232
     *   └── FrameLayout 1440x232        ← 只有一个孩子，宽度 100% 会被过滤掉
     *         ├── BottomBarTextView 360x232
     *         ├── BottomBarTextView 360x232
     *         └── ...
     * ```
     *
     * 此时 `tabs()` 返回空、`count` 退化成 `childCount = 1`、`tabW = barW` ——
     * 子胶囊就变成**一整片白铺满整个底栏**，把四个页签的图标和文字全糊住。
     * 这一版向下找一层，正是为了堵这条路径。
     */
    fun tabs(bar: ViewGroup): List<View> {
        val direct = pick(bar)
        if (direct.size >= 2) return direct
        for (i in 0 until bar.childCount) {
            val c = runCatching { bar.getChildAt(i) }.getOrNull() as? ViewGroup ?: continue
            val deep = pick(c)
            if (deep.size >= 2) return deep
        }
        return direct
    }

    private fun pick(g: ViewGroup): List<View> {
        val exact = ArrayList<View>(5)
        val loose = ArrayList<View>(5)
        val w = g.width
        for (i in 0 until g.childCount) {
            val c = runCatching { g.getChildAt(i) }.getOrNull() ?: continue
            if (c.visibility != View.VISIBLE) continue
            if (c.javaClass.name == NineTokens.CLS_BOTTOM_ITEM) {
                exact.add(c)
            } else if (w <= 0 || c.width <= 0 || c.width < w * 0.6f) {
                // w / c.width 为 0 时不拿宽度做判断 —— 底栏还没测量时，
                // 一律先按「可见」收下，等下一轮布局再修正。宁可暂时多认一个，
                // 也不能因为「宽度还是 0」就把四个页签全过滤掉（那会让胶囊宽成一整条）。
                loose.add(c)
            }
        }
        return if (exact.size >= 2) exact else loose
    }

    fun tabAt(bar: ViewGroup?, index: Int): View? {
        bar ?: return null
        val list = tabs(bar)
        return list.getOrNull(index)
    }

    fun selectedIndex(bar: ViewGroup?): Int {
        bar ?: return -1
        return tabs(bar).indexOfFirst { it.isSelected }
    }

    /**
     * 把四个页签的状态打出来。
     *
     * 子胶囊停在哪，完全取决于「宿主怎么表达选中态」。小牛实测是 `setSelected`，
     * 但这是**没有契约的** —— 换个版本可能改成 `setActivated`，或者干脆换图标 tint
     * 而不动任何 View 状态。真到了那一步，这份日志就是唯一能直接指出问题的东西，
     * 而不是再去猜「为什么胶囊不跟着走」。
     */
    fun describe(bar: ViewGroup): String {
        val list = tabs(bar)
        if (list.isEmpty()) return "（没找到页签）"
        return list.withIndex().joinToString(" | ") { (i, v) ->
            "$i:${v.javaClass.simpleName} sel=${v.isSelected} act=${v.isActivated} " +
                "w=${v.width}${if (v is android.widget.TextView) " \"${v.text}\"" else ""}"
        }
    }

    /**
     * 清掉页签自带的选中态底色。
     *
     * 小牛的 `BottomBarTextView` 在选中时会给自己上一层浅灰底（它自己的
     * `state_selected` 背景）。2.3.0 之前没有子胶囊，这层底就是唯一的选中提示；
     * 现在子胶囊接管了这件事，两层叠在一起就是用户反复提到的「灰色区域」。
     *
     * ===== 2.5.3：为什么不再用 `setBackgroundColor(TRANSPARENT)` =====
     *
     * 实机 dump（2.5.2）证明四个页签**既不是 TextView、也没有任何子 View** ——
     * 图标和文字全部由 `BottomBarTextView.onDraw` 自己画。这种自绘控件通常靠
     * `background` 携带的 padding 来定位内容。
     *
     * 而 `setBackgroundColor(TRANSPARENT)` 会把 drawable **整个换成一个 ColorDrawable**，
     * 那个 padding 也跟着没了。于是位置对、alpha=1、`willNotDraw=false`，
     * 屏幕上却一个图标一个字都没有 —— 内容被画到了别处。
     * （2.5.1/2.5.2 两版连续踩在这个点上，最后是靠 dump 出「没有子 View」才推出来的。）
     *
     * 现在改成**留住 drawable、只把 alpha 归零**：像素一样不出现，
     * 但 padding / 测量结果 / 触摸区域全部保持宿主原样。
     * `mutate()` 是必须的 —— 四个页签很可能共用同一个 drawable 实例，
     * 不 mutate 会把宿主的其他状态一起改掉。
     *
     * @return 清掉的数量
     */
    fun clearHighlight(bar: ViewGroup): Int {
        var n = 0
        for (t in tabs(bar)) {
            // 2.6.4：`foreground` 也要清。
            //
            // 之前只清了 background，实测图标那 104px 的灰块依然在（233 vs 243）。
            // 小牛的 `BottomBarTextView` 是自绘控件，选中态很可能挂在 `foreground` 上 ——
            // 那一层在内容**之上**、background 之下的语义里，清 background 碰不到它。
            runCatching {
                val fg = t.foreground
                if (fg != null && fg.alpha != 0) fg.mutate().alpha = 0
            }
            val bg = t.background ?: continue
            runCatching {
                if (bg.alpha == 0) return@runCatching
                // 2.6.3：回到 alpha 归零。
                //
                // 试过 `t.background = null`，结果图标和文字**一起消失** ——
                // 说明这个 background 不只是「选中底色」，它还参与页签内容的绘制
                // （`BottomBarTextView` 的图标文字就是靠它渲染的）。
                // 所以只能让它透明，不能把它拿掉。
                //
                // 注意：这也意味着宿主那块「只盖住图标」的选中底色**没法只删一半**。
                // 子胶囊因此不再自己铺灰底（见 DockDropletView），
                // 避免出现「我们的整块灰 + 它的图标块」两层叠在一起的分层感。
                bg.mutate().alpha = 0
                n++
            }
        }
        return n
    }

}

/**
 * 子胶囊的拖动 + 动画控制器。
 *
 * 设计完全对照参考模块 `mmliquidglass` 的 `DropletDragController`，核心思想只有一条：
 *
 * > **子胶囊的位置用一个「页签索引」的连续浮点数表示，不是像素。**
 *
 * 所有动作（手指跟手、松手吸附、切换页签时滑过去）都只做一件事 —— 改这个数的目标值，
 * 然后交给弹簧去追。带来三个直接好处：
 *  - 底栏宽度变了（横竖屏、不同机型）不用重算任何位移公式；
 *  - 拖到一半松手，`round(value)` 天然就是最近的页签，不需要判断方向或速度；
 *  - 吸附动画和手指跟手共用同一条曲线，中间没有任何「动画接管」的跳变。
 *
 * ```
 * value = 0.0 ─────── 1.0 ─────── 2.0 ─────── 3.0
 *          车况        社区        牛市        我的
 *          └─ 每 1.0 对应一个页签宽度，translationX = (value + 0.5 - n/2) * tabWidth
 * ```
 *
 * 手势策略（和「整块 dock 拖动」的区别在这里）：
 *  - **不需要长按**。横向位移超过 touchSlop 且大于纵向位移就直接抢；
 *  - 纵向拖动一律不抢 —— 页签区域只有 77dp 高，抢错了用户就翻不动页面；
 *  - 没抢到的情况下，松手时把事件转发给底栏（见 `DockController.replayTap`），
 *    页签点击、涟漪、埋点全部走宿主原生路径。
 */
class DropletDragController(
    private val droplet: View,
    private val tabRow: ViewGroup,
    /**
     * 按住时冒出来的玻璃透镜（2.18.0）。没有它也不影响拖动，只是少了那颗透镜。
     *
     * 之所以是 `var` 而不是构造参数：透镜 View 由 [Theming] 在底栏挂载之后才插进来，
     * 控制器往往已经建好了。改一个字段比「销毁控制器重建」安全得多 ——
     * 重建会把当前的位移/速度全丢掉，肉眼就是「拖到一半突然跳回起点」。
     */
    var lens: DockLensView? = null,
) {

    private companion object {
        /** 按下时的横向膨胀。8% 在 80dp 宽的胶囊上是 6.4dp，刚好越过内缩量，读得出「被按住」。 */
        const val PRESSED_SCALE = 1.08f

        /**
         * 速度拉伸的上限。参考实现是 0.35（「手指移得快，透镜沿运动方向拉长最多 35%」）。
         * 2.18.0 之前是 0.2 —— 那时没有透镜，胶囊本体被拉长 20% 就已经像橡皮了。
         */
        const val STRETCH_LIMIT = 0.35f

        /** 吸附的容差，单位是「页签数」。比一像素的零头大、比半格小。 */
        const val SETTLE_FRACTION = 0.025f

        /** 松手后保留多少手指速度（参考实现 0.6）。保留得越多，甩出去冲过头越明显。 */
        const val THROW_KEEP = 0.6f
    }

    private val density = droplet.resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(droplet.context).scaledTouchSlop

    // ---- 弹簧：位移 / 拉伸速度 / 按压 / 两个轴的缩放 / 透镜
    //
    // 位移弹簧 2.18.0 换成**欠阻尼**：k=260、ζ=0.55。
    // 参考实现就是这么给的（「阻尼比 0.55，松手会冲过头一点再回来」）。
    // 之前是 ζ=1.0（临界阻尼）—— 干净，但也完全没有「甩」的手感：
    // 手指一松，胶囊是「滑过去停住」，而不是「冲过去、弹回来一点」。
    private val mValue = Spring(0.55f, 260f, 0.0015f, 0f)
    private val mVelocity = Spring(1f, 300f, 0.01f, 0f)
    private val mPress = Spring(1f, 1000f, 0.001f, 0f)
    private val mScaleX = Spring(0.6f, 250f, 0.001f, 1f)
    private val mScaleY = Spring(0.7f, 250f, 0.001f, 1f)

    /** 透镜的出现程度。k=420、ζ=0.62：比位移弹簧更硬、更少回弹（参考实现同值）。 */
    private val mLens = Spring(0.62f, 420f, 0.001f, 0f)

    private var tabWidth = 0f
    private var count = 1

    private var downX = 0f
    private var downY = 0f
    private var dragStartValue = 0f
    private var dragging = false

    private var frameScheduled = false
    private var lastFrameNs = 0L
    private var lastSampleMs = 0L
    private var lastSampleValue = 0f
    private var releasePending = false

    // 2.21.2 拖动流畅度自测：记录一段拖动里的帧数与最大帧间隔。
    private var dragFrames = 0
    private var dragMaxGapMs = 0f
    private var dragLastNs = 0L

    val isDragging: Boolean get() = dragging
    val indexValue: Float get() = mValue.value
    val indexTarget: Float get() = mValue.target

    /** 底栏会被换 Activity 换掉，控制器必须跟着重建 —— 否则会一直往旧 View 上写字。 */
    fun isBoundTo(bar: ViewGroup): Boolean = tabRow === bar

    private val frameCallback = Choreographer.FrameCallback { ns -> onFrame(ns) }

    // ------------------------------------------------------------------ 几何

    /** 底栏尺寸确定后调一次。tabWidth 变化时把 value 夹回合法区间，不重置动画。 */
    fun setGeometry(width: Float, tabCount: Int) {
        val c = tabCount.coerceAtLeast(1)
        val changed = tabWidth != width || count != c
        tabWidth = width
        count = c
        if (changed) {
            mValue.snapTo(mValue.value.coerceIn(0f, (c - 1).toFloat()))
            apply()
        }
    }

    /**
     * 透镜的两个档位尺寸（px）：从「选中胶囊」长到「透镜」。
     *
     * 2.21.7：宽高**同一倍率**（[NineTokens.LENS_W_RATIO]）等比放大，透镜和选中胶囊
     * 宽高比一致（1.45）→ 放大后仍是两端半圆、中间平行的半圆矩形；之前高度挂在外层
     * 胶囊上（1.28）算出 396×379 的准方框，radius=短边/2 后像一颗圆球。
     */
    fun setLensSizes(selW: Float, selH: Float) {
        selWpx = selW
        selHpx = selH
        val k = NineTokens.LENS_W_RATIO
        lens?.setSizes(selW, selH, selW * k, selH * k)
    }

    /** 选中胶囊的可见宽度 / 高度（px）—— 透镜是它们整体 × [NineTokens.LENS_W_RATIO]。 */
    private var selWpx = 0f
    private var selHpx = 0f
    fun selWidthPx(): Float = selWpx
    fun selHeightPx(): Float = selHpx

    /** 直接落到某个页签（首次挂载、切页面回来时用，不要动画）。 */
    fun snapToIndex(index: Int) {
        val v = index.coerceIn(0, count - 1).toFloat()
        mValue.snapTo(v)
        mVelocity.snapTo(0f)
        mPress.snapTo(0f)
        mScaleX.snapTo(1f)
        mScaleY.snapTo(1f)
        mLens.snapTo(0f)
        apply()
    }

    /** 滑到某个页签（宿主自己换了页签时用，要有动画）。 */
    fun animateToIndex(index: Int) {
        if (dragging || tabWidth <= 0f) return
        val v = index.coerceIn(0, count - 1).toFloat()
        if (abs(mValue.target - v) < 0.01f) return
        /*
         * 这里**不能**调 press()：它会长出透镜。
         *
         * 宿主换页签时（`setSelection`）也会走到这条路径，而它可能是每次布局回调都来一发。
         * 2.18.0 第一版就是这么写的，结果是：不动屏幕，透镜也会一直挂在那儿 ——
         * 因为 `press()` 把 mLens 推到 1，而收尾的 `maybeFinishRelease()` 只清按压、不清透镜。
         * 现在透镜只由**真实手指按下**驱动，程序化换页签只做一次「轻轻弹一下」。
         */
        press(raiseLens = false)
        mValue.animateTo(v)
        mVelocity.animateTo(0f)
        releasePending = true
        schedule()
    }

    // ------------------------------------------------------------------ 手势

    fun onDown(x: Float, y: Float) {
        downX = x
        downY = y
        dragging = false
        releasePending = false
        if (overDroplet(x)) press()
        schedule()
    }

    /**
     * @return true 表示这次 MOVE 已经被子胶囊消费（拖动中），调用方不要再做别的判断
     */
    fun onMove(x: Float, y: Float): Boolean {
        if (tabWidth <= 0f) return false
        if (dragging) {
            mValue.animateTo(
                (dragStartValue + (x - downX) / tabWidth).coerceIn(0f, (count - 1).toFloat())
            )
            schedule()
            return true
        }
        val dx = x - downX
        val dy = y - downY
        if (abs(dx) > touchSlop && abs(dx) > abs(dy)) {
            dragging = true
            dragStartValue = mValue.target
            dragFrames = 0
            dragMaxGapMs = 0f
            dragLastNs = 0L
            press()
            schedule()
            return true
        }
        return false
    }

    /**
     * @return true 表示这次手势是一次「拖动结束」，调用方不要再把它当成点击转发
     */
    fun onUp(x: Float, y: Float): Boolean {
        if (!dragging) {
            unpress()
            return false
        }
        val target = mValue.target.coerceIn(0f, (count - 1).toFloat()).roundToInt()
        mValue.animateTo(target.toFloat())
        // 松手保留 60% 的手指速度：甩得越快，冲过头越多（参考实现同一条）。
        // mVelocity 是「归一化到 0..1 页签跨度」的，乘回去才是弹簧认的单位。
        val throwV = mVelocity.value * max(1f, count - 1f) * THROW_KEEP
        mValue.fling(throwV.coerceIn(-12f, 12f))
        mVelocity.animateTo(0f)
        dragging = false
        if (dragFrames > 2) {
            Kit.log(
                "[droplet] 拖动 ${dragFrames + 1}帧 最大间隔=${"%.1f".format(dragMaxGapMs)}ms " +
                    "目标=$target"
            )
        }
        unpress()

        // 只有真的换了页签才点，否则会在当前页再触发一次回退栈/埋点。
        val tab = TabRow.tabAt(tabRow, target)
        if (tab != null && !tab.isSelected) {
            runCatching { tab.performClick() }
            Kit.log("[droplet] 拖拽松手 → 页签 $target")
        }
        return true
    }

    fun onCancel() {
        if (dragging) {
            val target = mValue.target.coerceIn(0f, (count - 1).toFloat()).roundToInt()
            mValue.animateTo(target.toFloat())
            dragging = false
        }
        unpress()
    }

    /** 手指落在当前选中页签上才给按压反馈；落在别的页签上只是「准备点它」，不该炸开。 */
    private fun overDroplet(x: Float): Boolean {
        if (tabWidth <= 0f) return false
        val center = (mValue.target + 0.5f) * tabWidth
        return abs(x - center) < tabWidth * 0.5f
    }

    // ------------------------------------------------------------------ 动画

    /**
     * @param raiseLens true = 真实手指按下，冒出透镜；false = 程序化换页签，只弹一下
     */
    private fun press(raiseLens: Boolean = true) {
        lastSampleMs = 0L
        mPress.animateTo(1f)
        mScaleX.animateTo(PRESSED_SCALE)
        mScaleY.animateTo(PRESSED_SCALE)
        // ② 冒出透镜：按下就抓条带 + 让透镜弹簧长出来。
        //    条带必须在 DOWN 里**同步**抓 —— 晚一帧就是「先弹白球、下一帧才变玻璃」。
        if (raiseLens && lens != null && mLens.target < 0.5f) {
            lens?.captureNow()
            mLens.animateTo(1f)
        }
        schedule()
    }

    private fun unpress() {
        releasePending = true
        // 松手透镜缩回。参考实现：缩回和长出用同一条弹簧，只是目标值不同 ——
        // 所以「按一下马上松」也有一次完整的冒出-收回，不会跳。
        mLens.animateTo(0f)
        schedule()
    }

    private fun schedule(keepClock: Boolean = false) {
        if (frameScheduled) return
        frameScheduled = true
        // 2.21.2：只有「从静止重新起步」才清掉帧时钟。原来每帧尾部都 reset，
        // 导致 dt 永远是 1/60 —— 在 120Hz/LTPO 屏上弹簧每帧仍按 16.7ms 推进，
        // 动画速度随刷新率/掉帧抖动（看起来就是滑动一顿一顿）。
        if (!keepClock) lastFrameNs = 0L
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    private fun onFrame(ns: Long) {
        frameScheduled = false
        val dt = if (lastFrameNs == 0L) 1f / 60f else ((ns - lastFrameNs) / 1e9f).coerceIn(0f, 0.064f)
        lastFrameNs = ns
        if (dragging) {
            if (dragLastNs != 0L) {
                val gap = (ns - dragLastNs) / 1_000_000f
                if (gap > dragMaxGapMs) dragMaxGapMs = gap
                dragFrames++
            }
            dragLastNs = ns
        }

        mValue.update(dt)
        sampleVelocity()
        mVelocity.update(dt)
        mPress.update(dt)
        mScaleX.update(dt)
        mScaleY.update(dt)
        mLens.update(dt)
        apply()
        maybeFinishRelease()

        val alive = mValue.running || mVelocity.running || mPress.running ||
            mScaleX.running || mScaleY.running || mLens.running || releasePending || dragging
        if (alive) schedule(keepClock = true)
    }

    /**
     * 逐帧采样速度，用来做「甩动拉伸」。
     *
     * 用 `mValue` 的实际变化量而不是手指位移：手指停下后胶囊还会滑一段，
     * 那一段也应该带动拉伸，否则拉伸会在手指离开的瞬间就断掉。
     */
    private fun sampleVelocity() {
        val now = SystemClock.uptimeMillis()
        if (lastSampleMs == 0L) {
            lastSampleMs = now
            lastSampleValue = mValue.value
            return
        }
        val dt = (now - lastSampleMs).toFloat()
        if (dt < 10f) return
        mVelocity.animateTo(((mValue.value - lastSampleValue) * 1000f / dt) / max(1f, count - 1f))
        lastSampleMs = now
        lastSampleValue = mValue.value
    }

    private fun maybeFinishRelease() {
        if (!releasePending || dragging) return
        val tol = max((count - 1f) * SETTLE_FRACTION, 0.001f)
        if (abs(mValue.value - mValue.target) > tol) return
        releasePending = false
        mPress.animateTo(0f)
        mScaleX.animateTo(1f)
        mScaleY.animateTo(1f)
        // 透镜必须在这里也收回去：手势路径有 unpress() 兜着，程序化路径只能靠这条。
        mLens.animateTo(0f)
    }

    /**
     * 把弹簧状态写成 View 属性。
     *
     * 位移公式 `(value + 0.5 - n/2) * tabWidth` 的推导：
     * 子胶囊用 `CENTER_HORIZONTAL` 摆在父容器里，自然左边缘是 `(P - w)/2`；
     * 目标是「第 i 个页签的中心」= `barLeft + (i + 0.5) * tabWidth`，其中
     * `barLeft = (P - n*tabWidth)/2`。两式相减，`P` 和 `w` 全部约掉，
     * 只剩这一项 —— 所以**子胶囊宽度怎么改都不影响定位**。
     */
    private fun apply() {
        if (tabWidth <= 0f) return

        val tx = (mValue.value + 0.5f - count / 2f) * tabWidth
        val moved = droplet.translationX != tx
        droplet.translationX = tx

        // 2.18.5：透镜冒出时选中胶囊淡出（参考包 `selA = max(0, 1 - a * 1.6)`），
        // 否则灰色实心胶囊会从透镜边缘漏出来，和透镜里的画面叠成两层。
        val wantAlpha = (1f - mLens.value * 1.6f).coerceIn(0f, 1f)
        if (kotlin.math.abs(droplet.alpha - wantAlpha) > 0.004f) droplet.alpha = wantAlpha

        // 速度拉伸：沿运动方向拉长、垂直方向压扁。
        //
        // 2.18.0：上限 0.2 → 0.35，而且**由透镜出现程度门控**。
        // 参考实现里那个 gate 是 `min(1, amt * 1.5)` —— 透镜还没冒出来时不拉伸，
        // 否则「按住不放、手指不动」也会因为残留速度把胶囊拉长，看起来很脏。
        val gate = kotlin.math.min(1f, mLens.value * 1.5f).coerceIn(0f, 1f)
        val stretch = (mVelocity.value / 10f).coerceIn(-STRETCH_LIMIT, STRETCH_LIMIT) * gate
        val sx = (0.75f * stretch).coerceIn(-STRETCH_LIMIT, STRETCH_LIMIT)
        val sy = (stretch * 0.25f).coerceIn(-STRETCH_LIMIT, STRETCH_LIMIT)
        droplet.scaleX = mScaleX.value / (1f - sx)
        droplet.scaleY = mScaleY.value * (1f - sy)

        // 2.18.0：按压只影响内缘高光与阴影（着色器里的参数）；
        // 2.18.5：新参考包的选中胶囊是灰色实心，按压不改外观，这里保留调用以维持接口。
        (droplet as? DockDropletView)?.setPress(mPress.value)

        /*
         * 透镜跟着子胶囊横向走。
         *
         * 两者都是 `Gravity.CENTER_HORIZONTAL` 的子 View，所以**位移量可以直接赋过去**，
         * 不需要管各自宽度差多少 —— 居中布局下同一个 translationX 就是同一个中心。
         */
        lens?.let {
            it.translationX = droplet.translationX
            it.setAmount(mLens.value)
            /*
             * 2.18.6：位移变化也要强制重绘透镜。
             *
             * 只改 translationX 时 Android 往往只移动已有 display list，不会重跑
             * onDraw；而透镜的采样矩阵是在 onDraw 里按「当前 View 窗口坐标」重建的
             * （BitmapShader 的 localMatrix 要把条带钉在底栏上）。
             * 不重绘的话，透镜里的画面会像印在球上一样跟着球走，不会随位置
             * 重新采样底栏内容 —— 就是「滑动子胶囊时不能实时渲染底部」。
             */
            if (moved) it.invalidate()
        }
    }

    /** 便于在日志里一眼看出「现在停在哪、目标在哪」。 */
    fun describe(): String =
        "value=%.3f target=%.3f tabW=%.1f n=$count dragging=$dragging".format(
            mValue.value, mValue.target, tabWidth
        )
}

/** 让 `MotionEvent` 的可读性更好一点：日志里直接打 action 名。 */
internal fun MotionEvent.actionName(): String = when (actionMasked) {
    MotionEvent.ACTION_DOWN -> "DOWN"
    MotionEvent.ACTION_MOVE -> "MOVE"
    MotionEvent.ACTION_UP -> "UP"
    MotionEvent.ACTION_CANCEL -> "CANCEL"
    else -> "A$actionMasked"
}
