package com.niunine.theme

import android.content.Context
import android.graphics.Canvas
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView

/**
 * 车况页下方并排的两张大卡（2.14.0）——照九号首页做的。
 *
 * ```
 * ┌──────────────┐ ┌──────────────┐
 * │              │ │  最近骑行      │   ← 上块 95dp
 * │    地图       │ │   0.5 km  ↗  │     左：地图（真地图重挂进来）
 * │              │ │              │     右：桃色 #FBE6D2
 * ├──────────────┤ ├──────────────┤
 * │ 吴川市第四中学 │ │ 投屏       › │   ← 下条 44dp，浅灰内嵌条
 * └──────────────┘ └──────────────┘
 * ```
 *
 * ===== 尺寸全部来自九号实机像素（1440x3168 / density 4，换算成 dp）=====
 *
 * ```
 * 卡片       670x616px = 167.5x154dp   圆角 20dp   内边距 5dp   白 #FFFFFF
 * 内上块     606x380px = 151.5x95dp    圆角 14dp
 * 内下条     606x176px = 151.5x44dp    圆角 14dp   灰 #EBECF0
 * 块间       20px = 5dp
 * 卡间距     20px = 5dp
 *
 * 最近骑行   14dp  #767279   距块顶 14dp、距块左 14dp
 * 数值       27dp 粗 #1E253D  距块底 19.5dp
 * 单位       12dp  次色      与数值同基线
 * ```
 *
 * 圆角是量出来的：卡片顶边每行最左白像素的偏移量拟合圆，
 * r=80px 时 dy=2/11/23/35 的偏移全部对上（62/39/24/14），即 **20dp**；
 * 内块拟合出 r≈56px，即 **14dp**。
 *
 * ===== 为什么这一块要自己造 =====
 *
 * 小牛这边是「位置 + 骑行数据」合成的一张竖卡（`niuStateCardRidingDataGroup`），
 * 里面塞了地址、时长、本次距离、总里程、能耗五样东西，横向一分为二根本塞不进去。
 * 所以这两张卡从底板到文字全部自己画，数据从宿主那几个 TextView 里**镜像**过来
 * （`niuStateCardCarLocationTv` / `ridingCardRecentDistanceValue`），
 * 宿主自己的那张卡整张隐藏 —— 它继续跑、继续更新，只是不显示。
 *
 * 唯一不能自己造的是**地图**：必须用宿主那个真的 `niuStateMapLayout`
 * （腾讯地图 TextureMapView），由 Theming 把它重挂进 [mapBox]。
 */
class RideCards(ctx: Context) : LinearLayout(ctx) {

    companion object {
        /** 打在自造控件上的标记，`paintView` 见到就跳过 UI 重构层（否则次色文字会被刷成主色）。 */
        val TAG = Any()

        /** 九号那个桃色块。 */
        private const val PEACH_LIGHT = 0xFFFBE6D2.toInt()
        private const val PEACH_DARK = 0xFF3B2C20.toInt()

        /** 内嵌条（位置 / OD 那一行）。 */
        private const val ROW_LIGHT = 0xFFEBECF0.toInt()
        private const val ROW_DARK = 0xFF23262C.toInt()

        /** 「最近骑行」那枚小标签，九号用的是比正文更淡的紫灰。 */
        private const val LABEL_LIGHT = 0xFF767279.toInt()
        private const val LABEL_DARK = 0xFF8E93A0.toInt()

        /** 地图窗口的实底（不透明，见 mapBox 处的注释）。只在瓦片没到时会露出来。 */
        private const val MAPBG_LIGHT = 0xFFE9ECF2.toInt()
        private const val MAPBG_DARK = 0xFF1D2026.toInt()

        /** 地址名的字号上下限（见 [fitName]）。 */
        private const val NAME_SP = 15f
        private const val NAME_MIN_SP = 11f

        /** 卡片高 154dp，上块 95dp + 5dp + 下条 44dp + 上下各 5dp。 */
        const val CARD_H_DP = 154f
        const val TOP_H_DP = 95f
        const val ROW_H_DP = 44f
        private const val PAD_DP = 5f
    }

    /** 地图要挂进来的那个方框。 */
    val mapBox: FrameLayout

