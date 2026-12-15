package tools.fmc.companion.hub

import android.app.AlarmManager
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import org.json.JSONArray
import org.json.JSONObject
import tools.fmc.companion.hubkit.ChatsProto
import java.io.File
import java.time.DayOfWeek
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.time.temporal.ChronoUnit
import java.time.temporal.TemporalAdjusters
import java.util.Locale
import java.util.UUID

// The watch's Notes app (the chats app in notes mode, cmf-watch-sdk sdk/examples/notepad; iOS Notes.swift). iOS keeps
// to-do lists and reminders in Apple Reminders; Android has no such store for apps, so CMFX keeps them with the notes
// (notes.json in the app's files: the user's own writing, kept as on iOS) and a reminder's time rings as a
// notification (AlarmManager). The watch's buttons: + a note, the ticked box a to-do list, the clock a reminder.

data class Note(val id: String = UUID.randomUUID().toString(), val title: String, val lines: List<String> = emptyList(),
                val modified: Long = System.currentTimeMillis(), val watch: Int? = null)
data class Todo(val id: String = UUID.randomUUID().toString(), val text: String, val done: Boolean = false, val doneAt: Long = 0,
                val created: Long = System.currentTimeMillis())
data class TodoList(val id: String = UUID.randomUUID().toString(), val title: String, val items: List<Todo> = emptyList())
data class Reminder(val id: String = UUID.randomUUID().toString(), val title: String, val due: Long?, val done: Boolean = false)

data class NoteData(val notes: List<Note> = emptyList(), val lists: List<TodoList> = emptyList(), val reminders: List<Reminder> = emptyList())

/** The notes, lists and reminders, saved on each change. */
object NoteStore {
    private val _data = MutableStateFlow(NoteData())
    val data: StateFlow<NoteData> = _data
    var changed: (() -> Unit)? = null
    private var loaded = false
    private fun file() = File(Hub.context.filesDir, "notes.json")

    @Synchronized fun load() {
        if (loaded) return
        loaded = true
        val j = runCatching { JSONObject(file().readText()) }.getOrNull() ?: return
        fun arr(k: String) = j.optJSONArray(k) ?: JSONArray()
        fun strs(a: JSONArray?) = if (a == null) emptyList() else (0 until a.length()).map { a.getString(it) }
        val notes = arr("notes").let { a -> (0 until a.length()).map { a.getJSONObject(it) }.map {
            Note(it.getString("id"), it.getString("title"), strs(it.optJSONArray("lines")), it.optLong("modified"), if (it.has("watch")) it.getInt("watch") else null)
        } }.sortedByDescending { it.modified }
        val lists = arr("lists").let { a -> (0 until a.length()).map { a.getJSONObject(it) }.map { l ->
            val items = l.optJSONArray("items") ?: JSONArray()
            TodoList(l.getString("id"), l.getString("title"), (0 until items.length()).map { items.getJSONObject(it) }.map {
                Todo(it.getString("id"), it.getString("text"), it.optBoolean("done"), it.optLong("doneAt"), it.optLong("created"))
            })
        } }
        val rems = arr("reminders").let { a -> (0 until a.length()).map { a.getJSONObject(it) }.map {
            Reminder(it.getString("id"), it.getString("title"), if (it.has("due")) it.getLong("due") else null, it.optBoolean("done"))
        } }
        _data.value = NoteData(notes, lists, rems)
    }

