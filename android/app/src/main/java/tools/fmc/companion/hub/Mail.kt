package tools.fmc.companion.hub

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import tools.fmc.companion.SecureStore
import tools.fmc.companion.fetch
import tools.fmc.companion.hubkit.ChatsProto
import tools.fmc.companion.hubkit.Imap
import tools.fmc.companion.hubkit.Imap.atom
import tools.fmc.companion.hubkit.Imap.data
import tools.fmc.companion.hubkit.MailText
import tools.fmc.companion.hubkit.Mime
import tools.fmc.companion.hubkit.Smtp
import tools.fmc.companion.hubkit.bytes
import java.io.InputStream
import java.io.OutputStream
import java.net.InetSocketAddress
import java.net.Socket
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import java.time.ZonedDateTime
import javax.net.ssl.SSLSocket
import javax.net.ssl.SSLSocketFactory

// The watch's Mail app (the chats app in mail mode; iOS Mail.swift, MailGmail.swift, MailIMAP.swift). Mail comes from
// Gmail's REST API (the user's own Google OAuth client, PKCE) or any IMAP + SMTP account with an app password. Rows
// are the newest inbox threads (Gmail) or emails (IMAP); one opens as its latest email's text; quick replies that
// start with "• " are actions. While Mail is open on the watch the inbox is checked every minute.

class MailEntry(val id: String, val version: String, val from: String, val subject: String, var unread: Boolean)

class MailMessage(val from: String, val to: String, val replyTo: String?, val subject: String, val messageID: String,
                  val references: String, val text: String)

interface MailBackend {
    val label: String
    val configured: Boolean
    val address: String?
    suspend fun inbox(n: Int): List<MailEntry>
    suspend fun message(id: String): MailMessage
    suspend fun setRead(id: String, read: Boolean)
    suspend fun archive(id: String)
    suspend fun reply(id: String, to: String, subject: String, messageID: String, references: String, text: String)
    fun reset()
}

enum class MailKind(val title: String) { GMAIL("Gmail sign-in"), IMAP("IMAP account") }

object Mail : WatchService {
    override val app = "Mail"
    val quick = listOf("• Archive", "• Mark unread", "Thanks!", "Got it, will reply soon", "Sounds good", "On it")
    private const val THREADS = 11
    private const val POLL = 60_000L
    private const val NEW_MAIL = 1

    val gmail = GmailBackend()
    val imap = ImapBackend()

    private fun prefs() = Hub.context.getSharedPreferences("mail", Context.MODE_PRIVATE)
    var kind: MailKind
        get() = runCatching { MailKind.valueOf(prefs().getString("backend", "GMAIL")!!) }.getOrDefault(MailKind.GMAIL)
        set(v) { if (v != kind) { prefs().edit().putString("backend", v.name).apply(); restart() } }
    @Volatile var status: String? = null

    val backend: MailBackend get() = if (kind == MailKind.GMAIL) gmail else imap
    val configured get() = backend.configured

    private class Opened(val id: Int, val key: String, val title: String, val msgs: MutableList<ChatsProto.Bubble>,
                         val to: String, val subject: String, val messageID: String, val references: String)

    private var ids = ChatsProto.Ids(2)
    private var listed: List<MailEntry> = emptyList()
    private var opened: Opened? = null
    private val chain = Mutex()
    private var poller: Job? = null

    fun restart() {
        poller?.cancel()
        listed = emptyList(); opened = null
        ids = ChatsProto.Ids(2)
        status = null
        gmail.reset(); imap.reset()
    }

    override fun receive(context: Context, m: ByteArray) {
        val ask = ChatsProto.parse(m) ?: return
        enqueue { handle(ask) }
    }

    /** One job at a time: a chat's H and M messages must not interleave with another's. */
    private fun enqueue(job: suspend () -> Unit) { Hub.scope.launch { chain.withLock { job() } } }

    private suspend fun handle(ask: ChatsProto.Ask) {
        val backend = backend
        try {
            if (!backend.configured) return signInFirst(ask)
            when (ask) {
                is ChatsProto.Ask.Ready -> { refresh(); sendList(true); watch() }
                is ChatsProto.Ask.Open -> open(ask.id)
                is ChatsProto.Ask.Send -> send(ask.id, ask.text)
                else -> {}
            }
        } catch (e: Exception) {
            status = e.message
            runCatching { Hub.send(app, listOf(ChatsProto.append(text = "${backend.label} error: ${e.message}"))) }
        }
    }

    private suspend fun signInFirst(ask: ChatsProto.Ask) {
        val how = if (kind == MailKind.GMAIL) "Sign in with Google in CMFX on the phone (Hub › Mail)."
            else "Add your mail account in CMFX on the phone (Hub › Mail)."
        if (ask is ChatsProto.Ask.Open) Hub.send(app, ChatsProto.chat(0, "Mail", listOf(ChatsProto.Bubble(false, 0, how))))
        else Hub.send(app, ChatsProto.list(listOf(ChatsProto.Row(0, name = "Sign in", preview = "In CMFX on the phone"))))
    }

