package com.niunine.theme.fc

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Path
import android.graphics.drawable.Icon
import android.os.Build
import android.os.Bundle
import android.util.Log

/**
 * 流体云（Android 16 Live Updates）的**真正发送端** —— 跑在模块 App 自己的进程里。
 *
 * ===== 为什么必须是这个进程 =====
 *
 * 见 [FcRemote] 的注释：Android 16 要求发通知的 App 自己在 manifest 里声明
 * `POST_PROMOTED_NOTIFICATIONS`。小牛的官方 APK 我们改不了 manifest，
 * 所以借它的身份发通知永远 promote 不上去；模块 App 的 manifest 是我们自己的。
 *
 * 这里发出的通知，署名是「NiuNine · 车况」，通知渠道、流体云授权
 * 也都落在本 App 名下 —— 也就是说**用户点一次授权就够，不用去小牛那边找**。
 *
 * ===== 官方七条硬性要求（缺一条就不 promote）=====
 *
 *   1. manifest 声明 POST_PROMOTED_NOTIFICATIONS      → 见 AndroidManifest.xml
 *   2. 样式是 Standard / BigText / Call / Progress / Metric（不能是 RemoteViews）
 *   3. setRequestPromotedOngoing(true)
 *   4. setOngoing(true)
 *   5. 必须有 contentTitle
 *   6. 不能是 group summary
 *   7. 不能 setColorized(true)
 *   （外加渠道 importance 不能是 MIN）
 *
 * 前六条都已满足。第 1 条是这次改动存在的全部理由。
 *
 * ===== 日志 =====
 *
 * 用 `android.util.Log` 而不是 `Kit.log`：Kit.log 要先 bindContext，
 * 那套只在宿主进程里做过，在模块 App 进程里是哑的 —— 这个坑踩过一次，
 * 当时以为「代码没执行」，其实是日志没输出。
 */
object FcLocal {

    private const val TAG = "NiuNineFc"

    /*
     * ===== 2.18.2：渠道必须换 id、必须 IMPORTANCE_HIGH =====
     *
     * 真机 dumpsys 的铁证（ColorOS 16 / Android 16）：
     *
     * ```
     *   channel=niu_fc_live_v3  mImportance=3(IMPORTANCE_DEFAULT)  mUserLockedFields=4
     *   NotificationRecord      importance=2                       ← 被系统降了一档
     *   Notification Log        intercepted: ... new:!priority     ← 判决：不是「优先通知」
     *   cmd appops get          POST_PROMOTED_NOTIFICATIONS: ignore ← 提升权限被收回
     * ```
     *
     * 也就是说：事项本身完全合规（`PROMOTED_ONGOING`、`shortCriticalText`、
     * `ProgressStyle` 都在），但因为它被归到「默认级」，ColorOS 的排序器把它判成
     * `!priority` 并**拦截**，随后连 `POST_PROMOTED_NOTIFICATIONS` 的 appop 都被设成
     * `ignore` —— 之后发多少条都只是普通常驻通知，状态栏永远不长胶囊。
     *
     * 两个坑叠在一起：
     *   1. 渠道 importance 创建后**不可修改**，而 v3 已经被用户/系统锁定
     *      （`mUserLockedFields=4`）→ 只能换一个新 id（v4），并用 IMPORTANCE_HIGH；
     *   2. 拦截状态是**按通知 key 粘连**的：把 appop 改回 allow 后，同一个 key
     *      仍然不显示，必须 `cancel()` 再 `notify()` 才会重新判定。
     *      所以下面 [show] 里加了一条「进程内首次投递先撤销」。
     */
    private const val CHANNEL_ID = "niu_fc_live_v4"

    internal const val NOTIF_ID = 20250816

    /** 模块 App 自己的小账本：上次成功投递的时刻 / 上次处理过的事件 / 最近一次状态。 */
    private const val PREFS = "fc_state"
    private const val K_LAST_POST = "last_post_at"
    private const val K_LAST_HANDLED = "last_handled"
    private const val K_LAST_STATUS = "last_status"

