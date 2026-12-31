package com.niunine.theme.fc

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import com.niunine.theme.Config
import com.niunine.theme.Kit
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 流体云的数据入口 —— 极薄的一层，只做「去重 + 节流 + 甩给模块 App」。
 *
 * ===== 为什么不再自己抓数据 =====
 *
 * 2.15.0 第一版是 hook `TextView.setText` 从界面上抠数字。花了不少时间，结论是**不可行**：
 *
 *  - 车况页的大号数字是**逐位渲染**的：`100` 被拆成 `1` / `0` / `0` 三个 TextView，
 *    日志里能看到的只有 `text='1`、`text='4` 这种单字符；
 *  - 页面上还有一堆看起来像电量的干扰项，实测踩到两个：
 *      `cardSmartExamineValue` = `100%`（这是**电池健康度**，不是电量）
 *      `batteryConsumeValueTv` = `2%`（这是**平均耗电**，id 里还带 battery，最容易误伤）
 *  - 一旦认错，卡片上就是一条看起来完全合理的假数据 —— 这是本项目最不能接受的事。
 *
 * 而正确来源其实一直都在：车况页那个 `CarStateBatteryChargeView2`，
 * 模块为了画九号头部（[com.niunine.theme.NineHeadBlock]）早就在反射读它的
 * `k`（电量百分比）和 `o`（充电剩余 `-HH:MM`），两个字段的语义都经过真机交叉验证
 * （见 Theming.readCharge 的注释）。
 *
 * 所以现在：**Theming 每秒轮询时顺手把数据丢进来**，这里只管转发。
 * 没有任何针对文本的猜测，也不需要在宿主热路径上挂额外钩子。
 *
 * ===== 2.16.0：转发目标变了 =====
 *
 * 以前是直接调 `FcNotify.show()` 用**宿主**的身份发通知。这条路走不通
 * （宿主 manifest 没有 `POST_PROMOTED_NOTIFICATIONS`，永远 promote 不上去），
 * 现在改成推给模块 App 自己发，详见 [FcRemote] 与 [FcLocal] 的注释。
 */
object FcEngine {

    private var last: FcStatus? = null

    /** 上一次真正推出去的时间戳，用来做心跳。 */
    private var lastPushAt = 0L

    /**
     * 心跳间隔。
     *
     * 数值完全没变时也每隔这么久重推一次。理由：
     *   - promoted 通知在某些 ROM 上会被系统「降级」成普通常驻通知，
     *     定期重发能把提升状态续上；
     *   - 模块 App 的进程可能被 ColorOS 冻过，心跳顺便验证它还活着。
     * 5 分钟一次的成本可以忽略，换来的是「充电一整晚卡片不会中途消失」。
     */
    private const val HEARTBEAT_MS = 5 * 60 * 1000L

    private val worker = Executors.newSingleThreadExecutor { r ->
        Thread(r, "niu-fc").apply { isDaemon = true }
    }

    /** 最近一次「数据源真的给了读数」的时间戳（[publish] 被调用的时刻）。 */
    @Volatile
    private var lastDataAt = 0L

    /**
     * 数据新鲜度上限：看门狗只在这个窗口内替状态续期。
     *
     * 2.19.0 起对齐充电助手的 `staleMin` 默认值 45 分钟（它超过 45 分钟才撤卡）。
     * 充电过程中宿主即使暂时拿不到新报文（后台被限流 / 没进车况页），
     * 最近这份真实读数仍然可以作为「电量、续航」的参考继续显示；
     * 但超过 45 分钟就说明状态已经不可信，宁可撤下也不拿旧状态无限续命。
     */
    private const val DATA_FRESH_MS = 45 * 60 * 1000L

    /** 最近一次从 `charging_info` 抓到的充电功率（W）及其时间戳。 */
    @Volatile
    private var lastPowerW: Int? = null
    @Volatile
    private var lastPowerAt = 0L

