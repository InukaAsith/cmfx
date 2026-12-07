package tools.fmc.companion.hubkit

import java.nio.ByteBuffer
import java.nio.charset.Charset
import java.nio.charset.CodingErrorAction

/** CMFX iOS HubKit Mime.swift: an email as IMAP gives it (RFC 5322 + MIME) → headers decoded and its text.
 *  Lenient: a message cut short (a fetch of its first bytes) still gives its text. */
object Mime {
    class Part(val headers: List<Pair<String, String>>, val body: ByteArray) {
        fun raw(name: String): String? { val n = name.lowercase(); return headers.firstOrNull { it.first == n }?.second }
        fun header(name: String): String? = raw(name)?.let(::words)
        val type: String get() = (raw("content-type")?.let { value(it).lowercase() } ?: "").ifEmpty { "text/plain" }
        fun param(header: String, name: String): String? = raw(header)?.let { Mime.param(it, name) }
        val decoded: ByteArray get() = when (raw("content-transfer-encoding")?.let { value(it).lowercase() }) {
            "base64" -> base64(body)
            "quoted-printable" -> quotedPrintable(body, false)
            else -> body
        }
        val text: String get() = string(decoded, param("content-type", "charset"))
        val attachment: Boolean get() = raw("content-disposition")?.let { value(it).lowercase() == "attachment" } ?: false
        val parts: List<Part> get() {
            if (!type.startsWith("multipart/")) return emptyList()
            val b = param("content-type", "boundary")?.takeIf { it.isNotEmpty() } ?: return emptyList()
            return split(body, b).map(::parse)
        }
    }

    fun parse(raw: ByteArray): Part {
        val b = raw
        var end = b.size; var bodyStart = b.size
        if (b.isNotEmpty() && b[0].toInt() == 10) { end = 0; bodyStart = 1 }
        else if (b.size > 1 && b[0].toInt() == 13 && b[1].toInt() == 10) { end = 0; bodyStart = 2 }
        else {
            var i = 0
            while (i < b.size) {
                if (b[i].toInt() == 10) {
                    if (i + 1 < b.size && b[i + 1].toInt() == 10) { end = i; bodyStart = i + 2; break }
                    if (i + 2 < b.size && b[i + 1].toInt() == 13 && b[i + 2].toInt() == 10) { end = i; bodyStart = i + 3; break }
                }
                i++
            }
        }
        val head = string(b.copyOfRange(0, end), null).replace("\r", "")
        val headers = mutableListOf<Pair<String, String>>()
        for (line in head.split("\n")) {
            if (line.isNotEmpty() && (line[0] == ' ' || line[0] == '\t')) {
                if (headers.isNotEmpty()) { val l = headers.removeAt(headers.lastIndex); headers += l.first to (l.second + " " + line.trim()) }
                continue
            }
            val colon = line.indexOf(':')
            if (colon < 0) continue
            headers += line.substring(0, colon).trim().lowercase() to line.substring(colon + 1).trim()
        }
        return Part(headers, if (bodyStart < b.size) b.copyOfRange(bodyStart, b.size) else ByteArray(0))
    }

    fun text(raw: ByteArray): String? = text(parse(raw))

    fun text(p: Part): String? {
        fun find(p: Part, mime: String): Part? {
            if (p.type == mime && !p.attachment) return p
            if (p.type.startsWith("multipart/")) for (c in p.parts) find(c, mime)?.let { return it }
            return null
        }
        find(p, "text/plain")?.let { return it.text }
        find(p, "text/html")?.let { return MailText.strip(it.text) }
        return null
    }

