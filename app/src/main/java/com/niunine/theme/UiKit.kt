package com.niunine.theme

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.InsetDrawable
import android.graphics.drawable.RippleDrawable
import android.view.View
import android.widget.TextView
import java.lang.ref.WeakReference
import java.util.WeakHashMap

/**
 * UI 重构层 —— 按**实测参数**统一全 App 的按钮与文字，不靠类名猜。
 *
 * ===== 为什么要单独一个文件 =====
 *
 * [Theming.paintView] 那套是按「类名包含 Card / Line / TitleBar」匹配的，
 * 它只能覆盖我们已经认识的东西。而小牛的功能入口长什么样，实测是这样的：
 *
 * ```
 * AppCompatTextView 240x120 C 「安防」       15.0sp #FF2C2D2E B   ← 背景 null
 * AppCompatTextView 443x120 C 「小牛灵犀OS」 15.0sp #FF2C2D2E B   ← 背景 null
 * CarStateIconButton 200x200 C bg[?MaterialShapeDrawable]
 * GoButtonBgView 398x216 C bg[?MaterialShapeDrawable]
 * ```
 *
 * 也就是说：**功能入口是「没有任何背景的 TextView」**，图标按钮是
 * MaterialShapeDrawable 画的圆，而两者在类名上毫无共性。按类名写规则必然漏。
 *
 * 所以规则改按**渲染出来的特征**判断：
 *  - 可点击 + 背景是 MaterialShapeDrawable + 宽高相等 + ≤64dp → 圆形图标按钮
 *  - 可点击 + 背景为 null + 高度 ≤40dp + 文字 ≤8 字 → 文字型入口，补一层胶囊
 *  - 背景色是某个已知的中心性灰 → 统一到 [Skin] 的主/次文字色
 *
 * ===== 为什么改背景不会改布局 =====
 *
 * 给「没有任何背景的 TextView」加胶囊，最危险的是**尺寸**：
 * 这些 View 已经在父容器里量好、排好了（`240x120` 这种），
 * 一旦 `setPadding`，文字会被挤，甚至被裁。所以胶囊用 [InsetDrawable]
 * **在 View 内部内缩绘制** —— 画一层比 View 小的圆角底，layout 一个像素都不动。
 */
object UiKit {

    /**
     * 次级面：图标按钮底、文字入口胶囊底。
     *
     * 2.11.3 按九号实测校正：九号的图标圆底是 **#E1E3E9** —— 比页面底（#EBEFF6）
     * **深**一档，而不是浅一档。之前用的是「比页面白一档」，四个车控按钮浮在
     * 浅灰页面上，靠的是「白比灰亮」；九号的逻辑正好相反，靠的是「灰比白深」，
     * 所以它敢把圆底放进纯白卡片里。
     */
    private const val LIGHT_SURFACE = 0xFFE1E3E9.toInt()
    private const val DARK_SURFACE = 0xFF23272F.toInt()

    /** 按压态：亮色压深、暗色压亮。 */
    private const val LIGHT_PRESS = 0x1F0B1220
    private const val DARK_PRESS = 0x24FFFFFF

    private const val CHIP_RADIUS_DP = 12f

    /**
     * 胶囊的内缩量。
     *
     * 注意：`InsetDrawable` 会把内缩量当作 **background padding 反馈给 View**
     * （`View.setBackgroundDrawable` 里会读 `getPadding`），所以设了 6dp，
     * View 的可用宽度就会多出 12dp —— 实测那 6 个入口每个正好宽了 48px（6dp×2@4x）。
     *
     * 在这个场景里是**好事**：胶囊正好铺满整个 View，文字退到里面 6dp，
     * 于是不需要 `setPadding` 也能得到正常的内边距。但它确实会改变测量结果，
     * 所以只在「确认过是横向滚动条」的容器里用 —— 那里的父容器是
     * `HorizontalScrollView`，变宽只会让横向滚动多一点，不会挤压。
     * 换成固定宽度的 LinearLayout 就会把相邻元素挤变形。
     */
    private const val CHIP_INSET_X_DP = 6f
    private const val CHIP_INSET_Y_DP = 2f
    private const val ICON_MIN_DP = 24f
    private const val ICON_MAX_DP = 64f
    private const val CHIP_MAX_H_DP = 40f
    private const val CHIP_MAX_CHARS = 8

