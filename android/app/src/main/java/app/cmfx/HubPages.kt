// CMFX for Android — GPL-3.0, see LICENSE.
// More's service pages (iOS: HubViews.swift and each service's page): sign-ins, keys and settings for the watch apps
// that need the phone. Each page and its row show only while its app is on the watch (Hub.available).
package app.cmfx

import android.Manifest
import android.annotation.SuppressLint
import android.content.ClipData
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import android.webkit.CookieManager
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import tools.fmc.companion.AppModel
import tools.fmc.companion.Bar
import tools.fmc.companion.granted
import tools.fmc.companion.hub.Atlas
import tools.fmc.companion.hub.Browser
import tools.fmc.companion.hub.Gemini
import tools.fmc.companion.hub.Hub
import tools.fmc.companion.hub.ImapAccount
import tools.fmc.companion.hub.ImapBackend
import tools.fmc.companion.hub.Mail
import tools.fmc.companion.hub.MailKind
import tools.fmc.companion.hub.Maps
import tools.fmc.companion.hub.Nav
import tools.fmc.companion.hub.NoteStore
import tools.fmc.companion.hub.Photos
import tools.fmc.companion.hub.Place
import tools.fmc.companion.hub.Recorder
import tools.fmc.companion.hub.Secrets
import tools.fmc.companion.hub.SoundOptions
import tools.fmc.companion.hub.Spotify
import tools.fmc.companion.hub.SpotifyPlayer
import tools.fmc.companion.hub.WhatsApp
import tools.fmc.companion.hub.YouTubeMusic
import tools.fmc.companion.hubkit.BrowserProto
import tools.fmc.companion.hubkit.VectorPack
import java.text.DateFormat
import java.util.Date

// ---- which watch apps are there

/** The watch's apps as last read (the listener's slots, else the App Loader's list); everything before either. */
@Composable
fun rememberAvailable(model: AppModel): (String) -> Boolean {
    val apps by Hub.apps.collectAsState()
    val fromLoader = model.listedLoader?.apps?.values?.map { Hub.canonical(it.name) }?.toSet().orEmpty()
    LaunchedEffect(fromLoader) { Hub.loaderNames = fromLoader }
    val names = apps.values.toSet() + fromLoader
    return { app -> names.isEmpty() || app in names }
}

/** The services' state lives in plain fields, changed off the main thread: read again each second. */
@Composable
private fun ticking(): Int {
    var tick by remember { mutableIntStateOf(0) }
    LaunchedEffect(Unit) { while (true) { delay(1000); tick++ } }
    return tick
}

/** A Hub service in More's list: its page, title, detail and colour. */
class HubEntry(val sub: String, val app: String, val title: String, val icon: androidx.compose.ui.graphics.vector.ImageVector,
               val color: Color, val detail: () -> String)

val hubEntries: List<HubEntry> = listOf(
    HubEntry("spotify", Spotify.app, "Spotify", Ico.music, Color(0xFF1DB954)) { if (Spotify.signedIn) "Signed in" else "Sign in" },
    HubEntry("youtube", YouTubeMusic.app, "YouTube Music", Ico.play, Color(0xFFFF3B30)) {
        if (YouTubeMusic.signedIn) "Signed in: plays on the watch" else "Sign in to play on the watch" },
    HubEntry("spplayer", SpotifyPlayer.app, "Spotify player", Ico.music, Color(0xFF1DB954)) {
        if (Spotify.signedIn && YouTubeMusic.signedIn) "Spotify's songs, played from YouTube" else "Sign in to Spotify and YouTube" },
    HubEntry("recorder", Recorder.app, "Recorder", Ico.wave, Color(0xFFFF3B30)) { "Recordings kept on this phone" },
    HubEntry("gemini", Gemini.app, "Gemini", Ico.sparkle, Color(0xFF0A84FF)) { if (Secrets.geminiKey.isEmpty()) "Add API key" else "Ready" },
    HubEntry("maps", Maps.app, "Offline Maps", Ico.map, Color(0xFFFF9F0A)) { "A map the watch draws, with GPS" },
    HubEntry("atlas", Atlas.app, "Maps", Ico.map, Color(0xFFD71921)) {
        if (Atlas.nav.active) "Navigating" else "Search, routes and turns on the watch" },
    HubEntry("photos", Photos.app, "Photos", Ico.photo, Color(0xFFBF5AF2)) { "Your gallery on the watch" },
    HubEntry("browser", Browser.app, "Browser", Ico.globe, Color(0xFF0A84FF)) { "The web on the watch; sign in to sites here" },
    HubEntry("mail", Mail.app, "Mail", Ico.mail, Color(0xFFFF3B30)) {
        when (Mail.kind) {
            MailKind.GMAIL -> if (Mail.gmail.signedIn) "Gmail, signed in" else "Sign in with Google"
            MailKind.IMAP -> if (Mail.imap.configured) Mail.imap.address ?: "IMAP account" else "Add an IMAP account"
        } },
    HubEntry("notes", "Notes", "Notes", Ico.note, Color(0xFFFFCC00)) { "Your notes, lists and reminders" },
    HubEntry("whatsapp", WhatsApp.app, "WhatsApp", Ico.message, Color(0xFF25D366)) {
        if (WhatsApp.ui.value.linked) "Linked" else "Link with a pairing code" },
)

/** More's card of services: only those whose app is on the watch. */
@Composable
fun HubServicesCard(model: AppModel, open: (String) -> Unit) {
    val available = rememberAvailable(model)
    ticking()
    val shown = hubEntries.filter { available(it.app) }
    if (shown.isEmpty()) return
    Card(footer = "Each runs only while its app is open on the watch or while you use it here; Mail checks the inbox each minute while it is open.") {
        shown.forEachIndexed { i, e -> NavRow(e.title, e.detail(), e.icon, e.color, first = i == 0) { open(e.sub) } }
    }
}

