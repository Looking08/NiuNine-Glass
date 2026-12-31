package com.niunine.theme.fc

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.drawable.Icon
import android.net.Uri
import android.os.Bundle
import android.provider.Settings
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject

/**
 * 小米超级岛（HyperOS 3）发送端 —— 2.24.0 新增的第三种「流体云」模式。
 *
 * ===== 它和模块流体云是什么关系 =====
 *
 * 数据链路完全一样：宿主读真实车况 → [FcEngine] → 广播 → [FcIntake] → 模块 App 发通知。
 * 区别只在**通知长什么样**：
 *   - [FcLocal]：Android 16 Live Updates（`Notification.ProgressStyle` + 提升权限），
 *     在 ColorOS 上是「流体云」；
 *   - [MiIsland]：普通通知 + `miui.focus.param`（JSON）+ `miui.focus.pics`（图标 Bundle），
 *     小米 SystemUI 解析后渲染成「超级岛」（大岛 / 小岛 / 状态栏 / 息屏 / 拖拽分享）。
 *
 * 官方文档：《开发指南》pId=2131 + 《小米超级岛通知模板库》。
 * 选用的模板是官方示例里**本来就是充电场景**的那一套（图文组件1 + 进度文本组件）：
 *
 *   大岛 A 区 `imageTextInfoLeft`：小牛图标（2.26.1 起，旧为红底闪电） + `32%`（强调色）+ `约1h48m充满`
 *   大岛 B 区 `progressTextInfo`：环形进度（= 电量）+ `320W` + `续航58km`
 *   小岛 `smallIslandArea`：环形进度 + 闪电（纯图标，电量一眼可见）
 *   状态栏 `ticker`：`充电中 32% · 320W`
 *   息屏 `aodTitle`：`充电中 32% · 320W`
 *   baseInfo：展开态文案；actions：通知里的「打开小牛」按钮（2.26.1 起不再写 hintInfo，避免展开后上下两层重复）
 *
 * ===== 不造假数据的约束在这里怎么落地 =====
 *
 * 每个字段都来自 [FcStatus]，读不到就**不写这个 key**（不是填 0 / 占位符）：
 *   - 没有功率 → B 区不写 `320W`，退回 `充电中`；
 *   - 没有电量 → 不画环形进度，B 区退回普通文本组件；
 *   - 没有剩余时间 → A 区不写「约…充满」，改放续航；
 *   - 都没有 → [FcStatus.useful] 直接拦住，什么都不发。
 *
 * ===== 系统兼容 =====
 *
 * 只在 HyperOS 3+ 上才会被渲染成岛：`persist.sys.feature.island == true` 且
 * `Settings.System["notification_focus_protocol"] >= 3`（见 [supported]）。
 * 其他系统上 [FcRoute] 会改发 [FcLocal]，不会拿一条普通通知顶替流体云。
 * 小米系统里第三方应用还需要用户给本应用开「焦点通知」权限（`canShowFocus`），
 * 没开时 `filterWhenNoPermission=false` 让通知照常显示（退化成普通常驻通知），
 * 而不是被系统整条吞掉。
 *
 * ===== 2.26.0：HyperOS 4 的 SystemUI 在线鉴权 =====
 *
 * HyperOS 4（OS4.0 / Android 17）的 SystemUI 插件在 `onInflateSuccess` 之后还会对
 * 第三方包做一道焦点通知鉴权（XMS scope 20032）：未在小米白名单里的包会被
 * `AuthManager` 判 `-300 scope mismatch` → `onAuthFailed` → SystemUI 直接摘掉岛数据
 * （只剩普通通知）。放行逻辑在 [com.niunine.theme.SystemUiHook]：
 * 模块需在 LSPosed 作用域里额外勾选 `com.android.systemui`，在 SystemUI 进程里只对
 * `com.niunine.theme` 放行 `canPassXMSPermission / canCustomFocus / canShowFocus /
 * checkSignatures`，其它应用仍按小米原策略。
 */
object MiIsland {

    private const val TAG = "NiuNineFc"

    private const val CHANNEL_ID = "niu_mi_island_v1"
    const val NOTIF_ID = 20250818
    private const val DEMO_ID = 20250819

    private const val PREFS = "fc_state"
    private const val K_LAST_POST = "island_last_post_at"
    private const val K_LAST_STATUS = "last_status"
    private const val COLD_CANCEL_GAP_MS = 10 * 60 * 1000L
    private const val STALE_TIMEOUT_MS = 20 * 60 * 1000L
    private const val DEMO_TTL_MS = 30_000L

