package com.niunine.theme.fc

/**
 * 一次车况快照（流体云用的最小集合）。
 *
 * 设计原则跟整个项目一致：**每个字段都允许为 null**。
 * 读不到的就不写进通知，绝不用 0 / 100 之类的默认值把界面填满 ——
 * 「电量 0%」和「不知道电量」在充电场景里是完全相反的两件事，
 * 前者会让用户半夜爬起来看车。
 */
data class FcStatus(
    /** 电量百分比 0..100。 */
    val battery: Int?,
    /** true = 正在充电，false = 明确没在充电，null = 判断不了。 */
    val charging: Boolean?,
    /** 续航公里数。 */
    val rangeKm: Int?,
    /** 距充满还差多少分钟。 */
    val minutes: Int?,
    /** 这份数据是什么时候从宿主界面读到的。 */
    val at: Long,
    /**
     * 当前充电功率（瓦）。来自宿主 `battery/charging_info` 的 `data.power`，
     * 没有或已过期就是 null —— 充电功率会随充电曲线变化，过期的功率不如不显示。
     */
    val powerW: Int? = null,
    /** 上面那份功率是什么时候抓到的（用于判断新鲜度）。 */
    val powerAt: Long = 0L,
) {

    /** 有没有任何一项能拿得出手。全 null 就什么都不发。 */
    val useful: Boolean
        get() = battery != null || (charging == true)

    /**
     * 通知标题：一眼看出在充电还是没充。
     *
     * 充电且有功率时把功率挂在标题后面（`正在充电 · 332W`）：流体云卡片正文
     * 只有一行，还要放「续航 / 充满时间」，功率放标题既醒目又不会被截断。
     */
    fun title(): String = when (charging) {
        true -> {
            val pw = validPower(powerW)
            if (pw != null) "正在充电 · ${pw}W" else "正在充电"
        }
        false -> "未在充电"
        null -> "车辆状态"
    }

    /**
     * 通知正文。只拼有值的项，中间用 · 分隔。
     *
     * 为什么不写成「电量 --% · 续航 --km」：
     * 那种占位符在流体云上一闪一闪的，用户会以为数据在刷新，其实永远刷不出来。
     *
     * 为什么正文里**不写电量**：流体云卡片左上角、状态栏胶囊右侧都已经有电量了，
     * 正文字符数有限（「约 4h11m 充满」本来就长），重复一遍会把剩余时间挤掉。
     * 电量只在另外两项都读不到时才当兜底 —— 好歹让用户知道车还在线。
     */
    fun text(): String {
        val parts = ArrayList<String>(2)
        rangeKm?.let { parts.add("续航 ${it}km") }
        minutes?.let { m ->
            if (m > 0) parts.add(if (m >= 60) "约 ${m / 60}h${m % 60}m 充满" else "约 ${m}m 充满")
        }
        if (parts.isEmpty()) battery?.let { parts.add("电量 $it%") }
        return if (parts.isEmpty()) "等待车辆上报" else parts.joinToString(" · ")
    }

    companion object {
        /** 充电功率合理上限（W）。小牛个人充电桩 / 快充都远小于这个数，超出的当脏数据丢掉。 */
        const val MAX_POWER_W = 5000

        /**
         * 功率新鲜度窗口。
         *
         * 宿主只在充电详情页打开时才会高频拉 `charging_info`，退到后台后功率就不会再更新。
         * 充电功率会随充电曲线变化，拿十分钟前的功率冒充「当前功率」就是假数据，
         * 所以超过这个窗口就撤掉功率，只保留仍然可信的续航/充满时间。
         */
        const val POWER_FRESH_MS = 5 * 60 * 1000L

        /** 只接受 1..MAX_POWER_W 的整数瓦数，其余（0 / -1 / 99999）一律当没有。 */
        fun validPower(w: Int?): Int? = w?.takeIf { it in 1..MAX_POWER_W }
    }
}
