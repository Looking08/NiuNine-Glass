package com.niunine.theme

import android.content.Context
import android.content.res.Configuration

/**
 * 明暗两套令牌。
 *
 * ===== 为什么需要这个文件（2.7.0）=====
 *
 * 之前所有颜色都是**写死的亮色常量**：页面刷纯白、卡片纯白、页签文字 #111、
 * 玻璃面 91% 白、边缘暗线 #1A2436。切到暗色模式之后：
 *
 *  - 宿主（`Theme.AppCompat.DayNight`）把页签文字换成白色、把选中图标底换成深色药丸；
 *  - 我们的玻璃面还是那层 91% 的白，糊在白色页面上；
 *  - 于是「白字落在白玻璃上」→ 三个未选中页签的图标和文字**整体消失**，
 *    只剩下那个深色药丸和它里面的白图标。
 *
 * 用户看到的就是「一切暗色就全部显示异常」。
 *
 * 这件事不能靠「关掉暗色」绕过 —— App 自己的主题是 DayNight，用户就是会用暗色。
 * 所以令牌必须成对：每一处硬编码颜色都要在这里有一份暗色对应值。
 *
 * 判断依据只用 `Configuration.uiMode`，不去读 AppCompatDelegate 的内部状态：
 * 前者是框架值，加固壳改不动；后者是私有字段，换个版本就没了。
 */
object Skin {

    const val LIGHT_PAGE = 0xFFFFFFFF.toInt()
    const val DARK_PAGE = 0xFF0E1013.toInt()

    /**
     * 页面**面**（card 下面那层底）—— 九号的车况/设备页是「浅灰底 + 纯白卡」，
     * 卡片靠底色差浮起来，而不是靠投影。
     *
     * 小牛的页面底色和卡片**都是纯白**，所以它的卡片只能靠 10dp 圆角和
     * 一层极淡的投影分开 —— 实机上基本看不出层次，整页像一张白纸。
     * 这是「不像九号」里最主要的一条。
     *
     * 2.11.2 按九号 6.10.13 的截图实测校正：卡片外那一圈是 **#EBEFF6**
     * （偏蓝的浅灰，不是中性灰）。之前用的 #F1F3F6 偏中性，跟九号比略暖一档。
     */
    const val LIGHT_SURFACE = 0xFFEBEFF6.toInt()
    const val DARK_SURFACE = 0xFF0A0C0F.toInt()

    /** 顶部氛围区的渐变起点：比面再白一档，读起来是「光从上面来」。 */
    const val LIGHT_SURFACE_TOP = 0xFFFDFDFF.toInt()
    const val DARK_SURFACE_TOP = 0xFF121620.toInt()

    const val LIGHT_CARD = 0xFFFFFFFF.toInt()
    const val DARK_CARD = 0xFF1B1F26.toInt()

    const val LIGHT_LINE = 0xFFEDEFF3.toInt()
    const val DARK_LINE = 0xFF262B33.toInt()

    /**
     * 九号的主文字色不是纯黑，是**带蓝的深墨** #1E253D。
     *
     * 这一点在两张截图对比时特别明显：小牛的 #111111 落在一堆中性灰里，
     * 读起来是「黑字」；九号的 #1E253D 落在同一片白上，整页会显得
     * 冷一点、贵一点 —— 就是那种说不出来但一眼能分辨的差别。
     */
    const val LIGHT_TEXT_PRIMARY = 0xFF1E253D.toInt()
    /** 次色同理：#8F929E 也是偏蓝的灰，实测自九号底栏未选中文字。 */
    const val LIGHT_TEXT_SECONDARY = 0xFF8F929E.toInt()

    const val DARK_TEXT_PRIMARY = 0xFFEDEFF2.toInt()
    const val DARK_TEXT_SECONDARY = 0xFF9BA1AA.toInt()

