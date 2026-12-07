package tools.fmc.companion.hub

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.os.Looper
import android.service.notification.StatusBarNotification
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import tools.fmc.companion.fetch
import tools.fmc.companion.granted
import tools.fmc.companion.hubkit.AtlasProto
import tools.fmc.companion.wire.NavWire
import tools.fmc.companion.wire.WireError
import java.net.URLEncoder
import java.time.LocalTime
import kotlin.coroutines.resume
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin

// The watch's Navigation app (cmf-watch-sdk sdk/examples/nav; CMFX iOS Nav.swift), and Maps' own turn by turn (the
// same service with Maps as its target). Directions from OpenStreetMap (OSRM: FOSSGIS's foot/bike/car servers, then
// the demo's roads; iOS has Apple's as well), turns to the watch as the phone moves. Location runs only while a route
// is on (or for one answer), and stops at the end. Navigation also has Google Maps' turns (Nav below).

/** A place to go to. */
data class Place(val name: String, val detail: String, val lat: Double, val lon: Double)

open class NavService(val target: String) {
    enum class Mode { DRIVE, BIKE, WALK }
    @Volatile var mode = Mode.WALK
    var walking: Boolean
        get() = mode == Mode.WALK
        set(v) { mode = if (v) Mode.WALK else Mode.DRIVE }

    @Volatile var destination: Place? = null; protected set
    @Volatile var active = false; protected set
    @Volatile var status: String? = null; protected set
    @Volatile var working: String? = null; protected set

    protected val ctx: Context get() = Hub.context

    companion object {
        /** Navigation's and Maps' work, one job at a time (suspended ones let others run, as iOS's main actor). */
        val line = Dispatchers.Default.limitedParallelism(1)
        const val UA = "CMFX (watch navigation)"
        const val NAVIGATION = "Navigation"

        fun bearing(aLat: Double, aLon: Double, bLat: Double, bLon: Double): Double {
            val p1 = aLat * PI / 180; val p2 = bLat * PI / 180
            val dl = (bLon - aLon) * PI / 180
            val y = sin(dl) * cos(p2); val x = cos(p1) * sin(p2) - sin(p1) * cos(p2) * cos(dl)
            return (atan2(y, x) * 180 / PI + 360) % 360
        }

        fun metres(aLat: Double, aLon: Double, bLat: Double, bLon: Double): Double =
            FloatArray(1).also { Location.distanceBetween(aLat, aLon, bLat, bLon, it) }[0].toDouble()
    }

    // ---- the watch's own GPS (Maps' ◎ held): its fixes stand in for the phone's while they keep coming

    private var watchFix: Location? = null
    private val usingWatch get() = watchFix?.let { System.currentTimeMillis() - it.time < 5000 } ?: false
    private var phoneFix: Location? = null
    protected val phoneOrWatch: Location? get() = if (usingWatch) watchFix else phoneFix ?: lastKnown()

    fun watch(lat: Double, lon: Double, alt: Double, sats: Int) {
        if (lat !in -90.0..90.0 || lon !in -180.0..180.0) return
        val loc = Location("watch").apply {
            latitude = lat; longitude = lon; altitude = alt; time = System.currentTimeMillis()
            accuracy = if (sats >= 7) 8f else if (sats >= 5) 15f else 30f
        }
        watchFix?.let { p ->
            val d = metres(p.latitude, p.longitude, lat, lon); val dt = (loc.time - p.time) / 1000.0
            if (dt > 0 && dt < 10) loc.speed = (d / dt).toFloat()
            if (d >= 3) loc.bearing = bearing(p.latitude, p.longitude, lat, lon).toFloat()
            else if (p.hasBearing()) loc.bearing = p.bearing
        }
        watchFix = loc
        Hub.scope.launch(line) { update(loc) }
    }

    fun watchOff() { watchFix = null }

    // ---- the route
    private var originLat = 0.0; private var originLon = 0.0
    private var pts: List<Pair<Double, Double>> = emptyList()
    private var cum: List<Double> = emptyList()
    /** lat, lon */
    var coords: List<Pair<Double, Double>> = emptyList(); private set
    var steps: List<AtlasProto.Step> = emptyList(); private set
    var expected = 0.0; private set
    val length get() = cum.lastOrNull() ?: 0.0
    private var last = 0L
    private var lastIdx = -1
    private var keepOrigin = false
    private var lastS: Double? = null
    private val progress = ArrayDeque<Pair<Long, Double>>()
    private var rerouting = false
    private var reroutedAt = 0L
    private var offCount = 0
    private var ticker: Job? = null
    /** Stops on the way, in order (Maps adds them); passed ones drop off. */
    val stops = mutableListOf<Place>()
    private val stopAt = ArrayDeque<Double>()
    private var planFix: Location? = null

