package com.niunine.theme.fc

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import com.niunine.theme.Config
import com.niunine.theme.ConfigCache
import com.niunine.theme.HookApi
import com.niunine.theme.Kit
import java.io.File
import java.lang.reflect.Field
import java.lang.reflect.InvocationTargetException
import java.util.LinkedHashSet
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 官方强化（2.20.0）：让小牛自己在充电时走一次 **OPPO 车联 SDK 初始化**，
 * 把官方车联充电流体云（状态栏胶囊）叫出来。
 *
 * ===== 为什么需要它 =====
 *
 * 真机实测（5.20.8）官方流体云链路是：
 *
 *     小牛进程内 com.coloros.ocs.carlink.inner.OplusCarReceiver
 *       ← 广播 action oppo.intent.action.opluscarlink.INIT_OPLUS_SDK
 *       ← com.heytap.opluscarlink（系统车联）检测到绑定/车况变化时发
 *       → 小牛内 CarLink SDK 初始化
 *       → NotifyChargingStatus → com.oplus.metis → com.coloros.sceneservice 画胶囊
 *
 * 官方卡只依赖「进程活着 + 走过一次 SDK 初始化」。14:58 实测：强停小牛后
 * 车联发 INIT_OPLUS_SDK 拉起进程（am_proc_start callingAction=...INIT_OPLUS_SDK），
 * 约 1.2 秒后场景数据新增 entityId、状态栏出现「97% / 1.5小时」胶囊。
 *
 * 所以模块在宿主进程里做两件事：
 *   1. **立即触发**：数据源（Theming 轮询 / NetSource）报 `charging=true` 的瞬间，
 *      在当前进程内反射实例化 OplusCarReceiver 并调 `onReceive(ctx, Intent(INIT_OPLUS_SDK))`，
 *      复刻车联那条广播的效果（外部 sendBroadcast 会被 receiver 的
 *      `com.oppo.permission.safe.BLUETOOTH` 权限拦掉，只能进程内直调）。
 *   2. **闹钟保底**：充电期间每 15 分钟用宿主 UID 的 `setAndAllowWhileIdle` 排一次
 *      显式广播到小牛自己无权限导出的 [TARGET_RECEIVER]；进程被杀也能靠系统闹钟
 *      冷启动宿主，再由 [installReceiverHook] 挂在 `ActivityThread.handleReceiver`
 *      上识别自定义 action，原地再调一次 SDK 初始化。数据超过 45 分钟没更新
 *      就停止续排，不拿过期状态无限唤醒。
 *
 * ===== 稳定性 =====
 *
 * 宿主是网易易盾加固包：
 *   - 钩子只挂 framework 的 `ActivityThread.handleReceiver`，不触碰加固类；
 *   - 反射加载 OplusCarReceiver 放在 Application 就绪之后的后台/主线程消息里，
 *     任何一步失败都只写日志，绝不向宿主抛异常；
 *   - 状态落在宿主自己的 `niu_ocs_boost` prefs 与外部日志 `NiuNine/ocs_boost.log`，
 *     方便 root/adb 排查。
 */
object OcsBoost {

    /** 闹钟广播用的私有 action，只有本模块的 handleReceiver 钩子认它。 */
    private const val ACTION_BOOST = "com.niunine.theme.action.OCS_BOOST"

    /** 手动唤醒附加在 [ACTION_BOOST] 上：true = 绕过开关直接触发一次（2.21.0）。 */
    private const val EXTRA_MANUAL = "manual"
    private const val HOST_PKG = "com.niu.cloud"

    /**
     * 闹钟广播的落点：manifest 导出、无权限、跑在主进程的 widget Provider。
     * 收到未知 action 时 AppWidgetProvider 默认直接忽略，不会产生副作用。
     */
    private const val TARGET_RECEIVER = "com.niu.appwidget.widget.AppWidgetInfoSmall"

    private const val PREFS = "niu_ocs_boost"
    private const val K_CHARGING = "charging"
    private const val K_LAST_SEEN = "last_seen"
    private const val K_ALARM_AT = "alarm_at"
    private const val K_LAST_INIT_AT = "last_init_at"
    private const val K_FIRES = "fires"
    private const val REQ_CODE = 0x9C03