    private fun save(d: NoteData) {
        _data.value = d
        val j = JSONObject()
            .put("notes", JSONArray().apply { d.notes.forEach { n ->
                put(JSONObject().put("id", n.id).put("title", n.title).put("lines", JSONArray(n.lines)).put("modified", n.modified).apply { n.watch?.let { put("watch", it) } })
            } })
            .put("lists", JSONArray().apply { d.lists.forEach { l ->
                put(JSONObject().put("id", l.id).put("title", l.title).put("items", JSONArray().apply {
                    l.items.forEach { put(JSONObject().put("id", it.id).put("text", it.text).put("done", it.done).put("doneAt", it.doneAt).put("created", it.created)) }
                }))
            } })
            .put("reminders", JSONArray().apply { d.reminders.forEach { r -> put(JSONObject().put("id", r.id).put("title", r.title).put("done", r.done).apply { r.due?.let { put("due", it) } }) } })
        val tmp = File(file().path + ".tmp")
        tmp.writeText(j.toString()); tmp.renameTo(file())
        changed?.invoke()
    }

    private fun edit(f: (NoteData) -> NoteData) = synchronized(this) { load(); save(f(_data.value)) }
    val notes get() = run { load(); _data.value.notes }
    val lists get() = run { load(); _data.value.lists }
    val reminders get() = run { load(); _data.value.reminders }

    fun note(id: String) = notes.firstOrNull { it.id == id }
    fun note(watch: Int) = notes.firstOrNull { it.watch == watch }
    fun list(id: String) = lists.firstOrNull { it.id == id }
    fun reminder(id: String) = reminders.firstOrNull { it.id == id }

    fun add(title: String, lines: List<String> = emptyList(), watch: Int? = null): Note {
        val n = Note(title = title, lines = lines, watch = watch)
        edit { it.copy(notes = listOf(n) + it.notes) }
        return n
    }
    fun update(n: Note) = edit { d ->
        val old = d.notes.firstOrNull { it.id == n.id } ?: return@edit d
        if (old == n) d else d.copy(notes = listOf(n.copy(modified = System.currentTimeMillis())) + d.notes.filter { it.id != n.id })
    }
    fun delete(id: String) = edit { it.copy(notes = it.notes.filter { n -> n.id != id }) }

    fun addList(title: String): TodoList { val l = TodoList(title = title); edit { it.copy(lists = it.lists + l) }; return l }
    fun updateList(l: TodoList) = edit { d -> d.copy(lists = d.lists.map { if (it.id == l.id) l else it }) }
    fun deleteList(id: String) = edit { it.copy(lists = it.lists.filter { l -> l.id != id }) }

    fun addReminder(r: Reminder) { edit { it.copy(reminders = it.reminders + r) }; Alarms.set(r) }
    fun updateReminder(r: Reminder) { edit { d -> d.copy(reminders = d.reminders.map { if (it.id == r.id) r else it }) }; Alarms.set(r) }
    fun deleteReminder(id: String) { reminder(id)?.let { Alarms.cancel(it) }; edit { it.copy(reminders = it.reminders.filter { r -> r.id != id }) } }
}

/** A reminder's time: a notification (inexact while idle allowed; no exact-alarm permission asked). */
object Alarms {
    private const val CHANNEL = "reminders"
    private fun pending(c: Context, r: Reminder) = PendingIntent.getBroadcast(c, r.id.hashCode(),
        Intent(c, ReminderAlarm::class.java).putExtra("id", r.id).putExtra("title", r.title),
        PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)

    fun set(r: Reminder) {
        val c = Hub.context
        val am = c.getSystemService(AlarmManager::class.java)
        val p = pending(c, r)
        if (r.done || r.due == null || r.due < System.currentTimeMillis()) return am.cancel(p)
        am.setAndAllowWhileIdle(AlarmManager.RTC_WAKEUP, r.due, p)
    }

    fun cancel(r: Reminder) { val c = Hub.context; c.getSystemService(AlarmManager::class.java).cancel(pending(c, r)) }

    fun ring(c: Context, id: String, title: String) {
        val nm = c.getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(NotificationChannel(CHANNEL, "Reminders", NotificationManager.IMPORTANCE_HIGH))
        val n = android.app.Notification.Builder(c, CHANNEL).setSmallIcon(android.R.drawable.ic_popup_reminder)
            .setContentTitle(title).setContentText("Reminder").setAutoCancel(true).build()
        nm.notify(id.hashCode(), n)
    }
}