    /** The route's frame: its start. */
    val frame: Pair<Double, Double> get() = originLat to originLon

    fun clearPlan() {
        if (active) return
        destination = null; stops.clear(); alternatives = emptyList(); coords = emptyList(); status = null
    }

    open suspend fun start(to: Place) {
        if (!plan(to)) return
        begin()
    }

    /** The route to [to] from here, not started. false: we don't know where we are. */
    suspend fun plan(to: Place): Boolean {
        destination = to
        chosen = 0
        keepOrigin = active && coords.isNotEmpty()
        status = null
        working = "Finding where you are…"
        try {
            val here = here()
            if (here == null) {
                planFix = null
                status = if (!granted(ctx, Manifest.permission.ACCESS_FINE_LOCATION)) "Location is off for CMFX: allow it on the Navigation page"
                    else "Couldn't find where you are"
                return false
            }
            planFix = here
            working = "Finding a route…"
            alternatives = emptyList()
            val ok = osrm(here.latitude, here.longitude, to.lat, to.lon)
            if (ok == null) {
                loadDirect(here.latitude, here.longitude, to.lat, to.lon)
                status = "No route found: the watch points straight at it"
            } else if (!ok) status = "No ${if (mode == Mode.BIKE) "cycling" else "walking"} route there: following the roads"
            return true
        } finally { keepOrigin = false; working = null }
    }

    /** Turns to the watch from now on, as the phone moves. */
    suspend fun begin() {
        active = true
        follow(true)
        lastS = null; progress.clear(); offCount = 0
        runCatching { sendRoute() }.onFailure { status = it.message }
        updateNow()
        ticker?.cancel()
        ticker = Hub.scope.launch(line) {
            while (active) {
                delay(4000)
                if (!active) return@launch
                if (System.currentTimeMillis() - last >= 4000) phoneOrWatch?.let { update(it) }
            }
        }
    }

    /** OSRM routes: [Alt] are their JSON. */
    var alternatives: List<JSONObject> = emptyList(); private set
    var chosen = 0; private set

    data class AltRow(val secs: Double, val metres: Double, val via: String)

    val alternativeRows: List<AltRow>
        get() = alternatives.map { r ->
            val via = r.optJSONArray("legs")?.optJSONObject(0)?.optString("summary").orEmpty()
            AltRow(r.optDouble("duration", 0.0), r.optDouble("distance", 0.0), via.ifEmpty { "the roads" })
        }

    val alternativeLines: List<List<Pair<Double, Double>>>
        get() = alternatives.map { r ->
            val line = r.optJSONObject("geometry")?.optJSONArray("coordinates") ?: JSONArray()
            (0 until line.length()).mapNotNull { line.optJSONArray(it)?.takeIf { c -> c.length() >= 2 }?.let { c -> c.getDouble(1) to c.getDouble(0) } }
        }

    fun choose(k: Int) {
        val r = alternatives.getOrNull(k) ?: return
        chosen = k
        loadOSRM(r)
    }

    private var heading: Double? = null

    /** null: no answer; true: the way asked; false: walking/cycling had none, the roads are used. */
    private suspend fun osrm(aLat: Double, aLon: Double, bLat: Double, bLon: Double, quick: Boolean = false): Boolean? {
        val base = "https://routing.openstreetmap.de/routed-"
        val n = if (quick) 1 else 2
        val own = when (mode) { Mode.WALK -> List(n) { "foot" to base + "foot" }; Mode.BIKE -> List(n) { "bike" to base + "bike" }; Mode.DRIVE -> emptyList() }
        val tries = own + List(n) { "car" to base + "car" } + listOf("car" to "https://router.project-osrm.org")
        for ((profile, server) in tries) {
            val routes = osrmRoutes(server, aLat, aLon, bLat, bLon, if (quick) 8000 else 20_000) ?: continue
            val all = routes.toMutableList()
            if (mode == Mode.WALK && profile == "foot") {
                val foot = all.first()
                val car = osrmRoutes(base + "car", aLat, aLon, bLat, bLon, if (quick) 6000 else 10_000)?.firstOrNull()
                val fd = foot.optDouble("distance", Double.NaN); val cd = car?.optDouble("distance", Double.NaN) ?: Double.NaN
                if (car != null && !fd.isNaN() && !cd.isNaN() && cd < fd - 30) {
                    val walked = JSONObject(car.toString())
                    val pace = foot.optDouble("duration", fd / 1.4) / max(fd, 1.0)
                    walked.put("duration", cd * pace)
                    all.add(0, walked)
                }
            }
            val shortest = all.minOfOrNull { it.optDouble("distance", 0.0) } ?: 0.0
            val kept = all.filter { it.optDouble("distance", 0.0) <= max(shortest * 1.8, shortest + 1500) }
            alternatives = kept.take(3)
            loadOSRM(kept[0])
            return profile != "car" || mode == Mode.DRIVE
        }
        return null
    }