/** The page for More's `hub:` routes. */
@Composable
fun HubPage(model: AppModel, sub: String, open: (String) -> Unit, back: () -> Unit) {
    val entry = hubEntries.firstOrNull { it.sub == sub.substringBefore(':') }
    val title = when {
        sub.startsWith("note:") -> if (sub == "note:new") "New note" else "Note"
        sub.startsWith("list:") -> "List"
        else -> entry?.title ?: ""
    }
    Column {
        Bar(title, back)
        when {
            sub.startsWith("note:") -> NoteEditor(sub.removePrefix("note:"), back)
            sub.startsWith("list:") -> ListEditor(sub.removePrefix("list:"), back)
            else -> LazyColumn(contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp)) {
                when (sub) {
                    "spotify" -> spotifyPage()
                    "youtube" -> youtubePage()
                    "spplayer" -> spotifyPlayerPage(open)
                    "recorder" -> recorderPage()
                    "gemini" -> geminiPage()
                    "maps" -> offlineMapsPage()
                    "atlas" -> atlasPage()
                    "photos" -> photosPage()
                    "browser" -> browserPage()
                    "mail" -> mailPage()
                    "notes" -> notesPage(open)
                    "whatsapp" -> whatsAppPage()
                }
            }
        }
    }
}

// ---- small parts

@Composable
private fun Body(content: @Composable ColumnScope.() -> Unit) =
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 14.dp), verticalArrangement = Arrangement.spacedBy(12.dp), content = content)

