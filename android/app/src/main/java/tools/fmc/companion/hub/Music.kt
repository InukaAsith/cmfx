package tools.fmc.companion.hub

import android.content.Context
import android.media.MediaMetadataRetriever
import android.webkit.CookieManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import tools.fmc.companion.DevLog
import tools.fmc.companion.SecureStore
import tools.fmc.companion.hubkit.SpeakerProto
import tools.fmc.companion.hubkit.SpeakerTune
import tools.fmc.companion.hubkit.YTMusicProto
import tools.fmc.companion.hubkit.YTSong
import tools.fmc.companion.hubkit.YTStream
import tools.fmc.companion.wire.WireError
import java.io.File
import java.text.SimpleDateFormat
import java.util.Locale
import kotlin.coroutines.coroutineContext

// The watch's YouTube Music app (cmf-watch-sdk sdk/examples/ytmusic; iOS YouTubeMusic.swift): the watch searches
// and picks, this finds the song on YouTube Music, decodes it, shapes it for the watch's speaker and streams it under
// the watch's credit. Up next is the picked song's radio. The Spotify player and the Recorder are the same app under
// other names (their songs from Spotify's catalog / the recordings on this phone). Streams stop only when the watch
// says so or another app talks: never on a timer.

/** How songs are prepared for the watch's speaker (iOS SoundOptions). */
object SoundOptions {
    private fun prefs() = Hub.context.getSharedPreferences("sound", Context.MODE_PRIVATE)
    var enhance: Boolean get() = prefs().getBoolean("enhance", false); set(v) = prefs().edit().putBoolean("enhance", v).apply()
    var smooth: Boolean get() = prefs().getBoolean("smooth", true); set(v) = prefs().edit().putBoolean("smooth", v).apply()
    var treble: Int get() = prefs().getInt("treble", 80); set(v) = prefs().edit().putInt("treble", v).apply()
}

open class MusicService(override val app: String) : WatchService {
    @Volatile var status: String? = null
    @Volatile var playing: String? = null; private set

    private var results: List<YTSong> = emptyList()
    var queue: List<YTSong> = emptyList()
    private var index = 0
    private var upFrom = 0
    var historyShown: List<YTSong> = emptyList()
    private var shelf: List<Triple<String, String, String>> = emptyList()

    private fun prefs() = Hub.context.getSharedPreferences("music", Context.MODE_PRIVATE)
    private fun loadSongs(key: String): MutableList<YTSong> = runCatching {
        val a = JSONArray(prefs().getString(key, "[]"))
        (0 until a.length()).map { a.getJSONObject(it).let { o -> YTSong(o.getString("id"), o.getString("title"), o.getString("artist"), o.getInt("seconds")) } }.toMutableList()
    }.getOrDefault(mutableListOf())
    private fun json(s: YTSong) = JSONObject().put("id", s.id).put("title", s.title).put("artist", s.artist).put("seconds", s.seconds)

    /** The songs played, newest first (24, the watch's list). */
    private val history by lazy { loadSongs("history-$app") }

    private class Unlisted(val song: YTSong, val at: Long, var told: Boolean)
    private val unlisted: MutableList<Unlisted> by lazy {
        runCatching {
            val a = JSONArray(prefs().getString("unlisted-$app", "[]"))
            (0 until a.length()).map { a.getJSONObject(it).let { o ->
                val s = o.getJSONObject("song")
                Unlisted(YTSong(s.getString("id"), s.getString("title"), s.getString("artist"), s.getInt("seconds")), o.getLong("at"), o.getBoolean("told"))
            } }.toMutableList()
        }.getOrDefault(mutableListOf())
    }
    @Volatile private var telling = false

    private fun saveUnlisted() {
        val cut = System.currentTimeMillis() - 3 * 86_400_000L
        val keep = unlisted.filter { it.at > cut }.take(24)
        unlisted.clear(); unlisted += keep
        prefs().edit().putString("unlisted-$app", JSONArray().apply { keep.forEach { put(JSONObject().put("song", json(it.song)).put("at", it.at).put("told", it.told)) } }.toString()).apply()
    }

    open fun played(song: YTSong) {
        synchronized(history) {
            history.removeAll { it.id == song.id }; history.add(0, song)
            while (history.size > 24) history.removeAt(history.lastIndex)
            prefs().edit().putString("history-$app", JSONArray().apply { history.forEach { put(json(it)) } }.toString()).apply()
        }
        if (!tellsYouTube) return
        synchronized(unlisted) { unlisted.removeAll { it.song.id == song.id }; unlisted.add(0, Unlisted(song, System.currentTimeMillis(), false)); saveUnlisted() }
        tellYouTube()
    }

