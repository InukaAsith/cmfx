package tools.fmc.companion.wire

// The wire format of the store's "Watch Replies" watch app (its phone half used to be the separate Watch Menu app).
// Every message starts with "r1" and a kind letter.
//
// Phone → app:
//   C                          clear the inbox
//   W text% bubble%            text and bubble size
//   K kb1 kb2                  the two keyboards Space switches between
//   Q n (len text)×n           quick replies
//   L id app hh mm nlen name text   a message in a chat (text ≤ 96 bytes); U: the same for the open chat, in place
//   M id part rest             the rest of a long message, 100 bytes a part (part: index | 0x80 on the last)
//   D id                       a chat gone
//   R id status                a reply sent (0) or not (1)
//   S state                    dictation: 0 ready, 1 listening, 2 error
//   T part text                dictated text for the draft (part: index | 0x80 on the last)
// App → phone:
//   h                          hello: the app opened
//   z                          the app closed
//   f id                       the chat on screen (0: the inbox), sent as a heartbeat
//   p id on                    pin / unpin a chat
//   x id part text             a reply, in parts (part: index | 0x80 on the last)
//   m lang                     dictation on / off ('e' English, 'a' Arabic, 'h' Hindi)
//   a seq block                microphone audio: one IMA ADPCM block, 8 kHz
// `app` is 1 WhatsApp, 2 Messenger, 3 Telegram, 4 Instagram, 5 X, 6 Discord, 7 other, | 0x80 when pinned.
// A message's text starts with U+0001 when the phone's owner wrote it; "sender U+0002 text" in a group.

object RepliesWire {
    const val NAME_MAX = 24
    const val TEXT_MAX = 96
    const val PART = 100
    const val MINE = '\u0001'
    const val FROM = '\u0002'

    private val R1 = byteArrayOf('r'.code.toByte(), '1'.code.toByte())

    fun isReplies(m: ByteArray) = m.size >= 3 && m[0] == R1[0] && m[1] == R1[1]

    private fun msg(kind: Char, vararg body: Int) = R1 + byteArrayOf(kind.code.toByte()) + ByteArray(body.size) { body[it].toByte() }

    fun clear() = msg('C')
    fun look(textPercent: Int, bubblePercent: Int) = msg('W', textPercent.coerceIn(50, 200), bubblePercent.coerceIn(50, 200))
    fun keyboards(first: Int, second: Int) = msg('K', first, second)
    fun removed(id: Int) = msg('D', id)
    fun result(id: Int, sent: Boolean) = msg('R', id, if (sent) 0 else 1)
    fun voiceState(state: Int) = msg('S', state.coerceIn(0, 2))

    fun quick(replies: List<String>): ByteArray {
        val list = replies.map { fit(it, NAME_MAX).toByteArray() }.filter { it.isNotEmpty() }.take(3)
        var out = msg('Q', list.size)
        for (b in list) out += byteArrayOf(b.size.toByte()) + b
        return out
    }

    /** One message of a chat: `L` (or `U` for the chat open on the watch), then `M` parts for a long one. */
    fun message(id: Int, app: Int, pinned: Boolean, hour: Int, minute: Int, name: String, text: String, inPlace: Boolean): List<ByteArray> {
        val n = fit(name, NAME_MAX).toByteArray()
        val head = fit(text, TEXT_MAX).toByteArray()
        val first = msg(if (inPlace) 'U' else 'L', id, app or (if (pinned) 0x80 else 0), hour, minute, n.size) + n + head
        val all = text.toByteArray()
        if (all.size <= head.size) return listOf(first)
        return listOf(first) + parts(all).mapIndexed { i, (p, last) -> msg('M', id, i and 15 or (if (last) 0x80 else 0)) + p }
    }

    /** Dictated text for the watch's draft, at most 200 bytes, in two parts cut between characters. */
    fun dictated(text: String): List<ByteArray> {
        val b = fit(text.trim(), 200).toByteArray()
        val cut = if (b.size <= PART) b.size else boundary(b, PART)
        val pieces = listOf(b.copyOfRange(0, cut), b.copyOfRange(cut, b.size)).filter { it.isNotEmpty() }
        return pieces.mapIndexed { i, p -> msg('T', i or (if (i == pieces.lastIndex) 0x80 else 0)) + p }
    }

    private fun parts(b: ByteArray) = (0 until (b.size + PART - 1) / PART).map { i ->
        b.copyOfRange(i * PART, minOf((i + 1) * PART, b.size)) to ((i + 1) * PART >= b.size)
    }

    /** The largest cut ≤ [max] that doesn't split a UTF-8 character. */
    private fun boundary(b: ByteArray, max: Int): Int {
        var end = minOf(max, b.size)
        while (end in 1 until b.size && (b[end].toInt() and 0xC0) == 0x80) end--
        return end
    }

    /** [s] cut to [max] UTF-8 bytes between characters. */
    fun fit(s: String, max: Int): String {
        val b = s.toByteArray()
        if (b.size <= max) return s
        return String(b, 0, boundary(b, max)).trimEnd()
    }

