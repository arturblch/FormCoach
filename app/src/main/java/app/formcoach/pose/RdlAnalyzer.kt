package app.formcoach.pose

import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Все пороги в одном месте — подбирайте под себя. */
data class RdlConfig(
    // Счётчик повторений (по углу в тазобедренном суставе)
    val startDrop: Float = 15f,        // на сколько градусов опуститься от верха, чтобы начался повтор
    val highTolerance: Float = 4f,     // «ещё вверху», если угол в пределах этого от максимума
    val turnDelta: Float = 8f,         // подъём от минимума, после которого считаем, что пошли вверх
    val minHingeHip: Float = 145f,     // минимум должен быть ниже этого, иначе это не повтор
    val upCompleteHip: Float = 150f,   // выше этого — можно засчитать подъём
    val plateauMs: Long = 250,         // столько мс угол почти не меняется вверху — повтор завершён
    val moveVel: Float = 6f,           // °/с: медленнее — считаем, что стоим на месте
    val velWindowMs: Long = 200,       // окно для оценки скорости

    // Правила техники
    val minDepthTorso: Float = 50f,    // корпус от вертикали в нижней точке, не меньше
    val lockoutHip: Float = 168f,      // выпрямление вверху, не меньше
    val minKnee: Float = 135f,         // колено не сгибать сильнее (иначе это присед)
    val maxShin: Float = 15f,          // голень от вертикали, не больше
    val maxBarOffset: Float = 0.14f,   // кисть от середины стопы, в долях длины ноги
    val barCheckFromTorso: Float = 25f,// проверять гантель только при наклоне больше этого
    val maxHead: Float = 25f,          // голова от линии спины, по модулю
    val minDownSec: Float = 1.5f,      // опускание не быстрее

    // Шкала на экране
    val bottomZoneHip: Float = 115f,
)

enum class Phase { TOP, DOWN, UP }

data class Check(val label: String, val value: String, val ok: Boolean)

data class RepResult(
    val index: Int,
    val downSec: Float,
    val upSec: Float,
    val checks: List<Check>,
) {
    val allOk: Boolean get() = checks.all { it.ok }
}

class RepTracker(private val cfg: RdlConfig = RdlConfig()) {
    var phase = Phase.TOP; private set
    var count = 0; private set

    private var topMax = 0f
    private var headAtHigh = 0f

    private var startTime = 0L
    private var headStart = 0f
    private var minHip = 999f
    private var bottomTime = 0L
    private var headBottom = 0f
    private var upMax = 0f
    private var upMaxTime = 0L
    private var headTop = 0f
    private var slowSince = 0L

    private var maxTorso = 0f
    private var minKnee = 999f
    private var maxShin = 0f
    private var maxBar = 0f

    /** Последние несколько секунд угла в тазе — чтобы найти момент начала движения. */
    private val hist = ArrayDeque<Pair<Long, Float>>()

    fun reset() {
        phase = Phase.TOP; count = 0; topMax = 0f; hist.clear()
    }

    /** Возвращает результат, если на этом кадре завершился повтор. */
    fun update(m: FrameMetrics): RepResult? {
        hist.addLast(m.tMs to m.hip)
        while (m.tMs - hist.first().first > 6000) hist.removeFirst()

        when (phase) {
            Phase.TOP -> {
                if (m.hip > topMax) topMax = m.hip
                if (m.hip >= topMax - cfg.highTolerance) headAtHigh = m.head
                if (m.hip < topMax - cfg.startDrop) beginRep(m)
            }

            Phase.DOWN -> {
                accumulate(m)
                if (m.hip < minHip) {
                    minHip = m.hip; bottomTime = m.tMs; headBottom = m.head
                } else if (m.hip > minHip + cfg.turnDelta) {
                    if (minHip > cfg.minHingeHip) {
                        // Слишком мелкое движение — не повтор.
                        phase = Phase.TOP; topMax = m.hip
                    } else {
                        phase = Phase.UP; upMax = m.hip; upMaxTime = m.tMs; headTop = m.head; slowSince = 0L
                    }
                }
            }

            Phase.UP -> {
                accumulate(m)
                if (m.hip > upMax) {
                    upMax = m.hip; upMaxTime = m.tMs; headTop = m.head
                }
                // Конец подъёма: выше порога и угол перестал расти.
                if (m.hip >= cfg.upCompleteHip && velAt(hist.size - 1) < cfg.moveVel) {
                    if (slowSince == 0L) slowSince = m.tMs
                    if (m.tMs - slowSince >= cfg.plateauMs) return finishRep(m, slowSince)
                } else {
                    slowSince = 0L
                }
                // Сразу пошёл в следующий повтор без паузы вверху.
                if (upMax >= cfg.upCompleteHip && m.hip < upMax - cfg.startDrop) {
                    return finishRep(m, upMaxTime)
                }
                if (upMax < cfg.upCompleteHip && m.hip < upMax - cfg.turnDelta) {
                    // Не поднялся и снова пошёл вниз — тот же повтор.
                    phase = Phase.DOWN
                }
            }
        }
        return null
    }

    /** Скорость изменения угла (°/с) в точке i по окну velWindowMs. */
    private fun velAt(i: Int): Float {
        val (ti, hi) = hist[i]
        var j = i
        while (j > 0 && ti - hist[j].first < cfg.velWindowMs) j--
        val dt = (ti - hist[j].first).coerceAtLeast(1L) / 1000f
        return (hi - hist[j].second) / dt
    }

