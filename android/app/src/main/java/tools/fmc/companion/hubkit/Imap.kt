package tools.fmc.companion.hubkit

/** CMFX iOS HubKit Imap.swift: IMAP4rev1 wire pieces without the network. */
object Imap {
    sealed interface Value {
        data class Atom(val a: String) : Value
        class Str(val d: ByteArray) : Value
        data class Lst(val l: List<Value>) : Value
        data object Nil : Value
    }
    val Value.atom get() = (this as? Value.Atom)?.a
    val Value.list get() = (this as? Value.Lst)?.l
    val Value.data: ByteArray? get() = when (this) { is Value.Str -> d; is Value.Atom -> a.toByteArray(); else -> null }
    val Value.text: String? get() = data?.let { Mime.string(it, null) }

    /** The bytes read so far → whole responses (each a line with its literals and what follows them). */
    class Reader {
        private var buffer = ByteArray(0)
        fun feed(d: ByteArray) { buffer += d }

        fun next(): ByteArray? {
            val b = buffer
            var i = 0
            while (true) {
                var lf = i
                while (lf < b.size && b[lf].toInt() != 10) lf++
                if (lf >= b.size) return null
                val n = literal(b.copyOfRange(i, lf))
                if (n != null) {
                    val after = lf + 1 + n
                    if (after > b.size) return null
                    i = after
                    continue
                }
                val out = b.copyOfRange(0, lf + 1)
                buffer = b.copyOfRange(lf + 1, b.size)
                return out
            }
        }

        fun line(): String? {
            val lf = buffer.indexOf(10.toByte())
            if (lf < 0) return null
            var e = lf
            if (e > 0 && buffer[e - 1].toInt() == 13) e--
            val s = Mime.string(buffer.copyOfRange(0, e), null)
            buffer = buffer.copyOfRange(lf + 1, buffer.size)
            return s
        }
    }

    fun literal(line0: ByteArray): Int? {
        var l = line0
        if (l.isNotEmpty() && l.last().toInt() == 13) l = l.copyOf(l.size - 1)
        if (l.isEmpty() || l.last() != '}'.code.toByte()) return null
        val open = l.lastIndexOf('{'.code.toByte())
        if (open < 0) return null
        var digits = String(l, open + 1, l.size - 1 - open - 1, Charsets.ISO_8859_1)
        if (digits.endsWith("+")) digits = digits.dropLast(1)
        if (digits.isEmpty() || !digits.all { it in '0'..'9' }) return null
        return digits.toIntOrNull()
    }

    fun values(d: ByteArray): List<Value> = Parser(d).values(null)

    private class Parser(val b: ByteArray) {
        var i = 0
        fun c(k: Int) = b[k].toInt() and 0xFF
        fun values(close: Int?): List<Value> {
            val out = mutableListOf<Value>()
            while (i < b.size) {
                val c = c(i)
                if (c == 32 || c == 13 || c == 10 || c == 9) { i++; continue }
                if (close != null && c == close) { i++; return out }
                if (c == ')'.code) { i++; continue }
                if (c == '('.code) { i++; out += Value.Lst(values(')'.code)); continue }
                if (c == '"'.code) {
                    i++
                    val s = java.io.ByteArrayOutputStream()
                    while (i < b.size && c(i) != '"'.code) {
                        if (c(i) == '\\'.code && i + 1 < b.size) i++
                        s.write(c(i)); i++
                    }
                    i++
                    out += Value.Str(s.toByteArray())
                    continue
                }
                if (c == '{'.code) {
                    var j = i + 1
                    while (j < b.size && c(j) in 48..57) j++
                    val digitsEnd = j
                    if (j < b.size && c(j) == '+'.code) j++
                    val n = String(b, i + 1, digitsEnd - i - 1, Charsets.ISO_8859_1).toIntOrNull()
                    if (j < b.size && c(j) == '}'.code && n != null) {
                        var k = j + 1
                        if (k < b.size && c(k) == 13) k++
                        if (k < b.size && c(k) == 10) k++
                        val end = minOf(k + n, b.size)
                        out += Value.Str(b.copyOfRange(k, end))
                        i = end
                        continue
                    }
                }
                val s = java.io.ByteArrayOutputStream()
                var depth = 0
                while (i < b.size) {
                    val x = c(i)
                    if (depth == 0 && (x == 32 || x == 13 || x == 10 || x == '('.code || x == ')'.code)) break
                    if (x == '['.code) depth++
                    if (x == ']'.code) depth = maxOf(0, depth - 1)
                    s.write(x); i++
                }
                val a = String(s.toByteArray(), Charsets.UTF_8)
                out += if (a.uppercase() == "NIL") Value.Nil else Value.Atom(a)
            }
            return out
        }
    }

    fun fetch(response: ByteArray): Pair<Int, Map<String, Value>>? {
        val v = values(response)
        if (v.size < 4 || v[0].atom != "*") return null
        val seq = v[1].atom?.toIntOrNull() ?: return null
        if (v[2].atom?.uppercase() != "FETCH") return null
        val l = v[3].list ?: return null
        val items = HashMap<String, Value>()
        var k = 0
        while (k + 1 < l.size) { l[k].atom?.let { items[it.uppercase()] = l[k + 1] }; k += 2 }
        return seq to items
    }

