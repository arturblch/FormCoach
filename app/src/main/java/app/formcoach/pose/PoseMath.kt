package app.formcoach.pose

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.hypot

/** Точка в пикселях кадра (после поворота), v — видимость 0..1. */
data class P(val x: Float, val y: Float, val v: Float = 1f)

/** Сырая точка из детектора: нормализованные координаты 0..1. */
data class RawLandmark(val x: Float, val y: Float, val visibility: Float)

/** Ключевые точки той стороны тела, что ближе к камере. */
data class SideBody(
    val ear: P,
    val shoulder: P,
    val elbow: P,
    val wrist: P,
    val hip: P,
    val knee: P,
    val ankle: P,
    val heel: P,
    val toe: P,
    /** +1 — человек смотрит вправо в кадре, -1 — влево. */
    val facing: Int,
) {
    val midfootX: Float get() = (heel.x + toe.x) / 2f
}

/** Метрики одного кадра. Все углы в градусах. */
data class FrameMetrics(
    val tMs: Long,
    /** Угол в тазобедренном суставе (плечо–таз–колено): 180 = стоя прямо. */
    val hip: Float,
    /** Угол в колене (таз–колено–лодыжка): 180 = прямая нога. */
    val knee: Float,
    /** Наклон корпуса от вертикали: 0 = стоя, 90 = горизонтально. */
    val torso: Float,
    /** Наклон голени от вертикали. */
    val shin: Float,
    /** Голова относительно продолжения линии спины: + = опущена, - = задрана. */
    val head: Float,
    /** |кисть.x − середина стопы.x| / длина ноги. */
    val barOffset: Float,
)

object PoseMath {
    // Индексы MediaPipe Pose (33 точки). "Левая" — левая сторона человека.
    private val LEFT = intArrayOf(7, 11, 13, 15, 23, 25, 27, 29, 31)
    private val RIGHT = intArrayOf(8, 12, 14, 16, 24, 26, 28, 30, 32)
    private const val NOSE = 0

    fun deg(rad: Double): Float = Math.toDegrees(rad).toFloat()

    /** Угол в вершине b, 0..180. */
    fun angle(a: P, b: P, c: P): Float {
        val v1x = a.x - b.x
        val v1y = a.y - b.y
        val v2x = c.x - b.x
        val v2y = c.y - b.y
        val n = hypot(v1x, v1y) * hypot(v2x, v2y)
        if (n < 1e-6f) return 0f
        return deg(acos(((v1x * v2x + v1y * v2y) / n).coerceIn(-1f, 1f).toDouble()))
    }

    /** Наклон отрезка bottom→top от вертикали вверх, 0..180. Ось y кадра направлена вниз. */
    fun fromVertical(top: P, bottom: P): Float {
        val dx = top.x - bottom.x
        val up = bottom.y - top.y
        return deg(atan2(abs(dx).toDouble(), up.toDouble()))
    }

    /** Знаковый угол поворота от вектора a к вектору b (в координатах с y вниз: + = по часовой на экране). */
    fun signedAngle(ax: Float, ay: Float, bx: Float, by: Float): Float =
        deg(atan2((ax * by - ay * bx).toDouble(), (ax * bx + ay * by).toDouble()))

    /**
     * Выбирает сторону тела, лучше видимую камерой, и переводит точки в пиксели.
     * [pts] — уже сглаженные точки в пикселях (33 шт.).
     */
    fun sideBody(pts: List<P>): SideBody? {
        if (pts.size < 33) return null
        fun score(idx: IntArray) = idx.sumOf { pts[it].v.toDouble() }
        val idx = if (score(LEFT) >= score(RIGHT)) LEFT else RIGHT
        val core = listOf(idx[1], idx[4], idx[5], idx[6]).map { pts[it].v }
        if (core.any { it < 0.3f }) return null

        val heel = pts[idx[7]]
        val toe = pts[idx[8]]
        val ear = pts[idx[0]]
        val nose = pts[NOSE]
        val footDx = toe.x - heel.x
        val facing = when {
            abs(footDx) > 4f -> if (footDx > 0) 1 else -1
            else -> if (nose.x >= ear.x) 1 else -1
        }
        return SideBody(
            ear = ear, shoulder = pts[idx[1]], elbow = pts[idx[2]], wrist = pts[idx[3]],
            hip = pts[idx[4]], knee = pts[idx[5]], ankle = pts[idx[6]],
            heel = heel, toe = toe, facing = facing,
        )
    }

    fun metrics(b: SideBody, tMs: Long): FrameMetrics {
        val hip = angle(b.shoulder, b.hip, b.knee)
        val knee = angle(b.hip, b.knee, b.ankle)
        val torso = fromVertical(b.shoulder, b.hip)
        val shin = fromVertical(b.knee, b.ankle)
        val head = signedAngle(
            b.shoulder.x - b.hip.x, b.shoulder.y - b.hip.y,
            b.ear.x - b.shoulder.x, b.ear.y - b.shoulder.y,
        ) * b.facing
        val leg = hypot(b.hip.x - b.ankle.x, b.hip.y - b.ankle.y).coerceAtLeast(1f)
        val bar = abs(b.wrist.x - b.midfootX) / leg
        return FrameMetrics(tMs, hip, knee, torso, shin, head, bar)
    }
}

/** Фильтр One Euro: гасит дрожание на медленных движениях и почти не запаздывает на быстрых. */
class OneEuroFilter(
    private val minCutoff: Float = 1.2f,
    private val beta: Float = 0.01f,
    private val dCutoff: Float = 1f,
) {
    private var xPrev = Float.NaN
    private var dxPrev = 0f
    private var tPrev = 0L

    fun reset() {
        xPrev = Float.NaN; dxPrev = 0f
    }

    fun filter(x: Float, tMs: Long): Float {
        if (xPrev.isNaN()) {
            xPrev = x; tPrev = tMs; return x
        }
        val dt = (tMs - tPrev).coerceAtLeast(1L) / 1000f
        tPrev = tMs
        val dx = (x - xPrev) / dt
        val edx = dxPrev + alpha(dt, dCutoff) * (dx - dxPrev)
        dxPrev = edx
        val cutoff = minCutoff + beta * abs(edx)
        xPrev += alpha(dt, cutoff) * (x - xPrev)
        return xPrev
    }

    private fun alpha(dt: Float, cutoff: Float): Float {
        val tau = 1f / (2f * Math.PI.toFloat() * cutoff)
        return 1f / (1f + tau / dt)
    }
}

/** Сглаживание всех 33 точек в пикселях. */
class LandmarkSmoother {
    private val fx = Array(33) { OneEuroFilter() }
    private val fy = Array(33) { OneEuroFilter() }
    private var lastT = Long.MIN_VALUE

    fun reset() {
        fx.forEach { it.reset() }; fy.forEach { it.reset() }
    }

    fun smooth(raw: List<RawLandmark>, w: Int, h: Int, tMs: Long): List<P> {
        // Большой разрыв по времени (человек пропал из кадра) — начинаем заново.
        if (lastT != Long.MIN_VALUE && tMs - lastT > 500) reset()
        lastT = tMs
        return raw.take(33).mapIndexed { i, r ->
            P(fx[i].filter(r.x * w, tMs), fy[i].filter(r.y * h, tMs), r.visibility)
        }
    }
}
