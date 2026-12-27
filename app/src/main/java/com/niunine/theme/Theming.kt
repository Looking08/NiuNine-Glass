package com.niunine.theme

import android.app.Activity
import android.app.Application
import android.content.ComponentCallbacks
import android.content.Context
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.view.ViewParent
import android.view.ViewTreeObserver
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import java.util.WeakHashMap

/**
 * 主题层：把九号的视觉语言刷到小牛上。
 *
 * 分工：
 *  - 资源层（[ResProxy]）只做「补刀」：拦 Java 侧显式 getColor/getDimension/getString。
 *    注意 XML 里 `@color` 的解析走 TypedArray，**资源代理拦不到**，所以真正的视觉
 *    改动必须落在 View 层，见 [walk]。
 *  - View 层（本类）：遍历布局，按 类名 / id 名 / 底色 改写背景、圆角、文字样式。
 *  - Dock 层（[DockGlassView]）：在底栏后面插一个自绘玻璃 View。
 *
 * 1.0.1 → 1.0.2 修掉的三个真 bug（都是「装了钩子但看起来没变化」的直接原因）：
 *  1. 遍历起点错了。`android.R.id.content` 下第一个子 View 是 `fragment_container`，
 *     底栏 `main_function` 是它的**兄弟**，所以 `walk(root)` 从来没扫到底栏，页签样式永远不生效。
 *     现在一律从 `decorView` 开始遍历。
 *  2. 玻璃插错容器会崩。父容器不是 FrameLayout 时，`bind()` 生成的 FrameLayout.LayoutParams
 *     会让 LinearLayout 在 layout 阶段抛 ClassCastException。现在先判断父容器类型。
 *  3. 灰度只认一个资源名。小牛的浅灰有 color_F2F4F7 / color_F5F6F8 / #EEEEEE 好几个来源，
 *     只改一个等于没改。现在按「中性灰的色值区间」扫，覆盖面大得多。
 */
object Theming {

    private val main = Handler(Looper.getMainLooper())
    private val decorated = WeakHashMap<Activity, Boolean>()

    fun install(api: HookApi, cl: ClassLoader) {
        if (Config.safeMode) {
            Kit.log("[theme] 安全模式：主题层整体跳过")
            return
        }
        if (!Config.enableTheme) {
            Kit.log("[theme] enableTheme=false，只保留对抗层")
            return
        }
        runCatching { ResProxy.install(api) }
            .onFailure { Kit.log("[theme] ResProxy 安装失败", it) }

        // 先装兜底，再装应用类 hook。顺序不重要（decorated 去重），
        // 但兜底必须在「应用类 hook 可能整个失效」的前提下也能成立 —— 见 installLifecycle。
        installLifecycle()
        installNightModeHook(api)
        // 调试用：把宿主每一次 startActivity 的 Intent 原文打到日志（`logintent=1`）。
        // 只在开关打开时安装 —— 正式版里这条 hook 不存在，不占任何风险预算。
        if (bootFlag("logintent")) installIntentSpy(api)

        val activityCls = Kit.cls(NineTokens.CLS_MAIN_ACTIVITY, cl)
            ?: Kit.cls(NineTokens.CLS_MAIN_ACTIVITY, Kit.currentApplication()?.classLoader)
        if (activityCls == null) {
            Kit.log("[theme] 找不到 ${NineTokens.CLS_MAIN_ACTIVITY}（壳可能还没解密），退化为 hook 所有 Activity")
            hookActivityClass(api, Activity::class.java, "theme.anyCreate")
            decorateRunningActivities()
            return
        }
        Kit.log(
            "[theme] 命中主 Activity: ${activityCls.name} " +
                "loader=${activityCls.classLoader?.javaClass?.simpleName}@${System.identityHashCode(activityCls.classLoader)}"
        )
        hookActivityClass(api, activityCls, "theme.mainCreate")
        // 2.22.0：如果到这里宿主 Activity 已经创建并走完 onResume，上面的
        // onCreate hook 和 lifecycle 注册都赶不上 —— 主动扫一次已有 Activity 补装饰。
        decorateRunningActivities()
    }

    /**
     * 2.22.0：冷启动兜底 —— **只**把 ActivityLifecycleCallbacks 注册提前到启动最早期。
     *
     * 为什么必须单独一步：
     *  - 重装模块 APK 后（或首次冷启动）后台 boot 线程在首次加载 dex / 装 Guard 上会花
     *    300~600ms；`Theming.install` 排在 `Guard.install`（首次约 250ms）之后才跑。
     *  - 宿主 MainActivityNew 往往在这之前就已完成 onCreate/onResume。
     *    `hookActivityClass` 装在已经执行过的方法上是永远静默的，
     *    `registerActivityLifecycleCallbacks` 也不会补发已经过去的生命周期回调 ——
     *    于是这一轮冷启动整页保持原版界面（实测重装后第一次启动必现），
     *    直到用户再强杀重开才正常。
     *  - 这里只做注册（纯框架公开 API、零 hook），放在 crashWatchdog 判完开关、
     *    Guard 安装之前，把时机提前到 Application.onCreate 阶段，
     *    后续 Activity 的 onActivityCreated/onResumed 就一定能收到。
     * 幂等：`installLifecycle` 内部有 `lifecycleInstalled` 保护，[install] 再调无害。
     */
    fun installLifecycleEarly() {
        if (Config.safeMode || !Config.enableTheme) return
        installLifecycle()
    }

    /**
     * 2.22.0：安装完成时若宿主 Activity 已经存在（启动竞态），直接补装饰。
     *
     * 反射 `ActivityThread.mActivities` 拿当前进程里活着的 Activity —— 仅用于「赶上尾班车」；
     * 某些 ROM 对 App 进程的 hidden API 限制会挡掉它，失败只记日志，不依赖它。
     * 主方案仍是 [installLifecycleEarly] 把回调注册提前。
     */
    private fun decorateRunningActivities() {
        runCatching {
            val at = Class.forName("android.app.ActivityThread")
            val thread = at.getDeclaredMethod("currentActivityThread").invoke(null) ?: return@runCatching
            val f = at.getDeclaredField("mActivities")
            f.isAccessible = true
            val map = f.get(thread) as? Map<*, *> ?: return@runCatching
            var n = 0
            for (rec in map.values) {
                if (rec == null) continue
                val af = rec.javaClass.getDeclaredField("activity")
                af.isAccessible = true
                val act = af.get(rec) as? Activity ?: continue
                alive.add(act)
                main.post { decorate(act) }
                main.postDelayed({ decorate(act) }, 300)
                main.postDelayed({ decorate(act) }, 1000)
                n++
            }
            Kit.log("[theme] 扫描现有 Activity：mActivities=${map.size} 已补装饰=$n")
        }.onFailure { Kit.log("[theme] 扫描现有 Activity 失败: ${it.javaClass.simpleName} ${it.message}") }
    }

    /**
     * 兜底：走 `Application.registerActivityLifecycleCallbacks`，**不 hook 任何方法**。
     *
     * ===== 为什么非要有这一条（2.5.1）=====
     *
     * 2.5.0 上机后日志停在这样一行，后面什么都没有：
     *
     * ```
     * [theme] theme.mainCreate 挂载 8 个 onCreate
     * [boot] 全部安装完毕
     * （之后 0 行 theme 日志，界面完全没变）
     * ```
     *
     * `hook()` 全部返回 true、`onCreate` 也一定执行了，但回调一次都没进来。
     * 这是加固包的经典陷阱：**`Class.forName(name, false, cl)` 拿到的类，
     * 未必是运行时真正实例化的那一个**。易盾把真实 dex 交给自己的 ClassLoader 解密加载，
     * 我们在壳的 loader 上找到并 hook 的那份 `MainActivityNew`，
     * 和屏幕上跑的那个 `MainActivityNew` 可以是两个 Class 对象 —— 同名、同包、不同 loader。
     * 于是 hook 装在一个「永远不会被调用」的方法上：安装成功、零报错、永久静默。
     *
     * `registerActivityLifecycleCallbacks` 绕开了整件事：它由框架在 `Activity` 生命周期的
     * **固定位置**回调，与 Activity 是哪个 loader 加载的、有没有被加固改写完全无关。
     * 代价极小（框架公开 API，零反射、零 hook），拿到的是 `Activity` 实例本身，
     * 比 hook 里从 `call.self` 猜出来的更可靠。
     *
     * 两条路并存：hook 先到就先装饰，兜底后到被 [decorated] 去重，不会重复刷。
     */
    private var lifecycleInstalled = false