@Composable
private fun Head(icon: androidx.compose.ui.graphics.vector.ImageVector, color: Color, title: String, detail: String? = null) =
    Row(verticalAlignment = Alignment.CenterVertically) {
        Tile(icon, color, 40)
        Column(Modifier.padding(start = 12.dp)) {
            Text(title, color = pal.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
            detail?.let { Text(it, color = pal.muted, fontSize = 13.sp) }
        }
    }

@Composable
private fun Small(text: String?) { if (!text.isNullOrEmpty()) Text(text, color = pal.muted, fontSize = 13.sp) }

@Composable
private fun Field(value: String, label: String, secret: Boolean = false, mono: Boolean = false, keyboard: KeyboardType = KeyboardType.Text,
                  lines: Int = 1, modifier: Modifier = Modifier.fillMaxWidth(), change: (String) -> Unit) =
    OutlinedTextField(value, change, modifier, label = { Text(label) }, singleLine = lines == 1, minLines = lines,
        visualTransformation = if (secret) PasswordVisualTransformation() else androidx.compose.ui.text.input.VisualTransformation.None,
        keyboardOptions = KeyboardOptions(keyboardType = if (secret) KeyboardType.Password else keyboard, autoCorrectEnabled = false),
        textStyle = androidx.compose.ui.text.TextStyle(fontFamily = if (mono) FontFamily.Monospace else FontFamily.Default, fontSize = 14.sp))

/** A button for slow work: a spinner and [busy] in its place until it is done. */
@Composable
private fun Busy(title: String, busy: String, primary: Boolean = true, enabled: Boolean = true, action: suspend () -> Unit) {
    val scope = rememberCoroutineScope()
    var running by remember { mutableStateOf(false) }
    val go = { scope.launch { running = true; try { action() } finally { running = false } }; Unit }
    Row(verticalAlignment = Alignment.CenterVertically) {
        if (primary) Primary(if (running) busy else title, enabled && !running, onClick = go)
        else Secondary(if (running) busy else title, enabled && !running, onClick = go)
        if (running) CircularProgressIndicator(Modifier.padding(start = 10.dp).width(18.dp).height(18.dp), strokeWidth = 2.dp, color = pal.accent)
    }
}

private fun LazyListScope.info(title: String, text: String) = item {
    Card(title) { Body { Small(text) } }
}

private const val CHROME_UA = "Mozilla/5.0 (Linux; Android 15; Pixel 9) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/131.0.0.0 Mobile Safari/537.36"

/** A plain web view in the page (the app's cookies: the same as the watch's page view). */
@SuppressLint("SetJavaScriptEnabled")
@Composable
private fun Web(url: String, height: Int, finished: (WebView, String) -> Unit = { _, _ -> }) {
    var asked by remember { mutableStateOf<String?>(null) }
    AndroidView(factory = { c ->
        WebView(c).apply {
            settings.javaScriptEnabled = true
            settings.domStorageEnabled = true
            settings.userAgentString = CHROME_UA
            CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
            webViewClient = object : WebViewClient() {
                override fun onPageFinished(v: WebView, u: String) { finished(v, u) }
            }
        }
    }, update = { w -> if (asked != url) { asked = url; w.loadUrl(url) } },
        modifier = Modifier.fillMaxWidth().height(height.dp).clip(RoundedCornerShape(18.dp)))
}

// ---- Spotify, YouTube Music, the Spotify player, Recorder

private fun LazyListScope.spotifyPage() {
    item {
        val context = LocalContext.current
        ticking()
        var client by remember { mutableStateOf(if (Secrets.spotifyBuilt) "" else Secrets.spotifyClient) }
        Card {
            Body {
                Head(Ico.music, Color(0xFF1DB954), if (Spotify.signedIn) Spotify.user ?: "Signed in" else "Not signed in",
                    if (!Spotify.signedIn) null else if (Spotify.premium) "Premium: full control from the watch" else "Free or unknown: playback control needs Premium")
                if (Spotify.signedIn) Secondary("Sign out", color = pal.bad) { Spotify.signOut() }
                else {
                    Field(client, if (Secrets.spotifyBuilt) "Built in (type to replace)" else "Spotify app client ID", mono = true) {
                        client = it; Secrets.spotifyClient = it.trim()
                    }
                    Busy("Sign in with Spotify", "Signing in…", enabled = Secrets.spotifyClient.isNotEmpty()) { Spotify.signIn(context) }
                }
                Small(Spotify.status)
            }
        }
    }
    item { YouTubeAccountCard() }
    info("Setup, once", "1. developer.spotify.com › Dashboard › Create app.\n2. Redirect URI: cmfx://spotify, API: Web API.\n3. Paste its Client ID here and sign in.\n\n" +
        "On the watch: play, pause, skip, volume with the crown, like, your playlists, search and play, add to a playlist, and the Spotify Connect device to play on.")
}

/** Google's sign-in for YouTube in a web view: youtube.com's cookies once it lands on YouTube. */
@Composable
private fun YouTubeSignIn(done: () -> Unit) {
    Web("https://accounts.google.com/ServiceLogin?service=youtube&continue=https%3A%2F%2Fmusic.youtube.com%2F", 520) { _, u ->
        if (Uri.parse(u).host?.endsWith("youtube.com") == true && YouTubeMusic.fromWebView()) done()
    }
}

@Composable
private fun YouTubeAccountCard(why: String = "The watch's Spotify app plays each song from YouTube.") {
    ticking()
    var signingIn by remember { mutableStateOf(false) }
    Card {
        Body {
            Head(Ico.play, Color(0xFFFF3B30), if (YouTubeMusic.signedIn) "YouTube: signed in" else "YouTube: not signed in", why)
            if (YouTubeMusic.signedIn) Secondary("Sign out of YouTube", color = pal.bad) { YouTubeMusic.signOut() }
            else if (!signingIn) Primary("Sign in to YouTube") { signingIn = true }
            else { YouTubeSignIn { signingIn = false }; Secondary("Close") { signingIn = false } }
            Small(YouTubeMusic.status)
        }
    }
}

private fun LazyListScope.cookiesCard() = item {
    ticking()
    if (YouTubeMusic.signedIn) return@item
    var pasted by remember { mutableStateOf("") }
    Card("If Google refuses the sign-in page") {
        Body {
            Small("Sign in at music.youtube.com in a browser, copy the request's Cookie header (developer tools › Network) and paste it here.")
            Field(pasted, "SAPISID=…; __Secure-3PAPISID=…; …", mono = true, lines = 3) { pasted = it }
            Secondary("Use these cookies", enabled = pasted.isNotBlank()) { YouTubeMusic.save(pasted); pasted = "" }
        }
    }
}

private fun LazyListScope.soundCard() = item {
    var treble by remember { mutableIntStateOf(SoundOptions.treble) }
    var smooth by remember { mutableStateOf(SoundOptions.smooth) }
    var enhance by remember { mutableStateOf(SoundOptions.enhance) }
    Card("Sound") {
        CRow("Treble", "The sparkle above 5 kHz, made on the watch (Bluetooth carries the song up to 5 kHz). From the next song.", first = true)
        Slider(treble.toFloat(), { treble = (it / 8).toInt() * 8 }, Modifier.padding(horizontal = 20.dp), valueRange = 0f..128f,
            colors = SliderDefaults.colors(thumbColor = pal.accent, activeTrackColor = pal.accent, inactiveTrackColor = pal.trackOff),
            onValueChangeFinished = { SoundOptions.treble = treble })
        SwitchRow("Volume smoothing", "Evens out loud and quiet parts. Off: the song's own dynamics, peaks still kept under the speaker's limit.", smooth) {
            smooth = it; SoundOptions.smooth = it
        }
        SwitchRow("Enhanced encoding", "Loudness levelling between songs and a finer encoder. Applies from the next song.", enhance) {
            enhance = it; SoundOptions.enhance = it
        }
    }
}

private fun LazyListScope.youtubePage() {
    item {
        ticking()
        var signingIn by remember { mutableStateOf(false) }
        Card {
            Body {
                Head(Ico.play, Color(0xFFFF3B30), if (YouTubeMusic.signedIn) "Signed in" else "Not signed in",
                    if (YouTubeMusic.signedIn) "Songs play on the watch's speaker, also on a VPN"
                    else "Without signing in it works only where YouTube doesn't ask to confirm you're not a bot (not on a VPN)")
                if (YouTubeMusic.signedIn) Secondary("Sign out", color = pal.bad) { YouTubeMusic.signOut() }
                else if (!signingIn) Primary("Sign in to YouTube") { signingIn = true }
                else { YouTubeSignIn { signingIn = false }; Secondary("Close") { signingIn = false } }
                YouTubeMusic.playing?.let { Small("Now: $it") }
                Small(YouTubeMusic.status)
            }
        }
    }
    cookiesCard()
    soundCard()
    info("On the watch", "Search with the keyboard or the dial, tap a song: it plays on the watch, then its radio. Play and pause, previous and next, " +
        "tap the ring to seek, the crown for the volume, Up next to jump ahead. The phone fetches each song and streams only its sound; keep CMFX running.")
}

private fun LazyListScope.spotifyPlayerPage(open: (String) -> Unit) {
    item {
        val context = LocalContext.current
        ticking()
        var signingIn by remember { mutableStateOf(false) }
        val ready = Spotify.signedIn && YouTubeMusic.signedIn
        Card {
            Body {
                Head(Ico.music, Color(0xFF1DB954), if (ready) "Signed in" else "Not signed in",
                    if (ready) "Spotify's songs play on the watch's speaker, from YouTube" else "Sign in to Spotify (search) and to YouTube (the sound)")
                when {
                    Spotify.signedIn -> Secondary("Sign out of Spotify" + (Spotify.user?.let { " ($it)" } ?: ""), color = pal.bad) { Spotify.signOut() }
                    Secrets.spotifyClient.isEmpty() -> Primary("Set up Spotify (client ID)") { open("spotify") }
                    else -> Busy("Sign in with Spotify", "Signing in…") { Spotify.signIn(context) }
                }
                if (YouTubeMusic.signedIn) Secondary("Sign out of YouTube", color = pal.bad) { YouTubeMusic.signOut() }
                else if (!signingIn) Primary("Sign in to YouTube") { signingIn = true }
                else { YouTubeSignIn { signingIn = false }; Secondary("Close") { signingIn = false } }
                SpotifyPlayer.playing?.let { Small("Now: $it") }
                Small(SpotifyPlayer.status ?: Spotify.status ?: YouTubeMusic.status)
            }
        }
    }
    cookiesCard()
    soundCard()
    info("On the watch", "Search Spotify's catalog, your playlists and Liked Songs: each song plays on the watch's speaker, " +
        "found on YouTube Music by its title, artist and length. Play and pause, previous and next, the ring to seek, the crown for the volume. Keep CMFX running.")
}

private fun LazyListScope.recorderPage() {
    item {
        val context = LocalContext.current
        var mic by remember { mutableStateOf(granted(context, Manifest.permission.RECORD_AUDIO)) }
        val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { mic = it }
        Card {
            Body {
                Head(Ico.wave, Color(0xFFFF3B30), "Recordings on this phone", "Files › Android › data › app.cmfx.android › Recordings: each with its words beside it")
                if (!mic) {
                    Small("The words as you speak use Android's speech recognition, which needs the microphone permission (the sound itself comes from the watch).")
                    Secondary("Allow") { ask.launch(Manifest.permission.RECORD_AUDIO) }
                }
                Recorder.playing?.let { Small("Now: $it") }
                Small(Recorder.status)
            }
        }
    }
    info("On the watch", "Tap the red button to record; the words appear as you speak, and the recording is saved here. History lists them, newest first: " +
        "tap one to hear it on the watch's speaker, with previous and next, the ring to seek and the crown for the volume. Keep CMFX running.")
}

// ---- Gemini

private fun LazyListScope.geminiPage() {
    item {
        ticking()
        var key by remember { mutableStateOf(if (Secrets.geminiBuilt) "" else Secrets.geminiKey) }
        Card {
            Body {
                Head(Ico.sparkle, Color(0xFF0A84FF), "Gemini on the watch", "Model ${Gemini.model}")
                Field(key, if (Secrets.geminiBuilt) "Built in (type to replace)" else "Gemini API key", secret = true) {
                    key = it; Secrets.geminiKey = it.trim()
                }
                Small("Get a free key at aistudio.google.com › Get API key. It stays on this phone, encrypted.")
                Busy("Check the key", "Asking Gemini…", primary = false, enabled = Secrets.geminiKey.isNotEmpty()) { Gemini.check() }
                Small(Gemini.status)
            }
        }
        LaunchedEffect(key) { Gemini.loadModels() }
    }
    item {
        ticking()
        var model by remember { mutableStateOf(Gemini.model) }
        var effort by remember { mutableStateOf(Gemini.effort) }
        var picking by remember { mutableStateOf(false) }
        val models = (Gemini.models + model + Gemini.defaultModel).toSet().sortedDescending()
        Card {
            CRow("Model", if (model == Gemini.defaultModel) "$model (default)" else model, first = true, onClick = { picking = !picking })
            if (picking) models.forEach { m ->
                CRow(if (m == Gemini.defaultModel) "$m (default)" else m, onClick = { model = m; Gemini.model = m; picking = false }) {
                    if (m == model) androidx.compose.material3.Icon(Ico.check, null, tint = pal.accent)
                }
            }
            CRow("Thinking", "More thinking answers harder questions, but the first words take longer to reach the watch. Models without a thinking setting ignore it.")
            Row(Modifier.padding(horizontal = 20.dp).padding(bottom = 12.dp), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Gemini.efforts.forEach { (v, t) ->
                    val on = v == effort
                    Text(if (v == "MINIMAL") "$t •" else t, color = if (on) pal.text else pal.muted, fontSize = 13.sp,
                        fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                        modifier = Modifier.clip(RoundedCornerShape(8.dp)).background(if (on) pal.chip else Color.Transparent)
                            .clickable { effort = v; Gemini.effort = v }.padding(horizontal = 10.dp, vertical = 6.dp))
                }
            }
            if (model != Gemini.defaultModel || effort != "MINIMAL") CRow("Back to the defaults", onClick = {
                model = Gemini.defaultModel; effort = "MINIMAL"; Gemini.model = model; Gemini.effort = effort
            })
        }
    }
}

// ---- Offline Maps and Maps

private fun LazyListScope.offlineMapsPage() {
    item {
        val scope = rememberCoroutineScope()
        ticking()
        var query by remember { mutableStateOf("") }
        var results by remember { mutableStateOf<List<Place>>(emptyList()) }
        var searching by remember { mutableStateOf(false) }
        var centre by remember { mutableStateOf<Place?>(null) }
        var radius by remember { mutableStateOf(Maps.radiusKm.toFloat()) }
        var detail by remember { mutableStateOf(Maps.detailKm.toFloat()) }
        var confirm by remember { mutableStateOf(false) }
        LaunchedEffect(Unit) {
            if (centre == null) Nav.lastKnown()?.let { centre = Place("Where you are", "", it.latitude, it.longitude) }
        }
        Card("Centre") {
            Body {
                Field(query, "Search a place") { query = it }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Secondary(if (searching) "Searching…" else "Search", enabled = query.isNotBlank() && !searching) {
                        scope.launch { searching = true; results = Nav.search(query.trim()); searching = false }
                    }
                    Secondary("Where I am") {
                        scope.launch { Nav.here()?.let { centre = Place("Where you are", "", it.latitude, it.longitude) } }
                    }
                }
                results.forEach { p ->
                    Column(Modifier.fillMaxWidth().clickable { centre = p; results = emptyList(); query = "" }.padding(vertical = 4.dp)) {
                        Text(p.name, color = pal.text, fontSize = 15.sp)
                        Small(p.detail)
                    }
                }
                Small(centre?.let { c -> if (c.detail.isEmpty()) c.name else "${c.name}, ${c.detail}" } ?: "Pick a place, or use where you are.")
            }
        }
        Card {
            CRow("Area", "", first = true) { Text("${radius.toInt()} km", color = pal.muted, fontSize = 14.sp) }
            Slider(radius, { radius = it.toInt().toFloat(); Maps.radiusKm = radius.toDouble() }, Modifier.padding(horizontal = 20.dp),
                valueRange = 1f..VectorPack.maxRadiusKm.toFloat(),
                colors = SliderDefaults.colors(thumbColor = pal.accent, activeTrackColor = pal.accent, inactiveTrackColor = pal.trackOff))
            CRow("Streets", "") { Text("%.1f km".format(minOf(detail, radius)), color = pal.muted, fontSize = 14.sp) }
            Slider(detail, { detail = (it * 2).toInt() / 2f; Maps.detailKm = detail.toDouble() }, Modifier.padding(horizontal = 20.dp),
                valueRange = 1f..VectorPack.maxDetailKm.toFloat(),
                colors = SliderDefaults.colors(thumbColor = pal.accent, activeTrackColor = pal.accent, inactiveTrackColor = pal.trackOff))
            Body {
                Small("Main roads, water and towns reach ${radius.toInt()} km round the centre; streets and paths ${"%.1f".format(minOf(detail, radius))} km. " +
                    "The watch draws the map itself, so it stays sharp at every zoom. ${Maps.cellCount} parts (empty ones are skipped). Open Offline Maps on the watch, then save.")
                val p = Maps.progress
                if (p != null) {
                    Maps.status?.let { Small(it) }
                    LinearProgressIndicator({ p.first.toFloat() / maxOf(p.second, 1) }, Modifier.fillMaxWidth(), color = pal.accent, trackColor = pal.trackOff)
                    Secondary("Stop", color = pal.bad) { Maps.cancel() }
                } else {
                    Primary("Save to watch", enabled = centre != null) { centre?.let { Maps.build(it.lat, it.lon) } }
                    if (!confirm) Secondary("Clean storage on the watch", color = pal.bad, enabled = !Maps.cleaning) { confirm = true }
                    else {
                        Small("Delete everything Offline Maps keeps on the watch: the map, leftovers of older versions and the pins?")
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            Secondary("Clean storage", color = pal.bad) { confirm = false; Maps.cleanWatch() }
                            Secondary("Cancel") { confirm = false }
                        }
                    }
                    Small(Maps.status)
                }
            }
        }
    }
    info("On the watch", "The GPS is on while Offline Maps is open. Mark drops a pin where you are, Track records your path, Back leads you along it to the start, " +
        "all with no phone. Hold the map or tap a pin for Walk or Drive route: the phone finds it once, then the watch follows it alone. " +
        "Map data © OpenStreetMap contributors, OpenFreeMap.")
}

