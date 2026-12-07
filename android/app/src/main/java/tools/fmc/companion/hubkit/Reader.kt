package tools.fmc.companion.hubkit

import java.net.URI
import java.net.URLDecoder
import java.net.URLEncoder

/** Address helpers (Swift's URL): host, path, a query value; absolute http(s) only. */
object Url {
    fun parse(s: String): URI? = runCatching { URI(s) }.getOrNull()
        ?: runCatching { URI(s.replace(" ", "%20").replace("|", "%7C").replace("\"", "%22")) }.getOrNull()
    fun host(u: String?) = u?.let { parse(it)?.host } ?: ""
    fun path(u: String?) = u?.let { parse(it)?.rawPath } ?: ""
    fun scheme(u: String?) = u?.let { parse(it)?.scheme?.lowercase() } ?: ""
    fun query(u: String?, name: String): String? {
        val q = u?.let { parse(it)?.rawQuery } ?: return null
        for (p in q.split("&")) {
            val k = p.substringBefore("=")
            if (dec(k) == name) return dec(p.substringAfter("=", ""))
        }
        return null
    }
    fun dec(s: String): String = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrDefault(s)
    fun enc(s: String): String = URLEncoder.encode(s, "UTF-8").replace("+", "%20")
    fun build(base: String, vararg q: Pair<String, String>) = base + "?" + q.joinToString("&") { "${enc(it.first)}=${enc(it.second)}" }
}

/** CMFX iOS HubKit Reader.swift: a page's reading text pulled out of its HTML, as blocks the watch lays out (page.rs). */
object Reader {
    const val heading = 0; const val para = 1; const val link = 2; const val item = 3; const val more = 4

    data class Block(var kind: Int, var link: Int?, val text: String)
    data class Page(var title: String, val blocks: List<Block>, val links: List<String>)

    private val skipped = setOf("script", "style", "noscript", "svg", "template", "iframe", "head", "nav", "footer", "aside", "form",
        "button", "select", "canvas", "object")
    private val blockish = setOf("p", "div", "h1", "h2", "h3", "h4", "h5", "h6", "li", "br", "section", "article", "tr", "td", "th",
        "blockquote", "pre", "ul", "ol", "dt", "dd", "header", "main", "table", "figcaption", "hr", "body", "dl", "summary")
    private const val maxText = 10_000; private const val maxBlocks = 200; private const val maxLinks = 250

