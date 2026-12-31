package com.niunine.theme

import android.app.Activity
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 悬浮 Dock 的几何、手势与子胶囊挂载。
 *
 * 胶囊、底栏、子胶囊、触摸层是**四个兄弟 View**，谁都不能独立定尺寸 ——
 * 任何一项漂了就会出现「图标跑到玻璃外面」「子胶囊压着图标」「点不动页签」。
 * 把这些约束收在一处，比散落在 [Theming] 里可靠。
 *
 * ===== 2.3.0 的关键改动：拖的是子胶囊，不是整个 dock =====
 *
 * 用户的定义很明确：「我要的是子胶囊拖动，就是显示车况/社区的这一个胶囊，
 * 而不是整个 dock 推拽」。所以 2.2.0 的「整块胶囊长按拖动」全部删掉：
 *
 * ```
 *  2.2.0                             2.3.0
 *  ┌──────────────────────┐          ┌──────────────────────┐
 *  │ 长按 → 整块跟着手指走 │    →     │ 按住子胶囊横向拖 →    │
 *  │ 松手 → 停在新位置     │          │ 子胶囊在页签间滑动，  │
 *  │                        │          │ 松手吸附，并切页签    │
 *  └──────────────────────┘          └──────────────────────┘
 * ```
 *
 * 为什么这个改动反而是**更安全**的：
 *  2.2.0 的长按拖动必须拦下 DOWN 再等 260ms，这段时间里页签收不到事件，
 *  只能靠事后转发合成事件补救；现在只需判断「横向位移是否超过 slop」，
 *  没超过就把原生手势原样放行，转发路径反而更短。
 *
 * 仍然不 hook `Activity.dispatchTouchEvent`。1.0.4 就是挂在那里的，随后出现
 * 「被检测到闪退」——它是加固产品做方法序言 / ArtMethod 入口校验的重点目标，
 * 为了一个手势去动它，性价比是负的。整个交互只依赖 [DockTouchOverlay]
 * 这个模块自己的 View。
 */
object DockController {

    private var activity: Activity? = null
    private var barRef: View? = null
    private var glassRef: DockGlassView? = null
    private var overlayRef: DockTouchOverlay? = null
    private var dropletRef: DockDropletView? = null
    private var drag: DropletDragController? = null

    /** 这次手势的起点（触摸层坐标，与底栏 1:1 对齐），用来判断「是点击还是划动」。 */
    private var downX = 0f
    private var downY = 0f
    private var movedTooFar = false

    fun currentActivity(): Activity? = activity
    fun droplet(): DockDropletView? = dropletRef

    /** 子胶囊当前停在第几个页签（宿主的 isSelected 不可用时，用它兜底给文字上色）。 */
    fun currentIndex(): Int = drag?.indexTarget?.toInt() ?: 0

    /** 当前底栏 View —— 给 Theming 的选中回调改文字颜色用。 */
    fun currentBar(): View? = barRef

    /**
     * 选中页签变化回调（2.18.5）。
     *
     * 真机点按页签时宿主切换页面，但 `killTabSelected` 已经把四个页签的
     * `isSelected` 全清成 false，`syncSelection` 读不到宿主状态；
     * 结果子胶囊只会等拖拽松手或 400ms 轮询，点击后经常不动/慢半拍。
     * 现在由 [onTouch] 在点击转发后按落点直接算页签并通知这里。
     */
    var onSelectionChanged: ((Int) -> Unit)? = null

    private fun notifySelection(idx: Int) {
        if (idx < 0) return
        runCatching { onSelectionChanged?.invoke(idx) }
    }