    private fun installLifecycle() {
        if (lifecycleInstalled) return
        lifecycleInstalled = true
        runCatching {
            val app = Kit.currentApplication() as? Application ?: run {
                Kit.log("[theme] 兜底未注册：Application 还没就绪")
                return@runCatching
            }
            app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {
                    alive.add(activity)
                }

                override fun onActivityStarted(activity: Activity) {}
                override fun onActivityResumed(activity: Activity) {
                    alive.add(activity)
                    // resumed 时窗口已经 attach 且完成第一次测量，比 created 更稳。
                    // 仍然分三拍：ViewBinding 的子 View 可能晚于 resumed 才挂满。
                    main.post { decorate(activity) }
                    main.postDelayed({ decorate(activity) }, 300)
                    main.postDelayed({ decorate(activity) }, 1000)
                }

                override fun onActivityPaused(activity: Activity) {}
                override fun onActivityStopped(activity: Activity) {
                    // 2.22.1：**主页面**真实展示后被收起（切后台 / 切页）→ 告诉看门狗
                    // 这次启动是健康的，清掉 boot_pending。否则用户 25 秒内开关两次 App
                    // 会被误判成「启动崩溃循环」自动进安全模式，整轮主题都不生效 ——
                    // 表现和「冷启动主题没覆盖上」一模一样（实测 4 次重装里 2 次踩中）。
                    //
                    // 只认主 Activity：欢迎页 onStop（闪屏跳主页）不算 —— 否则主页
                    // 刚创建就崩的循环也会被提前清零，看门狗的保护就丢了。
                    if (activity.javaClass.name == NineTokens.CLS_MAIN_ACTIVITY) {
                        Bootstrap.markBootShown()
                    }
                }
                override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
                override fun onActivityDestroyed(activity: Activity) {
                    alive.remove(activity)
                    decorated.remove(activity)
                }
            })
            installConfigWatch(app)
            Kit.log("[theme] 已注册 ActivityLifecycleCallbacks 兜底（不依赖应用类 hook）")
        }.onFailure { Kit.log("[theme] 注册兜底失败", it) }
    }

    /** 还活着的 Activity —— 切明暗时要把它们全部重新装饰一遍。 */
    private val alive = java.util.Collections.newSetFromMap(
        java.util.WeakHashMap<Activity, Boolean>()
    )

    private var configWatched = false

    /** 上一次已知的明暗状态，用来判断「真的切了」而不是同一次配置变化被重复回调。 */
    private var lastNight: Boolean? = null

    /**
     * 监听系统明暗切换。
     *
     * ===== 2.7.0：为什么必须监听（不是「锦上添花」）=====
     *
     * 切暗色之后日志**一行都不再增加**，界面却全乱了。原因很简单：
     * 小牛这个 Activity 没有声明 `configChanges="uiMode"`，但 ColorOS 上系统仍不会
     * 立刻重建它，而是走 `onConfigurationChanged` 让 App 自己响应。
     * 而我们的装饰只在 `onCreate` / `onResume` 两个时机跑 —— 于是：
     *
     *  - 宿主按 DayNight 把页签文字刷成白色、选中底换成深色药丸；
     *  - 我们的玻璃还是上一轮留下的 91% 白面 + `#111` 深色文字。
     *
     * 白字压在白玻璃上 → 四个页签里的三个**整体消失**。用户说的「全部显示异常」。
     *
     * `registerComponentCallbacks` 是 Application 级的框架回调，同样不 hook 任何方法，
     * 与加固无关。回调里做两件事：清掉一次性标记，然后把每个活着的 Activity 重新走一遍
     * 装饰主流程（标记不清的话 `markOnce` 会认为「这些 View 已经处理过」而全部跳过）。
     */
    private fun installConfigWatch(app: Application) {
        if (configWatched) return
        configWatched = true
        runCatching {
            lastNight = Skin.isNight(app)
            app.registerComponentCallbacks(object : ComponentCallbacks {
                override fun onConfigurationChanged(newConfig: Configuration) {
                    val night = (newConfig.uiMode and Configuration.UI_MODE_NIGHT_MASK) ==
                        Configuration.UI_MODE_NIGHT_YES
                    if (lastNight == night) {
                        // 字体/语言/密度变化也会走到这里，明暗没变就不必重刷
                        runCatching { refreshDockSkin() }
                        return
                    }
                    lastNight = night
                    Kit.log("[theme] 明暗切换 → night=$night，开始重新装饰")
                    main.post { redecorateAll("明暗切换") }
                }

                override fun onLowMemory() {}
            })
            Kit.log("[theme] 已监听明暗切换")
        }.onFailure { Kit.log("[theme] 注册明暗监听失败", it) }
    }

    /**
     * 让 App 老老实实跟随系统明暗。
     *
     * ===== 2.7.3 的实测结论 =====
     *
     * 系统切暗 → 我们收到回调 → `setDefaultNightMode(FOLLOW_SYSTEM)` → `recreate()`。
     * 三步全做了，日志也证明 recreate 真的执行了（重建后 180ms 内角标重新挂上），
     * **但重建出来的 Activity 的 `uiMode` 仍然是 0x10（亮色）**。
     *
     * 这说明 App 在 `onCreate` 里把 night mode 又**钉**回去了 ——
     * 光靠外部调用改不动它，必须让那一次调用本身失效。
     *
     * 做法：hook `AppCompatDelegate.setDefaultNightMode(int)`，**直接短路**，
     * 让 App 里那一句永远不执行。AppCompat 的默认档就是 MODE_NIGHT_UNSPECIFIED
     * （等价于跟随系统），所以不执行反而是我们想要的语义。
     *
     * 只短路、不改参数：`Call.args` 是只读快照（见 [Call] 的注释），
     * 改参数得绕到 Chain 层，而这里根本不需要 —— 这个方法的唯一作用
     * 就是「改全局明暗」，丢掉它即可。
     *
     * 说明：这是一次 androidx 层的 hook，不在易盾的方法序言校验名单里
     * （它校验的是自己壳里的类和框架热点方法）。找不到类就让整条静默跳过。
     */
    private var nightModeHooked = false

    private fun installNightModeHook(api: HookApi) {
        if (nightModeHooked) return
        nightModeHooked = true
        runCatching {
            // 必须用宿主的 loader：模块自己的 loader 看不到宿主 dex 里的 androidx。
            val cls = Kit.cls("androidx.appcompat.app.AppCompatDelegate")
            if (cls == null) {
                Kit.log("[theme] 未找到 AppCompatDelegate，跳过 night mode hook")
                return@runCatching
            }
            val m = Kit.method(cls, "setDefaultNightMode", Int::class.javaPrimitiveType!!)
            if (m == null) {
                Kit.log("[theme] AppCompatDelegate 没有 setDefaultNightMode(int)")
                return@runCatching
            }
            val ok = api.hook(m, "theme.nightMode", 60, onEnter = { call ->
                Kit.log("[theme] 拦截 setDefaultNightMode(${call.arg(0)}) → 保持跟随系统")
                // void 方法，返回非 null 即短路；值会被丢弃。
                Unit
            })
            Kit.log("[theme] night mode hook=${if (ok) "已安装" else "安装失败"}")
        }.onFailure { Kit.log("[theme] night mode hook 异常", it) }
    }


    /**
     * 把当前所有活着的 Activity 重新装饰一遍。
     *
     * `decorated` 与 `marked` 必须一起清：
     *  - `decorated[act]=true` 会让 [decorate] 直接短路，只补 Dock，不重刷页面；
     *  - `marked[v]=kind` 会让 `markOnce` 返回 false，卡片/标题栏/页签的颜色一律不更新。
     * 少清任何一个，结果都是「玻璃变了、页面没变」这种更难查的半吊子状态。
     */
    private fun redecorateAll(reason: String) {
        val list = alive.toList()
        if (list.isEmpty()) return
        marked.clear()
        dockFallbackDone = false
        // UI 重构层的指纹同样要清：不清的话，切明暗后每个 View 都会
        // 拿「已经按旧主题刷过」的签名去比对，规则整批跳过，暗色下留下一片亮色按钮。
        UiKit.resetCache()
        for (act in list) {
            // ===== 2.7.5：为什么不再强制 recreate =====
            //
            // 试过三步：AppCompat 设回 FOLLOW_SYSTEM → `act.recreate()` → 再读。
            // 实测日志（同一台 ColorOS）：
            //
            // ```
            // [theme] 明暗切换 → night=true
            // [theme] 已让 AppCompat 跟随系统明暗
            // [theme] MainActivityNew 未跟随（act=false 系统=true
            //         actUi=0x10 appUi=0x10）→ recreate
            // [theme] onCreate hook 命中 MainActivityNew      ← 重建确实发生了
            // [theme] 页面底色=#FFFFFFFF（night=false）        ← 重建后依然是亮色
            // ```
            //
            // **`appUi` 也是 0x10** —— 进程级的 Configuration 压根没更新。
            // 这说明 ColorOS 的深色切换对已在运行的进程不下发（系统自己会提示
            // 「部分应用需重启后生效」）。既然如此，重建只是拿同一份配置再 inflate
            // 一次，白闪一下，什么都不会变。
            //
            // 所以这里只做一件事：把我们的层按当前的（旧）配置重刷一遍，
            // 保证「玻璃/页签/页面」三者永远取自同一个来源，不会出现
            // 「页面亮着、底栏已经变深色」这种真正意义上的**错乱**。
            // 真正生效的时机是下次冷启动 —— 那时 Activity 的 uiMode 就是对的。
            val actNight = Skin.isNight(act)
            if (lastNight != null && actNight != lastNight) {
                Kit.log(
                    "[theme] 进程配置未更新（act=$actNight 系统=$lastNight），" +
                        "本 ROM 需冷启动生效；本轮保持与当前配置一致"
                )
            }
            decorated.remove(act)
            runCatching { decorate(act) }
            main.postDelayed({ runCatching { decorate(act) } }, 260)
        }
        refreshDockSkin()
        Kit.log("[theme] 重新装饰完毕（$reason）活着的 Activity=${list.size}")
    }

    /** 玻璃/子胶囊的贴图要作废重建，否则会留着上一套配色的缓存。 */
    private fun refreshDockSkin() {
        runCatching { glassView?.refreshSkin() }
        runCatching { dropletView?.refreshSkin() }
        runCatching { lensView?.refreshSkin() }
        runCatching { overlayView?.invalidate() }
    }

    /**
     * 拖拽为什么不 hook `Activity.dispatchTouchEvent`。
     *
     * 1.0.4 就是挂在这个点上的，随后出现「被检测到闪退」。
     * 它是框架里最典型的、被加固产品拿来做方法序言 / ArtMethod 入口校验的方法之一：
     * 位置固定、调用频繁、hook 后字节码入口必然改变。为了一个拖拽手势去动它，性价比是负的。
     *
     * 现在的做法：整个交互只依赖模块自己的两个 View ——
     *  - [DockDropletView] 是子胶囊本体（画在玻璃之上、页签之下），**不接任何触摸**；
     *  - [DockTouchOverlay] 盖在页签正上方收手势，横向划动 > slop 就交给
     *    [DropletDragController]，否则把这一下转发给底栏，页签原生点击一个都不少。
     *
     * 所以挂在框架上的钩子回到「守卫层那几个 + Resources 代理」，暴露面没有增加。
     */
    private fun installDragHook(api: HookApi) {
        if (!Config.dockDraggable) {
            Kit.log("[theme] dockDraggable=false：子胶囊只做选中指示，不接手势")
            return
        }
        Kit.log("[theme] 子胶囊拖拽使用自绘 View 接手势，不额外挂框架钩子")
    }

    /** 每个 Activity 只 dump 一次底栏子树。 */
    private val dockDumped = WeakHashMap<Activity, Boolean>()

    /** 每个 Activity 只打一次「入口」日志，避免三拍轮询把日志刷满。 */
    private val entered = WeakHashMap<Activity, Boolean>()

    /** 用来验证「应用类 hook 到底有没有被调用」—— 和兜底分开计数。 */
    private val hookFired = WeakHashMap<Activity, Boolean>()

    private fun hookActivityClass(api: HookApi, owner: Class<*>, idPrefix: String) {
        var n = 0
        Kit.allOverloads(owner, "onCreate").forEachIndexed { i, m ->
            val ok = api.hook(m, "$idPrefix#$i", 50, onExit = { call, r ->
                val act = call.self as? Activity
                if (act != null) {
                    // 这一行是「hook 是否真的被调用」的唯一证据。
                    // 2.5.0 的日志里只有「挂载 8 个 onCreate」，然后什么都没有 ——
                    // 分不清是「hook 没装上」还是「装上了但没人调」。
                    // 现在两件事分开记，下次一眼就能定位。
                    if (hookFired.put(act, true) == null) {
                        Kit.log(
                            "[theme] onCreate hook 命中 ${act.javaClass.simpleName} " +
                                "loader=${act.javaClass.classLoader?.javaClass?.simpleName}" +
                                "@${System.identityHashCode(act.javaClass.classLoader)}"
                        )
                    }
                    // 状态栏：小牛主题把它设成了品牌淡蓝（实测渲染出来是 #D9E7FA）。
                    //
                    // 这一层**不在 View 树里** —— 它是窗口的 `statusBarColor`，
                    // 所以前面把标题栏、氛围层、页面根全改了一遍都不动它。
                    // 用红色标题栏做过对照：红色盖得住（高饱和色不被窗口色影响观感），
                    // 浅色盖不住，说明它一直压在内容之上。
                    //
                    // 设成透明后，状态栏区域露出的就是窗口内容（页面底色），
                    // 标题栏的渐隐底才有意义。API 35 起这个字段被标记废弃
                    // （强制 edge-to-edge），但 ColorOS 仍然读它，设了有效。
                    runCatching {
                        @Suppress("DEPRECATION")
                        act.window?.statusBarColor = android.graphics.Color.TRANSPARENT
                        // 试过 `setDecorFitsSystemWindows(true)` 让内容退出状态栏，
                        // 结果是整页被顶下去 54dp、功能卡被挤到屏幕外 —— 布局代价太大，
                        // 撤回。状态栏那一条系统渲染的淡蓝就留着，它和页面底色只差一档。
                    }
                    // onCreate 返回时窗口内容已就绪，但 ViewBinding 的子 View 可能还没挂满，
                    // 所以分三拍：立刻、260ms、900ms。宁可多刷几次（有 decorated 去重），
                    // 也不能因为一次抢跑就整个页面没变化。
                    main.post { decorate(act) }
                    main.postDelayed({ decorate(act) }, 260)
                    main.postDelayed({ decorate(act) }, 900)
                }
                r
            })
            if (ok) n++
        }
        Kit.log("[theme] $idPrefix 挂载 $n 个 onCreate")
    }

    // ------------------------------------------------------------- 装饰主流程

    private fun decorate(act: Activity) {
        runCatching {
            val decor = act.window?.decorView as? ViewGroup ?: run {
                if (entered.put(act, true) == null) {
                    Kit.log("[theme] decorate 拿不到 decorView（${act.javaClass.simpleName}）")
                }
                return
            }
            if (entered.put(act, true) == null) {
                Kit.log(
                    "[theme] decorate 进入 ${act.javaClass.simpleName} " +
                        "decor=${decor.width}x${decor.height} children=${decor.childCount}"
                )
            }
            if (decor.width == 0) {
                // 还没测量完，下一帧再来
                main.postDelayed({ decorate(act) }, 200)
                return
            }
            if (decorated[act] == true) {
                // 已装饰过，但底栏可能是后来才挂上的（Fragment 切换），只补 Dock。
                //
                // 2.13.0 补一刀：这里也要整体再 walk 一次。
                // 冷启动的头几秒，宿主会先铺一版「简化首页」（功能入口在上、地图展开），
                // 数据回来后再把真正的车况页换进去 —— 换页只触发一次 layout，
                // 如果那次正好被 400ms 防抖吃掉，车况页就停在宿主的原始版式上，
                // 看起来像「模块没生效」。实测「装完第一次启动」最容易撞上。
                // walk 本身是幂等的（每条规则都有 markOnce），多刷一遍没有副作用。
                runCatching { walk(decor) }
                runCatching { attachDock(act) }
                return
            }
            Kit.log("[theme] 装饰 ${act.javaClass.simpleName} decor=${decor.width}x${decor.height} children=${decor.childCount}")

            // 首次装饰时把真实 View 树打进日志 —— 这是「类名被改」时唯一的自救手段，
            // 拿到日志就能按实际结构改匹配规则，不用瞎猜。
            // 深度放到 18：1.0.2 用 9，正好在滚动容器的第一层就截断，卡片区整段看不到，
            // 结果「卡片规则有没有命中」这件事完全无从判断。
            if (Config.diag) runCatching { Kit.log("[theme] ViewTree:\n" + dumpTree(decor)) }

            paintPageBackground(act, decor)
            statCard = 0
            statRadius = 0
            statGrey = 0
            statTitle = 0
            walk(decor)              // 先从 decorView 整体刷一遍（含底栏）
            Kit.log(
                "[theme] 命中统计 卡片=$statCard 抬圆角=$statRadius 灰底刷白=$statGrey 标题栏=$statTitle " +
                    "控件总数=${countViews(decor)}"
            )
            attachDock(act)          // 再插玻璃
            watchLayout(act, decor)
            // 2.22.2：右上角「NiuNine x.x.x ✓ 胶囊…」金丝雀角标已被用户点名去除 ——
            // 不再由装饰流程挂出（Canary.kt 保留作诊断代码，但默认不显示）。
            // Canary.attach(act)
            // 装饰后 1.2s 再 dump 一次底栏子树 —— 那时布局、文字、图标都到位了，
            // 打出来的才是「用户真正看到的那一帧」。
            if (Config.diag && dockDumped.put(act, true) == null) {
                main.postDelayed({
                    runCatching {
                        val b = findBottomBar(act)
                        if (b != null) Kit.log("[theme] 底栏子树:\n" + dumpDock(b))
                    }
                }, 1200)
            }
            // 自截图：等入场弹簧、角标淡出、首屏图片都结束，再拍底栏那一块。
            // 只对「有底栏的界面」有意义，子页面没有底栏就不拍。
            runCatching {
                val bar = findBottomBar(act)
                if (bar != null) Shot.arm(act, bar)
            }
            decorated[act] = true
            Kit.log("[theme] 装饰完成，玻璃=${glassView != null}")
        }.onFailure { Kit.log("[theme] decorate 异常", it) }
    }

    /** 上一次打印的 uiMode 组合，避免三拍装饰把日志刷满。 */
    private var lastUiLog: String? = null

    /**
     * 当前选中的页签索引（由我们维护）。
     *
     * `killTabSelected` 开着的时候宿主的 `isSelected` 已经被抹平，
     * 这个值就是「哪个页签是选中的」唯一来源。初值 0 —— 小牛的主界面默认就是第一个。
     */
    private var selectedTab = 0

    /**
     * 九号是纯白页面；小牛车况页根背景是 color_F2F4F7（浅灰）。
     *
     * 2.7.0 起跟随明暗：暗色下刷 #0E1013。
     * 之前这里无条件 `setBackgroundDrawableResource(white)` + 两根 View 刷白，
     * 切暗色后宿主把文字换成浅色 —— 浅字压白底，整页读不出来。
     * 这是「一开暗色就全乱」里占比最大的一块，而且它就在玻璃正后方：
     * 不先修它，玻璃采样到的仍然是白，暗色玻璃会被这层白顶回去。
     */
    private fun paintPageBackground(act: Activity, root: ViewGroup) {
        runCatching {
            val night = Skin.isNight(act)
            // 车况页（有 stateRootView）走「浅灰底 + 白卡」；其余页面暂时保持纯白。
            // 先只在车况页开，是因为换底色会牵动所有「透明容器直接露底」的地方 ——
            // 一旦某个容器其实是透明的，白底时看不出来，换成灰底就是一块灰。
            val vehicle = Config.vehicleUi && !Flags.on("novehicle") &&
                findByIdName(root, NineTokens.ID_STATE_ROOT) != null
            val bg = if (vehicle) Skin.surface(night) else Skin.page(night)
            act.window?.setBackgroundDrawable(ColorDrawable(bg))
            root.setBackgroundColor(bg)
            findByIdName(root, NineTokens.ID_STATE_ROOT)?.setBackgroundColor(bg)
            // 明暗判断的唯一客观依据：Activity 自己的 resources 里 uiMode 到底是哪一档。
            // 「系统切了暗色，Activity 却是亮色」是这轮所有异常的总根源，
            // 而它只能从这两个数看出来（Application 的 uiMode 与 Activity 的可能不同 ——
            // AppCompat 会给 Activity 单独套一层 override）。
            val am = act.resources.configuration.uiMode and Configuration.UI_MODE_NIGHT_MASK
            val pm = Kit.currentApplication()?.resources?.configuration?.uiMode
                ?.and(Configuration.UI_MODE_NIGHT_MASK)
            val sig = "$am/$pm"
            if (lastUiLog != sig) {
                lastUiLog = sig
                Kit.log(
                    "[theme] 页面底色=${String.format("#%08X", bg)} " +
                        "act uiMode=0x${Integer.toHexString(am)} " +
                        "app uiMode=0x${Integer.toHexString(pm ?: -1)} night=$night"
                )
            }
        }.onFailure { Kit.log("[theme] paintPageBackground 失败", it) }
    }

    // ------------------------------------------------------------------- Dock

    private var glassView: DockGlassView? = null

    /** 非 FrameLayout 降级只做一次，避免每次布局都新建 drawable。 */
    private var dockFallbackDone = false

    private fun findBottomBar(act: Activity): View? {
        val decor = act.window?.decorView as? ViewGroup ?: return null
        // 1) 按 id 名（arsc 里名字保留；但易盾可能代理了 Resources，getIdentifier 未必稳）
        findByIdName(decor, NineTokens.ID_BOTTOM_BAR)?.let { return it }
        // 2) 按精确类名
        findByClass(decor, NineTokens.CLS_BOTTOM_BAR)?.let { return it }
        // 3) 按类名特征（加固壳若重命名了包路径，前两条都会失效）
        return findByClassContains(decor, "Bottom", "Bar")
    }

    /** 上一次测背景明暗的时刻，做节流用。 */
    private var lastToneAt = 0L

    /**
     * 测一次底栏背后的平均亮度，决定 dock 用亮调还是暗调。
     *
     * 为什么要把背后的 View 画到一张 24×8 的小位图里，而不是直接看某个颜色：
     * 车况页背后是**地图图片**（有明有暗），社区页背后是纯白列表 ——
     * 没有任何一个 `backgroundColor` 能代表它们。只有真的画一遍再看像素才准。
     *
     * `View.draw(Canvas)` 画到离屏画布上是安全的：我们不用 `drawRenderNode`
     * （那条路在软件画布上会抛，见 [Shot] 的注释）。万一某个页面画不出来，
     * catch 掉即可 —— 保持上一次的判定，总比闪成纯黑好。
     */
    private fun updateDockTone(parent: ViewGroup, bar: View) {
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastToneAt < 600) return
        lastToneAt = now
        runCatching {
            if (bar.width <= 0 || bar.height <= 0) return
            val content = findContentBehind(parent, bar) ?: return
            if (content.width <= 0 || content.height <= 0) return

            // ===== 2.8.2：为什么是「整屏中位数」=====
            //
            // 判据换过三次，每次都是被同一个页面的不同表现打回来的：
            //
            //  1. `uiMode`：测出来是暗色，但社区页内容全白、宿主图标也是深色
            //     → 暗玻璃 + 深图标，四个页签糊成一片；
            //  2. 底栏背后 24×8 平均亮度：社区页命中（255 → 亮），但车况页从社区返回后
            //     测得 228 —— 那一刻底栏后面正好压着一张白卡，而页面整体是暗的；
            //  3. 宿主字色 / 主题 `textColorPrimary`：社区页主题是暗的、内容是白的，
            //     探针说「暗」→ 又错。
            //
            // 三次都指向同一件事：**这一条带的信息量不够**。所以改成「看整屏」：
            // 把内容区缩成 32×32，取亮度**中位数**。中位数天生抗局部干扰 ——
            // 一张白卡（车况页 228）在一片暗色里不会翻盘，而整页纯白（社区页）
            // 一定翻得过来。实测两页分别是 ~40 和 ~250，中间留了很宽的迟滞带。
            val w = 32
            val h = 32
            val bmp = android.graphics.Bitmap.createBitmap(w, h, android.graphics.Bitmap.Config.ARGB_8888)
            val c = android.graphics.Canvas(bmp)
            c.scale(w / content.width.toFloat(), h / content.height.toFloat())
            // 内容容器自己通常是透明的，不补底会采样到透明黑
            c.drawColor(Skin.page(Skin.isNight(content.context)))
            content.draw(c)

            val lums = IntArray(w * h)
            for (y in 0 until h) for (x in 0 until w) {
                val px = bmp.getPixel(x, y)
                lums[y * w + x] =
                    (((px shr 16) and 0xFF) * 299 + ((px shr 8) and 0xFF) * 587 + (px and 0xFF) * 114) / 1000
            }
            bmp.recycle()
            lums.sort()
            val median = lums[lums.size / 2].toFloat()

            if (Skin.decideDockDark(median)) {
                Kit.log("[theme] dock 色调切换 → ${if (Skin.dockDark) "暗" else "亮"}（整屏中位亮度=$median）")
                refreshDockSkin()
                val tabs = (bar as? ViewGroup)?.let { TabRow.tabs(it) } ?: return
                for ((i, t) in tabs.withIndex()) applyDockLabel(t, i == selectedTab)
            } else if (!toneLogged) {
                toneLogged = true
                Kit.log("[theme] dock 色调=${if (Skin.dockDark) "暗" else "亮"}（整屏中位亮度=$median）")
            }
        }.onFailure { if (!toneLogged) { toneLogged = true; Kit.log("[theme] 色调判定异常", it) } }
    }

    private var toneLogged = false

    /**
     * 宿主原本给页签用的文字色（第一次覆盖前抓下来）。
     *
     * 为什么必须缓存：`TextView.setTextColor(int)` 内部会**替换** `mTextColor`
     * 成一个新的 ColorStateList，所以覆盖之后再读 `textColors.defaultColor`
     * 拿到的就是我们自己刚写进去的颜色 —— 探针会自我指涉，永远测出「亮调」。
     */
    private val hostTextColor = WeakHashMap<TextView, Int>()

    private fun hostLabelColor(tv: TextView): Int {
        hostTextColor[tv]?.let { return it }
        val c = runCatching { tv.textColors.defaultColor }.getOrDefault(-1)
        if (c != -1) hostTextColor[tv] = c
        return c
    }

    private val dumpedActs: MutableSet<Activity> =
        java.util.Collections.newSetFromMap(WeakHashMap<Activity, Boolean>())

    /**
     * 一次性把底栏竖向范围内的 View 树打出来（2.8.4 诊断用）。
     *
     * 目的只有一个：那条 2dp 线到底是谁画的。之前的判定链是「排除法」——
     * 关掉玻璃、关掉容器 onDraw、滚动内容都排不掉它，只能确定它钉在底栏上。
     * 排除法到此为止了，剩下唯一有效的办法是把这一层的每个 View 的
     * 实测高度 / 背景 / 前景全列出来，让「高度正好 2dp 且带背景色」的那个
     * 自己浮现出来。日志落到 /sdcard/Android/data/com.niu.cloud/files/NiuNine/niunine.log。
     */
    private fun dumpDockArea(act: Activity, bar: View) {
        val deco = act.window?.decorView ?: return
        val o = IntArray(2)
        deco.getLocationOnScreen(o)
        val decoTop = o[1]
        bar.getLocationOnScreen(o)
        val barTop = o[1] - decoTop
        val barBot = barTop + bar.height
        if (bar.height <= 0) return

        val sb = StringBuilder()
        sb.append("[TREE] ==== ${act.javaClass.simpleName} bar=${bar.javaClass.name} ")
            .append("${bar.width}x${bar.height} y=$barTop..$barBot ====\n")
        sb.append("[TREE] bar.bg=${desc(bar.background)} fg=${desc(fgOf(bar))}\n")
        var p: View? = bar.parent as? View
        var d = 1
        while (p != null && d < 8) {
            sb.append("[TREE] ${"  ".repeat(d)}↑ ${p.javaClass.simpleName} ")
                .append("${p.width}x${p.height} bg=${desc(p.background)} fg=${desc(fgOf(p))}\n")
            p = p.parent as? View; d++
        }
        // 我们自己的三层：玻璃 / 子胶囊 / 触摸层。它们的 top 决定 2840 那条带子归谁。
        for ((tagName, vv) in listOf(
            "glass" to glassView,
            "droplet" to dropletView,
            "overlay" to overlayView
        )) {
            if (vv == null) { sb.append("[TREE] · $tagName=null\n"); continue }
            vv.getLocationOnScreen(o)
            val t = o[1] - decoTop
            sb.append("[TREE] · $tagName ${vv.javaClass.simpleName} ")
                .append("${vv.width}x${vv.height} y=$t..${t + vv.height} ")
                .append("bg=${desc(vv.background)}\n")
        }
        walkDockTree(deco, decoTop, barTop - 140, barBot + 20, 0, sb)
        Kit.log(sb.toString().trimEnd())
    }

    private fun fgOf(v: View): android.graphics.drawable.Drawable? =
        runCatching { v.foreground }.getOrNull()

    private fun desc(d: android.graphics.drawable.Drawable?): String = when {
        d == null -> "null"
        d is ColorDrawable -> "#%08X".format(d.color)
        else -> d.javaClass.simpleName
    }

    private fun walkDockTree(v: View, decoTop: Int, y0: Int, y1: Int, depth: Int, sb: StringBuilder) {
        val o = IntArray(2)
        v.getLocationOnScreen(o)
        val top = o[1] - decoTop
        val bot = top + v.height
        if (v.height > 0 && (bot < y0 || top > y1)) {
            // 不在范围内，但仍要往下找：父容器可能在范围外而子 View 在范围内
            if (v is ViewGroup && (top > y1)) return
        }
        if (v.height > 0 && bot >= y0 && top <= y1) {
            val idName = runCatching { v.resources.getResourceEntryName(v.id) }.getOrNull() ?: "-"
            sb.append("[TREE] ${"  ".repeat(depth)}${v.javaClass.simpleName}@$idName ")
                .append("${v.width}x${v.height} y=$top..$bot ")
                .append("bg=${desc(v.background)} fg=${desc(fgOf(v))}")
            if (v.alpha != 1f) sb.append(" a=${v.alpha}")
            if (!v.isShown) sb.append(" HIDDEN")
            sb.append('\n')
        }
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                walkDockTree(v.getChildAt(i), decoTop, y0, y1, depth + 1, sb)
            }
        }
    }

    private fun attachDock(act: Activity) {
        // 底栏一定是 ViewGroup（四个页签是它的子 View），按 ViewGroup 拿，
        // 后面 TabRow / 几何计算都要用；用 View 的话每处都得强转一次。
        val bar = findBottomBar(act) as? ViewGroup ?: run {
            // 只有主界面有底栏，子页面没有是正常的 —— 每个 Activity 只提示一次，别刷屏
            if (noBarWarned.add(act)) Kit.log("[theme] ${act.javaClass.simpleName} 没有底栏（子页面属正常）")
            return
        }
        // 页签选中变化时立刻改文字颜色并记住索引（点击/拖拽都走这里，不等 400ms 轮询）
        DockController.onSelectionChanged = { idx ->
            val changed = selectedTab != idx
            selectedTab = idx
            // 条带缓存里画着页签的选中色，选中项真的变了才作废（attach 每 400ms 都会回调一次同名索引）
            if (changed) runCatching {
                lensView?.invalidateStrip()
                // 切页签 = 换了整页内容：玻璃背景也必须重抓，否则底栏会停留在上一页的画面
                glassView?.invalidateBackdrop()
            }
            runCatching {
                val b = DockController.currentBar() as? ViewGroup ?: return@runCatching
                for ((i, t) in TabRow.tabs(b).withIndex()) applyDockLabel(t, i == idx)
            }
        }

        // 关键：原底栏必须「一片像素都不剩」，否则用户看到的是一只白条 + 一只胶囊叠在一起。
        // 每轮布局都复核一次，因为宿主会在切页签时把自己的背景装回去。
        neutralizeBar(bar)

        // 运行时调试开关（见 [Flags]），必须在任何绘制决定之前刷一次
        Flags.refresh(act)
        // 诊断开关：底栏整层隐身（保留布局）。用「线跟着一起消失」来判定它是不是底栏画的。
        if (Flags.on("hidebar")) runCatching { bar.visibility = View.INVISIBLE }

        // 2.8.4 一次性诊断：把底栏竖向范围内所有 View 的尺寸/背景/前景打出来，
        // 用来定位那条 2dp 线到底由谁画。
        //
        // **必须 post 一帧**：第一次 attachDock 时玻璃/子胶囊/触摸层还没插进去，
        // 直接在这里 dump 出来的树里根本没有它们（2.8.3 那次就栽在这上面）。
        if (dumpedActs.add(act)) {
            bar.post { runCatching { dumpDockArea(act, bar) } }
        }

        val parent = bar.parent as? ViewGroup ?: return
        val g = glassView

        // 已经插过：只同步几何（宽度/抬高/子胶囊落点/缩放基准）
        if (g != null && g.parent === parent) {
            runCatching { updateDockTone(parent, bar) }
            runCatching {
                ensureDroplet(parent, bar)
                DockController.attach(act, bar, g)
                // ===== 2.8.0：这条路径也要把页签样式复核一遍 =====
                //
                // 之前这里只同步几何，理由是「装饰过就别重复刷」。但 `decorate` 在
                // 「本 Activity 已装饰」时会短路到 [attachDock] —— 于是**切页签/返回**
                // 之后，宿主新建或重绘的页签会带着它自己的文字颜色活下来：
                // 暗色玻璃上落了一组深灰字，实测就是「底栏文字好像没了」。
                //
                // 只刷 4 个 TextView 的成本可以忽略，换来的是「任何时刻底栏颜色
                // 都只来自一个地方」。
                val list = TabRow.tabs(bar)
                for ((i, t) in list.withIndex()) applyDockLabel(t, i == selectedTab)
            }
            // 已有玻璃路径也要确保每帧清页签描边的 pre-draw 监听挂在当前 root 上
            clearTabBorders(parent, bar)
            // 每轮布局复核一次：宿主可能重新 inflate 内容区，clipToPadding 会被重置回去
            allowContentUnderDock(bar)
            return
        }

        runCatching {
            val ctx = bar.context

            // 父容器必须是 FrameLayout，否则 gravity=BOTTOM 无处安放，
            // 而且 FrameLayout.LayoutParams 塞进 LinearLayout 会在 layout 时 ClassCastException。
            if (parent !is FrameLayout) {
                if (dockFallbackDone) return
                dockFallbackDone = true
                Kit.log("[theme] 底栏父容器是 ${parent.javaClass.simpleName}（非 FrameLayout），不做玻璃，改为底栏自绘半透明")
                bar.background = GradientDrawable().apply {
                    cornerRadius = dp(24f, ctx)
                    setColor(
                        if (Skin.isNight(ctx)) 0xE6181C23.toInt() else NineTokens.DOCK_TINT_LIGHT
                    )
                }
                return
            }

            // 玻璃插在底栏正下方（同一父容器里，索引小一位 → z 序在底栏之下、内容之上）
            val glass = DockGlassView(ctx)
            glass.bind(bar, contentProvider = { findContentBehind(parent, bar) })
            val idx = parent.indexOfChild(bar).coerceAtLeast(0)
            parent.addView(glass, idx)     // 先用 bind 时的初值，紧接着由控制器统一校准
            glassView = glass

            // 子胶囊插在「玻璃之后、底栏之前」，再由控制器校准尺寸与落点
            ensureDroplet(parent, bar)

            // 几何交给 DockController：同宽、同底边距、同位移基准
            DockController.attach(act, bar, glass)

            // 透镜插在「底栏之后、触摸层之前」—— 它要把页签图标放大后重画，
            // 所以必须盖在图标**上面**（子胶囊正好相反，见 ensureDroplet 的注释）
            ensureLens(parent, bar)
            // 玻璃背景停稳 160ms 后预抓透镜条带，避免按下那颗胶囊时临时重建条带掉帧
            lensView?.let { lv -> glass.onBackdropSettled = { runCatching { lv.prewarmStrip() } } }

            ensureOverlay(parent, ctx)

            // 页签背景每帧清一次（见 [clearTabBorders]）
            clearTabBorders(parent, bar)
            dropStaleGrip(parent)

            // 先按背后亮度定调，再让玻璃首次成像 —— 否则第一帧会用默认亮调闪一下
            runCatching { updateDockTone(parent, bar) }

            // 让页面内容能滚到玻璃下面 —— 这是「液态玻璃看得见」的前提
            allowContentUnderDock(bar)

            // 底栏重新测量后（宽度被改成固定 dp）再校准一次
            bar.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
                if (bottom - top != oldBottom - oldTop) runCatching {
                    neutralizeBar(bar)
                    glass.bind(bar)
                    DockController.attach(act, bar, glass)
                    // 高度变了 → 透镜的两个档位尺寸也要重算，否则会沿用旧高度长歪
                    lensView?.let { DockController.attachLens(bar, it) }
                }
            }
            Kit.log(
                "[theme] 悬浮玻璃已插入 parent=${parent.javaClass.simpleName} idx=$idx " +
                    "bar=${bar.width}x${bar.height} " +
                    "胶囊=${(Config.dockWidthDp * ctx.resources.displayMetrics.density).toInt()}x${bar.height} " +
                    "抬高=${Config.dockRaiseDp.toInt()}dp 子胶囊拖拽=${Config.dockDraggable}"
            )
        }.onFailure { Kit.log("[theme] attachDock 失败", it) }
    }

    // ------------------------------------------------------------- 子胶囊

    private var dropletView: DockDropletView? = null

    /**
     * 挂载子胶囊（选中页签背后那颗会滑动的玻璃小胶囊）。
     *
     * **插入位置是这里唯一的难点**，z 序必须是：
     *
     * ```
     * DockGlassView  <  DockDropletView  <  BottomBarLayout  <  DockTouchOverlay
     *     外层玻璃         子胶囊              页签图标文字         透明触摸层
     * ```
     *
     *  - 插在玻璃**之前** → 被玻璃那层白面盖掉，看不见（等于没做）；
     *  - 插在页签**之后** → 会把图标和文字盖住。
     *
     * 调用时机上，玻璃已经先一步插在 bar 的原索引处，所以此刻
     * `indexOfChild(bar)` 正好是「bar 之前、glass 之后」的那个位置。
     */
    private fun ensureDroplet(parent: ViewGroup, bar: View): DockDropletView? {
        if (!Config.dropletIndicator) return null
        val existing = dropletView
        if (existing != null && existing.parent === parent) {
            fixDropletOrder(parent, bar, existing)
            return existing
        }

        (existing?.parent as? ViewGroup)?.removeView(existing)
        return runCatching {
            val dv = DockDropletView(bar.context)
            val at = parent.indexOfChild(bar).coerceAtLeast(0)
            // **绝不能用默认 LayoutParams 插入。**
            // `addView(v, index)` 会让 FrameLayout 生成 MATCH_PARENT×MATCH_PARENT，
            // 也就是「铺满整个内容区」。只要后面任何一步校准失败（异常、测量未完成、
            // 页签数判断不出来），用户看到的就是**一整片白**，而不是一颗胶囊。
            // 这里先给一个 1×1 的占位，真正的尺寸由 DockController 在同一帧内改掉。
            parent.addView(
                dv, at,
                FrameLayout.LayoutParams(1, 1, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            )
            dropletView = dv
            DockController.attachDroplet(bar, dv)
            fixDropletOrder(parent, bar, dv)
            Kit.log(
                "[theme] 子胶囊已插入 index=$at barIndex=${parent.indexOfChild(bar)} " +
                    "childCount=${parent.childCount} 最终index=${parent.indexOfChild(dv)}"
            )
            dv
        }.onFailure {
            Kit.log("[theme] 子胶囊挂载失败", it)
            null
        }.getOrNull()
    }

    /**
     * 兜底：确保子胶囊在**页签之下**。
     *
     * 正常路径下 `addView(dv, indexOfChild(bar))` 必然满足，但这条约束一旦破掉，
     * 后果是「一整片白把四个页签的图标和文字糊住」—— 症状极难和别的问题区分。
     * 所以宁可在每次 ensure 时用两行代码核一遍。
     */
    private fun fixDropletOrder(parent: ViewGroup, bar: View, dv: View) {
        runCatching {
            val di = parent.indexOfChild(dv)
            val bi = parent.indexOfChild(bar)
            if (di >= 0 && bi >= 0 && di > bi) {
                parent.removeView(dv)
                parent.addView(dv, parent.indexOfChild(bar).coerceAtLeast(0))
                Kit.log("[theme] 子胶囊 z 序错误（$di > $bi），已重插到 ${parent.indexOfChild(dv)}")
            }
        }
    }

    private var noBarWarned: MutableSet<Activity> =
        java.util.Collections.newSetFromMap(WeakHashMap<Activity, Boolean>())

    // ------------------------------------------------------------- 透镜（2.18.0）

    private var lensView: DockLensView? = null

    /**
     * 挂载「按住冒出来的玻璃透镜」。
     *
     * 插入位置和子胶囊**正好相反**：`addView(lv, indexOfChild(bar) + 1)`，
     * 也就是盖在四个页签之上。原因只有一个 ——
     *
     * > 透镜里要看到**被放大的图标**。它必须自己把「玻璃 + 图标」重画一遍，
     * > 如果它待在图标下面，屏幕上会是「原图标 + 放大图标」两份。
     *
     * 它也不会抢手势：不是 clickable、没有 touch listener，
     * `FrameLayout` 命中它之后 `onTouchEvent` 返回 false，事件原样落到下面的底栏。
     */
    private fun ensureLens(parent: ViewGroup, bar: View) {
        if (!Config.dropletIndicator) return
        val existing = lensView
        if (existing != null && existing.parent === parent) {
            fixLensOrder(parent, bar, existing)
            DockController.attachLens(bar, existing)
            return
        }
        (existing?.parent as? ViewGroup)?.removeView(existing)
        runCatching {
            val lv = DockLensView(bar.context)
            val at = (parent.indexOfChild(bar) + 1).coerceIn(0, parent.childCount)
            // 先给 1×1 占位：默认 LayoutParams 会铺满整块内容区（见 ensureDroplet 的教训）
            parent.addView(
                lv, at,
                FrameLayout.LayoutParams(1, 1, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL)
            )
            lensView = lv
            DockController.attachLens(bar, lv)
            Kit.log("[theme] 透镜已插入 index=$at barIndex=${parent.indexOfChild(bar)} childCount=${parent.childCount}")
        }.onFailure { Kit.log("[theme] 透镜挂载失败", it) }
    }

    /** 透镜必须在页签**之上**、触摸层之下。触摸层是最后一个孩子，所以这里只需要 ≥ bar+1。 */
    private fun fixLensOrder(parent: ViewGroup, bar: View, lv: View) {
        runCatching {
            val li = parent.indexOfChild(lv)
            val bi = parent.indexOfChild(bar)
            if (li >= 0 && bi >= 0 && li <= bi) {
                parent.removeView(lv)
                parent.addView(lv, (parent.indexOfChild(bar) + 1).coerceIn(0, parent.childCount))
                Kit.log("[theme] 透镜 z 序错误（$li <= $bi），已重插到 ${parent.indexOfChild(lv)}")
            }
        }
    }

    /**
     * 透明触摸层：覆盖在胶囊正上方，负责「长按拖动 / 短按转发点击」。
     *
     * 必须是父容器的**最后一个**子 View（最上层），否则页签会先吃掉 DOWN，
     * 它连一个事件都收不到。
     */
    private fun ensureOverlay(parent: ViewGroup, ctx: android.content.Context) {
        if (!Config.dockDraggable) return
        runCatching {
            val o = overlayView ?: DockTouchOverlay(ctx).also { overlayView = it }
            val alreadyTopmost = o.parent === parent &&
                parent.getChildAt(parent.childCount - 1) === o
            if (!alreadyTopmost) {
                (o.parent as? ViewGroup)?.removeView(o)
                parent.addView(o)      // 加到最后 = 最上层，才抢得到 DOWN
            }
            // 盖条要按子胶囊分段取色（见 DockTouchOverlay 的注释）
            o.dropletRef = dropletView?.let { java.lang.ref.WeakReference(it) }
            DockController.bindOverlay(o)
        }.onFailure { Kit.log("[theme] 触摸层挂载失败", it) }
    }

    private var overlayView: DockTouchOverlay? = null

    /**
     * 清掉可能残留的拖拽把手。
     *
     * 2.1.0 起不再有「可见把手」。但用户是**覆盖安装**的，旧版本已经把
     * 把手 View 加进了 View 树 —— 只要那个 Activity 没被销毁，它就会一直在。
     * 所以这里主动把它摘掉，而不是「不再创建」就算完。
     */
    private fun dropStaleGrip(parent: ViewGroup) {
        runCatching {
            for (i in parent.childCount - 1 downTo 0) {
                val c = parent.getChildAt(i)
                if (c is DockGripView || (c.javaClass.name.endsWith("DockGripView"))) {
                    parent.removeViewAt(i)
                }
            }
        }
    }

    /**
     * 让滚动内容画进底部留白里。
     *
     * 小牛首页的滚动容器 `paddingBottom` 正好等于底栏高度 —— 这块留白原本是给
     * 不透明的底栏让位的。而 `clipToPadding` 默认为 true，意味着内容到留白边界
     * 就被裁掉，**永远不会出现在 Dock 背后**。
     *
     * 于是玻璃采样到的永远是一片纯白：纯白模糊之后还是纯白，
     * 折射/色散/高光全都建立在「有内容可折」之上，源头上就没有东西。
     * 这就是「液态玻璃效果没有」的真正原因 —— 不是渲染错了，是没有素材。
     *
     * `clipToPadding = false` 之后，滚动时内容会从玻璃底下穿过，
     * padding 本身不变，所以静止时最后一项仍然停在 Dock 上方，不会挡住页签。
     */
    private var underDockReported = false

    /**
     * 页签顶部的 1.5dp 描边必须**每帧**清掉（2.18.1）。
     *
     * 这是用户那句「还有一条横线挡住」的**真正来源** —— 不是投影、不是描边、
     * 也不是着色器算错。
     *
     * 证据链：
     *
     * ```
     *   视图树：BottomBarTextView(4 个) 都挂着 bg=StateListDrawable
     *   像素剖面：y=2840..2846 恒定为 (250,251,254)，其余是平滑渐变
     *   横向范围：x=80..1360，正好是底栏宽度；4 个页签各 320px 首尾相接
     *   → 每个页签背景顶部画 1.5dp(6px) 描边，四个拼起来 = 一条横贯底栏的直线
     * ```
     *
     * 关键是它的 **z 序**：页签是底栏的孩子，画在玻璃**之后**。玻璃里那套
     * 「形状 + 阴影 + 折射 + 高光」算得再无懈可击，也被这 6 行像素压在最上面。
     * 所以 2.18.0 推翻重写 `onDraw` 之后这条线依然在 —— 它跟玻璃根本没关系。
     *
     * 为什么在 [applyDockLabel] 里清不够：宿主切页签/重新 inflate 时会重新
     * `setBackground(...)`，而我们只在布局回调里跑一次，下一帧就被装回去。
     * 这里挂 `OnPreDrawListener`（绘制前最后一个能改 state 的时机），**每帧清**
     * 并且只有 `background != null` 才动，正常情况下每帧就是个空判断。
     */
    private var tabBorderRoot: java.lang.ref.WeakReference<View>? = null
    private var tabBorderBar: java.lang.ref.WeakReference<View>? = null
    private var tabBorderObserver: ViewTreeObserver? = null
    private var tabBorderListener: ViewTreeObserver.OnPreDrawListener? = null

    private fun clearTabBorders(root: View, bar: View) {
        // 2.18.5 修复：旧版是全局 boolean，换 Activity / ViewTree 后直接 return，
        // 新底栏永远不会再挂上 pre-draw 清理 → 页签顶部那条 1.5~2dp 描边回来。
        // 现在按 (root, bar) 去重，换根时摘掉旧监听再挂新的。
        if (tabBorderRoot?.get() === root && tabBorderBar?.get() === bar) return
        runCatching {
            tabBorderObserver?.let { o ->
                if (o.isAlive) tabBorderListener?.let { o.removeOnPreDrawListener(it) }
            }
        }
        val vto = root.viewTreeObserver
        val listener = ViewTreeObserver.OnPreDrawListener {
            val g = bar as? ViewGroup
            if (g != null) {
                // 每帧把页签自带背景/前景清成透明。
                // **不能置 null**：background 同时承载图标文字绘制（2.6.3 踩过），
                // 只把 alpha 归零 —— 宿主每轮布局会把 alpha 装回 1，所以必须每帧做。
                for (i in 0 until g.childCount) {
                    val c = g.getChildAt(i)
                    runCatching {
                        val fg = c.foreground
                        if (fg != null && fg.alpha != 0) fg.mutate().alpha = 0
                        val bg = c.background
                        if (bg != null && bg.alpha != 0) bg.mutate().alpha = 0
                    }
                }
            }
            true
        }
        runCatching { vto.addOnPreDrawListener(listener) }
        tabBorderRoot = java.lang.ref.WeakReference(root)
        tabBorderBar = java.lang.ref.WeakReference(bar)
        tabBorderObserver = vto
        tabBorderListener = listener
    }

    private fun allowContentUnderDock(bar: View) {
        if (!Config.contentUnderDock) return
        runCatching {
            val root = bar.parent as? ViewGroup ?: return
            var n = 0
            var groups = 0
            var scrollables = 0
            var padded = 0
            val seen = ArrayList<String>(6)
            fun scan(v: View) {
                if (v === bar || v is DockGlassView || v is DockDropletView) return
                if (v is ViewGroup) {
                    groups++
                    val name = v.javaClass.name
                    val scrollable = name.contains("RecyclerView") || name.contains("Scroller") ||
                        name.contains("ScrollView") || name.contains("NestedScroll") ||
                        name.contains("ViewPager") || v.canScrollVertically(1) || v.canScrollVertically(-1)
                    if (scrollable) {
                        scrollables++
                        if (v.paddingBottom > 0) padded++
                        if (seen.size < 6) seen.add(
                            "${name.substringAfterLast('.')}(pad=${v.paddingBottom},clip=${v.clipToPadding})"
                        )
                        if (v.paddingBottom > 0 && v.clipToPadding) {
                            v.clipToPadding = false
                            n++
                        }
                    }
                    for (i in 0 until v.childCount) scan(v.getChildAt(i))
                }
            }
            scan(root)
            if (n > 0) Kit.log("[theme] 已放开 $n 个滚动容器的 clipToPadding（内容可穿过玻璃）")
            // 一次性自证：把「为什么没放开」也写清楚。
            // 之前只有 n>0 才打日志，于是「日志里没有这一行」既可能是「没有滚动容器」，
            // 也可能是「有滚动容器但没有底部留白」，两种情况要改的地方完全不同，
            // 只凭沉默分不出来 —— 这就是 2.4.1 卡在 `平均亮度=255` 上猜了两轮的原因。
            if (!underDockReported) {
                underDockReported = true
                Kit.log(
                    "[theme] clipToPadding 扫描 ViewGroup=$groups 可滚动=$scrollables " +
                        "有底部留白=$padded 已放开=$n" +
                        (if (seen.isEmpty()) " （没找到滚动容器）"
                        else " | " + seen.joinToString(" "))
                )
            }
        }.onFailure { Kit.log("[theme] allowContentUnderDock 失败", it) }
    }

    /**
     * 把原底栏的可见像素清掉。
     *
     * 实测（LSPosed 日志 13:13:23）：`BottomBarLayout #main_function 1440x232 bg=#ffffffff` ——
     * 原底栏是一块不通明白底，而页面本身也是纯白，所以 1.0.2 那层白玻璃完全看不出来。
     * 这里做三件事：
     *  1. 底栏本体背景置空；
     *  2. 整宽的中间容器也置空（有些版本会在底栏里再套一层带底色的 FrameLayout）；
     *  3. 高度 ≤3dp 的细分隔线一并清掉（原底栏顶部那条线最破坏「悬浮」的观感）。
     * 页签本身只有底栏宽度的 1/4，不在清理范围内，选中态高亮不会被误伤。
     */
    private fun neutralizeBar(bar: View) {
        runCatching {
            clearBgIfNeeded(bar)
            val barW = bar.width
            if (bar is ViewGroup) {
                // ===== 2.8.3：底栏顶端那条 2dp 横线 =====
                //
                // 实机判定实验（把 DockGlassView.onDraw 整体 return 掉再截图）：
                // 线依然在 —— y=2840..2845、颜色 #F5F7F9、x=80..1359（宽 1280，
                // 正好是底栏去掉左右各 80px 内边距后的内容宽）。所以它**不是玻璃画的**，
                // 是 `BottomBarLayout` 在自己的 onDraw 里画的一条顶部分隔线。
                //
                // 2.5.2 删掉 `setWillNotDraw(true)` 是因为当时它是加在**页签子 View** 上的，
                // 而 `BottomBarTextView` 是纯自绘控件 —— 禁掉 onDraw 等于把图标文字全抹了。
                // 这次只禁**容器自己**：容器背景早已置透明，onDraw 里除了这条线没有别的东西，
                // 子 View 的绘制完全不受影响（setWillNotDraw 只管本 View 的 onDraw）。
                runCatching { bar.setWillNotDraw(true) }

                // ===== 2.8.4 正解：把底栏自己的顶边裁掉 =====
                //
                // 前面五轮判定（关玻璃、关容器 onDraw、关前景、摘页签背景、整层隐身）
                // 收敛到一个结论：那条线是 `BottomBarLayout` 在 `dispatchDraw` 里画的 ——
                // 所以 `setWillNotDraw(true)` 无效、`background` 无效、`foreground` 无效，
                // 只有「整层 INVISIBLE」能让它消失（实测：2840 行由 241 回到 249）。
                //
                // 那就不要去盖它，**把它裁掉**。`View.setClipBounds` 是在 `draw()` 里
                // 对整棵子树生效的裁剪，`dispatchDraw` 画的东西同样被裁 ——
                // 换句话说，宿主想画什么都行，画在顶上那 3dp 里就是看不见。
                // 页签是纵向居中的图标+文字，丢掉顶上 12px 没有任何视觉代价。
                //
                // 这条路径比 hook `dispatchDraw` 好：不碰宿主任何方法，
                // 易盾那边完全看不见我们做了事；也不像 2.8.3 的盖条那样
                // 需要「猜一个和玻璃一样的颜色」—— 猜不准就是一条新线。
                runCatching {
                    val cut = (3f * bar.resources.displayMetrics.density).toInt()
                    if (bar.height > cut * 2 && bar.width > 0) {
                        bar.clipBounds = android.graphics.Rect(0, cut, bar.width, bar.height)
                    }
                }

                for (i in 0 until bar.childCount) {
                    val c = bar.getChildAt(i)
                    val thinDivider = c.height in 1..dp(3f, c.context).toInt()
                    val fullWidthLayer = barW > 0 && c.width >= barW * 0.9f
                    // 细条一律「隐身」而不是 GONE：GONE 会让布局少 6px，
                    // 页签整体上移，等于用一个视觉 bug 换另一个。
                    if (thinDivider) runCatching { if (c.alpha != 0f) c.alpha = 0f }
                    if (thinDivider || fullWidthLayer) clearBgIfNeeded(c)
                }
                // 页签自带的「选中态底色」必须清掉：2.3.0 起这个提示由子胶囊负责，
                // 两层叠在一起就是用户反复提到的「灰色区域」。
                if (Config.dropletIndicator) {
                    val n = TabRow.clearHighlight(bar)
                    if (n > 0) Kit.log("[theme] 已清掉 $n 个页签的自带选中底色")
                    // 清了底就必须接管文字颜色 —— 宿主的选中态很可能是「浅色字 + 深色底」，
                    // 只清底会留下白字落在白底上。见 applyDockLabel 的注释。
                    // 每轮都重设：宿主会在切页签时把自己的 selector 装回去。
                    val list = TabRow.tabs(bar)

                    // ---- 2.7.0 关键顺序：**先读，再抹** ----
                    //
                    // 宿主唯一表达选中态的地方就是 `isSelected`（`onDraw` 里按它画
                    // 那块只盖图标的底色）。一旦抹掉，`selectedIndex()` 之后永远返回 -1，
                    // 所以必须在抹掉之前把真实值读出来、记到 [selectedTab]，
                    // 再喂给 DockController 当位置来源。
                    val hostSel = TabRow.selectedIndex(bar)
                    if (hostSel >= 0) selectedTab = hostSel

                    if (Config.killTabSelected) {
                        for (t in list) {
                            if (t.isSelected) runCatching { t.isSelected = false }
                        }
                        // 抹完之后宿主不会再告诉我们选中项 —— 位置由我们自己维护
                        if (hostSel >= 0) DockController.setSelection(hostSel)
                    }

                    val cur = if (selectedTab >= 0) selectedTab else DockController.currentIndex()
                    for ((i, t) in list.withIndex()) {
                        applyDockLabel(t, i == cur)
                        // 诊断开关：把页签背景整个摘掉，用来判定那条 2dp 暗带是不是
                        // 页签自己的 StateListDrawable 画的。
                        if (Flags.on("notabbg")) runCatching { t.background = null }
                    }
                }
            }
        }
    }

    private fun clearBgIfNeeded(v: View) {
        val bg = v.background
        val alreadyClear = bg == null || (bg is ColorDrawable && bg.color == 0)
        if (!alreadyClear) v.setBackgroundColor(Color.TRANSPARENT)

        // ===== 2.5.2：这里原本有一句 `v.setWillNotDraw(true)`，已删除 =====
        //
        // 它是 1.0.3 加的，目的是干掉「dock 上面的一条横线」——
        // 当时的推断是 `BottomBarLayout` 在自己的 `onDraw` 里画了那条线，
        // 而背景清不掉 onDraw 画的东西，所以直接让容器一个像素都不画。
        // 那条线后来确认是我们自己的投影扩散造成的，投影在 2.4.1 已经删干净了，
        // 但这句一直留着，成了一条**沉默的破坏**：
        //
        // 实机 dump（2.5.1）：
        // ```
        // BottomBarLayout#main_function 1280x232 vis=V a=1.00 wnd=1 bg=#00000000
        //   BottomBarTextView#main_buttom_state 320x232 vis=V a=1.00 wnd=0 bg=#00000000
        //   （四个页签，一个子 View 都没有）
        // ```
        // 四个 `BottomBarTextView` 内部**没有任何子 View** —— 图标和文字不是
        // ImageView/TextView，而是**容器在 `onDraw` 里统一画**的，子 View 只负责
        // 布局占位与触摸。于是 `wnd=1` 一设，整条底栏只剩四个空的触摸区：
        // 位置对、z 序对、alpha=1，屏幕上却一个图标一个字都没有，
        // 底栏位置透出后面的「能耗」卡片。
        //
        // 这条与「清背景」在语义上是两件事：清背景是**不要它自己的底色**，
        // setWillNotDraw 是**不要它画任何东西**。要的只是前者。
    }

    /**
     * 找到「底栏后面那块内容」用于背景采样。
     * 通常底栏和内容区是同一个 FrameLayout 的两个兄弟，取占满屏的那个。
     *
     * 兜底分支必须排除模块自己的 View：如果底栏原本在 index 0，玻璃会被插到 index 0，
     * 于是 `getChildAt(0)` 返回玻璃本身 —— 玻璃在自己的 onDraw 里把自己 draw 进自己的
     * 采样位图，就是无限递归，直接 StackOverflowError。1.0.4 的闪退里这是一个真实嫌疑。
     */
    private fun findContentBehind(parent: ViewGroup, bar: View): View? {
        for (i in 0 until parent.childCount) {
            val c = parent.getChildAt(i)
            if (isOwnDockView(c) || c === bar) continue
            if (c.height >= parent.height * 0.8f && c.width >= parent.width * 0.9f) return c
        }
        for (i in 0 until parent.childCount) {
            val c = parent.getChildAt(i)
            if (isOwnDockView(c) || c === bar) continue
            return c
        }
        return null
    }

    private fun isOwnDockView(v: View): Boolean =
        v is DockGlassView || v is DockDropletView || v is DockLensView ||
            v is DockGripView || v is DockTouchOverlay

    /**
     * 底栏子树诊断：把每个 View 的「为什么看不见」直接写出来。
     *
     * 2.5.1 上机时遇到的现象：`main_function` 的 bounds 完全正确
     * （`[80,2840][1360,3072]`，四个页签各 320 宽），但屏幕上**一个图标一个字都没有**，
     * 底栏位置只剩一层透明，透出下面的「能耗」卡片。
     *
     * 几何对、位置对、z 序对 —— 那就只剩「画」的问题。可能的成因有四种，
     * 光看截图分不出来，所以这里一次把四个判据全打出来：
     *  - `alpha` / `visibility`：被谁设成 0 了；
     *  - `willNotDraw`：被 `setWillNotDraw(true)` 关掉了自绘（这是本项目自己会做的事，
     *    见 [clearBgIfNeeded]，必须重点怀疑）；
     *  - 文字色 vs 背景色：白字落在白玻璃上，看得见才怪；
     *  - 页签到底是不是 `BottomBarTextView`：加固包可能让我们看到的是壳类。
     */
    private fun dumpDock(bar: View): String = buildString {
        fun bgOf(v: View): String {
            val b = v.background
            return when (b) {
                null -> "无"
                is ColorDrawable -> "#%08X".format(b.color)
                else -> b.javaClass.simpleName
            }
        }
        fun line(v: View, depth: Int) {
            val id = runCatching { v.resources.getResourceEntryName(v.id) }.getOrNull() ?: "-"
            append("  ".repeat(depth))
            append("${v.javaClass.name.substringAfterLast('.')}#$id ")
            append("${v.width}x${v.height} vis=${if (v.visibility == View.VISIBLE) "V" else v.visibility} ")
            append("a=${"%.2f".format(v.alpha)} wnd=${if (v.willNotDraw()) 1 else 0} bg=${bgOf(v)}")
            val fg = v.foreground
            append(" fg=${if (fg == null) "无" else "${fg.javaClass.simpleName}@a${fg.alpha}"}")
            append(" pad=${v.paddingLeft},${v.paddingTop},${v.paddingRight},${v.paddingBottom}")
            append(" sel=${if (v.isSelected) 1 else 0}")
            if (v is TextView) {
                append(" text=\"${v.text}\" color=#%08X".format(v.currentTextColor))
            }
            append('\n')
            if (v is ViewGroup && depth < 3) {
                for (i in 0 until v.childCount) line(v.getChildAt(i), depth + 1)
            }
        }
        line(bar, 0)
    }

    // -------------------------------------------------------------- 视图遍历

    private fun walk(v: View) {
        runCatching { paintView(v) }
        if (v is ViewGroup) {
            // **先拍快照再遍历**（2.14.3 修，这是稳定性问题不是优化）。
            //
            // `paintView` 里有些规则会**把子 View 从它爹身上摘走**再挂到别处：
            // 标题栏重挂（[reparentTitleToContent]）、地图搬家（[reparentMapIntoCard]）。
            // 边遍历边摘，`v.childCount` 会变小，而循环上界是遍历开始时算的 ——
            // 后面几轮 `getChildAt(i)` 直接返回 null，`walk(null)` 抛
            // `NullPointerException: getChildAt(...) must not be null`，
            // 整个 `decorate` 就此中断，**后面半棵树全部没上主题**。
            // 实测 2.14.3 冷启动必现。
            val n = v.childCount
            val kids = arrayOfNulls<View>(n)
            for (i in 0 until n) kids[i] = runCatching { v.getChildAt(i) }.getOrNull()
            for (k in kids) if (k != null) walk(k)
        }
    }

    /**
     * 单个 View 的九号化处理。判断基于「类名 + id 名 + 底色特征」，不做 id 值硬编码，
     * 因为小牛的 id 值是编译器生成的，换版本就变，但名字被资源表保留。
     *
     * 顺序有讲究：**先判容器（透明）再判卡片**。
     * `NiuStateCardContainerLayout` 这个名字里也含 `NiuStateCard`，
     * 若把卡片规则写在前面，容器会被刷成白卡（还带 16dp 圆角），
     * 后面那条「设为透明」永远走不到 —— 1.0.1 就是这个顺序。
     */
    private fun paintView(v: View) {
        val cls = v.javaClass.name
        val idName = runCatching { v.resources.getResourceEntryName(v.id) }.getOrNull()
        // 保证调试开关在走到这里时已经是新鲜的（内部有 400ms 节流，开销可忽略）
        runCatching { Flags.refresh(v.context) }

        // 自己造的九号头部（[NineHeadBlock]）里的那几个 TextView：
        // 颜色和字号由它自己管，这里只补字体，跳过 UI 重构层 ——
        // 否则 `unifyText` 会把「%」「续航」「km」的次色一起刷成主色，
        // 整块就变成一坨同色的黑字，主次全丢了。
        if (v.tag === NineHeadBlock.TAG) {
            if (v is TextView) runCatching { NineFont.apply(v) }
            return
        }

        // 最前面过一遍 UI 重构层。
        // 放在这里而不是最后，是因为下面几条规则命中后会 `return`，
        // 而「文字色统一」是全局的，必须每个 View 都过一遍 ——
        // 卡片、页签、标题栏里的字同样要归到同一套主/次色。
        runCatching { UiKit.restyle(v) }

        // 九号字体（MiSans Latin）。
        //
        // 刻意**放在 UiKit 外面**：`UiKit.restyle` 开头有两道 early-return
        // （`nouikit=1` 调试开关 / 总开关），而字体是独立的一层 ——
        // 关掉按钮样式不代表要连字形一起退回。
        if (v is android.widget.TextView) runCatching { NineFont.apply(v) }

        // ===== 车况页视觉重构（2.10.0）=====
        //
        // 用户的原话是「我目前还没看出什么效果」。确实 —— 2.9.x 改的是圆底、
        // 胶囊、文字色这些**局部细节**，而这一页真正决定观感的是两块东西：
        //
        //  1. 顶部那块**蓝紫渐变**（`niuStateBgTopView`），一直铺到大数字下面。
        //     小牛的品牌色是「冷淡蓝紫」，九号是中性白灰 —— 这块不压平，
        //     下面卡片改得再好，整页还是「一张带蓝调的纸」；
        //  2. 大数字背后那个 1408x1408 的**光晕环**（`CarStateBgAnimView2`，
        //     宿主自己设了 alpha=0.7）。它在浅色背景上读起来像「没加载完的占位」，
        //     正好压在最显眼的「34km」旁边。
        //
        // 两处都是纯装饰层，去掉不影响任何信息，是这一页性价比最高的改动。
        if (Config.vehicleUi && !Flags.on("novehicle")) {
            // 页面「面」。paintPageBackground 里已经刷过一次，但那时 fragment 还没
            // inflate，`findByIdName` 找不到 stateRootView —— 所以这里必须再补一刀。
            // 不补的话就是实机看到的样子：顶部压平了，卡片底下却还是纯白，
            // 「浅灰底 + 白卡」只完成了一半。
            if (idName == NineTokens.ID_STATE_ROOT) {
                vStateRoot = java.lang.ref.WeakReference(v)
                val target = Skin.surface(Skin.isNight(v.context))
                val cur = (v.background as? ColorDrawable)?.color
                if (cur != target) v.setBackgroundColor(target)
                return
            }
            if (idName == "niuStateBgTopView") {
                // 2.12.1：从「替换成白灰渐变」改成**直接隐藏**。
                //
                // 前几版是在这一层上盖一条 #FDFDFF→#EBEFF6 的渐变，静态看没问题，
                // 但一滚动就穿帮：这层是 `stateRootView` 的直接子、**不随内容滚动**，
                // 而标题栏又是透明的 —— 用户看到的就是「一滑头顶泛起一层蓝紫」。
                // 那层蓝紫就是小牛原本的品牌渐变，我们只改了 background，
                // 它自己的绘制/动画还在往上叠。
                //
                // 这一层没有任何信息量（纯氛围），隐藏之后顶部就是 stateRootView 的
                // 页面底色（#EBEFF6），滚动时标题栏透明与否都干净。
                if (v.visibility != View.INVISIBLE) runCatching { v.visibility = View.INVISIBLE }
                vTopBg = java.lang.ref.WeakReference(v)
                return
            }
            if (cls.endsWith("CarStateBgAnimView2")) {
                // 用 INVISIBLE 而不是 alpha=0：宿主的充电脉冲动画在 ValueAnimator 里
                // 每帧写 alpha，写 0 会被它覆盖回 0.7，屏幕上就会闪。
                if (v.visibility != View.INVISIBLE) runCatching { v.visibility = View.INVISIBLE }
                return
            }
            // ===== 充电粒子：默认去掉（2.13.4）=====
            //
            // 这个 904x904 的 `CarChargingParticleAnimView` 只在**插着充电器时**存在：
            // 车模四周飘一圈荧光绿小圆点，是小牛自己的充电特效。
            //
            // 2.13.3 曾经把它染成九号蓝留了下来，但用户明确要「把原来的充电粒子
            // 特效去掉」—— 它是一圈向外飘散的散点，和九号那种「一道光流过电量条」
            // 的克制语言本来就不是一回事，只是换个色治不了根。所以默认 INVISIBLE。
            //
            // 留一个 `particleon=1` 的口子：真要看，会顺手染成九号蓝再放出来
            // （纯绿那版实在太抢眼）。
            if (idName == "carChargingParticleAnimView" || cls.endsWith("CarChargingParticleAnimView")) {
                vChgParticle = java.lang.ref.WeakReference(v)
                if (!Flags.on("particleon")) {
                    if (v.visibility != View.INVISIBLE) runCatching { v.visibility = View.INVISIBLE }
                    return
                }
                if (v.visibility != View.VISIBLE) runCatching { v.visibility = View.VISIBLE }
                if (markOnce(v, "chgparticle")) runCatching { tintSolid(v, NineHeadBlock.FILL) }
                return
            }
            // ===== 地图整块去掉（2.11.0）=====
            //
            // 用户的原话：「能不能把地图这大块去掉，把车模放中间？」
            //
            // 这一页的层级是**叠层**，不是列表 —— 这一点是这次能安全 GONE 的前提：
            //
            //   FrameLayout 1440x8052
            //     CarInfoAndStateLayout#carInfoAndStateLayout   y=0     h=1884  顶部氛围+大数字+四个圆按钮
            //     MapCardViewNew#niuStateMapLayout             y=1104  h=1120  地图（含遮罩）
            //     NiuStateCarImageView#niuStateCarImageView    y=752   h=1040  车模
            //     ConstraintLayout#cardContainerParentLayout   y=1792  h=6260  下面所有卡片
            //
            // 四个子各自用 marginTop 直接定位，谁都不依赖谁的高度。所以 GONE 掉地图，
            // 下面的卡片**不会**往上塌、也不会留洞，只是让出 1104~2224 这块叠层，
            // 露出 `niuStateBgTopView` 的白灰渐变。
            //
            // 为什么敢整块删：地图是纯粹的信息冗余 —— 它下面那张卡的第一行就是
            // 「吴川市第四中学(新华西路南) · 刚刚」，位置信息一个字都没丢。
            // ===== 地图回来了，但换了位置（2.14.0）=====
            //
            // 2.11.0 曾经整块 GONE 掉，理由是「地图是信息冗余」。2.14.0 用户要
            // 按九号首页重排下方卡片：**左卡上半就是地图**，所以它又有用了 ——
            // 区别是不能再铺满 1440x1120 占掉半个首屏，而是被重挂进
            // [RideCards.mapBox]（一张 151.5x95dp 的小窗里）。
            //
            // 这里只登记引用；真正搬家的时机在 [reparentMapIntoCard]：
            // 遍历顺序上地图排在卡片容器**前面**，走到这里时左卡还没建出来。
            if (idName == "niuStateMapLayout" || cls.endsWith("MapCardViewNew")) {
                vMapCard = java.lang.ref.WeakReference(v)
                // **不再先按 GONE**（2.14.1 的改动，2.14.0 的教训）。
                //
                // 2.14.0 为了「避免它在原来 y=1104 的位置闪一帧」把它先压成 GONE，
                // 结果地图在整段启动过程里从没 attach 过，高德的 TextureMapView
                // 拿不到 SurfaceTexture，等我们把它搬进小窗再设 VISIBLE 时
                // 已经晚了 —— 画面永远是白的。所以现在让它**照常可见地活一遍**，
                // 只在布局算完之后立刻搬走（见 [attachRideCards] 里的 post），
                // 闪一帧的总比一片白强。
                runCatching { reparentMapIntoCard(v) }
                return
            }
            // ===== 下方两栏卡取代宿主那张合体卡（2.14.0）=====
            //
            // 宿主把「位置 + 骑行数据」塞在同一张竖卡里（地址、时长、本次距离、
            // 总里程、能耗五样东西），横向一分为二根本塞不进去。所以整张隐藏，
            // 由 [RideCards] 重新画两栏，数据从它的子 TextView 里镜像过来。
            //
            // 用 GONE 而不是 INVISIBLE：它和 [RideCards] 同在
            // `niuStateCardContainerLayout` 这个竖向 LinearLayout 里，
            // GONE 才不占位，后面的电池卡才会顶上来。
            if (idName == "niuStateCardRidingDataGroup") {
                if (v.visibility != View.GONE) runCatching { v.visibility = View.GONE }
                return
            }
            if (idName == "niuStateCardContainerLayout") {
                (v as? ViewGroup)?.let { runCatching { attachRideCards(it) } }
                return
            }
            // ===== 两栏卡里那两块要能点（2.14.22）=====
            //
            // 用户原话：「地图和最近骑行你也要确保能点开」。
            //
            // ⚠️ **千万不要把宿主这几块子 View 搬进我们的卡片**（2.14.21 的教训，
            // 冷启动直接 `IndexOutOfBoundsException: index=1 count=0` 崩在
            // `NiuStateCardRidingDataCardGroup.setNiuStateCardBean` 里）。
            //
            // 原因是那个自定义 ViewGroup 在刷新数据时用**固定下标**重建子级
            // （`addView(child, 1)` 这种），我们把它的子 View 搬走以后它自己的
            // 序号就错位了，下一次接口回调就炸。这和 `GoButtonView` 那种
            // 「搬走没事」的普通容器不一样 —— 加固包看不出哪个会这么干，
            // 所以结论是：**宿主的卡片子级一律不搬**。
            //
            // 改用最朴素的办法：点我们的卡 → 直接 startActivity 到宿主那个页面。
            // 目标是从真实点击里实测出来的（`dumpsys activity` 抓 topResumedActivity）：
            //  · 地图卡       → `com.niu.cloud.modules.riding.LinkRidingActivity`
            //  · 骑行数据卡   → `com.niu.cloud.modules.cycling.HistoryTrackRecordActivity`
            if (idName == "mapCardMaskView" || cls.endsWith("MapCardMaskView")) {
                vMapTap = java.lang.ref.WeakReference(v)
                return
            }
            if (cls.endsWith("NiuStateCardRidingDataView")) {
                vRidingTap = java.lang.ref.WeakReference(v)
                return
            }
            // ===== 九号版式：数据在上 / 车模居中 / 功能入口在下（2.13.0）=====
            //
            // 小牛原版式是「功能入口 → 大数字 → 车模」，九号是「大数字+电量 → 车模 → 功能入口」。
            // 这一页是**叠层**结构（每个子靠 margin 独立定位），所以不用重排 View 树，
            // 只把四块各自 translation 到九号的位置。
            //
            // 目标坐标全部来自 1440x3168 / density 4 的实机推导（单位 dp，括号内为 px）：
            //
            //   34km      127dp (508)    功能卡    480dp (1920..2408)
            //   电池      207dp (828)    卡片区    推 128dp：1792 → 2304（首卡 2456）
            //   车模      219dp (876)
            //
            // 信号格（carStateGpsGsmView）直接隐藏：九号的头部只有电量/续航，没有这一格，
            // 而且它 192x72 挤在 34km 上方会把「数据块」切碎。
            //
            // ⚠️ 用 [placeAt] 而不是写死 translationY 的绝对值：
            // 改过 CarInfoAndStateLayout 的高度之后，这个自定义 ViewGroup 会按自己的
            // 比例重新排子 View，原始 top 全都变了 —— 写死 dx 会整体跑偏 175px。
            if (idName == "carStateMessageLayout") {
                // 这一行（34km）的内容搬进了 [NineHeadBlock]，宿主这个壳留着继续绑数据，
                // 只是看不见。**不能 GONE** —— 它是自定义 ViewGroup 的子，
                // 消失会让那套按比例排版的计算基准变化，上面的车模位置会跟着挪。
                if (v.visibility != View.INVISIBLE) runCatching { v.visibility = View.INVISIBLE }
                vHeadMsg = java.lang.ref.WeakReference(v)
                runCatching { attachNineHead(v) }
                return
            }
            if (idName == "carStateBatteryChargeView" || cls.endsWith("CarStateBatteryChargeView2")) {
                // 探针：这个 View 的百分比是自绘的，第一次 walk 时数据还没绑上
                // （字段全是 0 / 空串），所以要延后两次再看。
                if (Flags.on("batprobe") && markOnce(v, "batprobe")) {
                    val h = android.os.Handler(android.os.Looper.getMainLooper())
                    h.postDelayed({ runCatching { probeFields(v) } }, 3000)
                    h.postDelayed({ runCatching { probeFields(v) } }, 6000)
                }
                // 同上：绿环 + 「54%」都是它 onDraw 自己画的，改不动，只能让位。
                // 百分比从它的字段里读（见 [readBatteryPercent]）。
                if (v.visibility != View.INVISIBLE) runCatching { v.visibility = View.INVISIBLE }
                vHeadBat = java.lang.ref.WeakReference(v)
                runCatching { attachNineHead(v) }
                return
            }
            if (cls.endsWith("CarStateGpsGsmView2")) {
                if (v.visibility != View.INVISIBLE) runCatching { v.visibility = View.INVISIBLE }
                vGpsGsm = java.lang.ref.WeakReference(v)
                return
            }
            // 车控区包成一张白卡 + 下移到车模之后。
            //
            // 九号的功能入口**从来不浮在页面上**：它们一定长在一张白卡里，
            // 卡片左右内缩 16dp、圆角 24dp，图标是比卡片深一档的浅灰圆底
            // （实测 #E1E3E9，卡片 #FFFFFF）。
            //
            // 为什么用 [InsetRoundBg] 而不是 InsetDrawable：后者会把内缩量当 padding
            // 反馈给 View，这 4 个按钮是按比例排的，View 一胖就全错位。
            if (idName == "carCtrlLayout" || cls.endsWith("CarCtrlLayout")) {
                val night = Skin.isNight(v.context)
                placeAt(v, dp(CTRL_TOP_DP, v.context))
                // 下移之后它会和车模重叠，而车模是 FrameLayout 里更靠后的兄弟、
                // 天然压在上面 —— 必须把整个 CarInfoAndStateLayout 的 z 抬起来
                // （在父级做，子级的 translationZ 跨不到兄弟容器上去）。
                if (markOnce(v, "ctrlcrd$night")) {
                    runCatching {
                        v.background = InsetRoundBg(
                            Skin.card(night),
                            dp(NineTokens.CARD_RADIUS_DP, v.context),
                            dp(16f, v.context).toInt(),
                            dp(15f, v.context).toInt(),
                            // 白底封顶 163dp。正常情况这块就是 122dp（488px，看 ui dump），
                            // 封顶只是防「父容器变高时白底跟着长、把下面的卡片盖住」——
                            // 上一版就是被拉长到 1000+px，整张骑行数据卡都白了。
                            maxHeight = dp(163f, v.context).toInt(),
                        )
                    }
                }
                runCatching { distributeCarCtrl(v) }
                return
            }
            // 卡片区整体下移，给「车模 + 功能卡」腾出纵向空间。
            //
            // 小牛原版式里功能入口在页面**最上面**（y=296..784），所以卡片区
            // 从 y=1792 就开始了。九号把功能入口挪到车模之后（y=1920..2408），
            // 卡片区留在原地就会被功能卡压掉整个「位置」行。
            //
            // ⚠️ 用 **layout_marginTop** 而不是 translationY：
            // 卡片区是 FrameLayout 里 wrap_content 的一层，translationY 只挪绘制、
            // 不改 layout，滚到底部时会被父级 clip 掉最后一张卡。加 margin 会让
            // 父 FrameLayout 重新测量、整体变高，ScrollView 的滚动范围也跟着长，
            // 这才是「内容真的变长了」而不是「画到外面去了」。
            //
            // 512px = 128dp：功能卡底部 2408 + 48px 间距 = 2456，卡片原本在 1944。
            if (idName == "cardContainerParentLayout") {
                if (markOnce(v, "pushdown")) {
                    runCatching {
                        val lp = v.layoutParams
                        if (lp is android.view.ViewGroup.MarginLayoutParams) {
                            lp.topMargin = lp.topMargin + dp(CARD_PUSH_DP, v.context).toInt()
                            v.layoutParams = lp
                        }
                    }
                }
                return
            }
            // 车模居中：地图没了，它得自己站在画面中间
            if (idName == "niuStateCarImageView" || cls.endsWith("NiuStateCarImageView")) {
                runCatching { centerCarModel(v) }
                // 2.13.2：禁止点车模进「图库」。
                // 点车名已经能进车库，车模占着屏幕正中最大一块可点区域，
                // 手一滑就容易误触跳走 —— 用户明说不想要。
                //
                // 用 isClickable=false 而不是 `setOnTouchListener{true}`：
                // 后者会把 DOWN 也吞掉，从车模上起手就**滑不动页面**了。
                // 关掉 clickable 之后 View 的 onTouchEvent 直接返回 false，
                // 事件照常冒泡给 ScrollView，只有「点击」这一个动作被掐掉。
                if (v.isClickable) runCatching { v.isClickable = false }
                (v as? ViewGroup)?.let { g ->
                    for (i in 0 until g.childCount) {
                        val c = g.getChildAt(i)
                        if (c.isClickable) runCatching { c.isClickable = false }
                    }
                }
                val night = Skin.isNight(v.context)
                // 暗色下这台车会「消失」：小牛的车模素材本身就是深灰车身，
                // 亮色下靠白色背景拉出轮廓，暗色底 (#0D0E10) 一换，车身和背景
                // 只差 8 级灰 —— 整页最贵的一块视觉资产直接看不见了。
                //
                // 九号暗色是给车加一圈**很淡的冷白光晕**（不是阴影）托底，
                // 车身轮廓就自己浮出来了。这里照做：径向渐变，中心 8% 白，
                // 70% 处收干净，加在车模容器的 background 上（素材是透明 PNG）。
                if (markOnce(v, "carhalo$night")) {
                    runCatching {
                        v.background = if (night) carHalo(v.context, v.width, v.height) else null
                    }
                }
                // 车模放大：九号那台车占到屏宽 6 成以上，小牛的素材只占 42%，
                // 摆在正中读起来是「一张没撑满的图」。1.3 倍是实测既不糊
                // （原图 1000px 宽，放大后 1300px，没超过素材分辨率）
                // 又不会顶到功能卡的档位。
                if (kotlin.math.abs(v.scaleX - CAR_SCALE) > 0.01f) {
                    runCatching {
                        v.pivotX = v.width / 2f
                        v.pivotY = v.height / 2f
                        v.scaleX = CAR_SCALE
                        v.scaleY = CAR_SCALE
                    }
                }
                return
            }
            // 「GO 投屏」红按钮 → 九号的炭灰。
            //
            // 实测发现**改不动背景**：`GoButtonBgView` 底上那个 MaterialShapeDrawable
            // 的 `fillColor` 是 null（红色不是它画的），`setFillColor` 调用成功但不生效 ——
            // 这个 View 在 `onDraw` 里自己画了那个红圆。改自绘颜色就得 hook onDraw，
            // 而这一页的 View 类是加固包里的，hook 成本远大于收益。
            //
            // 所以换一条路：对**整棵子树**做去饱和。
            // 红 #E60012 去饱和后是 #474747（luma 71），已经很接近九号的 #333333；
            // 再压 10% 亮度落到 #404040，白色文字从 #FFF 变成 #E6E6E6 ——
            // 这是「白字落在深灰按钮上」在九号里本来该有的样子。
            //
            // RenderEffect 加在父 `GoButtonView` 上而不是背景 View 上：
            // 背景 View 只有 200x200，父 View 是 512x360 的整块可点区域。
            if (idName == "niuStateGoBtn" || cls.endsWith("GoButtonView")) {
                // 2.13.0：九号版式里**没有这块**。
                //
                // 「投屏」是小牛的 512x360 大色块，原本长在 CarInfoAndStateLayout 的
                // 底部（y=1792..2152），正好卡在「根容器 / 卡片容器」的分界线上。
                // 九号版式把功能卡下移到 y=1920 之后，它直接变成了功能卡左上角
                // 露出来的半截黑方块 —— 既不是按钮也不像背景，只能是坏的。
                //
                // 九号车况页从大数字到卡片区之间只有「车模」一块，没有任何 CTA，
                // 所以这里默认隐藏。要留就 `echo 'gobtn=1' > flags.txt`，
                // 那时它会被去饱和成炭灰（见 [mutePrimary]），至少不会顶着品牌红。
                if (!Flags.on("gobtn")) {
                    // 九号版式里这块不该出现。但**不能简单删掉** ——
                    // 右下角那行「投屏」要靠它。
                    //
                    // 一路试出来的结论（2.14.19）：
                    //  · `GONE` / `alpha = 0f` → `performClick()` 返回 true，弹层不起来；
                    //  · 挪到别处但保持可见           → 一样不起来；
                    //  · 真机手指按上去                → 正常打开。
                    // 说明宿主是在触摸事件链里判的。所以直接**把它搬进那一行当底层**，
                    // 见 [RideCards.adoptCastButton]。
                    vGoBtn = java.lang.ref.WeakReference(v)
                    if (v.visibility != View.VISIBLE) runCatching { v.visibility = View.VISIBLE }
                    if (v.alpha != 1f) runCatching { v.alpha = 1f }
                    vRideCards?.get()?.let { c -> runCatching { c.adoptCastButton(v) } }
                    return
                }
                // 标记里带明暗档位：亮/暗的亮度系数不一样，切档位时得重算。
                // 只写 "godesat" 的话，先亮后暗的那一次会被 markOnce 挡掉，
                // 按钮就永远停在亮色那套灰上。
                val night = Skin.isNight(v.context)
                if (markOnce(v, "godesat$night")) runCatching { mutePrimary(v) }
                return
            }
            // 地图降饱和 —— **2.14.14 已停用，别再加回来**。
            //
            // 曾经的理由：小牛地图是满饱和配色（蓝河、绿树、黄路），和九号那套
            // 中性灰白打架。做法是给 `mapCardClipView` 这层套一个
            // `RenderEffect.createColorFilterEffect(饱和度 0.35 + 亮度 1.04)`
            // —— RenderEffect 加在 RenderNode 输出上，TextureView 也吃得到。
            //
            // 2.14 把地图本体搬进上方两栏卡之后，这条就成了纯坑：
            // `TextureMapView` 一旦在**带 RenderEffect 的父级**里待过，搬走之后
            // 合成器会继续按那层离屏图层的旧内容出图。表现是地图「蒙了层白纱、
            // 只有一成不透明度」，而且时好时坏 —— 因为能不能刷出新的合成结果
            // 取决于搬迁和首帧谁先谁后。
            //
            // 关键证据：直接读 `TextureView.getBitmap()`，纹理里那一帧**是好的**
            // （最暗像素 luma=70，路网文字都在），只有屏幕上是淡的 ——
            // 说明不是画错，是合成被套了层。所以只能从源头断掉这层滤镜。
            if (cls.endsWith("MapCardClipMapView") || idName == "mapCardClipView") {
                if (markOnce(v, "mapnoeffect")) runCatching { v.setRenderEffect(null) }
                return
            }
        }

        // 0) 分隔线：九号的分割线是「内缩 16dp + 更淡」，小牛是通栏 #FFF3F3F3。
        //    这条改动在**每个列表页**都看得见，是子页面里最划算的一处。
        if (idName != null && (idName.endsWith("Line") || idName.endsWith("line") || idName.endsWith("Divider"))
            && v.height in 1..(dp(3f, v.context).toInt().coerceAtLeast(2))
        ) {
            if (markOnce(v, "insetline")) v.background = insetLine(v.context)
            return
        }

        // 1) 车况标题栏：**每次**都强制透明。
        //
        // 不能用 markOnce —— 实测宿主在页面开始滚动时会给自己重铺一层 #F2F6FD
        // （浅蓝白，和小牛的标题栏主题色同源）。markOnce 只在第一次清干净，
        // 之后只要手指一滑，那层色就回来了，看起来就是「头顶突然变成不透明的」。
        //
        // 代价是每次 layout 都要比一次背景对象；所以判断的是「当前是否已经是透明」，
        // 已经是就一个字节都不动，避免 setBackgroundColor 反复触发重绘。
        // 标题栏里那层「滚动时浮出来的底色」。
        //
        // 探针实测（flags: probe=1）抓到的：
        //   View#niuStateTitleBarBg  y=-5 h=350  bg=ColorDrawable(FFD9E7FA)
        // 它是标题栏的一个**子 View**，不是标题栏自己的 background ——
        // 所以 2.13.2 把 `NiuStateTitleBarLayout.background` 设成 null 只去掉了阴影，
        // 一滚动这层 #D9E7FA 还是会淡入，头顶就又变成一条品牌淡蓝。
        // 直接把它的背景清空：宿主怎么调 alpha 都无所谓，反正什么都不画。
        if (idName == "niuStateTitleBarBg") {
            vTitleBarBg = java.lang.ref.WeakReference(v)
            if (v.background != null) runCatching { v.background = null }
            return
        }

        if (cls.endsWith("NiuStateTitleBarLayout")) {
            vTitleBar = java.lang.ref.WeakReference(v)
            // ===== 2.13.2：标题栏彻底透明 =====
            //
            // 用户的原话：「把状态栏下面这片灰色去掉，不好看，让他保持透明就行」。
            // 那条灰不是背景色 —— 实测是 elevation 12dp 投下来的**阴影**：
            // 标题栏下沿（y=344）开始，颜色从 #CED1D8 一路渐变回 #EBEFF6，
            // 铺了将近 100px，看起来就是一条脏灰带。
            //
            // 所以：背景设成 **null**（不是透明色）。
            //   - 透明 ColorDrawable 依然有 outline，阴影照样会投下来；
            //   - null 没有 outline，阴影自然消失。
            // elevation 必须**保留**：它决定绘制顺序，撤了之后
            // SwipeRefreshLayout（自带 elevation）会把标题栏整条压在下面，
            // 车名和图标就全被滚过来的内容盖住了。
            if (v.background != null) runCatching { v.background = null }
            val z = dp(12f, v.context)
            if (v.elevation != z) runCatching { v.elevation = z }
            // ===== 2.13.6：标题栏跟着内容一起滚走 =====
            //
            // 用户的原话：「能不能把状态栏固定住，往下滑不会固定在屏幕顶」
            // （选项选的是「跟着内容一起滚走」）。
            //
            // 原来标题栏是 `stateRootView` 的**固定浮层**（和 ScrollView 平级），
            // 而它是全透明的 —— 一旦往下滚，功能卡那排大圆按钮就从车名底下穿过去，
            // 车名、"···"、"🔔"、箱盖图标全叠在一起，糊成一团。
            //
            // 改法不是每帧算 offset，而是**把它重挂进滚动内容**（和 [NineHeadBlock]、
            // 蓝牙图标同一个 FrameLayout）。挂进去之后它天然是内容的一部分，
            // 滚动位移由 NestedScrollView 自己算，我们一行动画代码都不用写，
            // 也不会有「跟手不同步」的抖动。
            //
            // 为什么敢搬：这一页是叠层结构，内容里第一个子 `CarInfoAndStateLayout`
            // 本来就是从 y=0 开始铺的（它的顶部氛围层已被隐藏），
            // 标题栏压上去正好盖住 0..344 这段空白，静止时画面**一像素都不变**。
            runCatching { reparentTitleToContent(v) }
            // 标题栏里的三块元素也要重排（车名靠左、蓝牙挪到右上角）
            runCatching { layoutTitleRow(v) }
            return
        }

        // 车况根容器：透明，让页面白底透上来（必须先于卡片规则）
        if (cls.endsWith("CarInfoAndStateLayout")) {
            // ===== 2.21.8 蓝色大图遮罩根因 =====
            //
            // 这层的背景是宿主自己的品牌淡蓝渐变 GradientDrawable（2668px 高，
            // 也就是整块「大数字+车模」区域）。2.10.0 起我们用 markOnce 只在第一次
            // 把它刷成透明，以为万事大吉。但宿主在**切页回来 / 数据刷新 / 下拉刷新**
            // 时会把这个 background 重新 set 回那块蓝渐变 —— markOnce 已经消费过，
            // 不会再清；而这一层的 translationZ 被我们抬到 6dp（为了功能卡压过车模），
            // 于是整块蓝渐变直接把标题栏、大数字、车模、地图卡全盖住，
            // 表现为「一大张蓝色图片遮住大半个页面」（实测 12:52 / 12:58 复现）。
            //
            // 修法：不再依赖一次性的 markOnce，改为**每帧纠偏**（见
            // [enforceVehicleLayers] 里的 vCarInfo）＋这里每次走到都清一次；
            // 用 background = null 而不是透明色：既彻底不画，也不留 outline。
            vCarInfo = java.lang.ref.WeakReference(v)
            if (v.background != null) runCatching { v.background = null }
            // 九号版式「数据在上 / 车模居中 / 功能入口在下」需要更多纵向空间：
            // 原来的 1884px 装不下下移后的功能卡（480dp + 122dp = 2408px），加到 667dp。
            // 它是 FrameLayout 里靠 margin 独立定位的一层，改高度不会推动下面任何东西。
            runCatching {
                val lp = v.layoutParams
                val h = dp(667f, v.context).toInt()   // 2668px @density 4
                if (lp != null && lp.height != h) {
                    lp.height = h
                    v.layoutParams = lp
                }
                // 功能卡下移后会压到车模上，而车模是 FrameLayout 里更靠后的兄弟、
                // 天然画在上层。把整个 CarInfoAndStateLayout 抬高一层解决 ——
                // 子级的 translationZ 跨不到兄弟容器上去。
                val z = dp(6f, v.context)
                if (v.translationZ != z) v.translationZ = z
            }
            return
        }

        if (cls.endsWith("NiuStateCardContainerLayout")) {
            if (markOnce(v, "clear")) v.setBackgroundColor(Color.TRANSPARENT)
            return
        }

        // ===== 2.22.3 车库页：保留原版黑色卡片，只去掉白色遮盖 =====
        //
        // 2.22.2 把 GarageBgView（深色卡片底图，带圆环装饰）/ TrapezoidView（卡片
        // 斜切底）也隐藏了，结果原版那张黑色卡片整个消失、页面只剩一片淡蓝 ——
        // 用户明确要求「别把车库原来的那张黑色卡片也去掉」。
        // 原版车库卡片本来就是深色的（深灰底 + 斜切下沿 + 车模），白色遮盖来自
        // 模块自己的通用规则（标题栏被刷白、中性灰被刷白、圆角背景被动过）。
        // 所以这里不再隐藏任何宿主视图，只是**让它们原样保留**、跳过模块的刷白规则：
        //   GarageBgView / TrapezoidView / GarageItemView → 不动背景与可见性
        //   titleLayout（卡片内）→ 不套白底标题栏
        if (cls.endsWith("GarageBgView") || cls.endsWith("GarageItemView") ||
            cls.endsWith("TrapezoidView") || idName == "garageBg" ||
            idName == "garageItemView" || idName == "bottomTrapezoid"
        ) {
            if (markOnce(v, "garage-keep")) {
                val b = v.background
                val gd = b as? GradientDrawable
                Kit.log(
                    "[garage] ${cls} id=$idName vis=${v.visibility} ${v.width}x${v.height}@${v.left},${v.top}" +
                        " bg=${b?.javaClass?.simpleName}" +
                        " colors=${gd?.colors?.joinToString(",") { Integer.toHexString(it) }}" +
                        " solid=${gd?.color?.defaultColor?.let { Integer.toHexString(it) }}" +
                        " alpha=${b?.alpha} radius=${gd?.cornerRadius}"
                )
            }
            return
        }
        if (idName == "titleLayout" &&
            v.parent?.javaClass?.name?.endsWith("GarageItemView") == true
        ) {
            // 卡片顶部标题区保持宿主原始样式（不套白色标题栏）
            if (markOnce(v, "garage-title")) {
                val b = v.background
                Kit.log("[garage] titleLayout bg=${b?.javaClass?.simpleName} vis=${v.visibility}")
            }
            return
        }

        // 2) 通用标题栏：九号的标题栏是白底、无阴影，与内容同色（靠 1dp 细分隔线断开）。
        //    小牛的标题栏底色是 #F2F4F7，跟内容一样灰 —— 这就是「子页面没变化」的主因。
        if (cls.endsWith("BaseTitleBarV2") ||
            idName == "base_titleBarLayout" || idName == "titleLayout" || idName == "parentLayout"
        ) {
            if (markOnce(v, "titlebar")) {
                v.background = titleBarDrawable(v.context)
                v.elevation = 0f
                statTitle++
            }
            return
        }

        // 3) 卡片：九号的卡片是纯白、16dp 圆角、无描边、无投影
        if (cls.startsWith(NineTokens.CARD_CLASS_PREFIX) || cls.contains("NiuStateCard")) {
            if (markOnce(v, "card")) {
                v.background = cardDrawable(v.context)
                v.elevation = 0f
                statCard++
            }
            return
        }

        // 底栏页签：字号/文案/颜色
        if (cls == NineTokens.CLS_BOTTOM_ITEM || (v is TextView && insideBottomBar(v))) {
            applyDockLabel(v)
            return
        }

        // 兜底 1：中性浅灰底一律刷白（小牛的浅灰来自好几个不同资源，逐个列会漏）
        runCatching { whitenIfNeutralGrey(v) }

        // 兜底 2：圆角抬到九号的 16dp 档，顺手把投影压平
        runCatching { liftRadius(v) }
    }

    /**
     * 地图降饱和：饱和度压到 0.35，亮度略微提一点。
     *
     * 为什么是 0.35 而不是灰度：完全去色会让「江河湖泊 / 绿地 / 主干道」全部糊成
     * 一样的灰，地图就失去了可读性 —— 用户是拿它找车的。留三成彩度，
     * 既能和中性配色共处，又还认得出哪里是水。
     */
    private fun desaturate(v: View) {
        if (android.os.Build.VERSION.SDK_INT < 31) return
        val sat = 0.35f
        val m = android.graphics.ColorMatrix().apply { setSaturation(sat) }
        // 轻微提亮：降饱和会让整块变暗一档，不补的话地图比卡片明显发灰
        val lum = android.graphics.ColorMatrix().apply {
            setScale(1.04f, 1.04f, 1.04f, 1f)
        }
        m.postConcat(lum)
        val filter = android.graphics.ColorMatrixColorFilter(m)
        v.setRenderEffect(android.graphics.RenderEffect.createColorFilterEffect(filter))
    }

    /**
     * 把一整棵子树的绘制结果**染成同一个颜色**，同时保留原来的 alpha 蒙版。
     *
     * `PorterDuff.Mode.SRC_IN` 的语义就是「用源色填、用目标 alpha 裁剪」：
     * 画上去的每个像素都变成 [color]，但透明度还是它自己算出来的那个 ——
     * 所以一簇带柔边、带淡出的小圆点，染完仍然是一簇带柔边的小圆点，只是换了颜色。
     *
     * RenderEffect 挂在 RenderNode 的输出上，所以对 `onDraw` 里自绘的、拿不到
     * Paint 的加固 View 一样有效（API 31+；这台机器是 Android 15）。
     */
    private fun tintSolid(v: View, color: Int) {
        if (android.os.Build.VERSION.SDK_INT < 31) return
        val filter = android.graphics.PorterDuffColorFilter(color, android.graphics.PorterDuff.Mode.SRC_IN)
        v.setRenderEffect(android.graphics.RenderEffect.createColorFilterEffect(filter))
    }

    /**
     * 车模居中（2.11.0）。
     *
     * 宿主是把车模当「地图上的一个 Marker」摆的：1040x1040、y=752、整体靠画面右侧，
     * 底部正好压在地图卡片的下沿。地图一去掉，这个位置就失去了全部参照物 ——
     * 它既不居中，也看不出是刻意偏置，读起来就是「图没对齐」。
     *
     * **只动 translation，不改 LayoutParams。**
     * 本方法是在 layout 之后被调用的，改 LayoutParams 会 requestLayout，
     * 也就是在 layout 回调里再触发一次 layout —— 运气好是每帧重排，
     * 运气不好就是 StackOverflow。translation 只影响绘制阶段，
     * 宿主下次 layout 会把它重置成 0，我们再写一次，最坏只是闪一帧。
     *
     * 水平用 `(父宽 - 自身宽) / 2` 现算，不写死像素值：
     * 这一页在折叠屏/平板上宽度会变，写死就废了。
     */
    private fun centerCarModel(v: View) {
        val p = v.parent as? View ?: return
        if (p.width <= 0 || v.width <= 0) return
        val dx = (p.width - v.width) / 2f - v.left
        if (kotlin.math.abs(v.translationX - dx) > 0.5f) runCatching { v.translationX = dx }
        // 垂直：九号的版式是「数据块 → 车模 → 功能入口」，车模顶在电池下面一点，
        // 给下面的功能卡（1440..1928）让出空间。用 placeAt 对齐绝对坐标，
        // 不写死 translationY —— 父容器高度一改，原始 top 就全变了。
        placeAt(v, dp(CAR_TOP_DP, v.context))
    }

    /**
     * 主按钮配色：换成九号的深炭灰。
     *
     * 宿主的背景是 `MaterialShapeDrawable`（Material Components 的 shape drawable），
     * 直接用 `Drawable.setTint` 不行 —— 它只会给绘制结果叠一层色，
     * 而 MaterialShapeDrawable 还会拿自己的 fillColor 去处理阴影/描边，
     * 结果是「外圈红、里面灰」这种半改不改的样子。
     * 所以优先走它自己的 `setFillColor(ColorStateList)`，失败再退回 tint。
     */
    /**
     * 主按钮去彩：把红按钮压成炭灰。
     *
     * 为什么不直接 `setFillColor` —— 见调用点的注释，那个红圆是这个 View 自己画的，
     * 背景 drawable 的 fillColor 是 null。
     *
     * 矩阵顺序有讲究：**先饱和度为 0，再缩放亮度**。
     * 反过来的话，缩放会先作用在红色通道上，得到的灰会偏色。
     *
     * 亮/暗两套的亮度系数是反的，这不是笔误：
     *  - 亮色里按钮要**比页面暗**，深灰压在浅底上才是「主按钮」；
     *  - 暗色里按钮必须**比卡片亮**，因为卡片已经是 #1B1F26 了，
     *    再压暗就整块糊进卡片里（第一版 0.90 就是这样，实机上按钮直接消失）。
     */
    private fun mutePrimary(v: View) {
        if (android.os.Build.VERSION.SDK_INT < 31) return
        val night = Skin.isNight(v.context)
        val m = android.graphics.ColorMatrix().apply { setSaturation(0f) }
        val k = if (night) 1.35f else 0.90f
        val dim = android.graphics.ColorMatrix().apply { setScale(k, k, k, 1f) }
        m.postConcat(dim)
        v.setRenderEffect(
            android.graphics.RenderEffect.createColorFilterEffect(
                android.graphics.ColorMatrixColorFilter(m)
            )
        )
        Kit.log("[go] 投屏按钮已去彩 night=$night k=$k")
    }

    /** 内缩分隔线：一条 16dp 左右留白的 1px 淡线，替代小牛的通栏灰线。 */
    private fun insetLine(ctx: Context): android.graphics.drawable.Drawable {
        val inset = dp(16f, ctx).toInt()
        return android.graphics.drawable.InsetDrawable(
            ColorDrawable(Skin.line(Skin.isNight(ctx))), inset, 0, inset, 0
        )
    }

    /** 标题栏：与页面同色 + 底部 1dp 极淡分隔（用 layer-list 手工拼，避免依赖 Nine-patch）。 */
    private fun titleBarDrawable(ctx: Context): android.graphics.drawable.Drawable {
        val night = Skin.isNight(ctx)
        val line = ColorDrawable(Skin.line(night))
        return android.graphics.drawable.LayerDrawable(
            arrayOf(ColorDrawable(Skin.page(night)), line)
        ).apply {
            setLayerHeight(1, dp(1f, ctx).toInt().coerceAtLeast(1))
            setLayerGravity(1, android.view.Gravity.BOTTOM)
        }
    }

    /**
     * 把「10dp 圆角」的圆角提升到九号的 16dp。
     *
     * 为什么在 View 层做，而不是 hook `GradientDrawable.setCornerRadius`：
     *  XML 里的 `<corners android:radius="10dp"/>` **不经** setCornerRadius，
     *  是直接写进 GradientDrawable 内部的 GradientState 的，所以 hook 那个方法会漏掉绝大多数卡片。
     *  而 `getCornerRadius()` 无论来源都读得到 —— 从已生效的 Drawable 反读、再写回，
     *  才是唯一不依赖「宿主怎么写」的做法。
     *
     * 1.0.6 补一条：`<corners>` 若写成四个角单独指定（`topLeftRadius` 等），
     * `getCornerRadius()` 返回 0，而 `getCornerRadii()` 才有值 —— 1.0.5 因此漏掉了
     * 大量卡片（主页面 `抬圆角=0` 就是这个原因）。
     */
    private fun liftRadius(v: View) {
        if (!Config.radiusLift) return
        val gd = v.background as? GradientDrawable ?: return
        val d = v.resources.displayMetrics.density
        val target = NineTokens.CARD_RADIUS_DP * d

        val cur = runCatching { gd.cornerRadius }.getOrDefault(0f)
        if (cur > 0f) {
            // 只认「≈10dp」这一档，其它圆角（按钮胶囊、头像圆）保持原样
            if (kotlin.math.abs(cur / d - NineTokens.NIU_CARD_RADIUS_DP) > 1.6f) return
            runCatching {
                gd.mutate()
                gd.cornerRadius = target
                v.background = gd
                if (v.elevation > 0f) v.elevation = 0f
                if (markOnce(v, "radius")) statRadius++
            }
            return
        }

        // 四角独立写法：整体接近 10dp 才抬
        val radii = runCatching { gd.cornerRadii }.getOrNull() ?: return
        if (radii.size != 8) return
        val avg = radii.sum() / 8f
        if (avg <= 0f) return
        if (kotlin.math.abs(avg / d - NineTokens.NIU_CARD_RADIUS_DP) > 1.6f) return
        runCatching {
            gd.mutate()
            gd.cornerRadii = FloatArray(8) { target }
            v.background = gd
            if (v.elevation > 0f) v.elevation = 0f
            if (markOnce(v, "radius")) statRadius++
        }
    }

    private var statCard = 0
    private var statRadius = 0
    private var statGrey = 0
    private var statTitle = 0

    private fun countViews(v: View): Int {
        var n = 1
        if (v is ViewGroup) for (i in 0 until v.childCount) n += countViews(v.getChildAt(i))
        return n
    }

    /**
     * 同一个 View 同一种处理只做一次。
     *
     * 为什么必须记：`OnGlobalLayout` 在滚动时触发非常频繁，而每 400ms 一次的全树遍历
     * 如果每次都新建 GradientDrawable、每次都 setBackgroundColor，会造成持续 GC 抖动 ——
     * 在一个被加固壳盯着的进程里，卡顿比「少改一点」更危险。
     */
    private val marked = WeakHashMap<View, String>()

    private fun markOnce(v: View, kind: String): Boolean {
        if (marked[v] == kind) return false
        marked[v] = kind
        return true
    }

    /**
     * 只改「中性浅灰」的纯色底：R≈G≈B 且落在 0xD8..0xFE。
     * 这类颜色在九号那边一律是白底或分割线；改成白底不会破坏信息层级。
     * 刻意跳过可点击的非容器 View（按钮）和有文字的 TextView —— 那些灰底往往是有意的。
     */
    private fun whitenIfNeutralGrey(v: View) {
        if (v.isClickable && v !is ViewGroup) return
        if (v is TextView && !v.text.isNullOrEmpty()) return
        val bg = v.background as? ColorDrawable ?: return
        if (isNeutralLightGrey(bg.color)) {
            // 暗色下不能刷白：这条兜底本来是「浅灰 → 白」，
            // 但暗色页面上的浅灰往往是宿主自己算出来的对比色，刷白会立刻破一屏。
            v.setBackgroundColor(Skin.page(Skin.isNight(v.context)))
            statGrey++
        }
    }

    private fun isNeutralLightGrey(c: Int): Boolean {
        val a = (c ushr 24) and 0xFF
        if (a != 0xFF) return false
        val r = (c shr 16) and 0xFF
        val g = (c shr 8) and 0xFF
        val b = c and 0xFF
        if (kotlin.math.abs(r - g) > 6 || kotlin.math.abs(g - b) > 6) return false
        return r in 0xD8..0xFE
    }

    private fun insideBottomBar(v: View): Boolean {
        var p: android.view.ViewParent? = v.parent
        var guard = 0
        while (p is ViewGroup && guard++ < 4) {
            val n = p.javaClass.name
            if (n == NineTokens.CLS_BOTTOM_BAR || (n.contains("Bottom") && n.contains("Bar"))) return true
            p = p.parent
        }
        return false
    }

    /**
     * 页签的文字样式。
     *
     * ===== 2.4.0：文字颜色必须由我们完全接管 =====
     *
     * 2.3.0 的写法是「只有当前颜色是某个已知灰色时才改」—— 出发点是不硬插宿主的
     * selector。但这个前提在子胶囊上线之后就不成立了：
     *
     *  宿主表达「选中」的方式很可能是**浅色/白色文字 + 一块深色胶囊底**。
     *  2.3.0 为了给子胶囊让位，把那个底清掉了（`TabRow.clearHighlight`），
     *  于是白字落在了白底上 —— 用户看到的就是「标签的字体不见了」。
     *
     * 所以这里不再试探，直接按选中态给两档固定颜色：选中 `#111`、未选中 `#676B70`。
     * 宿主每 400ms 一次的全树刷新会把颜色装回去，我们每轮再装回来（同一处代价）。
     *
     * 顺带一个保险：万一宿主根本不用 `isSelected`（`syncSelection` 会返回 -1），
     * 四个页签会**全部**落到次要色 —— 依然是可见的，只是没有强调。
     * 「颜色不对」比「字看不见」好得多。
     */
    private fun applyDockLabel(v: View, selectedHint: Boolean? = null) {
        val tv = v as? TextView ?: return
        val on = selectedHint ?: v.isSelected
        // 必须在下面 setTextColor 之前抓：抓晚了拿到的就是我们自己写的颜色
        runCatching { hostLabelColor(tv) }
        runCatching {
            /*
             * ===== 2.18.1：页签背景必须清空 —— 那条「横线」的真凶 =====
             *
             * 视图树实测：`BottomBarTextView` 四个页签都挂着 `bg=StateListDrawable`。
             * 这个 StateListDrawable 在**每个页签的顶部**画了 1.5dp（6px）的描边，
             * 四个页签首尾相接（各 320px，从 x=80 排到 x=1360），拼起来就是
             * **一条横贯整条底栏、颜色恒定为 (250,251,254) 的直线**。
             *
             * 为什么推翻重写 onDraw 也没用：它是**底栏的孩子**，z 序在玻璃之上，
             * 玻璃每帧都算得再漂亮，也被这 6 行像素压在下面。之前用
             * `Flags.on("notabbg")` 开关来控制，而 flags.txt 是空的 —— 等于从来没生效过。
             *
             * 玻璃底栏有它自己的边界（上缘高光 + 下缘压暗），根本不需要页签再画边框；
             * 选中态也由 [DockDropletView] 负责。所以这里无条件清掉，并且**每轮布局都清**
             * （宿主切页签时会重新 inflate 页签，只在首次清是清不干净的）。
             */
            if (tv.background != null) tv.background = null

            // 九号的页签文字更小更淡
            tv.setTextSize(TypedValue.COMPLEX_UNIT_SP, 10f)

            // 文字一旦不可见，用户会直接说「字体不见了」——这个代价太难看，
            // 所以这里宁可无条件覆盖，不做任何试探。
            //
            // 2.7.0：颜色必须按明暗分档。之前这里写死 `#111 / #676B70`，
            // 暗色下宿主把字刷成白色，我们下一轮又刷回深色 —— 深字落在深色玻璃上，
            // 一样是「字不见了」，只是方向相反。
            // 2.18.5：新参考包「酷安液态玻璃底栏」定稿 —— 浅色下选中态文字/图标都改黑
            // `#111111`、未选中 `#55555C`（渲染定稿 final_cmp.png 同色）。
            // 深色下仍按明暗分档，避免黑字落在暗玻璃上。
            val night = Skin.dockNight()
            val want = if (night) {
                if (on) Skin.textPrimary(true) else Skin.textSecondary(true)
            } else {
                if (on) 0xFF111111.toInt() else 0xFF55555C.toInt()
            }
            if (tv.currentTextColor != want) tv.setTextColor(want)
            if (tv.alpha < 1f) tv.alpha = 1f

            // 文案对齐九号（车况/社区/牛市 → 设备/圈子/发现）
            if (Config.renameTabs) {
                val t = tv.text?.toString() ?: return@runCatching
                NineTokens.TAB_TEXT_RENAME[t]?.let { tv.text = it }
            }
        }
    }

    private fun cardDrawable(ctx: Context?): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        cornerRadius = dp(NineTokens.CARD_RADIUS_DP, ctx)
        setColor(Skin.card(Skin.isNight(ctx)))
    }

    // ------------------------------------------------------------ 布局监听

    private fun watchLayout(act: Activity, root: ViewGroup) {
        runCatching {
            root.viewTreeObserver.addOnGlobalLayoutListener(object : ViewTreeObserver.OnGlobalLayoutListener {
                private var last = 0L
                override fun onGlobalLayout() {
                    val now = System.currentTimeMillis()
                    if (now - last < 400) return   // 防抖，避免拖慢宿主
                    last = now
                    if (!root.isAttachedToWindow) {
                        runCatching { root.viewTreeObserver.removeOnGlobalLayoutListener(this) }
                        return
                    }
                    runCatching { walk(root) }
                    runCatching { attachDock(act) }
                    // 审计必须在 walk/attachDock 之后 —— 要看的是「我们处理完」的最终状态，
                    // 否则会把自己还没刷的原始样式当成宿主的本来面目记下来
                    runCatching { UiAudit.maybeDump(root) }
                }
            })

            // ===== 绘制前纠偏（2.12.1）=====
            //
            // 用户报的是「页面往下滑的时候，头顶就不是透明的了」。
            //
            // 根因：**滚动不触发布局**。宿主的滚动逻辑在 `onScrollChanged` 里直接把
            // 标题栏和顶部氛围层的背景改回自己的配色（标题栏 #F2F6FD、氛围层蓝紫渐变），
            // 而我们的 `walk()` 挂在 `OnGlobalLayout` 上 —— 手指一滑，一次都不跑，
            // 改一次就被改回去一次，屏幕上看到的就是「一滑头顶就不透明了」。
            //
            // 修法：`OnPreDrawListener`，每帧绘制前比对一次 background 的对象身份，
            // 不对就换回来。只查两个 View、只做 identity 比较，开销可以忽略；
            // 改对了之后条件不成立，也不会每帧都写背景引发无谓重绘。
            root.viewTreeObserver.addOnPreDrawListener(object : android.view.ViewTreeObserver.OnPreDrawListener {
                override fun onPreDraw(): Boolean {
                    runCatching { enforceVehicleLayers(root) }
                    // 临时诊断（flags: probe=1）：把「落在顶部 200px 内、且可见」的
                    // View 连同背景类型打进日志 —— 用来找那层盖住状态栏的淡蓝是谁画的。
                    if (Flags.on("probe")) {
                        val now = android.os.SystemClock.elapsedRealtime()
                        if (now - lastProbe > 2500) {
                            lastProbe = now
                            runCatching { probeTop(root) }
                        }
                    }
                    return true
                }
            })
        }.onFailure { Kit.log("[theme] watchLayout 失败", it) }
    }

    /** 车况页的 CarInfoAndStateLayout：宿主会把品牌蓝渐变重新 set 回来（2.21.8）。 */
    private var vCarInfo: java.lang.ref.WeakReference<View>? = null

    /** 兜底扫描的节流时间戳（仅当 vCarInfo 失效时每秒扫一次）。 */
    private var lastCarInfoScan = 0L

    /** 按类名在窗口树里找当前的车况内容容器（仅供 [enforceVehicleLayers] 兜底）。 */
    private fun findCarInfo(v: View): View? {
        if (v.javaClass.name.endsWith("CarInfoAndStateLayout")) return v
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val c = v.getChildAt(i) ?: continue
                findCarInfo(c)?.let { return it }
            }
        }
        return null
    }

    /** 标题栏、顶部氛围层、页面根的弱引用 —— 见 [enforceVehicleLayers]。 */
    private var vTitleBar: java.lang.ref.WeakReference<View>? = null
    private var vTopBg: java.lang.ref.WeakReference<View>? = null
    private var vStateRoot: java.lang.ref.WeakReference<View>? = null

    /**
     * 把 View 的**绘制位置**对齐到父容器内的某个绝对 top（px）。
     *
     * 为什么不用写死的 `translationY`：这一页的父容器是宿主自定义的 ViewGroup，
     * 它按自己的比例排子 View —— 我们改一次父容器高度，所有子 View 的原始 `top`
     * 就全变了（实测跑偏 175px），写死的位移量立刻失效。
     *
     * 这里每次都读当前真实位置再补差值，所以宿主要怎么排都无所谓，最后一定落到目标。
     * 只在绘制阶段移动（translation），不触发 requestLayout。
     */
    private fun placeAt(v: View, targetTopPx: Float) {
        val cur = v.top + v.translationY
        val dy = targetTopPx - cur
        if (kotlin.math.abs(dy) > 0.5f) runCatching { v.translationY = v.translationY + dy }
    }

    /**
     * 把蓝牙状态图标从标题栏搬进滚动内容里。
     *
     * 只是换个爹：图标本身还是宿主的那个 View，它自己的点击、蓝牙连接状态、
     * 淡入淡出动画全都照旧 —— 宿主拿到的是同一个实例引用，不会因为换父容器就失效。
     */
    private fun reparentBle(ble: View, host: ViewGroup) {
        if (host.width <= 0) return
        val ctx = ble.context
        val w = if (ble.width > 0) ble.width else dp(28f, ctx).toInt()
        val h = if (ble.height > 0) ble.height else dp(28f, ctx).toInt()
        ble.translationX = 0f
        ble.translationY = 0f
        (ble.parent as? ViewGroup)?.removeView(ble)
        val lp = FrameLayout.LayoutParams(w, h)
        lp.leftMargin = host.width - dp(12f, ctx).toInt() - w
        lp.topMargin = dp(99f, ctx).toInt()
        host.addView(ble, lp)
    }

    /** 标题栏当前铺的是哪种底（`solid<night>`），明暗切换时要重铺。 */
    private val titleBgKey = java.util.WeakHashMap<View, String>()

    /**
     * 车况标题栏内的元素重排（2.13.2）。
     *
     * 小牛的原排布是「蓝牙图标 → 车名 → ……(右) → 管理 → 消息」：
     *
     * ```
     * [bt] 小牛 NL citi ▾                 [···] [🔔]
     * 80..192      224..620               1024..1184  1232..1392
     * ```
     *
     * 用户要的是「车名靠最左、蓝牙挪到右上角（正对左边那块电量）」：
     *
     * ```
     * 小牛 NL citi ▾            [···] [🔔] [bt]
     * 80..                    864..1024 1072..1232 1280..1392
     * ```
     *
     * 右侧那两个圆按钮是宿主自己的（点开设备管理 / 消息），不能移走也不能盖住，
     * 所以把整排往左让 40dp，蓝牙图标占最右边那一格 —— 右间距 12dp，
     * 和「消息」按钮原来的右边距完全一致。
     *
     * 只对这几个具名 id 生效，且**只在这个标题栏里**做（由调用点保证），
     * 车库/其它页面用的是另一套标题栏，不会被牵连。
     */
    /**
     * 把标题栏从 `stateRootView` 的**固定浮层**搬进滚动内容（2.13.6）。
     *
     * 搬完之后它就是内容的第一层：静止时压在原位（y=0..344），
     * 一滚动就跟着往上走 —— 这正是「跟着内容一起滚走」。
     *
     * 三个细节：
     *
     *  1. **高度照抄原来的 LayoutParams.height**（344px = 86dp）。不能用
     *     WRAP_CONTENT 重新量：它内部是 `paddingTop = 状态栏高度` 撑起来的，
     *     换了父容器、又赶上宿主改 padding，很容易量成另一个高度。
     *  2. 只在「还不在这个父容器里」时搬一次，之后每帧走到这里都是空转 ——
     *     `addView` 每帧来一次会引起无限 requestLayout。
     *  3. `vScrollHost` 是 [attachNineHead] 设的。标题栏在遍历顺序上排在
     *     ScrollView 之后，正常情况下已经设好了；万一这一帧还没设，
     *     就跳过，下一次布局（walk 每次布局都跑）再搬 —— 不能在这里
     *     自己去找 ScrollView，那会把「找容器」的逻辑复制成两份。
     */
    private fun reparentTitleToContent(bar: View) {
        val host = vScrollHost?.get() ?: return
        if (bar.parent === host) return
        if (host.width <= 0) return
        val h = bar.layoutParams?.height ?: dp(86f, bar.context).toInt()
        if (h <= 0) return
        (bar.parent as? ViewGroup)?.removeView(bar)
        val lp = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, h)
        lp.topMargin = 0
        host.addView(bar, lp)
        Kit.log("[title] 标题栏已搬进滚动内容 h=$h")
    }

    private fun layoutTitleRow(bar: View) {
        val g = bar as? ViewGroup ?: return
        if (g.width <= 0) return
        val leftPad = dp(20f, bar.context)
        for (i in 0 until g.childCount) {
            val c = g.getChildAt(i) ?: continue
            val id = runCatching { c.resources.getResourceEntryName(c.id) }.getOrNull() ?: continue
            when (id) {
                // 车名吃满左边：原来它左边留了 144px 给蓝牙图标
                "carNameTextView" -> placeAtX(c, leftPad)
                // 蓝牙 → **电量块的对面**：横向贴右边缘，纵向和「54」那一行齐平。
                // 用户特意澄清过：「不是状态栏的右边，是状态栏下面的右边」——
                // 也就是不要跟 ···/🔔 挤在同一行，而是下移到内容区右侧、正对着
                // 左边的电量百分比。
                //
                // ⚠️ 这里不能用 translationY 挪下去。标题栏只有 344px 高，
                // 目标 y=396 已经在它**外面**了：ViewGroup 默认 clipChildren，
                // 平移过去会被整块裁掉 —— 实机表现是图标凭空消失，
                // uiautomator 也抓不到（试过把 clipChildren/clipToPadding 都关掉，
                // 宿主的标题栏带 elevation，照样裁）。
                // 所以直接把图标**搬到滚动内容的 FrameLayout 里**，
                // 用 margin 定位，跟 [NineHeadBlock] 一个容器，天然不裁。
                "bleStateView" -> {
                    val host = vScrollHost?.get()
                    if (host != null && c.parent === g) runCatching { reparentBle(c, host) }
                }
                // 两个圆按钮回到宿主的原位（上一版为了给蓝牙腾位置让过 40dp）
                "deviceManagerIcon", "carMessageCountIv" -> {
                    if (kotlin.math.abs(c.translationX) > 0.5f) runCatching { c.translationX = 0f }
                }
            }
        }
    }

    /**
     * 把 View 的**绘制左边界**对齐到父容器内的某个绝对 x（px）。
     * 和 [placeAt] 是一对：一个管纵向，一个管横向，都是「读当前位置再补差值」，
     * 宿主怎么重排都不会失效。
     */
    private fun placeAtX(v: View, targetLeftPx: Float) {
        val cur = v.left + v.translationX
        val dx = targetLeftPx - cur
        if (kotlin.math.abs(dx) > 0.5f) runCatching { v.translationX = v.translationX + dx }
    }

    private var lastProbe = 0L

    /**
     * 诊断：列出所有落在屏幕顶部 200px 内的可见 View。
     *
     * 存在的唯一理由是「状态栏那一层淡蓝到底是谁画的」——
     * 我们把能想到的三层（标题栏、顶部氛围层、页面根）全改了还是蓝，
     * 说明它在更深的地方（DecorView 层级或系统 scrim），只能按坐标捞。
     */
    private fun probeTop(root: View) {
        val sb = StringBuilder("[probe] 顶部 200px 内的可见 View：\n")
        fun rec(v: View, d: Int) {
            if (d > 14) return
            val loc = IntArray(2)
            runCatching { v.getLocationOnScreen(loc) }
            if (v.isShown && v.height > 0 && loc[1] < 200) {
                sb.append("  ".repeat(d)).append(v.javaClass.simpleName)
                if (v.id != View.NO_ID) {
                    runCatching { v.resources.getResourceEntryName(v.id) }
                        .getOrNull()?.let { sb.append('#').append(it) }
                }
                sb.append(" y=").append(loc[1]).append(" h=").append(v.height)
                // padding 决定了 background 的 bounds —— 标题栏若带状态栏高度的
                // top padding，背景就画不到状态栏那一块。
                if (v.paddingTop != 0 || v.paddingBottom != 0) {
                    sb.append(" padT=").append(v.paddingTop).append(" padB=").append(v.paddingBottom)
                }
                val bg = v.background
                if (bg != null) {
                    sb.append(" bg=").append(bg.javaClass.simpleName)
                    if (bg is ColorDrawable) sb.append('(').append(String.format("%08X", bg.color)).append(')')
                    if (bg is android.graphics.drawable.GradientDrawable) {
                        val cs = bg.colors
                        sb.append(" colors=")
                        if (cs != null) sb.append(cs.joinToString(",") { String.format("%08X", it) }) else sb.append("null")
                        sb.append(" alpha=").append(bg.alpha).append(" orient=").append(bg.orientation)
                    }
                }
                if (v.translationZ != 0f) sb.append(" tz=").append(v.translationZ)
                if (v.visibility != View.VISIBLE) sb.append(" vis=").append(v.visibility)
                sb.append('\n')
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) rec(v.getChildAt(i), d + 1)
        }
        rec(root, 0)
        Kit.log(sb.toString())
    }

    /**
     * 把宿主在滚动时偷偷改回去的两层背景拉回来。
     *
     * 只处理车况页，其它页面的标题栏本来就该是宿主自己的颜色。
     */
    private fun enforceVehicleLayers(root: View? = null) {
        if (!Config.vehicleUi || Flags.on("novehicle")) return
        vTitleBar?.get()?.let { v ->
            // 宿主的滚动逻辑会把标题栏刷回自己的实色（#F2F6FD 一档）。
            // 2.13.2 起这里跟 [paintView] 保持同一套：**透明**（null 背景，
            // 不是透明色 —— 透明色仍有 outline，elevation 会继续投阴影）。
            if (v.background != null) runCatching { v.background = null }
            // 2.13.6：标题栏已经搬进滚动内容，位移交给 NestedScrollView。
            // 宿主那套「滚动时给标题栏加偏移/淡入」的逻辑如果还在跑，
            // 就会和滚动叠加成双倍位移（表现为标题比内容跑得快、提前消失）。
            // 所以每帧把偏移拉回 0、透明度拉回 1 —— 这条视图上只允许
            // 滚动这一个因素影响它的位置。
            if (kotlin.math.abs(v.translationY) > 0.01f) runCatching { v.translationY = 0f }
            if (v.alpha != 1f) runCatching { v.alpha = 1f }
        }
        // 滚动时才淡入的那层品牌淡蓝（标题栏的子 View），同样每帧压掉
        vTitleBarBg?.get()?.let { if (it.background != null) runCatching { it.background = null } }
        // 2.21.8：宿主在切页回来 / 刷新数据时会把 CarInfoAndStateLayout 的背景
        // 重新设回品牌蓝渐变；这层 z=6dp 会把它底下的整页内容全盖住。
        // 每帧检查，一旦被设回来立刻清掉（正常时 background 为 null，零开销）。
        //
        // 兜底：若切页导致车况页整棵重建、旧引用已 detach 而 vCarInfo 还是旧实例，
        // 这里（每秒最多一次）从当前窗口树里重新捞一次新实例 —— 只靠 OnGlobalLayout
        // 的 walk 更新引用的话，400ms 防抖可能把重建那次布局跳过，蓝渐变就会一直
        // 挂着直到用户再滑一下（离开顶部后被别的绘制盖住）。
        var ci = vCarInfo?.get()
        if (root != null && (ci == null || !ci.isAttachedToWindow)) {
            val now = android.os.SystemClock.uptimeMillis()
            if (now - lastCarInfoScan > 1000L) {
                lastCarInfoScan = now
                val found = runCatching { findCarInfo(root) }.getOrNull()
                if (found != null) {
                    ci = found
                    vCarInfo = java.lang.ref.WeakReference(found)
                }
            }
        }
        if (ci != null && ci.background != null) runCatching { ci.background = null }
        vTopBg?.get()?.let { v ->
            if (v.visibility != View.INVISIBLE) runCatching { v.visibility = View.INVISIBLE }
        }
        // 宿主那颗「投屏」按钮：必须每帧压成全透明（2.14.17）。
        // 它现在不是 GONE 而是 alpha=0（原因见 [paintView] 里那段），
        // 而宿主刷新数据时会把它刷回 alpha=1 —— 那就真在车模下面露出一块红方块了。
        // 那颗按钮搬进「投屏」那行之后，宿主偶尔会把它刷回 GONE / 半透明，
        // 一刷就连带整行的触摸一起失效，所以每帧拉回来。
        if (!Flags.on("gobtn")) vGoBtn?.get()?.let { v ->
            if (v.visibility != View.VISIBLE) runCatching { v.visibility = View.VISIBLE }
            if (v.alpha != 1f) runCatching { v.alpha = 1f }
        }
        // 这三块已经由 [NineHeadBlock] 接管（或者干脆不要了），但宿主会在
        // 每次刷新数据时把它们重新设回 VISIBLE —— 只靠 walk 里的那一次设置挡不住，
        // 表现为「电池绿胶囊、信号格突然又冒出来压在车模/续航上」。
        // 放进每帧的绘制前纠偏里，改回来一帧之内就压回去。
        vHeadMsg?.get()?.let { if (it.visibility != View.INVISIBLE) runCatching { it.visibility = View.INVISIBLE } }
        vHeadBat?.get()?.let { if (it.visibility != View.INVISIBLE) runCatching { it.visibility = View.INVISIBLE } }
        vGpsGsm?.get()?.let { if (it.visibility != View.INVISIBLE) runCatching { it.visibility = View.INVISIBLE } }
        // 充电粒子：宿主每次刷新车况都会把它重新设回 VISIBLE（它自己要用），
        // 每帧压一次，插上充电器那一刻也不会闪出来一下。
        enforceParticleOff()
        vStateRoot?.get()?.let { v ->
            // 宿主的滚动逻辑还会把这层页面底色刷成品牌淡蓝（#D9E7FA），
            // 标题栏一透明就直接露出来 —— 这才是「一滑头顶变蓝」的真正来源。
            val target = Skin.surface(Skin.isNight(v.context))
            val cur = (v.background as? ColorDrawable)?.color
            if (cur != target) runCatching { v.setBackgroundColor(target) }
        }
    }

    /**
     * 把车控区的 4 个按钮在卡片里**均分**开（2.13.1）。
     *
     * 小牛的结构是 `HorizontalScrollView → LinearLayout → 4 × FrameLayout(80dp)`。
     * 每个格子是写死的 80dp，4 个加起来 320dp = 1280px，而卡片内宽是 1312px ——
     * 于是整排**靠左挤着**，右边空出 148px，看起来就是「没对齐」。
     *
     * 改成按卡片内宽等分：1312 / 4 = 328px，四个格子刚好铺满，
     * 图标和文字本来就在各自格子正中，所以等分之后圆心间距自然一致。
     *
     * 为什么可以放心改格子宽度：`FrameLayout` 里的图标是居中、标签是满宽居中，
     * 两者都不依赖绝对坐标，格子变宽只会让它们跟着走。
     */
    private fun distributeCarCtrl(v: View) {
        val hsv = v as? android.widget.HorizontalScrollView ?: return
        val row = hsv.getChildAt(0) as? android.view.ViewGroup ?: return
        val n = row.childCount
        if (n == 0) return
        val inset = dp(16f, v.context).toInt()
        val cardW = v.width - inset * 2
        if (cardW <= 0) return
        // 左右补上和白卡一样的内缩：这一行是 HorizontalScrollView 的内容，
        // 默认从 x=0 开始排 —— 不补的话第一个图标会**压在卡片左边缘上**
        // （实测圆心 162、图标左沿 62，而白卡从 64 开始），右边却空出 68px。
        if (hsv.paddingLeft != inset || hsv.paddingRight != inset) {
            hsv.setPadding(inset, hsv.paddingTop, inset, hsv.paddingBottom)
        }
        // 只均分**可见**的格子。
        // 这行其实有 5 个子 View，第 5 个（「更多」一类）被宿主设成 GONE ——
        // 按 childCount 均分会算成 1312/5=262，4 个图标挤在左边、
        // 右边空出整整一格的宽度，比改之前还难看（2.13.0 实测就是这样）。
        val vis = (0 until n).map { row.getChildAt(it) }.filter { it != null && it.visibility == View.VISIBLE }
        if (vis.isEmpty()) return
        var marginSum = 0
        for (c in vis) {
            val lp = c!!.layoutParams as? android.view.ViewGroup.MarginLayoutParams ?: continue
            marginSum += lp.leftMargin + lp.rightMargin
        }
        val avail = cardW - marginSum
        if (avail <= 0) return
        val cell = avail / vis.size
        if (cell <= 0) return
        for ((i, c) in vis.withIndex()) {
            val lp = c!!.layoutParams ?: continue
            // 最后一个吃掉除不尽的余数，避免 4×328=1312 差几个像素又靠左
            val want = if (i == vis.size - 1) avail - cell * (vis.size - 1) else cell
            if (lp.width != want) {
                lp.width = want
                c.layoutParams = lp
            }
            // 标签的框高是写死的 40dp，而字只有 12dp —— 文字贴在框顶，
            // 底下白留 28dp。图标到底下标签那一整块就整体偏上，
            // 卡片下半截空一大片。把框收成 wrap，再整体下移 13dp 让它在卡里居中。
            val cc = c as? ViewGroup
            if (cc != null) {
                for (j in 0 until cc.childCount) {
                    val kid = cc.getChildAt(j)
                    if (kid !is TextView) continue
                    val klp = kid.layoutParams ?: continue
                    if (klp.height != ViewGroup.LayoutParams.WRAP_CONTENT) {
                        klp.height = ViewGroup.LayoutParams.WRAP_CONTENT
                        kid.layoutParams = klp
                    }
                }
            }
            val dy = dp(13f, v.context)
            if (kotlin.math.abs(c.translationY - dy) > 0.5f) c.translationY = dy
        }
        // 被隐藏的兄弟格子收成 0 宽，别在行尾留一段空白
        for (i in 0 until n) {
            val c = row.getChildAt(i) ?: continue
            if (c.visibility == View.VISIBLE) continue
            val lp = c.layoutParams ?: continue
            if (lp.width != 0) {
                lp.width = 0
                c.layoutParams = lp
            }
        }
    }

    // ------------------------------------------------------------------ 九号头部

    /** 「34km」那个 TextView 的外壳（保留数据绑定，只是看不见）。 */
    private var vHeadMsg: java.lang.ref.WeakReference<View>? = null

    /** 画绿环 + 「54%」的自绘 View，百分比从它的字段里读。 */
    private var vHeadBat: java.lang.ref.WeakReference<View>? = null

    /** 我们自己造的头部。 */
    private var vNineHead: java.lang.ref.WeakReference<NineHeadBlock>? = null

    /** 信号格（九号头部没有这一格）。 */
    private var vGpsGsm: java.lang.ref.WeakReference<View>? = null

    /** 标题栏那层「滚动时淡入的品牌淡蓝」。 */
    private var vTitleBarBg: java.lang.ref.WeakReference<View>? = null

    /** 滚动内容里那个普通 FrameLayout（车况页三大块的共同父级）。 */
    private var vScrollHost: java.lang.ref.WeakReference<ViewGroup>? = null

    /** 头部数据轮询是否已经在跑（见 [startHeadPoll]）。 */
    private var headPolling = false

    /** 车模背后那圈 1408x1408 的宿主光晕环（`bgring=1` 实验用）。 */
    private var vBgRing: java.lang.ref.WeakReference<View>? = null

    /** 充电时才会出现的绿粒子动画（我们把它染成九号蓝）。 */
    private var vChgParticle: java.lang.ref.WeakReference<View>? = null

    /** 下方并排的两张大卡（地图/位置 + 最近骑行/投屏）。 */
    private var vRideCards: java.lang.ref.WeakReference<RideCards>? = null

    /** 宿主那个真地图卡（`niuStateMapLayout`），搬完就只剩个空壳。 */
    private var vMapCard: java.lang.ref.WeakReference<View>? = null

    /**
     * 真正的地图本体（`TextureMapView`）。
     *
     * 必须单独记一份：搬进左卡之后就**不在** `niuStateMapLayout` 里了，
     * 再靠 `findMapBody(shell)` 是找不到的；而它是个 FrameLayout，
     * 按 `is TextureView` 也命不中。第一版快照因此一直没抓到图（日志一条都没有）。
     */
    private var vMapBody: java.lang.ref.WeakReference<View>? = null

    /** 宿主被隐藏的「投屏」按钮 —— 右下角那一行点击时转发给它。 */
    private var vGoBtn: java.lang.ref.WeakReference<View>? = null

    /** 宿主地图卡上的点击层（`mapCardMaskView`）—— 左卡上半点它进骑行页。 */
    private var vMapTap: java.lang.ref.WeakReference<View>? = null

    /** 宿主「骑行数据」那张卡（`NiuStateCardRidingDataView`）—— 右卡上半点它。 */
    private var vRidingTap: java.lang.ref.WeakReference<View>? = null

    /**
     * 把九号头部挂进滚动内容里，并刷新内容。
     *
     * 挂载点选的是「车模那个 FrameLayout 的父级」——也就是 ScrollView 里那个
     * 普通的 `FrameLayout`（车况页三个大块都是它的子）。为什么不用
     * `carInfoAndStateLayout`：那是宿主的自定义 ViewGroup，子 View 的位置由它自己
     * 按比例算，我们插进去的 View 不会被它排；而外层这个是标准的 `FrameLayout`，
     * 给个 `topMargin` 就能精确落位，而且**跟着内容一起滚动**
     * （挂 decorView 上就变成固定悬浮了，一滑就穿帮）。
     */
    private fun attachNineHead(anchor: View) {
        val msg = vHeadMsg?.get() ?: return
        val bat = vHeadBat?.get() ?: return
        val host = runCatching { (msg.parent as? View)?.parent as? ViewGroup }.getOrNull() ?: return

        vScrollHost = java.lang.ref.WeakReference(host)
        var blk = vNineHead?.get()
        if (blk == null || blk.parent !== host) {
            runCatching {
                val ctx = anchor.context
                blk = NineHeadBlock(ctx)
                val lp = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    ViewGroup.LayoutParams.WRAP_CONTENT,
                )
                lp.topMargin = dp(88f, ctx).toInt()
                lp.leftMargin = dp(18f, ctx).toInt()
                lp.rightMargin = dp(18f, ctx).toInt()
                host.addView(blk, lp)
                vNineHead = java.lang.ref.WeakReference(blk)
            }
        }
        refreshNineHead()
        startHeadPoll()
    }

    /**
     * 头部数据的**秒级轮询**。
     *
     * 为什么不能用「绘制前回调」来轮询（2.13.3 踩的坑）：
     * `OnPreDrawListener` 只有**有新帧要画**的时候才回调。而充电动画正是
     * 最需要轮询的场景 —— 用户插上充电器、车停在原地、什么都不碰，
     * 屏幕完全静止，一帧都不产生，回调就永远不触发。
     * 结果是一个死循环：没帧 → 不轮询 → 不知道在充电 → 不起动画 → 还是没帧。
     * 实测就是这个现象：亮色下刚好宿主自己还在飘粒子（有帧）所以能出来，
     * 暗色下粒子淡了/没飘，胶囊就再也不出现。
     *
     * 换成 Handler 自循环就完全独立于绘制：只要这块头部还挂在树上，
     * 每秒问一次宿主「电量多少、在充电吗」。1s 的延迟肉眼等同于「立刻」，
     * 而每秒两次反射的开销可以忽略。
     *
     * 停止条件只看 `parent == null`：页面被销毁、切走、重建时，
     * 我们挂上去的那块会先从父容器摘掉，下一拍就自己停。
     */
    private fun startHeadPoll() {
        if (headPolling) return
        headPolling = true
        Kit.log("[poll] 启动")
        val h = Handler(Looper.getMainLooper())
        val tick = object : Runnable {
            override fun run() {
                val blk = vNineHead?.get()
                if (blk == null || blk.parent == null) {
                    Kit.log("[poll] 停止 blk=${blk != null} parent=${blk?.parent != null}")
                    headPolling = false
                    return
                }
                runCatching { enforceParticleOff() }
                runCatching { refreshNineHead() }
                // 两栏卡的数据也按秒刷（地址/最近骑行都是宿主异步更新的）
                runCatching { vRideCards?.get()?.let { c -> bindRideCards(c) } }
                // 地图搬家也按秒盯：一是首次搬的时候 mapBox 可能还没 layout（宽 0 直接返回），
                // 二是宿主每次刷新都会把它的可见性按回去，得有人一直按回来。
                runCatching { vMapCard?.get()?.let { reparentMapIntoCard(it) } }
                // 投屏按钮每秒兜一次：宿主刷新时偶尔会把它从我们那行里摘回去
                runCatching {
                    vRideCards?.get()?.let { c ->
                        vGoBtn?.get()?.let { c.adoptCastButton(it) }
                    }
                }
                runCatching { diagMap() }
                h.postDelayed(this, 1000L)
            }
        }
        h.postDelayed(tick, 1000L)
    }

    /**
     * 把宿主的实时数据搬进 [NineHeadBlock]。
     *
     * 两个字段都靠反射读（加固包里名字全是单字母）：
     *  - 电量百分比：`k`
     *  - 是否在充电：`a`
     *
     * 单独拆成函数，是因为它有两个调用点：`attachNineHead`（挂载/遍历时）
     * 和 [enforceVehicleLayers] 里的**秒级轮询**。为什么要轮询 ——
     * 宿主更新电量、充电状态时只改字段 + `invalidate()`，**不触发布局**，
     * 我们挂在 `OnGlobalLayout` 上的 `walk` 就完全不会跑。实测就是
     * 「插上充电器好几秒了，头部的胶囊还是不出来，手指碰一下屏幕才出来」。
     */
    private fun refreshNineHead() {
        val blk = vNineHead?.get() ?: return
        val msg = vHeadMsg?.get() ?: return
        val bat = vHeadBat?.get() ?: return
        if (blk.parent == null) return
        val (range, unit) = rangePair(msg)
        val charge = readCharge(bat)
        if (Flags.on("chgdebug")) {
            Kit.log("[chg] raw=${charge.raw} -> charging=${charge.charging} remain=${charge.remainText}")
        }
        val percent = readBatteryPercent(bat)
        runCatching {
            blk.render(
                percent,
                range,
                unit,
                Skin.isNight(blk.context),
                charge.charging,
                charge.remainText,
            )
        }
        // 顺手喂给流体云：这里已经是**真机验证过的**数据了，不再另开一条猜测链路。
        // 放在 render 之后而不是之前 —— 头部显示永远优先，通知晚一帧无所谓。
        runCatching {
            com.niunine.theme.fc.FcEngine.publish(
                battery = percent,
                rangeKm = range.toFloatOrNull()?.toInt(),
                charging = charge.charging,
                minutes = charge.minutes,
            )
        }
    }

    /** 充电三件套：原始串、"在不在充"、格式化后的剩余时长。 */
    private class ChargeState(
        val raw: String,
        val charging: Boolean,
        val remainText: String?,
        /** 距充满还有多少分钟，给流体云用（`remainText` 是给人看的，这个是给机器算的）。 */
        val minutes: Int? = null,
    )

    /**
     * 把宿主那圈充电粒子按回不可见（2.13.4 起默认去掉）。
     *
     * 宿主每次刷新车况都会重新把它设成 VISIBLE，所以不能只在 `paintView` 里设一次。
     * 两个地方都压：`enforceVehicleLayers` 每帧（有帧的时候最及时）+
     * 头部轮询每秒（画面静止、没有帧的时候兜底）。
     * `particleon=1` 是留给以后想看时的开关，那时不压。
     */
    private fun enforceParticleOff() {
        if (Flags.on("particleon")) return
        vChgParticle?.get()?.let { if (it.visibility != View.INVISIBLE) runCatching { it.visibility = View.INVISIBLE } }
    }    /**
     * 读充电状态 + 剩余时间。
     *
     * `CarStateBatteryChargeView2.o` 这个 String 字段就是剩余时长，格式 `-HH:MM`，
     * 充电时才有值、不充电时是空串。实测两次取样能和电池详情页对上：
     * `o="-04:06"` ↔ 页面「剩余时间大约4小时6分钟」，`o="-03:42"` ↔ 「3小时42分钟」。
     * （前面那个负号不是「已过去」的意思，就是个倒计时的符号位，显示时丢掉。）
     *
     * 顺便：这个字段也是**判「在不在充电」最干净的信号**。
     * 之前用过 `a:boolean`，被坑了一次 —— 它其实跟着**蓝牙连接**走，
     * 冷启动没连蓝牙时是 false，可车正在充电。而 `o` 只在充电时有值，
     * 语义还被电池页交叉验证过，比布尔位可靠得多。
     *
     * 解析不出来一律降级：`charging=false` + 不显示时长。宁可没有动画，
     * 也不能在没充电的时候谎报「充电中」。
     */
    private fun readCharge(v: View): ChargeState {
        val raw = runCatching {
            val f = v.javaClass.getDeclaredField("o")
            f.isAccessible = true
            (f.get(v) as? String).orEmpty()
        }.getOrDefault("")
        val m = Regex("^-?(\\d{1,2}):(\\d{2})$").find(raw.trim()) ?: return ChargeState(raw, false, null)
        val h = m.groupValues[1].toIntOrNull() ?: return ChargeState(raw, false, null)
        val mi = m.groupValues[2].toIntOrNull() ?: return ChargeState(raw, false, null)
        if (h > 99 || mi > 59) return ChargeState(raw, false, null)
        val totalMinutes = (h * 60 + mi).takeIf { it > 0 }
        // 0:00 是「已经充满了」的倒计时终点，不是一个有意义的时长 ——
        // 这时候只显示「充电中」，不显示「剩余 0分」。
        val text = when {
            h == 0 && mi == 0 -> null
            h == 0 -> "${mi}分"
            mi == 0 -> "${h}小时"
            else -> "${h}小时${mi}分"
        }
        return ChargeState(raw, true, text, totalMinutes)
    }

    /**
     * 建好并插入下方并排的两张大卡（2.14.0）。
     *
     * 插在 `niuStateCardContainerLayout` 的**第 0 位** —— 那是一个竖向 LinearLayout，
     * 宿主原来第一张卡（位置+骑行数据合体那张）就长在这儿。
     * 我们把那张整张 GONE 掉，位置让给自己的两栏卡；`GONE` 在 LinearLayout 里
     * 不占位，所以电池卡会自动顶上来，中间不会留洞。
     *
     * 为什么要插在第 0 位而不是用 margin 叠上去：LinearLayout 只会按顺序排，
     * 叠上去的话下面的卡片不会让位，只能靠负 margin 硬挤，越往后越容易错位。
     */
    private fun attachRideCards(container: ViewGroup) {
        val ctx = container.context
        var cards = vRideCards?.get()
        if (cards == null || cards.parent !== container) {
            runCatching {
                cards = RideCards(ctx)
                val lp = LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT,
                    dp(RideCards.CARD_H_DP, ctx).toInt(),
                )
                // 和宿主卡片之间保持一致的行距：原来第一张卡底 2892、第二张卡顶 2948，
                // 中间 56px = 14dp
                lp.bottomMargin = dp(14f, ctx).toInt()
                // 左右边距必须自己加：`niuStateCardContainerLayout` 自己是没有 padding 的，
                // 宿主每张卡各自带 44px = 11dp 的 margin（实测电池卡 x=44 w=1352）。
                // 第一版漏了这两行，两张卡直接顶到屏幕两侧边缘（实测 RideCards x=0 w=1440）。
                lp.leftMargin = dp(11f, ctx).toInt()
                lp.rightMargin = dp(11f, ctx).toInt()
                container.addView(cards, 0, lp)
                vRideCards = java.lang.ref.WeakReference(cards)
                mapMovePending = false
                cards.onCastClick { forwardCastClick() }
                Kit.log("[cards] 两栏卡已插入")
            }
        }
        val c = cards ?: return
        // 投屏按钮可能比卡片先被遍历到，这里补一次收纳
        vGoBtn?.get()?.let { b -> runCatching { c.adoptCastButton(b) } }
        // 地图 / 最近骑行 两块：优先**转发给宿主自己的点击**（见 [forwardHostTap]），
        // 转发不出去再退回到 `startActivity` 直接跳页面（见 [openHostPage]）。
        c.onMapClick { if (!forwardHostTap(vMapTap?.get())) openHostPage(CLS_MAP_PAGE) }
        c.onRecentClick { if (!forwardHostTap(vRidingTap?.get())) openHostPage(CLS_RIDE_PAGE) }

        // 地图可能比卡片先被遍历到 —— 那时 mapBox 还没 layout（宽 0），搬不进去。
        // 排到下一拍：`post` 跑在 layout 之后，那时宽度已经有了，只闪一帧。
        runCatching { container.post { vMapCard?.get()?.let { runCatching { reparentMapIntoCard(it) } } } }
        vMapCard?.get()?.let { runCatching { reparentMapIntoCard(it) } }
        runCatching { bindRideCards(c) }
    }

    /** 地图是否已经搬到左卡里了（父级是 `mapBox`，不是 `RideCards`）。 */
    private fun inMapBox(v: View): Boolean {
        val box = vRideCards?.get()?.mapBox ?: return false
        return v.parent === box
    }

    /** 地图诊断已经打了几次（`mapdebug=1` 时最多 8 次）。 */
    private var mapDiagTick = 0

    /** 已经排了一次「搬家」到下一拍，避免 walk 跑几遍就排几个 post。 */
    private var mapMovePending = false
    private var mapMovePendingAt = 0L

    /** 地图搬家之后抖尺寸的时刻（ms）。两拍：一拍可能赶在高德还没建好实例的时候。 */
    private val MAP_NUDGE_MS = longArrayOf(700L, 2500L)

    /**
     * 地图快照的抓拍时刻（ms）。
     *
     * 三拍：第一拍常常抓到「相机还没移到车的位置」的那一帧；
     * 高德从默认视角移到目标点大约 0.5~1s，留到 3s 再补一张基本就稳了。
     * 后面每拍都直接覆盖，取最后一张。
     */
    private val MAP_SHOT_MS = longArrayOf(1200L, 2600L, 5000L)

    /**
     * 把地图子树的真实状态倒出来（`mapdebug=1`）。
     *
     * 为什么要这个：高德那张图搬进小窗后**一片白**，而外壳尺寸、
     * 可见性、遮罩全是对的 —— 光从外面看不出来到底是「没拿到 SurfaceTexture」
     * 还是「拿到了但没瓦片」。这里把每一层的 `vis / shown / alpha`
     * 和 TextureView 的 `isAvailable / isOpaque` 一起打出来，一次就能分清。
     */
    private fun diagMap() {
        if (!Flags.on("mapdebug")) return
        if (mapDiagTick > 8) return
        mapDiagTick++
        val shell = vMapCard?.get() ?: return
        val cards = vRideCards?.get() ?: return
        val box = cards.mapBox
        val sb = StringBuilder()
        sb.append("[map] #").append(mapDiagTick)
        sb.append(" box=").append(box.width).append('x').append(box.height)
        sb.append(" kids=").append(box.childCount)
        var guard = 0
        fun rec(v: View, d: Int) {
            if (guard++ > 90) return
            sb.append('\n').append("  ".repeat(d)).append(v.javaClass.simpleName)
            sb.append(" [").append(v.id).append("] ")
            sb.append(v.width).append('x').append(v.height)
            sb.append(" vis=").append(v.visibility)
            sb.append(" shown=").append(v.isShown)
            sb.append(" a=").append(v.alpha)
            sb.append(" lp=").append(v.layoutParams?.width).append('x').append(v.layoutParams?.height)
            if (v is android.view.TextureView) {
                sb.append(" avail=").append(v.isAvailable)
                sb.append(" surf=").append(v.surfaceTexture != null)
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) rec(v.getChildAt(i), d + 1)
        }
        runCatching { rec(box, 0) }
        sb.append("\n  ---- shell ----")
        runCatching { rec(shell, 1) }
        Kit.log(sb.toString())
    }

    /**
     * 把宿主那个真地图搬进左卡的上半格（2.14.0 / 2.14.3 重写）。
     *
     * **搬的是地图本体（`car_map`），不是整张地图卡** —— 这是 2.14.2 查出来的关键：
     *
     * ```
     * MapCardViewNew#niuStateMapLayout      1440x1120
     *   MapCardClipMapView#mapCardClipView  1440x1120   ← 小牛自己的圆角裁剪壳
     *     TextureMapView#car_map            1440x856    ← 真地图。856 = 1120 - 264，
     *   MapCardMaskView#mapCardMaskView     1440x1120      顶上 264px 是给标题栏留的白
     * ```
     *
     * 第一版把整棵子树搬过去、再把每层 LayoutParams 改成 MATCH_PARENT，看着很对，
     * 结果诊断打出来是 `car_map 626x116`：`MapCardClipMapView` 是宿主自定义的
     * ViewGroup，它**在自己的 onLayout 里**把地图按「父高 − 264px」定位，
     * 根本不看 LayoutParams。于是 626x380 的窗里只剩底下 116px 有图。
     *
     * 所以改成：只把 `TextureMapView` 这一层拎出来，其它（裁剪壳、白遮罩、
     * 地址两行）全部留在原地，空壳整个 GONE 掉。`TextureMapView` 自己抱着
     * 高德的 map 实例和渲染线程，换爹不影响出图。
     *
     * 四件事，缺一样就是「一片白」：
     *  1. 搬到 [RideCards.mapBox]，尺寸 MATCH_PARENT；
     *  2. 里层（`ej` / `p`）也一路撑满 —— 它们原本跟着 856 的高度；
     *  3. 空壳（`niuStateMapLayout`）GONE 掉，否则它会以 1120px 在 y=1104 留一块白；
     *  4. 宿主会在没有定位数据时把地图卡按回 GONE，搬完要**一直**拉回 VISIBLE。
     */
    private var lastMapDbgAt = 0L
    private fun mapDbg(msg: String) {
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastMapDbgAt < 800L) return
        lastMapDbgAt = now
        Kit.log("[map] $msg")
    }

    private fun reparentMapIntoCard(shell: View) {
        val cards = vRideCards?.get()
        if (cards == null) { mapDbg("跳过：cards=null"); return }
        // 2.22.4：同进程重建 Activity 时，vRideCards 里可能还挂着上一个 Activity 的卡片
        // （旧 decor 还没被 GC，WeakReference 取得到），而它已经不在窗口上。
        // 不拦住的话会把新地图搬到旧 box 里：旧 box 的 post 永远不执行，还会把
        // mapMovePending 永久卡成 true —— 之后整页地图再也搬不进小卡（原版地图铺满屏）。
        if (cards.context !== shell.context) { mapDbg("跳过：cards 属于旧 Activity"); return }
        if (!cards.isAttachedToWindow) { mapDbg("跳过：cards 未挂载"); return }
        val box = cards.mapBox
        if (!box.isAttachedToWindow) { mapDbg("跳过：box 未挂载"); return }
        // 本体优先按 id 找 `car_map`；找不到说明**已经搬走了**（宿主那边只剩空壳），
        // 这时以 box 里现成的那张 TextureView 为准。
        val inBox = vMapBody?.get()?.takeIf { it.parent === box } ?: textureChildOf(box)
        val real = findMapBody(shell) ?: inBox
        if (real == null) {
            mapDbg("跳过：real=null shell=${shell.javaClass.simpleName} shellKids=${(shell as? ViewGroup)?.childCount} boxW=${box.width} pending=$mapMovePending")
            return
        }
        vMapBody = java.lang.ref.WeakReference(real)

        if (real.parent === box) {
            // 已经在家了。**还是要拉一次 VISIBLE** —— 宿主刷新时会把它按回 GONE。
            if (real.visibility != View.VISIBLE) runCatching { real.visibility = View.VISIBLE }
            if (shell !== real && shell.visibility != View.GONE) runCatching { shell.visibility = View.GONE }
            return
        }
        // 卡片刚插进去还没 layout，宽是 0。这时候搬过去尺寸算不出来，
        // 直接返回，交给 post / 轮询重试。
        if (box.width <= 0) { mapDbg("跳过：boxW=0 real=${real.javaClass.simpleName}"); return }
        val nowMs = android.os.SystemClock.uptimeMillis()
        if (mapMovePending && nowMs - mapMovePendingAt < 800L) return
        mapMovePending = false

        // **不能在这里同步摘子级**：本函数是在 [walk] 遍历过程中被调到的，
        // 而 `real` 的爹正是正在被遍历的那个 ViewGroup。摘一个子级 = 在别人的
        // 迭代里改集合。排到下一拍做，`post` 跑完 layout 之后执行。
        mapMovePending = true
        mapMovePendingAt = nowMs
        box.post {
            mapMovePending = false
            runCatching { doMoveMap(real, shell, box) }
        }
    }

    /** 真正执行搬家（只在 `post` 之后跑，此时不在任何遍历/布局中间）。 */
    private fun doMoveMap(real: View, shell: View, box: FrameLayout) {
        Kit.log("[map] doMoveMap 开始 realParent=${real.parent?.javaClass?.simpleName} boxW=${box.width}")
        if (real.parent === box) return
        if (box.width <= 0) return

        (real.parent as? ViewGroup)?.removeView(real)
        real.visibility = View.VISIBLE
        // 地图本体自己身上绝不带 RenderEffect —— 详见 [paintView] 里停用降饱和那段。
        // 带着它搬家，合成器会一直沿用那层离屏图层的旧内容。
        runCatching { real.setRenderEffect(null) }
        vMapBody = java.lang.ref.WeakReference(real)
        vRideCards?.get()?.adoptMap(real)
        runCatching { fillMatched(real) }
        // 空壳藏掉：里面只剩裁剪壳和白遮罩，留着会在原地铺一块 1120px 的白
        if (shell !== real) runCatching { shell.visibility = View.GONE }
        // 关掉地图手势：这张图是**缩略图**，不是可拖拽的地图控件。
        // 不关的话手指按在地图上往下滑，是地图在平移、整页不滚 —— 而这块占了大半个屏宽，
        // 等于半张页面「滑不动」。关掉之后触摸照常落到宿主那个 SwipeRefreshLayout /
        // NestedScrollView 上，和九号那张静态缩略图手感一致。
        runCatching { muteMapGestures(real) }
        // 搬完立刻请求一次布局：TextureMapView 只有在拿到新尺寸后才会重建 SurfaceTexture
        runCatching { box.requestLayout() }
        // 连打两拍「尺寸抖动」，见 [nudgeMap] 的注释。
        for (delay in MAP_NUDGE_MS) {
            runCatching { box.postDelayed({ runCatching { nudgeMap(real, box) } }, delay) }
        }
        // 关键：把纹理里那一帧贴成图盖在它上面，见 [captureMapShot]。
        for (delay in MAP_SHOT_MS) {
            runCatching { box.postDelayed({ runCatching { captureMapShot() } }, delay) }
        }
        Kit.log("[cards] 地图已搬进左卡 ${real.javaClass.simpleName} size=${box.width}x${box.height}")
    }

    /**
     * 把地图纹理里当前那一帧贴到 [RideCards] 的快照层上。
     *
     * 为什么要「拍照」而不是直接显示纹理 —— 见 [RideCards.mapShot] 的注释：
     * 纹理内容一直是对的，坏在合成。`getBitmap()` 拿到的是**纹理本身**，
     * 不走那条会翻车的合成路径，所以贴出来的图稳定正确。
     *
     * 取的是宿主那个 `TextureMapView` 里真正的 TextureView；尺寸按小窗来，
     * 高德会按这个尺寸重新出一帧，正好是我们要的观感。
     */
    private fun captureMapShot() {
        val cards = vRideCards?.get() ?: return
        val box = cards.mapBox
        val real = vMapBody?.get() ?: vMapCard?.get()?.let { findMapBody(it) } ?: return
        if (real.parent !== box) return
        val tex = innerTexture(real) ?: return
        val w = box.width
        val h = box.height
        if (w <= 0 || h <= 0) return
        val bmp = runCatching { tex.getBitmap(w, h) }.getOrNull() ?: return
        cards.setMapShot(bmp)
        Kit.log("[cards] 地图快照 ${bmp.width}x${bmp.height}")
    }

    /** 找 `TextureMapView` 里那层真正的 TextureView。 */
    private fun innerTexture(root: View): android.view.TextureView? {
        if (root is android.view.TextureView) return root
        if (root is ViewGroup) {
            for (i in 0 until root.childCount) {
                val c = runCatching { root.getChildAt(i) }.getOrNull() ?: continue
                innerTexture(c)?.let { return it }
            }
        }
        return null
    }

    /**
     * 把地图窗口的尺寸抖一像素再抖回来，逼高德走一次 `onSizeChanged`。
     *
     * 为什么需要：`TextureMapView` 的 GL 视口是**跟着 SurfaceTexture 的尺寸走**的。
     * 换爹之后它时不时会沿用旧尺寸，把 856x1120 那一套画面按老比例画进 626x380
     * 的新纹理里 —— 现象就是「地图泛白、只在左上角占一块，而且一直不变」。
     * 实测同一份代码冷启动，有时一次就好、有时一直坏，是个纯竞态。
     *
     * 抖 1px 会走 `onSizeChanged` → 纹理重建 → 高德按新尺寸重算视口，
     * 之后画面就正常了。抖的那一帧只有 1px 的差别，肉眼看不出来。
     * 打两拍是因为第一拍可能正好赶在高德还没建好地图实例的时候。
     */
    private fun nudgeMap(real: View, box: FrameLayout) {
        if (real.parent !== box) return
        val w = box.width
        val h = box.height
        if (w <= 0 || h <= 0) return
        real.layoutParams = FrameLayout.LayoutParams(w, h - 1)
        real.requestLayout()
        real.postDelayed({
            runCatching {
                if (real.parent === box) {
                    real.layoutParams = FrameLayout.LayoutParams(w, h)
                    real.requestLayout()
                    // 抖 alpha：改一次 alpha 会强制这个 RenderNode 重新记录并重新合成，
                    // 这正是「手指滚一下页面地图就正常了」的等价操作（实测有效）。
                    real.alpha = 0.98f
                    real.postDelayed({ runCatching { real.alpha = 1f } }, 40L)
                    // 再让宿主那个滚动容器动 1px 再回来：高德那张纹理只有在整棵树
                    // 重新合成的时候才会真正贴上屏幕。1px 肉眼看不出来。
                    nudgeScrollParent(real)
                }
            }
        }, 90L)
    }

    /** 让最近的一个 ScrollView 类祖先滚 1px 再滚回来。 */
    private fun nudgeScrollParent(v: View) {
        var p: ViewParent? = v.parent
        var guard = 0
        while (p != null && guard++ < 16) {
            val name = p.javaClass.simpleName
            if (name.contains("Scroll")) {
                val sv = p as? View ?: return
                val sx = sv.scrollX
                val sy = sv.scrollY
                sv.scrollBy(0, 1)
                sv.post { runCatching { sv.scrollTo(sx, sy) } }
                return
            }
            p = p.parent
        }
    }

    /**
     * 关掉高德地图的全部手势（缩放/拖动/双击/旋转）。
     *
     * 反射是因为模块编译期没有高德的 jar，只有运行时宿主里才有这个类：
     * `TextureMapView.getMap()` → `AMap.getUiSettings()` → `setAllGesturesEnabled(false)`。
     * 任何一步拿不到就放弃（`runCatching` 在外面兜着）——
     * 这层只是「手感更好」，失败也不该影响地图显示。
     */
    private fun muteMapGestures(map: View) {
        val aMap = map.javaClass.getMethod("getMap").invoke(map) ?: return
        val ui = aMap.javaClass.getMethod("getUiSettings").invoke(aMap) ?: return
        val bool = Boolean::class.javaPrimitiveType!!
        ui.javaClass.getMethod("setAllGesturesEnabled", bool).invoke(ui, false)
        // 缩略图上不需要这些控件
        runCatching { ui.javaClass.getMethod("setZoomControlsEnabled", bool).invoke(ui, false) }
        runCatching { ui.javaClass.getMethod("setCompassEnabled", bool).invoke(ui, false) }
        runCatching { ui.javaClass.getMethod("setScaleControlsEnabled", bool).invoke(ui, false) }
        Kit.log("[cards] 地图手势已关闭")
    }

    /** box 里现成的地图本体（如果有）。 */    private fun textureChildOf(g: ViewGroup): View? {
        for (i in 0 until g.childCount) {
            val c = runCatching { g.getChildAt(i) }.getOrNull() ?: continue
            if (c is android.view.TextureView) return c
        }
        return null
    }

    /** 在 `niuStateMapLayout` 里找出真正的 `TextureMapView`。 */
    private fun findMapBody(root: View): View? {
        findByIdName(root as? ViewGroup, "car_map")?.let { return it }
        var found: View? = null
        var guard = 0
        fun walk(v: View) {
            if (found != null || guard++ > 80) return
            if (v is android.view.TextureView) {
                found = v
                return
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        runCatching { walk(root) }
        return found
    }

    /**
     * 把 `root` 底下所有子 View 的 LayoutParams 改成铺满父级。
     *
     * 宽度也要一起改：`car_map` 原本是 1440 宽，只管高度的话在小窗里横向会被裁掉一半。
     * margin 一并清零 —— 顶部那 264px 的露白就是靠 marginTop 顶出来的，
     * 在小窗里留着只会把地图往下推。
     */
    private fun fillMatched(root: View) {
        val stack = ArrayDeque<View>()
        stack.add(root)
        var guard = 0
        while (stack.isNotEmpty() && guard++ < 64) {
            val v = stack.removeFirst()
            if (v !== root) {
                val lp = v.layoutParams ?: continue
                lp.width = ViewGroup.LayoutParams.MATCH_PARENT
                lp.height = ViewGroup.LayoutParams.MATCH_PARENT
                if (lp is ViewGroup.MarginLayoutParams) {
                    lp.setMargins(0, 0, 0, 0)
                }
                v.layoutParams = lp
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) stack.add(v.getChildAt(i))
        }
    }

    /**
     * 把数据镜像到两栏卡上。
     *
     * 三个值都从宿主那几个 TextView 里读，**不缓存、不推算**：宿主刷新时
     * 直接读它当前显示的文字，和屏幕上原本会显示的内容完全一致。
     * 读者用的是「遍历全树取第一个非空」，因为 `niuStateCardCarLocationTv`
     * 在地图卡和第一张卡里各有一份，隐藏的那份有时先被 find 到、内容却是旧的。
     */
    private fun bindRideCards(cards: RideCards) {
        val root = cards.rootView as? ViewGroup ?: return
        val loc = textOf(root, "niuStateCardCarLocationTv")
        val time = textOf(root, "niuStateCardCarLocationTimeTv")
        val recent = textOf(root, "ridingCardRecentDistanceValue")
        cards.bind(loc, time, recent, Skin.isNight(cards.context))
    }

    /** 全树找同 id 的 TextView，返回第一个非空文字。 */
    private fun textOf(root: View, name: String): String {
        val id = idOf(name) ?: return ""
        var best = ""
        fun walk(v: View) {
            if (v.id == id) {
                val t = (v as? TextView)?.text?.toString()?.trim().orEmpty()
                if (t.isNotEmpty() && best.isEmpty()) best = t
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        runCatching { walk(root) }
        return best
    }

    /**
     * 直接打开宿主的某个页面（2.14.22）。
     *
     * 为什么不像「投屏」那样转发点击：那三块视图都长在
     * `NiuStateCardRidingDataCardGroup` 这种**会按固定下标重建子级**的自定义
     * ViewGroup 里，搬走就会崩（见 [paintView] 里那段教训）。
     * 而 `startActivity` 完全不碰宿主的视图树，零风险。
     *
     * 类名是实测出来的 —— 原版布局下真手点一次，再看
     * `dumpsys activity activities | grep topResumedActivity`。
     */
    /**
     * 启动期读一个开关（`Flags.refresh` 依赖已绑定的 Context，这里可能还没绑）。
     *
     * 只给「决定装不装 hook」这类不可撤销的动作使用，页面渲染期一律走 [Flags.on]。
     */
    private fun bootFlag(key: String): Boolean = runCatching {
        val dir = Kit.currentApplication()?.getExternalFilesDir("NiuNine") ?: return@runCatching false
        java.io.File(dir, "flags.txt").readText().contains("$key=1")
    }.getOrDefault(false)

    /**
     * 把宿主每一次页面跳转的 Intent 原文打出来（调试开关 `logintent=1`）。
     *
     * 为什么需要它：2.14.22 用「点卡片 → `startActivity(类名)`」的方式跳转，
     * 类名是从真实点击里读 `topResumedActivity` 得到的 —— 但那只能告诉我们
     * **去了哪个类**，告诉不了我们**带了什么参数**（sn / vehicleId / from）。
     * 宿主自己的入口跳过去内容正常，我们的跳过去却弹「此操作需车主权限」，
     * 差距就在这些 extras 上。`Intent.toUri(0)` 会把 component + extras 全部展开，
     * 一次就能看出缺哪几个键。
     */
    private fun installIntentSpy(api: HookApi) {
        val targets = listOfNotNull(
            runCatching {
                android.content.ContextWrapper::class.java
                    .getDeclaredMethod("startActivity", android.content.Intent::class.java)
            }.getOrNull(),
            runCatching {
                android.app.Activity::class.java
                    .getDeclaredMethod("startActivityForResult", android.content.Intent::class.java, Int::class.javaPrimitiveType)
            }.getOrNull(),
        )
        for (m in targets) {
            val ok = api.hook(m, "theme.intentSpy#${m.name}", 50, onEnter = { call ->
                runCatching {
                    val i = call.arg(0) as? android.content.Intent
                    if (i != null) Kit.log("[spy] ${m.name}: ${i.toUri(0)}")
                }
                null
            })
            Kit.log("[spy] 安装 ${m.declaringClass.name}#${m.name} ok=$ok")
        }
    }

    /** 地图卡 / 最近骑行卡对应的宿主页面（从真实点击里读 `topResumedActivity` 得来）。 */
    private val CLS_MAP_PAGE = "com.niu.cloud.modules.riding.LinkRidingActivity"
    private val CLS_RIDE_PAGE = "com.niu.cloud.modules.cycling.HistoryTrackRecordActivity"

    /**
     * 把一次点击**转发给宿主自己的那块 View**（2.14.23）。
     *
     * 为什么不再自己 `startActivity`：2.14.22 试过，地图能跳、骑行数据跳过去是空的 ——
     * 页面标题「骑行数据」出来了，内容区却弹「此操作需车主权限」。类名对了，
     * 但宿主自己点进去时会带 extras（sn / vehicleId 之类），我们拼不出来，
     * 服务端就当成「没带车」→ 无权限。**转发点击等于让宿主自己去拼参数**，
     * 这条路和「投屏」用的是同一套（见 [forwardCastClick]），实测可靠。
     *
     * 三级兜底与投屏一致：
     *  1. `performClick()` —— 卡上挂了 OnClickListener 时一次就中；
     *  2. **合成触摸**（DOWN + UP）—— 逻辑写在 `onTouchEvent` 里时只有这条有效，
     *     而且它绕过了可见性/命中测试，卡片被别的东西盖住也照样能收。
     *
     * 这里**不做** `clickChild` 那一级：卡片内部还有别的可点区域（比如「去充电」），
     * 递归乱按可能打开一个完全不相干的页面，反而看不出转发到底成没成。
     *
     * @return true 表示宿主那边确实接了这个点击（不代表页面一定打开，看日志）
     */
    private fun forwardHostTap(v: View?): Boolean {
        if (v == null) {
            Kit.log("[cards] 宿主点击转发失败：目标 View 还没登记（遍历没走到）")
            return false
        }
        var how = ""
        val ok = runCatching {
            if (v.performClick()) {
                how = "click"
                true
            } else if (synthTap(v)) {
                how = "touch"
                true
            } else {
                false
            }
        }.getOrDefault(false)
        Kit.log("[cards] 宿主点击转发 ok=$ok via=$how cls=${v.javaClass.simpleName} vis=${v.visibility}")
        return ok
    }

    private fun openHostPage(cls: String) {
        val ctx = vRideCards?.get()?.context ?: return
        val ok = runCatching {

            val i = android.content.Intent()
            i.setClassName(ctx.packageName, cls)
            // 拿到的 context 是 Activity 时不要加 NEW_TASK，保留原有的返回栈行为
            if (ctx !is android.app.Activity) i.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
            ctx.startActivity(i)
            true
        }.getOrDefault(false)
        Kit.log("[cards] 打开 $cls ok=$ok")
    }

    /**
     * 「投屏」那一行被点：转发给宿主那个已隐藏的投屏按钮。
     *
     * 三级兜底，因为那块是自定义 View（`GoButtonView`），逻辑到底挂在哪一层
     * 光看类名看不出来：
     *
     *  1. `performClick()` —— 走 OnClickListener。实测返回 **false**，
     *     说明宿主压根没设 listener，点击逻辑写在 `onTouchEvent` 里；
     *  2. 遍历子 View 各 `performClick()` —— 有的自定义控件会把 listener 挂在内层
     *     那个真正显示文字的 View 上；
     *  3. **合成一次触摸**（DOWN + UP）。这是兜底也是真正生效的那条：
     *     直接调 `onTouchEvent` 绕过了「可见性 / 命中测试」，
     *     按钮明明是 `GONE` 也能收到，和用户真点一下等价。
     *
     * 用 `onTouchEvent` 而不是 `dispatchTouchEvent`：后者会先看 `isEnabled()`、
     * 会不会被父级拦截、有没有 pressed 状态，GONE 的按钮基本都被挡在门外。
     */
    private fun forwardCastClick() {
        val b = vGoBtn?.get() ?: return
        var how = ""
        val ok = runCatching {
            if (b.performClick()) { how = "click"; true }
            else if (clickChild(b)) { how = "child"; true }
            else if (synthTap(b)) { how = "touch"; true }
            else false
        }.getOrDefault(false)
        Kit.log("[cards] 投屏转发 ok=$ok via=$how")
    }

    /** 递归给子 View 各按一下，第一个返回 true 的就算命中。 */
    private fun clickChild(v: View): Boolean {
        if (v is ViewGroup) {
            for (i in 0 until v.childCount) {
                val c = v.getChildAt(i)
                if (c.isClickable && runCatching { c.performClick() }.getOrDefault(false)) return true
                if (clickChild(c)) return true
            }
        }
        return false
    }

    /** 朝按钮正中间合成一次「按下 + 抬起」。 */
    private fun synthTap(v: View): Boolean {
        val w = if (v.width > 0) v.width else 480
        val h = if (v.height > 0) v.height else 360
        val x = w / 2f
        val y = h / 2f
        val t = android.os.SystemClock.uptimeMillis()
        val down = android.view.MotionEvent.obtain(t, t, android.view.MotionEvent.ACTION_DOWN, x, y, 0)
        val up = android.view.MotionEvent.obtain(t, t + 90L, android.view.MotionEvent.ACTION_UP, x, y, 0)
        return try {
            val a = runCatching { v.onTouchEvent(down) }.getOrDefault(false)
            val b = runCatching { v.onTouchEvent(up) }.getOrDefault(false)
            a || b
        } finally {
            down.recycle()
            up.recycle()
        }
    }

    /**
     * 从宿主那个「34km」TextView 里拆出数值和单位。
     *
     * 宿主是拿 SpannableString 拼的（34 大、km 小），`text.toString()` 得到的是
     * 干净的 "34km"；这里只按第一个「数字→非数字」的边界切一刀，
     * 不做任何格式化，数值原样搬过去。
     */
    private fun rangePair(msg: View): Pair<String, String> {
        val tv = runCatching {
            (msg as ViewGroup).let { g ->
                (0 until g.childCount).map { g.getChildAt(it) }.firstOrNull { it is TextView }
            } as? TextView
        }.getOrNull() ?: return "--" to ""
        val s = tv.text?.toString()?.trim().orEmpty()
        if (s.isEmpty()) return "--" to ""
        val m = Regex("^([0-9]+(?:\\.[0-9]+)?)\\s*(.*)$").find(s) ?: return s to ""
        return m.groupValues[1] to m.groupValues[2]
    }

    /**
     * 读电量百分比。
     *
     * `CarStateBatteryChargeView2` 的字段名全被混淆成单个字母（实测 dump：
     * `k:int = 54` 就是百分比，同一批里还有 `g:int = 132` 是弧长角度）。
     * 所以先精确取 `k`，取不到再在全部 int 字段里捞唯一一个落在 11~100 的值 ——
     * 0~10 排除掉，因为那几个是笔宽/枚举常量。
     *
     * 加固包换版本时字段名可能全部重排，所以**任何一步失败都返回 null**，
     * 宁可退化成「只显示续航」，也不能显示一个假的 0%。
     */
    private fun readBatteryPercent(v: View): Int? = runCatching {
        val c = v.javaClass
        runCatching {
            val f = c.getDeclaredField("k")
            f.isAccessible = true
            f.getInt(v)
        }.getOrNull()?.takeIf { it in 0..100 }
            ?: c.declaredFields.asSequence()
                .filter { it.type == Int::class.javaPrimitiveType }
                .mapNotNull { f -> runCatching { f.isAccessible = true; f.getInt(v) }.getOrNull() }
                .firstOrNull { it in 11..100 }
    }.getOrNull()

    // ------------------------------------------------------------------ 工具

    /**
     * 把一个 View 的**全部字段**（含父类）和公开 getter 打进日志。
     *
     * 只在 `batprobe=1` 时调用。目的很具体：小牛的电池百分比是
     * `CarStateBatteryChargeView2` 在 `onDraw` 里自己画的数字 —— 它不在
     * 无障碍树里、也没有对应 TextView，想把它接到九号那套「大百分比 + 电量条」
     * 版式上，就必须知道这个值存在哪个字段里。
     *
     * 加固包里的类没法静态反编译（dex 里只有易盾的壳），只能运行时反射看。
     */
    private fun probeFields(v: View) {
        val sb = StringBuilder("[probe] view=${v.javaClass.name} ${v.width}x${v.height}\n")
        runCatching {
            var c: Class<*>? = v.javaClass
            val seen = HashSet<String>()
            var depth = 0
            while (c != null && c != android.view.View::class.java && depth < 6) {
                for (f in c.declaredFields) {
                    if (!seen.add(f.name)) continue
                    runCatching { f.isAccessible = true }
                    val got = runCatching { f.get(v)?.toString() ?: "null" }
                        .getOrElse { "<" + (it.javaClass.simpleName) + ">" }
                    sb.append("  ${c.simpleName}.${f.name}:${f.type.simpleName} = $got\n")
                }
                c = c.superclass
                depth++
            }
            for (m in v.javaClass.methods) {
                if (m.parameterCount == 0 && (m.name.startsWith("get") || m.name.startsWith("is"))) {
                    val r = runCatching { m.invoke(v)?.toString() ?: "null" }
                        .getOrElse { "<err>" }
                    sb.append("  () ${m.name} = $r\n")
                }
            }
        }
        Kit.log(sb.toString())
    }

    /** 车模放大倍数。见 [centerCarModel] 上方的说明。 */
    private const val CAR_SCALE = 1.3f

    // ===== 竖直节奏的三个基准（2.13.7）=====
    //
    // 这三个值必须**一起改**，而且改动量要相同 —— 它们描述的是同一条纵向链条：
    //
    //     头部数据块（topMargin 88dp，不动）
    //        ↓ 这一段是本次要收掉的空白
    //     车模      CAR_TOP_DP
    //        ↓ 固定关系
    //     功能卡    CTRL_TOP_DP
    //        ↓ 固定关系
    //     卡片区    宿主原位 + CARD_PUSH_DP
    //
    // 用户的原话：「电量区域和车模之间的空间还是很大，把车模和下面的功能区往上抬，
    // 这样功能显示的也多」。实测那一段空白是 145px（36dp）纯背景：
    // 「续航 64 km」的文字底在 y=690，而车模最高点（后视镜）在 y=835。
    //
    // 2.13.7 整体上抬 42dp（168px）。
    //
    // 这段空白比第一版估计的还大：车模那个 View 是 1040x1040 的方框，
    // 里面**顶上 265px 全是透明**（车最高点只是两根细后视镜），
    // 所以「框的位置」完全没有参考价值，必须按**可见像素**量。
    // 实测（逐像素扫）：改动前「续航」字底 y=720、车模最高点 y=925 ——
    // 中间空着 205px（51dp），这就是用户说的「空间还是很大」。
    // 现在收到 37px（9dp），首屏多露出 168px 内容。
    //
    // 再往下压就会让后视镜顶到「续航」那行字上，所以 9dp 是这条链的下限。
    private const val CAR_TOP_DP = 162f
    private const val CTRL_TOP_DP = 398f
    private const val CARD_PUSH_DP = 46f

    /**
     * 车模底下的柔光晕（暗色专用）。
     *
     * 九号暗色里车是"被一盏灯照着"的：车身后面有一圈比底色亮 6~10 级灰的冷白，
     * 到边缘平滑收干净，没有硬边。用 [GradientDrawable] 的 RADIAL_GRADIENT 画，
     * 中心点略偏下（车坐在光斑里，不是浮在光斑上）。
     *
     * 用 `setGradientType(RADIAL)` + `setGradientRadius`，比手撸 RadialGradient
     * Shader 省一整个 Drawable 子类；Alpha 由颜色自带，不依赖 Drawable.setAlpha。
     */
    private fun carHalo(ctx: Context, w: Int, h: Int): GradientDrawable {
        val size = if (w > 0) maxOf(w, h) else dp(260f, ctx).toInt()
        return GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            setGradientType(GradientDrawable.RADIAL_GRADIENT)
            setColors(intArrayOf(0x28FFFFFF, 0x12FFFFFF, 0x00FFFFFF))
            // 半径 0.66 × 边长：车模放大 1.3 倍后车身已经占掉 ~0.42，
            // 光斑必须比车身**大一圈**才露得出来。上一版取 0.42，
            // 结果整圈都被车身盖住 —— 屏幕上一点都看不到（实测采样 #0C0E11）。
            setGradientRadius(size * 0.66f)
            // 中心偏下：车模在容器里是偏下坐着的
            setGradientCenter(0.5f, 0.54f)
        }
    }

    fun dp(v: Float, ctx: Context?): Float {
        val d = ctx?.resources?.displayMetrics?.density
            ?: Kit.currentApplication()?.resources?.displayMetrics?.density
            ?: 3f
        return v * d
    }

    private fun findByIdName(root: ViewGroup?, name: String): View? {
        root ?: return null
        val id = idOf(name) ?: return null
        return runCatching { root.findViewById<View>(id) }.getOrNull()
    }

    private fun findByClass(root: ViewGroup?, className: String): View? {
        root ?: return null
        if (root.javaClass.name == className) return root
        for (i in 0 until root.childCount) {
            val c = root.getChildAt(i)
            if (c.javaClass.name == className) return c
            if (c is ViewGroup) findByClass(c, className)?.let { return it }
        }
        return null
    }

    private fun findByClassContains(root: ViewGroup?, vararg parts: String): View? {
        val r = root ?: return null
        val n = r.javaClass.name
        if (parts.all { n.contains(it, ignoreCase = true) }) return r
        for (i in 0 until r.childCount) {
            val c = r.getChildAt(i)
            if (c is ViewGroup) findByClassContains(c, *parts)?.let { return it }
        }
        return null
    }

    fun idOf(name: String): Int? = runCatching {
        val ctx = Kit.currentApplication() ?: return null
        val id = ctx.resources.getIdentifier(name, "id", NineTokens.PKG)
        if (id == 0) null else id
    }.getOrNull()

    /** 打印整棵 View 树的类名/尺寸/底色，用于上机时核对真实结构。 */
    fun dumpTree(v: View, depth: Int = 0): String = buildString {
        append("  ".repeat(depth)).append(v.javaClass.name)
        if (v.id != View.NO_ID) {
            append(" #").append(runCatching { v.resources.getResourceEntryName(v.id) }.getOrDefault("?"))
        }
        append(" ").append(v.width).append("x").append(v.height)
        if (v.visibility != View.VISIBLE) append(" vis=").append(v.visibility)
        val bg = v.background
        if (bg is ColorDrawable) append(" bg=#").append(Integer.toHexString(bg.color))
        append('\n')
        if (v is ViewGroup && depth < 18) {
            for (i in 0 until v.childCount) append(dumpTree(v.getChildAt(i), depth + 1))
        }
    }
}
