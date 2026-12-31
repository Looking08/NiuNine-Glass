package com.niunine.theme

import android.content.Context
import android.graphics.BlendMode
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RecordingCanvas
import android.graphics.Rect
import android.graphics.RenderEffect
import android.graphics.RenderNode
import android.graphics.RuntimeShader
import android.graphics.Shader
import android.os.Build
import android.view.View
import android.view.ViewGroup
import java.lang.ref.WeakReference

/**
 * AGSL 源码 —— 与参考模块 `mmliquidglass`（KernelSU 液态玻璃栈的移植）逐字一致。
 */
internal object DockAgsl {

    /** 圆角矩形 SDF + 法线（Kyant0 风格，Apache-2.0）。 */
    const val SDF = """
float radiusAt(float2 coord, float4 radii) {
    if (coord.x >= 0.0) {
        if (coord.y <= 0.0) return radii.y; else return radii.z;
    } else {
        if (coord.y <= 0.0) return radii.x; else return radii.w;
    }
}
float sdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    float outside = length(max(cornerCoord, 0.0)) - radius;
    float inside = min(max(cornerCoord.x, cornerCoord.y), 0.0);
    return outside + inside;
}
float2 gradSdRoundedRect(float2 coord, float2 halfSize, float radius) {
    float2 cornerCoord = abs(coord) - (halfSize - float2(radius));
    if (cornerCoord.x >= 0.0 || cornerCoord.y >= 0.0) {
        return sign(coord) * normalize(max(cornerCoord, 0.0));
    } else {
        float gradX = step(cornerCoord.y, cornerCoord.x);
        return sign(coord) * float2(gradX, 1.0 - gradX);
    }
}
"""

    /** 底栏玻璃：只有靠近边缘 `refractionHeight` 的一圈才弯折，中间直通。 */
    const val LENS = """
uniform shader content;
uniform float2 size;
uniform float2 offset;
uniform float4 cornerRadii;
uniform float refractionHeight;
uniform float refractionAmount;
uniform float depthEffect;
$SDF
float circleMap(float x) { return 1.0 - sqrt(1.0 - x * x); }
half4 main(float2 coord) {
    float2 halfSize = size * 0.5;
    float2 centeredCoord = (coord + offset) - halfSize;
    float radius = radiusAt(coord, cornerRadii);
    float sd = sdRoundedRect(centeredCoord, halfSize, radius);
    if (-sd >= refractionHeight) { return content.eval(coord); }
    sd = min(sd, 0.0);
    float d = circleMap(1.0 - -sd / refractionHeight) * refractionAmount;
    float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
    float2 grad = normalize(gradSdRoundedRect(centeredCoord, halfSize,
            gradRadius) + depthEffect * normalize(centeredCoord));
    float2 refractedCoord = coord + d * grad;
    return content.eval(refractedCoord);
}
"""

    /** 按压高光：跟随子胶囊的径向 bloom（Plus 叠加）。 */
    const val HIGHLIGHT = """
uniform float2 size;
uniform float alpha;
uniform float radius;
uniform float2 position;
half4 main(float2 coord) {
    float dist = distance(coord, position);
    float intensity = smoothstep(radius, radius * 0.5, dist);
    half a = half(alpha * intensity);
    return half4(a, a, a, a);
}
"""