    /**
     * 由外部指定选中项。
     *
     * 2.7.0 起 [Config.killTabSelected] 会把页签的 `isSelected` 全部抹掉
     * （宿主就是靠它在 `onDraw` 里画那块「只盖图标」的底色），
     * 于是 [TabRow.selectedIndex] 之后只能返回 -1 —— 位置信息必须由我们喂进来。
     *
     * 调用方 [Theming] 在抹掉之前**先读一次**宿主状态，所以这里拿到的仍然是真实值。
     */
    fun setSelection(idx: Int) {
        val c = drag ?: return
        if (c.isDragging) return
        if (idx < 0) return
        c.animateToIndex(idx)
        notifySelection(idx)
    }

    /** 给金丝雀角标看的尺寸串：装没装上、宽度对不对、页签数几个，一眼就能确认。 */
    fun dropletSizeText(): String {
        val dv = dropletRef ?: return ""
        val lp = dv.layoutParams ?: return ""
        if (lp.width <= 1 || lp.height <= 1) return ""
        val bar = barRef as? ViewGroup
        val n = if (bar != null) TabRow.tabs(bar).size else 0
        return "${lp.width}×${lp.height}/${n}签"
    }

    // ---------------------------------------------------------------- 挂载

    fun attach(act: Activity, bar: View, glass: DockGlassView) {
        activity = act
        barRef = bar
        glassRef = glass
        // 子胶囊的玻璃材质 / 页面内容源来自 glass，页签来自 bar，每次 attach 都同步一次
        val dv = dropletRef
        if (dv != null) dv.bind(glass, bar)
        applyGeometry(bar, glass)
        syncOverlay()
        if (bar is ViewGroup && dv != null) {
            var fresh = false
            if (drag?.isBoundTo(bar) != true) {
                drag = DropletDragController(dv, bar)
                fresh = true
            }
            drag?.pill = glass
            applyDropletGeometry(bar, dv)
            syncSelection(snap = fresh)

            if (!loggedTabs && Config.diag) {
                loggedTabs = true
                val idx = TabRow.selectedIndex(bar)
                Kit.log("[droplet] 页签状态：${TabRow.describe(bar)}")
                Kit.log("[droplet] 选中页签=$idx 几何=${drag?.describe() ?: "（无控制器）"} 宽=${bar.width} 高=${bar.height}")
            }
        }
    }

    private var loggedTabs = false

    /**
     * 由 [Theming] 在插入子胶囊之后调用一次。
     *
     * 2.27.0 起子胶囊挂在页签**之上**（参考实现的 z 序：玻璃 → 页签 → 子胶囊 → 触摸层）：
     * 它按住时要把页签放大后重画进透镜里。
     */
    fun attachDroplet(bar: View, droplet: DockDropletView) {
        glassRef?.let { droplet.bind(it, bar) }
        if (dropletRef !== droplet) {
            dropletRef = droplet
            drag = (bar as? ViewGroup)?.let { DropletDragController(droplet, it) }
        }
        drag?.pill = glassRef
        applyDropletGeometry(bar, droplet)
        syncSelection(snap = true)
    }

    fun bindOverlay(o: DockTouchOverlay) {
        overlayRef = o
        o.setOnTouchListener { _, ev -> onTouch(ev) }
        syncOverlay()
    }

    // ---------------------------------------------------------------- 几何

