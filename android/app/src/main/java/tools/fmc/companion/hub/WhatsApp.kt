package tools.fmc.companion.hub

import android.content.Context
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaFormat
import android.os.PowerManager
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import tools.fmc.companion.hubkit.ChatsProto
import tools.fmc.companion.hubkit.OggOpus
import tools.fmc.companion.hubkit.SpeakerTune
import wabridge.Listener
import wabridge.Wabridge
import java.io.File
import java.time.Instant
import java.time.ZoneId

// The watch's WhatsApp app (the chats app; iOS WhatsApp.swift). CMFX is a WhatsApp linked device, like WhatsApp Web:
// whatsmeow (Go, MPL-2.0) built with gomobile as WABridge (ios/WABridge; android/wabridge.sh), its session and a small
// chat store in the app's files/WhatsApp (what linking needs: the same as iOS keeps).
// Battery: on demand. Online only when the watch app talks, offline 60 s after its last message or at once when
// another watch app talks. Keep chats up to date (off by default): a short catch-up at most every 15 minutes while
// CMFX runs (its watch service), never in battery saver, online until WhatsApp says the offline messages are in.

object WhatsApp : WatchService {
    override val app = "WhatsApp"
    val quick = listOf("OK", "On my way", "Call you later", "Yes", "No", "Thanks!")
    private const val IDLE = 60_000L
    private const val INFO = 1
    private const val NEW_CHAT = 0
    /** The picker's rows: search (typed on the watch's keyboard) and the next page of contacts. */
    private const val SEARCH = 250
    private const val MORE = 251
    /** Contacts a picker page shows (with its Search and More rows: the watch's 12). */
    private const val PER_PAGE = 10
    private const val SYNC_EVERY = 15 * 60_000L

    /** The bridge in this build (CI builds it; a local build has a stand-in). */
    val available: Boolean = runCatching { Wabridge::class.java.getField("STUB") }.isFailure

    private fun prefs() = Hub.context.getSharedPreferences("whatsapp", Context.MODE_PRIVATE)

    /** The link page's state. */
    data class Ui(val linked: Boolean = false, val me: String = "", val connection: String = "disconnected", val code: String? = null,
                  val pairing: Boolean = false, val status: String? = null, val lastSync: Long = 0)
    private val _ui = kotlinx.coroutines.flow.MutableStateFlow(Ui())
    val ui: kotlinx.coroutines.flow.StateFlow<Ui> = _ui
    private fun ui(f: (Ui) -> Ui) { _ui.value = f(_ui.value) }

    var keepSynced: Boolean
        get() = prefs().getBoolean("keepSynced", false)
        set(v) { prefs().edit().putBoolean("keepSynced", v).apply(); if (v) syncLoop() else syncer?.cancel() }

    private val one = Dispatchers.Default.limitedParallelism(1)
    private var opened = false
    private var ids = ChatsProto.Ids(2, 249)
    private val names = HashMap<String, String>()
    private var open: Int? = null
    @Volatile var live = false; private set
    private val chain = Mutex()
    private var idleJob: Job? = null
    private val syncWaiters = mutableListOf<CompletableDeferred<Unit>>()
    private var pageShown = false
    private var connecting: kotlinx.coroutines.Deferred<Boolean>? = null
    private var catchingUp = false
    private var lastTry = 0L
    private var syncer: Job? = null

    private val events = object : Listener {
        override fun onMessage(jid: String?) { jid?.let { j -> Hub.scope.launch(one) { incoming(j) } } }
        override fun onState(s: String?) { s?.let { v -> Hub.scope.launch(one) { changed(v) } } }
        override fun onReceipt(jid: String?) { jid?.let { j -> Hub.scope.launch(one) { receipts(j) } } }
        override fun onPresence(jid: String?, online: Boolean) { jid?.let { j -> Hub.scope.launch(one) { presence(j, online) } } }
        override fun onTyping(jid: String?, what: Long) { jid?.let { j -> Hub.scope.launch(one) { typing(j, what.toInt()) } } }
        override fun onCatchUp(done: Long, total: Long) { Hub.scope.launch(one) { catchUp(done.toInt(), total.toInt()) } }
    }