    /** 功率/剩余时间先于充电状态到达时的暂存（5 分钟内有效）。 */
    @Volatile
    private var pendingPowerW: Int? = null
    @Volatile
    private var pendingPowerAt = 0L
    @Volatile
    private var pendingMinutes: Int? = null
    @Volatile
    private var pendingMinutesAt = 0L

    private const val PENDING_FRESH_MS = 5 * 60 * 1000L

    /** 当前仍新鲜的功率；过期（宿主不再拉 charging_info）就返回 null，不拿旧功率冒充当前功率。 */
    private fun freshPower(now: Long): Int? =
        FcStatus.validPower(lastPowerW)?.takeIf { lastPowerAt > 0L && now - lastPowerAt <= FcStatus.POWER_FRESH_MS }

    /** 用当前最新功率重新组一份状态快照（心跳 / 前台 / 退后台 / 看门狗续期共用）。 */
    private fun repushStatus(cur: FcStatus, now: Long): FcStatus {
        val pw = freshPower(now)
        return FcStatus(
            battery = cur.battery,
            charging = cur.charging,
            rangeKm = cur.rangeKm,
            minutes = cur.minutes,
            at = now,
            powerW = pw,
            powerAt = if (pw != null) lastPowerAt else 0L,
        )
    }

    @Volatile
    private var tickerStarted = false

    private val ticker = Executors.newSingleThreadScheduledExecutor { r ->
        Thread(r, "niu-fc-heartbeat").apply { isDaemon = true }
    }

    /**
     * 心跳看门狗（2.18.9）。
     *
     * 旧版的 5 分钟心跳挂在 [publish] 里 —— 只有数据源还在调用才轮得到它。
     * 但后台时宿主可能一阵子拿不到网络响应（或页面不在车况页、HTTP 被系统限流），
     * publish 就静默了，通知靠 `setTimeoutAfter(20min)` 到期自己消失，用户看到的是
     * 「充着充着流体云不见了」。
     *
     * 所以加一个宿主进程内的定时器（30 秒查一次）：只要还在充电、最近 10 分钟内
     * 确实收到过真实读数，就每 5 分钟把**最后一份真实状态**补推一次，把通知的超时续上。
     * 数据超过 10 分钟没更新就不再续期 —— 卡片最多再挂 20 分钟自动消失，
     * 不会把过期状态一直挂在状态栏。
     */
    private fun ensureTicker() {
        if (tickerStarted) return
        synchronized(this) {
            if (tickerStarted) return
            tickerStarted = true
            runCatching {
                ticker.scheduleWithFixedDelay({
                    runCatching {
                        val cur = last ?: return@runCatching
                        if (cur.charging != true) return@runCatching
                        val now = System.currentTimeMillis()
                        if (now - lastPushAt < HEARTBEAT_MS) return@runCatching
                        if (now - lastDataAt > DATA_FRESH_MS) return@runCatching
                        val ctx = Kit.currentApplication() ?: return@runCatching
                        lastPushAt = now
                        val repushed = repushStatus(cur, now)
                        FcRemote.push(ctx, repushed)
                        Kit.log("[fc] 看门狗续期 bat=${cur.battery} range=${cur.rangeKm} power=${freshPower(now)}W")
                    }
                }, 30L, 30L, TimeUnit.SECONDS)
            }
        }
    }