private fun LazyListScope.atlasPage() = item {
    ticking()
    Card {
        Body {
            Head(Ico.map, pal.accent, if (Atlas.nav.active) Atlas.nav.destination?.name ?: "Navigating" else "Maps on the watch",
                "Open Maps on the watch. It works like Google Maps: search or pick a kind of place (food, fuel, hotels …) and the places come as pins " +
                    "with a sheet at the bottom (pull it up for the list); tap a pin for its card, hold the map to drop one; Directions shows car, bike and " +
                    "on foot and the routes to pick from; then Start, turn by turn. Search an area to move the map there. The watch draws the map itself " +
                    "from OpenStreetMap data sent from here (© OpenStreetMap contributors, OpenFreeMap).")
            if (Atlas.nav.active) Primary("Stop") { Atlas.nav.stop() }
            Atlas.nav.working?.let { Small(it) }
            Small(Atlas.status ?: Atlas.nav.status)
        }
    }
}

// ---- Photos

private fun LazyListScope.photosPage() = item {
    val context = LocalContext.current
    var allowed by remember { mutableStateOf(Photos.allowed(context)) }
    LifecycleResumeEffect(Unit) { allowed = Photos.allowed(context); onPauseOrDispose {} }
    val ask = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed = Photos.allowed(context) }
    ticking()
    Card {
        Body {
            Head(Ico.photo, Color(0xFFBF5AF2), "Gallery on the watch", if (allowed) "Your newest photos" else "Needs access to your photos")
            if (!allowed) {
                Primary("Allow access to photos") { ask.launch(Photos.permission) }
                Secondary("Open app settings") {
                    context.startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", context.packageName, null)))
                }
            }
            Small("Open Photos on the watch: a grid of thumbnails or a list of names (tap the heading). Tap one to open it; the crown goes to the next, " +
                "a double tap zooms. Thumbnails are sent only as you scroll to them and stay on the watch.")
            Small(Photos.status)
        }
    }
}

