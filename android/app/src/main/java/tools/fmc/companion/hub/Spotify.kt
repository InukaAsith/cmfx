package tools.fmc.companion.hub

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.util.Base64
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject
import tools.fmc.companion.SecureStore
import tools.fmc.companion.fetch
import tools.fmc.companion.hubkit.Rle
import tools.fmc.companion.hubkit.SpotifyProto
import tools.fmc.companion.hubkit.YTSong
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom

// The watch's Spotify Control app (cmf-watch-sdk sdk/examples/spotify; iOS Spotify.swift). Sign-in is PKCE with the
// user's own Spotify developer app (its client id typed in CMFX, redirect cmfx://spotify). Playback control needs
// Premium. Volume is the phone's media volume. Works only while the watch app asks: no timers, no polling.

class SpotifyError(val kind: String) : Exception(kind)

object Spotify : WatchService {
    override val app = "Spotify Control"
    const val redirect = "cmfx://spotify"
    private const val scopes = "user-read-playback-state user-modify-playback-state user-read-currently-playing " +
        "user-library-read user-library-modify playlist-read-private playlist-read-collaborative " +
        "playlist-modify-private playlist-modify-public user-read-private user-read-recently-played"

    @Volatile var user: String? = null; private set
    @Volatile var premium = false; private set
    @Volatile var status: String? = null

    private fun store() = SecureStore(Hub.context)
    val signedIn get() = store()["spotify-refresh"] != null

    private var playlists: List<JSONObject> = emptyList()
    private var devices: List<JSONObject> = emptyList()
    private var view: List<JSONObject> = emptyList()
    private var context: String? = null
    private enum class Shown { TRACKS, QUEUE, WHOLE }
    private var shown = Shown.TRACKS
    private var specials = 0
    private var track = JSONObject()
    private var lastArt: String? = null

    /** The watch's asks, one at a time and in order. */
    private val line = Dispatchers.Default.limitedParallelism(1)

    override fun receive(context: Context, m: ByteArray) {
        val ask = SpotifyProto.parse(m) ?: return
        Hub.scope.launch(line) { handle(ask) }
    }

    private suspend fun handle(ask: SpotifyProto.Ask) {
        try {
            if (!signedIn) return Hub.send(app, listOf(idle(), SpotifyProto.note("Sign in on the phone")))
            when (ask) {
                SpotifyProto.Ask.Ready -> push(art = true)
                SpotifyProto.Ask.PlayPause -> {
                    val now = runCatching { obj(call("GET", "/me/player")) }.getOrNull()
                    val isPlaying = now?.optBoolean("is_playing") ?: false
                    var want = !isPlaying
                    try {
                        call("PUT", if (isPlaying) "/me/player/pause" else "/me/player/play")
                    } catch (e: SpotifyError) {
                        when (e.kind) {
                            "restricted" -> { want = isPlaying; call("PUT", if (isPlaying) "/me/player/play" else "/me/player/pause") }
                            "noDevice" -> { want = true; playOnADevice() }
                            else -> throw e
                        }
                    }
                    settle(want)
                    push()
                }
                SpotifyProto.Ask.Next, SpotifyProto.Ask.Previous -> {
                    try { call("POST", if (ask == SpotifyProto.Ask.Next) "/me/player/next" else "/me/player/previous") }
                    catch (e: SpotifyError) { if (e.kind == "noDevice") playOnADevice() else throw e }
                    delay(500)
                    push()
                }
                is SpotifyProto.Ask.Seek -> { call("PUT", "/me/player/seek", mapOf("position_ms" to "${ask.s * 1000}")); push() }
                is SpotifyProto.Ask.Volume -> SystemVolume.set(Hub.context, ask.v)
                SpotifyProto.Ask.Like -> {
                    val id = track.optString("id").ifEmpty { return note("Nothing playing") }
                    val liked = (call("GET", "/me/library/contains", mapOf("uris" to "spotify:track:$id")) as? JSONArray)?.optBoolean(0) == true
                    call(if (liked) "DELETE" else "PUT", "/me/library", mapOf("uris" to "spotify:track:$id"))
                    note(if (liked) "Removed from Liked" else "Liked")
                    push()
                }
                is SpotifyProto.Ask.Open -> rows(ask.kind)
                is SpotifyProto.Ask.Search -> {
                    context = null
                    val r = obj(call("GET", "/search", mapOf("q" to ask.q, "type" to "track", "limit" to "10")))
                    view = list(r.optJSONObject("tracks")?.optJSONArray("items"))
                    shown = Shown.TRACKS
                    sendList('S', view.map { SpotifyProto.Row(it.optString("name"), artists(it), false) })
                }
                is SpotifyProto.Ask.Pick -> pick(ask.kind, ask.idx)
            }
        } catch (e: SpotifyError) {
            when (e.kind) {
                "noDevice" -> runCatching { note("Open Spotify on a device") }
                "premium" -> { status = "Spotify says this account needs Premium to control playback"; runCatching { note("Premium needed") } }
                else -> runCatching { note("Spotify error") }
            }
        } catch (e: Exception) {
            status = e.message
            val m = e.message.orEmpty().lowercase()
            runCatching {
                note(when {
                    "not registered" in m || "user may not" in m -> "Add you in User Management"
                    "404" in m || "no active device" in m -> "Open Spotify on a device"
                    e is java.io.IOException -> "No connection to Spotify"
                    else -> "Spotify error"
                })
            }
            runCatching { push() }
        }
    }

