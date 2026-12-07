package tools.fmc.companion.hub

import android.annotation.SuppressLint
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.Handler
import android.os.Looper
import android.webkit.WebView
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import org.json.JSONArray
import org.json.JSONObject
import tools.fmc.companion.fetch
import tools.fmc.companion.hubkit.SpeakerProto
import tools.fmc.companion.hubkit.SpeakerTune
import tools.fmc.companion.hubkit.YTSong
import java.io.File
import java.net.URLDecoder
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.UUID

// CMFX iOS HubKit YTMusic.swift / YTSolver.swift on Android: YouTube's own web API (InnerTube) for search, radio,
// mixes and a song's audio; the audio decoded (MediaCodec) and shaped for the watch's speaker. Signed in (youtube.com's
// cookies), the clients that take an account give URLs locked by YouTube's player JavaScript: yt-dlp's solver
// (yt-dlp-ejs, bundled from ios/App/Hub/ytsolver) answers them, here in a WebView (no JavaScriptCore on Android).

class YTError(message: String) : Exception(message)

/** The signed-in session: youtube.com's cookies. */
class YTAccount(val cookies: Map<String, String>) {
    val header get() = cookies.entries.joinToString("; ") { "${it.key}=${it.value}" }
    val valid get() = sapisid != null
    private val sapisid get() = cookies["SAPISID"] ?: cookies["__Secure-3PAPISID"]

    fun authorization(origin: String = "https://www.youtube.com", now: Long = System.currentTimeMillis()): String? {
        val ts = Math.round(now / 1000.0).toString()
        val out = listOf("SAPISIDHASH" to sapisid, "SAPISID1PHASH" to cookies["__Secure-1PAPISID"], "SAPISID3PHASH" to cookies["__Secure-3PAPISID"])
            .mapNotNull { (scheme, sid) ->
                sid ?: return@mapNotNull null
                val h = MessageDigest.getInstance("SHA-1").digest("$ts $sid $origin".toByteArray()).joinToString("") { "%02x".format(it) }
                "$scheme ${ts}_$h"
            }
        return out.takeIf { it.isNotEmpty() }?.joinToString(" ")
    }
}

object YTMusic {
    private val webRemix = JSONObject().put("clientName", "WEB_REMIX").put("clientVersion", "1.20250310.01.00").put("hl", "en")
    private const val webUA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/18.3 Safari/605.1.15"

    private class Player(val client: JSONObject, val id: String, val js: Boolean, val signedIn: Boolean) {
        val ua get() = client.getString("userAgent")
    }

    private fun c(vararg kv: Pair<String, Any>) = JSONObject().apply { kv.forEach { put(it.first, it.second) } }
    private val tvSamsung = c("clientName" to "TVHTML5", "clientVersion" to "5.20260707", "deviceMake" to "Samsung", "deviceModel" to "UKS9800",
        "userAgent" to "Mozilla/5.0 (SMART-TV; Linux; Tizen 2.4.0) AppleWebKit/538.1 (KHTML, like Gecko) Version/2.4.0 TV Safari/538.1",
        "osName" to "Tizen", "osVersion" to "2.4.0", "hl" to "en")
    private val webEmbedded = c("clientName" to "WEB_EMBEDDED_PLAYER", "clientVersion" to "2.20260708.00.00", "hl" to "en",
        "userAgent" to "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/15.5 Safari/605.1.15,gzip(gfe)")
    private val visionOS = c("clientName" to "VISIONOS", "clientVersion" to "1.02", "deviceMake" to "Apple", "deviceModel" to "RealityDevice17,1",
        "userAgent" to "Mozilla/5.0 (Macintosh; Intel Mac OS X 15_7_3) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/26.0 Safari/605.1.15",
        "osName" to "visionOS", "osVersion" to "26.5.23O471", "hl" to "en")
    private val androidVR = c("clientName" to "ANDROID_VR", "clientVersion" to "1.65.10", "deviceMake" to "Oculus", "deviceModel" to "Quest 3",
        "androidSdkVersion" to 32, "osName" to "Android", "osVersion" to "12L", "hl" to "en",
        "userAgent" to "com.google.android.apps.youtube.vr.oculus/1.65.10 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip")