class ReminderAlarm : BroadcastReceiver() {
    override fun onReceive(c: Context, i: Intent) {
        Alarms.ring(c, i.getStringExtra("id") ?: return, i.getStringExtra("title") ?: "Reminder")
    }
}

object Notes : WatchService {
    override val app = "Notes"
    val quick = listOf("• Delete note", "• Clear done", "Buy", "Call", "Remember to")
    const val NEW = 1; const val NEW_LIST = 2; const val NEW_REMINDER = 3
    private const val DONE = 3

    private val ids = ChatsProto.Ids(4, 0xBE)
    private var watchHas: Set<Int>? = null
    private var open: Int? = null
    /** (list id, todo id) or (reminder id, null) of each message idx shown */
    private var shown: List<String> = emptyList()
    @Volatile private var live = false
    private var pending: Job? = null
    private var tab = 0
    private val line = Dispatchers.Default.limitedParallelism(1)

    init { NoteStore.changed = { changed() } }

    private fun changed() {
        if (!live) return
        pending?.cancel()
        pending = Hub.scope.launch { delay(1000); Hub.scope.launch(line) { sendList() } }
    }

    override fun receive(context: Context, m: ByteArray) {
        val ask = ChatsProto.parse(m) ?: return
        live = true
        Hub.scope.launch(line) { handle(ask) }
    }

    override fun otherApp() { live = false }

    private suspend fun handle(ask: ChatsProto.Ask) {
        when (ask) {
            ChatsProto.Ask.Ready -> { tab = 0; sendList(true) }
            is ChatsProto.Ask.Open -> show(ask.id)
            is ChatsProto.Ask.Tap -> tap(ask.idx)
            is ChatsProto.Ask.Remove -> remove(ask.id)
            is ChatsProto.Ask.Filter -> { tab = ask.tab.coerceIn(0, 2); sendList() }
            is ChatsProto.Ask.Send -> send(ask.id, ask.text)
            is ChatsProto.Ask.OwnItem -> ownItem(ask.uid, ask.k, ask.text)
            is ChatsProto.Ask.OwnDelete -> { NoteStore.note(watch = ask.uid)?.let { NoteStore.delete(it.id) }; out(listOf(ChatsProto.ownGone(ask.uid))) }
            is ChatsProto.Ask.OwnHave -> {
                watchHas = ask.uids.toSet()
                val msgs = ask.uids.flatMap { uid -> NoteStore.note(watch = uid)?.let { ChatsProto.ownNote(uid, it.title, it.lines) } ?: listOf(ChatsProto.ownGone(uid)) }
                out(msgs)
                sendList()
            }
            else -> {}
        }
    }

    private suspend fun ownItem(uid: Int, k: Int, text: String) {
        if (k == 0) {
            NoteStore.note(watch = uid)?.let { NoteStore.update(it.copy(title = text)) } ?: NoteStore.add(text, watch = uid)
            return out(listOf(ChatsProto.ownAck(uid, 0)))
        }
        val n = NoteStore.note(watch = uid) ?: return out(listOf(ChatsProto.ownGone(uid)))
        // in its place (a checklist line ticked on the watch comes again as its new text); the same again: nothing
        if (k - 1 < n.lines.size) {
            if (n.lines[k - 1] != text) NoteStore.update(n.copy(lines = n.lines.toMutableList().also { it[k - 1] = text }))
        } else NoteStore.update(n.copy(lines = n.lines + text))
        out(listOf(ChatsProto.ownAck(uid, k)))
    }

    private sealed interface Item {
        data object New : Item; data object NewList : Item; data object NewReminder : Item
        data class OfList(val l: TodoList) : Item; data class OfNote(val n: Note) : Item; data class OfRem(val r: Reminder) : Item
    }

