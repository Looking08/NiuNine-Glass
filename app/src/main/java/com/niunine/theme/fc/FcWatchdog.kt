package com.niunine.theme.fc

import android.app.AlarmManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * 模块 App 自己的**看门狗闹钟**（2.18.9），照「充电助手」（com.fluidcloud.niu）的
 * ChargeMonitor 做法补上的那一环。
 *
 * ===== 为什么光靠宿主推还不够 =====
 *
 * 小牛电动进程通过显式广播把车况推过来。可一旦模块 App 的进程被系统回收，
 * ColorOS 16 的 `OplusAppStartupManager` 会直接拦掉「广播拉起 FcReceiver」：
 *
 *     W OplusAppStartupManager: prevent start com.niunine.theme,
 *       cmp ComponentInfo{com.niunine.theme/com.niunine.theme.fc.FcReceiver}
 *       by broadcast com.niu.cloud callingUid 10380, scenePriority = 0
 *
 * 真机实测：广播确实没被送达（通知不出现）。而替代通道也都试过走不通：
 * startService 被系统拒（Background start not allowed），导出 Provider 被包可见性
 * 挡在 Unknown authority。
 *
 * 系统闹钟（AlarmManager.setAndAllowWhileIdle）不受这套拦截影响：闹钟一到，
 * 模块自己的 [FcAlarmReceiver] 被拉起（进程变活），这时：
 *
 *   1. 给宿主的动态接收器（FcEngine.registerRefreshResponder）发一个刷新请求；
 *   2. 宿主收到后把**当前真实状态**再推一次（或已不在充电就发 cancel）；
 *   3. 此时模块进程是活的，广播能正常送达；通知也就跟着刷新 / 撤下。
 *
 * 只要 fluidCloud 开关开着，这个闹钟就一直按 15 分钟转一圈（关机/重装后由
 * [FcBootReceiver] 重新排上），相当于模块自愈。
 *
 * ===== 2.19.0：参数对齐充电助手 =====
 *   - 间隔 15 分钟（它的 watchdogMin 默认 15），不再每次推送都往前挪闹钟，
 *     而是「已经排着就不动」—— 老版本每次 show 都把闹钟重置成 now+4min，
 *     结果只要宿主还在推，闹钟永远不响；
 *   - 落盘状态的新鲜窗口 45 分钟（它的 staleMin 默认 45）。
 */
object FcWatchdog {

    private const val TAG = "NiuNineFc"
    const val ACTION_ALARM = "com.niunine.theme.action.FC_ALARM"
    const val ACTION_REFRESH = "com.niunine.theme.action.FC_REFRESH"
    private const val HOST_PKG = "com.niu.cloud"
    private const val INTERVAL_MS = 15 * 60 * 1000L
    private const val REQ_CODE = 0x9C02

    private const val PREFS = "fc_state"
    private const val K_ALARM_AT = "alarm_at"

    /**
     * 落盘的「最近一份真实状态」最多还能被看门狗重发多久。
     * 超过这个年龄说明宿主也有一阵子没给过真实读数了，不能再拿旧状态续命。
     */
    private const val STORED_FRESH_MS = 45 * 60 * 1000L

    /**
     * 看门狗轨迹：写到模块自己的 filesDir，root/adb 可读、不依赖 logcat。
     *
     * 真机上 ColorOS 会把后台 App 的 Log.i 丢出 logcat，闹钟到底有没有执行、
     * 停在哪一步，只看 logcat 是一片空白 —— 排查时吃过这个亏，所以留一份文件轨迹。
     */
    private fun trace(ctx: Context, msg: String) {
        runCatching {
            val f = java.io.File(ctx.filesDir, "fc_trace.log")
            if (f.length() > 32_000L) f.writeText(f.readText().takeLast(16_000))
            f.appendText("${System.currentTimeMillis()} $msg\n")
        }
    }

    /** 与 FluidActivity 里开关读的是同一份 prefs（名字必须是 config）。模块流体云或小米超级岛任一开着都算启用。 */
    private fun enabled(ctx: Context): Boolean = runCatching {
        val sp = ctx.getSharedPreferences("config", Context.MODE_PRIVATE)
        sp.getBoolean("fluidCloud", false) || sp.getBoolean("miIsland", false)
    }.getOrDefault(false)

