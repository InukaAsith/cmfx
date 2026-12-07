package tools.fmc.companion.hubkit

import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/** CMFX iOS HubKit's checks (Checks.swift) against the same vectors (the Python hosts' bytes), for the Kotlin port. */
class HubKitTest {
    private val v = JSONObject(File(System.getProperty("vectors"), "hubkit.json").readText())
    private fun hex(d: ByteArray) = d.joinToString("") { "%02x".format(it) }
    private fun ints(a: JSONArray) = IntArray(a.length()) { a.getInt(it) }
    private fun strings(a: JSONArray) = (0 until a.length()).map { a.getString(it) }

    @Test fun rle() {
        for (k in listOf("tokens", "long")) {
            val t = v.getJSONObject(k)
            val px = ints(t.getJSONArray("px")).map { it.toByte() }.toByteArray()
            assertEquals(t.getString("out"), hex(Rle.tokens(px, t.getInt("w"), t.getInt("h"))), k)
        }
        val c = v.getJSONArray("rgb565")
        for (i in 0 until c.length()) { val a = c.getJSONArray(i); assertEquals(a.getInt(3), rgb565(a.getInt(0), a.getInt(1), a.getInt(2))) }
        assertEquals(v.getString("header"), hex(Rle.header(152, 152, palette = (0 until 16).map { it * 0x1111 })))
        val msgs = Rle.messages(byteArrayOf(ch('I')), ByteArray(300) { 7 })
        assertEquals(listOf(1, 128, 128, 50, 1), msgs.map { it.size })
    }

    @Test fun spotify() {
        assertEquals(v.getString("now"), hex(SpotifyProto.now(3, 83, 215, 60, "Midnight City é", "M83", "iPhone")))
        val rows = SpotifyProto.list('P', listOf(SpotifyProto.Row("Chill", "42 songs", true), SpotifyProto.Row("Gym", "2 songs", false)))
        assertEquals(strings(v.getJSONArray("list")).joinToString(","), rows.joinToString(",") { hex(it) })
        assertEquals(SpotifyProto.Ask.Pick('T', 3), SpotifyProto.parse(byteArrayOf(ch('p'), ch('T'), 3)))
        assertEquals(SpotifyProto.Ask.Search("midnight"), SpotifyProto.parse("smidnight".toByteArray()))
    }

    @Test fun gemini() {
        val g = GeminiProto.Streamer()
        val out = g.feed("**Hello** there ") + g.feed("world 🌍.")
        val text = out.filter { it[0] == ch('T') }.joinToString("") { String(it, 1, it.size - 1) }
        assertTrue(out.first().contentEquals(bytes('A'.code, 0, 0)))
        assertEquals("Hello there world .", text)
    }

    @Test fun chats() {
        val rows = ChatsProto.list(listOf(ChatsProto.Row(1, name = "+ New note", preview = "Write one on the watch"),
            ChatsProto.Row(7, unread = true, name = "Priya Perera", preview = "Lunch on Friday?")))
        assertEquals("4c02," + hex(bytes(0x43, 0, 1, 0, 10) + "+ New note".toByteArray() + bytes(22) + "Write one on the watch".toByteArray()) +
            "," + hex(bytes(0x43, 1, 7, 1, 12) + "Priya Perera".toByteArray() + bytes(16) + "Lunch on Friday?".toByteArray()),
            rows.joinToString(",") { hex(it) })
        assertEquals(":) hi (y)", Emoji.text("😀 hi 👍🏽"))
        assertEquals(listOf("one two", "three"), ChatsProto.chunks("one two three", 8))
    }

    @Test fun quantize() {
        val (pal, idx) = Quantize.medianCut(bytes(255, 0, 0, 250, 0, 0, 0, 0, 255, 0, 0, 250), 2)
        assertEquals(2, pal.size)
        assertTrue(idx[0] == idx[1] && idx[2] == idx[3] && idx[0] != idx[2])
    }

    @Test fun speaker() {
        for ((key, opts) in listOf("speaker" to false, "speaker_x" to true)) {
            val sp = v.getJSONObject(key)
            val input = ints(sp.getJSONArray("in")).map { it.toShort() }.toShortArray()
            val want = ints(sp.getJSONArray("tuned"))
            val tuned = SpeakerTune.forSpeaker(input, SpeakerProto.rate, level = opts, smooth = !opts)
            assertEquals(want.size, tuned.size)
            val off = tuned.indices.maxOf { abs(tuned[it] - want[it]) }
            assertTrue(off <= 1, "$key tune off by $off")
            val blocks = SpeakerProto.blocks(want.map { it.toShort() }.toShortArray(), paths = if (opts) SpeakerProto.paths else 0)
            assertEquals(strings(sp.getJSONArray("blocks")).joinToString(","), blocks.joinToString(",") { hex(it) }, "$key blocks")
        }
        // decode undoes encode's state (the voice path)
        val s = ShortArray(240) { (kotlin.math.sin(it / 5.0) * 8000).toInt().toShort() }
        val b = AdpcmEncoder().block(s, 0, 240)
        val back = VoiceProto.decode(b)
        assertEquals(240, back.size)
        assertTrue((120 until 240).maxOf { abs(back[it] - s[it]) } < 2500)
    }
}