    private fun beginRep(m: FrameMetrics) {
        phase = Phase.DOWN
        // Идём назад от текущего кадра, пока угол уменьшается, — там и началось опускание.
        var i = hist.size - 1
        while (i > 0 && velAt(i) < -cfg.moveVel) i--
        startTime = hist[i].first
        headStart = headAtHigh
        minHip = m.hip; bottomTime = m.tMs; headBottom = m.head
        maxTorso = 0f; minKnee = 999f; maxShin = 0f; maxBar = 0f
        accumulate(m)
    }

    private fun accumulate(m: FrameMetrics) {
        maxTorso = max(maxTorso, m.torso)
        minKnee = min(minKnee, m.knee)
        maxShin = max(maxShin, m.shin)
        if (m.torso >= cfg.barCheckFromTorso) maxBar = max(maxBar, m.barOffset)
    }

    private fun finishRep(m: FrameMetrics, endTime: Long): RepResult {
        count++
        val down = (bottomTime - startTime) / 1000f
        val up = (endTime - bottomTime) / 1000f
        val headWorst = listOf(headStart, headBottom, headTop).maxBy { abs(it) }
        val checks = listOf(
            Check("Глубина", "${maxTorso.r()}° наклон", maxTorso >= cfg.minDepthTorso),
            Check("Выпрямление вверху", "${upMax.r()}°", upMax >= cfg.lockoutHip),
            Check("Колени", "мин ${minKnee.r()}°, голень ${maxShin.r()}°",
                minKnee >= cfg.minKnee && maxShin <= cfg.maxShin),
            Check("Гантель над стопой", if (maxBar <= cfg.maxBarOffset) "да" else "уходит вперёд",
                maxBar <= cfg.maxBarOffset),
            Check("Голова", headText(headWorst), abs(headWorst) <= cfg.maxHead),
            Check("Темп вниз", "%.1f с".format(down), down >= cfg.minDownSec),
        )
        // Готовимся к следующему повтору: верх = точка, где закончили.
        phase = Phase.TOP
        topMax = upMax
        headAtHigh = headTop
        if (m.hip < topMax - cfg.startDrop) beginRep(m)
        return RepResult(count, down, up, checks)
    }

    private fun headText(h: Float) = when {
        h > 0 -> "${h.r()}° вниз"
        else -> "${(-h).r()}° вверх"
    }

    private fun Float.r() = roundToInt()
}

/** Всё, что нужно нарисовать на одном кадре. */
data class LiveState(
    val imageW: Int,
    val imageH: Int,
    val body: SideBody?,
    val metrics: FrameMetrics?,
    val trail: List<P>,
    val repCount: Int,
    val phase: Phase,
    val lastRep: RepResult?,
    val justCompleted: RepResult?,
    val cfg: RdlConfig,
)

/** Сессия: сглаживание → поза сбоку → метрики → повторы. */
class RdlSession(val cfg: RdlConfig = RdlConfig()) {
    private val smoother = LandmarkSmoother()
    private val tracker = RepTracker(cfg)
    private val trail = ArrayDeque<Pair<Long, P>>()
    private val _reps = mutableListOf<RepResult>()
    val reps: List<RepResult> get() = synchronized(this) { _reps.toList() }

    @Synchronized
    fun reset() {
        smoother.reset(); tracker.reset(); trail.clear(); _reps.clear()
    }

    @Synchronized
    fun process(raw: List<RawLandmark>?, w: Int, h: Int, tMs: Long): LiveState {
        var body: SideBody? = null
        var metrics: FrameMetrics? = null
        var done: RepResult? = null
        if (raw != null && raw.size >= 33) {
            body = PoseMath.sideBody(smoother.smooth(raw, w, h, tMs))
            if (body != null) {
                metrics = PoseMath.metrics(body, tMs)
                done = tracker.update(metrics)
                if (done != null) _reps += done
                trail.addLast(tMs to body.wrist)
            }
        }
        while (trail.isNotEmpty() && tMs - trail.first().first > 1500) trail.removeFirst()
        return LiveState(
            imageW = w, imageH = h, body = body, metrics = metrics,
            trail = trail.map { it.second }, repCount = tracker.count, phase = tracker.phase,
            lastRep = _reps.lastOrNull(), justCompleted = done, cfg = cfg,
        )
    }

    fun report(): String {
        val list = reps
        if (list.isEmpty()) return "Повторов пока нет.\n\nВстаньте боком к камере так, чтобы в кадр попадало всё тело."
        val sb = StringBuilder()
        sb.append("Повторов: ${list.size}\n")
        sb.append("Среднее: вниз %.1f с, вверх %.1f с\n\n".format(
            list.map { it.downSec }.average(), list.map { it.upSec }.average()))
        for (r in list) {
            sb.append("Повтор ${r.index}: вниз %.1f с / вверх %.1f с\n".format(r.downSec, r.upSec))
            for (c in r.checks) sb.append("  ${if (c.ok) "✅" else "❌"} ${c.label}: ${c.value}\n")
            sb.append('\n')
        }
        return sb.toString().trimEnd()
    }
}
