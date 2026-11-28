package pe.agip.pianoaire

import kotlin.math.floor
import kotlin.math.hypot

/** Punto de la mano en coordenadas de pantalla normalizadas (0..1), ya espejado si la cámara es la frontal. */
data class P(val x: Float, val y: Float)

/**
 * Modo Manos libres (igual que la página):
 *  - Izquierda (meñique→pulgar): Do Re Mi Fa Sol. Derecha (pulgar→meñique): La Si Do Re Mi.
 *  - Suena el dedo DOBLADO.
 *  - 6 franjas de altura por mano: cada franja corre los 5 dedos una nota de la escala (franja 2 = sin correr).
 */
class Hands(private val sampler: Sampler) {
    class Finger(val role: Char, val j: Int) {
        var x = 0f; var y = 0f
        var st = true
        var r: Float? = null
        var on = false
        var voice = 0
        var key = -1
        var note = -1
        var seen = false
    }

    val tips = intArrayOf(4, 8, 12, 16, 20)
    private val pip = mapOf(4 to 3, 8 to 6, 12 to 10, 16 to 14, 20 to 18)
    private val maj = intArrayOf(0, 2, 4, 5, 7, 9, 11)
    val nb = 6
    val mid = 2
    var base = 60
    var ton = 0
    var vol = 0.55f
    val band = HashMap<Char, Int>()
    val fing = HashMap<String, Finger>()
    @Volatile var lastHands: List<List<P>> = emptyList()

    fun midi(deg: Int, b: Int): Int {
        val d = deg + b - mid
        return base + ton + 12 * Math.floorDiv(d, 7) + maj[Math.floorMod(d, 7)]
    }

    private fun dist(a: P, b: P) = hypot(a.x - b.x, a.y - b.y)
    private fun ratio(lm: List<P>, ti: Int): Float {
        val ref = if (ti == 4) lm[17] else lm[0]
        return dist(lm[ti], ref) / maxOf(1e-6f, dist(lm[pip[ti]!!], ref))
    }
    /** Doblado: con histéresis; si se dobla rápido (cae >0.06 en un cuadro y ya pasó 1.10) cuenta sin esperar */
    private fun pressed(f: Finger, lm: List<P>, ti: Int): Boolean {
        val r = ratio(lm, ti)
        val fast = f.r != null && f.r!! - r > 0.06f && r < 1.10f
        f.r = r
        if (f.st) { if (r <= 1.02f || fast) f.st = false } else if (r > 1.12f) f.st = true
        return !f.st
    }
    private fun bandOf(role: Char, py: Float): Int {
        val pos = (1 - py) * nb
        var b = band[role] ?: (floor(pos).toInt().coerceIn(0, nb - 1))
        if (pos > b + 1.15f || pos < b - 0.15f) b = floor(pos).toInt().coerceIn(0, nb - 1)
        band[role] = b
        return b
    }

    @Synchronized
    fun process(hands: List<List<P>>) {
        lastHands = hands
        fing.values.forEach { it.seen = false }
        val roles: List<Pair<Char, List<P>>> =
            if (hands.size >= 2) {
                val o = hands.take(2).sortedBy { it[0].x }
                listOf('L' to o[0], 'R' to o[1])
            } else hands.map { (if (it[0].x >= 0.5f) 'R' else 'L') to it }
        for ((role, lm) in roles) {
            val py = (lm[0].y + lm[5].y + lm[9].y + lm[13].y + lm[17].y) / 5f
            val b = bandOf(role, py)
            tips.forEachIndexed { j, ti ->
                val id = "$role-$ti"
                val f = fing.getOrPut(id) { Finger(role, j).also { it.x = lm[ti].x; it.y = lm[ti].y } }
                f.seen = true
                f.x += (lm[ti].x - f.x) * 0.6f; f.y += (lm[ti].y - f.y) * 0.6f
                val down = pressed(f, lm, ti)
                val deg = if (role == 'L') 4 - j else 5 + j
                val m = midi(deg, b)
                f.note = m
                if (down && !f.on) { f.on = true; f.key = m; f.voice = sampler.noteOn(m, vol) }
                else if (!down && f.on) { f.on = false; sampler.noteOff(f.voice); f.voice = 0; f.key = -1 }
                else if (f.on && m != f.key) { sampler.noteOff(f.voice); f.key = m; f.voice = sampler.noteOn(m, vol) }
            }
        }
        val it = fing.entries.iterator()
        while (it.hasNext()) { val e = it.next(); if (!e.value.seen) { if (e.value.on) sampler.noteOff(e.value.voice); it.remove() } }
    }

    @Synchronized
    fun releaseAll() { fing.values.forEach { if (it.on) sampler.noteOff(it.voice) }; fing.clear() }

    @Synchronized
    fun snapshot(): List<Finger> = fing.values.map { f -> Finger(f.role, f.j).also { c -> c.x = f.x; c.y = f.y; c.on = f.on; c.note = f.note } }
}
