package com.niunine.theme

import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.animation.LinearInterpolator
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 九号车况页头部：**大百分比 → 电量条 → 续航**（2.13.1），
 * 充电时在百分比右侧加一枚「⚡ 充电中」胶囊 + 电量条流光（2.13.3）。
 *
 * ===== 为什么要自己造这一块 =====
 *
 * 小牛原版是「大数字 34km（续航在前，最显眼）+ 一枚白胶囊里画个绿环写 54%」。
 * 九号正好反过来：**电量百分比才是主数字**，下面一条 100dp 的电量条，
 * 续航退成次要行「续航 88 km」。
 *
 * 小牛那两个 View 谁也改不动：
 *  - `estimatedMileageValueTv` 是一个 TextView，但内容和字号都是宿主每次刷新时重设的；
 *  - `CarStateBatteryChargeView2` 的绿环和「54%」是 `onDraw` 里自己画的，
 *    连无障碍树都没有（uiautomator 抓不到），更没有 TextView 可以改。
 * 所以这两块只能让宿主留着（INVISIBLE，继续绑数据），我们在上面重铺一层。
 *
 * ===== 实测尺寸（九号 1440x3168 / density 4，单位换算成 dp）=====
 *
 * ```
 * 50      数字高 110px = 27.5dp → 38dp 字号
 * %       数字高  35px =  8.75dp → 13dp
 * 电量条  401x20px = 100x5dp，圆角 2.5dp，填充 #3395FF，50% 刚好填一半
 * 续航    标签 14dp / 数值 20dp / 单位 12dp，同基线
 * ```
 *
 * 三个颜色分工：主数字和续航数值用主文字色，`%`、`续航`、`km` 用次文字色 ——
 * 九号这一块只有电量条是彩色的，其余全是中性墨色。
 *
 * ===== 充电动画（2.13.3）=====
 *
 * 小牛自己充电时的表现是「车模周围一圈绿色粒子」，用户明确要「和九号一样」，
 * 所以整块换成九号那套**冷蓝、克制**的语言，只做两件事：
 *
 *  1. 百分比右边浮出「⚡ 充电中」胶囊，闪电一亮一暗地呼吸 —— 告诉用户「在充」；
 *  2. 电量条的填充区里有一道**更亮的白色流光**自左向右循环扫过 ——
 *     这是九号「能量正在流进去」的视觉隐喻，也是整块唯一的动效焦点。
 *
 * 胶囊右边跟一小段次色文字「剩余 3小时42分」（2.13.4）。时长**不塞进胶囊**：
 * 九号的胶囊永远是短短一枚状态标，时长是补充说明，塞进去会变成一个比主数字
 * 还长的蓝底长条，把视觉重量整个抢走。
 *
 * 小牛原来那圈「车模四周向外飘散的绿色粒子」（`CarChargingParticleAnimView`）
 * 已被去掉 —— 散点外扩和「一道光流过电量条」本来就不是同一种语言，
 * 两者叠在一起只会互相打架。
 *
 * 两者共用**同一个** [ValueAnimator]（一个 1.8s 的相位 0→1 无限循环），
 * 相位同时驱动扫光位置和胶囊呼吸：动画只有一个时间源，不会互相打架，
 * 也只需要一个 animator 的生命周期管理。
 *
 * ⚠️ 相位刻意**不写进 render 的指纹 key** —— 那是 60fps 变化的量，
 * 写进去会导致每帧全量重刷文字和颜色。动画只碰两个地方：
 * `BarBg.phase` 和 `chip.alpha`，两者都只 invalidate 自己。
 */
class NineHeadBlock(ctx: Context) : LinearLayout(ctx) {

    companion object {
        /** 打在我们自建的这几个 TextView 上的标记，`paintView` 见到就跳过 UI 重构层。 */
        val TAG = Any()

        const val FILL = 0xFF3395FF.toInt()
        private const val TRACK_LIGHT = 0xFFE1E3E9.toInt()
        private const val TRACK_DARK = 0xFF2A2F38.toInt()

        /** 充电胶囊底：浅色是蓝的极淡一档，暗色是同一个蓝压到发黑。 */
        private const val CHIP_BG_LIGHT = 0xFFE8F1FE.toInt()
        private const val CHIP_BG_DARK = 0xFF15243A.toInt()

        /** 一个完整动画周期的时长：扫光走完一遍 + 胶囊呼吸两个来回。 */
        private const val PULSE_MS = 1800L
    }

