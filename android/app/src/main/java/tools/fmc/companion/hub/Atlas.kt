package tools.fmc.companion.hub

import android.content.Context
import android.location.Location
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import tools.fmc.companion.fetch
import tools.fmc.companion.hubkit.AtlasProto
import tools.fmc.companion.hubkit.AtlasScene
import tools.fmc.companion.hubkit.Pt
import tools.fmc.companion.wire.WireError
import java.net.URLEncoder
import java.text.Normalizer
import java.time.LocalTime
import java.util.Locale

// The watch's Maps app (cmf-watch-sdk sdk/examples/atlas; iOS Atlas.swift), as Google Maps behaves: the map round us;
// search near where the map is looking (OpenStreetMap's places through Photon; iOS adds Apple's), kinds of places, an
// area, a pin on the map as a place, how long a place is by car, bike and on foot, the ways there to pick, each step
// on the map, then turn by turn (NavService with Maps as its target). The map is OpenFreeMap's vector tiles cut round
// a point as data the watch draws itself (AtlasScene). Tiles are kept in memory only (nothing on disk). Nothing runs
// unless Maps is open on the watch; location only for an answer, and all the time only while navigating.

object Atlas : WatchService {
    override val app = "Maps"
    val nav = NavService(app)
    private val line = NavService.line

    class Found(var place: Place, var kind: String = "", var address: String = "", val phone: String = "", val more: String = "", val country: String = "") {
        val lat get() = place.lat
        val lon get() = place.lon
        val name get() = place.name
    }

    @Volatile var results: List<Found> = emptyList(); private set
    private var picked: Found? = null
    @Volatile var status: String? = null; private set

    private var frame: Pt? = null
    private var focus: Pt? = null
    private var listed: Pair<Int, Int>? = null
    private var gen = 0
    private val queue = ArrayDeque<ByteArray>()
    private var last: Pair<Int, List<ByteArray>>? = null
    private var watchSaid = 0L
    private var currentID = 0

    override fun receive(context: Context, m: ByteArray) {
        val ask = AtlasProto.parse(m) ?: return
        Hub.scope.launch(line) { handle(ask) }
    }

    private suspend fun handle(ask: AtlasProto.Ask) {
        when (ask) {
            AtlasProto.Ask.Ready -> runCatching { Hub.send(app, AtlasProto.hello) }
            is AtlasProto.Ask.Home -> picture(ask.id) { homeMap(ask.round?.let { it.first.toDouble() to it.second.toDouble() }, ask.id, ask.wide, ask.far) }
            is AtlasProto.Ask.Fetch -> fetchAhead(ask.id, ask.x.toDouble() to ask.y.toDouble())
            is AtlasProto.Ask.Search -> {
                val c = category(ask.q)
                if (c != null) find(ask.id) { kind(c, it) } else find(ask.id, ask.q) { places(ask.q, it) }
            }
            is AtlasProto.Ask.Category -> find(ask.id) { kind(ask.k, it) }
            is AtlasProto.Ask.Area -> area(ask.q, ask.id)
            is AtlasProto.Ask.Pick -> pick(ask.x.toDouble() to ask.y.toDouble(), ask.name)
            is AtlasProto.Ask.FocusRow -> focusGroup(ask.idx, ask.id)
            is AtlasProto.Ask.AddStop -> addStop(ask.idx, ask.id)
            AtlasProto.Ask.Clear -> { nearCount = 0; results = emptyList(); picked = null; focus = null }
            is AtlasProto.Ask.Info -> {
                val f = found(ask.idx) ?: return
                runCatching { Hub.send(app, AtlasProto.info(ask.idx, listOf(f.kind, f.address, f.phone, f.more))) }
                about(f.name, f.lat, f.lon)?.let { runCatching { Hub.send(app, AtlasProto.about(ask.idx, it)) } }
            }
            is AtlasProto.Ask.Ways -> { val f = found(ask.idx) ?: return fail("That place is gone: search again"); ways(f.place) }
            is AtlasProto.Ask.Directions -> directions(ask.mode, ask.idx, ask.id, ask.alt)
            AtlasProto.Ask.Start -> { runCatching { Hub.send(app, AtlasProto.navigating) }; nav.begin() }
            AtlasProto.Ask.Resync -> nav.resync()
            is AtlasProto.Ask.WatchFix -> {
                nav.watch(ask.lat, ask.lon, ask.alt, ask.sats)
                if (System.currentTimeMillis() - watchSaid >= 3000) {
                    watchSaid = System.currentTimeMillis()
                    runCatching { Hub.send(app, AtlasProto.usingWatchGPS(nav.phoneHasFix())) }
                }
            }
            AtlasProto.Ask.WatchLooking -> runCatching { Hub.send(app, AtlasProto.usingWatchGPS(nav.phoneHasFix())) }
            AtlasProto.Ask.WatchGPSOff -> nav.watchOff()
            AtlasProto.Ask.Stop -> nav.stop()
            is AtlasProto.Ask.Again -> {
                val l = last ?: return
                if (l.first != ask.id) return
                val g = ++gen
                send(l.second, g)
            }
        }
    }

