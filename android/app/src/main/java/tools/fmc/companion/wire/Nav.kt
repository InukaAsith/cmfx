package tools.fmc.companion.wire

import java.io.ByteArrayOutputStream
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.roundToInt

// The watch's Navigation app (cmf-watch-sdk sdk/examples/nav; CMFX iOS HubKit NavProto). Turns, the route's line and
// where we are on it go to the watch; it asks for places, a route, its state again.

object NavWire {
    /** A message's most bytes (HubKit Rle.msgMax). */
    const val MSG_MAX = 128

    /** kind: 0 turn, 1 roundabout, 2 arrive, 3 straight on, 4 fork or ramp. */
    object Kind { const val TURN = 0; const val ROUNDABOUT = 1; const val ARRIVE = 2; const val STRAIGHT = 3; const val RAMP = 4 }

    /** dir: 0 straight, 1 slight left, 2 left, 3 sharp left, 4 slight right, 5 right, 6 sharp right, 7 U-turn. */
    fun step(idx: Int, kind: Int, dir: Int, distM: Int, etaMin: Int, leftM: Int, arriveH: Int, arriveM: Int, street: String): ByteArray {
        val m = ByteArrayOutputStream()
        m.write('V'.code); m.write(idx and 0xFF); m.write(kind); m.write(dir)
        m.le16(distM.coerceIn(0, 0xFFFF)); m.le16(etaMin.coerceIn(0, 0xFFFF)); m.le16((leftM / 10).coerceIn(0, 0xFFFF))
        m.write(arriveH and 0xFF); m.write(arriveM and 0xFF)
        m.write(utf8(street, MSG_MAX - m.size()))
        return m.toByteArray()
    }

    /** `G n`, then `g off points…` (29 a message), metres east/north of the route's origin. */
    fun route(pts: List<Pair<Double, Double>>): List<ByteArray> {
        val out = mutableListOf(ByteArrayOutputStream().apply { write('G'.code); le16(pts.size) }.toByteArray())
        var off = 0
        while (off < pts.size) {
            val m = ByteArrayOutputStream()
            m.write('g'.code); m.le16(off)
            for ((x, y) in pts.subList(off, minOf(off + 29, pts.size))) { m.le16(i16(x)); m.le16(i16(y)) }
            out += m.toByteArray()
            off += 29
        }
        return out
    }

    fun position(x: Double, y: Double, heading: Double): ByteArray = ByteArrayOutputStream().apply {
        write('X'.code); le16(i16(x)); le16(i16(y)); le16(((heading.roundToInt() % 360) + 360) % 360)
    }.toByteArray()

    val arrived = byteArrayOf('W'.code.toByte())
    val rerouting = byteArrayOf('r'.code.toByte())
    /** `Z`: the route stopped: the watch back to its start screen. */
    val ended = byteArrayOf('Z'.code.toByte())

    /** `P n walking`, then `p idx name 0 detail` each (8 at most): places to start a route to. */
    fun places(rows: List<Pair<String, String>>, walking: Boolean): List<ByteArray> {
        val r = rows.take(8)
        return listOf(byteArrayOf('P'.code.toByte(), r.size.toByte(), if (walking) 1 else 0)) + r.mapIndexed { i, (name, detail) ->
            val n = utf8(name, 40)
            byteArrayOf('p'.code.toByte(), i.toByte()) + n + byteArrayOf(0) + utf8(detail, MSG_MAX - 3 - n.size)
        }
    }

    /** `E text`: what the phone is doing, or why it couldn't. */
    fun note(t: String): ByteArray = byteArrayOf('E'.code.toByte()) + utf8(t, 60)

    sealed interface Ask {
        data object Ready : Ask
        data object Resync : Ask
        data object Cancel : Ask
        data class Search(val q: String) : Ask
        data class Start(val idx: Int, val walking: Boolean) : Ask
        data class Map(val id: Int, val x: Int, val y: Int) : Ask
    }

