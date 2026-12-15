package tools.fmc.companion.hubkit

import java.io.ByteArrayOutputStream
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asinh
import kotlin.math.atan
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sinh
import kotlin.math.sqrt
import kotlin.math.tan

/** A point: (east, north) metres of a frame origin, or (lat, lon). */
typealias Pt = Pair<Double, Double>

/** CMFX iOS HubKit AtlasScene.swift: the Maps app's scene (cmf-watch-sdk sdk/examples/atlas/src/scene.rs). */
object AtlasScene {
    const val cap = 30 * 1024 - 512
    const val zoom = 14
    private const val maxRing = 512

    const val area = 0x10; const val line = 0x20; const val name = 0x30; const val label = 0x40
    const val water = 0; const val park = 1
    const val motorway = 0; const val primary = 1; const val secondary = 2; const val tertiary = 3; const val minor = 4
    const val path = 5; const val rail = 6; const val waterway = 7
    const val carrier = 8
    const val place = 0; const val poi = 1; const val waterName = 2
    const val food = 3; const val shop = 4; const val greenPOI = 5; const val transit = 6; const val health = 7; const val learn = 8
    const val stay = 9; const val culture = 10; const val money = 11; const val car = 12; const val searched = 13

    val road = mapOf(
        "motorway" to motorway, "trunk" to motorway, "primary" to primary, "secondary" to secondary, "tertiary" to tertiary,
        "minor" to minor, "service" to minor, "residential" to minor, "unclassified" to minor, "living_street" to minor,
        "raceway" to minor, "busway" to minor, "path" to path, "track" to path, "pedestrian" to path, "footway" to path,
        "cycleway" to path, "steps" to path, "bridleway" to path, "rail" to rail, "transit" to rail,
    )
    val green = setOf("grass", "wood", "park", "garden", "forest", "meadow", "recreation_ground", "cemetery", "golf_course")
    val places = setOf("suburb", "neighbourhood", "quarter", "village", "town", "hamlet", "city")
    val poiKind: Map<String, Int> = buildMap {
        for ((kind, names) in listOf(
            food to listOf("restaurant", "cafe", "fast_food", "bar", "beer", "ice_cream", "bakery", "food_court", "pub"),
            shop to listOf("shop", "grocery", "clothing_store", "supermarket", "jewelry", "mobile_phone", "books", "hardware",
                "furniture", "electronics", "alcohol_shop", "convenience", "department_store", "gift", "shoes",
                "marketplace", "florist", "laundry", "hairdresser"),
            greenPOI to listOf("park", "garden", "playground", "pitch", "sports", "stadium", "swimming", "golf", "zoo", "dog_park", "campsite"),
            transit to listOf("bus", "railway", "ferry_terminal", "airport", "aerialway", "harbor", "bicycle_rental", "taxi"),
            health to listOf("hospital", "doctors", "pharmacy", "dentist", "veterinary", "clinic"),
            learn to listOf("school", "college", "university", "library", "kindergarten", "place_of_worship", "town_hall",
                "police", "fire_station", "post", "embassy", "townhall"),
            stay to listOf("lodging", "hotel", "hostel", "motel", "guest_house"),
            culture to listOf("museum", "attraction", "art_gallery", "theatre", "cinema", "monument", "castle", "music", "entertainment"),
            money to listOf("bank", "atm", "money"),
            car to listOf("fuel", "parking", "car", "car_repair", "charging_station"),
        )) for (n in names) put(n, kind)
    }

    // ---- the frame

    fun xy(p: Pt, o: Pt): Pt = Pt((p.second - o.second) * cos(o.first * PI / 180) * 111_320, (p.first - o.first) * 110_540)
    fun latLon(x: Double, y: Double, o: Pt): Pt = Pt(o.first + y / 110_540, o.second + x / (cos(o.first * PI / 180) * 111_320))