    /** Another watch app talks: Maps is closed; its turn by turn too (the watch's Maps navigates only while open). */
    override fun otherApp() {}

    private fun found(idx: Int) = if (idx == AtlasProto.picked) picked else results.getOrNull(idx)

    // ---- search

    private fun km(aLat: Double, aLon: Double, bLat: Double, bLon: Double) = NavService.metres(aLat, aLon, bLat, bLon)
    private fun km(a: Found, b: Pt) = km(a.lat, a.lon, b.first, b.second)

    private var nearCount = 0
    private var group = 0
    private var nearFrame: Pt? = null

    private suspend fun find(id: Int, town: String? = null, look: suspend (Pt) -> List<Found>) {
        currentID = id
        val g = ++gen
        val here = nav.here() ?: return fail("Location is off for CMFX")
        val near = focus ?: (here.latitude to here.longitude)
        val (all0, townF) = coroutineScope {
            val far = async { town?.let { town(it, near) } }
            look(near) to far.await()
        }
        var all = all0
        if (g != gen) return
        nearCount = 0; group = 0
        if (townF != null && town != null) {
            var close = all.filter { km(it, near) < 20_000 }
            close.firstOrNull()?.let { first -> close = close.filter { km(it.lat, it.lon, first.lat, first.lon) < 6000 } }
            if (close.isNotEmpty()) {
                val there = places(town, townF.lat to townF.lon).filter {
                    km(it.lat, it.lon, townF.lat, townF.lon) < 12_000 && !(it.name == townF.name && km(it.lat, it.lon, townF.lat, townF.lon) < 2000)
                }
                if (g != gen) return
                val n = minOf(close.size, 3)
                results = close.take(n) + townF + there.take(8 - n - 1)
                nearCount = n; nearFrame = near; frame = near
                status = null
                runCatching { Hub.send(app, rows(here)) }
                val pts = results.take(n).map { xy(it) }
                val centre = box(pts)
                focus = latLon(centre)
                picture(id) { scene(centre, xy(here)) }
                return
            }
        }
        all.firstOrNull()?.let { first -> all = all.filter { km(it.lat, it.lon, first.lat, first.lon) < 6000 } }
        results = all.take(8)
        frame = results.firstOrNull()?.takeIf { km(it, near) > 20_000 }?.let { it.lat to it.lon } ?: near
        status = if (results.isEmpty()) "Nothing found" else null
        runCatching { Hub.send(app, rows(here)) }
        val pts = results.map { xy(it) }
        val centre = if (pts.isEmpty()) 0.0 to 0.0 else box(pts)
        focus = latLon(centre)
        picture(id) { scene(centre, xy(here)) }
    }