    private val numTv: TextView
    private val pctTv: TextView
    private val bar: View
    private val barBg: BarBg
    private val rangeLabel: TextView
    private val rangeVal: TextView
    private val rangeUnit: TextView

    /** 「⚡ 充电中」胶囊。 */
    private val chip: LinearLayout
    private val chipBg: GradientDrawable
    private val chipBolt: ImageView
    private val chipTv: TextView

    /** 胶囊右边的「剩余 3小时42分」。 */
    private val remainTv: TextView

    /** 上一次渲染的指纹：`54|34|km|false|true`。一样就一个字节都不写。 */
    private var lastKey: String? = null

    /** 当前**应该**在放动画吗（充电中）。和 animator 的实际状态分开记： */
    private var wantPulse = false
    private var animator: ValueAnimator? = null

    init {
        orientation = VERTICAL
        gravity = Gravity.START
        setWillNotDraw(true)

        // ---- 第一行：54% ----
        //
        // ⚠️ 这里是**两层** LinearLayout，不是一层。
        //
        //   row1  水平、baselineAligned=false、gravity=CENTER_VERTICAL
        //    ├── numRow  水平、baselineAligned=true  [「54」+「%」]
        //    ├── chip
        //    └── remainTv
        //
        // 为什么不把四个子 View 平铺在一层里（2.13.4 的第一版就是这么写的，
        // 实测「剩余 1小时」掉到了电量条上方，比胶囊低了将近 18dp）：
        // LinearLayout 的基线对齐是 **childTop = 这一行的基线 - 子View基线 + topMargin**，
        // 也就是说 `topMargin` 不是「从行顶往下推」，而是**在基线对齐之后再叠加**——
        // 胶囊和「剩余」都写了 topMargin，结果又被基线算法推了一遍，越推越低。
        // 拆成两层后：内层只管「54」和「%」的基线（这两个必须靠基线，
        // 不同字号用 gravity=BOTTOM 对齐会差两三像素）；外层完全不做基线对齐，
        // 直接用 CENTER_VERTICAL 把胶囊、时长、数字块三者按**垂直中线**对齐 ——
        // 也就不再需要任何 topMargin 微调。
        val numRow = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            gravity = Gravity.START
        }
        val row1 = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            isBaselineAligned = false
        }
        numTv = text(ctx, 38f, Skin.textPrimary(Skin.isNight(ctx)), bold = true)
        pctTv = text(ctx, 13f, Skin.textSecondary(Skin.isNight(ctx)), bold = false)

        // ---- 充电胶囊 ----
        // 底是圆角矩形，不用 Drawable.setAlpha 做呼吸（会和胶囊文字分开闪烁），
        // 直接在 LinearLayout 上设 alpha —— 整枚胶囊（底 + 闪电 + 文字）一起淡。
        chipBg = GradientDrawable().apply {
            cornerRadius = dp(ctx, 9f).toFloat()
            setColor(CHIP_BG_LIGHT)
        }
        chipBolt = ImageView(ctx).apply {
            setImageDrawable(BoltDrawable(FILL))
            tag = TAG
        }
        chipTv = text(ctx, 11.5f, FILL, bold = true).apply { text = "充电中" }
        chip = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = chipBg
            setPadding(dp(ctx, 8f), dp(ctx, 4f), dp(ctx, 10f), dp(ctx, 4f))
            tag = TAG
            visibility = GONE
            addView(chipBolt, LinearLayout.LayoutParams(dp(ctx, 11f), dp(ctx, 13f)).apply {
                rightMargin = dp(ctx, 4f)
            })
            addView(chipTv)
        }

        numRow.addView(numTv)
        numRow.addView(pctTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = dp(ctx, 3f)
        })
        // 外层按垂直中线对齐，所以胶囊和时长都**不需要** topMargin 微调
        // （正是那个 topMargin 在基线对齐下被叠加了两次，把「剩余」推下去的）。
        row1.addView(numRow)
        row1.addView(chip, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = dp(ctx, 12f)
        })

        // 剩余时间：**不放进胶囊里**。九号的胶囊永远是短的一枚状态标，
        // 时长属于「补充说明」，用次色小字跟在旁边才对 ——
        // 塞进胶囊会变成一个蓝底长条，比主数字还长，把视觉重量抢过去。
        remainTv = text(ctx, 11.5f, Skin.textSecondary(Skin.isNight(ctx)), bold = false).apply {
            visibility = GONE
        }
        row1.addView(remainTv, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = dp(ctx, 8f)
        })

        // ---- 电量条 ----
        barBg = BarBg(TRACK_LIGHT, FILL, 0f)
        bar = View(ctx).apply { background = barBg }

        // ---- 第二行：续航 34 km ----
        val row2 = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            gravity = Gravity.START
        }
        rangeLabel = text(ctx, 14f, Skin.textSecondary(Skin.isNight(ctx)), bold = false)
        rangeVal = text(ctx, 20f, Skin.textPrimary(Skin.isNight(ctx)), bold = true)
        rangeUnit = text(ctx, 12f, Skin.textSecondary(Skin.isNight(ctx)), bold = false)
        rangeLabel.text = "续航"
        row2.addView(rangeLabel)
        row2.addView(rangeVal, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = dp(ctx, 5f)
        })
        row2.addView(rangeUnit, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            leftMargin = dp(ctx, 3f)
        })

        addView(row1)
        addView(bar, LinearLayout.LayoutParams(dp(ctx, 100f), dp(ctx, 5f)).apply {
            topMargin = dp(ctx, 6f)
        })
        addView(row2, LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
            topMargin = dp(ctx, 6f)
        })
    }

    /**
     * 渲染。
     *
     * @param percent 电量百分比，拿不到就传 null（这时整块降级成只显示续航，
     *                绝不显示一个假的 0%）
     * @param range   续航数值（不带单位），如 "34"
     * @param unit    续航单位，如 "km"
     * @param charging 车辆是否正在充电（决定胶囊和流光）
     * @param remainText 充电剩余时长，如 "3小时42分"；null 表示宿主没给，只显示胶囊
     */
    fun render(
        percent: Int?,
        range: String,
        unit: String,
        night: Boolean,
        charging: Boolean,
        remainText: String?,
    ) {
        val key = "$percent|$range|$unit|$night|$charging|$remainText"
        if (key == lastKey) return
        lastKey = key

        val primary = Skin.textPrimary(night)
        val secondary = Skin.textSecondary(night)
        numTv.setTextColor(primary)
        pctTv.setTextColor(secondary)
        rangeLabel.setTextColor(secondary)
        rangeVal.setTextColor(primary)
        rangeUnit.setTextColor(secondary)
        remainTv.setTextColor(secondary)
        barBg.setColors(if (night) TRACK_DARK else TRACK_LIGHT, FILL)
        chipBg.setColor(if (night) CHIP_BG_DARK else CHIP_BG_LIGHT)

        if (percent == null) {
            // 拿不到电量：主数字让给续航，条子收起来 —— 宁可少一块，也不要假数据
            numTv.text = range
            pctTv.text = unit
            bar.visibility = GONE
            rangeLabel.visibility = GONE
            rangeVal.visibility = GONE
            rangeUnit.visibility = GONE
        } else {
            numTv.text = percent.toString()
            pctTv.text = "%"
            bar.visibility = VISIBLE
            barBg.setRatio(percent / 100f)
            rangeLabel.visibility = VISIBLE
            rangeVal.visibility = VISIBLE
            rangeUnit.visibility = VISIBLE
            rangeVal.text = range
            rangeUnit.text = unit
        }

        // 没电量数字时也没必要喊「充电中」—— 那块已经降级成纯续航了
        val showChip = charging && percent != null
        chip.visibility = if (showChip) VISIBLE else GONE
        if (showChip && !remainText.isNullOrEmpty()) {
            remainTv.text = "剩余 $remainText"
            remainTv.visibility = VISIBLE
        } else {
            remainTv.visibility = GONE
        }
        wantPulse = showChip
        applyPulse()
    }

    // ---------------------------------------------------------------- 动画

    /**
     * 按 [wantPulse] 起停 animator。
     *
     * 单独拆出来是因为有两个触发点：`render`（数据变了）和 `onAttachedToWindow`
     * （页面切回来）。只写在 render 里的话，从别的页面返回时 `lastKey` 没变、
     * 指纹早退，动画就再也不启动了 —— 表现为「返回后充电动画停住」。
     */
    private fun applyPulse() {
        if (wantPulse && isAttachedToWindow) startPulse() else stopPulse()
    }

    private fun startPulse() {
        if (animator != null) return
        val a = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = PULSE_MS
            repeatCount = ValueAnimator.INFINITE
            // 线性：扫光必须匀速走，用加速曲线会在两端突然「窜」一下
            interpolator = LinearInterpolator()
            addUpdateListener { va ->
                val p = va.animatedValue as Float
                barBg.setPhase(p)
                // 呼吸：一个周期内两个来回。0.62 是最暗值 —— 再低就像坏了在闪，
                // 九号的呼吸幅度很浅，只做到「能看出在动」。
                val r = 0.5f + 0.5f * kotlin.math.cos(p * 4f * Math.PI.toFloat())
                chip.alpha = 0.62f + 0.38f * r
            }
            start()
        }
        animator = a
    }

    private fun stopPulse() {
        animator?.let { runCatching { it.cancel() } }
        animator = null
        barBg.setPhase(-1f)
        if (chip.alpha != 1f) chip.alpha = 1f
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        applyPulse()
    }

    override fun onDetachedFromWindow() {
        // 页面滚走/切页时立刻停 —— 后台还在 60fps 重绘一条 100dp 的条子，
        // 是纯粹的耗电。
        stopPulse()
        super.onDetachedFromWindow()
    }

    /** 给 [Theming] 的每秒轮询用：现在还需不需要动画。 */
    fun isChargingForAnim(): Boolean = wantPulse

    private fun text(c: Context, sizeDp: Float, color: Int, bold: Boolean): TextView =
        TextView(c).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, sizeDp)
            setTextColor(color)
            includeFontPadding = false
            typeface = if (bold) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
            tag = TAG
            isSingleLine = true
        }

    private fun dp(c: Context, v: Float): Int = (v * c.resources.displayMetrics.density).toInt()
}

