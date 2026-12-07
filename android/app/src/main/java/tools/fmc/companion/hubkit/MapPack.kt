package tools.fmc.companion.hubkit

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.math.tan

/** CMFX iOS HubKit MapPack.swift: map files for the watch (sdk/examples/maps/src/pack.rs). */
object MapPack {
    const val tile = 256
    const val cap = 32 * 1024
    const val worldZ = 20

    private fun c(v: Int) = intArrayOf(v shr 16 and 0xFF, v shr 8 and 0xFF, v and 0xFF)
    val style: List<Pair<IntArray, IntArray>> = listOf(
        0xF2EFE9 to 0x0E0E0E, 0xE0DFDF to 0x131313, 0xD9D0C9 to 0x242424, 0xC4B6AB to 0x2E2E2E,
        0xFFFFFF to 0x6A6A6A, 0xF7FABF to 0x9C9C9C, 0xFCD6A4 to 0xC4C4C4, 0xF9B29C to 0xE8E8E8,
        0xE892A2 to 0xD71921, 0xAAD3DF to 0x15252E, 0xC8FACC to 0x122118, 0xADD19E to 0x162718,
        0x333333 to 0xF0F0F0, 0x777777 to 0xA8A8A8, 0xDDDDE8 to 0x1B1B22, 0xBBBBBB to 0x484848,
    ).map { c(it.first) to c(it.second) }
    val alias: List<Pair<IntArray, Int>> = listOf(
        0xFFD6D1 to 1, 0xF2DAD9 to 1, 0xEBDBE8 to 1, 0xE5DDD5 to 2, 0xD08F55 to 13, 0x734A08 to 13, 0xC77C7C to 13,
        0xE4A8A0 to 3, 0xAC39AC to 13, 0x8D8D8D to 13, 0xF5E9C6 to 1, 0xDEF6C0 to 10,
    ).map { c(it.first) to it.second }

    val palette565: List<Int> get() = style.map { rgb565(it.second[0], it.second[1], it.second[2]) }

    fun styled(rgb: ByteArray, size: Int = tile): ByteArray {
        val refs = style.map { it.first } + alias.map { it.first }
        val to = style.indices.toList() + alias.map { it.second }
        val near = Quantize.nearest(rgb, refs).map { to[it.toInt() and 0xFF].toByte() }.toByteArray()
        return modeFilter(near, size)
    }

    fun modeFilter(px: ByteArray, n: Int): ByteArray {
        val out = px.copyOf()
        val count = IntArray(16)
        for (y in 0 until n) for (x in 0 until n) {
            count.fill(0)
            for (dy in -1..1) { val yy = y + dy; if (yy !in 0 until n) continue
                for (dx in -1..1) { val xx = x + dx; if (xx !in 0 until n) continue; count[px[yy * n + xx].toInt() and 15]++ } }
            var best = px[y * n + x].toInt() and 15
            for (i in 0 until 16) if (count[i] > count[best]) best = i
            out[y * n + x] = best.toByte()
        }
        return out
    }

    fun tileFile(idx: ByteArray): ByteArray {
        val full = byteArrayOf(1) + Rle.tokens(idx, tile, tile)
        if (full.size <= cap) return full
        val h = tile / 2
        val half = ByteArray(h * h) { val y = it / h; val x = it % h; idx[(2 * y) * tile + 2 * x] }
        return byteArrayOf(2) + Rle.tokens(half, h, h)
    }

    data class Level(val z: Int, val x0: Int, val y0: Int, val w: Int, val h: Int, val mmPerPx: Int)

    fun world(lat: Double, lon: Double, z: Int): Pair<Double, Double> {
        val s = tile * 2.0.pow(z)
        val r = lat * PI / 180
        return (lon + 180) / 360 * s to (1 - ln(tan(r) + 1 / cos(r)) / PI) / 2 * s
    }

    fun levels(lat: Double, lon: Double, radiusKm: Double, zooms: IntRange): List<Level> = zooms.map { z ->
        val (cx, cy) = world(lat, lon, z)
        val mpp = 156543.03 * cos(lat * PI / 180) / 2.0.pow(z)
        val r = radiusKm * 1000 / mpp
        val t = tile.toDouble()
        val x0 = floor((cx - r) / t).toInt(); val y0 = floor((cy - r) / t).toInt()
        val x1 = floor((cx + r) / t).toInt(); val y1 = floor((cy + r) / t).toInt()
        Level(z, x0, y0, minOf(x1 - x0 + 1, 255), minOf(y1 - y0 + 1, 255), (mpp * 1000).roundToLong().toInt())
    }

    fun index(levels: List<Level>, lat: Double, lon: Double, palette: List<IntArray>? = null): ByteArray {
        val m = Msg().add("WMP1".toByteArray()).u8(levels.size)
        for (c in palette?.map { rgb565(it[0], it[1], it[2]) } ?: palette565) m.le16(c)
        for (l in levels) m.u8(l.z).le32(l.x0).le32(l.y0).u8(l.w).u8(l.h).le32(l.mmPerPx)
        val (x, y) = world(lat, lon, worldZ)
        m.le32(x.toLong().toInt()).le32(y.toLong().toInt())
        return m.done()
    }

    fun tileName(level: Int, col: Int, row: Int) = "t${level}_${col}_$row"

    /** One file: `F name`, `f data…` (127 bytes each), `c`. The watch acks `a`. */
    fun fileMessages(name: String, data: ByteArray): List<ByteArray> {
        val out = mutableListOf(byteArrayOf(ch('F')) + name.toByteArray())
        var i = 0
        while (i < data.size) { val j = minOf(i + MSG_MAX - 1, data.size); out += byteArrayOf(ch('f')) + data.copyOfRange(i, j); i = j }
        out += byteArrayOf(ch('c'))
        return out
    }

    fun progress(done: Int, total: Int) = Msg('P').le16(done).le16(total).done()

    fun position(lat: Double, lon: Double): ByteArray {
        val (x, y) = world(lat, lon, worldZ)
        return Msg('X').le32(x.toLong().toInt()).le32(y.toLong().toInt()).done()
    }
}
