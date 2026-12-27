package com.niunine.theme.ui

import android.content.Context
import android.graphics.Paint
import android.graphics.Typeface
import android.util.Log
import android.view.View
import android.view.ViewGroup
import android.widget.TextView

/**
 * 模块 App 的界面字体 —— 「九号同款」。
 *
 * ===== 为什么之前改不动，这次能改 =====
 *
 * 2.17.0 之前 styles.xml 里写过 `android:fontFamily="sans-serif"`，实测无效，当时的结论是
 * 「OPPO 在 fontconfig 层把默认字族整个换掉，应用内点名 sans-serif 也会被映射成宋体」。
 * 这个结论**一半对一半错**：ColorOS 确实换掉了**默认字族**（用户把 current_typeface_name
 * 设成了 OPPO Serif，所以模块的正文一直是宋体），但 `/system/fonts` 里的
 * `SysSans-Hans-Regular.ttf`（OPPO Sans 4.0 SC，真正的黑体）**一直都在**。
 * 默认名解析不到它，不代表它不存在 —— 只要给一个**具体文件**的 Typeface，
 * 系统就绕开默认字族映射，直接用这个文件。这就是本类的全部原理。
 *
 * ===== 为什么是 OPPO Sans，而不是 MiSans =====
 *
 * 把九号 6.10.13 的 APK（335 MB）解开，字体只有四个：
 *
 *     assets/fonts/MiSansLatin-{Regular,Medium,Bold}.otf   ← 只有拉丁字形
 *     res/RVa.ttf                                          ← 3KB 图标字体
 *
 * **九号自己没有中文字体**。它的中文是 WebView / 系统字族渲染出来的，
 * 而 WebView 的 CSS `sans-serif` 走的是 fontconfig 的 sans-serif 家族
 * = SysSans-Hans = OPPO Sans 4.0 SC。真机截图也对得上：系统默认明明是 OPPO Serif，
 * 九号界面里的中文却是黑体 —— 说明它就是显式走了 sans-serif 家族。
 *
 * 所以「九号同款」在这台机器上 = **OPPO Sans 4.0 SC**，不是 MiSans。
 * 字标「NiuNine」仍然用 MiSans Latin（九号自己的拉丁字体，纯 ASCII，见 UiBase.applyWordmark），
 * 正文用 OPPO Sans —— 两者拼起来才是九号屏幕上的真实观感。
 *
 * ===== 字体从哪来、为什么是子集 =====
 *
 * 原始文件 `/system/fonts/SysSans-Hans-Regular.ttf` 有 **23.6 MB**，是可变字体
 * （wght 100–700、opsz 1010–1090），不可能整个塞进模块 APK。
 * 处理流程：
 *
 *   1. fontTools varLib.instancer 把 wght 轴钳到 400 / 600 两个静态实例；
 *   2. pyftsubset 只保留「源码里出现过的字符 + ASCII + Latin-1 + GB2312 一级常用字
 *      + 常用标点/箭头/全角形式」，共 5270 个码位；
 *   3. 丢掉 hinting、DSIG/GDEF/GSUB/GPOS/STAT，两个文件各 1.1 MB（压缩后约 0.6 MB）。
 *
 * **为什么留 GB2312 一级 3755 字**：界面上的文案是写死的，按理子集到源码字符就够，
 * 但 `t.message`、别的 App 的 label、版本号这些是**运行时**拼进来的，缺字形就是豆腐块。
 * 3755 个常用字把这类意外兜住了，多花的空间不到 300KB，值。
 *
 * ===== 怎么用 =====
 *
 * 只有一句话：`NineSans.applyTo(window.decorView)`，整棵树遍历一遍。
 * 必须在 `setContentView` + 各页 `afterView()` **之后**调 —— 页面流程里可能
 * `setTextAppearance` 或重建控件，早调会被覆盖掉。
 *
 * 字标除外（UiBase 在遍历之后再把 tvWordmark 套回 MiSans），否则「NiuNine」会变成
 * OPPO Sans 的拉丁字形，和九号对不上。
 */
object NineSans {