/**
 * 一颗闪电。用 Path 画而不是用 emoji/字体里的 ⚡：
 *
 *  - emoji 在某些 ROM 上会渲染成**彩色贴图**（黄底），和九号这套冷蓝完全不搭；
 *  - 字体字形 ⚡（U+26A1）在部分中文字体里是没有的，会掉成豆腐块。
 *
 * 24x24 的视口里画一条经典折线，再整体缩放到实际 bounds 居中。
 */
class BoltDrawable(tint: Int) : Drawable() {

    // ⚠️ 形参必须叫 tint 之类的名字，不能叫 color：
    // 写成 `Paint(...).apply { this.color = color }` 时，等式右边的 `color`
    // 会被解析成**接收者自己的** Paint.color（初始 0 = 黑），而不是外层属性 ——
    // 实测就是一颗黑色闪电，而不是九号蓝。
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { this.color = tint }
    private val path = Path()
    private val src = RectF()
    private val dst = RectF()
    private val m = Matrix()

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0) return
        if (path.isEmpty) {
            path.moveTo(13.2f, 1.6f)
            path.lineTo(4.4f, 13.6f)
            path.lineTo(10.4f, 13.6f)
            path.lineTo(8.8f, 22.4f)
            path.lineTo(17.9f, 10.2f)
            path.lineTo(11.7f, 10.2f)
            path.close()
            src.set(4.4f, 1.6f, 17.9f, 22.4f)
        }
        dst.set(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())
        m.setRectToRect(src, dst, Matrix.ScaleToFit.CENTER)
        canvas.save()
        canvas.translate(0f, 0f)
        val p = Path(path)
        p.transform(m)
        canvas.drawPath(p, paint)
        canvas.restore()
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java", ReplaceWith("PixelFormat.TRANSLUCENT"))
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}