    private suspend fun rows(kind: Char) {
        when (kind) {
            'P', 'A' -> {
                val me = obj(call("GET", "/me"))
                var items = list(obj(call("GET", "/me/playlists", mapOf("limit" to "24"))).optJSONArray("items"))
                if (kind == 'A') items = items.filter { it.optJSONObject("owner")?.optString("id") == me.optString("id") || it.optBoolean("collaborative") }
                playlists = items
                specials = if (kind == 'P') 2 else 0
                val lead = if (kind == 'P') listOf(SpotifyProto.Row("Up next", "Your queue", false), SpotifyProto.Row("Liked Songs", "Your saved songs", false)) else emptyList()
                sendList(kind, lead + items.map { SpotifyProto.Row(it.optString("name"), playlistSub(it), false) })
            }
            'D' -> {
                devices = list(obj(call("GET", "/me/player/devices")).optJSONArray("devices"))
                sendList('D', devices.map { SpotifyProto.Row(it.optString("name"), it.optString("type").lowercase().replaceFirstChar { c -> c.uppercase() }, it.optBoolean("is_active")) })
            }
        }
    }

    private fun playlistSub(p: JSONObject): String {
        val total = (p.optJSONObject("items") ?: p.optJSONObject("tracks"))?.optInt("total", -1) ?: -1
        val owner = p.optJSONObject("owner")?.optString("display_name").orEmpty()
        return if (total >= 0) "$total songs" else if (owner.isEmpty()) "Playlist" else "by $owner"
    }

