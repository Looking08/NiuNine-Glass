package com.niunine.theme

import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean

/**
 * SystemUI 侧的最小放行钩子（2.26.0）：让第三方应用（本模块 App）的焦点通知 / 超级岛
 * 在 HyperOS 4（Android 17 / OS4.0）上真正显示，而不是被 SystemUI 插件静默摘掉。
 *
 * ===== 为什么需要它 =====
 *
 * 2026-12 在小米 M154FF（HyperOS OS4.0.31.0 / Android 17）上实测：模块 App 按官方
 * `miui.focus.param` 发出超级岛通知，SystemUI 插件其实**已经成功 inflate 了**焦点通知布局
 * （logcat：`FocusPlugin: onInflateSuccess ...`），但紧接着：
 *
 *     [XMS][Auth] packageName=com.niunine.theme ... errorCode: -300, scope mismatch
 *     AuthManager: com.niunine.theme auth result code: -300
 *     FocusPlugin: onAuthFailed ... removeIslandDataByKey
 *
 * 即 SystemUI 对焦点通知有第二道「在线鉴权 + 签名白名单」：只对小米白名单/已开通 XMS
 * 权限的应用放行；第三方应用即使有前台通知权限、参数格式完全正确，也会被摘掉岛数据，
 * 只剩一条普通常驻通知。
 *
 * 反编译 HyperOS 4 的 SystemUI 插件 APK（/product/app/MIUISystemUIPlugin/MIUISystemUIPlugin.apk，
 * 插件类在 `miui.systemui.notification.*` 包，运行在 com.android.systemui 进程）：
 *
 *   FocusNotificationController.fetchAuthResult(...) 的放行顺序：
 *     1. FeatureConfig.ISLAND_XMS_SWITCHER 开关打开 → 全部放行；
 *     2. NotificationSettingsManager.canPassXMSPermission(pkg) → 放行（XMS 白名单）；
 *     3. 国际版 → 放行；
 *     4. 自定义焦点视图：canCustomFocus(pkg) / 已提升的常驻通知 → 放行；
 *        否则 resetAllParam + onAuthFailed；
 *     5. 非自定义视图：SignatureChecker.checkSignatures(pkg) → 放行（签名同 SystemUI）；
 *     6. 以上都没有 → AuthManager.auth() 走 XMS 在线鉴权 → -300 → onAuthFailed。
 *
 * 所以只需在本进程（com.android.systemui）里让「本应用包名」在这几个判断上返回 true：
 *   - NotificationSettingsManager.canPassXMSPermission(String)
 *   - NotificationSettingsManager.canCustomFocus(String)
 *   - NotificationSettingsManager.canShowFocus(Context, String)
 *   - SignatureChecker.checkSignatures(String)
 * **只放行 com.niunine.theme**，其它应用仍走小米原逻辑。
 *
 * ===== 类什么时候才加载 =====
 *
 * 这些类不在 SystemUI 基础 APK 里，而是插件 APK 被插件框架用独立 ClassLoader 动态加载的；
 * `onPackageLoaded` 阶段它们还不存在，拿不到 Method 对象也就 hook 不了。
 * 因此这里 hook 两个类加载入口（`ClassLoader.loadClass(String)` 与
 * `BaseDexClassLoader.findClass(String)`），等目标类真正被加载出来时再对它的方法下钩子。
 * 只做字符串比对，未命中立刻返回，开销可忽略；全链路包 try/catch，绝不把异常抛给 SystemUI。
 *
 * ===== 作用域 =====
 *
 * LSPosed 作用域除了小牛电动（com.niu.cloud），还必须勾选「系统界面」(com.android.systemui)；
 * 未勾选时本钩子不执行，超级岛会退回原来的行为（通知栏普通通知、无状态栏岛）。
 * 对非小米系统没有影响：那些系统里没有这些类，钩子什么都不做。
 */
object SystemUiHook {

    private const val CLS_SETTINGS = "miui.systemui.notification.NotificationSettingsManager"
    private const val CLS_SIG = "miui.systemui.notification.focus.SignatureChecker"

    /** 只放行本模块 App；其它包保持小米原策略。 */
    private const val OUR_PKG = "com.niunine.theme"

    private val targets = setOf(CLS_SETTINGS, CLS_SIG)
    private val hookedClasses = Collections.synchronizedSet(HashSet<String>())
    private val logged = Collections.synchronizedSet(HashSet<String>())