    /**
     * 暗色下玻璃的「面」，比页面底色亮一档 —— 玻璃是浮起来的，不是挖下去的。
     *
     * 亮色那一组必须**比页面白低一档**（244 左右），这是 2.7.1 改的：
     * 原来面是 91% 白，压在纯白页面上等于没有 —— 实测胶囊内外都是 255，
     * 整条 dock 只剩一圈描边，用户说的「没有液态玻璃效果」就是这个。
     * 现在面做成 92% 的冷白（≈#F3F5F9），页面 255 / dock 244 / 子胶囊 255，
     * 三个层次才分得开：dock 是「灰一档的玻璃」，选中的那颗是「更亮的一层玻璃」。
     */
    private val FACE_DARK = intArrayOf(
        0xE01C2028.toInt(), 0xD8181C23.toInt(), 0xD215191F.toInt(), 0xD4161A20.toInt()
    )
    private val FACE_LIGHT = intArrayOf(
        0xF2FAFBFE.toInt(), 0xEFF5F7FB.toInt(), 0xEBF0F3F8.toInt(), 0xEBF1F4F9.toInt()
    )

    /**
     * 边缘：亮色下是「外缘暗线」（在近白面上切出边界），
     * 暗色下必须反过来用**亮线** —— 深色背景上没有比背景更暗的东西能画出轮廓。
     *
     * 两条都做成闭合圆角轮廓，上缘渐变到全透明，这样永远不会重演
     * 「dock 上面横着一条线」那个投诉。
     */
    private val EDGE_DARK = intArrayOf(
        0x00FFFFFF, 0x1CFFFFFF, 0x2EFFFFFF, 0x3AFFFFFF
    )
    private val EDGE_LIGHT = intArrayOf(
        0x001A2436, 0x101A2436, 0x241A2436, 0x341A2436
    )

    private val DROPLET_DARK = intArrayOf(
        0x00FFFFFF, 0x22FFFFFF, 0x36FFFFFF, 0x44FFFFFF
    )
    private val DROPLET_LIGHT = intArrayOf(
        0x001A2436, 0x121A2436, 0x261A2436, 0x361A2436
    )

    /**
     * 子胶囊的「面」—— 一整块，从图标上沿兜到文字下沿，中间不分层。
     *
     * 为什么亮色下要**比玻璃再亮一点**（纯白不透明到 96% 白）：
     * 外层面已经抬到 91% 白，如果子胶囊也用半透明白，两层叠起来几乎同色，
     * 用户会说「子胶囊只是一片白」。只有让它逼近实白，才能在主胶囊上读出一块「浮起来的玻璃」。
     *
     * 暗色下反过来：比玻璃暗一档（#23272F → #1B1F26），
     * 像一块压深了的玻璃，靠那圈亮边把边界咬出来。
     */
    private val FACE_DROPLET_LIGHT = intArrayOf(
        0xFFFFFFFF.toInt(), 0xFAFFFFFF.toInt(), 0xF2FFFFFF.toInt()
    )
    private val FACE_DROPLET_DARK = intArrayOf(
        0xFF262B34.toInt(), 0xFF22262E.toInt(), 0xFF1D2128.toInt()
    )

    fun isNight(ctx: Context?): Boolean = runCatching {
        val m = ctx?.resources?.configuration?.uiMode ?: return false
        (m and Configuration.UI_MODE_NIGHT_MASK) == Configuration.UI_MODE_NIGHT_YES
    }.getOrDefault(false)

    /**
     * dock 这一层用亮还是暗 —— **由玻璃背后的实际明暗决定**，不是由系统档位决定。
     *
     * ===== 2.8.0：为什么不能只看 uiMode =====
     *
     * 小牛这个 App 的暗色支持是**半套**的。实机 `社区` 页：Activity 的
     * `uiMode=0x20`（暗色），但页面内容是白的、页签图标也被宿主画成了深色。
     * 此时如果按 uiMode 给一块暗玻璃，结果就是「深色图标 + 深色玻璃」——
     * 四个页签直接糊成一团，用户看到的就是「文字和图标全没了」。
     *
     * 反过来，车况页背后是深色地图，宿主图标是浅色，那里就该用暗玻璃。
     *
     * 所以判据换成「背后内容的平均亮度」：亮背景 → 亮玻璃 + 深色文字，
     * 暗背景 → 暗玻璃 + 浅色文字。宿主图标本来就是按它自己那套主题画的，
     * 这个规则天然和它一致，不会出现「字和底同色」。
     *
     * 带迟滞（hysteresis）：亮度在阈值附近抖动时不会来回闪。
     */
    @Volatile
    var dockDark: Boolean = false