    private val players = listOf(
        Player(visionOS, "101", false, false), Player(androidVR, "28", false, false),
        Player(tvSamsung, "7", true, true), Player(webEmbedded, "56", true, true), Player(tvSamsung, "7", true, false),
    )

    @Volatile var account: YTAccount? = null
    @Volatile var solver: YTSolver? = null
    @Volatile var log: (String) -> Unit = {}
    @Volatile private var visitor: String? = null
    private const val songsOnly = "EgWKAQIIAWoKEAkQBRAKEAMQBA=="

    private suspend fun post(url: String, body0: JSONObject, ua: String, clientId: String, version: String, origin: String? = null,
                             headers: Map<String, String> = emptyMap(), anonymous: Boolean = true): JSONObject {
        val body = JSONObject(body0.toString())
        val h = mutableListOf("Content-Type" to "application/json", "User-Agent" to ua, "X-YouTube-Client-Name" to clientId,
            "X-YouTube-Client-Version" to version)
        if (anonymous) visitor?.let { v ->
            body.optJSONObject("context")?.optJSONObject("client")?.put("visitorData", v)
            h += "X-Goog-Visitor-Id" to v
        }
        if (origin != null) { h += "Origin" to origin; h += "Referer" to "$origin/" }
        headers.forEach { h += it.key to it.value }
        val (code, data) = fetch(url, 20_000, 16 shl 20, "POST", body.toString().toByteArray(), h)
        if (code != 200) throw YTError("YouTube answered $code")
        val j = runCatching { JSONObject(String(data)) }.getOrDefault(JSONObject())
        if (anonymous && visitor == null) j.optJSONObject("responseContext")?.optString("visitorData")?.takeIf { it.isNotEmpty() }?.let { visitor = it }
        return j
    }

    private suspend fun music(endpoint: String, body: JSONObject, signedIn: Boolean = false): JSONObject {
        body.put("context", JSONObject().put("client", JSONObject(webRemix.toString())))
        val headers = mutableMapOf<String, String>()
        val a = account
        val asAccount = signedIn && a?.valid == true
        if (asAccount) {
            headers["Cookie"] = a!!.header
            a.authorization("https://music.youtube.com")?.let { headers["Authorization"] = it }
            headers["X-Origin"] = "https://music.youtube.com"; headers["X-Goog-AuthUser"] = "0"
        }
        return post("https://music.youtube.com/youtubei/v1/$endpoint?prettyPrint=false", body, webUA, "67",
            webRemix.getString("clientVersion"), "https://music.youtube.com", headers, !asAccount)
    }

    fun loggedIn(j: JSONObject): Boolean? {
        var found: Boolean? = null
        walk(j.opt("responseContext") ?: JSONObject()) { d ->
            if (found == null && d.optString("key") == "logged_in" && d.has("value")) found = d.optString("value") == "1"
        }
        return found
    }

    suspend fun history(): List<YTSong>? {
        if (account?.valid != true) return null
        val j = music("browse", JSONObject().put("browseId", "FEmusic_history"), signedIn = true)
        if (loggedIn(j) == false) return null
        return songsInSearch(j).takeIf { it.isNotEmpty() }?.take(24)
    }

