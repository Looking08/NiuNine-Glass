package com.niunine.theme

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PorterDuff
import android.graphics.PorterDuffXfermode
import android.graphics.RecordingCanvas
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.view.View
import android.view.ViewGroup
import java.lang.ref.WeakReference

/**
 * 选中子胶囊 —— 对照参考模块 `mmliquidglass` 的 `DropletPanel` 重写（2.27.0）。
 *
 * 与上一版「灰色实心胶囊 + 另一个 DockLensView 放大镜」完全不同，这一版就是参考实现本身：
 *
 * ```
 *  静止（progress = 0）
 *    只有一层很淡的 wash（浅色黑 5% / 深色白 10%），再把选中的页签重画一遍
 *    （wash 只染背景，图标文字保持宿主自己的颜色）→ 读起来是贴着底栏的一层薄玻璃
 *
 *  按住 / 拖动（progress > 0）
 *    backdrop = 模糊(4dp)+饱和(1.5) 后的页面
 *             + 玻璃胶囊的 40% wash
 *             + 外层 DockGlassView.drawEmbedded() 重画的整块玻璃材质
 *             + wash / 按压 tint
 *             + 每个页签各自以中心放大 (1 + 0.1·p) 的行副本（未选中项着选中色）
 *    再经「7 采样色散透镜」：折射带 = 9dp（≤10dp 与 18% 胶囊高取小，避开内容）、
 *    位移 = -带宽 × 14/10、chromaticAberration = 0.5
 *    → 边缘内阴影（8dp·p，黑 15%）+ 1dp 白色高光描边（1F·p）
 * ```
 *
 * 所以它必须盖在页签**之上**（参考实现的 z 序：玻璃 → 页签 → 子胶囊 → 触摸层）：
 * 透镜里那颗被放大、被染色、被弯折的图标，是它自己重画出来的页签副本；
 * 静止时它再把选中的页签原样重画回去，所以看不出多盖了一层。
 *
 * 几何（`DockController.applyDropletGeometry`）：View 大小 = 一个页签宽 × 页签高 − 8dp，
 * 居中落在页签列上，四周不留绘制余量 —— 与参考 `syncDropletSize` 同一套公式。
 */
class DockDropletView(context: Context) : View(context) {

    private companion object {
        /** KernelSU: refractionHeight = 10.dp * progress。 */
        const val REFRACTION_DP = 10f
        /** KernelSU: refractionAmount = 14.dp * progress。 */
        const val AMOUNT_DP = 14f
        /** KernelSU: chromaticAberration = 0.5。 */
        const val ABERRATION = 0.5f
        /** 折射带不超过胶囊高的 18%，避免吃掉中间的图标。 */
        const val REFRACTION_FRACTION = 0.18f
        /** 背景与底栏玻璃同一套材质：4dp 模糊 + 饱和度 1.5。 */
        const val BACKDROP_BLUR_DP = 4f
        const val BACKDROP_SATURATION = 1.5f
        /** 参考实现页签放大：lerp(1, 1.2, progress) 折半 → 1 + 0.1p。 */
        const val TAB_ZOOM = 0.1f
    }

    private var pillRef: WeakReference<DockGlassView>? = null
    private var tabRowRef: WeakReference<ViewGroup>? = null

    private val density = resources.displayMetrics.density
    /** 透镜节点四周外扩：14dp 折射 + 4dp 模糊。 */
    private val mPad = Math.round(AMOUNT_DP * density) + Math.round(density * 4f)
    private val blurPx = BACKDROP_BLUR_DP * density

    private var supported = Build.VERSION.SDK_INT >= 33
    private var lensShader: RuntimeShader? = null
    private var innerShader: RuntimeShader? = null
    private var backdropEffect: RenderEffect? = null
    private var failureLogged = false

    private val node = RenderNode("niuDroplet")
    private val backdropNode = RenderNode("niuDropletBackdrop")

    private val washPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pressTint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val pillSurface = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val innerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val accentPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val srcAtop = PorterDuffXfermode(PorterDuff.Mode.SRC_ATOP)
    private val clipPath = Path()
    private var clipW = 0
    private var clipH = 0

    private val self = IntArray(2)
    private val src = IntArray(2)
    private val tmp = IntArray(2)
    private val tabPos = IntArray(2)