    private fun box(pts: List<Pt>) = (pts.minOf { it.first } + pts.maxOf { it.first }) / 2 to (pts.minOf { it.second } + pts.maxOf { it.second }) / 2

    private fun xy(lat: Double, lon: Double): Pt = frame?.let { AtlasScene.xy(lat to lon, it) } ?: (0.0 to 0.0)
    private fun xy(f: Found) = xy(f.lat, f.lon)
    private fun xy(l: Location) = xy(l.latitude, l.longitude)
    private fun latLon(p: Pt): Pt = frame?.let { AtlasScene.latLon(p.first, p.second, it) } ?: (0.0 to 0.0)

    private fun rows(here: Location): List<ByteArray> = AtlasProto.results(results.mapIndexed { i, r ->
        val placed = nearCount == 0 || (i < nearCount) == (group == 0)
        AtlasProto.Row(r.name, short(r), km(here.latitude, here.longitude, r.lat, r.lon).toInt(), if (placed) xy(r) else Double.NaN to Double.NaN)
    }, nearCount)

    private var myCountry: String? = null
    private suspend fun country(c: Pt): String {
        myCountry?.let { return it }
        val code = reverse(c.first, c.second)?.country.orEmpty()
        if (code.isNotEmpty()) myCountry = code
        return code
    }

    private suspend fun focusGroup(idx: Int, id: Int) {
        currentID = id
        gen++
        if (nearCount <= 0 || idx >= results.size) return
        val here = nav.here() ?: return
        group = if (idx < nearCount) 0 else 1
        val members = if (group == 0) results.take(nearCount) else results.drop(nearCount)
        frame = if (group == 0) nearFrame ?: (here.latitude to here.longitude) else results[nearCount].let { it.lat to it.lon }
        runCatching { Hub.send(app, rows(here)) }
        val centre = box(members.map { xy(it) })
        focus = latLon(centre)
        picture(id) { scene(centre, xy(here)) }
    }

    private fun fold(s: String) = Normalizer.normalize(s.lowercase(), Normalizer.Form.NFD).replace(Regex("\\p{Mn}+"), "").trim()

    /** A town or district named [q] more than 20 km away: the far group's head. */
    private suspend fun town(q: String, from: Pt): Found? {
        val items = photon(q, from, emptyList(), listOf("city", "district", "locality", "county"))
        val mine = country(from)
        val item = items.firstOrNull { it.country == mine } ?: items.firstOrNull() ?: return null
        if (fold(q).length < 3 || fold(item.name) != fold(q) || km(item, from) <= 20_000) return null
        item.kind = "Area"
        return item
    }

    private suspend fun places(q: String, near: Pt): List<Found> {
        var all = photon(q, near, emptyList())
        val words = q.lowercase().split(" ").filter { it.isNotEmpty() }
        fun match(f: Found): Int {
            val n = f.name.lowercase()
            return if (q.lowercase() in n) 0 else if (words.all { it in n }) 1 else if (q.lowercase() in f.address.lowercase()) 2 else 3
        }
        fun dist(f: Found) = km(f, near) / 1000
        val close = all.filter { dist(it) < 50 }
        if (close.isNotEmpty()) all = close
        val mine = country(near)
        fun abroad(f: Found) = if (mine.isEmpty() || f.country.isEmpty() || f.country == mine) 0 else 1
        return all.sortedWith(compareBy({ match(it) }, { abroad(it) }, { dist(it) }))
    }

    private class Kind(val word: String, val osm: List<String>)
    private val kinds = listOf(
        Kind("restaurant", listOf("amenity:restaurant", "amenity:fast_food")), Kind("cafe", listOf("amenity:cafe")),
        Kind("fuel", listOf("amenity:fuel", "amenity:charging_station")), Kind("hotel", listOf("tourism:hotel", "tourism:guest_house")),
        Kind("supermarket", listOf("shop:supermarket", "shop:convenience", "shop:mall")), Kind("atm", listOf("amenity:atm", "amenity:bank")),
        Kind("pharmacy", listOf("amenity:pharmacy")), Kind("hospital", listOf("amenity:hospital", "amenity:clinic")),
    )