// ---- Browser

private fun LazyListScope.browserPage() {
    item {
        val live by Browser.live.collectAsState()
        val url = live.url ?: return@item
        Card {
            Body {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    if (live.loading || live.sending) CircularProgressIndicator(Modifier.width(16.dp).height(16.dp), strokeWidth = 2.dp, color = pal.accent)
                    Column(Modifier.padding(start = if (live.loading || live.sending) 10.dp else 0.dp)) {
                        Text(if (live.loading) "Loading on the watch" else if (live.sending) "Sending to the watch" else "On the watch",
                            color = pal.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                        Text(url, color = pal.muted, fontSize = 12.sp, maxLines = 1)
                        if (live.note.isNotEmpty()) Small(live.note)
                    }
                }
                Web(url, 420)
            }
        }
    }
    item {
        var address by remember { mutableStateOf("") }
        var url by remember { mutableStateOf<String?>(null) }
        Card {
            Body {
                Head(Ico.globe, Color(0xFF0A84FF), "Sign in for the watch", "Open a site and sign in here: the watch's page view stays signed in.")
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Field(address, "Address", keyboard = KeyboardType.Uri, modifier = Modifier.weight(1f)) { address = it }
                    Secondary("Go", enabled = address.isNotBlank(), modifier = Modifier.padding(start = 8.dp)) { url = BrowserProto.url(address) }
                }
                url?.let { Web(it, 480) }
                val recent = Browser.recent
                if (recent.isNotEmpty()) {
                    Text("Recent on the watch", color = pal.text, fontSize = 15.sp, fontWeight = FontWeight.SemiBold)
                    recent.forEach { (title, u) ->
                        Column(Modifier.fillMaxWidth().clickable { url = u; address = u }.padding(vertical = 4.dp)) {
                            Text(title, color = pal.text, fontSize = 15.sp, maxLines = 1)
                            Small(Uri.parse(u).host)
                        }
                    }
                }
            }
        }
    }
}

// ---- Mail

