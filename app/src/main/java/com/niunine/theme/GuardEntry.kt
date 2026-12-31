package com.niunine.theme

import android.app.Activity
import android.os.Debug
import android.os.Process
import java.util.Collections
import java.util.WeakHashMap
import io.github.libxposed.api.XposedModule
import io.github.libxposed.api.XposedModuleInterface.ModuleLoadedParam
import io.github.libxposed.api.XposedModuleInterface.PackageLoadedParam

/**
 * Modern API 入口（libxposed 102）。入口只负责「认包 + 抢锁」，其余交给 [Bootstrap]。
 *
 * 为什么不再分 GuardEntry / ThemeEntry 两个 Modern 入口：
 *  1.0.1 拆成两个（一个 onPackageLoaded 装守卫、一个 onPackageReady 装 UI），
 *  结果凭空多了一个「onPackageReady 到底有没有被调到」的未知量。排查时最怕未知量。
 *  现在压成一个入口，只挂在确定会触发的 onPackageLoaded 上，静默期靠后台线程等待。
 */
class GuardEntry : XposedModule() {

    override fun onModuleLoaded(param: ModuleLoadedParam) {
        Kit.log("[guard-entry] module loaded, process=${param.processName}")
        // 模块自己的 APK 路径 —— 九号字体就打包在它的 assets 里。
        //
        // 为什么要走这条路：宿主进程查不到 `cn.ninebot.ninebot` 的 ApplicationInfo
        // （Android 11 包可见性，宿主 manifest 没声明 <queries>，直接 NameNotFound），
        // 而模块 APK 的路径是框架直接给我们的，不受包可见性限制。
        runCatching {
            moduleApplicationInfo?.sourceDir?.let { NineFont.modulePath = it }
        }
    }

    override fun onPackageLoaded(param: PackageLoadedParam) {
        /*
         * 2.26.0：SystemUI 进程只装「焦点通知放行钩子」（见 SystemUiHook）。
         * HyperOS 4 的超级岛在 SystemUI 插件里还有一道在线鉴权/签名白名单，
         * 不放行的话第三方应用的岛数据会被 SystemUI 摘掉。这里不装主题/守卫，
         * 也不等 Application，最小侵入；非小米系统里目标类不存在，钩子自动空转。
         */
        if (param.packageName == SYSTEMUI) {
            val proc = Kit.processName()
            if (proc.isNotEmpty() && proc != SYSTEMUI) {
                Kit.log("[sysui] 跳过子进程 $proc")
                return
            }
            if (!Kit.installed.compareAndSet(false, true)) return
            SystemUiHook.start(ModernHooker(this), param.defaultClassLoader)
            return
        }
        if (param.packageName != TARGET) return

        // 小牛有 :push / :ble 等子进程。子进程里装钩子既无意义又增加暴露面。
        val proc = Kit.processName()
        if (proc.isNotEmpty() && proc != TARGET) {
            Kit.log("[guard-entry] 跳过子进程 $proc")
            return
        }
        if (!Kit.installed.compareAndSet(false, true)) {
            Kit.log("[guard-entry] 已有入口接管，本入口退出")
            return
        }

        // 注意：这里**同步**抢锁、异步干活。onPackageLoaded 阶段宿主还没跑起来，
        // 直接装 Activity 相关钩子会撞上「类还没加载完」，所以 Bootstrap 内部还会等。
        // 取 classloader 用 defaultClassLoader：PackageLoadedParam 没有 classLoader 这个属性
        // （那是 PackageReadyParam 的），写错就是编译期 Unresolved reference。
        Bootstrap.start(ModernHooker(this), param.defaultClassLoader, this)
    }

    private companion object {
        const val TARGET = "com.niu.cloud"
        const val SYSTEMUI = "com.android.systemui"
    }
}

/**
 * 对抗层：不去找检测器，而是掐死检测器的「后果」。
 *
 * 为什么这样设计：
 *  - 易盾的检测逻辑在 native（libNetHTProtect.so / libnesec.so），字符串加密、方法体 VMP，
 *    静态拿不到判据；对 native 做 inline hook 又会改方法序言（prologue），
 *    正好撞上它自己的序言哈希校验 —— 越 hook 越容易暴露。
 *  - 但「检测结果」要生效，最终必然落到有限几个 Java 侧动作上：
 *    杀进程 / System.exit / Activity.finish / 弹窗。这些都是 framework 方法，
 *    位置固定、不加密、可以安全 hook。
 *  - 实测（见 docs/01）：小牛 5.19.0 的杀页面路径是 BaseActivityNew.onCreate → finish()。
 *    在 onCreate 里调 finish() 并不会中断 onCreate 后续代码，只是把页面标记为 finishing，
 *    所以吞掉这一次 finish，页面能正常活下去。
 *
 * 稳定性约束（血的教训）：宿主是加固包，启动路径上任何 hook 都可能让 App 打不开。
 * 因此本类不在入口处装任何钩子，只在 Application 就绪之后才安装，全部 PROTECTIVE 模式。
 */