    fun parse(html: String, base: String): Page {
        val b = html
        var title = StringBuilder()
        val blocks = mutableListOf<Block>()
        val links = mutableListOf<String>()
        var text = StringBuilder()
        var anchor: Pair<String?, StringBuilder>? = null
        var inBlock = mutableListOf<Pair<String, String>>()
        fun index(u: String): Int? {
            val k = links.indexOf(u)
            if (k >= 0) return k
            if (links.size >= maxLinks) return null
            links += u
            return links.size - 1
        }
        var skip: Pair<String, Int>? = null
        var heading = 0; var items = 0; var total = 0
        var inTitle = false

        fun flush() {
            val t = collapse(text.toString())
            text = StringBuilder()
            try {
                if (blocks.size >= maxBlocks || total >= maxText) return
                val kind = if (heading > 0) Reader.heading else if (items > 0) item else para
                val named = inBlock.filter { it.second.length >= 2 }
                if (named.size == 1 && named[0].second.length * 5 >= t.length * 4) {
                    val i = index(named[0].first)
                    if (i != null) {
                        blocks += Block(link, i, named[0].second)
                        total += named[0].second.toByteArray().size
                        return
                    }
                }
                if (t.isNotEmpty()) { blocks += Block(kind, null, t); total += t.toByteArray().size }
                if (named.size > 2) return
                for ((u, s) in named) {
                    if (blocks.size >= maxBlocks) break
                    val i = index(u) ?: continue
                    if (blocks.lastOrNull()?.link == i) continue
                    blocks += Block(link, i, s)
                    total += s.toByteArray().size
                }
            } finally { inBlock = mutableListOf() }
        }

        var i = 0
        while (i < b.length) {
            if (b[i] == '<') {
                if (b.startsWith("<!--", i)) {
                    val e = b.indexOf("-->", i + 4)
                    i = if (e < 0) b.length else e + 3
                    continue
                }
                val end = b.indexOf('>', i)
                if (end < 0) break
                val tag = Tag(b.substring(i + 1, end))
                i = end + 1
                if (tag.name.isEmpty()) continue
                if (tag.name == "title") { inTitle = !tag.closing; continue }
                val s = skip
                if (s != null) {
                    if (tag.name == s.first && !tag.selfClosing) {
                        val d = s.second + if (tag.closing) -1 else 1
                        skip = if (d == 0) null else s.first to d
                    }
                    continue
                }
                if (tag.name in skipped && !tag.closing && !tag.selfClosing && tag.name !in listOf("br", "hr")) {
                    skip = tag.name to 1
                    continue
                }
                if (tag.name in blockish) {
                    flush()
                    if (tag.name in listOf("h1", "h2", "h3")) heading = maxOf(0, heading + if (tag.closing) -1 else 1)
                    if (tag.name == "li") items = maxOf(0, items + if (tag.closing) -1 else 1)
                    continue
                }
                if (tag.name == "a") {
                    if (tag.closing) {
                        anchor?.let { a -> a.first?.let { inBlock += it to collapse(a.second.toString()) } }
                        anchor = null
                    } else anchor = tag.href?.let { target(it, base) } to StringBuilder()
                }
                continue
            }
            val j = b.indexOf('<', i).let { if (it < 0) b.length else it }
            val s = entities(b.substring(i, j))
            i = j
            if (inTitle) { title.append(s); continue }
            if (skip != null) continue
            text.append(s)
            anchor?.second?.append(s)
        }
        flush()
        return Page(collapse(title.toString()), tidy(blocks), links)
    }

    fun tidy(blocks: List<Block>): List<Block> {
        val out = mutableListOf<Block>()
        var lastLink: Int? = null
        for (b0 in blocks) {
            val b = b0.copy()
            if (b.kind == link && b.link != null) {
                if (b.link == lastLink) {
                    if (!b.text.contains(" ") && b.text.contains(".")) continue
                    b.kind = para; b.link = null
                } else lastLink = b.link
            } else if (b.kind != para) lastLink = null
            out += b
        }
        return out
    }

    fun target(href: String, base: String): String? {
        val h = entities(href).trim(' ')
        val l = h.lowercase()
        if (h.isEmpty() || h.startsWith("#") || l.startsWith("javascript:") || l.startsWith("mailto:")) return null
        val u = runCatching { Url.parse(base)!!.resolve(Url.parse(h)!!) }.getOrNull() ?: return null
        if ((u.scheme?.lowercase() ?: "") !in listOf("http", "https")) return null
        val s = u.toString()
        if (u.host?.endsWith("duckduckgo.com") == true) {
            if (u.rawPath?.startsWith("/y.js") == true) return null
            if (u.rawPath == "/l" || u.rawPath?.startsWith("/l/") == true) Url.query(s, "uddg")?.let { t -> if (Url.parse(t) != null) return t }
        }
        return s
    }

    class Tag(raw: String) {
        var name = ""; var closing = false; var selfClosing = false; var href: String? = null
        init {
            var s = raw
            if (s.startsWith("/")) { closing = true; s = s.drop(1) }
            if (s.endsWith("/")) selfClosing = true
            name = s.takeWhile { it.isLetterOrDigit() }.lowercase()
            if (name == "a" && !closing) {
                val r = s.indexOf("href", ignoreCase = true)
                if (r >= 0) run {
                    var rest = s.substring(r + 4).trimStart(' ')
                    if (!rest.startsWith("=")) return@run
                    rest = rest.drop(1).trimStart(' ')
                    val q = rest.firstOrNull()
                    href = if (q == '"' || q == '\'') rest.drop(1).takeWhile { it != q } else rest.takeWhile { it != ' ' && it != '>' }
                }
            }
        }
    }

    fun collapse(s: String) = s.split(Regex("\\s+")).filter { it.isNotEmpty() }.joinToString(" ")

