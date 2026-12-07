package tools.fmc.companion.wire

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class RepliesTest {
    private fun hex(b: ByteArray) = b.joinToString(" ") { "%02X".format(it) }

    @Test fun shortMessageIsOneL() {
        val m = RepliesWire.message(3, 1, pinned = true, hour = 9, minute = 5, name = "Ann", text = "hi", inPlace = false)
        assertEquals(1, m.size)
        assertEquals("72 31 4C 03 81 09 05 03 41 6E 6E 68 69", hex(m[0]))
    }

    @Test fun openChatIsUpdatedInPlace() {
        val m = RepliesWire.message(1, 3, false, 0, 0, "A", "x", inPlace = true)
        assertEquals('U'.code.toByte(), m[0][2])
    }

    @Test fun longMessageFollowsInParts() {
        val text = "a".repeat(250)
        val m = RepliesWire.message(2, 1, false, 0, 0, "B", text, false)
        // L carries the first 96 bytes; M parts carry the whole message, 100 bytes each
        assertEquals(4, m.size)
        assertEquals(8 + 1 + 96, m[0].size)
        assertEquals(listOf(0x00, 0x01, 0x82), m.drop(1).map { it[4].toInt() and 0xFF })
        assertEquals(250, m.drop(1).sumOf { it.size - 5 })
    }

    @Test fun nameAndTextCutBetweenCharacters() {
        val name = "é".repeat(20) // 40 bytes
        val n = RepliesWire.fit(name, RepliesWire.NAME_MAX)
        assertEquals(24, n.toByteArray().size)
        assertEquals("é".repeat(12), n)
        assertEquals("ab", RepliesWire.fit("ab€", 4)) // € is 3 bytes: doesn't fit in the 2 left
    }

    @Test fun quickReplies() {
        assertEquals("72 31 51 02 02 4F 6B 03 59 65 73", hex(RepliesWire.quick(listOf("Ok", "Yes", ""))))
    }

    @Test fun dictatedTextInTwoParts() {
        val t = RepliesWire.dictated("ü".repeat(70)) // 140 bytes: 100, then 40
        assertEquals(2, t.size)
        assertEquals(0x00, t[0][3].toInt())
        assertEquals(0x81, t[1][3].toInt() and 0xFF)
        assertEquals(100, t[0].size - 4)
        val one = RepliesWire.dictated("hello")
        assertEquals("72 31 54 80 68 65 6C 6C 6F", hex(one[0]))
    }

    @Test fun eventsFromTheWatch() {
        assertIs<RepliesWire.Event.Hello>(RepliesWire.parse("r1h".toByteArray()))
        assertIs<RepliesWire.Event.Closed>(RepliesWire.parse("r1z".toByteArray()))
        assertEquals(RepliesWire.Event.Focus(4), RepliesWire.parse(byteArrayOf(0x72, 0x31, 0x66, 4)))
        assertEquals(RepliesWire.Event.Pin(4, true), RepliesWire.parse(byteArrayOf(0x72, 0x31, 0x70, 4, 1)))
        assertEquals(RepliesWire.Event.Dictate("ar-EG"), RepliesWire.parse("r1ma".toByteArray()))
        assertEquals(null, RepliesWire.parse("c1h".toByteArray()))
    }

    @Test fun replyPartsAssemble() {
        val a = RepliesWire.Assembler()
        fun part(i: Int, last: Boolean, s: String) =
            RepliesWire.parse(byteArrayOf(0x72, 0x31, 0x78, 7, (i or if (last) 0x80 else 0).toByte()) + s.toByteArray())
                as RepliesWire.Event.ReplyPart
        assertEquals(RepliesWire.Assembler.Result.More, a.add(part(0, false, "On my ")))
        assertEquals(RepliesWire.Assembler.Result.Done("On my way"), a.add(part(1, true, "way ")))
        // a missing part loses the reply
        a.add(part(0, false, "x"))
        assertEquals(RepliesWire.Assembler.Result.Lost, a.add(part(2, true, "y")))
    }

    @Test fun adpcmDecodesToDoubleRate() {
        val pcm = ImaAdpcm().decode(byteArrayOf(0x00, 0x00, 0x00) + ByteArray(120))
        assertEquals(ImaAdpcm.BLOCK_PCM, pcm.size)
        // code 0 adds step/8 each time (7 >> 3 = 0): silence stays silence
        assertTrue(pcm.all { it == 0.toByte() })
        val up = ImaAdpcm().decode(byteArrayOf(0, 0, 0, 0x44))
        // code 4 adds step + step/8: 7 (step 7), then 10 more (step 9): 7, 17, with the halfway samples before each
        assertEquals(listOf(3, 7, 12, 17), (0 until 4).map { (up[it * 2].toInt() and 0xFF) or (up[it * 2 + 1].toInt() shl 8) })
    }
}
