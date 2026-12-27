package com.niunine.theme

import android.content.Context
import android.util.Log
import java.io.File
import java.lang.reflect.Method
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 通用工具。
 *
 * 设计原则（来自实测教训）：
 *  1. 任何 hook 回调里抛出的异常都必须被吞掉，绝不能冒泡到宿主 —— 宿主是易盾加固包，
 *     一个未捕获异常就会变成「打开就闪退」。
 *  2. 所有反射都要容忍 ClassNotFound / NoSuchMethod（加固包的类可能尚未被解密加载）。
 *  3. 日志三通道：logcat + 框架日志（LSPosed 管理器「日志」页可直接看/导出）+ 文件。
 *
 * 为什么必须有框架日志通道：
 *  1.0.1 排查时最大的坑是「看不到我们自己的日志」。`android.util.Log` 只进 logcat，
 *  而 LSPosed 管理器导出的是它自己的 logger —— 两者不通。用户能给的只有管理器日志，
 *  所以每一行都必须同时走框架通道，否则排查永远是瞎猜。
 */
object Kit {

    const val TAG = "NiuNine"

    /** 是否已有入口开始过（防止 Modern/经典 双入口重复注入）。 */
    val installed = AtomicBoolean(false)

    @Volatile private var appCtx: Context? = null
    @Volatile private var logFile: File? = null

    /** 框架日志通道，由入口在启动时注入（避免本类直接引用经典 API 的类型）。 */
    @Volatile private var fwLog: ((String) -> Unit)? = null

    private val buf = ArrayList<String>(256)

    fun attachLogger(sink: (String) -> Unit) {
        fwLog = sink
    }

    fun bindContext(ctx: Context?) {
        if (ctx == null || appCtx != null) return
        appCtx = runCatching { ctx.applicationContext ?: ctx }.getOrNull() ?: return
        runCatching {
            // Android 10+ 分区存储：直接写 /sdcard/Download 会失败（无权限且不可申请），
            // 所以退到 App 专属外部目录。adb pull 和多数文件管理器都能拿到。
            // 目标进程里这里是 /sdcard/Android/data/com.niu.cloud/files/NiuNine/
            val dir = appCtx?.getExternalFilesDir("NiuNine")
                ?: File(appCtx?.filesDir ?: return@runCatching, "NiuNine")
            dir.mkdirs()
            val f = File(dir, "niunine.log")
            if (f.exists() && f.length() > 2_000_000) f.delete()
            logFile = f
        }
    }

    /** 当前日志的绝对路径，写进日志头方便直接找到它。 */
    fun logPath(): String = logFile?.absolutePath ?: "(未初始化)"

    /** ActivityThread.currentApplication() —— 模块没有 Context，只能反射拿。 */
    fun currentApplication(): Context? {
        appCtx?.let { return it }
        return runCatching {
            val cls = Class.forName("android.app.ActivityThread")
            val m = cls.getDeclaredMethod("currentApplication")
            m.isAccessible = true
            val app = m.invoke(null) as? Context
            if (app != null) bindContext(app)
            app
        }.getOrNull()
    }