    open val tellsYouTube = true

    fun tellYouTube() {
        if (!tellsYouTube || telling || unlisted.none { !it.told }) return
        telling = true
        Hub.scope.launch(Dispatchers.IO) {
            try {
                for (u in unlisted.reversed()) {
                    if (u.told) continue
                    if (!YTMusic.markPlayed(u.song.id)) break
                    synchronized(unlisted) { u.told = true; saveUnlisted() }
                }
            } finally { telling = false }
        }
    }

    private var stream: YTStream? = null
    private var feeder: Job? = null
    private var sender: Job? = null
    private val line = Dispatchers.Default.limitedParallelism(1)

    override fun receive(context: Context, m: ByteArray) {
        val ask = YTMusicProto.parse(m) ?: return
        if (ask is YTMusicProto.Ask.Credit) {
            stream?.takeIf { it.gen == ask.gen }?.setCredit(ask.next, ask.room, ask.held)
            return
        }
        Hub.scope.launch(line) { handle(ask) }
    }

    private val current get() = stream?.playing(index) ?: index

    private suspend fun handle(ask: YTMusicProto.Ask) {
        try {
            when (ask) {
                YTMusicProto.Ask.Ready, YTMusicProto.Ask.Quit -> stop()
                is YTMusicProto.Ask.Search -> {
                    results = find(ask.q)
                    rows('S', results.map { YTMusicProto.Row(it.title, sub(it), false) })
                }
                is YTMusicProto.Ask.Pick -> {
                    val from = when (ask.kind) { 'S'.code -> results; 'H'.code -> historyShown; else -> null }
                    if (ask.kind == 'P'.code) {
                        val p = shelf.getOrNull(ask.index) ?: return
                        val songs = songs(p.first)
                        if (songs.isEmpty()) return reply(listOf(YTMusicProto.note("No songs in it")))
                        queue = songs; index = 0
                        start(ask.gen)
                    } else if (from != null && ask.index < from.size) {
                        val song = from[ask.index]
                        queue = listOf(song); index = 0
                        start(ask.gen)
                        radio(song)
                    } else {
                        index = upFrom + ask.index
                        start(ask.gen)
                    }
                }
                is YTMusicProto.Ask.Next -> { index = current + 1; start(ask.gen) }
                is YTMusicProto.Ask.Previous -> { index = maxOf(current - 1, 0); start(ask.gen) }
                is YTMusicProto.Ask.Seek -> { index = current; start(ask.gen, ask.seconds) }
                YTMusicProto.Ask.UpNext -> {
                    upFrom = current
                    val shown = if (upFrom in queue.indices) queue.drop(upFrom) else emptyList()
                    rows('Q', shown.mapIndexed { i, s -> YTMusicProto.Row(s.title, sub(s), i == 0) })
                }
                YTMusicProto.Ask.History -> {
                    tellYouTube()
                    val account = runCatching { accountHistory() }.getOrNull()
                    historyShown = if (account != null) {
                        val listed = account.take(8).map { it.id }.toSet()
                        synchronized(unlisted) { unlisted.removeAll { it.told && it.song.id in listed }; saveUnlisted() }
                        val new = unlisted.map { it.song }
                        (new + account.filter { s -> new.none { it.id == s.id } }).take(24)
                    } else synchronized(history) { history.toList() }
                    rows('H', historyShown.map { YTMusicProto.Row(it.title, sub(it), false) })
                }
                YTMusicProto.Ask.Library -> {
                    shelf = library()
                    rows('P', shelf.map { YTMusicProto.Row(it.second, it.third, false) })
                }
                is YTMusicProto.Ask.Credit -> {}
            }
        } catch (e: Exception) {
            DevLog.log(Hub.context, "$app: ${e.message}")
            runCatching { reply(listOf(YTMusicProto.note(e.message ?: "Error"))) }
        }
    }

    private fun sub(s: YTSong) = listOf(s.artist, if (s.seconds > 0) YTMusicProto.mmss(s.seconds) else "").filter { it.isNotEmpty() }.joinToString(" · ")

    private suspend fun rows(kind: Char, r: List<YTMusicProto.Row>) = reply(YTMusicProto.list(kind.code, r))

    /** Lists and notes go before the song's blocks. */
    @Volatile private var replying = 0

    private suspend fun reply(msgs: List<ByteArray>) {
        replying++
        try { Hub.send(app, msgs) } finally { replying-- }
    }

