package tools.fmc.companion.hubkit

import java.io.ByteArrayOutputStream

// CMFX iOS HubKit Rle and Quantize: pictures for the watch (cmf-watch-sdk pixview rle.rs, photos proto.rs).

object Quantize {
    /** → palette (r, g, b each 0..255) and an index per pixel. */
    fun medianCut(rgb: ByteArray, colours: Int): Pair<List<IntArray>, ByteArray> {
        val n = rgb.size / 3
        if (n == 0) return listOf(intArrayOf(0, 0, 0)) to ByteArray(0)
        val v = IntArray(rgb.size) { rgb[it].toInt() and 0xFF }
        val boxes = mutableListOf((0 until n).toList().toIntArray())
        fun range(box: IntArray, ch: Int): Int {
            var lo = 255; var hi = 0
            for (p in box) { val x = v[3 * p + ch]; if (x < lo) lo = x; if (x > hi) hi = x }
            return hi - lo
        }
        while (boxes.size < colours) {
            var best = -1; var bestCh = 0; var bestRange = 0
            for ((i, b) in boxes.withIndex()) if (b.size > 1) for (ch in 0 until 3) {
                val r = range(b, ch)
                if (r > bestRange) { best = i; bestCh = ch; bestRange = r }
            }
            if (best < 0) break
            val sorted = boxes[best].sortedBy { v[3 * it + bestCh] }.toIntArray()
            val mid = sorted.size / 2
            boxes[best] = sorted.copyOfRange(0, mid)
            boxes += sorted.copyOfRange(mid, sorted.size)
        }
        val palette = boxes.map { b ->
            var r = 0L; var g = 0L; var bl = 0L
            for (p in b) { r += v[3 * p]; g += v[3 * p + 1]; bl += v[3 * p + 2] }
            val c = maxOf(b.size, 1)
            intArrayOf((r / c).toInt(), (g / c).toInt(), (bl / c).toInt())
        }
        return palette to nearest(v, palette)
    }

    fun refined(rgb: ByteArray, colours: Int, rounds: Int = 4): Pair<List<IntArray>, ByteArray> {
        var (palette, idx) = medianCut(rgb, colours)
        val v = IntArray(rgb.size) { rgb[it].toInt() and 0xFF }
        val n = rgb.size / 3
        val pal = palette.map { it.copyOf() }.toMutableList()
        repeat(rounds) {
            val sum = Array(pal.size) { LongArray(4) }
            for (p in 0 until n) {
                val k = idx[p].toInt() and 0xFF
                sum[k][0] += v[3 * p].toLong(); sum[k][1] += v[3 * p + 1].toLong(); sum[k][2] += v[3 * p + 2].toLong(); sum[k][3]++
            }
            for (k in pal.indices) if (sum[k][3] > 0) {
                val c = sum[k][3]
                pal[k] = intArrayOf((sum[k][0] / c).toInt(), (sum[k][1] / c).toInt(), (sum[k][2] / c).toInt())
            }
            idx = nearest(v, pal, weighted = true)
        }
        palette = pal
        return palette to idx
    }

    /** Each pixel's nearest palette entry (plain RGB distance). */
    fun nearest(rgb: ByteArray, palette: List<IntArray>): ByteArray = nearest(IntArray(rgb.size) { rgb[it].toInt() and 0xFF }, palette)

    private fun nearest(v: IntArray, palette: List<IntArray>, weighted: Boolean = false): ByteArray {
        val wr = if (weighted) 3 else 1; val wg = if (weighted) 6 else 1; val wb = 1
        val n = v.size / 3
        val out = ByteArray(n)
        val memo = HashMap<Int, Byte>()
        for (p in 0 until n) {
            val r = v[3 * p]; val g = v[3 * p + 1]; val b = v[3 * p + 2]
            val key = (r shl 16) or (g shl 8) or b
            val hit = memo[key]
            if (hit != null) { out[p] = hit; continue }
            var best = 0; var bestD = Int.MAX_VALUE
            for ((i, c) in palette.withIndex()) {
                val d = wr * (r - c[0]) * (r - c[0]) + wg * (g - c[1]) * (g - c[1]) + wb * (b - c[2]) * (b - c[2])
                if (d < bestD) { best = i; bestD = d }
            }
            memo[key] = best.toByte()
            out[p] = best.toByte()
        }
        return out
    }
}

object Rle {
    /** Palette indices (0..15), row by row → run tokens: `cccc nnnn` (n == 15: one more byte, run 16 + e). */
    fun tokens(px: ByteArray, width: Int, height: Int): ByteArray {
        val out = ByteArrayOutputStream(width * height / 4)
        for (y in 0 until height) {
            var x = 0
            val row = y * width
            while (x < width) {
                val c = px[row + x].toInt() and 0xFF
                var n = 1
                while (x + n < width && px[row + x + n].toInt() and 0xFF == c && n < 271) n++
                if (n <= 15) out.write((c shl 4) or (n - 1)) else { out.write((c shl 4) or 15); out.write(n - 16) }
                x += n
            }
        }
        return out.toByteArray()
    }

    /** `I` w:u16 h:u16 scale:u8 x0:i16 y0:i16 palette:16×u16. */
    fun header(width: Int, height: Int, scale: Int = 1, x0: Int = 0, y0: Int = 0, palette: List<Int>): ByteArray {
        val m = Msg('I').le16(width).le16(height).u8(scale).le16(x0).le16(y0)
        for (i in 0 until 16) m.le16(palette.getOrElse(i) { 0 })
        return m.done()
    }

