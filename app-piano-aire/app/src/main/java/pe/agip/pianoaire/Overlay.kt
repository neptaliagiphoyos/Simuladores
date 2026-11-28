package pe.agip.pianoaire

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.DashPathEffect
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

/** Dibuja encima del video: franjas, línea del centro, mano y notas. */
class Overlay(ctx: Context, private val hands: Hands) : View(ctx) {
    var imgW = 4f; var imgH = 3f
    var hud = ""
    private val nom = arrayOf("Do", "Do#", "Re", "Re#", "Mi", "Fa", "Fa#", "Sol", "Sol#", "La", "La#", "Si")
    private val dp = resources.displayMetrics.density
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG)
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 12 * dp; isFakeBoldText = true }
    private val chains = arrayOf(intArrayOf(0, 1, 2, 3, 4), intArrayOf(0, 5, 6, 7, 8), intArrayOf(9, 10, 11, 12),
        intArrayOf(13, 14, 15, 16), intArrayOf(0, 17, 18, 19, 20), intArrayOf(5, 9, 13, 17))

    private fun nm(m: Int) = nom[m % 12] + (m / 12 - 1)

    /** Rectángulo del video dentro de la vista (igual que PreviewView en FIT_CENTER) */
    private fun rect(): RectF {
        val s = minOf(width / imgW, height / imgH)
        val w = imgW * s; val h = imgH * s
        return RectF((width - w) / 2, (height - h) / 2, (width + w) / 2, (height + h) / 2)
    }

    override fun onDraw(c: Canvas) {
        val r = rect()
        fun X(x: Float) = r.left + x * r.width()
        fun Y(y: Float) = r.top + y * r.height()
        val xm = X(0.5f)
        val nb = hands.nb
        for (b in 0 until nb) {
            val y0 = Y(1 - (b + 1f) / nb); val y1 = Y(1 - b.toFloat() / nb)
            for (side in 0..1) {
                val role = if (side == 0) 'L' else 'R'
                val a = if (side == 0) r.left else xm
                val z = if (side == 0) xm else r.right
                val on = hands.band[role] == b
                fill.color = when { on -> Color.argb(56, 51, 80, 255); b % 2 == 1 -> Color.argb(46, 0, 0, 0); else -> Color.argb(15, 255, 255, 255) }
                c.drawRect(a, y0, z, y1, fill)
                line.color = Color.argb(36, 255, 255, 255); line.strokeWidth = 1 * dp; line.pathEffect = null
                c.drawLine(a, y1, z, y1, line)
                val d0 = if (side == 0) 0 else 5
                val lab = nm(hands.midi(d0, b)) + " – " + nm(hands.midi(d0 + 4, b))
                text.color = if (on) Color.WHITE else Color.argb(140, 255, 255, 255)
                text.textAlign = if (side == 0) Paint.Align.LEFT else Paint.Align.RIGHT
                c.drawText(lab, if (side == 0) a + 6 * dp else z - 6 * dp, (y0 + y1) / 2 + 4 * dp, text)
            }
        }
        line.color = Color.argb(90, 255, 255, 255); line.strokeWidth = 2 * dp
        line.pathEffect = DashPathEffect(floatArrayOf(6 * dp, 6 * dp), 0f)
        c.drawLine(xm, r.top, xm, r.bottom, line)
        line.pathEffect = null
        line.color = Color.argb(140, 61, 220, 132); line.strokeWidth = 2 * dp
        for (lm in hands.lastHands) for (ch in chains) for (k in 1 until ch.size)
            c.drawLine(X(lm[ch[k - 1]].x), Y(lm[ch[k - 1]].y), X(lm[ch[k]].x), Y(lm[ch[k]].y), line)
        text.textAlign = Paint.Align.CENTER
        for (f in hands.snapshot()) {
            val x = X(f.x); val y = Y(f.y)
            fill.color = if (f.on) Color.rgb(255, 77, 109) else Color.argb(205, 61, 220, 132)
            c.drawCircle(x, y, (if (f.on) 11 else 6) * dp, fill)
            if (f.note >= 0) { text.color = Color.WHITE; c.drawText(nom[f.note % 12], x, y - 14 * dp, text) }
        }
        text.textAlign = Paint.Align.LEFT; text.color = Color.rgb(207, 214, 255)
        c.drawText(hud, 8 * dp, 18 * dp, text)
    }
}