    /** 子胶囊被按住时的透镜：7 次采样色散。 */
    const val DROPLET_LENS = """
uniform shader content;
uniform float2 size;
uniform float2 offset;
uniform float4 cornerRadii;
uniform float refractionHeight;
uniform float refractionAmount;
uniform float depthEffect;
uniform float chromaticAberration;
$SDF
float circleMap(float x) { return 1.0 - sqrt(1.0 - x * x); }
half4 main(float2 coord) {
    float2 halfSize = size * 0.5;
    float2 centeredCoord = (coord + offset) - halfSize;
    float radius = radiusAt(coord, cornerRadii);
    float sd = sdRoundedRect(centeredCoord, halfSize, radius);
    if (-sd >= refractionHeight) { return content.eval(coord); }
    sd = min(sd, 0.0);
    float d = circleMap(1.0 - -sd / refractionHeight) * refractionAmount;
    float gradRadius = min(radius * 1.5, min(halfSize.x, halfSize.y));
    float2 grad = normalize(gradSdRoundedRect(centeredCoord, halfSize,
            gradRadius) + depthEffect * normalize(centeredCoord));
    float2 refractedCoord = coord + d * grad;
    float dispersionIntensity = chromaticAberration
            * ((centeredCoord.x * centeredCoord.y) / (halfSize.x * halfSize.y));
    float2 dispersedCoord = d * grad * dispersionIntensity;
    half4 color = half4(0.0);
    half4 red = content.eval(refractedCoord + dispersedCoord);
    color.r += red.r / 3.5; color.a += red.a / 7.0;
    half4 orange = content.eval(refractedCoord + dispersedCoord * (2.0 / 3.0));
    color.r += orange.r / 3.5; color.g += orange.g / 7.0; color.a += orange.a / 7.0;
    half4 yellow = content.eval(refractedCoord + dispersedCoord * (1.0 / 3.0));
    color.r += yellow.r / 3.5; color.g += yellow.g / 3.5; color.a += yellow.a / 7.0;
    half4 green = content.eval(refractedCoord);
    color.g += green.g / 3.5; color.a += green.a / 7.0;
    half4 cyan = content.eval(refractedCoord - dispersedCoord * (1.0 / 3.0));
    color.g += cyan.g / 3.5; color.b += cyan.b / 3.0; color.a += cyan.a / 7.0;
    half4 blue = content.eval(refractedCoord - dispersedCoord * (2.0 / 3.0));
    color.b += blue.b / 3.0; color.a += blue.a / 7.0;
    half4 purple = content.eval(refractedCoord - dispersedCoord);
    color.r += purple.r / 7.0; color.b += purple.b / 3.0; color.a += purple.a / 7.0;
    return color;
}
"""

    /** 子胶囊内阴影：从边缘向内平滑衰减弧面阴影。 */
    const val INNER_SHADOW = """
uniform float2 size;
uniform float radius;
uniform float blur;
uniform float alpha;
$SDF
half4 main(float2 coord) {
    float2 halfSize = size * 0.5;
    float sd = sdRoundedRect(coord - halfSize, halfSize, radius);
    float t = 1.0 - smoothstep(0.0, blur, -sd);
    half a = half(alpha * t * t);
    return half4(0.0, 0.0, 0.0, a);
}
"""
}

/**
 * 把「页面内容」按屏幕坐标录进一个 [RecordingCanvas]。
 *
 * 与参考实现 `LiquidGlassPanel.drawGlass` 一致：内容容器是 ViewPager 之类的
 * ViewGroup 时逐个可见孩子按其屏幕位置画（横滑中途两边都有内容，只画「当前页」
 * 另一半会变黑）；拿不到可见孩子就退化为直接画内容容器本身。
 *
 * 节点坐标：`(0,0)` 对应屏幕上的 `(originX, originY)`，尺寸 `nw × nh`。
 */
internal object DockBackdrop {

    fun record(rc: RecordingCanvas, content: View, originX: Int, originY: Int, nw: Int, nh: Int) {
        val visible = Rect()
        val src = IntArray(2)
        var drewAny = false
        if (content is ViewGroup) {
            for (i in 0 until content.childCount) {
                val page = content.getChildAt(i) ?: continue
                if (page.visibility != View.VISIBLE) continue
                val vis = runCatching { page.getGlobalVisibleRect(visible) }.getOrDefault(false)
                if (!vis || visible.isEmpty) continue
                if (!ViewGeom.unscaledScreenPos(page, src)) continue
                val dx = src[0] - originX
                val dy = src[1] - originY
                val save = rc.save()
                rc.translate(dx.toFloat(), dy.toFloat())
                rc.clipRect(
                    (-dx).toFloat(), (-dy).toFloat(),
                    (-dx + nw).toFloat(), (-dy + nh).toFloat()
                )
                page.draw(rc)
                rc.restoreToCount(save)
                drewAny = true
            }
        }
        if (!drewAny) {
            if (!ViewGeom.unscaledScreenPos(content, src)) return
            val save = rc.save()
            rc.translate((src[0] - originX).toFloat(), (src[1] - originY).toFloat())
            content.draw(rc)
            rc.restoreToCount(save)
        }
    }
}