    fun tile(p: Pt, z: Int = zoom): Pair<Int, Int> {
        val n = (1 shl z).toDouble()
        return ((p.second + 180) / 360 * n).toInt() to ((1 - asinh(tan(p.first * PI / 180)) / PI) / 2 * n).toInt()
    }

    fun tiles(centre: Pt, r: Double, o: Pt, z: Int = zoom): List<Pair<Int, Int>> {
        val a = tile(latLon(centre.first - r, centre.second - r, o), z); val b = tile(latLon(centre.first + r, centre.second + r, o), z)
        val out = mutableListOf<Pair<Int, Int>>()
        for (x in a.first..maxOf(a.first, b.first)) for (y in minOf(a.second, b.second)..maxOf(a.second, b.second)) out += x to y
        return out
    }

    // ---- vector tiles (MVT 2: protobuf)

    class Feature(val layer: String, val props: Map<String, String>, val type: Int, val parts: List<List<IntArray>>, val extent: Int)

    private class PB(val b: ByteArray, var i: Int = 0, val end: Int = b.size) {
        val more get() = i < end
        fun varint(): Long {
            var v = 0L; var s = 0
            while (i < end) {
                val c = b[i++].toInt() and 0xFF
                v = v or ((c and 0x7F).toLong() shl s)
                if (c and 0x80 == 0) break
                s += 7
                if (s > 63) break
            }
            return v
        }
        fun key(): Pair<Int, Int> { val k = varint(); return (k ushr 3).toInt() to (k and 7).toInt() }
        fun bytes(): IntRange { val n = varint().toInt(); val r = i until minOf(i + n, end); i = r.last + 1; return r }
        fun skip(w: Int) { when (w) { 0 -> varint(); 1 -> i += 8; 2 -> bytes(); 5 -> i += 4; else -> i = end } }
    }

    private fun str(b: ByteArray, r: IntRange) = String(b, r.first, r.last - r.first + 1, Charsets.UTF_8)

    fun decode(b: ByteArray): List<Feature> {
        val p = PB(b)
        val out = mutableListOf<Feature>()
        while (p.more) { val (f, w) = p.key(); if (f == 3 && w == 2) out += layer(b, p.bytes()) else p.skip(w) }
        return out
    }

    private val layers = setOf("transportation", "transportation_name", "water", "landcover", "park", "waterway", "poi", "place", "water_name")

    private fun layer(b: ByteArray, r: IntRange): List<Feature> {
        val p = PB(b, r.first, r.last + 1)
        var name = ""; val keys = mutableListOf<String>(); val values = mutableListOf<String>(); val feats = mutableListOf<IntRange>(); var extent = 4096
        while (p.more) {
            val (f, w) = p.key()
            when {
                f == 1 && w == 2 -> name = str(b, p.bytes())
                f == 2 && w == 2 -> feats += p.bytes()
                f == 3 && w == 2 -> keys += str(b, p.bytes())
                f == 4 && w == 2 -> values += value(b, p.bytes())
                f == 5 && w == 0 -> extent = p.varint().toInt()
                else -> p.skip(w)
            }
        }
        if (name !in layers) return emptyList()
        return feats.map { feature(b, it, name, keys, values, extent) }
    }

    private fun value(b: ByteArray, r: IntRange): String {
        val p = PB(b, r.first, r.last + 1)
        var v = ""
        while (p.more) {
            val (f, w) = p.key()
            when {
                f == 1 && w == 2 -> v = str(b, p.bytes())
                (f == 4 || f == 5) && w == 0 -> v = java.lang.Long.toUnsignedString(p.varint())
                f == 6 && w == 0 -> { val u = p.varint(); v = ((u ushr 1) xor -(u and 1)).toString() }
                f == 7 && w == 0 -> v = if (p.varint() != 0L) "true" else "false"
                else -> p.skip(w)
            }
        }
        return v
    }