    /** 九号红（与 [FcLocal] 同一套色）。 */
    private const val ACCENT = 0xFFE2436C.toInt()
    private const val ACCENT_LIGHT = 0xFFFF6B8A.toInt()

    // ---------------------------------------------------------------- 系统探测

    /**
     * 焦点通知协议版本：1 = OS1 焦点通知，2 = OS2 焦点通知，3 = OS3 小米超级岛。
     * 非小米系统上这个 Settings 项不存在，返回 0。
     */
    fun protocolVersion(ctx: Context): Int = runCatching {
        Settings.System.getInt(ctx.contentResolver, "notification_focus_protocol", 0)
    }.getOrDefault(0)

    /** 系统是否声明支持岛（官方接口：`SystemProperties.getBoolean("persist.sys.feature.island")`）。 */
    fun islandFeature(): Boolean = runCatching {
        val cls = Class.forName("android.os.SystemProperties")
        val m = cls.getDeclaredMethod(
            "getBoolean", String::class.java, Boolean::class.javaPrimitiveType
        )
        (m.invoke(null, "persist.sys.feature.island", false) as? Boolean) ?: false
    }.getOrDefault(false)

    /** 这台设备能不能把通知渲染成超级岛（HyperOS 3 且声明了岛能力）。 */
    fun supported(ctx: Context): Boolean = islandFeature() && protocolVersion(ctx) >= 3

    /**
     * 本应用是否拿到了「焦点通知」权限（官方查询接口 `canShowFocus`）。
     *
     * **耗时操作**（跨进程调 SystemUI），不要在 UI 线程 / 接收器热路径里调 ——
     * 只给设置页后台线程用。
     */
    fun hasFocusPermission(ctx: Context): Boolean = runCatching {
        val uri = Uri.parse("content://miui.statusbar.notification.public")
        val extras = Bundle().apply { putString("package", ctx.packageName) }
        val b = ctx.contentResolver.call(uri, "canShowFocus", null, extras)
        b?.getBoolean("canShowFocus", false) ?: false
    }.getOrDefault(false)

    fun notifyEnabled(ctx: Context): Boolean = runCatching {
        nm(ctx).areNotificationsEnabled()
    }.getOrDefault(false)

    /** 设置页完整状态（会调 [hasFocusPermission]，请放后台线程）。 */
    fun stateText(ctx: Context): String = when {
        !islandFeature() || protocolVersion(ctx) < 3 ->
            "当前系统不是小米 HyperOS 3，没有超级岛；开启后会退回模块流体云卡片"
        !notifyEnabled(ctx) -> "未授予通知权限，超级岛不会出现"
        !hasFocusPermission(ctx) ->
            "还没开「焦点通知」权限：到系统设置 → 通知 → 本应用里允许焦点通知，才会显示为超级岛"
        else -> "已就绪，充电时自动在状态栏显示小米超级岛"
    }

    /** 首页摘要用的短状态（不做跨进程查询，快速返回）。 */
    fun shortState(ctx: Context): String = when {
        !supported(ctx) -> "非 HyperOS 3，将退回模块流体云"
        !notifyEnabled(ctx) -> "未授予通知权限"
        else -> "充电时自动上岛"
    }

    // ---------------------------------------------------------------- 对外

    /**
     * 发 / 更新超级岛。返回是否真的 notify 出去了（失败时由 [FcRoute] 兜底）。
     */
    fun show(ctx: Context, st: FcStatus): Boolean {
        if (!st.useful) return false
        return runCatching {
            ensureChannel(ctx)
            val n = build(ctx, st, demo = false, ttlMs = STALE_TIMEOUT_MS)

            val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val now = System.currentTimeMillis()
            val gap = now - sp.getLong(K_LAST_POST, 0L)
            if (gap > COLD_CANCEL_GAP_MS) {
                // 久未投递（卡片多半已经超时/被划掉）：先撤再发，重新走一遍岛入场
                runCatching { nm(ctx).cancel(NOTIF_ID) }
                Log.i(TAG, "超级岛冷启动重建（距上次 ${gap / 1000}s）")
            }
            nm(ctx).notify(NOTIF_ID, n)

            // 与 FcLocal 同一个落盘格式，看门狗（FcWatchdog）续期时读的就是它
            sp.edit()
                .putLong(K_LAST_POST, now)
                .putString(
                    K_LAST_STATUS,
                    "${st.battery ?: -1}|${st.charging}|${st.rangeKm ?: -1}|${st.minutes ?: -1}|" +
                        "${st.at}|$now|${st.powerW ?: -1}|${st.powerAt}"
                )
                .apply()
            runCatching { FcWatchdog.ensure(ctx) }
            Log.i(
                TAG,
                "超级岛已更新：${st.title()} / ${st.text()} | proto=${protocolVersion(ctx)} " +
                    "island=${islandFeature()} gap=${gap / 1000}s"
            )
            true
        }.getOrElse {
            Log.w(TAG, "小米超级岛发送失败：${it.javaClass.simpleName} ${it.message}", it)
            false
        }
    }

