package tools.fmc.companion.hub

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View
import android.webkit.CookieManager
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.Call
import okhttp3.OkHttpClient
import okhttp3.Request
import org.json.JSONArray
import tools.fmc.companion.hubkit.BrowserProto
import tools.fmc.companion.hubkit.Layout
import tools.fmc.companion.hubkit.PagePictures
import tools.fmc.companion.hubkit.PlainSearch
import tools.fmc.companion.hubkit.Reader
import tools.fmc.companion.hubkit.Rle
import tools.fmc.companion.hubkit.Url
import tools.fmc.companion.wire.Status
import tools.fmc.companion.wire.WireError
import java.nio.charset.Charset
import java.util.concurrent.TimeUnit
import kotlin.coroutines.resume

// The watch's Browser (cmf-watch-sdk sdk/examples/browser; iOS Browser.swift). Reader view: the page fetched here and
// its text pulled out (HubKit Reader; no scripts). Page view: the page in a WebView here (its cookies the Browser
// page's: a site signed in to there is signed in for the watch), a picture of it sent in 16-colour bands; taps,
// scrolling and typing come back. A video playing in it: its sound here, its frames to the watch for as long as it
// plays (no timer stops them; the app closing or the view changing does). Android draws a WebView that is in no
// window (software, the whole document), so page view works with the phone locked too, which iOS can't do.

object Browser : WatchService {
    override val app = "Browser"
    /** Browser page's state: what the watch's page comes from, loading, sending, how pictures are taken. */
    data class Live(val url: String? = null, val loading: Boolean = false, val sending: Boolean = false, val note: String = "")
    private val _live = MutableStateFlow(Live())
    val live: StateFlow<Live> = _live
    @Volatile var status: String? = null

    private val main = Dispatchers.Main.immediate
    private var current: String? = null
    private var title = ""
    private val history = mutableListOf<String>()
    private var links: List<String> = emptyList()
    /** 0 text, 1 page view (drawn for the sites it knows, else a picture), 2 a picture of the page. */
    private var mode = 0
    private var pageView: Boolean
        get() = mode != 0
        set(v) { mode = if (v) 1 else 0 }
    private var gen = 0
    private var picGen = 0
    private val jobs = mutableListOf<Job>()

    const val SIDE = 360.0
    private const val PICTURE = 233
    private const val FRAME = 155
    const val AGENT = "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

    /** The reader's pages and plain searches: memory only, cancelled when the Browser closes. */
    private val pages = OkHttpClient.Builder().cache(null).connectTimeout(15, TimeUnit.SECONDS).readTimeout(15, TimeUnit.SECONDS)
        .callTimeout(25, TimeUnit.SECONDS).build()

    private fun go(block: suspend () -> Unit) {
        val j = Hub.scope.launch(main) { block() }
        jobs += j
        j.invokeOnCompletion { Hub.scope.launch(main) { jobs.remove(j) } }
    }

    override fun receive(context: Context, m: ByteArray) {
        val ask = BrowserProto.parse(m) ?: return
        Hub.scope.launch(main) {
            when (ask) {
                is BrowserProto.Ask.Ready -> { history.clear(); pageView = false; go { sendRecent() } }
                is BrowserProto.Ask.Go -> { history.clear(); pageView = true; go { open(BrowserProto.url(ask.text), true) } }
                is BrowserProto.Ask.Recent -> recent.getOrNull(ask.i)?.let { r -> history.clear(); pageView = true; go { open(r.second, true) } }
                is BrowserProto.Ask.Link -> links.getOrNull(ask.i)?.let { u -> go { open(u, true) } }
                is BrowserProto.Ask.Back -> go { back() }
                is BrowserProto.Ask.View -> {
                    mode = ask.mode
                    if (ask.mode != 0) go { showPage() } else {
                        stopMedia()
                        val at = web?.url?.takeIf { Url.scheme(it).startsWith("http") } ?: current
                        if (at != null) go { open(at, at != current) }
                    }
                }
                is BrowserProto.Ask.Tap -> go { tap(ask.x, ask.y) }
                is BrowserProto.Ask.Scroll -> go { more(if (ask.d >= 0) 1 else -1) }
                is BrowserProto.Ask.Type -> go { type(ask.text) }
                is BrowserProto.Ask.Leave -> otherApp()
                is BrowserProto.Ask.Toggle -> go { js(BrowserProto.toggleScript) }
                is BrowserProto.Ask.Seek -> go { js(BrowserProto.seekScript(ask.dt)) }
                is BrowserProto.Ask.Remove -> {
                    val r = recent.toMutableList()
                    if (ask.i in r.indices) { r.removeAt(ask.i); saveRecent(r) }
                }
            }
        }
    }