private fun LazyListScope.mailPage() {
    item {
        ticking()
        var kind by remember { mutableStateOf(Mail.kind) }
        Card {
            Body {
                Row(Modifier.clip(RoundedCornerShape(10.dp)).background(pal.trackOff, RoundedCornerShape(10.dp)).padding(2.dp)) {
                    for ((k, t) in listOf(MailKind.GMAIL to "Gmail", MailKind.IMAP to "IMAP")) {
                        val on = k == kind
                        Text(t, color = if (on) pal.text else pal.muted, fontSize = 14.sp, fontWeight = if (on) FontWeight.SemiBold else FontWeight.Normal,
                            modifier = Modifier.weight(1f).clip(RoundedCornerShape(8.dp)).background(if (on) pal.card else Color.Transparent, RoundedCornerShape(8.dp))
                                .clickable { kind = k; Mail.kind = k }.padding(vertical = 8.dp),
                            textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    }
                }
                Small(if (kind == MailKind.GMAIL) "Gmail through Google sign-in and your own OAuth client."
                      else "Any IMAP mailbox (Gmail, iCloud, Yahoo, Zoho, Fastmail, …) with an app password.")
                Small(Mail.status)
            }
        }
        if (kind == MailKind.GMAIL) GmailSettings() else ImapSettings()
    }
}

@Composable
private fun GmailSettings() {
    val context = LocalContext.current
    ticking()
    val g = Mail.gmail
    var client by remember { mutableStateOf(if (Secrets.googleBuilt) "" else Secrets.googleClient) }
    Card {
        Body {
            Head(Ico.mail, Color(0xFFFF3B30), if (g.signedIn) g.email ?: "Signed in" else "Not signed in",
                if (g.signedIn) "Gmail: your newest inbox threads on the watch" else null)
            if (g.signedIn) Secondary("Sign out", color = pal.bad) { g.signOut() }
            else {
                Field(client, if (Secrets.googleBuilt) "Built in (type to replace)" else "Google OAuth client ID (Android)", mono = true) {
                    client = it; Secrets.googleClient = it.trim()
                }
                Busy("Sign in with Google", "Signing in…", enabled = Secrets.googleClient.isNotEmpty()) { g.signIn(context) }
            }
            Small(g.status)
        }
    }
    Card("Setup, once") {
        Body {
            Small("1. console.cloud.google.com › a project › enable the Gmail API.\n2. OAuth consent screen: add yourself as a test user.\n" +
                "3. Credentials › Create OAuth client ID › Android, package app.cmfx.android, your signing key's SHA-1; under Advanced settings turn on Custom URI scheme.\n" +
                "4. Paste its Client ID here and sign in.\n\nOn the watch: your 11 newest inbox threads, the latest email of one as text (it is marked read), " +
                "quick or typed replies, • Archive and • Mark unread. A new email buzzes the watch while Mail is open.")
        }
    }
}

@Composable
private fun ImapSettings() {
    val scope = rememberCoroutineScope()
    ticking()
    val b = Mail.imap
    var a by remember { mutableStateOf(ImapAccount.saved ?: ImapAccount()) }
    var password by remember { mutableStateOf("") }
    var testing by remember { mutableStateOf(false) }
    var result by remember { mutableStateOf<Pair<Boolean, String>?>(null) }
    val hasPassword = password.isNotEmpty() || (b.account != null && ImapAccount.password != null)
    Card {
        Body {
            Head(Ico.mail, Color(0xFFFF3B30), if (b.configured) b.address ?: "IMAP account" else "No account yet",
                if (b.configured) "IMAP: your newest inbox emails on the watch" else null)
            Field(a.email, "Email address", keyboard = KeyboardType.Email) { new ->
                val old = a.email
                fun domain(e: String) = if ('@' in e) e.substringAfterLast('@').lowercase() else null
                a = a.copy(email = new)
                // a known domain fills its servers (when the domain changed, so a server typed by hand stays)
                if (domain(old) != domain(new)) ImapAccount.preset(new)?.let { p ->
                    a = a.copy(imapHost = p.imap, imapPort = p.imapPort, smtpHost = p.smtp, smtpPort = p.smtpPort)
                }
            }
            Field(password, if (b.account != null && ImapAccount.password != null) "Password saved (type to replace)" else "App password", secret = true) { password = it }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Field(a.imapHost, "IMAP server", keyboard = KeyboardType.Uri, modifier = Modifier.weight(1f)) { a = a.copy(imapHost = it.trim()) }
                Field(a.imapPort.toString(), "Port", keyboard = KeyboardType.Number, modifier = Modifier.padding(start = 8.dp).width(86.dp)) {
                    a = a.copy(imapPort = it.filter(Char::isDigit).take(5).toIntOrNull() ?: 0)
                }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Field(a.smtpHost, "SMTP server", keyboard = KeyboardType.Uri, modifier = Modifier.weight(1f)) { a = a.copy(smtpHost = it.trim()) }
                Field(a.smtpPort.toString(), "Port", keyboard = KeyboardType.Number, modifier = Modifier.padding(start = 8.dp).width(86.dp)) {
                    a = a.copy(smtpPort = it.filter(Char::isDigit).take(5).toIntOrNull() ?: 0)
                }
            }
            if (ImapAccount.unsupported(a.email)) Text("Outlook and Hotmail are not supported: Microsoft turned off password sign-in for IMAP.",
                color = pal.warn, fontSize = 13.sp)
            Primary("Save account", enabled = a.complete && hasPassword) {
                b.save(a, password.ifEmpty { null }); password = ""; result = null
            }
            Secondary(if (testing) "Testing…" else "Test connection", enabled = !testing && a.complete && hasPassword) {
                testing = true; result = null
                val account = a; val pw = password.ifEmpty { ImapAccount.password ?: "" }
                scope.launch {
                    val err = ImapBackend.test(account, pw)
                    result = if (err == null) true to "Signed in to IMAP and SMTP." else false to err
                    testing = false
                }
            }
            result?.let { (ok, t) -> Text((if (ok) "✓ " else "⚠ ") + t, color = if (ok) pal.good else pal.bad, fontSize = 13.sp) }
            if (b.account != null) Secondary("Remove account", color = pal.bad) {
                b.remove(); a = ImapAccount(); password = ""; result = null
            }
        }
    }
    Card("Use an app password") {
        Body {
            Small("Your mail provider wants an app password here, not your account password.\n\nGmail: turn on 2-Step Verification, then make one at " +
                "myaccount.google.com/apppasswords.\niCloud: appleid.apple.com › Sign-In and Security › App-Specific Passwords.\nYahoo: Account Info › " +
                "Account Security › Generate app password.\nZoho and Fastmail: an app password from the account's security settings.\n\nOutlook and Hotmail " +
                "are not supported (Microsoft turned off password sign-in).\n\nThe password stays on this phone, encrypted. Ports: 993 for IMAP; 465 (TLS) " +
                "or 587 (STARTTLS) for SMTP.\n\nOn the watch: your 11 newest inbox emails, one as text (it is marked read), quick or typed replies, • Archive " +
                "and • Mark unread. A new email buzzes the watch while Mail is open.")
        }
    }
}