    /** Tells YouTube the account played [id] (YouTube Music's web player's playback ping), as iOS does. */
    suspend fun markPlayed(id: String): Boolean {
        val a = account?.takeIf { it.valid } ?: return false
        val body = JSONObject().put("videoId", id).put("contentCheckOk", true).put("racyCheckOk", true)
        runCatching { solver?.load()?.second }.getOrNull()?.let { sts ->
            body.put("playbackContext", JSONObject().put("contentPlaybackContext", JSONObject().put("signatureTimestamp", sts)))
        }
        val answer = runCatching { music("player", body, signedIn = true) }.getOrNull()
        if (answer != null && loggedIn(answer) == false) { log("history: YouTube took $id as signed out"); return false }
        val base = answer?.optJSONObject("playbackTracking")?.optJSONObject("videostatsPlaybackUrl")?.optString("baseUrl")
        if (base.isNullOrEmpty()) { log("history: no playback URL for $id"); return false }
        val abc = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789-_"
        val cpn = (1..16).map { abc.random() }.joinToString("")
        val u = android.net.Uri.parse(base)
        val b = u.buildUpon().clearQuery()
        for (k in u.queryParameterNames) if (k !in setOf("ver", "cpn", "c")) for (v in u.getQueryParameters(k)) b.appendQueryParameter(k, v)
        b.appendQueryParameter("ver", "2").appendQueryParameter("c", "WEB_REMIX").appendQueryParameter("cpn", cpn)
        val origin = "https://music.youtube.com"
        val h = mutableListOf("User-Agent" to webUA, "Cookie" to a.header, "X-Goog-AuthUser" to "0", "X-Origin" to origin,
            "Origin" to origin, "Referer" to "$origin/")
        a.authorization(origin)?.let { h += "Authorization" to it }
        val code = runCatching { fetch(b.build().toString(), 15_000, 1 shl 16, headers = h).first }.getOrDefault(0)
        if (code !in 200..299) log("history: YouTube answered $code for $id")
        return code in 200..299
    }

    suspend fun mixes(): List<Triple<String, String, String>> {
        val j = music("browse", JSONObject().put("browseId", "FEmusic_home"), signedIn = true)
        if (account?.valid == true && loggedIn(j) == false) log("home: signed in, but YouTube answered as signed out")
        return listsInHome(j)
    }

    fun listsInHome(j: Any): List<Triple<String, String, String>> {
        val out = mutableListOf<Triple<String, String, String>>()
        walk(j) { d ->
            val r = d.optJSONObject("musicTwoRowItemRenderer") ?: return@walk
            var id: String? = null
            walk(r.opt("navigationEndpoint") ?: JSONObject()) { e ->
                if (id == null) (e.optJSONObject("watchPlaylistEndpoint") ?: e.optJSONObject("watchEndpoint"))?.optString("playlistId")?.takeIf { it.isNotEmpty() }?.let { id = it }
                if (id == null) e.optJSONObject("browseEndpoint")?.optString("browseId")?.takeIf { it.startsWith("VL") }?.let { id = it.drop(2) }
            }
            if (id == null) walk(r) { if (id == null) it.optJSONObject("watchPlaylistEndpoint")?.optString("playlistId")?.takeIf { s -> s.isNotEmpty() }?.let { s -> id = s } }
            val name = text(r.opt("title"))
            if (id != null && name.isNotEmpty()) out += Triple(id!!, name, text(r.opt("subtitle")))
        }
        val all = out.distinctBy { it.first }
        val mix = all.filter { it.second.contains("mix", true) || it.first.startsWith("RDTMAK") }
        return (mix + all.filter { a -> mix.none { it.first == a.first } }).take(24)
    }

    suspend fun playlist(id: String) = songsInQueue(music("next", JSONObject().put("playlistId", id).put("isAudioOnly", true), signedIn = true))

    suspend fun search(q: String) = songsInSearch(music("search", JSONObject().put("query", q).put("params", songsOnly)))