    data class Summary(val uid: Long, val seen: Boolean, val from: String, val subject: String, val date: String, val messageID: String)

    fun summary(items: Map<String, Value>): Summary? {
        val uid = items["UID"]?.atom?.toLongOrNull() ?: return null
        val flags = items["FLAGS"]?.list?.mapNotNull { it.atom?.lowercase() } ?: emptyList()
        val env = items["ENVELOPE"]?.list ?: emptyList()
        fun s(i: Int) = if (i < env.size) env[i].text ?: "" else ""
        val from = if (env.size > 2) address(env[2]) else ""
        return Summary(uid, "\\seen" in flags, from, Mime.words(s(1)), s(0), s(9))
    }

    fun address(v: Value): String {
        val a = v.list?.firstOrNull()?.list ?: return ""
        if (a.size < 4) return ""
        val name = Mime.words(a[0].text ?: "").trim(' ')
        val box = a[2].text ?: ""; val host = a[3].text ?: ""
        val addr = if (host.isEmpty()) box else "$box@$host"
        return if (name.isEmpty()) addr else "${name.replace("\"", "")} <$addr>"
    }

    fun list(response: ByteArray): Pair<List<String>, String>? {
        val v = values(response)
        if (v.size < 5 || v[0].atom != "*" || (v[1].atom?.uppercase() ?: "") !in listOf("LIST", "XLIST")) return null
        val flags = v[2].list ?: return null
        val name = v[4].text ?: return null
        return flags.mapNotNull { it.atom?.lowercase() } to name
    }

    fun search(response: ByteArray): List<Long>? {
        val v = values(response)
        if (v.size < 2 || v[0].atom != "*" || v[1].atom?.uppercase() != "SEARCH") return null
        return v.drop(2).mapNotNull { it.atom?.toLongOrNull() }
    }

    fun exists(response: ByteArray): Int? {
        val v = values(response)
        if (v.size < 3 || v[0].atom != "*" || v[2].atom?.uppercase() != "EXISTS") return null
        return v[1].atom?.toIntOrNull()
    }

    fun code(response: ByteArray, name: String): String? {
        val s = String(response, Charsets.UTF_8)
        val r = s.indexOf("[$name ", ignoreCase = true)
        if (r < 0) return null
        val rest = s.substring(r + name.length + 2)
        val e = rest.indexOf(']')
        return if (e < 0) null else rest.substring(0, e)
    }

    fun capabilities(response: ByteArray): List<String>? {
        val s = String(response, Charsets.UTF_8).trim()
        if (s.uppercase().startsWith("* CAPABILITY ")) return s.drop(13).split(" ").filter { it.isNotEmpty() }.map { it.uppercase() }
        return code(response, "CAPABILITY")?.split(" ")?.filter { it.isNotEmpty() }?.map { it.uppercase() }
    }

    fun quote(s: String): String? {
        if (!s.toByteArray().all { (it.toInt() and 0xFF) in 32 until 127 }) return null
        return "\"" + s.replace("\\", "\\\\").replace("\"", "\\\"") + "\""
    }

    data class Status(val ok: Boolean, val kind: String, val text: String)

    fun status(line: ByteArray, tag: String): Status? {
        val s = String(line, Charsets.UTF_8).trim()
        if (!s.startsWith("$tag ")) return null
        val rest = s.drop(tag.length + 1)
        val kind = rest.takeWhile { it != ' ' }.uppercase()
        var text = rest.drop(kind.length).trim(' ')
        if (text.startsWith("[")) {
            val close = text.indexOf(']')
            if (close >= 0) { val t = text.substring(close + 1).trim(' '); if (t.isNotEmpty()) text = t }
        }
        return Status(kind == "OK", kind, text)
    }
}

/** SMTP pieces: replies, the DATA body, AUTH PLAIN. */
object Smtp {
    fun reply(lines: List<String>): Pair<Int, String>? {
        val last = lines.lastOrNull() ?: return null
        if (last.length < 3) return null
        val code = last.take(3).toIntOrNull() ?: return null
        if (!(last.length == 3 || last[3] == ' ')) return null
        return code to lines.joinToString("\n") { if (it.length > 4) it.drop(4) else "" }
    }

    fun data(message: ByteArray): ByteArray {
        val s = String(message, Charsets.UTF_8).replace("\r\n", "\n")
        val lines = s.split("\n").toMutableList()
        if (lines.lastOrNull() == "") lines.removeAt(lines.lastIndex)
        val body = lines.joinToString("\r\n") { if (it.startsWith(".")) ".$it" else it }
        return "$body\r\n.\r\n".toByteArray()
    }

    fun plain(user: String, password: String): String =
        java.util.Base64.getEncoder().encodeToString(byteArrayOf(0) + user.toByteArray() + byteArrayOf(0) + password.toByteArray())
}
