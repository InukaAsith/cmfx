package tools.fmc.companion.hub

import android.content.Context
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.sync.withLock
import tools.fmc.companion.DevLog
import tools.fmc.companion.kLock
import tools.fmc.companion.wire.KSession
import tools.fmc.companion.wire.RepliesWire

// CMFX's phone side of the watch apps (iOS: Hub.swift). RpcService's listener hands over every message that isn't a
// service request (docs/miniapp-rpc.md); each goes to its app's service here, by the app's name in the loader. A
// service works only while its app is open on the watch: the watch runs one app at a time, so a message from another
// app closes the others.

/** A watch app's phone half. */
interface WatchService {
    /** The app's name in the loader ("Spotify"). */
    val app: String
    /** One message from the app. Return fast: long work goes in a coroutine. */
    fun receive(context: Context, m: ByteArray)
    /** Another app talked (or the link went): this one isn't open any more. */
    fun otherApp() {}
}

class HubError(message: String) : Exception(message) {
    companion object {
        val noWatch get() = HubError("The watch is not connected.")
        fun notInstalled(app: String) = HubError("$app is not on the watch.")
        val notSignedIn get() = HubError("Not signed in.")
    }
}

object Hub {
    /** Services' own work (fetches, timers); never the K exchange itself, which goes through [send]. */
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    lateinit var context: Context
        private set

    fun init(c: Context) {
        if (::context.isInitialized) return
        context = c.applicationContext
        // the Browser's page view draws the whole page of a WebView in no window: before any WebView is made
        runCatching { android.webkit.WebView.enableSlowWholeDocumentDraw() }
        YouTubeMusic.init(context)
        WhatsApp.init()
    }

    @Volatile private var session: KSession? = null
    @Volatile var linked = false
        private set

    /** slot → app name, from the loader (RpcService). */
    private val _apps = MutableStateFlow<Map<Int, String>>(emptyMap())
    val apps: StateFlow<Map<Int, String>> = _apps
    /** The app last heard from, and when. */
    @Volatile var lastApp: String? = null
        private set
    @Volatile var lastHeard = 0L
        private set

    /** Every service but Watch Replies (known by its prefix, whichever slot it is in). */
    val services: Map<String, WatchService> by lazy {
        listOf<WatchService>(Nav, Gemini, Spotify, SpotifyPlayer, YouTubeMusic, Notes, Photos, Recorder, Maps, Atlas, Mail,
            Browser, WhatsApp).associateBy { it.app }
    }

    /**
     * The FMC store's builds of our apps (cmf-tech-community/apps, apps/cmfx-*): the store names a package by its
     * folder, so they are "cmfx-notes", "cmfx-maps" … on the watch; the bundled ones "Notes", "Maps". The same apps
     * to the Hub.
     */
    val storeNames = mapOf(
        "cmfx-gemini" to "Gemini", "cmfx-maps" to "Maps", "cmfx-browser" to "Browser", "cmfx-whatsapp" to "WhatsApp",
        "cmfx-mail" to "Mail", "cmfx-offline-maps" to "Offline Maps", "cmfx-navigation" to "Navigation",
        "cmfx-notes" to "Notes", "cmfx-photos" to "Photos", "cmfx-spotify-control" to "Spotify Control",
        "cmfx-spotify" to "Spotify", "cmfx-youtube-music" to "YouTube Music", "cmfx-recorder" to "Recorder",
    )
    fun canonical(name: String) = storeNames[name] ?: name
    private fun canonical(a: Map<Int, String>) = a.mapValues { canonical(it.value) }

    fun attach(s: KSession, apps: Map<Int, String>) {
        session = s
        linked = true
        _apps.value = canonical(apps)
    }

    fun setApps(a: Map<Int, String>) { _apps.value = canonical(a) }
    fun learned(slot: Int, name0: String) {
        val name = canonical(name0)
        if (_apps.value[slot] != name) _apps.value = _apps.value + (slot to name)
    }

    fun detach() {
        session = null
        linked = false
        Replies.closed()
        services.values.forEach { it.otherApp() }
    }

    fun slot(app: String): Int? = _apps.value.entries.firstOrNull { it.value == app }?.key
    fun installed(app: String) = slot(app) != null

    /** The watch's apps as last read (the listener's list, else the loader's): null before either is known. */
    @Volatile var loaderNames: Set<String> = emptySet()
        set(v) { field = v.map(::canonical).toSet() }
    val known: Set<String>? get() = (_apps.value.values.toSet() + loaderNames).takeIf { it.isNotEmpty() }
    /** On the watch, or the watch isn't read yet: its page shows. Known not to be there: hidden. */
    fun available(app: String) = known?.contains(app) ?: true

    /** From RpcService: one message from the app in [slot] (named [name], by the loader) that isn't a service request. */
    fun receive(context: Context, slot: Int, name0: String?, m: ByteArray) {
        init(context)
        val name = name0?.let(::canonical)
        // Watch Replies (the store's app; Watch Menu was its phone half): known by its prefix, in whichever slot
        if (RepliesWire.isReplies(m)) {
            services.values.forEach { it.otherApp() }
            return Replies.receive(context.applicationContext, slot, m)
        }
        Replies.otherApp(slot)
        if (name != null) learned(slot, name)
        // voice typing and recordings, from any app (`~`, VoiceProto)
        if (m.isNotEmpty() && m[0] == '~'.code.toByte() && name != null) {
            lastApp = name; lastHeard = System.currentTimeMillis()
            return Dictation.receive(context.applicationContext, m, name)
        }
        val service = name?.let { services[it] }
        if (service == null) return DevLog.log(context, "hub: ${m.size} bytes from ${name ?: "slot $slot"}, no service for it")
        lastApp = name
        lastHeard = System.currentTimeMillis()
        // the watch runs one app at a time: the others are closed
        services.values.forEach { if (it !== service) it.otherApp() }
        service.receive(context.applicationContext, m)
    }

    private fun target(app: String): Pair<KSession, Int> {
        val s = session ?: throw HubError.noWatch
        val slot = slot(app) ?: throw HubError.notInstalled(app)
        return s to slot
    }

    /** Messages to [app], in order; only while it is the app running (the stub refuses another slot's). */
    suspend fun send(app: String, msgs: List<ByteArray>) {
        val (s, slot) = target(app)
        kLock.withLock { for (m in msgs) s.send(m, slot) }
    }

    suspend fun send(app: String, m: ByteArray) = send(app, listOf(m))

    /** Messages to the app in [slot] (Watch Replies: by slot, whatever its name). */
    suspend fun send(slot: Int, msgs: List<ByteArray>) {
        val s = session ?: throw HubError.noWatch
        kLock.withLock { for (m in msgs) s.send(m, slot) }
    }

    /** Several messages to [app] in flight at once: a status each, null when lost. */
    suspend fun sendWindow(app: String, msgs: List<ByteArray>): List<Int?> {
        val (s, slot) = target(app)
        return kLock.withLock { s.sendWindow(msgs, slot) }
    }

    /** The sliding window: 4 frames in flight; the ones refused or lost come back to be sent again. */
    suspend fun stream(app: String, pull: suspend () -> ByteArray?): List<ByteArray> {
        val (s, slot) = target(app)
        return kLock.withLock { s.stream(slot, pull = pull) }
    }

    /** A PING: the watch sends its apps' messages after a frame from the phone. */
    suspend fun ping() {
        val s = session ?: throw HubError.noWatch
        kLock.withLock { s.ping() }
    }
}