    /** 充电期间保底重试间隔（与 FcWatchdog 的 15 分钟对齐）。 */
    private const val INTERVAL_MS = 15 * 60 * 1000L

    /** 同一进程内两次初始化之间的最小间隔，避免充电边沿与闹钟叠在一起重复调。 */
    private const val MIN_TRIGGER_GAP_MS = 5_000L

    /** 数据新鲜度上限（与 FcWatchdog / FcEngine 的 45 分钟对齐）。 */
    private const val DATA_FRESH_MS = 45 * 60 * 1000L

    /** 单次充电最多保底唤醒次数，防止数据一直不更新时无限续排。 */
    private const val MAX_FIRES = 24

    private const val ACTION_INIT = "oppo.intent.action.opluscarlink.INIT_OPLUS_SDK"
    private const val RECEIVER_CLS = "com.coloros.ocs.carlink.inner.OplusCarReceiver"
    private const val TRACE_FILE = "ocs_boost.log"

    private val main = Handler(Looper.getMainLooper())
    private val hookInstalled = AtomicBoolean(false)
    private val triggerLock = Any()

    @Volatile
    private var fallbackCl: ClassLoader? = null

    @Volatile
    private var receiverIntentField: Field? = null

    @Volatile
    private var lastTriggerAt = 0L

    /**
     * 上一次应用过的 officialBoost 开关值（null = 本进程还没应用过）。
     * ConfigBridge 每次配置推送都会调 [onConfigChanged]，靠它区分「开关真的变了」
     * 与「只是别的配置项变了」—— 后者不该重复调 SDK。
     */
    @Volatile
    private var appliedEnabled: Boolean? = null

    // ------------------------------------------------------------ 轨迹日志

    private fun trace(ctx: Context, msg: String) {
        runCatching {
            val dir = ctx.getExternalFilesDir("NiuNine") ?: File(ctx.filesDir, "NiuNine")
            dir.mkdirs()
            val f = File(dir, TRACE_FILE)
            if (f.exists() && f.length() > 32_000L) {
                f.writeText(f.readText().takeLast(16_000))
            }
            f.appendText("${System.currentTimeMillis()} $msg\n")
        }
        Kit.log("[ocs] $msg")
    }

    // ------------------------------------------------------------ 入口安装

    /**
     * 同步安装闹钟接收钩子（必须在包加载早期调用，赶在冷启动广播投递之前）。
     *
     * 钩 `ActivityThread.handleReceiver(ReceiverData)`：每次有广播投递到当前进程都会
     * 走到这里，onEnter 里只做一次 action 比对；命中 [ACTION_BOOST] 才触发官方强化。
     * 不拦截、不改返回值，原广播照常送达（那个 widget 接收器对未知 action 直接忽略）。
     */
    fun installReceiverHook(api: HookApi, cl: ClassLoader?) {
        if (!hookInstalled.compareAndSet(false, true)) return
        fallbackCl = cl
        runCatching {
            val at = Class.forName("android.app.ActivityThread")
            val m = at.declaredMethods.firstOrNull {
                it.name == "handleReceiver" && it.parameterTypes.size == 1
            } ?: error("handleReceiver not found")
            m.isAccessible = true
            val ok = api.hook(
                target = m,
                id = "ocs-boost-handleReceiver",
                priority = 50,
                onEnter = { call ->
                    runCatching {
                        val data = call.arg(0) ?: return@runCatching
                        val f = receiverIntentField ?: runCatching {
                            data.javaClass.getDeclaredField("intent").apply {
                                isAccessible = true
                                receiverIntentField = this
                            }
                        }.getOrNull() ?: return@runCatching
                        val intent = runCatching { f.get(data) as? Intent }.getOrNull()
                            ?: return@runCatching
                        if (intent.action == ACTION_BOOST) {
                            onAlarmBroadcast(intent.getBooleanExtra(EXTRA_MANUAL, false))
                        }
                    }
                    null
                },
                onExit = null
            )
            Kit.log("[ocs] handleReceiver 钩子安装=$ok (${m.declaringClass.name}#${m.name})")
            if (!ok) hookInstalled.set(false)
        }.onFailure {
            hookInstalled.set(false)
            Kit.log("[ocs] handleReceiver 钩子安装失败", it)
        }
    }

