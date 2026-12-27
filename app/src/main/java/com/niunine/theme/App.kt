package com.niunine.theme

import android.app.Application
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 模块 App 自己的 Application。
 *
 * 唯一职责：装一个未捕获异常处理器，把崩溃原因落到文件里。
 * 因为「模块打不开」这种问题时，用户往往连界面都看不到，
 * 没有这个文件就只能靠 adb logcat —— 而 logcat 一刷就过去了。
 *
 * 注意：本类刻意不引用任何 libxposed 类型（模块 App 进程里没有这些类）。
 */
class App : Application() {

    override fun onCreate() {
        super.onCreate()
        val prev = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { t, e ->
            runCatching { write(e) }
            // 交回给系统，保留正常的崩溃行为（不要吞掉，否则会变成 ANR）
            prev?.uncaughtException(t, e)
        }
    }

    private fun write(e: Throwable) {
        val dir = getExternalFilesDir("NiuNine") ?: File(filesDir, "NiuNine")
        dir.mkdirs()
        val f = File(dir, "module_crash.txt")
        val sw = StringWriter()
        PrintWriter(sw).use { e.printStackTrace(it) }
        val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
        f.appendText(
            """
            ===== $ts =====
            ver=${Config.VERSION}
            device=${android.os.Build.MANUFACTURER} ${android.os.Build.MODEL} / API ${android.os.Build.VERSION.SDK_INT}
            ${sw.toString()}

            """.trimIndent()
        )
    }
}
