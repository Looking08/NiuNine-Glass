package com.niunine.theme.ui

import android.content.ComponentName
import android.content.Intent
import android.util.Log
import android.widget.Switch
import android.widget.TextView
import com.niunine.theme.ConfigBridge
import com.niunine.theme.R

/**
 * OPPO 流体云三级设置页（2.21.0 起叫「官方流体云」，2.26.2 改名 OPPO 流体云）。
 *
 * 设置项：
 *   - 开关 officialBoost：充电时自动唤醒官方 OPPO 车联 SDK 初始化 + 闹钟保底；
 *   - 手动唤醒按钮：不用等充电边沿，立刻让小牛进程再调一次 INIT_OPLUS_SDK。
 *
 * 手动唤醒不经过 ConfigBridge，而是直接向宿主发一条显式广播
 * `com.niunine.theme.action.OCS_BOOST`（目标是小牛 manifest 导出、无权限的
 * AppWidgetInfoSmall；被宿主进程内 ActivityThread.handleReceiver 钩子截获，
 * 见 fc/OcsBoost.kt）。即使 officialBoost 没开，只要模块在宿主进程里注入了，
 * 这个钩子也一直在，所以手动唤醒同样有效。
 */
class FluidOfficialActivity : UiBase() {

    override fun layout() = R.layout.activity_fluid_official

    override fun subtitle() = "OPPO 流体云 · 唤醒官方车联卡片"

    override fun afterView() {
        bindOfficialBoost()
        bindManualWake()
        bindFooter()
    }

    private fun bindOfficialBoost() {
        val sw = findViewById<Switch>(R.id.swOfficialBoost)
        sw.isChecked = prefs.getBoolean("officialBoost", false)
        refreshBoost()

        sw.setOnCheckedChangeListener { _, v ->
            prefs.edit().putBoolean("officialBoost", v).apply()
            ConfigBridge.push(this)
            refreshBoost(savedHint = true)
        }
    }

    private fun refreshBoost(savedHint: Boolean = false) {
        val on = prefs.getBoolean("officialBoost", false)
        renderBadge(findViewById(R.id.tvOfficialBadge), on)
        findViewById<TextView>(R.id.tvOfficialState)?.text = when {
            !on -> "未启用"
            savedHint -> "已保存　·　重开小牛电动后生效"
            else -> "已启用　·　充电时自动唤醒官方车联流体云并初始化"
        }
    }

    private fun bindManualWake() {
        findViewById<TextView>(R.id.btnOfficialWake)?.setOnClickListener {
            val sent = runCatching {
                sendBroadcast(
                    Intent(ACTION_BOOST)
                        .setComponent(ComponentName(HOST_PKG, TARGET_RECEIVER))
                        .addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES)
                        .putExtra(EXTRA_MANUAL, true)
                )
                true
            }.getOrElse {
                Log.w(TAG, "发送手动唤醒广播失败", it)
                false
            }
            if (sent) {
                Log.i(TAG, "已发送手动唤醒广播 manual=true")
                toast("已发送唤醒请求，稍等一下看状态栏（5 秒内只会触发一次）")
            } else {
                toast("发送失败，看日志 NiuNine")
            }
        }
    }

    private companion object {
        const val TAG = "NiuNine"
        const val ACTION_BOOST = "com.niunine.theme.action.OCS_BOOST"
        const val EXTRA_MANUAL = "manual"
        const val HOST_PKG = "com.niu.cloud"

        /**
         * 与 OcsBoost.TARGET_RECEIVER 保持一致：
         * 小牛 manifest 导出、无权限、主进程的 AppWidgetProvider，
         * 收到未知 action 默认忽略，不会产生副作用。
         */
        const val TARGET_RECEIVER = "com.niu.appwidget.widget.AppWidgetInfoSmall"
    }
}