    fun start(api: HookApi, cl: ClassLoader?) {
        Kit.attachLogger { api.log(it) }
        Kit.log("[sysui] 启动焦点通知放行钩子 api=${api.tag} pid=${android.os.Process.myPid()} proc=${Kit.processName()} sdk=${android.os.Build.VERSION.SDK_INT}")

        // 已加载就直接挂（正常不会命中，插件类是稍后才加载的）
        targets.forEach { name ->
            runCatching { Class.forName(name, false, cl ?: ClassLoader.getSystemClassLoader()) }
                .getOrNull()?.let { hookTarget(api, it, name) }
        }

        // 入口一：ClassLoader.loadClass(String)
        runCatching {
            val m = ClassLoader::class.java.getDeclaredMethod("loadClass", String::class.java)
            val ok = api.hook(m, "sysui-loadClass", 50, onEnter = null, onExit = { call, result ->
                runCatching { onClassLoaded(api, call.arg(0) as? String, result) }
                null
            })
            Kit.log("[sysui] 监听 ClassLoader.loadClass=$ok")
        }.onFailure { Kit.log("[sysui] 监听 loadClass 失败", it) }

        // 入口二：BaseDexClassLoader.findClass(String)（插件 ClassLoader 的最终类查找）
        runCatching {
            val bd = Class.forName("dalvik.system.BaseDexClassLoader")
            val m = bd.getDeclaredMethod("findClass", String::class.java)
            val ok = api.hook(m, "sysui-findClass", 50, onEnter = null, onExit = { call, result ->
                runCatching { onClassLoaded(api, call.arg(0) as? String, result) }
                null
            })
            Kit.log("[sysui] 监听 BaseDexClassLoader.findClass=$ok")
        }.onFailure { Kit.log("[sysui] 监听 findClass 失败", it) }
    }

    private fun onClassLoaded(api: HookApi, name: String?, result: Any?) {
        if (name == null || name !in targets) return
        val cls = result as? Class<*> ?: return
        hookTarget(api, cls, name)
    }

    private fun hookTarget(api: HookApi, cls: Class<*>, name: String) {
        if (!hookedClasses.add(name)) return
        Kit.log("[sysui] 捕获到插件类 $name（loader=${cls.classLoader?.javaClass?.name}）")
        when (name) {
            CLS_SETTINGS -> {
                hookBoolForPkg(api, cls, "canPassXMSPermission")
                hookBoolForPkg(api, cls, "canCustomFocus")
                hookBoolForPkg(api, cls, "canShowFocus")
            }
            CLS_SIG -> hookBoolForPkg(api, cls, "checkSignatures")
        }
    }

    /**
     * 给 cls 上所有「最后一个是 String 参数、返回 boolean」的同名重载下钩子：
     * 当最后一个 String 参数 == [OUR_PKG] 时短路返回 true。
     *
     * 覆盖的签名：
     *   NotificationSettingsManager.canPassXMSPermission(String): boolean
     *   NotificationSettingsManager.canCustomFocus(String): boolean
     *   NotificationSettingsManager.canShowFocus(Context, String): boolean
     *   SignatureChecker.checkSignatures(String): boolean
     */
    private fun hookBoolForPkg(api: HookApi, cls: Class<*>, methodName: String) {
        var count = 0
        runCatching {
            val methods: List<Method> = cls.declaredMethods.filter { m ->
                m.name == methodName &&
                    !Modifier.isAbstract(m.modifiers) &&
                    m.returnType == java.lang.Boolean.TYPE &&
                    m.parameterTypes.isNotEmpty() &&
                    m.parameterTypes.last() == String::class.java
            }
            for (m in methods) {
                m.isAccessible = true
                val idx = m.parameterTypes.size - 1
                val id = "sysui-$methodName#${m.parameterTypes.joinToString(",") { it.simpleName }}"
                val ok = api.hook(
                    target = m,
                    id = id,
                    priority = 50,
                    onEnter = { call ->
                        val pkg = call.arg(idx) as? String
                        if (pkg == OUR_PKG) {
                            if (logged.add(id)) Kit.log("[sysui] 放行 $methodName(pkg=$pkg) -> true")
                            true
                        } else {
                            null
                        }
                    },
                    onExit = null
                )
                if (ok) count++
            }
        }.onFailure { Kit.log("[sysui] hook $methodName 失败", it) }
        Kit.log("[sysui] $cls#$methodName 放行钩子=$count 个")
    }
}
