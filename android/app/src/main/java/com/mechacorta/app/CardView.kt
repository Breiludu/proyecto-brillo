package com.mechacorta.app

import CardType
import CardType.*
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.view.View

const val CREAM = 0xFFF8EFDC.toInt()
const val TABLE = 0xFF17302E.toInt()
const val TABLE_LIGHT = 0xFF24453F.toInt()
const val FUSE = 0xFFF28A3A.toInt()
const val MUTED = 0xFFA9C0B8.toInt()

/* Una carta dibujada con formas simples. card = null es el reverso (el mazo). */
class CardView(context: Context) : View(context) {
    var card: CardType? = null
        set(v) { field = v; describe(); invalidate() }
    var count = 1
        set(v) { field = v; describe(); invalidate() }
    var empty = false
        set(v) { field = v; describe(); invalidate() }
    var chosen = false
        set(v) { field = v; invalidate() }

    private val d = resources.displayMetrics.density
    private val p = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val r = RectF()

    private fun describe() {
        contentDescription = when {
            empty -> "Hueco vacío"
            card == null -> "Mazo, $count cartas"
            else -> card!!.title + if (count > 1) ", $count" else ""
        }
    }

    override fun onDraw(c: Canvas) {
        val w = width.toFloat(); val h = height.toFloat(); val m = 3 * d
        r.set(m, m, w - m, h - m)
        p.style = Paint.Style.FILL
        if (empty) {
            p.style = Paint.Style.STROKE; p.strokeWidth = 1.5f * d; p.color = MUTED
            c.drawRoundRect(r, 10 * d, 10 * d, p)
            return
        }
        val type = card
        p.color = if (type == null) FUSE else CREAM
        c.drawRoundRect(r, 10 * d, 10 * d, p)
        if (chosen) {
            p.style = Paint.Style.STROKE; p.strokeWidth = 4 * d; p.color = FUSE
            c.drawRoundRect(r, 10 * d, 10 * d, p)
        }
        val size = minOf(w * 0.62f, h * 0.5f)
        c.save()
        c.translate((w - size) / 2, h * 0.14f)
        c.scale(size / 24f, size / 24f)
        icon(c, type ?: EXPLODING_KITTEN, type?.color ?: TABLE)
        c.restore()

        p.style = Paint.Style.FILL
        p.textAlign = Paint.Align.CENTER
        p.isFakeBoldText = true
        p.color = TABLE
        val label = type?.title ?: "$count"
        p.textSize = (if (type == null) 20 else 13) * d
        val max = w - 12 * d
        val tw = p.measureText(label)
        if (tw > max) p.textSize *= max / tw
        c.drawText(label, w / 2, h - 16 * d, p)

        if (type != null && count > 1) {
            p.color = type.color
            c.drawCircle(w - 16 * d, 16 * d, 12 * d, p)
            p.color = CREAM; p.textSize = 14 * d
            c.drawText("$count", w - 16 * d, 21 * d, p)
        }
    }

    // Dibujos en una cuadrícula de 24x24
    private fun icon(c: Canvas, t: CardType, color: Int) {
        p.color = color; p.strokeWidth = 2.4f
        p.strokeCap = Paint.Cap.ROUND; p.strokeJoin = Paint.Join.ROUND
        fun line(vararg xy: Float) {
            p.style = Paint.Style.STROKE
            path.reset(); path.moveTo(xy[0], xy[1])
            for (i in 2 until xy.size step 2) path.lineTo(xy[i], xy[i + 1])
            c.drawPath(path, p)
        }
        fun ring(x: Float, y: Float, rad: Float) { p.style = Paint.Style.STROKE; c.drawCircle(x, y, rad, p) }
        fun dot(x: Float, y: Float, rad: Float) { p.style = Paint.Style.FILL; c.drawCircle(x, y, rad, p) }
        fun arc(x1: Float, y1: Float, x2: Float, y2: Float, from: Float, sweep: Float) {
            p.style = Paint.Style.STROKE; c.drawArc(x1, y1, x2, y2, from, sweep, false, p)
        }
        when (t) {
            EXPLODING_KITTEN -> { dot(10f, 15f, 7.5f); arc(13f, 3f, 21f, 13f, 180f, 110f); line(20f, 2f, 22f, 1f); line(21f, 5f, 23f, 6f) }
            DEFUSE -> { ring(6f, 19f, 3f); ring(18f, 19f, 3f); line(8f, 16.5f, 17f, 3f); line(16f, 16.5f, 7f, 3f) }
            ATTACK -> { line(4f, 5f, 11f, 12f, 4f, 19f); line(13f, 5f, 20f, 12f, 13f, 19f) }
            SKIP -> { arc(3f, 6f, 19f, 22f, 190f, 150f); line(20f, 5f, 18.5f, 11f, 12.5f, 10f); dot(11f, 18f, 2f) }
            FAVOR -> { line(3f, 8f, 20f, 8f, 16f, 4f); line(21f, 16f, 4f, 16f, 8f, 20f) }
            SHUFFLE -> { line(3f, 6f, 8f, 6f, 16f, 18f, 21f, 18f); line(3f, 18f, 8f, 18f, 16f, 6f, 21f, 6f); line(18f, 3f, 21f, 6f, 18f, 9f); line(18f, 15f, 21f, 18f, 18f, 21f) }
            SEE_THE_FUTURE -> { line(1.5f, 10f, 10f, 10f, 10f, 14f, 1.5f, 14f, 1.5f, 10f); line(10f, 10f, 14f, 7f, 14f, 17f, 10f, 14f); line(18f, 12f, 22.5f, 12f); line(17.5f, 7.5f, 21.5f, 5f); line(17.5f, 16.5f, 21.5f, 19f) }
            NOPE -> { ring(12f, 12f, 9f); line(6f, 6f, 18f, 18f) }
            TACOCAT -> { line(7f, 4f, 17f, 4f); line(12f, 4f, 12f, 21f); line(8f, 9f, 16f, 11f); line(8f, 13f, 16f, 15f); line(9f, 17f, 15f, 19f) }
            CATTERMELON -> { arc(4f, 7f, 20f, 23f, 0f, 180f); line(4f, 15f, 4f, 4f); line(20f, 15f, 20f, 4f); line(2f, 8f, 6f, 8f); line(18f, 8f, 22f, 8f) }
            BEARD_CAT -> { line(6f, 6f, 18f, 6f, 18f, 21f, 6f, 21f, 6f, 6f); line(10f, 3f, 14f, 3f); line(12f, 10f, 12f, 17f); line(8.7f, 13.5f, 15.3f, 13.5f) }
            HAIRY_POTATO_CAT -> line(6f, 3f, 18f, 3f, 6f, 8f, 18f, 11f, 6f, 15f, 18f, 18f, 6f, 21f, 18f, 21f)
            RAINBOW_RALPHING_CAT -> { arc(5f, 2f, 19f, 16f, 125f, 290f); line(8.5f, 15f, 9f, 18f, 15f, 18f, 15.5f, 15f); line(10f, 21.5f, 14f, 21.5f) }
        }
    }
}
