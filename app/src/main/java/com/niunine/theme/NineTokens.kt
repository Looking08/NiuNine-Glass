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
    const val DOCK_TINT_DARK = 0xFF181920.toInt()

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

    /**
     * 玻璃采样位图在 View 之外还要多抓一圈（dp）。**2.18.1 的关键修正。**
     *
     * 折射是「把形状**外面**的像素拖进来」：`off = 法线 × (1−t)^2.5 × uRefr`，
     * uRefr + uCA 合起来最大约 17dp。老的 `captureIfNeeded()` 只抓了
     * 「胶囊本体那么大」的一块位图，于是凡是落到胶囊外面的采样点全部 CLAMP
     * 到边缘像素 —— 结果就是：
     *
     * ```
     *   边缘内侧糊出一圈米灰色死色带（= 位图第 0 行/最后一行被拉长）
     *   色带与真实内容之间是一条**硬边水平线**（= 位图的矩形边界，没有抗锯齿）
     *   玻璃里面是均匀一片，读不出「透过去的内容」→ 一点都不液态
     * ```
     *
     * 用户说的「还有一条横线挡住」「底部的阴影也是异常」，一半就是它。
     * 余量取 30dp：够 17dp 的最大折射 + 一圈模糊半径，还不会把采样区域拉到屏幕外面
     * （底栏离地 22dp，多出去的几像素用页面底色垫住）。
     */
    const val GLASS_CAPTURE_PAD_DP = 30f

    /**
     * 底栏玻璃的**折射作用带宽度**（dp）。
     *
     * 2.18.5 按新参考包「酷安液态玻璃底栏」改回**固定 12px**（360dp 视口下即 12dp）：
     * `t = clamp(-d / 12., 0., 1.)`，衰减 `pow(1-t, 2)`，位移 `uBarP.w = 6`。
     *
     * 2.18.3 的 16dp 是自己定的；新参考包整套参数互相咬合（13/16 的带宽配 6 的位移），
     * 带宽越宽边缘弯折看起来越「厚」，反而读成塑料倒角。
     */
    const val GLASS_BEZEL_DP = 12f

    /** 底栏折射位移（dp）—— 对应参考包 `uBarP.w = 6`。 */
    const val GLASS_REFRACT_DP = 6f

    /**
     * 玻璃采样后的**饱和度**（2.18.8，方案 B 的 vibrancy）。
     *
     * 方案 B 在 `vibrancy()` 里给背景上一条 saturation = 1.5 的 ColorMatrix，
     * 再交给 blur/lens。这里折进着色器：采样后 `mix(lum, v, uSat)`。
     * 底栏有 66% 近白染色，主要影响在按下的透镜（不染色）里。
     */
    const val GLASS_SAT = 1.5f

    /**
     * 玻璃染色 —— **浅色近白、深色近黑**，强度 66%。
     *
     * 参考包 `dock-gl.js`：
     * ```
     *   light: uTint = (0.97, 0.97, 0.98)
     *   dark : uTint = (0.09, 0.09, 0.10)
     *   uBarP.y = 0.66
     * ```
     * 2.18.3/2.18.4 用的薄荷染色 + 白层是上一版参考包的思路；新参考包反过来 —
     * 66% 近白压出「磨砂玻璃」的奶白底，再靠固定 12px 折射、1.4px 外沿亮线
     * 和内容穿透后的模糊边界来读出液态。白层因此不再需要（uWhite = 0）。
     */
    val GLASS_TINT_LIGHT = floatArrayOf(0.97f, 0.97f, 0.98f)
    val GLASS_TINT_DARK = floatArrayOf(0.09f, 0.09f, 0.10f)

    /**
     * 染色强度（2.21.2）。
     *
     * 参考包是 0.66 —— 压出近白奶底，但用户实测反馈「底栏不够透明」：
     * 66% 的染色把底下的页面内容盖掉七成，剩下的只是灰蒙蒙一片，折射/透色都读不出来。
     * 降到 0.30 后约七成背景原样透出，只留一层很薄的玻璃色，亮底上仍然托得住深色图标文字。
     */
    const val GLASS_TINT_A = 0.30f

    /** 兼容旧引用；新代码请按明暗分别取 [GLASS_TINT_LIGHT] / [GLASS_TINT_DARK]。 */
    val GLASS_TINT = GLASS_TINT_LIGHT

    /** 选中胶囊：**灰色实心**（参考包 `uSelC = (0.84, 0.84, 0.87)` → #D6D6DE）。 */
    const val GLASS_SEL_LIGHT = 0xFFD6D6DE.toInt()
    const val GLASS_SEL_DARK = 0xFF45454A.toInt()

    /**
     * 选中胶囊的**宽高比**（宽 / 高）。
     *
     * 参考实现 64×50 = 1.28。我们原来把「胶囊高度 = 底栏高度」直接当宽度也是
     * 底栏高度用，加上左右各 4.5dp 内缩，长方形的宽高比掉到 1.0 上下 ——
     * 圆角又是高度一半，于是那颗胶囊**变成了一个正圆**（实机截图里就是一颗绿圆的球）。
     *
     * 现在反过来算：先定宽度（= 页签宽度 − 内缩），再按这个比例推高度，
     * 并夹在「底栏高度 × 0.94」以内 —— 保证它永远是横着的胶囊，不会顶出底栏。
     *
     * 1.32 实测下来还是偏「胖」，两端半圆吃掉太多视觉宽度，读起来仍像一颗圆珠。
     * 参考实现那颗之所以一眼就是「小胶囊」，是因为 64 宽里留了 14 的直边。
     * 取 1.45 之后 76×52dp 留出约 12dp 直边，才有「可以按的底板」的样子。
     */
    const val DOCK_SEL_RATIO = 1.45f

    // ------------------------------------------------------- 子胶囊（2.3.0）

    /**
     * 子胶囊的圆角（dp）。
     *
     * 「子胶囊」是用户给的定义：**选中页签背后那颗会滑动的小胶囊**，
     * 也就是显示「车况 / 社区」的那一颗，不是整块 dock。参考模块
     * `mmliquidglass` 里对应的类叫 `DropletPanel`。
     *
     * 为什么不取高度的一半做成「正胶囊」：页签高度实测 58dp，全圆角会变成
     * 一颗两头尖的橄榄，读不出「一块可以按的底板」。21dp 是圆角矩形里最接近
     * 胶囊、又还留着直边的那个档位。
     */
    const val DROPLET_CORNER_DP = 13f

    /**
     * 子胶囊 / 透镜的圆角比例（相对短边），2.21.5 起按苹果圆角矩形取 0.285：
     * 子胶囊高 ~45.5dp → 圆角 ~13dp；透镜放大后高度变大，圆角按同比例跟着放大，
     * 形状始终是同一只「圆角矩形」，不会从圆角矩形跳成胶囊。
     */
    const val DROPLET_CORNER_RATIO = 0.285f

    /**
     * 子胶囊也做成完整半圆（2.18.0）。
     *
     * 参考实现对选中胶囊的圆角是 `min(w, h) / 2` —— 96×84 的透镜、64×50 的小胶囊
     * 都是两头完整半圆的**胶囊**。我们原来固定 21dp，在 60dp 高的胶囊上只到 0.35，
     * 看起来是「一块圆角底板」，而不是「浮起来的一颗珠子」。
     *
     * 2.21.6：用户要「半圆矩形」—— 左右由两个半圆组成、中间平行，和苹果一样 →
     * 改回 true（圆角 = 短边 / 2 = selH/2，选中胶囊 66×50dp 的两头是完整半圆）。
     * 透镜同一套 [DockLensView.lensCorner] 也跟着是胶囊形。
     */
    const val DROPLET_PILL_SHAPE = true

    // ------------------------------------------------- 玻璃透镜（2.18.0，按住冒出）

    /**
     * 透镜相对选中胶囊的放大比例 —— 参考实现 96/64 = 1.5。
     *
     * 2.21.7：**宽高都用这个比例**（整体等比放大）。
     *
     * 之前高度挂在外层玻璃胶囊上（`pillH × 1.28`）：选中胶囊 264×182，透镜却算成
     * 396×379（宽高比 1.045），而圆角 = 短边/2（189.5）→ 直边只剩 396−379 = 17px，
     * 视觉上就是一颗圆球，用户反馈「子胶囊放大的时候也要半圆矩形」。
     * 现在 396×273（宽高比 1.45，和选中胶囊完全一致），两端完整半圆、中间 ~123px 直边，
     * 且出现过程 `w = selW + (maxW−selW)·ease`、`h` 同倍率插值，全程都是同一只半圆矩形。
     */
    const val LENS_W_RATIO = 1.5f

    /** 透镜里取色的收缩比例（>1 = 放大）。方案 A 的放大镜：1.28。 */
    const val LENS_MAG = 1.28f

    /** 边缘折射位移（dp）。参考实现 9，相对 62 高的底栏；这里是绝对值，直接用。 */
    const val LENS_REFRACT_DP = 9f

    /**
     * 色散倍率（相对折射位移，2.18.8 起着色器按方案 B 改为无量纲 7 采样色散）。
     * 1.0 表示四角最大错位约等于折射位移，直边干净。
     */
    const val LENS_DISPERSION = 1f

    /** 透镜 View 四周的绘制余量（dp）：投影、折射位移、抗锯齿都要地方落。 */
    const val LENS_PAD_DP = 16f

    /**
     * 子胶囊 View 上下各留的绘制余量（dp）。
     *
     * View 自己的画布**永远被自己的 bounds 裁掉** —— 投影想画在胶囊外面就必须
     * 让 View 比胶囊大一圈。这和 1.0.4 那次「投影从来不存在」是同一个坑，
     * 只不过那次犯在外层玻璃上。
     */
    const val DROPLET_PAD_DP = 6f

    /** 子胶囊左右内缩（dp）：页签宽度全铺满会糊成一片，收一点才有「一颗珠子」的边界。 */
    const val DROPLET_INSET_X_DP = 7f

    /** 拖拽：横向拖过 slop 就抢，松手吸附到最近页签。 */
    const val DRAG_SLOP_DP = 6f
    const val DRAG_SETTLE_MS = 320L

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