    /**
     * 由 `Theming.refreshNineHead` 的秒级轮询调用。
     *
     * @param battery  电量百分比，读不到就是 null
     * @param rangeKm  续航公里数，读不到就是 null
     * @param charging 是否在充电（由倒计时字段 `o` 判定，比布尔位可靠）
     * @param minutes  距充满还有多少分钟，null = 未知或已充满
     */
    fun publish(
        battery: Int?,
        rangeKm: Int?,
        charging: Boolean,
        minutes: Int?,
        powerW: Int? = null,
    ) {
        /*
         * 2.20.0 官方强化：只看真实充电状态，且独立于 fluidCloud 开关。
         * 放在 fluidCloud 门禁之前 —— 用户只开「官方强化」时也要能在这里拿到
         * 充电开始边沿并触发车联 SDK 初始化（否则单开官方强化永远等不到触发）。
         */
        if (Config.officialBoost) OcsBoost.onStatus(charging)

        /*
         * 调试开关 `fctest=1`：绕过 fluidCloud 开关，也绕过「只在充电时推」。
         *
         * 存在的理由很具体：验证「宿主 → 跨进程广播 → 模块 App 发通知」这条链路，
         * 必须让宿主真的发出一次广播，而它只在充电时才发。真车不在充电时
         * 就只能干等，或者去造假数据 —— 后者是本项目的红线。
         * 打开这个开关推的是**真实读数**，只是覆盖两条策略判断，
         * 所以不存在假数据问题。用完写回 flags.txt 即可，不重新编译。
         */
        val test = com.niunine.theme.Flags.on("fctest")
        if (!Config.fcActive && !test) return
        // 一项都拿不出手就什么都不做（也不要去撤别人已经显示的卡片）
        if (battery == null && rangeKm == null && !charging) return

        val now = System.currentTimeMillis()
        // 走到这里说明数据源给的是真读数：记下新鲜度并确保看门狗在跑
        lastDataAt = now
        ensureTicker()

        // 功率：只有「明确正在充电」且数据源给了合法瓦数才更新；没充电立刻清掉。
        val inPower = FcStatus.validPower(powerW)
        if (!charging) {
            lastPowerW = null
            lastPowerAt = 0L
            pendingPowerW = null
            pendingPowerAt = 0L
            pendingMinutes = null
            pendingMinutesAt = 0L
        } else if (inPower != null) {
            lastPowerW = inPower
            lastPowerAt = now
            pendingPowerW = inPower
            pendingPowerAt = now
        }
        if (charging && minutes != null && minutes > 0) {
            pendingMinutes = minutes
            pendingMinutesAt = now
        }
        // charging_info 可能比 index_info 先到：把还没过期的暂存读数补进来
        val effPower = if (charging) {
            freshPower(now) ?: FcStatus.validPower(pendingPowerW)?.takeIf {
                pendingPowerAt > 0L && now - pendingPowerAt <= PENDING_FRESH_MS
            }?.also { lastPowerW = it; lastPowerAt = pendingPowerAt }
        } else null
        val effMinutes = minutes ?: if (charging) {
            pendingMinutes?.takeIf { it > 0 && pendingMinutesAt > 0L && now - pendingMinutesAt <= PENDING_FRESH_MS }
        } else null

        val st = FcStatus(
            battery = battery,
            charging = charging,
            rangeKm = rangeKm,
            minutes = effMinutes,
            at = now,
            powerW = effPower,
            powerAt = if (effPower != null) lastPowerAt else 0L,
        )
        if (test) {
            Kit.log(
                "[fc] test 推送 bat=$battery range=$rangeKm charging=$charging min=$effMinutes " +
                    "power=${effPower}W cfg=fluid:${Config.fluidCloud}/mi:${Config.miIsland}"
            )
        }

        val p = last

        val same = p != null && st.battery == p.battery && st.charging == p.charging &&
                st.rangeKm == p.rangeKm && st.minutes == p.minutes &&
                st.powerW == p.powerW
        if (same && !test && now - lastPushAt < HEARTBEAT_MS) return

        last = st
        lastPushAt = now

        val ctx = Kit.currentApplication() ?: return
        worker.execute { dispatch(ctx, st, test) }
    }