    /** 撤下超级岛。 */
    fun cancel(ctx: Context) {
        runCatching {
            nm(ctx).cancel(NOTIF_ID)
            ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putLong(K_LAST_POST, 0L)
                .putString(K_LAST_STATUS, "cancelled@${System.currentTimeMillis()}")
                .apply()
            Log.i(TAG, "充电结束，小米超级岛已撤下")
        }.onFailure {
            Log.w(TAG, "超级岛撤下失败：${it.message}")
        }
    }

    /** 只撤通知，不动落盘状态（切换通道用，见 [FcRoute]）。 */
    fun dismissCard(ctx: Context) {
        runCatching { nm(ctx).cancel(NOTIF_ID) }
    }

    /**
     * 演示用超级岛（设置页「测试」按钮）。
     *
     * 和 [FcLocal.showDemo] 一样是用户主动点的演示：标题与状态栏文案都标着「测试」，
     * 30 秒自动消失，用独立 id 不顶掉真实的岛。数值固定为演示用，不代表车辆状态。
     */
    fun showDemo(ctx: Context): Boolean = runCatching {
        ensureChannel(ctx)
        val now = System.currentTimeMillis()
        val st = FcStatus(
            battery = 68,
            charging = true,
            rangeKm = 45,
            minutes = 80,
            at = now,
            powerW = 320,
            powerAt = now,
        )
        nm(ctx).notify(DEMO_ID, build(ctx, st, demo = true, ttlMs = DEMO_TTL_MS))
        Log.i(TAG, "超级岛测试卡片已发出（${DEMO_TTL_MS / 1000}s 后自动消失）")
        true
    }.getOrElse {
        Log.w(TAG, "超级岛测试卡片发送失败：${it.javaClass.simpleName} ${it.message}", it)
        false
    }

    // ---------------------------------------------------------------- 构建

