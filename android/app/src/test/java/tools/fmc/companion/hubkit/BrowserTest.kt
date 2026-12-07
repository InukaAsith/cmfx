package tools.fmc.companion.hubkit

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** CMFX iOS HubKit's Browser checks (Checks.swift reader / browser proto; HubKitTests.swift) for the Kotlin port. */
class BrowserTest {
    private fun hex(d: ByteArray) = d.joinToString("") { "%02x".format(it) }

    @Test fun reader() {
        val html = """
            <html><head><title>Test &amp; page</title><script>var x="<p>no</p>";</script></head><body>
            <nav><a href="/x">Menu</a></nav><h1>Big news</h1>
            <p>Hello <b>world</b>, see <a href="/more">the details</a> here.</p>
            <p><a href="https://example.org/one">Only a link</a></p><ul><li>First</li><li>Second &#x2013; two</li></ul>
            <!-- <p>hidden</p> --><a href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fexample.com%2Fa&amp;rut=x">Result</a>
            </body></html>
            """.trimIndent()
        val rp = Reader.parse(html, "https://news.test/today")
        assertEquals("Test & page", rp.title)
        assertEquals(listOf(
            Reader.Block(Reader.heading, null, "Big news"), Reader.Block(Reader.para, null, "Hello world, see the details here."),
            Reader.Block(Reader.link, 0, "the details"), Reader.Block(Reader.link, 1, "Only a link"),
            Reader.Block(Reader.item, null, "First"), Reader.Block(Reader.item, null, "Second – two"), Reader.Block(Reader.link, 2, "Result"),
        ), rp.blocks)
        assertEquals(listOf("https://news.test/more", "https://example.org/one", "https://example.com/a"), rp.links)
        val long = "word ".repeat(60)
        val rm = Reader.messages(Reader.Page("T", listOf(Reader.Block(Reader.para, null, long)), emptyList()))
        assertEquals("NT", String(rm.first())); assertEquals("F", String(rm.last()))
        assertEquals(5, rm.size)
        assertTrue(rm.drop(1).dropLast(1).all { it.size <= 123 } && rm[2][1].toInt() == Reader.more)
    }

    @Test fun proto() {
        assertEquals(BrowserProto.Ask.Tap(272, 32), BrowserProto.parse(bytes('T'.code, 0x10, 0x01, 0x20, 0)))
        assertEquals(BrowserProto.Ask.Scroll(-120), BrowserProto.parse(bytes('S'.code, 0x88, 0xFF)))
        assertEquals("https://example.com", BrowserProto.url("example.com"))
        assertEquals(listOf("4101", "61000a00feff1e00140001"), BrowserProto.boxes(listOf(BrowserProto.Box(10, -2, 30, 20, 1))).map(::hex))
        assertTrue(BrowserProto.isVideo("https://m.youtube.com/watch?v=x"))
        assertTrue(BrowserProto.isVideo("https://www.instagram.com/reel/abc/"))
        assertFalse(BrowserProto.isVideo("https://www.youtube.com/"))
        assertEquals(BrowserProto.Ask.Seek(-10), BrowserProto.parse(bytes(107, 246, 255)))
        assertEquals(BrowserProto.Ask.Toggle, BrowserProto.parse(bytes(80)))
        assertEquals("754600" + "2c0101", hex(BrowserProto.progress(70.0, 300.0, true)))
        assertEquals("www.google.com", Url.host(BrowserProto.url("cmf watch")))
        assertEquals("https://html.duckduckgo.com/html/?q=cmf%20watch", BrowserProto.fallback(BrowserProto.url("cmf watch")))
        assertEquals(2, BrowserProto.results(listOf(listOf("A", "https://a.test/", "about a"), listOf("A", "https://a.test/"), listOf("", "https://b.test/")), "q").blocks.size)
        assertEquals(BrowserProto.Ask.View(0), BrowserProto.parse(bytes(0x56, 0)))
        assertEquals(BrowserProto.Ask.View(2), BrowserProto.parse(bytes(0x56, 2)))
        assertEquals(BrowserProto.Ask.Remove(3), BrowserProto.parse(bytes(0x44, 3)))
        assertEquals("79000004", hex(BrowserProto.pageInfo(more = 4)))
        assertTrue(BrowserProto.known("https://en.m.wikipedia.org/wiki/Colombo"))
        assertTrue(BrowserProto.known("https://www.google.com/search?q=x"))
        assertTrue(BrowserProto.known("https://starwars.fandom.com/wiki/Yoda"))
        assertTrue(BrowserProto.known("https://m.youtube.com/"))
        assertFalse(BrowserProto.known("https://example.com/"))
    }

    @Test fun layoutAndSearch() {
        val json = """{"bg":[1,2,3],"boxes":[],"frames":[],"texts":[],"imgs":[[0,0,10,10]],"srcs":[[0,0,10,10,"https://a/b.png"]],"canvas":0,"img":100,"video":0,"chars":0}"""
        val (boxes, srcs) = Layout.images(json)
        assertTrue(boxes.size == 1 && srcs.size == 1 && srcs[0].url == "https://a/b.png")
        assertEquals(Triple(1, 2, 3), Layout.background(json))
        assertNull(Layout.messages(json, ByteArray(30 * 30 * 3), 30, 30, 360.0, 360.0))
        val drawn = Layout.messages(json, ByteArray(30 * 30 * 3), 30, 30, 360.0, 360.0, always = true)!!
        assertEquals('J'.code, drawn.first.first()[0].toInt()); assertEquals('j'.code, drawn.first.last()[0].toInt())
        val ddg = """<a rel="nofollow" class="result__a" href="//duckduckgo.com/l/?uddg=https%3A%2F%2Fexample.com%2Fa&amp;rut=x">Ex &amp; <b>ample</b></a><a class="result__snippet" href="x">Snip &#39;it&#39;</a>"""
        assertEquals(listOf(listOf("Ex & ample", "https://example.com/a", "Snip 'it'")), PlainSearch.parseDuckDuckGo(ddg))
        val wiki = """["colombo",["Colombo"],[""],["https://en.wikipedia.org/wiki/Colombo"]]""".toByteArray()
        assertEquals(listOf(listOf("Colombo - Wikipedia", "https://en.wikipedia.org/wiki/Colombo", "")), PlainSearch.parseWikipedia(wiki))
    }
}
