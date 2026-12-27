package com.niunine.theme

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.os.Build
import android.view.View
import kotlin.math.min

/**
 * 「按住冒出来的玻璃透镜」—— 底栏的签名效果（2.18.0）。
 *
 * ===== 它是干什么的 =====
 *
 * 照酷安新版底栏（参考实现 `dock-gl.js` + `README.md` 的七条要求）复刻：
 *
 * > 手指按住底栏时，选中项背后那块小胶囊用弹簧变成一颗玻璃透镜：
 * > 放大到比底栏还高（上下都凸出去）、变圆、透明度拉满；松手再缩回去。
 *
 * | # | 参考 | 这里 |
 * |---|---|---|
 * | ① | 悬浮胶囊 | [DockGlassView] |
 * | ② | 冒出透镜 | **本类**：`sel → lens`（宽 ×1.5、高 = 胶囊 ×1.28），弹簧过冲 |
 * | ③ | 放大 + 折射 + 彩边 | **本类**：和底栏**同一个着色器**，只是 mag 1.28 / refr 9dp / ca 1.6dp |
 * | ④ | 跟手 + 过冲吸附 | [DropletDragController]（k=260、ζ=0.55、保留 60% 速度） |
 * | ⑤ | 跳过加号 | 不适用（小牛底栏四个页签，没有加号） |
 *
 * ===== 为什么必须「抓一张条带」 =====
 *
 * 网页版的整个画面在同一个片元着色器里，透镜只要重算自己那片像素就行。
 * Android 这边不行 —— 透镜是 View 树里的一个节点，**它看不见自己盖住的东西**。
 *
 * 所以按下时先把「底栏当前的样子」画进一张位图：
 *
 * ```
 *   页面底色（透镜飘出胶囊外时的底）
 *   └── DockGlassView      （那层玻璃：折射、色散、高光都在里面）
 *        └── BottomBarLayout（四个页签的图标和文字，宿主自绘）
 * ```
 *
 * 再由同一个 [GlassShader.SURFACE] 去采样：`q = 中心 + (p − 中心) / 1.28`。
 * **放大镜里必须出现被放大的图标**，否则透镜就是一颗放大的白球 ——
 * 这也是它必须盖在页签**之上**的原因（子胶囊正好相反，见 [DockDropletView]）。
 */
class DockLensView(context: Context) : View(context) {

    private var barRef: View? = null
    private var glassRef: DockGlassView? = null

    /** 出现程度 0..1（弹簧驱动，可能过冲到 1.05 再回来）。 */
    private var amount = 0f

    private var selW = 0f
    private var selH = 0f
    private var maxW = 0f
    private var maxH = 0f

    private var strip: Bitmap? = null
    private var stripValid = false
    private var stripX = 0
    private var stripY = 0

    // 条带缓存键（2.21.2）：按下时若背景/尺寸/明暗都没变，直接复用上次抓好的条带，
    // 避免每次按下都在 UI 线程重建 1408x506 的位图（实测 ~17ms，就是按下第一帧的卡顿）。
    private var stripGen = -1
    private var stripW = 0
    private var stripH = 0
    private var stripNight = false

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val lensRect = RectF()
    private val matrix = Matrix()
    private val shaderSize = FloatArray(2)
    private val shaderCenter = FloatArray(2)
    private val backOffTmp = FloatArray(2)
    private val backTexelOne = floatArrayOf(1f, 1f)