    private suspend fun osrmRoutes(server: String, aLat: Double, aLon: Double, bLat: Double, bLon: Double, wait: Int): List<JSONObject>? {
        val via = listOf(aLat to aLon) + stops.map { it.lat to it.lon } + listOf(bLat to bLon)
        var q = "steps=true&overview=full&geometries=geojson&alternatives=${via.size == 2}"
        heading?.let { h -> q += "&bearings=${Math.round(h) % 360},60" + ";".repeat(via.size - 1) }
        val url = "$server/route/v1/driving/" + via.joinToString(";") { "${it.second},${it.first}" } + "?" + q
        val (code, body) = runCatching { fetch(url, wait, max = 8 shl 20, headers = listOf("User-Agent" to UA)) }.getOrNull() ?: return null
        if (code != 200) return null
        return runCatching {
            val j = JSONObject(String(body))
            if (j.optString("code") != "Ok") return null
            val rs = j.getJSONArray("routes")
            val first = rs.getJSONObject(0).optJSONObject("geometry")?.optJSONArray("coordinates")
            if (first == null || first.length() < 2) return null
            (0 until rs.length()).map { rs.getJSONObject(it) }
        }.getOrNull()
    }

    private fun loadOSRM(r: JSONObject) {
        val line = r.optJSONObject("geometry")?.optJSONArray("coordinates") ?: return
        if (line.length() < 2) return
        coords = (0 until line.length()).map { line.getJSONArray(it).let { c -> c.getDouble(1) to c.getDouble(0) } }
        if (!keepOrigin) { originLat = coords[0].first; originLon = coords[0].second }
        setLine()
        expected = r.optDouble("duration", 0.0)
        var at = 0.0
        val out = mutableListOf<AtlasProto.Step>()
        stopAt.clear()
        val legs = r.optJSONArray("legs") ?: JSONArray()
        for (li in 0 until legs.length()) {
            val ss = legs.getJSONObject(li).optJSONArray("steps") ?: continue
            for (si in 0 until ss.length()) {
                val st = ss.getJSONObject(si)
                val m = st.optJSONObject("maneuver") ?: JSONObject()
                val type = m.optString("type")
                if (type != "depart") {
                    val (kind, dir) = NavWire.osrmManeuver(type, m.optString("modifier"))
                    val name = st.optString("name")
                    val stop = kind == NavWire.Kind.ARRIVE && li < legs.length() - 1
                    if (stop) stopAt.addLast(at)
                    out += AtlasProto.Step(at, kind, dir, if (stop) stopName(li) else if (kind == NavWire.Kind.ARRIVE) "Arrive" else name.ifEmpty { "Continue" })
                }
                at += st.optDouble("distance", 0.0)
            }
        }
        if (out.isEmpty() || out.last().kind != NavWire.Kind.ARRIVE) out += AtlasProto.Step(cum.lastOrNull() ?: at, NavWire.Kind.ARRIVE, 0, "Arrive")
        steps = out
    }

    private fun stopName(k: Int) = stops.getOrNull(k)?.name ?: "your stop"

    /** How long to [to] by [way] and how far, without changing the route. null: no route that way. */
    suspend fun summary(to: Place, way: Mode): Pair<Double, Double>? {
        val here = here() ?: return null
        val a = here.latitude to here.longitude; val b = to.lat to to.lon
        if (way == Mode.WALK) {
            return coroutineScope {
                val foot = async { osrmSummary("foot", a, b, way) }
                val car = async { osrmSummary("car", a, b, Mode.DRIVE) }
                val f = foot.await(); val c = car.await()
                if (c != null && c.second < (f?.second ?: Double.MAX_VALUE) - 30) {
                    val pace = f?.let { it.first / max(it.second, 1.0) } ?: (1 / 1.35)
                    c.second * pace to c.second
                } else f
            }
        }
        return osrmSummary(if (way == Mode.DRIVE) "car" else "bike", a, b, way)
    }

