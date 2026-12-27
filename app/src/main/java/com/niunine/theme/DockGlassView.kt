package com.niunine.theme

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.os.SystemClock
import android.view.View
import android.view.ViewTreeObserver
import java.lang.ref.WeakReference

/**
 * 液态玻璃 Dock —— 悬浮在底栏背后的一块真玻璃。
 *
 * 它不是底栏的父容器，而是插在底栏下面一层的兄弟 View：
 * 底栏本体被刷成完全透明（连续刷，防止宿主改回去），我们只在它背后画玻璃。
 *
 * ===== 2.18.0：推翻重构 =====
 *
 * 上一版的 onDraw 是六步叠加：氛围光 → 12 层手工投影 → 白面打底 → 采样/模糊 →
 * AGSL → 两条描边。浅色页面上这套的组合结果就是用户说的三句话：
 *
 * > 「底栏和子胶囊都不是液态的，底部的阴影也是异常，还有一条横线挡住」
 *
 * 逐条对账：
 *
 * | 现象 | 真正的来源 |
 * |---|---|
 * | 一条横线 | 12 层投影每层 top 不同，在胶囊上沿叠出一条连续灰带；再加上「上缘近实白」的描边 |
 * | 底部阴影异常 | 同上 + 氛围光（彩色径向渐变），两端叠出脏绿/脏蓝块 |
 * | 不是液态 | AGSL 只作用在采样位图上、并被 tint / 描边 / 打底色层层盖住，折射看不出来 |
 *
 * 现在 onDraw 只剩两件事：**采样**（拿真背景）和 **一次着色器**（形状 + 阴影 +
 * 折射 + 色散 + 高光全在里面算完）。见 [GlassShader.SURFACE]。
 * 任何「再叠一层会更好看」的念头都要先过一遍这条：**浅色背景上，叠加 = 变脏**。
 *
 * ===== 三档降级（运行时选）=====
 *
 * ```
 *   LIQUID  API 33+  RuntimeShader(AGSL)：真背景采样 + 折射 + 色散 + 内缘高光
 *   BLUR    API 31–32 金字塔模糊位图铺满胶囊 + 一条极淡内缘
 *   FROST   API 29–30 低分辨率采样上采样（廉价磨砂）+ 极淡内缘
 * ```
 *
 * 降级档做不到折射（那需要着色器），但至少**形状和阴影仍然来自同一个 SDF**，
 * 不会有台阶和横线 —— 丑得干净，比漂亮地脏着好。
 */
class DockGlassView(context: Context) : View(context) {

    private enum class Tier { LIQUID, BLUR, FROST }

    private var barRef: WeakReference<View>? = null
    private var contentProvider: (() -> View?)? = null

    /**
     * 采样倍率（2.21.4）。
     *
     * 2.21.3 统一用 0.12（199×81）：抓帧快，但静止时也停在 0.12 —— 7 成背景透出来时
     * 每个采样点就是 8 个设备像素，双线性也救不回块状马赛克。
     *
     * 现在分两档：
     * - 滚动/交互中：0.20（约 330 宽），抓一帧 1~2ms，动起来时够用；
     * - 停稳 140ms 后：0.45（约 680 宽），重新抓一张清晰的，之后一直用它显示。
     * 滚动停下 160ms 再触发高清重抓 + 透镜条带预抓（[settleRunnable]）。
     */
    private val SAMPLE_SCROLL = 0.16f
    private val SAMPLE_IDLE = 0.45f

    /** 距最后一次滚动/布局/切页不足这个时间算「正在动」，用低档采样。 */
    private val MOVING_GAP_MS = 140L

    /** 两次重抓之间的最小间隔（2.21.3）。14ms：120Hz 约 60fps 背景刷新。 */
    private val CAPTURE_MIN_GAP_MS = 14L

    /**
     * 重内容（X5 WebView）滚动时多抓的上方剩余行程（dp），供 [shiftByScroll] 平移用。
     *
     * 实测加行程会把整页软件重画从 ~20ms 拉到 30~56ms；而且向上多抓的内容只对
     * 「反向滑动」有用，对「手指上滑、内容上移」的主方向毫无帮助（缺的是屏幕下方
     * 还没出现的内容）—— 所以加上行程得不偿失，直接用位图自身那圈 ~230px 的余量
     * 平移，行程用完就夹在边界上（磨砂玻璃里是略旧的背景），停稳后再高清重抓。
     */
    private val HEAVY_RUNWAY_DP = 0f
    private val SETTLE_MS = 160L

    private var raw: Bitmap? = null
    private var blurred: Bitmap? = null
    private var lastCapture = 0L
    private var lastChangeAt = 0L
    private var lastGeometryIdle = false
    private var lastScale = 0f

    // ---- 重内容（WebView）滚动位移缓存（2.21.4）----
    /** 内容里是否存在 WebView（软件重画一次 20~30ms，滚动期间不能每帧整页重抓）。 */
    private var heavy = false
    private var scrollerRef: WeakReference<View>? = null
    /** 当前显示的是位移后的位图；null = 直接用 [blurred]。 */
    private var shifted: Bitmap? = null
    private var shiftA: Bitmap? = null
    private var shiftB: Bitmap? = null
    private val shiftPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val shiftCanvases = HashMap<Bitmap, Canvas>(2)
    private var appliedShiftPx = 0f
    private var baseScrollY = 0
    private var needsSettleRefresh = false

