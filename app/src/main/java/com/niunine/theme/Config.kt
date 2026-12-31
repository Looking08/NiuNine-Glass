package com.niunine.theme

/**
 * 模块配置（纯数据，**绝不引用任何 libxposed 类型**）。
 *
 * 这条约束是硬性的：模块 App 自己的进程里没有 libxposed 的类，
 * 一旦本类的方法签名/字段里出现 `io.github.libxposed.api.*`，
 * 模块 App 可能在加载本类时直接抛 NoClassDefFoundError —— 表现就是「模块打不开」。
 * 配置从哪来见 [ConfigBridge] / [ConfigCache]（本类只管存字段）。
 */
object Config {

    /** 与 build.gradle.kts 的 versionName 保持一致；宿主日志里打的版本号取自这里。 */
    const val VERSION = "2.27.1"

    /** 配置的 SharedPreferences 文件名。模块 App 写、[ConfigProvider] 读，两边必须同名。 */
    const val PREF_FOR_APP = "config"

    /** 总开关：关掉后只保留守卫层，界面完全不动。 */
    var enableTheme = true

    /**
     * 安全模式。
     *
     * 打开方式（不需要重装 APK）：在宿主外部目录放一个空文件
     *   /sdcard/Android/data/com.niu.cloud/files/NiuNine/safe_mode
     * 下次启动只装守卫层，不碰任何 View 与 LayoutParams，界面保持原样。
     * 删掉该文件即恢复。
     *
     * 1.0.4 出现「被检测到闪退」之后加的：出事时用户的第一需求是「先能打开」，
     * 而不是「再给我一版试试」。所以必须有一个不依赖装机的退路。
     */
    var safeMode = false

    /**
     * 金丝雀角标：**2.22.2 起因用户要求已默认关闭**（Theming 也不再调用
     * [Canary.attach]，右上角不会再出现「NiuNine x.x.x ✓ 胶囊…」提示）。
     * 保留字段只是为了兼容旧的配置缓存/远程开关，不再影响界面。
     */
    var canary = false

    /**
     * 悬浮 Dock：原底栏清空 + 收成胶囊玻璃。
     * 关掉后回到「通栏玻璃」形态（仅在需要对照时使用）。
     */
    var dockFloating = true

    /** 胶囊宽度（dp）。底栏是 LinearLayout，改宽度后四个页签自动均分。 */
    var dockWidthDp = NineTokens.DOCK_WIDTH_DP

    /** 胶囊离屏幕底边的高度（dp）—— 「整体抬高」就调这个。 */
    var dockRaiseDp = NineTokens.DOCK_RAISE_DP

    /** 可拖动，松手弹性回位。关掉后 Dock 固定。 */
    var dockDraggable = true

    /**
     * 圆角抬升：把宿主 10dp 档的圆角抬到九号的 16dp。
     *
     * 这是「肉眼可见变化」的主力 —— 因为实测页面本来就是纯白
     * （`stateRootView bg=#FFFFFFFF`），「灰底刷白」这条改动天然没有观感。
     */
    var radiusLift = true

    /** 液态玻璃强度 0..100。0 = 纯半透明磨砂，100 = 完整折射。 */
    var glassStrength = 80

    /** 是否把底部四个页签文案改成九号的说法（设备/圈子/发现/我的）。 */
    var renameTabs = true

    // ===== 2.7.0 ~ 2.14.x 陆续加进来的开关 =====
    //
    // ⚠️ 这一组曾经因为 Config.kt 被回退到 1.0.6 而整体丢失，
    // 表现是一堆 `Unresolved reference`（dockLineCap / nineFont / selfShot ...），
    // 编译直接失败。补回来时默认值一律 true —— 它们对应的功能在线上都是开着的，
    // 默认改成 false 等于悄悄把这些效果关掉。

    /** 九号 MiSans 字体替换。 */
    var nineFont = true

    /** 自绘 UI 组件（卡片、按钮、分段控件按九号重画）。 */
    var uiKit = true