object Guard {

    /** 已经吞过 finish 的 Activity，避免无限拦截导致用户按返回也出不去。 */
    private val swallowed = Collections.synchronizedMap(WeakHashMap<Activity, Int>())
    private const val MAX_SWALLOW_PER_ACTIVITY = 3

    fun install(api: HookApi, cl: ClassLoader) {
        Kit.log("[guard] 开始安装，api=${api.tag}")
        flushHeader(api)
        step(api, "killSwitch") { installKillSwitch(api) }
        step(api, "debugFlags") { installDebugFlags(api) }
        // 流体云不再需要自己的钩子：数据由 Theming 的秒级轮询直接喂过去
        // （那边已经在读 CarStateBatteryChargeView2 的真实字段了）。
        // 2.15.0 第一版在这里挂过 setText，读到的全是逐位渲染的单个数字和
        // 电池健康度之类的干扰项，已经整条撤掉 —— 少一个热路径钩子，
        // 在加固包里就是少一个暴露面。
        step(api, "finishGuard") { installFinishGuard(api) }
        step(api, "userBackProbe") { installUserBackProbe(api) }
        step(api, "neteaseDiag") { installNeteaseDiag(api, cl) }
        step(api, "nativeGuard") { installNativeGuard() }
        Kit.log("[guard] 安装完成")
    }

    /**
     * native 层的「掐后果」（2.14.24）。
     *
     * 为什么必须在 Java 的三道 hook 之外再加这一层：
     * vivo 平板（Android 15）+ 小牛 5.19/5.20 上，`[guard] 拦截` 出现了 **0 次**，
     * 进程却照样 `EXIT_SELF status=28` —— 易盾这次绕开 Java，native 直接
     * `exit_group()`。上面那三条 `Runtime.exit` / `System.exit` / `killProcess`
     * 全是空转。只有把 libc 的 `exit` 换掉才拦得住。
     *
     * 失败一律静默：native 挂了不能连累主题层。
     */
    private fun installNativeGuard() {
        val ctx = Kit.currentApplication() ?: run {
            Kit.log("[native] Application 未就绪，跳过")
            return
        }
        if (!NativeGuard.ensureLoaded(ctx)) return

        // ===== 主防线：seccomp 拦 syscall + SIGILL 兜底跳 udf =====
        //
        // 完整试错链（2.14.24，四条都试过了）：
        //  1. PLT hook（xhook）→ mask=7 但从不触发。易盾的 libnesec.so 自己加壳，
        //     section header 被抹，xhook 报 `strtab == NULL` 解析失败，裸 svc 直调。
        //  2. inline patch libc → mprotect 改回 PROT_EXEC 被 SELinux 拒（EACCES/13），
        //     Android 10+ 的 execmod 限制，app 进程里物理不可行。
        //  3. seccomp 单用 → `exit_group` 确实被拒了，但退出方式从
        //     `EXIT_SELF status=28` 变成 `SIGNALED status=4`（SIGILL）：
        //     bionic 的 `_exit` 是 _Noreturn，syscall 失败必落 `udf` 非法指令。
        //  4. seccomp + SIGILL 处理器 → 拦住 syscall，再越过那条 udf。当前方案。
        //
        // 先装信号处理再装 seccomp：顺序反了的话，第一条 udf 会在处理器
        // 就位之前就把进程打死。
        runCatching { NativeGuard.installSigill() }
            .onSuccess { Kit.log("[native] SIGILL 处理器已就位") }
            .onFailure { Kit.log("[native] SIGILL 处理器安装异常: ${it.message}") }

        // seccomp 默认**关**：它会连「用户主动退出 App」一起拦，且会引发 SIGILL。
        // 只有明确要试这条防线时才用 `nativeseccomp=1` 打开。
        val wantSeccomp = runCatching {
            val dir = ctx.getExternalFilesDir("NiuNine") ?: return@runCatching false
            java.io.File(dir, "flags.txt").readText().contains("nativeseccomp=1")
        }.getOrDefault(false)
        if (wantSeccomp) {
            val sec = runCatching { NativeGuard.installSeccomp() }.getOrDefault(-99)
            Kit.log("[native] seccomp 安装结果=$sec（0=成功TSYNC，1=仅本线程，-1/-2=失败）")
        }

        // ===== PLT 放后台，别挡路 =====
        //
        // 它本来就只是「顺手拦一下走 libc 的调用」。实测易盾是裸 svc 直调，
        // 这条基本上拦不到东西；而且 xhook 全量扫 so 要几百毫秒到几秒。
        // 扔到独立线程，成不成功都不影响主流程。
        Thread({
            val mask = runCatching { NativeGuard.installPlt() }.getOrDefault(-1)
            val probe = runCatching { NativeGuard.probe() }.getOrNull()
            Kit.log("[native] PLT hook mask=$mask（1=exit 2=_exit 4=abort）probe=$probe")
        }, "nn-native-plt").apply { isDaemon = true }.start()
    }