    private suspend fun sendList(withQuick: Boolean = false) {
        val new = ChatsProto.Row(NEW_MAIL, name = "New mail", preview = "Write one", isNew = true)
        val rows = listOf(new) + listed.map {
            ChatsProto.Row(ids.id(it.id), it.unread, MailText.name(it.from), it.subject.ifEmpty { "(no subject)" })
        }
        Hub.send(app, listOf(ChatsProto.picker("")) + ChatsProto.list(rows) + (if (withQuick) ChatsProto.quick(quick) else emptyList()))
    }

    private suspend fun sendPicker() {
        val seen = HashSet<String>()
        val rows = mutableListOf<ChatsProto.Row>()
        val mine = backend.address?.lowercase()
        for (e in listed) {
            val a = MailText.address(e.from).lowercase()
            if (a.isEmpty() || a == mine || !seen.add(a)) continue
            rows += ChatsProto.Row(ids.id("to:" + e.from), name = MailText.name(e.from), preview = a)
        }
        if (rows.isEmpty()) return Hub.send(app, ChatsProto.chat(NEW_MAIL, "New mail",
            listOf(ChatsProto.Bubble(false, 0, "No one to write to yet: the people who email you show here."))))
        Hub.send(app, listOf(ChatsProto.picker("New mail")) + ChatsProto.list(rows))
    }

    private suspend fun open(id: Int) {
        if (id == NEW_MAIL) return sendPicker()
        val key = ids.key(id) ?: return
        if (key.startsWith("to:")) {
            val to = key.drop(3)
            val o = Opened(id, key, "To " + MailText.name(to), mutableListOf(), to, "", "", "")
            opened = o
            return Hub.send(app, ChatsProto.chat(id, o.title, emptyList()))
        }
        val o = load(id, key)
        opened = o
        Hub.send(app, ChatsProto.chat(id, o.title, o.msgs))
        listed.firstOrNull { it.id == key && it.unread }?.let { backend.setRead(key, true); it.unread = false }
    }

    private suspend fun load(id: Int, key: String): Opened {
        val m = backend.message(key)
        val me = MailText.address(m.from).lowercase() == backend.address?.lowercase()
        val text = MailText.body(m.text).ifEmpty { "(no text)" }
        return Opened(id, key, MailText.name(m.from),
            ChatsProto.chunks(text).take(ChatsProto.maxMsgs).map { ChatsProto.Bubble(me, ChatsProto.plain, it) }.toMutableList(),
            if (me) m.to else (m.replyTo ?: m.from), m.subject, m.messageID, m.references)
    }

    private suspend fun send(id: Int, text: String) {
        val key = ids.key(id) ?: return
        if (key.startsWith("to:")) {
            if (ChatsProto.action(text) != null) return
            try {
                backend.reply("", key.drop(3), subject(text), "", "", text)
                refresh(); sendList()
            } catch (e: Exception) {
                Hub.send(app, listOf(ChatsProto.append(text = "Not sent: ${e.message}")))
            }
            return
        }
        val o = opened?.takeIf { it.id == id } ?: load(id, key)
        val action = ChatsProto.action(text)
        if (action != null) {
            val note = when (action) {
                "Archive" -> { backend.archive(key); "Archived" }
                "Mark unread" -> { backend.setRead(key, false); "Marked unread" }
                else -> null
            }
            Hub.send(app, ChatsProto.chat(id, o.title, o.msgs) + listOfNotNull(note?.let { ChatsProto.append(text = it) }))
            opened = o
            refresh(); sendList()
            return
        }
        try {
            backend.reply(key, o.to, o.subject, o.messageID, o.references, text)
            o.msgs += ChatsProto.Bubble(true, ChatsProto.plain, text)
            opened = o
        } catch (e: Exception) {
            Hub.send(app, ChatsProto.chat(id, o.title, o.msgs) + ChatsProto.append(text = "Not sent: ${e.message}"))
        }
    }

    /** A new email's subject: its first line, at most 40 characters, cut at a word. */
    fun subject(text: String): String {
        val line = text.lines().firstOrNull { it.isNotEmpty() } ?: text
        if (line.length <= 40) return line
        val cut = line.take(40)
        val sp = cut.lastIndexOf(' ')
        return (if (sp >= 0) cut.substring(0, sp) else cut) + "..."
    }

    private fun watch() {
        poller?.cancel()
        poller = Hub.scope.launch {
            while (isActive) {
                delay(POLL)
                if (!isActive || Hub.lastApp != app) break
                val ok = CompletableDeferred<Boolean>()
                enqueue { ok.complete(check()) }
                if (!ok.await()) break
            }
        }
    }

