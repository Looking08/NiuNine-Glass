package com.niunine.theme.fc

import android.content.Context
import android.util.Log

/**
 * 模块 App 侧的「这条车况该由哪条通道显示」路由器（2.24.0）。
 *
 * 之前只有一条通道（[FcLocal] 的 Android 16 Live Update），[FcIntake] 直接调它；
 * 2.24.0 加了小米超级岛（[MiIsland]）之后，同一个 [FcStatus] 有两个落点：
 *
 *   - `miIsland=true` 且系统是 HyperOS 3（[MiIsland.supported]）→ 发超级岛，撤掉 Live Update 卡片；
 *   - 否则只要 `miIsland` 或 `fluidCloud` 开着 → 发模块流体云（非小米系统上超级岛开关
 *     等于「用模块流体云」，不会因为不是小米手机就什么都不显示）。
 *
 * 两个开关都开且是 HyperOS 3 时只显示超级岛：同一份车况不该在状态栏叠两条通知。
 * 超时续期（[FcWatchdog]）、前台/后台唤醒最后都走这里，保证「发」和「续」是同一套判断。
 */
internal object FcRoute {

    private const val TAG = "NiuNineFc"

    fun show(ctx: Context, st: FcStatus) {
        if (!st.useful) return
        val p = ctx.getSharedPreferences("config", Context.MODE_PRIVATE)
        val mi = p.getBoolean("miIsland", false)
        val fluid = p.getBoolean("fluidCloud", false)

        if (mi && MiIsland.supported(ctx)) {
            FcLocal.dismissCard(ctx)
            val ok = MiIsland.show(ctx, st)
            if (!ok && fluid) {
                Log.w(TAG, "超级岛发送失败，退回模块流体云")
                FcLocal.show(ctx, st)
            }
            return
        }

        if (fluid || mi) {
            if (mi) Log.i(TAG, "非 HyperOS 3（岛=${MiIsland.islandFeature()} proto=${MiIsland.protocolVersion(ctx)}），超级岛退回模块流体云")
            MiIsland.dismissCard(ctx)
            FcLocal.show(ctx, st)
        }
    }

    /** 拔枪 / 退出充电：两条通道都无条件撤掉（不存在的 cancel 是空操作）。 */
    fun cancel(ctx: Context) {
        FcLocal.cancel(ctx)
        MiIsland.cancel(ctx)
    }
}
