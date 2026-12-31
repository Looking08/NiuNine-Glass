package com.niunine.theme.ui

import android.view.View
import android.widget.TextView
import com.niunine.theme.R
import com.niunine.theme.fc.FcLocal
import com.niunine.theme.fc.MiIsland

/**
 * 充电上岛二级菜单页（2.26.2 起由「流体云」改名；三个子入口）。
 *
 *   - [FluidModuleActivity]：模块流体云（Android 16 Live Update；模块自己读车况、自己发通知）
 *   - [FluidOfficialActivity]：OPPO 流体云（2.26.2 前叫「官方流体云」；充电时唤醒官方车联 SDK + 手动唤醒）
 *   - [FluidIslandActivity]：小米超级岛（HyperOS 3+ 的 miui.focus.param 超级岛）
 *
 * 三者互相独立，允许同时开启。模块流体云与小米超级岛同时开时由 FcRoute 只显示超级岛。
 */
class FluidActivity : UiBase() {

    override fun layout() = R.layout.activity_fluid

    override fun subtitle() = "充电上岛 · 三种模式"

    override fun afterView() {
        findViewById<View>(R.id.cardModuleFluid)?.setOnClickListener {
            open(FluidModuleActivity::class.java)
        }
        findViewById<View>(R.id.cardOfficialFluid)?.setOnClickListener {
            open(FluidOfficialActivity::class.java)
        }
        findViewById<View>(R.id.cardMiIsland)?.setOnClickListener {
            open(FluidIslandActivity::class.java)
        }
        bindFooter()
        refresh()
    }

    override fun onResume() {
        super.onResume()
        runCatching { refresh() }
    }

    private fun refresh() {
        val fluidOn = prefs.getBoolean("fluidCloud", false)
        val boostOn = prefs.getBoolean("officialBoost", false)
        val miOn = prefs.getBoolean("miIsland", false)

        renderBadge(findViewById(R.id.tvModuleFluidBadge), fluidOn)
        findViewById<TextView>(R.id.tvModuleFluidState)?.text = when {
            !fluidOn -> "未启用 · 模块自己读取车况并发通知"
            else -> "已启用 · " + runCatching { FcLocal.shortState(this) }
                .getOrElse { "状态读取失败" }
        }

        renderBadge(findViewById(R.id.tvOfficialFluidBadge), boostOn)
        findViewById<TextView>(R.id.tvOfficialFluidState)?.text = when {
            !boostOn -> "未启用 · 唤醒官方车联充电流体云"
            else -> "已启用 · 充电时自动唤醒，可手动唤醒官方卡片"
        }

        renderBadge(findViewById(R.id.tvMiIslandBadge), miOn)
        findViewById<TextView>(R.id.tvMiIslandState)?.text = when {
            !miOn -> "未启用 · HyperOS 状态栏超级岛，其他系统退回模块卡片"
            else -> "已启用 · " + runCatching { MiIsland.shortState(this) }
                .getOrElse { "状态读取失败" }
        }
    }
}