    private fun feature(b: ByteArray, r: IntRange, layer: String, keys: List<String>, values: List<String>, extent: Int): Feature {
        val p = PB(b, r.first, r.last + 1)
        val tags = mutableListOf<Long>(); var type = 0; val geom = mutableListOf<Long>()
        while (p.more) {
            val (f, w) = p.key()
            when {
                f == 2 && w == 2 -> { val rr = p.bytes(); val q = PB(b, rr.first, rr.last + 1); while (q.more) tags += q.varint() }
                f == 3 && w == 0 -> type = p.varint().toInt()
                f == 4 && w == 2 -> { val rr = p.bytes(); val q = PB(b, rr.first, rr.last + 1); while (q.more) geom += q.varint() and 0xFFFFFFFFL }
                else -> p.skip(w)
            }
        }
        val props = HashMap<String, String>()
        var k = 0
        while (k + 1 < tags.size) {
            val ki = tags[k].toInt(); val vi = tags[k + 1].toInt()
            if (ki in keys.indices && vi in values.indices) props[keys[ki]] = values[vi]
            k += 2
        }
        val parts = mutableListOf<List<IntArray>>(); var cur = mutableListOf<IntArray>()
        var x = 0; var y = 0; var i = 0
        fun zz(v: Long): Int { val u = v.toInt(); return (u ushr 1) xor -(u and 1) }
        while (i < geom.size) {
            val cmd = (geom[i] and 7).toInt(); val n = (geom[i] ushr 3).toInt()
            i++
            if (cmd == 7) { if (cur.isNotEmpty()) { parts += cur; cur = mutableListOf() }; continue }
            repeat(n) {
                if (i + 1 < geom.size) {
                    x += zz(geom[i]); y += zz(geom[i + 1]); i += 2
                    if (cmd == 1 && cur.isNotEmpty() && type != 1) { parts += cur; cur = mutableListOf() }
                    cur += intArrayOf(x, y)
                }
            }
        }
        if (cur.isNotEmpty()) parts += cur
        val out = if (type == 1) parts.flatMap { pp -> pp.map { listOf(it) } } else parts
        return Feature(layer, props, type, out, extent)
    }

    // ---- shapes

    fun simplify(pts: List<Pt>, tol: Double): List<Pt> {
        if (pts.size <= 2) return pts
        val keep = BooleanArray(pts.size); keep[0] = true; keep[pts.size - 1] = true
        val stack = ArrayDeque<Pair<Int, Int>>(); stack.addLast(0 to pts.size - 1)
        while (stack.isNotEmpty()) {
            val (a, b) = stack.removeLast()
            val (ax, ay) = pts[a]; val (bx, by) = pts[b]
            val dx = bx - ax; val dy = by - ay; val l = sqrt(dx * dx + dy * dy)
            var best = -1.0; var at = -1
            for (i in a + 1 until b) {
                val (px, py) = pts[i]
                val d = if (l == 0.0) hypot(px - ax, py - ay) else abs(dy * (px - ax) - dx * (py - ay)) / l
                if (d > best) { best = d; at = i }
            }
            if (at > 0 && best > tol) { keep[at] = true; stack.addLast(a to at); stack.addLast(at to b) }
        }
        return pts.filterIndexed { i, _ -> keep[i] }
    }

    fun clip(pts: List<Pt>, lo: Pt, hi: Pt): List<List<Pt>> {
        fun inside(p: Pt) = lo.first <= p.first && p.first <= hi.first && lo.second <= p.second && p.second <= hi.second
        val out = mutableListOf<List<Pt>>(); var cur = mutableListOf<Pt>()
        for (i in 1 until maxOf(pts.size, 1)) {
            val a = pts[i - 1]; val b = pts[i]
            if (inside(a) || inside(b)) { if (cur.isEmpty()) cur += a; cur += b }
            else if (cur.isNotEmpty()) { out += cur; cur = mutableListOf() }
        }
        if (cur.isNotEmpty()) out += cur
        return out
    }