    private var reported = false
    private var glassFallbackReported = false

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setWillNotDraw(false)
        visibility = INVISIBLE
    }

    /** 透镜圆角（2.21.5）：和子胶囊同一套圆角矩形比例，放大时按短边同比例放大。 */
    private fun lensCorner(minSide: Float): Float =
        if (NineTokens.DROPLET_PILL_SHAPE) minSide / 2f
        else minSide * NineTokens.DROPLET_CORNER_RATIO

    private fun dp(v: Float) = v * resources.displayMetrics.density

    fun bind(bar: View, glass: DockGlassView) {
        barRef = bar
        glassRef = glass
        stripValid = false
    }

    fun setSizes(selWpx: Float, selHpx: Float, maxWpx: Float, maxHpx: Float) {
        if (selW == selWpx && selH == selHpx && maxW == maxWpx && maxH == maxHpx) return
        selW = selWpx; selH = selHpx; maxW = maxWpx; maxH = maxHpx
        stripValid = false
        invalidate()
    }

    /**
     * 弹簧值写进来。
     *
     * 0 时**立刻**转 INVISIBLE：FrameLayout 里多一个可见的孩子就多一次命中测试，
     * 而透镜 99% 的时间是不存在的。
     */
    fun setAmount(v: Float) {
        val n = v.coerceIn(0f, 1.2f)
        if (kotlin.math.abs(amount - n) < 0.002f) return
        amount = n
        val vis = if (n < 0.02f) INVISIBLE else VISIBLE
        if (visibility != vis) visibility = vis
        invalidate()
    }

    fun refreshSkin() {
        stripValid = false
        invalidate()
    }

    /** 选中页签变了：条带里页签图标/文字的选中色不同了，缓存作废（由选中回调调用）。 */
    fun invalidateStrip() {
        if (stripValid) stripValid = false
    }

    /**
     * 滚动/切页停稳后预抓条带（2.21.3）。
     *
     * 原来每次按下都要在 DOWN 那一帧重建 1408x506 条带（实测 7~17ms），
     * 正好把透镜冒出的第一帧顶掉。滚动停下后静止时先做好，按下时缓存直接命中。
     */
    fun prewarmStrip() {
        if (amount > 0.02f) return
        if (!isAttachedToWindow) return
        if (selW <= 0f || maxW <= 0f) return
        captureNow()
    }

    // ------------------------------------------------------------------ 抓条带

    /**
     * 抓一张「底栏当前的样子」。必须在 ACTION_DOWN 里**同步**做 ——
     * 晚一帧就是「先弹出一颗白球、下一帧才变成玻璃」。
     */
    fun captureNow() {
        val bar = barRef ?: return
        val glass = glassRef ?: return
        if (bar.width <= 0 || bar.height <= 0 || maxW <= 0f) return

        val padX = dp(NineTokens.LENS_PAD_DP)
        val padY = dp(NineTokens.LENS_PAD_DP)
        val regionW = (bar.width + padX * 2).toInt()
        val regionH = (maxOf(bar.height.toFloat(), maxH) + padY * 2).toInt()
        if (regionW <= 0 || regionH <= 0) return

        // 缓存命中：背景（玻璃采样代数）、尺寸、明暗都没变 → 条带还是同一张，直接复用。
        val night = Skin.dockNight()
        val gen = glass.captureGeneration
        if (stripValid && strip != null && stripW == regionW && stripH == regionH &&
            stripNight == night && stripGen == gen
        ) return

        val bmp = strip?.takeIf { !it.isRecycled && it.width == regionW && it.height == regionH }
            ?: run {
                strip?.recycle()
                Bitmap.createBitmap(regionW, regionH, Bitmap.Config.ARGB_8888).also { strip = it }
            }

        val t0 = System.nanoTime()
        runCatching {
            val barLoc = IntArray(2).also { bar.getLocationInWindow(it) }
            val glassLoc = IntArray(2).also { glass.getLocationInWindow(it) }
            stripX = barLoc[0] - (regionW - bar.width) / 2
            stripY = barLoc[1] - (regionH - bar.height) / 2

            val c = Canvas(bmp)
            c.drawColor(Skin.backdropBase(Skin.dockNight()))

            /*
             * 2.18.5 真机修复：**不能**调 `glass.draw(c)`。
             *
             * 这是软件 Bitmap Canvas，玻璃 onDraw 里的 RuntimeShader 会抛
             * `Software rendering doesn't support RuntimeShader`，兜底把整块底栏
             * 涂成近白纯色 → 透镜变成白色圆球、完全看不到底部内容。
             *
             * 改用 `drawSoftware(c)`：拿玻璃缓存好的模糊页面位图 + 66% 染色，
             * 在软件画布上按同一胶囊路径铺一层，再叠宿主的页签图标文字。
             */
            val gs = c.save()
            val glassOk = runCatching {
                c.translate((glassLoc[0] - stripX).toFloat(), (glassLoc[1] - stripY).toFloat())
                glass.drawSoftware(c)
                true
            }.getOrElse {
                if (!glassFallbackReported) {
                    glassFallbackReported = true
                    Kit.log("[lens] 软件玻璃层失败，用底色代替", it)
                }
                false
            }
            c.restoreToCount(gs)

            if (!glassOk) {
                val g = Paint(Paint.ANTI_ALIAS_FLAG)
                g.color = if (Skin.dockNight()) 0xFF17171A.toInt() else 0xFFF7F7FA.toInt()
                val vpad = dp(NineTokens.DOCK_VPAD_DP)
                val bx = (barLoc[0] - stripX).toFloat()
                val by = (barLoc[1] - stripY).toFloat()
                val pillH = bar.height + vpad * 2
                c.drawRoundRect(
                    bx, by - vpad, bx + bar.width, by + bar.height + vpad,
                    pillH / 2f, pillH / 2f, g
                )
            }

            c.translate((barLoc[0] - stripX).toFloat(), (barLoc[1] - stripY).toFloat())
            bar.draw(c)
            stripValid = true
            stripW = regionW
            stripH = regionH
            stripNight = night
            // drawSoftware 里可能顺手触发了玻璃重抓，所以代数要在画完后重新读。
            stripGen = glass.captureGeneration
            val costMs = (System.nanoTime() - t0) / 1_000_000
            if (costMs >= 4) Kit.log("[lens] 条带重建 ${regionW}x$regionH 耗时=${costMs}ms")

            if (!reported) {
                reported = true
                Kit.log("[lens] 条带就绪 ${regionW}x$regionH 耗时=${(System.nanoTime() - t0) / 1_000_000}ms")
            }
        }.onFailure {
            stripValid = false
            Kit.log("[lens] 抓条带失败，退回纯色透镜", it)
        }
    }

    // ------------------------------------------------------------------ 绘制

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val a = amount
        if (a < 0.02f || width <= 0 || height <= 0) return
        if (selW <= 0f || maxW <= 0f) return

        val ease = a.coerceIn(0f, 1f)
        val w = selW + (maxW - selW) * ease
        val h = selH + (maxH - selH) * ease
        lensRect.set(
            width / 2f - w / 2f, height / 2f - h / 2f,
            width / 2f + w / 2f, height / 2f + h / 2f
        )

        val b = strip
        val shader = if (b != null && stripValid && !b.isRecycled && Build.VERSION.SDK_INT >= 33) {
            surfaceShader(b, lensRect, a)
        } else null

        if (shader != null) {
            paint.reset()
            paint.isAntiAlias = true
            paint.isFilterBitmap = true
            paint.shader = shader
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), paint)
            paint.shader = null
            return
        }

        // 降级：没有着色器时只画一颗「亮边的玻璃泡」，至少形状是对的
        val r = lensRect
        val radius = lensCorner(min(w, h))
        shadowPaint.reset(); shadowPaint.isAntiAlias = true
        shadowPaint.color = 0xFF0E1319.toInt()
        for (i in 3 downTo 1) {
            val d = dp(7f) * a * i / 3f
            shadowPaint.alpha = (3 + i).coerceAtMost(9)
            canvas.drawRoundRect(
                r.left, r.top + d * 0.3f, r.right, r.bottom + d,
                radius + d, radius + d, shadowPaint
            )
        }
        rimPaint.reset(); rimPaint.isAntiAlias = true
        rimPaint.color = 0xC0FFFFFF.toInt()
        canvas.drawRoundRect(r, radius, radius, rimPaint)
        rimPaint.style = Paint.Style.STROKE
        rimPaint.strokeWidth = dp(1.2f)
        rimPaint.color = 0x99FFFFFF.toInt()
        canvas.drawRoundRect(r, radius, radius, rimPaint)
        rimPaint.style = Paint.Style.FILL
    }

    /**
     * 透镜着色 —— 2.18.5 按新参考包「酷安液态玻璃底栏」`main()` 里的透镜段移植：
     *
     * ```
     *   t = clamp(-d / (r * .42), 0, 1); k = pow(1 - t, 2.5)
     *   q = lens.xy + (p - lens.xy) / mix(1, mag, A)
     *   g = base(q + off + ca).r / base(q + off).g / base(q + off - ca).b
     *   g = g * 1.04 + 0.03 * A
     *   rim = 1 - smoothstep(0, 1.6, -d)
     *   g = mix(g, 白, rim * A * (.25 + .6*lt + .35*rb))
     *   g = mix(g, .35, 浅色 * A * .35 * (1 - smoothstep(0, 2.2, -d)) * (1 - lt))
     *   col = mix(col, g, clamp(.5 - d, 0, 1) * smoothstep(0, .35, A))
     * ```
     *
     * 采样源是 [captureNow] 抓的「页面底 + 底栏玻璃 + 页签图标」条带，
     * 所以透镜里显示的是被放大 1.28 倍、边缘弯折并带彩边的整条底栏。
     */
    private fun surfaceShader(bmp: Bitmap, r: RectF, a: Float): Shader? {
        val night = Skin.dockNight()
        val k = (Config.glassStrength.coerceIn(0, 100) / 80f).coerceIn(0.35f, 1.25f)
        val amt = a.coerceIn(0f, 1f)
        val radius = lensCorner(min(r.width(), r.height()))
        val loc = IntArray(2).also { getLocationInWindow(it) }

        /*
         * 条带位图 → View 坐标。
         *
         * `Shader.setLocalMatrix` 的方向是「位图坐标 → 画布坐标」，所以要填的是
         * 「条带原点相对 View 原点的位置」：位图 (0,0) 落在 View 的这一处。
         */
        matrix.reset()
        matrix.postTranslate((stripX - loc[0]).toFloat(), (stripY - loc[1]).toFloat())

        // smoothstep(0, .35, A) —— 透镜出现的前 35% 淡入
        val f = (amt / 0.35f).coerceIn(0f, 1f)
        val fade = f * f * (3f - 2f * f)
        shaderSize[0] = r.width(); shaderSize[1] = r.height()
        shaderCenter[0] = r.centerX(); shaderCenter[1] = r.centerY()
        backOffTmp[0] = (stripX - loc[0]).toFloat()
        backOffTmp[1] = (stripY - loc[1]).toFloat()

        return DockGlassView.Surface33.shader(
            bmp = bmp,
            matrixOf = matrix,
            size = shaderSize,
            center = shaderCenter,
            radius = radius,
            shadow = 0.22f * amt,
            shadowR = dp(18f),
            mag = 1f + (NineTokens.LENS_MAG - 1f) * amt,
            // 折射带宽绑半径：参考包 `t = -d / (r * .42)`
            refr = dp(NineTokens.LENS_REFRACT_DP) * k * amt,
            bezel = radius * 0.42f,
            ca = NineTokens.LENS_DISPERSION * k * amt,
            curve = 1f,
            tint = NineTokens.GLASS_TINT_LIGHT,
            tintA = 0f,
            white = 0f,
            rim = amt,
            rimW = dp(1.6f),
            rimB = 1f,
            edge = if (night) 0f else 0.35f * amt,
            sat = NineTokens.GLASS_SAT,
            lift = 0f,
            gain = 1.04f,
            add = 0.03f * amt,
            alpha = fade,
            backOff = backOffTmp,
            backTexel = backTexelOne
        )
    }
}
