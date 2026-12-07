package tools.fmc.companion.hubkit

import org.json.JSONObject
import java.io.File
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** CMFX iOS HubKit's map tests (HubKitTests.swift: atlas, offline maps) and MapPack's vectors, for the Kotlin port. */
class MapsTest {
    private val v = JSONObject(File(System.getProperty("vectors"), "hubkit.json").readText())
    private fun hex(d: ByteArray) = d.joinToString("") { "%02x".format(it) }
    private fun b(vararg x: Int) = bytes(*x)

    @Test fun mapPack() {
        val w = v.getJSONArray("world")
        val (x, y) = MapPack.world(w.getDouble(0), w.getDouble(1), w.getInt(2))
        assertTrue(abs(x - w.getDouble(3)) < 1e-6 && abs(y - w.getDouble(4)) < 1e-6)
        val p = v.getJSONArray("palette")
        assertEquals((0 until p.length()).map { p.getInt(it) }, MapPack.palette565)
        val i = v.getJSONObject("idx")
        val l = MapPack.Level(i.getInt("z"), i.getInt("x0"), i.getInt("y0"), i.getInt("w"), i.getInt("h"), i.getInt("mm"))
        assertEquals(i.getString("out"), hex(MapPack.index(listOf(l), i.getDouble("lat"), i.getDouble("lon"))))
    }

    @Test fun atlasWatchFix() {
        val m = b(0x59, 0xd8, 0xfd, 0x20, 0x04, 0x20, 0xda, 0x99, 0x2f, 0x64, 0, 0, 0, 8)
        val f = AtlasProto.parse(m) as AtlasProto.Ask.WatchFix
        assertTrue(abs(f.lat - 6.9271) < 1e-7 && abs(f.lon - 79.8612) < 1e-7 && f.alt == 10.0 && f.sats == 8)
        assertEquals(AtlasProto.Ask.WatchGPSOff, AtlasProto.parse("y".toByteArray()))
        assertEquals(AtlasProto.Ask.WatchLooking, AtlasProto.parse("Y".toByteArray()))
        assertEquals(ChatsProto.Ask.OwnItem(0x102, 1, "milk"), ChatsProto.parse(b(0x77, 2, 1, 1) + "milk".toByteArray()))
        assertEquals(ChatsProto.Ask.OwnDelete(0x102), ChatsProto.parse(b(0x7A, 2, 1)))
        assertEquals(ChatsProto.Ask.OwnHave(listOf(1, 0x102)), ChatsProto.parse(b(0x6A, 1, 0, 2, 1)))
        assertEquals(ChatsProto.Ask.OwnHave(emptyList()), ChatsProto.parse(b(0x6A)))
        assertEquals(hex(b(0x61, 2, 1, 3)), hex(ChatsProto.ownAck(0x102, 3)))
        assertEquals(listOf(b(0x55, 1, 0, 0x54), b(0x56, 1, 0, 0x61), b(0x75, 1, 0)).map(::hex), ChatsProto.ownNote(1, "T", listOf("a")).map(::hex))
        val ids = ChatsProto.Ids(4, 5)
        assertEquals(listOf(4, 5, 4), listOf(ids.id("a"), ids.id("b"), ids.id("c")))
        assertEquals(AtlasProto.Ask.Fetch(7, -2625, 2625), AtlasProto.parse(b(0x48, 7, 0, 0xBF, 0xF5, 0x41, 0x0A, 0, 1)))
        assertNull(AtlasProto.parse(b(0x48, 7, 0, 0, 0, 0, 0, 0, 2)))
        assertEquals(hex(b(0x79, 1)), hex(AtlasProto.usingWatchGPS(true)))
        assertEquals(hex(b(0x79, 0)), hex(AtlasProto.usingWatchGPS(false)))
    }

    @Test fun offlineMapsPack() {
        val ls = VectorPack.levels(10.0, 3.0)
        assertEquals(listOf(8000, 3000, 1500), ls.map { it.side })
        assertEquals(listOf(4, 8, 4), ls.map { it.n })
        assertEquals(-3000, ls[2].x0)
        val idx = VectorPack.index(ls, 6.9271, 79.8612)
        assertEquals(17 + 9 * 3, idx.size)
        assertEquals("WMV1", String(idx.copyOf(4)))
        assertEquals("d8fd2004", hex(idx.copyOfRange(4, 8)))
        assertEquals("v1_12_7", VectorPack.cellName(1, 12, 7))
        val cut = VectorPack.clipLine(listOf(-100.0 to 50.0, 300.0 to 50.0), 0.0 to 0.0, 100.0 to 100.0)
        assertTrue(cut.size == 1 && cut[0].first() == (0.0 to 50.0) && cut[0].last() == (100.0 to 50.0))
        assertEquals(2, VectorPack.clipLine(listOf(10.0 to 10.0, 200.0 to 10.0, 200.0 to 90.0, 10.0 to 90.0), 0.0 to 0.0, 100.0 to 100.0).size)
        val ring = VectorPack.clipRing(listOf(-50.0 to -50.0, 50.0 to -50.0, 50.0 to 50.0, -50.0 to 50.0), 0.0 to 0.0, 100.0 to 100.0)
        assertEquals(setOf("0,0", "50,0", "50,50", "0,50"), ring.map { "${it.first.toInt()},${it.second.toInt()}" }.toSet())
    }