    private val named = mapOf("amp" to "&", "lt" to "<", "gt" to ">", "quot" to "\"", "apos" to "'", "nbsp" to " ", "mdash" to "—",
        "ndash" to "–", "hellip" to "…", "rsquo" to "’", "lsquo" to "‘", "rdquo" to "”", "ldquo" to "“", "copy" to "©",
        "middot" to "·", "bull" to "•")

    fun entities(s: String): String {
        if (!s.contains('&')) return s
        val out = StringBuilder()
        var i = 0
        while (i < s.length) {
            if (s[i] == '&') {
                val semi = s.indexOf(';', i).takeIf { it in (i + 1)..(i + 12) }
                if (semi != null) {
                    val body = s.substring(i + 1, semi)
                    val rep = when {
                        body.startsWith("#x") || body.startsWith("#X") -> body.drop(2).toIntOrNull(16)?.let(::cp)
                        body.startsWith("#") -> body.drop(1).toIntOrNull()?.let(::cp)
                        else -> named[body]
                    }
                    if (rep != null) { out.append(rep); i = semi + 1; continue }
                }
            }
            out.append(s[i]); i++
        }
        return out.toString()
    }

    private fun cp(v: Int) = if (Character.isValidCodePoint(v) && v !in 0xD800..0xDFFF) String(Character.toChars(v)) else null

    fun messages(p: Page): List<ByteArray> {
        val out = mutableListOf(byteArrayOf(ch('N')) + utf8(p.title, 80))
        for (bl in p.blocks) for ((k, piece) in pieces(bl.text, 120).withIndex()) {
            out += bytes('t'.code, if (k == 0) bl.kind else more, bl.link?.let { minOf(it, 254) } ?: 255) + piece.toByteArray()
        }
        out += byteArrayOf(ch('F'))
        return out
    }

    fun pieces(s: String, n: Int): List<String> {
        val out = mutableListOf<String>()
        var rest = s
        while (rest.isNotEmpty()) {
            if (rest.toByteArray().size <= n) { out += rest; break }
            var cut = 0; var bytes = 0
            var i = 0
            while (i < rest.length) {
                val c = rest.codePointAt(i); val len = Character.charCount(c)
                val w = String(Character.toChars(c)).toByteArray().size
                if (bytes + w > n) break
                bytes += w; i += len; cut = i
            }
            val sp = rest.substring(0, cut).lastIndexOf(' ')
            if (sp > 0) cut = sp + 1
            out += rest.substring(0, cut).trim(' ')
            rest = rest.substring(cut)
        }
        return out
    }
}

/** The Browser's protocol beyond the page (cmf-watch-sdk sdk/examples/browser/src/ui.rs; iOS Reader.swift). */
object BrowserProto {
    fun note(t: String) = byteArrayOf(ch('!')) + utf8(t, 78)
    fun recent(i: Int, title: String) = bytes('H'.code, i) + utf8(title, 46)
    val nothingBefore = byteArrayOf(ch('Z'))
    val field = byteArrayOf(ch('K'))

    fun label(u: String): ByteArray {
        val host = Url.host(u)
        val q = if (host.contains("google.")) Url.query(u, "q") else null
        var t = q ?: host
        for (p in listOf("www.", "m.")) if (t == host && t.startsWith(p)) t = t.drop(p.length)
        return byteArrayOf(ch('b')) + utf8(t, 64)
    }
    fun video(on: Boolean) = bytes('M'.code, if (on) 1 else 0)

    fun imagesPending(h: Double) = """
        (() => { let n = 0; for (const i of document.images) {
            if (i.loading == 'lazy') i.loading = 'eager';
            const ds = i.dataset && (i.dataset.src || i.dataset.lazySrc); if (ds && !i.src) i.src = ds;
            const r = i.getBoundingClientRect();
            if (r.width > 1 && r.top < $h && !(i.complete && i.naturalWidth > 0)) n++; }
          return n; })()
        """.trimIndent()

    fun videoTitle(t: String) = byteArrayOf(ch('U')) + utf8(t, 80)