    fun songsInSearch(j: Any): List<YTSong> {
        val out = mutableListOf<YTSong>()
        walk(j) { d ->
            val r = d.optJSONObject("musicResponsiveListItemRenderer") ?: return@walk
            val flex = r.optJSONArray("flexColumns") ?: JSONArray()
            val cols = (0 until flex.length()).map { i ->
                val runs = flex.optJSONObject(i)?.optJSONObject("musicResponsiveListItemFlexColumnRenderer")?.optJSONObject("text")?.optJSONArray("runs") ?: JSONArray()
                (0 until runs.length()).mapNotNull { runs.optJSONObject(it)?.optString("text") }
            }
            var id = r.optJSONObject("playlistItemData")?.optString("videoId")?.takeIf { it.isNotEmpty() }
            if (id == null) walk(r) { if (id == null) it.optJSONObject("watchEndpoint")?.optString("videoId")?.takeIf { s -> s.isNotEmpty() }?.let { s -> id = s } }
            val title = cols.firstOrNull()?.joinToString("").orEmpty()
            if (id == null || title.isEmpty()) return@walk
            val parts = (cols.getOrNull(1) ?: emptyList()).filter { it != " • " && it != " & " && it != ", " }
            val secs = parts.lastOrNull()?.let(::seconds) ?: 0
            val names = parts.filter { seconds(it) == null && it != "Song" && it != "Video" }.toMutableList()
            if (names.size > 1) names.removeAt(names.lastIndex)
            out += YTSong(id!!, title, names.joinToString(", "), secs)
        }
        return out.distinctBy { it.id }
    }

    suspend fun radio(id: String) = songsInQueue(music("next", JSONObject().put("videoId", id).put("playlistId", "RDAMVM$id").put("isAudioOnly", true)))

    fun songsInQueue(j: Any): List<YTSong> {
        val out = mutableListOf<YTSong>()
        walk(j) { d ->
            val r = d.optJSONObject("playlistPanelVideoRenderer") ?: return@walk
            val id = r.optString("videoId").ifEmpty { return@walk }
            out += YTSong(id, text(r.opt("title")), text(r.opt("shortBylineText")), seconds(text(r.opt("lengthText"))) ?: 0)
        }
        return out.distinctBy { it.id }
    }

    /** The song's AAC stream URL, its size, and which player gave it. */
    private suspend fun audioURL(id: String, skipping: Set<Int>): Triple<String, Int, Int> {
        var why = "No player answered"
        val acct = account?.takeIf { it.valid }
        for ((k, p) in players.withIndex()) {
            if ((p.signedIn && acct == null) || k in skipping) continue
            val body = JSONObject().put("context", JSONObject().put("client", JSONObject(p.client.toString())))
                .put("videoId", id).put("contentCheckOk", true).put("racyCheckOk", true)
            val headers = mutableMapOf<String, String>()
            if (p.js) {
                val s = solver ?: continue
                val sts = try { s.load().second } catch (e: Exception) { why = "Player script: ${e.message}"; continue }
                body.put("playbackContext", JSONObject().put("contentPlaybackContext", JSONObject().put("signatureTimestamp", sts)))
            }
            if (p.signedIn && acct != null) {
                headers["Cookie"] = acct.header
                acct.authorization()?.let { headers["Authorization"] = it }
                headers["X-Origin"] = "https://www.youtube.com"; headers["X-Youtube-Bootstrap-Logged-In"] = "true"
            }
            val j = try {
                post("https://www.youtube.com/youtubei/v1/player?prettyPrint=false", body, p.ua, p.id, p.client.getString("clientVersion"),
                    "https://www.youtube.com", headers)
            } catch (e: Exception) { why = e.message ?: "error"; continue }
            val play = j.optJSONObject("playabilityStatus")
            if (play?.optString("status") != "OK") {
                why = play?.optString("reason")?.ifEmpty { null } ?: "Not playable"
                log("player ${p.client.optString("clientName")}${if (p.signedIn) " signed in" else ""}: $why")
                continue
            }
            val secs = j.optJSONObject("videoDetails")?.optString("lengthSeconds")?.toIntOrNull() ?: 0
            val fa = j.optJSONObject("streamingData")?.optJSONArray("adaptiveFormats") ?: JSONArray()
            val formats = (0 until fa.length()).mapNotNull { fa.optJSONObject(it) }.filter { it.optString("mimeType").startsWith("audio/mp4") }
            val f = formats.firstOrNull { it.optInt("itag") == 140 } ?: formats.maxByOrNull { it.optInt("bitrate") }
            if (f == null) { why = "No AAC audio"; continue }
            try {
                return Triple(unlock(f), f.optString("contentLength").toIntOrNull() ?: (secs * 16_000), k)
            } catch (e: Exception) { why = e.message ?: "unlock"; log("unlock ${p.client.optString("clientName")}: $why") }
        }
        throw YTError(why)
    }

