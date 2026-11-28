package pe.agip.pianoaire

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.ConcurrentLinkedQueue
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.tanh

/**
 * Sampler propio con AudioTrack en modo de baja latencia.
 * Mezcla las voces en un hilo de audio con bloques del tamaño nativo del celular (framesPerBurst),
 * así la nota sale en ~10-20 ms en vez de los 40-100 ms del navegador.
 */
class Sampler(private val ctx: Context) {
    class Sample(val data: FloatArray, val rate: Int, val root: Int, val loopStart: Int, val loopEnd: Int)
    private class Voice(val id: Int, val s: Sample, var pos: Double, val step: Double, val vol: Float) {
        var env = 0f
        var releasing = false
        var relMul = 1f
        var dead = false
    }
    private sealed class Ev {
        class On(val id: Int, val midi: Int, val vol: Float) : Ev()
        class Off(val id: Int) : Ev()
        object AllOff : Ev()
    }

    private val am = ctx.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    val sr: Int = am.getProperty(AudioManager.PROPERTY_OUTPUT_SAMPLE_RATE)?.toIntOrNull() ?: 48000
    val burst: Int = am.getProperty(AudioManager.PROPERTY_OUTPUT_FRAMES_PER_BUFFER)?.toIntOrNull() ?: 192
    private val events = ConcurrentLinkedQueue<Ev>()
    private val voices = ArrayList<Voice>()
    @Volatile private var bank: Map<Int, Sample> = emptyMap()
    @Volatile private var running = false
    private var thread: Thread? = null
    private var track: AudioTrack? = null
    private var nextId = 1
    @Volatile var latencyMs = 0
        private set

    /** Carga el timbre (programa General MIDI) desde assets: p{prog}_48.wav y p{prog}_72.wav */
    fun load(prog: Int) {
        val m = HashMap<Int, Sample>()
        for (root in intArrayOf(48, 72)) {
            try { m[root] = readWav("p${prog}_$root.wav", root) } catch (_: Exception) {}
        }
        events.add(Ev.AllOff)
        bank = m
    }

    private fun readWav(name: String, root: Int): Sample {
        val bytes = ctx.assets.open(name).use { it.readBytes() }
        val bb = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var p = 12
        var rate = 44100
        var dataOff = -1
        var dataLen = 0
        while (p + 8 <= bytes.size) {
            val id = String(bytes, p, 4)
            val len = bb.getInt(p + 4)
            if (id == "fmt ") rate = bb.getInt(p + 12)
            if (id == "data") { dataOff = p + 8; dataLen = minOf(len, bytes.size - dataOff); break }
            p += 8 + len + (len and 1)
        }
        val n = dataLen / 2
        val raw = FloatArray(n) { bb.getShort(dataOff + it * 2) / 32768f }
        // Saltar el silencio inicial de la muestra (3 % del pico, menos 2 ms)
        var mx = 0f
        for (v in raw) if (kotlin.math.abs(v) > mx) mx = kotlin.math.abs(v)
        var h = 0
        while (h < n && kotlin.math.abs(raw[h]) < mx * 0.03f) h++
        h = max(0, h - rate / 500)
        if (h > rate * 0.3) h = 0
        val d = raw.copyOfRange(h, n)
        // Bucle de sostenido con fundido cruzado (igual que la página): tramo desde 1.4 s, N periodos de la nota
        val f = 440.0 * 2.0.pow((root - 69) / 12.0)
        val ls = (1.4 * rate).roundToInt()
        val le = ls + (max(1.0, (1.2 * f).roundToInt().toDouble()) / f * rate).roundToInt()
        if (le + 10 >= d.size) return Sample(d, rate, root, 0, 0)
        val fade = minOf((0.25 * rate).toInt(), ls, (le - ls) / 2)
        for (i in 0 until fade) {
            val w = i.toDouble() / fade
            d[le - fade + i] = (d[le - fade + i] * cos(w * PI / 2) + d[ls - fade + i] * sin(w * PI / 2)).toFloat()
        }
        return Sample(d, rate, root, ls, le)
    }

    fun noteOn(midi: Int, vol: Float = 1f): Int { val id = nextId++; events.add(Ev.On(id, midi, vol)); return id }
    fun noteOff(id: Int) { if (id > 0) events.add(Ev.Off(id)) }
    fun allOff() { events.add(Ev.AllOff) }

    fun start() {
        if (running) return
        running = true
        val minBuf = AudioTrack.getMinBufferSize(sr, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        val t = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_GAME)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setSampleRate(sr).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build())
            .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(max(minBuf, burst * 4 * 2))
            .build()
        try { t.bufferSizeInFrames = burst * 2 } catch (_: Exception) {}
        latencyMs = (t.bufferSizeInFrames * 1000 / sr)
        track = t
        t.play()
        thread = Thread({ loop(t) }, "audio").apply { priority = Thread.MAX_PRIORITY; start() }
    }

    fun stop() {
        running = false
        thread?.join(300)
        track?.let { try { it.stop(); it.release() } catch (_: Exception) {} }
        track = null
    }

    private fun loop(t: AudioTrack) {
        android.os.Process.setThreadPriority(android.os.Process.THREAD_PRIORITY_URGENT_AUDIO)
        val buf = FloatArray(burst)
        val attack = 1f / (0.004f * sr)
        val relMul = exp(-1.0 / (0.12 * sr)).toFloat()
        while (running) {
            while (true) {
                when (val e = events.poll() ?: break) {
                    is Ev.On -> {
                        val b = bank
                        val pref = if (e.midi < 60) 48 else 72
                        val s = b[pref] ?: b[48] ?: b[72]
                        if (s != null) {
                            val step = 2.0.pow((e.midi - s.root) / 12.0) * s.rate / sr
                            voices.add(Voice(e.id, s, 0.0, step, e.vol))
                        }
                    }
                    is Ev.Off -> voices.forEach { if (it.id == e.id) { it.releasing = true; it.relMul = relMul } }
                    is Ev.AllOff -> voices.forEach { it.releasing = true; it.relMul = relMul }
                }
            }
            java.util.Arrays.fill(buf, 0f)
            for (v in voices) {
                val d = v.s.data
                val looped = v.s.loopEnd > 0
                for (i in 0 until burst) {
                    var p = v.pos
                    if (looped && p >= v.s.loopEnd) { p -= (v.s.loopEnd - v.s.loopStart); v.pos = p }
                    val ip = p.toInt()
                    if (ip + 1 >= d.size) { v.dead = true; break }
                    val fr = (p - ip).toFloat()
                    val smp = d[ip] + (d[ip + 1] - d[ip]) * fr
                    if (v.releasing) { v.env *= v.relMul; if (v.env < 1e-4f) { v.dead = true; break } }
                    else if (v.env < 1f) v.env = minOf(1f, v.env + attack)
                    buf[i] += smp * v.env * v.vol
                    v.pos = p + v.step
                }
            }
            voices.removeAll { it.dead }
            // Límite suave: varias notas juntas no saturan (evita la distorsión al mover varios dedos)
            for (i in 0 until burst) buf[i] = tanh(buf[i] * 0.8f)
            t.write(buf, 0, burst, AudioTrack.WRITE_BLOCKING)
        }
    }
}
