package com.niunine.theme.ui

import android.view.View
import android.widget.TextView
import com.niunine.theme.R
import com.niunine.theme.fc.FcLocal

/**
 * 流体云二级菜单页（2.21.0）：只做入口，不再直接放设置。
 *
 * 两个子入口：
 *   - [FluidModuleActivity]：模块流体云（模块自己读车况、自己发通知）
 *   - [FluidOfficialActivity]：官方流体云（充电时唤醒官方车联 SDK + 手动唤醒）
 *
 * 两种模式互相独立，允许同时开启，方便对照效果。
 */
class FluidActivity : UiBase() {

    override fun layout() = R.layout.activity_fluid

    override fun subtitle() = "流体云 · 两种模式"

    override fun afterView() {
        findViewById<View>(R.id.cardModuleFluid)?.setOnClickListener {
            open(FluidModuleActivity::class.java)
        }
        findViewById<View>(R.id.cardOfficialFluid)?.setOnClickListener {
            open(FluidOfficialActivity::class.java)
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
    }
}
