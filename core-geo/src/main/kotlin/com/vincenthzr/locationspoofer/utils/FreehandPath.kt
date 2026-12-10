package com.vincenthzr.locationspoofer.utils

import com.vincenthzr.locationspoofer.utils.CoordinateUtils.LatLng
import kotlin.math.cos
import kotlin.math.hypot

/**
 * 手绘路线的几何层：把触摸采样得到的原始点位，变成可以直接交给 [RoutePath] 的折线。
 *
 * 手指采样有三个必须在这里处理掉的问题，否则噪声会原样灌进模拟：
 * 1. 采样过密 —— 120 Hz 触摸下一条一百米的线能采出上千点，先按最小间距 [dedupe]；
 * 2. 手指抖动 —— 1~3 米的锯齿不影响真实走向，用 Douglas-Peucker [simplify] 削掉；
 * 3. 折点生硬 —— 转角处航向会阶跃，用 Chaikin 切角 [smooth] 把转折摊到一段距离里。
 *
 * 全部是纯 JVM 计算，不依赖 Android：App 端的绘制预览与 Hook 端的插值共用同一套规则，
 * 保证"画出来的线"和"跑出来的轨迹"是同一条。
 */
object FreehandPath {

    /** 相邻采样点最小间距（米）：低于它只留先到的点，避免原地抖动堆出成串重复点 */
    const val MIN_POINT_SPACING_M = 1.0

    /** Douglas-Peucker 容差（米）：约等于手指抖动幅度；再放大就会削掉真实的小转弯 */
    const val SIMPLIFY_TOLERANCE_M = 1.5

    /** 平滑迭代次数：两次以上会把小半径转弯磨成圆弧，路线不再贴合手指走向 */
    const val SMOOTH_ITERATIONS = 1

    /** 单条手绘路线点数上限：[RoutePath] 按点数建累积距离表，点太多会让配置 JSON 膨胀 */
    const val MAX_POINTS = 2000

    /**
     * 原始采样 → 可模拟折线。点数不足两个返回空列表（调用方按"没画出有效路线"处理）。
     */
    fun build(
        raw: List<LatLng>,
        minSpacingM: Double = MIN_POINT_SPACING_M,
        toleranceM: Double = SIMPLIFY_TOLERANCE_M,
        smoothIterations: Int = SMOOTH_ITERATIONS,
        maxPoints: Int = MAX_POINTS
    ): List<LatLng> {
        val deduped = dedupe(raw, minSpacingM)
        if (deduped.size < 2) return emptyList()
        val simplified = simplify(deduped, toleranceM)
        if (simplified.size < 2) return emptyList()
        // 原地点击/反复描同一点会得到零长度折线；RoutePath 对它不成立，按"没画出路线"处理
        val length = simplified.zipWithNext().sumOf { (a, b) -> GeoMath.distance(a, b) }
        if (length < MIN_POINT_SPACING_M) return emptyList()
        return capLength(smooth(simplified, smoothIterations), maxPoints)
    }

    /** 按最小间距抽稀：首点与末点必留（末点是手指抬起的位置，决定路线终点） */
    fun dedupe(points: List<LatLng>, minSpacingM: Double): List<LatLng> {
        if (points.size <= 2) return points.toList()
        val spacing = minSpacingM.coerceAtLeast(0.0)
        val kept = ArrayList<LatLng>(points.size)
        kept += points.first()
        for (i in 1 until points.lastIndex) {
            if (GeoMath.distance(kept.last(), points[i]) >= spacing) kept += points[i]
        }
        val last = points.last()
        // 末点代表手指抬起的位置，必须保留；它与上一个保留点重合时才跳过。
        // 不按间距阈值判断末点：采样间距恰好等于阈值时，浮点误差会让"刚好 1.0 米"变成 0.999… 而被丢掉。
        if (kept.last() != last) kept += last
        return kept
    }

    /**
     * Ramer-Douglas-Peucker。保留首末点，按最大偏离递归削点；
     * 距离用局部等距投影（以段起点纬度定经度缩放），几公里内误差可忽略。
     */
    fun simplify(points: List<LatLng>, toleranceM: Double): List<LatLng> {
        if (points.size <= 2) return points.toList()
        val keep = BooleanArray(points.size)
        keep[0] = true
        keep[points.lastIndex] = true
        val tolerance = toleranceM.coerceAtLeast(0.0)
        val stack = ArrayDeque<IntArray>()
        stack.addLast(intArrayOf(0, points.lastIndex))
        while (stack.isNotEmpty()) {
            val range = stack.removeLast()
            val start = range[0]
            val end = range[1]
            if (end - start < 2) continue
            var worst = -1.0
            var worstIndex = -1
            for (i in start + 1 until end) {
                val d = deviationMeters(points[i], points[start], points[end])
                if (d > worst) {
                    worst = d
                    worstIndex = i
                }
            }
            if (worstIndex > 0 && worst > tolerance) {
                keep[worstIndex] = true
                stack.addLast(intArrayOf(start, worstIndex))
                stack.addLast(intArrayOf(worstIndex, end))
            }
        }
        return points.filterIndexed { index, _ -> keep[index] }
    }

    /** Chaikin 切角：每段插入 1/4、3/4 两点，首末点保持不动，转角被摊成两段 */
    fun smooth(points: List<LatLng>, iterations: Int): List<LatLng> {
        if (points.size < 3 || iterations <= 0) return points.toList()
        var current = points
        repeat(iterations) {
            val next = ArrayList<LatLng>(current.size * 2)
            next += current.first()
            for (i in 0 until current.lastIndex) {
                val a = current[i]
                val b = current[i + 1]
                next += lerp(a, b, 0.25)
                next += lerp(a, b, 0.75)
            }
            next += current.last()
            current = next
        }
        return current
    }

    /** 超限时按索引均匀抽点，保留首末点；均匀抽点不会改变总体走向 */
    fun capLength(points: List<LatLng>, maxPoints: Int): List<LatLng> {
        val limit = maxPoints.coerceAtLeast(2)
        if (points.size <= limit) return points
        val step = (points.size - 1).toDouble() / (limit - 1)
        return (0 until limit).map { i ->
            val index = Math.round(i * step).toInt().coerceIn(0, points.lastIndex)
            points[index]
        }
    }

    private fun lerp(a: LatLng, b: LatLng, t: Double): LatLng =
        LatLng(a.lat + (b.lat - a.lat) * t, a.lng + (b.lng - a.lng) * t)

    /** 点到线段的距离（米）。用段起点纬度做经度缩放，短线场景足够精确 */
    private fun deviationMeters(point: LatLng, start: LatLng, end: LatLng): Double {
        val scale = GeoMath.EARTH_RADIUS_M * Math.PI / 180.0
        val cosLat = cos(Math.toRadians(start.lat))

        fun x(p: LatLng) = (((p.lng - start.lng + 540.0) % 360.0) - 180.0) * scale * cosLat
        fun y(p: LatLng) = (p.lat - start.lat) * scale

        val bx = x(end)
        val by = y(end)
        val px = x(point)
        val py = y(point)
        val lengthSq = bx * bx + by * by
        if (lengthSq <= 1e-9) return hypot(px, py)
        val t = (px * bx + py * by) / lengthSq
        return when {
            t <= 0.0 -> hypot(px, py)
            t >= 1.0 -> hypot(px - bx, py - by)
            else -> hypot(px - t * bx, py - t * by)
        }
    }
}