/**
 * 液态玻璃 Dock 的外层玻璃 —— 对照参考模块 `mmliquidglass` 的 `LiquidGlassPanel` 重写。
 *
 * ===== 2.27.0：从「CPU 抓帧位图 + 单个大 AGSL」换成 KernelSU 式的 RenderNode 效果栈 =====
 *
 * ```
 *  饱和 1.5（ColorMatrix）→ 模糊 4dp → 圆角矩形 SDF 透镜（24dp 折射带）
 *  上面再叠：40% 容器色 wash + 1dp 高光描边 + 按压白 wash 6% / 径向 bloom 12%（Plus）
 * ```
 *
 * 与旧实现的关键差别：
 *  - **不再** 在 UI 线程把整页画进软件 Bitmap 再金字塔模糊（滚动时 8~14ms/帧的来源）；
 *    改成把页面内容录进 [RenderNode]，模糊 / 饱和 / 折射全交给 GPU 的 [RenderEffect] 链。
 *  - 透镜只作用在**边缘 24dp 带**（`refractionHeight = 24dp`，位移 `-24dp`），
 *    中间直通，只有近边缘的背景发生弯折 —— 这就是「真玻璃」和「整块放大」的区别。
 *  - 形状、wash、描边全部与参考实现同参数：`0x66F2F2F7 / 0x662C2C2E`、
 *    描边 `0x2EFFFFFF / 0x1FFFFFFF`、1dp。
 *
 * API < 33（没有 RuntimeShader）或着色器编译失败时自动降级为半透明实体胶囊 + 描边。
 * View 自身比胶囊四周大 [NineTokens.DOCK_SHADOW_PAD_DP]（投影余量），胶囊画在内部。
 */
class DockGlassView(context: Context) : View(context) {

    private companion object {
        /** KernelSU: lens(refractionHeight = 24.dp, refractionAmount = 24.dp)。 */
        const val REFRACTION_DP = 24f
        /** KernelSU: blur(4.dp, 4.dp)。 */
        const val BLUR_DP = 4f
        /** KernelSU: vibrancy() → colorControls(saturation = 1.5f)。 */
        const val SATURATION = 1.5f
    }

    private var barRef: WeakReference<View>? = null
    private var contentProvider: (() -> View?)? = null

    private val density = resources.displayMetrics.density
    private val padView = Math.round(NineTokens.DOCK_SHADOW_PAD_DP * density)
    /** 透镜采样要越出胶囊一圈：节点四周各扩 24dp。 */
    private val mPad = Math.round(REFRACTION_DP * density)
    private val blurPx = BLUR_DP * density

    // ---- 渲染资源 ----
    private var supported = Build.VERSION.SDK_INT >= 33
    private var lensShader: RuntimeShader? = null
    private var highlightShader: RuntimeShader? = null
    private var saturate: RenderEffect? = null
    private val node = RenderNode("niuGlass")
    /** 子胶囊组合背景时复用同一套材质，单独一份 display list。 */
    private val embeddedNode = RenderNode("niuGlassEmbedded")
    private var chain: RenderEffect? = null
    private var chainW = 0
    private var chainH = 0
    private var logged = false
    private var failureLogged = false

    private val surfacePaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rimPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val washPlus = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bloomPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val fallbackPaint = Paint(Paint.ANTI_ALIAS_FLAG)

