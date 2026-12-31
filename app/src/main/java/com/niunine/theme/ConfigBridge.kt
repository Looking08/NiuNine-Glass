package com.niunine.theme

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Handler
import android.os.Looper

/**
 * 配置同步（2.15.0）：**宿主进程 ↔ 模块 App** 的广播通道。
 *
 * ===== 为什么不用看起来更正规的两条路 =====
 *
 * 1. **LSPosed 的 `getRemotePreferences("config")`** —— 这台机器上返回空快照。
 *    实测：把 `enableTheme=false / glassStrength=33 / fluidCloud=true` 直接写进
 *    `/data/data/com.niunine.theme/shared_prefs/config.xml`，重新拉起宿主后日志仍是
 *    `theme=true strength=80 流体云=false`；复制一份到设备加密存储（/data/user_de/0/…）也一样。
 *    这条路在本环境里根本没通 —— 之前没暴露，纯粹因为 1.0.6 的设置页只有一个
 *    TextView，没有任何可写的开关，所有功能都跑在默认值上。
 *
 * 2. **模块 App 开 ContentProvider 让宿主来读** —— `IllegalArgumentException:
 *    Unknown authority`。Android 11 的包可见性拦截：调用方是「小牛电动」，
 *    它的 APK 里不可能为我们声明 <queries>。（用 `adb shell content call` 测是通的，
 *    因为 shell 不受可见性限制 —— 这个对比正好把拦截点钉死在「调用方身份」上。）
 *
 * 剩下的只有广播。这里有两个坑，都踩过：
 *   - **必须显式组件**：隐式广播发给 manifest 注册的接收器，从 Android 8 起会被
 *     系统直接丢弃，连一条日志都不给。
 *   - **必须带 FLAG_INCLUDE_STOPPED_PACKAGES**：模块 App 装完没打开过时处于
 *     stopped 状态，不带这个 flag 同样静默丢弃。
 *
 * ===== 为什么是异步 =====
 *
 * 第一版是同步的（CountDownLatch 等 1.5 秒），实测启动那一刻永远超时：
 * 模块 App 的进程通常没在跑，收广播要先 fork + 初始化 Application，
 * 冷启动两三秒很正常。而**宿主启动不能被配置挡住** —— 这是本项目的铁律，
 * 加固包里多等一秒都可能被判定成异常。
 *
 * 所以现在的时序是：
 *   宿主启动 → 立刻发 PULL（不等）→ 继续装守卫和主题
 *            → 配置回包到了 → applyLive() 把能即时生效的（流体云）当场装上
 * 用户点开关 → 模块 App 直接推 CONFIG → 同样走 applyLive()
 */
object ConfigBridge {

    private const val MODULE_PKG = "com.niunine.theme"
    private const val RECEIVER = "com.niunine.theme.ConfigBridgeReceiver"

    /** 宿主 → 模块：请把配置发过来。 */
    const val ACTION_PULL = "com.niunine.theme.action.PULL"

    /** 模块 → 宿主：这是配置。 */
    const val ACTION_PUSH = "com.niunine.theme.action.CONFIG"

    private var registered = false

    /**
     * 在宿主进程里装好接收器并请求一次配置。**不阻塞**，随时可调（重复调用无害）。
     *
     * 接收器挂在整个进程生命周期上 —— 用户之后每次拨开关都能立刻生效，不用重启小牛。
     * 这正是「流体云开关」体验的关键：点一下、切回去，卡片就在。
     */
    fun start(ctx: Context) {
        runCatching {
            if (!registered) {
                registered = true
                val r = object : BroadcastReceiver() {
                    override fun onReceive(c: Context?, i: Intent?) {
                        val b = i?.extras ?: return
                        runCatching {
                            val m = bundleToMap(b)
                            Config.apply(m)
                            // 落盘一份：下次宿主冷启动时先读它，
                            // 不必等模块 App 冷启动（那条路在 stopped 状态下走不通）
                            c?.let { ConfigCache.save(it, m) }
                            Kit.log("[config] 收到配置推送：模块流体云=${Config.fluidCloud} 小米超级岛=${Config.miIsland} OPPO流体云=${Config.officialBoost}")
                            // 广播是在 Binder 线程回调的，动钩子/通知要挪到主线程
                            Handler(Looper.getMainLooper()).post { Bootstrap.applyLive() }
                        }.onFailure { Kit.log("[config] 应用推送配置失败", it) }
                    }
                }
                // Android 14（targetSdk 34+）强制要求显式声明导出性。
                // 这条广播来自**模块 App 那个别的进程**，所以必须是 EXPORTED。
                if (android.os.Build.VERSION.SDK_INT >= 33) {
                    ctx.registerReceiver(r, IntentFilter(ACTION_PUSH), Context.RECEIVER_EXPORTED)
                } else {
                    @Suppress("UnspecifiedRegisterReceiverFlag")
                    ctx.registerReceiver(r, IntentFilter(ACTION_PUSH))
                }
            }

            ctx.sendBroadcast(
                Intent(ACTION_PULL)
                    .setComponent(ComponentName(MODULE_PKG, RECEIVER))
                    .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            )
        }.onFailure { Kit.log("[config] 请求配置失败", it) }
    }

    private fun bundleToMap(b: Bundle): Map<String, Any?> = buildMap {
        for (k in b.keySet()) put(k, b.get(k))
    }

    /** 模块 App 侧：把当前配置推给宿主。每次点开关都调一次。 */
    fun push(ctx: Context) {
        runCatching {
            ctx.sendBroadcast(
                Intent(ACTION_PUSH)
                    .putExtras(snapshot(ctx))
                    // 限定发给宿主，别让这条广播满世界跑
                    .setPackage("com.niu.cloud")
            )
        }.onFailure { Kit.log("[config] 推送失败", it) }
    }

    /**
     * 把当前配置拍成 Bundle，**只带用户真的设置过的键**。
     *
     * 「只带设过的」这点很重要：如果无脑带上默认值，用户从没碰过的 dockWidthDp
     * 会被当成 0 传过去，宿主侧再 coerce 到下限 200，表现就是
     * 「升级后底栏突然变窄了」—— 一个没人改过的设置被悄悄改了值。
     */
    private fun snapshot(ctx: Context): Bundle {
        val sp = ctx.getSharedPreferences(Config.PREF_FOR_APP, Context.MODE_PRIVATE)
        val b = Bundle()

        fun bool(key: String) {
            if (sp.contains(key)) b.putBoolean(key, sp.getBoolean(key, false))
        }

        fun num(key: String) {
            if (sp.contains(key)) b.putInt(key, sp.getInt(key, 0))
        }

        bool("enableTheme")
        bool("radiusLift")
        bool("dockFloating")
        bool("dockDraggable")
        num("dockWidthDp")
        num("dockRaiseDp")
        bool("canary")
        num("glassStrength")
        bool("renameTabs")
        bool("nineFont")
        bool("diag")
        bool("killGuardAlways")
        num("forceTier")
        bool("fluidCloud")
        bool("miIsland")
        bool("officialBoost")
        return b
    }
}

/**
 * 模块 App 侧的接收器：宿主来要配置时回一份。
 *
 * exported 必须为 true —— 发广播的是「小牛电动」，另一个 App。
 * 返回的只有开关，没有用户数据，所以不设权限（设了宿主也拿不到）。
 */
class ConfigBridgeReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        if (intent?.action != ConfigBridge.ACTION_PULL) return
        runCatching { ConfigBridge.push(context) }
    }
}