    private suspend fun pick(kind: Char, i: Int) {
        when {
            kind == 'P' && i == 0 && specials == 2 -> {
                val q = obj(call("GET", "/me/player/queue"))
                view = list(q.optJSONArray("queue")).take(24)
                context = null; shown = Shown.QUEUE
                sendList('T', view.map { SpotifyProto.Row(it.optString("name"), artists(it), false) })
            }
            kind == 'P' && i == 1 && specials == 2 -> {
                val me = obj(call("GET", "/me"))
                val items = list(obj(call("GET", "/me/tracks", mapOf("limit" to "24"))).optJSONArray("items"))
                view = items.mapNotNull { it.optJSONObject("item") ?: it.optJSONObject("track") }
                context = me.optString("id").takeIf { it.isNotEmpty() }?.let { "spotify:user:$it:collection" }
                shown = Shown.TRACKS
                val now = track.optString("id")
                sendList('T', view.map { SpotifyProto.Row(it.optString("name"), artists(it), it.optString("id") == now) })
            }
            kind == 'P' -> {
                val k = i - specials
                val p = playlists.getOrNull(k) ?: return
                context = p.optString("uri")
                val items = try {
                    list(obj(call("GET", "/playlists/${p.optString("id")}/items", mapOf("limit" to "24"))).optJSONArray("items"))
                } catch (_: Exception) {
                    view = emptyList(); shown = Shown.WHOLE
                    val owner = p.optJSONObject("owner")?.optString("display_name").orEmpty()
                    return sendList('T', listOf(SpotifyProto.Row("Play all", if (owner.isEmpty()) "Songs hidden by Spotify" else "by $owner", false)))
                }
                shown = Shown.TRACKS
                view = items.mapNotNull { it.optJSONObject("item") ?: it.optJSONObject("track") }
                val now = track.optString("id")
                sendList('T', view.map { SpotifyProto.Row(it.optString("name"), artists(it), it.optString("id") == now) })
            }
            kind == 'T' && shown == Shown.WHOLE -> {
                val ctx = context ?: return
                val body = JSONObject().put("context_uri", ctx)
                try { call("PUT", "/me/player/play", body = body) } catch (e: SpotifyError) { if (e.kind == "noDevice") playOnADevice(body) else throw e }
                delay(500); push()
            }
            kind == 'T' && shown == Shown.QUEUE -> {
                if (i >= view.size) return
                repeat(i + 1) { call("POST", "/me/player/next"); delay(250) }
                delay(400); push()
            }
            kind == 'T' || kind == 'S' -> {
                val t = view.getOrNull(i) ?: return
                val uri = t.optString("uri")
                val body = context?.let { JSONObject().put("context_uri", it).put("offset", JSONObject().put("uri", uri)) }
                    ?: JSONObject().put("uris", JSONArray().put(uri))
                try { call("PUT", "/me/player/play", body = body) } catch (e: SpotifyError) { if (e.kind == "noDevice") playOnADevice(body) else throw e }
                settle(true); push()
            }
            kind == 'D' -> {
                val d = devices.getOrNull(i) ?: return
                call("PUT", "/me/player", body = JSONObject().put("device_ids", JSONArray().put(d.optString("id"))).put("play", true))
                delay(800); push()
            }
            kind == 'A' -> {
                val p = playlists.getOrNull(i) ?: return
                val uri = track.optString("uri").ifEmpty { return note("Nothing playing") }
                call("POST", "/playlists/${p.optString("id")}/items", body = JSONObject().put("uris", JSONArray().put(uri)))
                note("Added to ${p.optString("name")}")
            }
        }
    }

    /** Now playing, and the art when the track changed. */
    private suspend fun push(art: Boolean = false) {
        val me = obj(call("GET", "/me"))
        premium = premium(me)
        user = me.optString("display_name").ifEmpty { null }
        val p = obj(call("GET", "/me/player"))
        track = p.optJSONObject("item") ?: JSONObject()
        var playing = p.optBoolean("is_playing")
        if (track.length() == 0) {
            val r = runCatching { obj(call("GET", "/me/player/recently-played", mapOf("limit" to "1"))) }.getOrNull()
            track = r?.optJSONArray("items")?.optJSONObject(0)?.optJSONObject("track") ?: JSONObject()
            playing = false
        }
        var flags = (if (playing) SpotifyProto.playing else 0) or (if (premium) SpotifyProto.premium else 0)
        if (p.optBoolean("shuffle_state")) flags = flags or SpotifyProto.shuffle
        if (track.length() == 0) flags = flags or SpotifyProto.idle
        track.optString("id").takeIf { it.isNotEmpty() }?.let { id ->
            if ((runCatching { call("GET", "/me/library/contains", mapOf("uris" to "spotify:track:$id")) }.getOrNull() as? JSONArray)?.optBoolean(0) == true)
                flags = flags or SpotifyProto.liked
        }
        val dev = p.optJSONObject("device") ?: JSONObject()
        Hub.send(app, SpotifyProto.now(flags, p.optInt("progress_ms") / 1000, track.optInt("duration_ms") / 1000,
            SystemVolume.percent(Hub.context), track.optString("name"), artists(track), dev.optString("name")))
        val imgs = track.optJSONObject("album")?.optJSONArray("images")
        val url = imgs?.let { if (it.length() > 1) it.optJSONObject(it.length() - 2) else it.optJSONObject(0) }?.optString("url")
        if (!url.isNullOrEmpty() && (art || url != lastArt)) {
            lastArt = url
            val (code, data) = fetch(url, 10_000, 4 shl 20)
            val img = if (code == 200) Pixels.decode(data) else null
            if (img != null) {
                val side = SpotifyProto.artSize
                Hub.send(app, Rle.picture(Pixels.rgb(img, side, corner = 18f), side, side))
            }
        }
    }

