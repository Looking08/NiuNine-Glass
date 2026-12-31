package com.niunine.theme.ui

import android.content.Intent
import android.provider.Settings
import android.widget.Switch
import android.widget.TextView
import com.niunine.theme.ConfigBridge
import com.niunine.theme.R
import com.niunine.theme.fc.FcWatchdog
import com.niunine.theme.fc.MiIsland

/**
 * 小米超级岛三级设置页（2.24.0）。
 *
 * 只管 `miIsland` 开关：真实车况的采集、跨进程推送、看门狗续期都和模块流体云共用
 * （宿主侧门禁是 `Config.fcActive = fluidCloud || miIsland`），区别只在模块 App 发通知时
 * 走 [MiIsland]（HyperOS 3）还是退回 [com.niunine.theme.fc.FcLocal]。
 *
 * 状态行里的「是否支持岛 / 焦点通知权限」需要查 SystemProperties 和跨进程调 SystemUI，
 * 所以放在后台线程刷新，绝不阻塞主线程。
 */
class FluidIslandActivity : UiBase() {

    override fun layout() = R.layout.activity_fluid_island

    override fun subtitle() = "小米超级岛 · HyperOS 3"

    override fun afterView() {
        bindSwitch()
        bindButtons()
        bindFooter()
    }

    private fun bindSwitch() {
        val sw = findViewById<Switch>(R.id.swMiIsland)
        sw.isChecked = prefs.getBoolean("miIsland", false)
        refresh()

        sw.setOnCheckedChangeListener { _, v ->
            prefs.edit().putBoolean("miIsland", v).apply()
            ConfigBridge.push(this)
            if (!v) {
                runCatching { MiIsland.cancel(this) }
                if (!prefs.getBoolean("fluidCloud", false)) runCatching { FcWatchdog.cancel(this) }
            } else {
                runCatching { FcWatchdog.ensure(this) }
            }
            refresh(saved = true)
        }
    }

    private fun bindButtons() {
        findViewById<TextView>(R.id.btnIslandTest)?.setOnClickListener {
            if (!MiIsland.notifyEnabled(this)) {
                toast("还没有通知权限，先点下面的「打开本应用通知设置」")
                return@setOnClickListener
            }
            val supported = MiIsland.supported(this)
            val ok = MiIsland.showDemo(this)
            toast(
                when {
                    !ok -> "发不出去，看日志 NiuNineFc"
                    supported -> "已发出，看一眼状态栏 / 通知栏"
                    else -> "当前系统不是 HyperOS 3，超级岛无法显示，仅作为普通通知发出"
                }
            )
        }

        findViewById<TextView>(R.id.btnIslandNotify)?.setOnClickListener {
            runCatching {
                startActivity(
                    Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                        .putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                )
            }.onFailure {
                runCatching { startActivity(Intent(Settings.ACTION_SETTINGS)) }
                    .onFailure { toast("打不开系统设置，请手动到系统设置里找本应用的通知权限") }
            }
        }
    }

    /** 状态行：开关关着说「未启用」，开着则后台查系统能力 + 焦点通知权限。 */
    private fun refresh(saved: Boolean = false) {
        val on = prefs.getBoolean("miIsland", false)
        renderBadge(findViewById(R.id.tvIslandBadge), on)
        val state = findViewById<TextView>(R.id.tvIslandState) ?: return

        when {
            saved -> state.text = "已保存　·　重开小牛电动后生效"
            !on -> state.text = "未启用 · 需要小米 HyperOS 3 并给本应用开启「焦点通知」权限"
            else -> {
                state.text = "读取系统状态…"
                Thread {
                    val txt = runCatching { MiIsland.stateText(this) }
                        .getOrElse { "状态读取失败：${it.javaClass.simpleName}" }
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) state.text = txt
                    }
                }.start()
            }
        }
    }

    override fun onResume() {
        super.onResume()
        runCatching { refresh() }
        if (prefs.getBoolean("miIsland", false)) runCatching { FcWatchdog.ensure(this) }
    }
}