    private suspend fun kind(c: Int, near: Pt): List<Found> {
        val k = kinds.getOrNull(c) ?: return emptyList()
        return photon(k.word, near, k.osm).sortedBy { km(it, near) }
    }

    fun category(q: String): Int? {
        val words = listOf(
            0 to listOf("food", "restaurant", "restaurants", "eat", "fast food"), 1 to listOf("cafe", "cafes", "café", "coffee"),
            2 to listOf("fuel", "gas", "gas station", "petrol", "petrol station", "filling station", "ev charging"),
            3 to listOf("hotel", "hotels", "stay", "guest house"), 4 to listOf("shop", "shops", "supermarket", "grocery", "mall"),
            5 to listOf("atm", "bank", "atms"), 6 to listOf("pharmacy", "chemist", "pharmacies"), 7 to listOf("hospital", "hospitals", "clinic"),
        )
        val t = q.lowercase().trim()
        return words.firstOrNull { t in it.second }?.first
    }

    private const val UA = "CMFX (watch maps)"

    private suspend fun photon(q: String, c: Pt, tags: List<String>, layers: List<String> = emptyList()): List<Found> {
        val url = StringBuilder("https://photon.komoot.io/api/?q=").append(URLEncoder.encode(q, "UTF-8"))
            .append("&lat=").append(c.first).append("&lon=").append(c.second).append("&limit=12&lang=en")
        tags.forEach { url.append("&osm_tag=").append(URLEncoder.encode(it, "UTF-8")) }
        layers.forEach { url.append("&layer=").append(it) }
        val (code, body) = runCatching { fetch(url.toString(), 12_000, headers = listOf("User-Agent" to UA)) }.getOrNull() ?: return emptyList()
        if (code != 200) return emptyList()
        val feats = runCatching { JSONObject(String(body)).getJSONArray("features") }.getOrNull() ?: return emptyList()
        return (0 until feats.length()).mapNotNull { feature(feats.getJSONObject(it), q) }
    }

    private fun feature(f: JSONObject, q: String): Found? {
        val p = f.optJSONObject("properties") ?: return null
        val xy = f.optJSONObject("geometry")?.optJSONArray("coordinates") ?: return null
        if (xy.length() != 2) return null
        fun s(k: String) = p.optString(k).takeIf { it.isNotEmpty() }
        val street = listOfNotNull(s("housenumber"), s("street")).joinToString(" ")
        val town = s("district") ?: s("city") ?: s("county") ?: ""
        val name = s("name") ?: street.ifEmpty { q }
        val kind = (s("osm_value") ?: "").replace("_", " ").split(" ").joinToString(" ") { it.replaceFirstChar { c -> c.uppercase() } }
        return Found(Place(name, listOf(street, town).filter { it.isNotEmpty() }.joinToString(", "), xy.getDouble(1), xy.getDouble(0)),
            if (kind == "Yes") "" else kind, listOf(street, town, s("state") ?: "").filter { it.isNotEmpty() }.joinToString(", "),
            country = (s("countrycode") ?: "").uppercase())
    }

    private suspend fun reverse(lat: Double, lon: Double): Found? {
        val (code, body) = runCatching { fetch("https://photon.komoot.io/reverse?lat=$lat&lon=$lon&lang=en", 10_000, headers = listOf("User-Agent" to UA)) }
            .getOrNull() ?: return null
        if (code != 200) return null
        return runCatching { JSONObject(String(body)).getJSONArray("features").optJSONObject(0)?.let { feature(it, "") } }.getOrNull()
    }

    fun short(f: Found) = f.address.split(",").map { it.trim() }.takeLast(2).joinToString(", ")