    /** Go's calls block (the network): on the IO threads. */
    private suspend fun <T> go(f: () -> T): T = withContext(Dispatchers.IO) { f() }

    // ---- bridge

    /** Opens the session and chat store (nothing goes online). */
    private fun openBridge(): Boolean {
        if (opened) return true
        val dir = File(Hub.context.filesDir, "WhatsApp").apply { mkdirs() }
        try { Wabridge.open(dir.path) } catch (e: Exception) { ui { it.copy(status = e.message) }; return false }
        Wabridge.setListener(events)
        opened = true
        refresh()
        return true
    }

    /** At launch: the link state for the page (and the catch-ups, when on). */
    fun init() {
        Hub.scope.launch(one) {
            ui { it.copy(linked = prefs().getBoolean("linked", false), lastSync = prefs().getLong("lastSync", 0)) }
            if (keepSynced) syncLoop()
        }
    }

    private fun refresh() {
        if (!opened) return
        val linked = Wabridge.linked()
        prefs().edit().putBoolean("linked", linked).apply()
        ui { it.copy(linked = linked, me = Wabridge.me(), connection = Wabridge.state()) }
    }

    private val linked get() = _ui.value.linked
    private fun state() = if (opened) Wabridge.state() else "disconnected"

    private suspend fun changed(s: String) {
        when (s) {
            "connected" -> if (live) enqueue { out(listOf(ChatsProto.sync(55))); if (open != NEW_CHAT) sendList() }
            "synced" -> {
                wakeWaiters()
                if (live) enqueue {
                    out(listOf(ChatsProto.sync(100)))
                    if (open != NEW_CHAT) sendList()
                    val id = open
                    val jid = id?.let { ids.key(it) }
                    if (id != null && id != INFO && jid != null) {
                        out(opened(id, jid))
                        who(id, jid)
                        go { Wabridge.markRead(jid) }
                        Hub.scope.launch(Dispatchers.IO) { Wabridge.watch(jid) }
                    }
                }
            }
            "paired" -> { ui { it.copy(code = null, pairing = false, status = "Linked. Your recent chats are coming in.") }; touch() }
            "pair-failed" -> if (_ui.value.pairing) {
                ui { it.copy(pairing = false, code = null, status = "Linking did not finish (the code is good for about 2 minutes). Try again.") }
                goOffline()
            }
            "logged-out" -> { ui { it.copy(status = "Unlinked from WhatsApp on the phone.") }; names.clear() }
            "chats" -> if (live) enqueue { if (open != NEW_CHAT) sendList() }
        }
        refresh()
    }

    private fun startConnect() {
        if (connecting != null || !openBridge() || !linked || Wabridge.state() == "synced") return
        if (live) enqueue { out(listOf(ChatsProto.sync(15))) }
        val d = CompletableDeferred<Boolean>()
        connecting = d
        Hub.scope.launch(one) { d.complete(connectNow()); connecting = null }
    }

    private suspend fun online(limit: Long = 12_000): Boolean {
        if (!openBridge() || !linked) return false
        if (Wabridge.state() == "synced") return true
        startConnect()
        val t = connecting ?: return Wabridge.state() != "disconnected"
        return withTimeoutOrNull(limit) { t.await() } ?: false
    }

    private suspend fun connectNow(): Boolean {
        if (!openBridge() || !linked) return false
        if (Wabridge.state() == "synced") return true
        val err = go { runCatching { Wabridge.connect() }.exceptionOrNull()?.message }
        refresh()
        if (err != null) { ui { it.copy(status = err) }; return false }
        if (Wabridge.state() != "synced") {
            val w = CompletableDeferred<Unit>()
            syncWaiters += w
            withTimeoutOrNull(8000) { w.await() }
        }
        return Wabridge.state() != "disconnected"
    }

    private fun wakeWaiters() { syncWaiters.toList().forEach { it.complete(Unit) }; syncWaiters.clear() }

