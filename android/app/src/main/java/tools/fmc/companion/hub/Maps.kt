package tools.fmc.companion.hub

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONObject
import tools.fmc.companion.fetch
import tools.fmc.companion.granted
import tools.fmc.companion.hubkit.AtlasScene
import tools.fmc.companion.hubkit.MapPack
import tools.fmc.companion.hubkit.Pt
import tools.fmc.companion.hubkit.VectorPack
import kotlin.coroutines.coroutineContext

// The watch's Offline Maps app (cmf-watch-sdk sdk/examples/maps; iOS Maps.swift). An area picked here is cut from
// OpenStreetMap's vector data (OpenFreeMap) into cells at three levels (VectorPack) and saved on the watch, which
// draws the map itself and then needs no phone. The phone only finds a route when the watch asks for one. Nothing is
// kept here: the tiles are fetched for the build and dropped.

object Maps : WatchService {
    override val app = "Offline Maps"
    @Volatile var radiusKm = 10.0
    @Volatile var detailKm = 3.0
    @Volatile var progress: Pair<Int, Int>? = null; private set
    @Volatile var cleaning = false; private set
    @Volatile var status: String? = null
    private val acks = Channel<ByteArray>(Channel.UNLIMITED)
    private var job: Job? = null
    private class Found(val pts: List<Pt>, val metres: Double, val secs: Double, val turns: List<VectorPack.Turn>)
    private val found = HashMap<Int, List<Found>>()
    private val routeJobs = HashMap<Int, Job>()

    override fun receive(context: Context, m: ByteArray) {
        if (m.isEmpty()) return
        when (m[0].toInt().toChar()) {
            'a', 'k', 'w' -> acks.trySend(m)
            'x' -> if (m.size == 4) {
                val n = (m[1].toInt() and 0xFF) or ((m[2].toInt() and 0xFF) shl 8)
                status = listOf("Watch storage clean: $n files deleted", "$n files deleted; some were out of the watch's view: clean again",
                    "Only the map deleted (the watch's loader needs updating to clean everything)")[minOf(m[3].toInt() and 0xFF, 2)]
                cleaning = false
            }
            'D' -> VectorPack.parseAsk(m)?.let { ask ->
                routeJobs[ask.mode]?.cancel()
                routeJobs[ask.mode] = Hub.scope.launch { route(ask) }
            }
            'p' -> if (m.size == 3) {
                val mode = m[1].toInt() and 0xFF; val k = m[2].toInt() and 0xFF
                val w = found[mode]?.getOrNull(k) ?: return
                Hub.scope.launch { runCatching { Hub.send(app, VectorPack.turns(w.turns) + VectorPack.route(w.pts, w.metres, w.secs)) } }
            }
            'l' -> { val r = PhoneFix.ask(); Hub.scope.launch { runCatching { Hub.send(app, r) } } }
        }
    }

    private suspend fun ack(): ByteArray? = withTimeoutOrNull(30_000) { acks.receive() }

    val levels get() = VectorPack.levels(radiusKm, detailKm)
    val cellCount get() = VectorPack.cellCount(levels)

    fun build(lat: Double, lon: Double) {
        job?.cancel()
        job = Hub.scope.launch { run(lat, lon) }
    }

    fun cleanWatch() {
        job?.cancel()
        progress = null
        cleaning = true
        status = "Cleaning the watch's storage…"
        Hub.scope.launch {
            try { Hub.send(app, byteArrayOf('X'.code.toByte())) } catch (e: Exception) { cleaning = false; status = e.message }
        }
    }

    fun cancel() { job?.cancel(); progress = null; status = "Stopped" }

    private suspend fun run(lat: Double, lon: Double) {
        while (acks.tryReceive().isSuccess) { /* old acks */ }
        val levels = this.levels
        val o = lat to lon
        val total = VectorPack.cellCount(levels)
        var done = 0; var files = 0; var bytes = 0
        val named = mutableListOf<VectorPack.Named>()
        try {
            progress = 0 to total
            Hub.send(app, VectorPack.progressMessage(0, total))
            for ((li, l) in levels.withIndex()) {
                status = "Fetching map data (${listOf("overview", "roads", "streets")[minOf(li, 2)]})…"
                val need = AtlasScene.tiles(0.0 to 0.0, -l.x0.toDouble() + 30, o, l.z)
                val got = HashMap<String, List<AtlasScene.Feature>>()
                for (batch in need.chunked(8)) {
                    coroutineContext.ensureActive()
                    for (t in VectorTiles.features(batch, l.z, keep = false)) got["${t.tile.first}-${t.tile.second}"] = t.features
                }
                status = null
                for (row in 0 until l.n) for (col in 0 until l.n) {
                    coroutineContext.ensureActive()
                    val under = VectorPack.tiles(l, col, row, o).mapNotNull { t -> got["${t.first}-${t.second}"]?.let { AtlasScene.TileFeatures(t, it) } }
                    val (data, names) = withContext(Dispatchers.Default) { VectorPack.cell(under, l, col, row, o) to VectorPack.names(under, l, col, row, o) }
                    named += names
                    if (data.isNotEmpty()) { sendFile(VectorPack.cellName(li, col, row), data); files++; bytes += data.size }
                    done++
                    progress = done to total
                    if (done % 4 == 0) Hub.send(app, VectorPack.progressMessage(done, total))
                }
            }
            status = "Saving names for search…"
            val n = withContext(Dispatchers.Default) { VectorPack.namesFile(named) }
            sendFile("n", n)
            bytes += n.size
            status = null
            sendFile("idx", VectorPack.index(levels, lat, lon))
            Hub.send(app, byteArrayOf('Z'.code.toByte()))
            ack()
            status = "Saved on the watch: $files parts, ${bytes / 1024} KB"
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            status = e.message
        } finally { progress = null }
    }