    fun progress(cur: Double, dur: Double, paused: Boolean): ByteArray {
        fun c(v: Double) = (if (v.isFinite()) v.toInt() else 0).coerceIn(0, 0xFFFF)
        return Msg('u').le16(c(cur)).le16(c(dur)).u8(if (paused) 1 else 0).done()
    }

    val videoState = """
        (() => { const v = [...document.querySelectorAll('video')].find(v => v.readyState > 0) || document.querySelector('video');
          if (!v) return JSON.stringify([0]);
          const ad = !!document.querySelector('.ad-showing, .ad-interrupting');
          const skip = !!document.querySelector('.ytp-ad-skip-button, .ytp-ad-skip-button-modern, .ytp-skip-ad-button, [id^=skip-button] button');
          return JSON.stringify([1, v.paused ? 1 : 0, v.ended ? 1 : 0, v.currentTime || 0, isFinite(v.duration) ? v.duration : 0,
            (document.title || '').replace(/ - YouTube$/, ''), ad ? 1 : 0, skip ? 1 : 0]); })()
        """.trimIndent()

    val toggleScript = """
        (() => { const sk = document.querySelector('.ytp-ad-skip-button, .ytp-ad-skip-button-modern, .ytp-skip-ad-button, [id^=skip-button] button');
          if (sk) { sk.click(); return 3; } const v = [...document.querySelectorAll('video')].find(v => v.readyState > 0) || document.querySelector('video');
          if (!v) return 0; if (v.paused) { v.play(); return 1; } v.pause(); return 2; })()
        """.trimIndent()

    fun seekScript(dt: Int) = """
        (() => { const v = [...document.querySelectorAll('video')].find(v => v.readyState > 0); if (!v) return 0;
          v.currentTime = Math.max(0, v.currentTime + $dt); return 1; })()
        """.trimIndent()

    val toPage = byteArrayOf(ch('G'))

    fun pageInfo(scroll: Int = 0, more: Int) = Msg('y').le16(scroll.coerceIn(0, 0xFFFF)).u8(more).done()

    fun logo(u: String?): Int? {
        val h = Url.host(u).lowercase()
        return when {
            h.contains("google.") -> 0
            h.endsWith("youtube.com") || h.endsWith("youtu.be") -> 1
            h.endsWith("wikipedia.org") -> 2
            h.endsWith("fandom.com") -> 3
            else -> null
        }
    }

    fun known(u: String?) = logo(u) != null

    fun isVideo(u: String): Boolean {
        val h = Url.host(u).lowercase(); val p = Url.path(u).lowercase()
        if (h == "youtu.be") return true
        if (listOf(".mp4", ".webm", ".mov", ".m4v", ".m3u8").any { p.endsWith(it) }) return true
        if (h.endsWith("youtube.com")) return p.startsWith("/watch") || p.startsWith("/shorts/") || p.startsWith("/live/")
        if (h.endsWith("instagram.com")) return p.startsWith("/reel") || p.startsWith("/p/") || p.startsWith("/tv/")
        return false
    }

    val playScript = """
        (() => { const b = document.querySelector('.ytp-large-play-button, .ytmCuedOverlayPlayButton, button[aria-label="Play"]');
          if (b && b.offsetParent !== null) b.click();
          const v = document.querySelector('video'); if (!v) return 0;
          v.muted = false; if (v.paused) v.play(); return 1; })()
        """.trimIndent()

    val unchanged = byteArrayOf(ch('Y'))

    val pageBoxes = """
        (() => { document.querySelectorAll('details:not([open])').forEach(d => d.open = true);
          const out = [];
          document.querySelectorAll('a[href], button, input, textarea, select, [role=button], [onclick], summary').forEach(e => {
            const r = e.getBoundingClientRect(); if (r.width < 4 || r.height < 4) return;
            const st = getComputedStyle(e); if (st.visibility == 'hidden' || st.display == 'none') return;
            const t = e.tagName.toLowerCase(), ty = (e.type || '').toLowerCase();
            const k = (t == 'textarea' || (t == 'input' && !['button','submit','checkbox','radio','image','reset','hidden'].includes(ty))) ? 1 : (t == 'a' ? 0 : 2);
            out.push([r.left + scrollX, r.top + scrollY, r.width, r.height, k]); });
          out.sort((a, b) => a[1] - b[1]);
          return JSON.stringify(out.slice(0, 400)); })()
        """.trimIndent()

