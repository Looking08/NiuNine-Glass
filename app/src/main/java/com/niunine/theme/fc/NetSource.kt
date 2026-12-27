package com.niunine.theme.fc

import com.niunine.theme.Config
import com.niunine.theme.Flags
import com.niunine.theme.HookApi
import com.niunine.theme.Kit
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicLong

/**
 * 车况的**网络数据源**（宿主进程）。这是「充电时自动触发」真正依赖的那一环。
 *
 * ===== 为什么必须有它 =====
 *
 * UI 数据源（[FcEngine.publish] 的调用点 `Theming.refreshNineHead`）只在**车况页**
 * 存在时才轮询。于是有个说不通的体验：
 *
 *   插上充电器 → 只要不进车况页 → 永远拿不到数据 → 卡片不出来。
 *
 * 那不叫自动。而小牛 App 只要活着就会周期性拉 `motor_data/index_info`，
 * 响应里带着权威的充电状态 —— 从这个接口取，页面停在哪都行，首页就够。
 *
 * ===== 字段是抓出来的，不是猜的 =====
 *
 * 真机 5.20.0 抓到的原始报文（见 [inspect] 里 `nettest=1` 的调试输出）：
 *
 *     {"data":{"isCharging":0,
 *              "batteries":{"compartmentA":{"batteryCharging":91,...}},
 *              "leftTime":"0",
 *              "estimatedMileage":58, ...}}
 *
 * 这里有个**必须记住的命名陷阱**：`batteryCharging` 是**电量百分比**，不是充电标志；
 * 充电标志是 `isCharging`。充电助手（同一作者写的另一个模块）当年就栽在这上面 ——
 * 把 75% 的电量当成了「正在充电」，卡片凭空冒出来。本项目坚持精确字段、
 * 不做关键词模糊匹配，就是为了不再出现这种「看起来完全合理」的假数据。
 *
 * ===== 稳定性 =====
 *
 * hook 点选 `Response$Builder#build()`：OkHttp 构造每个响应的必经之路，
 * 同步/异步、string()/流式解析都绕不过去。`peekBody()` 不消费 body，零副作用。
 * onExit 恒返回 null（= 不修改返回值），一旦改动 Response，宿主的网络层立刻炸，
 * 加固壳会把它当注入攻击。
 */
object NetSource {

    /** 只认这一个接口。其余响应连 JSON 都不解析。 */
    private const val PATH = "motor_data/index_info"

    /** 最多 peek 这么多，够装下这个接口的整包报文。 */
    private const val PEEK = 256L * 1024L

    private val seen = AtomicLong(0)
    private val hit = AtomicLong(0)
    private val parseFail = AtomicLong(0)
    private val empty = AtomicLong(0)
    private val lastDbgAt = AtomicLong(0)

    /** 上一次打印过的解析结果，避免高频率报文把日志刷满。 */
    private val lastSig = java.util.concurrent.atomic.AtomicReference("")

    fun install(api: HookApi, cl: ClassLoader): Boolean {
        val cls = runCatching {
            Class.forName("okhttp3.Response\$Builder", false, cl)
        }.getOrNull() ?: run {
            Kit.log("[net] 没找到 okhttp3.Response\$Builder，网络源不可用（只剩 UI 源）")
            return false
        }

        val m = runCatching { cls.getDeclaredMethod("build") }.getOrNull() ?: return false

        val ok = api.hook(
            target = m,
            id = "fc-net-source",
            priority = 50,
            onEnter = null,
            onExit = { _, ret -> inspect(cl, ret); null }
        )
        Kit.log("[net] 网络源安装=$ok")
        return ok
    }

    private fun inspect(cl: ClassLoader, ret: Any?) {
        if (ret == null) return
        // 两个流体云通道任一开着就要继续解析车况（官方强化只需要 isCharging）
        if (!Config.fluidCloud && !Config.officialBoost) return

        runCatching {
            seen.incrementAndGet()
            val respCls = ret.javaClass

            // 一部分内部构造的 Response 没有 request，会抛 —— 直接跳过，不是故障。
            val req = runCatching { respCls.getMethod("request").invoke(ret) }.getOrNull() ?: return
            val url = runCatching {
                req.javaClass.getMethod("url").invoke(req).toString()
            }.getOrNull() ?: return

            if (!url.contains(PATH)) return

            val body = respCls.getMethod("peekBody", Long::class.javaPrimitiveType)
                .invoke(ret, PEEK)
            val text = body.javaClass.getMethod("string").invoke(body) as? String ?: return

            if (text.isEmpty()) {
                empty.incrementAndGet()
                return
            }

            val data = runCatching { JSONObject(text).optJSONObject("data") }.getOrNull()
            if (data == null) {
                parseFail.incrementAndGet()
                return
            }

            /*
             * isCharging 是唯一的充电判据。拿不到就当「不知道」，直接不推 ——
             * 宁可这次什么都不显示，也不能把「不知道」当成「没充电」去撤别人的卡片，
             * 更不能当成「在充电」凭空造一张卡。
             */
            val flag = data.optInt("isCharging", -1)
            if (flag != 0 && flag != 1) return

            val charging = flag == 1
            val battery = batteryOf(data)
            // 续航上限按 500km 卡一道，防止别的接口塞一个离谱数字进来
            val range = data.optInt("estimatedMileage", -1).takeIf { it in 0..500 }
            /*
             * leftTime 是「距充满还剩几分钟」的字符串。只在**确实在充电**且值 > 0 时采用：
             * 没充电时它恒为 "0"，如果照抄就会显示「约 0m 充满」这种明显的假话。
             */
            val minutes = data.optString("leftTime", "")
                .toIntOrNull()
                ?.takeIf { charging && it > 0 }

            if (charging) hit.incrementAndGet()

            // 只在结果变化时打一行，方便验收「到底解析出了什么」，又不刷屏
            if (Flags.on("nettest")) {
                val sig = "$charging/$battery/$range/$minutes"
                if (sig != lastSig.get()) {
                    lastSig.set(sig)
                    Kit.log("[net] charging=$charging bat=$battery range=$range min=$minutes | ${stats()}")
                }
            }

            FcEngine.publish(battery, range, charging, minutes)
        }.onFailure {
            parseFail.incrementAndGet()
            // 这里刻意不打印异常堆栈：网络源是高频率路径，
            // 偶发的解析失败不值得每一条都刷一行日志。
        }
    }

    /**
     * 从报文里取电量。
     *
     * 结构是 `data.batteries.compartmentA.batteryCharging`。
     * 双电池车型还会有 compartmentB —— 这里取**第一个能读到的** compartment，
     * 而不是相加或平均：小牛的电量显示历来是「主电池」，自己发明一个合成值
     * 反而会和 App 界面对不上，那就是假数据。
     */
    private fun batteryOf(data: JSONObject): Int? {
        val bats = data.optJSONObject("batteries") ?: return null
        val first = bats.optJSONObject("compartmentA") ?: run {
            val keys = bats.keys()
            var found: JSONObject? = null
            while (keys.hasNext()) {
                val o = bats.optJSONObject(keys.next())
                if (o != null) { found = o; break }
            }
            found
        } ?: return null

        val v = first.optInt("batteryCharging", -1)
        return v.takeIf { it in 0..100 }
    }

    /** 诊断用：三条计数直接回答「断在哪一环」。 */
    fun stats(): String =
        "seen=${seen.get()} hit=${hit.get()} fail=${parseFail.get()} empty=${empty.get()}"
}
