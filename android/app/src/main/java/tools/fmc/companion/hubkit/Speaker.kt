package tools.fmc.companion.hubkit

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tanh

// CMFX iOS HubKit Speaker.swift: the watch speaker's stream (IMA ADPCM blocks at 10.67 kHz) and its tuning
// (cmf-watch-sdk src/wp2apps adpcm.py, tune.py, play.py), byte for byte.

class AdpcmEncoder(private val paths: Int = 0) {
    var predictor = 0; var index = 0

    companion object {
        val steps = intArrayOf(
            7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97,
            107, 118, 130, 143, 157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658, 724, 796,
            876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026, 4428, 4871,
            5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899, 15289, 16818, 18500, 20350, 22385, 24623,
            27086, 29794, 32767,
        )
        private val indexStep = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)

        /** (predictor, index) after [code]. */
        fun step(predictor: Int, index: Int, code: Int): Long {
            val st = steps[index]
            var diff = st shr 3
            if (code and 4 != 0) diff += st
            if (code and 2 != 0) diff += st shr 1
            if (code and 1 != 0) diff += st shr 2
            val p = (predictor + if (code and 8 != 0) -diff else diff).coerceIn(-32768, 32767)
            val i = (index + indexStep[code and 7]).coerceIn(0, 88)
            return (p.toLong() shl 32) or i.toLong()
        }
        fun pOf(s: Long) = (s shr 32).toInt()
        fun iOf(s: Long) = (s and 0xFFFFFFFFL).toInt()
    }

    private fun code(sample: Int): Int {
        val st = steps[index]
        var diff = sample - predictor
        var code = if (diff < 0) 8 else 0
        diff = abs(diff)
        if (diff >= st) { code = code or 4; diff -= st }
        if (diff >= st shr 1) { code = code or 2; diff -= st shr 1 }
        if (diff >= st shr 2) code = code or 1
        val s = step(predictor, index, code)
        predictor = pOf(s); index = iOf(s)
        return code
    }

    /** An even number of samples → one block: predictor i16, index u8, codes low nibble first. */
    fun block(samples: ShortArray, from: Int, to: Int): ByteArray {
        val n = to - from
        val out = ByteArray(3 + n / 2)
        out[0] = (predictor and 0xFF).toByte(); out[1] = ((predictor shr 8) and 0xFF).toByte(); out[2] = index.toByte()
        if (paths > 0) {
            val codes = trellis(samples, from, to)
            for (k in 0 until n step 2) out[3 + k / 2] = (codes[k] or (codes[k + 1] shl 4)).toByte()
            return out
        }
        var i = from; var o = 3
        while (i < to) {
            val lo = code(samples[i].toInt()); val hi = code(samples[i + 1].toInt())
            out[o++] = (lo or (hi shl 4)).toByte()
            i += 2
        }
        return out
    }

    private class Path(val e: Long, val p: Int, val i: Int, val node: Int)

    private fun trellis(samples: ShortArray, from: Int, to: Int): IntArray {
        val codes = ArrayList<Int>(); val parent = ArrayList<Int>()
        var kept = listOf(Path(0, predictor, index, -1))
        val next = ArrayList<Path>(paths * 4)
        for (j in from until to) {
            val x = samples[j].toInt()
            next.clear()
            for (path in kept) {
                val st = steps[path.i]
                var d = x - path.p
                val sign = if (d < 0) 8 else 0
                d = abs(d)
                var m = 0
                if (d >= st) { m = m or 4; d -= st }
                if (d >= st shr 1) { m = m or 2; d -= st shr 1 }
                if (d >= st shr 2) m = m or 1
                val cands = ArrayList<Int>(4)
                for (k in intArrayOf(m - 1, m, m + 1)) if (k in 0..7) cands += sign or k
                if (m == 0) cands += 8 - sign
                for (c in cands) {
                    val s = step(path.p, path.i, c)
                    val p1 = pOf(s); val i1 = iOf(s)
                    val e1 = path.e + (x - p1).toLong() * (x - p1)
                    val k = next.indexOfFirst { it.p == p1 && it.i == i1 }
                    if (k >= 0) {
                        if (e1 < next[k].e) { codes += c; parent += path.node; next[k] = Path(e1, p1, i1, codes.size - 1) }
                    } else { codes += c; parent += path.node; next += Path(e1, p1, i1, codes.size - 1) }
                }
            }
            kept = next.withIndex().sortedWith(compareBy({ it.value.e }, { it.index })).take(paths).map { it.value }
        }
        val best = kept[0]
        predictor = best.p; index = best.i
        val out = IntArray(to - from)
        var node = best.node; var k = to - from - 1
        while (node >= 0) { out[k] = codes[node]; node = parent[node]; k-- }
        return out
    }
}