    private fun build(ctx: Context, st: FcStatus, demo: Boolean, ttlMs: Long): Notification {
        val battery = st.battery?.coerceIn(0, 100)
        val power = FcStatus.validPower(st.powerW)
        val charging = st.charging == true
        val minutes = st.minutes?.takeIf { it > 0 }
        val range = st.rangeKm?.takeIf { it >= 0 }

        val leftTime = minutes?.let { m ->
            if (m >= 60) "约${m / 60}h${m % 60}m充满" else "约${m}m充满"
        }

        // ---- A 区文案：大数字 = 电量；没有电量就写状态 ----
        val aTitle = battery?.let { "$it%" } ?: if (charging) "充电中" else "车辆状态"
        val aContent = when {
            charging && leftTime != null -> leftTime
            range != null -> "续航${range}km"
            power != null -> "${power}W"
            else -> ""
        }

        // ---- B 区文案：大字 = 功率（有则显示），小字 = 续航 ----
        val bTitle = when {
            power != null -> "${power}W"
            charging -> "充电中"
            else -> "小牛电动"
        }
        val bContent = range?.let { "续航${it}km" } ?: ""

        // ---- 状态栏 / 息屏 ----
        val ticker = buildString {
            append(if (charging) "充电中" else "小牛电动")
            battery?.let { append(" $it%") }
            power?.let { append(" · ${it}W") }
        }
        val aodTitle = buildString {
            append(if (charging) "充电中" else "小牛电动")
            battery?.let { append(" $it%") }
            power?.let { append(" · ${it}W") }
        }

        val title = if (demo) "超级岛测试 · ${st.title()}" else st.title()
        val text = st.text()

        // ---- JSON：param_v2 ----
        val param = JSONObject()
        param.put("protocol", 1)
        param.put("business", "charging")
        param.put("updatable", true)
        // 更新时不自动展开（否则每次刷新电量都会重新弹大岛）；首次出现展开一次
        param.put("enableFloat", false)
        param.put("islandFirstFloat", true)
        // 没开焦点通知权限时退化成普通通知，而不是整条被过滤掉
        param.put("filterWhenNoPermission", false)
        param.put("timeout", if (demo) 1 else 20)
        param.put("ticker", if (demo) "测试 · $ticker" else ticker)
        param.put("tickerPic", PIC_TICKER)
        param.put("aodTitle", if (demo) "测试 · $aodTitle" else aodTitle)
        param.put("aodPic", PIC_AOD)

        // 大岛
        val aText = JSONObject()
        aText.put("title", aTitle)
        if (aContent.isNotEmpty()) aText.put("content", aContent)
        aText.put("narrowFont", battery != null)
        aText.put("showHighlightColor", true)

        val aArea = JSONObject()
        aArea.put("type", 1)
        aArea.put("picInfo", JSONObject().put("type", 1).put("pic", PIC_BIG))
        aArea.put("textInfo", aText)

        val bigArea = JSONObject()
        bigArea.put("imageTextInfoLeft", aArea)
        if (charging && battery != null) {
            // 模板库第 5 套组合：A 区图文组件1 + B 区进度文本组件（环形进度 = 电量）
            val progress = JSONObject()
                .put("progress", battery)
                .put("colorReach", "#FFE2436C")
                .put("colorUnReach", "#33E2436C")
            val bText = JSONObject()
            bText.put("title", bTitle)
            if (bContent.isNotEmpty()) bText.put("content", bContent)
            bText.put("narrowFont", power != null)
            bText.put("showHighlightColor", false)
            bigArea.put(
                "progressTextInfo",
                JSONObject().put("progressInfo", progress).put("textInfo", bText)
            )
        } else {
            val bText = JSONObject()
            bText.put("title", bTitle)
            if (bContent.isNotEmpty()) bText.put("content", bContent)
            bText.put("narrowFont", power != null)
            bText.put("showHighlightColor", false)
            bigArea.put("textInfo", bText)
        }

        // 小岛（只放图标；不传时系统回落到 A 区图标 → 应用图标，这里显式给）
        val smallArea = JSONObject().put(
            "picInfo", JSONObject().put("type", 1).put("pic", PIC_SMALL)
        )

        // 拖拽分享
        val share = JSONObject()
            .put("pic", PIC_SHARE)
            .put("title", "小牛电动 · 正在充电")
            .put("content", text)
            .put("shareContent", shareText(st, battery, range, power, minutes))

        val island = JSONObject()
        island.put("islandProperty", 1) // 信息展示为主
        island.put("islandTimeout", if (demo) 30 else 1200)
        island.put("islandOrder", true)
        island.put("highlightColor", "#E2436C")
        island.put("bigIslandArea", bigArea)
        island.put("smallIslandArea", smallArea)
        island.put("shareData", share)
        param.put("param_island", island)

        // 焦点通知数据（通知栏 / 展开态）
        // 2.26.1：不再放 subTitle —— 展开态只有 baseInfo 一层，标题后面再挤「电量 68%」会把标题截成
        // 「正在…」；电量在状态栏胶囊与通知栏卡片里仍看得到。
        val baseInfo = JSONObject()
        baseInfo.put("type", 1)
        baseInfo.put("title", title)
        baseInfo.put("content", text)
        baseInfo.put("showDivider", true)
        baseInfo.put("showContentDivider", true)
        param.put("baseInfo", baseInfo)

        // 按钮：打开小牛（拿不到启动 Intent 就不带按钮，避免 JSON 指向不存在的 action）
        //
        // 2.26.1：不再写 hintInfo。展开超级岛时系统会把 baseInfo（上层）和 hintInfo（下层）
        // 拆成两行显示，两边标题/续航文案几乎一样；只留 baseInfo 后展开态就是一层。
        val launch = FcLocal.launchIntent(ctx)
        if (launch != null) {
            param.put(
                "actions",
                JSONArray().put(
                    JSONObject()
                        .put("action", ACTION_OPEN)
                        .put("actionIcon", PIC_OPEN)
                        .put("actionIconDark", PIC_OPEN)
                        .put("actionTitle", "打开小牛")
                        .put("actionIntentType", 0)
                        .put("type", 0)
                )
            )
        }

        // ---- 通知本体 ----
        val b = Notification.Builder(ctx, CHANNEL_ID)
            .setSmallIcon(Icon.createWithBitmap(niuMonoIcon(ctx, 96)))
            .setContentTitle(title)
            .setContentText(text)
            .setOngoing(true)
            .setOnlyAlertOnce(true)
            .setShowWhen(false)
            .setCategory(Notification.CATEGORY_STATUS)
            .setVisibility(Notification.VISIBILITY_PUBLIC)
            .setPriority(Notification.PRIORITY_HIGH)
            .setTimeoutAfter(ttlMs)
        launch?.let { b.setContentIntent(it) }

        // ---- extras：pics / actions（必须在 build 之前 addExtras）----
        // 标准通知按钮也挂上「打开小牛」：去掉 hintInfo 后通知栏卡片仍能一键打开
        val openAction = launch?.let {
            Notification.Action.Builder(Icon.createWithBitmap(niuIcon(ctx, 96)), "打开小牛", it).build()
        }
        if (openAction != null) b.addAction(openAction)

        val extras = Bundle()
        val pics = Bundle()
        pics.putParcelable(PIC_BIG, Icon.createWithBitmap(niuIcon(ctx, 192)))
        pics.putParcelable(PIC_SMALL, Icon.createWithBitmap(ringIcon(ctx, 144, battery)))
        pics.putParcelable(PIC_TICKER, Icon.createWithBitmap(niuIcon(ctx, 96)))
        pics.putParcelable(PIC_AOD, Icon.createWithBitmap(niuIcon(ctx, 96)))
        pics.putParcelable(PIC_SHARE, Icon.createWithBitmap(niuIcon(ctx, 256)))
        if (launch != null) pics.putParcelable(PIC_OPEN, Icon.createWithBitmap(niuIcon(ctx, 96)))
        extras.putBundle("miui.focus.pics", pics)
        if (openAction != null) {
            val acts = Bundle()
            acts.putParcelable(ACTION_OPEN, openAction)
            extras.putBundle("miui.focus.actions", acts)
        }
        b.addExtras(extras)

        // 官方要求的顺序：先 build，再把岛参数写进 notification.extras
        val n = b.build()
        n.extras.putString("miui.focus.param", JSONObject().put("param_v2", param).toString())
        return n
    }

