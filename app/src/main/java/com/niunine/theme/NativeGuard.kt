package com.niunine.theme

import android.content.Context
import java.io.File
import java.util.zip.ZipFile

/**
 * native 层的「掐后果」组件（2.14.24）。
 *
 * 为什么需要单独一个类来管加载：Xposed 模块自己的 so 不在宿主的
 * `nativeLibraryDir` 里，`System.loadLibrary` 找不到。唯一可靠的做法是
 * **从模块 APK 里把 so 解出来**，落到宿主自己的私有目录再 `System.load`
 * （私有目录在 app 的 linker namespace 内，Android 14+ 的 W^X 也不拦文件 dlopen）。
 *
 * 模块 APK 的路径来自 [NineFont.modulePath] —— 那是 LSPosed 在
 * `onModuleLoaded` 里直接给的 `moduleApplicationInfo.sourceDir`，
 * 不受包可见性限制，宿主也不需要声明 `<queries>`。
 */
object NativeGuard {

    /** so 在 APK 内的路径。目前只打 arm64 —— 设备是 arm64-v8a，多打只会白占体积。 */
    private const val ENTRY = "lib/arm64-v8a/libniuguard.so"

    @Volatile private var loaded = false
    @Volatile private var failed = false

    external fun installPlt(): Int
    external fun installSeccomp(): Int
    external fun installInline(): Int
    external fun installSigill(): Int
    external fun hits(): Int
    external fun probe(): String

    /**
     * 解压 + dlopen。失败不抛异常，只记日志并返回 false ——
     * native 层挂掉绝不能连累主题层（主题层才是用户能看见的东西）。
     */
    fun ensureLoaded(ctx: Context): Boolean {
        if (loaded) return true
        if (failed) return false
        return runCatching {
            val apk = NineFont.modulePath ?: error("模块 APK 路径未知")
            val out = File(ctx.codeCacheDir, "libniuguard.so")
            ZipFile(apk).use { zip ->
                val e = zip.getEntry(ENTRY) ?: error("APK 内没有 $ENTRY")
                zip.getInputStream(e).use { input ->
                    out.outputStream().use { o -> input.copyTo(o) }
                }
            }
            System.load(out.absolutePath)
            loaded = true
            Kit.log("[native] so 已加载 ${out.absolutePath} (${out.length()} bytes)")
            true
        }.getOrElse {
            failed = true
            Kit.log("[native] so 加载失败: ${it.javaClass.simpleName} ${it.message}")
            false
        }
    }
}
