package tools.fmc.companion.hubkit

import org.json.JSONArray
import org.json.JSONObject

/** CMFX iOS HubKit Layout.swift: page view drawn. The phone's browser lays the page out, this reads where everything
 *  landed and the watch draws the site in its own font (browser long.rs). A "fancy" page goes as a picture instead. */
object Layout {
    fun script(width: Double, height: Double): String = """(() => { const W = $width, H = $height;
  const col = s => { const m = /rgba?\(([^)]+)\)/.exec(s || ''); if (!m) return null;
    const p = m[1].split(/[ ,\/]+/).filter(x => x).map(Number); return [p[0], p[1], p[2], p.length > 3 ? p[3] : 1]; };
  const bgs = new Map();
  const under = e => { for (; e; e = e.parentElement) { if (bgs.has(e)) return bgs.get(e);
      const c = col(getComputedStyle(e).backgroundColor); if (c && c[3] > 0.5) { bgs.set(e, c); return c; } }
    return [255, 255, 255, 1]; };
  const box = r => [r.left, r.top + scrollY, r.width, r.height];
  const out = { bg: under(document.body), boxes: [], frames: [], texts: [], imgs: [], srcs: [], canvas: 0, img: 0, video: 0, chars: 0 };
  // where an image comes from: fetched by the phone when it can't draw the page (locked)
  const src = (r, u) => { if (u && !u.startsWith('blob:')) out.srcs.push([...box(r), u]); };
  // what a box's overflow cuts off (a collapsed "more" block, a carousel's hidden cards) is not on the page:
  // the window each element is seen through, from its clipping ancestors
  const clips = new Map();
  const clipOf = e => { if (!e || e == document.body || e == document.documentElement) return null;
    if (clips.has(e)) return clips.get(e);
    let c = clipOf(e.parentElement);
    const st = getComputedStyle(e);
    // (overflow doesn't apply to inline boxes: a bold word, a link)
    if ((st.overflowX != 'visible' || st.overflowY != 'visible') && st.display != 'inline' && st.display != 'contents') { const b = e.getBoundingClientRect();
      c = c ? { l: Math.max(c.l, b.left), t: Math.max(c.t, b.top), r: Math.min(c.r, b.right), b: Math.min(c.b, b.bottom) }
            : { l: b.left, t: b.top, r: b.right, b: b.bottom }; }
    clips.set(e, c); return c; };
  const outside = (c, r) => !!c && (r.bottom <= c.t + 1 || r.top >= c.b - 1 || r.right <= c.l + 1 || r.left >= c.r - 1);
  const cut = (e, r) => outside(clipOf(e.parentElement), r);
  const seen = (r) => r.width >= 2 && r.height >= 2 && r.bottom > 0 && r.top + scrollY < H && r.right > 0 && r.left < W;
  for (const e of document.body.querySelectorAll('*')) {
    const tag = e.tagName.toLowerCase();
    if (['script', 'style', 'noscript', 'template', 'head'].includes(tag) || e.closest('svg') && tag != 'svg') continue;
    const r = e.getBoundingClientRect(); if (!seen(r) || cut(e, r)) continue;
    // laid out but not painted (a collapsed section: hidden="until-found", content-visibility)
    if (e.checkVisibility && !e.checkVisibility({ contentVisibilityAuto: false, visibilityProperty: true })) continue;
    const st = getComputedStyle(e);
    if (st.visibility == 'hidden' || st.display == 'none' || +st.opacity < 0.1) continue;
    const area = Math.min(r.width, W) * Math.min(r.height, H);
    if (tag == 'canvas' || tag == 'video' || tag == 'iframe') { out[tag == 'video' ? 'video' : 'canvas'] += area; out.imgs.push(box(r)); continue; }
    if ((tag == 'input' && !['button','submit','checkbox','radio','image','reset','hidden','range','color','file'].includes((e.type || '').toLowerCase())) || tag == 'textarea') {
      const v = (e.value || e.placeholder || '').trim();
      if (v) { const c = col(e.value ? st.color : '') || (e.value ? [0, 0, 0, 1] : [128, 128, 128, 1]);
        const pl = parseFloat(st.paddingLeft) || 0;
        out.texts.push([r.left + pl, r.top + scrollY, Math.max(10, r.width - pl), r.height, c[0], c[1], c[2], 0, v.slice(0, 80)]); out.chars += v.length; }
    }
    if (tag == 'img' || tag == 'svg' || tag == 'picture') { if (tag != 'picture') { out.img += area; out.imgs.push(box(r));
        if (tag == 'img') src(r, e.currentSrc || e.src); } continue; }
    // an icon drawn by a mask (its colour in a shape): a picture, never a solid box
    const mask = st.webkitMaskImage || st.maskImage || 'none';
    if (mask != 'none') { if (r.width <= 64 && r.height <= 64) { out.img += area; out.imgs.push(box(r)); } continue; }
    // a background picture: only where no text is on it (a heading's arrow, a button's icon would bring a
    // picture of the page's own text under the watch's)
    const bi = st.backgroundImage;
    if (bi && bi.includes('url(') && r.width * r.height > 64 && !(e.innerText || '').trim()) { out.img += area; out.imgs.push(box(r));
      const m = /url\(["']?([^"')]+)/.exec(bi); if (m) src(r, new URL(m[1], location.href).href); }
    const c = col(st.backgroundColor);
    if (c && c[3] > 0.5) { const p = under(e.parentElement);
      if (Math.abs(c[0] - p[0]) + Math.abs(c[1] - p[1]) + Math.abs(c[2] - p[2]) > 6)
        out.boxes.push([...box(r), c[0], c[1], c[2], parseFloat(st.borderTopLeftRadius) || 0, p[0], p[1], p[2]]); }
    const bw = parseFloat(st.borderTopWidth) || 0;
    if (bw >= 1 && st.borderTopStyle != 'none' && parseFloat(st.borderBottomWidth) >= 1 && parseFloat(st.borderLeftWidth) >= 1) {
      const bc = col(st.borderTopColor); if (bc && bc[3] > 0.3) out.frames.push([...box(r), bc[0], bc[1], bc[2]]); }
    else if (parseFloat(st.borderBottomWidth) >= 1 && st.borderBottomStyle != 'none') {
      const bc = col(st.borderBottomColor); if (bc && bc[3] > 0.3) out.boxes.push([r.left, r.bottom + scrollY - 1, r.width, 1, bc[0], bc[1], bc[2], 0, 0, 0, 0]); }
  }
  const tw = document.createTreeWalker(document.body, NodeFilter.SHOW_TEXT), rg = document.createRange(), styles = new Map();
  let words = 0, n;
  while ((n = tw.nextNode()) && words < 6000) {
    const t = n.data; if (!t.trim()) continue;
    const el = n.parentElement; if (!el || el.closest('script,style,noscript,svg,template')) continue;
    if (el.checkVisibility && !el.checkVisibility({ visibilityProperty: true })) continue;
    let s = styles.get(el);
    if (!s) { const st = getComputedStyle(el), er = el.getBoundingClientRect();
      // screen-reader-only text (a pixel big, clipped to nothing) is not on the page
      const hidden = er.width <= 2 || er.height <= 2 || (st.clip || '').startsWith('rect(0') || (st.clipPath || '').startsWith('inset(50%')
        || (st.position == 'absolute' && st.overflow == 'hidden' && (er.width <= 3 || er.height <= 3))
        // keyboard-only links ("Skip to main content"): shown on focus, not on the page
        || /^(skip to|skip navigation|accessibility (help|feedback))/i.test(((el.closest('a') || {}).textContent || '').trim());
      s = { ok: !hidden && st.visibility != 'hidden' && (!el.checkVisibility || el.checkVisibility({ opacityProperty: true, visibilityProperty: true })),
            c: col(st.color) || [0, 0, 0, 1], b: (el.dataset.wb == '1' || (parseInt(st.fontWeight) || 400) >= 600) ? 1 : 0,
            u: (st.textDecorationLine || '').includes('underline') ? 2 : 0 };
      styles.set(el, s); }
    if (!s.ok || s.c[3] < 0.2) continue;
    const re = /\S+/g; let m, line = null;
    const flush = () => { if (line && line.right > 0 && line.left < W && line.top + scrollY < H) {
        out.texts.push([line.left, line.top + scrollY, line.right - line.left, line.bottom - line.top, s.c[0], s.c[1], s.c[2], s.b | s.u, line.text]);
        out.chars += line.text.length; } };
    while ((m = re.exec(t)) && words < 6000) {
      words++;
      rg.setStart(n, m.index); rg.setEnd(n, m.index + m[0].length);
      const r = rg.getBoundingClientRect(); if (r.width == 0 || r.height == 0 || outside(clipOf(el), r)) continue;
      if (line && Math.abs(r.top - line.top) < 3 && r.left >= line.right - 2) { line.text += ' ' + m[0]; line.right = r.right; line.bottom = Math.max(line.bottom, r.bottom); }
      else { flush(); line = { left: r.left, top: r.top, right: r.right, bottom: r.bottom, text: m[0] }; }
    }
    flush();
  }
  return JSON.stringify(out); })()
"""