    /** 车况页整体视觉（车模 / 大数字 / 功能卡重排）。 */
    var vehicleUi = true

    /** 内容延伸到 Dock 下面（而不是被底栏切开）。 */
    var contentUnderDock = true

    /** 抹掉宿主页签的 `isSelected`，避免它自带的选中底色穿透玻璃。 */
    var killTabSelected = true

    /**
     * 兜底「盖条」开关（[DockTouchOverlay.onDraw]）。
     *
     * **默认必须关**：2.8.4 起宿主底栏顶上的分隔线已经由 `setClipBounds` 从源头裁掉，
     * 这条盖条成了冗余。开着反而会在底栏顶部画出一条 2dp 的色阶带（子胶囊内外
     * 两段色不同，250/255 的台阶在浅色下就是用户说的「白色横线」）。
     * 2.21.1 把它们关掉；只在极端机型裁不掉宿主线时才手动打开。
     */
    var dockLineCap = false

    /** 子胶囊（Droplet）指示器。 */
    var dropletIndicator = true

    /** 自截图：玻璃背景采样用。关掉后玻璃退化为纯色磨砂。 */
    var selfShot = true

    /** 诊断模式：把易盾 facade 的调用全部写日志，上线前关掉。 */
    var diag = true

    /**
     * 无条件吞掉进程退出。
     *
     * 1.0.4 的教训：原来的判据是「调用栈里出现 netease/htprotect 才算可疑」，
     * 但加固产品的杀进程动作大量发生在 **native 线程**里，走 JNI 回调 Java 的
     * `Process.killProcess` / `Runtime.exit` 时，Java 栈上是干净的 —— 判据不成立，
     * 于是「检测到就死」这件事完全没被拦住。
     *
     * 打开后：只要是本进程要退出，一律拦下并记录完整栈（谁调的、从哪调的）。
     * 代价是 App 自己主动退出（例如退出登录后自杀）也会被拦，
     * 但在「被检测就闪退」这个阶段，活着比干净重要。
     */
    var killGuardAlways = true

    /** 强制降级：0=自动，30/31/33=强制档位。用于验证降级视觉。 */
    var forceTier = 0

    /**
     * 流体云（2.15.0 合入）。
     *
     * 这个开关跟前一组不一样，它管的不是「好看」而是「多一个 hook」：
     * 打开后会在宿主进程里挂 `TextView.setText`。那是宿主的绝对热路径，
     * 虽然回调里只做长度和关键字判断，但在加固包里**任何**额外钩子都要按
     * 「可能被检测」来算账，所以默认关闭，由用户自己在卡片二里点头。
     */
    var fluidCloud = false

    /**
     * 官方强化（2.20.0）。
     *
     * 流体云页里与「模块流体云」并列的第二个通道：不自己发通知，而是在小牛进程内
     * 直调官方 OPPO 车联 SDK 的初始化入口（OplusCarReceiver.onReceive(INIT_OPLUS_SDK)），
     * 让官方车联充电流体云（sceneservice 渲染的胶囊）每次充电都出现；
     * 充电期间再用宿主 UID 的 AlarmManager 闹钟每 15 分钟保底唤醒。
     * 详见 fc/OcsBoost.kt。
     */
    var officialBoost = false

    /**
     * 小米超级岛（2.24.0）。
     *
     * 流体云里的第三种模式：同样由宿主读车况、模块 App 发通知，但通知按小米官方
     * 《超级岛开发指南》带上 `miui.focus.param`（大岛 / 小岛 / 状态栏 / 息屏 / 分享），
     * 只在 HyperOS 3（焦点通知协议 >= 3 且 persist.sys.feature.island=true）上渲染成岛。
     * 非小米系统上它自动退回模块流体云卡片（[com.niunine.theme.fc.FcRoute]），
     * 所以宿主侧的采集门禁认 [fcActive] 而不是单独认 [fluidCloud]。
     */
    var miIsland = false

    /** 充电上岛整条链路（模块流体云 / 小米超级岛）是否开着 —— 宿主进程里所有采集/保活门禁都用它。 */
    val fcActive: Boolean get() = fluidCloud || miIsland