    /**
     * 是否需要重新抓背景。
     *
     * 2.21.2：以前只要玻璃被 invalidate 就抓（且 66ms 就能再抓一次）：页面滚动时
     * `OnScrollChangedListener` 每帧都 invalidate，于是 UI 线程每 66ms 就在软件画布上
     * 把整棵页面树重画一遍 + 做金字塔模糊 —— 正是「滑动的时候一卡一卡」的来源。
     * 现在只有「背景真的变了」（滚动/首次/换肤）才置脏，且按 [CAPTURE_MIN_GAP_MS] 节流。
     */
    private var captureDirty = true

    /**
     * 每次成功重抓背景递增。
     *
     * 透镜的条带位图里包含 `drawSoftware` 画出来的玻璃背景，所以玻璃重抓后透镜的缓存
     * 不能再复用（见 [DockLensView.captureNow]）。
     */
    var captureGeneration = 0
        private set

    private var slowCaptureLoggedAt = 0L

    // 采样成本统计（每 20 次打一行，方便判断能否逐帧抓）。
    /** 彻底停稳后回调（高清重抓完成后再闹钟一次，才叫「停稳」——给透镜预抓条带用）。 */
    var onBackdropSettled: (() -> Unit)? = null
    private val settleRunnable = Runnable {
        // 停稳后若当前还是低清/位移缓存（最近一次整页抓帧不是高清静止档），
        // 先补一张高清抓帧；抓帧完成会重新 postDelayed 本 runnable，下次再预抓条带。
        if (!lastGeometryIdle || lastScale != SAMPLE_IDLE || needsSettleRefresh) {
            lastChangeAt = 0L
            captureDirty = true
            postInvalidateOnAnimation()
        } else {
            onBackdropSettled?.invoke()
        }
    }