    fun goOffline() {
        idleJob?.cancel(); idleJob = null
        val c = _ui.value.connection
        if (opened && c != "disconnected" && c != "unlinked") Hub.scope.launch(Dispatchers.IO) { Wabridge.unwatch(); Wabridge.disconnect() }
        if (opened) ui { it.copy(connection = if (linked) "disconnected" else "unlinked") }
    }

    /** A watch message: offline [IDLE] after it (unless the link page is open). */
    private fun touch() {
        idleJob?.cancel()
        idleJob = Hub.scope.launch(one) {
            delay(IDLE)
            idleJob = null
            if (pageShown) return@launch
            live = false
            goOffline()
        }
    }

    override fun otherApp() {
        Hub.scope.launch(one) {
            if (!live && idleJob == null) return@launch
            live = false
            if (!_ui.value.pairing && !pageShown) goOffline()
        }
    }

    // ---- keeping chats up to date

    private fun syncLoop() {
        syncer?.cancel()
        syncer = Hub.scope.launch(one) {
            while (true) {
                catchUp()
                delay(SYNC_EVERY)
            }
        }
    }

    /** One short catch-up when due: online until the offline messages are in (25 s at most), then offline. */
    suspend fun catchUp(): Boolean {
        val now = System.currentTimeMillis()
        val saver = Hub.context.getSystemService(PowerManager::class.java).isPowerSaveMode
        if (!keepSynced || !available || !linked || live || _ui.value.pairing || catchingUp || idleJob != null || saver ||
            now - _ui.value.lastSync < SYNC_EVERY || now - lastTry < SYNC_EVERY) return false
        catchingUp = true
        lastTry = now
        try {
            if (!openBridge()) return false
            if (Wabridge.state() != "synced") {
                startConnect()
                val deadline = System.currentTimeMillis() + 25_000
                while (Wabridge.state() != "synced" && System.currentTimeMillis() < deadline) {
                    val w = CompletableDeferred<Unit>()
                    syncWaiters += w
                    withTimeoutOrNull(2000) { w.await() }
                }
            }
            val ok = Wabridge.state() == "synced"
            if (ok) {
                prefs().edit().putLong("lastSync", System.currentTimeMillis()).apply()
                ui { it.copy(lastSync = System.currentTimeMillis()) }
            }
            if (!live && idleJob == null && !_ui.value.pairing && !pageShown) goOffline()
            refresh()
            return ok
        } finally { catchingUp = false }
    }

    // ---- the link page

    fun pageAppeared(shown: Boolean) {
        Hub.scope.launch(one) {
            pageShown = shown
            if (!available) return@launch
            if (shown) openBridge() else if (idleJob == null && !_ui.value.pairing) goOffline()
        }
    }

    fun pair(phone: String) {
        Hub.scope.launch(one) {
            if (!openBridge()) return@launch
            ui { it.copy(status = null, code = null, pairing = true) }
            val r = go { runCatching { Wabridge.pairPhone(phone) } }
            r.exceptionOrNull()?.let { e -> ui { it.copy(pairing = false, status = e.message) }; goOffline() }
            r.getOrNull()?.let { c -> ui { it.copy(code = if (c.length == 8) c.take(4) + "-" + c.takeLast(4) else c) } }
            refresh()
        }
    }

    fun cancelPairing() { Hub.scope.launch(one) { ui { it.copy(pairing = false, code = null) }; goOffline() } }

    fun unlink() {
        Hub.scope.launch(one) {
            if (!openBridge()) return@launch
            val err = go { runCatching { Wabridge.logout() }.exceptionOrNull()?.message }
            ui { it.copy(status = err ?: "Unlinked. The chats on this phone are gone.") }
            names.clear()
            ids = ChatsProto.Ids(2, 249)
            refresh()
            goOffline()
        }
    }

    // ---- watch

    override fun receive(context: Context, m: ByteArray) {
        val ask = ChatsProto.parse(m) ?: return
        Hub.scope.launch(one) {
            live = true
            touch()
            enqueue { handle(ask) }
        }
    }

    /** One job at a time: a chat's H and M messages must not interleave with another's. */
    private fun enqueue(job: suspend () -> Unit) { Hub.scope.launch(one) { chain.withLock { job() } } }

