package com.niunine.theme

import android.content.Context
import java.io.File

/**
 * 运行时调试开关（**只用于定位问题，不参与任何正式效果**）。
 *
 * 为什么需要它：2.8.3 定位那条横线时，每一轮判定都要「改代码 → 编译 → 装机 →
 * 冷启动 → 截图」，一轮三四分钟，而判定链有七八步。开关化之后，一轮只剩
 * 「改文件 → 冷启动 → 截图」，几秒钟，而且能在**同一台机器同一次开机**里
 * 连续对比，排除了两次编译之间环境变化带来的干扰。
 *
 * 用法（不用重装 APK）：
 * ```
 * adb shell "echo 'noedge=1' > /sdcard/Android/data/com.niu.cloud/files/NiuNine/flags.txt"
 * # 然后冷启动宿主
 * ```
 * 支持的键见各处 `Flags.on("...")` 的调用点。读取失败一律当「全关」。
 */
object Flags {

    @Volatile private var raw: String = ""
    @Volatile private var lastRead: Long = 0L

    /**
     * 读一次开关文件。节流 400ms —— 它会在每轮布局里被调用，
     * 而布局一秒钟能来几十次，没必要每次都碰文件系统。
     */
    fun refresh(ctx: Context?) {
        if (ctx == null) return
        val now = android.os.SystemClock.elapsedRealtime()
        if (now - lastRead < 400L) return
        lastRead = now
        raw = runCatching {
            val dir = ctx.getExternalFilesDir("NiuNine") ?: return@runCatching ""
            val f = File(dir, "flags.txt")
            if (f.exists()) f.readText().trim() else ""
        }.getOrDefault("")
    }

    fun on(key: String): Boolean = raw.contains("$key=1")

    /** 当前生效的开关，打日志用 —— 否则事后完全分不清那张图是哪套参数下拍的。 */
    fun dump(): String = if (raw.isEmpty()) "(无)" else raw.replace('\n', ' ')
}
