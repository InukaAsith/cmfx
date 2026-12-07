package tools.fmc.companion.hubkit

/** The watch's Spotify app (cmf-watch-sdk sdk/examples/spotify/src/model.rs). */
object SpotifyProto {
    const val playing = 1; const val premium = 2; const val liked = 4; const val shuffle = 8; const val idle = 16
    const val artSize = 152

    fun now(flags: Int, pos: Int, dur: Int, vol: Int, title: String, artist: String, device: String): ByteArray {
        val m = Msg('N').u8(flags).le16(pos.coerceIn(0, 0xFFFF)).le16(dur.coerceIn(0, 0xFFFF)).u8(vol.coerceIn(0, 100))
            .add(field(title, 48)).add(field(artist, 40))
        val d = m.done() + utf8(device, MSG_MAX - m.size)
        return d.copyOf(minOf(d.size, MSG_MAX))
    }

    data class Row(val title: String, val sub: String, val active: Boolean)

    /** `L kind n` then `l idx flags title sub` per row (24 at most). */
    fun list(kind: Char, rows: List<Row>): List<ByteArray> {
        val r = rows.take(24)
        return listOf(bytes('L'.code, kind.code, r.size)) + r.mapIndexed { i, row ->
            val m = bytes('l'.code, i, if (row.active) 1 else 0) + field(row.title, 40)
            m + utf8(row.sub, MSG_MAX - m.size)
        }
    }

    fun note(text: String) = byteArrayOf(ch('X')) + utf8(text, 60)

    sealed interface Ask {
        data object Ready : Ask
        data object PlayPause : Ask
        data object Next : Ask
        data object Previous : Ask
        data class Volume(val v: Int) : Ask
        data class Seek(val s: Int) : Ask
        data object Like : Ask
        data class Open(val kind: Char) : Ask
        data class Search(val q: String) : Ask
        data class Pick(val kind: Char, val idx: Int) : Ask
    }

    fun parse(m: ByteArray): Ask? {
        if (m.isEmpty()) return null
        return when (m[0].toInt().toChar()) {
            'R' -> Ask.Ready
            'k' -> if (m.size == 2) when (m[1].toInt().toChar()) { 'p' -> Ask.PlayPause; 'n' -> Ask.Next; else -> Ask.Previous } else null
            'v' -> if (m.size == 2) Ask.Volume(m.u8(1)) else null
            'j' -> if (m.size == 3) Ask.Seek(m.u16(1)) else null
            'h' -> Ask.Like
            'o' -> if (m.size == 2) Ask.Open(m.u8(1).toChar()) else null
            's' -> Ask.Search(m.text(1))
            'p' -> if (m.size == 3) Ask.Pick(m.u8(1).toChar(), m.u8(2)) else null
            else -> null
        }
    }
}