    private suspend fun unlock(f: JSONObject): String {
        var url: String
        var sig: Pair<String, String>? = null
        if (f.has("url")) url = f.getString("url")
        else if (f.has("signatureCipher")) {
            val q = f.getString("signatureCipher").split("&").associate { kv ->
                val i = kv.indexOf('='); URLDecoder.decode(kv.substring(0, i), "UTF-8") to URLDecoder.decode(kv.substring(i + 1), "UTF-8")
            }
            url = q["url"] ?: throw YTError("Decode: cipher")
            sig = (q["sp"] ?: "signature") to (q["s"] ?: throw YTError("Decode: cipher"))
        } else throw YTError("No audio stream")
        val u = android.net.Uri.parse(url)
        val n = u.getQueryParameter("n")
        if (sig == null && n == null) return url
        val s = solver ?: throw YTError("Decode: no solver")
        val (nAns, sAns) = s.solve(listOfNotNull(n), listOfNotNull(sig?.second))
        val b = u.buildUpon().clearQuery()
        for (k in u.queryParameterNames) for (v in u.getQueryParameters(k)) b.appendQueryParameter(k, if (k == "n" && n != null) nAns[n] ?: v else v)
        if (sig != null) sAns[sig.second]?.let { b.appendQueryParameter(sig.first, it) }
        return b.build().toString()
    }