    /**
     * 宿主拉 `v5/service/battery/charging_info` 时喂进来的实时充电信息。
     *
     * 这个接口才有**充电功率**（`data.power`，瓦）和**预计剩余时间**
     * （`data.remaining_time`，小时，如 `"1.80000000"` → 108 分钟）；
     * `index_info` / 车况页的 `o` 字段都只有电量、续航、剩余时间，没有功率。
     *
     * 本方法不改充电状态本身（充电与否仍以 `index_info.isCharging` / UI 为准），
     * 只在「当前确实在充电」时把功率/剩余时间替换进最近一份状态并立即重推。
     * 充电状态还没到就先暂存，等 `publish` 时再合并。
     *
     * @param power   充电功率（W），无效/读不到传 null
     * @param minutes 距充满分钟数，无效/读不到传 null
     */
    fun onChargingInfo(power: Int?, minutes: Int?) {
        val test = com.niunine.theme.Flags.on("fctest")
        if (!Config.fcActive && !test) return
        val now = System.currentTimeMillis()
        val pw = FcStatus.validPower(power)
        val mins = minutes?.takeIf { it > 0 }
        if (pw == null && mins == null) return

        if (pw != null) {
            pendingPowerW = pw
            pendingPowerAt = now
        }
        if (mins != null) {
            pendingMinutes = mins
            pendingMinutesAt = now
        }

        val cur = last ?: return
        if (cur.charging != true) return
        if (lastDataAt <= 0L || now - lastDataAt > DATA_FRESH_MS) return

        if (pw != null) {
            lastPowerW = pw
            lastPowerAt = now
        }
        val effPower = freshPower(now)
        val effMinutes = mins ?: cur.minutes
        val st = FcStatus(
            battery = cur.battery,
            charging = cur.charging,
            rangeKm = cur.rangeKm,
            minutes = effMinutes,
            at = now,
            powerW = effPower,
            powerAt = if (effPower != null) lastPowerAt else 0L,
        )
        val changed = st.powerW != cur.powerW || st.minutes != cur.minutes
        last = st
        lastDataAt = now
        if (!changed && now - lastPushAt < HEARTBEAT_MS) return

        lastPushAt = now
        val ctx = Kit.currentApplication() ?: return
        Kit.log("[fc] 充电信息 power=${effPower}W min=$effMinutes bat=${st.battery} range=${st.rangeKm}")
        worker.execute { dispatch(ctx, st) }
    }

    /**
     * 小牛回到前台时（[FcHost] 的 onResume 回调）立刻把手头的真实状态重推一次。
     *
     * 充电助手的 hookForeground 也是这个思路：用户一打开小牛，模块立刻拿到
     * 当前状态，不用等下一次网络报文。同样只推「新鲜且确实在充电」的数据。
     */
    fun onHostForeground(ctx: Context) {
        val cur = last ?: return
        val now = System.currentTimeMillis()
        if (!Config.fcActive) return
        if (cur.charging != true || now - lastDataAt > DATA_FRESH_MS) return
        lastPushAt = now
        worker.execute {
            dispatch(ctx, repushStatus(cur, now))
        }
        Kit.log("[fc] 前台重推 bat=${cur.battery} range=${cur.rangeKm} power=${freshPower(now)}W")
    }

    /**
     * 2.19.1：小牛整个退到后台瞬间（用户按 Home / 切走）立即重推一次。
     *
     * 这是「打开小牛 → 返回桌面自动弹出流体云」的关键一推：
     *   - ColorOS 的胶囊只为**新的 notify** 出现；只靠小牛在前台时的推送，
     *     回到桌面时没有新事件，胶囊不会补弹；
     *   - 这里不产生任何新读数，只是把刚在界面上拿到的同一份真实状态带新时间戳重发，
     *     让模块在退后台这一下走一次 notify，胶囊顺势弹出。
     *
     * 只认新鲜数据（[DATA_FRESH_MS] 内）：
     *   - 真在充电 → 重推，弹出胶囊；
     *   - 明确不在充电 → 发 cancel，保证桌面上不会挂一张过期的「充电中」；
     *   - 没数据 / 太旧 → 什么都不做。
     */
    fun onHostBackground(ctx: Context) {
        if (!Config.fcActive) return
        val cur = last ?: return
        val now = System.currentTimeMillis()
        if (now - lastDataAt > DATA_FRESH_MS) return
        when (cur.charging) {
            true -> {
                lastPushAt = now
                Kit.log("[fc] 退后台，重推弹出流体云 bat=${cur.battery} range=${cur.rangeKm}")
                worker.execute {
                    dispatch(ctx, repushStatus(cur, now))
                }
            }
            false -> {
                Kit.log("[fc] 退后台，当前未充电，撤下卡片")
                worker.execute { FcRemote.cancel(ctx) }
            }
            null -> Unit
        }
    }