    private suspend fun osrmSummary(profile: String, a: Pair<Double, Double>, b: Pair<Double, Double>, way: Mode): Pair<Double, Double>? {
        val base = "https://routing.openstreetmap.de/routed-$profile"
        for (server in listOf(base, base) + if (way == Mode.DRIVE) listOf("https://router.project-osrm.org") else emptyList()) {
            val url = "$server/route/v1/driving/${a.second},${a.first};${b.second},${b.first}?overview=false"
            val (code, body) = runCatching { fetch(url, 15_000, headers = listOf("User-Agent" to UA)) }.getOrNull() ?: continue
            if (code != 200) continue
            val j = runCatching { JSONObject(String(body)) }.getOrNull() ?: continue
            if (j.optString("code") != "Ok") break
            val r = j.optJSONArray("routes")?.optJSONObject(0) ?: break
            return r.optDouble("duration") to r.optDouble("distance")
        }
        return null
    }

    private fun loadDirect(aLat: Double, aLon: Double, bLat: Double, bLon: Double) {
        alternatives = emptyList()
        if (!keepOrigin) { originLat = aLat; originLon = aLon }
        coords = listOf(aLat to aLon, bLat to bLon)
        setLine()
        expected = length / when (mode) { Mode.WALK -> 1.4; Mode.BIKE -> 4.5; Mode.DRIVE -> 11.0 }
        steps = listOf(AtlasProto.Step(length, NavWire.Kind.ARRIVE, 0, "Straight to the pin"))
        stopAt.clear()
    }

    private fun setLine() {
        pts = coords.map { local(it.first, it.second) }
        val c = ArrayList<Double>(pts.size)
        c += 0.0
        for (i in 1 until pts.size) c += c[i - 1] + hypot(pts[i].first - pts[i - 1].first, pts[i].second - pts[i - 1].second)
        cum = c
    }

    protected fun local(lat: Double, lon: Double) =
        (lon - originLon) * cos(originLat * PI / 180) * 111_320 to (lat - originLat) * 110_540

    fun routeMessages(): List<ByteArray> = NavWire.route(NavWire.simplify(pts))

    protected suspend fun sendRoute() = Hub.send(target, routeMessages())

    protected suspend fun updateNow() {
        if (!active) return
        val l = phoneOrWatch ?: planFix ?: return
        last = 0
        update(l)
    }

    /** Stopped by the person (the page's Stop, the watch's ✕): Navigation back to its start screen. */
    open suspend fun end() {
        val was = active
        stop()
        if (was && target == NAVIGATION) runCatching { Hub.send(target, NavWire.ended) }
    }

    open fun stop() {
        ticker?.cancel(); ticker = null
        active = false
        Hub.scope.launch(line) { follow(false) }
    }

    private fun along(p: Pair<Double, Double>, lo: Double, hi: Double): Pair<Double, Double> {
        var bestS = 0.0; var bestD = Double.MAX_VALUE
        for (i in 0 until pts.size - 1) {
            if (cum[i + 1] < lo || cum[i] > hi) continue
            val a = pts[i]; val b = pts[i + 1]
            val dx = b.first - a.first; val dy = b.second - a.second
            val t = (((p.first - a.first) * dx + (p.second - a.second) * dy) / max(dx * dx + dy * dy, 1e-9)).coerceIn(0.0, 1.0)
            val d = hypot(p.first - (a.first + dx * t), p.second - (a.second + dy * t))
            if (d < bestD) { bestD = d; bestS = cum[i] + t * (cum[i + 1] - cum[i]) }
        }
        return bestS to bestD
    }

    private fun along(p: Pair<Double, Double>): Pair<Double, Double> {
        val s0 = lastS ?: return along(p, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY)
        val near = along(p, s0 - 150, s0 + 1500)
        if (near.second < 40) return near
        val any = along(p, Double.NEGATIVE_INFINITY, Double.POSITIVE_INFINITY)
        return if (any.second < near.second - 15) any else near
    }