    @Test fun offlineMapsRoute() {
        val m = b(0x44, 0x02, 0xd8, 0xfd, 0x20, 0x04, 0x20, 0xda, 0x99, 0x2f, 0, 0, 0, 0, 0xca, 0, 0xc1, 0)
        val a = VectorPack.parseAsk(m)!!
        assertTrue(a.walk && a.from == (0.0 to 0.0) && a.to == (202.0 to 193.0))
        assertTrue(abs(a.origin.first - 6.9271) < 1e-7)
        val far = m.copyOf(); far[10] = 0; far[11] = 0x80.toByte()
        assertNull(VectorPack.parseAsk(far)!!.from)
        val pts = (0 until 70).map { it * 10.0 to (it % 2) * 50.0 }
        val msgs = VectorPack.route(pts, 700.0, 500.0)
        assertEquals(hex(b(0x47, 70, 0, 0xbc, 0x02, 0, 0, 0xf4, 0x01, 0, 0)), hex(msgs[0]))
        assertTrue(msgs.size == 4 && msgs[1][1].toInt() == 0 && msgs[3][1].toInt() == 2 && msgs[3].size == 2 + 10 * 4)
    }

    @Test fun offlineMapsWaysAndNames() {
        val m = b(0x44, 0x01) + ByteArray(16)
        assertEquals(1, VectorPack.parseAsk(m)?.mode)
        m[1] = 7
        assertEquals(2, VectorPack.parseAsk(m)?.mode)
        val w = VectorPack.ways(1, listOf(600.0 to 4200.0, 720.4 to 3900.0))
        assertEquals(hex(b(0x4F, 1, 2)), hex(w[0]))
        assertEquals(hex(b(0x6F, 1, 1, 0xD0, 0x02, 0, 0, 0x3C, 0x0F, 0, 0)), hex(w[2]))
        assertEquals(listOf(hex(b(0x4F, 2, 0))), VectorPack.ways(2, emptyList()).map(::hex))
        val t = VectorPack.turns(listOf(VectorPack.Turn(0, 5, 10.0 to -2.0, "Galle Rd"), VectorPack.Turn(2, 0, 300.0 to 4.0, "")))
        assertEquals(hex(b(0x53, 2)), hex(t[0]))
        assertEquals(hex(b(0x73, 0, 0, 5, 10, 0, 0xFE, 0xFF) + "Galle Rd".toByteArray()), hex(t[1]))
        assertEquals(hex(b(0x73, 1, 2, 0, 0x2C, 0x01, 4, 0)), hex(t[2]))
        assertNull(VectorPack.osrmTurn("depart", "right"))
        assertEquals(0 to 1, VectorPack.osrmTurn("turn", "slight left"))
        assertEquals(3 to 0, VectorPack.osrmTurn("new name", "straight"))
        assertEquals(1 to 5, VectorPack.osrmTurn("roundabout", "right"))
        val f = VectorPack.namesFile(listOf(VectorPack.Named(20, 10, -5, "Galle Road"), VectorPack.Named(20, 100, 0, "galle road"), VectorPack.Named(0, -300, 2, "Kollupitiya")))
        assertEquals(hex("WMN1".toByteArray() + b(0, 0xD4, 0xFE, 2, 0, 11) + "Kollupitiya".toByteArray() + b(20, 10, 0, 0xFB, 0xFF, 10) + "Galle Road".toByteArray()), hex(f))
    }

    @Test fun ytProto() {
        assertEquals(YTMusicProto.Ask.Credit(0x0102, 5, 3, 0x0201), YTMusicProto.parse(b('F'.code, 2, 1, 5, 3, 1, 2)))
        assertEquals(YTMusicProto.Ask.Pick(4, 'S'.code, 2), YTMusicProto.parse(b('p'.code, 4, 'S'.code, 2)))
        val s = YTStream(1)
        s.add(YTSong("x", "T", "A", 10), 0, 0, listOf(ByteArray(10) { 9 }, ByteArray(10) { 8 }))
        s.setCredit(0, 1)
        val got = s.take(10)
        // open, excite, the song, block 0 (block 1 waits for credit)
        assertEquals(4, got.size)
        assertEquals("610000", hex(got[3].copyOf(3)))
    }
}
