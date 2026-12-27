package com.niunine.theme.fc

import android.app.Activity
import android.app.Application
import android.content.Context
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import com.niunine.theme.Config
import com.niunine.theme.Kit

/**
 * 宿主侧保活唤醒（2.19.0）—— 逐条对齐「充电助手」（com.fluidcloud.niu）的 HookEntry：
 *
 *   - `hookWakeOnResume` / `hookForeground`：小牛界面回到前台就唤醒模块
 *     （15 秒节流，对应它的 `lastWakePing` / `lastForegroundPing`）；
 *   - `keepAlive` + `scheduleKeepAlive`(KEEP_ALIVE_MS = 60s)：宿主进程活着期间
 *     每 60 秒向模块发一次唤醒（它走 StatusDispatcher.sendWake → 广播 `event=wake`）。
 *
 * 为什么这是「充电时卡片稳定存在」的关键：ColorOS 的流体云胶囊有
 * `capsuleTimeOut = 300000`（5 分钟）。只要 5 分钟内没有新的 notify，胶囊就收起来。
 * 充电助手的模块侧 `onWake` 收到唤醒后会向宿主动态接收器请求刷新，宿主再据实重推
 * 一次状态 → notify 刷新 → 胶囊续期。我们补上这个 60 秒心跳后，链路就和它一致：
 *
 *   宿主每 60s 发 wake  →  模块 FcWatchdog.onWake
 *     → 落盘状态先续一次 + 发 ACTION_REFRESH 请求
 *     → 宿主 FcEngine.onRefreshRequest 核实（还在充电且数据没超过 45 分钟）
 *     → 重推真实读数  /  已不在充电就发 cancel
 *
 * 模块进程被系统清掉时，这次唤醒广播还兼着「把模块拉起来」的作用（前台时 ColorOS
 * 会放行；充电助手靠的也是同一条广播）。
 *
 * 用 `registerActivityLifecycleCallbacks` 而不是 hook Activity.onResume：宿主是网易
 * 易盾加固包，框架回调不受壳的 ClassLoader 影响，和 Theming 里的兜底是同一套理由。
 */
object FcHost {

    private const val KEEP_ALIVE_MS = 60_000L

    /** 充电助手前台节流是 15 秒（lastWakePing 比较 15000）。 */
    private const val FOREGROUND_GAP_MS = 15_000L

    private val main = Handler(Looper.getMainLooper())

    @Volatile
    private var installed = false

    @Volatile
    private var keepAliveRunning = false

    private var lastWakeAt = 0L

    /** 当前处于 resumed 的小牛 Activity 集合（主线程访问）。用于判断「整个 App 退到后台」。 */
    private val resumed = java.util.WeakHashMap<Activity, Boolean>()

    /**
     * 2.19.1：退后台时刻 —— 用户按 Home / 切走时，宿主从 resumed 变空。
     * 稍等 250ms 再判断一次，避开「App 内部 Activity 跳转」的瞬间空窗。
     */
    private const val BACKGROUND_SETTLE_MS = 250L

    /** 在宿主进程里注册一次；重复调用无副作用。 */
    fun install(ctx: Context) {
        if (installed) return
        val app = ctx.applicationContext as? Application ?: return
        synchronized(this) {
            if (installed) return
            installed = true
            runCatching {
                app.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                    override fun onActivityCreated(activity: Activity, savedInstanceState: Bundle?) {}
                    override fun onActivityStarted(activity: Activity) {}
                    override fun onActivityResumed(activity: Activity) {
                        resumed[activity] = true
                        onForeground(app)
                    }
                    override fun onActivityPaused(activity: Activity) {
                        resumed.remove(activity)
                    }
                    override fun onActivityStopped(activity: Activity) {
                        main.postDelayed({
                            if (resumed.isEmpty()) onBackground(app)
                        }, BACKGROUND_SETTLE_MS)
                    }
                    override fun onActivitySaveInstanceState(activity: Activity, outState: Bundle) {}
                    override fun onActivityDestroyed(activity: Activity) {}
                })
                Kit.log("[fc] 前台唤醒钩子已安装（打开小牛即唤醒模块）")
            }.onFailure {
                installed = false
                Kit.log("[fc] 前台唤醒钩子安装失败", it)
            }
        }
    }

    /** 小牛界面到前台：唤醒模块 + 把手头新鲜的真实状态立刻重推一次。 */
    private fun onForeground(app: Application) {
        if (!Config.fluidCloud) return
        val now = System.currentTimeMillis()
        if (now - lastWakeAt >= FOREGROUND_GAP_MS) {
            lastWakeAt = now
            FcRemote.wake(app, "前台")
        }
        FcEngine.onHostForeground(app)
        startKeepAlive()
    }

    /**
     * 2.19.1：小牛整个退到后台（用户按 Home / 切到桌面）的瞬间，立即把真实状态重推一次。
     *
     * 为什么非要这一下：用户打开小牛时后台已经推过很多次，但那些 notify 都发生在
     * 小牛处于前台的时候 —— ColorOS 的流体云胶囊不会为一条「旧通知」在回到桌面时补弹。
     * 只有在退后台这一下再走一次 notify，胶囊才会顺势出现在状态栏。
     * 这不是新的数据采集，只是把刚在小牛界面里读到的同一份真实读数带着新的时间戳重发。
     */
    private fun onBackground(app: Application) {
        if (!Config.fluidCloud) return
        FcEngine.onHostBackground(app)
    }

    /**
     * 60 秒一次的保活唤醒（对应充电助手 HookEntry.keepAlive）。
     * 只在宿主进程活着时跑；进程被杀它自然就停了，不需要任何额外恢复。
     */
    private val keepAlive = object : Runnable {
        override fun run() {
            val app = Kit.currentApplication() ?: run {
                keepAliveRunning = false
                return
            }
            if (!Config.fluidCloud) {
                keepAliveRunning = false
                return
            }
            lastWakeAt = System.currentTimeMillis()
            FcRemote.wake(app, "保活")
            main.postDelayed(this, KEEP_ALIVE_MS)
        }
    }

    fun startKeepAlive() {
        if (!keepAliveRunning) {
            keepAliveRunning = true
            Kit.log("[fc] 宿主保活已启动（每 ${KEEP_ALIVE_MS / 1000}s 唤醒一次模块）")
        }
        main.removeCallbacks(keepAlive)
        main.postDelayed(keepAlive, KEEP_ALIVE_MS)
    }
}
