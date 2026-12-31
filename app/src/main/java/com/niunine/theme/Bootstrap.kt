package com.niunine.theme

/**
 * 唯一的启动流程。
 *
 * 两条入口（Modern / 经典）都只做一件事：构造自己的 [HookApi]，然后调 [start]。
 * 具体装什么、按什么顺序装，全部在下面这一处定义 —— 这样「走了哪条入口」不再影响
 * 「功能是否完整」，只会影响日志里的 tag。
 *
 * 顺序刻意如此：
 *   1. 先绑 Context —— 日志文件路径依赖它，晚绑一步日志就丢一段；
 *   2. 再读配置 —— 用户可能关掉了主题，那就别装 UI 层；
 *   3. 对抗层先装 —— 它保护的是「App 能不能活」，任何情况下都不能被 UI 层的失败连坐；
 *   4. 主题层最后装 —— 它最容易炸，炸了也只是没变化。
 */
object Bootstrap {

    /** 广播推来新配置时要能重新装钩子，所以把入口参数存一份。 */
    @Volatile
    private var lastApi: HookApi? = null

    @Volatile
    private var lastCl: ClassLoader? = null

    fun start(api: HookApi, cl: ClassLoader, module: Any?) {
        Kit.attachLogger { api.log(it) }

        val proc = Kit.processName()
        Kit.log("========== NiuNine v${Config.VERSION} 启动 ==========")
        Kit.log("[boot] api=${api.tag} pid=${android.os.Process.myPid()} proc=$proc sdk=${android.os.Build.VERSION.SDK_INT}")

        /*
         * 2.20.0 官方强化：闹钟接收钩子必须**同步**装在包加载早期。
         * 被系统闹钟冷启动时，广播可能比下面的后台线程更早投递到
         * ActivityThread.handleReceiver —— 晚一步装就等于这一轮保底失效。
         * 只钩 framework 方法（不碰易盾加固类），失败也只记日志。
         */
        step("官方强化闹钟钩子") { com.niunine.theme.fc.OcsBoost.installReceiverHook(api, cl) }

        Thread({
            val t0 = System.currentTimeMillis()
            val ctx = Kit.waitForApp(20_000)
            Kit.log("[boot] Application 就绪=${ctx != null}，耗时 ${System.currentTimeMillis() - t0}ms")
            if (ctx != null) Kit.bindContext(ctx)
            Kit.log("[boot] 日志文件=${Kit.logPath()}")

            // 配置三层，顺序不能变：
            //   1. 本地缓存（同步、毫秒级）—— 覆盖「重启后没开过 NiuNine」的情况
            //   2. 异步广播请求（不阻塞启动）—— 有更新的就覆盖缓存
            //   3. 都没有 → 用 Config 里的默认值
            // 这里**不再调 Config.loadFrom(module)**：它读的是 LSPosed 远程 prefs，
            // 在本机永远返回默认值，而且会把刚读到的缓存直接冲掉。
            lastApi = api
            lastCl = cl
            ctx?.let { c -> ConfigCache.load(c)?.let { Config.apply(it) } }
            ctx?.let { ConfigBridge.start(it) }
            readSafeModeFlag()
            crashWatchdog()
            // 2.22.0：只提前注册 lifecycle 兜底（纯框架 API，零 hook），
            // 避免 Guard.install（首次约 250ms）拖到宿主 Activity 过完 onCreate/onResume
            // 才注册，整轮冷启动没主题（重装后第一次启动必现）。
            if (ctx != null) step("主题兜底注册") { Theming.installLifecycleEarly() }

            // 守卫必须先装：它保护的是「App 能不能活」，主题层怎么错都不该连累它
            step("对抗层") { Guard.install(api, cl) }

            if (Config.safeMode) {
                Kit.log("[boot] ★ 安全模式：主题层已跳过（不碰 View / LayoutParams / 手势）")
            } else {
                step("主题层") { Theming.install(api, cl) }
            }

            /*
             * 网络数据源：跟「流体云」开关绑定，用户关掉就完全不装。
             *
             * 它解决的是 UI 数据源的硬伤 —— UI 只在车况页轮询，用户插上充电器
             * 却没进车况页时，卡片永远不会出现。网络源从 `motor_data/index_info`
             * 拿 isCharging，页面停在哪都行。
             *
             * 注意装配时机：必须在 Config 加载（ConfigCache）之后，
             * 所以放在主题层后面，不能提到前面去。
             */
            if (Config.fcActive || Config.officialBoost) {
                step("网络源") { com.niunine.theme.fc.NetSource.install(api, cl) }
            } else {
                Kit.log("[net] 模块流体云/超级岛与官方流体云均未开启，跳过网络源")
            }

            /*
             * 2.18.9：流体云刷新应答器。模块的看门狗闹钟把自己叫醒后会广播
             * ACTION_FC_REFRESH 过来，这里把当前真实状态重推一次（或发 cancel）。
             * 注册本身很轻，不跟开关绑定 —— 用户中途打开开关也能立刻生效。
             */
            ctx?.let { c ->
                step("OPPO 流体云（官方车联唤醒）") { com.niunine.theme.fc.OcsBoost.onHostReady(c) }
                step("流体云刷新应答") { com.niunine.theme.fc.FcEngine.registerRefreshResponder(c) }
                /*
                 * 2.19.0：宿主保活唤醒 —— 和充电助手一样：小牛切前台时唤醒模块，
                 * 宿主进程活着期间每 60 秒唤醒一次（模块收到后请求刷新，宿主据实重推）。
                 * 只注册一个框架生命周期回调，开关关着时内部直接返回。
                 */
                step("流体云前台唤醒") {
                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                        com.niunine.theme.fc.FcHost.install(c)
                    }
                }
                if (Config.fcActive) {
                    step("流体云宿主保活") {
                        android.os.Handler(android.os.Looper.getMainLooper()).post {
                            com.niunine.theme.fc.FcHost.startKeepAlive()
                        }
                    }
                }
            }

            Kit.log("[boot] 全部安装完毕，总耗时 ${System.currentTimeMillis() - t0}ms")
            Kit.flush()
        }, "NiuNine-boot").apply { isDaemon = true }.start()
    }

    /**
     * 安全模式用「文件存在性」而不是 SharedPreferences 控制。
     *
     * 原因很实际：出事时宿主的界面已经不听话了，用户能用的通道只有文件管理器或 adb。
     * 放一个空文件就能让下一版只装守卫层，删掉即恢复 —— 不需要重装、不需要重启框架。
     */
    /**
     * 收到广播推来的新配置后即时生效（不用重启小牛）。
     *
     * 为什么值得单独写一段：主题那一组改动本来就要求重开 App 才看得到（涉及整棵 View 树），
     * 但流体云是「装不装一个钩子 / 发不发一条通知」，完全可以当场生效。
     * 用户点一下开关、切回小牛，卡片就出来了 —— 这个反馈闭环比任何说明文字都管用。
     */
    fun applyLive() {
        runCatching {
            // 官方强化：关掉立即撤闹钟；打开时若落盘仍在充电就补一次触发
            Kit.currentApplication()?.let { com.niunine.theme.fc.OcsBoost.onConfigChanged(it) }
        }.onFailure { Kit.log("[config] 官方强化即时应用失败", it) }
        runCatching {
            if (!Config.fcActive) {
                com.niunine.theme.fc.FcEngine.cancelNow()
            } else {
                // 用户中途打开开关：立刻把宿主保活唤醒跑起来（之前没开时是停的）
                android.os.Handler(android.os.Looper.getMainLooper()).post {
                    com.niunine.theme.fc.FcHost.startKeepAlive()
                }
            }
        }.onFailure { Kit.log("[config] 即时应用失败", it) }
    }

    private fun readSafeModeFlag() {
        runCatching {
            val dir = Kit.currentApplication()?.getExternalFilesDir("NiuNine") ?: return@runCatching
            if (java.io.File(dir, "safe_mode").exists()) {
                Config.safeMode = true
                Config.enableTheme = false
            }
            if (java.io.File(dir, "disable_all").exists()) {
                Config.enableTheme = false
                Kit.log("[boot] 检测到 disable_all：主题层跳过")
            }
            Kit.log("[boot] 开关文件目录=${dir.absolutePath}（safe_mode / disable_all）")
        }
    }

    /**
     * 2.22.1：页面真实展示过并被正常收起（onStop）→ 视为健康启动，删掉 boot_pending 标记。
     *
     * 为什么：原看门狗只按「启动后 25 秒内进程没了」判定异常。用户频繁开关 App
     * （25 秒内两次退出、从最近任务划掉等）也会命中，于是自动进安全模式
     * （`Config.safeMode=true` + `enableTheme=false`）—— 界面退回原版，
     * 看起来就是「冷启动主题没覆盖上」。真正启动崩溃（onCreate 就死）走不到 onStop，
     * 仍然会被计数并触发安全模式，保护不丢。
     */
    fun markBootShown() {
        runCatching {
            val dir = Kit.currentApplication()?.getExternalFilesDir("NiuNine") ?: return@runCatching
            val pending = java.io.File(dir, "boot_pending")
            if (pending.exists()) {
                pending.delete()
                java.io.File(dir, "boot_crashes").writeText("0")
                Kit.log("[boot] 页面已正常展示并收起 → 清零异常启动标记")
            }
        }
    }

    /**
     * 崩溃看门狗：连续两次启动都没能活过 25 秒，就自动进安全模式。
     *
     * 为什么要它：用户碰上「检测到就闪退」时，App 根本进不去，
     * 也就没机会去放 `safe_mode` 文件或者改配置 —— 会陷入死循环。
     * 这里用一个「启动时写标记、25 秒后清除」的土办法判断上一次是否正常存活：
     * 标记还在 = 上次是被强杀的。连续两次就把主题层关掉，先让 App 能开。
     *
     * ===== 1.0.6 修掉的连坐问题 =====
     * 1.0.5 的计数器是「跨版本」的：1.0.4 那三轮闪退把 `boot_crashes` 顶到了 1，
     * 用户装上 1.0.5 后第一次启动就被记成「上一次没活过」，再挂一次就直接进安全模式。
     * 用户看到的是「新版本装上去完全没反应」，而实际上是我们自己把它关掉了。
     *
     * 现在把版本号写进 `boot_ver`：版本一变，计数器立刻清零 —— 每一版都从零开始试。
     */
    private fun crashWatchdog() {
        runCatching {
            val dir = Kit.currentApplication()?.getExternalFilesDir("NiuNine") ?: return@runCatching
            val pending = java.io.File(dir, "boot_pending")
            val counter = java.io.File(dir, "boot_crashes")
            val verFile = java.io.File(dir, "boot_ver")

            val lastVer = runCatching { verFile.takeIf { it.exists() }?.readText()?.trim() }.getOrNull()
            if (lastVer != Config.VERSION) {
                counter.writeText("0")
                pending.delete()
                verFile.writeText(Config.VERSION)
                if (lastVer != null) {
                    Kit.log("[boot] 模块版本 ${lastVer} → ${Config.VERSION}，异常启动计数已清零")
                }
            }

            if (pending.exists()) {
                val n = (counter.takeIf { it.exists() }?.readText()?.trim()?.toIntOrNull() ?: 0) + 1
                counter.writeText(n.toString())
                Kit.log("[boot] 上一次启动未活过看门窗口，异常启动计数=$n")
                if (n >= 2) {
                    Config.safeMode = true
                    Config.enableTheme = false
                    Kit.log("[boot] ★ 连续异常，本次自动进入安全模式（只装守卫层）")
                    Kit.log("[boot] ★ 恢复方法：删掉 ${dir.absolutePath}/safe_mode 与 boot_crashes 后重启 App")
                }
            } else {
                counter.writeText("0")
            }

            pending.writeText(System.currentTimeMillis().toString())
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                runCatching {
                    pending.delete()
                    counter.writeText("0")
                }
            }, 25_000)
        }.onFailure { Kit.log("[boot] 看门狗初始化失败", it) }
    }

    private inline fun step(name: String, block: () -> Unit) {
        val t = System.currentTimeMillis()
        runCatching(block).onFailure { Kit.log("[boot] $name 安装异常", it) }
        Kit.log("[boot] $name 用时 ${System.currentTimeMillis() - t}ms")
    }
}