    /** Swift's rounding (half away from zero), clamped to ±32000. */
    fun i16(v: Double): Int { val c = v.coerceIn(-32000.0, 32000.0); return (if (c < 0) -Math.round(-c) else Math.round(c)).toInt() }

    fun encode(pts: List<Pt>): ByteArray {
        val q = pts.map { i16(it.first) to i16(it.second) }
        val out = Msg().le16(q[0].first).le16(q[0].second)
        for (k in 1 until q.size) {
            val dx = q[k].first - q[k - 1].first; val dy = q[k].second - q[k - 1].second
            if (dx in -127..127 && dy in -127..127) out.u8(dx).u8(dy) else out.u8(0x80).le16(dx).le16(dy)
        }
        return out.done()
    }

    private val short = mapOf(
        "Mawatha" to "Mw", "Mawatta" to "Mw", "Road" to "Rd", "Street" to "St", "Avenue" to "Ave", "Place" to "Pl", "Lane" to "Ln",
        "Drive" to "Dr", "Terrace" to "Terr", "Gardens" to "Gdns", "Boulevard" to "Blvd", "Highway" to "Hwy",
        "Junction" to "Jn", "Roundabout" to "Rbt", "Expressway" to "Expy",
    )

    fun street(name: String): String {
        val plain = name.replace(Regex("""\s*\(.*?\)"""), "").trim()
        return plain.split(" ").filter { it.isNotEmpty() }.mapIndexed { i, w -> if (i > 0) short[w] ?: w else w }.joinToString(" ")
    }

    fun text(s: String, n: Int = 60): ByteArray = utf8(s, n)

    // ---- features → records

    enum class Kind { AREA, LINE, CARRIER, LABEL }
    class Item(val kind: Kind, val cls: Int, val pts: List<Pt>, val name: String = "", val rank: Int = 0)

    class TileFeatures(val tile: Pair<Int, Int>, val features: List<Feature>)

    fun items(tiles: List<TileFeatures>, o: Pt, centre: Pt, r: Double, z: Int = zoom): List<Item> {
        val lo = Pt(centre.first - r, centre.second - r); val hi = Pt(centre.first + r, centre.second + r)
        val n = (1 shl z).toDouble()
        val out = mutableListOf<Item>()
        for (t in tiles) for (f in t.features) {
            val ext = f.extent.toDouble()
            fun geo(pts: List<IntArray>): List<Pt> = pts.map { (u, v) ->
                val lon = (t.tile.first + u / ext) / n * 360 - 180
                val lat = atan(sinh(PI * (1 - 2 * (t.tile.second + v / ext) / n))) * 180 / PI
                xy(Pt(lat, lon), o)
            }
            val cls = f.props["class"] ?: ""; val sub = f.props["subclass"] ?: ""
            when (f.layer) {
                "water", "park", "landcover" -> {
                    if (f.type != 3) continue
                    if (f.layer == "water" && cls == "swimming_pool") continue
                    if (f.layer == "landcover" && cls !in green && sub !in green) continue
                    for (ring in f.parts) {
                        if (signedArea(ring) <= 0) continue
                        val g = geo(ring)
                        val x0 = g.minOf { it.first }; val x1 = g.maxOf { it.first }; val y0 = g.minOf { it.second }; val y1 = g.maxOf { it.second }
                        if (x1 < lo.first || x0 > hi.first || y1 < lo.second || y0 > hi.second) continue
                        out += Item(Kind.AREA, if (f.layer == "water") water else park, g)
                    }
                }
                "transportation", "transportation_name", "waterway" -> {
                    if (f.type != 2) continue
                    val c = if (f.layer == "waterway") { if (cls !in listOf("river", "canal", "stream")) continue; waterway }
                        else road[cls] ?: road[sub] ?: continue
                    val nm = if (f.layer == "transportation_name") f.props["name"] ?: "" else ""
                    if (f.layer == "transportation_name" && nm.isEmpty()) continue
                    for (l in f.parts) {
                        if (l.size < 2) continue
                        for (piece in clip(geo(l), lo, hi)) out += Item(if (nm.isEmpty()) Kind.LINE else Kind.CARRIER, c, piece, nm)
                    }
                }
                "poi", "place", "water_name" -> {
                    val nm = f.props["name"]
                    val pt = f.parts.firstOrNull()?.firstOrNull()
                    if (f.type != 1 || nm.isNullOrEmpty() || pt == null) continue
                    val p = geo(listOf(pt))[0]
                    if (!(lo.first <= p.first && p.first <= hi.first && lo.second <= p.second && p.second <= hi.second)) continue
                    val c = when (f.layer) {
                        "poi" -> poiKind[cls] ?: poiKind[sub] ?: poi
                        "place" -> { if (cls !in places) continue; place }
                        else -> waterName
                    }
                    out += Item(Kind.LABEL, c, listOf(p), nm, f.props["rank"]?.toIntOrNull() ?: 50)
                }
            }
        }
        return out
    }