    /**
     * 已经处理过的 View → 处理时用的「配方签名」。
     *
     * 不能只记 `true`：宿主会在切页签/换标题时把自己的背景装回去，
     * 也可能切到暗色后需要换一套颜色。用签名比对，一旦对不上就重刷。
     */
    private val applied = WeakHashMap<View, String>()

    private fun surface(night: Boolean) = if (night) DARK_SURFACE else LIGHT_SURFACE
    private fun press(night: Boolean) = if (night) DARK_PRESS else LIGHT_PRESS

    /**
     * 入口。**只做视觉，不动 layout。**
     *
     * 调用点放在 [Theming.paintView] 的最前面：卡片/页签那几条规则会 `return`，
     * 落在后面的规则反而轮不到执行 —— 而文字色统一是全局的，必须谁都过一遍。
     */
    fun restyle(v: View) {
        if (!Config.uiKit) return
        // 调试开关：`nouikit=1` 整层关掉，用来 A/B 对比「有没有作用/有没有副作用」，
        // 不用重装 APK
        if (Flags.on("nouikit")) return
        val ctx = v.context ?: return
        val night = Skin.isNight(ctx)
        // 这两条是**全局安全**的：只动中性文字色和细线，不可能把布局搞乱
        runCatching { unifyText(v, night) }
        runCatching { styleDivider(v, night) }
        // 这两条会换背景，必须有确凿证据才动手 —— 见下面各自的锚点说明
        runCatching { styleIconButton(v, ctx, night) }
        runCatching { styleTextEntry(v, ctx, night) }
    }

    // ------------------------------------------------------------ 文字色

    /**
     * 把宿主的文字色归到九号的两档主/次色。
     *
     * 实测宿主同时用了三套「次要灰」：`#808699`、`#7C828C`、`#7C7C7C`、`#666666`，
     * 主文字是 `#2C2D2E`（偏暖）。放在同一屏里，温度不一致，
     * 看起来就像「几个页面的文字不是一套设计」—— 这是最廉价也最容易被感知的不统一。
     *
     * 只认「中性色」（R/G/B 三通道差 ≤24），彩色的字（品牌红、状态绿）一律不动：
     * 那些是有语义的，改了就丢信息。
     */
    private fun unifyText(v: View, night: Boolean) {
        val tv = v as? TextView ?: return
        val cur = runCatching { tv.currentTextColor }.getOrNull() ?: return
        val a = (cur ushr 24) and 0xFF
        if (a < 0xC0) return                       // 半透明文字不动（占位/禁用态有自己的语义）
        val r = (cur shr 16) and 0xFF
        val g = (cur shr 8) and 0xFF
        val b = cur and 0xFF
        val max = maxOf(r, g, b)
        val min = minOf(r, g, b)
        if (max - min > 24) return                 // 有彩度 → 语义色，不碰

        // ===== 2.11.3：颜色跟着**实际背景**走，而不是 uiMode =====
        //
        // 小牛的暗色是半套的：`社区` 页 uiMode=暗（32），但宿主把内容区画成纯白，
        // 同时按暗色主题给了白字 —— 结果就是**白底白字**，整页只剩几个灰块。
        // 2.11.2 之前这里直接用 `night`（=uiMode），于是我们把原本能看的深色字
        // 也一并改成了白色，反而更糟。
        //
        // 现在向上找最近的实心背景：白底一律按亮色出深字，
        // 深底按暗色出浅字，找不到就信 uiMode。
        val textNight = when (val bgLum = backingLum(v)) {
            null -> Skin.dockNight()      // 找不到实心背景：退回「整屏实测亮度」那套判断
            else -> bgLum < 128f
        }

        val target = when {
            // 实测宿主的「主文字」是 #2C2D2E（max=0x2E），比它更深的近黑一律归到九号主色
            max < 0x40 -> Skin.textPrimary(textNight)
            // #666666 / #7C7C7C / #7C828C / #808699 这些都属于次要信息，
            // 宿主混用了四种，统一成一种
            max < 0xB0 -> Skin.textSecondary(textNight)
            // 浅灰/近白：很可能是「深色底上的白字」。
            // 但如果最近的背景是白的，白字就是不可见的 —— 这种要改深。
            else -> if (textNight) return else Skin.textPrimary(false)
        }
        if (target != cur) runCatching { tv.setTextColor(target) }
    }

