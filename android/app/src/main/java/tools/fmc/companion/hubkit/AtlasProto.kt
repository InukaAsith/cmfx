package tools.fmc.companion.hubkit

import kotlin.math.abs
import kotlin.math.ceil

/** CMFX iOS HubKit Atlas.swift: the watch's Maps app (cmf-watch-sdk sdk/examples/atlas/src/proto.rs). */
object AtlasProto {
    val hello = byteArrayOf(ch('A'))
    val navigating = byteArrayOf(ch('N'))
    const val chunk = 124
    const val picked = 8

    fun error(t: String) = byteArrayOf(ch('E')) + utf8(t, 59)

    data class Row(val name: String, val sub: String, val dist: Int, val at: Pt)

    private fun u32(v: Long) = v.coerceIn(0, 0xFFFFFFFFL).toInt()

    fun results(rows0: List<Row>, near: Int = 0): List<ByteArray> {
        val rows = rows0.take(8)
        val head = if (near > 0) bytes('L'.code, rows.size, minOf(near, rows.size)) else bytes('L'.code, rows.size)
        return listOf(head) + rows.mapIndexed { i, r -> row(i, r) }
    }

    fun row(i: Int, r: Row): ByteArray {
        val m = Msg('l').u8(i).le32(u32(maxOf(r.dist, 0).toLong()))
        if (r.at.first.isNaN()) m.le16(-32768).le16(-32768) else m.le16(AtlasScene.i16(r.at.first)).le16(AtlasScene.i16(r.at.second))
        val name = utf8(r.name, 44)
        val head = m.done()
        return head + name + byteArrayOf(0) + utf8(r.sub, MSG_MAX - head.size - name.size - 1)
    }

    fun info(idx: Int, lines: List<String>): List<ByteArray> = lines.take(4).mapIndexedNotNull { k, t ->
        if (t.isEmpty()) null else bytes('i'.code, idx, k) + utf8(t, MSG_MAX - 3)
    }

    fun about(idx: Int, text: String): List<ByteArray> {
        val pieces = mutableListOf(StringBuilder())
        var total = 0
        var i = 0
        while (i < text.length) {
            val cp = text.codePointAt(i); val s = String(Character.toChars(cp)); i += s.length
            val n = s.toByteArray().size
            if (total + n > 480) break
            if (pieces.last().toString().toByteArray().size + n > MSG_MAX - 3) pieces += StringBuilder()
            pieces.last().append(s); total += n
        }
        return pieces.mapIndexedNotNull { k, p -> if (p.isEmpty()) null else bytes('i'.code, idx, 4 + k) + p.toString().toByteArray() }
    }

    fun altLines(lines: List<List<Pt>>): List<ByteArray> {
        val far = lines.flatten().maxOfOrNull { maxOf(abs(it.first), abs(it.second)) } ?: 0.0
        val unit = maxOf(1, ceil(far / 32000).toInt())
        val out = mutableListOf<ByteArray>()
        for ((k, line) in lines.take(3).withIndex()) {
            val pts = if (line.size <= 60) line else (0 until 60).map { line[rnd(it.toDouble() * (line.size - 1) / 59).toInt()] }
            for ((part, start) in (pts.indices step 30).withIndex()) {
                val m = Msg('w').u8(k).u8(part).le16(unit)
                for (p in pts.subList(start, minOf(start + 30, pts.size))) m.le16(AtlasScene.i16(p.first / unit)).le16(AtlasScene.i16(p.second / unit))
                out += m.done()
            }
        }
        return out
    }

    data class Alt(val secs: Double, val metres: Double, val arrive: Pair<Int, Int>, val via: String)

    fun alternatives(alts0: List<Alt>): List<ByteArray> {
        val alts = alts0.take(3)
        return listOf(bytes('O'.code, alts.size)) + alts.mapIndexed { k, a ->
            Msg('o').u8(k).le32(u32(rnd(a.secs))).le32(u32(rnd(a.metres))).u8(a.arrive.first).u8(a.arrive.second).done() + utf8(a.via, 40)
        }
    }

    data class Way(val secs: Double, val metres: Double, val arrive: Pair<Int, Int>)

    fun way(mode: Int, r: Way?): ByteArray = Msg('u').u8(mode).u8(if (r == null) 0 else 1)
        .le32(u32(rnd(r?.secs ?: 0.0))).le32(u32(rnd(r?.metres ?: 0.0))).u8(r?.arrive?.first ?: 0).u8(r?.arrive?.second ?: 0).done()

    data class Step(val at: Double, val kind: Int, val dir: Int, val name: String)

    fun route(mode: Int, secs: Double, metres: Double, arrive: Pair<Int, Int>, steps0: List<Step>): List<ByteArray> {
        val steps = steps0.take(48)
        val t = Msg('T').u8(mode).le32(u32(rnd(secs))).le32(u32(rnd(metres))).u8(steps.size).u8(arrive.first).u8(arrive.second).done()
        return listOf(t) + steps.mapIndexed { k, s ->
            val m = Msg('t').u8(k).u8(s.kind).u8(s.dir).le32(u32(rnd(maxOf(s.at, 0.0)))).done()
            m + utf8(s.name, MSG_MAX - m.size)
        }
    }

