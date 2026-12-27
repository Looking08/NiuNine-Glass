package com.niunine.theme

import android.app.Activity
import android.content.ContentValues
import android.graphics.Bitmap
import android.graphics.Rect
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.view.PixelCopy
import android.view.View
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 模块自截图 —— 为了「看到屏幕」，而不是继续靠日志猜。
 *
 * ===== 为什么必须有这个 =====
 *
 * 从 2.1.0 到 2.4.1 一共五版，每一版我都在改材质：调渐变、删阴影、加色散。
 * 但**我一次都没有看见过实机画面**。用户说「一片白」，我能拿到的全部客观证据
 * 只有一行 `平均亮度=255 方差=0` —— 它只证明了「背后是纯白」，
 * 证明不了「胶囊看起来是什么样」。
 *
 * 结果是必然的：我在盲改，用户在盲测，每一轮都靠他一句话决定下一版往哪走。
 * 2.3.0 甚至出现过「把拖拽整个删掉」这种方向的误解。
 *
 * 所以这一版加一条**能看**的通道：装饰完成后，模块自己把底栏那一块像素截下来，
 * 存进系统相册。用户打开相册就能看到，也能直接发给我。
 *
 * ===== 为什么用 PixelCopy 而不是 View.draw(Canvas) =====
 *
 * 玻璃走的是 `RenderNode + RenderEffect` 的硬件路径（见 [DockGlassView.drawNode]）。
 * `View.draw(Bitmap 的 Canvas)` 是**软件画布**，`canvas.drawRenderNode` 在软件画布上
 * 会直接抛 `IllegalArgumentException` —— 截出来的图里玻璃恰好是空白，
 * 与实机正好相反，等于又一次误判。
 *
 * `PixelCopy` 走的是 SurfaceFlinger 的真实合成结果，硬件路径画了什么它就截到什么。
 *
 * ===== 为什么存相册而不是私有目录 =====
 *
 * `/sdcard/Android/data/com.niu.cloud/files/` 在 Android 11+ 上普通文件管理器进不去，
 * 用户拿不到文件就等于没截。MediaStore 存 `Pictures/NiuNine/` 不需要任何权限
 * （API 29+ 自己创建的条目），相册直接可见，用户顺手就能发。
 */
object Shot {

    /** 只截一次，防止 Activity 重建时反复写相册。 */
    private val done = AtomicBoolean(false)

    /** 底栏上下各扩这么多 dp，让截图里能看到胶囊的完整边界。 */
    private const val PAD_DP = 64f

    /** 输出宽度上限。1440px 的底栏缩到 720，体积与清晰度都够用。 */
    private const val MAX_W = 720

    /**
     * 挂一次截图。调用点固定是 [Theming.decorate] 的末尾。
     *
     * 延迟 1.6s 是有意的：子胶囊的入场弹簧、角标淡出、宿主的首帧图片加载
     * 全都在这之前结束。太早截会拍到「还没有玻璃」的裸界面。
     */
    fun arm(act: Activity, bar: View, delayMs: Long = 1600L) {
        if (!Config.selfShot) return
        if (Build.VERSION.SDK_INT < 26) return
        if (!done.compareAndSet(false, true)) return
        Handler(Looper.getMainLooper()).postDelayed({
            runCatching { capture(act, bar) }
                .onFailure { Kit.log("[shot] 截图失败", it) }
        }, delayMs)
    }

    private fun capture(act: Activity, bar: View) {
        val win = act.window ?: return
        val decor = win.peekDecorView() ?: return
        if (decor.width <= 0 || decor.height <= 0) return
        if (bar.height <= 0) return
        // 底栏可能已经被移出窗口（Fragment 切走），这时截出来的是空白，别写进相册
        if (!bar.isAttachedToWindow) return

        val barLoc = IntArray(2).also { bar.getLocationInWindow(it) }
        if (barLoc[1] <= 0) return

        val pad = (PAD_DP * decor.resources.displayMetrics.density).toInt()
        val top = (barLoc[1] - pad).coerceAtLeast(0)
        val bottom = (barLoc[1] + bar.height + pad).coerceAtMost(decor.height)
        val srcH = bottom - top
        if (srcH < 16 || decor.width < 16) return

        val full = Bitmap.createBitmap(decor.width, srcH, Bitmap.Config.ARGB_8888)
        // PixelCopy 的 srcRect 用的是**窗口坐标**，不是屏幕坐标 ——
        // 用 getLocationOnScreen 会因为状态栏偏移把截取区域整体下移一截。
        val src = Rect(0, top, decor.width, bottom)

        PixelCopy.request(win, src, full, { result ->
            runCatching {
                if (result != PixelCopy.SUCCESS) {
                    Kit.log("[shot] PixelCopy 返回 $result，放弃")
                    full.recycle()
                    return@request
                }
                val out = scaleDown(full)
                if (out !== full) full.recycle()
                val uri = save(out)
                out.recycle()
                Kit.log(
                    "[shot] 底栏已截图 → ${uri ?: "(写入失败)"} " +
                        "尺寸=${src.width()}x${srcH} barY=${barLoc[1]}"
                )
            }.onFailure { Kit.log("[shot] 保存失败", it) }
        }, Handler(Looper.getMainLooper()))
    }

    private fun scaleDown(src: Bitmap): Bitmap {
        if (src.width <= MAX_W) return src
        val h = (src.height.toFloat() * MAX_W / src.width).toInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(src, MAX_W, h, true)
    }

    /** 写进系统相册 `Pictures/NiuNine/`。返回可读的定位串（失败为 null）。 */
    private fun save(bmp: Bitmap): String? {
        val ctx = Kit.currentApplication() ?: return null
        val name = "niunine-${Config.VERSION}-${System.currentTimeMillis()}.png"

        // API 29+：MediaStore 直接写，无需任何权限。
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(
                    MediaStore.Images.Media.RELATIVE_PATH,
                    "${Environment.DIRECTORY_PICTURES}/NiuNine"
                )
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
            val resolver = ctx.contentResolver
            val uri = runCatching {
                resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            }.getOrNull() ?: return null
            runCatching {
                resolver.openOutputStream(uri)?.use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
                values.clear()
                values.put(MediaStore.Images.Media.IS_PENDING, 0)
                resolver.update(uri, values, null, null)
            }.onFailure { return null }
            return "相册/Pictures/NiuNine/$name"
        }

        // API 28：没有 RELATIVE_PATH，退回 App 私有外部目录。
        val dir = ctx.getExternalFilesDir("NiuNine") ?: return null
        dir.mkdirs()
        val f = File(dir, name)
        runCatching { f.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) } }
            .onFailure { return null }
        return f.absolutePath
    }
}
