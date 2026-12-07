package tools.fmc.companion.hubkit

// CMFX iOS HubKit YTMusic.swift (the protocol half): the watch's YouTube Music app (sdk/examples/ytmusic/src/model.rs),
// also the Spotify player's and the Recorder's.

data class YTSong(val id: String, val title: String, val artist: String, val seconds: Int)

object YTMusicProto {
    sealed interface Ask {
        data object Ready : Ask
        data object Quit : Ask
        data class Search(val q: String) : Ask
        data class Pick(val gen: Int, val kind: Int, val index: Int) : Ask
        data class Next(val gen: Int) : Ask
        data class Previous(val gen: Int) : Ask
        data class Seek(val gen: Int, val seconds: Int) : Ask
        data object UpNext : Ask
        data object History : Ask
        data object Library : Ask
        data class Credit(val next: Int, val room: Int, val gen: Int, val held: Int) : Ask
    }

    fun parse(m: ByteArray): Ask? {
        if (m.isEmpty()) return null
        val n = m.size
        return when (m[0].toInt().toChar()) {
            'R' -> if (n == 1) Ask.Ready else null
            'q' -> if (n == 1) Ask.Quit else null
            's' -> if (n >= 2) Ask.Search(m.text(1)) else null
            'p' -> if (n == 4) Ask.Pick(m.u8(1), m.u8(2), m.u8(3)) else null
            'n' -> if (n == 2) Ask.Next(m.u8(1)) else null
            'b' -> if (n == 2) Ask.Previous(m.u8(1)) else null
            'j' -> if (n == 4) Ask.Seek(m.u8(1), m.u16(2)) else null
            'o' -> if (n == 2) when (m[1].toInt().toChar()) { 'Q' -> Ask.UpNext; 'H' -> Ask.History; 'P' -> Ask.Library; else -> null } else null
            'F' -> when (n) {
                5 -> Ask.Credit(m.u16(1), m.u8(3), m.u8(4), 0)
                7 -> Ask.Credit(m.u16(1), m.u8(3), m.u8(4), m.u16(5))
                else -> null
            }
            else -> null
        }
    }

    private fun f(s: String, n: Int): ByteArray {
        val b = s.toByteArray(Charsets.UTF_8)
        var end = minOf(b.size, n)
        while (end > 0 && end < b.size && (b[end].toInt() and 0xC0) == 0x80) end--
        return byteArrayOf(end.toByte()) + b.copyOf(end)
    }

    fun prep(gen: Int, pct: Int) = bytes('r'.code, gen, pct.coerceIn(0, 100))
    fun open(gen: Int) = bytes('o'.code, SpeakerProto.outKhz, 1, gen)

    fun song(s: YTSong, from: Int): ByteArray {
        val secs = minOf(s.seconds, 0xFFFF)
        val a = s.artist.toByteArray()
        val m = bytes('N'.code, from and 0xFF, (from shr 8) and 0xFF, secs and 0xFF, secs shr 8) + f(s.title, 48) + a.copyOf(minOf(a.size, 40))
        return m.copyOf(minOf(m.size, 128))
    }

    val end = byteArrayOf(ch('z'))

    data class Row(val title: String, val sub: String, val active: Boolean)

    fun list(kind: Int, rows: List<Row>): List<ByteArray> {
        val r = rows.take(24)
        return listOf(bytes('L'.code, kind, r.size)) + r.mapIndexed { i, row ->
            val m = bytes('l'.code, i, if (row.active) 1 else 0) + f(row.title, 40) + row.sub.toByteArray()
            m.copyOf(minOf(m.size, 128))
        }
    }

    fun note(s: String): ByteArray { val m = byteArrayOf(ch('X')) + s.toByteArray(); return m.copyOf(minOf(m.size, 60)) }
    fun mmss(s: Int) = "%d:%02d".format(s / 60, s % 60)
}

/** One stream to the watch (a pick, a skip, a seek): its messages in order, numbered blocks, the watch's credit. */
class YTStream(val gen: Int, excite: Int = SpeakerProto.shimmer) {
    private val out = mutableListOf(YTMusicProto.open(gen), SpeakerProto.excite(excite))
    var sent = 0; private set
    private var seq = 0
    private val blockSeq = mutableListOf(-1, -1)
    private val starts = mutableListOf<Pair<Int, Int>>()
    private var cNext = 0; private var cRoom = 8
    var held = 0; private set
    var ended = false; private set
    private val retry = ArrayDeque<ByteArray>()

    @Synchronized fun add(song: YTSong, index: Int, from: Int, blocks: List<ByteArray>) {
        out += YTMusicProto.song(song, from); blockSeq += -1
        starts += seq to index
        for (m in blocks) {
            out += bytes('a'.code, seq and 0xFF, (seq shr 8) and 0xFF) + m.copyOfRange(3, m.size)
            blockSeq += seq
            seq++
        }
    }

    @Synchronized fun preparing(pct: Int) {
        if (starts.isNotEmpty()) return
        out += YTMusicProto.prep(gen, pct); blockSeq += -1
    }

    @Synchronized fun end() { out += YTMusicProto.end; blockSeq += -1; ended = true }

    val secondsLeft: Double @Synchronized get() = (out.size - sent).toDouble() * SpeakerProto.samplesPerBlock / SpeakerProto.rate

    @Synchronized fun setCredit(next: Int, room: Int, held: Int = 0) {
        this.held = held
        var n = (cNext and 0xFFFF.inv()) or next
        if (n < cNext - 0x8000) n += 0x10000 else if (n > cNext + 0x8000 && n >= 0x10000) n -= 0x10000
        cNext = n; cRoom = room
    }

    @Synchronized fun playing(fallback: Int): Int {
        val heard = cNext - held
        return starts.lastOrNull { it.first <= heard }?.second ?: starts.firstOrNull()?.second ?: fallback
    }

    @Synchronized fun take(n: Int): List<ByteArray> {
        val batch = mutableListOf<ByteArray>()
        while (batch.size < n && retry.isNotEmpty()) batch += retry.removeFirst()
        val limit = cNext + cRoom
        while (batch.size < n && sent < out.size) {
            val m = out[sent]
            if (m[0] == ch('a') && blockSeq[sent] >= limit) break
            batch += m; sent++
        }
        return batch
    }

    @Synchronized fun requeue(msgs: List<ByteArray>) { retry.addAll(msgs) }

    val done: Boolean @Synchronized get() = ended && sent == out.size && retry.isEmpty()
}
