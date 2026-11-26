package app.formcoach.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import app.formcoach.pose.LiveState
import app.formcoach.pose.P
import app.formcoach.pose.Phase
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** Рисует скелет, углы, шкалу диапазона, счётчик и итог повтора поверх камеры или видео. */
class OverlayView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null,
) : View(context, attrs) {

    /** FILL — как PreviewView (обрезка по краям), FIT — как VideoView (поля по краям). */
    enum class Fit { FILL, FIT }

    var fit = Fit.FILL
    private var state: LiveState? = null

    private val dp = resources.displayMetrics.density
    private val green = Color.parseColor("#2ECC71")
    private val red = Color.parseColor("#E74C3C")
    private val yellow = Color.parseColor("#F1C40F")
    private val blue = Color.parseColor("#5DADE2")

    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeWidth = 5 * dp
    }
    private val dash = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; strokeWidth = 2 * dp
        pathEffect = DashPathEffect(floatArrayOf(8 * dp, 6 * dp), 0f)
    }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = 13 * dp; color = Color.WHITE }
    private val big = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 34 * dp; color = Color.WHITE; isFakeBoldText = true
    }
    private val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.argb(190, 15, 18, 22) }

    fun update(s: LiveState?) {
        state = s; invalidate()
    }

    override fun onDraw(c: Canvas) {
        val s = state
        if (s == null || s.imageW == 0) {
            drawHint(c, "Встаньте боком к камере,\nвсё тело в кадре")
            return
        }
        val sx = width.toFloat() / s.imageW
        val sy = height.toFloat() / s.imageH
        val scale = if (fit == Fit.FILL) max(sx, sy) else min(sx, sy)
        val ox = (width - s.imageW * scale) / 2f
        val oy = (height - s.imageH * scale) / 2f
        fun X(p: P) = ox + p.x * scale
        fun Y(p: P) = oy + p.y * scale

        val b = s.body
        val m = s.metrics
        val cfg = s.cfg
        if (b != null && m != null) {
            // Вертикаль над серединой стопы — траектория гантели
            val barOk = m.torso < cfg.barCheckFromTorso || m.barOffset <= cfg.maxBarOffset
            dash.color = if (barOk) green else red
            val mx = ox + b.midfootX * scale
            c.drawLine(mx, Y(b.toe), mx, Y(b.shoulder) - 40 * dp, dash)

            // След кисти (гантели)
            if (s.trail.size > 1) {
                val path = Path()
                s.trail.forEachIndexed { i, p -> if (i == 0) path.moveTo(X(p), Y(p)) else path.lineTo(X(p), Y(p)) }
                line.color = Color.argb(150, 46, 204, 113); line.strokeWidth = 3 * dp
                c.drawPath(path, line)
            }

            // Продолжение линии спины — где должна быть голова
            val tx = b.shoulder.x - b.hip.x
            val ty = b.shoulder.y - b.hip.y
            val tl = hypot(tx, ty).coerceAtLeast(1f)
            val neck = hypot(b.ear.x - b.shoulder.x, b.ear.y - b.shoulder.y)
            val ext = P(b.shoulder.x + tx / tl * neck, b.shoulder.y + ty / tl * neck)
            dash.color = Color.WHITE
            c.drawLine(X(b.shoulder), Y(b.shoulder), X(ext), Y(ext), dash)

            val kneeOk = m.knee >= cfg.minKnee
            val shinOk = m.shin <= cfg.maxShin
            val headOk = abs(m.head) <= cfg.maxHead
            line.strokeWidth = 5 * dp
            seg(c, X(b.hip), Y(b.hip), X(b.knee), Y(b.knee), if (kneeOk) green else red)
            seg(c, X(b.knee), Y(b.knee), X(b.ankle), Y(b.ankle), if (shinOk && kneeOk) green else red)
            seg(c, X(b.ankle), Y(b.ankle), X(b.toe), Y(b.toe), green)
            seg(c, X(b.hip), Y(b.hip), X(b.shoulder), Y(b.shoulder), Color.WHITE)
            seg(c, X(b.shoulder), Y(b.shoulder), X(b.ear), Y(b.ear), if (headOk) blue else red)
            seg(c, X(b.shoulder), Y(b.shoulder), X(b.elbow), Y(b.elbow), Color.argb(160, 255, 255, 255))
            seg(c, X(b.elbow), Y(b.elbow), X(b.wrist), Y(b.wrist), Color.argb(160, 255, 255, 255))

            for (p in listOf(b.ear, b.shoulder, b.hip, b.knee, b.ankle)) dot(c, X(p), Y(p), 5f, Color.WHITE)
            dot(c, X(b.wrist), Y(b.wrist), 8f, green)

            // Подписи
            val side = if (b.facing > 0) -1f else 1f // подписи со стороны спины
            val lx = side * 14 * dp
            pill(c, "Бедро ${m.hip.r()}°", X(b.hip) + lx, Y(b.hip), Color.WHITE, side < 0)
            pill(c, "Колено ${m.knee.r()}°", X(b.knee) + lx, Y(b.knee), if (kneeOk) green else red, side < 0)
            pill(c, "Голень ${m.shin.r()}° от вертикали", X(b.ankle) + lx, (Y(b.knee) + Y(b.ankle)) / 2,
                if (shinOk) green else red, side < 0)
            pill(c, "Корпус ${m.torso.r()}°", (X(b.hip) + X(b.shoulder)) / 2 + lx,
                (Y(b.hip) + Y(b.shoulder)) / 2 - 16 * dp, Color.WHITE, side < 0)
            val headTxt = if (m.head >= 0) "${m.head.r()}° вниз" else "${(-m.head).r()}° вверх"
            pill(c, "Голова $headTxt", X(b.ear), Y(b.ear) - 22 * dp, if (headOk) green else red, side < 0)

            rangeBar(c, m.hip, s)
        }

        // Счётчик
        val top = 28 * dp
        c.drawText("${s.repCount}", 16 * dp, top + 26 * dp, big)
        text.color = Color.WHITE
        val phaseTxt = when {
            b == null -> "нет позы — встаньте боком"
            s.phase == Phase.DOWN -> "↓ опускание"
            s.phase == Phase.UP -> "↑ подъём"
            else -> "вверху"
        }
        c.drawText("повторов · $phaseTxt", 16 * dp, top + 46 * dp, text)

        s.lastRep?.let { rep ->
            val rows = rep.checks.chunked(2)
            val lh = 20 * dp
            val h = 36 * dp + rows.size * lh
            val r = RectF(8 * dp, height - h - 8 * dp, width - 8 * dp, height - 8 * dp)
            c.drawRoundRect(r, 12 * dp, 12 * dp, bg)
            text.isFakeBoldText = true
            c.drawText("Повтор ${rep.index} · вниз %.1f с / вверх %.1f с".format(rep.downSec, rep.upSec),
                r.left + 12 * dp, r.top + 24 * dp, text)
            text.isFakeBoldText = false
            val colW = (r.width() - 24 * dp) / 2
            rows.forEachIndexed { i, pair ->
                pair.forEachIndexed { j, ch ->
                    val x = r.left + 12 * dp + j * colW
                    val y = r.top + 24 * dp + (i + 1) * lh
                    dot(c, x + 5 * dp, y - 4 * dp, 5f, if (ch.ok) green else red)
                    c.drawText(fitText("${ch.label}: ${ch.value}", colW - 18 * dp), x + 16 * dp, y, text)
                }
            }
        }
    }

    private fun rangeBar(c: Canvas, hip: Float, s: LiveState) {
        val w = 14 * dp
        val x = width - 26 * dp
        val top = height * 0.30f
        val bot = height * 0.70f
        fun yOf(a: Float) = top + (180f - a.coerceIn(60f, 180f)) / 120f * (bot - top)
        c.drawRoundRect(RectF(x - w / 2 - 4 * dp, top - 24 * dp, x + w / 2 + 4 * dp, bot + 20 * dp), 8 * dp, 8 * dp, bg)
        fill.color = Color.argb(120, 255, 255, 255)
        c.drawRect(x - 2 * dp, top, x + 2 * dp, bot, fill)
        fill.color = green
        c.drawRect(x - w / 2, yOf(180f), x + w / 2, yOf(s.cfg.lockoutHip), fill)
        c.drawRect(x - w / 2, yOf(s.cfg.bottomZoneHip), x + w / 2, yOf(60f), fill)
        val y = yOf(hip)
        val tri = Path().apply {
            moveTo(x - w / 2 - 2 * dp, y); lineTo(x - w / 2 - 14 * dp, y - 8 * dp); lineTo(x - w / 2 - 14 * dp, y + 8 * dp); close()
        }
        fill.color = yellow
        c.drawPath(tri, fill)
        text.textSize = 10 * dp
        c.drawText("180°", x - 11 * dp, top - 8 * dp, text)
        c.drawText("60°", x - 9 * dp, bot + 14 * dp, text)
        text.textSize = 13 * dp
    }

    private fun seg(c: Canvas, x1: Float, y1: Float, x2: Float, y2: Float, color: Int) {
        line.color = color
        c.drawLine(x1, y1, x2, y2, line)
    }

    private fun dot(c: Canvas, x: Float, y: Float, rDp: Float, color: Int) {
        fill.color = color
        c.drawCircle(x, y, rDp * dp, fill)
    }

    /** Подпись на тёмной плашке. leftOf=true — плашка уходит влево от точки. */
    private fun pill(c: Canvas, s: String, x: Float, y: Float, color: Int, leftOf: Boolean) {
        val tw = text.measureText(s)
        val pad = 6 * dp
        val left = if (leftOf) x - tw - 2 * pad else x
        val r = RectF(left, y - 11 * dp, left + tw + 2 * pad, y + 9 * dp)
        // Не вылезать за экран
        if (r.left < 4 * dp) r.offset(4 * dp - r.left, 0f)
        if (r.right > width - 44 * dp) r.offset(width - 44 * dp - r.right, 0f)
        c.drawRoundRect(r, 6 * dp, 6 * dp, bg)
        text.color = color
        c.drawText(s, r.left + pad, y + 4 * dp, text)
        text.color = Color.WHITE
    }

    private fun drawHint(c: Canvas, msg: String) {
        val lines = msg.split('\n')
        var y = height / 2f - lines.size * 10 * dp
        for (l in lines) {
            val w = text.measureText(l)
            c.drawText(l, (width - w) / 2, y, text)
            y += 20 * dp
        }
    }

    private fun fitText(s: String, maxW: Float): String {
        if (text.measureText(s) <= maxW) return s
        var t = s
        while (t.length > 3 && text.measureText("$t…") > maxW) t = t.dropLast(1)
        return "$t…"
    }

    private fun Float.r() = roundToInt()
}