    /**
     * 排下一次闹钟；开关关着就什么都不做。
     *
     * 与充电助手 ensurePolling 一样：已经排着且还没到点就不再重排（它的
     * `alarmScheduled` + `nextAlarmAt`）。否则高频推送会把闹钟无限往后推、永远不响。
     * 重启后 AlarmManager 里的闹钟会丢，[FcBootReceiver] 走 force=true 强制重排。
     */
    fun ensure(ctx: Context, force: Boolean = false) {
        runCatching {
            if (!enabled(ctx)) return
            val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            val at = sp.getLong(K_ALARM_AT, 0L)
            if (!force && at > now + 1_000L) return
            val am = ctx.getSystemService(AlarmManager::class.java) ?: return
            val next = now + INTERVAL_MS
            am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, next, pending(ctx))
            sp.edit().putLong(K_ALARM_AT, next).apply()
        }.onFailure { Log.w(TAG, "看门狗排程失败：${it.message}") }
    }

    /** 用户关掉流体云开关时，把闹钟也停掉，别留着空转。 */
    fun cancel(ctx: Context) {
        runCatching {
            ctx.getSystemService(AlarmManager::class.java)?.cancel(pending(ctx))
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(K_ALARM_AT, 0L).apply()
        }
    }

    private fun pending(ctx: Context): PendingIntent = PendingIntent.getBroadcast(
        ctx,
        REQ_CODE,
        Intent(ctx, FcAlarmReceiver::class.java).setAction(ACTION_ALARM),
        PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
    )

    /** 闹钟响了：先用落盘的真实状态续一次，再请宿主对齐，最后排下一次。 */
    fun onAlarm(ctx: Context) {
        runCatching {
            trace(ctx, "alarm 触发 enabled=${enabled(ctx)}")
            if (!enabled(ctx)) {
                Log.i(TAG, "看门狗：开关已关，停止")
                return
            }
            // 闹钟已响：清掉排程标记，下一步 ensure 才会重新排
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(K_ALARM_AT, 0L).apply()

            // ① 先拿落盘的最近一份真实状态原地续上（与充电助手的 onTick -> render 对应）。
            //    宿主广播可能被 ColorOS 拦在门外，但通知还挂在系统里；这一步把它的
            //    超时续上，同时不引入任何新数字（数字仍是宿主上次推来的真实读数）。
            val reposted = runCatching { repostFromStore(ctx) }.getOrDefault(false)
            trace(ctx, "repostFromStore=$reposted")

            // ② 请宿主把当前真实状态再推一次（模块此时是活的，广播能送达）
            requestRefresh(ctx)

            // ③ 排下一次
            ensure(ctx)
            trace(ctx, "已排下一次")
        }.onFailure {
            Log.w(TAG, "看门狗处理失败：${it.message}")
            trace(ctx, "onAlarm 异常 ${it.javaClass.simpleName} ${it.message}")
        }
    }

    /**
     * 宿主唤醒（2.19.0）：对齐充电助手 ChargeMonitor.onWake。
     *
     * 宿主每 60 秒（[com.niunine.theme.fc.FcHost]）或小牛切前台时发来 `op=wake`：
     * 先把落盘的真实状态续上 → 确保看门狗闹钟排着 → 向宿主请求刷新（宿主据实重推）。
     */
    fun onWake(ctx: Context) {
        runCatching {
            trace(ctx, "wake 触发 enabled=${enabled(ctx)}")
            if (!enabled(ctx)) return
            val reposted = runCatching { repostFromStore(ctx) }.getOrDefault(false)
            trace(ctx, "wake repostFromStore=$reposted")
            ensure(ctx)
            requestRefresh(ctx)
        }.onFailure {
            Log.w(TAG, "唤醒处理失败：${it.message}")
            trace(ctx, "onWake 异常 ${it.javaClass.simpleName} ${it.message}")
        }
    }

    /** 给宿主的动态接收器（FcEngine.registerRefreshResponder）发刷新请求。 */
    private fun requestRefresh(ctx: Context) {
        runCatching {
            val req = Intent(ACTION_REFRESH)
                .setPackage(HOST_PKG)
                .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
            ctx.sendBroadcast(req)
            trace(ctx, "已发刷新请求")
        }.onFailure {
            Log.w(TAG, "刷新请求发送失败：${it.message}")
            trace(ctx, "刷新请求失败 ${it.javaClass.simpleName} ${it.message}")
        }
    }

    /**
     * 从落盘状态里重发一次通知。只有**确实在充电**、且那份读数的 `at`
     * 距今不超过 [STORED_FRESH_MS] 才发；否则什么都不做（宁可不显示）。
     *
     * 落盘格式见 FcLocal.show：
     * `battery|charging|rangeKm|minutes|at|postedAt|powerW|powerAt`。
     * 兼容旧版前 6 段（没有功率）的记录。
     */
    private fun repostFromStore(ctx: Context): Boolean {
        val sp = ctx.getSharedPreferences("fc_state", Context.MODE_PRIVATE)
        val raw = sp.getString("last_status", null) ?: return false
        val p = raw.split("|")
        if (p.size < 6) return false
        val charging = p[1] == "true"
        val at = p[4].toLongOrNull() ?: 0L
        val now = System.currentTimeMillis()
        if (!charging || at <= 0L || now - at > STORED_FRESH_MS) return false
        // 功率只在「抓到它的那一刻起 5 分钟内」可信 —— 充电功率随曲线变化，
        // 看门狗续期不能把半小时前的功率当成当前功率重新挂出来。
        val rawPower = p.getOrNull(6)?.toIntOrNull()
        val rawPowerAt = p.getOrNull(7)?.toLongOrNull() ?: 0L
        val power = FcStatus.validPower(rawPower)?.takeIf {
            rawPowerAt > 0L && now - rawPowerAt <= FcStatus.POWER_FRESH_MS
        }
        val st = FcStatus(
            battery = p[0].toIntOrNull()?.takeIf { it in 0..100 },
            charging = true,
            rangeKm = p[2].toIntOrNull()?.takeIf { it >= 0 },
            minutes = p[3].toIntOrNull()?.takeIf { it >= 0 },
            at = at,
            powerW = power,
            powerAt = if (power != null) rawPowerAt else 0L,
        )
        FcRoute.show(ctx, st)
        return true
    }
}