    class Src(val x: Double, val y: Double, val w: Double, val h: Double, val url: String)

    private fun read(json: String): JSONObject? = runCatching { JSONObject(json) }.getOrNull()?.takeIf { it.has("bg") && it.has("texts") }
    private fun nums(a: JSONArray?): List<List<Double>> = (0 until (a?.length() ?: 0)).mapNotNull { i ->
        a!!.optJSONArray(i)?.let { r -> (0 until r.length()).map { r.optDouble(it, 0.0) } }
    }

    fun images(json: String): Pair<List<List<Double>>, List<Src>> {
        val r = read(json) ?: return emptyList<List<Double>>() to emptyList()
        val srcs = r.optJSONArray("srcs")
        val s = (0 until (srcs?.length() ?: 0)).mapNotNull { i ->
            val v = srcs!!.optJSONArray(i) ?: return@mapNotNull null
            if (v.length() != 5) null else Src(v.optDouble(0, 0.0), v.optDouble(1, 0.0), v.optDouble(2, 0.0), v.optDouble(3, 0.0), v.optString(4))
        }
        return nums(r.optJSONArray("imgs")).filter { it.size == 4 } to s
    }

    fun background(json: String): Triple<Int, Int, Int> {
        val bg = read(json)?.optJSONArray("bg")?.takeIf { it.length() >= 3 } ?: return Triple(255, 255, 255)
        fun c(i: Int) = bg.optDouble(i, 255.0).toInt().coerceIn(0, 255)
        return Triple(c(0), c(1), c(2))
    }