    open suspend fun library(): List<Triple<String, String, String>> = YTMusic.mixes()
    open suspend fun songs(of: String): List<YTSong> = YTMusic.playlist(of)
    open suspend fun accountHistory(): List<YTSong>? = YTMusic.history()
    open suspend fun find(q: String): List<YTSong> = YTMusic.search(q)
    open suspend fun resolve(song: YTSong): YTSong = song
    open suspend fun samples(song: YTSong, from: Int, level: Boolean, smooth: Boolean, progress: suspend (Int) -> Unit): ShortArray =
        YTMusic.samples(Hub.context, song.id, from, level, smooth, progress)

    open fun radio(song: YTSong) {
        Hub.scope.launch {
            val yt = runCatching { resolve(song) }.getOrNull() ?: return@launch
            val r = runCatching { YTMusic.radio(yt.id) }.getOrNull() ?: return@launch
            if (queue.firstOrNull() == song) queue = listOf(song) + r.filter { it.id != yt.id }
        }
    }

    override fun otherApp() { if (stream != null) stop() }

    private fun stop() {
        feeder?.cancel(); sender?.cancel()
        stream = null; playing = null
    }

    private fun start(gen: Int, from: Int = 0) {
        stop()
        val s = YTStream(gen, SoundOptions.treble)
        stream = s
        feeder = Hub.scope.launch { feed(s, from) }
        sender = Hub.scope.launch { send(s) }
    }

    private suspend fun feed(s: YTStream, from0: Int) {
        var i = index; var from = from0; var failed = 0
        while (i < queue.size && failed < 3) {
            var song = queue[i]
            val picked = song
            playing = song.title
            try {
                song = resolve(song)
                if (!coroutineContext.isActive || stream !== s) return
                var told = -100
                val enhance = SoundOptions.enhance; val smooth = SoundOptions.smooth
                val samples = samples(song, from, enhance, smooth) { pct ->
                    if ((pct - told >= 4 || pct >= 100) && stream === s) { told = pct; s.preparing(pct) }
                }
                if (!coroutineContext.isActive || stream !== s) return
                val blocks = withContext(Dispatchers.Default) { SpeakerProto.blocks(samples, pad = false, paths = if (enhance) SpeakerProto.paths else 0) }
                if (!coroutineContext.isActive || stream !== s) return
                s.preparing(100)
                val secs = maxOf(song.seconds, from + samples.size / SpeakerProto.rate)
                s.add(YTSong(song.id, song.title, song.artist, secs), i, from, blocks)
                played(picked)
                failed = 0
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                failed++
                DevLog.log(Hub.context, "$app: ${song.title}: ${e.message}")
                status = "${song.title}: ${e.message}"
                runCatching { reply(listOf(YTMusicProto.note(e.message ?: "Error"))) }
            }
            from = 0; i++
            // the next song is fetched while this one plays, when ~25 s of it are left to send
            while (stream === s && s.secondsLeft > 25) delay(1000)
        }
        if (stream === s) s.end()
    }

    /** The stream's messages as the watch's credit allows, 4 in flight all the time. */
    private suspend fun send(s: YTStream) {
        while (coroutineContext.isActive && stream === s && !s.done) {
            try {
                val before = s.sent
                if (replying > 0) { delay(30); continue }
                val again = Hub.stream(app) { if (stream === s && replying == 0) s.take(1).firstOrNull() else null }
                if (stream === s) s.requeue(again)
                if (again.isNotEmpty()) delay(25)
                if (s.sent <= before) { runCatching { Hub.ping() }; delay(30) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: WireError.NoApp) {
                return stop()
            } catch (e: Exception) {
                DevLog.log(Hub.context, "$app stream: ${e.message}")
                delay(500)
            }
        }
    }
}

/** YouTube Music, with the YouTube account (youtube.com's cookies) and the solver. */
object YouTubeMusic : MusicService("YouTube Music") {
    private const val cookieKey = "youtube-cookies"
    @Volatile var signedIn = false; private set

    fun init(c: Context) {
        if (YTMusic.solver == null) runCatching {
            val lib = c.assets.open("ytsolver/lib.min.js").bufferedReader().readText()
            val core = c.assets.open("ytsolver/core.min.js").bufferedReader().readText()
            YTMusic.solver = YTSolver(c.applicationContext, lib, core)
        }
        YTMusic.log = { DevLog.log(c, "YouTube: $it") }
        loadAccount()
    }

    private fun loadAccount() {
        val saved = SecureStore(Hub.context)[cookieKey]?.let { s -> runCatching { JSONObject(s).let { o -> o.keys().asSequence().associateWith { o.getString(it) } } }.getOrNull() }
        val a = saved?.let(::YTAccount)
        YTMusic.account = a?.takeIf { it.valid }
        signedIn = YTMusic.account != null
    }