    /**
     * 把底栏、玻璃、触摸层调成同一块胶囊。
     *
     * 底栏宽度改成固定 dp 之后，四个 `BottomBarTextView`（`width=0dp + weight=1`）
     * 会由 LinearLayout 自动重新均分 —— 读 `activity_main_new.xml` 确认过。
     *
     * 纵向布局（自下而上，单位 px）：
     *
     * ```
     * 窗口底边
     *   ↑ raise            ← 胶囊下缘
     *   ↑ DOCK_VPAD        ← 底栏下缘（页签文字的下边）= 子胶囊下缘
     *   ↑ barHeight        ← 底栏上缘 = 子胶囊上缘
     *   ↑ DOCK_VPAD        ← 胶囊上缘
     * ```
     *
     * 也就是说：胶囊比底栏上下各高 DOCK_VPAD，底栏整体上移 DOCK_VPAD，
     * 让「图标 + 文字」居中的落在胶囊里，而不是贴着胶囊下缘。
     */
    fun applyGeometry(bar: View, glass: View) {
        if (!Config.dockFloating) return
        val d = bar.resources.displayMetrics.density
        val w = (Config.dockWidthDp * d).toInt().coerceAtLeast(1)
        val raise = (Config.dockRaiseDp * d).toInt().coerceAtLeast(0)
        val vpad = (NineTokens.DOCK_VPAD_DP * d).toInt().coerceAtLeast(0)

        // 高度沿用宿主测量值（实测 232px ≈ 58dp）
        val h = bar.height.takeIf { it > 0 }
            ?: (bar.layoutParams?.height?.takeIf { it > 0 } ?: (NineTokens.DOCK_HEIGHT_DP * d).toInt())

        val pad = (NineTokens.DOCK_SHADOW_PAD_DP * d).toInt()
        val pillH = h + vpad * 2                // 胶囊本体高度（px，整数：直接喂 LayoutParams）

        // ===== 玻璃圆头与子胶囊同心（2.27.1）=====
        //
        // 子胶囊高 selH = 底栏高 − 上下各 4dp（50dp），两端半圆半径 = selH/2（25dp）；
        // 玻璃胶囊高 pillH（74dp），两端半圆半径 = pillH/2（37dp）。
        // 之前底栏四个页签把 320dp 铺满、子胶囊与玻璃同宽，子胶囊停在第 0 个页签时
        // 两颗左圆头**贴在同一条边上** —— 半径 25 vs 37、圆心错开 12dp，左端看着
        // 就是两块错开的弧。
        //
        // 让两圆心对齐：页签列（= 子胶囊的行程）左右各内缩「半径差」
        // = (pillH − selH)/2 = 12dp。玻璃本身尺寸不动（仍 320dp，悬浮留白不变），
        // 只在底栏上加左右 padding，四个页签重新均分为 74dp，子胶囊宽也跟着变 74dp。
        // 子胶囊在最左/最右页签时，与玻璃圆头之间是一条等宽 12dp 的月牙缝，
        // 上下留白同样是 12dp（4dp + 8dp vpad），四边曲线完全平行。
        val inset = (4f * d).toInt().coerceAtLeast(1)
        val selH = (minOf(h, pillH) - inset * 2).coerceAtLeast(1)
        val pillPadH = ((pillH - selH) / 2f).roundToInt().coerceAtLeast(0)

        // 底栏上移 vpad，胶囊底边仍停在 raise —— 安全区一点没占
        updateLp(bar, w, h, raise + vpad)
        // 玻璃 View 再向外扩 pad（投影/边缘需要余量），胶囊本体 = pillH。
        // bottomMargin 允许为负（raise 16dp − pad 18dp = −2dp）：以前夹到 0 会让胶囊
        // 实际离底变成 18dp，和底栏中线错开 2dp；现在胶囊中心与底栏中心严格同一条线。
        updateLp(glass, w + pad * 2, pillH + pad * 2, raise - pad)
        syncOverlay()

        // 页签列左右内缩（保留底栏原有上下 padding）。改完整宽度后 LinearLayout
        // 的 weight 会把四个页签重新均分。
        if (bar.paddingLeft != pillPadH || bar.paddingRight != pillPadH) {
            bar.setPadding(pillPadH, bar.paddingTop, pillPadH, bar.paddingBottom)
        }

        // 缩放基准：按住时整条 dock 会同步放大（grow），三者都绕自己的中心缩放。
        // 不能直接读 v.width —— 首次 attach 还没布局，读到 0 会把 pivot 钉在左上角。
        for (v in arrayOf<View>(bar, glass)) {
            val lp = v.layoutParams
            val pw = (if (v.width > 0) v.width else lp?.width ?: 0) / 2f
            val ph = (if (v.height > 0) v.height else lp?.height ?: 0) / 2f
            if (v.pivotX != pw || v.pivotY != ph) {
                v.pivotX = pw
                v.pivotY = ph
            }
        }
    }