    /** Another watch app talks, or the Browser closed: its sound and pictures stop, what was loading ends, and the
     *  WebView's cache is deleted (its cookies stay: sites signed in to stay signed in). */
    override fun otherApp() {
        Hub.scope.launch(main) {
            gen++; picGen++
            outbox.clear()
            stopMedia()
            pageView = false
            jobs.toList().forEach { it.cancel() }
            pages.dispatcher.cancelAll()
            loadWaiters.toList().forEach { it.complete(Unit) }
            loadWaiters.clear()
            web?.let { it.stopLoading(); it.clearCache(true) }
        }
    }

    private fun stopMedia() {
        picGen++
        web?.evaluateJavascript("document.querySelectorAll('video,audio').forEach(v => v.pause())", null)
    }

    // ---- the browser page view draws from (made the first time page view is used)

    private var web: WebView? = null
    private val density get() = Hub.context.resources.displayMetrics.density
    private var committed = true
    private val loadWaiters = mutableListOf<CompletableDeferred<Unit>>()

    @SuppressLint("SetJavaScriptEnabled")
    private fun host(): WebView {
        web?.let { return it }
        val w = WebView(Hub.context)
        w.settings.javaScriptEnabled = true
        w.settings.domStorageEnabled = true
        w.settings.mediaPlaybackRequiresUserGesture = false
        w.settings.userAgentString = AGENT
        CookieManager.getInstance().setAcceptCookie(true)
        CookieManager.getInstance().setAcceptThirdPartyCookies(w, true)
        w.setLayerType(View.LAYER_TYPE_SOFTWARE, null)
        w.webViewClient = object : WebViewClient() {
            override fun onPageStarted(view: WebView, url: String?, favicon: Bitmap?) {
                committed = true
                _live.value = _live.value.copy(url = url ?: _live.value.url, loading = true)
            }
            override fun onPageFinished(view: WebView, url: String?) { loaded(url) }
            override fun onReceivedError(view: WebView, request: WebResourceRequest, error: WebResourceError) {
                if (request.isForMainFrame) { committed = true; loaded(null) }
            }
        }
        size(w, SIDE)
        web = w
        return w
    }

    private fun size(w: WebView, cssH: Double) {
        val pw = (SIDE * density).toInt(); val ph = (cssH * density).toInt()
        w.measure(View.MeasureSpec.makeMeasureSpec(pw, View.MeasureSpec.EXACTLY), View.MeasureSpec.makeMeasureSpec(ph, View.MeasureSpec.EXACTLY))
        w.layout(0, 0, pw, ph)
    }

    private fun loaded(url: String?) {
        _live.value = _live.value.copy(url = url ?: web?.url ?: _live.value.url, loading = false)
        loadWaiters.toList().forEach { it.complete(Unit) }
        loadWaiters.clear()
    }

    private fun load(url: String) {
        committed = false
        _live.value = _live.value.copy(url = url, loading = true)
        host().loadUrl(url)
    }

    /** The page's answer to a script as text ("1" for a true 1), null for none or after 6 s. */
    private suspend fun js(s: String): String? {
        val w = web ?: return null
        val r = withTimeoutOrNull(6000) {
            suspendCancellableCoroutine<String?> { k -> w.evaluateJavascript(s) { v -> if (k.isActive) k.resume(v) } }
        } ?: return null
        if (r == "null" || r == "undefined") return null
        if (r.startsWith("\"")) return runCatching { JSONArray("[$r]").getString(0) }.getOrNull()
        return r.removeSuffix(".0")
    }

