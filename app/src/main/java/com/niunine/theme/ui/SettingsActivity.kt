package com.niunine.theme.ui

import android.view.View
import android.widget.TextView
import com.niunine.theme.ConfigBridge
import com.niunine.theme.R
import com.niunine.theme.fc.FcLocal
import com.niunine.theme.fc.MiIsland

/**
 * 模块 App 首页（2.17.0）：**只放两个入口**。
 *
 * ===== 为什么又要改一次 =====
 *
 * 2.14.25 把「一个 TextView」改成两张卡片，方向是对的，但开关全摊在首页上：
 * 主题那张塞了 5 个 Switch + 一条滑杆，流体云那张塞了按钮和两段长说明。
 * 结果是首页拉得很长，用户想开个流体云，得先从「玻璃强度 80」和「MiSans 字体」
 * 上面滚过去 —— 这两件事其实毫无关系。
 *
 * 现在首页只回答一个问题：「我要改哪一块」。
 * 每张卡给：功能名、一句话现状、状态徽章、右箭头。点进去才是完整设置。
 *
 * ===== 状态为什么在 onResume 里刷 =====
 *
 * 用户从详情页返回时，开关可能已经变了。如果只在 onCreate 刷一次，
 * 回到首页会看到「已关闭」而实际已经开了 —— 这种不一致比不显示更糟。
 */
class SettingsActivity : UiBase() {

    override fun layout() = R.layout.activity_settings

    override fun subtitle() = "小牛电动 · 九号主题 / 充电上岛"

    override fun afterView() {
        // 两张卡整块可点，不只有右边那个箭头
        findViewById<View>(R.id.cardTheme)?.setOnClickListener {
            open(ThemeActivity::class.java)
        }
        findViewById<View>(R.id.cardFluid)?.setOnClickListener {
            open(FluidActivity::class.java)
        }

        bindFooter()

        // 打开首页就推一次配置。用户可能刚重启过、宿主还没收到过任何东西，
        // 这一下能顺手把宿主「叫醒同步」，比让用户自己琢磨「要不要重开」体面。
        ConfigBridge.push(this)
    }

    override fun onResume() {
        super.onResume()
        runCatching { refresh() }
    }

    private fun refresh() {
        // ---------------- 主题 ----------------
        val themeOn = prefs.getBoolean("enableTheme", true)
        renderBadge(findViewById(R.id.tvThemeBadge), themeOn)

        findViewById<TextView>(R.id.tvThemeState)?.text = if (!themeOn) {
            "已关闭，小牛保持原样"
        } else {
            /*
             * 摘要只列**开着**的项，最多三项，多出来的折成「+1」。
             * 全列出来会把一行撑成两行 —— 2.17.1 换成 OPPO Sans 之后字宽变了，
             * 「液态玻璃 · 圆角 · MiSans · 九号文案」正好在「九号」后面断行，
             * 屏幕上孤零零挂一个「文案」，比不写还难看。
             * 这张卡存在的意义是「扫一眼知道开了哪些」，不是替代详情页。
             */
            val on = ArrayList<String>(4)
            if (prefs.getBoolean("dockFloating", true)) on.add("液态玻璃")
            if (prefs.getBoolean("radiusLift", true)) on.add("圆角")
            if (prefs.getBoolean("nineFont", true)) on.add("MiSans")
            if (prefs.getBoolean("renameTabs", true)) on.add("九号文案")
            when {
                on.isEmpty() -> "已启用，但没有开启任何细分项"
                on.size <= 3 -> on.joinToString(" · ")
                else -> on.take(3).joinToString(" · ") + " +${on.size - 3}"
            }
        }

        // ---------------- 充电上岛 ----------------
        val fluidOn = prefs.getBoolean("fluidCloud", false)
        val boostOn = prefs.getBoolean("officialBoost", false)
        val miOn = prefs.getBoolean("miIsland", false)
        renderBadge(findViewById(R.id.tvCloudBadge), fluidOn || boostOn || miOn)
        val modes = ArrayList<String>(3)
        if (miOn) modes.add("小米超级岛")
        if (fluidOn) modes.add("模块流体云")
        if (boostOn) modes.add("OPPO 流体云")
        findViewById<TextView>(R.id.tvCloudState)?.text = when {
            modes.isEmpty() -> "未启用"
            modes.size == 1 -> when {
                miOn -> "小米超级岛 · " + runCatching { MiIsland.shortState(this) }.getOrElse { "已启用" }
                fluidOn -> "模块流体云 · " + FcLocal.shortState(this)
                else -> "OPPO 流体云 · 已启用"
            }
            else -> modes.joinToString(" + ") + " 已启用"
        }
    }
}
