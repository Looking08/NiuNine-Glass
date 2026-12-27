package com.niunine.theme.ui

import android.view.View
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import com.niunine.theme.ConfigBridge
import com.niunine.theme.R

/**
 * 主题优化的详情页（2.17.0 从首页拆出来）。
 *
 * 内容与上一版首页的「卡片一」完全一致 —— 这次改的只是信息架构，
 * 没有动任何开关的语义。所以这里保留原来的注释要点：
 *
 *   - 所有开关写进 `config` 这份 SharedPreferences，再由 [ConfigBridge] 推给宿主；
 *   - 改完都要**重开小牛**才看得到效果（主题是整棵 View 树的事，不像流体云能即时生效）。
 */
class ThemeActivity : UiBase() {

    override fun layout() = R.layout.activity_theme

    /*
     * 副标题只留「作用于哪个包」这一句。
     * 「改完重开小牛生效」原本也在这儿，结果在 1440px 宽上折成两行，
     * 头部的渐变下沿被顶下去 —— 移到卡片的说明里更合适。
     */
    override fun subtitle() = "主题优化 · 作用于 com.niu.cloud"

    override fun afterView() {
        bindTheme()
        bindFooter()
    }

    private fun bindTheme() {
        val badge = findViewById<TextView>(R.id.tvThemeBadge)

        val swTheme = findViewById<Switch>(R.id.swTheme)
        swTheme.isChecked = prefs.getBoolean("enableTheme", true)
        swTheme.setOnCheckedChangeListener { _, v ->
            prefs.edit().putBoolean("enableTheme", v).apply()
            ConfigBridge.push(this)
            renderBadge(badge, v)
            // 总开关关掉时，底下的细分项变灰：它们写了也不会生效，
            // 让人以为「还能调」是误导。
            dimSubRows(v)
        }

        bindSwitch(R.id.swRadius, "radiusLift", true)
        bindSwitch(R.id.swGlass, "dockFloating", true)
        bindSwitch(R.id.swFont, "nineFont", true)
        bindSwitch(R.id.swRename, "renameTabs", true)

        val valText = findViewById<TextView>(R.id.tvGlassVal)
        val bar = findViewById<SeekBar>(R.id.sbGlass)
        val strength = prefs.getInt("glassStrength", 80).coerceIn(0, 100)
        bar.progress = strength
        valText.text = strength.toString()
        bar.setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                valText.text = p.toString()
            }

            override fun onStartTrackingTouch(sb: SeekBar?) = Unit

            // 只在松手时落盘：拖动过程里每帧都写 prefs 会触发大量跨进程同步
            override fun onStopTrackingTouch(sb: SeekBar?) {
                prefs.edit().putInt("glassStrength", (sb?.progress ?: 80).coerceIn(0, 100)).apply()
                ConfigBridge.push(this@ThemeActivity)
            }
        })

        renderBadge(badge, swTheme.isChecked)
        dimSubRows(swTheme.isChecked)
    }

    /** 总开关关闭时把细分项压暗。用 alpha 不用 isEnabled —— 保持可点，避免用户以为界面卡死。 */
    private fun dimSubRows(on: Boolean) {
        val a = if (on) 1f else 0.38f
        listOf(R.id.swRadius, R.id.swGlass, R.id.swFont, R.id.swRename, R.id.sbGlass)
            .forEach { findViewById<View>(it)?.alpha = a }
        findViewById<TextView>(R.id.tvGlassVal)?.alpha = a
    }

    private fun bindSwitch(id: Int, key: String, def: Boolean) {
        val sw = findViewById<Switch>(id)
        sw.isChecked = prefs.getBoolean(key, def)
        sw.setOnCheckedChangeListener { _, v ->
            prefs.edit().putBoolean(key, v).apply()
            // 推给宿主进程：能即时生效的就即时生效，不能的（主题整树）也会在下次启动读到
            ConfigBridge.push(this)
        }
    }
}
