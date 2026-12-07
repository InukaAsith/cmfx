package tools.fmc.companion.hub

import android.app.Notification
import android.app.PendingIntent
import android.app.RemoteInput
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.service.notification.StatusBarNotification
import androidx.core.app.NotificationCompat
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Dispatchers
import tools.fmc.companion.DevLog
import tools.fmc.companion.NotificationWatcher
import tools.fmc.companion.wire.RepliesWire
import tools.fmc.companion.wire.RepliesWire.Event
import java.util.Calendar

// The phone half of "Watch Replies" from the FMC store (wire format: wire/Replies.kt). The chats are the chat apps'
// own notifications that can be answered from the notification: their messages go to the watch, and a reply from the
// watch goes back through that notification's reply action, as if typed in the notification shade. Needs CMFX's
// notification access (the same switch as the watch apps' `notifications` service).
//
// Nothing is kept on the phone: the chats live in memory while CMFX runs and are read again from the notifications
// shown now when the watch app opens. Pins last until CMFX closes.

@OptIn(ExperimentalCoroutinesApi::class)
object Replies {
    private const val MAX_CHATS = 8
    private const val KEEP = 6
    /** The watch sends `f` every few seconds while it is open; past this without one, it has gone. */
    private const val HEARTBEAT_MS = 12_000L

    /** All state is touched on this one thread. */
    private val one = Dispatchers.Default.limitedParallelism(1)
    private val scope = CoroutineScope(SupervisorJob() + one)

    private class Line(val text: String, val at: Long)

    private class Chat(
        val id: Int, val key: String, val pkg: String, val app: Int,
        var name: String, var lines: List<Line>,
        var action: PendingIntent, var inputs: Array<RemoteInput>,
        var pinned: Boolean = false,
        /** After a reply the app takes its notification down and posts it again: the chat stays until then. */
        var keepUntil: Long = 0,
        /** What the watch has been given, so an update sends only what's new. */
        val sent: LinkedHashSet<String> = LinkedHashSet(),
    )

    private val chats = LinkedHashMap<String, Chat>() // oldest first
    private val pins = mutableSetOf<String>()
    private var slot = -1
    private var focus = 0
    private var heard = 0L
    /** The watch has sent a heartbeat (`f`) since it opened: from then on, their absence means it has gone. */
    private var beating = false
    private var context: Context? = null
    private val assembler = RepliesWire.Assembler()

    // one message at a time to the watch, each acknowledged (Hub.send)
    private var outbox = Channel<ByteArray>(Channel.UNLIMITED)
    private var pump: Job? = null

    /** For the Hub page: is the watch app open now, how many chats. */
    @Volatile var open = false
        private set
    @Volatile var count = 0
        private set

    // ---- from the watch ----

    fun receive(c: Context, s: Int, m: ByteArray) {
        val e = RepliesWire.parse(m) ?: return
        // the microphone: ~33 blocks a second, straight to the recognizer
        if (e is Event.Audio) return WatchDictation.audio(e.seq, e.block)
        scope.launch {
            context = c
            heard = System.currentTimeMillis()
            when (e) {
                Event.Hello -> hello(c, s)
                Event.Closed -> closedHere()
                is Event.Focus -> {
                    if (!open) hello(c, s)
                    focus = e.chat
                    beating = true
                }
                is Event.Pin -> chats.values.firstOrNull { it.id == e.chat }?.let {
                    it.pinned = e.on
                    if (e.on) pins += it.key else pins -= it.key
                }
                is Event.ReplyPart -> when (val r = assembler.add(e)) {
                    RepliesWire.Assembler.Result.More -> Unit
                    RepliesWire.Assembler.Result.Lost -> result(e.chat, false)
                    is RepliesWire.Assembler.Result.Done -> result(e.chat, r.text.isNotEmpty() && fire(c, e.chat, r.text))
                }
                is Event.Dictate -> WatchDictation.toggle(c, e.language)
                is Event.Audio -> Unit
            }
        }
    }

    /** Another watch app talked: Watch Replies isn't running any more. */
    fun otherApp(s: Int) {
        scope.launch { if (open && s != slot) closedHere() }
    }

    /** The link dropped. */
    fun closed() {
        scope.launch { closedHere() }
    }