    private inline fun step(api: HookApi, name: String, block: () -> Unit) {
        val t0 = System.currentTimeMillis()
        runCatching(block).onFailure { Kit.log("[guard] $name 安装异常", it) }
        Kit.log("[guard] $name 用时 ${System.currentTimeMillis() - t0}ms")
    }

    private fun flushHeader(api: HookApi) {
        val ver = runCatching {
            Kit.currentApplication()?.packageManager?.getPackageInfo("com.niu.cloud", 0)?.versionName
        }.getOrNull()
        Kit.log("[guard] header 小牛=$ver android=${android.os.Build.VERSION.SDK_INT} model=${android.os.Build.MODEL} api=${api.tag}")
    }

    // ------------------------------------------------------------ 1. 杀进程

    /**
     * 进程退出 / 自杀。检测失败时易盾最常见的处理就是让进程「自然死亡」。
     * 这里不杀，只记录 —— 让 App 活着，用户至少能看到界面，我们能拿到日志。
     */
    private fun installKillSwitch(api: HookApi) {
        Kit.allOverloads(Runtime::class.java, "exit").forEachIndexed { i, m ->
            hookVoidIfSuspicious(api, m, "guard.exit#$i")
        }
        Kit.allOverloads(System::class.java, "exit").forEachIndexed { i, m ->
            hookVoidIfSuspicious(api, m, "guard.sysexit#$i")
        }
        Kit.allOverloads(Process::class.java, "killProcess").forEachIndexed { i, m ->
            val pid = runCatching { Process.myPid() }.getOrDefault(-1)
            api.hook(m, "guard.kill#$i", Int.MAX_VALUE, onEnter = { call ->
                val target = (call.arg(0) as? Int) ?: -1
                if (target == pid && shouldBlockKill()) {
                    Kit.log("[guard] 拦截 killProcess(self) 栈=${Kit.stackText(16)}")
                    // 短路返回值的类型必须与声明返回类型一致。
                    // killProcess 返回 int，若这里返回 Kotlin 的 Unit 对象，
                    // 框架会把它当作 int 返回值塞回去 —— 又是一次拆箱崩溃。
                    0
                } else null
            })
        }
    }

    /**
     * 是否拦截退出。
     *
     * 1.0.4 之前只看调用栈里有没有 netease 帧 —— 这在「native 线程通过 JNI 回调
     * Process.killProcess」的路径上完全不成立：Java 栈是干净的，判据失效，
     * 于是「检测到就死」一次都没被拦住。
     * 现在默认 [Config.killGuardAlways] 全拦，栈只用来**记录**是谁干的。
     */
    private fun shouldBlockKill(): Boolean = Config.killGuardAlways || isSuspicious()

    /** void 方法：命中条件就不 proceed。 */
    private fun hookVoidIfSuspicious(api: HookApi, m: java.lang.reflect.Method, id: String) {
        api.hook(m, id, Int.MAX_VALUE, onEnter = {
            if (shouldBlockKill()) {
                Kit.log("[guard] 拦截 ${m.declaringClass.simpleName}.${m.name} 栈=${Kit.stackText(16)}")
                Unit
            } else null
        })
    }

    // ------------------------------------------------------- 2. 调试/注入标志

