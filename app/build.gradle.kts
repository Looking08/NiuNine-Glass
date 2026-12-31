plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.niunine.theme"
    /*
     * 2.16.0 起 compileSdk / targetSdk 都是 36。
     *
     * 这不是「顺手升级」，是流体云能不能用的**硬性前提**：真机对比下来
     * 「targetSdk >= 36」和「manifest 声明 POST_PROMOTED_NOTIFICATIONS」两个条件缺一不可，
     * 只满足后者时 `canPostPromotedNotifications()` 仍然返回 false，通知就永远进不了流体云。
     * （宿主的 targetSdk 本来就是 36，它缺的是权限；我们反过来。）
     */
    compileSdk = 36
    buildToolsVersion = "34.0.0"

    defaultConfig {
        applicationId = "com.niunine.theme"
        minSdk = 29
        targetSdk = 36
        // 2.15.0：模块 App 从「一个 TextView」改成两大卡片（主题优化 / 流体云）。
        // 顺带把 versionName 补上 —— 之前一直停在 1.0.6 没动过，页脚显示的版本号
        // 和实际装的 APK 对不上，排查时很容易看错。
        // 2.18.0：底栏按酷安新版重做 —— 完整胶囊、按住冒出玻璃透镜（放大/折射/彩边）、
        // 过冲吸附 + 速度保留，去掉拖拽把手。
        // 2.18.3：底栏玻璃参数按电脑端实验台（/tmp/docklab）重新标定 ——
        // 模糊 13dp→5.5dp、染色从「24% 白」改成「7.5% 薄荷」、折射带宽独立成 uBezel。
        // 2.18.4：真机截图对账后的两处修正 —— 形状外补一圈 1px 暗描边（CSS 版有、AGSL 漏了），
        // 白层 0.28→0.14 + 染色 0.075→0.12（白底上原来算出来是 236,251,245，和白卡 255 几乎同色）。
        // 2.18.5：按新参考包「酷安液态玻璃底栏」整组重移植 —— 底栏固定 12dp 折射带宽 +
        // 66% 近白染色、无外侧暗描边；选中胶囊改灰色实心；透镜 2.5 次衰减 + 1.04 增益；
        // 浅色选中文字/图标改黑 #111111。
        // 2.18.6：真机三个问题修复 —— 透镜抓条带改用软件玻璃（不再触发 RuntimeShader
        // 软件画布异常变白球）、每帧清页签顶部描边（白色横线）、点击按落点直接选页签
        // （子胶囊不再卡住/跟不上点击）。
        // 2.18.7：拖动时位移变化也强制 invalidate 透镜，让采样矩阵随位置重建，
        // 透镜里实时渲染当前位置的底栏内容（不再像贴在球上）。
        // 2.18.8：方案 B（Kyant0/AndroidLiquidGlass · Backdrop 2.0.2）并入 —— 着色器搬
        // gradRadius 法线场 / circleMap 折射曲线 / 7 采样四角色散 / vibrancy 饱和度 1.5；
        // 按下交互改「按下变玻璃」：透镜不再放大、折射 14dp/带宽 10dp、高光环 + 内阴影 +
        // 3% 黑表面、松手滑到位再收回（临界阻尼索引弹簧 k=1000）。
        // 2.18.9：修充电流体云 —— 撤不掉（cancel 被进程内 posted 门禁拦掉，拔枪后卡片
        // 要等 20 分钟超时才消失）；每次投递都「先撤再发」导致胶囊反复闪（改成落盘
        // last_post_at，仅冷启动才撤）；宿主心跳看门狗 + 10 分钟数据新鲜度上限
        // （后台数据源静默时也能把通知超时续上，超过 10 分钟不再续期）；
        // 推送收口到 FcIntake 并加去重；流体云页面加电池优化白名单入口。
        // 2.19.0：充电流体云全面对齐「充电助手」（com.fluidcloud.niu）——
        // 删掉走不通的 bindService 通道，改回单一显式广播；宿主补上 60 秒保活唤醒
        // （keepAlive）+ 小牛切前台即唤醒，模块收到 wake 后续期落盘状态并请求刷新；
        // 闹钟间隔 15 分钟、落盘新鲜度 45 分钟、已排着不重排（同它的 watchdogMin /
        // staleMin / alarmScheduled 逻辑）；闹钟接收器补 intent-filter 与它同形。
        // 2.19.1：按新需求收窄场景 —— 不做整夜轮询，只要「打开小牛 → 回桌面」自动
        // 弹出胶囊：宿主 Activity 全部 paused/stopped 的瞬间把刚读到的真实状态带新
        // 时间戳重推一次（ColorOS 只为新的 notify 弹胶囊）；点击目标的 PendingIntent
        // 显式化并保留任务语义，点胶囊回到小牛原页面。
        // 2.20.0：流体云分两个子菜单通道 ——「我们写的」（fluidCloud）与「官方强化」
        // （officialBoost）。官方强化在宿主进程内反射直调 OPPO 车联 SDK 接收器
        // OplusCarReceiver.onReceive(INIT_OPLUS_SDK) 让官方车联充电流体云出现；
        // 充电开始边沿立即触发一次，充电期间每 15 分钟用宿主 UID 的
        // AlarmManager.setAndAllowWhileIdle 排闹钟保底（广播到无权限导出的
        // AppWidgetInfoSmall，模块挂 ActivityThread.handleReceiver 识别自定义
        // action），数据 45 分钟不更新即停，不拿旧状态无限唤醒。
        // 2.20.1：界面文案「我们写的」统一改名「模块流体云」。
        // 2.21.0：流体云拆成三级菜单 —— 二级页两张入口卡（模块流体云 / 官方流体云），
        // 各自进三级设置页；官方流体云页新增「手动唤醒官方卡片」按钮（显式广播到
        // 宿主 AppWidgetInfoSmall，由 handleReceiver 钩子识别 manual 直接调一次
        // INIT_OPLUS_SDK，不受 officialBoost 开关限制）。允许两种模式同时开启。
        // 2.21.1：Dock 做回方案 1（只搬算法参数）：保留方案 B 的着色器算法
        // （gradRR 法线场 / circleMap 折射 / 7 采样色散 / vibrancy 1.5），
        // 交互与观感回到 2.18.7 方案 A —— 按住放大 1.28 倍透镜 + 边缘亮线/暗边，
        // 松手立刻收回；位移/透镜弹簧恢复欠阻尼 (ζ=0.55,k=260)/(ζ=0.62,k=420)，
        // 松手保留 60% 手指速度（过冲吸附）。
        // 2.21.2：底栏玻璃更透明（染色 66%→30%、磨砂 3.5dp→1.6dp），
        // 并修滑动一卡一卡：背景采样只在内容变化时抓且 140ms 节流、采样倍率 0.55→0.38、
        // 模糊金字塔封顶 4 层、透镜条带按背景代数缓存（按下不再每次重建 17ms）、
        // BitmapShader 复用。
        // 2.21.3：修「切页后底栏还停在上一页」—— 切页签/全局布局/内容视图切换都会置脏重抓；
        // 滑动彻底顺滑：背景采样 0.12 倍 + 着色器内手动双线性（低分辨率不糊成马赛克）、
        // 抓帧零分配、每 14ms 最多抓一次（120Hz 下约 60fps 背景刷新，平均 0~1ms）；
        // 滚动静止 160ms 后预抓透镜条带，按下时缓存命中（拖动最大帧间隔 8.3ms）。
        // 2.21.4：清晰度回正 + 牛市 X5 WebView 页卡顿修复 ——
        // 采样分两档：滚动/交互中 0.20，停稳 140ms 后重抓 0.45 高清图（静止不再马赛克）；
        // WebView 页软件重画一次 20~30ms，滚动中改为按 scrollY 平移缓存位图（零重画），
        // 位图上方多抓 360dp 真实内容作行程；停稳后再补高清抓帧 + 透镜条带预抓。
        // 2.21.5：dock 与子胶囊曾改成苹果风格圆角矩形（圆角 22dp / 短边×0.285）。
        // 2.21.6：用户要「半圆矩形」—— 左右由两个半圆组成、中间平行，和苹果一样 →
        // DOCK_PILL_SHAPE / DROPLET_PILL_SHAPE 改回 true（圆角 = 高度或短边的一半），
        // 子胶囊 66×50dp 两头是完整半圆（半径 25dp），透镜（lensCorner）同步胶囊化。
        // 2.21.7：透镜（子胶囊放大态）改成和胶囊同一宽高比 —— 宽高统一 ×1.5 等比放大
        // （396×273），取代之前挂外层玻璃胶囊的 ×1.28（396×379 近方框，看起来像圆球）。
        // 2.22.4：修「同一进程重新进入 App（点图标/清理任务后再开）地图铺满整屏、
        // 左卡空白」—— reparentMapIntoCard 用了上个 Activity 残留的 RideCards/box，
        // 旧 box 的 post 不执行导致 mapMovePending 永久卡死。加 Activity 归属 /
        // 挂载校验 + pending 800ms 超时自愈，新建两栏卡时清零 pending。
        // 2.22.3：车库页恢复原版黑色卡片 —— 2.22.2 把 GarageBgView / TrapezoidView
        // 一起隐藏导致黑卡消失；现在这些视图原样保留、跳过模块刷白规则，只去掉白色遮盖。
        // 2.22.2：去除右上角模块角标（不再调用 Canary.attach）。
        // 2.22.1：看门狗误判修复 —— onActivityStopped 清除 boot_pending，避免
        // 频繁开关 App 被判成崩溃循环进安全模式导致主题整轮失效。
        // 2.22.0：修冷启动（尤其重装模块后第一次启动）主题没覆盖 —— 把注册
        // ActivityLifecycleCallbacks 提前到 Guard 安装之前（+50ms 轮询），并加
        // decorateRunningActivities 兜底扫已有 Activity。
        // 2.21.8：修「车况页一大张蓝色图片盖住大半内容」—— 宿主在切页回来/刷新时
        // 把 CarInfoAndStateLayout 的背景重新设回品牌蓝渐变（2668px），该层 z=6dp
        // 会盖住标题栏/大数字/车模/卡片。改为不再依赖 markOnce，每次 paint + 每帧
        // 绘制前纠偏（vCarInfo）强制清空该背景。
        // 2.23.0：充电上岛实时显示充电功率与预计剩余时间 —— 新增 hook 宿主
        // 「v5/service/battery/charging_info」（data.power 瓦 / remaining_time 小时），
        // 修正 index_info 的 leftTime 按小时浮点解析（"1.8" → 108 分钟），
        // 标题「正在充电 · 332W」，功率 5 分钟过期自动隐藏。
        // 2.24.0：新增第三种充电上岛模式「小米超级岛」（HyperOS 3+）：按小米官方
        // 超级岛模板给通知挂 miui.focus.param（大岛图文+进度文本、小岛环形进度、
        // ticker/AOD、拖拽分享、打开按钮）；非 HyperOS 自动退回模块流体云卡片。
        // 2.25.0：OPPO 流体云（官方充电胶囊）合入：宿主进程内直调 OPPO 车联 SDK
        // 初始化入口 + 充电期间保底闹钟，设置页可手动唤醒官方卡片。
        // 2.26.0：HyperOS 4 焦点通知在线鉴权放行（SystemUiHook，需在 LSPosed 作用域
        // 额外勾选系统界面）；「从2.24重新合入 OPPO 流体云」。
        // 2.26.1：展开态超级岛去掉重复的第二层；状态栏/通知/按钮图标换成小牛电动图标。
        // 2.26.2：主页「流体云」改名「充电上岛」、「官方流体云」改名「OPPO 流体云」，
        // 删除 2.26.0 里临时加的意图共享 OPPO 流体云（保留直调入口）。
        // 2.27.0：Dock 按参考模块 mmliquidglass 整套重构 —— 外层玻璃改 RenderNode +
        // RenderEffect 栈（模糊 4dp + 饱和 1.5 → 24dp 边缘折射带 AGSL 透镜 → wash/描边/
        // 按压 bloom）；子胶囊静止只留极淡染色并重画选中页签，按住才切透镜（页面背景
        // 采样 + 页签放大 1.1× 重画 + 7 采样色散 + 内阴影）；拖拽改五弹簧（1.0/1000、
        // 0.5/300、press 1.0/1000、scale 0.6|0.7/250；按住 78/56、整条 dock 生长
        // 1+8dp/胶囊宽、速度拉伸 ±20%、到位才回落）；删除 DockLensView / GlassShader。
        // 2.27.1：Dock 圆头与子胶囊同心 —— 页签列左右各内缩 12dp（= 半径差 37−25dp），
        // 子胶囊宽 74dp，停在最左/最右页签时与玻璃端头是等宽 12dp 月牙缝；同时修正
        // 玻璃胶囊 midline 2dp 偏移（bottomMargin 允许 −2dp），上下留白同为 12dp。
        versionCode = 49
        versionName = "2.27.1"
    }

    /*
     * 签名信息只从环境变量读取，仓库不放 keystore 与口令。
     *
     * 本地打签名包的姿势：
     *   export NIU_KEYSTORE=/abs/path/to/your.jks
     *   export NIU_STORE_PASS=...
     *   export NIU_KEY_ALIAS=...
     *   export NIU_KEY_PASS=...
     * 不设置时 release 产出未签名 APK（除签名外内容一致）。
     */
    val niuStore = System.getenv("NIU_KEYSTORE")
    signingConfigs {
        if (!niuStore.isNullOrBlank()) {
            create("niu") {
                storeFile = file(niuStore)
                storePassword = System.getenv("NIU_STORE_PASS") ?: ""
                keyAlias = System.getenv("NIU_KEY_ALIAS") ?: "release"
                keyPassword = System.getenv("NIU_KEY_PASS") ?: ""
            }
        }
    }

    buildTypes {
        release {
            // Xposed 模块绝不混淆：依赖类名/方法名/入口名稳定
            isMinifyEnabled = false
            isShrinkResources = false
            signingConfigs.findByName("niu")?.let { signingConfig = it }
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions { jvmTarget = "17" }

    packaging {
        resources.excludes += setOf("META-INF/*.kotlin_module")
    }
}

dependencies {
    // Modern Xposed API 102（优先）；运行时由 LSPosed 提供
    compileOnly(files("libs/libxposed-api-102.jar"))
    // 经典 XposedBridge API 82（仅回退入口用）
    compileOnly(files("libs/xposed-api-82.jar"))
}