    /** The stream's bytes, in 1 MiB ranges (one big request is throttled to playback speed). */
    private suspend fun download(url: String, size: Int, progress: suspend (Double) -> Unit): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val chunk = 1 shl 20
        while (true) {
            val u = android.net.Uri.parse(url).buildUpon().appendQueryParameter("range", "${out.size()}-${out.size() + chunk - 1}").build().toString()
            val (code, d) = fetch(u, 20_000, chunk + 1, anyHost = true)
            if (code != 200 && code != 206) throw YTError("YouTube answered $code")
            out.write(d)
            if (size > 0) progress(minOf(1.0, out.size().toDouble() / size))
            if (d.size < chunk) return out.toByteArray()
        }
    }

    /** An audio file's sound from [from] s as mono 16-bit at [rate] (MediaCodec decodes; resampled here). */
    suspend fun decode(file: File, from: Double = 0.0, rate: Int = SpeakerProto.rate): ShortArray =
        decode({ it.setDataSource(file.path) }, from, rate)

    /** The same from bytes in memory (a voice note: nothing written to disk). */
    suspend fun decode(data: ByteArray, rate: Int): ShortArray = decode({ it.setDataSource(object : android.media.MediaDataSource() {
        override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
            if (position >= data.size) return -1
            val n = minOf(size.toLong(), data.size - position).toInt()
            System.arraycopy(data, position.toInt(), buffer, offset, n)
            return n
        }
        override fun getSize() = data.size.toLong()
        override fun close() {}
    }) }, 0.0, rate)

    private suspend fun decode(source: (MediaExtractor) -> Unit, from: Double, rate: Int): ShortArray = withContext(Dispatchers.Default) {
        val ex = MediaExtractor()
        source(ex)
        val track = (0 until ex.trackCount).firstOrNull { ex.getTrackFormat(it).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true }
            ?: throw YTError("No audio stream")
        ex.selectTrack(track)
        val fmt = ex.getTrackFormat(track)
        if (from > 0) ex.seekTo((from * 1_000_000).toLong(), MediaExtractor.SEEK_TO_CLOSEST_SYNC)
        val codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
        codec.configure(fmt, null, null, 0)
        codec.start()
        var srcRate = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        var channels = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        val mono = ShortArrayBuilder()
        val info = MediaCodec.BufferInfo()
        var inDone = false
        try {
            while (true) {
                if (!inDone) {
                    val i = codec.dequeueInputBuffer(10_000)
                    if (i >= 0) {
                        val buf = codec.getInputBuffer(i)!!
                        val n = ex.readSampleData(buf, 0)
                        if (n < 0) { codec.queueInputBuffer(i, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM); inDone = true }
                        else { codec.queueInputBuffer(i, 0, n, ex.sampleTime, 0); ex.advance() }
                    }
                }
                val o = codec.dequeueOutputBuffer(info, 10_000)
                if (o == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    srcRate = codec.outputFormat.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    channels = codec.outputFormat.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                } else if (o >= 0) {
                    val buf = codec.getOutputBuffer(o)!!.order(java.nio.ByteOrder.LITTLE_ENDIAN).asShortBuffer()
                    val n = info.size / 2 / channels
                    val s = ShortArray(n)
                    for (k in 0 until n) { var acc = 0; for (ch in 0 until channels) acc += buf.get(); s[k] = (acc / channels).toShort() }
                    mono.add(s)
                    codec.releaseOutputBuffer(o, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                }
            }
        } finally { codec.stop(); codec.release(); ex.release() }
        resample(mono.toArray(), srcRate, rate)
    }

    /** Low-passed under the new Nyquist (twice), then read at the new rate. */
    fun resample(x: ShortArray, from: Int, to: Int): ShortArray {
        if (from == to || x.isEmpty()) return x
        var d = DoubleArray(x.size) { x[it].toDouble() }
        if (to < from) { val cut = to * 0.45; d = SpeakerTune.lowpass(SpeakerTune.lowpass(d, from.toDouble(), cut), from.toDouble(), cut) }
        val n = (x.size.toLong() * to / from).toInt()
        val out = ShortArray(n)
        for (i in 0 until n) {
            val t = i.toDouble() * from / to
            val k = t.toInt(); val f = t - k
            val a = d[minOf(k, d.size - 1)]; val b = d[minOf(k + 1, d.size - 1)]
            out[i] = (a + (b - a) * f).coerceIn(-32768.0, 32767.0).toInt().toShort()
        }
        return out
    }

    /** A song as the watch's tuned 10.67 kHz samples from [from] s; the audio is held only for this. */
    suspend fun samples(context: Context, id: String, from: Int = 0, level: Boolean = false, smooth: Boolean = true,
                        progress: suspend (Int) -> Unit = {}): ShortArray {
        progress(3)
        val refused = mutableSetOf<Int>()
        var data: ByteArray
        while (true) {
            val (url, size, k) = audioURL(id, refused)
            progress(8)
            try { data = download(url, size) { progress(8 + (it * 72).toInt()) }; break }
            catch (e: YTError) {
                if ("403" in e.message.orEmpty() || "410" in e.message.orEmpty()) { log("stream $k: ${e.message}"); refused += k } else throw e
            }
        }
        progress(82)
        val file = File(context.cacheDir, UUID.randomUUID().toString() + ".m4a")
        try {
            file.writeBytes(data)
            val pcm = decode(file, from.toDouble())
            progress(88)
            return withContext(Dispatchers.Default) { SpeakerTune.forSpeaker(pcm, SpeakerProto.rate, level, smooth) }
        } finally { file.delete() }
    }

    fun walk(v: Any?, f: (JSONObject) -> Unit) {
        when (v) {
            is JSONObject -> { f(v); v.keys().forEach { walk(v.opt(it), f) } }
            is JSONArray -> for (i in 0 until v.length()) walk(v.opt(i), f)
        }
    }

    fun text(v: Any?): String {
        val d = v as? JSONObject ?: return ""
        if (d.has("simpleText")) return d.optString("simpleText")
        val runs = d.optJSONArray("runs") ?: return ""
        return (0 until runs.length()).joinToString("") { runs.optJSONObject(it)?.optString("text").orEmpty() }
    }

    fun seconds(s: String): Int? {
        val p = s.split(":")
        if (p.size !in 2..3 || p.any { it.isEmpty() || !it.all(Char::isDigit) }) return null
        return p.fold(0) { a, x -> a * 60 + x.toInt() }
    }

    @Suppress("unused") private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")
}