    fun apply(remote: Map<String, Any?>?) {
        if (remote == null) return
        (remote["enableTheme"] as? Boolean)?.let { enableTheme = it }
        (remote["radiusLift"] as? Boolean)?.let { radiusLift = it }
        (remote["dockFloating"] as? Boolean)?.let { dockFloating = it }
        (remote["dockDraggable"] as? Boolean)?.let { dockDraggable = it }
        (remote["dockWidthDp"] as? Int)?.let { dockWidthDp = it.toFloat().coerceIn(200f, 480f) }
        (remote["dockRaiseDp"] as? Int)?.let { dockRaiseDp = it.toFloat().coerceIn(0f, 120f) }
        (remote["canary"] as? Boolean)?.let { canary = it }
        (remote["glassStrength"] as? Int)?.let { glassStrength = it.coerceIn(0, 100) }
        (remote["renameTabs"] as? Boolean)?.let { renameTabs = it }
        (remote["diag"] as? Boolean)?.let { diag = it }
        (remote["killGuardAlways"] as? Boolean)?.let { killGuardAlways = it }
        (remote["forceTier"] as? Int)?.let { forceTier = it }
        (remote["fluidCloud"] as? Boolean)?.let { fluidCloud = it }
        (remote["officialBoost"] as? Boolean)?.let { officialBoost = it }
        (remote["miIsland"] as? Boolean)?.let { miIsland = it }
    }

    // 说明：这里曾经有 loadFrom()/loadFromProvider() —— 分别走 LSPosed 远程 prefs
    // 和模块 App 的 ContentProvider。2.15.0 实测两条都不通（见 ConfigBridge 的注释），
    // 已删除，配置统一由 ConfigBridge（广播）+ ConfigCache（本地缓存）提供。

    fun describe(): String = buildString {
        appendLine("NiuNine Glass $VERSION")
        appendLine("目标：com.niu.cloud 5.19.0")
        appendLine()
        appendLine("enableTheme   = $enableTheme")
        appendLine("safeMode      = $safeMode   （放空文件 safe_mode 到宿主外部目录即可开启）")
        appendLine("killGuard     = always=$killGuardAlways   （无条件吞掉本进程退出）")
        appendLine("radiusLift    = $radiusLift   （10dp → 16dp 圆角）")
        appendLine("dockFloating  = $dockFloating （原底栏清空 + 胶囊）")
        appendLine("dockWidthDp   = ${dockWidthDp.toInt()}  dockRaiseDp = ${dockRaiseDp.toInt()}")
        appendLine("dockDraggable = $dockDraggable （长按拖动，松手弹性回位）")
        appendLine("canary        = $canary   （右上角「已注入」小标签，排查用，可关）")
        appendLine("glassStrength = $glassStrength")
        appendLine("renameTabs    = $renameTabs")
        appendLine("diag          = $diag")
        appendLine("forceTier     = $forceTier")
        appendLine("fluidCloud    = $fluidCloud   （模块流体云：模块自己读车况并发通知）")
        appendLine("officialBoost = $officialBoost   （OPPO 流体云：充电时进程内调 OPPO 车联 SDK 初始化 + 闹钟保底，可手动唤醒）")
        appendLine("miIsland      = $miIsland   （小米超级岛：HyperOS 上按官方 miui.focus.param 显示充电流体岛，其他系统退回模块卡片）")
        appendLine()
        appendLine("日志（宿主进程里）：")
        appendLine("/sdcard/Android/data/com.niu.cloud/files/NiuNine/niunine.log")
        appendLine()
        appendLine("看不到变化时按这个顺序查：")
        appendLine("1. 右上角有没有「已注入」小标签？没有 = 模块没被注入")
        appendLine("2. LSPosed 管理器 → 日志 → 搜 NiuNine，看 [boot] 那几行")
        appendLine("3. 日志里有 [theme] ViewTree: 整段 → 把那段发出来")
    }
}