    /** @return true 表示发生了切换，调用方需要重绘/重刷文字颜色 */
    fun decideDockDark(meanLum: Float): Boolean {
        if (meanLum < 0f) return false
        val was = dockDark
        dockDark = when {
            meanLum < 96f -> true      // 明确偏暗
            meanLum > 168f -> false    // 明确偏亮
            else -> was                // 中间地带保持不动，避免在渐变/图片上来回跳
        }
        return was != dockDark
    }

    /** dock 当前该用的那套调色板。 */
    fun dockNight(): Boolean = dockDark

    fun page(night: Boolean) = if (night) DARK_PAGE else LIGHT_PAGE
    fun surface(night: Boolean) = if (night) DARK_SURFACE else LIGHT_SURFACE
    fun surfaceTop(night: Boolean) = if (night) DARK_SURFACE_TOP else LIGHT_SURFACE_TOP
    fun card(night: Boolean) = if (night) DARK_CARD else LIGHT_CARD
    fun line(night: Boolean) = if (night) DARK_LINE else LIGHT_LINE

    fun textPrimary(night: Boolean) =
        if (night) DARK_TEXT_PRIMARY else LIGHT_TEXT_PRIMARY

    fun textSecondary(night: Boolean) =
        if (night) DARK_TEXT_SECONDARY else LIGHT_TEXT_SECONDARY

    fun face(night: Boolean) = if (night) FACE_DARK else FACE_LIGHT
    fun edge(night: Boolean) = if (night) EDGE_DARK else EDGE_LIGHT
    fun dropletRim(night: Boolean) = if (night) DROPLET_DARK else DROPLET_LIGHT
    fun dropletFace(night: Boolean) =
        if (night) FACE_DROPLET_DARK else FACE_DROPLET_LIGHT

    /** 采样补底：亮色补白（父级页面底色），暗色补深灰 —— 别再补白，否则暗色玻璃发灰白。 */
    fun backdropBase(night: Boolean) = if (night) DARK_PAGE else LIGHT_PAGE

    /**
     * 玻璃「面」最上端叠在页面底色上的最终颜色。
     *
     * 用途只有一个：盖住宿主底栏顶部那条 2dp 分隔线（见 [DockTouchOverlay]）。
     * 盖条必须和玻璃在同一高度上的颜色一致，否则盖上去会变成另一条更明显的线 ——
     * 所以这里不是随手写一个近似色，而是**按 alpha 合成算出来**：
     * `out = a*face + (1-a)*page`。
     */
    fun dockCap(night: Boolean): Int = composite(face(night)[0], backdropBase(night))

    /** 同上，但算的是「子胶囊的面」叠在外层玻璃面上 —— 盖条落在子胶囊范围内时用它。 */
    fun dropletCap(night: Boolean): Int =
        composite(dropletFace(night)[0], dockCap(night))

    /** out = a*fg + (1-a)*bg，返回不透明色。 */
    private fun composite(fg: Int, bg: Int): Int {
        val a = ((fg ushr 24) and 0xFF) / 255f
        fun mix(shift: Int): Int {
            val f = (fg shr shift) and 0xFF
            val b = (bg shr shift) and 0xFF
            return (a * f + (1 - a) * b).toInt().coerceIn(0, 255)
        }
        return (0xFF shl 24) or (mix(16) shl 16) or (mix(8) shl 8) or mix(0)
    }
}