    protected open suspend fun update(loc: Location) {
        if (!active || pts.isEmpty()) return
        val now = System.currentTimeMillis()
        if (now - last < 1000) return
        last = now
        if (rerouting) return
        val p = local(loc.latitude, loc.longitude)
        val (s, off) = along(p)
        val margin = min(max(30.0, loc.accuracy * 1.5), 60.0)
        offCount = if (off > margin) offCount + 1 else 0
        val dest = destination
        if ((offCount >= 2 || off > 90) && dest != null && now - reroutedAt > 6000) {
            reroute(loc, dest)
            last = 0
            return update(loc)
        }
        lastS = s
        while (stopAt.isNotEmpty() && s >= stopAt.first() - 30) { stopAt.removeFirst(); if (stops.isNotEmpty()) stops.removeAt(0) }
        val end = coords.lastOrNull()?.let { metres(loc.latitude, loc.longitude, it.first, it.second) } ?: 0.0
        if (length - s < 20 && end < 50) {
            runCatching { Hub.send(target, NavWire.arrived) }
            stop()
            arrived()
            return
        }
        val idx = steps.indexOfFirst { it.at > s + 3 }.let { if (it < 0) steps.size - 1 else it }
        val st = steps[idx]
        val left = max(length - s, 0.0)
        val secs = timeLeft(left, s)
        val at = LocalTime.now().plusSeconds(secs.toLong())
        try {
            Hub.send(target, listOf(
                NavWire.position(p.first, p.second, if (loc.hasBearing()) loc.bearing.toDouble() else 0.0),
                NavWire.step(idx, st.kind, st.dir, (st.at - s).toInt(), (secs / 60).toInt(), left.toInt(), at.hour, at.minute, st.name),
            ))
        } catch (_: Exception) {}
        lastIdx = idx
    }

    protected open fun arrived() {}

    /** The watch heard nothing for a while (`N`): the route and where we are again, or Navigation back to its start. */
    fun resync() {
        Hub.scope.launch(line) {
            if (active) { runCatching { sendRoute() }; updateNow() }
            else if (target == NAVIGATION) runCatching { Hub.send(target, NavWire.ended) }
        }
    }

    private fun timeLeft(left: Double, s: Double): Double {
        val length = max(length, 1.0)
        val planned = expected * left / length
        val now = System.currentTimeMillis()
        progress.addLast(now to s)
        while (progress.isNotEmpty() && now - progress.first().first > 60_000) progress.removeFirst()
        val first = progress.firstOrNull() ?: return planned
        if (expected <= 0) return planned
        val dt = (now - first.first) / 1000.0
        if (dt < 15) return planned
        val ratio = ((max(s - first.second, 0.0) / dt) / (length / expected)).coerceIn(0.25, 2.5)
        val w = min(dt / 60, 1.0) * 0.6
        return planned / (1 - w + w * ratio)
    }

    /** Off the route: a way the last plan also had, if we are on it, else a new route from here the way we head. */
    private suspend fun reroute(loc: Location, dest: Place) {
        rerouting = true
        reroutedAt = System.currentTimeMillis()
        offCount = 0
        try {
            val p = local(loc.latitude, loc.longitude)
            for ((k, ln) in alternativeLines.withIndex()) {
                val lp = ln.map { local(it.first, it.second) }
                var best = Double.MAX_VALUE
                for (i in 0 until lp.size - 1) {
                    val a = lp[i]; val b = lp[i + 1]
                    val dx = b.first - a.first; val dy = b.second - a.second
                    val t = (((p.first - a.first) * dx + (p.second - a.second) * dy) / max(dx * dx + dy * dy, 1e-9)).coerceIn(0.0, 1.0)
                    best = min(best, hypot(p.first - a.first - dx * t, p.second - a.second - dy * t))
                }
                if (best < 25) {
                    keepOrigin = true; choose(k); keepOrigin = false
                    lastS = null; progress.clear()
                    runCatching { sendRoute() }
                    return
                }
            }
            runCatching { Hub.send(target, NavWire.rerouting) }
            heading = if (loc.hasBearing() && loc.speed > 1) loc.bearing.toDouble() else null
            keepOrigin = true
            if (osrm(loc.latitude, loc.longitude, dest.lat, dest.lon, quick = true) == null) loadDirect(loc.latitude, loc.longitude, dest.lat, dest.lon)
            lastS = null; progress.clear()
            runCatching { sendRoute() }
        } finally { heading = null; keepOrigin = false; rerouting = false }
    }

