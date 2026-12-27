package com.niunine.theme

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View
import java.lang.ref.WeakReference

/**
 * 子胶囊 —— 选中页签背后那颗会滑动的**灰色实心**小胶囊。
 *
 * 用户给的定义：「子胶囊拖动，就是显示车况/社区的这一个胶囊，而不是整个 dock」。
 * 对应参考模块 `mmliquidglass` 的 `DropletPanel`。
 *
 * 层级关系（z 序，自下而上）：
 *
 * ```
 *  页面内容            ← 可以穿过玻璃
 *  DockGlassView      ← 外层大胶囊，固定不动
 *  DockDropletView    ← 本类：子胶囊，跟着选中页签滑动
 *  BottomBarLayout    ← 四个页签（透明底），图标与文字
 *  DockLensView       ← 按住时冒出的透镜
 *  DockTouchOverlay   ← 透明触摸层（一个像素都不画）
 * ```
 *
 * ===== 2.18.5：按新参考包「酷安液态玻璃底栏」改成**灰色实心** =====
 *
 * 新参考包的选中胶囊只做一件事：
 * ```
 *   float sd = sdPill(p - vec2(uSel.x, uBar.y), uSel.yz*.5, uSel.z*.5);
 *   g = mix(g, uSelC, uSel.w * (1 - smoothstep(-.7, .7, sd)));
 *     light: uSelC = (0.84, 0.84, 0.87)  → #D6D6DE
 *     dark : uSelC = (0.27, 0.27, 0.29)  → #45454A
 * ```
 * **没有折射、没有亮边、没有阴影、没有按压变化** —— 就是一块盖在底栏玻璃上的
 * 灰胶囊。上一版用同一个玻璃着色器 + 白层 0.86 去做「比底栏亮一档的玻璃珠」，
 * 那属于旧参考包的思路；新定稿就是实心灰，选中状态用「更黑一档的图标+文字」强调。
 *
 * 按住时它并不会自己消失：透镜放大到完全盖住它，且 [DropletDragController] 会按
 * 参考包的 `selA = max(0, 1 - a * 1.6)` 把本 View 的 alpha 淡出。
 */
class DockDropletView(context: Context) : View(context) {

    private var glassRef: WeakReference<DockGlassView>? = null

    private val path = Path()
    private val rect = RectF()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)

    /** 按下进度 0..1 —— 只为兼容控制器接口保留，新参考包下外观不变。 */
    private var press = 0f

    private var reported = false

    init {
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        setWillNotDraw(false)
    }

    fun bind(glass: DockGlassView) {
        glassRef = WeakReference(glass)
        invalidate()
    }

    fun setPress(v: Float) {
        val n = v.coerceIn(0f, 1f)
        if (kotlin.math.abs(press - n) < 0.01f) return
        press = n
        // 新参考包选中胶囊是纯色实心，按压不改变外观 —— 不 invalidate。
    }

    // ------------------------------------------------------------------ 绘制

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (width <= 0 || height <= 0) return

        if (!reported) {
            reported = true
            val p = parent as? android.view.ViewGroup
            Kit.log(
                "[droplet] 首次绘制 ${width}x$height tx=${translationX.toInt()} " +
                    "可见=${visibility == VISIBLE} 父=${p?.javaClass?.simpleName} " +
                    "z序=${p?.indexOfChild(this)}/${p?.childCount}"
            )
        }

        // 绘制区 = View 向内收一圈（外面那一圈是留给按压缩放和透镜过渡的）
        val ix = dp(NineTokens.DROPLET_INSET_X_DP)
        val iy = dp(NineTokens.DROPLET_PAD_DP)
        rect.set(ix, iy, width - ix, height - iy)
        if (rect.width() <= 1f || rect.height() <= 1f) return

        val minSide = minOf(rect.width(), rect.height())
        val radius = if (NineTokens.DROPLET_PILL_SHAPE) minSide / 2f
        else minSide * NineTokens.DROPLET_CORNER_RATIO

        path.reset()
        path.addRoundRect(rect, radius, radius, Path.Direction.CW)

        paint.reset()
        paint.isAntiAlias = true
        paint.style = Paint.Style.FILL
        paint.color = if (Skin.dockNight()) NineTokens.GLASS_SEL_DARK else NineTokens.GLASS_SEL_LIGHT
        canvas.drawPath(path, paint)
    }

    fun refreshSkin() {
        reported = false
        invalidate()
    }

    private fun dp(v: Float) = v * resources.displayMetrics.density
}