    fun signedArea(r: List<IntArray>): Long {
        var s = 0L
        for (i in r.indices) { val a = r[i]; val b = r[(i + 1) % r.size]; s += a[0].toLong() * b[1] - b[0].toLong() * a[1] }
        return s
    }

    /** The places of interest a scene keeps: the best [perCell] (rank, then name and place) in each [cell] m square of
     *  the frame, the same ones whatever the scene's centre, so scenes round different centres agree where they overlap
     *  (a place seen at a scene's edge is still there when a drag brings the next one); each once (tiles overlap).
     *  Best first: the watch places them in this order. iOS: AtlasScene.pois. */
    fun pois(items: List<Item>, cell: Double = 400.0, perCell: Int = 2): List<Item> {
        val better = compareBy<Item>({ it.rank }, { it.name }, { it.pts[0].first }, { it.pts[0].second })
        val seen = HashSet<String>()
        val cells = LinkedHashMap<Long, MutableList<Item>>()
        for (it in items) {
            val p = it.pts[0]
            if (!seen.add("${it.name}|${Math.round(p.first / 20)}|${Math.round(p.second / 20)}")) continue
            val key = (Math.floor(p.first / cell).toLong() shl 32) or (Math.floor(p.second / cell).toLong() and 0xFFFF_FFFFL)
            cells.getOrPut(key) { mutableListOf() }.add(it)
        }
        return cells.values.flatMap { it.sortedWith(better).take(perCell) }.sortedWith(better)
    }