/**
 * 一根电量条：底轨 + 填充，一次画完。
 *
 * 为什么不拿两个 View 叠：两个 View 要在 `onLayout` 里算填充宽度，
 * 而这一块的宽度是固定的 100dp —— 一个 Drawable 画两笔就够了，
 * 还省掉一层 requestLayout。
 *
 * ===== 充电流光（2.13.3）=====
 *
 * 非充电时 `phase < 0`，`draw` 里那段直接跳过，热路径和以前一模一样。
 * 充电时在**填充区**内叠一道白色渐变光带（中间最亮、两端淡出），
 * 由 `phase`（0→1）驱动自左向右循环。光带比可见区宽 2 倍带宽，
 * 所以起点和终点都在画面外 —— 循环接缝处不会有「突然从左边冒出来」的跳动。
 *
 * 渐变用缓存的 [LinearGradient] + `setLocalMatrix` 平移，不是每帧 new 一个：
 * 60fps 下每帧新建 shader 是稳定的内存抖动来源，而这个动画可能一充就是几小时。
 */
class BarBg(track: Int, fill: Int, ratio: Float) : Drawable() {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var trackColor = track
    private var fillColor = fill
    private var r = ratio
    private val rect = RectF()

    /** 充电流光相位，0→1；负数表示不放动画。 */
    private var phase = -1f

