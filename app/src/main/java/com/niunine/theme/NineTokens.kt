package com.niunine.theme

/**
 * 设计令牌 —— 全部来自实测反编译，不是「想象中的九号」。
 *
 * 证据来源：
 *  - 九号出行 cn.ninebot.ninebot 6.10.13，resources.arsc 未加密，可直接读；
 *  - 主题 `Theme.Ninebot6`（parent Theme.MaterialComponents.Light.NoActionBar）
 *    colorPrimary = @color/color_white，页面背景 = @color/color_page_background = #FFFFFFFF；
 *  - 底栏布局 `activity_main_bottom`：cn.ninebot.ninebot.bottombar.BottomBarLayout，
 *    minHeight=61dp，background=@color/tab_bg = 日间 #B3FFFFFF / 夜间 #FF181920，
 *    五个 BottomBarItem（device / moment / shop / service / mine），图标是 Lottie。
 *  - 圆角刻度来自 ba_radius_* 系列（实测 four=4dp, eight=8dp, forty=40dp）。
 *
 * 小牛侧：
 *  - 包名 com.niu.cloud，5.19.0 (versionCode 51051900)，minSdk 28 / targetSdk 36；
 *  - 主题 `MainAppTheme`（parent Theme.AppCompat.DayNight.NoActionBar），colorAccent=#418CFB；
 *  - 首页 `activity_main_new` → id/main_function 是 com.niu.cloud.main.bottombar.BottomBarLayout，
 *    高 = @dimen/main_bottom_tab_height = 58dp，四个 BottomBarTextView；
 *  - 车况页 `niu_states_fragment`，根 id/stateRootView 背景 @color/color_F2F4F7；
 *    卡片圆角 @dimen/niu_state_card_radius = 10dp，卡高 90dp，车辆区高 483dp。
 */
object NineTokens {

    // ---------------------------------------------------------- 颜色（九号）

    const val PAGE_BG_LIGHT = 0xFFFFFFFF.toInt()
    const val PAGE_BG_DARK = 0xFF000000.toInt()

    /** 九号底栏底色：70% 白。已自带半透明，这正是「液态玻璃」的底子。 */
    const val DOCK_TINT_LIGHT = 0xB3FFFFFF.toInt()

    const val CARD_BG_LIGHT = 0xFFFFFFFF.toInt()
    const val CARD_BG_DARK = 0xFF1E1E1E.toInt()

    /** 九号正文/次要文字（实测 colorContent = #676B70）。 */
    const val TEXT_PRIMARY = 0xFF111111.toInt()
    const val TEXT_SECONDARY = 0xFF676B70.toInt()
    const val TEXT_TERTIARY = 0xFF9AA0A6.toInt()

    /** 小牛的品牌蓝（MainAppTheme.colorAccent = #418CFB），九号化时降饱和当点缀。 */
    const val NIU_ACCENT = 0xFF418CFB.toInt()

    // ------------------------------------------------------------ 尺寸

    /** 九号底栏最小高度。 */
    const val DOCK_HEIGHT_DP = 61f

    /**
     * 悬浮 Dock 的几何（1.0.4 起以「可视胶囊」为准）。
     *
     * 实测依据（`resout/res/layout/activity_main_new.xml`）：
     *  - 底栏 `BottomBarLayout` 是 LinearLayout 系，四个 `BottomBarTextView` 都是
     *    `layout_width=0dp + layout_weight=1` —— 所以**改底栏宽度，页签会自动重新均分**，
     *    不需要动子 View；
     *  - 实测 1440x232px（密度 3.0 → 480x77dp），高度保持宿主原值不碰，
     *    只改宽度与底边距，避免把页签挤到导航栏里；
     *  - 布局里**没有任何分隔线控件** —— 1.0.3 用户看到的那条横线，
     *    是我自己绘制的投影扩散到了胶囊上方造成的。
     */
    const val DOCK_WIDTH_DP = 320f
    const val DOCK_RAISE_DP = 16f
    const val DOCK_CORNER_DP = 22f

    /**
     * 胶囊是否做成**完整半圆**（圆角 = 高度的一半）。
     *
     * 2.18.0 起为 true，照酷安新版底栏（参考实现 `dock-gl.js` 的 `layout()`：
     * `r = 31 * float`，底栏 62 高 —— 正好是高度的一半）。
     *
     * 之前用固定 28dp：胶囊高 74dp（58 底栏 + 上下各 8dp 呼吸空间），
     * 28 只到 0.38 高度，读起来还是「圆角矩形」。而参考实现是**胶囊**，
     * 两头是完整半圆 —— 这是「悬浮小胶囊」和「一条贴底的白条」在观感上的分水岭。
     */
    /**
     * 底栏是不是**完整半圆**的两头（2.18.1 改回 false）。
     *
     * 参考实现里这条是 true：底栏 62 高、圆角 31，两头就是半圆。但那是**它**的几何：
     * 它的页签是缩在胶囊里面排的，选中胶囊碰不到两端的圆弧。
     *
     * 我们是**四个页签 weight=1 铺满整条底栏**：底栏 320dp / 4 = 80dp 一个页签。
     * 胶囊高 74dp、圆角 37dp 时，第一颗选中胶囊在竖直中线处的左边界离底栏左缘
     * 整整 37dp —— 而它只能内缩几 dp，于是**半个胶囊探到圆弧外面去了**
     * （实机截图里那颗胶囊明显吊在底栏左边外头）。
     *
     * 改成圆角矩形（28dp）之后：胶囊竖向半高 22.75dp 处的圆弧只推进到 3.6dp，
     * 内缩 7dp 就能稳稳落在里面。28dp 也正好是九号卡片的圆角语言，不违和。
     *
     * 2.21.6：用户要求「dock 和子胶囊改成半圆矩形：左右两个半圆、中间平行，和苹果一样」
     * → 改回完整半圆（圆角 = 高度一半，74dp 高 → 半径 37dp）。
     * 子胶囊左右各内缩 7dp、宽 66×高 50dp，嵌套在 37dp 半圆端里也留得住边距。
     */
    const val DOCK_PILL_SHAPE = true