    /** youtube.com's cookies; true when they are a signed-in session. */
    fun save(cookies: Map<String, String>): Boolean {
        if (!YTAccount(cookies).valid) { status = "Not signed in yet: finish signing in to Google."; return false }
        SecureStore(Hub.context)[cookieKey] = JSONObject(cookies).toString()
        loadAccount()
        status = "Signed in."
        return true
    }

    /** A pasted `Cookie:` header. */
    fun save(header: String) {
        val c = header.replace("Cookie:", "").split(";").mapNotNull { part ->
            val kv = part.split("=", limit = 2).map { it.trim() }
            if (kv.size == 2 && kv[0].isNotEmpty()) kv[0] to kv[1] else null
        }.toMap()
        save(c)
    }

    /** The cookies the sign-in WebView holds for youtube.com. */
    fun fromWebView(): Boolean {
        val raw = CookieManager.getInstance().getCookie("https://www.youtube.com") ?: return false
        val c = raw.split(";").mapNotNull { p -> p.split("=", limit = 2).map { it.trim() }.takeIf { it.size == 2 }?.let { it[0] to it[1] } }.toMap()
        return YTAccount(c).valid && save(c)
    }

    fun signOut() {
        SecureStore(Hub.context)[cookieKey] = null
        loadAccount()
        CookieManager.getInstance().removeAllCookies(null)
        status = null
    }
}

/** The watch's Spotify app: Spotify's catalog, each song played from YouTube Music (Spotify withholds its audio). */
object SpotifyPlayer : MusicService("Spotify") {
    override val tellsYouTube = false
    override suspend fun find(q: String) = Spotify.tracks(q)
    override suspend fun library() = Spotify.library()
    override suspend fun songs(of: String) = Spotify.songs(of)
    override suspend fun accountHistory(): List<YTSong>? = null
    override suspend fun resolve(song: YTSong): YTSong {
        if (!song.id.startsWith("spotify:")) return song
        val found = YTMusic.search("${song.title} ${song.artist}")
        val near = found.take(5).minByOrNull { kotlin.math.abs(it.seconds - song.seconds) }
        val yt = (if (song.seconds > 0) near else null) ?: found.firstOrNull() ?: throw HubError("Not on YouTube: ${song.title}")
        return YTSong(yt.id, song.title, song.artist, yt.seconds)
    }
}

/** The watch's Recorder: the recordings Dictation keeps, played on the watch's speaker as songs are. */
object Recorder : MusicService("Recorder") {
    override val tellsYouTube = false

    override suspend fun accountHistory(): List<YTSong> = withContext(Dispatchers.IO) {
        val dir = Dictation.folder(Hub.context)
        val files = (dir.list() ?: emptyArray()).filter { it.startsWith("Recording ") && (it.endsWith(".wav") || it.endsWith(".m4a")) }
            .sortedDescending().take(24)
        files.map { name ->
            val f = File(dir, name)
            val secs = runCatching {
                MediaMetadataRetriever().run { setDataSource(f.path); val d = extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION); release(); ((d?.toLong() ?: 0) + 500) / 1000 }
            }.getOrDefault(0L).toInt()
            val words = runCatching { File(dir, name.substringBeforeLast('.') + ".txt").readText().trim() }.getOrDefault("")
            YTSong(name, title(name), words.take(40), secs)
        }
    }

    /** "Recording 2026-11-26 17.12.05.wav" → "26 Nov 17:12". */
    fun title(name: String): String {
        val stem = name.removePrefix("Recording ").substringBeforeLast('.')
        val d = runCatching { SimpleDateFormat("yyyy-MM-dd HH.mm.ss", Locale.US).parse(stem) }.getOrNull() ?: return stem
        return SimpleDateFormat("d MMM HH:mm", Locale.getDefault()).format(d)
    }

    override suspend fun samples(song: YTSong, from: Int, level: Boolean, smooth: Boolean, progress: suspend (Int) -> Unit): ShortArray {
        val f = File(Dictation.folder(Hub.context), song.id)
        if (!f.exists()) throw HubError("Recording deleted")
        progress(20)
        val pcm = YTMusic.decode(f, from.toDouble())
        progress(80)
        return withContext(Dispatchers.Default) { SpeakerTune.forSpeaker(pcm, SpeakerProto.rate, true, smooth) }
    }

    override fun radio(song: YTSong) {
        val i = historyShown.indexOf(song)
        if (i >= 0) queue = historyShown.drop(i)
    }

    override fun played(song: YTSong) {}

    override suspend fun find(q: String): List<YTSong> {
        val l = q.lowercase()
        return runCatching { accountHistory() }.getOrDefault(emptyList()).filter { l in it.title.lowercase() || l in it.artist.lowercase() }
    }

    override suspend fun library(): List<Triple<String, String, String>> = emptyList()
}
