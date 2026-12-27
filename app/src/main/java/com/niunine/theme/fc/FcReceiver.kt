package com.niunine.theme.fc

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 模块 App 侧的**广播入口**：接住宿主（小牛进程）推过来的车况，交给 [FcIntake] 处理。
 *
 * ===== 为什么是一个「裸接收器」而不是前台服务 =====
 *
 * 试过前台服务那套（为了让悬浮窗常驻），代价很大：常驻进程、电池优化白名单、
 * ColorOS 后台清理、前台通知要不要显示……而且用户已经明确否掉了「自绘一个
 * 长得像胶囊的窗口」。原生流体云根本不需要常驻：
 *
 *   - 通知一旦 notify 出去就由 system_server 持有，本进程死不死都不影响显示；
 *   - 数值变了宿主会再推一次（显式广播 + FLAG_INCLUDE_STOPPED_PACKAGES，见 FcRemote）；
 *   - 没有前台服务，就没有「通知权限没给时前台服务起不来」这类破事。
 *
 * 每次只活几十毫秒，发完就退出，是最省电也最不容易被 ROM 判定成后台常驻的形态。
 *
 * ===== 为什么不抛异常 =====
 *
 * 宿主是网易易盾加固的小牛官方包，本模块挂在里面；模块 App 自己虽然没加固，
 * 但 `onReceive` 里任何未捕获异常都会在崩溃日志里留一条「NiuNine 崩了」，
 * 用户第一反应是模块有问题。所有路径都在 [FcIntake] 里 runCatching 吞掉，只留日志。
 */
class FcReceiver : BroadcastReceiver() {

    override fun onReceive(ctx: Context, intent: Intent) {
        FcIntake.handle(ctx, intent)
    }
}