    /**
     * 纯信息类检测点：调试器、Xposed 标志。这些返回值本身无害，
     * 但一旦被读到 true，后续逻辑会走「已注入」分支。
     *
     * 注意返回类型：`isDebuggerWasConnected()` 声明返回 **long**，
     * 1.0.5 里写的是 `onExit = { _, _ -> 0 }`（Int）。框架把它当 long 用就会
     * ClassCastException —— 这类错误不会出现在我们的日志里，只会让宿主莫名闪退。
     */
    private fun installDebugFlags(api: HookApi) {
        Kit.method(Debug::class.java, "isDebuggerConnected")?.let {
            api.hook(it, "guard.dbg", onExit = { _, _ -> false })
        }
        Kit.method(Debug::class.java, "waitForDebugger")?.let {
            api.hook(it, "guard.dbgwait", onEnter = { Unit })
        }
        Kit.method(Debug::class.java, "isDebuggerWasConnected")?.let {
            api.hook(it, "guard.dbgwas", onExit = { _, _ -> 0L })
        }
    }

    // ---------------------------------------------------------- 3. finish 拦截

    /**
     * 最关键的一条：检测到异常后 App 会 finish 掉当前页面。
     * 吞掉有限次数（每个 Activity 最多 2 次），既保住页面，又不会让用户按返回失效。
     */
    /**
     * 记录用户最近一次「返回」操作（2.21.9）。
     *
     * 为什么不能只靠栈判：实测车库页返回时，`finish()` 的调用栈在
     * `NiuStateGarageActivity.n2` 这里就断了（很可能是 post/回调里异步调的），
     * 整条栈里根本没有 `onBackPressed` / `onKeyDown` 帧 —— 之前 `userInitiated()`
     * 于是全部失效，按返回被当成检测器 finish 吞掉（3 次后才放行），
     * 表现就是「返回时白屏卡住、按好几次才退出去」。
     *
     * 所以在按键入口打时间戳：`dispatchKeyEvent` 收  到 BACK/UP、以及
     * `onBackPressed` 被调用，都记一笔；[shouldSwallow] 在 2s 内直接放行。
     * 只读不拦（返回值一律 null），对宿主零行为影响。
     */
    private fun installUserBackProbe(api: HookApi) {
        val act = Activity::class.java
        // 系统返回键：Activity.dispatchKeyEvent(KeyEvent)
        runCatching {
            val m = act.getDeclaredMethod("dispatchKeyEvent", android.view.KeyEvent::class.java)
            api.hook(m, "guard.backkey", Int.MAX_VALUE, onEnter = { call ->
                val ev = call.arg(0) as? android.view.KeyEvent
                if (ev != null && ev.keyCode == android.view.KeyEvent.KEYCODE_BACK &&
                    ev.action == android.view.KeyEvent.ACTION_UP
                ) {
                    lastUserBackAt = android.os.SystemClock.uptimeMillis()
                }
                null
            })
        }.onFailure { Kit.log("[guard] backkey hook 失败: ${it.message}") }
        // 系统/页面主动调 onBackPressed()（含手势返回、OnBackPressedDispatcher）
        runCatching {
            val m = act.getDeclaredMethod("onBackPressed")
            api.hook(m, "guard.onback", Int.MAX_VALUE, onEnter = {
                lastUserBackAt = android.os.SystemClock.uptimeMillis()
                null
            })
        }.onFailure { Kit.log("[guard] onback hook 失败: ${it.message}") }

        // 2.21.9 补充：页面里的返回箭头 / 关闭按钮是普通点击（不走 dispatchKeyEvent，
        // 也不一定经过 View.performClick —— 实测车库页左上角返回箭头的点击栈里
        // 两个都没有，直接是混淆后的 onClick → n2() → finish()）。
        // 任何触摸都会先经过 Activity.dispatchTouchEvent，这里记下最近一次按下的时间；
        // 用户刚点过的 1.5 秒内，finish 一律放行。
        runCatching {
            val m = act.getDeclaredMethod("dispatchTouchEvent", android.view.MotionEvent::class.java)
            api.hook(m, "guard.touch", Int.MAX_VALUE, onEnter = { call ->
                val ev = call.arg(0) as? android.view.MotionEvent
                if (ev != null) {
                    val action = ev.actionMasked
                    if (action == android.view.MotionEvent.ACTION_DOWN ||
                        action == android.view.MotionEvent.ACTION_UP
                    ) {
                        lastUserTouchAt = android.os.SystemClock.uptimeMillis()
                    }
                }
                null
            })
        }.onFailure { Kit.log("[guard] touch hook 失败: ${it.message}") }
    }

    private fun installFinishGuard(api: HookApi) {
        val act = Activity::class.java
        listOf("finish", "finishAndRemoveTask", "finishAffinity").forEach { name ->
            Kit.allOverloads(act, name).forEachIndexed { i, m ->
                api.hook(m, "guard.$name#$i", Int.MAX_VALUE, onEnter = { call ->
                    val a = call.self as? Activity
                    if (a != null && shouldSwallow(a)) {
                        val n = (swallowed[a] ?: 0) + 1
                        swallowed[a] = n
                        Kit.log("[guard] 吞掉 ${a.javaClass.name}.$name() 第 $n 次 stack=${Kit.stackText(10)}")
                        Unit
                    } else null
                })
            }
        }
    }