    /**
     * 模块看门狗发来「请刷新」请求时的应答器（宿主进程里的动态接收器）。
     *
     * 为什么需要它：ColorOS 会拦「宿主广播拉起已死的模块进程」（见 FcWatchdog 的
     * 说明）。模块的闹钟把自己叫醒后发这个请求，宿主把当前真实状态再推一次；
     * 此时模块进程是活的，广播就能送达。
     *
     * 只应答真实且新鲜的状态：还在充电、且最近 [DATA_FRESH_MS] 内数据源确实给过
     * 读数才重推；否则一律发 cancel（数据过期或已不在充电时，绝不拿旧状态续命）。
     */
    @Volatile
    private var refreshRegistered = false

    fun registerRefreshResponder(ctx: Context) {
        if (refreshRegistered) return
        synchronized(this) {
            if (refreshRegistered) return
            refreshRegistered = true
            runCatching {
                val filter = IntentFilter(FcWatchdog.ACTION_REFRESH)
                val receiver = object : BroadcastReceiver() {
                    override fun onReceive(c: Context, i: Intent) {
                        Kit.log("[fc] 收到模块刷新请求")
                        onRefreshRequest(ctx)
                    }
                }
                if (android.os.Build.VERSION.SDK_INT >= 33) {
                    ctx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED)
                } else {
                    ctx.registerReceiver(receiver, filter)
                }
                Kit.log("[fc] 刷新应答器已注册")
            }.onFailure {
                refreshRegistered = false
                Kit.log("[fc] 刷新应答器注册失败：${it.javaClass.simpleName} ${it.message}")
            }
        }
    }

    private fun onRefreshRequest(ctx: Context) {
        val cur = last
        val now = System.currentTimeMillis()
        val fresh = Config.fcActive && cur != null && cur.charging == true &&
                now - lastDataAt <= DATA_FRESH_MS
        if (!fresh) {
            Kit.log("[fc] 应答刷新：无新鲜充电数据（last=${cur?.charging} age=${if (lastDataAt == 0L) -1 else now - lastDataAt}ms），撤下")
            worker.execute { FcRemote.cancel(ctx) }
            return
        }
        cur!!
        lastPushAt = now
        Kit.log("[fc] 应答刷新：重推 bat=${cur.battery} range=${cur.rangeKm}")
        worker.execute {
            dispatch(ctx, repushStatus(cur, now))
        }
    }

    /** 用户在设置页关掉开关时立刻撤下，不等下一次轮询。 */
    fun cancelNow() {
        last = null
        lastPushAt = 0L
        lastDataAt = 0L
        lastPowerW = null
        lastPowerAt = 0L
        pendingPowerW = null
        pendingPowerAt = 0L
        pendingMinutes = null
        pendingMinutesAt = 0L
        val ctx = Kit.currentApplication() ?: return
        worker.execute { FcRemote.cancel(ctx) }
    }

    /** 统一分发：充电（或测试）时推给模块 App 决定落点，否则撤下。 */
    private fun dispatch(ctx: Context, st: FcStatus, test: Boolean = false) {
        if (st.charging == true || test) {
            FcRemote.push(ctx, st)
        } else {
            FcRemote.cancel(ctx)
        }
    }
}