    /** 轮询等待 Application 就绪（加固包的壳会延后很久才建好 Application）。 */
    fun waitForApp(timeoutMs: Long): Context? {
        val end = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < end) {
            currentApplication()?.let { return it }
            // 2.22.0：轮询从 200ms 缩到 50ms —— 冷启动主题兜底注册越早越好，
            // 200ms 一次可能白白错过 Activity 创建前的窗口。
            runCatching { Thread.sleep(50) }
        }
        return null
    }

    /** 当前进程名。PackageLoadedParam 不带进程名（只有 ModuleLoadedParam 有），只能自己取。 */
    fun processName(): String = runCatching {
        android.app.Application.getProcessName()
    }.getOrNull() ?: runCatching {
        Class.forName("android.app.ActivityThread")
            .getDeclaredMethod("currentProcessName")
            .invoke(null) as? String
    }.getOrNull() ?: ""

    fun log(msg: String, t: Throwable? = null) {
        val body = msg + (t?.let { " | ${it.javaClass.simpleName}: ${it.message}" } ?: "")
        val line = "${ts()} $body"
        // 通道 1：logcat
        runCatching { Log.i(TAG, line) }
        // 通道 2：框架日志 —— LSPosed 管理器「日志」页可见、可导出
        runCatching { fwLog?.invoke(body) }
        // 通道 3：文件
        synchronized(buf) {
            buf.add(line)
            if (t != null) {
                runCatching {
                    buf.add("    " + t.stackTrace.take(8).joinToString(" <- ") { it.toString() })
                }
            }
            // diag 模式下逐行落盘。
            // 理由：进程被 killProcess/exit 干掉时没有任何收尾机会，缓冲区里的最后十几行
            // 恰好就是「死之前发生了什么」——那正是最需要的信息。宁可多几次 IO。
            if (buf.size >= 16 || Config.diag) flushLocked()
        }
    }

    private fun flushLocked() {
        val f = logFile ?: return
        runCatching {
            f.appendText(buf.joinToString("\n") + "\n")
            buf.clear()
        }
    }

    fun flush() = synchronized(buf) { flushLocked() }

    private fun ts(): String = SimpleDateFormat("MM-dd HH:mm:ss.SSS", Locale.US).format(Date())

    // ---------------------------------------------------------------- 反射

    fun cls(name: String, cl: ClassLoader? = null): Class<*>? = runCatching {
        Class.forName(name, false, cl ?: currentApplication()?.classLoader ?: ClassLoader.getSystemClassLoader())
    }.getOrNull()

    fun method(owner: Class<*>, name: String, vararg params: Class<*>): Method? =
        runCatching { owner.getDeclaredMethod(name, *params) }.getOrNull()
            ?: runCatching { owner.getMethod(name, *params) }.getOrNull()

    fun field(owner: Class<*>, name: String): java.lang.reflect.Field? =
        runCatching { owner.getDeclaredField(name).apply { isAccessible = true } }.getOrNull()

    /** 沿继承链找某个方法的所有重载（虚分派绕过时要用）。 */
    fun allOverloads(owner: Class<*>, name: String): List<Method> {
        val out = LinkedHashSet<Method>()
        var c: Class<*>? = owner
        while (c != null && c != Any::class.java) {
            runCatching { out.addAll(c.declaredMethods.filter { it.name == name }) }
            c = c.superclass
        }
        return out.toList()
    }

    /** 批量 hook 一个类的某个方法名（全部重载）。 */
    fun hookAll(
        api: HookApi,
        owner: Class<*>,
        name: String,
        idPrefix: String,
        onEnter: ((Call) -> Any?)? = null,
        onExit: ((Call, Any?) -> Any?)? = null
    ): Int {
        var n = 0
        allOverloads(owner, name).forEachIndexed { i, m ->
            val sig = m.parameterTypes.joinToString(",") { it.simpleName }
            if (api.hook(m, "$idPrefix#$name($sig)#$i", 50, onEnter, onExit)) n++
        }
        return n
    }

    // ------------------------------------------------------------- 栈判断

    /**
     * 当前调用栈里是否出现某个名字 ——**类名或方法名**都匹配。
     *
     * 2.21.9：以前只看 `className`，于是 Guard.userInitiated() 里那几个
     * 「用户操作」判据（`onBackPressed` / `onKeyDown` / `onKeyUp` /
     * `dispatchKeyEvent` / `performClick` / `onOptionsItemSelected`）
     * 全是**方法名**，永远命中不了 —— 用户按系统返回键时，车库页
     * `onBackPressed → finish()` 被当成检测器干的，按 3 次才放行，
     * 表现就是「返回好几次才能退出、中间白屏卡住」。
     *
     * 类名匹配仍然保留：`isSuspicious()` 查的是 `com.netease` / `htprotect`
     * 这类包名；顺带也能命中 `OnBackPressedDispatcher` 这种方法名带关键字的类。
     */
    fun stackHas(vararg needles: String): Boolean = runCatching {
        Throwable().stackTrace.any { fr ->
            needles.any { n ->
                fr.className.contains(n, ignoreCase = true) || fr.methodName.contains(n, ignoreCase = true)
            }
        }
    }.getOrDefault(false)

    fun stackText(limit: Int = 12): String = runCatching {
        Throwable().stackTrace.take(limit).joinToString(" <- ") {
            "${it.className.substringAfterLast('.')}.${it.methodName}:${it.lineNumber}"
        }
    }.getOrDefault("")
}