    private suspend fun sendFile(name: String, data: ByteArray) {
        Hub.send(app, MapPack.fileMessages(name, data))
        ack()
    }

    /** Routes the watch asked for (car, bike, walk): up to three of OpenStreetMap's, their times (`O`, `o`). */
    private suspend fun route(ask: VectorPack.RouteAsk) {
        val o = ask.origin
        val mode = ask.mode
        val src: Pt = ask.from?.let { AtlasScene.latLon(it.first, it.second, o) }
            ?: Nav.here()?.let { it.latitude to it.longitude }
            ?: return run { runCatching { Hub.send(app, VectorPack.ways(mode, emptyList())) } }
        val dst = AtlasScene.latLon(ask.to.first, ask.to.second, o)
        val ways = osrm(src, dst, listOf("car", "bike", "foot")[mode])
        coroutineContext.ensureActive()
        found[mode] = ways.take(3).map { w ->
            Found(w.coords.map { AtlasScene.xy(it, o) }, w.metres, w.secs, w.turns.map { VectorPack.Turn(it.kind, it.dir, AtlasScene.xy(it.at, o), it.street) })
        }
        runCatching { Hub.send(app, VectorPack.ways(mode, found[mode].orEmpty().map { it.secs to it.metres })) }
    }

    private class RawTurn(val kind: Int, val dir: Int, val at: Pt, val street: String)
    private class Way(val coords: List<Pt>, val metres: Double, val secs: Double, val turns: List<RawTurn>)

    private suspend fun osrm(a: Pt, b: Pt, profile: String): List<Way> {
        val s = String.format(java.util.Locale.ROOT, "%.6f,%.6f;%.6f,%.6f", a.second, a.first, b.second, b.first)
        val url = "https://routing.openstreetmap.de/routed-$profile/route/v1/driving/$s?alternatives=3&overview=full&geometries=geojson&steps=true"
        val (code, body) = runCatching { fetch(url, 12_000, 8 shl 20, headers = listOf("User-Agent" to NavService.UA)) }.getOrNull() ?: return emptyList()
        if (code != 200) return emptyList()
        val j = runCatching { JSONObject(String(body)) }.getOrNull() ?: return emptyList()
        if (j.optString("code") != "Ok") return emptyList()
        val routes = j.optJSONArray("routes") ?: return emptyList()
        return (0 until routes.length()).mapNotNull { i ->
            val r = routes.getJSONObject(i)
            val line = r.optJSONObject("geometry")?.optJSONArray("coordinates") ?: return@mapNotNull null
            if (line.length() < 2) return@mapNotNull null
            val turns = mutableListOf<RawTurn>()
            val legs = r.optJSONArray("legs")
            for (li in 0 until (legs?.length() ?: 0)) {
                val steps = legs!!.getJSONObject(li).optJSONArray("steps") ?: continue
                for (si in 0 until steps.length()) {
                    val st = steps.getJSONObject(si)
                    val m = st.optJSONObject("maneuver") ?: continue
                    val loc = m.optJSONArray("location") ?: continue
                    if (loc.length() != 2) continue
                    val (kind, dir) = VectorPack.osrmTurn(m.optString("type", "turn"), m.optString("modifier").ifEmpty { null }) ?: continue
                    turns += RawTurn(kind, dir, loc.getDouble(1) to loc.getDouble(0), if (kind == 2) "" else st.optString("name"))
                }
            }
            Way((0 until line.length()).map { line.getJSONArray(it).let { c -> c.getDouble(1) to c.getDouble(0) } },
                r.optDouble("distance", 0.0), r.optDouble("duration", 0.0), turns)
        }
    }
}

/** The phone's location for Offline Maps: on while the watch asks (`l`), off 8 s after it stops. `L lat lon acc`, or a bare `L`. */
object PhoneFix {
    @Volatile private var on = false
    @Volatile private var askedAt = 0L
    @Volatile private var fix: Location? = null
    private val listener = LocationListener { fix = it }

    @SuppressLint("MissingPermission")
    fun ask(): ByteArray {
        askedAt = System.currentTimeMillis()
        val c = Hub.context
        if (!on && granted(c, Manifest.permission.ACCESS_FINE_LOCATION)) {
            on = true
            Hub.scope.launch(Dispatchers.Main) {
                val lm = c.getSystemService(LocationManager::class.java)
                val provider = if (lm.hasProvider(LocationManager.FUSED_PROVIDER)) LocationManager.FUSED_PROVIDER else LocationManager.GPS_PROVIDER
                runCatching { lm.requestLocationUpdates(provider, 1000L, 3f, listener, Looper.getMainLooper()) }
                while (on) {
                    delay(4000)
                    if (System.currentTimeMillis() - askedAt >= 8000) { on = false; lm.removeUpdates(listener) }
                }
            }
        }
        val l = fix?.takeIf { System.currentTimeMillis() - it.time < 10_000 && it.accuracy < 100 } ?: return byteArrayOf('L'.code.toByte())
        return tools.fmc.companion.hubkit.Msg('L').le32(Math.round(l.latitude * 1e7).toInt()).le32(Math.round(l.longitude * 1e7).toInt())
            .le16(Math.round(l.accuracy)).done()
    }
}