    private suspend fun settle(want: Boolean) {
        repeat(8) {
            delay(250)
            if (runCatching { obj(call("GET", "/me/player")).optBoolean("is_playing") }.getOrNull() == want) return
        }
    }

    private fun idle() = SpotifyProto.now(SpotifyProto.idle, 0, 0, 0, "", "", "")
    private suspend fun note(s: String) = Hub.send(app, SpotifyProto.note(s))
    private suspend fun sendList(kind: Char, rows: List<SpotifyProto.Row>) = Hub.send(app, SpotifyProto.list(kind, rows))
    private fun artists(t: JSONObject) = list(t.optJSONArray("artists")).joinToString(", ") { it.optString("name") }
    private fun list(a: JSONArray?): List<JSONObject> = if (a == null) emptyList() else (0 until a.length()).mapNotNull { a.optJSONObject(it) }
    private fun obj(v: Any?) = v as? JSONObject ?: JSONObject()

    // ---- Web API

    private suspend fun call(method: String, path: String, query: Map<String, String> = emptyMap(), body: JSONObject? = null): Any? {
        val token = fresh()
        var url = "https://api.spotify.com/v1$path"
        if (query.isNotEmpty()) url += "?" + query.entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}" }
        val headers = mutableListOf("Authorization" to "Bearer $token", "User-Agent" to "CMFX")
        val payload = body?.toString()?.toByteArray() ?: ByteArray(0)
        if (body != null) headers += "Content-Type" to "application/json"
        var attempt = 0
        var res: Pair<Int, ByteArray>
        while (true) {
            try { res = fetch(url, 10_000, 4 shl 20, method, payload, headers); break }
            catch (e: java.io.IOException) { attempt++; if (attempt > 2 || method == "POST") throw e; delay(300L * attempt) }
        }
        val (code, data) = res
        val text = String(data)
        if (code == 404 && "NO_ACTIVE_DEVICE" in text) throw SpotifyError("noDevice")
        if (code == 403) {
            val err = runCatching { JSONObject(text).optJSONObject("error") }.getOrNull()
            val reason = err?.optString("reason").orEmpty()
            val message = err?.optString("message")?.ifEmpty { null } ?: text.take(200)
            tools.fmc.companion.DevLog.log(Hub.context, "spotify 403 $method $path: $reason $message")
            if (reason == "PREMIUM_REQUIRED") { premium = false; throw SpotifyError("premium") }
            val low = message.lowercase()
            if ("restriction violated" in low || "cannot control device volume" in low) throw SpotifyError("restricted")
            throw HubError("Spotify: ${message.ifEmpty { "access refused (403)" }}")
        }
        if (code == 401) store()["spotify-expires"] = "0"
        if (code !in 200..299) throw HubError("Spotify $code")
        val t = text.trim()
        return when {
            t.startsWith("{") -> runCatching { JSONObject(t) }.getOrNull()
            t.startsWith("[") -> runCatching { JSONArray(t) }.getOrNull()
            else -> null
        }
    }

    private suspend fun playOnADevice(body: JSONObject? = null) {
        val all = list(obj(call("GET", "/me/player/devices")).optJSONArray("devices"))
        val d = all.firstOrNull { it.optString("type") == "Smartphone" } ?: all.firstOrNull() ?: return note("Open Spotify on a device")
        call("PUT", "/me/player/play", mapOf("device_id" to d.optString("id")), body)
    }

    private suspend fun fresh(): String {
        val s = store()
        val token = s["spotify-access"]
        val expires = s["spotify-expires"]?.toDoubleOrNull() ?: 0.0
        if (token != null && expires - System.currentTimeMillis() / 1000.0 > 60) return token
        val refresh = s["spotify-refresh"] ?: throw HubError.notSignedIn
        tokens(mapOf("grant_type" to "refresh_token", "refresh_token" to refresh))
        return s["spotify-access"] ?: throw HubError.notSignedIn
    }

    private suspend fun tokens(form: Map<String, String>) {
        val f = form + ("client_id" to Secrets.spotifyClient)
        val body = f.entries.joinToString("&") { "${it.key}=${URLEncoder.encode(it.value, "UTF-8")}" }.toByteArray()
        val (code, data) = fetch("https://accounts.spotify.com/api/token", 15_000, method = "POST", body = body,
            headers = listOf("Content-Type" to "application/x-www-form-urlencoded"))
        val j = runCatching { JSONObject(String(data)) }.getOrNull()
        val access = j?.optString("access_token")?.ifEmpty { null }
        if (code != 200 || access == null) throw HubError("Spotify sign-in failed")
        val s = store()
        s["spotify-access"] = access
        s["spotify-expires"] = "${System.currentTimeMillis() / 1000.0 + j.optInt("expires_in", 3600)}"
        j.optString("refresh_token").takeIf { it.isNotEmpty() }?.let { s["spotify-refresh"] = it }
    }

    // ---- sign-in (PKCE, through the browser; MainActivity hands back cmfx://spotify?code=…)

    private var pending: CompletableDeferred<Uri>? = null

    /** From MainActivity: the redirect. */
    fun redirected(uri: Uri) { pending?.complete(uri) }

    suspend fun signIn(context: Context) {
        status = null
        if (Secrets.spotifyClient.isEmpty()) { status = "Enter your Spotify app's client ID first."; return }
        val raw = ByteArray(48).also { SecureRandom().nextBytes(it) }
        val verifier = b64url(raw)
        val challenge = b64url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        val url = Uri.parse("https://accounts.spotify.com/authorize").buildUpon()
            .appendQueryParameter("client_id", Secrets.spotifyClient).appendQueryParameter("response_type", "code")
            .appendQueryParameter("redirect_uri", redirect).appendQueryParameter("scope", scopes)
            .appendQueryParameter("code_challenge_method", "S256").appendQueryParameter("code_challenge", challenge).build()
        val wait = CompletableDeferred<Uri>()
        pending = wait
        context.startActivity(Intent(Intent.ACTION_VIEW, url).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        try {
            val back = wait.await()
            val code = back.getQueryParameter("code") ?: throw HubError.notSignedIn
            tokens(mapOf("grant_type" to "authorization_code", "code" to code, "redirect_uri" to redirect, "code_verifier" to verifier))
            val me = obj(call("GET", "/me"))
            user = me.optString("display_name").ifEmpty { null }
            premium = premium(me)
        } catch (e: Exception) {
            status = e.message
        } finally { pending = null }
    }

    fun signOut() {
        val s = store()
        for (k in listOf("spotify-access", "spotify-refresh", "spotify-expires")) s[k] = null
        user = null; premium = false
    }

    /** Spotify no longer sends `product` to development-mode apps: no word is taken as Premium. */
    private fun premium(me: JSONObject): Boolean {
        val p = me.optString("product").ifEmpty { return true }
        return p != "free" && p != "open"
    }

    private fun b64url(b: ByteArray) = Base64.encodeToString(b, Base64.NO_WRAP or Base64.NO_PADDING or Base64.URL_SAFE)

    // ---- the Spotify player's search and library (SpotifyPlayer)

    suspend fun tracks(q: String): List<YTSong> {
        val r = obj(call("GET", "/search", mapOf("q" to q, "type" to "track", "limit" to "10")))
        return list(r.optJSONObject("tracks")?.optJSONArray("items")).map(::song)
    }

    private fun song(t: JSONObject) = YTSong(t.optString("uri"), t.optString("name"), artists(t), t.optInt("duration_ms") / 1000)

    suspend fun library(): List<Triple<String, String, String>> {
        val items = list(obj(call("GET", "/me/playlists", mapOf("limit" to "23"))).optJSONArray("items"))
        return listOf(Triple("liked", "Liked Songs", "Your saved songs")) + items.map { Triple(it.optString("id"), it.optString("name"), playlistSub(it)) }
    }

    suspend fun songs(of: String): List<YTSong> {
        val path = if (of == "liked") "/me/tracks" else "/playlists/$of/items"
        val items = try { list(obj(call("GET", path, mapOf("limit" to "50"))).optJSONArray("items")) }
            catch (_: Exception) { throw HubError("Spotify hides this playlist's songs") }
        return items.mapNotNull { it.optJSONObject("item") ?: it.optJSONObject("track") }.filter { it.optString("uri").isNotEmpty() }.map(::song)
    }
}