    /**
     * 「先撤再发」的冷却窗口。
     *
     * 2.18.8 及以前是「每个进程第一次投递都先 cancel 再 notify」。模块 App 的进程
     * 是短命的（一次广播活几十毫秒，很快被系统回收），所以实际效果接近**每一条
     * 推送都先撤再发**：状态栏胶囊会先消失再重新弹出来，充着电隔一两分钟闪一次。
     *
     * 那次 cancel 本来只为一件事：ColorOS 的「拦截」判决按通知 key 粘连，旧判决
     * 要靠 cancel 清掉。所以只在**距上次成功投递已经超过 10 分钟**（卡片多半已经
     * 超时/被撤，属于冷启动）时才做一次；正常的连续更新直接 notify 原地刷新。
     */
    private const val COLD_CANCEL_GAP_MS = 10 * 60 * 1000L

    /**
     * 演示卡片的通知 id，与真实卡片**分开**。
     *
     * 用同一个 id 的话，点一下测试会把真实卡片顶掉；等 30 秒超时又把它一起撤了，
     * 用户正在充电时会看到卡片凭空消失。
     */
    private const val DEMO_ID = 20250817

    /** 演示卡片存活时间。短到不会被误认成真实状态，又够用户看清效果。 */
    private const val DEMO_TTL_MS = 30_000L

    /** 九号红。用户明确要求过「红色就行」，别再自作主张改蓝。 */
    private const val COLOR_ACCENT = 0xFFE2436C.toInt()
    private const val COLOR_TODO = 0xFFB9BFCC.toInt()

    // ---------------------------------------------------------------- 对外

    /**
     * 发/更新卡片。
     *
     * ===== 这里**不做**内容去重 =====
     *
     * 去重是 [FcEngine] 的职责（值没变就不推，另有 5 分钟心跳）。
     * 这边如果再拦一道相同的签名，会引出两个坑：
     *   1. 心跳本来就是「内容没变也重发一次」，被拦掉就失去了续期意义；
     *   2. 卡片带 [STALE_TIMEOUT_MS] 自动撤下，续不上期就会在充电中途消失。
     * 系统对相同内容的 notify 只是原地更新，不会重播入场动画，所以重复发是安全的。
     */
    fun show(ctx: Context, st: FcStatus) {
        if (!st.useful) return

        runCatching {
            ensureChannel(ctx)

            /*
             * 冷启动时才「先撤再发」。
             *
             * ColorOS 的「拦截」判决是**按通知 key 粘连**的 —— 一旦某条通知被标记过
             * `intercepted: !priority`，之后即使 appop 恢复成 allow，同一个 key
             * 也是「照发不显示」，直到它被 cancel 掉、重新走一遍排序。
             *
             * 但进程是短命的，拿「进程内第一次」当条件等于每一条推送都撤一次，
             * 胶囊会跟着一闪一闪。所以判断放到**落盘的 last_post_at** 上：
             * 距上次成功投递超过 [COLD_CANCEL_GAP_MS] 才撤一次；连续更新直接
             * notify 原地刷新内容，不打断胶囊。
             */
            val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            val gap = now - sp.getLong(K_LAST_POST, 0L)
            if (gap > COLD_CANCEL_GAP_MS) {
                runCatching { nm(ctx).cancel(NOTIF_ID) }
                Log.i(TAG, "冷启动重建（距上次投递 ${gap / 1000}s）")
            }

            nm(ctx).notify(NOTIF_ID, build(ctx, st))
            sp.edit()
                .putLong(K_LAST_POST, now)
                .putString(
                    K_LAST_STATUS,
                    "${st.battery ?: -1}|${st.charging}|${st.rangeKm ?: -1}|${st.minutes ?: -1}|" +
                        "${st.at}|$now|${st.powerW ?: -1}|${st.powerAt}"
                )
                .apply()
            // 提醒看门狗把闹钟续上：即使之后宿主广播被 ColorOS 拦/进程被回收，
            // 闹钟到点也能把模块叫醒、主动向宿主对齐一次状态（见 FcWatchdog）
            runCatching { FcWatchdog.ensure(ctx) }
            Log.i(TAG, "流体云已更新：${st.title()} / ${st.text()} | canPost=${canPost(ctx)} | gap=${gap / 1000}s")
        }.onFailure {
            Log.w(TAG, "发通知失败：${it.javaClass.simpleName} ${it.message}", it)
        }
    }