    /**
     * 子胶囊的尺寸与落点（2.27.0 按参考 mmliquidglass `syncDropletSize`）。
     *
     * View 大小就是选中胶囊本体：
     * ```
     *  宽 = 单个页签宽（barW / 页签数）           ← 与页签列等宽
     *  高 = 页签列高 − 上下各 4dp                 ← 胶囊嵌在底栏里，比底栏矮 8dp
     *  竖向中心与胶囊 / 底栏严格同一条中线
     * ```
     * 水平位置由 [DropletDragController] 的 `translationX` 驱动（弹簧），
     * 所以这里只能设置宽度和底边距，不能动 left/translationX。
     */
    private fun applyDropletGeometry(bar: View, droplet: View) {
        val d = droplet.resources.displayMetrics.density
        val group = bar as? ViewGroup ?: return

        // **不能直接用 `bar.width`。** 首次挂载时我们刚把底栏的 LayoutParams 改成
        // 固定宽度，但 `bar.width` 还是上一轮的实测值（整屏宽 1440px）——
        // 拿它算 tabWidth 会让子胶囊一秒内宽出一倍，肉眼就是「胶囊先闪一下再缩回去」。
        // LP 里的宽度是我们自己刚写进去的，立刻就是对的。
        val barW = (bar.layoutParams as? FrameLayout.LayoutParams)?.width?.takeIf { it > 0 }
            ?: bar.width.takeIf { it > 0 }
            ?: (Config.dockWidthDp * d).toInt()

        var count = TabRow.tabs(group).size
        if (count < 2) count = group.childCount.coerceIn(1, 6)
        // 页签列 = 底栏宽度 − 左右内缩（同心里公式 pillPadH，见 applyGeometry）
        val tabW = ((barW - group.paddingLeft - group.paddingRight) / count).coerceAtLeast(1)

        // **页签数不可信就地放弃。**
        // 如果 tabs() 和 childCount 都没给出合理的页签数（例如宿主把四个页签塞进
        // 一个容器、或者类名全被加固改了），tabW 会等于整条底栏宽度 ——
        // 子胶囊就变成一整片白，把四个页签的图标和文字全糊住。
        // 那种情况下「没有指示器」远好于「一片白」。日志会把 count/barW 打出来。
        if (tabW <= 0 || count < 2 || tabW * 1.6f >= barW) {
            if (droplet.visibility != View.GONE) {
                droplet.visibility = View.GONE
                Kit.log("[droplet] 页签数不可信 count=$count barW=$barW tabW=$tabW → 隐藏子胶囊")
            }
            return
        }
        if (droplet.visibility != View.VISIBLE) droplet.visibility = View.VISIBLE

        val raise = (Config.dockRaiseDp * d).toInt().coerceAtLeast(0)
        val vpad = (NineTokens.DOCK_VPAD_DP * d).toInt().coerceAtLeast(0)
        val h = bar.height.takeIf { it > 0 } ?: (NineTokens.DOCK_HEIGHT_DP * d).toInt()
        val pillH = h + vpad * 2
        // 参考实现：inset 4dp，高 = min(页签高, 胶囊高) − 8dp，竖向居中
        val inset = (4f * d).toInt().coerceAtLeast(1)
        val selH = (minOf(h, pillH) - inset * 2).coerceAtLeast(1)

        // 玻璃胶囊底边 = raise（[applyGeometry] 里 bottomMargin 允许负值），
        // 子胶囊按距底 (pillH − selH)/2 居中 → 与底栏、胶囊同一条中线，
        // 上下留白和左右月牙缝都是 12dp，端头圆弧同心。
        updateLp(
            droplet, tabW, selH,
            (raise + (pillH - selH) / 2f).toInt().coerceAtLeast(0)
        )
        drag?.setGeometry(tabW.toFloat(), count)
        droplet.pivotX = tabW / 2f
        droplet.pivotY = selH / 2f
    }