    private fun fancy(r: JSONObject, width: Double, height: Double): Boolean {
        val area = width * height
        return r.optInt("chars") < 40 || r.optDouble("canvas", 0.0) + r.optDouble("video", 0.0) > 0.3 * area || r.optDouble("img", 0.0) > 0.6 * area
    }

    private class Op(val top: Int, val bottom: Int, val bytes: ByteArray)
    private class Img(val top: Int, val bottom: Int, val x: Int, val y: Int, val w: Int, val h: Int)

    private fun watchText(s: String): String {
        var t = s
        for ((a, b) in listOf("\u00B7" to "-", "\u2022" to "-", "\u2013" to "-", "\u2014" to "-", "\u2019" to "'", "\u201C" to "\"",
            "\u201D" to "\"", "\u00A0" to " ", "\u203A" to ">", "\u2039" to "<")) t = t.replace(a, b)
        return t
    }

    private fun c565(a: Double, b: Double, c: Double) = rgb565(a.toInt().coerceIn(0, 255), b.toInt().coerceIn(0, 255), c.toInt().coerceIn(0, 255))
    private fun s16(v: Int) = v.coerceIn(-32768, 32767)
    private fun u16(v: Int) = v.coerceIn(0, 0xFFFF)

    /** The page drawn: `J h`, per slab its boxes, images (cut from `rgb`, `pw` px wide), text; `j`. Null: a fancy page. */
    fun messages(json: String, rgb: ByteArray, pw: Int, ph: Int, cssWidth: Double, cssHeight: Double, cap: Int = 49 * 1024,
                 imageCap: Int = 22 * 1024, always: Boolean = false, logo: Int? = null): Pair<List<ByteArray>, Int>? {
        val r = read(json) ?: return null
        if (!always && fancy(r, cssWidth, cssHeight)) return null
        val k = 466 / cssWidth
        val px = pw / cssWidth
        val under = mutableListOf<Op>(); val text = mutableListOf<Op>()
        val images = mutableListOf<Img>()
        val page = (cssHeight * k).toInt()
        val bg = r.optJSONArray("bg")!!
        under += Op(0, page, Msg('r').le16(0).le16(0).le16(466).le16(u16(page)).le16(c565(bg.optDouble(0), bg.optDouble(1), bg.optDouble(2))).le16(0).u8(0).done())
        for (b in nums(r.optJSONArray("boxes"))) {
            if (b.size != 11) continue
            val x = (b[0] * k).toInt(); val y = (b[1] * k).toInt(); val w = maxOf(1, (b[2] * k).toInt()); val h = maxOf(1, (b[3] * k).toInt())
            under += Op(y, y + h, Msg('r').le16(s16(x)).le16(u16(y)).le16(u16(w)).le16(u16(h)).le16(c565(b[4], b[5], b[6]))
                .le16(c565(b[8], b[9], b[10])).u8((b[7] * k).toInt().coerceIn(0, 255)).done())
        }
        for (f in nums(r.optJSONArray("frames"))) {
            if (f.size != 7) continue
            val x = (f[0] * k).toInt(); val y = (f[1] * k).toInt(); val w = maxOf(4, (f[2] * k).toInt()); val h = maxOf(4, (f[3] * k).toInt())
            under += Op(y, y + h, Msg('f').le16(s16(x)).le16(u16(y)).le16(u16(w)).le16(u16(h)).le16(c565(f[4], f[5], f[6])).done())
        }
        class Piece(var x: Int, val y: Int, val t: JSONArray)
        val texts = r.optJSONArray("texts") ?: JSONArray()
        val pieces = (0 until texts.length()).mapNotNull { texts.optJSONArray(it)?.takeIf { t -> t.length() == 9 } }
            .map { t -> Piece((t.optDouble(0) * k).toInt(), (t.optDouble(1) * k + t.optDouble(3) * k / 2).toInt() - 11, t) }
            .sortedWith { a, b -> if (kotlin.math.abs(a.y - b.y) <= 6) a.x.compareTo(b.x) else a.y.compareTo(b.y) }
        for (i in 1 until pieces.size) {
            val p = pieces[i - 1]; val q = pieces[i]
            if (kotlin.math.abs(p.y - q.y) > 6 || q.x < p.x) continue
            val end = p.x + (p.t.optDouble(2) * k).toInt() + 1
            if (q.x < end) q.x = end
        }
        for (p in pieces) {
            val t = p.t
            val w = (t.optDouble(2) * k).toInt()
            val x = p.x; val y = p.y
            val s = utf8(watchText(t.optString(8)), 100)
            val room = minOf(w + w / 4 + 8, maxOf(w + 8, 466 - x))
            text += Op(y, y + 24, Msg('t').le16(s16(x)).le16(u16(maxOf(0, y))).le16(u16(room)).le16(c565(t.optDouble(4), t.optDouble(5), t.optDouble(6)))
                .u8(t.optDouble(7).toInt().coerceIn(0, 255)).u8(s.size).add(s).done())
        }
        for (i in nums(r.optJSONArray("imgs"))) {
            if (i.size != 4 || i[2] < 10 || i[3] < 10) continue
            val x = (i[0] * k).toInt(); val y = (i[1] * k).toInt(); val w = (i[2] * k).toInt(); val h = (i[3] * k).toInt()
            images += Img(y, y + h, x, y, w, h)
        }
        images.sortBy { it.top }
        if (logo != null) {
            val i = images.indexOfFirst { it.top < 280 && it.w >= 24 && it.h >= 16 }
            if (i >= 0) {
                val im = images.removeAt(i)
                under += Op(im.y, im.y + im.h, Msg('g').le16(s16(im.x)).le16(u16(im.y)).le16(u16(im.w)).le16(u16(im.h)).u8(logo).done())
            }
        }
        val slab = 466
        val out = mutableListOf<ByteArray>()
        var used = 0; var imageBytes = 0; var height = 0; var slabTop = 0
        fun put(ops: List<Op>, into: MutableList<ByteArray>, isText: Boolean = false): Int {
            if (ops.isEmpty()) return 0
            into += Msg('o').le16(u16(ops.minOf { it.top })).le16(u16(ops.maxOf { it.bottom })).u8(if (isText) 1 else 0).done()
            var p = java.io.ByteArrayOutputStream().apply { write('p'.code) }
            var n = 0
            for (o in ops) {
                if (p.size() + o.bytes.size > 127) { into += p.toByteArray(); p = java.io.ByteArrayOutputStream().apply { write('p'.code) } }
                p.write(o.bytes); n += o.bytes.size
            }
            if (p.size() > 1) into += p.toByteArray()
            return n
        }
        while (slabTop < page) {
            val slabEnd = minOf(slabTop + slab, page)
            val st = slabTop
            val inSlab = { o: Op -> o.top >= st && o.top < slabEnd }
            val part = mutableListOf<ByteArray>()
            var size = put(under.filter(inSlab), part)
            for (im in images) {
                if (im.top < slabTop || im.top >= slabEnd) continue
                val x0 = maxOf(0, (im.x / k * px).toInt()); val y0 = maxOf(0, (im.y / k * px).toInt())
                val x1 = minOf(pw, ((im.x + im.w) / k * px).toInt()); val y1 = minOf(ph, ((im.y + im.h) / k * px).toInt())
                if (x1 - x0 < 3 || y1 - y0 < 3) continue
                val crop = java.io.ByteArrayOutputStream((x1 - x0) * (y1 - y0) * 3)
                for (yy in y0 until y1) crop.write(rgb, 3 * (yy * pw + x0), 3 * (x1 - x0))
                val (palette, idx) = Quantize.refined(crop.toByteArray(), 16)
                val pal = (palette + List(maxOf(0, 16 - palette.size)) { intArrayOf(0, 0, 0) }).take(16).map { rgb565(it[0], it[1], it[2]) }
                val tok = Rle.tokens(idx, x1 - x0, y1 - y0)
                val hdr = Rle.header(x1 - x0, y1 - y0, 2, s16(x0 * 2), s16(y0 * 2), pal)
                if (imageBytes + hdr.size + tok.size > imageCap) {
                    val d = Msg('r').le16(s16(im.x)).le16(u16(im.y)).le16(u16(im.w)).le16(u16(im.h)).le16(rgb565(0xD0, 0xD0, 0xD0)).le16(0).u8(0).done()
                    size += put(listOf(Op(im.y, im.y + im.h, d)), part)
                    continue
                }
                imageBytes += hdr.size + tok.size
                size += hdr.size + tok.size
                part += Rle.messages(hdr, tok)
            }
            size += put(text.filter(inSlab), part, true)
            if (used + size > cap) break
            used += size
            out += part
            height = slabEnd
            slabTop = slabEnd
        }
        return (listOf(Msg('J').le16(u16(height)).done()) + out + listOf(byteArrayOf(ch('j')))) to height
    }
}