    private class Msg(val id: String?, val fromMe: Boolean, val state: Int, val kind: Int, val text: String, val who: String, var react: String, val quote: String = "")
    private class Chat(val jid: String, val name: String, val unread: Int, val preview: String)

    private suspend fun handle(ask: ChatsProto.Ask) {
        if (!available) {
            if (ask is ChatsProto.Ask.Open) return out(listOf(ChatsProto.open(ask.id, "WhatsApp"),
                ChatsProto.message(0, text = "WhatsApp isn't in this build of CMFX.")))
            if (ask is ChatsProto.Ask.Ready) out(listOf(ChatsProto.picker("")) +
                ChatsProto.list(listOf(ChatsProto.Row(INFO, name = "WhatsApp", preview = "Not in this build of CMFX"))))
            return
        }
        when (ask) {
            is ChatsProto.Ask.Ready -> { startConnect(); facesSent.clear(); kind = 0; sendList(true) }
            // the watch's All / Chats / Groups
            is ChatsProto.Ask.Filter -> { kind = ask.tab.coerceIn(0, 2); sendList() }
            is ChatsProto.Ask.Open -> show(ask.id)
            is ChatsProto.Ask.Send -> send(ask.id, ask.text)
            is ChatsProto.Ask.Tap -> {
                val idx = ask.idx
                if (idx < shown.size && shown[idx].kind == ChatsProto.voice) Hub.scope.launch(one) { playVoice(idx) }
                else Hub.scope.launch(one) { picture(idx) }
            }
            is ChatsProto.Ask.Credit -> {
                val v = voice ?: return
                v.setCredit(ask.next, ask.room)
                val batch = v.take()
                if (batch.isNotEmpty()) out(batch)
            }
            is ChatsProto.Ask.Stop -> voice = null
            is ChatsProto.Ask.ReplyTo -> replyID = ask.idx?.let { shown.getOrNull(it)?.id }
            is ChatsProto.Ask.React -> {
                val id = open ?: return; val jid = ids.key(id) ?: return
                val m = shown.getOrNull(ask.idx) ?: return; val mid = m.id ?: return
                val emoji = ChatsProto.fromWatch(ask.emoji)
                val err = go { runCatching { Wabridge.react(jid, mid, emoji) }.exceptionOrNull()?.message }
                if (open != id) return
                if (err != null) return out(listOf(ChatsProto.reaction(ask.idx, m.react), ChatsProto.append(text = "Not sent: $err")))
                m.react = emoji
                out(listOf(ChatsProto.reaction(ask.idx, ask.emoji)))
            }
            is ChatsProto.Ask.Delete -> {
                val id = open ?: return; val jid = ids.key(id) ?: return
                val m = shown.getOrNull(ask.idx) ?: return; val mid = m.id ?: return
                val err = go { runCatching { Wabridge.delete(jid, mid, ask.everyone) }.exceptionOrNull()?.message }
                if (open != id) return
                if (err != null) {
                    val b = bubble(m)
                    return out(listOf(ChatsProto.message(ask.idx, b.me, m.state, b.kind, b.text), ChatsProto.append(text = "Not deleted: $err")))
                }
                sendList()
            }
            else -> {}
        }
    }

    /** The watch's list filter: 0 all, 1 chats with people, 2 groups. */
    private var kind = 0

    /** The chats the watch's list shows: of its filter's kind. */
    private fun listed(): List<Chat> = if (!opened) emptyList() else runCatching {
        val a = JSONArray(Wabridge.chatsOf(kind.toLong()))
        (0 until a.length()).map { a.getJSONObject(it).let { c -> Chat(c.getString("jid"), c.optString("name"), c.optInt("unread"), c.optString("preview")) } }
    }.getOrDefault(emptyList())

    private fun chats(): List<Chat> = if (!opened) emptyList() else runCatching {
        val a = JSONArray(Wabridge.chats())
        (0 until a.length()).map { a.getJSONObject(it).let { c -> Chat(c.getString("jid"), c.optString("name"), c.optInt("unread"), c.optString("preview")) } }
    }.getOrDefault(emptyList())