    fun split(body: ByteArray, boundary: String): List<ByteArray> {
        val b = body; val d = ("--$boundary").toByteArray()
        class Mark(val start: Int, val next: Int, val close: Boolean)
        val marks = mutableListOf<Mark>()
        var i = 0
        fun at(i: Int): Boolean { for (k in d.indices) if (b[i + k] != d[k]) return false; return true }
        while (i + d.size <= b.size) {
            if ((i == 0 || b[i - 1].toInt() == 10) && b[i].toInt() == 45 && at(i)) {
                var j = i + d.size
                val close = j + 1 < b.size && b[j].toInt() == 45 && b[j + 1].toInt() == 45
                while (j < b.size && b[j].toInt() != 10) j++
                var s = i
                if (s > 0 && b[s - 1].toInt() == 10) { s--; if (s > 0 && b[s - 1].toInt() == 13) s-- }
                marks += Mark(s, minOf(j + 1, b.size), close)
                if (close) break
                i = j
                continue
            }
            i++
        }
        val out = mutableListOf<ByteArray>()
        for ((k, m) in marks.withIndex()) {
            if (m.close) continue
            val e = if (k + 1 < marks.size) marks[k + 1].start else b.size
            if (m.next <= e) out += b.copyOfRange(m.next, e)
        }
        return out
    }

    fun value(h: String): String = h.split(";", limit = 2).first().trim()

    fun param(h: String, name: String): String? {
        val semi = h.indexOf(';')
        if (semi < 0) return null
        var rest = h.substring(semi + 1)
        while (rest.isNotEmpty()) {
            rest = rest.trimStart(' ', '\t', ';')
            val eq = rest.indexOf('=')
            if (eq < 0) return null
            val key = rest.substring(0, eq).trim().lowercase()
            rest = rest.substring(eq + 1).trimStart(' ')
            var v = StringBuilder()
            if (rest.startsWith("\"")) {
                var k = 1
                while (k < rest.length && rest[k] != '"') {
                    if (rest[k] == '\\' && k + 1 < rest.length) k++
                    v.append(rest[k]); k++
                }
                rest = if (k < rest.length) rest.substring(k + 1) else ""
                val s = rest.indexOf(';')
                rest = if (s >= 0) rest.substring(s) else ""
            } else {
                val s = rest.indexOf(';').let { if (it < 0) rest.length else it }
                v = StringBuilder(rest.substring(0, s).trim())
                rest = rest.substring(s)
            }
            val value = v.toString()
            if (key == name) return value
            if (key == "$name*") {
                val p = value.split("'", limit = 3)
                if (p.size == 3) {
                    val out = java.io.ByteArrayOutputStream()
                    var k = 0; val s = p[2]
                    while (k < s.length) {
                        val hex = if (s[k] == '%' && k + 2 < s.length) s.substring(k + 1, k + 3).toIntOrNull(16) else null
                        if (hex != null) { out.write(hex); k += 3 } else { out.write(s[k].toString().toByteArray()); k++ }
                    }
                    return string(out.toByteArray(), p[0])
                }
                return value
            }
        }
        return null
    }

    fun base64(d: ByteArray): ByteArray {
        val s = java.io.ByteArrayOutputStream(d.size)
        for (c in d) { val x = c.toInt() and 0xFF; if (x in 65..90 || x in 97..122 || x in 48..57 || x == 43 || x == 47 || x == 61) s.write(x) }
        var a = s.toByteArray()
        val eq = a.indexOf(61.toByte())
        a = if (eq >= 0) {
            val groupEnd = minOf(a.size, (eq / 4 + 1) * 4)
            var t = a.copyOf(groupEnd)
            while (t.size % 4 != 0) t += 61.toByte()
            t
        } else a.copyOf(a.size - a.size % 4)
        return runCatching { java.util.Base64.getDecoder().decode(a) }.getOrDefault(ByteArray(0))
    }

