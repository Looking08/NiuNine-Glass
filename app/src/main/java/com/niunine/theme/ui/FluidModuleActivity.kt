package com.niunine.theme.ui

import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.PowerManager
import android.provider.Settings
import android.widget.Switch
import android.widget.TextView
import com.niunine.theme.ConfigBridge
import com.niunine.theme.R
import com.niunine.theme.fc.FcLocal
import com.niunine.theme.fc.FcWatchdog

/**
 * 模块流体云三级设置页（2.21.0）：原来流体云页里「模块流体云」的设置整体搬到这里。
 * 只负责模块自己读取车况、发通知这条通道；与 OPPO 流体云互相独立，可同时开启。
 */
class FluidModuleActivity : UiBase() {

    override fun layout() = R.layout.activity_fluid_module

    override fun subtitle() = "模块流体云 · 充电时自动出现"

    override fun afterView() {
        bindCloud()
        bindBattery()
        bindTest()
        bindFooter()
    }

    // ---------------------------------------------------------------- 开关

    private fun bindCloud() {
        val sw = findViewById<Switch>(R.id.swFluid)
        sw.isChecked = prefs.getBoolean("fluidCloud", false)
        refresh()

        sw.setOnCheckedChangeListener { _, v ->
            prefs.edit().putBoolean("fluidCloud", v).apply()
            ConfigBridge.push(this)
            /* 网络数据源是在宿主启动时装/卸的（见 Bootstrap），所以改完必须重开小牛。
             * 这里直接说出来，别让用户以为「点了没反应」。 */
            findViewById<TextView>(R.id.tvCloudState)?.text = "已保存　·　重开小牛电动后生效"
            // 关掉时不能只等下一次轮询 —— 用户关完就想看到卡片消失；看门狗也一并停掉。
            // 打开时立刻把看门狗闹钟排上：之后即使模块进程被回收、宿主广播被 ColorOS
            // 拦下，闹钟到点也能把模块叫醒向宿主对齐状态（见 FcWatchdog）。
            if (!v) {
                runCatching { FcLocal.cancel(this) }
                runCatching { FcWatchdog.cancel(this) }
            } else {
                runCatching { FcWatchdog.ensure(this) }
            }
        }

        findViewById<TextView>(R.id.btnCloudNotify)?.setOnClickListener {
            // 先走一次运行时授权弹窗（Android 13+ 才有 POST_NOTIFICATIONS）。
            // 用户如果之前「拒绝且不再询问」，弹窗不会出现，那就只能跳系统设置 —— 两条都做。
            runCatching {
                if (Build.VERSION.SDK_INT >= 33 &&
                    checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) !=
                    PackageManager.PERMISSION_GRANTED
                ) {
                    requestPermissions(
                        arrayOf(android.Manifest.permission.POST_NOTIFICATIONS), REQ_NOTIFY
                    )
                }
            }
            openNotifySettings()
        }
    }

    /** 状态行：说人话，指出当前卡在哪一步。 */
    private fun refresh() {
        val badge = findViewById<TextView>(R.id.tvCloudBadge)
        val on = prefs.getBoolean("fluidCloud", false)
        renderBadge(badge, on)
        findViewById<TextView>(R.id.tvCloudState)?.text =
            if (!on) "未启用" else runCatching { FcLocal.stateText(this) }
                .getOrElse { "状态读取失败" }
        refreshBatteryState()
    }

    // ---------------------------------------------------------------- 后台保活

    /**
     * 后台保活：电池优化白名单（2.18.9）。
     *
     * 数据在宿主进程里读、通知在本模块发，中间靠一次跨进程推送。ColorOS 16 的
     * OplusAppStartupManager 会拦「后台广播拉起本模块」（日志：prevent start ...
     * FcReceiver by broadcast com.niu.cloud）。把本模块放进「忽略电池优化」白名单
     * 是系统允许我们做的、对省电影响最小的那一步，同作者的「充电助手」也是这么做的。
     *
     * 只发系统官方弹窗（ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS）；机型不认这个
     * Intent 时退回电池优化列表页，让用户自己找。不会静默去改任何系统设置。
     */
    private fun bindBattery() {
        findViewById<TextView>(R.id.btnCloudBattery)?.setOnClickListener {
            if (isIgnoringBattery()) {
                toast("已经在电池优化白名单里了")
                return@setOnClickListener
            }
            val direct = runCatching {
                startActivity(
                    Intent(
                        Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                        Uri.parse("package:$packageName")
                    )
                )
                true
            }.getOrElse { false }
            if (!direct) {
                runCatching { startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)) }
                    .onFailure { toast("打不开系统设置，请手动在电池设置里允许本应用后台运行") }
            }
        }
        refreshBatteryState()
    }

    private fun isIgnoringBattery(): Boolean = runCatching {
        getSystemService(PowerManager::class.java).isIgnoringBatteryOptimizations(packageName)
    }.getOrDefault(false)

    private fun refreshBatteryState() {
        val ignored = isIgnoringBattery()
        findViewById<TextView>(R.id.tvCloudBatteryState)?.text =
            if (ignored) "后台保活：已在电池优化白名单（后台推送不受待机冻结影响）"
            else "后台保活：尚未加入电池优化白名单 —— 锁屏 / 待机时系统可能拦截后台唤醒"
        findViewById<TextView>(R.id.btnCloudBattery)?.text =
            if (ignored) "已在电池优化白名单" else "允许后台运行（忽略电池优化）"
    }

    /** 跳到**本模块**的通知设置（不是小牛的）。 */
    private fun openNotifySettings() {
        runCatching {
            startActivity(
                Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
            )
        }.onFailure {
            runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
        }
    }

    // ---------------------------------------------------------------- 测试

    private fun bindTest() {
        findViewById<TextView>(R.id.btnCloudTest)?.setOnClickListener {
            /*
             * 这里**不检查** fluidCloud 开关。
             *
             * 一开始加了「先把上面的开关打开」的拦截，想了想是错的：
             * 测试按钮要回答的问题正是「这套东西在我手机上到底能不能显示」，
             * 用户完全可能想先看一眼效果、再决定要不要长期开着。
             * 拦着他必须先开开关，等于强迫他在没验证的情况下做选择。
             *
             * 只拦真正的硬约束：没有通知权限，通知根本发不出去。
             */
            if (!FcLocal.notifyEnabled(this)) {
                toast("还没有通知权限，先点下面的「打开通知设置」")
                return@setOnClickListener
            }
            val ok = FcLocal.showDemo(this)
            toast(if (ok) "已发出，看一眼状态栏" else "发不出去，看日志 NiuNineFc")
        }
    }

    // ---------------------------------------------------------------- 生命周期

    override fun onResume() {
        super.onResume()
        // 用户可能刚从系统设置里授权回来，回来这一下必须刷新，否则文案还是旧结论。
        runCatching { refresh() }
        // 开关开着就顺手确认闹钟还排着（比如重装/清理数据后）
        if (prefs.getBoolean("fluidCloud", false)) runCatching { FcWatchdog.ensure(this) }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int, permissions: Array<out String>, grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_NOTIFY) runCatching { refresh() }
    }

    private companion object {
        /** 请求 POST_NOTIFICATIONS 的 requestCode。 */
        const val REQ_NOTIFY = 0x9C01
    }
}