    /** `I`, `D seq tokens…` (126 bytes each), `E`. */
    fun messages(header: ByteArray, tokens: ByteArray): List<ByteArray> {
        val out = mutableListOf(header)
        var seq = 0; var i = 0
        while (i < tokens.size) {
            val j = minOf(i + MSG_MAX - 2, tokens.size)
            out += bytes('D'.code, seq and 0xFF) + tokens.copyOfRange(i, j)
            seq++; i = j
        }
        out += byteArrayOf(ch('E'))
        return out
    }

    fun picture(rgb: ByteArray, width: Int, height: Int, scale: Int = 1, x0: Int = 0, y0: Int = 0): List<ByteArray> {
        val (palette, idx) = Quantize.medianCut(rgb, 16)
        return messages(header(width, height, scale, x0, y0, palette.map { rgb565(it[0], it[1], it[2]) }), tokens(idx, width, height))
    }

    /** An opened photo in bands, each with its own 16 colours: `P n`, then per band `I` / `D`… / `E`. */
    fun bandedPicture(rgb: ByteArray, width: Int, height: Int, scale: Int = 1, x0: Int = 0, y0: Int = 0, bands: Int = 8): List<ByteArray> {
        val out = mutableListOf(bytes('P'.code, bands))
        for (k in 0 until bands) {
            val r0 = height * k / bands; val r1 = height * (k + 1) / bands
            val part = rgb.copyOfRange(3 * width * r0, 3 * width * r1)
            val (palette, idx) = Quantize.refined(part, 16)
            val hdr = header(width, r1 - r0, scale, x0, y0 + r0 * scale, palette.map { rgb565(it[0], it[1], it[2]) })
            out += messages(hdr, tokens(idx, width, r1 - r0))
        }
        return out
    }

    /** A whole page to keep and scroll: `J h:u16`, bands of `band` rows as fit [cap], `j`. → messages, height sent. */
    fun longPicture(rgb: ByteArray, width: Int, height: Int, scale: Int = 2, band: Int = 32, cap: Int = 49 * 1024,
                    colours: Int = 16): Pair<List<ByteArray>, Int> {
        val parts = mutableListOf<ByteArray>()
        var used = 0; var rows = 0
        while (rows < height && rows / band < 96) {
            val r1 = minOf(rows + band, height)
            val part = rgb.copyOfRange(3 * width * rows, 3 * width * r1)
            val (palette, idx) = Quantize.refined(part, colours)
            val pal = (palette + List(maxOf(0, 16 - palette.size)) { intArrayOf(0, 0, 0) }).take(16).map { rgb565(it[0], it[1], it[2]) }
            val t = tokens(idx, width, r1 - rows)
            val hdr = header(width, r1 - rows, scale, 0, (rows * scale).coerceAtMost(32767), pal)
            if (used + hdr.size + t.size > cap) break
            used += hdr.size + t.size
            parts += messages(hdr, t)
            rows = r1
        }
        val h = rows * scale
        return (listOf(Msg('J').le16(minOf(h, 0xFFFF)).done()) + parts + listOf(byteArrayOf(ch('j')))) to h
    }

    /** 256-colour runs: < 255 one pixel; 255 c n is n (3…255) pixels of c; no run crosses a row. */
    fun tokens8(idx: ByteArray, width: Int, height: Int): ByteArray {
        val out = ByteArrayOutputStream()
        for (y in 0 until height) {
            var x = 0
            while (x < width) {
                val c = idx[y * width + x].toInt() and 0xFF
                var k = 1
                while (x + k < width && idx[y * width + x + k].toInt() and 0xFF == c && k < 255) k++
                if (k >= 3) { out.write(255); out.write(c); out.write(k) } else repeat(k) { out.write(c) }
                x += k
            }
        }
        return out.toByteArray()
    }

    /** The sharp version of an opened photo: up to 255 colours (fewer to fit [cap]). */
    fun sharpPicture(rgb: ByteArray, width: Int, height: Int, scale: Int, x0: Int, y0: Int, cap: Int = 40 * 1024,
                     anyOrder: Boolean = false): List<ByteArray> {
        var palette: List<IntArray> = emptyList(); var data = ByteArray(0)
        for (colours in listOf(255, 192, 128, 96, 64)) {
            val (p, idx) = Quantize.medianCut(rgb, colours)
            palette = p; data = tokens8(idx, width, height)
            if (data.size <= cap) break
        }
        val out = mutableListOf(Msg('S').le16(data.size).le16(width).le16(height).u8(scale).le16(x0).le16(y0).done())
        var first = 0
        while (first < palette.size) {
            val n = minOf(60, palette.size - first)
            val k = Msg('K').u8(first).u8(n)
            for (c in palette.subList(first, first + n)) k.le16(rgb565(c[0], c[1], c[2]))
            out += k.done()
            first += n
        }
        if (anyOrder) {
            var seq = 0; var i = 0
            while (i < data.size) {
                val j = minOf(i + 124, data.size)
                out += Msg('y').le16(seq).add(data.copyOfRange(i, j)).done()
                seq++; i = j
            }
            return out
        }
        var seq = 0; var i = 0
        while (i < data.size) {
            val j = minOf(i + MSG_MAX - 2, data.size)
            out += bytes('Y'.code, seq and 0xFF) + data.copyOfRange(i, j)
            seq++; i = j
        }
        out += byteArrayOf(ch('Z'))
        return out
    }
}