object SpeakerTune {
    private fun biquad(x: DoubleArray, b0: Double, b1: Double, b2: Double, a0: Double, a1: Double, a2: Double): DoubleArray {
        val nb0 = b0 / a0; val nb1 = b1 / a0; val nb2 = b2 / a0; val na1 = a1 / a0; val na2 = a2 / a0
        val y = DoubleArray(x.size)
        var x1 = 0.0; var x2 = 0.0; var y1 = 0.0; var y2 = 0.0
        for (i in x.indices) {
            val v = x[i]
            val o = nb0 * v + nb1 * x1 + nb2 * x2 - na1 * y1 - na2 * y2
            x2 = x1; x1 = v; y2 = y1; y1 = o
            y[i] = o
        }
        return y
    }

    fun highpass(x: DoubleArray, rate: Double, hz: Double, q: Double = 0.7071): DoubleArray {
        val w = 2 * PI * hz / rate; val c = cos(w); val a = sin(w) / (2 * q)
        return biquad(x, (1 + c) / 2, -(1 + c), (1 + c) / 2, 1 + a, -2 * c, 1 - a)
    }

    fun lowpass(x: DoubleArray, rate: Double, hz: Double, q: Double = 0.7071): DoubleArray {
        val w = 2 * PI * hz / rate; val c = cos(w); val a = sin(w) / (2 * q)
        return biquad(x, (1 - c) / 2, 1 - c, (1 - c) / 2, 1 + a, -2 * c, 1 - a)
    }

    private fun peak(x: DoubleArray, rate: Double, hz: Double, db: Double, q: Double): DoubleArray {
        val A = 10.0.pow(db / 40); val w = 2 * PI * hz / rate; val c = cos(w); val a = sin(w) / (2 * q)
        return biquad(x, 1 + a * A, -2 * c, 1 - a * A, 1 + a / A, -2 * c, 1 - a / A)
    }

    private fun highShelf(x: DoubleArray, rate: Double, hz: Double, db: Double, s: Double = 0.9): DoubleArray {
        val A = 10.0.pow(db / 40); val w = 2 * PI * hz / rate; val c = cos(w); val sn = sin(w)
        val al = sn / 2 * sqrt((A + 1 / A) * (1 / s - 1) + 2)
        val r = 2 * sqrt(A) * al
        return biquad(x, A * ((A + 1) + (A - 1) * c + r), -2 * A * ((A - 1) + (A + 1) * c), A * ((A + 1) + (A - 1) * c - r),
            (A + 1) - (A - 1) * c + r, 2 * ((A - 1) - (A + 1) * c), (A + 1) - (A - 1) * c - r)
    }

    private fun virtualBass(x: DoubleArray, rate: Double, below: Double, amount: Double): DoubleArray {
        val b = lowpass(lowpass(x, rate, below), rate, below)
        var pk = b.maxOfOrNull { abs(it) } ?: 0.0
        if (pk == 0.0) pk = 1.0
        var h = DoubleArray(b.size) { b[it] * abs(b[it]) / pk + 0.6 * abs(b[it]) }
        h = highpass(highpass(h, rate, 380.0), rate, 380.0)
        h = lowpass(lowpass(h, rate, 900.0), rate, 900.0)
        return DoubleArray(h.size) { amount * h[it] }
    }

