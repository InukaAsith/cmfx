package tools.fmc.companion.hubkit

import kotlinx.coroutines.delay
import org.json.JSONArray

/** CMFX iOS HubKit Pictures.swift: page view as pictures of the real page, a screen at a time down it (the browser
 *  scrolled as a person would: lazy pictures load, feeds grow). Platform-free: the browser comes as [js] and [shot]
 *  (part of the view, page px, as RGB `w` px wide → its height). Not thread-safe: one caller at a time. */
class PagePictures(val side: Double, private val js: suspend (String) -> String?,
                   private val shot: suspend (Rect, Int) -> Pair<ByteArray, Int>?) {
    data class Rect(val x: Double, val y: Double, val w: Double, val h: Double)
    private class Mark(val id: Int, val x: Double, val y: Double, val w: Double, val h: Double)

    var top = 0.0; private set
    var height = 0.0; private set
    var active = false; private set
    private var pending = mutableListOf<Mark>()

    companion object {
        const val scale = 3; const val steps = 2; const val cap = 49 * 1024
        val markPending = """(() => { const out = []; let n = window.__wpn || 0;
  for (const e of document.querySelectorAll('img')) { if (e.complete && e.naturalWidth > 0) continue;
    const r = e.getBoundingClientRect(); if (r.width < 16 || r.height < 16 || r.bottom < 0 || r.top > innerHeight) continue;
    if (!e.dataset.wp) e.dataset.wp = String(++n);
    e.style.setProperty('background', 'repeating-linear-gradient(45deg,#6a6a6a 0 6px,#8a8a8a 6px 12px)', 'important');
    out.push([+e.dataset.wp, r.left + scrollX, r.top + scrollY, r.width, r.height]); }
  window.__wpn = n; return JSON.stringify(out); })()
""".trimIndent()
        val openFolds = """(() => { document.querySelectorAll('[hidden="until-found"]').forEach(e => e.removeAttribute('hidden'));
  document.querySelectorAll('details:not([open])').forEach(e => e.open = true); return 1; })()
""".trimIndent()
        val hideBanners = """(() => { document.querySelectorAll('#centralNotice').forEach(e => e.style.setProperty('display', 'none', 'important'));
  for (const e of document.querySelectorAll('body *')) { const p = getComputedStyle(e).position;
  if (p != 'fixed' && p != 'sticky') continue; const r = e.getBoundingClientRect();
  if (r.width * r.height > innerWidth * innerHeight * 0.25) e.style.setProperty('display', 'none', 'important'); }
  return 1; })()
""".trimIndent()
        val hideFixed = """(() => { for (const e of document.querySelectorAll('body *')) { const p = getComputedStyle(e).position;
  if (p == 'fixed' || p == 'sticky') e.style.setProperty('visibility', 'hidden', 'important'); } return 1; })()
""".trimIndent()
        val playButtons = """(() => { document.querySelectorAll('.__wpb').forEach(e => e.remove());
  for (const v of document.querySelectorAll('video')) { const r = v.getBoundingClientRect();
    if (r.width < 40 || r.height < 30) continue;
    const b = document.createElement('div'); b.className = '__wpb';
    const d = Math.min(64, r.width / 3, r.height / 2);
    b.style.cssText = `position:absolute;z-index:2147483647;pointer-events:none;left:${"$"}{r.left + scrollX + r.width / 2 - d / 2}px;top:${"$"}{r.top + scrollY + r.height / 2 - d / 2}px;width:${"$"}{d}px;height:${"$"}{d}px;border-radius:50%;background:rgba(0,0,0,.7);border:2px solid #fff;box-sizing:border-box`;
    const t = document.createElement('div');
    t.style.cssText = `position:absolute;left:${"$"}{d * 0.38}px;top:${"$"}{d * 0.27}px;width:0;height:0;border-style:solid;border-width:${"$"}{d * 0.22}px 0 ${"$"}{d * 0.22}px ${"$"}{d * 0.34}px;border-color:transparent transparent transparent #fff`;
    b.appendChild(t); document.body.appendChild(b); }
  return 1; })()
""".trimIndent()

        private fun marks(json: String?): List<Mark> = runCatching {
            val a = JSONArray(json ?: "[]")
            (0 until a.length()).mapNotNull { i -> a.optJSONArray(i)?.takeIf { it.length() == 5 }?.let {
                Mark(it.getDouble(0).toInt(), it.getDouble(1), it.getDouble(2), it.getDouble(3), it.getDouble(4)) } }
        }.getOrDefault(emptyList())

        /** Bands of `rgb` from picture row `at`, 32 rows each, 16 colours, while `room` bytes last: messages, rows, bytes. */
        fun bands(rgb: ByteArray, width: Int, height: Int, at: Int, room: Int): Triple<List<ByteArray>, Int, Int> {
            val out = mutableListOf<ByteArray>(); var rows = 0; var used = 0
            while (rows < height) {
                val r1 = minOf(rows + 32, height)
                val part = rgb.copyOfRange(3 * width * rows, 3 * width * r1)
                val (palette, idx) = Quantize.refined(part, 16)
                val pal = (palette + List(maxOf(0, 16 - palette.size)) { intArrayOf(0, 0, 0) }).take(16).map { rgb565(it[0], it[1], it[2]) }
                val t = Rle.tokens(idx, width, r1 - rows)
                val hdr = Rle.header(width, r1 - rows, scale, 0, ((at + rows) * scale).coerceAtMost(32767), pal)
                if (used + hdr.size + t.size > room) break
                used += hdr.size + t.size
                out += Rle.messages(hdr, t)
                rows = r1
            }
            return Triple(out, rows, used)
        }

        fun boxesOf(json: String?): List<List<Double>> = runCatching {
            val a = JSONArray(json ?: "[]")
            (0 until a.length()).mapNotNull { i -> a.optJSONArray(i)?.let { r -> (0 until r.length()).map { r.getDouble(it) } } }
        }.getOrDefault(emptyList())
    }

    fun reset() { active = false; pending = mutableListOf() }

    val tapTop: Int get() = if (active) (top * 466 / side).toInt() else 0

    private suspend fun number(s: String) = js(s)?.toDoubleOrNull()

    suspend fun section(y0: Double, scroll: Int = 0, emit: suspend (List<ByteArray>) -> Unit) {
        val vh = side; val w = 466 / scale
        val rows = mutableListOf<List<Double>>()
        var top = maxOf(0.0, y0); var end = false
        var lines = 0; var used = 0; var full = false
        if (y0 == 0.0) {
            js(openFolds)
            val shell = "document.documentElement.scrollHeight <= ${vh + 20} && document.body.innerText.length < 600 ? 1 : 0"
            for (t in 0 until 40) { if (js(shell) != "1") break; delay(200) }
        }
        emit(listOf(Msg('J').le16(steps * 466).done(), Msg('y').le16(scroll.coerceIn(0, 0xFFFF)).u8(if (y0 > 0) 2 else 0).done()))
        for (i in 0 until steps) {
            if (full) break
            val want = top + i * vh
            var got = number("window.scrollTo(0, $want); $playButtons; scrollY") ?: want
            if (got + 1 < want) {
                val h0 = number("document.documentElement.scrollHeight") ?: 0.0
                for (t in 0 until (if (h0 <= vh * 1.5) 40 else 15)) {
                    delay(200)
                    if ((number("document.documentElement.scrollHeight") ?: 0.0) > h0 + 50) break
                }
                got = number("window.scrollTo(0, $want); $playButtons; scrollY") ?: got
            }
            if (i == 0) top = got
            js(hideBanners)
            if (top > 0 || i > 0) js(hideFixed)
            delay(if (i == 0) 120 else 80)
            for (t in 0 until 5) { if ((js(BrowserProto.imagesPending(vh))?.toDoubleOrNull() ?: 0.0) <= 0) break; delay(100) }
            for (t in 0 until 10) { if (js("document.fonts.status") != "loading") break; delay(100) }
            if (i == 0) pending = mutableListOf()
            pending += marks(js(markPending)).filter { p -> pending.none { it.id == p.id } }
            val at = number("scrollY") ?: got
            val already = if (i == 0) 0 else (((top + i * vh) - at) / vh * w).toInt()
            if (at + 1 < top + i * vh && already >= w) { end = true; break }
            val s = shot(Rect(0.0, 0.0, vh, vh), w) ?: break
            if (s.second <= already) break
            val skip = maxOf(0, already)
            val rgb = s.first.copyOfRange(3 * w * skip, s.first.size)
            val (msgs, done, bytes) = bands(rgb, w, s.second - skip, lines, cap - used)
            used += bytes
            lines += done
            full = done < s.second - skip
            emit(msgs)
            val shift = at - top
            rows += boxesOf(js(BrowserProto.pageBoxes)).filter { it.size == 5 && it[1] >= already * vh / w - 1 && it[1] < vh }
                .map { listOf(it[0], it[1] + shift, it[2], it[3], it[4]) }
            if (at + 1 < top + i * vh) { end = true; break }
        }
        this.top = top
        height = lines * vh / w
        active = true
        pending = pending.filter { it.y < top + height }.toMutableList()
        val page = number("document.documentElement.scrollHeight") ?: 0.0
        val below = full || (!end && top + height + 4 < page)
        val came = lines * scale
        val k = 466 / vh
        val seen = HashSet<List<Int>>()
        val boxes = rows.mapNotNull { r ->
            val b = listOf((r[0] * k).toInt(), (r[1] * k).toInt(), (r[2] * k).toInt(), (r[3] * k).toInt())
            if (b[1] >= came || !seen.add(b)) null else BrowserProto.Box(b[0], b[1], b[2], b[3], r[4].toInt())
        }
        if (lines == 0) {
            active = false
            emit(listOf(BrowserProto.note("Couldn't show the page: open CMFX on the phone")))
            return
        }
        emit(listOf(byteArrayOf(ch('j')), bytes('y'.code, (if (below) 1 else 0) or (if (top > 0) 2 else 0))) + BrowserProto.boxes(boxes))
    }

    suspend fun more(dir: Int, emit: suspend (List<ByteArray>) -> Unit): Boolean {
        if (!active) return false
        val keep = 60 * side / 466
        section(if (dir > 0) top + height - keep else maxOf(0.0, top - side + keep), emit = emit)
        return true
    }

    suspend fun late(): Pair<List<ByteArray>, Int> {
        if (!active || pending.isEmpty()) return emptyList<ByteArray>() to 0
        val ids = pending.joinToString(",") { it.id.toString() }
        val inNow = js("JSON.stringify([$ids].filter(i => { const e = document.querySelector('[data-wp=\"' + i + '\"]'); return e && e.complete && e.naturalWidth > 0; }))") ?: "[]"
        val got = runCatching { JSONArray(inNow).let { a -> (0 until a.length()).map { a.getInt(it) }.toSet() } }.getOrDefault(emptySet())
        val ready = pending.filter { it.id in got }
        if (ready.isEmpty()) return emptyList<ByteArray>() to pending.size
        pending.removeAll { it.id in got }
        js("document.querySelectorAll('[data-wp]').forEach(e => { if (e.complete && e.naturalWidth > 0) e.style.removeProperty('background'); }); 1")
        val k = 466 / side; val px = (466 / scale) / side
        val out = mutableListOf<ByteArray>()
        for (p in ready) {
            if (p.y < top || p.y >= top + height) continue
            val at = number("window.scrollTo(0, ${maxOf(0.0, p.y - 20)}); scrollY") ?: 0.0
            delay(60)
            val w = maxOf(2, (p.w * px).toInt())
            val s = shot(Rect(p.x, p.y - at, p.w, p.h), w) ?: continue
            val (palette, idx) = Quantize.refined(s.first, 16)
            val pal = (palette + List(maxOf(0, 16 - palette.size)) { intArrayOf(0, 0, 0) }).take(16).map { rgb565(it[0], it[1], it[2]) }
            val hdr = Rle.header(w, s.second, scale, (p.x * k).toInt().coerceIn(-32768, 32767), ((p.y - top) * k).toInt().coerceIn(-32768, 32767), pal)
            out += Rle.messages(hdr, Rle.tokens(idx, w, s.second))
        }
        return out to pending.size
    }
}