    /** 宿主 Application 就绪后调用（Bootstrap 线程）。负责记一行轨迹并按需补排。 */
    fun onHostReady(ctx: Context) {
        runCatching {
            trace(
                ctx,
                "host ready officialBoost=${Config.officialBoost} fluidCloud=${Config.fluidCloud}"
            )
            if (Config.officialBoost) onConfigChanged(ctx)
        }.onFailure { Kit.log("[ocs] onHostReady 异常", it) }
    }

    /**
     * 配置热更新（模块设置页点开关 → ConfigBridge 推送 → Bootstrap.applyLive）。
     * 关掉立刻撤销闹钟；打开时如果落盘的充电状态仍新鲜就补一次触发并续排。
     */
    fun onConfigChanged(ctx: Context) {
        runCatching {
            val sp = prefs(ctx)
            val nowEnabled = Config.officialBoost
            val prev = appliedEnabled
            appliedEnabled = nowEnabled

            if (!nowEnabled) {
                cancelAlarm(ctx)
                sp.edit()
                    .putBoolean(K_CHARGING, false)
                    .putLong(K_ALARM_AT, 0L)
                    .putInt(K_FIRES, 0)
                    .apply()
                if (prev == true) trace(ctx, "官方流体云关闭：已撤销保底闹钟")
                return@runCatching
            }

            val now = System.currentTimeMillis()
            val was = sp.getBoolean(K_CHARGING, false)
            val lastSeen = sp.getLong(K_LAST_SEEN, 0L)
            val fresh = was && lastSeen > 0L && now - lastSeen <= DATA_FRESH_MS
            if (prev == true) {
                // 已经处于开启状态（只是配置别的项变了）：不重复调 SDK，只补排缺失的闹钟
                if (fresh) {
                    val at = sp.getLong(K_ALARM_AT, 0L)
                    if (at <= now) {
                        val next = now + INTERVAL_MS
                        schedule(ctx, next)
                        sp.edit().putLong(K_ALARM_AT, next).apply()
                    }
                }
                return@runCatching
            }

            trace(ctx, "官方流体云开启")
            if (fresh) {
                val at = sp.getLong(K_ALARM_AT, 0L)
                if (at <= now) {
                    val next = now + INTERVAL_MS
                    schedule(ctx, next)
                    sp.edit().putLong(K_ALARM_AT, next).apply()
                }
                trigger(ctx, "enabled")
            }
        }.onFailure { Kit.log("[ocs] onConfigChanged 异常", it) }
    }

    // ------------------------------------------------------------ 充电状态

    /**
     * 由 [FcEngine.publish] 在数据源每次给出真实充电状态时调用（与 fluidCloud 开关无关）。
     *
     * 只在 **false → true 的边沿**立即触发一次初始化并排保底闹钟；充电期间数据源
     * 持续报 true 时只续 `last_seen`（供闹钟判断是否还有新鲜观测），不重复调 SDK。
     * 数据源报 false 时立即撤闹钟。
     */
    fun onStatus(charging: Boolean) {
        runCatching {
            val ctx = Kit.currentApplication() ?: return@runCatching
            if (!isEnabled(ctx)) return@runCatching
            val sp = prefs(ctx)
            val now = System.currentTimeMillis()
            val was = sp.getBoolean(K_CHARGING, false)

            if (charging) {
                // 数据源可能每秒报一次：last_seen 最多 10 秒落一次盘，避免每秒写 prefs
                val lastSeen = sp.getLong(K_LAST_SEEN, 0L)
                if (!was || now - lastSeen >= 10_000L) {
                    sp.edit()
                        .putBoolean(K_CHARGING, true)
                        .putLong(K_LAST_SEEN, now)
                        .apply()
                }
                val alarmAt = sp.getLong(K_ALARM_AT, 0L)
                if (!was) {
                    trace(ctx, "检测到开始充电 → 立即触发一次，并排 ${INTERVAL_MS / 60000} 分钟保底闹钟")
                    sp.edit().putInt(K_FIRES, 0).apply()
                    trigger(ctx, "charging-start")
                    val next = now + INTERVAL_MS
                    schedule(ctx, next)
                    sp.edit().putLong(K_ALARM_AT, next).apply()
                } else if (alarmAt <= now) {
                    // 闹钟被清掉 / 上次没排上：补排一次（不会主动提前触发）
                    val next = now + INTERVAL_MS
                    schedule(ctx, next)
                    sp.edit().putLong(K_ALARM_AT, next).apply()
                    trace(ctx, "保底闹钟缺失，已补排 at=$next")
                }
            } else if (was) {
                cancelAlarm(ctx)
                sp.edit()
                    .putBoolean(K_CHARGING, false)
                    .putLong(K_ALARM_AT, 0L)
                    .putInt(K_FIRES, 0)
                    .apply()
                trace(ctx, "检测到停止充电 → 撤销保底闹钟")
            }
        }.onFailure { Kit.log("[ocs] onStatus 异常", it) }
    }