    private fun messages(jid: String): List<Msg> = runCatching {
        val a = JSONArray(Wabridge.messages(jid))
        (0 until a.length()).map { a.getJSONObject(it).let(::msg) }
    }.getOrDefault(emptyList())

    private fun msg(o: JSONObject) = Msg(o.optString("id").ifEmpty { null }, o.optBoolean("fromMe"), o.optInt("state"), o.optInt("kind"),
        o.optString("text"), o.optString("who"), o.optString("react"), o.optString("quote"))

    private val watchSyncing: Boolean get() { val st = state(); return st == "connected" || (st != "synced" && connecting != null) }

    private suspend fun sendList(withQuick: Boolean = false) {
        var rows = mutableListOf<ChatsProto.Row>()
        val cs = listed()
        if (!linked) rows += ChatsProto.Row(INFO, name = "WhatsApp", preview = "Link it in CMFX on the phone")
        else {
            rows += ChatsProto.Row(NEW_CHAT, name = "New chat", preview = "Choose a contact", isNew = true)
            if (watchSyncing) rows += ChatsProto.Row(INFO, name = "Syncing...", preview = "Saved chats below", status = true)
            for (c in cs) { names[c.jid] = c.name; rows += ChatsProto.Row(ids.id(c.jid), count = c.unread, name = c.name, preview = c.preview) }
            if (rows.all { it.id == INFO || it.id == NEW_CHAT }) {
                val syncing = watchSyncing
                rows = mutableListOf(rows[0], ChatsProto.Row(INFO, name = if (syncing) "Syncing..." else "WhatsApp",
                    preview = if (syncing) "Getting your chats" else if (_ui.value.connection == "disconnected") "Offline" else "No chats yet", status = syncing))
            }
        }
        out(listOf(ChatsProto.picker("")) + ChatsProto.list(rows) + (if (withQuick) ChatsProto.quick(quick) else emptyList()))
        if (linked) sendFaces(cs.take(ChatsProto.maxRows).map { it.jid })
    }

    /** The + button's picker: what was searched for (empty: everyone) and the page shown. */
    private var query = ""
    private var page = 0

    /**
     * The + button: the address book's people by name, a page at a time (More), or those matching a search typed on
     * the watch (Search: its keyboard; name or number).
     */
    private suspend fun sendPicker() {
        val all = if (!opened) emptyList() else runCatching {
            val a = JSONArray(Wabridge.contacts())
            (0 until a.length()).map { a.getJSONObject(it).let { c -> c.getString("jid") to c.optString("name") } }
        }.getOrDefault(emptyList())
        if (all.isEmpty()) return out(listOf(ChatsProto.open(NEW_CHAT, "New chat"),
            ChatsProto.message(0, text = "No contacts yet: WhatsApp shares them once it has synced.")))
        val q = query.lowercase().filterNot { it.isWhitespace() }
        val found = if (q.isEmpty()) all else all.filter { (jid, name) ->
            name.lowercase().filterNot { it.isWhitespace() }.contains(q) || jid.substringBefore('@').contains(q)
        }
        val pages = maxOf(1, (found.size + PER_PAGE - 1) / PER_PAGE)
        if (page >= pages) page = 0
        val rows = mutableListOf(ChatsProto.Row(SEARCH, name = "Search\u2026",
            preview = if (q.isEmpty()) "${all.size} contacts" else "${found.size} for \u201C$query\u201D"))
        for ((jid, name) in found.drop(page * PER_PAGE).take(PER_PAGE)) {
            names[jid] = name
            val number = if (jid.endsWith("@s.whatsapp.net")) "+" + jid.substringBefore('@') else ""
            rows += ChatsProto.Row(ids.id(jid), name = name, preview = number)
        }
        if (pages > 1) rows += ChatsProto.Row(MORE, name = if (page + 1 < pages) "More\u2026" else "Back to the start",
            preview = "Page ${page + 1} of $pages")
        val title = if (q.isEmpty()) "New chat" else "\u201C$query\u201D"
        out(listOf(ChatsProto.picker(title)) + ChatsProto.list(rows))
    }