    private fun item(id: Int): Item? = when (id) {
        NEW -> Item.New; NEW_LIST -> Item.NewList; NEW_REMINDER -> Item.NewReminder
        else -> ids.key(id)?.let { k ->
            when {
                k.startsWith("rem:") -> NoteStore.reminder(k.drop(4))?.let(Item::OfRem)
                k.startsWith("list:") -> NoteStore.list(k.drop(5))?.let(Item::OfList)
                else -> NoteStore.note(k.drop(5))?.let(Item::OfNote)
            }
        }
    }

    private suspend fun remove(id: Int) {
        when (val it = item(id)) {
            is Item.OfNote -> NoteStore.delete(it.n.id)
            is Item.OfList -> NoteStore.deleteList(it.l.id)
            is Item.OfRem -> NoteStore.deleteReminder(it.r.id)
            else -> {}
        }
        if (open == id) open = null
        sendList()
    }

    private suspend fun sendList(quickToo: Boolean = false) {
        val (newID, newName) = listOf(NEW to "New note", NEW_LIST to "New to-do list", NEW_REMINDER to "Reminder")[tab]
        val rows = mutableListOf(ChatsProto.Row(newID, name = newName, preview = "", isNew = true))
        when (tab) {
            0 -> for (n in NoteStore.notes) {
                if (n.watch != null && watchHas?.contains(n.watch) != false) continue
                rows += ChatsProto.Row(ids.id("note:" + n.id), name = n.title.ifEmpty { "Untitled" }, preview = n.lines.firstOrNull { it.isNotEmpty() } ?: "No text yet")
            }
            1 -> for (l in NoteStore.lists.sortedBy { it.title }) {
                rows += ChatsProto.Row(ids.id("list:" + l.id), name = l.title, preview = "${l.items.count { !it.done }} to do")
            }
            else -> {
                val now = System.currentTimeMillis()
                for (r in NoteStore.reminders.filter { !it.done && it.due != null }.sortedBy { it.due }.take(ChatsProto.maxRows - 1))
                    rows += ChatsProto.Row(ids.id("rem:" + r.id), unread = r.due!! < now, name = r.title, preview = dueText(r.due))
            }
        }
        out(ChatsProto.list(rows) + if (quickToo) ChatsProto.quick(quick) else emptyList())
    }

    private fun kind(done: Boolean) = if (done) ChatsProto.done else ChatsProto.todo

    private suspend fun show(id: Int) {
        open = id
        shown = emptyList()
        when (val it = item(id)) {
            Item.New -> out(listOf(ChatsProto.open(id, "New note")))
            Item.NewList -> out(listOf(ChatsProto.open(id, "New to-do list"), ChatsProto.message(0, text = "Type its name, then the to-dos")))
            Item.NewReminder -> out(listOf(ChatsProto.open(id, "Reminder"), ChatsProto.message(0, text = "What, and when: \"Call mum at 5pm\"")))
            is Item.OfNote -> out(ChatsProto.chat(id, it.n.title, it.n.lines.flatMap { l -> ChatsProto.page(l) }.map { t -> ChatsProto.Bubble(false, ChatsProto.plain, t) }))
            is Item.OfList -> {
                val week = System.currentTimeMillis() - 7 * 86_400_000L
                val todo = it.l.items.filter { t -> !t.done }.sortedBy { t -> t.created }.take(ChatsProto.maxMsgs)
                val done = it.l.items.filter { t -> t.done && t.doneAt > week }.sortedByDescending { t -> t.doneAt }
                val all = todo + done.take(minOf(DONE, ChatsProto.maxMsgs - todo.size))
                shown = all.map { t -> t.id }
                out(ChatsProto.chat(id, it.l.title, all.map { t -> ChatsProto.Bubble(false, kind(t.done), t.text) }))
            }
            is Item.OfRem -> {
                shown = listOf(it.r.id)
                val at = it.r.due?.let { d -> "Due " + dueText(d) } ?: "No time"
                out(ChatsProto.chat(id, it.r.title, listOf(ChatsProto.Bubble(false, kind(it.r.done), it.r.title), ChatsProto.Bubble(false, ChatsProto.plain, at))))
            }
            null -> out(listOf(ChatsProto.open(id, "Gone")))
        }
    }