    // ------------------------------------------------------------ 闹钟处理

    /** handleReceiver 钩子命中 [ACTION_BOOST] 时调用（主线程，Application 已就绪）。 */
    private fun onAlarmBroadcast(manual: Boolean = false) {
        val ctx = runCatching { Kit.currentApplication() }.getOrNull()
        if (ctx == null) {
            runCatching { Class.forName("android.app.ActivityThread") }.getOrNull()?.let { at ->
                runCatching {
                    val thread = at.getDeclaredMethod("currentActivityThread").invoke(null)
                    val app = thread?.javaClass?.getDeclaredMethod("getApplication")
                        ?.apply { isAccessible = true }?.invoke(thread) as? Context
                    if (app != null) {
                        Kit.bindContext(app)
                        onAlarmBroadcast(manual)
                    } else {
                        Kit.log("[ocs] 闹钟触发但 Application 尚未就绪，跳过本次")
                    }
                }.onFailure { Kit.log("[ocs] 闹钟取 Application 失败", it) }
            }
            return
        }
        onAlarmBroadcast(ctx, manual)
    }

    private fun onAlarmBroadcast(ctx: Context, manual: Boolean) {
        runCatching {
            if (manual) {
                // 2.21.0 手动唤醒：不看 officialBoost 开关，用户点了就立刻调一次 SDK 初始化。
                trace(ctx, "manual 收到（手动唤醒） enabled=${isEnabled(ctx)}")
                trigger(ctx, "manual")
                return@runCatching
            }
            val enabled = isEnabled(ctx)
            trace(ctx, "alarm 收到 enabled=$enabled")
            if (!enabled) return@runCatching

            val sp = prefs(ctx)
            val now = System.currentTimeMillis()
            val was = sp.getBoolean(K_CHARGING, false)
            val lastSeen = sp.getLong(K_LAST_SEEN, 0L)

            trigger(ctx, "alarm")

            val fresh = was && lastSeen > 0L && now - lastSeen <= DATA_FRESH_MS
            val fires = sp.getInt(K_FIRES, 0) + 1
            if (fresh && fires < MAX_FIRES) {
                val next = now + INTERVAL_MS
                schedule(ctx, next)
                sp.edit().putInt(K_FIRES, fires).putLong(K_ALARM_AT, next).apply()
                trace(ctx, "alarm 续排 at=$next fires=$fires")
            } else {
                sp.edit()
                    .putBoolean(K_CHARGING, false)
                    .putLong(K_ALARM_AT, 0L)
                    .putInt(K_FIRES, 0)
                    .apply()
                trace(ctx, "alarm 不再续排 fresh=$fresh fires=$fires")
            }
        }.onFailure { Kit.log("[ocs] 闹钟处理异常", it) }
    }

    private fun prefs(ctx: Context): android.content.SharedPreferences =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun isEnabled(ctx: Context): Boolean {
        if (Config.officialBoost) return true
        // 冷启动由闹钟拉起时，Bootstrap 线程可能还没来得及加载配置；直接读落盘缓存。
        val cached = runCatching { ConfigCache.load(ctx) }.getOrNull() ?: return false
        Config.apply(cached)
        return Config.officialBoost
    }