    private suspend fun check(): Boolean {
        val old = listed
        val seen = old.associate { it.id to it.version }
        fun sig(t: List<MailEntry>) = t.map { "${it.id} ${it.version} ${it.unread}" }
        val oldSig = sig(old)
        return try {
            refresh()
            listed.firstOrNull { it.unread && seen[it.id] != it.version }?.let { Hub.send(app, listOf(ChatsProto.buzz(ids.id(it.id)))) }
            if (sig(listed) != oldSig) sendList()
            else Hub.send(app, listOf(bytes('L'.code, minOf(listed.size, ChatsProto.maxRows))))
            true
        } catch (_: Exception) { false }
    }

    private suspend fun refresh() { listed = backend.inbox(THREADS) }

    override fun otherApp() { poller?.cancel() }
}

// ---- Gmail (REST, the user's own OAuth client, PKCE; redirect app.cmfx.android:/oauth2redirect)

class GmailBackend : MailBackend {
    companion object {
        const val SCOPE = "https://www.googleapis.com/auth/gmail.modify"
        const val REDIRECT = "app.cmfx.android:/oauth2redirect"
    }
    override val label = "Gmail"
    private fun store() = SecureStore(Hub.context)
    @Volatile var email: String? = null; private set
        get() = field ?: store()["google-email"]
    @Volatile var status: String? = null
    val signedIn get() = store()["google-refresh"] != null
    override val configured get() = signedIn
    override val address get() = email

    private val cache = HashMap<String, MailEntry>()
    override fun reset() { synchronized(cache) { cache.clear() } }

    override suspend fun inbox(n: Int): List<MailEntry> {
        if (email == null) profile()
        val r = call("GET", "/threads", listOf("labelIds" to "INBOX", "maxResults" to "$n")) as? JSONObject
        val out = mutableListOf<MailEntry>()
        val threads = r?.optJSONArray("threads") ?: JSONArray()
        for (i in 0 until threads.length()) {
            val t = threads.getJSONObject(i)
            val id = t.optString("id"); val history = t.optString("historyId")
            synchronized(cache) { cache[id] }?.takeIf { it.version == history }?.let { out += it; continue }
            val full = call("GET", "/threads/$id", listOf("format" to "metadata", "metadataHeaders" to "From", "metadataHeaders" to "Subject"))
                as? JSONObject ?: JSONObject()
            val msgs = objs(full.optJSONArray("messages"))
            val hs = msgs.map { headers(it.optJSONObject("payload") ?: JSONObject()) }
            val mine = email?.lowercase()
            val from = hs.lastOrNull { MailText.address(it["from"] ?: "").lowercase() != mine }?.get("from") ?: hs.lastOrNull()?.get("from") ?: ""
            out += MailEntry(id, history, from, hs.firstOrNull()?.get("subject") ?: "", msgs.any { "UNREAD" in labels(it) })
        }
        synchronized(cache) { cache.clear(); out.forEach { cache[it.id] = it } }
        return out
    }

    override suspend fun message(id: String): MailMessage {
        val t = call("GET", "/threads/$id", listOf("format" to "full")) as? JSONObject ?: JSONObject()
        val msgs = objs(t.optJSONArray("messages")).filter { "DRAFT" !in labels(it) }
        val last = msgs.lastOrNull() ?: throw HubError("Empty thread")
        val payload = last.optJSONObject("payload") ?: JSONObject()
        val h = headers(payload)
        val first = headers(msgs.first().optJSONObject("payload") ?: JSONObject())
        val text = text(payload) ?: last.optString("snippet").takeIf { it.isNotEmpty() }?.let(MailText::strip) ?: ""
        return MailMessage(h["from"] ?: "", h["to"] ?: "", h["reply-to"], first["subject"] ?: h["subject"] ?: "",
            h["message-id"] ?: "", h["references"] ?: "", text)
    }

    override suspend fun setRead(id: String, read: Boolean) =
        modify(id, if (read) emptyList() else listOf("UNREAD"), if (read) listOf("UNREAD") else emptyList())

    override suspend fun archive(id: String) = modify(id, emptyList(), listOf("INBOX"))

    override suspend fun reply(id: String, to: String, subject: String, messageID: String, references: String, text: String) {
        val raw = b64url(MailText.reply(to, subject, messageID, references, text))
        val body = JSONObject().put("raw", raw)
        if (id.isNotEmpty()) body.put("threadId", id)
        call("POST", "/messages/send", body = body)
    }

    private fun objs(a: JSONArray?) = (0 until (a?.length() ?: 0)).mapNotNull { a!!.optJSONObject(it) }
    private fun labels(m: JSONObject): List<String> = m.optJSONArray("labelIds")?.let { a -> (0 until a.length()).map { a.getString(it) } } ?: emptyList()
    private fun headers(payload: JSONObject): Map<String, String> =
        objs(payload.optJSONArray("headers")).associate { it.optString("name").lowercase() to it.optString("value") }