    private suspend fun tap(idx: Int) {
        val o = open ?: return
        val key = shown.getOrNull(idx) ?: return
        when (val it = item(o)) {
            is Item.OfList -> {
                val t = it.l.items.firstOrNull { t -> t.id == key } ?: return
                val nt = t.copy(done = !t.done, doneAt = if (!t.done) System.currentTimeMillis() else 0)
                NoteStore.updateList(it.l.copy(items = it.l.items.map { x -> if (x.id == key) nt else x }))
                out(listOf(ChatsProto.message(idx, kind = kind(nt.done), text = nt.text)))
            }
            is Item.OfRem -> {
                val r = it.r.copy(done = !it.r.done)
                NoteStore.updateReminder(r)
                out(listOf(ChatsProto.message(idx, kind = kind(r.done), text = r.title)))
            }
            else -> {}
        }
    }

    private suspend fun send(id: Int, text: String) {
        val action = ChatsProto.action(text)
        when (val it = item(id)) {
            Item.New -> {
                if (action != null) return
                val n = NoteStore.add(text)
                val nid = ids.id("note:" + n.id)
                open = nid; shown = emptyList()
                out(listOf(ChatsProto.open(nid, n.title)))
            }
            Item.NewList -> {
                if (action != null) return
                val l = NoteStore.addList(text)
                val lid = ids.id("list:" + l.id)
                open = lid; shown = emptyList()
                out(listOf(ChatsProto.open(lid, l.title)))
            }
            Item.NewReminder -> {
                if (action != null) return
                val (what, at) = whenOf(text)
                NoteStore.addReminder(Reminder(title = what, due = at))
                val tail = at?.let { " · " + DateTimeFormatter.ofPattern("EEE HH:mm").format(java.time.Instant.ofEpochMilli(it).atZone(ZoneId.systemDefault())) } ?: ""
                out(listOf(ChatsProto.append(kind = ChatsProto.todo, text = what + tail)))
            }
            is Item.OfNote -> when (action) {
                "Delete note" -> { NoteStore.delete(it.n.id); out(listOf(ChatsProto.open(id, it.n.title), ChatsProto.append(text = "Deleted"))) }
                null -> {
                    NoteStore.update(it.n.copy(lines = it.n.lines + text))
                    out(ChatsProto.page(text).map { p -> ChatsProto.append(kind = ChatsProto.plain, text = p) })
                }
                // renamed on the watch (a tap on the note's title)
                else -> if (action?.startsWith("Title: ") == true) {
                    NoteStore.update(it.n.copy(title = action.removePrefix("Title: ").trim()))
                    show(id)
                } else return
            }
            is Item.OfList -> when (action) {
                "Clear done" -> { NoteStore.updateList(it.l.copy(items = it.l.items.filter { t -> !t.done })); show(id) }
                null -> {
                    val t = Todo(text = text)
                    NoteStore.updateList(it.l.copy(items = it.l.items + t))
                    if (shown.size < ChatsProto.maxMsgs) { shown = shown + t.id; out(listOf(ChatsProto.append(kind = ChatsProto.todo, text = text))) }
                    else show(id)
                }
                else -> return
            }
            else -> return
        }
        sendList()
    }

    private suspend fun out(msgs: List<ByteArray>) {
        try { Hub.send(app, msgs) } catch (_: Exception) { live = false }
    }