    /** 拖拽分享的完整文案：只拼真实字段。 */
    private fun shareText(
        st: FcStatus, battery: Int?, range: Int?, power: Int?, minutes: Int?
    ): String = buildString {
        append("小牛电动")
        append(if (st.charging == true) "正在充电" else "车辆状态")
        val parts = ArrayList<String>(4)
        battery?.let { parts.add("电量 $it%") }
        range?.let { parts.add("续航 ${it}km") }
        power?.let { parts.add("充电功率 ${it}W") }
        minutes?.let { m ->
            parts.add(if (m >= 60) "约 ${m / 60}h${m % 60}m 充满" else "约 ${m}m 充满")
        }
        if (parts.isNotEmpty()) append("：").append(parts.joinToString("，"))
    }

    // ---------------------------------------------------------------- 图标

    private const val PIC_BIG = "miui.focus.pic_niu_big"
    private const val PIC_SMALL = "miui.focus.pic_niu_small"
    private const val PIC_TICKER = "miui.focus.pic_niu_ticker"
    private const val PIC_AOD = "miui.focus.pic_niu_aod"
    private const val PIC_SHARE = "miui.focus.pic_niu_share"
    private const val PIC_OPEN = "miui.focus.pic_niu_open"
    private const val ACTION_OPEN = "miui.focus.action_niu_open"

    private fun boltPath(s: Float): Path = Path().apply {
        moveTo(0.56f * s, 0.04f * s)
        lineTo(0.26f * s, 0.54f * s)
        lineTo(0.46f * s, 0.54f * s)
        lineTo(0.40f * s, 0.96f * s)
        lineTo(0.74f * s, 0.44f * s)
        lineTo(0.52f * s, 0.44f * s)
        close()
    }

