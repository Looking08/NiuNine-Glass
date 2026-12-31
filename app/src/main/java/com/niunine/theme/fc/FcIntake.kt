package com.niunine.theme.fc

import android.content.Context
import android.content.Intent
import android.util.Log

/**
 * 模块 App 侧「收到车况推送」的**唯一处理入口**（2.18.9 从 FcReceiver 里拆出来）。
 *
 * 目前唯一的通道是显式广播 `FcReceiver`；拆出来是为了以后多通道（服务 / Provider）
 * 好接。这里用落盘的 `last_handled` 签名去重：签名由
 * `op|at|battery|rangeKm|minutes|charging|power` 组成，同一条数据重复到达时第二次跳过。
 */
internal object FcIntake {

    private const val TAG = "NiuNineFc"
    private const val PREFS = "fc_state"
    private const val K_LAST_HANDLED = "last_handled"

    fun handle(ctx: Context, intent: Intent?) {
        if (intent == null || intent.action != FcRemote.ACTION) return

        runCatching {
            val op = intent.getStringExtra("op") ?: FcRemote.OP_SHOW
            // 2.19.0：唤醒事件不参与签名去重（每次唤醒都要走一遍续期 + 请求刷新）
            if (op == FcRemote.OP_WAKE) {
                FcWatchdog.onWake(ctx)
                return
            }
            val sig = "$op|${intent.getLongExtra("at", 0L)}|" +
                    "${intent.getIntExtra("battery", -1)}|" +
                    "${intent.getIntExtra("rangeKm", -1)}|" +
                    "${intent.getIntExtra("minutes", -1)}|" +
                    "${intent.getIntExtra("charging", -1)}|" +
                    "${intent.getIntExtra("power", -1)}"

            val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            if (sp.getString(K_LAST_HANDLED, "") == sig) {
                Log.i(TAG, "重复投递，跳过：$sig")
                return
            }
            sp.edit().putString(K_LAST_HANDLED, sig).apply()

            when (op) {
                FcRemote.OP_CANCEL -> FcRoute.cancel(ctx)
                else -> FcRoute.show(ctx, parse(intent))
            }
        }.onFailure {
            Log.w(TAG, "处理推送失败：${it.javaClass.simpleName} ${it.message}", it)
        }
    }

    /**
     * 反序列化。
     *
     * 约定：**用 -1 表示「这一项没有」**，而不是用 0。原因是 0 在这里是有意义的值
     * （续航 0km、剩余 0 分钟都是真实状态），拿 0 当哨兵会把「真的 0」误判成「不知道」。
     * 电量额外卡 0..100 —— 越界数据一律当没有，宁可少显示也不显示假数据。
     */
    private fun parse(i: Intent): FcStatus {
        val battery = i.getIntExtra("battery", -1).takeIf { it in 0..100 }
        val rangeKm = i.getIntExtra("rangeKm", -1).takeIf { it >= 0 }
        val minutes = i.getIntExtra("minutes", -1).takeIf { it >= 0 }
        val charging = when (i.getIntExtra("charging", -1)) {
            1 -> true
            0 -> false
            else -> null
        }
        val powerW = FcStatus.validPower(i.getIntExtra("power", -1))
        val powerAt = i.getLongExtra("powerAt", 0L)
        return FcStatus(
            battery = battery,
            charging = charging,
            rangeKm = rangeKm,
            minutes = minutes,
            at = i.getLongExtra("at", 0L),
            powerW = powerW,
            powerAt = if (powerW != null) powerAt else 0L,
        )
    }
}