    sealed interface Event {
        data object Hello : Event
        data object Closed : Event
        data class Focus(val chat: Int) : Event
        data class Pin(val chat: Int, val on: Boolean) : Event
        data class ReplyPart(val chat: Int, val index: Int, val last: Boolean, val text: ByteArray) : Event
        data class Dictate(val language: String) : Event
        data class Audio(val seq: Int, val block: ByteArray) : Event
    }

    fun parse(m: ByteArray): Event? {
        if (!isReplies(m)) return null
        fun u(i: Int) = m[i].toInt() and 0xFF
        return when (m[2].toInt().toChar()) {
            'h' -> Event.Hello
            'z' -> Event.Closed
            'f' -> if (m.size >= 4) Event.Focus(u(3)) else null
            'p' -> if (m.size >= 5) Event.Pin(u(3), u(4) != 0) else null
            'x' -> if (m.size >= 5) Event.ReplyPart(u(3), u(4) and 15, u(4) and 0x80 != 0, m.copyOfRange(5, m.size)) else null
            'm' -> Event.Dictate(
                when (if (m.size >= 4) m[3].toInt().toChar() else 'e') { 'a' -> "ar-EG"; 'h' -> "hi-IN"; else -> "en-US" },
            )
            'a' -> if (m.size >= 7) Event.Audio(u(3), m.copyOfRange(4, m.size)) else null
            else -> null
        }
    }

    /** Puts a reply back together from its parts; a missing part drops it (the watch then shows it as not sent). */
    class Assembler {
        private val text = HashMap<Int, ByteArray>()
        private val next = HashMap<Int, Int>()

        sealed interface Result {
            data object More : Result
            data object Lost : Result
            data class Done(val text: String) : Result
        }

        fun add(p: Event.ReplyPart): Result {
            if (p.index == 0) {
                text[p.chat] = p.text
            } else if (next[p.chat] == p.index) {
                text[p.chat] = text[p.chat]!! + p.text
            } else {
                text.remove(p.chat); next.remove(p.chat)
                return Result.Lost
            }
            next[p.chat] = p.index + 1
            if (!p.last) return Result.More
            next.remove(p.chat)
            return Result.Done(String(text.remove(p.chat)!!).trim())
        }
    }

    /** The app's number for a chat app's package, 0 for one Watch Replies doesn't show. */
    fun appOf(pkg: String, others: Set<String> = emptySet()) = when (pkg) {
        "com.whatsapp", "com.whatsapp.w4b" -> 1
        "com.facebook.orca", "com.facebook.mlite" -> 2
        "org.telegram.messenger", "org.telegram.messenger.web", "org.telegram.plus", "org.thunderdog.challegram" -> 3
        "com.instagram.android", "com.instagram.barcelona" -> 4
        "com.twitter.android", "com.twitter.android.lite" -> 5
        "com.discord" -> 6
        else -> if (pkg in others) 7 else 0
    }
}

/**
 * IMA ADPCM (the watch microphone's blocks: predictor i16 LE, step index, then 4-bit codes, low nibble first) to
 * 16-bit PCM at twice the rate: 8 kHz in, 16 kHz out, each sample followed by the one halfway to the next.
 */
class ImaAdpcm {
    private var last = 0

    fun decode(block: ByteArray): ByteArray {
        if (block.size < 3) return ByteArray(0)
        var sample = ((block[0].toInt() and 0xFF) or (block[1].toInt() shl 8)).toShort().toInt()
        var index = block[2].toInt() and 0xFF
        if (index > 88) return ByteArray(0)
        val out = java.io.ByteArrayOutputStream((block.size - 3) * 8)
        fun put(v: Int) { out.write(v and 0xFF); out.write((v shr 8) and 0xFF) }
        for (i in 3 until block.size) {
            val byte = block[i].toInt() and 0xFF
            for (code in intArrayOf(byte and 0x0F, byte shr 4)) {
                val step = STEP[index]
                var diff = step shr 3
                if (code and 1 != 0) diff += step shr 2
                if (code and 2 != 0) diff += step shr 1
                if (code and 4 != 0) diff += step
                sample = (if (code and 8 != 0) sample - diff else sample + diff).coerceIn(-32768, 32767)
                index = (index + ADJUST[code and 7]).coerceIn(0, 88)
                put((last + sample) / 2)
                put(sample)
                last = sample
            }
        }
        return out.toByteArray()
    }

    companion object {
        /** 16 kHz PCM bytes for one of the watch's blocks (240 samples at 8 kHz): what a lost block is filled with. */
        const val BLOCK_PCM = 240 * 2 * 2

        private val ADJUST = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8)
        private val STEP = intArrayOf(
            7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31, 34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97,
            107, 118, 130, 143, 157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658, 724,
            796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024, 3327, 3660, 4026,
            4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899, 15289, 16818, 18500,
            20350, 22385, 24623, 27086, 29794, 32767,
        )
    }
}