    // ---- the Navigation app's map view: Maps' streets round where it looks

    private var mapGen = 0
    private val mapQueue = ArrayDeque<ByteArray>()

    protected fun mapAsk(id: Int, x: Int, y: Int) {
        if (!active || target != NAVIGATION) return
        val g = ++mapGen
        val o = frame
        Hub.scope.launch(line) {
            val centre = x.toDouble() to y.toDouble()
            val b = Atlas.navScene(o, centre) ?: return@launch
            if (g != mapGen || !active) return@launch
            val me = phoneOrWatch?.let { local(it.latitude, it.longitude) } ?: centre
            mapQueue.clear(); mapQueue.addAll(AtlasProto.scene(id, b.first, me, centre, b.second))
            var wait = 25L
            val start = System.currentTimeMillis()
            while (g == mapGen && mapQueue.isNotEmpty() && System.currentTimeMillis() - start < 30_000) {
                val again = try { Hub.stream(target) { if (mapGen == g) mapQueue.removeFirstOrNull() else null } } catch (_: Exception) { return@launch }
                if (g != mapGen) return@launch
                again.reversed().forEach { mapQueue.addFirst(it) }
                if (again.isNotEmpty()) { delay(wait); wait = min(wait * 2, 250) } else wait = 25
            }
        }
    }

    // ---- location: only while a route is on (or for one answer)

    private val listener = LocationListener { l ->
        Hub.scope.launch(line) {
            if (usingWatch) return@launch
            phoneFix = l
            update(l)
        }
    }

    @SuppressLint("MissingPermission")
    private suspend fun follow(on: Boolean) = withContext(Dispatchers.Main) {
        val lm = ctx.getSystemService(LocationManager::class.java)
        lm.removeUpdates(listener)
        if (on && granted(ctx, Manifest.permission.ACCESS_FINE_LOCATION)) {
            val provider = if (lm.hasProvider(LocationManager.FUSED_PROVIDER)) LocationManager.FUSED_PROVIDER else LocationManager.GPS_PROVIDER
            runCatching { lm.requestLocationUpdates(provider, 1000L, 5f, listener, Looper.getMainLooper()) }
        }
    }

    @SuppressLint("MissingPermission")
    fun lastKnown(): Location? {
        if (!granted(ctx, Manifest.permission.ACCESS_COARSE_LOCATION)) return null
        val lm = ctx.getSystemService(LocationManager::class.java)
        return lm.getProviders(true).mapNotNull { runCatching { lm.getLastKnownLocation(it) }.getOrNull() }.maxByOrNull { it.time }
    }

    private var phoneAsked = 0L

    /** The phone has a fix of its own from the last minute; asks for one (at most every 30 s) when it is older. */
    fun phoneHasFix(): Boolean {
        val l = phoneFix ?: lastKnown()
        val age = l?.let { System.currentTimeMillis() - it.time } ?: Long.MAX_VALUE
        val ok = age < 60_000 && (l?.accuracy ?: Float.MAX_VALUE) < 100
        if (age >= 30_000 && System.currentTimeMillis() - phoneAsked >= 30_000 && granted(ctx, Manifest.permission.ACCESS_FINE_LOCATION)) {
            phoneAsked = System.currentTimeMillis()
            Hub.scope.launch(line) { current()?.let { phoneFix = it } }
        }
        return ok
    }

    /** Where we are: the watch's fix while it sends them, else a phone fix from the last 20 s, else a new one (10 s). */
    suspend fun here(): Location? {
        if (usingWatch) watchFix?.let { return it }
        if (!granted(ctx, Manifest.permission.ACCESS_FINE_LOCATION)) return null
        phoneOrWatch?.takeIf { System.currentTimeMillis() - it.time < 20_000 && it.accuracy < 100 }?.let { return it }
        return (current() ?: phoneOrWatch)?.also { if (it.provider != "watch") phoneFix = it }
    }

    @SuppressLint("MissingPermission")
    private suspend fun current(): Location? {
        val lm = ctx.getSystemService(LocationManager::class.java)
        val provider = if (lm.hasProvider(LocationManager.FUSED_PROVIDER)) LocationManager.FUSED_PROVIDER else LocationManager.GPS_PROVIDER
        return withTimeoutOrNull(10_000) {
            suspendCancellableCoroutine { k ->
                val signal = android.os.CancellationSignal()
                k.invokeOnCancellation { signal.cancel() }
                runCatching { lm.getCurrentLocation(provider, signal, ctx.mainExecutor) { l -> if (k.isActive) k.resume(l) } }
                    .onFailure { if (k.isActive) k.resume(null) }
            }
        }
    }
}

