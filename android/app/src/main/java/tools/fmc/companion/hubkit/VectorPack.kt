package tools.fmc.companion.hubkit

import java.io.ByteArrayOutputStream
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot

/** Swift's `.rounded()`: half away from zero. */
fun rnd(x: Double): Long = if (x < 0) -Math.round(-x) else Math.round(x)

/** CMFX iOS HubKit VectorPack.swift: Offline Maps' cells (cmf-watch-sdk sdk/examples/maps/src/pack.rs). */
object VectorPack {
    data class Level(val side: Int, val z: Int, val minK: Int, val x0: Int, val n: Int, val maxRoad: Int, val pois: Int, val tol: Double)

    const val maxRadiusKm = 28.0
    const val maxDetailKm = 8.0

    fun levels(radiusKm: Double, detailKm: Double): List<Level> {
        val r = minOf(radiusKm, maxRadiusKm) * 1000
        val d = minOf(detailKm, maxDetailKm, radiusKm) * 1000
        fun grid(side: Int, reach: Double): Pair<Int, Int> { val k = maxOf(1, ceil(reach / side).toInt()); return -k * side to 2 * k }
        data class S(val side: Int, val z: Int, val minK: Int, val reach: Double, val maxRoad: Int, val pois: Int, val tol: Double)
        return listOf(
            S(8000, 11, 0, r, AtlasScene.secondary, 0, 10.0),
            S(3000, 12, 24, minOf(r, 10_000.0), AtlasScene.tertiary, 0, 4.0),
            S(1500, 14, 60, d, AtlasScene.waterway, 48, 1.0),
        ).map { s -> val (x0, n) = grid(s.side, s.reach); Level(s.side, s.z, s.minK, x0, n, s.maxRoad, s.pois, s.tol) }
    }

    fun cellCount(levels: List<Level>) = levels.sumOf { it.n * it.n }

    fun index(levels: List<Level>, lat: Double, lon: Double): ByteArray {
        val m = Msg().add("WMV1".toByteArray()).le32(rnd(lat * 1e7).toInt()).le32(rnd(lon * 1e7).toInt())
            .le32(rnd(cos(lat * PI / 180) * 111_320_000).toInt()).u8(levels.size)
        for (l in levels) m.le16(l.side).le16(l.x0).le16(l.x0).u8(l.n).u8(l.n).u8(l.minK)
        return m.done()
    }

    fun cellName(level: Int, col: Int, row: Int) = "v${level}_${col}_$row"

    fun square(l: Level, col: Int, row: Int): Pair<Pt, Pt> {
        val x = (l.x0 + col * l.side).toDouble(); val y = (l.x0 + row * l.side).toDouble(); val s = l.side.toDouble()
        return Pt(x, y) to Pt(x + s, y + s)
    }

    fun tiles(l: Level, col: Int, row: Int, o: Pt): List<Pair<Int, Int>> {
        val (lo, hi) = square(l, col, row)
        return AtlasScene.tiles(Pt((lo.first + hi.first) / 2, (lo.second + hi.second) / 2), l.side / 2.0 + 30, o, l.z)
    }

    const val cellMax = 16 * 1024 - 64

    fun cell(tiles: List<AtlasScene.TileFeatures>, l: Level, col: Int, row: Int, o: Pt): ByteArray {
        val items = cellItems(tiles, l, col, row, o)
        var pois = l.pois; var tol = l.tol; var maxRoad = l.maxRoad
        var data = ByteArray(0)
        repeat(8) {
            var n = 0
            val keep = items.filter { it ->
                when {
                    it.kind == AtlasScene.Kind.LINE || it.kind == AtlasScene.Kind.CARRIER -> it.cls <= maxRoad
                    it.kind == AtlasScene.Kind.LABEL && (it.cls == AtlasScene.poi || it.cls >= AtlasScene.food) -> { n++; n <= pois }
                    else -> true
                }
            }
            data = AtlasScene.build(keep, tol = tol).first
            if (data.size <= cellMax) return data
            if (pois > 0) pois /= 2 else if (tol < l.tol * 4) tol *= 1.6 else maxRoad = maxOf(maxRoad - 1, AtlasScene.motorway)
        }
        return if (data.size <= cellMax) data else ByteArray(0)
    }