    private fun bubble(m: Msg): ChatsProto.Bubble {
        val text = if (m.fromMe || m.who.isEmpty()) m.text else if (m.text.isEmpty()) m.who else "${m.who}: ${m.text}"
        // a reply: what it answers first, for the watch's quote box (\u001Ewho\u001Ftext\u001E; a text bubble)
        val quoted = if (m.quote.isNotEmpty() && m.kind == 0) "\u001E${m.quote}\u001E$text" else text
        return ChatsProto.Bubble(m.fromMe, m.kind.coerceIn(0, 255), quoted)
    }

    private var shown: MutableList<Msg> = mutableListOf()
    private var replyID: String? = null
    private var voice: ChatsProto.VoiceStream? = null

    private fun opened(id: Int, jid: String): List<ByteArray> {
        shown = messages(jid).takeLast(ChatsProto.maxMsgs).toMutableList()
        return listOf(ChatsProto.open(id, names[jid] ?: "Chat")) +
            shown.withIndex().reversed().map { (i, m) -> val b = bubble(m); ChatsProto.message(i, b.me, m.state, b.kind, b.text) } +
            shown.withIndex().filter { it.value.react.isNotEmpty() }.map { ChatsProto.reaction(it.index, it.value.react) }
    }

    private suspend fun show(id: Int) {
        open = id
        shown = mutableListOf()
        replyID = null
        if (id == NEW_CHAT && linked) { query = ""; page = 0; return sendPicker() }
        if (id == MORE && linked) { page++; return sendPicker() }
        if (id == SEARCH && linked) return out(listOf(ChatsProto.open(SEARCH, "Search contacts"),
            ChatsProto.message(0, text = "Type a name or a number and send it: the matches come as a list.")))
        val jid = if (id == INFO) null else ids.key(id)
        if (jid == null) {
            val text = if (linked) "Your chats show here once WhatsApp is reachable." else "Open CMFX on the phone › Hub › WhatsApp, and link it with a pairing code."
            return out(listOf(ChatsProto.open(id, "WhatsApp"), ChatsProto.message(0, text = text)))
        }
        out(opened(id, jid))
        who(id, jid)
        if (state() != "disconnected") Hub.scope.launch(Dispatchers.IO) { Wabridge.watch(jid) }
        if (state() == "synced") { go { Wabridge.markRead(jid) }; sendList() } else startConnect()
    }

    private suspend fun send(id: Int, text: String) {
        if (id == SEARCH) { query = text.trim(); page = 0; return sendPicker() }
        val jid = ids.key(id) ?: return
        if (!online()) return out(listOf(ChatsProto.append(text = "Not sent: ${if (linked) "WhatsApp is offline" else "not linked"}")))
        val quote = replyID
        replyID = null
        val err = go { runCatching { if (quote != null) Wabridge.sendReply(jid, text, quote) else Wabridge.send(jid, text) }.exceptionOrNull()?.message }
        if (err != null) { ui { it.copy(status = err) }; out(listOf(ChatsProto.append(text = "Not sent: $err"))) }
        else if (open == id) {
            shown = messages(jid).takeLast(ChatsProto.maxMsgs).toMutableList()
            // a reply: the watch's bubble has no quote of its own; it gets what it answers
            val i = shown.lastIndex
            if (quote != null && i >= 0 && shown[i].fromMe && shown[i].quote.isNotEmpty()) {
                val b = bubble(shown[i])
                out(listOf(ChatsProto.message(i, b.me, shown[i].state, b.kind, b.text)))
            }
        }
        sendList()
    }

    private fun incoming(jid: String) {
        if (!live) return
        val id = ids.id(jid)
        enqueue {
            out(listOf(ChatsProto.buzz(id)))
            sendList()
            if (open == id) messages(jid).lastOrNull()?.let { last ->
                val b = bubble(last)
                shown = (shown + last).takeLast(ChatsProto.maxMsgs).toMutableList()
                out(listOf(ChatsProto.append(b.me, last.state, b.kind, b.text)))
            }
        }
    }

