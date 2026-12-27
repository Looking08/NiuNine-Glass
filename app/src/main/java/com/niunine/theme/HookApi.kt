package com.niunine.theme

import java.lang.reflect.Executable
import io.github.libxposed.api.XposedInterface

/**
 * 一次 hook 调用的现场快照。
 *
 * 存在的意义：Modern API 传给我们的是 `XposedInterface.Chain`，经典 API 传的是
 * `XC_MethodHook.MethodHookParam`。上层逻辑（对抗层 + 主题层）不该关心这个差异，
 * 所以统一收敛成这个小对象。只读，不改参数 —— 本项目没有「改参数」的需求。
 */
class Call(val self: Any?, val args: List<Any?>, val method: Executable) {
    fun arg(i: Int): Any? = if (i in args.indices) args[i] else null
}

/**
 * 钩子后端抽象。
 *
 * 为什么要这一层（教训）：
 *  LSPosed 同时支持两种模块声明 —— `assets/xposed_init`（经典 XposedBridge）
 *  与 `META-INF/xposed/java_init.list`（Modern API）。一个 APK 里若两者都有，
 *  不同版本/不同配置下到底加载哪一条，是不确定的。
 *  1.0.1 的失败正是这样：模块能打开、作用域能勾，但 App 零变化 ——
 *  因为被加载的是只装守卫、不碰 UI 的经典入口。
 *
 * 解决办法不是「猜哪条会被加载」，而是让两条入口跑同一份逻辑，
 * 再用 [Kit.installed] 的 CAS 保证只有一条真正执行。
 */
interface HookApi {

    /** 后端标识，写进日志头，一眼看出走的是哪条路。 */
    val tag: String

    /** 后端自己的日志通道。Modern 会进 LSPosed 日志，经典进 XposedBridge 日志。 */
    fun log(msg: String)

    /**
     * @param id       钩子 id（Modern API 102 起用于热重载替换；经典后端忽略）
     * @param priority 越大越先执行；守卫类钩子用 Int.MAX_VALUE
     * @param onEnter  返回非 null 表示短路，直接把它当返回值
     * @param onExit   拿到原始返回值，返回新值
     */
    fun hook(
        target: Executable,
        id: String,
        priority: Int = 50,
        onEnter: ((Call) -> Any?)? = null,
        onExit: ((Call, Any?) -> Any?)? = null
    ): Boolean
}

/**
 * Modern libxposed API 后端。
 *
 * 所有 builder 调用都单独包一层 runCatching：老框架上缺某个能力（例如 101 没有 setId）时，
 * 只丢那一个特性，而不是整条 hook 安装失败。
 */
class ModernHooker(private val module: io.github.libxposed.api.XposedModule) : HookApi {

    override val tag: String = "modern/api=${runCatching { module.apiVersion }.getOrDefault(0)}"

    override fun log(msg: String) {
        // 102 只有 log(int priority, String tag, String message) 三参数版本，
        // 没有单参数的便利方法（核对过 api-102 的 javap 签名）。
        runCatching { module.log(android.util.Log.INFO, Kit.TAG, msg) }
    }

    override fun hook(
        target: Executable,
        id: String,
        priority: Int,
        onEnter: ((Call) -> Any?)?,
        onExit: ((Call, Any?) -> Any?)?
    ): Boolean {
        // 抽象方法没有实现体，LSPosed 会直接拒（`Cannot hook abstract methods`）。
        // 这不是故障，只是「这条没有可执行的东西」，安静跳过。
        //
        // 为什么要专门写这一段：`Context.getResources()` 是抽象的，而 ResProxy
        // 会沿继承链把同名方法全部捞一遍 —— 于是每次启动都稳定刷出 3 行
        // `hook 失败 android.content.Context#getResources`。日志里一旦有固定的假失败，
        // 真正的失败就会被当成同一条噪音划过去。日志的信噪比本身就是可靠性的一部分。
        val isAbstract = runCatching {
            java.lang.reflect.Modifier.isAbstract(target.modifiers)
        }.getOrDefault(false)
        if (isAbstract) return false

        return runCatching {
            var b = module.hook(target)
            b = runCatching { b.setPriority(priority) }.getOrDefault(b)
            b = runCatching {
                b.setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            }.getOrDefault(b)
            if (runCatching { module.apiVersion }.getOrDefault(0) >= 102) {
                b = runCatching { b.setId(id) }.getOrDefault(b)
            }
            b.intercept(object : XposedInterface.Hooker {
                override fun intercept(chain: XposedInterface.Chain): Any? {
                    val call = Call(
                        runCatching { chain.getThisObject() }.getOrNull(),
                        runCatching { chain.args }.getOrNull() ?: emptyList(),
                        target
                    )
                    // 每一层各包一次 try：入参处理炸了也要让宿主方法照常执行
                    val short = runCatching { onEnter?.invoke(call) }.getOrNull()
                    if (short != null) return short
                    val result = chain.proceed()
                    val replaced = runCatching { onExit?.invoke(call, result) }.getOrNull()
                    // ★ 关键：onExit 返回 null 一律**视为不修改**。
                    // 1.0.4 的崩溃就是这么来的：当时写的是
                    //     runCatching { onExit?.invoke(...) }.getOrDefault(result)
                    // 于是 onExit 返回 null（Kotlin lambda 的隐式 null）被当成了「新返回值」，
                    // 把 `Activity.dispatchTouchEvent` 的 boolean 结果改成了 null。
                    // 易盾在这个方法外面套了一层 `Boolean.booleanValue()` 做校验，
                    // 立刻 NullPointerException → 它自己的 uncaughtException → killProcess。
                    // 日志原文：BladQuernmFloud.dispatchTouchEvent(BladQuernmFloud.java)
                    if (replaced == null) return result
                    // void 方法不存在「返回值」，给什么都会被丢弃，直接原样返回。
                    // 注意 `Executable` 上没有 returnType（那是 Method 的），必须转型再判。
                    val isVoid = target is java.lang.reflect.Method && target.returnType == Void.TYPE
                    if (isVoid) return result
                    return replaced
                }
            })
            true
        }.getOrElse {
            Kit.log("hook 失败 ${target.declaringClass.name}#${target.name}: ${it.javaClass.simpleName} ${it.message}")
            false
        }
    }
}
