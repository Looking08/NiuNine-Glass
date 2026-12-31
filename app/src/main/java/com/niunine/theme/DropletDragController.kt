package com.niunine.theme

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
     * 那个 padding 也跟着没了。于是位置对、alpha=1、willNotDraw=false，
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
 * 子胶囊的按住 / 拖动控制器（2.27.0 参照 `mmliquidglass DropletDragController` 重写）。
 *
 * 五条独立弹簧，参数与参考实现 / KernelSU `DampedDragAnimation` 完全一致：
 *
 * ```
 *  value    spring(1.0, 1000)   位置，单位是「页签」而不是像素
 *  velocity spring(0.5,  300)   归一化速度 → 拉伸
 *  press    spring(1.0, 1000)   按压进度
 *  scaleX   spring(0.6,  250)
 *  scaleY   spring(0.7,  250)
 * ```
 *
 * 两个和旧版不同的地方：
 *  - **位置以页签为单位**（0..N-1），速度按页签跨度归一化，任何屏宽/页签数下手感一致；
 *  - **松手要等**：按住先放大到 78/56，位置几乎到位之后才让 press/scale 回落
 *    （`releasePending` + `SETTLE_FRACTION`），甩出去是「一次动作」而不是「滑一段再缩一下」。
 *
 * 没有独立的「透镜 View」了 —— 透镜就在 [DockDropletView] 自己的 onDraw 里，
 * 由 press 弹簧驱动（progress），所以不需要在按下瞬间抓条带位图。
 * 页签点击依然走 [DockTouchOverlay] → [DockController] 的原生转发；只有横向移动
 * 超过 touchSlop 才接管成拖动。
 */