    // ---- sending: queued, 4 in flight, in order

    private val outbox = ArrayDeque<ByteArray>()
    private var pumping = false
    private var quiet = 0

    private fun send(msgs: List<ByteArray>) {
        outbox.addAll(msgs)
        if (pumping) return
        pumping = true
        Hub.scope.launch(main) { pump() }
    }

    private suspend fun drained() { while (pumping || outbox.isNotEmpty()) delay(10) }

    private suspend fun pump() {
        _live.value = _live.value.copy(sending = true)
        var wait = 20L; var tries = 0
        try {
            while (outbox.isNotEmpty()) {
                val batch = outbox.take(if (quiet > 0) 1 else 4)
                try {
                    val got = withContext(Dispatchers.Default) { Hub.sendWindow(app, batch) }
                    val ok = got.indexOfFirst { it != Status.OK.code }.let { if (it < 0) got.size else it }
                    if (outbox.size >= ok && (0 until ok).all { outbox[it] === batch[it] }) repeat(ok) { outbox.removeFirst() }
                    quiet = maxOf(quiet - ok, 0)
                    if (ok == batch.size) { wait = 20; tries = 0; continue }
                } catch (e: WireError.NoApp) {
                    outbox.clear(); return
                } catch (e: HubError) {
                    outbox.clear(); return
                } catch (e: Exception) {
                    status = e.message
                }
                quiet = 32
                tries++
                if (tries > 40) { status = "The watch stopped taking the page"; outbox.clear(); return }
                delay(wait)
                wait = minOf(wait * 2, 500)
            }
        } finally { pumping = false; _live.value = _live.value.copy(sending = false) }
    }

    private fun note(t: String) = send(listOf(BrowserProto.note(t)))

    // ---- reader view

    private class Fetched(val data: ByteArray, val url: String, val type: String, val charset: Charset?)

    private suspend fun get(url: String, timeout: Long = 20): Fetched? = withContext(Dispatchers.IO) {
        val req = Request.Builder().url(url).header("User-Agent", AGENT).header("Accept", "text/html,application/xhtml+xml").build()
        val call: Call = pages.newBuilder().callTimeout(timeout, TimeUnit.SECONDS).build().newCall(req)
        runCatching {
            call.execute().use { r ->
                if (!r.isSuccessful) return@use null
                val body = r.body ?: return@use null
                Fetched(body.bytes(), r.request.url.toString(), r.header("Content-Type") ?: "text/html", body.contentType()?.charset())
            }
        }.getOrNull()
    }

    private suspend fun open(url: String, push: Boolean) {
        gen++
        val g = gen
        val c = current
        if (push && c != null && c != url) history += c
        current = url
        _live.value = _live.value.copy(url = url)
        if (BrowserProto.isVideo(url)) {
            pageView = true
            send(listOf(BrowserProto.toPage))
            showPage(play = true)
            return
        }
        if (pageView) return showPage()
        if (BrowserProto.isGoogleSearch(url)) return google(url, g)
        note("Loading ${Url.host(url).ifEmpty { "the page" }}…")
        val f = get(url)
        if (g != gen) return
        if (f == null) { note("Couldn't load ${Url.host(url).ifEmpty { "the page" }}"); return }
        current = f.url
        if (!f.type.contains("html") && !f.type.contains("text")) { note("Not a page: open it in page view"); return }
        val html = String(f.data, f.charset ?: Charsets.UTF_8)
        val page = withContext(Dispatchers.Default) { Reader.parse(html, f.url) }
        if (g != gen) return
        links = page.links
        title = page.title.ifEmpty { Url.host(f.url).ifEmpty { "Page" } }
        page.title = title
        remember(title, f.url)
        if (page.blocks.isEmpty()) {
            pageView = true
            send(listOf(BrowserProto.toPage))
            showPage()
            return
        }
        send(Reader.messages(page))
    }

