package com.vincenthzr.locationspoofer.utils

import com.vincenthzr.locationspoofer.utils.CoordinateUtils.LatLng
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class FreehandPathTest {

    private val origin = LatLng(30.0, 120.0)

    private fun east(meters: Double) = GeoMath.destination(origin, 90.0, meters)

    private fun line(stepM: Double, count: Int) = (0 until count).map { east(it * stepM) }

    @Test
    fun `dedupe keeps endpoints and drops points closer than spacing`() {
        val raw = line(stepM = 0.5, count = 21) // 0..10 米，每 0.5 米一个采样
        val kept = FreehandPath.dedupe(raw, 1.0)
        assertEquals(raw.first(), kept.first())
        assertEquals(raw.last(), kept.last())
        assertTrue("抽稀后点数应明显少于原始 ${kept.size}", kept.size <= 12)
        // 末点是手指抬起的位置，允许它离上一个保留点不足阈值；其余相邻点必须满足间距
        kept.dropLast(1).zipWithNext().forEach { (a, b) ->
            assertTrue("相邻点间距不应小于间距阈值", GeoMath.distance(a, b) >= 1.0 - 1e-6)
        }
    }

    @Test
    fun `simplify removes collinear midpoint`() {
        val raw = listOf(east(0.0), east(500.0), east(1000.0))
        val simplified = FreehandPath.simplify(raw, 1.5)
        assertEquals(2, simplified.size)
        assertEquals(raw.first(), simplified.first())
        assertEquals(raw.last(), simplified.last())
    }

    @Test
    fun `simplify keeps a real corner`() {
        val a = east(0.0)
        val b = east(1000.0)
        val c = GeoMath.destination(b, 0.0, 1000.0)
        val simplified = FreehandPath.simplify(listOf(a, b, c), 1.5)
        assertEquals(3, simplified.size)
        assertEquals(b, simplified[1])
    }

    @Test
    fun `smooth preserves endpoints and doubles interior points`() {
        val raw = line(stepM = 10.0, count = 5)
        val smoothed = FreehandPath.smooth(raw, 1)
        assertEquals(raw.first(), smoothed.first())
        assertEquals(raw.last(), smoothed.last())
        assertEquals(2 + (raw.size - 1) * 2, smoothed.size)
    }

    @Test
    fun `build rejects degenerate input`() {
        assertTrue(FreehandPath.build(emptyList()).isEmpty())
        assertTrue(FreehandPath.build(listOf(origin)).isEmpty())
        assertTrue("原地反复点击不构成路线", FreehandPath.build(listOf(origin, origin, origin)).isEmpty())
    }

    @Test
    fun `build keeps a hand-drawn line usable for RoutePath`() {
        // 手指抖动幅度要小于简化容差（1.5 米）：峰谷差 2×0.5=1.0 米会被当作噪声削掉；
        // 若抖到 ±0.8（峰谷 1.6 米）就会超过容差，被当成真实走向保留下来，路线长度也随之变长。
        val raw = (0 until 200).map { i ->
            val base = east(i * 1.0)
            val jitter = if (i % 2 == 0) 0.5 else -0.5
            GeoMath.destination(base, 0.0, jitter)
        }
        val built = FreehandPath.build(raw)
        assertTrue(built.size >= 2)
        val path = RoutePath(built)
        assertTrue("手绘结果必须能构成有效路线", path.isValid)
        // 简化只能削噪声，不能削掉整体长度
        assertTrue("总长度应接近 200 米，实际 ${path.totalDistance}", path.totalDistance in 150.0..230.0)
    }

    @Test
    fun `capLength keeps both ends under the point cap`() {
        val raw = line(stepM = 0.1, count = 5000)
        val capped = FreehandPath.capLength(raw, 2000)
        assertEquals(2000, capped.size)
        assertEquals(raw.first(), capped.first())
        assertEquals(raw.last(), capped.last())
    }
}