    /**
     * 向上找第一个「不透明实心背景」的亮度，找不到返回 null。
     *
     * 只认 `ColorDrawable` / `GradientDrawable` 的单色填充 ——
     * 图片、渐变、主题属性（`?attr/...` 解出来的 MaterialShapeDrawable）
     * 都不参与判断，因为它们的亮度没法在这里低成本算出来。
     * 深度限制 8 层：再往上就是 DecorView 之类，那里永远是 Activity 主题色，
     * 对「这一块文字该用深还是浅」没有参考意义。
     */
    private fun backingLum(v: View): Float? {
        var p: android.view.ViewParent? = v.parent
        var depth = 0
        while (p is View && depth < 8) {
            val c = colorOf(p.background)
            if (c != null && ((c ushr 24) and 0xFF) > 0xC0) {
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                return 0.299f * r + 0.587f * g + 0.114f * b
            }
            p = p.parent
            depth++
        }
        return null
    }

    private fun colorOf(d: android.graphics.drawable.Drawable?): Int? = when (d) {
        null -> null
        is android.graphics.drawable.ColorDrawable -> d.color
        is GradientDrawable -> runCatching { d.color?.defaultColor }.getOrNull()
        else -> null
    }

    // ------------------------------------------------------------ 分隔线

    /**
     * 卡片内部的分隔线。
     *
     * 实测 `View#niuStateCardDividerView 1352x4 bg[ColorFFFFFFFF]` ——
     * **一条纯白的分隔线铺在白卡片上**，等于不存在。卡内三段（位置 / 骑行数据 / 电池）
     * 因此糊成一整块，只能靠间距猜分组。
     *
     * 换成 [Skin.line] 的 1dp 淡线，分组立刻读得出来。
     */
    private fun styleDivider(v: View, night: Boolean) {
        if (v is TextView || v is android.widget.ImageView) return
        val h = v.height
        val thin = h in 1..(dp(2.2f, v.context).toInt().coerceAtLeast(2))
        val byId = runCatching { v.resources.getResourceEntryName(v.id) }
            .getOrNull()?.let { it.contains("Divider") || it.endsWith("Divider") } == true
        if (!thin && !byId) return
        if (v.width < dp(24f, v.context)) return
        val bg = v.background
        // 已经有我们画的线就不再碰（否则每帧都会重建 Drawable）
        if (bg is ColorDrawable && bg.color == Skin.line(night)) return
        val sig = "line${night}"
        if (applied[v] == sig) return
        applied[v] = sig
        runCatching { v.setBackgroundColor(Skin.line(night)) }
    }

    // ------------------------------------------------------- 圆形图标按钮

