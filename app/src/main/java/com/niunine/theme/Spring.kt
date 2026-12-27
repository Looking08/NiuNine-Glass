package com.niunine.theme

import kotlin.math.abs
import kotlin.math.min
import kotlin.math.sqrt

/**
 * 一个极简的阻尼弹簧求解器。
 *
 * 为什么不用 `ViewPropertyAnimator` / `ValueAnimator`：
 *  - 拖拽过程中目标值每帧都在变（手指在动），插值器动画只能「换一段新动画」，
 *    每次换都会重置速度，看起来一顿一顿的；
 *  - 弹簧只改 `target`，`value` 自己按物理规律追过去，**速度是连续的** ——
 *    手指停下时它会滑一点再停，指头甩出去时它会冲过头再回来，这才是「跟手」。
 *
 * 定步长积分（4.17ms 一步，即 240Hz）而不是直接用帧间隔：
 * 帧间隔一抖（宿主掉帧到 30fps）显式欧拉就会发散。步长固定 + 每帧多次迭代，
 * 60fps 和 30fps 下的轨迹才是同一根曲线。
 *
 * 参数含义：
 *  - `damping`   阻尼比。1.0 = 临界阻尼（不过冲），< 1 会回弹；
 *  - `stiffness` 刚度。越大越快，1000 ≈ 0.25s 收敛，250 ≈ 0.5s；
 *  - `threshold` 收敛阈值。同时满足「位移够小」和「速度够小」才停，避免残留微抖。
 */
internal class Spring(
    private val damping: Float,
    private val stiffness: Float,
    private val threshold: Float,
    initial: Float,
) {

    var value: Float = initial
        private set
    var target: Float = initial
        private set
    var velocity: Float = 0f
        private set
    var running: Boolean = false
        private set

    fun animateTo(t: Float) {
        if (target == t) return
        target = t
        running = true
    }

    fun snapTo(v: Float) {
        value = v
        target = v
        velocity = 0f
        running = false
    }

    /**
     * 带着初速度开始追目标（2.18.0）。
     *
     * 参考实现里「松手保留手指速度的 60%」就是这一句：
     * 甩得快，透镜会冲过头多一点再回来；慢慢松手，就平滑靠过去。
     * 只改速度不动位置 —— 位置必须保持连续，否则会看到胶囊「跳一下」。
     */
    fun fling(v: Float) {
        velocity = v
        running = true
    }

    /** @return 更新后是否仍在运动 */
    fun update(dt: Float): Boolean {
        if (!running) return false
        var remaining = min(dt, 0.064f)          // 单帧最多推进 64ms，防切后台回来时炸掉
        val c = damping * 2f * sqrt(stiffness)
        while (remaining > 0f) {
            val step = min(remaining, 0.004166667f)   // 1/240 s
            remaining -= step
            val a = -stiffness * (value - target) - c * velocity
            velocity += a * step
            value += velocity * step
        }
        if (abs(value - target) < threshold && abs(velocity) < threshold * 10f) {
            value = target
            velocity = 0f
            running = false
        }
        return running
    }
}