    private suspend fun area(q: String, id: Int) {
        currentID = id
        val g = ++gen
        val here = nav.here() ?: return fail("Location is off for CMFX")
        val a = photon(q, here.latitude to here.longitude, emptyList(), listOf("city", "district", "locality", "county", "state")).firstOrNull()
            ?: photon(q, here.latitude to here.longitude, emptyList()).firstOrNull()
        if (g != gen) return
        val area = a ?: return fail("No area called $q")
        if (area.kind.isEmpty()) area.kind = "Area"
        nearCount = 0
        results = listOf(area)
        frame = area.lat to area.lon
        focus = frame
        runCatching { Hub.send(app, rows(here)) }
        picture(id) { scene(0.0 to 0.0, xy(here)) }
    }

    private suspend fun pick(p: Pt, name: String) {
        val c = latLon(p)
        var f: Found? = null
        if (name.isNotEmpty()) {
            f = results.firstOrNull { it.name == name && km(it, c) < 80 }
            if (f == null) f = photon(name, c, emptyList()).minByOrNull { km(it, c) }?.takeIf { km(it, c) < 300 }
        }
        if (f == null) {
            val r = reverse(c.first, c.second)
            f = Found(Place(name.ifEmpty { "Dropped pin" }, "", c.first, c.second), address = r?.address.orEmpty())
        }
        if (name.isEmpty()) f.place = Place("Dropped pin", f.place.detail, c.first, c.second)
        picked = f
        val d = nav.here()?.let { km(it.latitude, it.longitude, c.first, c.second).toInt() } ?: 0
        val row = AtlasProto.row(AtlasProto.picked, AtlasProto.Row(f.name, short(f), d, p))
        runCatching { Hub.send(app, listOf(row) + AtlasProto.info(AtlasProto.picked, listOf(f.kind, f.address, f.phone, f.more))) }
    }

    private var routeTo: Pair<Int, Found>? = null

    private fun mode(m: Int) = NavService.Mode.entries.getOrElse(m) { NavService.Mode.DRIVE }

    private fun eta(secs: Double) = LocalTime.now().plusSeconds(secs.toLong()).let { it.hour to it.minute }

    private suspend fun directions(mode: Int, idx: Int, id: Int, alt: Int?) {
        val f = found(idx) ?: return fail("That place is gone: search again")
        routeTo = mode to f
        val l = listed
        if (alt != null && l != null && l.first == mode && l.second == idx && nav.alternatives.size > alt) {
            nav.choose(alt)
        } else {
            nav.stop()
            nav.stops.clear()
            nav.mode = mode(mode)
            if (!nav.plan(f.place)) return fail(nav.status ?: "Couldn't find where you are")
            if (alt == null && nav.alternatives.size >= 2) {
                listed = mode to idx
                val rows = nav.alternativeRows.map { AtlasProto.Alt(it.secs, it.metres, eta(it.secs), it.via) }
                val lines = nav.alternativeLines.map { ln -> ln.map { xy(it.first, it.second) } }
                runCatching { Hub.send(app, AtlasProto.alternatives(rows) + AtlasProto.altLines(lines)) }
                // their map, as wide as they go (the one there was may cover only the start of a long way)
                val all = lines.flatten()
                if (all.isNotEmpty()) picture(id) { lineMap(all, me = all.first(), tall = 190) }
                return
            }
            if (alt != null) nav.choose(alt)
        }
        sendRoute(mode, id)
    }

    private suspend fun addStop(idx: Int?, id: Int) {
        val to = routeTo ?: return fail("Pick where to go first")
        var replan = nav.coords.isEmpty()
        if (idx != null) {
            val f = found(idx) ?: return fail("That place is gone: search again")
            if (nav.stops.size >= 3) fail("3 stops at most") else { nav.stops += f.place; replan = true }
        }
        if (replan) {
            nav.stop()
            nav.mode = mode(to.first)
            if (!nav.plan(to.second.place)) return fail(nav.status ?: "Couldn't find where you are")
        }
        sendRoute(to.first, id)
    }

