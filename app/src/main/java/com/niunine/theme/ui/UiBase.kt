package com.niunine.theme.ui

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowInsetsController
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.niunine.theme.Config
import com.niunine.theme.R

/**
 * 三个页面（首页 / 主题详情 / 流体云详情）的公共骨架。
 *
 * ===== 为什么要有这一层 =====
 *
 * 2.17.0 把首页拆成「两个入口卡片 + 两个详情页」之后，同一段样板代码（边到边适配、
 * 字标字体、崩溃兜底页）要在三个 Activity 里各写一遍。抄三份的结果一定是
 * 改了一处忘了另外两处 —— 尤其是 inset 那段，写错了就是标题顶到状态栏图标上，
 * 而且只有真机上才看得出来。
 *
 * 所以这里只做三件事，子类只管「用哪个布局、绑哪些控件」：
 *   1. 边到边适配（状态栏图标改浅色、头部补 paddingTop、内容补 paddingBottom）
 *   2. 「NiuNine」字标套 MiSans Latin
 *   3. 兜底：onCreate 里任何一步炸了都退回纯文本页，绝不允许白屏
 *
 * 三个布局共用同一套 id（root / header / content / tvWordmark / tvSubtitle），
 * 所以这里的 findViewById 不需要子类操心。详情页多一个 btnBack，基类检测到就绑上。
 */
abstract class UiBase : Activity() {

    /**
     * 配置存储。
     *
     * 名字必须是 `config` —— 宿主那边读的是同一份（LSPosed 远程 prefs 不可用，
     * 实际走的 ConfigBridge 广播 + ConfigCache 落盘，见 ConfigBridge 的注释）。
     * 改名字等于两套配置各说各话，而且症状是「点了开关没反应」，极难查。
     */
    protected val prefs by lazy { getSharedPreferences("config", Context.MODE_PRIVATE) }

    /** 子类返回自己的布局。 */
    protected abstract fun layout(): Int

    /** 头部副标题。首页是「小牛电动 · 九号主题 / 流体云」，详情页是功能名。 */
    protected open fun subtitle(): String? = null