    private var progress = 0f

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setWillNotDraw(false)
        if (Build.VERSION.SDK_INT >= 33) {
            runCatching {
                lensShader = RuntimeShader(DockAgsl.DROPLET_LENS)
                innerShader = RuntimeShader(DockAgsl.INNER_SHADOW)
                val cm = ColorMatrix().apply { setSaturation(BACKDROP_SATURATION) }
                val sat = RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(cm))
                backdropEffect = RenderEffect.createBlurEffect(
                    blurPx, blurPx, sat, Shader.TileMode.CLAMP
                )
            }.onFailure {
                supported = false
                logFailure("shader rejected", it)
            }
        }
    }

    // ------------------------------------------------------------------ 绑定

    /** @param glass 外层玻璃（材质嵌入 + 页面内容源）  @param tabRow 宿主底栏（页签所在的那一层） */
    fun bind(glass: DockGlassView?, tabRow: View?) {
        val samePill = glass == null || pillRef?.get() === glass
        val sameRow = tabRow !is ViewGroup || tabRowRef?.get() === tabRow
        if (glass != null) pillRef = WeakReference(glass)
        if (tabRow is ViewGroup) tabRowRef = WeakReference(tabRow)
        if (!samePill || !sameRow) invalidate()
    }

    fun setTabRow(tabRow: ViewGroup) {
        if (tabRowRef?.get() === tabRow) return
        tabRowRef = WeakReference(tabRow)
        invalidate()
    }

    /** 按住进度 0..1（五弹簧里 press 弹簧的值）。 */
    fun setProgress(p: Float) {
        val n = if (p < 0f) 0f else if (p > 1.15f) 1.15f else p
        if (kotlin.math.abs(progress - n) < 0.0005f) return
        progress = n
        invalidate()
    }

    /** translationX 移动不会触发 onDraw；按住时每帧调用，让折射跟着手指走。 */
    fun refresh() {
        if (progress > 0.01f) invalidate()
    }

    fun refreshSkin() {
        invalidate()
    }

    private fun logFailure(msg: String, t: Throwable) {
        if (failureLogged) return
        failureLogged = true
        Kit.log("[droplet] $msg，降级为纯 wash 胶囊：${t.message}")
    }

    // ------------------------------------------------------------------ 几何

    private fun rebuildClip(w: Int, h: Int) {
        val r = h * 0.5f
        clipPath.reset()
        clipPath.addRoundRect(0f, 0f, w.toFloat(), h.toFloat(), r, r, Path.Direction.CW)
        clipW = w
        clipH = h
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildClip(w, h)
    }

    // ------------------------------------------------------------------ 绘制

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        try {
            drawSelf(canvas)
        } catch (t: Throwable) {
            logFailure("onDraw 异常", t)
        }
    }

    private fun drawSelf(canvas: Canvas) {
        val w = width
        val h = height
        if (w <= 0 || h <= 0) return
        if (clipW != w || clipH != h) rebuildClip(w, h)

        val radius = h / 2f
        val p = progress
        val night = Skin.dockNight()

        var drewLens = false
        if (supported && p > 0.01f && canvas.isHardwareAccelerated()) {
            drewLens = try {
                drawLens(canvas, w, h, radius, p, night)
            } catch (t: Throwable) {
                supported = false
                logFailure("透镜绘制失败", t)
                false
            }
        }

        // 透镜激活时，表面 tint 已经画在它的 backdrop 里（页签副本之下）；
        // 降级路径保持同样的顺序：先 tint 再重画页签。
        if (!drewLens) {
            drawSurfaceTints(canvas, 0f, 0f, w.toFloat(), h.toFloat(), radius, p, night)
            drawRestingTab(canvas)
        }

        if (p > 0f) {
            // 1dp 高光描边，alpha = 1F * progress
            rimPaint.strokeWidth = density
            rimPaint.color = 0x1FFFFFFF
            rimPaint.alpha = Math.round(0x1F * p)
            val half = density * 0.5f
            canvas.drawRoundRect(
                half, half, w - half, h - half,
                (radius - half).coerceAtLeast(0f), (radius - half).coerceAtLeast(0f), rimPaint
            )
            rimPaint.alpha = 255

            // InnerShadow(radius = 8dp * progress, black @ 0.15, alpha = progress)
            val inner = 8f * density * p
            val sh = innerShader
            if (inner > 0.5f && sh != null && canvas.isHardwareAccelerated()) {
                sh.setFloatUniform("size", w.toFloat(), h.toFloat())
                sh.setFloatUniform("radius", radius)
                sh.setFloatUniform("blur", inner)
                sh.setFloatUniform("alpha", 0.15f * p)
                innerPaint.shader = sh
                innerPaint.alpha = 255
                canvas.drawRoundRect(0f, 0f, w.toFloat(), h.toFloat(), radius, radius, innerPaint)
                innerPaint.shader = null
            }
        }
    }

    /** 静止 wash（10%）与按压 tint（3%）—— 都只染表面，不染图标文字。 */
    private fun drawSurfaceTints(
        canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float,
        radius: Float, p: Float, night: Boolean,
    ) {
        val restAlpha = if (night) 0x1A else 0x0D
        val washAlpha = Math.round(restAlpha * (1f - p))
        if (washAlpha > 0) {
            // 浅色用黑、深色用白
            washPaint.color = (if (night) 0x00FFFFFF else 0x00000000) or (washAlpha shl 24)
            canvas.drawRoundRect(left, top, right, bottom, radius, radius, washPaint)
        }
        val pressAlpha = Math.round(0x08 * p)
        if (pressAlpha > 0) {
            pressTint.color = pressAlpha shl 24
            canvas.drawRoundRect(left, top, right, bottom, radius, radius, pressTint)
        }
    }

    /** 静止时把选中的页签原样重画在 wash 之上，图标与文字不被染色。 */
    private fun drawRestingTab(canvas: Canvas) {
        val row = tabRowRef?.get() ?: return
        if (!ViewGeom.unscaledScreenPos(this, self)) return
        val cx = self[0] + width * 0.5f
        var pick: View? = null
        for (tab in TabRow.tabs(row)) {
            if (tab.visibility != View.VISIBLE || tab.width <= 0) continue
            if (!ViewGeom.unscaledScreenPos(tab, src)) continue
            if (cx >= src[0] && cx < src[0] + tab.width) {
                pick = tab
                break
            }
        }
        val tab = pick ?: return
        if (!ViewGeom.unscaledScreenPos(tab, src)) return
        val save = canvas.save()
        canvas.translate((src[0] - self[0]).toFloat(), (src[1] - self[1]).toFloat())
        tab.draw(canvas)
        canvas.restoreToCount(save)
    }

    // ------------------------------------------------------------------ 透镜

    private fun drawLens(canvas: Canvas, w: Int, h: Int, radius: Float, p: Float, night: Boolean): Boolean {
        val pill = pillRef?.get() ?: return false
        val content = pill.contentView() ?: return false
        val tabRow = tabRowRef?.get() ?: return false
        val lens = lensShader ?: return false
        val backEffect = backdropEffect ?: return false

        val nw = w + mPad * 2
        val nh = h + mPad * 2
        if (!ViewGeom.unscaledScreenPos(this, self)) return false
        val ox = self[0] - mPad
        val oy = self[1] - mPad
        val viewScale = ViewGeom.cumulativeScale(this)

        // 1. 模糊页面（页面单独一个带 RenderEffect 的节点）
        backdropNode.setPosition(0, 0, nw, nh)
        val bc = backdropNode.beginRecording(nw, nh)
        try {
            bc.drawColor(if (night) 0xFF111111.toInt() else 0xFFF7F7F7.toInt())
            DockBackdrop.record(bc, content, ox, oy, nw, nh)
        } finally {
            backdropNode.endRecording()
        }
        backdropNode.setRenderEffect(backEffect)

        // 2. 组合透镜输入：模糊页面 + 玻璃材质 + 页签放大染色副本
        node.setPosition(0, 0, nw, nh)
        val rc = node.beginRecording(nw, nh)
        try {
            paintBackdrop(rc, w, h, nw, nh, ox, oy, p, viewScale, night)
        } finally {
            node.endRecording()
        }

        // 3. 透镜 uniforms：折射带 ≤ 10dp 且 ≤ 胶囊高 18%，并给内容留出安全区
        val band = refractionBand(tabRow, w, h, p)
        lens.setFloatUniform("size", w.toFloat(), h.toFloat())
        lens.setFloatUniform("offset", -mPad.toFloat(), -mPad.toFloat())
        lens.setFloatUniform("cornerRadii", radius, radius, radius, radius)
        lens.setFloatUniform("refractionHeight", band * p)
        lens.setFloatUniform("refractionAmount", -band * (AMOUNT_DP / REFRACTION_DP) * p)
        lens.setFloatUniform("depthEffect", 0f)
        lens.setFloatUniform("chromaticAberration", ABERRATION)
        node.setRenderEffect(RenderEffect.createRuntimeShaderEffect(lens, "content"))

        canvas.save()
        canvas.clipPath(clipPath)
        canvas.translate(-mPad.toFloat(), -mPad.toFloat())
        canvas.drawRenderNode(node)
        canvas.restore()
        return true
    }

    private fun refractionBand(tabRow: ViewGroup, w: Int, h: Int, p: Float): Float {
        val cap = REFRACTION_DP * density
        if (w <= 0 || h <= 0) return 0f
        val half = contentHalfHeight(tabRow)
        return if (half > 0f) {
            val scale = ViewGeom.cumulativeScale(this)
            val contentSafe = Math.max(
                0f, h * 0.5f - half * (1f + TAB_ZOOM * p) / scale
            )
            val preferred = Math.min(cap, h * REFRACTION_FRACTION)
            Math.min(cap, Math.max(contentSafe, preferred))
        } else {
            Math.min(cap, h * REFRACTION_FRACTION)
        }
    }

    /** 页签内容堆叠的半高（相对页签中心）。没有子 View 的自绘页签取页签半高。 */
    private fun contentHalfHeight(tabRow: ViewGroup?): Float {
        tabRow ?: return 0f
        val tab = TabRow.tabs(tabRow).firstOrNull() ?: return 0f
        if (tab.height <= 0) return 0f
        val centre = tab.height * 0.5f
        if (tab !is ViewGroup || tab.childCount == 0) return centre
        val content = tab.getChildAt(0)
        if (content.visibility != View.VISIBLE || content.height <= 0 ||
            (content.top <= 1 && content.bottom >= tab.height - 1)
        ) return -1f
        return Math.max(centre - content.top, content.top + content.height - centre)
    }

    private fun paintBackdrop(
        c: RecordingCanvas, w: Int, h: Int, nw: Int, nh: Int,
        ox: Int, oy: Int, p: Float, viewScale: Float, night: Boolean,
    ) {
        // 1) 模糊页面（屏幕固定）
        var save = c.save()
        if (Math.abs(viewScale - 1f) > 0.001f) {
            c.scale(1f / viewScale, 1f / viewScale, nw * 0.5f, nh * 0.5f)
        }
        c.drawRenderNode(backdropNode)
        c.restoreToCount(save)

        // 2) 会生长的胶囊自己的 40% wash（跟随胶囊缩放）
        val radius = h * 0.5f
        pillSurface.color = if (night) 0x662C2C2E.toInt() else 0x66F2F2F7.toInt()
        c.drawRoundRect(
            mPad.toFloat(), mPad.toFloat(), (mPad + w).toFloat(), (mPad + h).toFloat(),
            radius, radius, pillSurface
        )

        // 3) 外层玻璃材质（屏幕固定）：子胶囊透出来的是同一块玻璃，而不是另一层茶色
        val pill = pillRef?.get()
        if (pill != null && ViewGeom.unscaledScreenPos(pill, tmp)) {
            save = c.save()
            if (Math.abs(viewScale - 1f) > 0.001f) {
                c.scale(1f / viewScale, 1f / viewScale, nw * 0.5f, nh * 0.5f)
            }
            c.translate((tmp[0] - ox).toFloat(), (tmp[1] - oy).toFloat())
            pill.drawEmbedded(c)
            c.restoreToCount(save)
        }

        // 4) 表面 tint（在页签副本之下，避免按下变黑/松开变亮的跳色）
        drawSurfaceTints(
            c, mPad.toFloat(), mPad.toFloat(), (mPad + w).toFloat(), (mPad + h).toFloat(),
            radius, p, night
        )

        // 5) 放大的页签行副本：每个页签按自己中心放大，未选中项着选中色
        val tabRow = tabRowRef?.get() ?: return
        if (!ViewGeom.unscaledScreenPos(tabRow, src)) return
        save = c.save()
        if (Math.abs(viewScale - 1f) > 0.001f) {
            c.scale(1f / viewScale, 1f / viewScale, nw * 0.5f, nh * 0.5f)
        }
        c.translate((src[0] - ox).toFloat(), (src[1] - oy).toFloat())
        val scale = 1f + TAB_ZOOM * p
        val accent = accentColour(night)
        for (tab in TabRow.tabs(tabRow)) {
            if (tab.visibility != View.VISIBLE || tab.width <= 0 || tab.height <= 0) continue
            if (!ViewGeom.positionIn(tab, tabRow, tabPos)) {
                tabPos[0] = tab.left
                tabPos[1] = tab.top
            }
            val ts = c.save()
            c.scale(
                scale, scale,
                tabPos[0] + tab.width * 0.5f, tabPos[1] + tab.height * 0.5f
            )
            c.translate(tabPos[0].toFloat(), tabPos[1].toFloat())
            drawTab(c, tab, accent)
            c.restoreToCount(ts)
        }
        c.restoreToCount(save)
    }

    /** 选中色 —— 九号风格里就是 `applyDockLabel` 给选中页签用的那个颜色。 */
    private fun accentColour(night: Boolean): Int =
        if (night) Skin.textPrimary(true) else 0xFF111111.toInt()

    /**
     * 画一个页签：选中项原样画；未选中项整层着选中色（SRC_ATOP 只替色不改透明轮廓）。
     */
    private fun drawTab(c: Canvas, tab: View, accent: Int) {
        if (tab.visibility != View.VISIBLE || tab.width <= 0 || tab.height <= 0) return
        if (tab.isSelected) {
            tab.draw(c)
            return
        }
        val w = tab.width
        val h = tab.height
        val pad = h * 0.5f
        val layer = c.saveLayer(-pad, -pad, w + pad, h + pad, null)
        tab.draw(c)
        accentPaint.color = accent
        accentPaint.xfermode = srcAtop
        c.drawRect(-pad, -pad, w + pad, h + pad, accentPaint)
        accentPaint.xfermode = null
        c.restoreToCount(layer)
    }
}