    val pageHeight = """
        (() => { document.querySelectorAll('details:not([open])').forEach(d => d.open = true);
          return Math.max(document.documentElement.scrollHeight, document.body ? document.body.scrollHeight : 0); })()
        """.trimIndent()

    fun tapScript(x: Int, y: Int, side: Double): String {
        val k = side / 466
        val px = x * k; val py = y * k
        return """
            (() => { window.scrollTo(0, Math.max(0, $py - innerHeight / 2));
              const e = document.elementFromPoint($px, $py - scrollY); if (!e) return 0;
              const f = e.closest('input,textarea,[contenteditable="true"]');
              if (f && !['button','submit','checkbox','radio','image','reset'].includes((f.type||'').toLowerCase())) { f.focus(); return 2; }
              const v = e.closest('video') || (e.closest('div,figure') || document.body).querySelector('video');
              if (v && v.paused && v.getBoundingClientRect().height > 20) { v.muted = false; v.play(); }
              e.click(); return 1; })()
            """.trimIndent()
    }

    const val pageState = "location.href + '|' + document.documentElement.scrollHeight + '|' + (document.body ? document.body.innerText.length : 0)"

    data class Box(val x: Int, val y: Int, val w: Int, val h: Int, val kind: Int)

    fun boxes(b0: List<Box>): List<ByteArray> {
        val b = b0.take(160)
        val out = mutableListOf(bytes('A'.code, b.size))
        for (start in b.indices step 12) {
            val m = Msg('a').u8(start)
            for (r in b.subList(start, minOf(start + 12, b.size))) {
                for (v in listOf(r.x, r.y, r.w, r.h)) m.le16(v.coerceIn(-32768, 32767))
                m.u8(r.kind)
            }
            out += m.done()
        }
        return out
    }

    sealed interface Ask {
        data object Ready : Ask
        data class Go(val text: String) : Ask
        data class Recent(val i: Int) : Ask
        data class Link(val i: Int) : Ask
        data object Back : Ask
        data class View(val mode: Int) : Ask
        data class Tap(val x: Int, val y: Int) : Ask
        data class Scroll(val d: Int) : Ask
        data class Type(val text: String) : Ask
        data object Leave : Ask
        data object Toggle : Ask
        data class Seek(val dt: Int) : Ask
        data class Remove(val i: Int) : Ask
    }

    fun parse(m: ByteArray): Ask? {
        if (m.isEmpty()) return null
        val n = m.size
        return when (m[0].toInt().toChar()) {
            'R' -> if (n == 1) Ask.Ready else null
            'Q' -> if (n >= 2) Ask.Go(m.text(1)) else null
            'O' -> if (n == 2) Ask.Recent(m.u8(1)) else null
            'L' -> if (n == 2) Ask.Link(m.u8(1)) else null
            'B' -> if (n == 1) Ask.Back else null
            'V' -> if (n == 2) Ask.View(minOf(m.u8(1), 2)) else null
            'D' -> if (n == 2) Ask.Remove(m.u8(1)) else null
            'T' -> if (n == 5) Ask.Tap(m.u16(1), m.u16(3)) else null
            'S' -> if (n == 3) Ask.Scroll(m.u16(1).toShort().toInt()) else null
            'W' -> if (n >= 1) Ask.Type(m.text(1)) else null
            'X' -> if (n == 1) Ask.Leave else null
            'P' -> if (n == 1) Ask.Toggle else null
            'k' -> if (n == 3) Ask.Seek(m.u16(1).toShort().toInt()) else null
            else -> null
        }
    }

    /** Typed words: an address (a dot and no spaces, or a scheme) or a Google search. */
    fun url(typed: String): String {
        val t = typed.trim(' ')
        val l = t.lowercase()
        if ((l.startsWith("http://") || l.startsWith("https://")) && Url.parse(t) != null) return t
        if (!t.contains(' ') && t.contains('.')) {
            val u = "https://$t"
            if (Url.parse(u)?.host?.contains('.') == true) return u
        }
        return Url.build("https://www.google.com/search", "q" to t, "udm" to "14")
    }