    /** Google's results need its scripts: the search in the WebView, its results read out of the page; nothing there:
     *  DuckDuckGo's plain page, then Wikipedia. */
    private suspend fun google(url: String, g: Int) {
        val q = Url.query(url, "q") ?: ""
        note("Searching Google…")
        load(url)
        waitLoad()
        if (g != gen) return
        val script = """
            (() => { const out = [];
              document.querySelectorAll('a h3, a [role=heading]').forEach(h => { const a = h.closest('a'); if (!a || !a.href) return;
                let s = ''; const box = a.closest('div.MjjYud, div[data-hveid], div.g');
                if (box) { const sn = box.querySelector('div[data-sncf], div.VwiC3b, div[style*="-webkit-line-clamp"]');
                  s = sn ? sn.innerText : box.innerText.replace(a.innerText, '').split('\n').map(x => x.trim()).filter(x => x.length > 40).join(' ').slice(0, 300); }
                out.push([h.innerText, a.href, s]); });
              return JSON.stringify(out); })()
            """.trimIndent()
        val rows = rowsOf(js(script))
        val page = BrowserProto.results(rows, q)
        if (g != gen) return
        if (page.blocks.isEmpty()) return plainSearch(q, g)
        links = page.links
        title = page.title
        send(Reader.messages(page))
    }

    private fun rowsOf(json: String?): List<List<String>> = runCatching {
        val a = JSONArray(json ?: "[]")
        (0 until a.length()).map { i -> a.getJSONArray(i).let { r -> (0 until r.length()).map { r.optString(it) } } }
    }.getOrDefault(emptyList())

    private suspend fun plainSearch(q: String, g: Int) {
        if (q.isEmpty()) return note("Nothing to search")
        note("Searching…")
        val tries = listOf<Triple<String, String, (ByteArray) -> List<List<String>>>>(
            Triple("DuckDuckGo", PlainSearch.duckduckgo(q)) { PlainSearch.parseDuckDuckGo(String(it)) },
            Triple("Wikipedia", PlainSearch.wikipedia(q)) { PlainSearch.parseWikipedia(it) },
        )
        for ((name, u, parse) in tries) {
            if (g != gen) return
            val d = get(u, 10)?.data ?: continue
            val rows = withContext(Dispatchers.Default) { parse(d) }
            if (g != gen) return
            val page = BrowserProto.results(rows, q)
            if (page.blocks.isEmpty()) continue
            page.title = "$q - $name"
            current = u
            links = page.links
            title = page.title
            send(Reader.messages(page))
            return
        }
        if (g == gen) note("Search failed: no results (check the phone's internet)")
    }

    private suspend fun back() {
        val w = web
        if (pageView && w != null && w.canGoBack()) {
            w.goBack()
            committed = false
            waitLoad()
            snapshot()
            return
        }
        val prev = history.removeLastOrNull()
        if (prev == null) {
            stopMedia()
            current = null
            send(listOf(BrowserProto.nothingBefore))
            sendRecent()
            return
        }
        open(prev, false)
    }

    // ---- recent pages (the phone only: four)

    private fun prefs() = Hub.context.getSharedPreferences("browser", Context.MODE_PRIVATE)
    val recent: List<Pair<String, String>>
        get() = runCatching {
            val a = JSONArray(prefs().getString("recent", "[]"))
            (0 until a.length()).map { a.getJSONArray(it).let { r -> r.getString(0) to r.getString(1) } }
        }.getOrDefault(emptyList())

    private fun saveRecent(r: List<Pair<String, String>>) =
        prefs().edit().putString("recent", JSONArray(r.map { JSONArray(listOf(it.first, it.second)) }).toString()).apply()

    private fun remember(title: String, url: String) {
        if (Url.host(url).endsWith("duckduckgo.com")) return
        val rest = recent.filter { Url.host(it.second) != Url.host(url) || Url.path(it.second) != Url.path(url) }
        saveRecent((listOf(title to url) + rest).take(4))
    }

    private fun sendRecent() = send(recent.mapIndexed { i, r -> BrowserProto.recent(i, r.first) })

    // ---- page view