    /**
     * 撤下真实卡片。
     *
     * ===== 2.18.9 修掉的「撤不掉」 =====
     *
     * 旧版这里有一道 `if (!posted) return` 的门禁，而 `posted` 只是个**进程内布尔**。
     * 模块 App 的接收器每次都是短命进程，撤销广播（拔枪、关开关）到达时 `posted`
     * 基本是 false —— 于是 cancel 直接被 return 掉，通知只能等 20 分钟的
     * [STALE_TIMEOUT_MS] 超时才消失。表现就是「都拔掉充电器了，状态栏还挂着
     * 正在充电」，正是本项目最不能接受的过期信息。
     *
     * 现在**无条件**让系统撤；通知本来就不存在时 cancel 是空操作，没有任何代价。
     * 演示卡片用独立 id，不受影响。
     */
    fun cancel(ctx: Context) {
        runCatching {
            nm(ctx).cancel(NOTIF_ID)
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(K_LAST_POST, 0L)
                .putString(K_LAST_STATUS, "cancelled@${System.currentTimeMillis()}")
                .apply()
            Log.i(TAG, "充电结束，流体云已撤下")
        }.onFailure {
            Log.w(TAG, "撤下失败：${it.message}", it)
        }
    }

    /**
     * 只撤掉这条 Live Update 卡片，**不**动落盘的 last_status。
     *
     * 2.24.0：同一个充电状态现在可能由「小米超级岛」那条通知来显示（见 [FcRoute]），
     * 切换通道时把另一条撤掉即可；落盘状态由真正发送的那一方负责写。
     */
    fun dismissCard(ctx: Context) {
        runCatching { nm(ctx).cancel(NOTIF_ID) }
    }

    // ---------------------------------------------------------------- 诊断

    /**
     * 系统是否允许本 App 发 promoted（Live Update）通知。
     *
     * `NotificationManager#canPostPromotedNotifications()` 是 API 36 才有的，
     * compileSdk 现在虽然是 36，但仍走反射 —— 因为老设备（Android 15 及以下）
     * 上这个方法根本不存在，编译期直接引用会在运行时炸 NoSuchMethodError。
     *
     * 注意这里**必须把异常打出来**。之前那版 catch 完直接 return false，
     * 结果「方法不存在」「没有权限」「系统拒绝」三种情况在日志里长得一模一样，
     * 白白多排查了一轮 —— 最终是靠把异常打出来才发现问题不在调用本身。
     */
    fun canPost(ctx: Context): Boolean = try {
        if (Build.VERSION.SDK_INT < 36) {
            Log.i(TAG, "canPost: SDK ${Build.VERSION.SDK_INT} < 36")
            false
        } else {
            val m = NotificationManager::class.java
                .getMethod("canPostPromotedNotifications")
            val r = m.invoke(nm(ctx))
            Log.i(TAG, "canPost -> $r")
            r as? Boolean ?: false
        }
    } catch (t: Throwable) {
        Log.w(TAG, "canPost 调用失败：${t.javaClass.simpleName} ${t.message}", t)
        false
    }

    /** 通知总开关。false 时 notify 会被系统静默吞掉，卡片不会出现。 */
    fun notifyEnabled(ctx: Context): Boolean = try {
        nm(ctx).areNotificationsEnabled()
    } catch (t: Throwable) {
        false
    }

    /**
     * 给设置页用的一句话状态。
     *
     * ===== 为什么不拿 canPost 当门禁 =====
     *
     * 实测（本机 ColorOS 16 / Android 16）：通知已经拿到了 `FLAG_PROMOTED_ONGOING`、
     * 状态栏胶囊正常显示，但 `canPostPromotedNotifications()` 依然返回 **false**。
     * 谷歌文档自己也写了「这个方法本身只是个提示，不同机型行为还可能不一样」。
     *
     * 所以判定口径只能是**用户能感知的那两条**：
     *   - 通知权限没给 → 整条通知都不出现（这个是真的硬约束）
     *   - 给了 → 系统会按通知特征自己决定提不提升
     * canPost 的结果只写进日志做诊断，不参与任何 UI 结论 —— 否则用户会看到
     * 「未允许提升为流体云」却明明长着胶囊，反而更困惑。
     */
    fun stateText(ctx: Context): String = when {
        Build.VERSION.SDK_INT < 36 -> "系统低于 Android 16，流体云不可用（会退化成普通常驻通知）"
        !notifyEnabled(ctx) -> "未授予通知权限，卡片不会出现"
        else -> "已就绪，充电时自动出现在状态栏流体云"
    }