    fun build(items: List<Item>, extra: List<Item> = emptyList(), cap: Int = AtlasScene.cap, tol: Double = 1.0): Pair<ByteArray, Boolean> {
        fun isPOI(c: Int) = c == poi || c >= food
        val tiers = listOf(
            extra,
            items.filter { it.kind == Kind.LABEL && (it.cls == place || it.cls == waterName) },
            // the places of interest next: a few bytes each, and what a scene cut at its size must never lose (the
            // next scene round a drag would show a place the last one dropped, or drop one it showed)
            pois(items.filter { it.kind == Kind.LABEL && isPOI(it.cls) }),
            items.filter { it.kind == Kind.AREA && it.cls == water },
            items.filter { it.kind == Kind.LINE && it.cls <= tertiary },
            items.filter { it.kind == Kind.AREA && it.cls == park },
            items.filter { it.kind == Kind.LINE && it.cls == minor },
            items.filter { it.kind == Kind.CARRIER && it.cls <= tertiary },
            items.filter { it.kind == Kind.CARRIER && it.cls == minor },
            items.filter { it.kind == Kind.LINE && it.cls == waterway },
            items.filter { it.kind == Kind.LINE && it.cls == path },
            items.filter { it.kind == Kind.LINE && it.cls == rail },
        )
        val out = ByteArrayOutputStream(); val names = HashMap<String, Int>(); var full = false
        for (tier in tiers) for (it in tier) {
            val rec = Msg(); val new = mutableListOf<String>()
            when (it.kind) {
                Kind.AREA -> {
                    var t = 3.0 * tol; var ring = simplify(it.pts, t)
                    while (ring.size > maxRing) { t *= 1.6; ring = simplify(it.pts, t) }
                    if (ring.size < 3) continue
                    rec.u8(area or it.cls).le16(ring.size).add(encode(ring))
                }
                Kind.LINE, Kind.CARRIER -> {
                    val pts = simplify(it.pts, (if (it.kind == Kind.CARRIER) 6.0 else if (it.cls >= minor) 1.5 else 2.5) * tol)
                    var i = 0
                    while (i < pts.size - 1) {
                        val piece = pts.subList(i, minOf(i + 255, pts.size))
                        i += 254
                        if (piece.size < 2) continue
                        var idx = 0xFF
                        if (it.kind == Kind.CARRIER) {
                            val known = names[it.name]; val k = new.indexOf(it.name)
                            if (known != null) idx = known
                            else if (k >= 0) idx = names.size + k
                            else {
                                if (names.size + new.size >= 255) continue
                                val t = text(street(it.name))
                                rec.u8(name).u8(t.size).add(t)
                                new += it.name
                                idx = names.size + new.size - 1
                            }
                        }
                        val c = it.cls + if (it.kind == Kind.CARRIER) carrier else 0
                        rec.u8(line or c).u8(idx).u8(piece.size).add(encode(piece))
                    }
                }
                Kind.LABEL -> {
                    val t = text(it.name)
                    rec.u8(label or it.cls).le16(i16(it.pts[0].first)).le16(i16(it.pts[0].second)).u8(it.rank.coerceIn(0, 255)).u8(t.size).add(t)
                }
            }
            if (out.size() + rec.size > cap) { full = true; continue }
            out.write(rec.done())
            for (n in new) names[n] = names.size
        }
        return out.toByteArray() to full
    }

    val radii = listOf(1500.0, 1250.0, 1000.0, 800.0)

    fun scene(tiles: List<TileFeatures>, o: Pt, centre: Pt, pins: List<Pair<Pt, String>> = emptyList(), cap: Int = AtlasScene.cap): Pair<ByteArray, Double> {
        for ((k, r) in radii.withIndex()) {
            val lo = Pt(centre.first - r, centre.second - r); val hi = Pt(centre.first + r, centre.second + r)
            val extra = pins.filter { lo.first <= it.first.first && it.first.first <= hi.first && lo.second <= it.first.second && it.first.second <= hi.second }
                .mapIndexed { i, p -> Item(Kind.LABEL, searched, listOf(p.first), p.second, i) }
            val (data, full) = build(items(tiles, o, centre, r), extra, cap)
            if (!full || k == radii.size - 1) return data to r
        }
        return ByteArray(0) to radii[0]
    }

    const val wideZoom = 13
    val wideRadii = listOf(4500.0, 4000.0, 3500.0, 3000.0)
    const val farZoom = 11
    val farRadii = listOf(15000.0, 12500.0, 10000.0, 8000.0)

    fun wideScene(tiles: List<TileFeatures>, o: Pt, centre: Pt, far: Boolean = false, cap: Int = AtlasScene.cap): Pair<ByteArray, Double> {
        val rs = if (far) farRadii else wideRadii
        for ((k, r) in rs.withIndex()) {
            val main = items(tiles, o, centre, r, if (far) farZoom else wideZoom).filter {
                when (it.kind) {
                    Kind.AREA -> true
                    Kind.LINE, Kind.CARRIER -> it.cls <= (if (far) primary else tertiary)
                    Kind.LABEL -> it.cls == place || it.cls == waterName
                }
            }
            val (data, full) = build(main, cap = cap, tol = if (far) 6.0 else 2.5)
            if (!full || k == rs.size - 1) return data to r
        }
        return ByteArray(0) to rs[0]
    }

    @Suppress("unused") private fun r(v: Double) = v.roundToInt()
}
