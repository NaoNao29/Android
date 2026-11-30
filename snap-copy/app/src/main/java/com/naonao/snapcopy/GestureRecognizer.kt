package com.naonao.snapcopy

import kotlin.math.max
import kotlin.math.sqrt

/**
 * v2.0 手写的手势识别器：$1 Unistroke Recognizer 的简化版。
 *
 * 为什么不用 android.gesture：它已废弃，单样本训练识别率差，
 * 而且 v1 的 GestureOverlayView 被父级 verticalScroll 抢触摸，画都画不灵。
 * 这里只依赖点列：重采样 → 缩放到正方形 → 平移到原点 → 按路径距离比对。
 * 不做旋转归一化（Z 和 C 的方向本身就是特征，转了反而容易认错）。
 *
 * 分数 0~1：1 = 和模板完全重合，0.75 以上一般就是画对了。
 * 阈值滑杆就是按这个分数来的（0.50–0.95，默认 0.75）。
 */
data class RecogPoint(val x: Float, val y: Float)

data class RecogPrediction(val name: String, val score: Float)

object GestureRecognizer {

    const val RESAMPLE_N = 32
    const val SQUARE = 250f

    private fun distance(a: RecogPoint, b: RecogPoint): Float {
        val dx = b.x - a.x
        val dy = b.y - a.y
        return sqrt(dx * dx + dy * dy)
    }

    private fun pathLength(points: List<RecogPoint>): Float {
        var len = 0f
        for (i in 1 until points.size) len += distance(points[i - 1], points[i])
        return len
    }

    /** 沿路径等距重采样成 n 个点。 */
    fun resample(points: List<RecogPoint>, n: Int = RESAMPLE_N): List<RecogPoint> {
        if (points.isEmpty()) return emptyList()
        if (points.size == 1) return List(n) { points[0] }
        val interval = pathLength(points) / (n - 1)
        if (interval <= 0f) return List(n) { points[0] }
        val pts = points.toMutableList()
        val out = mutableListOf(pts[0])
        var d = 0f
        var i = 1
        while (i < pts.size && out.size < n) {
            val dist = distance(pts[i - 1], pts[i])
            if (d + dist >= interval) {
                val t = (interval - d) / dist
                val q = RecogPoint(
                    pts[i - 1].x + t * (pts[i].x - pts[i - 1].x),
                    pts[i - 1].y + t * (pts[i].y - pts[i - 1].y)
                )
                out.add(q)
                pts.add(i, q)
                d = 0f
            } else {
                d += dist
            }
            i++
        }
        while (out.size < n) out.add(pts.last())
        return out.take(n)
    }

    /** 重采样 + 缩放到 250×250 正方形 + 质心移到原点。画多大、在哪画都不影响。 */
    fun normalize(points: List<RecogPoint>): List<RecogPoint> {
        val resampled = resample(points)
        if (resampled.isEmpty()) return resampled
        var minX = Float.MAX_VALUE
        var minY = Float.MAX_VALUE
        var maxX = -Float.MAX_VALUE
        var maxY = -Float.MAX_VALUE
        for (p in resampled) {
            if (p.x < minX) minX = p.x
            if (p.y < minY) minY = p.y
            if (p.x > maxX) maxX = p.x
            if (p.y > maxY) maxY = p.y
        }
        val scale = SQUARE / max(maxX - minX, maxY - minY).coerceAtLeast(1f)
        val scaled = resampled.map { RecogPoint((it.x - minX) * scale, (it.y - minY) * scale) }
        val cx = scaled.sumOf { it.x.toDouble() }.toFloat() / scaled.size
        val cy = scaled.sumOf { it.y.toDouble() }.toFloat() / scaled.size
        return scaled.map { RecogPoint(it.x - cx, it.y - cy) }
    }

    /** 两条归一化路径的平均点距。 */
    fun pathDistance(a: List<RecogPoint>, b: List<RecogPoint>): Float {
        if (a.isEmpty() || b.isEmpty()) return Float.MAX_VALUE
        val n = minOf(a.size, b.size)
        var sum = 0f
        for (i in 0 until n) sum += distance(a[i], b[i])
        return sum / n
    }

    /** 输入点列 vs 一条模板的分数（0~1）。 */
    fun scoreFor(points: List<RecogPoint>, template: List<RecogPoint>): Float {
        val normInput = normalize(points)
        val normTemplate = normalize(template)
        if (normInput.isEmpty() || normTemplate.isEmpty()) return 0f
        val dist = pathDistance(normInput, normTemplate)
        val maxDist = 0.5f * sqrt(2f * SQUARE * SQUARE)
        return (1f - dist / maxDist).coerceIn(0f, 1f)
    }

    /**
     * templates：(名字, 样本点列) 列表，一个名字可以有多个样本。
     * 每个名字取它所有样本里的最高分，按分数从高到低排。
     */
    fun recognize(
        points: List<RecogPoint>,
        templates: List<Pair<String, List<RecogPoint>>>
    ): List<RecogPrediction> {
        if (points.size < 3) return emptyList()
        val best = mutableMapOf<String, Float>()
        for ((name, sample) in templates) {
            val score = scoreFor(points, sample)
            val prev = best[name] ?: 0f
            if (score > prev) best[name] = score
        }
        return best.entries
            .map { RecogPrediction(it.key, it.value) }
            .sortedByDescending { it.score }
    }
}