    fun scene(id: Int, data: ByteArray, me: Pt, centre: Pt, r: Double): List<ByteArray> {
        val m = Msg('S').u8(id).le16(minOf(data.size, 0xFFFF))
        for (v in listOf(me.first, me.second, centre.first, centre.second)) m.le16(AtlasScene.i16(v))
        m.le16(rnd(r).coerceIn(0, 0xFFFF).toInt())
        return listOf(m.done()) + chunks(id, data)
    }

    fun chunks(id: Int, data: ByteArray): List<ByteArray> {
        val out = mutableListOf<ByteArray>()
        var seq = 0; var i = 0
        while (i < data.size) {
            val j = minOf(i + chunk, data.size)
            out += Msg('d').u8(id).le16(seq).done() + data.copyOfRange(i, j)
            seq++; i = j
        }
        return out
    }

    sealed interface Ask {
        data object Ready : Ask
        data class Home(val id: Int, val round: Pair<Int, Int>?, val wide: Boolean = false, val far: Boolean = false) : Ask
        data class Ways(val idx: Int) : Ask
        data object Resync : Ask
        data class Fetch(val id: Int, val x: Int, val y: Int) : Ask
        data class WatchFix(val lat: Double, val lon: Double, val alt: Double, val sats: Int) : Ask
        data object WatchLooking : Ask
        data object WatchGPSOff : Ask
        data class Search(val id: Int, val q: String) : Ask
        data class Category(val id: Int, val k: Int) : Ask
        data class Area(val id: Int, val q: String) : Ask
        data class Pick(val x: Int, val y: Int, val name: String) : Ask
        data class Info(val idx: Int) : Ask
        data object Clear : Ask
        data class FocusRow(val id: Int, val idx: Int) : Ask
        data class AddStop(val id: Int, val idx: Int?) : Ask
        data class Directions(val mode: Int, val idx: Int, val id: Int, val alt: Int?) : Ask
        data object Start : Ask
        data object Stop : Ask
        data class Again(val id: Int) : Ask
    }

    fun usingWatchGPS(phone: Boolean) = bytes('y'.code, if (phone) 1 else 0)

    fun parse(m: ByteArray): Ask? {
        if (m.isEmpty()) return null
        val n = m.size
        fun s16(i: Int) = m.u16(i).toShort().toInt()
        fun i32(i: Int) = m.u8(i) or (m.u8(i + 1) shl 8) or (m.u8(i + 2) shl 16) or (m.u8(i + 3) shl 24)
        return when (m[0].toInt().toChar()) {
            'R' -> if (n == 1) Ask.Ready else null
            'H' -> when {
                n == 9 && m.u8(8) == 1 -> Ask.Fetch(m.u8(1), s16(3), s16(5))
                n in 7..8 -> Ask.Home(m.u8(1), if (m.u8(2) == 1) null else s16(3) to s16(5), n == 8 && m.u8(7) >= 1, n == 8 && m.u8(7) == 2)
                else -> null
            }
            'Q' -> if (n >= 3) Ask.Search(m.u8(1), m.text(2)) else null
            'Z' -> if (n >= 3) Ask.Area(m.u8(1), m.text(2)) else null
            'C' -> if (n == 3) Ask.Category(m.u8(1), m.u8(2)) else null
            'P' -> if (n >= 5) Ask.Pick(s16(1), s16(3), m.text(5)) else null
            'I' -> if (n == 2) Ask.Info(m.u8(1)) else null
            'K' -> if (n == 1) Ask.Clear else null
            'F' -> if (n == 3) Ask.FocusRow(m.u8(1), m.u8(2)) else null
            'J' -> if (n == 3) Ask.AddStop(m.u8(1), if (m.u8(2) == 255) null else m.u8(2)) else null
            'U' -> if (n == 2) Ask.Ways(m.u8(1)) else null
            'D' -> when (n) { 4 -> Ask.Directions(m.u8(1), m.u8(2), m.u8(3), null); 5 -> Ask.Directions(m.u8(1), m.u8(2), m.u8(3), m.u8(4)); else -> null }
            'S' -> if (n == 1) Ask.Start else null
            'X' -> if (n == 1) Ask.Stop else null
            'N' -> if (n == 1) Ask.Resync else null
            'g' -> if (n == 2) Ask.Again(m.u8(1)) else null
            'Y' -> when (n) { 14 -> Ask.WatchFix(i32(1) / 1e7, i32(5) / 1e7, i32(9) / 10.0, m.u8(13)); 1 -> Ask.WatchLooking; else -> null }
            'y' -> if (n == 1) Ask.WatchGPSOff else null
            else -> null
        }
    }
}