    /**
     * 铺在真地图上的那一层「快照」。
     *
     * 为什么需要它 —— 这是 2.14 折腾最久的一个坑：
     * 把宿主的 `TextureMapView` 从原来的地图卡里搬进这张小窗之后，
     * 纹理里的内容一直是**对的**（`TextureView.getBitmap()` 读出来
     * 最暗像素 luma=70，路网、标注、水域全在），但屏幕上合成出来却常常是
     * 「蒙了一层白纱、只剩一成不透明度」，而且时好时坏、不会自愈。
     *
     * 试过并排除的：底衬透明、`clipToOutline` 圆角裁剪、父级 `RenderEffect`
     * 降饱和、抖尺寸逼 `onSizeChanged`、合成触摸触发重绘。都不治本。
     *
     * 既然**纹理是对的、显示是错的**，那就别依赖它的显示了：把纹理那一帧
     * `getBitmap()` 出来贴成一张图，盖在它上面。反正九号首页这张卡本身就是
     * **静态地图缩略图**，不是可拖拽的地图控件 —— 这样反而更接近原版。
     */
    private val mapShot: android.widget.ImageView

    private val leftCard: LinearLayout
    private val rightCard: LinearLayout
    private val locRow: FrameLayout
    private val locMask: View
    private val locInner: LinearLayout
    private val locName: TextView
    private val locTime: TextView
    private val recentBox: FrameLayout
    private val peachMask: View
    private val recentLabel: TextView
    private val recentVal: TextView
    private val recentUnit: TextView
    private val castRow: FrameLayout
    private val castMask: View
    private val castLabel: TextView
    private val castArrow: View

    private val cardBgL: GradientDrawable
    private val cardBgR: GradientDrawable
    private val mapBg: GradientDrawable
    private val locBg: GradientDrawable
    private val peachBg: GradientDrawable
    private val castBg: GradientDrawable
    private val arrowDrawable: ChevronDrawable

    /** 位置行上一次的宽度，用来判断需不需要重新量字号。 */
    private var lastLocW = -1

    /** 上一次渲染的指纹。 */
    private var lastKey: String? = null

    init {
        orientation = HORIZONTAL
        tag = TAG
        // 整体高度写死 154dp：两张卡是并排等分的，跟着内容量高度会互相打架
        layoutParams = LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, dp(CARD_H_DP))

