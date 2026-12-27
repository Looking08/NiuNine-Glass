package com.niunine.theme

import android.content.res.Resources
import android.content.res.ColorStateList
import android.graphics.drawable.Drawable
import android.util.TypedValue

/**
 * 资源层替换。
 *
 * 为什么不用 XResources：
 *  - Modern Xposed API（libxposed 102）**没有** XResources，官方接口里没有资源替换能力
 *    （已核对 api-102 sources：XposedInterface 只有 hook/getInvoker/log/remote-prefs）。
 *  - 经典 API 的 XResources 需要模块自己带一份 resources.arsc 并 initZygote，
 *    在「一个模块同时要跑 modern 入口」的结构里反而增加复杂度。
 *  所以这里用「Resources 代理」：hook Context.getResources，返回一个只改少量条目的子类。
 *
 * 能力边界（重要，不要高估）：
 *  - 只能拦到 **Java 侧显式调用** getColor / getDimension / getString / getDrawable；
 *  - XML 里 `@color/xxx`、`@dimen/xxx` 的解析走 TypedArray，**拦不到**；
 *  - 所以视觉改动的主体在 [Theming] 的 View 层，本类只做补充与文案改写。
 */
object ResProxy {

    private val cache = java.util.WeakHashMap<Resources, Resources>()

    fun install(api: HookApi) {
        var n = 0
        // Activity/App 绝大多数走 ContextThemeWrapper#getResources
        listOf(
            "android.content.ContextWrapper",
            "android.view.ContextThemeWrapper",
            "android.app.ContextImpl",
        ).forEach { cn ->
            val cls = Kit.cls(cn) ?: return@forEach
            Kit.allOverloads(cls, "getResources").forEachIndexed { i, m ->
                val ok = api.hook(m, "res.proxy#$cn#$i", 50, onExit = { _, ret ->
                    val base = ret as? Resources
                    if (base == null) ret else wrap(base)
                })
                if (ok) n++
            }
        }
        Kit.log("[theme] Resources 代理挂载 $n 个 getResources")
    }

    private fun wrap(base: Resources): Resources {
        // 只代理本 App 自己的资源包；系统/第三方包原样返回，降低风险
        return cache.getOrPut(base) {
            runCatching { ThemeResources(base) }.getOrElse {
                Kit.log("[theme] 构造 ThemeResources 失败，回退原对象", it)
                base
            }
        }
    }

    /**
     * 只覆盖少数几个方法，其余全部走父类（共享同一个 AssetManager）。
     * 每个 override 都包 try/catch：任何异常都退回原值，绝不让宿主崩。
     */
    private class ThemeResources(private val base: Resources) :
        Resources(base.assets, base.displayMetrics, base.configuration) {

        private val names = HashMap<Int, String>()

        private fun nameOf(id: Int): String? = names.getOrPut(id) {
            runCatching { base.getResourceEntryName(id) }.getOrDefault("")
        }.takeIf { it.isNotEmpty() }

        private fun isAppRes(id: Int) = (id ushr 24) == 0x7f

        // ---- 颜色
        override fun getColor(id: Int): Int = runCatching {
            if (isAppRes(id)) colorOverride(id)?.let { return it }
            base.getColor(id)
        }.getOrElse { runCatching { base.getColor(id) }.getOrDefault(0) }

        override fun getColor(id: Int, theme: Theme?): Int = runCatching {
            if (isAppRes(id)) colorOverride(id)?.let { return it }
            base.getColor(id, theme)
        }.getOrElse { runCatching { base.getColor(id) }.getOrDefault(0) }

        override fun getColorStateList(id: Int): ColorStateList = runCatching {
            base.getColorStateList(id)
        }.getOrElse { ColorStateList.valueOf(0) }

        override fun getColorStateList(id: Int, theme: Theme?): ColorStateList = runCatching {
            base.getColorStateList(id, theme)
        }.getOrElse { ColorStateList.valueOf(0) }

        private fun colorOverride(id: Int): Int? {
            val n = nameOf(id) ?: return null
            return when {
                // 小牛车况页大面积浅灰底 → 九号纯白
                n == "color_F2F4F7" -> NineTokens.PAGE_BG_LIGHT
                n == "color_F5F6F8" -> NineTokens.PAGE_BG_LIGHT
                n == "color_FFFFFF" -> NineTokens.CARD_BG_LIGHT
                n == "color_999999" -> NineTokens.TEXT_TERTIARY
                else -> null
            }
        }

        // ---- 尺寸
        override fun getDimension(id: Int): Float = runCatching {
            if (isAppRes(id)) dimOverride(id)?.let { return it * base.displayMetrics.density }
            base.getDimension(id)
        }.getOrElse { 0f }

        override fun getDimensionPixelSize(id: Int): Int = runCatching {
            if (isAppRes(id)) dimOverride(id)?.let {
                return TypedValue.applyDimension(TypedValue.COMPLEX_UNIT_DIP, it, base.displayMetrics).toInt()
            }
            base.getDimensionPixelSize(id)
        }.getOrElse { 0 }

        private fun dimOverride(id: Int): Float? = when (nameOf(id)) {
            NineTokens.DIM_CARD_RADIUS -> NineTokens.CARD_RADIUS_DP
            NineTokens.DIM_CARD_MARGIN -> NineTokens.CARD_MARGIN_DP
            NineTokens.DIM_TAB_HEIGHT -> NineTokens.DOCK_HEIGHT_DP
            else -> null
        }

        // ---- 文案
        override fun getString(id: Int): String = runCatching {
            textOverride(id) ?: base.getString(id)
        }.getOrElse { "" }

        override fun getText(id: Int): CharSequence = runCatching {
            textOverride(id) ?: base.getText(id)
        }.getOrElse { "" }

        private fun textOverride(id: Int): String? {
            if (!Config.renameTabs) return null
            val n = nameOf(id) ?: return null
            return NineTokens.TAB_RENAME[n]
        }

        // ---- drawable 原样（改颜色容易踩到 tint 与状态图，先不动）
        override fun getDrawable(id: Int): Drawable? = runCatching { base.getDrawable(id) }.getOrNull()
        override fun getDrawable(id: Int, theme: Theme?): Drawable? =
            runCatching { base.getDrawable(id, theme) }.getOrNull()
    }
}