    fun fallback(google: String): String? = Url.query(google, "q")?.let { Url.build("https://html.duckduckgo.com/html/", "q" to it) }

    fun isGoogleSearch(u: String) = Url.host(u).contains("google.") && Url.path(u) == "/search"

    fun results(rows: List<List<String>>, query: String): Reader.Page {
        val blocks = mutableListOf<Reader.Block>()
        val links = mutableListOf<String>()
        for (r in rows) {
            if (r.size < 2) continue
            val u = r[1]
            if (Url.scheme(u) !in listOf("http", "https") || u in links || r[0].isBlank()) continue
            links += u
            blocks += Reader.Block(Reader.link, links.size - 1, Reader.collapse(r[0]))
            if (r.size >= 3 && r[2].isNotEmpty()) blocks += Reader.Block(Reader.para, null, Reader.collapse(r[2]))
        }
        return Reader.Page("$query - Google", blocks, links)
    }
}

/** Web search without a browser (iOS PlainSearch.swift): DuckDuckGo's HTML page, then Wikipedia's search. */
object PlainSearch {
    fun duckduckgo(q: String) = Url.build("https://html.duckduckgo.com/html/", "q" to q)
    fun wikipedia(q: String, lang: String = "en") =
        Url.build("https://$lang.wikipedia.org/w/api.php", "action" to "opensearch", "search" to q, "limit" to "10", "format" to "json")

    fun parseDuckDuckGo(html: String): List<List<String>> {
        val titles = matches("<a[^>]*class=\"result__a\"[^>]*href=\"([^\"]+)\"[^>]*>(.*?)</a>", html)
        val snippets = matches("class=\"result__snippet\"[^>]*>(.*?)</(?:a|div|td)>", html).map { text(it[0]) }
        return titles.mapIndexedNotNull { i, t -> ddgTarget(decode(t[0]))?.let { listOf(text(t[1]), it, snippets.getOrElse(i) { "" }) } }
    }

    fun ddgTarget(href: String): String? {
        val h = if (href.startsWith("//")) "https:$href" else href
        val u = Url.parse(h) ?: return null
        if (u.host?.endsWith("duckduckgo.com") == true) {
            if (u.rawPath != "/l/") return null
            return Url.query(h, "uddg")
        }
        return if (h.startsWith("http")) h else null
    }

    fun parseWikipedia(json: ByteArray): List<List<String>> = runCatching {
        val a = org.json.JSONArray(String(json))
        if (a.length() < 4) return emptyList()
        val titles = a.getJSONArray(1); val descs = a.optJSONArray(2); val urls = a.getJSONArray(3)
        (0 until titles.length()).mapNotNull { i ->
            if (i < urls.length()) listOf(titles.getString(i) + " - Wikipedia", urls.getString(i), descs?.optString(i) ?: "") else null
        }
    }.getOrDefault(emptyList())

    private fun matches(p: String, s: String): List<List<String>> =
        Regex(p, setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE)).findAll(s).map { m -> m.groupValues.drop(1) }.toList()

    fun text(html: String) = decode(html.replace(Regex("<[^>]+>"), "")).replace(Regex("\\s+"), " ").trim(' ')

    fun decode(s: String): String {
        if (!s.contains('&')) return s
        var out = s
        for ((k, v) in listOf("&quot;" to "\"", "&#39;" to "'", "&#x27;" to "'", "&apos;" to "'", "&lt;" to "<", "&gt;" to ">",
            "&nbsp;" to " ", "&#183;" to "·", "&middot;" to "·")) out = out.replace(k, v)
        out = Regex("&#(x?)([0-9a-fA-F]+);").replace(out) { m ->
            val n = m.groupValues[2].toIntOrNull(if (m.groupValues[1].isEmpty()) 10 else 16)
            if (n != null && Character.isValidCodePoint(n)) String(Character.toChars(n)) else m.value
        }
        return out.replace("&amp;", "&")
    }
}