    private suspend fun showPage(play: Boolean = false) {
        val w = host()
        val url = current ?: return
        if (w.url != url) {
            note("Loading the page…")
            load(url)
            waitLoad()
        }
        if (play) {
            for (i in 0 until 12) { if (js(BrowserProto.playScript) == "1") break; delay(500) }
            delay(2000)
            if (playing()) { picGen++; video(picGen); return }
        }
        snapshot()
    }

    /** Till the page's document is in (not every image and ad); ends early when the Browser closes. */
    private suspend fun waitLoad() {
        val g = gen
        delay(150)
        val w = web ?: return
        if (!(w.progress < 100 || !committed) || g != gen) return
        for (i in 0 until 100) { if (committed || g != gen) break; delay(100) }
        for (i in 0 until 60) { if (g != gen || js("document.readyState") != "loading") break; delay(100) }
        delay(150)
    }

    private val pics by lazy { PagePictures(SIDE, { js(it) }) { r, w -> capture(r, w) } }

    /** Part of the view (`rect`, page px within the view) as RGB `w` px wide; null when it came out blank. */
    private fun capture(rect: PagePictures.Rect, w: Int): Pair<ByteArray, Int>? {
        val v = web ?: return null
        val h = maxOf(1, Math.round(w * rect.h / rect.w).toInt())
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        c.drawColor(Color.WHITE)
        val k = w / (rect.w * density)
        c.scale(k.toFloat(), k.toFloat())
        c.translate((-(v.scrollX + rect.x * density)).toFloat(), (-(v.scrollY + rect.y * density)).toFloat())
        runCatching { v.draw(c) }
        val rgb = Pixels.bytes(bmp)
        bmp.recycle()
        if (blank(rgb)) { _live.value = _live.value.copy(note = "Pictures: the page came out blank"); return null }
        _live.value = _live.value.copy(note = "")
        return rgb to h
    }

    fun blank(rgb: ByteArray): Boolean {
        if (rgb.size < 3) return true
        val r = rgb[0].toInt() and 0xFF; val g = rgb[1].toInt() and 0xFF; val b = rgb[2].toInt() and 0xFF
        var i = 0
        while (i + 2 < rgb.size) {
            if (kotlin.math.abs((rgb[i].toInt() and 0xFF) - r) > 6 || kotlin.math.abs((rgb[i + 1].toInt() and 0xFF) - g) > 6 ||
                kotlin.math.abs((rgb[i + 2].toInt() and 0xFF) - b) > 6) return false
            i += 3 * 37
        }
        return true
    }

    /** Page view: the whole page laid out tall (12 screens at most), its images in, sent once. Google, YouTube,
     *  Wikipedia and Fandom are drawn on the watch from their layout; every other site as a picture of the page. */
    private suspend fun snapshot() {
        picGen++
        val g = picGen
        val w = web ?: return
        if (!pageView) return
        outbox.clear()
        pics.reset()
        send(listOf(BrowserProto.toPage))
        val full = js(BrowserProto.pageHeight)?.toDoubleOrNull() ?: SIDE
        val tall = minOf(maxOf(full, SIDE), SIDE * 12)
        size(w, tall)
        js("window.scrollTo(0, 0)")
        delay(150)
        js(PagePictures.openFolds)
        js(PagePictures.hideBanners)
        for (i in 0 until 15) { if ((js(BrowserProto.imagesPending(tall))?.toDoubleOrNull() ?: 0.0) <= 0) break; delay(100) }
        val url = w.url ?: current
        val known = BrowserProto.known(url)
        val layout = js(Layout.script(SIDE, tall))
        val rows = PagePictures.boxesOf(js(BrowserProto.pageBoxes))
        val t = js("document.title")
        if (t != null && url != null && Url.scheme(url).startsWith("http")) remember(t.ifEmpty { Url.host(url).ifEmpty { "Page" } }, url)
        val pw = PICTURE
        val got = capture(PagePictures.Rect(0.0, 0.0, SIDE, tall), pw)
        size(w, SIDE)
        if (g != picGen) return
        val ph = got?.second ?: maxOf(1, Math.round(pw * tall / SIDE).toInt())
        var drawn = known && mode == 1
        val rgb: ByteArray = when {
            got != null -> got.first
            layout != null -> { drawn = true; compose(layout, pw, ph) }
            else -> { mode = 0; (url ?: current)?.let { open(it, false) }; return }
        }
        if (g != picGen) return
        val always = got == null
        val logo = if (drawn) BrowserProto.logo(url) else null
        val (msgs, came) = withContext(Dispatchers.Default) {
            (if (drawn && layout != null) Layout.messages(layout, rgb, pw, ph, SIDE, tall, always = always, logo = logo) else null)
                ?: Rle.longPicture(rgb, pw, ph, 2)
        }
        if (g != picGen) return
        val k = 466 / SIDE
        val boxes = rows.mapNotNull { r ->
            if (r.size != 5 || (r[1] * k).toInt() >= came) null
            else BrowserProto.Box((r[0] * k).toInt(), (r[1] * k).toInt(), (r[2] * k).toInt(), (r[3] * k).toInt(), r[4].toInt())
        }
        send(msgs + listOf(BrowserProto.pageInfo(more = if (known) 0 else 4)) + BrowserProto.boxes(boxes))
        web?.url?.let { send(listOf(BrowserProto.label(it))) }
        if (playing()) { drained(); if (g == picGen) video(g) }
    }