    /** 视图都就绪之后的绑定逻辑。抛异常会走兜底页。 */
    protected open fun afterView() {}

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        runCatching {
            /*
             * 2.17.1 起头部不再是深蓝渐变了 —— 用户明确说「不要头顶这一坨蓝色的东西」。
             * 现在整页跟 @color/bg 同色，标题用深色字，所以状态栏也要跟着改：
             * 原来清掉 LIGHT_STATUS_BARS（= 白图标配深底），现在反过来，
             * **设置**它，让系统画深色图标。不改的话深色字配白色图标，
             * 状态栏会白掉一片。
             */
            @Suppress("DEPRECATION")
            run { window.statusBarColor = 0xFFF2F4F8.toInt() }

            setContentView(layout())
            applyWindowInsets()

            subtitle()?.let { s ->
                findViewById<TextView>(R.id.tvSubtitle)?.text = s
            }

            // 详情页才有返回按钮。首页没有这个 id，findViewById 返回 null，跳过即可。
            findViewById<View>(R.id.btnBack)?.setOnClickListener { finish() }

            afterView()

            /*
             * 字体必须放在最后：afterView() 里会 setText / 改状态徽章颜色，
             * 个别控件还会 setTextAppearance 重建 typeface，早套就被覆盖回去了。
             *
             * 顺序也是刻意的 —— 先把整棵树刷成 OPPO Sans（九号的中文观感），
             * 再用 MiSans Latin 单独特写「NiuNine」字标（九号的拉丁观感）。
             */
            NineSans.applyTo(window.decorView)
            applyWordmark()
        }.onFailure { fallback(it) }
    }

    /**
     * 边到边适配。
     *
     * targetSdk = 36（Android 15 起）是**强制**边到边：内容直接铺到状态栏和导航栏底下。
     * 不处理 inset 的话，「NiuNine」标题会顶到状态栏图标上、页脚最后一行被手势条压住。
     *
     * 做法：头部加 paddingTop（这样渐变自己铺满状态栏，颜色连续），
     * 内容整体加 paddingBottom（避开导航栏）。用 systemWindowInset* 而不是
     * WindowInsets.Type —— minSdk 是 29，Type 那一套要 30 才有。
     */
    @Suppress("DEPRECATION")
    private fun applyWindowInsets() {
        /*
         * 页面底色现在是浅色（@color/bg），状态栏图标必须是**深色**才有对比。
         * 所以要 setAppearance(APPEARANCE_LIGHT_STATUS_BARS, APPEARANCE_LIGHT_STATUS_BARS) ——
         * 「设为 1，掩码也是 1」。上一版是深蓝头部，写的是 (0, mask) 把它关掉，
         * 这两个参数一旦搞反，状态栏图标就和背景同色，直接看不见。
         */
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.setSystemBarsAppearance(
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS,
                WindowInsetsController.APPEARANCE_LIGHT_STATUS_BARS
            )
        } else {
            window.decorView.systemUiVisibility =
                window.decorView.systemUiVisibility or View.SYSTEM_UI_FLAG_LIGHT_STATUS_BAR
        }

        val root = findViewById<ScrollView>(R.id.root) ?: return
        val header = findViewById<View>(R.id.header) ?: return
        val content = findViewById<View>(R.id.content) ?: return

        val baseTop = header.paddingTop
        val baseBottom = content.paddingBottom

        root.setOnApplyWindowInsetsListener { _, insets ->
            header.setPadding(
                header.paddingLeft,
                baseTop + insets.systemWindowInsetTop,
                header.paddingRight,
                header.paddingBottom
            )
            content.setPadding(
                content.paddingLeft,
                content.paddingTop,
                content.paddingRight,
                baseBottom + insets.systemWindowInsetBottom
            )
            insets
        }
    }

    /**
     * 「NiuNine」字标换成 MiSans Latin。
     *
     * 整页正文是 OPPO Sans（见 [NineSans]），但**字标不用**它 ——
     * 九号自己的拉丁字体就是 MiSans，中文交给系统 sans-serif 家族。
     * 「NiuNine」是纯 ASCII，正好能直接吃 MiSans，字形和九号的英文标题一模一样。
     * 所以在 [NineSans.applyTo] 之后单独覆盖这一个控件，顺序不能反。
     */
    private fun applyWordmark() {
        runCatching {
            val tf = Typeface.createFromAsset(assets, "fonts/MiSansLatin-Bold.otf")
            findViewById<TextView>(R.id.tvWordmark)?.typeface = tf
        }
    }

    protected fun toast(msg: String) {
        runCatching { Toast.makeText(this, msg, Toast.LENGTH_SHORT).show() }
    }

    /**
     * 页脚。版本号直接读 APK 的 versionName，不写死常量 ——
     * 之前 Config.VERSION 停在 1.0.6 而 build.gradle 已经改过，
     * 页脚印的是「常量里的版本」而不是「你手上这个包的版本」，排查时被误导过一次。
     */
    protected fun bindFooter() {
        val ver = runCatching {
            packageManager.getPackageInfo(packageName, 0).versionName
        }.getOrNull() ?: "?"
        findViewById<TextView>(R.id.tvFooter)?.text = buildString {
            append("v$ver　·　LSPosed 作用域勾选小牛电动后生效\n")
            append("日志 NiuNine/niunine.log")
        }
    }

    /**
     * 状态徽章。
     *
     * 用 alpha/颜色表达开与关，而不是靠文字 —— 用户在首页扫一眼两张卡，
     * 绿/灰比「已启用/已关闭」四个字更快。
     */
    protected fun renderBadge(
        tv: TextView?,
        on: Boolean,
        onText: String = "已启用",
        offText: String = "已关闭"
    ) {
        tv ?: return
        tv.text = if (on) onText else offText
        tv.setTextColor(getColor(if (on) R.color.ok else R.color.off))
        tv.backgroundTintList = ColorStateList.valueOf(
            getColor(if (on) R.color.ok_soft else R.color.off_soft)
        )
    }

    protected fun open(cls: Class<*>) {
        runCatching { startActivity(Intent(this, cls)) }
            .onFailure { toast("打不开：${it.javaClass.simpleName}") }
    }

    /**
     * 兜底：布局加载/绑定失败时退回纯文本页。
     *
     * 这个 App 是用户出事时唯一能进来的地方（宿主崩了、主题错乱了都靠它改配置），
     * 所以宁可丑，也不能白屏。顺带把 Config.describe() 打出来，排查时不用再连电脑。
     */
    private fun fallback(t: Throwable) {
        val pad = (16 * resources.displayMetrics.density).toInt()
        val body = buildString {
            appendLine("页面加载失败：")
            appendLine("${t.javaClass.name}: ${t.message}")
            appendLine()
            t.stackTrace.take(8).forEach { appendLine(it.toString()) }
            appendLine()
            appendLine(Config.describe())
        }
        setContentView(
            ScrollView(this).apply {
                addView(
                    LinearLayout(this@UiBase).apply {
                        orientation = LinearLayout.VERTICAL
                        gravity = Gravity.TOP
                        setPadding(pad, pad, pad, pad)
                        addView(
                            TextView(this@UiBase).apply {
                                text = body
                                setTextSize(TypedValue.COMPLEX_UNIT_SP, 12.5f)
                                setTextIsSelectable(true)
                            }
                        )
                    }
                )
            }
        )
        // 兜底页也要是同一套字体。这页是排查时唯一能看的东西，别让人先怀疑「怎么字都变了」。
        runCatching { NineSans.applyTo(window.decorView) }
    }
}
