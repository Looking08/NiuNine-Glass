package com.niunine.theme.fc

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 开机 / 模块更新后重新排上看门狗闹钟（2.18.9）。
 *
 * AlarmManager 里排的闹钟在重启后会清空，这里补回来；开关关着时 [FcWatchdog.ensure]
 * 自己会跳过，不会白排。与「充电助手」的 BootReceiver 是同一个套路。
 */
class FcBootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        when (intent.action) {
            Intent.ACTION_BOOT_COMPLETED,
            Intent.ACTION_LOCKED_BOOT_COMPLETED,
            Intent.ACTION_MY_PACKAGE_REPLACED -> FcWatchdog.ensure(ctx, force = true)
        }
    }
}