    /** "Today 17:00", "Tomorrow 9:00", "Fri 15:00", "3 Dec 10:00". */
    fun dueText(ms: Long, now: LocalDateTime = LocalDateTime.now()): String {
        val d = java.time.Instant.ofEpochMilli(ms).atZone(ZoneId.systemDefault()).toLocalDateTime()
        val time = DateTimeFormatter.ofPattern("HH:mm").format(d)
        val days = ChronoUnit.DAYS.between(now.toLocalDate(), d.toLocalDate())
        return when {
            days == 0L -> "Today $time"
            days == 1L -> "Tomorrow $time"
            days in 2..5 -> d.dayOfWeek.getDisplayName(TextStyle.SHORT, Locale.getDefault()) + " " + time
            else -> DateTimeFormatter.ofPattern("d MMM").format(d) + " " + time
        }
    }

    /**
     * A reminder's words and the time said in them (iOS: NSDataDetector): "Call mum at 5pm" → ("Call mum", today
     * 17:00), "tomorrow 9am", "friday at 3", "in 20 minutes", "17:30"; a time already past today is tomorrow's.
     */
    fun whenOf(text: String, now: LocalDateTime = LocalDateTime.now()): Pair<String, Long?> {
        var rest = " $text "
        var day: java.time.LocalDate? = null
        var hour: Int? = null; var minute = 0
        var rel: LocalDateTime? = null
        fun cut(r: Regex): MatchResult? = r.find(rest)?.also { rest = rest.removeRange(it.range).let { s -> " ${s.trim()} " } }
        cut(Regex("""(?i)\s(?:in\s+)(\d+)\s*(min(?:ute)?s?|h(?:ou)?rs?|hours?)\b"""))?.let {
            val n = it.groupValues[1].toLong()
            rel = if (it.groupValues[2].startsWith("h", true)) now.plusHours(n) else now.plusMinutes(n)
        }
        if (rel == null) {
            if (cut(Regex("""(?i)\s(?:on\s+)?tomorrow\b""")) != null) day = now.toLocalDate().plusDays(1)
            else if (cut(Regex("""(?i)\s(?:on\s+)?today\b""")) != null) day = now.toLocalDate()
            else if (cut(Regex("""(?i)\stonight\b""")) != null) { day = now.toLocalDate(); hour = 20 }
            else cut(Regex("""(?i)\s(?:on\s+)?(monday|tuesday|wednesday|thursday|friday|saturday|sunday|mon|tue|wed|thu|fri|sat|sun)\b"""))?.let {
                val w = DayOfWeek.entries.first { d -> d.name.startsWith(it.groupValues[1].uppercase().take(3)) }
                day = now.toLocalDate().with(TemporalAdjusters.next(w))
            }
            cut(Regex("""(?i)\s(?:at\s+)?(\d{1,2})(?::(\d{2}))?\s*(am|pm)\b"""))?.let {
                var h = it.groupValues[1].toInt() % 12
                if (it.groupValues[3].equals("pm", true)) h += 12
                hour = h; minute = it.groupValues[2].toIntOrNull() ?: 0
            } ?: cut(Regex("""\s(?:at\s+)?([01]?\d|2[0-3]):([0-5]\d)\b"""))?.let {
                hour = it.groupValues[1].toInt(); minute = it.groupValues[2].toInt()
            } ?: cut(Regex("""(?i)\sat\s+(\d{1,2})\b"""))?.let {
                var h = it.groupValues[1].toInt()
                if (h in 1..7) h += 12 // "at 5": the afternoon
                if (h < 24) hour = h
            }
        }
        var at: LocalDateTime? = rel ?: when {
            hour != null -> (day ?: now.toLocalDate()).atTime(hour!!, minute)
            day != null -> day!!.atTime(9, 0)
            else -> null
        }
        if (at != null && rel == null && day == null && at.isBefore(now)) at = at.plusDays(1)
        var what = rest.trim()
        for (tail in listOf(" at", " on", " by")) if (what.lowercase().endsWith(tail)) what = what.dropLast(tail.length)
        return (what.ifEmpty { text }) to at?.atZone(ZoneId.systemDefault())?.toInstant()?.toEpochMilli()
    }
}