    private fun receipts(jid: String) {
        val id = open ?: return
        if (!live || ids.key(id) != jid) return
        enqueue {
            if (open != id) return@enqueue
            val now = messages(jid)
            val msgs = mutableListOf<ByteArray>()
            for ((i, m) in shown.withIndex()) {
                val new = now.firstOrNull { it.id != null && it.id == m.id } ?: continue
                if (m.fromMe && new.state > m.state) msgs += ChatsProto.state(i, new.state)
                if (new.react != m.react) msgs += ChatsProto.reaction(i, new.react)
                shown[i] = new
            }
            if (msgs.isNotEmpty()) out(msgs)
        }
    }

    private fun typing(jid: String, what: Int) {
        val id = open ?: return
        if (live && ids.key(id) == jid) enqueue { out(listOf(ChatsProto.typing(what))) }
    }

    private fun catchUp(done: Int, total: Int) {
        if (!live || total <= 0 || state() == "synced") return
        val pct = 55 + 44 * minOf(done, total) / total
        enqueue { out(listOf(ChatsProto.sync(pct))) }
    }

    private fun presence(jid: String, on: Boolean) {
        val id = open ?: return
        if (live && ids.key(id) == jid) enqueue { out(listOf(ChatsProto.online(on)) + if (on) emptyList() else seenLine(jid)) }
    }

    // ---- the open chat's top: picture and last seen (memory only)

    private val dps = HashMap<String, ByteArray?>()
    private val facesSent = HashSet<String>()
    private var facesBusy = false

    private suspend fun avatar(jid: String): ByteArray? {
        if (dps.containsKey(jid)) return dps[jid]
        val data = go { runCatching { Wabridge.avatar(jid) }.getOrNull() }
        val px = data?.let { Pixels.firstFrame(it) }?.let { b -> Pixels.rgba(b, ChatsProto.dpSide, round = false).also { b.recycle() } }
        dps[jid] = px
        return px
    }

    private fun sendFaces(jids: List<String>) {
        if (facesBusy || state() == "disconnected") return
        val want = jids.filter { it !in facesSent }
        if (want.isEmpty()) return
        facesBusy = true
        Hub.scope.launch(one) {
            try {
                for (jid in want) {
                    facesSent += jid
                    val px = avatar(jid) ?: continue
                    if (live) out(ChatsProto.face(ids.id(jid), px))
                }
            } finally { facesBusy = false }
        }
    }

    private fun seenLine(jid: String): List<ByteArray> {
        val t = if (opened) Wabridge.lastSeen(jid) else 0L
        return if (t > 0) listOf(ChatsProto.seen(ChatsProto.lastSeen(Instant.ofEpochSecond(t).atZone(ZoneId.systemDefault())))) else emptyList()
    }

    private suspend fun who(id: Int, jid: String) {
        out(seenLine(jid))
        if (!dps.containsKey(jid) && state() == "disconnected") return
        val px = avatar(jid) ?: return
        if (open == id) out(ChatsProto.dp(px))
    }

    /** A tap on a voice note: downloaded, decoded, shaped for the speaker, streamed at the watch's credit. */
    private suspend fun playVoice(idx: Int) {
        voice = null
        val nothing = listOf(ChatsProto.voiceOpen, ChatsProto.voiceEnd)
        val id = open ?: return; val jid = ids.key(id) ?: return; val mid = shown.getOrNull(idx)?.id ?: return
        idleJob?.cancel()
        try {
            if (!online()) return out(nothing)
            val data = go { runCatching { Wabridge.media(jid, mid) }.getOrNull() }
            if (open != id || data == null) return out(nothing)
            val blocks = runCatching {
                val pcm = YTMusic.decode(data, ChatsProto.voiceRate)
                if (pcm.isEmpty()) null else ChatsProto.voiceBlocks(SpeakerTune.forSpeaker(pcm, ChatsProto.voiceRate, level = true))
            }.getOrNull()
            if (open != id || blocks == null) return out(nothing)
            val v = ChatsProto.VoiceStream(blocks)
            v.setCredit(0, 8)
            val first = v.take()
            voice = v
            out(listOf(ChatsProto.voiceOpen) + first)
        } finally { if (live) touch() }
    }