    private fun tame(x: DoubleArray, rate: Double): DoubleArray {
        val lo = 900.0; val hi = 1800.0; val overDb = -18.0; val ratio = 4.0; val attackMs = 5.0; val releaseMs = 150.0
        var band = lowpass(highpass(highpass(x, rate, lo), rate, lo), rate, hi)
        band = lowpass(band, rate, hi)
        val at = exp(-1 / (rate * attackMs / 1000)); val rl = exp(-1 / (rate * releaseMs / 1000))
        var eb = 1.0; var ea = 1.0
        val k = 10.0.pow(overDb / 20)
        val out = DoubleArray(x.size)
        for (i in x.indices) {
            val v = x[i]; val b = band[i]
            var s = abs(b); var c = if (s > eb) at else rl
            eb = c * eb + (1 - c) * s
            s = abs(v); c = if (s > ea) at else rl
            ea = c * ea + (1 - c) * s
            val lim = k * ea
            val g = if (eb > lim && lim > 0) (lim * (eb / lim).pow(1 / ratio)) / eb else 1.0
            out[i] = v - (1 - g) * b
        }
        return out
    }

    private fun compress(x: DoubleArray, rate: Double, ceiling: Double, ratio: Double = 2.5): DoubleArray {
        val thresholdDb = -24.0; val attackMs = 10.0; val releaseMs = 200.0
        val at = exp(-1 / (rate * attackMs / 1000)); val rl = exp(-1 / (rate * releaseMs / 1000))
        val thr = 10.0.pow(thresholdDb / 20) * 32768
        var env = 0.0
        val out = DoubleArray(x.size)
        for (i in x.indices) {
            val v = x[i]; val a = abs(v)
            env = if (a > env) at * env + (1 - at) * a else rl * env + (1 - rl) * a
            val g = if (env > thr) (thr * (env / thr).pow(1 / ratio)) / env else 1.0
            out[i] = v * g
        }
        var top = out.maxOfOrNull { abs(it) } ?: 0.0
        if (top == 0.0) top = 1.0
        val stride = maxOf(1, out.size / 20000)
        val srt = (out.indices step stride).map { abs(out[it]) }.sorted()
        val p = if (srt.isEmpty()) top else srt[(srt.size * 0.999).toInt()]
        val k = ceiling * 32767 / maxOf(p, 1.0); val lim = ceiling * 32767
        return DoubleArray(out.size) { (out[it] * k).coerceIn(-lim, lim) }
    }

    fun level(samples: ShortArray, rate: Int): Double {
        val n = (rate * 0.4).toInt()
        val powers = ArrayList<Double>()
        var k = 0
        while (k + n <= samples.size) {
            var acc = 0.0
            for (j in k until k + n) acc += samples[j].toDouble() * samples[j]
            powers += acc / n
            k += n
        }
        val floor = (32767.0 * 10.0.pow(-50.0 / 20)).pow(2)
        val loud = powers.filter { it > floor }
        if (loud.isEmpty()) return 1.0
        val mean = loud.sum() / loud.size
        val kept = loud.filter { it >= mean / 10 }
        val rmsDb = 10 * log10(kept.sum() / kept.size / (32767.0 * 32767.0))
        return 10.0.pow((-14 - rmsDb).coerceIn(-6.0, 12.0) / 20)
    }

    fun forSpeaker(samples: ShortArray, rate: Int, level: Boolean = false, smooth: Boolean = true): ShortArray {
        val r = rate.toDouble()
        val g = if (level) level(samples, rate) else 1.0
        var x = DoubleArray(samples.size) { samples[it] * g }
        val vb = virtualBass(x, r, 160.0, 0.9)
        x = highpass(x, r, 160.0)
        for (i in x.indices) x[i] += vb[i]
        x = peak(x, r, 420.0, 6.0, 0.9)
        x = peak(x, r, 900.0, -5.0, 0.8)
        x = highShelf(x, r, 2800.0, -4.0)
        x = tame(x, r)
        x = compress(x, r, 0.5, if (smooth) 2.5 else 1.0)
        val lo = lowpass(lowpass(x, r, 500.0), r, 500.0)
        var lim = 0.125 * 32767
        for (i in x.indices) x[i] = x[i] - lo[i] + lim * tanh(lo[i] / lim)
        lim = 0.5 * 32767
        return ShortArray(x.size) { x[it].coerceIn(-lim, lim).toInt().toShort() }
    }
}

/** The watch's speaker stream (play.py): `o khz mode`, `t title`, `x shimmer`, `a seq:u16 block`, `c`; `F next room` credit. */
object SpeakerProto {
    const val rate = 10667
    const val outKhz = 16
    const val samplesPerBlock = 244
    const val shimmer = 40
    const val paths = 4

