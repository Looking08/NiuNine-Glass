package com.niunine.theme

import android.content.Context
import android.content.res.AssetManager
import android.graphics.Typeface
import android.widget.TextView

/**
 * 九号字体（MiSans Latin）。
 *
 * ===== 为什么要做这件事 =====
 *
 * 「对照九号来做」这件事，颜色和圆角都是次要的，**字形**才是第一眼的东西。
 * 小牛的大数字用的是自有圆体（`34km` 那个 3 的收笔是圆的），九号用的是
 * MiSans —— 笔画方正、几何感强、字重收敛。两款字体放在一起，
 * 即使颜色和布局完全一致，一眼也能看出不是一个产品。
 *
 * ===== 字体从哪来 =====
 *
 * 从九号 6.10.13 的 APK 里提取出来（原文件就是这三个）：
 *
 *     assets/fonts/MiSansLatin-Regular.otf   (137 KB)
 *     assets/fonts/MiSansLatin-Medium.otf    (137 KB)
 *     assets/fonts/MiSansLatin-Bold.otf      (139 KB)
 *
 * 直接打包进模块的 assets（共 400KB，模块从 2.2MB 长到 2.6MB，可以接受）。
 *
 * 为什么不用「从设备上的九号 App 读」这个更省事的方案 —— 实测不行：
 * 宿主进程 `getApplicationInfo("cn.ninebot.ninebot")` 直接抛 NameNotFoundException，
 * 这是 Android 11 的包可见性限制（宿主 manifest 里没有 `<queries>` 声明）,
 * 不是文件权限问题。绕包可见性要么改宿主 manifest 要么 hook PackageManager，都不划算。
 *
 * 模块 APK 自己的路径不受这个限制：框架在 [GuardEntry.onModuleLoaded] 里
 * 直接把 `moduleApplicationInfo.sourceDir` 递过来。
 *
 * ===== 为什么不能无脑全换 =====
 *
 * 1. **图标字体**：这一类 TextView 的文字是私用区字符（U+E000~U+F8FF），
 *    换个不带这些字形的字体上去，屏幕上一排豆腐块。所以先排除私用区。
 * 2. **中文**：MiSansLatin 只有拉丁字形。中文字符会回落到系统字体、
 *    数字却变成 MiSans，同一行里两种字体混排，比不换还难看。
 *    所以只处理「ASCII 占绝对多数」的文字。
 */
object NineFont {

    /** 模块 APK 路径，由 [GuardEntry] 在 onModuleLoaded 时填入。 */
    @Volatile var modulePath: String? = null

    @Volatile private var tried = false
    @Volatile private var regular: Typeface? = null
    @Volatile private var medium: Typeface? = null
    @Volatile private var bold: Typeface? = null

    /** 是否成功拿到了九号字体（日志/诊断用）。 */
    @Volatile var available = false
        private set

    private fun ensure(ctx: Context) {
        if (tried) return
        val apk = modulePath ?: return          // 框架还没递过来，下次再试
        tried = true
        runCatching {
            val am = AssetManager::class.java.getDeclaredConstructor().newInstance()
            val add = AssetManager::class.java.getDeclaredMethod("addAssetPath", String::class.java)
            add.isAccessible = true
            val cookie = add.invoke(am, apk) as? Int ?: 0
            if (cookie == 0) {
                Kit.log("[font] addAssetPath 返回 0（$apk 不可读），保持宿主字体")
                return
            }
            regular = Typeface.createFromAsset(am, "fonts/MiSansLatin-Regular.otf")
            medium = Typeface.createFromAsset(am, "fonts/MiSansLatin-Medium.otf")
            bold = Typeface.createFromAsset(am, "fonts/MiSansLatin-Bold.otf")
            available = medium != null
            Kit.log("[font] 九号 MiSans 已就绪：medium=${medium != null} bold=${bold != null}")
        }.onFailure { Kit.log("[font] 加载九号字体失败，保持宿主字体", it) }
    }

    /**
     * 给一个 TextView 套九号字体。
     *
     * 幂等：字体已经对了就直接返回，不重复 `setTypeface` ——
     * 后者会触发 requestLayout，在 layout 回调里反复调就是无限重排。
     */
    fun apply(tv: TextView) {
        if (!Config.nineFont) return
        if (Flags.on("nofont")) return
        val t = tv.text?.toString() ?: return
        if (t.isEmpty()) return

        // 私用区 = 图标字体，绝对不能碰
        for (c in t) if (c.code in 0xE000..0xF8FF) return
        // ASCII 得占绝大多数，否则就是中英混排
        val ascii = t.count { it.code < 0x80 }
        if (ascii * 10 < t.length * 6) return

        val ctx = tv.context ?: return
        ensure(ctx)
        if (!available) return

        val cur = tv.typeface
        val wantBold = cur?.isBold == true || (tv.paint?.typeface?.isBold == true)
        val target = if (wantBold) (bold ?: medium) else medium ?: regular
        if (target == null || cur === target) return
        runCatching {
            tv.setTypeface(target, if (wantBold) Typeface.BOLD else Typeface.NORMAL)
        }
    }
}