    /**
     * 首页摘要用的**短**状态，一行放得下。
     *
     * 首页那张卡只有一行位置，塞 [stateText] 的完整句子会把卡撑成三行，
     * 反而看不清「哪块开着」。详情页仍用完整版。
     */
    fun shortState(ctx: Context): String = when {
        Build.VERSION.SDK_INT < 36 -> "系统不支持流体云"
        !notifyEnabled(ctx) -> "未授予通知权限"
        else -> "充电时自动显示"
    }

    // ---------------------------------------------------------------- 测试

    /**
     * 发一张**演示**卡片（详情页的「测试」按钮）。
     *
     * ===== 为什么这里敢用固定数值 =====
     *
     * 本项目第一条铁律是「宁可少显示，也不显示假数据」。但这一条的前提是
     * **用户不知道那是假的** —— 那才会误导。
     *
     * 测试按钮是用户主动点的，且：
     *   - 通知标题写着「流体云测试」；
     *   - 状态栏胶囊上的短文本是「测试」而不是百分比（一眼就知道不是真实电量）；
     *   - 30 秒自动消失，不会长驻被误认；
     *   - 用独立的 [DEMO_ID]，不会顶掉真实那张卡片。
     *
     * 换句话说，它解决的是「流体云只在充电时出现，用户开完开关无从验证」这个问题，
     * 而不是拿假数据糊弄人。
     *
     * @return 是否真的发出去了
     */
    fun showDemo(ctx: Context): Boolean = runCatching {
        ensureChannel(ctx)

        val b = Notification.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(Icon.createWithBitmap(boltIcon()))
            .setContentTitle("流体云测试 · 正在充电 · 320W")
            .setContentText("续航 45km · 约 1h20m 充满")
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            // ColorOS 的排序器除渠道重要级外还会看 deprecated 的 priority 字段，
            // 缺了它一样会被归进「非优先」。API 26+ 虽已废弃，但保留是有效果的。
            .setPriority(Notification.PRIORITY_HIGH)

        launchIntent(ctx)?.let { b.setContentIntent(it) }

        // 演示卡片短命：30 秒后自己消失
        b.setTimeoutAfter(DEMO_TTL_MS)

        applyProgressStyle(ctx, b, 60, "测试")
        nm(ctx).notify(DEMO_ID, b.build())
        Log.i(TAG, "测试卡片已发出（60%，${DEMO_TTL_MS / 1000}s 后自动消失）")
        true
    }.getOrElse {
        Log.w(TAG, "测试卡片发送失败：${it.javaClass.simpleName} ${it.message}", it)
        false
    }

    // ---------------------------------------------------------------- 构建

    private fun build(ctx: Context, st: FcStatus): Notification {
        val b = Notification.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(Icon.createWithBitmap(boltIcon()))
            .setContentTitle(st.title())
            .setContentText(st.text())
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            // ColorOS 的排序器除渠道重要级外还会看 deprecated 的 priority 字段，
            // 缺了它一样会被归进「非优先」。API 26+ 虽已废弃，但保留是有效果的。
            .setPriority(Notification.PRIORITY_HIGH)

        launchIntent(ctx)?.let { b.setContentIntent(it) }

        /*
         * 兜底超时：超过这么久没有再更新，系统自动撤下这张卡片。
         *
         * 为什么需要它 —— 数据源是宿主的 UI 轮询，而轮询只在车况页活着。
         * 用户拔掉充电器、切到别的页面、或者直接锁屏走人，宿主的
         * `refreshNineHead` 就停了，也就没人来发 cancel。
         * 结果就是「早就没在充电了，状态栏还挂着 91% 充电中」——
         * 这正是本项目最不能接受的那类错误信息，只不过方向反了。
         *
         * 宿主的心跳是 5 分钟一次，20 分钟足够覆盖「用户还在看 App」的正常情况，
         * 又能在人走了之后及时收尸。
         */
        b.setTimeoutAfter(STALE_TIMEOUT_MS)

        if (!applyProgressStyle(ctx, b, st.battery ?: 0, st.battery?.let { "$it%" } ?: "充电中")) {
            // 老系统 / 反射失败时的退化：一条普通带进度条的常驻通知，功能弱但不崩。
            st.battery?.let { b.setProgress(100, it, false) }
        }

        return b.build()
    }