    /** The page's picture made here when the WebView draws nothing: its colour, its images fetched (4 s, memory only). */
    private suspend fun compose(json: String, w: Int, h: Int): ByteArray {
        val k = w / SIDE
        val (_, sources) = Layout.images(json)
        val wanted = sources.filter { it.w >= 8 && it.h >= 8 && it.y * k < h }.take(40)
        val fetched = coroutineScope {
            wanted.map { s -> async(Dispatchers.IO) {
                withTimeoutOrNull(4000) { get(s.url, 4)?.data?.let { BitmapFactory.decodeByteArray(it, 0, it.size) } }
            } }.awaitAll()
        }
        val (r, g, b) = Layout.background(json)
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(out)
        c.drawColor(Color.rgb(r, g, b))
        val paint = Paint(Paint.FILTER_BITMAP_FLAG)
        for ((i, s) in wanted.withIndex()) {
            val img = fetched[i] ?: continue
            val rect = RectF((s.x * k).toFloat(), (s.y * k).toFloat(), ((s.x + s.w) * k).toFloat(), ((s.y + s.h) * k).toFloat())
            val f = maxOf(rect.width() / maxOf(img.width, 1), rect.height() / maxOf(img.height, 1))
            val dw = img.width * f; val dh = img.height * f
            c.save(); c.clipRect(rect)
            c.drawBitmap(img, null, RectF(rect.centerX() - dw / 2, rect.centerY() - dh / 2, rect.centerX() + dw / 2, rect.centerY() + dh / 2), paint)
            c.restore()
            img.recycle()
        }
        val rgb = Pixels.bytes(out)
        out.recycle()
        return rgb
    }

    private suspend fun more(dir: Int) {
        picGen++
        val g = picGen
        if (!pageView || web == null) return
        outbox.clear()
        if (!pics.more(dir) { m -> if (g == picGen) send(m) }) { send(listOf(BrowserProto.unchanged)); return }
        shown(g)
    }

    private fun shown(g: Int) {
        if (g != picGen) return
        web?.url?.let { send(listOf(BrowserProto.label(it))) }
        go {
            for (i in 0 until 14) {
                delay(1500)
                if (g != picGen) return@go
                val (m, left) = pics.late()
                if (g != picGen) return@go
                if (m.isNotEmpty()) send(m)
                if (left == 0) return@go
            }
        }
    }

    private suspend fun playing(): Boolean {
        val r = js("[...document.querySelectorAll('video')].some(v => !v.paused && !v.ended && v.readyState > 2 && !v.muted)")
        return r == "1" || r == "true"
    }