    /** A voice note recorded on the watch (Dictation's record mode, WhatsApp open): Ogg Opus to the open chat. */
    suspend fun sendVoice(samples: ShortArray, rate: Int): String = withContext(one) {
        val id = open ?: return@withContext "No chat open"
        val jid = ids.key(id) ?: return@withContext "No chat open"
        val secs = Math.round(samples.size.toDouble() / rate)
        if (secs < 1) return@withContext "Too short"
        idleJob?.cancel()
        try {
            if (!online()) return@withContext "Not sent: WhatsApp is offline"
            val ogg = runCatching { withContext(Dispatchers.Default) { encode(samples, rate) } }.getOrNull()
                ?: return@withContext "Not sent: could not encode it"
            val err = go { runCatching { Wabridge.sendVoice(jid, ogg, secs) }.exceptionOrNull()?.message }
            if (err != null) return@withContext "Not sent: $err"
            if (open == id) out(opened(id, jid))
            "Sent"
        } finally { if (live) touch() }
    }

    /** Mono 16-bit samples → Ogg Opus (voice, 24 kbit/s): MediaCodec's Opus encoder at 48 kHz, our own Ogg pages. */
    fun encode(samples: ShortArray, rate: Int): ByteArray {
        val pcm = YTMusic.resample(samples, rate, 48_000)
        val fmt = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_OPUS, 48_000, 1).apply {
            setInteger(MediaFormat.KEY_BIT_RATE, 24_000)
            setInteger(MediaFormat.KEY_COMPLEXITY, 10)
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
        }
        val codec = MediaCodec.createEncoderByType(MediaFormat.MIMETYPE_AUDIO_OPUS)
        codec.configure(fmt, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        codec.start()
        val packets = mutableListOf<ByteArray>()
        val info = MediaCodec.BufferInfo()
        var at = 0; var inDone = false
        try {
            while (true) {
                if (!inDone) {
                    val i = codec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val buf = codec.getInputBuffer(i)!!.order(java.nio.ByteOrder.LITTLE_ENDIAN)
                        val n = minOf(buf.remaining() / 2, pcm.size - at)
                        if (n <= 0) { codec.queueInputBuffer(i, 0, 0, at * 1_000_000L / 48_000, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                        else {
                            buf.asShortBuffer().put(pcm, at, n)
                            codec.queueInputBuffer(i, 0, n * 2, at * 1_000_000L / 48_000, 0)
                            at += n
                        }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 10_000)
                if (o >= 0) {
                    if (info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0 && info.size > 0) {
                        val b = codec.getOutputBuffer(o)!!
                        val p = ByteArray(info.size); b.position(info.offset); b.get(p)
                        packets += p
                    }
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        } finally { codec.stop(); codec.release() }
        if (packets.isEmpty()) throw IllegalStateException("no Opus packets")
        return OggOpus.ogg(packets, rate, Math.round(samples.size.toDouble() * 48_000 / rate).toInt())
    }

    /** A tap on a sticker or photo: its picture, downloaded from WhatsApp, into the bubble. */
    private suspend fun picture(idx: Int) {
        val id = open ?: return; val jid = ids.key(id) ?: return
        val m = shown.getOrNull(idx) ?: return
        if (m.kind !in listOf(1, 2)) return
        val none = listOf(byteArrayOf('e'.code.toByte(), (idx and 0xFF).toByte()))
        val mid = m.id ?: return out(none)
        val sticker = m.kind == 1
        idleJob?.cancel()
        try {
            if (!online()) return out(none)
            val data = go { runCatching { Wabridge.media(jid, mid) }.getOrNull() }
            if (open != id) return
            val img = data?.let { Pixels.firstFrame(it) } ?: return out(none)
            val side = if (sticker) 120 else 96
            val rgb = withContext(Dispatchers.Default) { Pixels.fit(img, side).also { img.recycle() } }
            out(ChatsProto.picture(idx, rgb, side, side, if (sticker) 1 else 2))
        } finally { if (live) touch() }
    }

    private suspend fun out(msgs: List<ByteArray>) {
        if (!live || msgs.isEmpty()) return
        try { Hub.send(app, msgs) } catch (_: Exception) {
            live = false
            if (!_ui.value.pairing && !pageShown) goOffline()
        }
    }
}