    private suspend fun sendRoute(mode: Int, id: Int) {
        val msgs = AtlasProto.route(mode, nav.expected, nav.length, eta(nav.expected), nav.steps)
        try { Hub.send(app, msgs + nav.routeMessages()) } catch (e: Exception) { status = e.message }
        frame = nav.frame
        val ln = nav.coords.map { AtlasScene.xy(it, nav.frame) }
        if (ln.isEmpty()) return
        picture(id) { lineMap(ln, me = 0.0 to 0.0, tall = 230) }
    }

    /** The map under a route or the ways to pick from (frame metres): round their middle, of the kind the watch's view
     *  of them wants (atlas ui.rs route_view / pick_view, `level`): close, wide past ~1.6 km across, far past ~4.8 km,
     *  so a long bus ride's whole way has its roads. [tall]: the view's height, px. */
    private suspend fun lineMap(pts: List<Pt>, me: Pt, tall: Int): List<ByteArray>? {
        val w = (pts.maxOf { it.first } - pts.minOf { it.first }).coerceAtLeast(1.0)
        val h = (pts.maxOf { it.second } - pts.minOf { it.second }).coerceAtLeast(1.0)
        val k = minOf(300 * 256 / w, tall * 256 / h)
        return scene(box(pts), me, wide = k < 48, far = k < 16)
    }

    private suspend fun ways(to: Place) = coroutineScope {
        listOf(NavService.Mode.DRIVE, NavService.Mode.BIKE, NavService.Mode.WALK).map { way ->
            async {
                val r = nav.summary(to, way)
                runCatching { Hub.send(app, AtlasProto.way(way.ordinal, r?.let { AtlasProto.Way(it.first, it.second, eta(it.first)) })) }
            }
        }.awaitAll()
    }

    private fun fail(why: String) {
        status = why
        Hub.scope.launch { runCatching { Hub.send(app, AtlasProto.error(why)) } }
    }

    // ---- the map

    private fun picture(id: Int, make: suspend () -> List<ByteArray>?) {
        currentID = id
        val g = ++gen
        Hub.scope.launch(line) {
            val msgs = make() ?: return@launch
            if (g != gen) return@launch
            last = id to msgs
            send(msgs, g)
        }
    }

    private var fetchGen = 0
    private val fetchQueue = ArrayDeque<ByteArray>()

    private fun fetchAhead(id: Int, c: Pt) {
        val f = frame ?: return
        val g = ++fetchGen; val user = gen
        Hub.scope.launch(line) {
            val s = navScene(f, c) ?: return@launch
            if (g != fetchGen || user != gen || frame != f) return@launch
            fetchQueue.clear(); fetchQueue.addAll(AtlasProto.scene(id, s.first, c, c, s.second))
            var wait = 25L
            val start = System.currentTimeMillis()
            while (g == fetchGen && user == gen && fetchQueue.isNotEmpty() && System.currentTimeMillis() - start < 30_000) {
                val again = try { Hub.stream(app) { if (fetchGen == g && gen == user) fetchQueue.removeFirstOrNull() else null } } catch (_: Exception) { return@launch }
                if (again.isEmpty()) wait = 25 else { again.reversed().forEach { fetchQueue.addFirst(it) }; delay(wait); wait = minOf(wait * 2, 250) }
            }
        }
    }

    /** Over the sliding window: 4 in flight; refused ones go again (their place is in them). */
    private suspend fun send(msgs: List<ByteArray>, g: Int) {
        queue.clear(); queue.addAll(msgs)
        var wait = 25L
        val start = System.currentTimeMillis()
        while (g == gen && queue.isNotEmpty() && System.currentTimeMillis() - start < 30_000) {
            try {
                val again = Hub.stream(app) { if (gen == g) queue.removeFirstOrNull() else null }
                if (g != gen) return
                if (again.isEmpty()) wait = 25 else { again.reversed().forEach { queue.addFirst(it) }; delay(wait); wait = minOf(wait * 2, 250) }
            } catch (_: WireError.NoApp) { return }
            catch (e: Exception) { status = e.message; delay(400) }
        }
    }