    fun open() = bytes('o'.code, outKhz, 1)
    fun title(s: String) = byteArrayOf(ch('t')) + s.toByteArray().let { it.copyOf(minOf(it.size, 40)) }
    fun excite(amount: Int = shimmer) = bytes('x'.code, amount)
    fun stop() = byteArrayOf(ch('c'))

    fun blocks(samples: ShortArray, pad: Boolean = true, paths: Int = 0): List<ByteArray> {
        val n = samplesPerBlock
        var len = samples.size + if (pad) rate * 2 / 5 else 0
        if (len % n != 0) len += n - len % n
        val s = samples.copyOf(len)
        val enc = AdpcmEncoder(paths)
        val out = ArrayList<ByteArray>(len / n)
        var seq = 0
        for (i in 0 until len step n) {
            out += bytes('a'.code, seq and 0xFF, (seq shr 8) and 0xFF) + enc.block(s, i, i + n)
            seq++
        }
        return out
    }

    fun credit(m: ByteArray): Pair<Int, Int>? = if (m.size == 4 && m[0] == ch('F')) m.u16(1) to m.u8(3) else null
}

/** Voice typing and recordings from any watch app: `~1` dictate, `~3` record, `~a seq block`, `~0` end, `~2` cancel. */
object VoiceProto {
    const val rate = 8000.0
    const val textMax = 120

    sealed interface Ask {
        data class Start(val record: Boolean) : Ask
        data class Audio(val seq: Int, val block: ByteArray) : Ask
        data object End : Ask
        data object Cancel : Ask
    }

    fun parse(m: ByteArray): Ask? {
        if (m.size < 2 || m[0] != ch('~')) return null
        return when {
            m[1] == ch('1') && m.size == 2 -> Ask.Start(false)
            m[1] == ch('3') && m.size == 2 -> Ask.Start(true)
            m[1] == ch('0') && m.size == 2 -> Ask.End
            m[1] == ch('2') && m.size == 2 -> Ask.Cancel
            m[1] == ch('a') && m.size >= 7 -> Ask.Audio(m.u16(2), m.copyOfRange(4, m.size))
            else -> null
        }
    }

    const val PARTIAL = 0; const val FINAL = 1; const val PROBLEM = 2

    fun text(kind: Int, s: String): ByteArray {
        val full = Emoji.watch(s).toByteArray()
        var start = maxOf(0, full.size - textMax)
        while (start < full.size && (full[start].toInt() and 0xC0) == 0x80) start++
        return bytes('~'.code, kind) + full.copyOfRange(start, full.size)
    }

    /** The blocks in order by their seq: a block again (or late) is left out, and a gap (blocks the watch dropped or
     *  that never came) is filled with the last block fading, so what follows keeps its time (stitched straight on,
     *  a recording stutters). */
    class Order {
        private var next: Int? = null
        private var last = ShortArray(0)

        /** The samples to add for block [seq], gap first; none for one seen already. */
        fun take(seq: Int, pcm: ShortArray): ShortArray {
            val out = ArrayList<Short>()
            next?.let { n ->
                val d = ((seq - n) and 0xFFFF).toShort().toInt()
                if (d < 0) return ShortArray(0)
                // (past ~1 s a new start, not a gap)
                if (d <= 32) {
                    var g = 1.0
                    repeat(d) { g *= 0.5; for (v in last) out += (v * g).toInt().toShort() }
                }
            }
            next = (seq + 1) and 0xFFFF
            last = pcm
            return if (out.isEmpty()) pcm else out.toShortArray() + pcm
        }
    }

    fun decode(block: ByteArray): ShortArray {
        if (block.size < 3 || block.u8(2) > 88) return ShortArray(0)
        var p = block.u16(0).toShort().toInt(); var i = block.u8(2)
        val out = ShortArray((block.size - 3) * 2)
        var o = 0
        for (k in 3 until block.size) {
            val b = block.u8(k)
            for (code in intArrayOf(b and 0xF, b shr 4)) {
                val s = AdpcmEncoder.step(p, i, code)
                p = AdpcmEncoder.pOf(s); i = AdpcmEncoder.iOf(s)
                out[o++] = p.toShort()
            }
        }
        return out
    }
}