    /** 卡片最长存活时间，见 [build] 里的说明。 */
    private const val STALE_TIMEOUT_MS = 20 * 60 * 1000L

    /**
     * Android 16 的进度卡片。全部反射 —— compileSdk 还是 35，这些符号在编译期不存在。
     *
     * 与「充电助手」（com.fluidcloud.niu，同一作者写的另一个模块）逐行对齐过，
     * 之前少了一处 [setProgressSegments]，那个是轨道本身的分段着色：
     * 只有 Points 没有 Segments 时，ColorOS 会把整条轨道画成默认色，
     * 卡片看起来像「没上色」的半成品。
     */
    private fun applyProgressStyle(
        ctx: Context,
        b: Notification.Builder,
        pct: Int,
        shortText: String
    ): Boolean {
        if (Build.VERSION.SDK_INT < 36) return false
        return runCatching {
            val styleCls = Class.forName("android.app.Notification\$ProgressStyle")
            val style = styleCls.getConstructor().newInstance()

            styleCls.getMethod("setStyledByProgress", Boolean::class.javaPrimitiveType)
                .invoke(style, true)
            styleCls.getMethod("setProgress", Int::class.javaPrimitiveType).invoke(style, pct)

            // ① 分段：整条轨道的底色（100 一段，着色为品牌红）
            val segCls = Class.forName("android.app.Notification\$ProgressStyle\$Segment")
            val seg = segCls.getConstructor(Int::class.javaPrimitiveType).newInstance(100)
            segCls.getMethod("setColor", Int::class.javaPrimitiveType).invoke(seg, COLOR_ACCENT)
            styleCls.getMethod("setProgressSegments", List::class.java)
                .invoke(style, listOf(seg))

            // ② 端点：0 灰、100 红（进度头部的渐变端点色）
            val pointCls = Class.forName("android.app.Notification\$ProgressStyle\$Point")
            val p0 = pointCls.getConstructor(Int::class.javaPrimitiveType).newInstance(0)
            pointCls.getMethod("setColor", Int::class.javaPrimitiveType).invoke(p0, COLOR_TODO)
            val p100 = pointCls.getConstructor(Int::class.javaPrimitiveType).newInstance(100)
            pointCls.getMethod("setColor", Int::class.javaPrimitiveType).invoke(p100, COLOR_ACCENT)
            styleCls.getMethod("setProgressPoints", List::class.java)
                .invoke(style, listOf(p0, p100))

            // ③ 进度头那个小图标
            styleCls.getMethod("setProgressTrackerIcon", Icon::class.java)
                .invoke(style, Icon.createWithBitmap(boltIcon()))

            Notification.Builder::class.java
                .getMethod("setStyle", Notification.Style::class.java)
                .invoke(b, style)

            // ④ 状态栏胶囊右侧的极简文本（最多几个字符，超长只留图标）
            runCatching {
                Notification.Builder::class.java
                    .getMethod("setShortCriticalText", String::class.java)
                    .invoke(b, shortText)
            }

            // ⑤ 申请提升为 Live Update
            requestPromotion(b)
            true
        }.getOrElse {
            Log.w(TAG, "ProgressStyle 不可用（SDK ${Build.VERSION.SDK_INT}），退化")
            false
        }
    }

    /**
     * 申请提升。三条路依次试：
     *   1. Builder.setRequestPromotedOngoing(boolean) —— AOSP 正式名
     *   2. Builder.setPromotedOngoing(boolean)        —— 部分中间版本
     *   3. extras "android.requestPromotedOngoing"    —— 兜底
     */
    private fun requestPromotion(b: Notification.Builder) {
        for (name in arrayOf("setRequestPromotedOngoing", "setPromotedOngoing")) {
            val ok = runCatching {
                Notification.Builder::class.java
                    .getMethod(name, Boolean::class.javaPrimitiveType)
                    .apply { isAccessible = true }
                    .invoke(b, true)
                true
            }.getOrDefault(false)
            if (ok) {
                Log.i(TAG, "提升已申请：$name")
                return
            }
        }
        runCatching {
            val key = runCatching {
                Notification::class.java.getField("EXTRA_REQUEST_PROMOTED_ONGOING").get(null) as? String
            }.getOrNull() ?: "android.requestPromotedOngoing"
            b.addExtras(Bundle().apply { putBoolean(key, true) })
            Log.i(TAG, "提升已申请：extras $key")
        }.onFailure { Log.w(TAG, "提升申请全部失败：${it.message}") }
    }