    private class Home(val origin: Pt, val data: ByteArray, val r: Double)
    private val homes = mutableListOf<Home>()
    private val built = LinkedHashMap<String, Pair<ByteArray, Double>>()

    private fun builtKey(o: Pt, c: Pt, wide: Boolean = false, far: Boolean = false) =
        String.format(Locale.ROOT, "%.5f,%.5f,%d,%d", o.first, o.second, Math.round(c.first / 25), Math.round(c.second / 25)) +
            if (far) ",f" else if (wide) ",w" else ""

    private fun keepBuilt(key: String, v: Pair<ByteArray, Double>) {
        built.remove(key); built[key] = v
        while (built.size > 24) built.remove(built.keys.first())
    }

    private suspend fun homeMap(round: Pt?, id: Int, wide: Boolean, far: Boolean): List<ByteArray>? {
        val here = nav.here() ?: run { fail("Location is off for CMFX"); return null }
        fun dist(k: Home) = km(here.latitude, here.longitude, k.origin.first, k.origin.second)
        if (round == null && !wide) {
            homes.filter { dist(it) < it.r / 3 }.minByOrNull { dist(it) }?.let { k ->
                frame = k.origin; focus = null; group = 0
                if (results.isNotEmpty()) runCatching { Hub.send(app, rows(here)) }
                return AtlasProto.scene(id, k.data, xy(here), 0.0 to 0.0, k.r)
            }
        }
        if (round == null || frame == null) {
            frame = here.latitude to here.longitude
            focus = null; group = 0
            if (results.isNotEmpty()) runCatching { Hub.send(app, rows(here)) }
        } else focus = latLon(round)
        val me = xy(here)
        return scene(round ?: me, me, round == null && !wide, wide, far)
    }

    private suspend fun scene(centre: Pt, me: Pt, keep: Boolean = false, wide: Boolean = false, far: Boolean = false): List<ByteArray>? {
        val o = frame ?: return null
        val id = currentID
        val key = builtKey(o, centre, wide, far)
        built[key]?.let { b ->
            keepBuilt(key, b)
            if (keep) { homes.removeAll { it.data.contentEquals(b.first) }; homes.add(0, Home(o, b.first, b.second)); while (homes.size > 8) homes.removeAt(8) }
            return AtlasProto.scene(id, b.first, me, centre, b.second)
        }
        val z = if (far) AtlasScene.farZoom else if (wide) AtlasScene.wideZoom else AtlasScene.zoom
        val need = AtlasScene.tiles(centre, (if (far) AtlasScene.farRadii else if (wide) AtlasScene.wideRadii else AtlasScene.radii)[0], o, z)
        val got = try { VectorTiles.features(need, z) } catch (e: Exception) { fail("No map here: ${e.message}"); return null }
        val (data, r) = withContext(Dispatchers.Default) {
            if (wide) AtlasScene.wideScene(got, o, centre, far) else AtlasScene.scene(got, o, centre)
        }
        if (keep) { homes.add(0, Home(o, data, r)); while (homes.size > 8) homes.removeAt(8) }
        keepBuilt(key, data to r)
        if (!wide) prefetch(centre, o)
        return AtlasProto.scene(id, data, me, centre, r)
    }

    private fun prefetch(centre: Pt, o: Pt) {
        val ring = AtlasScene.tiles(centre, AtlasScene.radii[0] * 2.2, o)
        Hub.scope.launch(Dispatchers.IO) { runCatching { VectorTiles.features(ring) } }
    }