        // ---------------- 左卡：地图 + 位置 ----------------
        cardBgL = roundRect(Skin.card(Skin.isNight(ctx)), dp(20f))
        leftCard = LinearLayout(ctx).apply {
            orientation = VERTICAL
            background = cardBgL
            setPadding(dp(PAD_DP), dp(PAD_DP), dp(PAD_DP), dp(PAD_DP))
            tag = TAG
        }
        mapBg = roundRect(MAPBG_LIGHT, dp(14f))
        mapBox = FrameLayout(ctx).apply {
            // `mapbg=1` 时把底衬刷成品红：用来分辨「地图本身没画到这里」
            // 和「有东西盖在地图上面」。前者会露出品红，后者还是白的。
            if (Flags.on("mapbg")) mapBg.setColor(0xFFFF00FF.toInt())
            // ⚠️ 这个底衬**必须是不透明色**，不能留 0x00000000（2.14.6 查出来的坑）。
            //
            // 底衬透明 + `clipToOutline = true` 时，高德那张 TextureMapView 只画出
            // 中间一块、四周泛白蒙了层纱一样（实测上半 327px 全是淡的，只有底下
            // 一小条是实的）。换成不透明底衬同一个包、同一台机器一次就好。
            // 原因在合成：父级带圆角裁剪又自认「半透明」时，TextureView 那一层
            // 会走 alpha 混合路径，GL 里预乘过的内容被再乘一次 alpha，就成了「水洗」。
            // 反正就是：**地图窗口得有个实底**。
            background = mapBg
            // 圆角裁到子级（地图是方的，必须裁）。
            // `mapclip=0` 可以关掉做对照实验。
            clipToOutline = !Flags.on("mapclip")
            tag = TAG
        }
        locBg = roundRect(ROW_LIGHT, dp(14f))
        // 结构是「FrameLayout 兜底 + 一层蒙版 + 一层横向内容」。
        //
        // 本来是给「把宿主那行搬进来当点击目标」准备的（那个方案会让宿主崩，
        // 已放弃，见 Theming 里 2.14.21 那段）。现在保留下来的原因是：
        // 蒙版铺满、内容单独一层，以后要加点击/水波纹都不用再动布局。
        locRow = FrameLayout(ctx).apply {
            background = locBg
            // 宿主搬进来的那一层是个方块，这一行是 14dp 圆角，不裁会露角
            clipToOutline = true
            tag = TAG
        }
        locMask = View(ctx).apply {
            background = locBg
            tag = TAG
            isClickable = false
        }
        locInner = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10f), 0, dp(10f), 0)
            tag = TAG
        }
        locName = label(ctx, NAME_SP, Skin.textPrimary(Skin.isNight(ctx)), bold = true).apply {
            ellipsize = android.text.TextUtils.TruncateAt.END
        }
        locTime = label(ctx, 11f, Skin.textSecondary(Skin.isNight(ctx)), bold = false)
        locInner.addView(locName, LinearLayout.LayoutParams(
            0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f,
        ))
        locInner.addView(locTime, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { leftMargin = dp(6f) })

        // 叠层顺序就是「宿主点击层 → 蒙版 → 文字」
        locRow.addView(locMask, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        locRow.addView(locInner, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))

        mapShot = android.widget.ImageView(ctx).apply {
            scaleType = android.widget.ImageView.ScaleType.FIT_XY
            visibility = GONE
            tag = TAG
        }
        mapBox.addView(mapShot, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))

        leftCard.addView(mapBox, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(TOP_H_DP),
        ))
        leftCard.addView(locRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(ROW_H_DP),
        ).apply { topMargin = dp(PAD_DP) })

        // ---------------- 右卡：最近骑行 + 投屏 ----------------
        cardBgR = roundRect(Skin.card(Skin.isNight(ctx)), dp(20f))
        rightCard = LinearLayout(ctx).apply {
            orientation = VERTICAL
            background = cardBgR
            setPadding(dp(PAD_DP), dp(PAD_DP), dp(PAD_DP), dp(PAD_DP))
            tag = TAG
        }
        peachBg = roundRect(PEACH_LIGHT, dp(14f))
        recentBox = FrameLayout(ctx).apply {
            background = peachBg
            // 叠层结构：桃色蒙版铺满，上面才是我们的文字。
            // 点击目标是这一层本身（见 [onRecentClick]），不是底下任何什么。
            clipToOutline = true
            tag = TAG
        }
        peachMask = View(ctx).apply {
            background = peachBg
            tag = TAG
            isClickable = false
        }
        recentBox.addView(peachMask, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        recentLabel = label(ctx, 14f, LABEL_LIGHT, bold = false).apply { text = "最近骑行" }
        // 数值 + 单位用一条水平 LinearLayout 装，靠 baselineAligned 同基线 ——
        // 和顶部电量块同一个做法：字号差 15dp，只有基线对齐才对得上。
        val valueRow = LinearLayout(ctx).apply {
            orientation = HORIZONTAL
            tag = TAG
        }
        recentVal = label(ctx, 27f, Skin.textPrimary(Skin.isNight(ctx)), bold = true)
        recentUnit = label(ctx, 12f, Skin.textSecondary(Skin.isNight(ctx)), bold = false)
        valueRow.addView(recentVal)
        valueRow.addView(recentUnit, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
        ).apply { leftMargin = dp(3f) })

        recentBox.addView(recentLabel, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.TOP or Gravity.START,
        ).apply {
            leftMargin = dp(14f)
            topMargin = dp(14f)
        })
        recentBox.addView(valueRow, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.BOTTOM or Gravity.START,
        ).apply {
            leftMargin = dp(14f)
            bottomMargin = dp(14f)
        })

        castBg = roundRect(ROW_LIGHT, dp(14f))
        castRow = FrameLayout(ctx).apply {
            background = castBg
            // 宿主那颗红按钮就藏在这行最底下（见 [adoptCastButton]）。
            // 它是个方块，而这一行是 14dp 圆角 —— 不裁剪的话四个角会透出红边。
            clipToOutline = true
            tag = TAG
            isClickable = true
            isFocusable = true
        }
        // 这层「蒙版」跟 castRow 自己的背景长得一模一样，作用是**盖住搬进来的宿主按钮**。
        // 为什么需要盖：见 [adoptCastButton]。
        castMask = View(ctx).apply {
            background = castBg
            tag = TAG
            isClickable = false
            isFocusable = false
        }
        castLabel = label(ctx, 16f, Skin.textPrimary(Skin.isNight(ctx)), bold = true).apply { text = "投屏" }
        arrowDrawable = ChevronDrawable(Skin.textSecondary(Skin.isNight(ctx)), dp(2f))
        castArrow = View(ctx).apply {
            background = arrowDrawable
            tag = TAG
        }
        castRow.addView(castMask, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        castRow.addView(castLabel, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT,
            Gravity.START or Gravity.CENTER_VERTICAL,
        ).apply { leftMargin = dp(14f) })
        castRow.addView(castArrow, FrameLayout.LayoutParams(dp(12f), dp(20f)).apply {
            gravity = Gravity.END or Gravity.CENTER_VERTICAL
            rightMargin = dp(14f)
        })

        rightCard.addView(recentBox, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(TOP_H_DP),
        ))
        rightCard.addView(castRow, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, dp(ROW_H_DP),
        ).apply { topMargin = dp(PAD_DP) })

        // 宽度变化（首帧 layout、切横竖屏）时重新量一次字号
        locRow.addOnLayoutChangeListener { _, l, _, r, _, _, _, _, _ ->
            val w = r - l
            if (w != lastLocW) {
                lastLocW = w
                locName.post { runCatching { fitName(locName.text.toString()) } }
            }
        }

        // 两张卡等分，中间 5dp 缝
        addView(leftCard, LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        addView(rightCard, LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f).apply {
            leftMargin = dp(5f)
        })
    }

    /**
     * 按可用宽度给地址名挑一个字号（15sp 起，最小 11sp）。
     *
     * 为什么不用 `setAutoSizeTextTypeUniformWithConfiguration`：它在
     * 「`layout_width = 0dp` + `weight = 1`」的 TextView 上不生效 ——
     * LinearLayout 先按宽度 0 量一遍、再按剩余宽度量一遍，autosize 在第一遍
     * 就定死成最小字号或者干脆不缩。实测 2.14.9 那版地址还是被截成
     * 「吴川市第四…」。自己量 `measureText` 反而简单可靠。
     */
    private fun fitName(text: String) {
        val avail = locName.width - locName.paddingLeft - locName.paddingRight
        if (avail <= 0 || text.isEmpty()) return
        val den = resources.displayMetrics.scaledDensity
        val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            typeface = android.graphics.Typeface.DEFAULT_BOLD
        }
        var sp = NAME_SP
        while (sp > NAME_MIN_SP) {
            paint.textSize = sp * den
            if (paint.measureText(text) <= avail) break
            sp -= 0.5f
        }
        if (kotlin.math.abs(sp - fittedSp) > 0.1f) {
            fittedSp = sp
            locName.setTextSize(TypedValue.COMPLEX_UNIT_SP, sp)
        }
    }

    /** 上一次给地址名定的字号，避免每次都 setTextSize 触发重排。 */
    private var fittedSp = NAME_SP

    /** 投屏那一行的点击回调（由 Theming 接上：转发给宿主的投屏按钮）。 */
    fun onCastClick(l: (() -> Unit)?) {
        castRow.setOnClickListener { l?.invoke() }
    }

    /**
     * 地图块被点：跳到宿主的地图/骑行页。
     *
     * 挂载点是 [mapShot]（那张纹理快照）—— 它在最上层，且是 ImageView，
     * 点它不会被下面的 `TextureMapView` 抢走事件。
     * 快照还没抓到时退回到 [mapBox] 本身。
     */
    fun onMapClick(l: (() -> Unit)?) {
        mapShot.setOnClickListener { l?.invoke() }
        mapBox.setOnClickListener { l?.invoke() }
    }

    /**
     * 「最近骑行」块被点：跳到宿主的骑行记录页。
     *
     * [recentBox] 里的文字/数值都不 clickable，事件会落到 recentBox 自己身上。
     */
    fun onRecentClick(l: (() -> Unit)?) {
        recentBox.setOnClickListener { l?.invoke() }
    }

    /**
     * 把宿主那颗「投屏」按钮搬进这行的**最底层**，让它成为唯一的触摸目标。
     *
     * 为什么不转发 `performClick()`：试过三种都对不上 ——
     *  · `performClick()` 在 `GONE` / `alpha=0` 的按钮上：回调跑了、返回 true，
     *    但「互联骑行」弹层就是不起来；
     *  · 把按钮挪到别处但保持可见：一样不起来；
     *  · 真机手指点它：正常打开。
     * 说明宿主是在**触摸事件链**里做判断的，只有真实触摸才作数。
     *
     * 所以干脆把它搬进来当这一行的底：它铺满整行（用户看不见，被 [castMask] 盖住），
     * 手指按在「投屏」上其实是按在它身上，效果和点宿主原来那颗按钮**完全一致**。
     *
     * 层级（FrameLayout 子 View 越靠后越在上层，触摸则从后往前命中）：
     * ```
     * 0  宿主 GoButtonView   ← 触摸目标
     * 1  castMask            ← 不透明蒙版，把它盖住
     * 2  「投屏」文字
     * 3  ›  箭头
     * ```
     * 上面三层都不 clickable，所以事件会一路落到第 0 层。
     */
    fun adoptCastButton(btn: View) {
        if (btn.parent === castRow) return
        (btn.parent as? ViewGroup)?.removeView(btn)
        // 让它铺满整行，手指点在任何位置都算点它
        runCatching {
            if (btn is ViewGroup) {
                for (i in 0 until btn.childCount) {
                    val c = btn.getChildAt(i)
                    val lp = c.layoutParams ?: continue
                    lp.width = ViewGroup.LayoutParams.MATCH_PARENT
                    lp.height = ViewGroup.LayoutParams.MATCH_PARENT
                    if (lp is ViewGroup.MarginLayoutParams) lp.setMargins(0, 0, 0, 0)
                    c.layoutParams = lp
                }
            }
        }
        castRow.addView(btn, 0, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))
        // 交给按钮自己处理点击，这行不再是点击目标
        castRow.isClickable = false
        castRow.isFocusable = false
        castRow.setOnClickListener(null)
    }

    /** 宿主那颗按钮有没有搬进来。 */
    fun hasCastButton(): Boolean = castRow.childCount > 3

    /**
     * 把宿主那张真地图收进来，放在快照层**下面**（第 0 位）。
     *
     * 不能用 `removeAllViews()`：快照层 [mapShot] 也在里面，一起清掉的话
     * 屏幕上就只剩那张「蒙白纱」的纹理了。
     */
    fun adoptMap(map: View) {
        for (i in mapBox.childCount - 1 downTo 0) {
            val c = mapBox.getChildAt(i)
            if (c !== mapShot) mapBox.removeView(c)
        }
        mapBox.addView(map, 0, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
        ))
    }

    /** 给快照层贴一张图。全白的画面直接丢弃 —— 那说明这一帧还没画出来。 */
    fun setMapShot(bmp: android.graphics.Bitmap?) {
        if (bmp == null || bmp.width <= 0 || bmp.height <= 0) return
        if (isBlankFrame(bmp)) return
        val old = runCatching { (mapShot.drawable as? android.graphics.drawable.BitmapDrawable)?.bitmap }.getOrNull()
        mapShot.setImageBitmap(bmp)
        if (mapShot.visibility != VISIBLE) mapShot.visibility = VISIBLE
        if (old != null && old !== bmp && !old.isRecycled) runCatching { old.recycle() }
    }

    /** 抽查 24x16 个点，最亮的都接近纯白就认为是空帧。 */
    private fun isBlankFrame(bmp: android.graphics.Bitmap): Boolean {
        val stepX = (bmp.width / 24).coerceAtLeast(1)
        val stepY = (bmp.height / 16).coerceAtLeast(1)
        var y = 0
        while (y < bmp.height) {
            var x = 0
            while (x < bmp.width) {
                val c = runCatching { bmp.getPixel(x, y) }.getOrDefault(0)
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                if (r < 240 || g < 240 || b < 240) return false
                x += stepX
            }
            y += stepY
        }
        return true
    }

    /**
     * 刷新内容。三个值都来自宿主自己的 TextView，我们只做搬运。
     *
     * 传空串表示宿主那边还没数据 —— 这时**保留上一次的文本**，不清空：
     * 宿主刷新时偶尔会短暂置空，跟着清空会闪一下。
     */
    fun bind(locNameText: String, locTimeText: String, recent: String, night: Boolean) {
        val key = "$locNameText|$locTimeText|$recent|$night"
        if (key == lastKey) return
        lastKey = key

        val primary = Skin.textPrimary(night)
        val secondary = Skin.textSecondary(night)
        cardBgL.setColor(Skin.card(night))
        cardBgR.setColor(Skin.card(night))
        locBg.setColor(if (night) ROW_DARK else ROW_LIGHT)
        castBg.setColor(if (night) ROW_DARK else ROW_LIGHT)
        peachBg.setColor(if (night) PEACH_DARK else PEACH_LIGHT)
        if (!Flags.on("mapbg")) mapBg.setColor(if (night) MAPBG_DARK else MAPBG_LIGHT)
        locName.setTextColor(primary)
        locTime.setTextColor(secondary)
        castLabel.setTextColor(primary)
        recentVal.setTextColor(primary)
        recentUnit.setTextColor(secondary)
        recentLabel.setTextColor(if (night) LABEL_DARK else LABEL_LIGHT)
        arrowDrawable.setColor(secondary)

        // 地址只留主名：宿主给的是「吴川市第四中学(新华西路南)」这种带括号补充的串，
        // 括号里那截在小窗里必然被省略号吃掉，还会把主名一起挤没
        // （实测 16sp 时只剩「吴川市第四…」）。九号的卡片也只显示一个短 POI 名。
        val shortLoc = locNameText.substringBefore('(').substringBefore('（').trim()
        if (shortLoc.isNotEmpty()) {
            locName.text = shortLoc
            locName.post { runCatching { fitName(shortLoc) } }
        }
        if (locTimeText.isNotEmpty()) locTime.text = locTimeText
        if (recent.isNotEmpty()) {
            // 宿主给的是 "0.5km" 这种连在一起的串，按「数字→非数字」切一刀
            val m = Regex("^([0-9]+(?:\\.[0-9]+)?)\\s*(.*)$").find(recent.trim())
            if (m != null) {
                recentVal.text = m.groupValues[1]
                recentUnit.text = m.groupValues[2]
            } else {
                recentVal.text = recent
                recentUnit.text = ""
            }
        }
    }

    private fun label(c: Context, sizeDp: Float, color: Int, bold: Boolean): TextView =
        TextView(c).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_DIP, sizeDp)
            setTextColor(color)
            includeFontPadding = false
            typeface = if (bold) android.graphics.Typeface.DEFAULT_BOLD else android.graphics.Typeface.DEFAULT
            tag = TAG
            isSingleLine = true
        }

    private fun roundRect(color: Int, r: Int): GradientDrawable =
        GradientDrawable().apply {
            cornerRadius = r.toFloat()
            setColor(color)
        }

    private fun dp(v: Float): Int = (v * resources.displayMetrics.density).toInt()
}

/**
 * 一个「›」——用在「投屏」右边，表示这一行可以点进去。
 *
 * 用两条线画而不是打字符：`›` 在不同字体里的大小/粗细差得很远，
 * 而且这枚箭头要跟着主题变色，用 Drawable 才好统一控制。
 */
class ChevronDrawable(private val color: Int, private val strokeW: Int) : Drawable() {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeCap = Paint.Cap.ROUND
        strokeJoin = Paint.Join.ROUND
        strokeWidth = strokeW.toFloat()
        this.color = color
    }
    private val path = Path()

    fun setColor(c: Int) {
        if (paint.color == c) return
        paint.color = c
        invalidateSelf()
    }

    override fun draw(canvas: Canvas) {
        val b = bounds
        if (b.width() <= 0 || b.height() <= 0) return
        val h = b.height().toFloat()
        val w = b.width().toFloat()
        // 60° 的折角：上下各走 1/4 高度，横向只走 w
        path.reset()
        path.moveTo(b.left + 0f, b.top + h * 0.22f)
        path.lineTo(b.left + w, b.top + h * 0.5f)
        path.lineTo(b.left + 0f, b.top + h * 0.78f)
        canvas.drawPath(path, paint)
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