// ---- Notes

private fun LazyListScope.notesPage(open: (String) -> Unit) {
    item {
        Card {
            Body {
                Head(Ico.note, Color(0xFFFFCC00), "Notes, lists and reminders", "Kept on this phone; a reminder rings as a notification")
                Small("On the watch: New note (what you type first is its title), your notes, then your lists and reminders. " +
                    "Tap a to-do to tick it; type to add a line, a to-do or a reminder.")
            }
        }
    }
    item {
        val data by NoteStore.data.collectAsState()
        LaunchedEffect(Unit) { NoteStore.notes }
        Card("Notes", action = { Text("+", color = pal.accent, fontSize = 22.sp, modifier = Modifier.clickable { open("note:new") }.padding(horizontal = 8.dp)) }) {
            if (data.notes.isEmpty()) Body { Small("No notes yet.") }
            data.notes.sortedByDescending { it.modified }.forEachIndexed { i, n ->
                CRow(n.title.ifEmpty { "Untitled" }, n.lines.firstOrNull { it.isNotEmpty() } ?: "No text yet", first = i == 0,
                    onClick = { open("note:${n.id}") }) {
                    Text(DateFormat.getDateInstance(DateFormat.SHORT).format(Date(n.modified)), color = pal.faint, fontSize = 12.sp)
                }
            }
        }
    }
    item {
        val data by NoteStore.data.collectAsState()
        var adding by remember { mutableStateOf("") }
        Card("Lists") {
            data.lists.forEachIndexed { i, l ->
                CRow(l.title, "${l.items.count { !it.done }} to do", first = i == 0, onClick = { open("list:${l.id}") })
            }
            Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                Field(adding, "New list", modifier = Modifier.weight(1f)) { adding = it }
                Secondary("Add", enabled = adding.isNotBlank(), modifier = Modifier.padding(start = 8.dp)) { NoteStore.addList(adding.trim()); adding = "" }
            }
        }
    }
    item {
        val data by NoteStore.data.collectAsState()
        Card("Reminders", footer = "Add reminders from the watch (the clock button): say or type what and when.") {
            if (data.reminders.isEmpty()) Body { Small("No reminders.") }
            data.reminders.sortedBy { it.due ?: Long.MAX_VALUE }.forEachIndexed { i, r ->
                CRow(r.title, r.due?.let { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(it)) } ?: "", first = i == 0) {
                    CSwitch(r.done, { NoteStore.updateReminder(r.copy(done = it)) })
                    Text("✕", color = pal.bad, fontSize = 16.sp, modifier = Modifier.clickable { NoteStore.deleteReminder(r.id) }.padding(6.dp))
                }
            }
        }
    }
}

/** A note: its title and its lines (one a line on the watch). Saved when you leave. */
@Composable
private fun NoteEditor(id: String, back: () -> Unit) {
    val note = remember { if (id == "new") null else NoteStore.note(id) }
    var title by remember { mutableStateOf(note?.title ?: "") }
    var text by remember { mutableStateOf(note?.lines?.joinToString("\n") ?: "") }
    var deleted by remember { mutableStateOf(false) }
    DisposableEffect(Unit) {
        onDispose {
            if (deleted) return@onDispose
            val lines = text.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val t = title.trim()
            val cur = note?.let { NoteStore.note(it.id) }
            if (cur != null) NoteStore.update(cur.copy(title = t, lines = lines))
            else if (note == null && (t.isNotEmpty() || lines.isNotEmpty()))
                NoteStore.add(if (t.isEmpty()) lines[0].take(40) else t, if (t.isEmpty()) lines.drop(1) else lines)
        }
    }
    LazyColumn(contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp)) {
        item {
            Card {
                Body {
                    Field(title, "Title") { title = it }
                    Field(text, "Text", lines = 10) { text = it }
                    if (note != null) Secondary("Delete note", color = pal.bad) { deleted = true; NoteStore.delete(note.id); back() }
                }
            }
        }
    }
}

