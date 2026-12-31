package com.niunine.theme

import java.lang.reflect.Executable
import de.robv.android.xposed.IXposedHookLoadPackage
import de.robv.android.xposed.IXposedHookZygoteInit
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import de.robv.android.xposed.callbacks.XC_LoadPackage

/**
 * 经典 XposedBridge 回退入口（API 82）。
 *
 * 什么时候会用上：
 *  - 设备上的 LSPosed 版本较老，不认 `META-INF/xposed/java_init.list`；
 *  - 或者框架只在经典模式下注入（部分第三方 Xposed 分支）；
 *  - 或者一个 APK 同时声明了两种入口、框架偏偏挑了经典那条 —— 这正是 1.0.1 翻车的原因。
 *
 * 与 1.0.1 的关键差别：**它现在也跑完整的主题层**。
 * 之前这个类刻意只装守卫（注释写着「回退通道的意义是让 App 能活，不是功能完整」），
 * 结果一旦框架选了这条路，用户看到的就是「模块正常、作用域能勾、App 一点变化没有」。
 * 现在两条入口共用 [Bootstrap]，能力完全对等，只有日志里的 tag 不同。
 *
 * 去重靠 [Kit.installed] 的 CAS：先到先装，后来者直接返回，绝不会重复挂钩子。
 * 本入口刻意晚 2.5s 再抢锁，把优先权让给 Modern 入口（后者能用到 102 的 setId 等能力）。
 */
class LegacyEntry : IXposedHookLoadPackage, IXposedHookZygoteInit {

    override fun initZygote(startupParam: IXposedHookZygoteInit.StartupParam) {
        // 启动期零介入，只记录模块路径
        runCatching { XposedBridge.log("[NiuNine] zygote init, module=${startupParam.modulePath}") }
    }

    override fun handleLoadPackage(lpparam: XC_LoadPackage.LoadPackageParam) {
        // 2.26.0：SystemUI 进程只装焦点通知放行钩子（见 SystemUiHook），不走 Bootstrap
        if (lpparam.packageName == SYSTEMUI) {
            if (!Kit.installed.compareAndSet(false, true)) return
            runCatching { XposedBridge.log("[NiuNine] legacy 入口接管 systemui 焦点通知放行") }
            SystemUiHook.start(LegacyHooker(), lpparam.classLoader)
            return
        }
        if (lpparam.packageName != TARGET) return

        Thread({
            runCatching { Thread.sleep(2500) }
            if (!Kit.installed.compareAndSet(false, true)) {
                runCatching { XposedBridge.log("[NiuNine] legacy 入口：Modern 入口已接管，本入口退出") }
                return@Thread
            }
            runCatching { XposedBridge.log("[NiuNine] legacy 入口接管（经典 API，功能与 Modern 对等）") }
            Bootstrap.start(LegacyHooker(), lpparam.classLoader, null)
        }, "NiuNine-legacy").apply { isDaemon = true }.start()
    }

    private companion object {
        const val TARGET = "com.niu.cloud"
        const val SYSTEMUI = "com.android.systemui"
    }
}

/**
 * 经典 API 后端。
 *
 * 与 Modern 后端的语义对齐点：
 *  - `onEnter` 返回非 null => 短路。经典 API 的写法是 `param.setResult(v)`（它会置 returnEarly）。
 *    注意 void 方法要把 Kotlin 的 `Unit` 归一成 `null`，否则可能被当成对象返回给期望 void 的调用方。
 *  - `onExit` 拿到 `param.result`，返回非 null 即替换返回值。
 *  - 每个回调都包 try/catch，异常绝不冒泡到宿主（加固包对栈敏感）。
 */
class LegacyHooker : HookApi {

    override val tag: String = "legacy/api82"

    override fun log(msg: String) {
        runCatching { XposedBridge.log("[NiuNine] $msg") }
    }

    override fun hook(
        target: Executable,
        id: String,
        priority: Int,
        onEnter: ((Call) -> Any?)?,
        onExit: ((Call, Any?) -> Any?)?
    ): Boolean = runCatching {
        XposedBridge.hookMethod(target, object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                runCatching {
                    val call = Call(
                        param.thisObject,
                        param.args?.toList() ?: emptyList(),
                        target
                    )
                    val r = onEnter?.invoke(call)
                    if (r != null) {
                        // Unit 是 Kotlin 的 void 占位，转成 null 交给框架
                        param.setResult(if (r === Unit) null else r)
                    }
                }
            }

            override fun afterHookedMethod(param: MethodHookParam) {
                runCatching {
                    val call = Call(
                        param.thisObject,
                        param.args?.toList() ?: emptyList(),
                        target
                    )
                    val r = onExit?.invoke(call, param.result)
                    if (r != null) param.result = if (r === Unit) null else r
                }
            }
        })
        true
    }.getOrElse {
        Kit.log("[legacy] hook 失败 ${target.declaringClass.name}#${target.name}: ${it.javaClass.simpleName} ${it.message}")
        false
    }
}