/** yt-dlp-ejs in a WebView (iOS: JavaScriptCore). One player at a time; its preprocessed form kept for the next songs. */
class YTSolver(private val context: Context, private val lib: String, private val core: String) {
    private var player: Triple<String, Int, String>? = null
    private val main = Handler(Looper.getMainLooper())
    private var web: WebView? = null

    /** The current player's id and its signature timestamp. */
    suspend fun load(): Pair<String, Int> {
        val api = String(fetch("https://www.youtube.com/iframe_api", 20_000).second)
        val id = Regex("""player\\?/([0-9a-fA-F]{8})\\?/""").find(api)?.groupValues?.get(1) ?: throw YTError("Decode: no player id")
        player?.let { if (it.first == id) return it.first to it.second }
        val js = String(fetch("https://www.youtube.com/s/player/$id/player_ias.vflset/en_US/base.js", 30_000, 16 shl 20).second)
        val sts = Regex("""(?:signatureTimestamp|sts)\s*:\s*(\d{5})""").find(js)?.groupValues?.get(1)?.toInt()
            ?: throw YTError("Decode: no signature timestamp")
        val out = run(JSONObject().put("type", "player").put("player", js).put("output_preprocessed", true).put("requests", JSONArray()))
        val pre = out.optString("preprocessed_player").ifEmpty { throw YTError("Decode: player not solved") }
        player = Triple(id, sts, pre)
        return id to sts
    }

    suspend fun solve(n: List<String>, sig: List<String>): Pair<Map<String, String>, Map<String, String>> {
        val pre = player?.third ?: throw YTError("Decode: no player")
        val reqs = JSONArray()
        if (n.isNotEmpty()) reqs.put(JSONObject().put("type", "n").put("challenges", JSONArray(n)))
        if (sig.isNotEmpty()) reqs.put(JSONObject().put("type", "sig").put("challenges", JSONArray(sig)))
        val out = run(JSONObject().put("type", "preprocessed").put("preprocessed_player", pre).put("requests", reqs))
        val resp = out.optJSONArray("responses") ?: JSONArray()
        val nn = mutableMapOf<String, String>(); val ss = mutableMapOf<String, String>()
        for (i in 0 until reqs.length()) {
            val r = resp.optJSONObject(i) ?: throw YTError("Decode: challenge")
            if (r.optString("type") != "result") throw YTError("Decode: ${r.optString("error", "challenge")}")
            val data = r.getJSONObject("data")
            val target = if (reqs.getJSONObject(i).getString("type") == "n") nn else ss
            data.keys().forEach { target[it] = data.getString(it) }
        }
        return nn to ss
    }

    @SuppressLint("SetJavaScriptEnabled")
    private suspend fun run(input: JSONObject): JSONObject {
        val result = CompletableDeferred<String?>()
        main.post {
            val w = web ?: WebView(context.applicationContext).also {
                it.settings.javaScriptEnabled = true
                // the solver's scripts once; each run then calls jsc
                it.evaluateJavascript(lib + "\n;Object.assign(globalThis, lib);\n" + core + "\n;0", null)
                web = it
            }
            w.evaluateJavascript("JSON.stringify(jsc(" + input.toString() + "))") { r -> result.complete(r) }
        }
        val raw = withTimeout(60_000) { result.await() } ?: throw YTError("Decode: no answer")
        // evaluateJavascript gives the value as JSON: a JSON string of our JSON string
        val s = runCatching { JSONArray("[$raw]").getString(0) }.getOrNull() ?: throw YTError("Decode: no answer")
        val out = JSONObject(s)
        if (out.optString("type") == "error") throw YTError("Decode: ${out.optString("error", "solver")}")
        return out
    }
}