    /** Navigation's map view: Maps' streets round [centre] (metres in the route's frame [origin]). */
    suspend fun navScene(origin: Pt, centre: Pt): Pair<ByteArray, Double>? = withContext(line) {
        val key = builtKey(origin, centre)
        built[key]?.let { return@withContext it }
        val got = runCatching { VectorTiles.features(AtlasScene.tiles(centre, AtlasScene.radii[0], origin)) }.getOrNull() ?: return@withContext null
        val s = withContext(Dispatchers.Default) { AtlasScene.scene(got, origin, centre) }
        keepBuilt(key, s)
        prefetch(centre, origin)
        s
    }

    /** Wikipedia's summary of a place: an article within 1.5 km whose title is its name (or holds it). */
    private suspend fun about(name: String, lat: Double, lon: Double): String? {
        suspend fun get(u: String) = runCatching {
            val (code, b) = fetch(u, 10_000, headers = listOf("User-Agent" to UA))
            if (code == 200) JSONObject(String(b)) else null
        }.getOrNull()
        val j = get("https://en.wikipedia.org/w/api.php?action=query&list=geosearch&gscoord=$lat%7C$lon&gsradius=1500&gslimit=20&format=json") ?: return null
        val pages = j.optJSONObject("query")?.optJSONArray("geosearch") ?: return null
        val want = fold(name)
        val titles = (0 until pages.length()).mapNotNull { pages.optJSONObject(it)?.optString("title") }
        val title = titles.firstOrNull { fold(it) == want }
            ?: titles.firstOrNull { val t = fold(it); want.length >= 5 && (want in t || (t.length >= 5 && t in want)) } ?: return null
        val path = URLEncoder.encode(title.replace(" ", "_"), "UTF-8").replace("+", "%20")
        return get("https://en.wikipedia.org/api/rest_v1/page/summary/$path")?.optString("extract")?.takeIf { it.isNotEmpty() }
    }
}

/** OpenFreeMap's vector tiles (OpenStreetMap, OpenMapTiles schema, no key): decoded, the 64 used last kept in memory. */
object VectorTiles {
    private var template: Pair<String, Long>? = null
    private val decoded = LinkedHashMap<String, List<AtlasScene.Feature>>()
    private val lock = Mutex()

    suspend fun features(tiles: List<Pair<Int, Int>>, z: Int = AtlasScene.zoom, keep: Boolean = true): List<AtlasScene.TileFeatures> {
        val t = urlTemplate()
        return coroutineScope {
            tiles.map { tile ->
                async(Dispatchers.IO) {
                    val key = "$z-${tile.first}-${tile.second}"
                    if (keep) lock.withLock { decoded[key] }?.let { return@async AtlasScene.TileFeatures(tile, it) }
                    val url = t.replace("{z}", "$z").replace("{x}", "${tile.first}").replace("{y}", "${tile.second}")
                    val (code, data) = fetch(url, 20_000, 8 shl 20, headers = listOf("User-Agent" to "CMFX (watch maps)"))
                    if (code != 200) throw java.io.IOException("tiles answered $code")
                    val f = AtlasScene.decode(data)
                    if (keep) lock.withLock { decoded.remove(key); decoded[key] = f; while (decoded.size > 64) decoded.remove(decoded.keys.first()) }
                    AtlasScene.TileFeatures(tile, f)
                }
            }.awaitAll()
        }
    }

    private suspend fun urlTemplate(): String {
        template?.let { if (System.currentTimeMillis() - it.second < 86_400_000) return it.first }
        val (code, d) = fetch("https://tiles.openfreemap.org/planet", 20_000, headers = listOf("User-Agent" to "CMFX (watch maps)"))
        if (code != 200) throw java.io.IOException("OpenFreeMap answered $code")
        val url = JSONObject(String(d)).getJSONArray("tiles").getString(0)
        template = url to System.currentTimeMillis()
        return url
    }
}