    private fun pending(ctx: Context): PendingIntent = PendingIntent.getBroadcast(
        ctx,
        REQ_CODE,
        Intent(ACTION_BOOST)
            .setComponent(ComponentName(HOST_PKG, TARGET_RECEIVER))
            .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    private fun schedule(ctx: Context, at: Long) {
        runCatching {
            val am = ctx.getSystemService(AlarmManager::class.java) ?: return
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, at, pending(ctx))
        }.onFailure { Kit.log("[ocs] 排保底闹钟失败", it) }
    }

    private fun cancelAlarm(ctx: Context) {
        runCatching { ctx.getSystemService(AlarmManager::class.java)?.cancel(pending(ctx)) }
    }

    // --------------------------------------------------------- SDK 初始化

    /**
     * 触发一次官方车联 SDK 初始化。
     *
     * 放到主线程执行（真实广播的 onReceive 也在主线程），并做 5 秒冷却去重；
     * 冷却状态双写内存 + prefs，进程被杀重启后也不会刚触发过又立刻触发。
     */
    private fun trigger(ctx: Context, reason: String) {
        val now = System.currentTimeMillis()
        val sp = prefs(ctx)
        synchronized(triggerLock) {
            val last = maxOf(sp.getLong(K_LAST_INIT_AT, 0L), lastTriggerAt)
            if (last > 0L && now - last < MIN_TRIGGER_GAP_MS) {
                trace(ctx, "trigger($reason) 冷却中 gap=${now - last}ms，跳过")
                return
            }
            lastTriggerAt = now
            sp.edit().putLong(K_LAST_INIT_AT, now).apply()
        }
        main.post { doSdkInit(ctx, reason) }
    }

    private fun doSdkInit(ctx: Context, reason: String) {
        runCatching {
            trace(ctx, "SDK 初始化开始 reason=$reason")
            val intent = Intent(ACTION_INIT).apply {
                setClassName(HOST_PKG, RECEIVER_CLS)
                addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            }
            val cls = loadReceiverClass(ctx)
            if (cls == null) {
                trace(ctx, "找不到 $RECEIVER_CLS（classloader 均失败）")
                val fallback = runCatching {
                    ctx.sendBroadcast(intent)
                    "sent"
                }.getOrElse { "${it.javaClass.simpleName}: ${it.message}" }
                trace(ctx, "尝试 sendBroadcast 结果=$fallback")
                return@runCatching
            }
            val receiver = runCatching {
                cls.getDeclaredConstructor().apply { isAccessible = true }.newInstance()
            }.recoverCatching {
                cls.getDeclaredConstructor().newInstance()
            }.getOrNull()
            if (receiver == null) {
                trace(ctx, "实例化 ${cls.name} 失败")
                return@runCatching
            }
            val m = cls.getMethod("onReceive", Context::class.java, Intent::class.java)
            val t0 = System.currentTimeMillis()
            runCatching { m.invoke(receiver, ctx, intent) }
                .onSuccess { trace(ctx, "SDK 初始化完成 耗时=${System.currentTimeMillis() - t0}ms") }
                .onFailure { e ->
                    val cause = (e as? InvocationTargetException)?.targetException ?: e
                    trace(
                        ctx,
                        "SDK 初始化异常 ${cause.javaClass.name}: ${cause.message} " +
                            "at ${cause.stackTrace.firstOrNull()?.toString()}"
                    )
                }
        }.onFailure { Kit.log("[ocs] doSdkInit 异常", it) }
    }

    private fun loadReceiverClass(ctx: Context): Class<*>? {
        val loaders = LinkedHashSet<ClassLoader>()
        runCatching { ctx.classLoader }.getOrNull()?.let { loaders.add(it) }
        runCatching { Thread.currentThread().contextClassLoader }.getOrNull()?.let { loaders.add(it) }
        fallbackCl?.let { loaders.add(it) }
        runCatching { ctx.applicationContext?.classLoader }.getOrNull()?.let { loaders.add(it) }
        for (l in loaders) {
            val c = runCatching { Class.forName(RECEIVER_CLS, false, l) }.getOrNull()
            if (c != null) {
                trace(ctx, "已加载 $RECEIVER_CLS via ${l.javaClass.name}")
                return c
            }
        }
        return null
    }
}