class DropletDragController(
    private val droplet: View,
    private val tabRow: ViewGroup,
) {

    private companion object {
        /** KernelSU: pressedScale = 78dp / 56dp。 */
        const val PRESSED_SCALE = 78f / 56f
        /** KernelSU: release() waits until within 2.5% of the range. */
        const val SETTLE_FRACTION = 0.025f
        /** 速度拉伸上限。 */
        const val STRETCH_LIMIT = 0.2f
        /** 按住时整条胶囊的生长量：`grow = 1 + 8dp / 胶囊宽 * p`。 */
        const val PILL_GROWTH_DP = 8f
    }

    /** 外层玻璃：按压高光 + 整体同步放大。 */
    var pill: DockGlassView? = null

    private val density = droplet.resources.displayMetrics.density
    private val touchSlop = ViewConfiguration.get(droplet.context).scaledTouchSlop

    private val mValue = Spring(1f, 1000f, 0.001f, 0f)
    private val mVelocity = Spring(0.5f, 300f, 0.01f, 0f)
    private val mPress = Spring(1f, 1000f, 0.001f, 0f)
    private val mScaleX = Spring(0.6f, 250f, 0.001f, 1f)
    private val mScaleY = Spring(0.7f, 250f, 0.001f, 1f)

    private var tabWidth = 0f
    private var count = 1

    private var downX = 0f
    private var downY = 0f
    private var dragStartValue = 0f
    private var dragging = false
    private var releasePending = false

    private var frameScheduled = false
    private var lastFrameNs = 0L
    private var lastSampleMs = 0L
    private var lastSampleValue = 0f

    // 拖动流畅度自测（日志用）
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

    /** 直接落到某个页签（首次挂载、切页面回来时用，不要动画）。 */
    fun snapToIndex(index: Int) {
        val v = index.coerceIn(0, count - 1).toFloat()
        mValue.snapTo(v)
        mVelocity.snapTo(0f)
        mPress.snapTo(0f)
        mScaleX.snapTo(1f)
        mScaleY.snapTo(1f)
        releasePending = false
        apply()
    }

    /** 滑到某个页签（宿主的选中项变了时用，要有动画）。 */
    fun animateToIndex(index: Int) {
        if (dragging || tabWidth <= 0f) return
        val v = index.coerceIn(0, count - 1).toFloat()
        if (abs(mValue.target - v) < 0.01f) return
        press()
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
        if (overDroplet(x)) {
            releasePending = false
            press()
            schedule()
        } else {
            schedule()
        }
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
            release()
            return false
        }
        // KernelSU 的 onDragStopped：跳到最近的页签，松手只做一次「等到位再回落」
        val target = mValue.target.coerceIn(0f, (count - 1).toFloat()).roundToInt()
        mValue.animateTo(target.toFloat())
        mVelocity.animateTo(0f)
        dragging = false
        release()
        if (dragFrames > 2) {
            Kit.log(
                "[droplet] 拖动 ${dragFrames + 1}帧 最大间隔=${"%.1f".format(dragMaxGapMs)}ms " +
                    "目标=$target"
            )
        }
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
            mVelocity.animateTo(0f)
            dragging = false
        }
        release()
    }

    /** 手指落在子胶囊上才给按压反馈；落在别的页签上只是「准备点它」，不该炸开。 */
    private fun overDroplet(x: Float): Boolean {
        if (tabWidth <= 0f) return false
        val w = dropletWidth()
        if (w <= 0f) return false
        // 触摸层与底栏 1:1 对齐：x 是底栏本地坐标
        val leftInBar = droplet.left + droplet.translationX - tabRow.left
        return x >= leftInBar && x <= leftInBar + w
    }

    private fun dropletWidth(): Float =
        (droplet.layoutParams?.width ?: 0).takeIf { it > 0 }?.toFloat()
            ?: droplet.width.toFloat()

    // ------------------------------------------------------------------ 动画

    private fun press() {
        lastSampleMs = 0L
        mPress.animateTo(1f)
        mScaleX.animateTo(PRESSED_SCALE)
        mScaleY.animateTo(PRESSED_SCALE)
    }

    private fun release() {
        // KernelSU 按住缩放一直保持到子胶囊几乎到位才松开
        releasePending = true
        schedule()
    }

    private fun maybeFinishRelease() {
        if (!releasePending || dragging) return
        val threshold = max((count - 1f) * SETTLE_FRACTION, 0.001f)
        if (abs(mValue.value - mValue.target) > threshold) return
        releasePending = false
        mPress.animateTo(0f)
        mScaleX.animateTo(1f)
        mScaleY.animateTo(1f)
    }

    private fun schedule() {
        if (frameScheduled) return
        frameScheduled = true
        lastFrameNs = 0L
        Choreographer.getInstance().postFrameCallback(frameCallback)
    }

    private fun onFrame(frameNs: Long) {
        frameScheduled = false
        val dt = if (lastFrameNs == 0L) 1f / 60f else ((frameNs - lastFrameNs) / 1e9f).coerceIn(0f, 0.064f)
        lastFrameNs = frameNs
        if (dragging) {
            if (dragLastNs != 0L) {
                val gap = (frameNs - dragLastNs) / 1_000_000f
                if (gap > dragMaxGapMs) dragMaxGapMs = gap
                dragFrames++
            }
            dragLastNs = frameNs
        }

        var running = mValue.update(dt)
        sampleVelocity()
        running = mVelocity.update(dt) || running
        running = mPress.update(dt) || running
        running = mScaleX.update(dt) || running
        running = mScaleY.update(dt) || running

        apply()
        maybeFinishRelease()

        // 回落刚刚开始，要把 press / scale 又跑起来的状态也算进来
        running = running || mPress.running || mScaleX.running || mScaleY.running ||
            mValue.running || mVelocity.running
        if (running || releasePending || dragging) {
            frameScheduled = true
            Choreographer.getInstance().postFrameCallback(frameCallback)
        }
    }

    /** 速度按「页签 / 秒」归一化（除以页签跨度），用来驱动拉伸。 */
    private fun sampleVelocity() {
        val now = SystemClock.uptimeMillis()
        if (lastSampleMs == 0L) {
            lastSampleMs = now
            lastSampleValue = mValue.value
            return
        }
        val dtMs = now - lastSampleMs
        if (dtMs < 8f) return
        val perSecond = (mValue.value - lastSampleValue) * 1000f / dtMs
        mVelocity.animateTo(perSecond / max(1f, count - 1f))
        lastSampleMs = now
        lastSampleValue = mValue.value
    }

    // ------------------------------------------------------------------ 应用

    private fun apply() {
        if (tabWidth <= 0f) return
        val glass = pill
        val p = mPress.value
        val pillW = glass?.pillWidthPx() ?: 0
        val growBase = if (pillW > 0) pillW.toFloat() else count * tabWidth
        val grow = 1f + (PILL_GROWTH_DP * density / growBase) * p

        // 居中布局下子胶囊的自然左缘是 (P − tabW) / 2，底栏左缘是 (P − n·tabW) / 2：
        // 抵消后就是 (value + 0.5 − n/2) · tabW；整体放大时同步乘 grow。
        val tx = grow * (mValue.value + 0.5f - count / 2f) * tabWidth
        droplet.translationX = tx

        // KernelSU:
        //   scaleX /= 1 − (velocity * 0.75).coerceIn(−0.2, 0.2)
        //   scaleY *= 1 − (velocity * 0.25).coerceIn(−0.2, 0.2)
        val v = mVelocity.value / 10f
        val along = (v * 0.75f).coerceIn(-STRETCH_LIMIT, STRETCH_LIMIT)
        val across = (v * 0.25f).coerceIn(-STRETCH_LIMIT, STRETCH_LIMIT)
        droplet.scaleX = grow * mScaleX.value / (1f - along)
        droplet.scaleY = grow * mScaleY.value * (1f - across)

        // 透镜、wash、内阴影都跟着 press 进度
        val dv = droplet as? DockDropletView
        if (dv != null) {
            dv.setProgress(p)
            // translationX 移动不会触发 onDraw，按住时每帧刷新让折射跟着手指走
            dv.refresh()
        }

        // 整条 dock 按住时微微生长（参考实现：只长玻璃层；这里玻璃 + 页签 + 子胶囊同步）
        setGrow(tabRow, grow)
        if (glass != null && glass.width > 0) {
            setGrow(glass, grow)
            // 子胶囊中心在玻璃 View 坐标里（高光位置）
            val dropletW = dropletWidth()
            val centre = droplet.left + tx + dropletW * 0.5f - glass.left - glass.padPxFloat()
            glass.setInteraction(p, centre)
        }
    }

    private fun setGrow(v: View, grow: Float) {
        if (abs(grow - 1f) > 0.0005f) {
            v.scaleX = grow
            v.scaleY = grow
        } else if (v.scaleX != 1f || v.scaleY != 1f) {
            v.scaleX = 1f
            v.scaleY = 1f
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