    fun parse(m: ByteArray): Ask? {
        if (m.isEmpty()) return null
        val b = { i: Int -> m[i].toInt() and 0xFF }
        return when {
            m[0] == 'R'.code.toByte() && m.size == 1 -> Ask.Ready
            m[0] == 'N'.code.toByte() && m.size == 1 -> Ask.Resync
            m[0] == 'C'.code.toByte() && m.size == 1 -> Ask.Cancel
            m[0] == 'Q'.code.toByte() && m.size >= 2 -> Ask.Search(String(m, 1, m.size - 1, Charsets.UTF_8))
            m[0] == 'S'.code.toByte() && m.size == 3 -> Ask.Start(b(1), b(2) == 1)
            m[0] == 'M'.code.toByte() && m.size == 6 ->
                Ask.Map(b(1), (b(2) or (b(3) shl 8)).toShort().toInt(), (b(4) or (b(5) shl 8)).toShort().toInt())
            else -> null
        }
    }

    /** Douglas–Peucker to at most [max] points (the watch keeps 400). */
    fun simplify(pts: List<Pair<Double, Double>>, max: Int = 400): List<Pair<Double, Double>> {
        var tol = 1.0
        var out = pts
        while (out.size > max) { out = dp(pts, tol); tol *= 1.6 }
        return out
    }

    private fun dp(p: List<Pair<Double, Double>>, tol: Double): List<Pair<Double, Double>> {
        if (p.size <= 2) return p
        val a = p.first(); val b = p.last()
        val dx = b.first - a.first; val dy = b.second - a.second
        val len = maxOf(hypot(dx, dy), 1e-9)
        var far = 0; var farD = 0.0
        for (i in 1 until p.size - 1) {
            val d = abs((p[i].first - a.first) * dy - (p[i].second - a.second) * dx) / len
            if (d > farD) { far = i; farD = d }
        }
        if (farD <= tol) return listOf(a, b)
        return dp(p.subList(0, far + 1), tol).dropLast(1) + dp(p.subList(far, p.size), tol)
    }

    /** Words of a turn (English) → (kind, dir); straight on when nothing in them says which way. */
    fun maneuver(t: String): Pair<Int, Int>? {
        val s = t.lowercase()
        if ("arrive" in s || "destination" in s || "you have arrived" in s) return Kind.ARRIVE to 0
        if ("roundabout" in s || "rotary" in s || "traffic circle" in s) return Kind.ROUNDABOUT to (if ("left" in s) 2 else 5)
        if ("u-turn" in s || "u turn" in s || "make a u" in s) return Kind.TURN to 7
        val slight = "slight" in s || "bear" in s || "keep" in s
        val sharp = "sharp" in s
        val ramp = "ramp" in s || "exit" in s || "fork" in s
        if ("left" in s) return (if (ramp) Kind.RAMP else Kind.TURN) to (if (sharp) 3 else if (slight) 1 else 2)
        if ("right" in s) return (if (ramp) Kind.RAMP else Kind.TURN) to (if (sharp) 6 else if (slight) 4 else 5)
        if ("straight" in s || "continue" in s || "head " in s || s.startsWith("head")) return Kind.STRAIGHT to 0
        return null
    }

    /** OSRM's maneuver → (kind, dir). */
    fun osrmManeuver(type: String, modifier: String): Pair<Int, Int> {
        val dir = when (modifier) {
            "slight left" -> 1; "left" -> 2; "sharp left" -> 3
            "slight right" -> 4; "right" -> 5; "sharp right" -> 6; "uturn" -> 7
            else -> 0
        }
        return when (type) {
            "arrive" -> Kind.ARRIVE to 0
            "roundabout", "rotary", "roundabout turn", "exit roundabout", "exit rotary" -> Kind.ROUNDABOUT to (if (dir == 0) 5 else if (dir <= 3) 2 else 5)
            "on ramp", "off ramp", "fork" -> Kind.RAMP to dir
            else -> if (dir == 0) Kind.STRAIGHT to 0 else Kind.TURN to dir
        }
    }

    private fun i16(v: Double) = v.roundToInt().coerceIn(-32768, 32767) and 0xFFFF

    private fun ByteArrayOutputStream.le16(v: Int) { write(v and 0xFF); write((v shr 8) and 0xFF) }

    /** At most [n] bytes of [s] as UTF-8, cut between characters. */
    fun utf8(s: String, n: Int): ByteArray {
        val b = s.toByteArray(Charsets.UTF_8)
        if (b.size <= n) return b
        var end = maxOf(n, 0)
        while (end > 0 && (b[end].toInt() and 0xC0) == 0x80) end--
        return b.copyOf(end)
    }
}