    // ---------------------------------------------------------------- 杂项

    private fun ensureChannel(ctx: Context) {
        val m = nm(ctx)

        /*
         * 清掉 2.15.x 那版遗留的「流体云常驻」渠道（悬浮窗方案的前台服务通知渠道）。
         * 那条路已经被否掉了，但渠道是系统持久化的，不清掉会一直挂在用户的
         * 通知设置页里，看着像功能还在。删除不存在的渠道是空操作，可以无脑调。
         */
        runCatching { m.deleteNotificationChannel("niu_capsule_fg") }
        // v3 是 IMPORTANCE_DEFAULT 那一版，已被系统判成 !priority 并锁定了重要级 ——
        // 留着只会在通知设置里堆一个永远不生效的条目。
        runCatching { m.deleteNotificationChannel("niu_fc_live_v3") }

        if (m.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(CHANNEL_ID, "充电流体云", NotificationManager.IMPORTANCE_HIGH)
        ch.description = "充电时在状态栏与流体云上显示电量、续航、充满时间和充电功率"
        ch.setSound(null, null)
        ch.enableVibration(false)
        ch.setShowBadge(false)
        ch.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        m.createNotificationChannel(ch)
    }

    private fun nm(ctx: Context): NotificationManager =
        ctx.getSystemService(NotificationManager::class.java)

    /**
     * 点卡片打开的是**小牛电动**，不是本模块。
     *
     * 2.16.0 第一版这里写的是 `ctx.packageName`（模块自己），被用户指出来了：
     * 用户点这张卡片是想看车、看充电进度，把他送到一个设置页毫无道理。
     *
     * 能直接跳小牛是因为模块 manifest 里本来就有
     * `<queries><package android:name="com.niu.cloud"/></queries>` ——
     * 模块看得见宿主（反过来不行，宿主的 APK 我们改不了）。
     *
     * 拿不到启动 Intent（比如小牛被卸载）时才退回本模块设置页 ——
     * 总比点了没反应强，至少让用户知道机器上还有这么个东西。
     */
    internal fun launchIntent(ctx: Context): PendingIntent? = runCatching {
        val host = HOST_PKG
        val pm = ctx.packageManager
        val i = pm.getLaunchIntentForPackage(host)
            ?: pm.getLaunchIntentForPackage(ctx.packageName)
            ?: return null
        /*
         * 2.19.1：把启动目标尽量显式化，并保留系统的默认任务语义。
         *
         * 为什么不用 CLEAR_TOP 硬顶：用户点流体云是「回到小牛」，不是「重开小牛」——
         * 保留 RESET_TASK_IF_NEEDED + NEW_TASK 会把已有任务原样带到前台（停在哪页还在哪页）。
         * 显式 component 则避免系统点按胶囊时因包可见性再做一次隐式解析。
         */
        pm.resolveActivity(i, 0)?.activityInfo?.let { ai ->
            i.component = ComponentName(ai.packageName, ai.name)
        }
        i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED)
        PendingIntent.getActivity(
            ctx, 1, i,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT
        )
    }.getOrNull()

    /** 宿主包名。与 ConfigBridge / SettingsActivity 里用的同一个值。 */
    private const val HOST_PKG = "com.niu.cloud"

    /**
     * 状态栏小图标：白色闪电。
     *
     * 现在 owner 是模块自己了，本来可以用 `Icon.createWithResource`，
     * 但 res/drawable 里没有合适的单色剪影（只有启动图标那种彩色的）。
     * 画 Bitmap 仍然最省事，而且换 ROM 不会因为资源 id 对不上炸掉。
     */
    private fun boltIcon(): Bitmap {
        val s = 96
        val bmp = Bitmap.createBitmap(s, s, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val p = Path().apply {
            moveTo(0.56f * s, 0.04f * s)
            lineTo(0.26f * s, 0.54f * s)
            lineTo(0.46f * s, 0.54f * s)
            lineTo(0.40f * s, 0.96f * s)
            lineTo(0.74f * s, 0.44f * s)
            lineTo(0.52f * s, 0.44f * s)
            close()
        }
        c.drawPath(p, android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = android.graphics.Paint.Style.FILL
        })
        return bmp
    }
}