    private fun text(payload: JSONObject): String? {
        fun find(p: JSONObject, mime: String): String? {
            if (p.optString("mimeType").lowercase() == mime) {
                p.optJSONObject("body")?.optString("data")?.takeIf { it.isNotEmpty() }?.let { d ->
                    runCatching { Base64.decode(d, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING) }.getOrNull()?.let { return String(it) }
                }
            }
            for (part in objs(p.optJSONArray("parts"))) find(part, mime)?.let { return it }
            return null
        }
        return find(payload, "text/plain") ?: find(payload, "text/html")?.let(MailText::strip)
    }

    private suspend fun modify(id: String, add: List<String>, remove: List<String>) {
        call("POST", "/threads/$id/modify", body = JSONObject().put("addLabelIds", JSONArray(add)).put("removeLabelIds", JSONArray(remove)))
    }

    private suspend fun profile() {
        val p = call("GET", "/profile") as? JSONObject ?: JSONObject()
        email = p.optString("emailAddress").ifEmpty { null }
        store()["google-email"] = email
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private suspend fun call(method: String, path: String, query: List<Pair<String, String>> = emptyList(), body: JSONObject? = null): Any? {
        val token = fresh()
        val q = if (query.isEmpty()) "" else "?" + query.joinToString("&") { "${enc(it.first)}=${enc(it.second)}" }
        val headers = mutableListOf("Authorization" to "Bearer $token")
        if (body != null) headers += "Content-Type" to "application/json"
        val (code, data) = fetch("https://gmail.googleapis.com/gmail/v1/users/me$path$q", 15_000, 8 shl 20, method,
            body?.toString()?.toByteArray() ?: ByteArray(0), headers)
        if (code == 401) store()["google-expires"] = "0"
        if (code !in 200..299) throw HubError("Gmail $code")
        if (data.isEmpty()) return JSONObject()
        val s = String(data).trim()
        return if (s.startsWith("[")) JSONArray(s) else JSONObject(s)
    }

    private suspend fun fresh(): String {
        val s = store()
        val token = s["google-access"]
        val expires = s["google-expires"]?.toDoubleOrNull() ?: 0.0
        if (token != null && expires - System.currentTimeMillis() / 1000.0 > 60) return token
        val refresh = s["google-refresh"] ?: throw HubError.notSignedIn
        tokens(mapOf("grant_type" to "refresh_token", "refresh_token" to refresh))
        return s["google-access"] ?: throw HubError.notSignedIn
    }

    private suspend fun tokens(form: Map<String, String>) {
        val f = form + ("client_id" to Secrets.googleClient)
        val (code, data) = fetch("https://oauth2.googleapis.com/token", 15_000, 1 shl 20, "POST",
            f.entries.joinToString("&") { "${it.key}=${enc(it.value)}" }.toByteArray(),
            listOf("Content-Type" to "application/x-www-form-urlencoded"))
        val j = runCatching { JSONObject(String(data)) }.getOrNull()
        val access = j?.optString("access_token")?.takeIf { it.isNotEmpty() }
        if (code != 200 || access == null) throw HubError("Google sign-in failed")
        val s = store()
        s["google-access"] = access
        s["google-expires"] = "${System.currentTimeMillis() / 1000.0 + j.optInt("expires_in", 3600)}"
        j.optString("refresh_token").takeIf { it.isNotEmpty() }?.let { s["google-refresh"] = it }
    }

    private var pending: CompletableDeferred<Uri>? = null

    /** From MainActivity: the redirect (app.cmfx.android:/oauth2redirect?code=…). */
    fun redirected(uri: Uri) { pending?.complete(uri) }

    suspend fun signIn(context: Context) {
        status = null
        if (Secrets.googleClient.isEmpty()) { status = "Enter your Google OAuth client ID first."; return }
        val verifier = b64url(ByteArray(48).also { SecureRandom().nextBytes(it) })
        val challenge = b64url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        val url = Uri.parse("https://accounts.google.com/o/oauth2/v2/auth").buildUpon()
            .appendQueryParameter("client_id", Secrets.googleClient).appendQueryParameter("response_type", "code")
            .appendQueryParameter("redirect_uri", REDIRECT).appendQueryParameter("scope", SCOPE)
            .appendQueryParameter("code_challenge_method", "S256").appendQueryParameter("code_challenge", challenge).build()
        val wait = CompletableDeferred<Uri>()
        pending = wait
        context.startActivity(Intent(Intent.ACTION_VIEW, url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            val back = wait.await()
            val code = back.getQueryParameter("code") ?: throw HubError(back.getQueryParameter("error") ?: "Not signed in.")
            tokens(mapOf("grant_type" to "authorization_code", "code" to code, "redirect_uri" to REDIRECT, "code_verifier" to verifier))
            profile()
            Mail.restart()
        } catch (e: Exception) {
            status = e.message
        } finally { pending = null }
    }

    fun signOut() {
        val s = store()
        s["google-refresh"]?.let { r ->
            Hub.scope.launch { runCatching { fetch("https://oauth2.googleapis.com/revoke?token=${enc(r)}", method = "POST") } }
        }
        for (k in listOf("google-access", "google-refresh", "google-expires", "google-email")) s[k] = null
        email = null
        Mail.restart()
    }

    private fun b64url(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP or Base64.NO_PADDING or Base64.URL_SAFE)
}

// ---- IMAP + SMTP

data class ImapAccount(val email: String = "", val imapHost: String = "", val imapPort: Int = 993,
                       val smtpHost: String = "", val smtpPort: Int = 465) {
    val complete get() = email.contains("@") && imapHost.isNotEmpty() && smtpHost.isNotEmpty()
    val gmail get() = imapHost.lowercase().let { it.endsWith("gmail.com") || it.endsWith("googlemail.com") }

    fun json() = JSONObject().put("email", email).put("imapHost", imapHost).put("imapPort", imapPort)
        .put("smtpHost", smtpHost).put("smtpPort", smtpPort).toString()

    companion object {
        data class Preset(val imap: String, val imapPort: Int, val smtp: String, val smtpPort: Int)
        private fun domain(email: String) = email.substringAfterLast('@', "").lowercase()

        fun preset(email: String): Preset? = when (domain(email)) {
            "gmail.com", "googlemail.com" -> Preset("imap.gmail.com", 993, "smtp.gmail.com", 465)
            "icloud.com", "me.com", "mac.com" -> Preset("imap.mail.me.com", 993, "smtp.mail.me.com", 587)
            "yahoo.com", "ymail.com", "rocketmail.com" -> Preset("imap.mail.yahoo.com", 993, "smtp.mail.yahoo.com", 465)
            "zoho.com", "zohomail.com" -> Preset("imap.zoho.com", 993, "smtp.zoho.com", 465)
            "fastmail.com", "fastmail.fm" -> Preset("imap.fastmail.com", 993, "smtp.fastmail.com", 465)
            else -> null
        }

        /** Outlook, Hotmail and Live no longer take a password over IMAP. */
        fun unsupported(email: String): Boolean {
            val d = domain(email)
            return listOf("outlook.com", "hotmail.com", "live.com", "msn.com").any { d == it || d.startsWith(it.dropLast(4) + ".") }
        }

        private fun store() = SecureStore(Hub.context)
        var saved: ImapAccount?
            get() = store()["imap-account"]?.let { s ->
                runCatching { JSONObject(s).let { ImapAccount(it.optString("email"), it.optString("imapHost"), it.optInt("imapPort", 993),
                    it.optString("smtpHost"), it.optInt("smtpPort", 465)) } }.getOrNull()
            }
            set(v) { store()["imap-account"] = v?.json() }
        var password: String?
            get() = store()["imap-password"]?.ifEmpty { null }
            set(v) { store()["imap-password"] = v?.ifEmpty { null } }
    }
}

class MailNetError(message: String, val server: Boolean = false, val refused: Boolean = false) : Exception(message)

/** A byte stream to a mail server over TLS: from the start, or plain until [startTLS]. Blocking, on Dispatchers.IO. */
class MailSocket(val host: String, val port: Int, val implicitTLS: Boolean) {
    var timeoutMs = 20_000
    private var sock: Socket? = null
    private var input: InputStream? = null
    private var output: OutputStream? = null

    suspend fun open() = withContext(Dispatchers.IO) {
        try {
            val raw = Socket()
            raw.connect(InetSocketAddress(host, port), timeoutMs)
            raw.soTimeout = timeoutMs
            val s = if (implicitTLS) tls(raw) else raw
            sock = s; input = s.getInputStream(); output = s.getOutputStream()
        } catch (e: java.net.SocketTimeoutException) { throw MailNetError("$host did not answer in time.") }
    }

    private fun tls(raw: Socket): Socket {
        val s = (SSLSocketFactory.getDefault() as SSLSocketFactory).createSocket(raw, host, port, true) as SSLSocket
        val p = s.sslParameters; p.endpointIdentificationAlgorithm = "HTTPS"; s.sslParameters = p
        s.startHandshake()
        return s
    }

    suspend fun write(d: ByteArray) = withContext(Dispatchers.IO) {
        val o = output ?: throw MailNetError("$host closed the connection.")
        o.write(d); o.flush()
    }

    suspend fun read(): ByteArray = withContext(Dispatchers.IO) {
        val i = input ?: throw MailNetError("$host closed the connection.")
        val buf = ByteArray(65536)
        val n = try { i.read(buf) } catch (e: java.net.SocketTimeoutException) { throw MailNetError("$host did not answer in time.") }
        if (n <= 0) throw MailNetError("$host closed the connection.")
        buf.copyOf(n)
    }

    suspend fun startTLS() = withContext(Dispatchers.IO) {
        val raw = sock ?: throw MailNetError("STARTTLS needs a connection", refused = true)
        val s = tls(raw)
        sock = s; input = s.getInputStream(); output = s.getOutputStream()
    }

    fun close() { runCatching { sock?.close() }; sock = null; input = null; output = null }
}

/** One IMAP connection, reused; it reconnects when the link broke. Calls don't overlap (Mail runs one job at a time). */
class ImapClient(val account: ImapAccount, private val password: String) {
    private var sock: MailSocket? = null
    private var reader = Imap.Reader()
    private var tagN = 0
    var caps: Set<String> = emptySet(); private set
    private var validity: String? = null
    private var exists = 0
    private var archiveBox: String? = null
    private var sentBox: String? = null
    private var sentLooked = false

    sealed interface Arg { class Raw(val s: String) : Arg; class Str(val s: String) : Arg; class Lit(val d: ByteArray) : Arg }
    private fun raw(s: String) = Arg.Raw(s)
    private fun str(s: String) = Arg.Str(s)

    suspend fun connect() {
        close()
        val s = MailSocket(account.imapHost, account.imapPort, account.imapPort != 143)
        sock = s
        reader = Imap.Reader()
        s.open()
        val hello = response()
        val head = String(hello.copyOf(minOf(10, hello.size))).uppercase()
        if (head.startsWith("* BYE")) throw MailNetError("IMAP: " + String(hello).drop(6).trim(), server = true)
        if (!s.implicitTLS) {
            run(listOf(raw("STARTTLS")))
            s.startTLS()
            reader = Imap.Reader()
        }
        if (!head.startsWith("* PREAUTH")) {
            try { run(listOf(raw("LOGIN "), str(account.email), raw(" "), str(password))) }
            catch (e: MailNetError) { if (e.server) throw MailNetError(e.message ?: "", refused = true) else throw e }
        }
        for (r in run(listOf(raw("CAPABILITY")))) Imap.capabilities(r)?.let { caps = it.toSet() }
    }

    fun close() { sock?.close(); sock = null; validity = null }

    suspend fun logout() { runCatching { run(listOf(raw("LOGOUT"))) }; close() }

    private suspend fun <T> live(op: suspend () -> T): T {
        if (sock == null) connect()
        return try { op() } catch (e: MailNetError) {
            if (e.server || e.refused) throw e
            connect(); op()
        } catch (e: java.io.IOException) { connect(); op() }
    }

    private suspend fun response(): ByteArray {
        val s = sock ?: throw MailNetError("${account.imapHost} closed the connection.")
        while (true) { reader.next()?.let { return it }; reader.feed(s.read()) }
    }

    suspend fun run(args: List<Arg>): List<ByteArray> {
        val s = sock ?: throw MailNetError("${account.imapHost} closed the connection.")
        tagN++
        val tag = "C$tagN"
        val plus = "LITERAL+" in caps
        val pieces = mutableListOf(java.io.ByteArrayOutputStream().apply { write("$tag ".toByteArray()) })
        fun lit(d: ByteArray) {
            pieces.last().write("{${d.size}${if (plus) "+" else ""}}\r\n".toByteArray())
            pieces += java.io.ByteArrayOutputStream().apply { write(d) }
        }
        for (a in args) when (a) {
            is Arg.Raw -> pieces.last().write(a.s.toByteArray())
            is Arg.Str -> Imap.quote(a.s)?.let { pieces.last().write(it.toByteArray()) } ?: lit(a.s.toByteArray())
            is Arg.Lit -> lit(a.d)
        }
        pieces.last().write("\r\n".toByteArray())
        val untagged = mutableListOf<ByteArray>()
        for ((i, p) in pieces.withIndex()) {
            if (i > 0 && !plus) while (true) {
                val r = response()
                if (r.isNotEmpty() && r[0] == '+'.code.toByte()) break
                Imap.status(r, tag)?.let { throw MailNetError("IMAP: " + it.text, server = true) }
                untagged += r
            }
            s.write(p.toByteArray())
        }
        while (true) {
            val r = response()
            Imap.status(r, tag)?.let { st ->
                if (!st.ok) throw MailNetError("IMAP: " + st.text.ifEmpty { st.kind }, server = true)
                return untagged
            }
            if (r.isNotEmpty() && r[0] == '+'.code.toByte()) continue
            untagged += r
        }
    }

    private suspend fun select() {
        var v: String? = null
        exists = 0
        for (r in run(listOf(raw("SELECT INBOX")))) {
            Imap.exists(r)?.let { exists = it }
            Imap.code(r, "UIDVALIDITY")?.let { v = it }
        }
        validity = v ?: "0"
    }

    suspend fun inbox(n: Int): List<Pair<String, Imap.Summary>> = live {
        select()
        if (exists <= 0) return@live emptyList()
        val lo = maxOf(1, exists - n + 1)
        val rs = run(listOf(raw("FETCH $lo:$exists (UID FLAGS ENVELOPE)")))
        val v = validity ?: "0"
        rs.mapNotNull { r -> Imap.fetch(r)?.let { Imap.summary(it.second) } }.sortedByDescending { it.uid }.take(n).map { "$v.${it.uid}" to it }
    }

    private fun uid(key: String): Long {
        val p = key.split(".")
        val u = if (p.size == 2) p[1].toLongOrNull() else null
        if (u == null) throw MailNetError("Unknown email", server = true)
        if (validity != null && validity != p[0]) throw MailNetError("The inbox changed; open Mail again.", server = true)
        return u
    }

    private suspend fun selected() { if (validity == null) select() }

    suspend fun body(key: String): ByteArray = live {
        selected()
        val u = uid(key)
        for (r in run(listOf(raw("UID FETCH $u (UID BODY.PEEK[]<0.65536>)")))) {
            val f = Imap.fetch(r) ?: continue
            f.second.entries.firstOrNull { it.key.startsWith("BODY[") }?.value?.data?.let { return@live it }
        }
        throw MailNetError("That email is no longer in the inbox.", server = true)
    }

    suspend fun flag(key: String, seen: Boolean) = live {
        selected()
        run(listOf(raw("UID STORE ${uid(key)} ${if (seen) "+" else "-"}FLAGS.SILENT (\\Seen)")))
        Unit
    }

    suspend fun archive(key: String) = live {
        selected()
        val u = uid(key)
        val box = archiveMailbox()
        if ("MOVE" in caps) run(listOf(raw("UID MOVE $u "), str(box)))
        else {
            run(listOf(raw("UID COPY $u "), str(box)))
            run(listOf(raw("UID STORE $u +FLAGS.SILENT (\\Deleted)")))
            run(listOf(raw(if ("UIDPLUS" in caps) "UID EXPUNGE $u" else "EXPUNGE")))
        }
        Unit
    }

    suspend fun saveSent(message: ByteArray) = live {
        val box = sentMailbox() ?: return@live
        run(listOf(raw("APPEND "), str(box), raw(" (\\Seen) "), Arg.Lit(message)))
        Unit
    }

    private suspend fun mailboxes() = run(listOf(raw("LIST \"\" \"*\""))).mapNotNull(Imap::list)

    private suspend fun archiveMailbox(): String {
        archiveBox?.let { return it }
        val all = mailboxes()
        val found = all.firstOrNull { "\\archive" in it.first }?.second
            ?: all.firstOrNull { "\\all" in it.first || it.second == "[Gmail]/All Mail" || it.second == "[Google Mail]/All Mail" }?.second
            ?: all.firstOrNull { val l = it.second.lowercase(); l == "archive" || l.endsWith(".archive") || l.endsWith("/archive") }?.second
        if (found != null) { archiveBox = found; return found }
        archiveBox = try { run(listOf(raw("CREATE "), str("Archive"))); "Archive" }
        catch (e: MailNetError) { if (!e.server) throw e; run(listOf(raw("CREATE "), str("INBOX.Archive"))); "INBOX.Archive" }
        return archiveBox!!
    }

    private suspend fun sentMailbox(): String? {
        if (sentLooked) return sentBox
        val all = mailboxes()
        val names = listOf("sent", "sent messages", "sent items", "sent mail", "inbox.sent")
        sentBox = all.firstOrNull { "\\sent" in it.first }?.second ?: all.firstOrNull { it.second.lowercase() in names }?.second
        sentLooked = true
        return sentBox
    }
}

/** One SMTP session per send: connect, EHLO, (STARTTLS, EHLO), AUTH, then the mail. */
object SmtpClient {
    suspend fun send(account: ImapAccount, password: String, to: List<String>, message: ByteArray) =
        session(account, password) { say ->
            say("MAIL FROM:<${account.email}>", listOf(250), null)
            for (r in to) say("RCPT TO:<$r>", listOf(250, 251), null)
            say("DATA", listOf(354), null)
            say(null, listOf(250), Smtp.data(message))
        }

    suspend fun test(account: ImapAccount, password: String) = session(account, password) { }

    private suspend fun session(account: ImapAccount, password: String,
                                body: suspend (say: suspend (String?, List<Int>, ByteArray?) -> Unit) -> Unit) {
        val implicit = account.smtpPort == 465
        val s = MailSocket(account.smtpHost, account.smtpPort, implicit)
        try {
            s.open()
            var reader = Imap.Reader()
            suspend fun reply(): Pair<Int, String> {
                val lines = mutableListOf<String>()
                while (true) {
                    while (true) { val l = reader.line() ?: break; lines += l; Smtp.reply(lines)?.let { return it } }
                    reader.feed(s.read())
                }
            }
            suspend fun say(line: String?, want: List<Int>, raw: ByteArray? = null) {
                line?.let { s.write("$it\r\n".toByteArray()) }
                raw?.let { s.write(it) }
                val r = reply()
                if (r.first !in want) throw MailNetError("SMTP: ${r.first} ${r.second.replace("\n", " ")}", server = true)
            }
            suspend fun ehlo(): String {
                s.write("EHLO [127.0.0.1]\r\n".toByteArray())
                val r = reply()
                if (r.first != 250) throw MailNetError("SMTP: ${r.first} ${r.second}", server = true)
                return r.second.uppercase()
            }
            val hello = reply()
            if (hello.first != 220) throw MailNetError("SMTP: ${hello.first} ${hello.second}", server = true)
            var ext = ehlo()
            if (!implicit) {
                if (!ext.contains("STARTTLS")) throw MailNetError("SMTP: ${account.smtpHost} does not offer STARTTLS.", refused = true)
                say("STARTTLS", listOf(220))
                s.startTLS()
                reader = Imap.Reader()
                ext = ehlo()
            }
            val auth = ext.split("\n").firstOrNull { it.startsWith("AUTH") } ?: ""
            try {
                if (auth.contains("PLAIN") || !auth.contains("LOGIN")) say("AUTH PLAIN " + Smtp.plain(account.email, password), listOf(235))
                else {
                    say("AUTH LOGIN", listOf(334))
                    say(java.util.Base64.getEncoder().encodeToString(account.email.toByteArray()), listOf(334))
                    say(java.util.Base64.getEncoder().encodeToString(password.toByteArray()), listOf(235))
                }
            } catch (e: MailNetError) { throw MailNetError(e.message ?: "", refused = true) }
            body { line, want, raw -> say(line, want, raw) }
            runCatching { say("QUIT", listOf(221)) }
        } finally { s.close() }
    }
}

class ImapBackend : MailBackend {
    override val label = "Mail"
    @Volatile var account: ImapAccount? = null; private set
        get() = field ?: ImapAccount.saved.also { field = it }
    private var client: ImapClient? = null

    override val configured get() = account?.complete == true && ImapAccount.password != null
    override val address get() = account?.email

    fun save(a: ImapAccount, password: String?) {
        ImapAccount.saved = a
        if (password != null) ImapAccount.password = password
        account = a
        Mail.restart()
    }

    fun remove() {
        ImapAccount.saved = null
        ImapAccount.password = null
        account = null
        Mail.restart()
    }

    override fun reset() {
        val c = client
        client = null
        if (c != null) Hub.scope.launch { c.logout() }
    }

    private fun live(): ImapClient {
        val a = account?.takeIf { it.complete } ?: throw HubError.notSignedIn
        val pw = ImapAccount.password ?: throw HubError.notSignedIn
        client?.takeIf { it.account == a }?.let { return it }
        return ImapClient(a, pw).also { client = it }
    }

    override suspend fun inbox(n: Int) = live().inbox(n).map { (k, s) -> MailEntry(k, k, s.from, s.subject, !s.seen) }

    override suspend fun message(id: String): MailMessage {
        val p = Mime.parse(live().body(id))
        return MailMessage(p.header("from") ?: "", p.header("to") ?: "", p.header("reply-to"), p.header("subject") ?: "",
            p.raw("message-id") ?: "", p.raw("references") ?: "", Mime.text(p) ?: "")
    }

    override suspend fun setRead(id: String, read: Boolean) = live().flag(id, read)
    override suspend fun archive(id: String) = live().archive(id)

    override suspend fun reply(id: String, to: String, subject: String, messageID: String, references: String, text: String) {
        val c = live()
        val pw = ImapAccount.password ?: throw HubError.notSignedIn
        val a = c.account
        val raw = MailText.reply(to, subject, messageID, references, text, a.email, ZonedDateTime.now(), MailText.newID(a.email))
        SmtpClient.send(a, pw, listOf(MailText.address(to)), raw)
        if (!a.gmail && "X-GM-EXT-1" !in c.caps) runCatching { c.saveSent(raw) }
    }

    companion object {
        /** Signs in to both servers: null when both work, else what went wrong. */
        suspend fun test(a: ImapAccount, password: String): String? {
            val c = ImapClient(a, password)
            try {
                c.connect()
                c.run(listOf(ImapClient.Arg.Raw("SELECT INBOX")))
                c.logout()
            } catch (e: Exception) {
                c.close()
                return "IMAP (${a.imapHost}): ${e.message}"
            }
            return try { SmtpClient.test(a, password); null } catch (e: Exception) { "SMTP (${a.smtpHost}): ${e.message}" }
        }
    }
}