    /** 触摸层与底栏严格同位同尺寸 —— 转发合成事件时坐标才能 1:1 对上。 */
    private fun syncOverlay() {
        val o = overlayRef ?: return
        val bar = barRef ?: return
        val lpB = bar.layoutParams as? FrameLayout.LayoutParams ?: return
        val lpO = o.layoutParams as? FrameLayout.LayoutParams ?: return
        if (lpO.width == lpB.width && lpO.height == lpB.height &&
            lpO.bottomMargin == lpB.bottomMargin && lpO.gravity == lpB.gravity
        ) return
        lpO.width = lpB.width
        lpO.height = lpB.height
        lpO.bottomMargin = lpB.bottomMargin
        lpO.leftMargin = 0
        lpO.rightMargin = 0
        lpO.gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        o.layoutParams = lpO
    }

    private fun updateLp(v: View, w: Int, h: Int, bottom: Int) {
        val lp = v.layoutParams as? FrameLayout.LayoutParams ?: return
        val gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        if (lp.width == w && lp.height == h && lp.bottomMargin == bottom &&
            lp.gravity == gravity && lp.leftMargin == 0 && lp.rightMargin == 0
        ) return
        lp.width = w
        lp.height = h
        lp.bottomMargin = bottom
        lp.leftMargin = 0
        lp.rightMargin = 0
        lp.gravity = gravity
        v.layoutParams = lp
    }

    // ------------------------------------------------------- 页签选中同步

    /**
     * 让子胶囊对齐宿主当前的选中页签。
     *
     * 谁会把选中态改掉：① 我们转发的一次点击；② 宿主自己代码里 `setCurrentItem`
     * （从子页面返回、推送拉起某个 tab、崩溃恢复）。②没有任何可挂钩的点，
     * 所以走「读状态」而不是「监听事件」—— [Theming.watchLayout] 每 400ms 在
     * 全局布局时回调一次，读四个 boolean 的成本可以忽略。
     *
     * @param snap true = 直接落位（首次挂载/换页面），false = 有动画地滑过去
     */
    fun syncSelection(snap: Boolean) {
        val bar = barRef as? ViewGroup ?: return
        val c = drag ?: return
        if (c.isDragging) return
        val idx = TabRow.selectedIndex(bar)
        if (idx < 0) {
            // 宿主可能用别的方式表达选中态（换图标 tint 而不是 setSelected）。
            // 那就保持当前位置，绝不要凭猜测乱跳 —— 跳错比不动更糟。
            return
        }
        if (snap) {
            c.snapToIndex(idx)
        } else {
            c.animateToIndex(idx)
        }
        notifySelection(idx)
    }

    /** 首次挂载时调用：除了落位，还要把页签自带的选中底色清掉。 */
    fun firstSyncSelection() = syncSelection(snap = true)

    // ---------------------------------------------------------------- 手势

    /**
     * 触摸层的回调。
     *
     * 三条分支：
     *  1. 横向划动超过 slop → 交给 [DropletDragController]，子胶囊跟手；
     *  2. 纵向划动超过 slop → 判定「用户是想翻页面」，整次手势当作滑走，松手不转发；
     *  3. 什么都没超过 → 松手时把这一下**转发给底栏**，页签走原生点击。
     */
    private fun onTouch(ev: MotionEvent): Boolean {
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = ev.x
                downY = ev.y
                movedTooFar = false
                drag?.onDown(ev.x, ev.y)
                return true
            }