    /**
     * 图标按钮统一成「圆形 + 次级面 + 水波纹」。
     *
     * 实测对象：`CarStateIconButton` ×4（50dp 圆）、`CarBleStateView`（28dp 圆）、
     * `CarStateBatteryChargeView2`（95×40dp 胶囊）、`bbs_option` / `bbs_search`（40dp 无底）。
     *
     * 判据是「可点击 + 背景是 MaterialShapeDrawable + 宽高相等且 ≤64dp」，
     * 而不是类名 —— 因为 `bbs_option` 是 `AppCompatImageButton`、
     * `CarStateIconButton` 是自绘 View，名字上毫无共性。
     *
     * 圆形用 `cornerRadius = size/2` 直接算，不去依赖 MaterialShape 的
     * ShapeAppearanceModel（那是 androidx 内部结构，宿主换个版本就变）。
     */
    private fun styleIconButton(v: View, ctx: Context, night: Boolean) {
        if (!v.isClickable || v.width <= 0 || v.height <= 0) return

        val idName = runCatching { v.resources.getResourceEntryName(v.id) }.getOrNull()
        val cls = v.javaClass.name

        // ===== 只认有证据的对象（2.9.1 收紧）=====
        //
        // 2.9.0 的判据是「可点击 + 背景是 MaterialShapeDrawable + 正方形 + ≤64dp」，
        // 实机一跑就误伤两处：
        //   `MyInfoUserHeadImgView#head_portrait 256x256` —— 头像是 MaterialShapeDrawable
        //   画的圆，被我们套了一个灰圆，盖掉了它自己的描边；
        //   计数器「0 关注 / 0 粉丝 / 0 创作」是 6 个独立 TextView，也都可点击。
        //
        // 教训：**「看起来像按钮」不足以动手**。头像、计数器、海报图都可点击、
        // 都可能是方的、都可能有 MaterialShape 底。所以改成锚点制 ——
        // 类名或 id 必须命中我们实测确认过的那几个，否则一律不碰。
        val byClass = cls in ICON_CLASSES
        val byId = idName != null && ICON_IDS.any { idName.equals(it, true) || idName.startsWith(it) }
        if (!byClass && !byId) return

        val side = v.width.toFloat()
        val h = v.height.toFloat()
        val square = kotlin.math.abs(side - h) <= dp(2f, ctx)
        val inRange = side in dp(ICON_MIN_DP, ctx)..dp(ICON_MAX_DP, ctx)
        if (!square || !inRange) return

        val sig = "icon${night}${v.width}"
        if (applied[v] == sig) return
        applied[v] = sig
        runCatching {
            val shape = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                // 2.11.3：回到**次级面**（#E1E3E9），而不是卡片白。
                //
                // 2.10.1~2.11.2 用卡片白，是因为那时页面底是 #F1F3F6、圆底贴在
                // 页面上，白圆是唯一能看见的选择。现在车控区已经包进白卡
                // （见 Theming 的 carCtrlLayout 规则），白圆底贴白卡等于没有 ——
                // 九号的做法正好是反过来：圆底比卡片**深**一档。
                setColor(surface(night))
            }
            v.background = RippleDrawable(ColorStateList.valueOf(press(night)), shape, null)
        }
    }

    /** 类名锚点：实测确认过是「一个独立图标按钮」的自绘控件。 */
    private val ICON_CLASSES = setOf(
        "com.niu.cloud.main.niustatus.view.CarStateIconButton",
        "com.niu.cloud.main.niustatus.view.CarBleStateView",
    )

    /**
     * id 锚点：实测确认过是图标按钮的那些。
     *
     * 刻意**不写通配**（比如 `endsWith("Icon")`）—— 「我的」页的
     * `settingsIcon` / `scanImg` 是按钮，但 `niuStateCardIcon` 是卡片左侧的
     * 装饰图标，一旦通配就会给几十个卡片图标套上灰圆。
     */
    private val ICON_IDS = listOf(
        "settingsIcon",          // 我的页左上：设置
        "scanImg",               // 我的页右上：扫一扫
        "deviceManagerIcon",     // 车况页右上：「…」设备管理
        "bbs_option",            // 社区页右上：菜单
        "bbs_search",            // 社区页右上：搜索
        "bbs_message",           // 社区页右上：消息
        "carMessageCountIv",     // 车况页右上：消息（带角标）
        "bleStateView",          // 车况页：蓝牙状态
        "niuStateCarCtrlPower",  // 车控：电源
        "niuStateCarCtrlAlert",  // 车控：警报
        "niuStateCarCtrlCallCar",// 车控：寻车
        "niuStateCarCtrlCushion",// 车控：箱盖
    )

    // ------------------------------------------------------ 文字型功能入口

    /**
     * 「安防 / 音效 / 试车间 / 车机调校 / 灯光与照明 / 小牛灵犀OS」这一排。
     *
     * 实测它们全都是 `AppCompatTextView`，**背景为 null、没有下划线、没有圆角**，
     * 只有一行 15sp 粗体黑字。在九号的设计里，这种「可点的短语」是胶囊 chip，
     * 不然用户根本看不出它能点 —— 这也是用户说「重构 UI」时最直观的那一批东西。
     *
     * 胶囊用 [InsetDrawable] 内缩绘制：View 尺寸一个像素都不改，
     * 只是把底画小一圈，避免文字顶到圆角上。
     */
    private fun styleTextEntry(v: View, ctx: Context, night: Boolean) {
        val tv = v as? TextView ?: return
        if (!v.isClickable) return
        if (v.background != null) return
        if (v.height <= 0 || v.height > dp(CHIP_MAX_H_DP, ctx)) return

        // ===== 锚点（2.9.1）=====
        //
        // 2.9.0 只按「可点击 + 无背景 + 矮 + 字少」判断，结果「我的」页
        // 「0 关注 / 0 粉丝 / 0 创作」六个计数器全被套上了胶囊 ——
        // 它们同样可点击、同样无背景、同样矮、同样只有一两个字。
        // **结构上它和功能入口没有任何差别，只能靠「在这条已知的横条里」来区分。**
        //
        // 所以要求：向上三层之内，必须有一个实测确认过的容器 id。
        if (!insideChipAnchor(v)) return

        val txt = tv.text?.toString()?.trim() ?: return
        if (txt.isEmpty() || txt.length > CHIP_MAX_CHARS) return
        if (v.id != View.NO_ID && isStructuralId(v)) return

        val sig = "chip${night}${v.width}x${v.height}"
        if (applied[v] == sig) return
        applied[v] = sig
        runCatching {
            val pill = GradientDrawable().apply {
                cornerRadius = dp(CHIP_RADIUS_DP, ctx)
                setColor(surface(night))
            }
            v.background = RippleDrawable(
                ColorStateList.valueOf(press(night)),
                InsetDrawable(pill, dp(CHIP_INSET_X_DP, ctx).toInt(), dp(CHIP_INSET_Y_DP, ctx).toInt(),
                    dp(CHIP_INSET_X_DP, ctx).toInt(), dp(CHIP_INSET_Y_DP, ctx).toInt()),
                null
            )
        }
    }

    /**
     * 实测确认过「里面装的就是一排功能入口胶囊」的容器。
     *
     * `niuStateCarlinkChildLayout` 是车况页「车辆设置」卡里的横向滚条，
     * 6 个入口（音效 / 小牛灵犀OS / 车机调校 / 灯光与照明 / 安防 / 试车间）
     * 就是它的直接子 View。这一条实证来自 2.9.0 的实机 UI 清单。
     */
    private val CHIP_CONTAINER_IDS = setOf("niuStateCarlinkChildLayout")

    private fun insideChipAnchor(v: View): Boolean {
        var p: View? = v.parent as? View
        var depth = 0
        while (p != null && depth < 3) {
            val id = runCatching { p.resources.getResourceEntryName(p.id) }.getOrNull()
            if (id != null && id in CHIP_CONTAINER_IDS) return true
            p = p.parent as? View
            depth++
        }
        return false
    }

    /** 结构性的 id 不当作入口：标题、页签名、底栏文案这些不是 chip。 */
    private fun isStructuralId(v: View): Boolean = runCatching {
        val n = v.resources.getResourceEntryName(v.id)
        n.contains("title", true) || n.contains("subtitle", true) ||
            n.contains("tab", true) || n.contains("bottom", true) ||
            n.contains("main_buttom", true)
    }.getOrDefault(false)

    private fun dp(v: Float, ctx: Context?): Float =
        v * (ctx?.resources?.displayMetrics?.density ?: 3f)

    /** 主题切换后清空指纹，让所有规则重新算一遍。 */
    fun resetCache() = applied.clear()

    @Suppress("unused")
    private fun keepRef(v: View) = WeakReference(v)
}
