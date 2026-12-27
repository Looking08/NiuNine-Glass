package com.niunine.theme

import android.content.Context
import java.io.File

/**
 * 配置落盘缓存（2.15.0）。
 *
 * ===== 解决的是哪一段 =====
 *
 * 广播通道有个真实的缺口：**模块 App 进程没在跑的时候，宿主发的广播拉不起它**。
 * （实测：`adb shell am broadcast` 能把它冷启动，日志里是 `Start proc … for broadcast`；
 *  但从小牛进程发出去的那条，系统连 enqueue 都没有。adb 是 shell（uid 2000），
 *  不受 Android 11 包可见性限制 —— 同一个拦截点，跟 Provider 报 Unknown authority 是同一件事。）
 *
 * 于是会出现这样一个洞：
 *   用户开了流体云 → 重启手机 → 直接打开小牛（没开过 NiuNine）
 *   → 模块 App 进程不存在 → 配置拉不到 → 退化成默认的「关」→ 卡片不出现。
 * 用户看到的是「我明明开了，怎么又没了」，而且完全无从排查。
 *
 * 补法：宿主每次成功收到配置，就把它写进**自己**的外部目录。
 * 下次启动先读这份缓存（本地 IO，毫秒级，不依赖任何跨进程通信），
 * 再由异步广播去校正。缓存文件在自己家里，永远读得到。
 *
 * 为什么不担心缓存过期：广播只要成功一次就会覆盖它；
 * 而用户改开关时模块 App 必然在前台，推送一定成功。
 */
object ConfigCache {

    private const val FILE = "config.cache"

    private fun file(ctx: Context): File? = runCatching {
        File(ctx.getExternalFilesDir("NiuNine") ?: return null, FILE)
    }.getOrNull()

    fun save(ctx: Context, map: Map<String, Any?>) {
        runCatching {
            val f = file(ctx) ?: return
            f.writeText(map.entries.joinToString("\n") { "${it.key}=${it.value}" })
        }.onFailure { Kit.log("[config] 缓存写入失败", it) }
    }

    fun load(ctx: Context): Map<String, Any?>? {
        return runCatching {
            val f = file(ctx) ?: return null
            if (!f.exists()) return null
            val out = HashMap<String, Any?>()
            f.readLines().forEach { line ->
                val i = line.indexOf('=')
                if (i <= 0) return@forEach
                val k = line.substring(0, i).trim()
                val v = line.substring(i + 1).trim()
                out[k] = when {
                    v == "true" -> true
                    v == "false" -> false
                    else -> v.toIntOrNull() ?: return@forEach
                }
            }
            Kit.log("[config] 已读取缓存 ${out.size} 项")
            out
        }.getOrNull()
    }
}