    /** 胶囊本地坐标（0,0 为胶囊左上角）。 */
    private val clipPath = Path()
    private val shadowClip = Path()
    private var clipW = 0
    private var clipH = 0

    private var interaction = 0f
    private var interactionX = 0f

    private val self = IntArray(2)

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setWillNotDraw(false)
        if (Build.VERSION.SDK_INT >= 33) {
            runCatching {
                lensShader = RuntimeShader(DockAgsl.LENS)
                highlightShader = RuntimeShader(DockAgsl.HIGHLIGHT)
                val cm = ColorMatrix().apply { setSaturation(SATURATION) }
                saturate = RenderEffect.createColorFilterEffect(ColorMatrixColorFilter(cm))
            }.onFailure {
                supported = false
                logFailure("shader rejected", it)
            }
        }
    }

    // ------------------------------------------------------------------ 绑定

    fun bind(bar: View, contentProvider: (() -> View?)? = null) {
        barRef = WeakReference(bar)
        if (contentProvider != null) this.contentProvider = contentProvider
        invalidate()
    }

    /** 子胶囊要拿的页面内容源。 */
    fun contentView(): View? = runCatching { contentProvider?.invoke() }.getOrNull()

    /** 页面切换 / 滚动后调用：下一帧重录背景。RenderNode 每帧 onDraw 都会重录，这里只要重绘。 */
    fun invalidateBackdrop() {
        invalidate()
    }

    fun refreshSkin() {
        invalidate()
    }

    /**
     * 按压进度与子胶囊中心（玻璃 View 坐标），驱动 InteractiveHighlight：
     * 6% 白色 Plus wash + 12% 径向 bloom。
     */
    fun setInteraction(progress: Float, centreX: Float) {
        val p = if (progress < 0f) 0f else if (progress > 1f) 1.15f else progress
        if (kotlin.math.abs(interaction - p) < 0.0005f &&
            kotlin.math.abs(interactionX - centreX) < 0.25f
        ) return
        interaction = p
        interactionX = centreX
        invalidate()
    }

    /** 胶囊（不含四周投影余量）的宽度。 */
    fun pillWidthPx(): Int = (width - padView * 2).coerceAtLeast(0)

    fun padPxFloat(): Float = padView.toFloat()

    fun isSupported(): Boolean = supported

    private fun logFailure(msg: String, t: Throwable) {
        if (failureLogged) return
        failureLogged = true
        Kit.log("[dock] 玻璃 $msg，降级为实体胶囊：${t.message}")
    }

    // ------------------------------------------------------------------ 几何

    private fun pillRadius(ph: Float): Float =
        if (NineTokens.DOCK_PILL_SHAPE) ph / 2f
        else minOf(dp(NineTokens.DOCK_CORNER_DP), ph / 2f)

    private fun rebuildClip(w: Int, h: Int) {
        val pw = w - padView * 2
        val ph = h - padView * 2
        if (pw <= 0 || ph <= 0) return
        val r = pillRadius(ph.toFloat())
        clipPath.reset()
        clipPath.addRoundRect(0f, 0f, pw.toFloat(), ph.toFloat(), r, r, Path.Direction.CW)
        shadowClip.reset()
        shadowClip.addRoundRect(
            padView.toFloat(), padView.toFloat(),
            (padView + pw).toFloat(), (padView + ph).toFloat(),
            r, r, Path.Direction.CW
        )
        clipW = pw
        clipH = ph
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildClip(w, h)
    }

    // ------------------------------------------------------------------ 绘制

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (Flags.on("noglass")) return
        try {
            drawSelf(canvas)
        } catch (t: Throwable) {
            logFailure("onDraw 异常", t)
        }
    }

    private fun drawSelf(canvas: Canvas) {
        val w = width
        val h = height
        val pw = w - padView * 2
        val ph = h - padView * 2
        if (pw <= 0 || ph <= 0) return
        if (clipW != pw || clipH != ph) rebuildClip(w, h)
        val night = Skin.dockNight()
        drawShadow(canvas, ph.toFloat(), night)
        val save = canvas.save()
        canvas.translate(padView.toFloat(), padView.toFloat())
        drawPanel(canvas, pw, ph, pillRadius(ph.toFloat()), node, ViewGeom.cumulativeScale(this), night)
        canvas.restoreToCount(save)
        if (!logged) {
            logged = true
            Kit.log(
                "[dock] 玻璃成像 path=${if (supported) "agsl-lens" else "fallback"} " +
                    "sdk=${Build.VERSION.SDK_INT} 胶囊=${pw}x$ph 反射带=${mPad}px"
            )
        }
    }

    /** 投影：KernelSU `dropShadow(radius = 10.dp, alpha = 0.2 / 0.1)`。 */
    private fun drawShadow(canvas: Canvas, ph: Float, night: Boolean) {
        if (padView <= 0) return
        shadowPaint.color = 0xFF000000.toInt()
        shadowPaint.setShadowLayer(
            density * (8f * 0.7f), 0f, density * (8f * 0.15f),
            if (night) 0x33000000 else 0x1A000000
        )
        val save = canvas.save()
        canvas.clipOutPath(shadowClip)
        val r = pillRadius(ph)
        canvas.drawRoundRect(
            padView.toFloat(), padView.toFloat(),
            (width - padView).toFloat(), (height - padView).toFloat(),
            r, r, shadowPaint
        )
        canvas.restoreToCount(save)
        shadowPaint.clearShadowLayer()
    }

    /** 把玻璃材质画进子胶囊的组合背景（屏幕坐标系由调用方平移好）。 */
    fun drawEmbedded(canvas: Canvas) {
        val pw = width - padView * 2
        val ph = height - padView * 2
        if (pw <= 0 || ph <= 0) return
        if (clipW != pw || clipH != ph) rebuildClip(width, height)
        val night = Skin.dockNight()
        val save = canvas.save()
        canvas.translate(padView.toFloat(), padView.toFloat())
        drawPanel(canvas, pw, ph, pillRadius(ph.toFloat()), embeddedNode, 1f, night)
        canvas.restoreToCount(save)
    }

    private fun drawPanel(
        canvas: Canvas, w: Int, h: Int, radius: Float,
        node: RenderNode, captureScale: Float, night: Boolean,
    ) {
        var drew = false
        if (supported && canvas.isHardwareAccelerated()) {
            drew = try {
                drawGlass(canvas, w, h, radius, node, captureScale)
            } catch (t: Throwable) {
                supported = false
                logFailure("绘制失败", t)
                false
            }
        }
        if (!drew) {
            fallbackPaint.style = Paint.Style.FILL
            fallbackPaint.color = if (night) 0xE62C2C2E.toInt() else 0xE6F2F2F7.toInt()
            canvas.drawRoundRect(0f, 0f, w.toFloat(), h.toFloat(), radius, radius, fallbackPaint)
        }

        // 表面 wash：KernelSU containerColor = surfaceContainer.copy(0.4f)
        surfacePaint.color = if (night) 0x662C2C2E.toInt() else 0x66F2F2F7.toInt()
        canvas.drawRoundRect(0f, 0f, w.toFloat(), h.toFloat(), radius, radius, surfacePaint)

        drawInteractiveHighlight(canvas, w, h, radius)

        // 描边高光：iosIndicatorSpecular BloomStroke(white, 1dp)
        rimPaint.strokeWidth = density
        rimPaint.color = if (night) 0x1FFFFFFF else 0x2EFFFFFF
        val half = density * 0.5f
        canvas.drawRoundRect(
            half, half, w - half, h - half,
            (radius - half).coerceAtLeast(0f), (radius - half).coerceAtLeast(0f), rimPaint
        )
    }

    private fun drawInteractiveHighlight(canvas: Canvas, w: Int, h: Int, radius: Float) {
        val p = interaction
        val sh = highlightShader ?: return
        if (p <= 0.01f) return
        val save = canvas.save()
        canvas.clipPath(clipPath)
        // White.copy(0.06f * progress), blendMode = Plus
        washPlus.color = 0xFFFFFFFF.toInt()
        washPlus.alpha = Math.round(0x0F * p)
        washPlus.blendMode = BlendMode.PLUS
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), washPlus)

        // White.copy(0.12f * progress) 径向 bloom，radius = min(w,h) * 1.2
        sh.setFloatUniform("size", w.toFloat(), h.toFloat())
        sh.setFloatUniform("alpha", 0.12f * p)
        sh.setFloatUniform("radius", Math.min(w, h) * 1.2f)
        sh.setFloatUniform(
            "position",
            Math.max(0f, Math.min(interactionX, w.toFloat())), h * 0.5f
        )
        bloomPaint.shader = sh
        bloomPaint.blendMode = BlendMode.PLUS
        canvas.drawRect(0f, 0f, w.toFloat(), h.toFloat(), bloomPaint)
        canvas.restoreToCount(save)
    }

    /**
     * 画面内容 → 节点 → RenderEffect 链（透镜 ∘ 模糊+饱和）→ 裁剪进胶囊。
     * @return false = 拿不到内容或还没准备好（调用方走实体降级）
     */
    private fun drawGlass(
        canvas: Canvas, w: Int, h: Int, radius: Float,
        renderNode: RenderNode, captureScale: Float,
    ): Boolean {
        val lens = lensShader ?: return false
        val sat = saturate ?: return false
        val content = contentView() ?: return false
        if (content.width <= 0) return false

        val nw = w + mPad * 2
        val nh = h + mPad * 2
        renderNode.setPosition(0, 0, nw, nh)

        if (!ViewGeom.unscaledScreenPos(this, self)) getLocationOnScreen(self)
        // 节点 (0,0) 对应：玻璃左上角 + 胶囊内边距 − 采样外扩
        val ox = self[0] + padView - mPad
        val oy = self[1] + padView - mPad

        val rc = renderNode.beginRecording(nw, nh)
        try {
            if (Math.abs(captureScale - 1f) > 0.001f) {
                rc.scale(1f / captureScale, 1f / captureScale, nw * 0.5f, nh * 0.5f)
            }
            // 先铺页面底色：页面没盖到的位置（底栏离屏幕底很近）否则会是透明的黑
            rc.drawColor(if (Skin.dockNight()) 0xFF111111.toInt() else 0xFFF7F7F7.toInt())
            DockBackdrop.record(rc, content, ox, oy, nw, nh)
        } finally {
            renderNode.endRecording()
        }

        if (chain == null || chainW != w || chainH != h) {
            lens.setFloatUniform("size", w.toFloat(), h.toFloat())
            lens.setFloatUniform("offset", -mPad.toFloat(), -mPad.toFloat())
            lens.setFloatUniform("cornerRadii", radius, radius, radius, radius)
            lens.setFloatUniform("refractionHeight", REFRACTION_DP * density)
            // KernelSU 传入的位移是负值
            lens.setFloatUniform("refractionAmount", -REFRACTION_DP * density)
            lens.setFloatUniform("depthEffect", 0f)
            chain = RenderEffect.createChainEffect(
                RenderEffect.createRuntimeShaderEffect(lens, "content"),
                RenderEffect.createBlurEffect(blurPx, blurPx, sat, Shader.TileMode.CLAMP)
            )
            chainW = w
            chainH = h
        }
        renderNode.setRenderEffect(chain)

        canvas.save()
        canvas.clipPath(clipPath)
        canvas.translate(-mPad.toFloat(), -mPad.toFloat())
        canvas.drawRenderNode(renderNode)
        canvas.restore()
        return true
    }

    private fun dp(v: Float) = v * density
}