    /** 状态栏小图标：白色闪电（系统会按状态栏前景色着色）。 */
    private fun boltWhite(size: Int): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawPath(boltPath(size.toFloat()), Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        })
        return bmp
    }

    /**
     * 小牛电动 App 图标（2.26.1 起替代闪电徽标作超级岛图标）。
     *
     * 直接取系统解析到的 `com.niu.cloud` 启动图标（App 的 Manifest 里已声明 `<queries>` 包可见性），
     * 自适应图标也按边界正常渲染；取不到时退回旧的红底闪电徽标，保证不会空白。
     */
    private fun niuIcon(ctx: Context, size: Int): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val ok = runCatching {
            val d = ctx.packageManager.getApplicationIcon("com.niu.cloud")
            d.setBounds(0, 0, size, size)
            d.draw(c)
            true
        }.getOrDefault(false)
        if (!ok) {
            return badge(size)
        }
        return bmp
    }

    /**
     * 状态栏单色小图标（Android 要求 smallIcon 是白色剪影）：从 [niuIcon] 里把白色牛头抠出来。
     *
     * 底色红（min 通道 ~67）按亮度映射成透明，白色牛头（min=255）映射成不透明白色，抗锯齿边做线性过渡；
     * 图标取不到时 [niuIcon] 兜底成红底白闪电，这里抠出来就是原来的白色闪电，不会空白。
     */
    private fun niuMonoIcon(ctx: Context, size: Int): Bitmap {
        val src = niuIcon(ctx, size)
        val px = IntArray(size * size)
        src.getPixels(px, 0, size, 0, 0, size, size)
        val out = IntArray(size * size)
        for (i in px.indices) {
            val p = px[i]
            val r = Color.red(p)
            val g = Color.green(p)
            val b = Color.blue(p)
            val mn = minOf(r, g, b)
            val alpha = ((mn - 100) * 255 / 155).coerceIn(0, 255)
            out[i] = if (alpha <= 0) 0 else Color.argb(alpha, 255, 255, 255)
        }
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        bmp.setPixels(out, 0, size, 0, 0, size, size)
        return bmp
    }

    /** 红色圆角徽标 + 白色闪电（旧图标，仅作 [niuIcon] 的兜底）。 */
    private fun badge(size: Int): Bitmap {
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val s = size.toFloat()
        val paint = Paint(Paint.ANTI_ALIAS_FLAG)
        paint.shader = LinearGradient(
            0f, 0f, s, s, ACCENT_LIGHT, ACCENT, Shader.TileMode.CLAMP
        )
        val r = s * 0.28f
        c.drawRoundRect(RectF(0f, 0f, s, s), r, r, paint)
        val b = s * 0.56f
        c.save()
        c.translate((s - b) / 2f, (s - b) / 2f)
        c.drawPath(boltPath(b), Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            style = Paint.Style.FILL
        })
        c.restore()
        return bmp
    }

    /**
     * 环形进度图标（小岛 / 大岛 A 区）：
     * 外圈 = 电量进度（红弧 + 半透明白轨），中间白色闪电；电量未知时退回红色徽标。
     */
    private fun ringIcon(ctx: Context, size: Int, pct: Int?): Bitmap {
        if (pct == null) return niuIcon(ctx, size)
        val bmp = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val s = size.toFloat()
        val stroke = s * 0.09f
        val inset = stroke / 2f + s * 0.04f
        val oval = RectF(inset, inset, s - inset, s - inset)

        val track = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = stroke
            strokeCap = Paint.Cap.ROUND
            color = 0x40FFFFFF
        }
        c.drawArc(oval, 0f, 360f, false, track)

        val arc = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeWidth = stroke
            strokeCap = Paint.Cap.ROUND
            color = 0xFFFF5A7F.toInt()
        }
        val sweep = 360f * pct.coerceIn(0, 100) / 100f
        if (sweep > 0f) c.drawArc(oval, -90f, sweep, false, arc)

        // 环心放小牛图标（2.26.1 起替代原来的白色闪电）
        val b = (s * 0.58f).toInt().coerceAtLeast(1)
        val niu = niuIcon(ctx, b)
        val left = ((size - b) / 2).toFloat()
        c.drawBitmap(niu, left, left, Paint(Paint.ANTI_ALIAS_FLAG).apply { isFilterBitmap = true })
        return bmp
    }

    // ---------------------------------------------------------------- 渠道

    private fun ensureChannel(ctx: Context) {
        val m = nm(ctx)
        if (m.getNotificationChannel(CHANNEL_ID) != null) return
        val ch = NotificationChannel(CHANNEL_ID, "小米超级岛 · 充电", NotificationManager.IMPORTANCE_HIGH)
        ch.description = "充电时以小米超级岛显示电量、续航、充电功率与充满时间"
        ch.setSound(null, null)
        ch.enableVibration(false)
        ch.setShowBadge(false)
        ch.lockscreenVisibility = Notification.VISIBILITY_PUBLIC
        m.createNotificationChannel(ch)
    }

    private fun nm(ctx: Context): NotificationManager =
        ctx.getSystemService(NotificationManager::class.java)
}