    private const val TAG = "NiuNineFont"

    private const val F_REGULAR = "fonts/NineSansSC-Regular.ttf"
    private const val F_MEDIUM = "fonts/NineSansSC-Medium.ttf"

    @Volatile private var regular: Typeface? = null
    @Volatile private var medium: Typeface? = null
    @Volatile private var loaded = false

    /**
     * 逐字缓存「这个字体有没有这个字形」，避免每个 TextView 每帧都问一次。
     * 两个字重分开缓存 —— 合成一个 map 会让「400 没有、600 有」的字被误判。
     */
    private val glyphCacheRegular = HashMap<Int, Boolean>()
    private val glyphCacheMedium = HashMap<Int, Boolean>()

    private val checkRegular = Paint()
    private val checkMedium = Paint()

    /**
     * 加载字体。失败就保持系统字体 —— 丑一点，但绝不白屏。
     * 失败原因一定打日志：2.16.x 的 canPostPromoted 就是 catch 完闷声 return false，
     * 三种完全不同的原因在日志里长得一模一样，白排查一轮。
     */
    private fun load(ctx: Context) {
        if (loaded) return
        loaded = true
        runCatching {
            /*
             * createFromAsset 在文件缺失时是**抛异常**而不是返回 null（SDK 36 的注解里它是 @NonNull），
             * 所以这里不写 null 判断 —— 写了编译器会报「条件恒为真」，
             * 真正失败的情形由外层 runCatching 接住并打日志。
             */
            val r = Typeface.createFromAsset(ctx.assets, F_REGULAR)
            val m = Typeface.createFromAsset(ctx.assets, F_MEDIUM)
            regular = r
            medium = m
            checkRegular.typeface = r
            checkMedium.typeface = m
            Log.i(TAG, "[font] 九号同款字体就绪：regular=${r != null} medium=${m != null}")
        }.onFailure {
            Log.w(TAG, "[font] 加载 ${F_REGULAR} 失败，保持系统字体", it)
        }
    }

    /**
     * 把整棵视图树里的文字换成九号字体。
     *
     * 每个 TextView 单独判一次字形覆盖（见 [supports]），不满足就**保留系统字体**：
     * 混排一个字体不全的文字，比整页保持系统字体难看得多。
     */
    fun applyTo(root: View?) {
        root ?: return
        load(root.context)
        if (regular == null) return
        walk(root)
    }

    private fun walk(v: View) {
        when (v) {
            is TextView -> applyOne(v)
            is ViewGroup -> for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
    }

    private fun applyOne(tv: TextView) {
        val text = tv.text ?: return
        if (text.isEmpty()) return

        val wantHeavy = tv.typeface?.isBold == true || tv.paint.isFakeBoldText
        val tf = if (wantHeavy) (medium ?: regular) else regular
        tf ?: return

        if (!supports(text, wantHeavy)) return
        if (tv.typeface === tf) return

        // 这里传 NORMAL：真正的字重已经在字体文件里（400 / 600），
        // 再叠一层 BOLD 会变成「伪粗」，中文笔画会糊成一坨。
        runCatching { tv.setTypeface(tf, Typeface.NORMAL) }
    }

    /**
     * 字体是否覆盖了这段文字里的每一个字。
     *
     * `Paint.hasGlyph` 是 API 23 的，minSdk 29 用起来没有负担。
     * 覆盖不到就整段跳过 —— 缺字形在 Android 上会画成豆腐块，
     * 而这种字体没有系统那条自动 fallback 链（那是默认字族才有的待遇）。
     */
    private fun supports(text: CharSequence, heavy: Boolean): Boolean {
        val paint = if (heavy) checkMedium else checkRegular
        val cache = if (heavy) glyphCacheMedium else glyphCacheRegular
        for (i in text.indices) {
            val c = text[i]
            if (c == '\n' || c == '\t' || c == ' ') continue
            val code = c.code
            val ok = cache.getOrPut(code) {
                runCatching { paint.hasGlyph(c.toString()) }.getOrDefault(false)
            }
            if (!ok) return false
        }
        return true
    }
}