    private var statCount = 0
    private var statSum = 0L
    private var statMax = 0L

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val fallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)

    // 逐帧抓背景时不能每帧 new 对象：GC 停顿本身就是掉帧来源（2.21.3）。
    private val myLoc = IntArray(2)
    private val contentLoc = IntArray(2)
    private var capCanvas: Canvas? = null
    private var capCanvasBmp: Bitmap? = null
    private val blitRect = RectF()
    private val blurSizes = IntArray(12)

    /** 胶囊本体（View 内边距之内的那一块）。 */
    private val rect = RectF()
    private val pillPath = Path()
    private val backdropMatrix = Matrix()
    private val shaderSize = FloatArray(2)
    private val shaderCenter = FloatArray(2)
    private val backOffTmp = FloatArray(2)
    private val backTexelTmp = FloatArray(2)

    /**
     * 采样区域（**玻璃 View 坐标**）。
     *
     * 2.18.1：它不再等于胶囊本体，而是「胶囊 + 四周 30dp 余量」。
     * 折射与外缘高光都要读形状**外面**的像素，只抓胶囊那么大一块就必然 CLAMP 出死色带。
     * 三个 View 的采样矩阵全部由它派生（见 [snapshotMatrix]），不再各自假设 `(pad, pad)`。
     */
    private val capRect = RectF()

    private val padPx: Float get() = dp(NineTokens.DOCK_SHADOW_PAD_DP)

    /**
     * 流动动画的驱动窗口。
     *
     * 玻璃的 AGSL 每帧都要重算，如果常驻重绘就是拿续航换一点点流光 —— 不值得。
     * 所以只在「拖拽中 + 松手回弹后」这个窗口里跑动画，静置时彻底停帧。
     */
    private var liquidUntil = 0L
    private val bornAt = SystemClock.elapsedRealtime()

    private val tier: Tier = when {
        Config.forceTier in 1..30 -> Tier.FROST
        Config.forceTier in 31..32 -> Tier.BLUR
        Config.forceTier >= 33 -> Tier.LIQUID
        Build.VERSION.SDK_INT >= 33 -> Tier.LIQUID
        Build.VERSION.SDK_INT >= 31 -> Tier.BLUR
        else -> Tier.FROST
    }

    private var reportedTier = false

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setWillNotDraw(false)
    }

    // ------------------------------------------------------------------ 绑定

    fun bind(bar: View, contentProvider: (() -> View?)? = null) {
        barRef = WeakReference(bar)
        this.contentProvider = contentProvider
        raw?.recycle()
        raw = null
        blurred = null
        lastCapture = 0L
        lastChangeAt = 0L
        lastGeometryIdle = false
        heavy = false
        scrollerRef = null
        resetShift()
        captureDirty = true
        watchScroll()
        invalidate()
    }

    /** 触发一段流动动画（拖拽、按下、回弹时调用）。 */
    fun pulseLiquid(ms: Long = 900L) {
        liquidUntil = SystemClock.elapsedRealtime() + ms
        postInvalidateOnAnimation()
    }

    /**
     * 给「选中胶囊」用的采样源。
     *
     * 子胶囊（[DockDropletView]）就浮在这块玻璃上，它要折射的其实是**玻璃背后的页面内容**，
     * 而不是玻璃本身 —— 拿这张位图去采样，胶囊里就会出现比周围更清晰一点的内容，
     * 读起来是「一块凸起来的玻璃」，而不是「一块灰底板」。
     */
    fun snapshot(): Bitmap? = displayBitmap()

    /**
     * 采样位图 → **玻璃 View 坐标**的矩阵（2.18.1）。
     *
     * 兄弟 View（子胶囊）以前是硬编码「位图 (0,0) 对应玻璃的 (pad, pad)」，
     * 采样区域一扩就不再成立。改成由玻璃自己给出映射，谁要用谁 `postTranslate`
     * 到自己那套坐标 —— 只有一个地方知道「这张位图对应哪一块屏幕」。
     */
    fun snapshotMatrix(out: Matrix): Boolean {
        val b = displayBitmap() ?: return false
        if (capRect.width() <= 0f || b.width <= 0) return false
        out.reset()
        out.postScale(capRect.width() / b.width, capRect.height() / b.height)
        out.postTranslate(capRect.left, capRect.top)
        return true
    }

    private var scrollWatcher: ViewTreeObserver.OnScrollChangedListener? = null
    private var layoutWatcher: ViewTreeObserver.OnGlobalLayoutListener? = null
    private var watchedContent: WeakReference<View>? = null

    /** 页面切换/内容布局变化后调用：下一帧重抓背景（否则玻璃会一直停留在上一个页面）。 */
    fun invalidateBackdrop() {
        lastChangeAt = SystemClock.elapsedRealtime()
        lastGeometryIdle = false
        captureDirty = true
        postInvalidateOnAnimation()
    }

    private fun watchScroll() {
        val c = contentProvider?.invoke() ?: return
        if (scrollWatcher != null && layoutWatcher != null && watchedContent?.get() === c) return
        val vto = runCatching { c.viewTreeObserver }.getOrNull() ?: return
        scrollWatcher?.let { old ->
            runCatching { watchedContent?.get()?.viewTreeObserver?.removeOnScrollChangedListener(old) }
        }
        layoutWatcher?.let { old ->
            runCatching { watchedContent?.get()?.viewTreeObserver?.removeOnGlobalLayoutListener(old) }
        }
        val l = ViewTreeObserver.OnScrollChangedListener {
            lastChangeAt = SystemClock.elapsedRealtime()
            captureDirty = true
            postInvalidateOnAnimation()
        }
        // 2.21.3：切页签/宿主数据刷新时不一定有滚动事件，但一定会有一次全局布局 ——
        // 不听这个就会「切到新页面，底栏玻璃还停留在上一个页面」。
        val gl = ViewTreeObserver.OnGlobalLayoutListener {
            lastChangeAt = SystemClock.elapsedRealtime()
            captureDirty = true
            postInvalidateOnAnimation()
        }
        runCatching { vto.addOnScrollChangedListener(l) }
        runCatching { vto.addOnGlobalLayoutListener(gl) }
        scrollWatcher = l
        layoutWatcher = gl
        watchedContent = WeakReference(c)
    }

    // ------------------------------------------------------------------ 采样

    private fun captureIfNeeded() {
        if (!captureDirty && raw != null && blurred != null) return
        val now = SystemClock.elapsedRealtime()
        val content = contentProvider?.invoke() ?: return
        if (watchedContent?.get() !== content) {
            watchScroll()
            heavy = false
            scrollerRef = null
            resetShift()
        }
        if (content === this) return
        if (width <= 0 || height <= 0 || content.width <= 0) return

        if (scrollerRef == null) {
            val sc = findWebView(content)
            if (sc != null) {
                scrollerRef = WeakReference(sc)
                heavy = true
            }
        }
        val moving = now - lastChangeAt < MOVING_GAP_MS

        /*
         * 重内容（X5 WebView）正在滚动：整页软件重画一次 20~30ms，绝不能每帧做。
         * 改用「把上一张背景位图按滚动量平移」——平移只是把缓存位图 blit 到另一张
         * 同尺寸位图（0.2~1ms），比整页重画便宜一个数量级；位图上方/下方留了
         * 一圈看不见的余量，滚动量超出余量时才做一次整页重抓。
         */
        if (heavy && moving && raw != null && blurred != null && shiftByScroll()) {
            captureDirty = false
            removeCallbacks(settleRunnable)
            postDelayed(settleRunnable, SETTLE_MS)
            return
        }

        if (raw != null && blurred != null && now - lastCapture < CAPTURE_MIN_GAP_MS) {
            // 节流窗口里不抓；推下一帧，等窗口过了再抓最新的内容（滚动停下的最后一帧也不会漏）。
            postInvalidateOnAnimation()
            return
        }

        /*
         * 采样区域 = 整个 View **再向外扩 [GLASS_CAPTURE_PAD_DP]**。
         *
         * 这一圈余量是这个类的命门：折射的采样点会跑到形状外面去（最多 17dp），
         * 位图边界以内才有的东西，外面就是 CLAMP 拉长的边缘色。
         *
         * 重内容滚动时再向上多抓 [HEAVY_RUNWAY_DP]：上方区域是同样整页里真实
         * 存在的内容，留给 [shiftByScroll] 做平移的剩余行程（一次抓帧能用很久）。
         */
        val scale = if (moving) SAMPLE_SCROLL else SAMPLE_IDLE
        val capPad = dp(NineTokens.GLASS_CAPTURE_PAD_DP)
        val runway = if (moving && heavy) dp(HEAVY_RUNWAY_DP) else 0f
        capRect.set(-capPad, -capPad - runway, width + capPad, height + capPad)
        val capW = capRect.width().toInt().coerceAtLeast(4)
        val capH = capRect.height().toInt().coerceAtLeast(4)

        val sw = (capW * scale).toInt().coerceAtLeast(2)
        val sh = (capH * scale).toInt().coerceAtLeast(2)

        val old = raw
        val bmp = if (old == null || old.width != sw || old.height != sh) {
            if (blurred === old) blurred = null
            old?.recycle()
            resetShift()
            Bitmap.createBitmap(sw, sh, Bitmap.Config.ARGB_8888)
        } else old

        runCatching {
            val c = if (capCanvasBmp === bmp && capCanvas != null) capCanvas!! else {
                Canvas(bmp).also { capCanvas = it; capCanvasBmp = bmp }
            }
            // 先铺一层页面底色：采样区可能越过窗口边界（底栏离地只有 22dp），
            // 那几行 `content.draw` 画不到，留着透明的黑会让边缘发灰。
            c.drawColor(pageBg())

            getLocationOnScreen(myLoc)
            content.getLocationOnScreen(contentLoc)
            val save = c.save()
            c.scale(sw.toFloat() / capW, sh.toFloat() / capH)
            c.translate(
                (contentLoc[0] - (myLoc[0] + capRect.left)).toFloat(),
                (contentLoc[1] - (myLoc[1] + capRect.top)).toFloat()
            )

            content.draw(c)
            c.restoreToCount(save)
            val tDraw = SystemClock.elapsedRealtime()
            raw = bmp
            blurred = softBlur(bmp, blurRadiusPx() * scale)
            val tBlur = SystemClock.elapsedRealtime()
            lastCapture = tBlur
            captureDirty = false
            captureGeneration++
            resetShift()
            baseScrollY = scrollerRef?.get()?.scrollY ?: 0
            lastGeometryIdle = !moving
            lastScale = scale
            needsSettleRefresh = false
            val cost = tBlur - now
            statCount++
            statSum += cost
            if (cost > statMax) statMax = cost
            if (statCount >= 20) {
                Kit.log(
                    "[dock] 采样统计 平均=${statSum / statCount}ms 最大=${statMax}ms " +
                        "尺寸=${sw}x$sh (最近绘制=${tDraw - now}ms 模糊=${tBlur - tDraw}ms)"
                )
                statCount = 0
                statSum = 0L
                statMax = 0L
            }
            // 滚动/切页停稳 160ms 后再预热透镜（每次抓取都顺延，直到真正静止）。
            removeCallbacks(settleRunnable)
            postDelayed(settleRunnable, SETTLE_MS)
        }.onFailure { Kit.log("[dock] 采样失败", it) }
    }

    /**
     * 把当前显示的背景位图按 WebView 的滚动位移平移一格（2.21.4）。
     *
     * 返回 false = 没有滚动量 / 超出行程 / 尺寸变了，调用方退回整页重抓。
     * 平移后新位图存到 [shifted]，着色器和软件玻璃统一从 [displayBitmap] 取图。
     */
    private fun shiftByScroll(): Boolean {
        val sc = scrollerRef?.get() ?: return false
        val cur = displayBitmap() ?: return false
        var a = shiftA
        var b = shiftB
        if (a == null || b == null || a.width != cur.width || a.height != cur.height ||
            a.isRecycled || b.isRecycled
        ) {
            a?.recycle(); b?.recycle()
            a = Bitmap.createBitmap(cur.width, cur.height, Bitmap.Config.ARGB_8888)
            b = Bitmap.createBitmap(cur.width, cur.height, Bitmap.Config.ARGB_8888)
            shiftA = a; shiftB = b
            shiftCanvases.clear()
            appliedShiftPx = 0f
        }
        val sy = cur.height.toFloat() / capRect.height()
        val target = (sc.scrollY - baseScrollY).toFloat() * sy
        // 可见胶囊在 View 里是 [pad, height-pad]，换算到位图像素后得到平移上下限。
        val pad = padPx
        val yTop = (pad - capRect.top) * sy
        val yBot = (height - pad - capRect.top) * sy
        val minShift = -yTop + 2f
        val maxShift = cur.height - yBot - 2f
        var t = target
        if (target < minShift || target > maxShift) {
            // 行程用完：绝不滚动中重抓（X5 WebView 一次 20~30ms，抓一次掉一帧）。
            // 夹在边界上停住（磨砂玻璃里是略旧一点的背景），标记停稳后补高清抓帧。
            t = target.coerceIn(minShift, maxShift)
            needsSettleRefresh = true
        }
        val delta = t - appliedShiftPx
        if (kotlin.math.abs(delta) < 0.02f) return true
        val dst = if (cur === a) b else a
        runCatching {
            val c = shiftCanvases[dst] ?: Canvas(dst).also { shiftCanvases[dst] = it }
            c.drawColor(pageBg())
            c.drawBitmap(cur, 0f, -delta, shiftPaint)
            shifted = dst
            appliedShiftPx = t
            // 背景内容变了：透镜条带缓存也要跟着作废（停稳后 prewarmStrip 会重建）。
            captureGeneration++
            return true
        }.onFailure { Kit.log("[dock] 位移平移失败", it) }
        return false
    }

    private fun resetShift() {
        shifted = null
        appliedShiftPx = 0f
        needsSettleRefresh = false
        if (shiftCanvases.isNotEmpty()) {
            shiftA?.let { shiftCanvases.remove(it) }
            shiftB?.let { shiftCanvases.remove(it) }
        }
    }

    /** 当前应显示/采样的背景位图：有位移缓存用位移后的，否则用整张模糊图。 */
    private fun displayBitmap(): Bitmap? = shifted ?: blurred ?: raw

    private fun findWebView(v: View): View? {
        if (v.javaClass.name.contains("WebView")) return v
        if (v is android.view.ViewGroup) {
            for (i in 0 until v.childCount) {
                findWebView(v.getChildAt(i))?.let { return it }
            }
        }
        return null
    }

    /** 采样区越界时垫的底色 —— 只影响胶囊外面那几像素，但仍要跟页面一致，否则边缘会脏。 */
    private fun pageBg(): Int =
        if (runCatching { Skin.isNight(context) }.getOrDefault(false)) 0xFF12151B.toInt()
        else 0xFFF2F4F8.toInt()

    /**
     * 采样位图的模糊半径。
     *
     * ===== 2.18.5：按新参考包回到「轻磨砂」（约 2.4dp）=====
     *
     * 2.18.3 的 5.5dp 是针对上一版参考包（CSS `backdrop-filter: blur(5.5px)`，
     * 即标准差 5.5dp）定的。新参考包「酷安液态玻璃底栏」的模糊是片元内 5×5
     * 盒式采样、步长 `4 * 0.6 = 2.4px`，等效标准差约 2.8dp —— 明显更清。
     *
     * [softBlur] 的金字塔档位是离散的：3.5dp 正好落在 4 层档（等效约 2.4dp），
     * 再往上到 5.5dp 就会跳到 5 层（约 4.8dp），糊掉边界。所以取 3.5dp 对齐新参考包。
     */
    private fun blurRadiusPx(): Float = when (tier) {
        // 2.21.2：3.5dp → 1.6dp，并且 LIQUID 档只跑一级模糊（见 softBlur）。
        // 真机实测 4 层金字塔是滑动的最大开销（一次抓帧 8~14ms，其中模糊占 6~11ms、
        // 绘制不到 3ms）；一级 = 只 1/2 降采样再放大（2 次 blit），足够把背景柔成玻璃。
        Tier.LIQUID -> dp(1.6f)
        Tier.BLUR -> dp(28f)
        Tier.FROST -> 0f
    }

    /**
     * 纯软件金字塔模糊。
     *
     * 一次「缩到 1/2 再双线性放大」等于 2x2 盒式低通；连续 k 次就是半径约 2^k 像素的
     * 近似高斯。全程只用 `drawBitmap`，不碰 RenderEffect / RenderNode ——
     * 1.0.5 就是死在 `Canvas(out).drawRenderNode` 上（软件画布不支持）。
     */
    private fun softBlur(src: Bitmap, radiusPx: Float): Bitmap {
        if (radiusPx < 1.5f) return src

        // 2.21.2：LIQUID 只跑一级（降 1/2 再放大，2 次 blit）。4 级金字塔一次要 8 次
        // 软件 blit，实测 6~11ms，是滚动时掉帧的主因；一级已经能把背景柔成磨砂。
        val maxLevels = if (tier == Tier.LIQUID) 1 else 4
        var levels = 1
        while ((1 shl levels) < radiusPx * 2 && levels < maxLevels) levels++

        val sizes = blurSizes
        var n = 1
        sizes[0] = src.width
        sizes[1] = src.height
        var w = sizes[0]
        var h = sizes[1]
        for (i in 0 until levels) {
            w /= 2; h /= 2
            if (w < 2 || h < 2) break
            sizes[n * 2] = w
            sizes[n * 2 + 1] = h
            n++
        }
        if (n <= 1) return src

        fallbackPaint.reset()
        fallbackPaint.isAntiAlias = true
        fallbackPaint.isFilterBitmap = true

        var cur: Bitmap = src
        for (i in 1 until n) cur = blitTo(cur, sizes[i * 2], sizes[i * 2 + 1])
        for (i in n - 2 downTo 0) cur = blitTo(cur, sizes[i * 2], sizes[i * 2 + 1])
        return cur
    }

    private fun blitTo(from: Bitmap, tw: Int, th: Int): Bitmap {
        val buf = buffer(tw, th)
        blitRect.set(0f, 0f, tw.toFloat(), th.toFloat())
        // 采样源底色是不透明的（抓帧前 drawColor(pageBg())），drawBitmap 会铺满整个目标，
        // 不需要先 CLEAR；去掉 CLEAR 和 dither 后单次 blit 明显更快。
        buf.canvas.drawBitmap(from, null, blitRect, fallbackPaint)
        return buf.bmp
    }

    private class BlitBuf(val bmp: Bitmap) {
        val canvas = Canvas(bmp)
    }

    private val blurBuffers = HashMap<String, BlitBuf>()

    private fun buffer(w: Int, h: Int): BlitBuf {
        val key = "$w*$h"
        val old = blurBuffers[key]
        if (old != null && !old.bmp.isRecycled && old.bmp.width == w && old.bmp.height == h) return old
        old?.bmp?.recycle()
        if (blurBuffers.size > 8) {
            blurBuffers.values.forEach { runCatching { it.bmp.recycle() } }
            blurBuffers.clear()
        }
        return BlitBuf(Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)).also { blurBuffers[key] = it }
    }

    // ------------------------------------------------------------------ 绘制

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (Flags.on("noglass")) return
        if (width <= 0 || height <= 0) return

        val pad = padPx
        if (width <= pad * 2 || height <= pad * 2) return

        rect.set(pad, pad, width - pad, height - pad)
        val radius = pillRadius(rect.height())

        captureIfNeeded()
        val b = displayBitmap()

        val shader = if (b != null && tier == Tier.LIQUID) surfaceShader(b) else null
        if (shader != null) {
            paint.reset()
            paint.isAntiAlias = true
            // 关键（2.21.3）：reset() 会把 FILTER_BITMAP 清掉。不开它，AGSL 里
            // `uBackdrop.eval` 对低分辨率采样位图是最近邻，放大后就是一块块马赛克；
            // 开了之后是双线性 —— 低采样倍率也能得到平滑的磨砂过渡。
            paint.isFilterBitmap = true
            paint.shader = shader
            // 画满整个 View（不只是胶囊）：阴影在胶囊外，也得有地方落
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
            paint.shader = null
        } else {
            drawFallback(canvas, b, radius)
        }

        if (!reportedTier) {
            reportedTier = true
            Kit.log(
                "[dock] 玻璃首次成像 tier=$tier 着色器=${shader != null} sdk=${Build.VERSION.SDK_INT} " +
                    "采样=${raw?.width}x${raw?.height} 胶囊=${rect.width().toInt()}x${rect.height().toInt()}"
            )
        }

        if (SystemClock.elapsedRealtime() < liquidUntil) postInvalidateOnAnimation()
    }

    /**
     * 降级档：采样位图铺满胶囊 + 一条由 SDF 驱动的极淡内缘。
     *
     * 没有着色器就没有折射，但**形状和阴影仍然是一层**：阴影用 4 层同心圆角矩形叠，
     * 每层 alpha 只有 3..6/255，叠出来是一条连续曲线，不是上一版 12 层那种台阶。
     */
    private fun drawFallback(canvas: Canvas, b: Bitmap?, radius: Float) {
        pillPath.reset()
        pillPath.addRoundRect(rect, radius, radius, Path.Direction.CW)

        // 阴影（4 层，极少）
        fallbackPaint.reset()
        fallbackPaint.isAntiAlias = true
        fallbackPaint.style = Paint.Style.FILL
        fallbackPaint.color = 0xFF0E1319.toInt()
        val spread = padPx * 0.8f
        for (i in 4 downTo 1) {
            val d = spread * i / 4f
            fallbackPaint.alpha = 3 + (4 - i)
            canvas.drawRoundRect(
                rect.left, rect.top + d * 0.35f, rect.right, rect.bottom + d,
                radius + d, radius + d, fallbackPaint
            )
        }

        canvas.save()
        canvas.clipPath(pillPath)
        fallbackPaint.reset()
        fallbackPaint.isAntiAlias = true
        fallbackPaint.isFilterBitmap = true
        fallbackPaint.color = 0xFFF7F9FC.toInt()
        canvas.drawRect(rect, fallbackPaint)
        if (b != null) {
            // 采样区域现在是「胶囊 + 一圈余量」，必须按 capRect 映射回 View 坐标，
            // 不能像以前那样把整张位图拉伸进胶囊（那会把外面那圈内容也压进来）。
            fallbackPaint.shader = BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                .also { it.setLocalMatrix(backMatrix(b)) }
            fallbackPaint.alpha = if (tier == Tier.FROST) 255 else 245
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fallbackPaint)
            fallbackPaint.shader = null
        }
        canvas.restore()

        // 内缘：上亮下淡的一条，只有一层
        fallbackPaint.reset()
        fallbackPaint.isAntiAlias = true
        fallbackPaint.style = Paint.Style.STROKE
        fallbackPaint.strokeWidth = dp(1f)
        fallbackPaint.color = 0x33FFFFFF
        canvas.drawPath(pillPath, fallbackPaint)
    }

    /**
     * 一次着色器：形状 + 阴影 + 折射 + 高光。
     *
     * ===== 2.18.5：参数整组换成新参考包「酷安液态玻璃底栏」=====
     * 对照参考包 `dock-gl.js` 的 `base()`（浅色 / 深色）：
     * - 阴影 0.14 / 0.40；折射带宽固定 12dp；折射位移 6dp；衰减指数 2.0
     * - 染色 66% 近白 `(0.97,0.97,0.98)` 或近黑 `(0.09,0.09,0.10)` —— 不再用薄荷
     * - 无磨砂白层（`white = 0`）、无去饱和、无竖向落差、无内侧压暗、无斜面棱
     * - 外沿亮线 1.4dp，强度 0.55 / 0.40，`(0.2 + 0.6*lt)`（无背光项）
     * - 无外侧暗描边（2.18.4 的 `hair` 已删除）
     *
     * `glassStrength` 以 80 为基准 1.0（Config 默认就是 80），只轻微缩放阴影/折射/彩边，
     * 保证默认档与本地渲染定稿（`/tmp/kagl2/final_cmp.png`）逐项一致。
     */
    private fun surfaceShader(b: Bitmap): Shader? {
        if (Build.VERSION.SDK_INT < 33) return null
        val night = Skin.dockNight()
        val k = (Config.glassStrength.coerceIn(0, 100) / 80f).coerceIn(0.35f, 1.25f)
        shaderSize[0] = rect.width(); shaderSize[1] = rect.height()
        shaderCenter[0] = width / 2f; shaderCenter[1] = height / 2f
        backOffTmp[0] = capRect.left; backOffTmp[1] = capRect.top
        backTexelTmp[0] = capRect.width() / b.width; backTexelTmp[1] = capRect.height() / b.height
        return Surface33.shader(
            bmp = b,
            matrixOf = backMatrix(b),
            size = shaderSize,
            center = shaderCenter,
            radius = pillRadius(rect.height()),
            shadow = (if (night) 0.40f else 0.14f) * k,
            shadowR = dp(20f),
            mag = 1f,
            refr = dp(NineTokens.GLASS_REFRACT_DP.toFloat()) * k,
            bezel = dp(NineTokens.GLASS_BEZEL_DP.toFloat()),
            ca = 0f,
            curve = 1f,
            tint = if (night) NineTokens.GLASS_TINT_DARK else NineTokens.GLASS_TINT_LIGHT,
            tintA = NineTokens.GLASS_TINT_A,
            white = 0f,
            rim = if (night) 0.40f else 0.55f,
            rimW = dp(1.4f),
            rimB = 0f,
            edge = 0f,
            sat = NineTokens.GLASS_SAT,
            lift = 0f,
            gain = 1f,
            add = 0f,
            alpha = 1f,
            backOff = backOffTmp,
            backTexel = backTexelTmp
        )
    }

    /**
     * 软件画布版玻璃（给 [DockLensView.captureNow] 抓条带用）。
     *
     * 2.18.5 上真机后暴露：透镜抓条带时调用 `glass.draw(c)` 会走 `onDraw` 里的
     * `RuntimeShader`，而 `captureNow()` 用的是**软件 Bitmap Canvas** ——
     * Skia 直接抛 `Software rendering doesn't support RuntimeShader`，
     * 兜底把底栏填成一块近白纯色（`#F1F3F8`），透镜于是成了**白色圆球**，
     * 也看不到底部内容。
     *
     * 这里按硬件着色器的同一套参数做软件近似：
     * 1) 直接复用玻璃已经采样并模糊好的 `blurred` 位图（和硬件版是同一张）；
     * 2) 裁成胶囊路径；
     * 3) 叠 66% 染色（与 `mix(g, uTint, 0.66)` 等价）。
     *
     * 阴影/外沿亮线由透镜自己的着色器补，这里不需要再画。
     */
    fun drawSoftware(canvas: Canvas) {
        if (width <= 0 || height <= 0) return
        val pad = padPx
        if (width <= pad * 2 || height <= pad * 2) return
        rect.set(pad, pad, width - pad, height - pad)
        val radius = pillRadius(rect.height())
        pillPath.reset()
        pillPath.addRoundRect(rect, radius, radius, Path.Direction.CW)

        captureIfNeeded()
        val b = displayBitmap()
        val tint = if (Skin.dockNight()) NineTokens.GLASS_TINT_DARK else NineTokens.GLASS_TINT_LIGHT
        val save = canvas.save()
        canvas.clipPath(pillPath)
        if (b != null) {
            fallbackPaint.reset()
            fallbackPaint.isAntiAlias = true
            fallbackPaint.isFilterBitmap = true
            fallbackPaint.shader = BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
                .also { it.setLocalMatrix(backMatrix(b)) }
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fallbackPaint)
            fallbackPaint.shader = null
        }
        fallbackPaint.reset()
        fallbackPaint.isAntiAlias = true
        fallbackPaint.style = Paint.Style.FILL
        fallbackPaint.color = android.graphics.Color.argb(
            (NineTokens.GLASS_TINT_A * 255f).toInt().coerceIn(0, 255),
            (tint[0] * 255f).toInt().coerceIn(0, 255),
            (tint[1] * 255f).toInt().coerceIn(0, 255),
            (tint[2] * 255f).toInt().coerceIn(0, 255)
        )
        canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), fallbackPaint)
        canvas.restoreToCount(save)
    }

    /** 采样位图 → View 坐标。位图 (0,0) 在 [capRect] 的左上角（= −capPad, −capPad）。 */
    private fun backMatrix(b: Bitmap): Matrix {
        backdropMatrix.reset()
        backdropMatrix.postScale(capRect.width() / b.width, capRect.height() / b.height)
        backdropMatrix.postTranslate(capRect.left, capRect.top)
        return backdropMatrix
    }

    fun refreshSkin() {
        raw = null
        blurred = null
        lastCapture = 0L
        lastChangeAt = 0L
        lastGeometryIdle = false
        resetShift()
        captureDirty = true
        invalidate()
    }

    private fun dp(v: Float) = v * resources.displayMetrics.density

    private fun pillRadius(h: Float): Float =
        if (NineTokens.DOCK_PILL_SHAPE) h / 2f
        else minOf(dp(NineTokens.DOCK_CORNER_DP), h / 2f)

    // ------------------------------------------------------------ API 隔离层

    /**
     * 着色器实例池。
     *
     * 一个 RuntimeShader 可以反复用：每帧只是重新 setFloatUniform / setInputShader，
     * 重建反而更慢，还要重付一次编译失败的风险。失败一次就永久置位 ——
     * 之后全走降级档，不再每帧往日志里刷同一条错误。
     */
    internal object Surface33 {
        private var shader: RuntimeShader? = null
        private var failed = false

        /**
         * BitmapShader 缓存（2.21.2）。
         *
         * 以前每次绘制都 new 一个 BitmapShader 再 setInputShader —— 拖透镜时每帧两次
         * （底栏一次、透镜一次），光对象分配和 shader 图的重新绑定就是白白的主线程开销。
         * 两张位图（底栏采样、透镜条带）的身份在整个滑动期间是稳定的，按位图身份缓存即可。
         */
        private val shaderCache = ArrayList<Any>(4)

        private fun bitmapShaderFor(bmp: Bitmap): BitmapShader {
            var i = 0
            while (i < shaderCache.size) {
                if (shaderCache[i] === bmp) return shaderCache[i + 1] as BitmapShader
                i += 2
            }
            val s = BitmapShader(bmp, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP)
            if (shaderCache.size >= 8) shaderCache.clear()
            shaderCache.add(bmp)
            shaderCache.add(s)
            return s
        }

        fun shader(
            bmp: Bitmap,
            matrixOf: Matrix,
            size: FloatArray,
            center: FloatArray,
            radius: Float,
            shadow: Float,
            shadowR: Float,
            mag: Float,
            refr: Float,
            bezel: Float,
            ca: Float,
            tint: FloatArray,
            tintA: Float,
            white: Float,
            rim: Float,
            rimW: Float,
            rimB: Float,
            edge: Float,
            sat: Float,
            lift: Float,
            gain: Float,
            add: Float,
            alpha: Float,
            // 2.18.8 方案 B 参数（默认关闭，只有按下的透镜传值）
            curve: Float = 0f,
            hi: Float = 0f,
            hiW: Float = 0f,
            innerA: Float = 0f,
            innerR: Float = 0f,
            // 2.21.3：低分辨率采样位图的映射（View 坐标中原点 + 单纹素边长）
            backOff: FloatArray = floatArrayOf(0f, 0f),
            backTexel: FloatArray = floatArrayOf(1f, 1f)
        ): Shader? {
            if (failed) return null
            return runCatching {
                val s = shader ?: RuntimeShader(GlassShader.SURFACE).also { shader = it }
                val t = bitmapShaderFor(bmp)
                t.setLocalMatrix(matrixOf)
                s.setInputShader("uBackdrop", t)
                s.setFloatUniform("uBackOff", backOff[0], backOff[1])
                s.setFloatUniform("uBackTexel", backTexel[0], backTexel[1])
                s.setFloatUniform("uSize", size[0], size[1])
                s.setFloatUniform("uRadius", radius)
                s.setFloatUniform("uCenter", center[0], center[1])
                s.setFloatUniform("uShadow", shadow)
                s.setFloatUniform("uShadowR", shadowR)
                s.setFloatUniform("uMag", mag)
                s.setFloatUniform("uRefr", refr)
                s.setFloatUniform("uBezel", bezel)
                s.setFloatUniform("uCA", ca)
                s.setFloatUniform("uCurve", curve)
                s.setFloatUniform("uTint", tint[0], tint[1], tint[2])
                s.setFloatUniform("uTintA", tintA)
                s.setFloatUniform("uWhite", white)
                s.setFloatUniform("uRim", rim)
                s.setFloatUniform("uRimW", rimW)
                s.setFloatUniform("uRimB", rimB)
                s.setFloatUniform("uEdge", edge)
                s.setFloatUniform("uSat", sat)
                s.setFloatUniform("uLift", lift)
                s.setFloatUniform("uGain", gain)
                s.setFloatUniform("uAdd", add)
                s.setFloatUniform("uAlpha", alpha)
                s.setFloatUniform("uHi", hi)
                s.setFloatUniform("uHiW", hiW)
                s.setFloatUniform("uInnerA", innerA)
                s.setFloatUniform("uInnerR", innerR)
                s
            }.getOrElse {
                failed = true
                Kit.log("[dock] AGSL 编译失败，永久降级：\n${it.message}")
                null
            }
        }
    }
}