    private fun closedHere() {
        if (!open) return
        open = false
        slot = -1
        focus = 0
        pump?.cancel()
        outbox.close()
        WatchDictation.stop()
        DevLog.log(context ?: return, "replies: closed")
    }

    private fun hello(c: Context, s: Int) {
        closedHere()
        open = true
        slot = s
        focus = 0
        beating = false
        outbox = Channel(Channel.UNLIMITED)
        val box = outbox
        pump = scope.launch(Dispatchers.IO) {
            for (m in box) {
                try {
                    Hub.send(s, listOf(m))
                } catch (e: Exception) {
                    DevLog.log(c, "replies: send failed (${e.message})")
                    scope.launch { if (slot == s) closedHere() }
                    break
                }
            }
        }
        scope.launch { watchHeartbeat(s) }
        // the notifications shown now, as they may have come before CMFX listened
        NotificationWatcher.active().sortedBy { it.postTime }.forEach { take(c, it) }
        val prefs = RepliesSettings(c)
        send(RepliesWire.clear())
        send(RepliesWire.look(prefs.textSize, prefs.bubbleSize))
        send(RepliesWire.keyboards(prefs.keyboard1, prefs.keyboard2))
        send(RepliesWire.quick(prefs.quickReplies))
        for (chat in chats.values) {
            chat.sent.clear()
            sendNew(chat)
        }
        DevLog.log(c, "replies: open in slot $s, ${chats.size} chats")
    }

    private suspend fun watchHeartbeat(s: Int) {
        while (open && slot == s) {
            delay(HEARTBEAT_MS / 2)
            if (open && slot == s && beating && System.currentTimeMillis() - heard > HEARTBEAT_MS) closedHere()
        }
    }

    private fun send(m: ByteArray) {
        if (open) outbox.trySend(m)
    }

    private fun result(id: Int, ok: Boolean) {
        context?.let { DevLog.log(it, "replies: reply to chat $id ${if (ok) "sent" else "failed"}") }
        send(RepliesWire.result(id, ok))
    }

    private fun fire(c: Context, id: Int, text: String): Boolean {
        val chat = chats.values.firstOrNull { it.id == id } ?: return false
        return try {
            val results = Bundle().apply { chat.inputs.forEach { putCharSequence(it.resultKey, text) } }
            val intent = Intent()
            RemoteInput.addResultsToIntent(chat.inputs, intent, results)
            chat.keepUntil = System.currentTimeMillis() + 30_000
            // our own reply comes back in the app's next notification: it's on the watch already
            chat.sent += "\u0001$text"
            chat.action.send(c, 0, intent)
            true
        } catch (e: Exception) {
            DevLog.log(c, "replies: reply failed (${e.message})")
            false
        }
    }

    // ---- from the notification listener ----

    fun posted(c: Context, n: StatusBarNotification) {
        scope.launch {
            context = c
            val chat = take(c, n) ?: return@launch
            if (open) sendNew(chat)
        }
    }

    fun removed(c: Context, n: StatusBarNotification) {
        if (RepliesWire.appOf(n.packageName, RepliesSettings(c).otherApps) == 0) return
        scope.launch {
            // a reply or an update takes the notification down and posts it again: look a moment later
            delay(1500)
            val key = keyOf(n)
            val chat = chats[key] ?: return@launch
            if (chat.pinned || (open && focus == chat.id)) return@launch
            val wait = chat.keepUntil - System.currentTimeMillis()
            if (wait > 0) delay(wait)
            if (NotificationWatcher.active().any { it.packageName == n.packageName && keyOf(it) == key }) return@launch
            if (chats[key]?.pinned != false) return@launch
            chats.remove(key)
            count = chats.size
            send(RepliesWire.removed(chat.id))
        }
    }

