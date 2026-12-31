package com.niunine.theme.fc

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import com.niunine.theme.Kit

/**
 * 宿主侧（com.niu.cloud 进程）的流体云**发送端** —— 只负责把数据甩出去。
 *
 * ===== 为什么现在不能由宿主发通知了 =====
 *
 * 2.15.x 一直有个说不通的现象：dumpsys 里字段全齐
 * （`template=ProgressStyle`、`requestPromotedOngoing=true`、`shortCriticalText=54%`、
 * `AppSettings promoted=true`），状态栏就是不长胶囊。
 *
 * 根因最后找到了，而且是硬性的：**Android 16 要求发通知的 App 自己在 manifest 里
 * 声明 `android.permission.POST_PROMOTED_NOTIFICATIONS`**。真机对比 dumpsys：
 *
 *     com.niu.cloud       → 只有 POST_NOTIFICATIONS，没有 promoted 那条
 *     com.fluidcloud.niu  → POST_PROMOTED_NOTIFICATIONS: granted=true   ← 所以它能出胶囊
 *     com.niunine.theme   → 一条都没有
 *
 * 宿主的 APK 是加固过的小牛官方包，我们不可能改它的 manifest，
 * 所以「借宿主的身份发通知」这条路从原理上就是死的。
 *
 * 那就换个身份：**数据在宿主进程里读，通知由模块 App 自己发**。
 * 模块的 manifest 是我们自己的，权限想加就加。
 *
 * 代价是中间多一次跨进程广播 —— 但这件事本来就很轻：数据在 Theming 的秒级轮询里
 * 顺手拿到，[FcEngine] 已经做了「四项都没变就不发」的去重，真正跨进程的只有
 * 电量变化的那一下，以及 5 分钟一次的心跳。
 */
object FcRemote {

    /** 模块 App 侧的接收器，显式指定组件，避免被包可见性/隐式广播限制坑掉。 */
    private const val TARGET_PKG = "com.niunine.theme"
    private const val TARGET_CLS = "com.niunine.theme.fc.FcReceiver"


    const val ACTION = "com.niunine.theme.action.FC"

    const val OP_SHOW = "show"
    const val OP_CANCEL = "cancel"

    /**
     * 2.19.0：唤醒事件，照「充电助手」（com.fluidcloud.niu）的 `event=wake` 做法。
     *
     * 宿主进程活着时每 60 秒发一次，小牛切前台（onResume）时也发一次。
     * 模块收到后：用落盘的真实状态续一次 → 向宿主请求刷新 → 宿主据实重推。
     * 这样即使模块进程刚被系统清掉，宿主（前台/常驻）也能把它叫回来。
     */
    const val OP_WAKE = "wake"

    /**
     * 把一份车况推给模块 App。
     *
     * 用**显式 ComponentName** 而不是只 setPackage：宿主（小牛）在 Android 11+ 的
     * 包可见性里看不见本模块（它的 APK 我们改不了，加不了 `<queries>`），
     * 只有显式点名组件才不依赖可见性解析。
     *
     * `FLAG_INCLUDE_STOPPED_PACKAGES` 是为了「模块 App 没在跑」时也能把它叫醒 ——
     * 我们的接收器不在常驻进程里，平时就是停着的，这正是设计意图：
     * 不需要前台服务、不需要保活，通知发出去之后由 system_server 持有。
     */
    fun push(ctx: Context, st: FcStatus) {
        if (!st.useful) return
        send(
            ctx, OP_SHOW,
            battery = st.battery ?: -1,
            rangeKm = st.rangeKm ?: -1,
            minutes = st.minutes ?: -1,
            charging = when (st.charging) {
                true -> 1
                false -> 0
                null -> -1
            },
            at = st.at,
            power = st.powerW ?: -1,
            powerAt = st.powerAt,
        )
    }

    /** 充电结束 / 用户关开关时撤下卡片。 */
    fun cancel(ctx: Context) {
        send(ctx, OP_CANCEL)
    }

    /** 2.19.0：唤醒模块（宿主保活 / 前台时发），语义见 [OP_WAKE]。 */
    fun wake(ctx: Context, reason: String) {
        send(ctx, OP_WAKE)
        Kit.log("[fc] 已发唤醒 reason=$reason")
    }

    private fun send(
        ctx: Context,
        op: String,
        battery: Int = -1,
        rangeKm: Int = -1,
        minutes: Int = -1,
        charging: Int = -1,
        at: Long = 0L,
        power: Int = -1,
        powerAt: Long = 0L
    ) {
        runCatching {
            val i = Intent(ACTION).apply {
                component = ComponentName(TARGET_PKG, TARGET_CLS)
                addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                putExtra("op", op)
                putExtra("battery", battery)
                putExtra("rangeKm", rangeKm)
                putExtra("minutes", minutes)
                putExtra("charging", charging)
                putExtra("at", at)
                putExtra("power", power)
                putExtra("powerAt", powerAt)
            }
            /*
             * 2.19.0：回到「和充电助手一样」的单通道 —— 只发显式广播。
             *
             * 充电助手的 StatusDispatcher 也是这一条路：Intent(action)
             * .setClassName(模块包, 接收器) + FLAG_INCLUDE_STOPPED_PACKAGES，
             * 没有任何绑定服务 / Provider（其 dex 里没有 startForeground / bindService）。
             *
             * 之前试过、真机走不通的路记在这里免得再踩：
             *   - bindService 到模块导出服务：宿主里返回 false（绑定被系统拒）；
             *   - startService 到模块导出服务：Background start not allowed；
             *   - ContentResolver.call 到模块导出 Provider：宿主 APK 没法加
             *     `<queries>`，包可见性过滤下 Unknown authority。
             */
            val viaBc = runCatching {
                ctx.sendBroadcast(i)
                true
            }.getOrElse { false }
            if (op != OP_WAKE) {
                Kit.log("[fc] 已推送 op=$op battery=$battery range=$rangeKm charging=$charging power=$power viaBc=$viaBc")
            }
        }.onFailure {
            Kit.log("[fc] 跨进程推数据失败：${it.javaClass.simpleName} ${it.message}")
        }
    }

    /**
     * 模块 App 那侧是不是真的有资格发流体云。
     *
     * 注意这个判断只能在**模块 App 自己的进程**里做才有意义 ——
     * 在宿主进程里调，问的是「小牛电动有没有这个权限」，答案永远是 false。
     * 这里留着只是给宿主日志一个提示位，别拿它当决策依据。
     */
    fun hostSideHint(): String = "通知由模块 App 发（宿主无 promoted 权限）"
}