/** A to-do list: tick, add, delete. */
@Composable
private fun ListEditor(id: String, back: () -> Unit) {
    val data by NoteStore.data.collectAsState()
    val l = data.lists.firstOrNull { it.id == id } ?: return
    var adding by remember { mutableStateOf("") }
    LazyColumn(contentPadding = PaddingValues(top = 8.dp, bottom = 24.dp)) {
        item {
            Card(l.title) {
                l.items.forEachIndexed { i, t ->
                    CRow(t.text, first = i == 0) {
                        CSwitch(t.done, { on ->
                            NoteStore.updateList(l.copy(items = l.items.map { if (it.id == t.id) it.copy(done = on, doneAt = if (on) System.currentTimeMillis() else 0) else it }))
                        })
                        Text("✕", color = pal.bad, fontSize = 16.sp, modifier = Modifier.clickable {
                            NoteStore.updateList(l.copy(items = l.items.filter { it.id != t.id }))
                        }.padding(6.dp))
                    }
                }
                Row(Modifier.padding(horizontal = 16.dp, vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                    Field(adding, "Add a to-do", modifier = Modifier.weight(1f)) { adding = it }
                    Secondary("Add", enabled = adding.isNotBlank(), modifier = Modifier.padding(start = 8.dp)) {
                        NoteStore.updateList(l.copy(items = l.items + tools.fmc.companion.hub.Todo(text = adding.trim()))); adding = ""
                    }
                }
            }
        }
        item { Card { CRow("Delete list", first = true, onClick = { NoteStore.deleteList(l.id); back() }) } }
    }
}

// ---- WhatsApp

private fun LazyListScope.whatsAppPage() {
    item {
        val context = LocalContext.current
        val w by WhatsApp.ui.collectAsState()
        var phone by remember { mutableStateOf("") }
        var copied by remember { mutableStateOf(false) }
        DisposableEffect(Unit) { WhatsApp.pageAppeared(true); onDispose { WhatsApp.pageAppeared(false) } }
        val connection = when (w.connection) {
            "synced", "connected" -> "Online now"
            "unlinked" -> "Not linked"
            else -> "Offline: online only while the watch app is open"
        }
        Card {
            Body {
                Head(Ico.message, Color(0xFF25D366), if (w.linked) "Linked as ${w.me.ifEmpty { "your account" }}" else "Not linked",
                    if (w.linked) connection else "CMFX becomes a linked device, like WhatsApp Web")
                if (!WhatsApp.available) Note("WhatsApp's bridge isn't in this build of CMFX (it is in the release builds).", "warn")
                else if (w.linked) Secondary("Unlink", color = pal.bad) { WhatsApp.unlink() }
                else if (w.code != null) {
                    Text(w.code!!, color = pal.text, fontSize = 40.sp, fontWeight = FontWeight.Bold, fontFamily = FontFamily.Monospace,
                        modifier = Modifier.fillMaxWidth(), textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    Secondary(if (copied) "Copied" else "Copy code") {
                        val cm = context.getSystemService(android.content.ClipboardManager::class.java)
                        cm.setPrimaryClip(ClipData.newPlainText("code", w.code!!.replace("-", "")))
                        copied = true
                    }
                    Small("On the phone with your WhatsApp: WhatsApp › Settings › Linked devices › Link a device › Link with phone number instead, " +
                        "then type this code. It works for about 2 minutes; keep CMFX open until it says linked.")
                    Secondary("Cancel") { WhatsApp.cancelPairing() }
                } else {
                    Field(phone, "Your WhatsApp number, with country code (+…)", keyboard = KeyboardType.Phone) { phone = it }
                    Primary(if (w.pairing) "Asking WhatsApp…" else "Get pairing code", enabled = !w.pairing && phone.count(Char::isDigit) >= 7) {
                        copied = false; WhatsApp.pair(phone)
                    }
                    Small("International format (E.164): + then the country code and number, no leading 0.")
                }
                Small(w.status)
            }
        }
        if (w.linked) {
            var keep by remember { mutableStateOf(WhatsApp.keepSynced) }
            Card(footer = "So WhatsApp on the watch opens on your new messages instead of fetching them first (slow after a long time offline). " +
                "CMFX catches up now and then, at most every 15 minutes, while its watch service runs: online for a few seconds and straight back " +
                "offline. Never in battery saver.") {
                SwitchRow("Keep chats up to date", if (keep && w.lastSync > 0) "Last caught up " +
                    android.text.format.DateUtils.getRelativeTimeSpanString(w.lastSync) else "", keep, first = true) { keep = it; WhatsApp.keepSynced = it }
            }
        }
    }
    info("On the watch", "Open WhatsApp on the watch: your 12 newest chats and the last 12 messages of each. Reply with a quick reply or by typing; " +
        "a new message buzzes the watch while the app is open. CMFX goes online only while the watch app is open and offline a minute after, so it " +
        "costs no battery in between; the session and chats stay on this phone.\n\nCMFX is an unofficial WhatsApp client (whatsmeow). That is against " +
        "WhatsApp's terms; bans of linked devices are rare but possible. Use it at your own risk.")
}

// ---- Overview's cards (iOS: OverviewTab navCard, notesCard)

/** Navigation, one tap from the start: where it is going, or a search to start. */
@Composable
fun NavCard(open: () -> Unit) {
    ticking()
    val active = Nav.active
    val google = Nav.source == "google"
    Card(modifier = Modifier.clickable(onClick = open)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Tile(Ico.nav, Color(0xFF30D158), 34)
                Column(Modifier.padding(start = 12.dp).weight(1f)) {
                    Text(if (active || google) "Navigating" else "Navigate", color = pal.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold)
                    Text(when {
                        google -> "Google Maps' turns on the watch"
                        active -> Nav.destination?.name ?: "Turns on the watch"
                        else -> "Turn by turn on the watch"
                    }, color = pal.muted, fontSize = 13.sp, maxLines = 1)
                }
                androidx.compose.material3.Icon(Ico.right, null, tint = pal.faint, modifier = Modifier.width(18.dp).height(18.dp))
            }
            Row(Modifier.fillMaxWidth().clip(RoundedCornerShape(50)).background(pal.chip).padding(horizontal = 14.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                androidx.compose.material3.Icon(Ico.search, null, tint = pal.muted, modifier = Modifier.width(18.dp).height(18.dp))
                Text(if (active) "Change destination" else "Where to?", color = pal.muted, fontSize = 15.sp, modifier = Modifier.padding(start = 8.dp))
            }
        }
    }
}

/** The three notes changed last. */
@Composable
fun NotesCard(openAll: () -> Unit, openNote: (String) -> Unit) {
    val data by NoteStore.data.collectAsState()
    LaunchedEffect(Unit) { NoteStore.notes }
    val recent = data.notes.sortedByDescending { it.modified }.take(3)
    Card(modifier = Modifier.clickable(onClick = openAll)) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Tile(Ico.note, Color(0xFFFFCC00), 34)
                Text("Recent notes", color = pal.text, fontSize = 16.sp, fontWeight = FontWeight.SemiBold, modifier = Modifier.padding(start = 12.dp).weight(1f))
                androidx.compose.material3.Icon(Ico.right, null, tint = pal.faint, modifier = Modifier.width(18.dp).height(18.dp))
            }
            if (recent.isEmpty()) Small("No notes yet. Write one here or on the watch.")
            recent.forEach { n ->
                Column(Modifier.fillMaxWidth().clickable { openNote(n.id) }) {
                    Text(n.title.ifEmpty { "Untitled" }, color = pal.text, fontSize = 14.sp, fontWeight = FontWeight.SemiBold, maxLines = 1)
                    n.lines.firstOrNull { it.isNotEmpty() }?.let { Text(it, color = pal.muted, fontSize = 12.5.sp, maxLines = 1) }
                }
            }
        }
    }
}
