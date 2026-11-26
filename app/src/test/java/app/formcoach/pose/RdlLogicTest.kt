package app.formcoach.pose

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.cos
import kotlin.math.sin

/** Синтетика: позы сбоку и кривые угла в тазе. Запуск: ./gradlew test */
class RdlLogicTest {

    @Test
    fun geometryOfHinge() {
        val b = SynthPose.body(torsoDeg = 60f, headDropDeg = 0f, facing = 1)
        val m = PoseMath.metrics(b, 0)
        assertEquals(60f, m.torso, 1f)
        assertEquals(118f, m.hip, 2f)
        assertEquals(0f, m.head, 1f)

        val down = PoseMath.metrics(SynthPose.body(60f, headDropDeg = 30f, facing = 1), 0)
        assertEquals(30f, down.head, 1f)
        // Зеркально (лицом влево) знак головы тот же
        val left = PoseMath.metrics(SynthPose.body(60f, headDropDeg = 30f, facing = -1), 0)
        assertEquals(30f, left.head, 1f)
    }

    @Test
    fun countsRepsAndTimesThem() {
        val tracker = RepTracker()
        val reps = SynthPose.hipCurve(reps = 3, downSec = 3.4f, upSec = 1.8f)
            .mapNotNull { (t, hip) -> tracker.update(SynthPose.metrics(t, hip)) }
        assertEquals(3, reps.size)
        for (r in reps) {
            assertEquals(3.4f, r.downSec, 0.3f)
            assertEquals(1.8f, r.upSec, 0.3f)
        }
    }

    @Test
    fun noisyAnglesAndLongStand() {
        val rnd = java.util.Random(42)
        val tracker = RepTracker()
        // 5 с стоим, затем 3 повтора; шум ±1° (после сглаживания в реальности меньше)
        val curve = SynthPose.hipCurve(reps = 3, downSec = 3f, upSec = 2f, standSec = 5f)
        val reps = curve.mapNotNull { (t, hip) ->
            tracker.update(SynthPose.metrics(t, hip + (rnd.nextGaussian() * 0.7).toFloat()))
        }
        assertEquals(3, reps.size)
        for (r in reps) {
            assertEquals(3f, r.downSec, 0.4f)
            assertEquals(2f, r.upSec, 0.4f)
        }
    }

    @Test
    fun flagsMissingLockout() {
        val tracker = RepTracker()
        val reps = SynthPose.hipCurve(reps = 2, downSec = 2.5f, upSec = 1.5f, topHip = 160f)
            .mapNotNull { (t, hip) -> tracker.update(SynthPose.metrics(t, hip)) }
        assertEquals(2, reps.size)
        assertFalse(reps.last().checks.first { it.label.startsWith("Выпрямление") }.ok)
    }

    @Test
    fun ignoresSmallWobble() {
        val tracker = RepTracker()
        val reps = SynthPose.hipCurve(reps = 3, downSec = 1f, upSec = 1f, bottomHip = 155f)
            .mapNotNull { (t, hip) -> tracker.update(SynthPose.metrics(t, hip)) }
        assertTrue(reps.isEmpty())
    }

    @Test
    fun fullPipelineFromLandmarks() {
        val session = RdlSession()
        var last: LiveState? = null
        for ((t, hip) in SynthPose.hipCurve(reps = 2, downSec = 3f, upSec = 2f)) {
            // угол в тазе ≈ 180 − наклон корпуса (бедро почти вертикально)
            val raw = SynthPose.rawLandmarks(torsoDeg = 180f - hip, w = 1080, h = 1920)
            last = session.process(raw, 1080, 1920, t)
        }
        assertEquals(2, last!!.repCount)
        assertTrue(last.lastRep!!.checks.first { it.label == "Глубина" }.ok)
    }
}

object SynthPose {
    private fun rad(d: Float) = Math.toRadians(d.toDouble())

    /** Тело сбоку: таз (500,1000), колено чуть вперёд, голень почти вертикальна. */
    fun body(torsoDeg: Float, headDropDeg: Float, facing: Int): SideBody {
        val f = facing.toFloat()
        val hip = P(500f, 1000f)
        val knee = P(500f + 15f * f, 1300f)
        val ankle = P(500f, 1600f)
        val a = rad(torsoDeg)
        val dx = (sin(a) * f).toFloat()
        val dy = (-cos(a)).toFloat()
        val shoulder = P(hip.x + 300f * dx, hip.y + 300f * dy)
        // Голова: продолжение спины, повёрнутое вниз на headDropDeg (вниз = к полу/вперёд)
        val h = rad(torsoDeg + headDropDeg)
        val ear = P(shoulder.x + 80f * (sin(h) * f).toFloat(), shoulder.y - 80f * cos(h).toFloat())
        val wrist = P(ankle.x + 30f * f, shoulder.y + 250f)
        return SideBody(ear, shoulder, P(shoulder.x, shoulder.y + 120f), wrist, hip, knee, ankle,
            heel = P(ankle.x - 40f * f, 1640f), toe = P(ankle.x + 120f * f, 1640f), facing = facing)
    }

    fun metrics(t: Long, hip: Float) =
        FrameMetrics(t, hip, knee = 165f, torso = 180f - hip, shin = 3f, head = 5f, barOffset = 0.05f)

    /** Стоим 1 с, опускаемся, поднимаемся, стоим 1 с — повторить. 30 кадров/с. */
    fun hipCurve(
        reps: Int, downSec: Float, upSec: Float,
        topHip: Float = 175f, bottomHip: Float = 95f, standSec: Float = 1f,
    ): List<Pair<Long, Float>> {
        val out = ArrayList<Pair<Long, Float>>()
        var t = 0L
        val dt = 33L
        fun hold(sec: Float, v: Float) { repeat((sec * 30).toInt()) { out += t to v; t += dt } }
        fun ramp(sec: Float, a: Float, b: Float) {
            val n = (sec * 30).toInt()
            for (i in 0 until n) {
                val k = i / n.toFloat()
                val s = (1 - cos(Math.PI * k)).toFloat() / 2 // плавный разгон/торможение
                out += t to (a + (b - a) * s); t += dt
            }
        }
        hold(standSec, topHip)
        repeat(reps) {
            ramp(downSec, topHip, bottomHip)
            ramp(upSec, bottomHip, topHip)
            hold(1f, topHip)
        }
        return out
    }

    /** 33 точки MediaPipe (нормализованные) для позы с наклоном корпуса torsoDeg, лицом вправо. */
    fun rawLandmarks(torsoDeg: Float, w: Int, h: Int): List<RawLandmark> {
        val b = body(torsoDeg, 0f, 1)
        val pts = MutableList(33) { RawLandmark(0.5f, 0.5f, 0.1f) }
        fun set(i: Int, p: P, v: Float = 0.95f) { pts[i] = RawLandmark(p.x / w, p.y / h, v) }
        // Видимая (левая) сторона
        set(7, b.ear); set(11, b.shoulder); set(13, b.elbow); set(15, b.wrist)
        set(23, b.hip); set(25, b.knee); set(27, b.ankle); set(29, b.heel); set(31, b.toe)
        set(0, P(b.ear.x + 20f, b.ear.y + 10f))
        return pts
    }
}