    /**
     * 玻璃 View 四周的留白（dp）。
     *
     * 1.0.4/1.0.5 的一个隐蔽错误：玻璃 View 与胶囊一样大，于是**任何画在胶囊外面的
     * 像素都被自己的 bounds 裁掉** —— 投影从来没有出现过。1.0.3 用户看到的「一条横线」
     * 就是投影试图向上扩散失败后残留的那一点点。
     * 现在把 View 撑大 2×pad，胶囊画在里面、投影画在留白里，两件事同时成立。
     */
    const val DOCK_SHADOW_PAD_DP = 18f

    /**
     * 胶囊在底栏上下各多出的呼吸空间（dp）。
     *
     * 底栏高度是宿主测量值（实测 232px ≈ 58dp），「图标 + 文字」正好顶满。
     * 胶囊如果和底栏一样高，文字就贴着下缘的圆弧，看起来像「玻璃只兜住了图标」。
     * 加上这一圈之后，图标与文字整体落在胶囊中央，才「饱满」。
     *
     * 底栏本体会同步上移同样的量，所以胶囊下缘不会越过安全区。
     */
    const val DOCK_VPAD_DP = 8f

    /** 拖拽：横向拖过 slop 就抢，松手吸附到最近页签。 */
    const val DRAG_SLOP_DP = 6f

    /**
     * 九号卡片圆角。
     *
     * 2.11.2 之前是 16dp（凭「ba_radius 体系」猜的）。这一版**实测**了九号 6.10.13
     * 的截图：卡片左上角的弧线从 y=2012 走到 y=2090 才落到直边，
     * 垂直跨度 78px、水平跨度 73px，换算下来半径 ≈ 75px = **25dp**（density 3）。
     * 取 24dp 落库。
     *
     * 16 → 24 的差别在这一页上非常明显：16dp 读起来还是「iOS 6 时代的小圆角」，
     * 24dp 才是九号那种「整块圆润的悬浮卡片」。
     */
    const val CARD_RADIUS_DP = 24f

    /** 小牛卡片的原始圆角；`GradientDrawable.setCornerRadius` 命中这个区间才抬到 24dp。 */
    const val NIU_CARD_RADIUS_DP = 10f

    const val CARD_MARGIN_DP = 12f

    // ------------------------------------------------- 小牛侧的类名 / 资源名

    const val PKG = "com.niu.cloud"

    const val CLS_MAIN_ACTIVITY = "com.niu.cloud.main.MainActivityNew"
    const val CLS_BOTTOM_BAR = "com.niu.cloud.main.bottombar.BottomBarLayout"
    const val CLS_BOTTOM_ITEM = "com.niu.cloud.main.bottombar.BottomBarTextView"

    /** 车况页的几个关键自绘控件（实测存在于 niu_states_fragment 布局里）。 */
    val CAR_PAGE_VIEWS = listOf(
        "com.niu.cloud.main.niustatus.view.CarInfoAndStateLayout",
        "com.niu.cloud.main.niustatus.view.NiuStateCarImageView",
        "com.niu.cloud.main.niustatus.view.NiuStateCardContainerLayout",
        "com.niu.cloud.main.niustatus.view.GoButtonView",
        "com.niu.cloud.main.niustatus.view.NiuStateTitleBarLayout",
    )

    /** 需要统一改圆角/配色的卡片容器（NiuStateCard*CardGroup / Card）。 */
    const val CARD_CLASS_PREFIX = "com.niu.cloud.main.niustatus.cardview."

    // id 名（resources.arsc 里名字保留，可按名取 id）
    const val ID_BOTTOM_BAR = "main_function"
    const val ID_CAR_IMAGE = "niuStateCarImageView"
    const val ID_CARD_CONTAINER = "niuStateCardContainerLayout"
    const val ID_STATE_ROOT = "stateRootView"
    const val ID_FRAGMENT_CONTAINER = "fragment_container"

    // 需要改写的字符串 / 尺寸资源名
    const val STR_TAB_1 = "PN_111"          // 车况
    const val STR_TAB_2 = "Text_1986_L"     // 社区
    const val STR_TAB_3 = "PN_114"          // 牛市
    const val STR_TAB_4 = "PN_115"          // 我的
    const val DIM_TAB_HEIGHT = "main_bottom_tab_height"
    const val DIM_CARD_RADIUS = "niu_state_card_radius"
    const val DIM_CARD_MARGIN = "niu_state_card_vertical_margin"

    /** 页签文案 → 九号说法。 */
    val TAB_RENAME = mapOf(
        STR_TAB_1 to "设备",
        STR_TAB_2 to "圈子",
        STR_TAB_3 to "发现",
        STR_TAB_4 to "我的",
    )

    /**
     * 同一套映射的「按当前文案」版本。
     *
     * 为什么需要两份：[TAB_RENAME] 按资源名匹配，快的路径能拦到 getString；
     * 但小牛的底栏文字多半是 ViewBinding + setText 直接写死的，
     * 资源代理拦不到，只能等 View 已经显示出来之后按文本替换。
     * 两套并用才既快又全 —— 「我的」两边同名，不必映射。
     */
    val TAB_TEXT_RENAME = mapOf(
        "车况" to "设备",
        "社区" to "圈子",
        "牛市" to "发现",
    )
}