    private fun shouldSwallow(a: Activity): Boolean {
        if ((swallowed[a] ?: 0) >= MAX_SWALLOW_PER_ACTIVITY) return false
        // 用户自己按返回 / 点关闭，不拦 —— 否则「退不出去」比闪退更难受
        if (userInitiated()) return false
        // 2.21.9：异步返回路径（栈里没有 onBackPressed 帧）靠按键/触摸时间戳放行
        val now = android.os.SystemClock.uptimeMillis()
        if (now - lastUserBackAt < USER_INITIATED_WINDOW_MS) {
            Kit.log("[guard] 放行 ${a.javaClass.name}.finish()（${now - lastUserBackAt}ms 前有返回键）")
            return false
        }
        if (now - lastUserTouchAt < USER_TOUCH_WINDOW_MS) {
            Kit.log("[guard] 放行 ${a.javaClass.name}.finish()（${now - lastUserTouchAt}ms 前有触摸）")
            return false
        }
        // 其余一律按「检测器干的」处理。判据不再依赖 netease 帧：
        // native 线程 JNI 回调 finish() 时 Java 栈本来就干净。
        val block = Config.killGuardAlways || isSuspicious()
        if (block) {
            Kit.log("[guard] 可拦 finish: class=${a.javaClass.name} finishing=${a.isFinishing} focused=${a.hasWindowFocus()} 栈=${Kit.stackText(16)}")
        }
        return block
    }

    /** 记录最近一次用户返回操作的时间（uptimeMillis）；见 [installUserBackProbe]。 */
    @Volatile
    private var lastUserBackAt = 0L
    private const val USER_INITIATED_WINDOW_MS = 2000L

    /** 记录最近一次用户触摸的时间；返回箭头/关闭按钮都是普通点击（见 [installUserBackProbe]）。 */
    @Volatile
    private var lastUserTouchAt = 0L
    private const val USER_TOUCH_WINDOW_MS = 1000L

    /** 栈里出现这些帧 = 用户在操作，绝不拦截。 */
    private fun userInitiated(): Boolean = Kit.stackHas(
        "onBackPressed", "performClick", "dispatchKeyEvent", "onKeyDown", "onKeyUp",
        "onOptionsItemSelected", "MenuItemImpl"
    )

    /** 栈里出现易盾/加固框架，说明这次调用不是用户发起的。 */
    private fun isSuspicious(): Boolean = Kit.stackHas(
        "com.netease", "htprotect", "nis.wrapper", "O000000o"
    )

    // --------------------------------------------------- 4. 易盾 Java 层诊断

    /**
     * 诊断模式：把易盾 Java facade 的调用全部记下来（不改变行为）。
     * 目的不是盲猜检测点，而是让你从日志里看到「哪个方法在哪一刻被调用、返回了什么」，
     * 然后按类名+方法名做定点接管。
     *
     * 注意：这里刻意 **不** 主动 hook 那 280 多个 O000000o 混淆类 ——
     * 那会把大量业务逻辑一起打死（它们里也有正常功能）。要定点，不要扫射。
     */
    private fun installNeteaseDiag(api: HookApi, cl: ClassLoader) {
        if (!Config.diag) {
            Kit.log("[guard] diag=false，跳过 facade 诊断")
            return
        }
        val facade = Kit.cls("com.netease.htprotect.HTProtect", cl)
            ?: Kit.cls("com.netease.htprotect.HTProtect", Kit.currentApplication()?.classLoader)
            ?: run {
                Kit.log("[guard] 未找到 com.netease.htprotect.HTProtect，跳过 facade 诊断")
                return
            }
        var n = 0
        runCatching { facade.declaredMethods }.getOrDefault(emptyArray()).forEach { m ->
            if (java.lang.reflect.Modifier.isAbstract(m.modifiers)) return@forEach
            if (m.name.contains('$')) return@forEach
            val ok = api.hook(m, "guard.facade#${m.name}", 50, onExit = { call, ret ->
                Kit.log("[guard] HTProtect.${m.name}(${call.args.size}) -> ${ret ?: "void"}")
                ret
            })
            if (ok) n++
        }
        Kit.log("[guard] facade 诊断挂载 $n 个方法")
    }
}