    fun cellItems(tiles: List<AtlasScene.TileFeatures>, l: Level, col: Int, row: Int, o: Pt): List<AtlasScene.Item> {
        val (lo, hi) = square(l, col, row)
        val c = Pt((lo.first + hi.first) / 2, (lo.second + hi.second) / 2)
        val out = mutableListOf<AtlasScene.Item>()
        var pois = 0
        val minArea = l.tol * l.tol * 64
        for (it in AtlasScene.items(tiles, o, c, l.side.toDouble(), l.z)) {
            when (it.kind) {
                AtlasScene.Kind.AREA -> {
                    val x0 = it.pts.minOf { p -> p.first }; val x1 = it.pts.maxOf { p -> p.first }
                    val y0 = it.pts.minOf { p -> p.second }; val y1 = it.pts.maxOf { p -> p.second }
                    if ((x1 - x0) * (y1 - y0) < minArea) continue
                    val ring = clipRing(it.pts, lo, hi)
                    if (ring.size >= 3) out += AtlasScene.Item(AtlasScene.Kind.AREA, it.cls, ring)
                }
                AtlasScene.Kind.LINE, AtlasScene.Kind.CARRIER -> {
                    if (it.cls > l.maxRoad) continue
                    for (piece in clipLine(it.pts, lo, hi)) if (piece.size >= 2) out += AtlasScene.Item(it.kind, it.cls, piece, it.name)
                }
                AtlasScene.Kind.LABEL -> {
                    val p = it.pts[0]
                    if (!(lo.first <= p.first && p.first < hi.first && lo.second <= p.second && p.second < hi.second)) continue
                    if (it.cls == AtlasScene.poi || it.cls >= AtlasScene.food) { if (pois >= l.pois) continue; pois++ }
                    out += it
                }
            }
        }
        return out
    }

    data class Named(val kind: Int, val x: Int, val y: Int, val name: String)
    const val street = 20
    const val namesMax = 3000

    fun names(tiles: List<AtlasScene.TileFeatures>, l: Level, col: Int, row: Int, o: Pt): List<Named> {
        val out = mutableListOf<Named>(); val streets = HashSet<String>()
        for (it in cellItems(tiles, l, col, row, o)) {
            if (it.name.isEmpty()) continue
            when (it.kind) {
                AtlasScene.Kind.LABEL -> { val p = it.pts[0]; out += Named(it.cls, rnd(p.first).toInt(), rnd(p.second).toInt(), it.name) }
                AtlasScene.Kind.LINE, AtlasScene.Kind.CARRIER -> {
                    if (it.cls > AtlasScene.path || it.name in streets) continue
                    val p = it.pts.drop(it.pts.size / 2).firstOrNull() ?: continue
                    streets += it.name
                    out += Named(street, rnd(p.first).toInt(), rnd(p.second).toInt(), it.name)
                }
                else -> {}
            }
        }
        return out
    }

    fun namesFile(all: List<Named>): ByteArray {
        fun rank(k: Int) = if (k == 0) 0 else if (k == 2) 2 else if (k == street) 3 else 1
        val kept = HashMap<String, MutableList<Named>>(); val order = mutableListOf<Named>()
        for (n in all.sortedBy { rank(it.kind) }) {
            val key = n.name.lowercase()
            val list = kept.getOrPut(key) { mutableListOf() }
            if (list.any { hypot((it.x - n.x).toDouble(), (it.y - n.y).toDouble()) < 300 }) continue
            list += n; order += n
            if (order.size >= namesMax) break
        }
        val d = Msg().add("WMN1".toByteArray())
        for (n in order) {
            val t = AtlasScene.text(n.name, 40)
            d.u8(n.kind.coerceIn(0, 255)).le16(AtlasScene.i16(n.x.toDouble())).le16(AtlasScene.i16(n.y.toDouble())).u8(t.size).add(t)
        }
        return d.done()
    }

    fun clipLine(pts: List<Pt>, lo: Pt, hi: Pt): List<List<Pt>> {
        val out = mutableListOf<List<Pt>>(); var cur = mutableListOf<Pt>()
        for (i in 1 until maxOf(pts.size, 1)) {
            val a = pts[i - 1]; val b = pts[i]
            val dx = b.first - a.first; val dy = b.second - a.second
            var t0 = 0.0; var t1 = 1.0; var hit = true
            for ((p, q) in listOf(-dx to a.first - lo.first, dx to hi.first - a.first, -dy to a.second - lo.second, dy to hi.second - a.second)) {
                if (p == 0.0) { if (q < 0) { hit = false; break } }
                else {
                    val r = q / p
                    if (p < 0) t0 = maxOf(t0, r) else t1 = minOf(t1, r)
                    if (t0 > t1) { hit = false; break }
                }
            }
            if (!hit) { if (cur.isNotEmpty()) { out += cur; cur = mutableListOf() }; continue }
            val s = Pt(a.first + dx * t0, a.second + dy * t0); val e = Pt(a.first + dx * t1, a.second + dy * t1)
            if (cur.isEmpty() || t0 > 0) { if (cur.isNotEmpty()) out += cur; cur = mutableListOf(s) }
            cur += e
            if (t1 < 1) { out += cur; cur = mutableListOf() }
        }
        if (cur.isNotEmpty()) out += cur
        return out.filter { it.size >= 2 }
    }