    fun quotedPrintable(d: ByteArray, header: Boolean): ByteArray {
        val b = d; val out = java.io.ByteArrayOutputStream(b.size)
        fun hex(c: Byte): Int? = when (val x = c.toInt()) { in 48..57 -> x - 48; in 65..70 -> x - 55; in 97..102 -> x - 87; else -> null }
        var i = 0
        while (i < b.size) {
            val c = b[i].toInt() and 0xFF
            if (c == 61) {
                if (i + 2 < b.size) { val h = hex(b[i + 1]); val l = hex(b[i + 2]); if (h != null && l != null) { out.write(h shl 4 or l); i += 3; continue } }
                var j = i + 1
                while (j < b.size && (b[j].toInt() == 32 || b[j].toInt() == 9)) j++
                if (j == b.size) break
                if (b[j].toInt() == 13 || b[j].toInt() == 10) {
                    i = j + if (b[j].toInt() == 13 && j + 1 < b.size && b[j + 1].toInt() == 10) 2 else 1
                    continue
                }
                out.write(c)
            } else if (header && c == 95) out.write(32) else out.write(c)
            i++
        }
        return out.toByteArray()
    }

    private fun strict(d: ByteArray, cs: Charset): String? = runCatching {
        cs.newDecoder().onMalformedInput(CodingErrorAction.REPORT).onUnmappableCharacter(CodingErrorAction.REPORT)
            .decode(ByteBuffer.wrap(d)).toString()
    }.getOrNull()

    fun string(d: ByteArray, charset: String?): String {
        val cs = (charset ?: "").trim(' ', '"', '\'').lowercase()
        fun cp1252() = String(d, Charset.forName("windows-1252"))
        return when (cs) {
            "", "utf-8", "utf8", "us-ascii", "ascii", "unknown-8bit", "x-unknown" -> strict(d, Charsets.UTF_8) ?: cp1252()
            "iso-8859-1", "latin1", "iso8859-1", "iso_8859-1", "windows-1252", "cp1252", "x-cp1252" -> cp1252()
            "utf-16" -> strict(d, Charsets.UTF_16) ?: cp1252()
            else -> runCatching { Charset.forName(cs) }.getOrNull()?.let { strict(d, it) } ?: strict(d, Charsets.UTF_8) ?: cp1252()
        }
    }

    /** RFC 2047 encoded words → text; space between two encoded words goes; one charset's adjacent words join as bytes. */
    fun words(s: String): String {
        if (!s.contains("=?")) return s
        val out = StringBuilder(); var gap = ""
        var pending: Pair<String, ByteArray>? = null
        var lastWasWord = false
        var i = 0
        fun flush() { pending?.let { out.append(string(it.second, it.first)) }; pending = null }
        while (i < s.length) {
            val w = word(s, i)
            if (w != null) {
                val (charset, bytes, after) = w
                if (!lastWasWord) out.append(gap)
                gap = ""
                val p = pending
                if (p != null && p.first == charset) pending = charset to (p.second + bytes) else { flush(); pending = charset to bytes }
                lastWasWord = true
                i = after
            } else if (s[i].isWhitespace()) { gap += " "; i++ }
            else { flush(); out.append(gap); gap = ""; out.append(s[i]); lastWasWord = false; i++ }
        }
        flush()
        return out.toString() + gap
    }

    private fun word(s: String, at: Int): Triple<String, ByteArray, Int>? {
        if (!s.startsWith("=?", at)) return null
        val q1 = s.indexOf('?', at + 2); if (q1 < 0) return null
        val q2 = s.indexOf('?', q1 + 1); if (q2 < 0) return null
        val cs = s.substring(at + 2, q1); val enc = s.substring(q1 + 1, q2)
        val end = s.indexOf("?=", q2 + 1); if (end < 0) return null
        if (cs.length >= 40 || enc.length != 1) return null
        val text = s.substring(q2 + 1, end)
        if (text.contains(' ')) return null
        val bytes = when (enc.uppercase()) {
            "B" -> base64(text.toByteArray())
            "Q" -> quotedPrintable(text.toByteArray(), true)
            else -> return null
        }
        return Triple(cs.split("*").first().lowercase(), bytes, end + 2)
    }

    fun encode(s: String) = MailText.word(s)
}
