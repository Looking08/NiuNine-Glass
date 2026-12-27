package com.niunine.theme.fc

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/**
 * 看门狗闹钟的落点（2.18.9）。只由 [FcWatchdog] 自己的显式 PendingIntent 触发，
 * exported=false，外部调不到。
 */
class FcAlarmReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action == FcWatchdog.ACTION_ALARM) FcWatchdog.onAlarm(ctx)
    }
}