    fun clipRing(ring: List<Pt>, lo: Pt, hi: Pt): List<Pt> {
        var pts = ring
        val edges: List<Pair<(Pt) -> Boolean, (Pt, Pt) -> Pt>> = listOf(
            Pair({ p: Pt -> p.first >= lo.first }, { a: Pt, b: Pt -> Pt(lo.first, a.second + (b.second - a.second) * (lo.first - a.first) / (b.first - a.first)) }),
            Pair({ p: Pt -> p.first <= hi.first }, { a: Pt, b: Pt -> Pt(hi.first, a.second + (b.second - a.second) * (hi.first - a.first) / (b.first - a.first)) }),
            Pair({ p: Pt -> p.second >= lo.second }, { a: Pt, b: Pt -> Pt(a.first + (b.first - a.first) * (lo.second - a.second) / (b.second - a.second), lo.second) }),
            Pair({ p: Pt -> p.second <= hi.second }, { a: Pt, b: Pt -> Pt(a.first + (b.first - a.first) * (hi.second - a.second) / (b.second - a.second), hi.second) }),
        )
        for ((inside, cut) in edges) {
            if (pts.isEmpty()) break
            val next = mutableListOf<Pt>()
            for (i in pts.indices) {
                val a = pts[(i + pts.size - 1) % pts.size]; val b = pts[i]
                val ia = inside(a); val ib = inside(b)
                when {
                    ia && ib -> next += b
                    ia && !ib -> next += cut(a, b)
                    !ia && ib -> { next += cut(a, b); next += b }
                }
            }
            pts = next
        }
        return pts
    }

    // ---- routes for the watch

    data class RouteAsk(val mode: Int, val origin: Pt, val from: Pt?, val to: Pt) { val walk get() = mode == 2 }

    fun parseAsk(m: ByteArray): RouteAsk? {
        if (m.size != 18 || m[0] != ch('D')) return null
        fun i32(i: Int) = m.u8(i) or (m.u8(i + 1) shl 8) or (m.u8(i + 2) shl 16) or (m.u8(i + 3) shl 24)
        fun i16(i: Int) = m.u16(i).toShort().toInt()
        val fx = i16(10); val fy = i16(12)
        return RouteAsk(minOf(m.u8(1), 2), Pt(i32(2) / 1e7, i32(6) / 1e7),
            if (fx == Short.MIN_VALUE.toInt()) null else Pt(fx.toDouble(), fy.toDouble()), Pt(i16(14).toDouble(), i16(16).toDouble()))
    }

    const val routeMax = 1500
    private const val perMessage = 30

    private fun u32(v: Double) = maxOf(0.0, v).toLong().toInt()

    fun route(pts: List<Pt>, metres: Double, secs: Double): List<ByteArray> {
        var tol = 2.0; var p = AtlasScene.simplify(pts, tol)
        while (p.size > routeMax) { tol *= 1.5; p = AtlasScene.simplify(pts, tol) }
        val out = mutableListOf(Msg('G').le16(p.size).le32(u32(metres)).le32(u32(secs)).done())
        for ((k, i) in (p.indices step perMessage).withIndex()) {
            val d = Msg('g').u8(k)
            for (q in p.subList(i, minOf(i + perMessage, p.size))) d.le16(AtlasScene.i16(q.first)).le16(AtlasScene.i16(q.second))
            out += d.done()
        }
        return out
    }

    fun routeFailed(why: String) = byteArrayOf(ch('E')) + AtlasScene.text(why, 40)

    fun ways(mode: Int, r: List<Pair<Double, Double>>): List<ByteArray> =
        listOf(bytes('O'.code, mode, r.size)) + r.mapIndexed { k, (secs, metres) -> Msg('o').u8(mode).u8(k).le32(u32(secs)).le32(u32(metres)).done() }

    data class Turn(val kind: Int, val dir: Int, val at: Pt, val street: String)
    const val turnsMax = 64

    fun turns(t0: List<Turn>): List<ByteArray> {
        val t = t0.take(turnsMax)
        return listOf(bytes('S'.code, t.size)) + t.mapIndexed { k, s ->
            Msg('s').u8(k).u8(s.kind).u8(s.dir).le16(AtlasScene.i16(s.at.first)).le16(AtlasScene.i16(s.at.second)).add(AtlasScene.text(s.street, 32)).done()
        }
    }

    private val dirs = mapOf("straight" to 0, "slight left" to 1, "left" to 2, "sharp left" to 3, "slight right" to 4, "right" to 5, "sharp right" to 6, "uturn" to 7)

    fun osrmTurn(type: String, modifier: String?): Pair<Int, Int>? {
        val d = dirs[modifier ?: "straight"] ?: 0
        return when (type) {
            "depart" -> null
            "arrive" -> 2 to 0
            "roundabout", "rotary", "roundabout turn", "exit roundabout", "exit rotary" -> 1 to d
            "fork", "on ramp", "off ramp", "merge" -> 4 to d
            "continue" -> 3 to 0
            "new name" -> if (d == 0) 3 to 0 else 0 to d
            else -> 0 to d
        }
    }

    fun progressMessage(done: Int, total: Int) = Msg('P').le16(minOf(done, 65535)).le16(minOf(total, 65535)).done()

    @Suppress("unused") private fun unused() = ByteArrayOutputStream()
}