/**
 * The watch's Navigation app. Two sources of turns:
 *  - CMFX's own route (NavService): a place searched for on the watch or the page.
 *  - Google Maps navigating (its notification, read with notification access): its turns only, no line, so the watch
 *    shows the turn view and no map. Opening Navigation on the watch while Google navigates shows that at once.
 * CMFX's own route wins over Google's while it is on.
 */
object Nav : NavService(NavService.NAVIGATION), WatchService {
    const val APP = NavService.NAVIGATION
    override val app = APP

    /** "cmfx", "google" or "" */
    val source: String get() = if (active) "cmfx" else if (googleOn) "google" else ""
    @Volatile private var googleOn = false
    @Volatile var google: GoogleStep? = null; private set
    /** the watch app open (heard from, not closed since) */
    @Volatile var open = false; private set

    private fun settings(c: Context) = c.getSharedPreferences("nav", Context.MODE_PRIVATE)
    fun useGoogle(c: Context) = settings(c).getBoolean("google", true)
    fun setUseGoogle(c: Context, on: Boolean) {
        settings(c).edit().putBoolean("google", on).apply()
        Hub.scope.launch(line) { if (!on && googleOn) googleGone() else if (on) refreshGoogle() }
    }

    // ---- Google Maps
    private var googleDismissed = false

    fun posted(context: Context, sbn: StatusBarNotification) {
        if (!GoogleNav.isNavigation(sbn)) return
        val step = GoogleNav.read(context.applicationContext, sbn) ?: return
        Hub.scope.launch(line) {
            val was = google
            google = step
            if (!useGoogle(ctx) || googleDismissed || active) return@launch
            googleOn = true
            if (open && step != was) sendGoogle()
        }
    }

    fun removed(sbn: StatusBarNotification) {
        if (!GoogleNav.isNavigation(sbn)) return
        Hub.scope.launch(line) {
            google = null
            googleDismissed = false
            if (googleOn) googleGone()
        }
    }

    private fun refreshGoogle() {
        tools.fmc.companion.NotificationWatcher.active().firstOrNull(GoogleNav::isNavigation)?.let { posted(ctx, it) }
    }

    private suspend fun googleGone() {
        googleOn = false
        if (open && !active) { send(listOf(NavWire.ended)); offer(recent()) }
    }

    private suspend fun sendGoogle() {
        val g = google ?: return
        if (g.kind == NavWire.Kind.ARRIVE && g.distM < 30) { send(listOf(NavWire.arrived)); return }
        send(listOf(NavWire.step(stepIdx(g), g.kind, g.dir, g.distM, g.etaMin, g.leftM, g.arriveH, g.arriveM, g.street)))
    }

    private var lastStreet = ""; private var lastKind = -1; private var idx = 0
    private fun stepIdx(g: GoogleStep): Int {
        if (g.street != lastStreet || g.kind != lastKind) { idx = (idx + 1) and 0xFF; lastStreet = g.street; lastKind = g.kind }
        return idx
    }

    // ---- the watch
    override fun receive(context: Context, m: ByteArray) {
        Hub.scope.launch(line) {
            val was = open
            open = true
            if (!was) { refreshGoogle(); startTicker() }
            when (val a = NavWire.parse(m)) {
                NavWire.Ask.Ready -> when (source) {
                    "cmfx" -> { runCatching { sendRoute() }; updateNow() }
                    "google" -> sendGoogle()
                    else -> offer(recent())
                }
                NavWire.Ask.Resync -> if (source == "google") sendGoogle() else resync()
                NavWire.Ask.Cancel -> {
                    if (source == "google") { googleDismissed = true; googleOn = false } else end()
                    offer(recent())
                }
                is NavWire.Ask.Search -> {
                    send(listOf(NavWire.note("Searching…")))
                    val found = search(a.q)
                    if (found.isEmpty()) send(listOf(NavWire.note("Nothing found")))
                    offer(found)
                }
                is NavWire.Ask.Start -> {
                    val p = offered.getOrNull(a.idx) ?: return@launch
                    walking = a.walking
                    send(listOf(NavWire.note("Finding a route…")))
                    start(p)
                    if (!active) send(listOf(NavWire.note(status ?: "No route there")))
                }
                is NavWire.Ask.Map -> mapAsk(a.id, a.x, a.y)
                null -> {}
            }
        }
    }