    private val grab = """
        (() => { const v = [...document.querySelectorAll('video')].find(v => !v.paused && !v.ended && v.readyState > 2);
          if (!v || !v.videoWidth) return null;
          const c = document.createElement('canvas'), w = 155, h = Math.round(155 * v.videoHeight / v.videoWidth);
          c.width = w; c.height = Math.min(h, 155);
          try { c.getContext('2d').drawImage(v, 0, 0, c.width, c.height); return c.toDataURL('image/jpeg', 0.6); }
          catch (e) { return null; } })()
        """.trimIndent()

    /** Frames for as long as the video plays and page view is open (its sound stays on the phone). */
    private suspend fun video(g: Int) {
        send(listOf(BrowserProto.video(true)))
        var n = 0
        var paused = false
        while (g == picGen && pageView) {
            if (n % 6 == 0) {
                val a = runCatching { JSONArray(js(BrowserProto.videoState) ?: "") }.getOrNull()
                if (a == null || a.length() < 6 || a.optInt(2) == 1) break
                paused = a.optInt(1) == 1
                if (n == 0) send(listOf(BrowserProto.videoTitle(a.optString(5))))
                send(listOf(BrowserProto.progress(a.optDouble(3, 0.0), a.optDouble(4, 0.0), paused)))
            }
            if (paused) { delay(400); n = 6; continue }
            var img: Bitmap? = null
            js(grab)?.takeIf { it.startsWith("data:") }?.substringAfter(',')?.let { b64 ->
                runCatching { android.util.Base64.decode(b64, android.util.Base64.DEFAULT) }.getOrNull()?.let { img = BitmapFactory.decodeByteArray(it, 0, it.size) }
            }
            val rgb = img?.let { Pixels.fit(it, FRAME).also { _ -> it.recycle() } }
                ?: capture(PagePictures.Rect(0.0, 0.0, SIDE, SIDE), FRAME)?.first
                ?: break
            if (g != picGen) break
            val msgs = withContext(Dispatchers.Default) { Rle.picture(rgb, FRAME, FRAME, 3) }
            if (g != picGen) break
            send(msgs)
            drained()
            n++
        }
        if (g != picGen) return
        send(listOf(BrowserProto.video(false)))
        snapshot()
    }

    private suspend fun tap(x: Int, y: Int) {
        val w = web
        if (!pageView || w == null) return
        val before = js(BrowserProto.pageState)
        val r = js(BrowserProto.tapScript(x, y + pics.tapTop, SIDE))
        if (r == "2") { send(listOf(BrowserProto.field)); return }
        var changed = false
        for (i in 0 until 20) {
            delay(200)
            if (w.progress < 100 || !committed) { waitLoad(); changed = true; break }
            if (js(BrowserProto.pageState) != before) { delay(600); waitLoad(); changed = true; break }
            if (playing()) break
        }
        if (playing()) { picGen++; video(picGen); return }
        val after = js(BrowserProto.pageState)
        if (!changed || after == before) { send(listOf(BrowserProto.unchanged)); return }
        val s = before?.split("|")?.firstOrNull()
        if (pics.active && s != null && w.url == s) {
            picGen++
            val g = picGen
            pics.section(pics.top) { m -> if (g == picGen) send(m) }
            shown(g)
            return
        }
        snapshot()
    }

    private suspend fun type(text: String) {
        if (web == null) return
        val s = JSONArray(listOf(text)).toString().removePrefix("[").removeSuffix("]")
        js("""
            (() => { const f = document.activeElement; if (!f) return;
              if (f.isContentEditable) f.textContent = $s; else f.value = $s;
              f.dispatchEvent(new Event('input', { bubbles: true })); f.dispatchEvent(new Event('change', { bubbles: true }));
              const k = { key: 'Enter', code: 'Enter', keyCode: 13, which: 13, bubbles: true };
              f.dispatchEvent(new KeyboardEvent('keydown', k)); f.dispatchEvent(new KeyboardEvent('keyup', k));
              if (f.form) { f.form.requestSubmit ? f.form.requestSubmit() : f.form.submit(); } })()
            """.trimIndent())
        delay(900)
        waitLoad()
        snapshot()
    }
}