    /** The conversation one notification belongs to: the app's shortcut for it, else the chat's title. */
    private fun keyOf(n: StatusBarNotification): String {
        val e = n.notification.extras
        val shortcut = n.notification.shortcutId?.takeIf { it.isNotBlank() }
        val title = (e.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE) ?: e.getCharSequence(Notification.EXTRA_TITLE))
            ?.toString()?.trim()?.lowercase()
        return "${n.packageName}:" + (shortcut?.let { "s:$it" } ?: title?.let { "t:$it" } ?: "n:${n.key}")
    }

    /** Takes in an answerable chat notification; null for anything else. */
    private fun take(c: Context, sbn: StatusBarNotification): Chat? {
        val settings = RepliesSettings(c)
        val app = RepliesWire.appOf(sbn.packageName, settings.otherApps)
        if (app == 0 || sbn.packageName in settings.off) return null
        val n = sbn.notification ?: return null
        if (n.flags and Notification.FLAG_GROUP_SUMMARY != 0) return null
        val action = n.actions?.firstOrNull { !it.remoteInputs.isNullOrEmpty() && it.actionIntent != null } ?: return null
        val inputs = action.remoteInputs ?: return null

        val style = NotificationCompat.MessagingStyle.extractMessagingStyleFromNotification(n)
        val extras = n.extras
        val title = (style?.conversationTitle ?: extras.getCharSequence(Notification.EXTRA_CONVERSATION_TITLE)
            ?: extras.getCharSequence(Notification.EXTRA_TITLE))?.toString().orEmpty()
        val group = style?.isGroupConversation == true
        val me = style?.user
        val lines = style?.messages.orEmpty().mapNotNull { msg ->
            val text = msg.text?.toString()?.takeIf { it.isNotBlank() } ?: return@mapNotNull null
            val who = msg.person
            val mine = who == null || (me?.key != null && who.key == me.key) || (who.key == null && who.name == me?.name)
            val line = when {
                mine -> "${RepliesWire.MINE}$text"
                group && !who.name.isNullOrBlank() && who.name.toString() != title -> "${who.name}${RepliesWire.FROM}$text"
                else -> text
            }
            Line(RepliesWire.fit(line, 150), msg.timestamp.takeIf { it > 0 } ?: sbn.postTime)
        }.ifEmpty {
            val text = extras.getCharSequence(Notification.EXTRA_TEXT)?.toString()?.takeIf { it.isNotBlank() }
                ?: return null
            listOf(Line(RepliesWire.fit(text, 150), sbn.postTime))
        }.takeLast(KEEP)
        val name = title.ifBlank { lines.last().text.substringBefore(RepliesWire.FROM) }

        val key = keyOf(sbn)
        val old = chats.remove(key)
        if (old == null && chats.size >= MAX_CHATS && chats.values.all { it.pinned }) return null
        val chat = Chat(
            old?.id ?: freeId(), key, sbn.packageName, app, name, lines, action.actionIntent, inputs,
            pinned = old?.pinned ?: (key in pins), keepUntil = old?.keepUntil ?: 0, sent = old?.sent ?: LinkedHashSet(),
        )
        chats[key] = chat // newest last
        while (chats.size > MAX_CHATS) {
            val oldest = chats.values.firstOrNull { !it.pinned } ?: break
            chats.remove(oldest.key)
            send(RepliesWire.removed(oldest.id))
        }
        count = chats.size
        return chat
    }

    private fun freeId(): Int {
        val used = chats.values.map { it.id }.toSet()
        return (1..255).first { it !in used }
    }

    /** The chat's messages the watch doesn't have yet (at most the last four on a fresh start). */
    private fun sendNew(chat: Chat) {
        val fresh = chat.lines.filter { it.text !in chat.sent }.takeLast(4)
        val cal = Calendar.getInstance()
        for (l in fresh) {
            cal.timeInMillis = l.at
            RepliesWire.message(
                chat.id, chat.app, chat.pinned, cal.get(Calendar.HOUR_OF_DAY), cal.get(Calendar.MINUTE), chat.name, l.text,
                // the chat open on the watch takes it in place, without a new inbox entry
                inPlace = focus == chat.id,
            ).forEach(::send)
            chat.sent += l.text
        }
        // only what can still come again: the notification's last messages and our replies on their way
        while (chat.sent.size > KEEP * 3) chat.sent.remove(chat.sent.first())
    }

    /** The settings changed (apps turned off or on): the open app is sent its inbox again. */
    fun refresh(c: Context) {
        scope.launch {
            val off = RepliesSettings(c).off
            chats.values.filter { it.pkg in off }.forEach { chats.remove(it.key) }
            count = chats.size
            if (open) hello(c, slot)
        }
    }

    /** From WatchDictation: the recognizer's state and its text. */
    fun voice(state: Int) = scope.launch { send(RepliesWire.voiceState(state)) }

    fun voiceText(text: String) = scope.launch {
        if (text.isBlank()) send(RepliesWire.voiceState(2)) else RepliesWire.dictated(text).forEach(::send)
    }
}