    override fun otherApp() {
        if (!open) return
        Hub.scope.launch(line) { closed() }
    }

    private fun closed() { open = false; googleTicker?.cancel(); googleTicker = null }

    /** Google's turn again every 4 s while the watch shows it (the watch calls 12 s without one lost). */
    private var googleTicker: Job? = null
    private fun startTicker() {
        googleTicker?.cancel()
        googleTicker = Hub.scope.launch(line) {
            while (open) { delay(4000); if (source == "google") sendGoogle() }
        }
    }

    private suspend fun send(msgs: List<ByteArray>) {
        if (!open) return
        try { Hub.send(APP, msgs) } catch (_: WireError.NoApp) { closed() } catch (_: Exception) {}
    }

    override suspend fun start(to: Place) {
        if (!plan(to)) return
        remember(to)
        googleOn = false
        begin()
    }

    override suspend fun end() {
        super.end()
        destination = null
        backToGoogle()
    }

    override fun arrived() { destination = null }

    private suspend fun backToGoogle() {
        if (google != null && useGoogle(ctx) && !googleDismissed) { googleOn = true; sendGoogle() }
    }

    // ---- places
    private var offered: List<Place> = emptyList()

    private suspend fun offer(places: List<Place>) {
        offered = places.take(8)
        send(NavWire.places(offered.map { it.name to it.detail }, walking))
    }

    fun recent(c: Context = ctx): List<Place> = runCatching {
        val a = JSONArray(settings(c).getString("recent", "[]"))
        (0 until a.length()).map { a.getJSONObject(it).let { o -> Place(o.getString("name"), o.optString("detail"), o.getDouble("lat"), o.getDouble("lon")) } }
    }.getOrDefault(emptyList())

    private fun remember(p: Place) {
        val rest = recent().filter { abs(it.lat - p.lat) > 0.0003 || abs(it.lon - p.lon) > 0.0003 }
        val a = JSONArray()
        (listOf(p) + rest).take(3).forEach { a.put(JSONObject().put("name", it.name).put("detail", it.detail).put("lat", it.lat).put("lon", it.lon)) }
        settings(ctx).edit().putString("recent", a.toString()).apply()
    }

    /** OpenStreetMap's places for [q] (photon.komoot.io), near where the phone last was. */
    suspend fun search(q: String): List<Place> {
        val near = lastKnown()
        var url = "https://photon.komoot.io/api/?limit=10&q=" + URLEncoder.encode(q, "UTF-8")
        if (near != null) url += "&lat=%.2f&lon=%.2f".format(java.util.Locale.ROOT, near.latitude, near.longitude)
        val (code, body) = runCatching { fetch(url, 12_000, headers = listOf("User-Agent" to UA)) }.getOrNull() ?: return emptyList()
        if (code != 200) return emptyList()
        return runCatching {
            val f = JSONObject(String(body)).getJSONArray("features")
            (0 until f.length()).mapNotNull { i ->
                val o = f.getJSONObject(i)
                val xy = o.getJSONObject("geometry").getJSONArray("coordinates")
                val p = o.optJSONObject("properties") ?: JSONObject()
                fun s(k: String) = p.optString(k).takeIf { it.isNotEmpty() }
                val street = listOfNotNull(s("housenumber"), s("street")).joinToString(" ")
                val name = s("name") ?: street.ifEmpty { q }
                val detail = listOfNotNull(street.takeIf { it.isNotEmpty() && it != name }, s("district"), s("city"), s("county"), s("country"))
                    .joinToString(", ")
                Place(name, detail, xy.getDouble(1), xy.getDouble(0))
            }
        }.getOrDefault(emptyList())
    }

    // ---- the page
    fun startFromPhone(context: Context, p: Place, walk: Boolean) {
        walking = walk
        Hub.scope.launch(line) { start(p) }
    }

    fun stopFromPhone() { Hub.scope.launch(line) { end() } }

    fun distanceTo(p: Place): String? {
        val l = lastKnown() ?: return null
        val d = metres(l.latitude, l.longitude, p.lat, p.lon)
        return if (d >= 1000) "%.1f km".format(d / 1000) else "${d.toInt()} m"
    }
}
