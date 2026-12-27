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
    val at: Long
) {

    /** 有没有任何一项能拿得出手。全 null 就什么都不发。 */
    val useful: Boolean
        get() = battery != null || (charging == true)

    /** 通知标题：一眼看出在充电还是没充。 */
    fun title(): String = when (charging) {
        true -> "正在充电"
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
}