            MotionEvent.ACTION_MOVE -> {
                val consumed = drag?.onMove(ev.x, ev.y) ?: false
                if (!consumed) {
                    val bar = barRef ?: return true
                    val slop = NineTokens.DRAG_SLOP_DP * bar.resources.displayMetrics.density
                    if (abs(ev.x - downX) > slop || abs(ev.y - downY) > slop) movedTooFar = true
                } else {
                    movedTooFar = true
                }
                return true
            }

            MotionEvent.ACTION_UP -> {
                val wasDrag = drag?.onUp(ev.x, ev.y) ?: false
                if (wasDrag) {
                    // 拖拽松手：控制器已经是目标页签，立刻同步文字颜色
                    drag?.let { notifySelection(it.indexTarget.roundToInt()) }
                } else if (!movedTooFar) {
                    replayTap(ev)
                    // 2.18.5：点击转发后按落点直接选页签 —— 不能等宿主 isSelected
                    // （killTabSelected 开着时它永远是 -1，子胶囊会卡住不动）
                    selectTabAtX(ev.x)
                }
                return true
            }

            MotionEvent.ACTION_CANCEL -> {
                drag?.onCancel()
                return true
            }
        }
        return true
    }

    /**
     * 按触摸落点选页签（2.18.5）。
     *
     * 触摸层与底栏同宽同位置（LayoutParams 1:1 同步），四个页签在底栏里等分，
     * 所以 `x / bar.width * count` 就是落点所在页签。直接驱动子胶囊 + 通知文字颜色，
     * 不再依赖宿主是否把 `isSelected` 吐出来。
     */
    private fun selectTabAtX(x: Float) {
        val bar = barRef as? ViewGroup ?: return
        val count = TabRow.tabs(bar).size
        if (count < 2 || bar.width <= 0) return
        // 页签列左右各内缩了 padL（同心里公式），先把落点换算进页签列再取整
        val padL = bar.paddingLeft
        val padR = bar.paddingRight
        val tabW = (bar.width - padL - padR).toFloat() / count
        if (tabW <= 0f) return
        val idx = ((x - padL) / tabW).toInt().coerceIn(0, count - 1)
        drag?.animateToIndex(idx)
        notifySelection(idx)
    }

    /**
     * 短按转发给底栏。
     *
     * 为什么要「合成事件」而不是直接 `performClick()`：页签是宿主自定义的
     * `BottomBarTextView`，它的选中态、涟漪、埋点都挂在真实的
     * DOWN/UP 序列上。直接调 performClick 只会触发 OnClickListener，
     * 观感上是「点了没反应」。合成一对 DOWN/UP 派发给底栏，走的完全是原生路径。
     */
    private fun replayTap(ev: MotionEvent) {
        val bar = barRef ?: return
        runCatching {
            val t = ev.eventTime
            // 触摸层与底栏同尺寸同位置，所以 ev.x / ev.y 可以 1:1 用
            val down = MotionEvent.obtain(t, t, MotionEvent.ACTION_DOWN, ev.x, ev.y, ev.metaState)
            down.source = ev.source
            val up = MotionEvent.obtain(t, t + 16, MotionEvent.ACTION_UP, ev.x, ev.y, ev.metaState)
            up.source = ev.source
            bar.dispatchTouchEvent(down)
            bar.dispatchTouchEvent(up)
            down.recycle()
            up.recycle()
        }.onFailure { Kit.log("[dock] 转发点击失败", it) }
    }

    /** 换 Activity 时把一切复位（子胶囊位置由 [syncSelection] 决定，这里只清缩放）。 */
    fun resetTransforms() {
        dropletRef?.let {
            it.scaleX = 1f
            it.scaleY = 1f
        }
        barRef?.let {
            it.scaleX = 1f
            it.scaleY = 1f
        }
        glassRef?.let {
            it.scaleX = 1f
            it.scaleY = 1f
            it.setInteraction(0f, 0f)
        }
        drag?.let {
            if (!it.isDragging) it.snapToIndex(it.indexTarget.toInt())
        }
    }
}