    private var shader: LinearGradient? = null
    private var shaderW = 0f
    private val gradMatrix = Matrix()
    private val highlight = Paint(Paint.ANTI_ALIAS_FLAG)

    fun setColors(track: Int, fill: Int) {
        if (trackColor == track && fillColor == fill) return
        trackColor = track
        fillColor = fill
        invalidateSelf()
    }

    fun setRatio(v: Float) {
        val c = v.coerceIn(0f, 1f)
        if (kotlin.math.abs(c - r) < 0.001f) return
        r = c
        invalidateSelf()
    }

    fun setPhase(p: Float) {
        if (kotlin.math.abs(p - phase) < 0.0005f) return
        phase = p
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0) return
        val rad = b.height() / 2f
        paint.color = trackColor
        rect.set(b.left.toFloat(), b.top.toFloat(), b.right.toFloat(), b.bottom.toFloat())
        canvas.drawRoundRect(rect, rad, rad, paint)
        if (r <= 0f) return
        paint.color = fillColor
        val fillRight = b.left + b.width() * r
        rect.set(b.left.toFloat(), b.top.toFloat(), fillRight, b.bottom.toFloat())
        canvas.drawRoundRect(rect, rad, rad, paint)

        if (phase < 0f) return
        drawSweep(canvas, b.left.toFloat(), b.top.toFloat(), fillRight, b.bottom.toFloat(), rad)
    }

    /**
     * 在填充区里画那道扫光。
     *
     * 带宽取条的 55%（100dp 的条 → 55dp 的光带），太低就看不见，
     * 太高整条一起亮就变成「呼吸」而不是「流动」。
     */
    private fun drawSweep(canvas: Canvas, left: Float, top: Float, right: Float, bottom: Float, rad: Float) {
        val span = right - left
        if (span <= rad * 2f) return
        val bandW = maxOf(span * 0.55f, rad * 6f)
        if (shader == null || shaderW != bandW) {
            shader = LinearGradient(
                0f, 0f, bandW, 0f,
                intArrayOf(
                    Color.TRANSPARENT,
                    0x59FFFFFF,          // 35% 白 —— 再亮就把蓝色洗成灰白
                    0xB3FFFFFF.toInt(),  // 70% 白：光带正中
                    0x59FFFFFF,
                    Color.TRANSPARENT,
                ),
                // 位置不完全居中：亮芯偏前一点，读起来像「光在往前跑」而不是对称的一团
                floatArrayOf(0f, 0.24f, 0.5f, 0.76f, 1f),
                Shader.TileMode.CLAMP,
            )
            highlight.shader = shader
            shaderW = bandW
        }
        // 起点从 left-bandW 走到 right，走完全程正好把光带完全送出去
        val x = left - bandW + (span + bandW) * phase
        gradMatrix.setTranslate(x, 0f)
        shader?.setLocalMatrix(gradMatrix)

        canvas.save()
        // 裁到填充区的圆角里：不裁的话光带会盖到底轨（灰色的空槽）上，
        // 「只有充进去的那一段在发光」这个语义就没了
        val clip = Path().apply { addRoundRect(left, top, right, bottom, rad, rad, Path.Direction.CW) }
        canvas.clipPath(clip)
        canvas.drawRect(x, top, x + bandW, bottom, highlight)
        canvas.restore()
    }

    override fun setAlpha(alpha: Int) {
        paint.alpha = alpha
        invalidateSelf()
    }

    override fun setColorFilter(colorFilter: ColorFilter?) {
        paint.colorFilter = colorFilter
        invalidateSelf()
    }

    @Deprecated("Deprecated in Java", ReplaceWith("PixelFormat.TRANSLUCENT"))
    override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
}
